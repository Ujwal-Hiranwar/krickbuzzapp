package live.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class Hub extends TextWebSocketHandler {
    private record Out(long seq, String text) {} // seq is -1 for commentary and chat
    private record Client(BlockingQueue<Out> queue, Thread writer) {}
    private final Map<WebSocketSession, Client> clients = new ConcurrentHashMap<>();
    private final Balls balls;
    private final ObjectMapper json;
    static final String CHANNEL = "kb.events";
    /** Test hook: runs after the replay query and before its rows are sent. */
    volatile Runnable afterReplayQuery = () -> {};
    private final StringRedisTemplate redis;
    private final boolean redisOn;
    Hub(Balls balls, ObjectMapper json, StringRedisTemplate redis, @Value("${redis.enabled}") boolean redisOn) {
        this.balls = balls; this.json = json; this.redis = redis; this.redisOn = redisOn;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession s) throws Exception {
        var params = UriComponentsBuilder.fromUri(s.getUri()).build().getQueryParams();
        String since = params.getFirst("since");
        if (!"demo".equals(params.getFirst("matchId")) || (since != null && !since.matches("\\d{1,18}"))) {
            s.close(CloseStatus.BAD_DATA);
            return;
        }
        long from = since == null ? 0 : Long.parseLong(since);
        var queue = new ArrayBlockingQueue<Out>(1000);
        var writer = Thread.ofVirtual().unstarted(() -> write(s, queue, from));
        clients.put(s, new Client(queue, writer)); // buffer live balls BEFORE querying replay
        writer.start();
    }

    private void write(WebSocketSession s, BlockingQueue<Out> queue, long from) {
        try {
            var newest = balls.latest();
            long last = newest == null ? 0 : Math.min(from, ((Number) newest.get("seq")).longValue());
            var missed = balls.since(last);
            afterReplayQuery.run();
            for (var ball : missed) last = send(s, ball);
            while (s.isOpen()) {
                var out = queue.take();
                if (out.seq() < 0) s.sendMessage(new TextMessage(out.text())); // commentary, chat
                else if (out.seq() > last) { s.sendMessage(new TextMessage(out.text())); last = out.seq(); }
            }
        } catch (Exception e) {
            drop(s);
        }
    }

    private long send(WebSocketSession s, Map<String, Object> ball) throws Exception {
        s.sendMessage(new TextMessage(json.writeValueAsString(ball)));
        return ((Number) ball.get("seq")).longValue();
    }

    /** Fans out through Redis so every instance's clients get it; delivers locally if Redis is down. */
    void publish(Map<String, Object> msg) {
        if (redisOn) {
            try { redis.convertAndSend(CHANNEL, json.writeValueAsString(msg)); return; }
            catch (Exception e) { /* fall through to local delivery */ }
        }
        deliver(msg);
    }

    /** Never blocks the producer: a client that falls too far behind is disconnected. */
    void deliver(Map<String, Object> msg) {
        Out out;
        try { out = new Out(msg.get("seq") == null ? -1 : ((Number) msg.get("seq")).longValue(), json.writeValueAsString(msg)); }
        catch (Exception e) { return; }
        clients.forEach((s, c) -> { if (!c.queue().offer(out)) drop(s); });
    }

    private void drop(WebSocketSession s) {
        var c = clients.remove(s);
        if (c == null) return;
        c.writer().interrupt();
        Thread.ofVirtual().start(() -> { try { s.close(); } catch (Exception ignored) {} });
    }

    @Override
    public void afterConnectionClosed(WebSocketSession s, CloseStatus status) { drop(s); }
}
