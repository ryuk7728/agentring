import type { FastifyInstance } from "fastify";
import { type Ctx, principal, requireAuth } from "../context.js";
import { ApiError, notFound } from "../errors.js";
import { newId } from "../ids.js";
import type { Schemas } from "../protocol.js";

type Zone = Schemas["Zone"];
type ZoneList = Schemas["ZoneList"];
type LocateAnswer = Schemas["LocateAnswer"];
type LocateResult = Schemas["LocateResult"];

/** How long a phone has to answer a locate request, and how long the answer is kept. */
export const LOCATE_TTL_S = 600;

interface LocateRow {
  request_id: string;
  created_at: number;
  expires_at: number;
  answer: string | null;
  device_id: string | null;
}

const COORD = { type: "number" } as const;
const BSSID = { type: "string", pattern: "^[0-9a-f]{2}(:[0-9a-f]{2}){5}$" } as const;
const TRANSITION = { type: "string", enum: ["enter", "exit"] } as const;
const ZONE_ID = { type: "string", pattern: "^[A-Za-z0-9_.-]{1,64}$" } as const;

const zoneSchema = {
  type: "object",
  additionalProperties: false,
  required: ["zone_id", "name", "lat", "lng", "radius_m", "triggers"],
  properties: {
    zone_id: ZONE_ID,
    name: { type: "string", minLength: 1, maxLength: 80 },
    lat: { ...COORD, minimum: -90, maximum: 90 },
    lng: { ...COORD, minimum: -180, maximum: 180 },
    radius_m: { type: "number", minimum: 20, maximum: 5000 },
    exit_radius_m: { type: "number", minimum: 20, maximum: 5000 },
    triggers: { type: "array", minItems: 1, uniqueItems: true, items: TRANSITION },
    wifi_bssids: { type: "array", maxItems: 16, items: BSSID },
  },
} as const;

const badRequest = (msg: string) => new ApiError(400, "invalid_request", msg);

/**
 * Location reminders (docs/protocol.md#location-reminders). The agent sets the zones; phones watch
 * them and report crossing them. Positions are never written to the event log: zones live in their
 * own table and a locate answer is kept only until it expires.
 */
