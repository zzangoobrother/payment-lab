package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.FeePolicyRegistrar;
import com.paymentlab.settlement.application.JobMode;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.ReconcileScope;
import com.paymentlab.settlement.application.ReconcileTargets;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.StageReconciler;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.FeePolicyReader;
import com.paymentlab.settlement.infrastructure.FeePolicyReader.PendingVersion;
import com.paymentlab.settlement.infrastructure.ImportFileRepository;
import com.paymentlab.settlement.infrastructure.ReconcileTargetReader;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 대사 작업(RECONCILE). 평가할 단위를 모아 단계별 재조정기를 순서대로 돌린다. 중간에 실패하면 이미 커밋한
 * 이슈는 남고, 파일과 수수료 정책 버전은 반영됐다고 표시하지 않아 다음 대사가 다시 본다(설계 5.8).
 */
@Component
public class ReconcileJob {

    private static final String SCOPE = "*";

    private final SettlementJobRunner runner;
    private final SettlementJobRunRepository runs;
    private final ReconcileTargetReader targetReader;
    private final List<StageReconciler> reconcilers;
    private final ImportFileRepository files;
    private final FeePolicyReader feePolicies;
    private final FeePolicyRegistrar registrar;
    private final BusinessCalendar calendar;
    private final Clock clock;

    public ReconcileJob(SettlementJobRunner runner, SettlementJobRunRepository runs,
            ReconcileTargetReader targetReader, List<StageReconciler> reconcilers, ImportFileRepository files,
            FeePolicyReader feePolicies, FeePolicyRegistrar registrar, BusinessCalendar calendar, Clock clock) {
        this.runner = runner;
        this.runs = runs;
        this.targetReader = targetReader;
        this.reconcilers = reconcilers;
        this.files = files;
        this.feePolicies = feePolicies;
        this.registrar = registrar;
        this.calendar = calendar;
        this.clock = clock;
    }

    public JobRunSummary run(LocalDate businessDate, String triggeredBy, String reason) {
        return run(businessDate, triggeredBy, reason, JobMode.SYNC);
    }

    public JobRunSummary run(LocalDate businessDate, String triggeredBy, String reason, JobMode mode) {
        JobRequest request = new JobRequest(JobType.RECONCILE, businessDate, SCOPE, triggeredBy, reason);
        List<Long> reflectedFileIds = new ArrayList<>();
        List<String> reflectedVersions = new ArrayList<>();
        return runner.run(request, mode, () -> { }, run -> {
            // 여기서 본 버전만 표시한다. 이 뒤에 등록한 버전은 다음 대사가 다시 본다
            List<PendingVersion> pending = feePolicies.unreconciled();
            pending.forEach(version -> reflectedVersions.add(version.version()));
            LocalDate policyEffectiveFrom = pending.stream().map(PendingVersion::effectiveFrom)
                    .min(Comparator.naturalOrder()).orElse(null);
            Instant lastStart = runs.lastSuccessfulStart(JobType.RECONCILE).orElse(null);
            ReconcileTargets targets = targetReader.collect(businessDate, lastStart, policyEffectiveFrom);
            run.counters().add("authKeys", targets.authKeys().size());
            run.counters().add("entries", targets.entryIds().size());
            run.counters().add("orphans", targets.orphanAcquisitionRecordIds().size());
            run.counters().add("payoutGroups", targets.payoutGroups().size());
            run.counters().add("deposits", targets.depositIds().size());
            run.counters().add("files", targets.importFileIds().size());
            reflectedFileIds.addAll(targets.importFileIds());
            ReconcileScope scope = new ReconcileScope(businessDate, calendar.today(clock), now(), run);
            reconcilers.forEach(reconciler -> reconciler.reconcile(targets, scope));
        }, run -> {
            // 성공 표시와 함께 커밋돼야 하므로 종료 트랜잭션에서 표시한다
            if (!reflectedFileIds.isEmpty()) {
                files.markReconciled(reflectedFileIds, now());
            }
            registrar.markReconciled(reflectedVersions, now());
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
