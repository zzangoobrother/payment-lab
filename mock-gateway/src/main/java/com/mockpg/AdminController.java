package com.mockpg;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class AdminController {

    public record Stats(long authorizeCalls, long approvedCount, long inquireCalls, long cancelCalls,
            long canceledCount, long cancelInquireCalls) {
    }

    private final AuthorizationStore store;
    private final CancellationStore cancellationStore;

    public AdminController(AuthorizationStore store, CancellationStore cancellationStore) {
        this.store = store;
        this.cancellationStore = cancellationStore;
    }

    @GetMapping("/stats")
    public Stats stats() {
        // authorize/inquire 호출 수는 메모리 카운터라 재시작하면 0부터 다시 세고, approvedCount는 DB에서 읽는다
        return new Stats(store.authorizeCalls(), store.approvedCount(), store.inquireCalls(),
                cancellationStore.cancelCalls(), cancellationStore.canceledCount(),
                cancellationStore.cancelInquireCalls());
    }
}
