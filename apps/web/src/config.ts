export const API_URL = (import.meta.env.VITE_API_URL || "").replace(/\/+$/, "");

export function wsUrl(path: string): string {
  if (API_URL) return `${API_URL.replace(/^http/, "ws")}${path}`;
  const scheme = location.protocol === "https:" ? "wss" : "ws";
  return `${scheme}://${location.host}${path}`;
}
