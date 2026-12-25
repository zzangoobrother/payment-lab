package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ImportFileRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 기대하는 원천 파일이 도착했는지 본다(설계 5.7 원천 도착). */
@Component
@Order(4)
public class SourceArrivalReconciler implements StageReconciler {

    private static final String REF_PREFIX = "FILE";
    /** 결제사마다 날마다 와야 하는 파일. 입금은 없는 날이 정상일 수 있어 기대하지 않는다(설계 5.8). */
    private static final List<SourceType> EXPECTED_TYPES =
            List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS, SourceType.PAYOUTS);

    private final Set<String> settlementProviders;
    private final ImportFileRepository files;
    private final ReconciliationIssueRepository issues;
    private final IssueRecorder recorder;
    private final SettlementProperties properties;

    public SourceArrivalReconciler(Set<String> settlementProviders, ImportFileRepository files,
            ReconciliationIssueRepository issues, IssueRecorder recorder, SettlementProperties properties) {
        this.settlementProviders = settlementProviders;
        this.files = files;
        this.issues = issues;
        this.recorder = recorder;
        this.properties = properties;
    }

    /** 기대하는 파일 하나. */
    private record ExpectedFile(SourceType type, String provider, LocalDate businessDate) {
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        expectedFiles(scope.businessDate()).forEach(file -> evaluate(file, scope));
    }

    /** 설정된 결제사의 D 파일과, 열렸거나 수동 종결한 이슈가 가리키는 파일(설정에서 빠진 결제사도 포함). */
    private Set<ExpectedFile> expectedFiles(LocalDate businessDate) {
        Set<ExpectedFile> expected = new LinkedHashSet<>();
        for (String provider : settlementProviders) {
            for (SourceType type : EXPECTED_TYPES) {
                expected.add(new ExpectedFile(type, provider, businessDate));
            }
        }
        issues.findReevaluatedExcluding(IssueType.SOURCE_CONFLICT).stream()
                .filter(issue -> issue.issueType() == IssueType.SOURCE_FILE_MISSING)
                .forEach(issue -> {
                    List<String> parts = SourceRef.parts(issue.sourceRef());
                    expected.add(new ExpectedFile(SourceType.valueOf(parts.get(1)), parts.get(2),
                            LocalDate.parse(parts.get(3))));
                });
        return expected;
    }

    private void evaluate(ExpectedFile file, ReconcileScope scope) {
        Verdict verdict = files.findFirstLoadedId(file.type(), file.provider(), file.businessDate())
                .<Verdict>map(id -> new Verdict.Clear(SourceRef.of("IMPORT_FILE", id)))
                .orElseGet(() -> missing(file, scope.today()));
        recorder.apply(stageOf(file.type()),
                SourceRef.of(REF_PREFIX, file.type().name(), file.provider(), file.businessDate()),
                Map.of(IssueType.SOURCE_FILE_MISSING, verdict), file.businessDate(), scope.run());
    }

    private Verdict.Raise missing(ExpectedFile file, LocalDate today) {
        IssueStatus status = today.isAfter(file.businessDate().plusDays(properties.pendingDueDays()))
                ? IssueStatus.OPEN
                : IssueStatus.WAITING;
        return new Verdict.Raise(status, null, null, null, file.provider(), null);
    }

    private static IssueStage stageOf(SourceType type) {
        return switch (type) {
            case TRANSACTIONS -> IssueStage.AUTHORIZATION;
            case ACQUISITIONS -> IssueStage.ACQUISITION;
            case PAYOUTS, DEPOSITS -> IssueStage.DEPOSIT;
        };
    }
}
