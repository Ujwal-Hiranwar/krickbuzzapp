package live.krikbuzz;

import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/matches/{id}")
public class Play {
    record Pick(Integer innings, Integer over, String bucket) {}
    record Action(String action) {}
    private static final Set<String> BUCKETS = Set.of("0-5", "6-10", "11+");
    private final Balls balls;
    private final Auth auth;
    private final Simulator sim;
    private final Board board;
    Play(Balls balls, Auth auth, Simulator sim, Board board) { this.balls = balls; this.auth = auth; this.sim = sim; this.board = board; }

    private void demoOnly(String id) {
        if (!id.equals("demo")) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown match");
    }

    @PostMapping("/predictions")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> predict(@PathVariable String id, @RequestHeader(value = "Authorization", required = false) String h,
                                @RequestBody Pick r) {
        var who = auth.who(h);
        demoOnly(id);
        if (r.innings() == null || r.over() == null || r.bucket() == null || !BUCKETS.contains(r.bucket()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "innings, over and bucket (0-5, 6-10, 11+) are required");
        balls.locked(() -> { // same database lock as the simulator's insert: no prediction slips in after an over begins
            var open = balls.openOver();
            if (open == null || (int) open.get("innings") != r.innings() || (int) open.get("over") != r.over())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Only the next over accepts predictions");
            try {
                balls.db().update("INSERT INTO predictions(user_id,cycle,innings,over_no,bucket) VALUES (?,?,?,?,?)",
                    who.id(), open.get("cycle"), r.innings(), r.over(), r.bucket());
            } catch (DuplicateKeyException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "You already predicted this over");
            }
            return null;
        });
        return Map.of("innings", r.innings(), "over", r.over(), "bucket", r.bucket());
    }

    @GetMapping("/leaderboard")
    List<Map<String, Object>> leaderboard(@PathVariable String id) {
        demoOnly(id);
        var latest = balls.latest();
        return board.top(latest == null ? 1 : Balls.n(latest, "cycle"));
    }

    @PostMapping("/simulate")
    Map<String, Object> simulate(@PathVariable String id, @RequestHeader(value = "Authorization", required = false) String h,
                                 @RequestBody Action a) {
        auth.admin(h);
        demoOnly(id);
        if ("start".equals(a.action())) sim.setRunning(true);
        else if ("stop".equals(a.action())) sim.setRunning(false);
        else throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "action must be start or stop");
        return Map.of("running", sim.isRunning());
    }
}
