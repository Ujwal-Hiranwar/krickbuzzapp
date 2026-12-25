# Scaling Krikbuzz Live to 100,000 fans

Figures here are **estimates from reasoning, not measurements**. Validate them with `tests/load/LoadTest.java`, scaled out across several machines.

## What exists today
- One producer per match, chosen by a PostgreSQL advisory lock. Balls are stored first, then published.
- Redis pub/sub carries every event to every API instance. Each instance pushes to its own WebSocket clients.
- Each client has its own bounded queue and writer thread. A client that falls behind is dropped and reconnects with `since=<last seq>`.
- Rate limits for chat, ask and commentary are shared through Redis.

## The load, roughly
- 100,000 fans at about 0.4 balls a second is around 40,000 pushes a second, each a few hundred bytes. Commentary adds about the same count. Expect on the order of 200 Mbit/s outbound in total.
- Producing the match costs almost nothing: one row every 2.5 seconds, however many fans watch.
- Sockets, not CPU, are the limit. Plan for 10 to 20 API instances of 5,000 to 10,000 connections each, then adjust to what the load test shows. Raise file-descriptor limits, and use several load balancers since one proxy runs out of ports to a single upstream.

## Known bottlenecks, in order of importance
1. **Serialization per client.** Fixed: `Hub` now builds each message's JSON once per instance. Each socket send still encodes that text to bytes, so check what that costs in the load test.
2. **Leaderboard query.** Fixed when Redis is on: the top 20 come from a Redis sorted set updated as each over is scored, and the database query is the fallback when the set is empty or Redis is down. Gap: if Redis loses the set partway through a cycle, it shows partial scores until the cycle ends. Ties may also rank differently from the database query.
3. **Polling.** The web client now refreshes the open over and leaderboard once per over, with random delay, instead of once per ball. At this scale push those changes over the WebSocket instead.
4. **Reconnect storms.** After a server restart thousands of clients ask for replay together. Clients now add jitter. Also keep the latest few hundred balls in memory so replay skips the database, and close with a "restarting" code when draining a server.
5. **Chat.** A global room cannot show 100,000 people each sending 5 messages per 10 seconds. Shard into rooms, slow down or sample what is shown.
6. **Gemini.**
   - Commentary is one stream per match, so fan count doesn't affect it, but the 4-a-minute cap leaves most lines as templates.
   - Moderating every chat message needs a paid quota, or a cheap local filter first and Gemini only for unclear cases.
   - Ask-the-match facts are identical for every fan at a given ball, so cache the answer per question type and `seq`.

## Other matches
Take the advisory-lock key and Redis channel from the match id, so each match elects its own producer.

## Watch these
Open sockets per instance, queue depth, clients dropped for being slow, replay size, delivery latency (`createdAtMs` is on every ball), commentary fallback ratio, Gemini error rate.
