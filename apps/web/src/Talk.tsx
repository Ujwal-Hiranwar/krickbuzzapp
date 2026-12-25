import { useEffect, useState } from "react";
import { API_URL } from "./config";

async function post(path: string, body: unknown) {
  let token: string | undefined;
  try { token = JSON.parse(localStorage.getItem("kb") || "null")?.token; } catch { /* ignore */ }
  if (!token) throw new Error("Log in first");
  const res = await fetch(`${API_URL}${path}`, { method: "POST", headers: { "Content-Type": "application/json", Authorization: `Bearer ${token}` }, body: JSON.stringify(body) });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.message || `Request failed (${res.status})`);
  return data;
}

export default function Talk() {
  const [msgs, setMsgs] = useState<any[]>([]);
  const [note, setNote] = useState("");
  const [answer, setAnswer] = useState("");

  useEffect(() => {
    fetch(`${API_URL}/api/matches/demo/chat`).then((r) => r.json()).then((rows) => setMsgs(rows.reverse())).catch(() => {});
    const on = (e: Event) => setMsgs((m) => {
      const c = (e as CustomEvent).detail;
      return m.some((x) => x.id === c.id) ? m : [...m, c].slice(-50);
    });
    window.addEventListener("kb-chat", on);
    return () => window.removeEventListener("kb-chat", on);
  }, []);

  async function send(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const form = e.currentTarget;
    try { await post("/api/matches/demo/chat", { text: new FormData(form).get("text") }); form.reset(); setNote(""); }
    catch (x: any) { setNote(x.message); }
  }

  async function ask(e: React.FormEvent<HTMLFormElement>) {
    e.preventDefault();
    const form = e.currentTarget;
    setAnswer("Thinking…");
    try { setAnswer((await post("/api/matches/demo/ask", { question: new FormData(form).get("question") })).answer); }
    catch (x: any) { setAnswer(x.message); }
  }

  return (
    <section aria-label="Chat and questions">
      <h3>Ask the match</h3>
      <form onSubmit={ask}><input name="question" placeholder="Who is the top scorer?" maxLength={200} required /> <button>Ask</button></form>
      <p role="status">{answer}</p>
      <h3>Chat</h3>
      <ul>{msgs.map((m) => <li key={m.id}><strong>{m.user}</strong>: {m.text}</li>)}</ul>
      <form onSubmit={send}><input name="text" placeholder="Say something" maxLength={200} required /> <button>Send</button></form>
      <p role="status">{note}</p>
    </section>
  );
}
