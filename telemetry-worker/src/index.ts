const MAX_PING_BYTES = 256;
const UUID_V4_REGEX =
  /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const VERSION_REGEX = /^[0-9A-Za-z._-]{1,64}$/;
const ALLOWED_PING_KEYS = new Set(["installationId", "version"]);
const DAY_MS = 86_400_000;
const DAY_SECONDS = 86_400;

interface VersionActiveRow {
  version: string;
  active_1d: number;
  active_7d: number;
  active_30d: number;
}

interface DailySnapshotRow {
  day: string;
  version: string;
  active_1d: number;
  active_7d: number;
  active_30d: number;
}

interface PingPayload {
  installationId: string;
  version: string;
}

function noStoreHeaders(extra?: Record<string, string>): Headers {
  const headers = new Headers(extra);
  headers.set("Cache-Control", "no-store");
  return headers;
}

function jsonResponse(
  body: unknown,
  status = 200,
  extraHeaders?: Record<string, string>,
): Response {
  const headers = noStoreHeaders(extraHeaders);
  headers.set("Content-Type", "application/json; charset=utf-8");
  return new Response(JSON.stringify(body), { status, headers });
}

export function formatUtcDay(epochMs: number): string {
  return new Date(epochMs).toISOString().slice(0, 10);
}

export function addUtcDays(utcDay: string, deltaDays: number): string {
  const baseMs = Date.parse(`${utcDay}T00:00:00.000Z`);
  return formatUtcDay(baseMs + deltaDays * DAY_MS);
}

function isJsonContentType(contentType: string | null): boolean {
  if (!contentType) return false;
  const mediaType = contentType.split(";", 1)[0]?.trim().toLowerCase();
  return mediaType === "application/json";
}

async function readBoundedText(
  request: Request,
  maxBytes: number,
): Promise<{ ok: true; text: string } | { ok: false; status: 413 }> {
  const declaredLength = request.headers.get("Content-Length");
  if (declaredLength !== null) {
    const parsed = Number.parseInt(declaredLength, 10);
    if (Number.isFinite(parsed) && parsed > maxBytes) {
      return { ok: false, status: 413 };
    }
  }

  if (!request.body) {
    return { ok: true, text: "" };
  }

  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;

  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel();
        return { ok: false, status: 413 };
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }

  const combined = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    combined.set(chunk, offset);
    offset += chunk.byteLength;
  }

  return { ok: true, text: new TextDecoder("utf-8").decode(combined) };
}

function parsePingPayload(rawText: string): PingPayload | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(rawText);
  } catch {
    return null;
  }

  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) {
    return null;
  }

  const record = parsed as Record<string, unknown>;
  const keys = Object.keys(record);
  if (
    keys.length !== ALLOWED_PING_KEYS.size ||
    !keys.every((k) => ALLOWED_PING_KEYS.has(k))
  ) {
    return null;
  }

  const rawId = record.installationId;
  const rawVersion = record.version;
  if (typeof rawId !== "string" || typeof rawVersion !== "string") {
    return null;
  }

  if (!UUID_V4_REGEX.test(rawId)) {
    return null;
  }

  if (!VERSION_REGEX.test(rawVersion) || rawVersion.toLowerCase() === "dev") {
    return null;
  }

  return {
    installationId: rawId.toLowerCase(),
    version: rawVersion,
  };
}

async function verifyBearerToken(
  authHeader: string | null,
  expectedToken: string,
): Promise<boolean> {
  if (!authHeader || !expectedToken) return false;
  const match = /^Bearer\s+(.+)$/i.exec(authHeader.trim());
  if (!match) return false;
  const provided = match[1].trim();
  if (!provided) return false;

  const encoder = new TextEncoder();
  const [providedHash, expectedHash] = await Promise.all([
    crypto.subtle.digest("SHA-256", encoder.encode(provided)),
    crypto.subtle.digest("SHA-256", encoder.encode(expectedToken)),
  ]);
  return crypto.subtle.timingSafeEqual(providedHash, expectedHash);
}

async function handlePing(request: Request, env: Env): Promise<Response> {
  if (request.method !== "POST") {
    return jsonResponse(
      { error: "Method not allowed" },
      405,
      { Allow: "POST" },
    );
  }

  if (!isJsonContentType(request.headers.get("Content-Type"))) {
    return jsonResponse({ error: "Unsupported media type" }, 415);
  }

  const body = await readBoundedText(request, MAX_PING_BYTES);
  if (!body.ok) {
    return jsonResponse({ error: "Payload too large" }, 413);
  }

  const payload = parsePingPayload(body.text);
  if (!payload) {
    return jsonResponse({ error: "Invalid telemetry payload" }, 400);
  }

  const nowMs = Date.now();
  const todayUtc = formatUtcDay(nowMs);
  const updatedAtSec = Math.floor(nowMs / 1000);

  await env.DB.prepare(
    `INSERT INTO installations (installation_id, version, first_seen_day, last_seen_day, updated_at)
     VALUES (?1, ?2, ?3, ?3, ?4)
     ON CONFLICT(installation_id) DO UPDATE SET
         version = excluded.version,
         last_seen_day = excluded.last_seen_day,
         updated_at = excluded.updated_at`,
  )
    .bind(payload.installationId, payload.version, todayUtc, updatedAtSec)
    .run();

  return new Response(null, { status: 204, headers: noStoreHeaders() });
}

