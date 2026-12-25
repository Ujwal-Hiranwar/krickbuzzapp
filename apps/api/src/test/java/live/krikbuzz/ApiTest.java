package live.krikbuzz;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The simulator's schedule is pushed an hour out, so tests drive it by calling bowl() themselves. */
@SuppressWarnings({"rawtypes", "unchecked"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "jwt.secret=test-secret-test-secret-test-secret-1234", "admin.email=admin@test.dev",
    "admin.password=admin-pass-123", "gemini.key=", "simulator.initial-delay-ms=3600000"})
@Testcontainers
class ApiTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static final String PREDICT = "/api/matches/demo/predictions";
    static final String CHAT = "/api/matches/demo/chat";

    @LocalServerPort int port;
    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate db;
    @Autowired Simulator sim;
    @Autowired ObjectMapper json;
    @Autowired DataSource ds;
    @Autowired Leader leader;
    @Autowired Board board;
    @Autowired Balls balls;
    @Autowired Hub hub;
    @MockitoBean Gemini gemini; // returns null (unavailable) unless a test stubs it

    @BeforeEach
    void reset() {
        sim.setRunning(true);
        db.update("TRUNCATE predictions, chat_messages, commentary, balls");
    }

    private ResponseEntity<Map> post(String path, Object body, String token) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private int status(ResponseEntity<Map> r) { return r.getStatusCode().value(); }

    private String fanToken() {
        var r = post("/api/auth/signup", Map.of("email", UUID.randomUUID() + "@test.dev", "name", "Fan", "password", "password123"), null);
        return (String) r.getBody().get("token");
    }

    private Map<String, Object> pick(int innings, int over, String bucket) {
        return Map.of("innings", innings, "over", over, "bucket", bucket);
    }

    @Test
    void onlyOneInstanceProducesAtATime() {
        assertTrue(leader.isLeader());
        var other = new Leader(ds); // stands in for a second server
        assertFalse(other.isLeader(), "lock is held by the first instance");
        leader.release();
        assertTrue(other.isLeader(), "second instance takes over when the first lets go");
        other.release();
        assertTrue(leader.isLeader());
    }

    @Test
    void readEndpointsMatchTheContract() {
        sim.bowl();
        sim.bowl();
        var match = (Map) http.getForObject("/api/matches", List.class).get(0);
        assertEquals("demo", match.get("id"));
        assertEquals(2, ((Number) match.get("lastSeq")).intValue());
        var tail = (List) http.getForObject("/api/matches/demo/balls?since=1", Map.class).get("balls");
        assertEquals(1, tail.size());
        assertEquals(2, ((Number) ((Map) tail.get(0)).get("seq")).intValue());
        assertNotNull(((Map) tail.get(0)).get("createdAtMs"));
        assertEquals(0, http.getForObject("/api/matches/demo/leaderboard", List.class).size());
    }

    @Test
    void leaderboardRanksByPointsHighestFirst() {
        long a = db.queryForObject("INSERT INTO users(email,name,password_hash) VALUES (?,?,?) RETURNING id", Long.class, UUID.randomUUID() + "@test.dev", "Low", "x");
        long b = db.queryForObject("INSERT INTO users(email,name,password_hash) VALUES (?,?,?) RETURNING id", Long.class, UUID.randomUUID() + "@test.dev", "High", "x");
        db.update("INSERT INTO predictions(user_id,cycle,innings,over_no,bucket,points) VALUES (?,1,1,1,'0-5',3), (?,1,1,1,'0-5',10)", a, b);
        var top = board.top(1);
        assertEquals("High", top.get(0).get("name"));
        assertEquals("Low", top.get(1).get("name"));
    }

    private void insertBall(int innings, int over, int runs, int wickets, int legal, int target) {
        db.update("INSERT INTO balls VALUES ('demo',1,1,?,?,1,'b','w',0,0,NULL,false,true,?,?,?,?,0,1)", innings, over, runs, wickets, legal, target);
    }

    @Test
    void theLastOverOfAnInningsAlreadyAcceptsPredictionsForTheNext() {
        insertBall(1, 20, 100, 3, 115, 0);
        assertEquals(Map.of("cycle", 1, "innings", 2, "over", 1), balls.openOver());
        db.update("TRUNCATE balls");
        insertBall(2, 20, 120, 5, 115, 150);
        assertEquals(Map.of("cycle", 2, "innings", 1, "over", 1), balls.openOver());
    }

    @Test
    void parallelDuplicatePredictionsLeaveExactlyOne() throws Exception {
        String token = fanToken();
        var pool = Executors.newFixedThreadPool(8);
        var calls = new ArrayList<Callable<Integer>>();
        for (int i = 0; i < 8; i++) calls.add(() -> status(post(PREDICT, pick(1, 1, "6-10"), token)));
        var codes = new ArrayList<Integer>();
        for (var f : pool.invokeAll(calls)) codes.add(f.get());
        pool.shutdown();
        assertEquals(1, Collections.frequency(codes, 201), "codes: " + codes);
        assertEquals(7, Collections.frequency(codes, 409), "codes: " + codes);
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM predictions", Integer.class));
    }

    @Test
    void moderationDecidesWhatIsStored() {
        String token = fanToken();
        when(gemini.generate(anyString(), anyString(), eq(true), anyInt())).thenReturn("{\"allowed\":false}");
        assertEquals(422, status(post(CHAT, Map.of("text", "rude words"), token)));
        when(gemini.generate(anyString(), anyString(), eq(true), anyInt())).thenReturn("not json at all");
        assertEquals(503, status(post(CHAT, Map.of("text", "hello"), token)), "unreadable verdict fails closed");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM chat_messages", Integer.class));
        when(gemini.generate(anyString(), anyString(), eq(true), anyInt())).thenReturn("{\"allowed\":true}");
        assertEquals(201, status(post(CHAT, Map.of("text", "what a shot"), token)));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM chat_messages", Integer.class));
    }

    @Test
    void askedNumbersMustComeFromTheStoredFacts() {
        insertBall(1, 20, 100, 3, 115, 0);
        String token = fanToken(), url = "/api/matches/demo/ask";
        when(gemini.generate(anyString(), anyString(), eq(true), anyInt())).thenReturn("{\"intent\":\"SCORE\"}");
        when(gemini.generate(anyString(), startsWith("Facts:"), eq(false), anyInt())).thenReturn("They are on 999 for 3.");
        var invented = post(url, Map.of("question", "What is the score?"), token);
        assertTrue(((String) invented.getBody().get("answer")).startsWith("Here is what the match data says"), "invented number replaced by the facts");
        when(gemini.generate(anyString(), startsWith("Facts:"), eq(false), anyInt())).thenReturn("They are 100 for 3 after 19.1 overs.");
        assertEquals("They are 100 for 3 after 19.1 overs.", post(url, Map.of("question", "What is the score?"), token).getBody().get("answer"));
        when(gemini.generate(anyString(), anyString(), eq(true), anyInt())).thenReturn("{\"intent\":\"UNSUPPORTED\"}");
        assertEquals(false, post(url, Map.of("question", "Who will win the World Cup?"), token).getBody().get("grounded"));
    }

    @Test
    void aFullCycleKeepsTheScorecardConsistent() throws Exception {
        for (int i = 0; i < 1500 && db.queryForObject("SELECT COALESCE(MAX(cycle),1) FROM balls", Integer.class) < 2; i++) sim.bowl();
        var seqs = db.queryForList("SELECT seq FROM balls ORDER BY seq", Long.class);
        for (int i = 0; i < seqs.size(); i++) assertEquals(i + 1L, seqs.get(i), "seq must have no gaps");

        int runs = 0, wickets = 0, legal = 0, innings = 1, target = 0;
        boolean ended = false;
        for (var r : db.queryForList("SELECT * FROM balls WHERE cycle = 1 ORDER BY seq")) {
            int inn = Balls.n(r, "innings");
            if (inn != innings) {
                assertTrue(ended && innings == 1 && inn == 2, "innings 2 may only start after innings 1 ended");
                target = runs + 1;
                runs = wickets = legal = 0;
                innings = 2;
            } else {
                assertFalse(ended, "no ball after an innings has ended");
            }
            boolean isLegal = (Boolean) r.get("is_legal");
            String type = (String) r.get("extras_type");
            assertEquals(legal / 6 + 1, Balls.n(r, "over_no"));
            assertEquals(!"wide".equals(type) && !"noball".equals(type), isLegal, "wides and no-balls are not legal deliveries");
            runs += Balls.n(r, "runs_batter") + Balls.n(r, "runs_extras");
            if (Boolean.TRUE.equals(r.get("wicket"))) wickets++;
            if (isLegal) legal++;
            assertEquals(runs, Balls.n(r, "runs"), "runs after seq " + r.get("seq"));
            assertEquals(wickets, Balls.n(r, "wickets"));
            assertEquals(legal, Balls.n(r, "legal_balls"));
            assertEquals(innings == 2 ? target : 0, Balls.n(r, "target"));
            assertTrue(wickets <= 10 && legal <= 120);
            assertNotEquals(Balls.n(r, "striker"), Balls.n(r, "partner"), "two different batters");
            ended = Simulator.ended(runs, wickets, legal, target);
        }
        assertEquals(2, innings);
        assertTrue(ended, "cycle 2 starts only after innings 2 ended");

        long deadline = System.currentTimeMillis() + 10_000; // let background commentary finish before the next test clears tables
        while (System.currentTimeMillis() < deadline && db.queryForObject("SELECT COUNT(*) FROM commentary", Integer.class) < seqs.size()) Thread.sleep(100);
    }

    private WebSocket listen(long since, List<Long> seqs, CountDownLatch done) {
        return HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws?matchId=demo&since=" + since), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    try {
                        var node = json.readTree(data.toString());
                        if ("ball".equals(node.path("type").asText())) { seqs.add(node.path("seq").asLong()); done.countDown(); }
                    } catch (Exception ignored) { /* not a ball */ }
                    ws.request(1);
                    return null;
                }
            }).join();
    }

    @Test
    void aBallWrittenWhileReplayingIsNeitherLostNorRepeated() throws Exception {
        for (int i = 0; i < 3; i++) sim.bowl(); // seq 1..3
        var fired = new CountDownLatch(1);
        // seq 4 is written after the replay query has already read, so only the live buffer holds it
        hub.afterReplayQuery = () -> { hub.afterReplayQuery = () -> {}; sim.bowl(); fired.countDown(); };
        var seqs = new CopyOnWriteArrayList<Long>();
        var done = new CountDownLatch(4);
        var socket = listen(1, seqs, done);
        assertTrue(fired.await(5, TimeUnit.SECONDS));
        sim.bowl(); // seq 5, live
        assertTrue(done.await(5, TimeUnit.SECONDS), "got " + seqs);
        assertEquals(List.of(2L, 3L, 4L, 5L), seqs);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void healthIsOk() {
        assertEquals("ok", http.getForObject("/api/health", Map.class).get("status"));
    }

    @Test
    void signupAlwaysCreatesAFanAndRejectsBadInput() {
        var body = Map.of("email", UUID.randomUUID() + "@test.dev", "name", "Sneaky", "password", "password123", "role", "admin");
        var created = post("/api/auth/signup", body, null);
        assertEquals(201, status(created));
        assertEquals("fan", ((Map) created.getBody().get("user")).get("role"));
        assertEquals(409, status(post("/api/auth/signup", body, null)), "duplicate email");
        assertEquals(400, status(post("/api/auth/signup", Map.of("email", "a@test.dev", "name", "A", "password", "short"), null)));
    }

    @Test
    void loginChecksThePassword() {
        String email = UUID.randomUUID() + "@test.dev";
        post("/api/auth/signup", Map.of("email", email, "name", "Fan", "password", "password123"), null);
        assertEquals(401, status(post("/api/auth/login", Map.of("email", email, "password", "wrong-password"), null)));
        assertEquals(200, status(post("/api/auth/login", Map.of("email", email, "password", "password123"), null)));
    }

    @Test
    void onlyAdminsCanControlTheSimulator() {
        String url = "/api/matches/demo/simulate";
        assertEquals(401, status(post(url, Map.of("action", "stop"), null)));
        assertEquals(403, status(post(url, Map.of("action", "stop"), fanToken())));
        var admin = post("/api/auth/login", Map.of("email", "admin@test.dev", "password", "admin-pass-123"), null);
        var stopped = post(url, Map.of("action", "stop"), (String) admin.getBody().get("token"));
        assertEquals(200, status(stopped));
        assertEquals(false, stopped.getBody().get("running"));
    }

    @Test
    void predictionsAreOnlyForTheNextOverAndOnlyOnce() {
        String token = fanToken();
        assertEquals(401, status(post(PREDICT, pick(1, 1, "0-5"), null)));
        assertEquals(400, status(post(PREDICT, pick(1, 1, "bad"), token)));
        assertEquals(409, status(post(PREDICT, pick(1, 5, "0-5"), token)), "not the next over");
        assertEquals(201, status(post(PREDICT, pick(1, 1, "6-10"), token)));
        assertEquals(409, status(post(PREDICT, pick(1, 1, "0-5"), token)), "second prediction for the same over");
    }

    @Test
    void anOverLocksOnceItsFirstBallIsBowled() {
        String token = fanToken();
        sim.bowl();
        assertEquals(409, status(post(PREDICT, pick(1, 1, "0-5"), token)), "over 1 has begun");
        assertEquals(201, status(post(PREDICT, pick(1, 2, "0-5"), token)));
    }

    @Test
    void exactScoresTenAdjacentThreeOtherwiseZeroAndScoringIsIdempotent() {
        var buckets = List.of("0-5", "6-10", "11+");
        long[] users = new long[3];
        for (int i = 0; i < 3; i++)
            users[i] = db.queryForObject("INSERT INTO users(email,name,password_hash) VALUES (?,?,?) RETURNING id",
                Long.class, UUID.randomUUID() + "@test.dev", "P" + i, "x");
        // over 1 ends on "6-10", over 2 ends on "0-5"; each is scored twice
        for (int over = 1; over <= 2; over++)
            for (int i = 0; i < 3; i++)
                db.update("INSERT INTO predictions(user_id,cycle,innings,over_no,bucket) VALUES (?,?,?,?,?)", users[i], 1, 1, over, buckets.get(i));
        for (int run = 0; run < 2; run++) {
            db.update(Simulator.SCORE, "6-10", "6-10", 1, 1, 1);
            db.update(Simulator.SCORE, "0-5", "0-5", 1, 1, 2);
        }
        var over1 = List.of(3, 10, 3); // 0-5 and 11+ are both adjacent to 6-10
        var over2 = List.of(10, 3, 0); // 11+ is not adjacent to 0-5
        for (int i = 0; i < 3; i++) {
            assertEquals(over1.get(i), db.queryForObject("SELECT points FROM predictions WHERE user_id=? AND over_no=1", Integer.class, users[i]));
            assertEquals(over2.get(i), db.queryForObject("SELECT points FROM predictions WHERE user_id=? AND over_no=2", Integer.class, users[i]));
        }
    }

    @Test
    void chatFailsClosedWithoutModerationAndIsRateLimited() {
        String token = fanToken();
        assertEquals(401, status(post(CHAT, Map.of("text", "hello"), null)));
        for (int i = 0; i < 5; i++)
            assertEquals(503, status(post(CHAT, Map.of("text", "hello"), token)), "no AI key, so nothing is let through");
        assertEquals(429, status(post(CHAT, Map.of("text", "hello"), token)), "sixth attempt within 10 seconds");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM chat_messages", Integer.class));
    }

    @Test
    void askNeedsLoginAndAnAvailableModel() {
        String url = "/api/matches/demo/ask";
        assertEquals(401, status(post(url, Map.of("question", "Who is top scorer?"), null)));
        assertEquals(503, status(post(url, Map.of("question", "Who is top scorer?"), fanToken())));
    }

    @Test
    void everyDeliveryGetsCommentaryEvenWithoutAI() throws Exception {
        for (int i = 0; i < 3; i++) sim.bowl();
        long deadline = System.currentTimeMillis() + 5000;
        int count = 0;
        while (System.currentTimeMillis() < deadline && (count = db.queryForObject("SELECT COUNT(*) FROM commentary WHERE source='template'", Integer.class)) < 3)
            Thread.sleep(100);
        assertEquals(3, count);
    }

    @Test
    void aReconnectingClientGetsEveryBallOnceInOrder() throws Exception {
        for (int i = 0; i < 5; i++) sim.bowl(); // seq 1..5; the client last saw 2
        var seqs = new CopyOnWriteArrayList<Long>();
        var done = new CountDownLatch(4);
        var socket = HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI.create("ws://localhost:" + port + "/ws?matchId=demo&since=2"), new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    try {
                        var node = json.readTree(data.toString());
                        if ("ball".equals(node.path("type").asText())) { seqs.add(node.path("seq").asLong()); done.countDown(); }
                    } catch (Exception ignored) { /* not a ball */ }
                    ws.request(1);
                    return null;
                }
            }).join();
        sim.bowl(); // seq 6 arrives live, whether it lands during replay or after
        assertTrue(done.await(5, TimeUnit.SECONDS), "got " + seqs);
        assertEquals(List.of(3L, 4L, 5L, 6L), seqs);
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }
}
