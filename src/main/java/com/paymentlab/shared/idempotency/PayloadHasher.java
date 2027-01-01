package com.paymentlab.shared.idempotency;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.shared.Channel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 멱등 키 재사용 여부를 판별하기 위한 요청 본문 해시.
 * 인증 토큰은 재시도마다 달라질 수 있으므로 해시 대상이 아니다.
 */
public final class PayloadHasher {

    private static final String DEFAULT_CARD_GROUP = "GENERAL";

    private PayloadHasher() {
    }

    /** 정규화 문자열(예: {@code O-1001|ONLINE|CARD:80000})의 SHA-256 소문자 hex. Leg 순서와 무관하다. cardGroup이 GENERAL이 아니면 끝에 {@code |CG:<cardGroup>}이 붙는다. */
    public static String hash(String orderRef, Channel channel, List<LegSpec> legs, String cardGroup) {
        String legPart = legs.stream()
                .sorted(Comparator.comparing(leg -> leg.method().name()))
                .map(leg -> leg.method().name() + ":" + leg.amount().value())
                .collect(Collectors.joining(","));
        String canonical = orderRef + "|" + channel + "|" + legPart;
        // GENERAL은 2c 이전과 같은 문자열을 써서 기존 멱등 행과 호환된다
        if (!DEFAULT_CARD_GROUP.equals(cardGroup)) {
            canonical += "|CG:" + cardGroup;
        }
        return sha256Hex(canonical);
    }

    /** 본문이 없는 취소 요청은 대상 결제 ID만 정규화해 해시한다(예: {@code CANCEL|1001}). */
    public static String hashCancel(long paymentId) {
        return sha256Hex("CANCEL|" + paymentId);
    }

    /**
     * 품목을 고른 취소의 해시. itemRefs가 null이면 {@link #hashCancel(long)}과 같다. 아니면 UTF-8 바이트 순으로
     * 정렬한 품목마다 바이트 길이를 붙여, 구분 문자가 든 품목이 있어도 다른 목록이 같은 문자열이 되지 않게 한다.
     */
    public static String hashCancel(long paymentId, List<String> itemRefs) {
        if (itemRefs == null) {
            return hashCancel(paymentId);
        }
        String items = itemRefs.stream()
                .map(itemRef -> itemRef.getBytes(StandardCharsets.UTF_8))
                .sorted(Arrays::compareUnsigned)
                .map(bytes -> "|" + bytes.length + ":" + new String(bytes, StandardCharsets.UTF_8))
                .collect(Collectors.joining());
        return sha256Hex("CANCEL|" + paymentId + "|ITEMS" + items);
    }

    private static String sha256Hex(String canonical) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", e);
        }
    }
}
