# Agent & Contributor Guidelines (`AGENTS.md`)

**Miru** (見る) is a media server telemetry, live stream monitor, playback history, and library analytics service for Plex, Jellyfin, Silo, music, and Live TV servers (Kotlin/Ktor + Arrow-kt, SQLite & PostgreSQL, SvelteKit 5 PWA in `web/`). All agents and contributors must follow these rules; conventions here, in `web/AGENTS.md`, and in `.context/` override generic agent skill defaults.

## Context Graph & Fast Routing

`.context/` indexes where every subsystem, package, route, service, table, store, Helm template, and workflow lives, plus its contracts. Never store versions, tags, digests, or line numbers in `.context/`.

1. **No blind grepping.** Before searching `miru-*/`, `web/`, or `charts/`, read the matching file below to get paths and contracts in one hop, then open target files directly.
2. **Keep it in sync.** When adding, removing, or renaming a backend package, `*Routes.kt`, `service/*.kt`, DB table/repository/migration, web route/store, Helm template, or workflow, update `.context/domains/*.md` in the same change and run `bun .context/sync-inventory.mjs --check` (or `node`) until it prints `OK`.

| Read | When |
|---|---|
| `.context/domains/core-and-config.md` | 10-module hexagonal DAG, entrypoint, DI/lifecycle, leader election, `AppConfig`/env vars, `MiruError` -> Problem Details, probes, JSON logs, Prometheus & Grafana |
| `.context/domains/media-servers-and-realtime.md` | Plex/Jellyfin/Silo/Subsonic/Navidrome/Dispatcharr adapters & runtimes, OAuth/Quick Connect, `MediaServerRegistry`, session state/reconciler, library/user sync, artwork proxy |
| `.context/domains/auth-and-security.md` | Auth modes (`LOCAL`/`OIDC`/`NONE`), RBAC, principal cache, OIDC PKCE/JWT, email linking, Argon2id/AES-GCM, rate limits, CSP, body limits, SSRF |
| `.context/domains/persistence.md` | `DatabaseFactory` (SQLite WAL read pool / PostgreSQL), Exposed tables/models/repositories/snapshots, Flyway migrations, dual-DB tests |
| `.context/domains/http-api-and-services.md` | REST/SSE routes, DTOs, OpenAPI, services, stats cache, viewer identity, guardrails, outbound webhooks, Tautulli/Tracearr/native importers & API v2 compat |
| `.context/domains/frontend-web.md` | SvelteKit 5 PWA (`web/`), generated OpenAPI client/types, routes, Rune stores, `$components/ui` & domain widgets, local dev server, service worker, Vitest/Playwright, `DESIGN.md`/`PRODUCT.md` |
| `.context/domains/build-deploy-and-ci.md` | Gradle/Detekt/Kover, `native/miru-img/`, `telemetry-worker/`, `Dockerfile`, Helm chart (`charts/miru/`), GitHub Actions workflows & actions, Renovate, docs |
| `.context/flows/add-api-endpoint.md` | Adding or modifying an HTTP/SSE endpoint end-to-end (service -> route -> OpenAPI -> web types -> tests) |
| `.context/flows/add-db-migration.md` | Adding or modifying tables, columns, indexes, or repositories with SQLite + PostgreSQL parity |
| `.context/flows/add-media-server-adapter.md` | Adding or extending a media server adapter, runtime, and contract tests |
| `.context/flows/testing-and-release.md` | Local verification matrix, cross-file parity invariants, shared `testFixtures`, snapshots, and RC/release/Helm flow |

## 1. Quality Gates

Run checks matching your changes against CI (`.github/workflows/validate.yml`) before committing or opening a PR. Use the `gradle-run` skill wrapper when available (otherwise `./gradlew`), and use `bun` (never `npm`/`npx`) inside `web/`:

* **Fast iteration:** Scope Gradle to the affected module (e.g., `./gradlew :miru-core:test --tests "app.hononeko.miru.*"` or `:miru-api:detektMain :miru-api:test`); `cd web && bun run check && bun run test` for `web/`.
* **Backend pre-PR gate:** `./gradlew check koverXmlReport koverVerify` (add `shadowJar` when changing packaging, `Dockerfile`, or running Playwright E2E; run `./gradlew integrationTest` with Docker for persistence, migration, or leader-election changes).
* **Frontend / API pre-PR gate:** `cd web && bun run api:check && bun run palettes:check && bun run check && bun run test && bun run build` (plus Playwright E2E for UI flow or accessibility changes).

