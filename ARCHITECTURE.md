# Architecture — Krikbuzz Live

This doc captures how I designed **Krikbuzz Live**, why I picked each piece, and the exact invariants that keep the match feed, predictions, and AI features reliable when running across multiple API instances.

I kept the backend as a single modular Spring Boot app (running as two containers behind Nginx) instead of splitting into microservices. For a problem like this, the hard parts are **consistency, ordering, fan-out, and graceful degradation** — not service count.

---

## 1. High-Level Topology

```mermaid
flowchart LR
    Web["Browser (React + Vite)"]
    WebNginx["Web Nginx (:5173)"]
    Proxy["API Nginx Proxy (:8080)"]
    API1["api (Spring Boot)"]
    API2["api2 (Spring Boot)"]
    PG[("PostgreSQL 17\nSource of truth +\nadvisory locks")]
    Redis[("Redis 7\nPub/sub, leaderboard,\nrate limits")]
    Gemini["Gemini API\n(optional external)"]

    Web --> WebNginx
    WebNginx -->|"/api/* & /ws"| Proxy
    Proxy --> API1
    Proxy --> API2

    API1 <--> PG
    API2 <--> PG

    API1 <--> Redis
    API2 <--> Redis

    API1 --> Gemini
    API2 --> Gemini
```

In Docker Compose (`docker-compose.yml`), `web` serves the static React build and proxies `/api/` and `/ws` to `proxy`. `proxy` (`deploy/nginx.conf`) load-balances HTTP and upgraded WebSocket connections across `api` and `api2` with a 1-hour `proxy_read_timeout`.

When `REDIS_ENABLED=false`, a single API instance runs completely standalone with in-memory rate limiting, local WebSocket delivery, and PostgreSQL leaderboard queries.

---

## 2. Backend Module Layout

Every component lives under `apps/api/src/main/java/live/krikbuzz/`:

| Class | Responsibility |
|---|---|
| `App.java` | Entry point, enables scheduling/WebSockets, registers Redis listener (`kb.events`) and `/ws` handler (`http://localhost:*`). |
| `Leader.java` | Holds PostgreSQL session-level advisory lock `7351` on a dedicated JDBC connection so only one API instance runs the simulator at a time. |
| `Simulator.java` | Runs every `2500 ms` on the leader. Rebuilds match state from the latest row in `balls`, computes the next delivery, persists it, triggers scoring, publishes to `Hub`, and kicks off async commentary. |
| `Balls.java` | Ball repository, `openOver()` calculation, and transaction-scoped advisory lock `7352` (`pg_advisory_xact_lock`) shared between ball inserts and prediction placement. |
| `Hub.java` | Native `TextWebSocketHandler`. Manages per-client bounded queues (`1000` msgs) and virtual writer threads, merges replay with live events, and fans out via Redis pub/sub. |
| `Play.java` | Handles `/predictions`, `/leaderboard`, and admin-only `/simulate`. |
| `Board.java` | Scores predictions idempotently (`points IS NULL`), sweeps voided overs when an innings ends, and mirrors totals into a Redis sorted set (`kb:lb:<cycle>`). |
| `Auth.java` | BCrypt password hashing, HMAC256 JWT signing/verification (12 h TTL), role checks, and admin seeding from env vars on startup. |
| `Ai.java` | Async commentary (with template fallback), moderated chat (fail closed), and grounded Q&A (intent classification → SQL → number check). Also owns the Redis sliding-window rate limiter Lua script. |
| `Gemini.java` | Minimal `java.net.http.HttpClient` wrapper around `generativelanguage.googleapis.com/v1beta/models/{model}:generateContent` with a 3 s connect timeout and 6 s request timeout. Returns `null` on any failure. |
| `Api.java` | Public read endpoints (`/api/health`, `/api/matches`, `/api/matches/{id}/balls`). |

---

## 3. Core Flows & Invariants

### 3.1 Single Producer & Persist-Before-Publish

Only one instance may advance the demo match, even when `api` and `api2` boot simultaneously or one crashes mid-over.

