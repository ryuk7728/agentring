import { afterEach, describe, expect, it } from "vitest";
import { AGENT, pairDevice, setup } from "./helpers.js";

let cleanup: Array<() => Promise<unknown>> = [];
afterEach(async () => {
  for (const c of cleanup) await c();
  cleanup = [];
});

async function app() {
  const b = await setup();
  cleanup.push(() => b.app.close());
  return b;
}

const flush = () => new Promise((r) => setImmediate(r));
const types = (b: Awaited<ReturnType<typeof app>>) => b.ctx.events.list(0, 500).events.map((e) => e.type);

const GYM = { zone_id: "gym.enter", name: "Gym", lat: 19.1197, lng: 72.8468, radius_m: 200, triggers: ["enter"] };
const HOME = {
  zone_id: "home.exit",
  name: "Home",
  lat: 19.1,
  lng: 72.85,
  radius_m: 200,
  exit_radius_m: 50,
  triggers: ["exit"],
  wifi_bssids: ["aa:bb:cc:dd:ee:ff"],
};

describe("geo zones", () => {
  it("agent sets zones; phones read them; an unchanged PUT emits nothing; geo.zones pushed at normal priority", async () => {
    const b = await app();
    const dev = await pairDevice(b);

    const empty = await b.app.inject({ url: "/v1/geo/zones", headers: dev.headers });
    expect(empty.json()).toEqual({ zones: [], version: 0 });

    const put = await b.app.inject({ method: "PUT", url: "/v1/geo/zones", headers: AGENT, payload: { zones: [GYM, HOME] } });
    expect(put.statusCode).toBe(200);
    expect(put.json().version).toBe(1);
    await flush();

    const got = (await b.app.inject({ url: "/v1/geo/zones", headers: dev.headers })).json();
    expect(got).toEqual({ zones: [GYM, HOME], version: 1 });

    const again = await b.app.inject({ method: "PUT", url: "/v1/geo/zones", headers: AGENT, payload: { zones: [GYM, HOME] } });
    expect(again.json().version).toBe(1);
    expect(types(b).filter((t) => t === "geo.zones")).toHaveLength(1);

    // The event never carries coordinates.
    const ev = b.ctx.events.list(0, 500).events.find((e) => e.type === "geo.zones")!;
    expect(JSON.stringify(ev)).not.toContain("19.1");

    const pushed = b.push.sent.find((s) => JSON.parse(s.payload.event!).type === "geo.zones")!;
    expect(pushed.opts.highPriority).toBe(false);
  });

  it("only the agent may set zones; bad zones are rejected", async () => {
    const b = await app();
    const dev = await pairDevice(b);
    const byPhone = await b.app.inject({ method: "PUT", url: "/v1/geo/zones", headers: dev.headers, payload: { zones: [GYM] } });
    expect(byPhone.statusCode).toBe(403);
    const dup = await b.app.inject({ method: "PUT", url: "/v1/geo/zones", headers: AGENT, payload: { zones: [GYM, GYM] } });
    expect(dup.statusCode).toBe(400);
    const tiny = await b.app.inject({
      method: "PUT",
      url: "/v1/geo/zones",
      headers: AGENT,
      payload: { zones: [{ ...GYM, radius_m: 5 }] },
    });
    expect(tiny.statusCode).toBe(400);
    const noAuth = await b.app.inject({ url: "/v1/geo/zones" });
    expect(noAuth.statusCode).toBe(401);
  });
});

