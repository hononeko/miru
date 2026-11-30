# Agent & Contributor Guidelines (`AGENTS.md`)

**Miru** (見る) is a lightweight media server telemetry, live stream monitor, playback history tracker, and library analytics service for Plex and Jellyfin, built in Kotlin/Ktor with Arrow-kt, supporting both SQLite and PostgreSQL, and exposing a versioned REST + SSE API alongside a SvelteKit PWA frontend (`web/`).

All automated agents and human contributors must follow the rules in this document.

## Context Graph & Fast Routing

`.context/` is a pointer index of this repo: where each subsystem, package, route, service, table, store, chart template, and workflow lives, and which contracts it holds. It never stores versions, tags, digests, or line numbers; read those from the files it points to.

1. **No blind grepping.** Before searching `src/`, `web/`, or `charts/`, read the matching file below to get paths and contracts in one hop, then open the target files directly.
2. **Keep it in sync.** When a backend package, `*Routes.kt`, `service/*.kt`, DB table/repository/migration, frontend route/store, Helm template, or GitHub workflow is added, removed, or renamed, update `.context/domains/*.md` in the same change and run `bun .context/sync-inventory.mjs --check` (also runs with `node`) until it prints `OK`. Without `--check`, the script prints the inventory derived from the codebase.

| Read | When |
|---|---|
| `.context/domains/core-and-config.md` | App entrypoint (`Application.kt`, `ServiceFactories.kt`), DI/lifecycle wiring, `AppConfig` & env vars, `MiruError` -> Problem Details, `/healthz`/`/readyz`, JSON logging, Prometheus metrics & Grafana dashboard |
| `.context/domains/media-servers-and-realtime.md` | Plex & Jellyfin adapters/runtimes, OAuth / Quick Connect, `MediaServerRegistry`, `SessionReconciler`/`SessionStateEngine`/`LiveActiveSessionRepository`, `LibraryStatsCollector`, user sync, section access guard, artwork proxy |
| `.context/domains/auth-and-security.md` | Auth modes (`LOCAL`/`OIDC`/`NONE`), `AuthMiddleware`, `MiruPrincipal` RBAC, `BoundedPrincipalCache`, OIDC PKCE/JWT, email auto-linking & profile import, Argon2id/AES-GCM crypto, rate limits, CSP/security headers, SSRF guards |
| `.context/domains/persistence.md` | `DatabaseFactory` (SQLite writer + WAL read pool / PostgreSQL), `ExposedSupport`, all Exposed tables/models/repositories/caching wrappers, Flyway migrations, dual-DB contract tests |
| `.context/domains/http-api-and-services.md` | REST & SSE routes (`SessionEventFrames`), DTOs, OpenAPI spec, services, stats cache, unified viewer identity, stream guardrails, outbound webhooks, Tautulli SQLite importer, Tautulli API v2 compatibility |
| `.context/domains/frontend-web.md` | SvelteKit 5 PWA (`web/`), generated OpenAPI client/types, routes (incl. `/wrapped`), Rune stores, components, service worker, Vitest & Playwright E2E, plus `DESIGN.md` & `PRODUCT.md` |
| `.context/domains/build-deploy-and-ci.md` | Gradle/Detekt/Kover, `Dockerfile`, Helm chart (`charts/miru/`, Deployment + StatefulSet, `helm-unittest`), GitHub Actions workflows & `publish-chart`, Renovate, docs |
| `.context/flows/add-api-endpoint.md` | Adding or modifying an HTTP/SSE endpoint end-to-end (service -> route -> OpenAPI -> frontend types -> tests) |
| `.context/flows/add-db-migration.md` | Adding or modifying tables, columns, indexes, or repositories with SQLite + PostgreSQL parity |
| `.context/flows/add-media-server-adapter.md` | Adding a media server integration or extending Plex/Jellyfin adapters, runtimes, and contract tests |
| `.context/flows/testing-and-release.md` | Local verification matrix, cross-file parity invariants, snapshots, and release/Helm chart flow |

## 1. Quality Gates

Before committing or opening a PR, run the checks matching what you changed against CI (`.github/workflows/validate.yml`):

```bash
./gradlew check test koverXmlReport koverVerify shadowJar
./gradlew integrationTest   # persistence, migration, or leader-election changes (needs Docker)
```