1. On every tick (`fixedRate = 2500`), `Simulator.bowl()` calls `Leader.isLeader()`.
2. `Leader` runs `SELECT pg_try_advisory_lock(7351)` on a dedicated connection that stays open while it leads. If that instance dies or loses its DB connection, PostgreSQL automatically frees the lock so the surviving instance takes over on the next tick.
3. Because `Simulator` reads **all** state (`seq`, `cycle`, `innings`, `runs`, `wickets`, `legal_balls`, `target`, `striker`, `partner`) from the latest row in `balls`, failover resumes mid-over without losing state.
4. `seq` is strictly increasing across innings and match cycles and is the primary key `(match_id, seq)`.
5. The ball is **committed to PostgreSQL before** `hub.publish(latest)` or `ai.commentate(latest)` is called.

### 3.2 Gapless Realtime + Replay Merge

This is the core invariant: **a reconnecting fan must get every missed ball once, in order, with no gaps and no duplicates.**

```mermaid
sequenceDiagram
    participant C as Browser Client
    participant H as Hub (API Instance)
    participant PG as PostgreSQL
    participant R as Redis (kb.events)

    C->>H: Connect WS /ws?matchId=demo&since=100
    Note over H: 1. Create ArrayBlockingQueue(1000)<br/>and register client BEFORE querying DB
    H->>PG: 2. SELECT * FROM balls WHERE seq > 100 ORDER BY seq
    R-->>H: Live ball seq=103 arrives mid-replay
    Note over H: Buffered in client's queue
    PG-->>H: Returns seq=101, 102, 103
    H->>C: Sends seq=101, 102, 103 (last = 103)
    Note over H: 3. Drain queue
    H->>C: Sees queued seq=103 <= last → skipped
    R-->>H: Live ball seq=104 arrives
    H->>C: Sends seq=104 (last = 104)
```

Why it works:
- **Register before replay:** because live balls are persisted *before* publishing and the client's queue is registered *before* querying the DB, a ball cannot fall between the DB snapshot and the live stream. It lands in the DB read, the queue, or both.
- **Dedupe by `seq`:** the writer tracks `last` and drops any queued ball with `seq <= last`.
- **Non-blocking fan-out:** `Hub.deliver()` serializes each event to JSON **once per instance** and calls `queue.offer(out)` (non-blocking). If a client's 1,000-item queue fills up, that client is dropped instead of stalling the producer or other fans.
- **Separate control channel:** commentary and chat messages have no `seq` field (`Out.seq = -1` internally), so they never interfere with ball gap detection. Commentary references its ball via `ballSeq`.
- **Client-side safety net:** `apps/web/src/main.tsx` ignores `seq <= last`. If it ever sees `seq > last + 1` (e.g., Redis dropped a message), it closes the socket and reconnects with exponential backoff (`500 ms` to `8 s`) + jitter so replay fills the gap.

I verified this race directly with `afterReplayQuery`, a volatile test hook in `Hub` that lets `ApiTest` write a new ball right between the DB query and sending its rows.

### 3.3 Atomic Predictions & Idempotent Scoring

The tricky edge case is a fan submitting a prediction at the exact instant the simulator bowls the first ball of that over.

- Both `Simulator.bowl()` and `Play.predict()` acquire the same PostgreSQL transaction-scoped advisory lock: `SELECT pg_advisory_xact_lock(7352)`.
- Inside that lock, `Play.predict()` checks `balls.openOver()` (strictly the next over after the one in progress) and inserts into `predictions`.
- A `UNIQUE (user_id, cycle, innings, over_no)` constraint prevents duplicate predictions under concurrent requests, returning `409 Conflict`.
- When an over completes (6th legal ball) or an innings ends, `Board.score()` runs a single `UPDATE ... WHERE ... AND points IS NULL`:
  - Exact bucket match: `10` points
  - Adjacent bucket (`6-10` vs `0-5` or `11+`): `3` points
  - Otherwise (`0-5` vs `11+`): `0` points
- Because of `AND points IS NULL`, scoring an over twice is a no-op. When an innings finishes early, `Board.sweep()` sets any remaining unscored predictions for that innings to `0`.
- Awarded points are mirrored into the Redis sorted set `kb:lb:<cycle>` (1-day TTL). Reads pull top 20 from Redis and fall back to PostgreSQL if Redis is disabled, empty, or down.

