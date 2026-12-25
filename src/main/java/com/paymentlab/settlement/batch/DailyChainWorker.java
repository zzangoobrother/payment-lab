package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.ChainRules.StepView;
import com.paymentlab.settlement.application.DayPlan;
import com.paymentlab.settlement.application.DayPlanner;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.RetryIntervals;
import com.paymentlab.settlement.application.RunFailureCode;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ScheduleDay;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.StepState;
import com.paymentlab.settlement.infrastructure.ScheduleDayRepository;
import com.paymentlab.settlement.infrastructure.ScheduleStateRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 일별 체인의 주기 한 번(4d 설계 5.3, 5.4). 미완료 회차를 먼저 이어 가고, 영업일 행을 열고 만료시킨 뒤, 차례가 된
 * 영업일마다 단계를 작업 클래스로 실행한다. 단계가 끝났는지는 작업의 반환값이나 예외가 아니라 다음 판정이 정하며,
 * 예외는 바쁨과 주기를 끝낼지를 가리는 데만 쓴다(실패한 단계가 있었는지는 행의 시도 횟수와 요약에만 반영한다).
 * 작업을 부르기 직전마다 lease를 연장하고, 다른 주기에 넘어갔으면 더 부르지 않고 끝낸다.
 * 이 클래스는 트랜잭션을 열지 않고, 영업일 행과 lease를 쓰는 짧은 트랜잭션은 리포지토리가 연다.
 */
@Component
public class DailyChainWorker {

    private static final Logger log = LoggerFactory.getLogger(DailyChainWorker.class);
    private static final String ALL_PROVIDERS = "*";
    /** 소유를 잃은 실행은 실패 코드 없이 ABANDONED로 남는다. 요약과 로그에만 쓰는 표시다. */
    private static final String RUN_LOST = "RUN_LOST";

    /**
     * @param leased        주기 lease를 잡았다. 거짓이면 아무것도 하지 않았다
     * @param daysAttempted 시도한 영업일 수
     * @param jobsStarted   시작한 작업 수. 배타에 걸려 시작하지 못한 것은 세지 않는다
     */
    public record TickResult(boolean leased, int daysAttempted, int jobsStarted) {
    }

    private final Clock clock;
    private final BusinessCalendar calendar;
    private final Set<String> settlementProviders;
    private final SettlementProperties.Schedule schedule;
    private final DayPlanner planner;
    private final ScheduleDayRepository days;
    private final ScheduleStateRepository state;
    private final SettlementRunRepository settlementRuns;
    private final SubmitAcquisitionJob submitJob;
    private final ImportSourceFileJob importJob;
    private final ReconcileJob reconcileJob;
    private final CloseSettlementJob closeJob;
    private final SettlementHooks hooks;

    @Autowired
    public DailyChainWorker(Clock clock, BusinessCalendar calendar, Set<String> settlementProviders,
            SettlementProperties properties, DayPlanner planner, ScheduleDayRepository days,
            ScheduleStateRepository state, SettlementRunRepository settlementRuns, SubmitAcquisitionJob submitJob,
            ImportSourceFileJob importJob, ReconcileJob reconcileJob, CloseSettlementJob closeJob,
            SettlementHooks hooks) {
        this(clock, calendar, settlementProviders, properties.schedule(), planner, days, state, settlementRuns,
                submitJob, importJob, reconcileJob, closeJob, hooks);
    }

    private DailyChainWorker(Clock clock, BusinessCalendar calendar, Set<String> settlementProviders,
            SettlementProperties.Schedule schedule, DayPlanner planner, ScheduleDayRepository days,
            ScheduleStateRepository state, SettlementRunRepository settlementRuns, SubmitAcquisitionJob submitJob,
            ImportSourceFileJob importJob, ReconcileJob reconcileJob, CloseSettlementJob closeJob,
            SettlementHooks hooks) {
        this.clock = clock;
        this.calendar = calendar;
        this.settlementProviders = settlementProviders;
        this.schedule = schedule;
        this.planner = planner;
        this.days = days;
        this.state = state;
        this.settlementRuns = settlementRuns;
        this.submitJob = submitJob;
        this.importJob = importJob;
        this.reconcileJob = reconcileJob;
        this.closeJob = closeJob;
        this.hooks = hooks;
    }

    /** 협력자는 같고 설정만 다른 인스턴스. 설정이 다른 시나리오의 테스트가 쓴다. 운영 코드는 부르지 않는다. */
    public DailyChainWorker withSchedule(SettlementProperties.Schedule other) {
        return new DailyChainWorker(clock, calendar, settlementProviders, other, planner.withSchedule(other), days,
                state, settlementRuns, submitJob, importJob, reconcileJob, closeJob, hooks);
    }

