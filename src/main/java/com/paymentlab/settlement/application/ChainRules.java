package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.StepState;
import java.util.List;

/** 결제사 하나의 영업일 단계를 사실로 판정한다(4d 설계 5.3). 각 판정은 위에서부터 처음 맞는 것이다. */
public final class ChainRules {

    private static final String SUBMIT_DEADLINE_PASSED = "SUBMIT_DEADLINE_PASSED";
    private static final String REJECTED_FILE = "REJECTED_FILE";
    private static final String STUCK_LOADING_FILE = "STUCK_LOADING_FILE";
    private static final String SUBMIT_PENDING = "SUBMIT_PENDING";
    private static final String EARLIER_DAY_SUBMIT_PENDING = "EARLIER_DAY_SUBMIT_PENDING";
    private static final String PAYOUTS_PENDING = "PAYOUTS_PENDING";

    private ChainRules() {
    }

    /**
     * @param loaded             그 영업일의 LOADED 파일이 있다
     * @param loadedFinal        그중 최종본이 있다
     * @param downloadedRejected 그 영업일의, 내려받은 REJECTED 파일이 있다
     * @param stuckLoading       그 종류·출처에 끝낼 수 없는 중단 파일이 있다(영업일을 가리지 않는다)
     */
    public record FileFacts(boolean loaded, boolean loadedFinal, boolean downloadedRejected, boolean stuckLoading) {
    }

    /**
     * @param submitSucceeded         그 영업일의 청구 작업이 성공한 적 있다
     * @param ledgerConfirmed         그 영업일의 카드 원장에 확정되지 않은 청구가 없다
     * @param closed                  결제사의 그 영업일이 닫혔다
     * @param earlierDayAwaitingSubmit 닫지 않고 ①을 기다리는 앞선 영업일이 있다
     */
    public record ProviderFacts(boolean submitSucceeded, boolean ledgerConfirmed, boolean closed,
            boolean earlierDayAwaitingSubmit, FileFacts transactions, FileFacts payouts, FileFacts acquisitions) {
    }

    /** @param cause 그 상태인 까닭. DONE과 RUN이면 null */
    public record StepView(ChainStep step, StepState state, String cause) {
    }

    /** ChainStep의 선언 순서로 네 단계를 돌려준다. */
    public static List<StepView> steps(ProviderFacts facts, boolean submitDeadlinePassed) {
        StepView submit = submit(facts, submitDeadlinePassed);
        StepView payouts = payouts(facts, submit);
        return List.of(submit, transactions(facts.transactions()), payouts,
                acquisitions(facts.acquisitions(), payouts));
    }

    private static StepView submit(ProviderFacts facts, boolean deadlinePassed) {
        if (facts.submitSucceeded() && facts.ledgerConfirmed()) {
            return view(ChainStep.SUBMIT, StepState.DONE, null);
        }
        return deadlinePassed
                ? view(ChainStep.SUBMIT, StepState.WAIVED, SUBMIT_DEADLINE_PASSED)
                : view(ChainStep.SUBMIT, StepState.RUN, null);
    }

    private static StepView transactions(FileFacts file) {
        if (file.loaded()) {
            return view(ChainStep.TRANSACTIONS, StepState.DONE, null);
        }
        String blocked = blockedCause(file);
        return blocked != null
                ? view(ChainStep.TRANSACTIONS, StepState.BLOCKED, blocked)
                : view(ChainStep.TRANSACTIONS, StepState.RUN, null);
    }

    /** 닫혔거나 닫아도 될 때 실행한다. 이미 닫힌 날은 내려받아도 더 닫히는 것이 없어 묻지 않는다. */
    private static StepView payouts(ProviderFacts facts, StepView submit) {
        if (facts.payouts().loaded() && facts.closed()) {
            return view(ChainStep.PAYOUTS, StepState.DONE, null);
        }
        String blocked = blockedCause(facts.payouts());
        if (blocked != null) {
            return view(ChainStep.PAYOUTS, StepState.BLOCKED, blocked);
        }
        if (facts.closed()) {
            return view(ChainStep.PAYOUTS, StepState.RUN, null);
        }
        if (submit.state() == StepState.RUN) {
            return view(ChainStep.PAYOUTS, StepState.WAITING, SUBMIT_PENDING);
        }
        return facts.earlierDayAwaitingSubmit()
                ? view(ChainStep.PAYOUTS, StepState.WAITING, EARLIER_DAY_SUBMIT_PENDING)
                : view(ChainStep.PAYOUTS, StepState.RUN, null);
    }

    private static StepView acquisitions(FileFacts file, StepView payouts) {
        if (file.loadedFinal()) {
            return view(ChainStep.ACQUISITIONS, StepState.DONE, null);
        }
        String blocked = blockedCause(file);
        if (blocked != null) {
            return view(ChainStep.ACQUISITIONS, StepState.BLOCKED, blocked);
        }
        return payouts.state() != StepState.DONE
                ? view(ChainStep.ACQUISITIONS, StepState.WAITING, PAYOUTS_PENDING)
                : view(ChainStep.ACQUISITIONS, StepState.RUN, null);
    }

    private static String blockedCause(FileFacts file) {
        if (file.downloadedRejected()) {
            return REJECTED_FILE;
        }
        return file.stuckLoading() ? STUCK_LOADING_FILE : null;
    }

    private static StepView view(ChainStep step, StepState state, String cause) {
        return new StepView(step, state, cause);
    }
}
