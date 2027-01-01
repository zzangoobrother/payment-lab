import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 결제 앱과 주문 서비스 사이에 두는 프록시. 주문 서비스의 답을 붙들었다가 돌려주고, 이벤트마다 시각을 남긴다.
 * 측정 도구만 쓴다. 실행: java OrderProxy.java <포트> <주문 서비스 URL> <응답 지연 ms> <기록 파일>
 * <p>
 * 기록은 한 줄에 JSON 하나이고 값이 생길 때마다 바로 쓴다. 요청 번호(request)가 같은 줄이 한 요청이다.
 * receivedAt(본문을 다 읽음), answeredAt과 status(주문 서비스의 답), returnedAt(앱에 돌려주려 한 뒤)이며
 * 시각은 에포크 마이크로초다.
 */
public class OrderProxy {

    private static final Pattern EVENT_ID = Pattern.compile("\"eventId\"\\s*:\\s*\"([A-Za-z0-9_-]{1,64})\"");
    private static final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final AtomicLong requests = new AtomicLong();
    private static String upstream;
    private static long delayMillis;
    private static OutputStream log;

    public static void main(String[] args) throws IOException {
        upstream = args[1];
        delayMillis = Long.parseLong(args[2]);
        // 버퍼를 두지 않아 프로세스를 죽여도 쓴 줄은 남는다
        log = new FileOutputStream(args[3], true);
        // 켜지 않으면 keep-alive 연결에서 응답이 40ms씩 늦어질 수 있다
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", OrderProxy::forward);
        server.start();
        System.out.println("listening " + server.getAddress().getPort());
        System.out.flush();
    }

    private static long micros() {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
    }

    private static synchronized void record(long request, String eventId, String values) throws IOException {
        log.write(("{\"request\":" + request + ",\"eventId\":\"" + eventId + "\"," + values + "}\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void forward(HttpExchange exchange) throws IOException {
        try {
            byte[] body = exchange.getRequestBody().readAllBytes();
            long received = micros();
            Matcher matcher = EVENT_ID.matcher(new String(body, StandardCharsets.UTF_8));
            String eventId = matcher.find() ? matcher.group(1) : "";
            long request = requests.incrementAndGet();
            record(request, eventId, "\"receivedAt\":" + received);

            HttpRequest.Builder forwarded = HttpRequest.newBuilder(URI.create(upstream + exchange.getRequestURI()))
                    .method(exchange.getRequestMethod(), body.length == 0
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            for (String header : new String[] {"Content-Type", "X-Service-Token"}) {
                String value = exchange.getRequestHeaders().getFirst(header);
                if (value != null) {
                    forwarded.header(header, value);
                }
            }
            HttpResponse<byte[]> response = client.send(forwarded.build(), HttpResponse.BodyHandlers.ofByteArray());
            record(request, eventId, "\"answeredAt\":" + micros() + ",\"status\":" + response.statusCode());

            Thread.sleep(delayMillis);
            try {
                response.headers().firstValue("Content-Type")
                        .ifPresent(type -> exchange.getResponseHeaders().set("Content-Type", type));
                byte[] answer = response.body();
                exchange.sendResponseHeaders(response.statusCode(), answer.length == 0 ? -1 : answer.length);
                if (answer.length > 0) {
                    exchange.getResponseBody().write(answer);
                }
            } finally {
                // 앱이 죽어 전하지 못해도 돌려주려 한 시각은 남긴다
                record(request, eventId, "\"returnedAt\":" + micros());
                exchange.close();
            }
        } catch (IOException e) {
            // 주문 서비스와의 통신 오류는 응답 없이 연결을 닫아 앱에도 통신 오류로 보이게 한다
            exchange.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.close();
        }
    }
}