### 3.4 Moderated Chat (Fail Closed)

```text
JWT auth → Redis sliding window (5 / 10 s per user) → Gemini moderator (JSON) → Persist → Publish
```

- Every attempt counts against the rate limit, which also protects the Gemini quota from spam.
- The user message is JSON-encoded and wrapped in a prompt that tells the model to treat it purely as data.
- **Fail closed:** if Gemini times out, errors, or returns non-boolean JSON, the API returns `503 Service Unavailable` and nothing is stored or broadcast. Blocked messages return `422 Unprocessable Entity`.

### 3.5 AI Commentary & Grounded Ask-the-Match

I intentionally avoided ever asking the LLM to invent or remember match stats:

- **Commentary** runs asynchronously on a virtual thread so it never adds latency to scoring or WebSocket delivery. It receives only the facts of that single delivery and obeys a shared per-minute budget (`GEMINI_COMMENTARY_PER_MINUTE`, default `4`). Over budget or on any Gemini failure, it emits a deterministic template line tagged with `source: "template"`.
- **Ask-the-Match** uses Gemini twice, neither time as the source of truth:

```mermaid
flowchart LR
    Q["Fan question"] --> RL["Rate limit\n(3 / 10 s)"]
    RL --> C["Gemini Classifier\n(JSON intent)"]
    C -->|"UNSUPPORTED"| Refuse["'I can't determine that\nfrom the match data.'"]
    C -->|"SCORE / TOP_SCORER /\nBEST_BOWLER / BOUNDARIES /\nLAST_OVER"| SQL["PostgreSQL query\nfor current cycle & innings"]
    SQL --> Facts["Facts JSON"]
    Facts --> W["Gemini Answerer\n(phrase in 1-2 sentences)"]
    W --> Verify{"Every number in reply\npresent in Facts JSON?"}
    Verify -->|"Yes"| Out["Return AI phrasing\n(grounded: true)"]
    Verify -->|"No / Gemini failed"| Fallback["Return raw Facts JSON\n(grounded: true)"]
```

Known limit: the regex verifier checks numeric literals (`\d+(?:\.\d+)?`), not player names or qualitative phrases, and only covers the five supported intents.

---

## 4. Data Model

Defined in `apps/api/src/main/resources/schema.sql`:

```mermaid
erDiagram
    users ||--o{ predictions : "places"
    users ||--o{ chat_messages : "sends"
    balls ||--o| commentary : "described by (logical ball_seq)"

    balls {
        text match_id PK
        bigint seq PK
        int cycle
        int innings
        int over_no
        int ball_no
        text batter
        text bowler
        int runs_batter
        int runs_extras
        text extras_type
        boolean wicket
        boolean is_legal
        int runs
        int wickets
        int legal_balls
        int target
        int striker
        int partner
        timestamptz created_at
    }
    users {
        bigserial id PK
        text email UK
        text name
        text password_hash
        text role
    }
    predictions {
        bigserial id PK
        bigint user_id FK
        int cycle
        int innings
        int over_no
        text bucket
        int points
        timestamptz created_at
    }
    commentary {
        bigint ball_seq PK
        text text
        text source
    }
    chat_messages {
        bigserial id PK
        bigint user_id FK
        text text
        timestamptz created_at
    }
    sim_state {
        int id PK
        boolean running
    }
```

| Table | Primary Key / Unique | Notes |
|---|---|---|
| `balls` | PK `(match_id, seq)` | Immutable delivery log + cumulative scorecard state (`runs`, `wickets`, `legal_balls`, `target`, `striker`, `partner`) and `created_at` (used for latency measurement). |
| `users` | PK `id`, UNIQUE `email` | Stores BCrypt `password_hash` and `role` (`fan` or `admin`). |
| `predictions` | PK `id`, UNIQUE `(user_id, cycle, innings, over_no)` | FK `user_id -> users(id)`. `points` stays `NULL` until the over is scored or swept. |
| `commentary` | PK `ball_seq` | Stores `text` and `source` (`gemini` or `template`). Logically linked to `balls.seq` (no DB FK since `balls` has a composite PK). |
| `chat_messages` | PK `id` | FK `user_id -> users(id)`. Accepted messages only (rejected/unmoderated messages are never written). |
| `sim_state` | PK `id` | Single row (`id = 1`) persisting `running` across restarts and instances. |

