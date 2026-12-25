package live.krikbuzz;

import java.util.*;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class Balls {
    private static final String SELECT = """
        SELECT 'ball' AS "type", seq AS "seq", cycle AS "cycle", innings AS "innings",
        over_no AS "over", ball_no AS "ball", batter AS "batter", bowler AS "bowler",
        runs_batter AS "runsBatter", runs_extras AS "runsExtras", extras_type AS "extrasType",
        wicket AS "wicket", is_legal AS "isLegal", runs AS "runs", wickets AS "wickets",
        legal_balls AS "legalBalls", target AS "target", striker AS "striker", partner AS "partner",
        (EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS "createdAtMs"
        FROM balls WHERE match_id = 'demo' """;
    private final JdbcTemplate db;

    /** Use this, not the field: @Repository beans are proxied and the proxy's own field is empty. */
    JdbcTemplate db() { return db; }
    private final PlatformTransactionManager tm;

    static int n(Map<String, Object> row, String key) { return ((Number) row.get(key)).intValue(); }
    Balls(JdbcTemplate db, PlatformTransactionManager tm) { this.db = db; this.tm = tm; }

    /** Starts a transaction holding a database-wide lock, so 'is this over still open?' checks and ball inserts never interleave, on any instance. */
    TransactionStatus begin() {
        var tx = tm.getTransaction(new DefaultTransactionDefinition());
        try { db.execute("SELECT pg_advisory_xact_lock(7352)"); }
        catch (RuntimeException e) { tm.rollback(tx); throw e; }
        return tx;
    }

    void commit(TransactionStatus tx) { tm.commit(tx); }

    void rollback(TransactionStatus tx) { if (!tx.isCompleted()) tm.rollback(tx); }

    <T> T locked(Supplier<T> work) {
        var tx = begin();
        try { T result = work.get(); commit(tx); return result; }
        catch (RuntimeException e) { rollback(tx); throw e; }
    }

    List<Map<String, Object>> since(long seq) {
        return db.queryForList(SELECT + " AND seq > ? ORDER BY seq", seq);
    }

    /** The only over predictions are accepted for: the one after the over in progress. */
    Map<String, Object> openOver() {
        var p = latest();
        if (p == null) return Map.of("cycle", 1, "innings", 1, "over", 1);
        int c = n(p, "cycle"), i = n(p, "innings"), o = n(p, "over");
        if (Simulator.ended(n(p, "runs"), n(p, "wickets"), n(p, "legalBalls"), n(p, "target")))
            return i == 1 ? Map.of("cycle", c, "innings", 2, "over", 1) : Map.of("cycle", c + 1, "innings", 1, "over", 1);
        if (o >= 20) return i == 1 ? Map.of("cycle", c, "innings", 2, "over", 1) : Map.of("cycle", c + 1, "innings", 1, "over", 1);
        return Map.of("cycle", c, "innings", i, "over", o + 1);
    }

    Map<String, Object> latest() {
        var rows = db.queryForList(SELECT + " ORDER BY seq DESC LIMIT 1");
        return rows.isEmpty() ? null : rows.get(0);
    }
}
