import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 결제사 앞에 두는 장애 프록시. 측정 도구만 쓴다.
 * 실행: java Proxy.java <포트> <결제사 URL> [느린 응답의 지연 ms]
 */
public class Proxy {

    private enum Mode { pass, drop, slow }

    /** drop으로 받은 요청의 연결을 붙들고 있는 시간. 앱의 응답 제한(2초)보다 훨씬 길면 된다. */
    private static final long HOLD_MILLIS = 120_000;
    private static final double SLOW_RATIO = 0.2;

    private static volatile Mode mode = Mode.pass;
    private static final AtomicLong[] requests = {new AtomicLong(), new AtomicLong(), new AtomicLong()};
    private static final AtomicLong delayed = new AtomicLong();
    private static final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static String upstream;
    private static long slowMillis = 3_000;

    public static void main(String[] args) throws IOException {
        upstream = args[1];
        if (args.length > 2) {
            slowMillis = Long.parseLong(args[2]);
        }
        // 켜지 않으면 keep-alive 연결에서 응답이 40ms씩 늦어질 수 있다
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", Proxy::forward);
        server.createContext("/__mode", Proxy::changeMode);
        server.createContext("/__stats", Proxy::stats);
        server.start();
        System.out.println("listening " + server.getAddress().getPort());
        System.out.flush();
    }

    private static synchronized long switchTo(Mode next) {
        mode = next;
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
    }

    private static void changeMode(HttpExchange exchange) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        if (!"POST".equals(exchange.getRequestMethod()) || query == null || !query.startsWith("name=")) {
            answer(exchange, 400, new byte[0], null);
            return;
        }
        long at = switchTo(Mode.valueOf(query.substring("name=".length())));
        answer(exchange, 200, ("{\"at\":" + at + "}").getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private static void stats(HttpExchange exchange) throws IOException {
        String body = "{\"pass\":{\"requests\":" + requests[0] + "},\"drop\":{\"requests\":" + requests[1]
                + "},\"slow\":{\"requests\":" + requests[2] + ",\"delayed\":" + delayed + "}}";
        answer(exchange, 200, body.getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private static void forward(HttpExchange exchange) throws IOException {
        // 모드는 요청이 들어온 때의 것을 끝까지 쓴다
        Mode arrived = mode;
        requests[arrived.ordinal()].incrementAndGet();
        try {
            byte[] body = exchange.getRequestBody().readAllBytes();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(upstream + exchange.getRequestURI()))
                    .method(exchange.getRequestMethod(), body.length == 0
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType != null) {
                request.header("Content-Type", contentType);
            }
            HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (arrived == Mode.drop) {
                Thread.sleep(HOLD_MILLIS);
                exchange.close();
                return;
            }
            if (arrived == Mode.slow && ThreadLocalRandom.current().nextDouble() < SLOW_RATIO) {
                delayed.incrementAndGet();
                Thread.sleep(slowMillis);
            }
            answer(exchange, response.statusCode(), response.body(),
                    response.headers().firstValue("Content-Type").orElse(null));
        } catch (IOException e) {
            // 결제사와의 통신 오류는 응답 없이 연결을 닫아 앱에도 통신 오류로 보이게 한다
            exchange.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.close();
        }
    }

    private static void answer(HttpExchange exchange, int status, byte[] body, String contentType) throws IOException {
        if (contentType != null) {
            exchange.getResponseHeaders().set("Content-Type", contentType);
        }
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }
}
