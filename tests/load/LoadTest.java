import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/**
 * Opens many WebSocket clients and checks that every ball arrives once, in order, quickly.
 * Run (JDK 21, no dependencies): java tests/load/LoadTest.java [baseUrl] [clients] [seconds]
 * Latency = client receive time minus the time the server stored the ball, so run it on the same
 * machine as the stack (or keep the clocks in sync).
 */
public class LoadTest {
    static final Pattern SEQ = Pattern.compile("\"seq\":(\\d+)");
    static final Pattern CREATED = Pattern.compile("\"createdAtMs\":(\\d+)");
    static final Queue<Long> latencies = new ConcurrentLinkedQueue<>();
    static final AtomicLong gaps = new AtomicLong(), duplicates = new AtomicLong();

    static class Client implements WebSocket.Listener {
        final StringBuilder buffer = new StringBuilder();
        volatile long last;
        volatile int received;

        Client(long since) { last = since; }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean complete) {
            buffer.append(data);
            if (complete) { handle(buffer.toString()); buffer.setLength(0); }
            ws.request(1);
            return null;
        }

        void handle(String text) {
            long now = System.currentTimeMillis();
            if (!text.contains("\"type\":\"ball\"")) return; // commentary and chat have no seq
            var seq = SEQ.matcher(text);
            var created = CREATED.matcher(text);
            if (!seq.find() || !created.find()) return;
            long s = Long.parseLong(seq.group(1));
            if (s <= last) { duplicates.incrementAndGet(); return; }
            if (s > last + 1) gaps.addAndGet(s - last - 1);
            last = s;
            received++;
            latencies.add(now - Long.parseLong(created.group(1)));
        }
    }

    static long percentile(long[] sorted, double p) {
        return sorted[Math.max(0, (int) Math.ceil(p / 100 * sorted.length) - 1)];
    }

    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://localhost:8080";
        int clients = args.length > 1 ? Integer.parseInt(args[1]) : 50;
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        var http = HttpClient.newHttpClient();
        String body = http.send(HttpRequest.newBuilder(URI.create(base + "/api/matches")).build(), HttpResponse.BodyHandlers.ofString()).body();
        var m = Pattern.compile("\"lastSeq\":(\\d+)").matcher(body);
        if (!m.find()) throw new IllegalStateException("Could not read lastSeq from " + base + "/api/matches");
        long start = Long.parseLong(m.group(1));
        String wsUrl = base.replaceFirst("^http", "ws") + "/ws?matchId=demo&since=" + start;

        var all = new ArrayList<Client>();
        var sockets = new ArrayList<WebSocket>();
        for (int i = 0; i < clients; i++) {
            var c = new Client(start);
            all.add(c);
            sockets.add(http.newWebSocketBuilder().buildAsync(URI.create(wsUrl), c).join());
        }
        System.out.printf("%d clients connected, measuring for %d s from seq %d%n", clients, seconds, start);
        Thread.sleep(seconds * 1000L + 1500); // the extra 1.5 s lets the last ball land

        long highest = all.stream().mapToLong(c -> c.last).max().orElse(start);
        long expected = highest - start;
        long incomplete = all.stream().filter(c -> c.received < expected - 1).count();
        long[] sorted = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        sockets.forEach(s -> s.sendClose(WebSocket.NORMAL_CLOSURE, "done"));

        System.out.printf("balls per client: %d, deliveries measured: %d%n", expected, sorted.length);
        if (sorted.length > 0)
            System.out.printf("latency ms  p50=%d  p95=%d  p99=%d  max=%d%n", percentile(sorted, 50), percentile(sorted, 95), percentile(sorted, 99), sorted[sorted.length - 1]);
        System.out.printf("gaps=%d  duplicates=%d  clients missing balls=%d%n", gaps.get(), duplicates.get(), incomplete);
        boolean ok = expected > 0 && sorted.length > 0 && gaps.get() == 0 && duplicates.get() == 0 && incomplete == 0 && percentile(sorted, 99) < 1000;
        System.out.println(ok ? "PASS" : "FAIL (needs: balls received, no gaps or duplicates, p99 under 1000 ms)");
        System.exit(ok ? 0 : 1);
    }
}
