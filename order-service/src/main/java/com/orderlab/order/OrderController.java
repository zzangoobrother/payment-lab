package com.orderlab.order;

import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/v1/orders/{channel}/{orderRef}")
class OrderController {

    /** 품목 100개를 모두 유니코드 이스케이프로 보내도 남는 크기. 넘으면 거절한다. */
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private static final Pattern ORDER_REF = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final OrderService orders;
    private final JsonMapper jsonMapper;

    OrderController(OrderService orders, JsonMapper jsonMapper) {
        this.orders = orders;
        this.jsonMapper = jsonMapper;
    }

    /** 본문은 원본 바이트로 읽어 한곳에서 검증한다. */
    @PutMapping
    ResponseEntity<OrderView> place(@PathVariable("channel") String channel, @PathVariable("orderRef") String orderRef,
            HttpServletRequest request) throws IOException {
        Channel parsedChannel = channelOf(channel, orderRef);
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES || !isJson(request.getContentType())) {
            throw invalid();
        }
        OrderService.PlaceResult result = orders.place(parsedChannel, orderRef,
                OrderContent.parse(body, jsonMapper));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.order());
    }

    @GetMapping
    OrderView get(@PathVariable("channel") String channel, @PathVariable("orderRef") String orderRef) {
        return orders.find(channelOf(channel, orderRef), orderRef)
                .orElseThrow(() -> new ProblemException(Problems.Code.ORDER_NOT_FOUND));
    }

    private static Channel channelOf(String channel, String orderRef) {
        if (!ORDER_REF.matcher(orderRef).matches()) {
            throw invalid();
        }
        for (Channel candidate : Channel.values()) {
            if (candidate.name().equals(channel)) {
                return candidate;
            }
        }
        throw invalid();
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }

    private static ProblemException invalid() {
        return new ProblemException(Problems.Code.INVALID_REQUEST);
    }
}