PRs touching `src/` or Gradle scripts must also meet CI's **>= 80% changed-line unit-test coverage** gate (`build/reports/kover/report.xml`; `integrationTest` is excluded from Kover). For frontend (`api:check`/`check`/`test`/`build`), Playwright E2E, Helm (`lint`/`helm-unittest`/`kubeconform`), and `.context/sync-inventory.mjs --check`, see `.context/flows/testing-and-release.md`.

## 2. Rules

* **Arrow-kt typed errors:** Use `Either<MiruError, T>` and `Raise<MiruError>` (`either { ... }`) across adapters, repositories, and services. Avoid exception-driven domain control flow; map `MiruError` to RFC 7807 Problem Details at the Ktor routing boundary.
* **Kotest for all tests:** Write all unit and integration tests using **Kotest** (`FunSpec` / `kotest-assertions-core` / `kotest-assertions-arrow`). Do not add JUnit Jupiter `@Test` suites.
* **Dual-DB parity:** All persistence changes must ship migrations and passing tests for both **SQLite** and **PostgreSQL**.
* **Expand/contract migrations:** Keep every new migration backward-compatible with the previous release's running code (e.g., additive nullable columns/tables first; defer destructive drops or renames to a later release so a rolling-update follower running old code is never broken). Create large PostgreSQL indexes with `CREATE INDEX CONCURRENTLY` using Flyway's non-transactional migration option (`executeInTransaction=false` in `<script>.sql.conf`) so writes are not blocked.
* **No secrets in code or logs:** Credentials (`PLEX_TOKEN`, `JELLYFIN_API_KEY`, `DATABASE_PASSWORD`, `AUTH_SESSION_SECRET`, `MIRU_ENCRYPTION_KEY`, `MIRU_ADMIN_PASSWORD`, `OIDC_CLIENT_SECRET`) come from the environment (or encrypted DB storage), are redacted in `toString()`, and are never logged or returned in API responses.
* **Keep OpenAPI in sync:** Every new or modified HTTP endpoint updates `src/main/resources/openapi/openapi.yaml` and regenerates `web/src/lib/api/schema.d.ts` (`cd web && bun run api:gen`).
* **Pinned dependencies:** Third-party GitHub Actions are pinned by commit SHA with a version comment.

## 3. Commits & Releases

[Conventional Commits](https://www.conventionalcommits.org/), enforced locally by the `commit-msg` hook (`git config core.hooksPath .githooks`). Commit subjects become the release notes, so write them for a reader of the release.

Versions follow the rules shared by all hononeko repositories in [`hononeko/actions`](https://github.com/hononeko/actions):

* A `!` in the header (`feat!:`) or a `BREAKING CHANGE:` footer gives a **major** release.
* `feat:` gives a **minor** release.
* `docs:` and `test:` give no release.
* Every other type gives a **patch** release.

Each release (`cd.yml`) also publishes the Helm chart to `oci://ghcr.io/hononeko/charts/miru` with its `version` and `appVersion` set to the release version. It also sets `image.tag` in the packaged `values.yaml` to the release version. Each push to `main` with something to release (`main.yml`) publishes a release candidate image and chart, both `X.Y.Z-rc.N`, through the same `.github/actions/publish-chart`; the release deletes the release candidates it replaces. Leave `version: 0.0.0` and `appVersion: edge` in `charts/miru/Chart.yaml` and `image.tag: "edge"` in `charts/miru/values.yaml`; do not bump them by hand.

## 4. Top-Level Layout

Detailed package, route, service, table, store, and template maps live in `.context/domains/`.

```
.
├── .context/             # Pointer index (domains/, flows/) + sync-inventory.mjs
├── .githooks/            # Conventional Commits hook
├── .github/              # CI/CD workflows, publish-chart action & CodeQL config
├── charts/miru/          # Helm chart & helm-unittest suites for Kubernetes deployments
├── config/detekt/        # Detekt static analysis rules
├── docs/                 # Env vars, security, compatibility, webhooks, Grafana, benchmarks, screenshots
├── gradle/               # Version catalog & Gradle wrapper
├── src/                  # Kotlin/Ktor backend, Flyway migrations, OpenAPI spec, Kotest suites
├── web/                  # SvelteKit 5 static PWA, Vitest unit tests, Playwright E2E suite
├── AGENTS.md
├── DESIGN.md             # Visual design system: tokens, components, rules
├── Dockerfile
├── PRODUCT.md            # Product context: users, positioning, principles
└── README.md
```
