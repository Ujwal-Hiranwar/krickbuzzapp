package live.krikbuzz;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/auth")
public class Auth implements ApplicationRunner {
    record Signup(String email, String name, String password) {}
    record Login(String email, String password) {}
    record Who(long id, String role) {}

    private final JdbcTemplate db;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final Algorithm alg;
    private final String adminEmail, adminPassword;

    Auth(JdbcTemplate db, @Value("${jwt.secret}") String secret,
         @Value("${admin.email}") String adminEmail, @Value("${admin.password}") String adminPassword) {
        this.db = db; this.alg = Algorithm.HMAC256(secret);
        this.adminEmail = adminEmail; this.adminPassword = adminPassword;
    }

    /** Admins are never created through signup; seed one from the environment. */
    @Override
    public void run(ApplicationArguments args) {
        if (adminEmail.isBlank() || adminPassword.isBlank()) return;
        db.update("INSERT INTO users(email,name,password_hash,role) VALUES (?, 'Admin', ?, 'admin') ON CONFLICT (email) DO UPDATE SET role='admin'",
            adminEmail.toLowerCase(), encoder.encode(adminPassword));
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> signup(@RequestBody Signup r) {
        String email = r.email() == null ? "" : r.email().trim().toLowerCase();
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || r.name() == null || r.name().isBlank()
            || r.password() == null || r.password().length() < 8)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid email, name and a password of 8+ characters are required");
        try {
            long id = db.queryForObject("INSERT INTO users(email,name,password_hash) VALUES (?,?,?) RETURNING id",
                Long.class, email, r.name().trim(), encoder.encode(r.password()));
            return session(id, email, r.name().trim(), "fan");
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email already registered");
        }
    }

    @PostMapping("/login")
    Map<String, Object> login(@RequestBody Login r) {
        var rows = db.queryForList("SELECT id, email, name, role, password_hash FROM users WHERE email = ?",
            r.email() == null ? "" : r.email().trim().toLowerCase());
        if (rows.isEmpty() || r.password() == null || !encoder.matches(r.password(), (String) rows.get(0).get("password_hash")))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        var u = rows.get(0);
        return session(((Number) u.get("id")).longValue(), (String) u.get("email"), (String) u.get("name"), (String) u.get("role"));
    }

    private Map<String, Object> session(long id, String email, String name, String role) {
        String token = JWT.create().withSubject(String.valueOf(id)).withClaim("role", role)
            .withExpiresAt(Instant.now().plusSeconds(12 * 3600)).sign(alg);
        return Map.of("token", token, "user", Map.of("id", id, "email", email, "name", name, "role", role));
    }

    Who who(String header) {
        if (header == null || !header.startsWith("Bearer "))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
        try {
            var jwt = JWT.require(alg).build().verify(header.substring(7));
            return new Who(Long.parseLong(jwt.getSubject()), jwt.getClaim("role").asString());
        } catch (JWTVerificationException | NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired token");
        }
    }

    Who admin(String header) {
        var who = who(header);
        if (!"admin".equals(who.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admins only");
        return who;
    }
}
