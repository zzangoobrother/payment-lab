package com.paymentlab.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 주문 서비스 흉내. 받은 요청을 기록하고 응답 코드, 지연, 연결 끊기를 지정할 수 있다.
 */
public final class FakeOrderService implements AutoCloseable {

    /** 받은 요청 하나. */
    public record Received(String path, String token, String contentType, String body) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "fake-order-service");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private volatile Duration delay = Duration.ZERO;
    private volatile boolean disconnect;
    private volatile Consumer<Received> onRequest = request -> { };

    public FakeOrderService() {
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

    public List<Received> received() {
        return List.copyOf(received);
    }

    public void respondWith(int status) {
        this.status = status;
    }

    public void delay(Duration delay) {
        this.delay = delay;
    }

    /** 요청을 읽은 뒤 응답 없이 연결을 끊는다. */
    public void disconnect() {
        this.disconnect = true;
    }

    /** 응답하기 전에 서버 스레드에서 부른다. */
    public void onRequest(Consumer<Received> onRequest) {
        this.onRequest = onRequest;
    }

    public void reset() {
        received.clear();
        status = 200;
        delay = Duration.ZERO;
        disconnect = false;
        onRequest = request -> { };
    }

    private void handle(HttpExchange exchange) throws IOException {
        Received request = new Received(exchange.getRequestURI().getRawPath(),
                exchange.getRequestHeaders().getFirst("X-Service-Token"),
                exchange.getRequestHeaders().getFirst("Content-Type"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        received.add(request);
        onRequest.accept(request);
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (disconnect) {
            exchange.close();
            return;
        }
        if (status >= 300 && status < 400) {
            // 따라가면 같은 서버에 요청이 하나 더 기록된다
            exchange.getResponseHeaders().add("Location", url() + "/moved");
        }
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
