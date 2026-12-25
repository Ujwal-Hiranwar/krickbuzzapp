# Krikbuzz Live

I built **Krikbuzz Live** as a real-time, mobile-first cricket match centre backed by a simulated T20 match that never stops. Fans can follow every ball live, predict the next over's total, compete on a leaderboard, chat with AI moderation, and ask questions grounded in the actual match data.

The parts I focused on most were keeping every client in sync with zero lost or duplicated balls across reconnects, running multiple API instances safely with a single producer, and making sure the AI layer never makes up stats.

For the full system design, sequence diagrams, schema, and locking details, see [ARCHITECTURE.md](./ARCHITECTURE.md).

---

## Features

- **Continuous T20 simulator** — produces a delivery every 2.5 seconds (dots, runs, fours, sixes, wickets, wides, no-balls, leg byes) and rolls straight into the next innings and next cycle when a match ends. All state lives in PostgreSQL, so restarts resume mid-over.
- **Realtime feed & gapless replay** — native WebSockets (`/ws`) with sequence numbers (`seq`). Reconnecting clients pass their last `seq`; the server buffers live balls while replaying missed ones from PostgreSQL, so nothing is dropped or duplicated.
- **Over predictions & leaderboard** — fans pick `0-5`, `6-10`, or `11+` for the next over only. Exact hits score 10, adjacent scores 3 (`0-5` and `11+` aren't adjacent), and scoring is idempotent. Top-20 leaderboard runs off a Redis sorted set with PostgreSQL fallback.
- **Moderated fan chat** — JWT-authenticated, sliding-window rate limited (5 messages per 10 s), and moderated by Gemini before saving or broadcasting. Fails closed (`503`) if moderation is down.
- **AI commentary (rate-capped)** — generated asynchronously on virtual threads from only the current ball's facts. Capped per minute to protect API quota and falls back to template lines when over budget or unavailable.
- **Grounded Ask-the-Match Q&A** — Gemini classifies the question into one of five supported intents, PostgreSQL computes the numbers, Gemini words the reply, and a number check verifies every digit in the answer came from the query output.
- **Multi-instance ready** — Docker Compose runs two Spring Boot API instances behind Nginx with a PostgreSQL advisory lock for single-producer election and Redis pub/sub for fan-out and shared rate limits.
- **Accessible web UI** — React + TypeScript client with exponential-backoff reconnects (plus jitter), keyboard-friendly forms, and a polite `aria-live` region announcing wickets and boundaries.

---

## Tech Stack

- **Backend:** Java 21, Spring Boot 3.5.6 (Web, WebSocket, JDBC, Data Redis), `java-jwt` (HMAC256), BCrypt
- **Frontend:** React 18, TypeScript, Vite 5
- **Data & Messaging:** PostgreSQL 17, Redis 7
- **Reverse Proxy & Runtime:** Nginx 1.27, Docker Compose
- **Testing:** JUnit 5, Spring Boot Testcontainers (PostgreSQL), standalone JDK 21 WebSocket load tester
- **AI:** Google Gemini REST API (`generateContent`), pluggable model via env

---

## Quick Start (Docker Compose)

1. Copy the env template and fill in your values:
   ```bash
   cp .env.example .env
   ```
   Set at least `JWT_SECRET`, `ADMIN_EMAIL`, and `ADMIN_PASSWORD`. Add `GEMINI_API_KEY` if you want live AI commentary, chat moderation, and Q&A.

   > **Note:** Check the model name in Google AI Studio and update `GEMINI_MODEL` if needed. Without `GEMINI_API_KEY`, the app still runs: commentary uses template lines, and chat / ask-the-match return `503`.

2. Start the full stack (PostgreSQL, Redis, `api`, `api2`, Nginx proxy, and React web build):
   ```bash
   docker compose up --build
   ```

3. Open the app:
   - **Web UI:** http://localhost:5173
   - **API / Proxy:** http://localhost:8080
   - **Health check:** http://localhost:8080/api/health

Default local admin (only used as fallback if not set in `.env`): `admin@krikbuzz.live` / `change-me-admin-1`. For anything outside local dev, always set strong values in `.env` and never commit it.

---

## Running Locally Without Docker

You need PostgreSQL on `localhost:5432` (database `krikbuzz`, user `postgres`, password `krikbuzz` — or override `DB_URL`) and optionally Redis if you enable it.

**Backend:**
```bash
cd apps/api
JWT_SECRET=your-random-secret \
ADMIN_EMAIL=admin@krikbuzz.live \
ADMIN_PASSWORD=your-admin-password \
REDIS_ENABLED=false \
mvn spring-boot:run
```

**Frontend (with Vite hot reload, proxying `/api` and `/ws` to `http://localhost:8080`):**
```bash
cd apps/web
npm install
npm run dev
```

You can point the Vite dev proxy at another backend by setting `API_URL`.

---

## Environment Variables

| Variable | Default | Purpose |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/krikbuzz` | PostgreSQL JDBC URL (Docker Compose sets `db:5432`) |
| `JWT_SECRET` | *(required)* | HMAC256 secret used to sign and verify JWTs (12 h expiry) |
| `ADMIN_EMAIL` | *(empty)* | Seeds an `admin` user on startup when paired with `ADMIN_PASSWORD` |
| `ADMIN_PASSWORD` | *(empty)* | Password for the seeded admin account |
| `GEMINI_API_KEY` | *(empty)* | Google AI Studio key for Gemini calls |
| `GEMINI_MODEL` | `gemini-3.5-flash-lite` | Gemini model ID used in the `generateContent` endpoint |
| `GEMINI_COMMENTARY_PER_MINUTE` | `4` | Per-minute cap on Gemini commentary calls before falling back to templates |
| `REDIS_ENABLED` | `false` (`true` in Compose) | Enables Redis pub/sub, leaderboard sorted set, and shared rate limits |
| `REDIS_HOST` | `localhost` (`redis` in Compose) | Redis hostname |

> If you change `JWT_SECRET`, existing browser tokens become invalid — log out and log back in. Also, seeding the admin user only updates `role='admin'` on email conflict; it does not overwrite an existing user's password hash in PostgreSQL.

---

## Test Logins

| Role | Email | Password | Notes |
|---|---|---|---|
| **Admin** | `admin@krikbuzz.live` *(or your `.env` `ADMIN_EMAIL`)* | `change-me-admin-1` *(Docker Compose fallback; override via `.env` `ADMIN_PASSWORD`)* | Seeded on startup when both `ADMIN_EMAIL` and `ADMIN_PASSWORD` are non-blank. Grants access to `POST /api/matches/demo/simulate`. |
| **Fan** | *(create your own via signup)* | *(8+ characters)* | No default fan account is seeded. Click **Need an account?** in the UI or call `POST /api/auth/signup`. Signup ignores any supplied `role` and always assigns `fan`. |

Test suite dummy credentials in `apps/api/src/test/java/live/krikbuzz/ApiTest.java` (`admin@test.dev` / `admin-pass-123`) are only used inside ephemeral Testcontainers runs.

---

## Feature Status

| Feature | Status | Notes |
|---|---|---|
| Continuous T20 match simulator | Done | Persists every delivery to PostgreSQL; resumes mid-over after restarts; rolls across innings and cycles. |
| Single-producer leader election | Done | PostgreSQL session-level advisory lock (`7351`) prevents duplicate simulation across `api` and `api2`. |
| Live WebSocket feed & gapless replay | Done | `/ws?matchId=demo&since=<seq>` merges DB replay with a bounded per-client queue (`1000`); verified under mid-replay insert hook in `ApiTest`. |
| Multi-instance fan-out | Done | Redis pub/sub (`kb.events`) across `api` + `api2` behind Nginx; standalone in-memory mode when `REDIS_ENABLED=false`. |
| Auth (JWT + BCrypt) & admin guard | Done | HMAC256 JWT (12 h TTL), BCrypt passwords, `role` forced to `fan` on signup, `403` for non-admins on `/simulate`. |
| Next-over predictions & idempotent scoring | Done | Advisory xact lock (`7352`) + `UNIQUE` constraint prevent race conditions and duplicates; `points IS NULL` guard keeps scoring idempotent. |
| Top-20 leaderboard | Done | Redis sorted set (`kb:lb:<cycle>`) with PostgreSQL fallback. |
| AI commentary (rate-capped + fallback) | Done | Async virtual thread, shared per-minute cap (`GEMINI_COMMENTARY_PER_MINUTE`), template fallback when capped or offline. |
| Moderated fan chat | Done | Rate limited (5 / 10 s), Gemini JSON moderation, fails closed (`503`) if moderation is unavailable. |
| Grounded Ask-the-Match Q&A | Partial | Supports 5 SQL-backed intents with numeric literal verification. Does not yet verify player names or qualitative claims. |
| Accessibility & reconnect UX | Partial | Polite `aria-live` announcements and exponential backoff with jitter; `Talk.tsx` does not yet auto-logout on expired tokens like `Play.tsx`. |
| Multi-match support | Not started | Advisory locks (`7351`, `7352`) and Redis channel (`kb.events`) are currently scoped to `demo`. |
| Versioned DB migrations (Flyway) | Not started | Uses `schema.sql` with `spring.sql.init.mode=always`. |
| 100k-fan load validation | Not started | `tests/load/LoadTest.java` is included, but only single-machine reasoning exists in [docs/scaling.md](./docs/scaling.md). |
| GitHub Actions CI | Done | `.github/workflows/ci.yml` runs `mvn -B verify` (API) and `npm install && npm run build` (Web). |

---

## API Overview

| Method & Path | Auth | Description |
|---|---|---|
| `GET /api/health` | Public | Returns `{"status":"ok"}` |
| `GET /api/matches` | Public | Match status, latest `seq`, current score, and currently open prediction over |
| `GET /api/matches/demo/balls?since=0` | Public | Ball history with `seq > since` in ascending order |
| `WS /ws?matchId=demo&since=0` | Public | Live stream of `ball`, `commentary`, and `chat` events with gapless replay |
| `POST /api/auth/signup` | Public | Creates a `fan` account (`role` field is ignored) and returns `{token, user}` |
| `POST /api/auth/login` | Public | Authenticates and returns `{token, user}` |
| `POST /api/matches/demo/predictions` | Fan | `{innings, over, bucket}` — locks in a prediction for the next over only |
| `GET /api/matches/demo/leaderboard` | Public | Top 20 players for the current match cycle |
| `GET /api/matches/demo/commentary?since=0` | Public | Stored commentary lines with `ballSeq > since` |
| `GET /api/matches/demo/chat` | Public | Last 30 accepted chat messages |
| `POST /api/matches/demo/chat` | Fan | `{text}` — rate limited (5 / 10 s), moderated, saved, and broadcast |
| `POST /api/matches/demo/ask` | Fan | `{question}` — rate limited (3 / 10 s), returns grounded `{answer, grounded}` |
| `POST /api/matches/demo/simulate` | Admin | `{"action":"start" \| "stop"}` — pauses or resumes the simulator |

---

## Testing & Load Testing

**Integration & unit tests** (requires Docker for PostgreSQL Testcontainers):
```bash
cd apps/api
mvn test
```

Key behaviors covered in `ApiTest.java` and `ScoringTest.java`:
- Full-cycle scorecard consistency recomputed from raw stored balls
- Reconnecting client replay with no missing or duplicate balls (including a test hook that inserts a ball mid-replay)
- Concurrent duplicate predictions and late over rejections
- Chat rate limiting and fail-closed moderation
- Ask-the-match number grounding verification with stubbed Gemini responses
- Admin-only guard on `/simulate`

**WebSocket load test** (with the stack running, JDK 21, zero external deps):
```bash
java tests/load/LoadTest.java http://localhost:8080 50 60
```
Opens 50 concurrent WebSocket clients for 60 seconds and reports gaps, duplicates, and delivery latency using each ball's `createdAtMs`.

---

## Project Structure

```text
.
├── apps/
│   ├── api/                 # Spring Boot 3.5 backend (Java 21)
│   │   └── src/main/java/live/krikbuzz/
│   │       ├── Api.java         # Health, matches, and ball history endpoints
│   │       ├── App.java         # Spring Boot entry, Redis listener, WebSocket config
│   │       ├── Auth.java        # JWT signup/login, BCrypt, admin seeding
│   │       ├── Balls.java       # Ball queries, open-over calc, advisory xact lock
│   │       ├── Board.java       # Idempotent scoring & Redis/DB leaderboard
│   │       ├── Hub.java         # WebSocket fan-out, replay merge, per-client queues
│   │       ├── Leader.java      # PostgreSQL advisory lock for single producer
│   │       ├── Play.java        # Predictions, leaderboard, admin simulate endpoints
│   │       ├── Simulator.java   # Continuous T20 ball generator
│   │       ├── Ai.java          # Commentary, moderated chat, grounded Q&A
│   │       └── Gemini.java      # Thin REST client for Gemini generateContent
│   └── web/                 # React 18 + TypeScript + Vite frontend
│       └── src/
│           ├── main.tsx         # WebSocket client, replay/reconnect, scoreboard
│           ├── Play.tsx         # Auth UI, predictions, leaderboard, admin controls
│           └── Talk.tsx         # Ask-the-match Q&A and live chat
├── deploy/nginx.conf        # Load balancer config for api + api2 (HTTP + WS)
├── docker-compose.yml       # Local multi-instance stack
├── docs/
│   ├── scaling.md           # Reasoning on scaling to 100k concurrent fans
│   └── walkthrough.md       # Short answers to the core design questions
└── tests/load/LoadTest.java # Multi-client WebSocket latency & integrity test
```

---

## Known Limitations & What I'd Improve Next

I kept the build focused and honest about what isn't production-hardened yet:

- **Single demo match only** — advisory lock keys (`7351`, `7352`) and the Redis channel (`kb.events`) are fixed for `demo`; multi-match support means keying them by `matchId`.
- **Single-instance vs. 100k scale** — I wrote down the bottlenecks and rough numbers in [docs/scaling.md](./docs/scaling.md). Global chat, full Gemini moderation volume, and reconnect-storm DB replays would all need redesign before hitting 100k fans.
- **Number grounding limits** — Ask-the-match verifies numbers strictly against SQL facts, but it doesn't verify player names or qualitative claims (like "a record"), and it only supports five question intents.
- **Schema management** — I used plain `schema.sql` with `spring.sql.init.mode=always` instead of Flyway to stay lean.
- **Token UX in chat/ask** — `Play.tsx` logs out automatically on invalid/expired tokens, while `Talk.tsx` currently just prints the error message.

---

## AI Usage Log

This project uses AI in two distinct ways:

1. **Runtime AI (product features):** Google Gemini `generateContent` (`Gemini.java`, `Ai.java`) powers live ball commentary (with template fallback), fail-closed fan chat moderation, and Ask-the-Match intent classification + phrasing (with SQL facts and numeric verification).
2. **Development AI assistance:** Record the sessions, tools, prompts, and verification steps used while building this repository below before submitting or sharing.

| Date | Tool / Model | Task / Area | Prompt Summary | Accepted / Modified | How Verified |
|---|---|---|---|---|---|
| 2026-12-25 | Gemini (Antigravity CLI) | Repo push readiness check | Audit `.gitignore`, scan for secrets, and add missing README/ARCHITECTURE sections | Updated `.gitignore`, `README.md`, and `ARCHITECTURE.md` | Checked files with secret grep scan and inspected `git status` (not yet a git repo) |
| *YYYY-MM-DD* | *e.g., Claude / Copilot / Gemini* | *Add earlier build sessions here* | *Summary of what you asked* | *What you kept vs. changed* | *Tests / manual check run* |

---

## Further Reading

- [ARCHITECTURE.md](./ARCHITECTURE.md) — system diagrams, data flows, database schema, Redis layout, and design tradeoffs
- [docs/scaling.md](./docs/scaling.md) — back-of-the-envelope analysis for scaling to 100,000 fans
- [docs/walkthrough.md](./docs/walkthrough.md) — quick walkthrough of reconnects, grounded AI, and scale bottlenecks
# krickbuzzapp
