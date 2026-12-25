package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.AcquisitionRequestCreator;
import com.paymentlab.settlement.application.AcquisitionSubmitHaltedException;
import com.paymentlab.settlement.application.AcquisitionSubmitter;
import com.paymentlab.settlement.application.JobMode;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.RunContext;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 매입 청구 작업(SUBMIT_ACQUISITION). 청구를 만든 뒤 그 영업일까지의 미확정 청구를 한 번씩 보낸다.
 * 운영 API와 일별 체인이 같은 클래스를 부른다. UNKNOWN이 남아도 작업은 성공이며 다음 실행이 다시 보낸다.
 * 다만 결제사가 연속으로 응답하지 않으면 남은 청구를 보내지 않고 실패로 끝낸다(4d 설계 5.5).
 */
@Component
public class SubmitAcquisitionJob {

    private final SettlementJobRunner runner;
    private final AcquisitionRequestCreator creator;
    private final AcquisitionSubmitter submitter;
    private final AcquisitionRequestRepository requests;
    private final int haltAfterUnresponsive;

    public SubmitAcquisitionJob(SettlementJobRunner runner, AcquisitionRequestCreator creator,
            AcquisitionSubmitter submitter, AcquisitionRequestRepository requests, SettlementProperties properties) {
        this.runner = runner;
        this.creator = creator;
        this.submitter = submitter;
        this.requests = requests;
        this.haltAfterUnresponsive = properties.submit().haltAfterUnresponsive();
    }

    public JobRunSummary run(LocalDate businessDate, String provider, String triggeredBy, String reason) {
        return run(businessDate, provider, triggeredBy, reason, JobMode.SYNC);
    }

    public JobRunSummary run(LocalDate businessDate, String provider, String triggeredBy, String reason,
            JobMode mode) {
        JobRequest request = new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, provider, triggeredBy, reason);
        return runner.run(request, mode, () -> { }, run -> {
            creator.create(provider, businessDate, run);
            // 해당 건이 없어도 요약에 0으로 남긴다
            for (String key : List.of("accepted", "rejected", "unknown")) {
                run.counters().add(key, 0);
            }
            submitAll(provider, businessDate, run);
        }, run -> { });
    }

    /** 건마다 결과와 건수가 커밋되므로 중간에 멈춰도 그때까지의 처리는 남는다. */
    private void submitAll(String provider, LocalDate businessDate, RunContext run) {
        int unresponsive = 0;
        for (long requestRowId : requests.findSubmittableIds(provider, businessDate)) {
            switch (submitter.submitOne(requestRowId, run).delivery()) {
                case NO_RESPONSE -> unresponsive++;
                case RESPONDED -> unresponsive = 0;
                // 보내지 않은 청구는 결제사의 상태를 알려 주지 않는다
                case NOT_SENT -> {
                }
            }
            if (unresponsive >= haltAfterUnresponsive) {
                throw new AcquisitionSubmitHaltedException(provider, unresponsive);
            }
        }
    }
}
