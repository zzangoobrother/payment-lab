package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 포인트 원장 항목. 한 번 기록되며 변경되지 않는다. 부호는 DB에 저장하는 delta에만 있다. */
@Entity
@Table(name = "point_ledger")
public class PointLedgerEntry {

    /** 결제 Leg에서 생긴 USE·RESTORE 항목의 ref_type. */
    public static final String PAYMENT_LEG_REF_TYPE = "PAYMENT_LEG";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "member_id", nullable = false)
    private long memberId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private PointLedgerAction action;

    @Column(nullable = false)
    private long delta;

    @Column(name = "ref_type", nullable = false, length = 16)
    private String refType;

    @Column(name = "ref_id", nullable = false, length = 64)
    private String refId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PointLedgerEntry() {
    }

    private PointLedgerEntry(long memberId, PointLedgerAction action, Money amount, String refType, String refId,
            Instant now) {
        long value = Amounts.requirePositive(amount).value();
        this.memberId = memberId;
        this.action = action;
        this.delta = switch (action) {
            case EARN, RESTORE -> value;
            case USE, EXPIRE -> -value;
        };
        this.refType = refType;
        this.refId = refId;
        this.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    public static PointLedgerEntry earn(long memberId, Money amount, String earnRef, Instant now) {
        return new PointLedgerEntry(memberId, PointLedgerAction.EARN, amount, "EARN", earnRef, now);
    }

    public static PointLedgerEntry use(long memberId, Money amount, long legId, Instant now) {
        return new PointLedgerEntry(memberId, PointLedgerAction.USE, amount, PAYMENT_LEG_REF_TYPE,
                Long.toString(legId), now);
    }

    public static PointLedgerEntry restore(long memberId, Money amount, long legId, Instant now) {
        return new PointLedgerEntry(memberId, PointLedgerAction.RESTORE, amount, PAYMENT_LEG_REF_TYPE,
                Long.toString(legId), now);
    }

    /** 복원한 Lot이 이미 만료된 경우의 즉시 만료. */
    public static PointLedgerEntry expireRestored(long memberId, Money amount, long reservationLotId, Instant now) {
        return new PointLedgerEntry(memberId, PointLedgerAction.EXPIRE, amount, "RESTORE_LOT",
                Long.toString(reservationLotId), now);
    }

    public Long id() {
        return id;
    }

    public long memberId() {
        return memberId;
    }

    public PointLedgerAction action() {
        return action;
    }

    public long signedDelta() {
        return delta;
    }

    public String refType() {
        return refType;
    }

    public String refId() {
        return refId;
    }
}
