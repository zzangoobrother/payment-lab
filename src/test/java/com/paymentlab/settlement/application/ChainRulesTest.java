package com.paymentlab.settlement.application;

import static com.paymentlab.settlement.domain.ChainStep.ACQUISITIONS;
import static com.paymentlab.settlement.domain.ChainStep.PAYOUTS;
import static com.paymentlab.settlement.domain.ChainStep.SUBMIT;
import static com.paymentlab.settlement.domain.ChainStep.TRANSACTIONS;
import static com.paymentlab.settlement.domain.StepState.BLOCKED;
import static com.paymentlab.settlement.domain.StepState.DONE;
import static com.paymentlab.settlement.domain.StepState.RUN;
import static com.paymentlab.settlement.domain.StepState.WAITING;
import static com.paymentlab.settlement.domain.StepState.WAIVED;
import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.ChainRules.FileFacts;
import com.paymentlab.settlement.application.ChainRules.ProviderFacts;
import com.paymentlab.settlement.application.ChainRules.StepView;
import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.JobType;
import org.junit.jupiter.api.Test;

/** 일별 체인의 판정표(4d 설계 5.3). 각 단계는 위에서부터 처음 맞는 행이 이긴다. */
class ChainRulesTest {

    private static final FileFacts NONE = new FileFacts(false, false, false, false);
    private static final FileFacts LOADED = new FileFacts(true, false, false, false);
    private static final FileFacts LOADED_FINAL = new FileFacts(true, true, false, false);
    private static final FileFacts REJECTED = new FileFacts(false, false, true, false);
    private static final FileFacts STUCK = new FileFacts(false, false, false, true);
    private static final FileFacts REJECTED_AND_STUCK = new FileFacts(false, false, true, true);

    /** 아무 사실도 없는 결제사의 영업일. */
    private static final class Facts {
        boolean submitSucceeded;
        boolean ledgerConfirmed;
        boolean closed;
        boolean earlier;
        FileFacts transactions = NONE;
        FileFacts payouts = NONE;
        FileFacts acquisitions = NONE;

        Facts submitted() {
            submitSucceeded = true;
            ledgerConfirmed = true;
            return this;
        }

        Facts closed() {
            closed = true;
            return this;
        }

        Facts earlier() {
            earlier = true;
            return this;
        }

        Facts transactions(FileFacts file) {
            transactions = file;
            return this;
        }

        Facts payouts(FileFacts file) {
            payouts = file;
            return this;
        }

        Facts acquisitions(FileFacts file) {
            acquisitions = file;
            return this;
        }

        ProviderFacts build() {
            return new ProviderFacts(submitSucceeded, ledgerConfirmed, closed, earlier, transactions, payouts,
                    acquisitions);
        }
    }

    private static StepView step(Facts facts, boolean deadlinePassed, ChainStep step) {
        return ChainRules.steps(facts.build(), deadlinePassed).get(step.ordinal());
    }

    private static StepView step(Facts facts, ChainStep step) {
        return step(facts, false, step);
    }

    @Test
    void stepsComeInChainOrderWithTheirJobTypes() {
        assertThat(ChainRules.steps(new Facts().build(), false)).extracting(StepView::step)
                .containsExactly(SUBMIT, TRANSACTIONS, PAYOUTS, ACQUISITIONS);
        assertThat(ChainStep.values()).extracting(ChainStep::jobType).containsExactly(JobType.SUBMIT_ACQUISITION,
                JobType.IMPORT_TRANSACTIONS, JobType.IMPORT_PAYOUTS, JobType.IMPORT_ACQUISITIONS);
    }

    @Test
    void submitIsDoneOnlyWithSucceededRunAndConfirmedLedger() {
        Facts runOnly = new Facts();
        runOnly.submitSucceeded = true;
        Facts ledgerOnly = new Facts();
        ledgerOnly.ledgerConfirmed = true;

        assertThat(step(runOnly, SUBMIT)).isEqualTo(new StepView(SUBMIT, RUN, null));
        assertThat(step(ledgerOnly, SUBMIT)).isEqualTo(new StepView(SUBMIT, RUN, null));
        assertThat(step(new Facts().submitted(), SUBMIT)).isEqualTo(new StepView(SUBMIT, DONE, null));
        // 끝났다가 기한보다 먼저다
        assertThat(step(new Facts().submitted(), true, SUBMIT)).isEqualTo(new StepView(SUBMIT, DONE, null));
    }

    @Test
    void unfinishedSubmitRunsBeforeDeadlineAndIsWaivedAfter() {
        assertThat(step(new Facts(), false, SUBMIT)).isEqualTo(new StepView(SUBMIT, RUN, null));
        assertThat(step(new Facts(), true, SUBMIT))
                .isEqualTo(new StepView(SUBMIT, WAIVED, "SUBMIT_DEADLINE_PASSED"));
    }

