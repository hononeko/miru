# Miru Telemetry Worker

Lightweight, zero-PII Cloudflare Worker + Cloudflare D1 receiver for Miru's anonymous daily version heartbeat (`https://telemetry.miru.hononeko.app`).

## Privacy Guarantees

- Stores **only** a random installation UUIDv4 (`installation_id`), Miru version string (`version`), UTC `first_seen_day`, UTC `last_seen_day`, and `updated_at` epoch seconds.
- Completely ignores and discards `CF-Connecting-IP`, `User-Agent`, `CF-IPCountry`, and all other HTTP request headers.
- Workers `invocation_logs` are disabled so request headers/IPs are not automatically logged.
- Installations unseen for more than 90 days are pruned daily by the Cron Trigger (`5 0 * * *`).

## Endpoints

| Route | Auth | Purpose |
|---|---|---|
| `POST /v1/ping` | Public (WAF rate-limited) | Accepts `{"installationId":"<uuidv4>","version":"<version>"}` (<= 256 bytes, rejects `"dev"`), upserts into D1, returns `204 No Content`. |
| `GET /v1/stats` | `Authorization: Bearer <STATS_READ_TOKEN>` | Returns current `active1d` / `active7d` / `active30d` totals, per-version breakdown, and last 30 days of `daily_version_snapshots`. |

## Local Development & Verification

```bash
cd telemetry-worker
bun install
bun run types       # Regenerate worker-configuration.d.ts from wrangler.jsonc
bun run typecheck   # TypeScript strict check
bun run test        # Vitest + @cloudflare/vitest-plugin (real workerd + D1)
bun run check       # Wrangler dry-run bundle check
```

## Deployment & D1 Migrations

```bash
cd telemetry-worker
bun run db:migrate:remote
bunx wrangler secret put STATS_READ_TOKEN
bun run deploy
```

## Querying Stats

### CLI (`curl` + `jq`)

```bash
curl -sS -H "Authorization: Bearer $STATS_READ_TOKEN" \
  https://telemetry.miru.hononeko.app/v1/stats | jq .
```

### Direct D1 Query

```bash
bunx wrangler d1 execute miru-telemetry --remote \
  --command "SELECT version, COUNT(*) AS active_30d FROM installations WHERE last_seen_day >= date('now', '-29 days') GROUP BY version ORDER BY active_30d DESC"
```

### Grafana Dashboard (Infinity Datasource)

A ready-to-import dashboard is included at [`grafana-dashboard.json`](./grafana-dashboard.json).

1. Install the **Infinity** datasource plugin (`yesoreyeram-infinity-datasource`) in Grafana.
2. Create an Infinity datasource named **Miru Telemetry** (recommended UID: `miru-telemetry-infinity`):
   - **Authentication:** Bearer Token → `<STATS_READ_TOKEN>`
   - **Allowed hosts:** `https://telemetry.miru.hononeko.app`
   - **Custom health check URL (optional):** `https://telemetry.miru.hononeko.app/v1/stats`
3. Import `telemetry-worker/grafana-dashboard.json` in Grafana and select your **Miru Telemetry** datasource.

Panels included:
- **Overview:** 24h / 7d / 30d active install KPIs and last refreshed timestamp (`generatedAt`)
- **Version Distribution:** 30d horizontal bar gauge and 7d donut share chart
- **Adoption Over Time:** 30-day stacked area trend from `dailySnapshots` (populated daily at `00:05 UTC`)
- **Detailed Breakdown:** Sortable DAU / WAU / MAU table per version with totals footer