describe("geo transitions", () => {
  it("a phone reports entering a zone; the agent gets geo.transition with no position", async () => {
    const b = await app();
    const dev = await pairDevice(b);
    await b.app.inject({ method: "PUT", url: "/v1/geo/zones", headers: AGENT, payload: { zones: [GYM] } });

    const at = Date.now() - 1000;
    const r = await b.app.inject({
      method: "POST",
      url: "/v1/geo/transitions",
      headers: dev.headers,
      payload: { zone_id: "gym.enter", transition: "enter", at, via: "gps" },
    });
    expect(r.statusCode).toBe(204);
    const ev = b.ctx.events.list(0, 500).events.find((e) => e.type === "geo.transition")!;
    expect(ev).toMatchObject({ zone_id: "gym.enter", transition: "enter", at, via: "gps", device_id: dev.device_id });

    const unknown = await b.app.inject({
      method: "POST",
      url: "/v1/geo/transitions",
      headers: dev.headers,
      payload: { zone_id: "nope", transition: "enter", at },
    });
    expect(unknown.statusCode).toBe(404);

    const byAgent = await b.app.inject({
      method: "POST",
      url: "/v1/geo/transitions",
      headers: AGENT,
      payload: { zone_id: "gym.enter", transition: "enter", at },
    });
    expect(byAgent.statusCode).toBe(403);
  });
});

describe("geo locate", () => {
  it("agent asks, the first phone answers, the answer is only readable through the API", async () => {
    const b = await app();
    const a = await pairDevice(b, "Phone A", "tok-a");
    const c = await pairDevice(b, "Phone B", "tok-b");

    const req = await b.app.inject({ method: "POST", url: "/v1/geo/locate", headers: AGENT });
    expect(req.statusCode).toBe(201);
    const { request_id, state } = req.json();
    expect(request_id).toMatch(/^loc_[0-9A-Z]{26}$/);
    expect(state).toBe("pending");
    await flush();
    const pushed = b.push.sent.filter((s) => JSON.parse(s.payload.event!).type === "geo.locate");
    expect(pushed).toHaveLength(2);
    expect(pushed[0]!.opts.highPriority).toBe(true);

    const answer = { lat: 19.1, lng: 72.85, accuracy_m: 12, at: Date.now(), wifi_bssid: "aa:bb:cc:dd:ee:ff", wifi_ssid: "Home" };
    const r = await b.app.inject({ method: "POST", url: `/v1/geo/locate/${request_id}`, headers: a.headers, payload: answer });
    expect(r.statusCode).toBe(204);
    // A second phone is too late: ignored, not an error.
    const late = await b.app.inject({
      method: "POST",
      url: `/v1/geo/locate/${request_id}`,
      headers: c.headers,
      payload: { ...answer, lat: 1 },
    });
    expect(late.statusCode).toBe(204);

    const res = (await b.app.inject({ url: `/v1/geo/locate/${request_id}`, headers: AGENT })).json();
    expect(res).toMatchObject({ state: "done", lat: 19.1, lng: 72.85, accuracy_m: 12, device_id: a.device_id });

    const located = b.ctx.events.list(0, 500).events.filter((e) => e.type === "geo.located");
    expect(located).toHaveLength(1);
    expect(located[0]).toMatchObject({ request_id, ok: true });
    expect(JSON.stringify(located[0])).not.toContain("19.1");

    // Phones can't read answers.
    const peek = await b.app.inject({ url: `/v1/geo/locate/${request_id}`, headers: c.headers });
    expect(peek.statusCode).toBe(403);
  });

  it("a phone can answer with an error; a position needs lat and lng", async () => {
    const b = await app();
    const dev = await pairDevice(b);
    const { request_id } = (await b.app.inject({ method: "POST", url: "/v1/geo/locate", headers: AGENT })).json();
    const half = await b.app.inject({
      method: "POST",
      url: `/v1/geo/locate/${request_id}`,
      headers: dev.headers,
      payload: { lat: 1 },
    });
    expect(half.statusCode).toBe(400);
    await b.app.inject({
      method: "POST",
      url: `/v1/geo/locate/${request_id}`,
      headers: dev.headers,
      payload: { error: "no_permission" },
    });
    const res = (await b.app.inject({ url: `/v1/geo/locate/${request_id}`, headers: AGENT })).json();
    expect(res).toMatchObject({ state: "failed", error: "no_permission" });
    expect(b.ctx.events.list(0, 500).events.find((e) => e.type === "geo.located")).toMatchObject({ ok: false });
  });

  it("unknown requests are 404", async () => {
    const b = await app();
    const r = await b.app.inject({ url: "/v1/geo/locate/loc_01JB000000000000000000000H", headers: AGENT });
    expect(r.statusCode).toBe(404);
  });
});