    @Test
    void transactionsAreBlockedByDownloadedRejectedOrStuckLoadingFile() {
        assertThat(step(new Facts(), TRANSACTIONS)).isEqualTo(new StepView(TRANSACTIONS, RUN, null));
        assertThat(step(new Facts().transactions(REJECTED), TRANSACTIONS))
                .isEqualTo(new StepView(TRANSACTIONS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(new Facts().transactions(STUCK), TRANSACTIONS))
                .isEqualTo(new StepView(TRANSACTIONS, BLOCKED, "STUCK_LOADING_FILE"));
        assertThat(step(new Facts().transactions(REJECTED_AND_STUCK), TRANSACTIONS))
                .isEqualTo(new StepView(TRANSACTIONS, BLOCKED, "REJECTED_FILE"));
        // 끝났다가 막힘보다 먼저다
        assertThat(step(new Facts().transactions(new FileFacts(true, false, true, true)), TRANSACTIONS))
                .isEqualTo(new StepView(TRANSACTIONS, DONE, null));
        // ②는 ①을 기다리지 않는다
        assertThat(step(new Facts().earlier(), TRANSACTIONS).state()).isEqualTo(RUN);
    }

    @Test
    void payoutsAreDoneOnlyWhenLoadedAndClosed() {
        // loaded만(업로드)이면 끝난 것이 아니다
        assertThat(step(new Facts().payouts(LOADED), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, WAITING, "SUBMIT_PENDING"));
        assertThat(step(new Facts().submitted().payouts(LOADED), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, RUN, null));
        assertThat(step(new Facts().closed().payouts(LOADED), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, DONE, null));
        // closed만으로는 끝난 것이 아니다
        assertThat(step(new Facts().closed(), PAYOUTS)).isEqualTo(new StepView(PAYOUTS, RUN, null));
    }

    @Test
    void payoutsWaitForSubmitThenForEarlierDayUnlessAlreadyClosed() {
        assertThat(step(new Facts(), PAYOUTS)).isEqualTo(new StepView(PAYOUTS, WAITING, "SUBMIT_PENDING"));
        assertThat(step(new Facts().earlier(), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, WAITING, "SUBMIT_PENDING"));
        assertThat(step(new Facts().submitted().earlier(), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, WAITING, "EARLIER_DAY_SUBMIT_PENDING"));
        // ①이 넘어감이면 ①은 막지 않지만 앞선 영업일은 그대로 본다
        assertThat(step(new Facts(), true, PAYOUTS)).isEqualTo(new StepView(PAYOUTS, RUN, null));
        assertThat(step(new Facts().earlier(), true, PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, WAITING, "EARLIER_DAY_SUBMIT_PENDING"));
        // closed면 ①이 RUN이어도, 앞선 영업일이 기다리는 중이어도 RUN
        assertThat(step(new Facts().closed(), PAYOUTS)).isEqualTo(new StepView(PAYOUTS, RUN, null));
        assertThat(step(new Facts().closed().earlier(), PAYOUTS)).isEqualTo(new StepView(PAYOUTS, RUN, null));
    }

    @Test
    void blockedPayoutsWinOverWaiting() {
        assertThat(step(new Facts().earlier().payouts(REJECTED), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(new Facts().earlier().payouts(STUCK), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, BLOCKED, "STUCK_LOADING_FILE"));
        assertThat(step(new Facts().closed().payouts(REJECTED), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(new Facts().closed().payouts(STUCK), PAYOUTS))
                .isEqualTo(new StepView(PAYOUTS, BLOCKED, "STUCK_LOADING_FILE"));
    }

    @Test
    void acquisitionsNeedFinalAndWaitForPayouts() {
        Facts payoutsDone = new Facts().submitted().closed().payouts(LOADED);
        assertThat(step(payoutsDone, ACQUISITIONS)).isEqualTo(new StepView(ACQUISITIONS, RUN, null));
        // PARTIAL만 적재한 것은 끝난 것이 아니다
        assertThat(step(payoutsDone.acquisitions(LOADED), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, RUN, null));
        assertThat(step(payoutsDone.acquisitions(new FileFacts(true, false, true, false)), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(payoutsDone.acquisitions(STUCK), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, BLOCKED, "STUCK_LOADING_FILE"));
        assertThat(step(new Facts().acquisitions(LOADED), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, WAITING, "PAYOUTS_PENDING"));
        // 막힘이 ③ 기다림보다, 끝났다가 그 둘보다 먼저다
        assertThat(step(new Facts().acquisitions(REJECTED), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(new Facts().acquisitions(LOADED_FINAL), ACQUISITIONS))
                .isEqualTo(new StepView(ACQUISITIONS, DONE, null));
    }
}
