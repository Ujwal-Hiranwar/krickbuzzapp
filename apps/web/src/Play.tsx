import { useEffect, useState } from "react";
import { API_URL } from "./config";

async function api(path: string, token?: string, body?: unknown) {
  const res = await fetch(`${API_URL}${path}`, {
    method: body ? "POST" : "GET",
    headers: { ...(body ? { "Content-Type": "application/json" } : {}), ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.message || `Request failed (${res.status})`);
  return data;
}

export default function Play({ seq }: { seq?: string }) {
  const [session, setSession] = useState<any>(() => {
    try { return JSON.parse(localStorage.getItem("kb") || "null"); } catch { return null; }
  });
  const [mode, setMode] = useState("login");
  const [open, setOpen] = useState<any>(null);
  const [board, setBoard] = useState<any[]>([]);
  const [msg, setMsg] = useState("");

  useEffect(() => {
    // seq changes once per over; the delay spreads fans out so they don't all hit the API at the same instant
    const t = window.setTimeout(() => {
      api("/api/matches").then((m) => setOpen(m[0].openOver)).catch(() => {});
      api("/api/matches/demo/leaderboard").then(setBoard).catch(() => {});
    }, Math.random() * 1000);
    return () => clearTimeout(t);
  }, [seq]);

  async function authenticate(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    try {
      const s = await api(`/api/auth/${mode}`, undefined, Object.fromEntries(new FormData(e.currentTarget)));
      localStorage.setItem("kb", JSON.stringify(s));
      setSession(s); setMsg("");
    } catch (x: any) { setMsg(x.message); }
  }

  async function pick(bucket: string) {
    try {
      await api("/api/matches/demo/predictions", session.token, { innings: open.innings, over: open.over, bucket });
      setMsg(`Locked in ${bucket} for over ${open.over}`);
    } catch (x: any) {
      setMsg(x.message);
      if (x.message.includes("token")) logout();
    }
  }

  function logout() { localStorage.removeItem("kb"); setSession(null); }

  function control(action: string) {
    api("/api/matches/demo/simulate", session.token, { action })
      .then((r) => setMsg(r.running ? "Simulator running" : "Simulator stopped")).catch((x) => setMsg(x.message));
  }

  return (
    <section aria-label="Predictions">
      <h3>Predict the next over</h3>
      {!session ? (
        <form onSubmit={authenticate}>
          <input name="email" type="email" placeholder="Email" required />{" "}
          {mode === "signup" && <input name="name" placeholder="Name" required />}{" "}
          <input name="password" type="password" placeholder="Password (8+)" required minLength={8} />{" "}
          <button>{mode === "login" ? "Log in" : "Sign up"}</button>{" "}
          <button type="button" onClick={() => setMode(mode === "login" ? "signup" : "login")}>
            {mode === "login" ? "Need an account?" : "Have an account?"}
          </button>
        </form>
      ) : (
        <>
          <p>{session.user.name} · <button onClick={logout}>Log out</button></p>
          {session.user.role === "admin" && (
            <p>Simulator: <button onClick={() => control("start")}>Start</button> <button onClick={() => control("stop")}>Stop</button></p>
          )}
          {open ? <p>Over {open.over}, innings {open.innings}: total runs?</p> : <p>Next over opens after this one.</p>}
          {["0-5", "6-10", "11+"].map((b) => (
            <button key={b} disabled={!open} onClick={() => pick(b)}>{b}</button>
          ))}
        </>
      )}
      <p role="status">{msg}</p>
      <h3>Leaderboard</h3>
      {board.length === 0 ? <p>No scored predictions yet.</p> :
        <ol>{board.map((r) => <li key={r.name}>{r.name}: {r.points} pts ({r.predictions})</li>)}</ol>}
    </section>
  );
}
