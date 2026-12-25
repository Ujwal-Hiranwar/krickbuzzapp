package live.krikbuzz;

import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Leaderboard. PostgreSQL is the source of truth; Redis keeps a sorted set so reads don't scan every prediction. */
@Component
public class Board {
    private static final String RETURNING = " RETURNING user_id AS \"userId\", points AS \"points\"";
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final boolean redisOn;

    Board(JdbcTemplate db, StringRedisTemplate redis, @Value("${redis.enabled}") boolean redisOn) {
        this.db = db; this.redis = redis; this.redisOn = redisOn;
    }

    /** Scores an over once (already-scored rows are skipped) and mirrors the awarded points into Redis. */
    void score(String bucket, int cycle, int innings, int over) {
        mirror(cycle, db.queryForList(Simulator.SCORE + RETURNING, bucket, bucket, cycle, innings, over));
    }

    /** Closes predictions for overs that never happened: zero points. */
    void sweep(int cycle, int innings) {
        mirror(cycle, db.queryForList("UPDATE predictions SET points = 0 WHERE cycle=? AND innings=? AND points IS NULL" + RETURNING, cycle, innings));
    }

    private void mirror(int cycle, List<Map<String, Object>> awarded) {
        if (!redisOn || awarded.isEmpty()) return;
        try {
            String key = "kb:lb:" + cycle;
            for (var r : awarded)
                redis.opsForZSet().incrementScore(key, String.valueOf(r.get("userId")), ((Number) r.get("points")).doubleValue());
            redis.expire(key, Duration.ofDays(1));
        } catch (RuntimeException e) { /* the database stays correct */ }
    }

    List<Map<String, Object>> top(int cycle) {
        if (redisOn) {
            try {
                var rows = redis.opsForZSet().reverseRangeWithScores("kb:lb:" + cycle, 0, 19);
                if (rows != null && !rows.isEmpty()) return fromRedis(cycle, rows);
            } catch (RuntimeException e) { /* fall back to the database */ }
        }
        return db.queryForList("""
            SELECT u.name AS "name", SUM(p.points) AS "points", COUNT(*) AS "predictions"
            FROM predictions p JOIN users u ON u.id = p.user_id
            WHERE p.cycle = ? AND p.points IS NOT NULL
            GROUP BY u.id, u.name ORDER BY 2 DESC, 1 LIMIT 20""", cycle);
    }

    private List<Map<String, Object>> fromRedis(int cycle, Set<ZSetOperations.TypedTuple<String>> rows) {
        String ids = rows.stream().map(r -> String.valueOf(Long.parseLong(r.getValue()))).collect(Collectors.joining(",")); // numeric only
        var names = new HashMap<Long, String>();
        for (var r : db.queryForList("SELECT id, name FROM users WHERE id IN (" + ids + ")"))
            names.put(((Number) r.get("id")).longValue(), (String) r.get("name"));
        var counts = new HashMap<Long, Long>();
        for (var r : db.queryForList("SELECT user_id, COUNT(*) AS n FROM predictions WHERE cycle = ? AND points IS NOT NULL AND user_id IN (" + ids + ") GROUP BY user_id", cycle))
            counts.put(((Number) r.get("user_id")).longValue(), ((Number) r.get("n")).longValue());
        var out = new ArrayList<Map<String, Object>>();
        for (var t : rows) {
            long id = Long.parseLong(t.getValue());
            var row = new LinkedHashMap<String, Object>();
            row.put("name", names.getOrDefault(id, "?"));
            row.put("points", Math.round(t.getScore()));
            row.put("predictions", counts.getOrDefault(id, 0L));
            out.add(row);
        }
        return out;
    }
}
