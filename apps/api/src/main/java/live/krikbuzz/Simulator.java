package live.krikbuzz;

import java.util.Random;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class Simulator {
    private static final int[] SHOTS = {0,0,0,0,1,1,1,1,1,2,2,3,4,4,6};
    private final Random random = new Random();
    private final Balls balls;
    private final Hub hub;
    private final Ai ai;
    private final Leader leader;
    private final Board board;
    Simulator(Balls balls, Hub hub, Ai ai, Leader leader, Board board) { this.balls = balls; this.hub = hub; this.ai = ai; this.leader = leader; this.board = board; }

    /** All state comes from the last stored ball, so a restart resumes mid-over. */
    boolean isRunning() { return Boolean.TRUE.equals(balls.db().queryForObject("SELECT running FROM sim_state WHERE id = 1", Boolean.class)); }

    void setRunning(boolean on) { balls.db().update("UPDATE sim_state SET running = ? WHERE id = 1", on); }

    @Scheduled(fixedRate = 2500, initialDelayString = "${simulator.initial-delay-ms:0}")
    void bowl() {
        if (!leader.isLeader() || !isRunning()) return;
        var p = balls.latest();
        long seq = 1;
        int cycle = 1, innings = 1, runs = 0, wickets = 0, legal = 0, target = 0, striker = 0, partner = 1;
        if (p != null) {
            seq = ((Number) p.get("seq")).longValue() + 1;
            cycle = num(p, "cycle"); innings = num(p, "innings"); runs = num(p, "runs");
            wickets = num(p, "wickets"); legal = num(p, "legalBalls"); target = num(p, "target");
            striker = num(p, "striker"); partner = num(p, "partner");
            if (ended(runs, wickets, legal, target)) {
                if (innings == 1) { innings = 2; target = runs + 1; }
                else { innings = 1; cycle++; target = 0; }
                runs = wickets = legal = striker = 0;
                partner = 1;
            }
        }
        int roll = random.nextInt(100), bat = 0, extra = 0;
        String type = null;
        boolean wicket = false;
        if (roll < 4) { type = "wide"; extra = 1; }
        else if (roll < 6) { type = "noball"; extra = 1; bat = SHOTS[random.nextInt(SHOTS.length)]; }
        else if (roll < 8) { type = "legbye"; extra = 1; }
        else if (roll < 13) { wicket = true; }
        else { bat = SHOTS[random.nextInt(SHOTS.length)]; }

        boolean isLegal = !"wide".equals(type) && !"noball".equals(type);
        int over = legal / 6 + 1, ball = legal % 6 + 1;
        String batting = innings == 1 ? "A" : "B", fielding = innings == 1 ? "B" : "A";
        String batter = batting + " Batter " + (striker + 1);
        String bowler = fielding + " Bowler " + ((over - 1) % 5 + 1);

        runs += bat + extra;
        if (isLegal) legal++;
        if (wicket) { wickets++; if (wickets < 10) striker = wickets + 1; } // all out: no batter is left to come in
        int ran = "legbye".equals(type) ? extra : bat;
        if (ran % 2 == 1) { int t = striker; striker = partner; partner = t; }
        if (isLegal && legal % 6 == 0) { int t = striker; striker = partner; partner = t; }

        var lockTx = balls.begin(); // 'next over is open' checks stay atomic with this insert
        try {
            balls.db().update("INSERT INTO balls VALUES ('demo',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            seq, cycle, innings, over, ball, batter, bowler, bat, extra, type,
            wicket, isLegal, runs, wickets, legal, target, striker, partner);
            balls.commit(lockTx);
        } catch (RuntimeException e) {
            balls.rollback(lockTx);
            throw e;
        }
        boolean done = ended(runs, wickets, legal, target);
        if ((isLegal && legal % 6 == 0) || done) {
            int actual = balls.db().queryForObject("SELECT COALESCE(SUM(runs_batter + runs_extras),0) FROM balls WHERE match_id='demo' AND cycle=? AND innings=? AND over_no=?", Integer.class, cycle, innings, over);
            board.score(bucket(actual), cycle, innings, over);
        }
        if (done) board.sweep(cycle, innings);
        var latest = balls.latest();
        hub.publish(latest); // persisted before broadcast
        ai.commentate(latest);
    }

    static final String SCORE = "UPDATE predictions SET points = CASE WHEN bucket = ? THEN 10 WHEN bucket = '6-10' OR CAST(? AS text) = '6-10' THEN 3 ELSE 0 END WHERE cycle=? AND innings=? AND over_no=? AND points IS NULL";

    static boolean ended(int runs, int wickets, int legal, int target) {
        return wickets >= 10 || legal >= 120 || (target > 0 && runs >= target);
    }

    static String bucket(int runs) { return runs <= 5 ? "0-5" : runs <= 10 ? "6-10" : "11+"; }

    private static int num(java.util.Map<String, Object> row, String key) {
        return ((Number) row.get(key)).intValue();
    }
}
