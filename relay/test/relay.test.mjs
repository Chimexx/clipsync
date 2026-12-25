// Integration test: runs against `wrangler dev` started by this file.
import { spawn } from "node:child_process";
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { createHash, randomBytes } from "node:crypto";
import WebSocket from "ws";

const PORT = 8799;
const base = `http://127.0.0.1:${PORT}`;
let dev;
const hex = (n) => randomBytes(n).toString("hex");
const sha = (s) => createHash("sha256").update(s).digest("hex");
const b64u = (n) => randomBytes(n).toString("base64url");

async function call(user, path, { method = "GET", token, body } = {}) {
  const r = await fetch(base + path, {
    method,
    headers: { "x-user": user, ...(token ? { authorization: `Bearer ${token}` } : {}), "content-type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  let j = null; try { j = await r.json(); } catch {}
  return { status: r.status, body: j };
}

before(async () => {
  dev = spawn("npx", ["wrangler", "dev", "--port", String(PORT), "--local", "--persist-to", ".wrangler-test"],
    { stdio: "ignore", env: { ...process.env, WRANGLER_SEND_METRICS: "false", CI: "1" } });
  const deadline = Date.now() + 90000;
  for (;;) {
    try { if ((await fetch(base + "/")).ok) break; } catch {}
    if (Date.now() > deadline) throw new Error("wrangler did not start");
    await new Promise((r) => setTimeout(r, 500));
  }
});
after(() => { dev?.kill("SIGKILL"); });

async function pairUp() {
  const user = hex(16);
  const mac = { id: hex(16), token: b64u(32) };
  const phone = { id: hex(16), token: b64u(32) };
  const pairToken = hex(16);
  let r = await call(user, "/v1/pair/start", { method: "POST", body: { device: mac.id, tokenHash: sha(mac.token), pairTokenHash: sha(pairToken) } });
  assert.equal(r.status, 200);
  r = await call(user, "/v1/pair/complete", { method: "POST", body: { pairToken: "wrong", device: phone.id, tokenHash: sha(phone.token) } });
  assert.equal(r.status, 403);
  r = await call(user, "/v1/pair/complete", { method: "POST", body: { pairToken, device: phone.id, tokenHash: sha(phone.token) } });
  assert.equal(r.status, 200);
  assert.equal(r.body.mac, mac.id);
  r = await call(user, "/v1/pair/complete", { method: "POST", body: { pairToken, device: hex(16), tokenHash: sha("x") } });
  assert.equal(r.status, 403, "pair token is single use");
  return { user, mac, phone };
}

test("auth required, new user cannot be hijacked", async () => {
  const { user, mac } = await pairUp();
  assert.equal((await call(user, "/v1/pending")).status, 401);
  assert.equal((await call(user, "/v1/pending", { token: "nope" })).status, 401);
  const r = await call(user, "/v1/pair/start", { method: "POST", body: { device: hex(16), tokenHash: sha("evil"), pairTokenHash: sha("p") } });
  assert.equal(r.status, 401);
  const ok = await call(user, "/v1/pair/start", { method: "POST", token: mac.token, body: { device: mac.id, tokenHash: sha(mac.token), pairTokenHash: sha("p2") } });
  assert.equal(ok.status, 200);
});

test("phone to mac: websocket delivery, ack deletes", async () => {
  const { user, mac, phone } = await pairUp();
  const ws = new WebSocket(`ws://127.0.0.1:${PORT}/v1/connect?u=${user}`, { headers: { authorization: `Bearer ${mac.token}` } });
  const got = [];
  ws.on("message", (m) => { const j = JSON.parse(String(m)); if (j.type === "clip") got.push(j); });
  await new Promise((res, rej) => { ws.on("open", res); ws.on("error", rej); });
  const clip = { id: "clip-" + hex(6), ts: Date.now(), fp: hex(16), blob: "AAAA" };
  const r = await call(user, "/v1/clips", { method: "POST", token: phone.token, body: clip });
  assert.equal(r.status, 202); assert.equal(r.body.dup, false);
  await new Promise((r) => setTimeout(r, 400));
  assert.equal(got.length, 1);
  assert.equal(got[0].id, clip.id); assert.equal(got[0].from, phone.id);
  // Not echoed back to sender
  assert.deepEqual((await call(user, "/v1/pending", { token: phone.token })).body.clips, []);
  // Still pending for the Mac until acked
  assert.equal((await call(user, "/v1/pending", { token: mac.token })).body.clips.length, 1);
  ws.send(JSON.stringify({ type: "ack", ids: [clip.id] }));
  await new Promise((r) => setTimeout(r, 300));
  assert.equal((await call(user, "/v1/pending", { token: mac.token })).body.clips.length, 0);
  ws.close();
});

test("mac to phone: waits until phone collects and acks", async () => {
  const { user, mac, phone } = await pairUp();
  const clip = { id: "clip-" + hex(6), ts: Date.now(), fp: hex(16), blob: "BBBB" };
  assert.equal((await call(user, "/v1/clips", { method: "POST", token: mac.token, body: clip })).status, 202);
  const p = await call(user, "/v1/pending", { token: phone.token });
  assert.equal(p.body.clips.length, 1);
  assert.equal(p.body.clips[0].blob, "BBBB");
  // Another device's ack cannot delete it
  await call(user, "/v1/ack", { method: "POST", token: mac.token, body: { ids: [clip.id] } });
  assert.equal((await call(user, "/v1/pending", { token: phone.token })).body.clips.length, 1);
  const a = await call(user, "/v1/ack", { method: "POST", token: phone.token, body: { ids: [clip.id] } });
  assert.equal(a.body.deleted, 1);
  assert.equal((await call(user, "/v1/pending", { token: phone.token })).body.clips.length, 0);
});

test("duplicates: same fp again within 10 s and same id are dropped", async () => {
  const { user, mac, phone } = await pairUp();
  const fp = hex(16);
  const a = { id: "clip-" + hex(6), ts: 1, fp, blob: "CCCC" };
  assert.equal((await call(user, "/v1/clips", { method: "POST", token: phone.token, body: a })).body.dup, false);
  const b = { id: "clip-" + hex(6), ts: 2, fp, blob: "CCCC" };
  assert.equal((await call(user, "/v1/clips", { method: "POST", token: phone.token, body: b })).body.dup, true);
  const c = { id: a.id, ts: 3, fp: hex(16), blob: "DDDD" };
  assert.equal((await call(user, "/v1/clips", { method: "POST", token: phone.token, body: c })).body.dup, true);
  assert.equal((await call(user, "/v1/pending", { token: mac.token })).body.clips.length, 1);
});

test("re-pairing replaces the phone and clears pending clips", async () => {
  const { user, mac, phone } = await pairUp();
  const clip = { id: "clip-" + hex(6), ts: 1, fp: hex(16), blob: "EEEE" };
  await call(user, "/v1/clips", { method: "POST", token: mac.token, body: clip });
  const pairToken = hex(16);
  await call(user, "/v1/pair/start", { method: "POST", token: mac.token, body: { device: mac.id, tokenHash: sha(mac.token), pairTokenHash: sha(pairToken) } });
  const phone2 = { id: hex(16), token: b64u(32) };
  const r = await call(user, "/v1/pair/complete", { method: "POST", body: { pairToken, device: phone2.id, tokenHash: sha(phone2.token) } });
  assert.equal(r.status, 200);
  assert.equal((await call(user, "/v1/pending", { token: phone.token })).status, 401, "old phone locked out");
  assert.equal((await call(user, "/v1/pending", { token: phone2.token })).body.clips.length, 0);
});

test("mac to phone over the phone's own websocket (auto mode)", async () => {
  const { user, mac, phone } = await pairUp();
  const ws = new WebSocket(`ws://127.0.0.1:${PORT}/v1/connect?u=${user}`, { headers: { authorization: `Bearer ${phone.token}` } });
  const got = [];
  ws.on("message", (m) => { const j = JSON.parse(String(m)); if (j.type === "clip") got.push(j); });
  await new Promise((res, rej) => { ws.on("open", res); ws.on("error", rej); });
  const clip = { id: "clip-" + hex(6), ts: Date.now(), fp: hex(16), blob: "FFFF" };
  assert.equal((await call(user, "/v1/clips", { method: "POST", token: mac.token, body: clip })).status, 202);
  await new Promise((r) => setTimeout(r, 400));
  assert.equal(got.length, 1);
  assert.equal(got[0].id, clip.id);
  // The socket only announces it; the phone then fetches and acknowledges over HTTP.
  assert.equal((await call(user, "/v1/ack", { method: "POST", token: phone.token, body: { ids: [clip.id] } })).body.deleted, 1);
  ws.close();
});

const post = (user, dev, fp, extra = {}) =>
  call(user, "/v1/clips", { method: "POST", token: dev.token, body: { id: "clip-" + hex(6), ts: Date.now(), fp, blob: "AAAA", ...extra } });

test("copying A, B, A quickly delivers the second A", async () => {
  const { user, mac, phone } = await pairUp();
  const [a, b] = [hex(16), hex(16)];
  assert.equal((await post(user, phone, a)).body.dup, false);
  assert.equal((await post(user, phone, b)).body.dup, false);
  assert.equal((await post(user, phone, a)).body.dup, false, "the Mac holds B now, so A must go through");
  const fps = (await call(user, "/v1/pending", { token: mac.token })).body.clips.map((c) => c.fp);
  assert.deepEqual(fps, [a, b, a], "and in the order they were copied");
});

test("A from phone, B from Mac, A from phone again is not a duplicate", async () => {
  const { user, mac, phone } = await pairUp();
  const a = hex(16);
  await post(user, phone, a);
  await post(user, mac, hex(16));
  assert.equal((await post(user, phone, a)).body.dup, false);
});

test("retrying an id that was already delivered and acked never redelivers it", async () => {
  const { user, mac, phone } = await pairUp();
  const id = "clip-" + hex(6), fp = hex(16);
  await post(user, phone, fp, { id });
  await call(user, "/v1/ack", { method: "POST", token: mac.token, body: { ids: [id] } });
  await post(user, phone, hex(16));   // something newer, so the fingerprint check alone does not catch it
  assert.equal((await post(user, phone, fp, { id })).body.dup, true);
  assert.equal((await call(user, "/v1/pending", { token: mac.token })).body.clips.filter((c) => c.id === id).length, 0);
});

test("the Mac is told when the phone finishes pairing, live and on reconnect", async () => {
  const { user, mac, phone } = await pairUp();
  const open = async (tok) => {
    const ws = new WebSocket(`ws://127.0.0.1:${PORT}/v1/connect?u=${user}`, { headers: { authorization: `Bearer ${tok}` } });
    ws.msgs = []; ws.on("message", (m) => ws.msgs.push(JSON.parse(String(m))));
    await new Promise((res, rej) => { ws.on("open", res); ws.on("error", rej); });
    return ws;
  };
  const ws = await open(mac.token), oldPhone = await open(phone.token);
  const pairToken = hex(16);
  await call(user, "/v1/pair/start", { method: "POST", token: mac.token, body: { device: mac.id, tokenHash: sha(mac.token), pairTokenHash: sha(pairToken) } });
  await new Promise((r) => setTimeout(r, 200));
  assert.ok(!ws.msgs.some((m) => m.pair === sha(pairToken)), "not before the phone scans");
  await call(user, "/v1/pair/complete", { method: "POST", body: { pairToken, device: hex(16), tokenHash: sha("t") } });
  await new Promise((r) => setTimeout(r, 300));
  assert.ok(ws.msgs.some((m) => m.type === "paired" && m.pair === sha(pairToken)));
  assert.notEqual(oldPhone.readyState, WebSocket.OPEN, "old phone's socket gets a close frame");
  const ws2 = await open(mac.token);
  await new Promise((r) => setTimeout(r, 300));
  assert.ok(ws2.msgs.some((m) => m.type === "paired" && m.pair === sha(pairToken)));
  for (const w of [ws, ws2, oldPhone]) w.terminate();
});
