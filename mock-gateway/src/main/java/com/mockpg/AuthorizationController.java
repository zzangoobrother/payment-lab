package com.mockpg;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/authorizations")
public class AuthorizationController {

    private static final Pattern DELAY_TOKEN = Pattern.compile("mock-delay-(\\d+)");

    public record AuthorizationRequest(String requestId, long amount, String authToken) {
        @Override
        public String toString() {
            return "AuthorizationRequest[requestId=%s, amount=%d, authToken=****]".formatted(requestId, amount);
        }
    }

    private final AuthorizationStore store;

    public AuthorizationController(AuthorizationStore store) {
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<AuthorizationStore.Result> authorize(@RequestBody AuthorizationRequest request)
            throws InterruptedException {
        if (request.requestId() == null || request.requestId().isBlank() || request.amount() <= 0) {
            return ResponseEntity.badRequest().build();
        }
        // 승인 결과를 먼저 저장한 뒤 지연시켜, 승인 후 응답 유실 상황을 재현한다
        AuthorizationStore.Result result = store.authorize(request.requestId(), request.amount(), request.authToken());
        sleepIfDelayToken(request.authToken());
        return ResponseEntity.ok(result);
    }

    private void sleepIfDelayToken(String authToken) throws InterruptedException {
        if (authToken == null) {
            return;
        }
        Matcher matcher = DELAY_TOKEN.matcher(authToken);
        if (matcher.matches()) {
            Thread.sleep(Long.parseLong(matcher.group(1)));
        }
    }

    @ExceptionHandler(AuthorizationStore.RequestIdConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "REQUEST_ID_CONFLICT"));
    }
}