async function handleStats(request: Request, env: Env): Promise<Response> {
  if (request.method !== "GET") {
    return jsonResponse(
      { error: "Method not allowed" },
      405,
      { Allow: "GET" },
    );
  }

  const expectedToken = env.STATS_READ_TOKEN?.trim() ?? "";
  if (!expectedToken) {
    return jsonResponse({ error: "Stats endpoint is not configured" }, 503);
  }

  const authorized = await verifyBearerToken(
    request.headers.get("Authorization"),
    expectedToken,
  );
  if (!authorized) {
    return jsonResponse(
      { error: "Unauthorized" },
      401,
      { "WWW-Authenticate": "Bearer" },
    );
  }

  const nowMs = Date.now();
  const nowSec = Math.floor(nowMs / 1000);
  const todayUtc = formatUtcDay(nowMs);
  const cutoff1dSec = nowSec - DAY_SECONDS;
  const cutoff7dDay = addUtcDays(todayUtc, -6);
  const cutoff30dDay = addUtcDays(todayUtc, -29);
  const snapshotCutoffDay = addUtcDays(todayUtc, -30);

  const [versionsResult, snapshotsResult] = await env.DB.batch([
    env.DB.prepare(
      `SELECT
         version,
         SUM(CASE WHEN updated_at >= ?1 THEN 1 ELSE 0 END) AS active_1d,
         SUM(CASE WHEN last_seen_day >= ?2 THEN 1 ELSE 0 END) AS active_7d,
         COUNT(*) AS active_30d
       FROM installations
       WHERE last_seen_day >= ?3
       GROUP BY version
       ORDER BY active_30d DESC, active_7d DESC, version ASC`,
    ).bind(cutoff1dSec, cutoff7dDay, cutoff30dDay),
    env.DB.prepare(
      `SELECT day, version, active_1d, active_7d, active_30d
       FROM daily_version_snapshots
       WHERE day >= ?1
       ORDER BY day ASC, version ASC`,
    ).bind(snapshotCutoffDay),
  ]);

  const versionRows = (versionsResult.results ?? []) as unknown as VersionActiveRow[];
  const snapshotRows = (snapshotsResult.results ?? []) as unknown as DailySnapshotRow[];

  let total1d = 0;
  let total7d = 0;
  let total30d = 0;
  const versions = versionRows.map((row) => {
    const active1d = Number(row.active_1d ?? 0);
    const active7d = Number(row.active_7d ?? 0);
    const active30d = Number(row.active_30d ?? 0);
    total1d += active1d;
    total7d += active7d;
    total30d += active30d;
    return { version: row.version, active1d, active7d, active30d };
  });

  const dailySnapshots = snapshotRows.map((row) => ({
    day: row.day,
    version: row.version,
    active1d: Number(row.active_1d ?? 0),
    active7d: Number(row.active_7d ?? 0),
    active30d: Number(row.active_30d ?? 0),
  }));

  return jsonResponse({
    generatedAt: new Date(nowMs).toISOString(),
    totals: {
      active1d: total1d,
      active7d: total7d,
      active30d: total30d,
    },
    versions,
    dailySnapshots,
  });
}

export async function runDailySnapshotAndPrune(
  env: Env,
  scheduledTimeMs: number,
): Promise<{ snapshotDay: string; prunedCount: number }> {
  const runDayUtc = formatUtcDay(scheduledTimeMs);
  const snapshotDay = addUtcDays(runDayUtc, -1);
  const cutoff7dDay = addUtcDays(snapshotDay, -6);
  const cutoff30dDay = addUtcDays(snapshotDay, -29);
  const pruneCutoffDay = addUtcDays(runDayUtc, -90);

  const [, , pruneResult] = await env.DB.batch([
    env.DB.prepare(`DELETE FROM daily_version_snapshots WHERE day = ?1`).bind(
      snapshotDay,
    ),
    env.DB.prepare(
      `INSERT OR REPLACE INTO daily_version_snapshots (day, version, active_1d, active_7d, active_30d)
       SELECT
         ?1 AS day,
         version,
         SUM(CASE WHEN last_seen_day = ?1 THEN 1 ELSE 0 END) AS active_1d,
         SUM(CASE WHEN last_seen_day >= ?2 THEN 1 ELSE 0 END) AS active_7d,
         COUNT(*) AS active_30d
       FROM installations
       WHERE last_seen_day >= ?3 AND last_seen_day <= ?1
       GROUP BY version`,
    ).bind(snapshotDay, cutoff7dDay, cutoff30dDay),
    env.DB.prepare(`DELETE FROM installations WHERE last_seen_day < ?1`).bind(
      pruneCutoffDay,
    ),
  ]);

  const prunedCount = Number(pruneResult.meta?.changes ?? 0);
  console.log(
    JSON.stringify({
      event: "telemetry_daily_rollup",
      snapshotDay,
      pruneCutoffDay,
      prunedCount,
    }),
  );

  return { snapshotDay, prunedCount };
}

export default {
  async fetch(request: Request, env: Env, _ctx: ExecutionContext): Promise<Response> {
    try {
      const url = new URL(request.url);
      if (url.pathname === "/v1/ping") {
        return await handlePing(request, env);
      }
      if (url.pathname === "/v1/stats") {
        return await handleStats(request, env);
      }
      return jsonResponse({ error: "Not found" }, 404);
    } catch (error) {
      console.error(
        JSON.stringify({
          event: "telemetry_unhandled_error",
          error: error instanceof Error ? error.message : String(error),
        }),
      );
      return jsonResponse({ error: "Internal server error" }, 500);
    }
  },

  async scheduled(controller: ScheduledController, env: Env, _ctx: ExecutionContext): Promise<void> {
    const scheduledTimeMs =
      typeof controller.scheduledTime === "number" &&
      Number.isFinite(controller.scheduledTime) &&
      controller.scheduledTime > 0
        ? controller.scheduledTime
        : Date.now();
    await runDailySnapshotAndPrune(env, scheduledTimeMs);
  },
} satisfies ExportedHandler<Env>;