### Redis Keys & Channels

| Key / Channel | Type | TTL | Purpose |
|---|---|---|---|
| `kb.events` | Pub/sub channel | — | Broadcasts JSON `ball`, `commentary`, and `chat` events to all API instances. |
| `kb:lb:<cycle>` | Sorted set (`ZSET`) | 1 day | Member = `user_id`, score = total points in that cycle. |
| `kb:rl:commentary` | Sorted set (`ZSET`) | 60 s | Shared per-minute budget for Gemini commentary. |
| `kb:rl:chat:<userId>` | Sorted set (`ZSET`) | 10 s | Sliding-window limiter via atomic Lua script (max 5). |
| `kb:rl:ask:<userId>` | Sorted set (`ZSET`) | 10 s | Sliding-window limiter via atomic Lua script (max 3). |

---

## 5. Key Tradeoffs

| Choice | Why I made it | Tradeoff |
|---|---|---|
| Native WebSockets instead of STOMP/Socket.IO | Matches the raw `/ws` contract and keeps framing tiny. | Had to write replay buffering and reconnection logic directly. |
| PostgreSQL advisory locks instead of ZooKeeper/Redis locks | Already running Postgres; automatic lock release on disconnect, zero extra infra. | Lock IDs (`7351`, `7352`) are currently hardcoded to `demo`. |
| Cumulative score columns on every `balls` row | Restart recovery and `latest()` reads are a single indexed query. | Slightly wider table; kept honest by a full-cycle recomputation test (`ApiTest`). |
| Per-client virtual thread + `ArrayBlockingQueue(1000)` | Isolates slow clients so one bad connection can't stall everyone else. | At 100k sockets, memory and byte-encoding overhead need load testing. |
| Plain `schema.sql` instead of Flyway | Faster to iterate while building a single-match app. | No versioned migrations for production schema evolution yet. |
| Redis leaderboard with DB fallback | Fast reads without scanning `predictions` on every refresh. | If Redis drops the key mid-cycle, scores can look partial until the cycle ends or the set is rebuilt. |
| `java-jwt` + `BCryptPasswordEncoder` directly | Less boilerplate than configuring full Spring Security filters. | Each protected handler calls `auth.who()` or `auth.admin()` explicitly. |

---

## 6. Scaling Path (Toward 100k Fans)

I documented the rough math and remaining bottlenecks in [docs/scaling.md](./docs/scaling.md). The short version:

- **Already handled:** single producer, Redis pub/sub fan-out, JSON serialized once per instance per message, bounded per-client queues, Redis leaderboard, and once-per-over UI refreshes with jitter.
- **What still needs work at 100k scale:**
  1. **Sockets & load balancers:** plan for 10–20 API instances (5k–10k sockets each) and multiple load balancers with raised file-descriptor limits.
  2. **Reconnect replay cache:** keep the latest few hundred balls in memory so restart reconnect storms don't slam PostgreSQL.
  3. **Global chat:** a single room doesn't work when thousands of users can send 5 messages per 10 s; shard rooms, throttle, or sample.
  4. **AI cost/quota:** add a cheap local pre-filter before Gemini chat moderation, and cache `ask` answers per `(intent, seq)` since the facts are identical for every fan at a given ball.
  5. **Multi-match support:** derive advisory lock keys and Redis channel names from `matchId`.

---

## 7. Security Notes

- Passwords are stored strictly as BCrypt hashes.
- Signup ignores any client-supplied `role` field and always creates a `fan`.
- `/api/matches/demo/simulate` enforces `admin` role server-side (`403` for fans).
- WebSocket CORS/origin pattern is restricted to `http://localhost:*` in `App.java` (update this before deploying to a real domain).
- Static web Nginx (`apps/web/nginx.conf`) sets `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and a strict `Content-Security-Policy` (`default-src 'self'; connect-src 'self' ws: wss:`).
