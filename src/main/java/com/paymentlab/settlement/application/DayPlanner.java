package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.infrastructure.ChainFactsReader;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 영업일의 판정(4d 설계 5.3). 주기와 조회 API가 같이 쓴다. 아무것도 쓰지 않는다.
 *
 * <p>읽기 트랜잭션은 애너테이션이 아니라 TransactionTemplate으로 연다. withSchedule로 만든 인스턴스에는 Spring
 * 프록시가 없기 때문이다. 격리 수준은 기본(REPEATABLE_READ)이어야 미완료 회차 확인과 후보 평가가 같은 스냅샷을 본다.
 */
@Component
public class DayPlanner {

    private final Clock clock;
    private final BusinessCalendar calendar;
    private final Set<String> settlementProviders;
    private final SettlementProperties.Schedule schedule;
    private final ChainFactsReader facts;
    private final SettlementRunRepository runs;
    private final ClosePreconditionReader preconditions;
    private final CloseEvaluator evaluator;
    private final TransactionTemplate readTx;

    @Autowired
    public DayPlanner(Clock clock, BusinessCalendar calendar, Set<String> settlementProviders,
            SettlementProperties properties, ChainFactsReader facts, SettlementRunRepository runs,
            ClosePreconditionReader preconditions, CloseEvaluator evaluator,
            PlatformTransactionManager transactionManager) {
        this(clock, calendar, settlementProviders, properties.schedule(), facts, runs, preconditions, evaluator,
                readOnly(transactionManager));
    }

    private DayPlanner(Clock clock, BusinessCalendar calendar, Set<String> settlementProviders,
            SettlementProperties.Schedule schedule, ChainFactsReader facts, SettlementRunRepository runs,
            ClosePreconditionReader preconditions, CloseEvaluator evaluator, TransactionTemplate readTx) {
        this.clock = clock;
        this.calendar = calendar;
        this.settlementProviders = settlementProviders;
        this.schedule = schedule;
        this.facts = facts;
        this.runs = runs;
        this.preconditions = preconditions;
        this.evaluator = evaluator;
        this.readTx = readTx;
    }

    /** 협력자는 같고 설정만 다른 인스턴스. 설정이 다른 시나리오의 테스트가 쓴다. 운영 코드는 부르지 않는다. */
    public DayPlanner withSchedule(SettlementProperties.Schedule other) {
        return new DayPlanner(clock, calendar, settlementProviders, other, facts, runs, preconditions, evaluator,
                readTx);
    }

    /** 후보 평가를 하지 않는 가벼운 판정. */
    public SortedMap<String, List<ChainRules.StepView>> steps(LocalDate businessDate) {
        return readTx.execute(tx -> readSteps(businessDate, clock.instant()));
    }

    public DayPlan plan(LocalDate businessDate) {
        return readTx.execute(tx -> {
            Instant now = clock.instant();
            SortedMap<String, List<ChainRules.StepView>> providers = readSteps(businessDate, now);
            // 미완료 회차를 후보 평가보다 먼저 읽는다. 회차가 있으면 항목이 일부만 커밋됐을 수 있어 평가를 쓰지 않는다
            DayPlan.PreparedRun prepared = runs.findPrepared()
                    .map(DayPlanner::toPrepared)
                    .orElse(null);
            Set<Unmet> unmet = preconditions.unmet(businessDate);
            int candidates = 0;
            int included = 0;
            int pendingAdjustments = 0;
            if (prepared == null) {
                CloseEvaluation evaluation = evaluator.evaluate(businessDate);
                candidates = evaluation.candidates().size();
                included = (int) evaluation.candidates().stream()
                        .filter(candidate -> candidate.decision().disposition() == TargetDisposition.INCLUDED)
                        .count();
                pendingAdjustments = evaluation.pendingAdjustments().size();
            }
            Instant deadline = submitDeadline(businessDate);
            return new DayPlan(businessDate, deadline, passed(deadline, now), providers, unmet, prepared,
                    candidates, included, pendingAdjustments);
        });
    }

    private SortedMap<String, List<ChainRules.StepView>> readSteps(LocalDate businessDate, Instant now) {
        boolean deadlinePassed = passed(submitDeadline(businessDate), now);
        SortedMap<String, List<ChainRules.StepView>> providers = new TreeMap<>();
        for (String provider : settlementProviders) {
            providers.put(provider, ChainRules.steps(readFacts(provider, businessDate, now), deadlinePassed));
        }
        return Collections.unmodifiableSortedMap(providers);
    }

    private ChainRules.ProviderFacts readFacts(String provider, LocalDate businessDate, Instant now) {
        return new ChainRules.ProviderFacts(
                facts.submitSucceeded(provider, businessDate),
                ledgerConfirmed(provider, businessDate),
                facts.closed(provider, businessDate),
                earlierDayAwaitingSubmit(provider, businessDate, now),
                facts.fileFacts(SourceType.TRANSACTIONS, provider, businessDate),
                facts.fileFacts(SourceType.PAYOUTS, provider, businessDate),
                facts.fileFacts(SourceType.ACQUISITIONS, provider, businessDate));
    }

    /**
     * 뒤 영업일의 지급 예정 내려받기는 앞선 영업일까지 닫는다. 기한 안에서 ①을 기다리며 아직 닫히지 않은 앞선
     * 영업일이 있는지 본다. 기한이 지나지 않은 날은 submit-wait 안에 있으므로 그만큼만 거슬러 본다.
     */
    private boolean earlierDayAwaitingSubmit(String provider, LocalDate businessDate, Instant now) {
        long waitDays = schedule.submitWait().plus(Duration.ofDays(1)).minusNanos(1).toDays();
        LocalDate first = businessDate.minusDays(waitDays);
        if (schedule.startDate() != null && schedule.startDate().isAfter(first)) {
            first = schedule.startDate();
        }
        for (LocalDate date = first; date.isBefore(businessDate); date = date.plusDays(1)) {
            if (!passed(submitDeadline(date), now)
                    && !(facts.submitSucceeded(provider, date) && ledgerConfirmed(provider, date))
                    && !facts.closed(provider, date)) {
                return true;
            }
        }
        return false;
    }

    private boolean ledgerConfirmed(String provider, LocalDate businessDate) {
        return facts.ledgerConfirmed(provider, calendar.startOf(businessDate), calendar.endOf(businessDate));
    }

    private Instant submitDeadline(LocalDate businessDate) {
        return calendar.endOf(businessDate).plus(schedule.submitWait());
    }

    /** 기한은 그 시각부터 지난 것이다. */
    private static boolean passed(Instant deadline, Instant now) {
        return !now.isBefore(deadline);
    }

    private static DayPlan.PreparedRun toPrepared(SettlementRun run) {
        return new DayPlan.PreparedRun(run.id(), run.businessDate());
    }

    private static TransactionTemplate readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template;
    }
}
