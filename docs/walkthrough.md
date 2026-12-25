# Walkthrough notes

## How does a reconnecting fan get missed balls?
- The browser remembers the last `seq` it processed (`apps/web/src/main.tsx`) and connects to `/ws?matchId=demo&since=<seq>`.
- `Hub` first puts the new client's queue where live balls are delivered, then reads every stored ball above `since` from PostgreSQL and sends them in order, then drains the queue. Anything already sent is skipped by `seq`.
- Balls are saved before they are published, so a ball is either in the database read, in the queue, or both. It is never in neither.
- A ball published through Redis can still be dropped. The client notices a jump in `seq` and reconnects, which replays the gap.
- A client that falls too far behind is disconnected rather than slowing others; it comes back the same way.
- Proof: `aReconnectingClientGetsEveryBallOnceInOrder` in `ApiTest`, and the gap and duplicate counts in `tests/load/LoadTest.java`.

## How do you stop AI from inventing statistics?
- Ask-the-match (`Ai.java`) uses Gemini twice, and neither time as the source of facts. First it only picks one of five question types. Then the application computes the numbers with SQL from stored balls. Gemini only words the answer.
- Every number in the reply is checked against the numbers in those facts. If one isn't there, the raw facts are returned instead.
- A question Gemini can't map to a supported type gets an explicit "can't determine that" answer, not a guess.
- Commentary sees only the facts of its own delivery, and a template line is used if Gemini is unavailable or over budget.
- Proof: `askedNumbersMustComeFromTheStoredFacts`.
- Limit: the check covers numbers, not names or claims like "a record". Questions are limited to five types.

## What breaks first at 100,000 fans?
Open connections and fan-out. The full reasoning, fixes already made and fixes still needed are in `docs/scaling.md`. In short:
- Already done: one producer, Redis fan-out, a bounded queue per client, JSON built once per message, a Redis leaderboard, and fans refreshing once per over with random delays.
- Still open: a global chat room cannot work at that size, moderation needs more Gemini quota or a local filter, and reconnect storms need an in-memory replay cache.
- Nothing has been measured at that scale yet. The first step is `tests/load/LoadTest.java` run from several machines.
