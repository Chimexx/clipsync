import { DurableObject } from "cloudflare:workers";
import type { Env } from "./index";

const MAX_BLOB = 100_000; // base64url chars; 64 KB text + overhead
const DAY = 24 * 3600 * 1000;
const EXPIRY_MS = 3 * DAY;
const DUP_WINDOW_MS = 10_000;
const PAIR_WINDOW_MS = 3 * 60 * 1000;

type Role = "mac" | "phone";
interface Device { id: string; role: Role }

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}

async function sha256Hex(s: string): Promise<string> {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function safeEq(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let r = 0;
  for (let i = 0; i < a.length; i++) r |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return r === 0;
}

const isHex = (s: unknown, n: number): s is string => typeof s === "string" && new RegExp(`^[0-9a-f]{${n}}$`).test(s);

export class UserDO extends DurableObject<Env> {
  private sql: SqlStorage;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, role TEXT NOT NULL, token_hash TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS pending (
        id TEXT PRIMARY KEY, to_device TEXT NOT NULL, from_device TEXT NOT NULL,
        fp TEXT NOT NULL, ts INTEGER NOT NULL, blob TEXT NOT NULL, created_at INTEGER NOT NULL);
      DROP TABLE IF EXISTS recent;
      CREATE TABLE IF NOT EXISTS seen (id TEXT PRIMARY KEY, at INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
    `);
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  // ---- helpers -----------------------------------------------------------
  private meta(k: string): string | undefined {
    const r = this.sql.exec("SELECT v FROM meta WHERE k=?", k).toArray()[0];
    return r ? (r.v as string) : undefined;
  }
  private setMeta(k: string, v: string) {
    this.sql.exec("INSERT INTO meta(k,v) VALUES(?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", k, v);
  }
  private devices(): Device[] {
    return this.sql.exec("SELECT id, role FROM devices").toArray().map((r) => ({ id: r.id as string, role: r.role as Role }));
  }
  private async auth(req: Request): Promise<Device | null> {
    const h = req.headers.get("authorization") ?? "";
    if (!h.startsWith("Bearer ")) return null;
    const hash = await sha256Hex(h.slice(7));
    for (const r of this.sql.exec("SELECT id, role, token_hash FROM devices").toArray()) {
      if (safeEq(r.token_hash as string, hash)) return { id: r.id as string, role: r.role as Role };
    }
    return null;
  }
  private other(d: Device): Device | undefined {
    return this.devices().find((x) => x.id !== d.id);
  }

  // ---- routing -----------------------------------------------------------
  async fetch(req: Request): Promise<Response> {
    const url = new URL(req.url);
    const path = url.pathname;
    try {
      if (path === "/v1/pair/start" && req.method === "POST") return await this.pairStart(req);
      if (path === "/v1/pair/complete" && req.method === "POST") return await this.pairComplete(req);
      const me = await this.auth(req);
      if (!me) return json({ error: "unauthorized" }, 401);
      if (path === "/v1/clips" && req.method === "POST") return await this.postClip(req, me);
      if (path === "/v1/pending" && req.method === "GET") return this.getPending(me);
      if (path === "/v1/ack" && req.method === "POST") return await this.ack(req, me);
      if (path === "/v1/connect" && req.headers.get("upgrade") === "websocket") return this.openSocket(me);
      return json({ error: "not found" }, 404);
    } catch (e) {
      // Only a malformed body is the client's fault. Clients drop a clip on 400, so anything else must be a 500 (retryable).
      if (e instanceof SyntaxError || e instanceof TypeError) return json({ error: "bad request" }, 400);
      console.error("relay error", e);
      return json({ error: "internal" }, 500);
    }
  }

  // ---- pairing -----------------------------------------------------------
  private async pairStart(req: Request): Promise<Response> {
    const b = (await req.json()) as { device?: string; tokenHash?: string; pairTokenHash?: string };
    if (!isHex(b.device, 32) || !isHex(b.tokenHash, 64) || !isHex(b.pairTokenHash, 64)) return json({ error: "bad body" }, 400);
    const existing = this.devices().find((d) => d.role === "mac");
    if (existing) {
      const me = await this.auth(req);
      if (!me || me.role !== "mac") return json({ error: "unauthorized" }, 401);
    } else {
      this.sql.exec("INSERT INTO devices(id, role, token_hash) VALUES(?, 'mac', ?)", b.device, b.tokenHash);
    }
    this.setMeta("pair_hash", b.pairTokenHash);
    this.setMeta("pair_until", String(Date.now() + PAIR_WINDOW_MS));
    return json({ ok: true });
  }

  private async pairComplete(req: Request): Promise<Response> {
    const b = (await req.json()) as { pairToken?: string; device?: string; tokenHash?: string };
    if (typeof b.pairToken !== "string" || !isHex(b.device, 32) || !isHex(b.tokenHash, 64)) return json({ error: "bad body" }, 400);
    const want = this.meta("pair_hash");
    const until = Number(this.meta("pair_until") ?? 0);
    if (!want || Date.now() > until || !safeEq(want, await sha256Hex(b.pairToken))) return json({ error: "forbidden" }, 403);
    const mac = this.devices().find((d) => d.role === "mac");
    if (!mac) return json({ error: "forbidden" }, 403);
    // One-time: burn the pairing token, replace any old phone, drop old clips.
    this.sql.exec("DELETE FROM meta WHERE k IN ('pair_hash','pair_until','last_clip')");
    const oldPhones = this.devices().filter((d) => d.role === "phone");
    this.sql.exec("DELETE FROM devices WHERE role='phone'");
    this.sql.exec("DELETE FROM pending");
    this.sql.exec("INSERT INTO devices(id, role, token_hash) VALUES(?, 'phone', ?)", b.device, b.tokenHash);
    this.setMeta("paired_hash", want);
    for (const p of oldPhones) for (const ws of this.ctx.getWebSockets(p.id)) { try { ws.close(1008, "replaced by a new phone"); } catch { /* */ } }
    this.deliver(mac.id, { type: "paired", pair: want });   // the Mac switches to the new keys only now
    return json({ mac: mac.id });
  }

  // ---- clips -------------------------------------------------------------
  private async postClip(req: Request, me: Device): Promise<Response> {
    const b = (await req.json()) as { id?: string; ts?: number; fp?: string; blob?: string };
    if (typeof b.id !== "string" || b.id.length < 8 || b.id.length > 64 || !/^[\w-]+$/.test(b.id)) return json({ error: "bad id" }, 400);
    if (!isHex(b.fp, 32) || typeof b.ts !== "number" || typeof b.blob !== "string" || b.blob.length > MAX_BLOB) return json({ error: "bad body" }, 400);
    const to = this.other(me);
    if (!to) return json({ error: "not paired" }, 409);
    const now = Date.now();

    const duplicate = () => json({ dup: true }, 202);
    // A retried upload (the phone never saw our answer) must not come back after it was delivered and acked.
    if (this.sql.exec("SELECT 1 FROM seen WHERE id=?", b.id).toArray().length > 0) return duplicate();
    // Same text again within 10 s is a duplicate only if nothing else was copied in between, on either device:
    // after A, B the other clipboard holds B, so a second A has to go through.
    const last = JSON.parse(this.meta("last_clip") ?? "null") as { device: string; fp: string; at: number } | null;
    if (last && last.device === me.id && last.fp === b.fp && now - last.at < DUP_WINDOW_MS) return duplicate();
    this.setMeta("last_clip", JSON.stringify({ device: me.id, fp: b.fp, at: now }));
    this.sql.exec("INSERT INTO seen(id, at) VALUES(?,?)", b.id, now);
    this.sql.exec(
      "INSERT OR IGNORE INTO pending(id,to_device,from_device,fp,ts,blob,created_at) VALUES(?,?,?,?,?,?,?)",
      b.id, to.id, me.id, b.fp, b.ts, b.blob, now,
    );
    await this.scheduleExpiry();
    this.deliver(to.id, { type: "clip", id: b.id, from: me.id, ts: b.ts, fp: b.fp, blob: b.blob });
    return json({ dup: false }, 202);
  }

  private deliver(deviceId: string, msg: unknown) {
    for (const ws of this.ctx.getWebSockets(deviceId)) {
      try { ws.send(JSON.stringify(msg)); } catch { /* socket gone */ }
    }
  }

  private getPending(me: Device): Response {
    const rows = this.sql
      .exec("SELECT id, from_device, ts, fp, blob FROM pending WHERE to_device=? ORDER BY created_at, rowid", me.id)
      .toArray();
    return json({ clips: rows.map((r) => ({ id: r.id, from: r.from_device, ts: r.ts, fp: r.fp, blob: r.blob })) });
  }

  private async ack(req: Request, me: Device): Promise<Response> {
    const b = (await req.json()) as { ids?: string[] };
    return json({ deleted: this.deleteAcked(me, b.ids) });
  }

  private deleteAcked(me: Device, ids: unknown): number {
    if (!Array.isArray(ids)) return 0;
    let n = 0;
    for (const id of ids.slice(0, 500)) {
      if (typeof id !== "string") continue;
      n += this.sql.exec("DELETE FROM pending WHERE id=? AND to_device=?", id, me.id).rowsWritten;
    }
    return n;
  }

  // ---- websocket -----------------------------------------------------
  private openSocket(me: Device): Response {
    const sockets = new WebSocketPair();
    const [client, server] = [sockets[0], sockets[1]];
    for (const old of this.ctx.getWebSockets(me.id)) { try { old.close(1000, "replaced"); } catch { /* */ } }
    this.ctx.acceptWebSocket(server, [me.id]);
    // Repeat the pairing notice in case the Mac was offline when the phone scanned the code.
    const pair = me.role === "mac" ? this.meta("paired_hash") : undefined;
    if (pair) server.send(JSON.stringify({ type: "paired", pair }));
    const rows = this.sql
      .exec("SELECT id, from_device, ts, fp, blob FROM pending WHERE to_device=? ORDER BY created_at, rowid", me.id)
      .toArray();
    for (const r of rows) {
      server.send(JSON.stringify({ type: "clip", id: r.id, from: r.from_device, ts: r.ts, fp: r.fp, blob: r.blob }));
    }
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, message: string | ArrayBuffer) {
    if (typeof message !== "string") return;
    const tags = this.ctx.getTags(ws);
    const dev = this.devices().find((d) => d.id === tags[0]);
    if (!dev) { ws.close(1008, "unknown device"); return; }
    try {
      const m = JSON.parse(message) as { type?: string; ids?: string[] };
      if (m.type === "ack") this.deleteAcked(dev, m.ids);
    } catch { /* ignore junk */ }
  }

  async webSocketClose(ws: WebSocket, code: number) {
    try { ws.close(code === 1005 ? 1000 : code, "bye"); } catch { /* already closed */ }
  }

  // ---- expiry ------------------------------------------------------------
  private async scheduleExpiry() {
    if ((await this.ctx.storage.getAlarm()) === null) await this.ctx.storage.setAlarm(Date.now() + DAY);
  }

  async alarm() {
    this.sql.exec("DELETE FROM pending WHERE created_at < ?", Date.now() - EXPIRY_MS);
    this.sql.exec("DELETE FROM seen WHERE at < ?", Date.now() - EXPIRY_MS - DAY);   // clients give up after 3 days
    const left = this.sql.exec("SELECT (SELECT COUNT(*) FROM pending) + (SELECT COUNT(*) FROM seen) AS n").toArray()[0].n as number;
    if (left > 0) await this.ctx.storage.setAlarm(Date.now() + DAY);
  }
}
