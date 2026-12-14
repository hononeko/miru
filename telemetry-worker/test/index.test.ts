import {
  createExecutionContext,
  createScheduledController,
  env,
  waitOnExecutionContext,
} from "cloudflare:test";
import { beforeAll, beforeEach, describe, expect, it } from "vitest";
import worker, { addUtcDays, formatUtcDay } from "../src/index";

interface TestEnv extends Env {
  TEST_MIGRATIONS_SQL?: string;
}

const testEnv = env as TestEnv;
const STATS_TOKEN = "test-stats-secret-token";

async function applyMigrations() {
  const sqlList: string[] = JSON.parse(testEnv.TEST_MIGRATIONS_SQL ?? "[]");
  for (const sql of sqlList) {
    const statements = sql
      .split(";")
      .map((s) => s.trim())
      .filter((s) => s.length > 0);
    for (const stmt of statements) {
      await testEnv.DB.prepare(stmt).run();
    }
  }
}

async function sendRequest(
  path: string,
  init: RequestInit = {},
): Promise<Response> {
  const request = new Request(`https://telemetry.miru.hononeko.app${path}`, init);
  const ctx = createExecutionContext();
  const response = await worker.fetch(request, testEnv, ctx);
  await waitOnExecutionContext(ctx);
  return response;
}

