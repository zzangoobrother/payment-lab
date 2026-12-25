package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.PointReservationReader;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 내부 데이터만으로 하는 점검(설계 5.7 내부 점검). 영업일과 무관하게 현재 상태 전체를 본다. */
@Component
@Order(5)
public class InternalCheckReconciler implements StageReconciler {

    private final PointReservationReader reservations;
    private final ReconciliationIssueRepository issues;
    private final IssueRecorder recorder;

    public InternalCheckReconciler(PointReservationReader reservations, ReconciliationIssueRepository issues,
            IssueRecorder recorder) {
        this.reservations = reservations;
        this.issues = issues;
        this.recorder = recorder;
    }

    @Override
    public void reconcile(ReconcileTargets targets, ReconcileScope scope) {
        Set<String> orphanRefs = new LinkedHashSet<>();
        for (PointReservationReader.Orphan orphan : reservations.findOrphans()) {
            String ref = SourceRef.of("RESERVATION", orphan.reservationId());
            orphanRefs.add(ref);
            apply(ref, new Verdict.Raise(IssueStatus.OPEN, null, null, null, null, orphan.paymentId()), scope);
        }
        issues.findReevaluatedExcluding(IssueType.SOURCE_CONFLICT).stream()
                .filter(issue -> issue.issueType() == IssueType.ORPHAN_POINT_RESERVATION)
                .map(ReconciliationIssue::sourceRef)
                .filter(ref -> !orphanRefs.contains(ref))
                // 더는 이상 예약이 아니게 된 그 예약이 해소 근거다. ref가 RESERVATION:{id} 형식이다
                .forEach(ref -> apply(ref, new Verdict.Clear(ref), scope));
    }

    private void apply(String sourceRef, Verdict verdict, ReconcileScope scope) {
        recorder.apply(IssueStage.INTERNAL, sourceRef, Map.of(IssueType.ORPHAN_POINT_RESERVATION, verdict),
                scope.businessDate(), scope.run());
    }
}
