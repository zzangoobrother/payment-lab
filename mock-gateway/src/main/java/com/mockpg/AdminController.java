package com.mockpg;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class AdminController {

    public record Stats(long authorizeCalls, long approvedCount, long inquireCalls) {
    }

    private final AuthorizationStore store;

    public AdminController(AuthorizationStore store) {
        this.store = store;
    }

    @GetMapping("/stats")
    public Stats stats() {
        // authorize/inquire 호출 수는 메모리 카운터라 재시작하면 0부터 다시 세고, approvedCount는 DB에서 읽는다
        return new Stats(store.authorizeCalls(), store.approvedCount(), store.inquireCalls());
    }
}