PRs touching `miru-*/` or Gradle scripts must meet CI's **>= 80% changed-line unit-test coverage** gate (`build/reports/kover/report.xml`; `integrationTest` is excluded from Kover). For Helm (`lint`/`helm-unittest`/`kubeconform`), Playwright E2E setup, and `.context/sync-inventory.mjs --check`, see `.context/flows/testing-and-release.md`.

## 2. Rules

* **Strict Kotlin, Detekt & module boundaries:** `allWarningsAsErrors = true` and type-resolved Detekt (`detektMain`/`detektTest`: max line 140, long method 120, complexity 30) are fatal in `check`. Keep `:miru-core` free of Ktor, Exposed, and BouncyCastle dependencies (see the 10-module DAG in `.context/domains/core-and-config.md`).
* **Arrow-kt typed errors:** Use `Either<MiruError, T>` and `Raise<MiruError>` (`either { ... }`) across adapters, repositories, and services. Avoid exception-driven domain flow; map `MiruError` to RFC 7807 Problem Details at the Ktor boundary. At throwing I/O boundaries, wrap calls with `Either.catch { ... }` or `arrow.core.raise.catch(...)`—never `runCatching` or bare `catch (e: Exception)`, which swallow both coroutine `CancellationException` and Arrow's `Raise` short-circuiting.
* **Kotest for all tests:** Use **Kotest** (`FunSpec` / `kotest-assertions-core` / `kotest-assertions-arrow`) for all unit and integration tests. Do not add JUnit Jupiter `@Test` suites.
* **Dual-DB parity & 2-lane persistence:** All persistence changes must ship matching migrations and passing tests for both **SQLite** and **PostgreSQL**. Use Exposed DSL for simple/medium CRUD and `RollupDeltaSpecs` (Lane 1), and `SqlBuilder` + direct JDBC via `PreparedQuery.{query,forEachRow,executeUpdate}(tx)` / `tx.jdbcConnection()` for analytics, rollups, media graph, CTEs, window functions, and cross-table reports (Lane 2)—never Exposed `exec(sql, args = ...)` or raw `connection.connection as Connection` casts (see `.context/domains/persistence.md`).
* **Expand/contract migrations:** Keep migrations backward-compatible with the previous release's code (additive nullable/defaulted columns first; defer drops/renames to a later release so rolling-update pods stay safe). Build large PostgreSQL indexes with `CREATE INDEX CONCURRENTLY` and Flyway `executeInTransaction=false` (`<script>.sql.conf`).
* **No secrets in code or logs:** Credentials come from env vars or encrypted DB storage, must be redacted in `toString()`, and are never logged or returned in API responses. In tests, generate synthetic credentials with `TestCredentials` (`miru-core` `testFixtures`) or `$testing/testCredentials` (`web/src/testing/testCredentials.ts`) rather than hardcoding secret literals (see `.context/flows/testing-and-release.md`).
* **Keep OpenAPI in sync:** Any HTTP endpoint change updates `miru-api/src/main/resources/openapi/openapi.yaml` and regenerates `web/src/lib/api/schema.d.ts` (`cd web && bun run api:gen`); never hand-edit `schema.d.ts`.
* **Frontend (`web/`):** Follow `web/AGENTS.md` and `.context/domains/frontend-web.md` whenever reading or modifying files under `web/`.
* **Pinned dependencies:** Pin third-party GitHub Actions by commit SHA with a version comment.

## 3. Commits & Releases

Use [Conventional Commits](https://www.conventionalcommits.org/) (enforced by `.githooks/commit-msg`); subjects feed release notes (`!`/`BREAKING CHANGE` = major, `feat:` = minor, `docs:`/`test:` = none, other types = patch). Leave `version: 0.0.0` and `appVersion: edge` in `charts/miru/Chart.yaml` and `image.tag: "edge"` in `charts/miru/values.yaml`—CI stamps them during RC and release publishing (see `.context/flows/testing-and-release.md`).