describe("Miru telemetry worker", () => {
  beforeAll(async () => {
    await applyMigrations();
  });

  beforeEach(async () => {
    await testEnv.DB.batch([
      testEnv.DB.prepare("DELETE FROM installations"),
      testEnv.DB.prepare("DELETE FROM daily_version_snapshots"),
    ]);
  });

  describe("POST /v1/ping", () => {
    it("accepts a valid UUIDv4 + SemVer ping, normalizes installationId, and stores zero PII", async () => {
      const upperUuid = "550E8400-E29B-41D4-A716-446655440000";
      const response = await sendRequest("/v1/ping", {
        method: "POST",
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "User-Agent": "Miru/2.6.0-rc.9",
          "CF-Connecting-IP": "203.0.113.42",
          "CF-IPCountry": "US",
        },
        body: JSON.stringify({
          installationId: upperUuid,
          version: "2.6.0-rc.9",
        }),
      });

      expect(response.status).toBe(204);
      expect(response.headers.get("Cache-Control")).toBe("no-store");

      const row = await testEnv.DB.prepare(
        "SELECT installation_id, version, first_seen_day, last_seen_day, updated_at FROM installations",
      ).first<{
        installation_id: string;
        version: string;
        first_seen_day: string;
        last_seen_day: string;
        updated_at: number;
      }>();

      const today = formatUtcDay(Date.now());
      expect(row).toBeTruthy();
      expect(row?.installation_id).toBe(upperUuid.toLowerCase());
      expect(row?.version).toBe("2.6.0-rc.9");
      expect(row?.first_seen_day).toBe(today);
      expect(row?.last_seen_day).toBe(today);
      expect(row?.updated_at).toBeGreaterThan(0);
    });

    it("is idempotent on repeated pings and updates version in place on upgrade", async () => {
      const id = "11111111-2222-4333-8444-555555555555";
      const firstDay = addUtcDays(formatUtcDay(Date.now()), -5);

      await testEnv.DB.prepare(
        "INSERT INTO installations (installation_id, version, first_seen_day, last_seen_day, updated_at) VALUES (?1, ?2, ?3, ?3, ?4)",
      )
        .bind(id, "2.5.0", firstDay, Math.floor(Date.now() / 1000) - 5 * 86400)
        .run();

      const res = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ installationId: id, version: "2.6.0" }),
      });
      expect(res.status).toBe(204);

      const rows = await testEnv.DB.prepare(
        "SELECT installation_id, version, first_seen_day, last_seen_day FROM installations",
      ).all<{
        installation_id: string;
        version: string;
        first_seen_day: string;
        last_seen_day: string;
      }>();

      expect(rows.results).toHaveLength(1);
      expect(rows.results[0].version).toBe("2.6.0");
      expect(rows.results[0].first_seen_day).toBe(firstDay);
      expect(rows.results[0].last_seen_day).toBe(formatUtcDay(Date.now()));
    });

    it("accepts edge version and rejects dev, non-UUIDv4, extra fields, wrong methods, wrong content-type, and oversized payloads", async () => {
      const validId = "aaaaaaaa-bbbb-4ccc-9ddd-eeeeeeeeeeee";

      // Accepts "edge"
      const edgeRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ installationId: validId, version: "edge" }),
      });
      expect(edgeRes.status).toBe(204);

      // Rejects non-POST (405)
      const getRes = await sendRequest("/v1/ping", { method: "GET" });
      expect(getRes.status).toBe(405);
      expect(getRes.headers.get("Allow")).toBe("POST");

      // Rejects non-JSON Content-Type (415)
      const textRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "text/plain" },
        body: JSON.stringify({ installationId: validId, version: "2.6.0" }),
      });
      expect(textRes.status).toBe(415);

      // Rejects oversized payload > 256 bytes (413)
      const largeRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          installationId: validId,
          version: "2.6.0",
          padding: "x".repeat(300),
        }),
      });
      expect(largeRes.status).toBe(413);

      // Rejects "dev" version (400)
      const devRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ installationId: validId, version: "dev" }),
      });
      expect(devRes.status).toBe(400);

      // Rejects UUIDv1 (not v4) (400)
      const v1Res = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          installationId: "550e8400-e29b-11d4-a716-446655440000",
          version: "2.6.0",
        }),
      });
      expect(v1Res.status).toBe(400);

      // Rejects extra unknown fields (400)
      const extraRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          installationId: validId,
          version: "2.6.0",
          hostname: "secret.lan",
        }),
      });
      expect(extraRes.status).toBe(400);

      // Rejects malformed JSON (400)
      const badJsonRes = await sendRequest("/v1/ping", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: "{not-json",
      });
      expect(badJsonRes.status).toBe(400);
    });
  });

  describe("scheduled cron snapshot and pruning", () => {
    it("rolls up yesterday's 1d/7d/30d version counts and prunes installations unseen for > 90 days", async () => {
      const scheduledMs = Date.parse("2026-12-15T00:05:00.000Z");
      const epochSec = Math.floor(scheduledMs / 1000);

      await testEnv.DB.batch([
        // Seen yesterday (2026-12-14) -> counts in 1d, 7d, 30d
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('00000000-0000-4000-8000-000000000001', '2.6.0', '2026-12-01', '2026-12-14', ?1)",
        ).bind(epochSec - 3600),
        // Seen 5 days before yesterday (2026-12-09) -> counts in 7d, 30d
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('00000000-0000-4000-8000-000000000002', '2.6.0', '2026-11-20', '2026-12-09', ?1)",
        ).bind(epochSec - 6 * 86400),
        // Seen 20 days before yesterday (2026-11-24) -> counts in 30d only
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('00000000-0000-4000-8000-000000000003', '2.5.0', '2026-11-01', '2026-11-24', ?1)",
        ).bind(epochSec - 21 * 86400),
        // Unseen for 95 days (2026-09-11) -> pruned
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('00000000-0000-4000-8000-000000000004', '2.1.0', '2026-08-01', '2026-09-11', ?1)",
        ).bind(epochSec - 95 * 86400),
      ]);

      const controller = createScheduledController({
        cron: "5 0 * * *",
        scheduledTime: scheduledMs,
      });
      const ctx = createExecutionContext();
      await worker.scheduled(controller, testEnv, ctx);
      await waitOnExecutionContext(ctx);

      const snapshots = await testEnv.DB.prepare(
        "SELECT day, version, active_1d, active_7d, active_30d FROM daily_version_snapshots ORDER BY version ASC",
      ).all<{
        day: string;
        version: string;
        active_1d: number;
        active_7d: number;
        active_30d: number;
      }>();

      expect(snapshots.results).toEqual([
        { day: "2026-12-14", version: "2.5.0", active_1d: 0, active_7d: 0, active_30d: 1 },
        { day: "2026-12-14", version: "2.6.0", active_1d: 1, active_7d: 2, active_30d: 2 },
      ]);

      const remaining = await testEnv.DB.prepare(
        "SELECT installation_id FROM installations ORDER BY installation_id ASC",
      ).all<{ installation_id: string }>();
      expect(remaining.results.map((r) => r.installation_id)).toEqual([
        "00000000-0000-4000-8000-000000000001",
        "00000000-0000-4000-8000-000000000002",
        "00000000-0000-4000-8000-000000000003",
      ]);
    });
  });

  describe("GET /v1/stats", () => {
    it("requires valid Bearer token and returns active totals, per-version breakdown, and daily snapshots", async () => {
      // Missing auth -> 401
      const noAuth = await sendRequest("/v1/stats");
      expect(noAuth.status).toBe(401);

      // Wrong token -> 401
      const badAuth = await sendRequest("/v1/stats", {
        headers: { Authorization: "Bearer wrong-token" },
      });
      expect(badAuth.status).toBe(401);

      // Wrong method -> 405
      const postRes = await sendRequest("/v1/stats", {
        method: "POST",
        headers: { Authorization: `Bearer ${STATS_TOKEN}` },
      });
      expect(postRes.status).toBe(405);

      const nowMs = Date.now();
      const nowSec = Math.floor(nowMs / 1000);
      const today = formatUtcDay(nowMs);
      const yesterday = addUtcDays(today, -1);
      const tenDaysAgo = addUtcDays(today, -10);

      await testEnv.DB.batch([
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('10000000-0000-4000-8000-000000000001', '2.6.0', ?1, ?1, ?2)",
        ).bind(today, nowSec - 60),
        testEnv.DB.prepare(
          "INSERT INTO installations VALUES ('10000000-0000-4000-8000-000000000002', '2.5.0', ?1, ?1, ?2)",
        ).bind(tenDaysAgo, nowSec - 10 * 86400),
        testEnv.DB.prepare(
          "INSERT INTO daily_version_snapshots VALUES (?1, '2.6.0', 1, 1, 1)",
        ).bind(yesterday),
      ]);

      const okRes = await sendRequest("/v1/stats", {
        headers: { Authorization: `Bearer ${STATS_TOKEN}` },
      });
      expect(okRes.status).toBe(200);
      expect(okRes.headers.get("Cache-Control")).toBe("no-store");

      const data = (await okRes.json()) as {
        totals: { active1d: number; active7d: number; active30d: number };
        versions: Array<{
          version: string;
          active1d: number;
          active7d: number;
          active30d: number;
        }>;
        dailySnapshots: Array<{
          day: string;
          version: string;
          active1d: number;
          active7d: number;
          active30d: number;
        }>;
      };

      expect(data.totals).toEqual({ active1d: 1, active7d: 1, active30d: 2 });
      expect(data.versions).toEqual([
        { version: "2.6.0", active1d: 1, active7d: 1, active30d: 1 },
        { version: "2.5.0", active1d: 0, active7d: 0, active30d: 1 },
      ]);
      expect(data.dailySnapshots).toEqual([
        { day: yesterday, version: "2.6.0", active1d: 1, active7d: 1, active30d: 1 },
      ]);
    });

    it("returns 404 on unknown routes", async () => {
      const res = await sendRequest("/unknown");
      expect(res.status).toBe(404);
    });
  });
});