export function geoRoutes(app: FastifyInstance, ctx: Ctx): void {
  const { db, events } = ctx;
  const anyone = requireAuth(ctx, "agent", "device");
  const agentOnly = requireAuth(ctx, "agent");
  const deviceOnly = requireAuth(ctx, "device");

  const readZones = (): ZoneList => {
    const row = db.prepare("SELECT body, version FROM geo_zones WHERE id = 1").get() as
      | { body: string; version: number }
      | undefined;
    return row ? { zones: JSON.parse(row.body) as Zone[], version: row.version } : { zones: [], version: 0 };
  };

  const purgeLocates = () => db.prepare("DELETE FROM geo_locates WHERE expires_at < ?").run(Date.now());

  const locateResult = (r: LocateRow): LocateResult => {
    const base = { request_id: r.request_id, expires_at: r.expires_at };
    if (!r.answer) return { ...base, state: Date.now() > r.expires_at ? "failed" : "pending", ...(Date.now() > r.expires_at ? { error: "timeout" } : {}) };
    const a = JSON.parse(r.answer) as LocateAnswer;
    const ok = a.error === undefined;
    return { ...base, ...a, state: ok ? "done" : "failed", ...(r.device_id ? { device_id: r.device_id } : {}) };
  };

  app.get("/v1/geo/zones", { preHandler: anyone }, async () => readZones());

  app.put<{ Body: { zones: Zone[] } }>(
    "/v1/geo/zones",
    {
      preHandler: agentOnly,
      schema: {
        body: {
          type: "object",
          additionalProperties: false,
          required: ["zones"],
          properties: { zones: { type: "array", maxItems: 100, items: zoneSchema } },
        },
      },
    },
    async (req) => {
      const zones = req.body.zones;
      const ids = new Set(zones.map((z) => z.zone_id));
      if (ids.size !== zones.length) throw badRequest("zone_id must be unique");
      const cur = readZones();
      const body = JSON.stringify(zones);
      if (body === JSON.stringify(cur.zones)) return cur; // unchanged: no event, no push
      const version = cur.version + 1;
      db.prepare(
        "INSERT INTO geo_zones (id, body, version) VALUES (1, ?, ?) ON CONFLICT(id) DO UPDATE SET body = excluded.body, version = excluded.version",
      ).run(body, version);
      events.emit({ type: "geo.zones", version });
      return { zones, version };
    },
  );

  app.post<{ Body: { zone_id: string; transition: "enter" | "exit"; at: number; via?: "gps" | "wifi" } }>(
    "/v1/geo/transitions",
    {
      preHandler: deviceOnly,
      schema: {
        body: {
          type: "object",
          additionalProperties: false,
          required: ["zone_id", "transition", "at"],
          properties: {
            zone_id: ZONE_ID,
            transition: TRANSITION,
            at: { type: "integer", minimum: 0 },
            via: { type: "string", enum: ["gps", "wifi"] },
          },
        },
      },
    },
    async (req, reply) => {
      const p = principal(req);
      if (p.kind !== "device") throw badRequest("device only");
      const { zone_id, transition, at, via } = req.body;
      // A zone the agent removed meanwhile (or a stale app): tell the phone to re-fetch.
      if (!readZones().zones.some((z) => z.zone_id === zone_id)) throw notFound("Zone");
      events.emit({ type: "geo.transition", zone_id, transition, at, ...(via ? { via } : {}), device_id: p.deviceId });
      return reply.code(204).send();
    },
  );

  app.post("/v1/geo/locate", { preHandler: agentOnly }, async (_req, reply) => {
    purgeLocates();
    const now = Date.now();
    const row: LocateRow = {
      request_id: newId("loc"),
      created_at: now,
      expires_at: now + LOCATE_TTL_S * 1000,
      answer: null,
      device_id: null,
    };
    db.prepare("INSERT INTO geo_locates (request_id, created_at, expires_at) VALUES (?, ?, ?)").run(
      row.request_id,
      row.created_at,
      row.expires_at,
    );
    events.emit({ type: "geo.locate", request_id: row.request_id, expires_at: row.expires_at });
    return reply.code(201).send(locateResult(row));
  });

  const getLocate = (id: string): LocateRow => {
    purgeLocates();
    const row = db.prepare("SELECT * FROM geo_locates WHERE request_id = ?").get(id) as LocateRow | undefined;
    if (!row) throw notFound("Locate request");
    return row;
  };

  app.get<{ Params: { request_id: string } }>("/v1/geo/locate/:request_id", { preHandler: agentOnly }, async (req) =>
    locateResult(getLocate(req.params.request_id)),
  );

  app.post<{ Params: { request_id: string }; Body: LocateAnswer }>(
    "/v1/geo/locate/:request_id",
    {
      preHandler: deviceOnly,
      schema: {
        body: {
          type: "object",
          additionalProperties: false,
          properties: {
            lat: { ...COORD, minimum: -90, maximum: 90 },
            lng: { ...COORD, minimum: -180, maximum: 180 },
            accuracy_m: { type: "number", minimum: 0 },
            at: { type: "integer", minimum: 0 },
            wifi_bssid: BSSID,
            wifi_ssid: { type: "string", maxLength: 64 },
            error: { type: "string", maxLength: 64 },
          },
        },
      },
    },
    async (req, reply) => {
      const p = principal(req);
      if (p.kind !== "device") throw badRequest("device only");
      const a = req.body;
      const ok = a.error === undefined;
      if (ok && (a.lat === undefined || a.lng === undefined)) throw badRequest("give lat and lng, or an error");
      const row = getLocate(req.params.request_id);
      if (row.answer) return reply.code(204).send(); // another phone answered first
      if (Date.now() > row.expires_at) throw notFound("Locate request");
      const res = db
        .prepare("UPDATE geo_locates SET answer = ?, device_id = ? WHERE request_id = ? AND answer IS NULL")
        .run(JSON.stringify(a), p.deviceId, row.request_id);
      if (res.changes === 1) events.emit({ type: "geo.located", request_id: row.request_id, ok });
      return reply.code(204).send();
    },
  );
}
