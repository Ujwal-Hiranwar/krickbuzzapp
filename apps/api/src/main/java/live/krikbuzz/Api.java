package live.krikbuzz;

import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
public class Api {
    private final Balls balls;
    Api(Balls balls) { this.balls = balls; }

    @GetMapping("/health")
    Map<String, String> health() { return Map.of("status", "ok"); }

    @GetMapping("/matches")
    List<Map<String, Object>> matches() {
        var latest = balls.latest();
        var match = new HashMap<String, Object>();
        match.put("id", "demo");
        match.put("status", "live");
        match.put("lastSeq", latest == null ? 0 : latest.get("seq"));
        match.put("score", latest);
        match.put("openOver", balls.openOver());
        return List.of(match);
    }

    @GetMapping("/matches/{id}/balls")
    Map<String, Object> history(@PathVariable String id, @RequestParam(defaultValue = "0") long since) {
        if (!id.equals("demo")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return Map.of("balls", balls.since(since));
    }
}