    @Transactional(propagation = Propagation.NEVER)
    public TickResult runOnce(String owner) {
        Instant now = now();
        if (!state.acquireLease(owner, now, now.plus(schedule.lease()))) {
            return new TickResult(false, 0, 0);
        }
        Tick tick = new Tick(owner);
        try {
            if (resumePreparedClose(tick)) {
                openAndExpireDays();
                attemptDueDays(tick);
            }
        } finally {
            state.releaseLease(owner);
        }
        return new TickResult(true, tick.daysAttempted, tick.jobsStarted);
    }

    // ---- 미완료 회차 ----

    /** @return 주기를 이어 갈 수 있으면 true */
    private boolean resumePreparedClose(Tick tick) {
        Optional<SettlementRun> prepared = settlementRuns.findPrepared();
        if (prepared.isEmpty()) {
            return true;
        }
        long id = prepared.get().id();
        hooks.afterPreparedRunRead(id);
        Instant now = now();
        if (state.resumeNextAt(id).filter(nextAt -> nextAt.isAfter(now)).isPresent()) {
            return false;
        }
        if (!extendLease(tick)) {
            return false;
        }
        Optional<JobRunSummary> resumed;
        try {
            resumed = closeJob.resume(id, prepared.get().businessDate(), JobRequest.SCHEDULER,
                    "일별 체인: 미완료 회차 " + id + " 이어 가기");
        } catch (SettlementJobRunningException e) {
            return false;
        } catch (RuntimeException e) {
            tick.jobsStarted++;
            warnFailure(e);
            state.recordResumeFailure(id, now(), schedule.retryMin(), schedule.retryMax());
            return false;
        }
        // 비었으면 그 회차가 사라진 것이다. 실행도 없었고 지울 상태도 없다
        if (resumed.isPresent()) {
            tick.jobsStarted++;
            state.clearResumeFailures(id);
        }
        return true;
    }

    // ---- 영업일 행 ----

    private void openAndExpireDays() {
        Instant now = now();
        LocalDate today = calendar.dateOf(now);
        LocalDate first = today.minusDays(schedule.lookbackDays());
        LocalDate startDate = schedule.startDate();
        if (startDate != null) {
            if (startDate.isAfter(first)) {
                first = startDate;
            }
            for (LocalDate date = first; date.isBefore(today); date = date.plusDays(1)) {
                if (!calendar.endOf(date).plus(schedule.startDelay()).isAfter(now) && !days.existsById(date)) {
                    days.openIfAbsent(date, now);
                }
            }
        }
        for (LocalDate date : days.findOpenDatesBefore(first)) {
            if (days.expire(date, now) == 1) {
                log.warn("끝나지 않은 영업일이 따라잡기 상한을 넘겨 만료됐습니다: businessDate={}", date);
            }
        }
    }

    // ---- 영업일의 시도 ----

    /** 이번 시도에서 주기가 부른(시작한) 결제사 단계. */
    private record Called(String provider, ChainStep step) {
    }

    /** 영업일 하나를 시도한 뒤 주기를 이어 갈지. */
    private enum Next {
        NEXT_DAY, END_TICK
    }

    private void attemptDueDays(Tick tick) {
        for (ScheduleDay day : days.findDue(now())) {
            tick.daysAttempted++;
            if (attempt(tick, day.businessDate(), day.attempts()) == Next.END_TICK) {
                return;
            }
        }
    }

    /**
     * @param seen 행에서 읽은 시도 횟수. 행 쓰기는 모두 조건부라, 그 사이 다른 주기가 처리했으면 아무것도 바꾸지 않는다
     */
    private Next attempt(Tick tick, LocalDate date, int seen) {
        Map<String, Map<ChainStep, String>> failures = new HashMap<>();
        List<Called> called = new ArrayList<>();
        for (String provider : settlementProviders) {
            for (ChainStep step : ChainStep.values()) {
                List<StepView> views = planner.steps(date).get(provider);
                if (views.get(step.ordinal()).state() != StepState.RUN) {
                    continue;
                }
                String reason = reason(date, provider, step, views);
                hooks.beforeChainStep(date, provider, step.jobType());
                Call call = call(tick, () -> run(date, provider, step, reason));
                switch (call.outcome()) {
                    case BUSY -> {
                        return stopBusy(date, seen, Next.NEXT_DAY, called, failures, Map.of());
                    }
                    case CLOSE_IN_PROGRESS -> {
                        return stopBusy(date, seen, Next.END_TICK, called, failures, Map.of());
                    }
                    case LEASE_LOST -> {
                        return Next.END_TICK;
                    }
                    case FAILED -> failures.computeIfAbsent(provider, key -> new EnumMap<>(ChainStep.class))
                            .put(step, call.failure());
                    case OK -> {
                    }
                }
                called.add(new Called(provider, step));
            }
        }
        return reconcileAndClose(tick, date, seen, called, failures);
    }

