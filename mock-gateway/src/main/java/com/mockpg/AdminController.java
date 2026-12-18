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
        return new Stats(store.authorizeCalls(), store.approvedCount(), store.inquireCalls());
    }
}
