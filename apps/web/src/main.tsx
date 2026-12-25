import { useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import Play from "./Play";
import Talk from "./Talk";

type Ball = { seq: number; innings: number; over: number; ball: number; batter: string; bowler: string;
  runsBatter: number; runsExtras: number; extrasType: string | null; wicket: boolean;
  runs: number; wickets: number; legalBalls: number; target: number };

const describe = (b: Ball) => b.wicket ? "WICKET" : b.extrasType
  ? `${b.extrasType} +${b.runsBatter + b.runsExtras}` : `${b.runsBatter} run(s)`;

function App() {
  const [feed, setFeed] = useState<Ball[]>([]);
  const [online, setOnline] = useState(false);
  const [alert, setAlert] = useState("");
  const [notes, setNotes] = useState<Record<number, string>>({});

  useEffect(() => {
    let last = -1, stopped = false, socket: WebSocket, timer: number, delay = 500;
    async function connect() {
      try {
        if (last < 0) {
          const [match] = await (await fetch("/api/matches")).json();
          last = Math.max(match.lastSeq - 30, 0);
        }
      } catch { retry(); return; }
      if (stopped) return;
      const scheme = location.protocol === "https:" ? "wss" : "ws";
      socket = new WebSocket(`${scheme}://${location.host}/ws?matchId=demo&since=${last}`);
      socket.onopen = () => {
        setOnline(true); delay = 500;
        fetch(`/api/matches/demo/commentary?since=${last}`).then((r) => r.json())
          .then((rows) => setNotes((n) => ({ ...n, ...Object.fromEntries(rows.map((x: any) => [x.ballSeq, x.text])) }))).catch(() => {});
      };
      socket.onclose = () => { setOnline(false); retry(); };
      socket.onmessage = (e) => {
        const b: any = JSON.parse(e.data);
        if (b.type === "commentary") { setNotes((n) => ({ ...n, [b.ballSeq]: b.text })); return; }
        if (b.type === "chat") { window.dispatchEvent(new CustomEvent("kb-chat", { detail: b })); return; }
        if (b.seq <= last) return;
        if (b.seq > last + 1) { socket.close(); return; } // gap: reconnect and replay
        last = b.seq;
        setFeed((f) => [b, ...f].slice(0, 30));
        if (b.wicket || b.runsBatter >= 4) setAlert(`${describe(b)}, ${b.runs} for ${b.wickets}`);
      };
    }
    function retry() {
      if (stopped) return;
      timer = window.setTimeout(connect, delay * (0.5 + Math.random())); // jitter avoids reconnect stampedes
      delay = Math.min(delay * 2, 8000);
    }
    connect();
    return () => { stopped = true; clearTimeout(timer); socket?.close(); };
  }, []);

  const s = feed[0];
  return (
    <main>
      <h1>Krikbuzz Live</h1>
      <p role="status">{online ? "● Live" : "Reconnecting…"}</p>
      <p className="sr" aria-live="polite">{alert}</p>
      <Play seq={s ? `${s.innings}-${s.over}` : undefined} />
      <Talk />
      {!s ? <p>Waiting for the first ball…</p> : <>
        <h2>{s.runs}/{s.wickets}</h2>
        <p>Team {s.innings === 1 ? "A" : "B"} · {Math.floor(s.legalBalls / 6)}.{s.legalBalls % 6} overs
          · RR {s.legalBalls ? (s.runs * 6 / s.legalBalls).toFixed(2) : "0.00"}
          {s.target > 0 && ` · Target ${s.target}`}</p>
        <ul>{feed.map((b) => (
          <li key={b.seq}><strong>{b.over - 1}.{b.ball}</strong> {b.bowler} to {b.batter}: {describe(b)}{notes[b.seq] && <div><em>{notes[b.seq]}</em></div>}</li>
        ))}</ul>
      </>}
    </main>
  );
}

createRoot(document.getElementById("root")!).render(<App />);
