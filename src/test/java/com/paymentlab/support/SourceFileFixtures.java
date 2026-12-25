package com.paymentlab.support;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.SourceType;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 원천 파일 시나리오 지원. 원본 바이트를 건드리지 않고 "설정이 달랐을 때 거부됐던 파일"과 "규칙이 바뀌어 다시 읽을
 * 수 없는 중단 파일"을 만든다. 테스트 클래스가 {@code @MockitoSpyBean SourceFileParser}를 두고 넘긴다.
 */
public final class SourceFileFixtures {

    private SourceFileFixtures() {
    }

    /** 그 종류·출처·영업일의 파싱만 거부한다. 나머지는 실제 파서를 탄다. */
    public static void rejectWhen(SourceFileParser spy, SourceType type, String source, LocalDate businessDate,
            RejectReason reason) {
        doThrow(new SourceFileRejectedException(reason)).when(spy)
                .parse(eq(type), eq(source), eq(businessDate), any());
    }

    /** 그 바이트와 같은 내용의 파싱만 거부한다. */
    public static void rejectContent(SourceFileParser spy, byte[] content, RejectReason reason) {
        byte[] expected = content.clone();
        doThrow(new SourceFileRejectedException(reason)).when(spy)
                .parse(any(), any(), any(), argThat((byte[] actual) -> Arrays.equals(expected, actual)));
    }

    /** 설정을 고친 것에 해당한다. */
    public static void acceptAgain(SourceFileParser spy) {
        Mockito.reset(spy);
    }

    /** 원본(content)을 뺀 파일 행. */
    public static Map<String, Object> row(JdbcTemplate jdbc, long importFileId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM import_file WHERE id = ?", importFileId);
        row.remove("content");
        return row;
    }

    public static byte[] content(JdbcTemplate jdbc, long importFileId) {
        return jdbc.queryForObject("SELECT content FROM import_file WHERE id = ?", byte[].class, importFileId);
    }

    /** 그 파일이 넣은 네 종류 원천 레코드의 수. */
    public static long recordCount(JdbcTemplate jdbc, long importFileId) {
        return jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM provider_transaction_record WHERE import_file_id = ?)
                     + (SELECT COUNT(*) FROM acquisition_record WHERE import_file_id = ?)
                     + (SELECT COUNT(*) FROM payout_record WHERE import_file_id = ?)
                     + (SELECT COUNT(*) FROM deposit_record WHERE import_file_id = ?)""",
                Long.class, importFileId, importFileId, importFileId, importFileId);
    }
}
