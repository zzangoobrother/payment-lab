package com.paymentlab.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 결제 앱과 주문 서비스 사이의 전달 서버. 결제 앱은 주문 서비스 컨테이너보다 먼저 떠야 해서, 주소는 이 서버로
 * 정해 두고 대상만 나중에 정하거나 바꾼다. 대상이 없거나 대상에 닿지 못하면 응답 없이 연결을 끊는다.
 * 본문은 바이트 그대로 전달한다.
 */
public final class OrderServiceRelay implements AutoCloseable {

    /** 전달을 마친 요청 하나. status는 주문 서비스가 답한 코드다. */
    public record Forwarded(String body, int status) {
    }

    /** 붙잡은 응답. forwarded가 열리면 주문 서비스는 이미 답했고, release를 열면 그 답을 돌려준다. */
    public record Held(CountDownLatch forwarded, CountDownLatch release) {
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "order-service-relay");
        thread.setDaemon(true);
        return thread;
    });
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Forwarded> forwarded = new CopyOnWriteArrayList<>();
    private final AtomicBoolean dropNext = new AtomicBoolean();
    private final AtomicReference<Held> holdNext = new AtomicReference<>();
    private volatile String target;

    public OrderServiceRelay() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public String url() {
        InetSocketAddress address = server.getAddress();
        String host = address.getAddress().getHostAddress();
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + address.getPort();
    }

    /** @param url 주문 서비스 주소. null이면 연결을 끊는다 */
    public void target(String url) {
        this.target = url;
    }

    /** 다음 요청은 주문 서비스에 전달한 뒤 응답을 버린다. */
    public void dropNextResponse() {
        dropNext.set(true);
    }

    /** 다음 요청은 주문 서비스에 전달한 뒤 응답을 붙잡는다. */
    public Held holdNextResponse() {
        Held held = new Held(new CountDownLatch(1), new CountDownLatch(1));
        holdNext.set(held);
        return held;
    }

    public List<Forwarded> forwarded() {
        return List.copyOf(forwarded);
    }

    public void reset() {
        forwarded.clear();
        dropNext.set(false);
        Held held = holdNext.getAndSet(null);
        if (held != null) {
            held.release().countDown();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String url = target;
            if (url == null) {
                return;
            }
            HttpRequest.Builder request = HttpRequest
                    .newBuilder(URI.create(url + exchange.getRequestURI().getRawPath()))
                    .timeout(TIMEOUT)
                    .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
            for (String header : List.of("Content-Type", "X-Service-Token")) {
                for (String value : exchange.getRequestHeaders().getOrDefault(header, List.of())) {
                    request.header(header, value);
                }
            }
            Held held = holdNext.getAndSet(null);
            boolean drop = dropNext.getAndSet(false);
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            forwarded.add(new Forwarded(new String(body, StandardCharsets.UTF_8),
                    response.statusCode()));
            if (held != null) {
                held.forwarded().countDown();
                held.release().await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            }
            if (drop) {
                return;
            }
            response.headers().firstValue("Content-Type")
                    .ifPresent(value -> exchange.getResponseHeaders().set("Content-Type", value));
            byte[] answer = response.body();
            exchange.sendResponseHeaders(response.statusCode(), answer.length == 0 ? -1 : answer.length);
            if (answer.length > 0) {
                exchange.getResponseBody().write(answer);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
        client.close();
    }
}
