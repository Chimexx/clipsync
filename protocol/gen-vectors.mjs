// Regenerates vectors.json. Run: node protocol/gen-vectors.mjs
import { webcrypto as c } from "node:crypto";
import { writeFileSync } from "node:fs";
const hex = (b) => Buffer.from(b).toString("hex");
const b64u = (b) => Buffer.from(b).toString("base64url");
const enc = new TextEncoder();
const master = Uint8Array.from({ length: 32 }, (_, i) => i);
const base = await c.subtle.importKey("raw", master, "HKDF", false, ["deriveBits"]);
const derive = async (info) => new Uint8Array(await c.subtle.deriveBits(
  { name: "HKDF", hash: "SHA-256", salt: enc.encode("clipsync-v1"), info: enc.encode(info) }, base, 256));
const encKey = await derive("enc");
const fpKey = await derive("fp");
const hmacKey = await c.subtle.importKey("raw", fpKey, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
const aesKey = await c.subtle.importKey("raw", encKey, "AES-GCM", false, ["encrypt"]);
const texts = ["hello", "Zürich ✓ 日本語 😀", "line1\nline2\ttab"];
const cases = [];
for (const [n, text] of texts.entries()) {
  const id = `clip-${n}`, from = `dev${n}`, ts = 1700000000000 + n;
  const fp = hex(new Uint8Array(await c.subtle.sign("HMAC", hmacKey, enc.encode(text))).slice(0, 16));
  const nonce = Uint8Array.from({ length: 12 }, (_, i) => 100 + n + i);
  const aad = enc.encode(`clipsync1|${id}|${from}|${ts}`);
  const ct = new Uint8Array(await c.subtle.encrypt({ name: "AES-GCM", iv: nonce, additionalData: aad, tagLength: 128 }, aesKey, enc.encode(text)));
  const blob = b64u(Uint8Array.from([1, ...nonce, ...ct]));
  cases.push({ text, id, from, ts, fp, nonceHex: hex(nonce), blob });
}
writeFileSync(new URL("./vectors.json", import.meta.url), JSON.stringify({
  masterHex: hex(master), encKeyHex: hex(encKey), fpKeyHex: hex(fpKey), cases }, null, 2) + "\n");
console.log("ok");
