package com.paymentlab.settlement.domain;

import static com.paymentlab.settlement.domain.AcquisitionRequestStatus.ACCEPTED;
import static com.paymentlab.settlement.domain.AcquisitionRequestStatus.CREATED;
import static com.paymentlab.settlement.domain.AcquisitionRequestStatus.NETTED;
import static com.paymentlab.settlement.domain.AcquisitionRequestStatus.REJECTED;
import static com.paymentlab.settlement.domain.AcquisitionRequestStatus.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class AcquisitionRequestTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final Instant T0 = Instant.parse("2026-12-16T01:00:00.123456789Z");
    private static final Instant T1 = T0.plusSeconds(1);
    private static final Instant T2 = T0.plusSeconds(2);

    private static AcquisitionRequest create(AcquisitionRequestStatus initial) {
        CardEntry entry = new CardEntry(7, 3, 2, "AUTHORIZE", Money.won(1_000), "A", "ext-1", "ext-1", T0, T0);
        return AcquisitionRequest.create(entry, AcquisitionKind.PURCHASE, initial, "M001", DAY, T0);
    }

    /** 전송 한 번 뒤 주어진 결과를 반영한 청구. */
    private static AcquisitionRequest submitted(AcquisitionRequestStatus result) {
        AcquisitionRequest request = create(CREATED);
        request.markSubmitting(T0);
        if (result != CREATED) {
            request.applyResult(result, result == REJECTED ? "LIMIT" : null, T0);
        }
        return request;
    }

    @Test
    void createDerivesFieldsFromEntry() {
        AcquisitionRequest request = create(CREATED);

        assertThat(request.requestId()).isEqualTo("ACQ-7");
        assertThat(request.paymentEntryId()).isEqualTo(7);
        assertThat(request.kind()).isEqualTo(AcquisitionKind.PURCHASE);
        assertThat(request.provider()).isEqualTo("A");
        assertThat(request.merchantId()).isEqualTo("M001");
        assertThat(request.amount()).isEqualTo(Money.won(1_000));
        assertThat(request.businessDate()).isEqualTo(DAY);
        assertThat(request.submitCount()).isZero();
        assertThat(request.submittedAt()).isNull();
        assertThat(request.createdAt()).isEqualTo(Instant.parse("2026-12-16T01:00:00.123456Z"));
        assertThat(request.updatedAt()).isEqualTo(request.createdAt());
    }

    @Test
    void createAcceptsOnlyCreatedOrNetted() {
        assertThat(create(NETTED).status()).isEqualTo(NETTED);
        for (AcquisitionRequestStatus initial : new AcquisitionRequestStatus[] {UNKNOWN, ACCEPTED, REJECTED}) {
            assertThatThrownBy(() -> create(initial)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void netIsAllowedOnlyWhenNeverSubmitted() {
        AcquisitionRequest unsent = create(CREATED);
        assertThat(unsent.isUnsent()).isTrue();
        assertThat(unsent.isSent()).isFalse();
        unsent.net(T1);
        assertThat(unsent.status()).isEqualTo(NETTED);
        assertThat(unsent.isUnsent()).isFalse();
        assertThat(unsent.isSent()).isFalse();

        for (AcquisitionRequestStatus result : new AcquisitionRequestStatus[] {CREATED, UNKNOWN, ACCEPTED, REJECTED}) {
            AcquisitionRequest sent = submitted(result);
            assertThat(sent.isUnsent()).as(result.name()).isFalse();
            assertThat(sent.isSent()).as(result.name()).isEqualTo(result != REJECTED);
            assertThatThrownBy(() -> sent.net(T1)).as(result.name()).isInstanceOf(IllegalStateException.class);
            assertThat(sent.status()).isEqualTo(result);
        }
        assertThatThrownBy(() -> create(NETTED).net(T1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void applyResultDoesNotOverwriteFinalStates() {
        for (AcquisitionRequest request : new AcquisitionRequest[] {
                submitted(ACCEPTED), submitted(REJECTED), create(NETTED)}) {
            AcquisitionRequestStatus before = request.status();
            String code = request.rejectCode();
            Instant updatedAt = request.updatedAt();

            assertThat(request.applyResult(REJECTED, "OTHER", T2)).as(before.name()).isFalse();
            assertThat(request.applyResult(ACCEPTED, null, T2)).as(before.name()).isFalse();

            assertThat(request.status()).isEqualTo(before);
            assertThat(request.rejectCode()).isEqualTo(code);
            assertThat(request.updatedAt()).isEqualTo(updatedAt);
        }
    }

    @Test
    void unknownResultAfterAcceptedIsIgnored() {
        AcquisitionRequest request = submitted(UNKNOWN);

        assertThat(request.applyResult(ACCEPTED, null, T1)).isTrue();
        assertThat(request.applyResult(UNKNOWN, null, T2)).isFalse();

        assertThat(request.status()).isEqualTo(ACCEPTED);
    }

    @Test
    void applyResultRejectsNonResponseStatuses() {
        for (AcquisitionRequestStatus result : new AcquisitionRequestStatus[] {CREATED, NETTED}) {
            AcquisitionRequest request = submitted(CREATED);

            assertThatThrownBy(() -> request.applyResult(result, null, T1)).as(result.name())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(request.status()).isEqualTo(CREATED);
        }
    }

    @Test
    void everyTransitionTouchesUpdatedAt() {
        AcquisitionRequest netted = create(CREATED);
        netted.net(T1.plusNanos(789));
        assertThat(netted.updatedAt()).isEqualTo(Instant.parse("2026-12-16T01:00:01.123457Z"));

        AcquisitionRequest request = create(CREATED);
        request.markSubmitting(T1);
        assertThat(request.submitCount()).isEqualTo(1);
        assertThat(request.submittedAt()).isEqualTo(Instant.parse("2026-12-16T01:00:01.123456Z"));
        assertThat(request.updatedAt()).isEqualTo(request.submittedAt());
        assertThat(request.applyResult(REJECTED, "LIMIT", T2)).isTrue();
        assertThat(request.rejectCode()).isEqualTo("LIMIT");
        assertThat(request.updatedAt()).isEqualTo(Instant.parse("2026-12-16T01:00:02.123456Z"));
        assertThat(request.createdAt()).isEqualTo(Instant.parse("2026-12-16T01:00:00.123456Z"));
    }
}