    private Next reconcileAndClose(Tick tick, LocalDate date, int seen, List<Called> called,
            Map<String, Map<ChainStep, String>> failures) {
        Map<JobType, String> dayFailures = new EnumMap<>(JobType.class);
        DayPlan plan = readPlan(date);
        if (plan.prepared() != null) {
            return lookAgain(date, seen, Next.END_TICK);
        }
        if (plan.reconcileNeeded()) {
            hooks.beforeChainStep(date, ALL_PROVIDERS, JobType.RECONCILE);
            Call call = call(tick, () -> reconcileJob.run(date, JobRequest.SCHEDULER, reason(date)));
            if (call.outcome() == Outcome.LEASE_LOST) {
                return Next.END_TICK;
            }
            if (call.outcome() == Outcome.BUSY) {
                return stopBusy(date, seen, Next.NEXT_DAY, called, failures, dayFailures);
            }
            if (call.outcome() == Outcome.CLOSE_IN_PROGRESS) {
                return stopBusy(date, seen, Next.END_TICK, called, failures, dayFailures);
            }
            if (call.outcome() == Outcome.FAILED) {
                dayFailures.put(JobType.RECONCILE, call.failure());
            }
            plan = readPlan(date);
            if (plan.prepared() != null) {
                return lookAgain(date, seen, Next.END_TICK);
            }
        }
        // closeNeeded인 날은 done이 아니다. 마감한 뒤에 다시 읽어 끝났는지 본다
        if (plan.closeNeeded()) {
            hooks.beforeChainStep(date, ALL_PROVIDERS, JobType.CLOSE_SETTLEMENT);
            Call call = call(tick, () -> closeJob.run(date, JobRequest.SCHEDULER, reason(date)));
            if (call.outcome() == Outcome.LEASE_LOST) {
                return Next.END_TICK;
            }
            // 시작하지 못했으면 그 뒤에 회차가 생겼더라도 이 마감의 실패가 아니다
            if (call.outcome() == Outcome.BUSY) {
                return stopBusy(date, seen, Next.NEXT_DAY, called, failures, dayFailures);
            }
            if (call.outcome() == Outcome.CLOSE_IN_PROGRESS) {
                return stopBusy(date, seen, Next.END_TICK, called, failures, dayFailures);
            }
            if (call.outcome() == Outcome.FAILED) {
                dayFailures.put(JobType.CLOSE_SETTLEMENT, call.failure());
            }
            Optional<SettlementRun> left = settlementRuns.findPrepared();
            if (left.isPresent()) {
                // 배타는 실행이 끝나면 풀려, 실패한 직후 사람이 같은 영업일의 회차를 준비할 수 있다. 준비한 사람이
                // 스케줄일 때만 이 마감의 실패로 적는다
                if (call.outcome() == Outcome.FAILED && left.get().businessDate().equals(date)
                        && JobRequest.SCHEDULER.equals(left.get().preparedBy())) {
                    // 그사이 다른 스케줄 주기가 lease를 가져가 준비한 회차일 수 있다. 준비자로는 가려지지 않는다
                    if (!extendLease(tick)) {
                        return Next.END_TICK;
                    }
                    retryLater(date, seen, ChainDetail.of(plan, failures, left.get().id(), dayFailures));
                    state.recordResumeFailure(left.get().id(), now(), schedule.retryMin(), schedule.retryMax());
                    return Next.END_TICK;
                }
                return lookAgain(date, seen, Next.END_TICK);
            }
            plan = readPlan(date);
            if (plan.prepared() != null) {
                return lookAgain(date, seen, Next.END_TICK);
            }
        }
        if (plan.done()) {
            days.finish(date, seen, now());
        } else {
            retryLater(date, seen, ChainDetail.of(plan, failures, null, dayFailures));
        }
        return Next.NEXT_DAY;
    }

    private DayPlan readPlan(LocalDate date) {
        hooks.beforeChainDayPlan(date);
        return planner.plan(date);
    }

    /** 시도 횟수를 올리지 않고 다음 주기에 다시 본다. */
    private Next lookAgain(LocalDate date, int seen, Next next) {
        Instant now = now();
        days.lookAgainAt(date, seen, now, now);
        return next;
    }

