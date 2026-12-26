package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.BusinessCalendar;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 일별 체인이 영업일 행을 여는 범위. 일별 체인과, 있어야 할 행이 없는지 보는 지표(5b 설계 5.7)가 같은 계산을 쓴다.
 */
public final class ScheduleWindow {

    private ScheduleWindow() {
    }

    /** 따라잡기 범위의 첫 영업일: max(오늘 - lookbackDays, startDate) */
    public static LocalDate firstDay(Instant now, BusinessCalendar calendar,
            SettlementProperties.Schedule schedule) {
        LocalDate first = calendar.dateOf(now).minusDays(schedule.lookbackDays());
        LocalDate startDate = schedule.startDate();
        return startDate != null && startDate.isAfter(first) ? startDate : first;
    }

    /** 지금 행이 열려 있어야 하는 영업일(오름차순). startDate가 없으면 빈 목록. enabled는 보지 않는다 */
    public static List<LocalDate> dueDays(Instant now, BusinessCalendar calendar,
            SettlementProperties.Schedule schedule) {
        List<LocalDate> due = new ArrayList<>();
        if (schedule.startDate() == null) {
            return due;
        }
        LocalDate today = calendar.dateOf(now);
        for (LocalDate date = firstDay(now, calendar, schedule); date.isBefore(today); date = date.plusDays(1)) {
            if (!calendar.endOf(date).plus(schedule.startDelay()).isAfter(now)) {
                due.add(date);
            }
        }
        return due;
    }
}
