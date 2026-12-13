import { UserDO } from "./user";
export { UserDO };

export interface Env {
  USER: DurableObjectNamespace<UserDO>;
}

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    const url = new URL(req.url);
    if (url.pathname === "/") return new Response("clipsync relay", { status: 200 });
    if (!url.pathname.startsWith("/v1/")) return new Response("not found", { status: 404 });
    const user = req.headers.get("x-user") ?? url.searchParams.get("u") ?? "";
    if (!/^[0-9a-f]{32}$/.test(user)) return json({ error: "bad user" }, 400);
    const stub = env.USER.get(env.USER.idFromName(user));
    return stub.fetch(req);
  },
};

export function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}
