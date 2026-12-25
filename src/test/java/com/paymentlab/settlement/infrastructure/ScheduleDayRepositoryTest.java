package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.ScheduleDay;
import com.paymentlab.settlement.domain.ScheduleDayStatus;
import com.paymentlab.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/** 영업일 행의 조건부 쓰기와 조회(4d 설계 5.2, 5.4). */
class ScheduleDayRepositoryTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final Instant NOW = Instant.parse("2026-12-17T01:00:00.000001Z");
    private static final Instant LATER = NOW.plus(Duration.ofMinutes(5));

    @Autowired
    ScheduleDayRepository days;

    private ScheduleDay day(LocalDate date) {
        return days.findById(date).orElseThrow();
    }

    private Map<String, Object> row(LocalDate date) {
        return jdbcTemplate.queryForMap("SELECT * FROM settlement_schedule_day WHERE business_date = ?", date);
    }

    @Test
    void openingTwiceCreatesOneRow() {
        assertThat(days.openIfAbsent(DAY, NOW)).isEqualTo(1);
        assertThat(days.openIfAbsent(DAY, LATER)).isZero();

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM settlement_schedule_day", Long.class))
                .isEqualTo(1);
        ScheduleDay day = day(DAY);
        assertThat(day.status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day.attempts()).isZero();
        assertThat(day.openedAt()).isEqualTo(NOW);
        assertThat(day.nextAttemptAt()).isEqualTo(NOW);
        assertThat(day.lastAttemptAt()).isNull();
        assertThat(day.lastDetail()).isNull();
        assertThat(day.finishedAt()).isNull();
        assertThat(days.existsById(DAY)).isTrue();
        assertThat(days.existsById(DAY.plusDays(1))).isFalse();
    }

    @Test
    void retryLaterAndLookAgainMoveOnlyTheirColumns() {
        days.openIfAbsent(DAY, NOW);

        assertThat(days.retryLater(DAY, 0, NOW, LATER, "A: ③ 기다림")).isEqualTo(1);
        ScheduleDay retried = day(DAY);
        assertThat(retried.attempts()).isEqualTo(1);
        assertThat(retried.lastAttemptAt()).isEqualTo(NOW);
        assertThat(retried.nextAttemptAt()).isEqualTo(LATER);
        assertThat(retried.lastDetail()).isEqualTo("A: ③ 기다림");

        assertThat(days.lookAgainAt(DAY, 1, LATER, LATER.plusSeconds(60))).isEqualTo(1);
        ScheduleDay looked = day(DAY);
        assertThat(looked.attempts()).isEqualTo(1);
        assertThat(looked.lastAttemptAt()).isEqualTo(LATER);
        assertThat(looked.nextAttemptAt()).isEqualTo(LATER.plusSeconds(60));
        assertThat(looked.lastDetail()).isEqualTo("A: ③ 기다림");
        assertThat(looked.openedAt()).isEqualTo(NOW);
        assertThat(looked.status()).isEqualTo(ScheduleDayStatus.OPEN);
    }

    @Test
    void finishClearsDetailAndExpireKeepsIt() {
        LocalDate expired = DAY.plusDays(1);
        for (LocalDate date : new LocalDate[] {DAY, expired}) {
            days.openIfAbsent(date, NOW);
            days.retryLater(date, 0, NOW, LATER, "실패 요약");
        }

        assertThat(days.finish(DAY, 1, LATER)).isEqualTo(1);
        assertThat(days.expire(expired, LATER)).isEqualTo(1);

        ScheduleDay done = day(DAY);
        assertThat(done.status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(done.finishedAt()).isEqualTo(LATER);
        assertThat(done.lastAttemptAt()).isEqualTo(LATER);
        assertThat(done.lastDetail()).isNull();
        ScheduleDay gone = day(expired);
        assertThat(gone.status()).isEqualTo(ScheduleDayStatus.EXPIRED);
        assertThat(gone.finishedAt()).isEqualTo(LATER);
        assertThat(gone.lastAttemptAt()).isEqualTo(NOW);
        assertThat(gone.lastDetail()).isEqualTo("실패 요약");
    }

    @Test
    void finishedOrExpiredDayIgnoresLaterWrites() {
        LocalDate expired = DAY.plusDays(1);
        days.openIfAbsent(DAY, NOW);
        days.openIfAbsent(expired, NOW);
        days.finish(DAY, 0, NOW);
        days.expire(expired, NOW);

        for (LocalDate date : new LocalDate[] {DAY, expired}) {
            Map<String, Object> before = row(date);

            assertThat(days.retryLater(date, 0, LATER, LATER, "늦은 주기")).isZero();
            assertThat(days.lookAgainAt(date, 0, LATER, LATER)).isZero();
            assertThat(days.expire(date, LATER)).isZero();
            assertThat(days.finish(date, 0, LATER)).isZero();
            assertThat(days.openIfAbsent(date, LATER)).isZero();

            assertThat(row(date)).isEqualTo(before);
        }
    }

    @Test
    void staleAttemptCountIsIgnored() {
        days.openIfAbsent(DAY, NOW);

        assertThat(days.retryLater(DAY, 0, NOW, LATER, "첫째")).isEqualTo(1);
        assertThat(days.retryLater(DAY, 0, LATER, LATER.plusSeconds(60), "둘째")).isZero();
        assertThat(days.lookAgainAt(DAY, 0, LATER, LATER.plusSeconds(60))).isZero();

        ScheduleDay day = day(DAY);
        assertThat(day.attempts()).isEqualTo(1);
        assertThat(day.lastDetail()).isEqualTo("첫째");
        assertThat(day.nextAttemptAt()).isEqualTo(LATER);
    }

    @Test
    void finishWithStaleAttemptCountKeepsTheFailureOfAnotherTick() {
        days.openIfAbsent(DAY, NOW);
        days.retryLater(DAY, 0, NOW, LATER, "다른 주기의 실패");
        Map<String, Object> before = row(DAY);

        assertThat(days.finish(DAY, 0, LATER)).isZero();

        assertThat(row(DAY)).isEqualTo(before);
        ScheduleDay day = day(DAY);
        assertThat(day.status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day.attempts()).isEqualTo(1);
        assertThat(day.lastDetail()).isEqualTo("다른 주기의 실패");
    }

    @Test
    void readsReturnOnlyWhatTheyAskFor() {
        days.openIfAbsent(DAY.plusDays(2), NOW);
        days.openIfAbsent(DAY, NOW);
        days.openIfAbsent(DAY.plusDays(1), LATER);
        days.openIfAbsent(DAY.minusDays(1), NOW);
        days.finish(DAY.minusDays(1), 0, NOW);

        // 다음 시도 시각이 지금과 같으면 대상이고, 끝난 행은 빠진다
        assertThat(days.findDue(NOW)).extracting(ScheduleDay::businessDate).containsExactly(DAY, DAY.plusDays(2));
        assertThat(days.findOpenDatesBefore(DAY.plusDays(2))).containsExactly(DAY, DAY.plusDays(1));
        assertThat(days.search(null, null, null, PageRequest.of(0, 10))).extracting(ScheduleDay::businessDate)
                .containsExactly(DAY.plusDays(2), DAY.plusDays(1), DAY, DAY.minusDays(1));
        assertThat(days.search(ScheduleDayStatus.OPEN, DAY, DAY.plusDays(1), PageRequest.of(0, 10)))
                .extracting(ScheduleDay::businessDate).containsExactly(DAY.plusDays(1), DAY);
        assertThat(days.search(ScheduleDayStatus.DONE, null, null, PageRequest.of(0, 10)).getTotalElements())
                .isEqualTo(1);
    }
}
