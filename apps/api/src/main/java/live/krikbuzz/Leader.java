package live.krikbuzz;

import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/** Cluster-wide "only one producer" lock: a PostgreSQL advisory lock held on a dedicated connection. */
@Component
public class Leader {
    private static final long LOCK = 7351;
    private final DataSource ds;
    private Connection conn;

    Leader(DataSource ds) { this.ds = ds; }

    /** True while this instance holds the lock. It frees itself if this instance's connection or process dies. */
    synchronized boolean isLeader() {
        try {
            if (conn != null && !conn.isValid(1)) release();
            if (conn != null) return true;
            Connection c = ds.getConnection();
            boolean won = false;
            try (var st = c.createStatement(); var rs = st.executeQuery("SELECT pg_try_advisory_lock(" + LOCK + ")")) {
                won = rs.next() && rs.getBoolean(1);
            } finally {
                if (!won) c.close();
            }
            if (won) conn = c;
            return won;
        } catch (SQLException e) {
            release();
            return false;
        }
    }

    @PreDestroy
    synchronized void release() {
        if (conn == null) return;
        try (var st = conn.createStatement()) { st.execute("SELECT pg_advisory_unlock(" + LOCK + ")"); } catch (SQLException ignored) { /* lock dies with the session anyway */ }
        try { conn.close(); } catch (SQLException ignored) { /* nothing more to do */ }
        conn = null;
    }
}
