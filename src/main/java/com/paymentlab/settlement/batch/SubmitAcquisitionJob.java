package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.AcquisitionRequestCreator;
import com.paymentlab.settlement.application.AcquisitionSubmitter;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 매입 청구 작업(SUBMIT_ACQUISITION). 청구를 만든 뒤 그 영업일까지의 미확정 청구를 한 번씩 보낸다.
 * 스케줄 없이 호출될 때만 돈다. UNKNOWN이 남아도 작업은 성공이며 다음 실행이 다시 보낸다.
 */
@Component
public class SubmitAcquisitionJob {

    private final SettlementJobRunner runner;
    private final AcquisitionRequestCreator creator;
    private final AcquisitionSubmitter submitter;
    private final AcquisitionRequestRepository requests;

    public SubmitAcquisitionJob(SettlementJobRunner runner, AcquisitionRequestCreator creator,
            AcquisitionSubmitter submitter, AcquisitionRequestRepository requests) {
        this.runner = runner;
        this.creator = creator;
        this.submitter = submitter;
        this.requests = requests;
    }

    public JobRunSummary run(LocalDate businessDate, String provider, String triggeredBy, String reason) {
        JobRequest request = new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, provider, triggeredBy, reason);
        return runner.run(request, run -> {
            creator.create(provider, businessDate, run);
            // 해당 건이 없어도 요약에 0으로 남긴다
            for (String key : List.of("accepted", "rejected", "unknown")) {
                run.counters().add(key, 0);
            }
            for (long requestRowId : requests.findSubmittableIds(provider, businessDate)) {
                submitter.submitOne(requestRowId, run);
            }
        });
    }
}