    /**
     * 배타나 미완료 회차 때문에 시도를 멈춘다. 이번 시도에서 예외로 끝난 단계가 있거나, 부른 결제사 단계가 지금도
     * 실행할 단계로 남았으면 실제 시도로 세고 간격을 늘린다. 세지 않으면 막은 작업이 끝날 때까지 앞 단계의 실행이
     * 주기마다 쌓인다. 작업은 끝내지 못한 채 정상으로 돌아오기도 한다(미확정 청구를 남긴 ① 등).
     */
    private Next stopBusy(LocalDate date, int seen, Next next, List<Called> called,
            Map<String, Map<ChainStep, String>> failures, Map<JobType, String> dayFailures) {
        if (failures.isEmpty() && dayFailures.isEmpty() && !anyStillRun(date, called)) {
            return lookAgain(date, seen, next);
        }
        retryLater(date, seen, ChainDetail.of(readPlan(date), failures, null, dayFailures));
        return next;
    }

    /** 다음 주기가 같은 작업을 다시 부르게 되는지. */
    private boolean anyStillRun(LocalDate date, List<Called> called) {
        if (called.isEmpty()) {
            return false;
        }
        Map<String, List<StepView>> providers = planner.steps(date);
        return called.stream().anyMatch(
                call -> providers.get(call.provider()).get(call.step().ordinal()).state() == StepState.RUN);
    }

    private void retryLater(LocalDate date, int seen, String detail) {
        Instant now = now();
        Instant nextAt = now.plus(RetryIntervals.of(seen + 1, schedule.retryMin(), schedule.retryMax()))
                .truncatedTo(ChronoUnit.MICROS);
        days.retryLater(date, seen, now, nextAt, detail);
    }

    private void run(LocalDate date, String provider, ChainStep step, String reason) {
        if (step == ChainStep.SUBMIT) {
            submitJob.run(date, provider, JobRequest.SCHEDULER, reason);
        } else {
            importJob.run(step.jobType(), date, provider, JobRequest.SCHEDULER, reason);
        }
    }

    private static String reason(LocalDate date) {
        return "일별 체인 " + date;
    }

    /** 청구가 끝나지 않은 채 기한이 지나 지급 예정을 내려받는 것은 실행 사유와 로그에 남긴다. */
    private static String reason(LocalDate date, String provider, ChainStep step, List<StepView> views) {
        if (step != ChainStep.PAYOUTS || views.get(ChainStep.SUBMIT.ordinal()).state() != StepState.WAIVED) {
            return reason(date);
        }
        log.warn("청구가 끝나지 않은 채 기한이 지나 지급 예정을 내려받습니다: businessDate={} provider={}", date, provider);
        return reason(date) + ": 청구 미완, 기한 경과";
    }

    // ---- 작업 호출 ----

    private enum Outcome {
        OK, FAILED, BUSY, CLOSE_IN_PROGRESS, LEASE_LOST
    }

    /** @param failure FAILED일 때의 표시. 실패 코드 이름이거나 {@link #RUN_LOST} */
    private record Call(Outcome outcome, String failure) {
    }

    private Call call(Tick tick, Runnable job) {
        if (!extendLease(tick)) {
            return new Call(Outcome.LEASE_LOST, null);
        }
        try {
            job.run();
        } catch (SettlementJobRunningException e) {
            return new Call(Outcome.BUSY, null);
        } catch (SettlementCloseInProgressException e) {
            return new Call(Outcome.CLOSE_IN_PROGRESS, null);
        } catch (RuntimeException e) {
            tick.jobsStarted++;
            return new Call(Outcome.FAILED, warnFailure(e));
        }
        tick.jobsStarted++;
        return new Call(Outcome.OK, null);
    }

    /** 예외 메시지에는 외부 ID나 금액이 섞일 수 있어 남기지 않는다. */
    private static String warnFailure(RuntimeException e) {
        String code = e instanceof RunLostException ? RUN_LOST : RunFailureCode.of(e).name();
        log.warn("일별 체인의 작업이 실패했습니다: exception={} code={}", e.getClass().getSimpleName(), code);
        return code;
    }

    /** 거짓이면 다른 주기가 맡았다. 작업을 부르지 않고, 영업일 행과 재시도 상태도 건드리지 않고 끝낸다. */
    private boolean extendLease(Tick tick) {
        boolean extended = state.extendLease(tick.owner, now().plus(schedule.lease()));
        if (!extended) {
            log.info("lease를 잃어 주기를 끝낸다: owner={}", tick.owner);
        }
        return extended;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 주기 한 번의 누계. */
    private static final class Tick {

        private final String owner;
        private int daysAttempted;
        private int jobsStarted;

        private Tick(String owner) {
            this.owner = owner;
        }
    }
}
