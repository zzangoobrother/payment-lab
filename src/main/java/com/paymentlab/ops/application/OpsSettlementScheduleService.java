package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.DayPlan;
import com.paymentlab.settlement.application.DayPlanner;
import com.paymentlab.settlement.domain.ScheduleDay;
import com.paymentlab.settlement.domain.ScheduleDayStatus;
import com.paymentlab.settlement.infrastructure.ScheduleDayRepository;
import java.time.LocalDate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 일별 체인의 영업일 조회(4d 설계 5.9). 스케줄이 꺼져 있어도 되며 아무것도 쓰지 않는다. */
@Service
public class OpsSettlementScheduleService {

    private final ScheduleDayRepository days;
    private final DayPlanner planner;

    public OpsSettlementScheduleService(ScheduleDayRepository days, DayPlanner planner) {
        this.days = days;
        this.planner = planner;
    }

    /** 조건은 모두 선택이다. from과 to는 양끝을 포함한다. */
    @Transactional(readOnly = true)
    public ScheduleDayPage days(String status, String from, String to, int page, int size) {
        ScheduleDayStatus dayStatus = status == null
                ? null : OpsSettlementService.parseName(ScheduleDayStatus.class, status);
        LocalDate fromDate = from == null ? null : OpsSettlementService.parseDate(from);
        LocalDate toDate = to == null ? null : OpsSettlementService.parseDate(to);
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        Page<ScheduleDay> result = days.search(dayStatus, fromDate, toDate, PageRequest.of(page, size));
        return new ScheduleDayPage(result.getContent().stream().map(OpsSettlementScheduleService::toView).toList(),
                page, size, result.getTotalElements());
    }

    /** 주기와 같은 판정 코드를 쓴다. 영업일 행과 판정을 한 스냅샷에서 읽는다. */
    @Transactional(readOnly = true)
    public ScheduleDayDetailView day(String businessDate) {
        LocalDate date = OpsSettlementService.parseDate(businessDate);
        ScheduleDay day = days.findById(date)
                .orElseThrow(() -> new OpsException(OpsErrorCode.SCHEDULE_DAY_NOT_FOUND));
        DayPlan plan = planner.plan(date);
        return new ScheduleDayDetailView(toView(day), plan.submitDeadline(), plan.submitDeadlinePassed(),
                plan.providers().entrySet().stream()
                        .map(entry -> new ScheduleDayDetailView.ProviderSteps(entry.getKey(), entry.getValue()
                                .stream()
                                .map(step -> new ScheduleDayDetailView.Step(step.step().name(), step.state().name(),
                                        step.cause()))
                                .toList()))
                        .toList(),
                plan.unmet().stream().map(Enum::name).toList(), plan.prepared(), plan.candidates(), plan.included(),
                plan.candidates() - plan.included(), plan.pendingAdjustments());
    }

    private static ScheduleDayView toView(ScheduleDay day) {
        return new ScheduleDayView(day.businessDate(), day.status().name(), day.attempts(), day.nextAttemptAt(),
                day.lastAttemptAt(), day.lastDetail(), day.openedAt(), day.finishedAt());
    }
}
