# Domain: Build, Container, Helm Chart, CI/CD & Docs

Scope: Gradle build, Detekt/Kover quality gates, multi-arch Distroless `Dockerfile`, Helm chart
under `charts/miru/`, GitHub Actions workflows & local actions, Renovate, and docs.

## Build & Quality Tooling

| Concern | Path | Notes |
|---|---|---|
| Backend build | `build.gradle.kts`, `settings.gradle.kts`, `build-logic/src/main/kotlin/miru.kotlin-conventions.gradle.kts` | 8 Gradle subprojects with disjoint package roots (`:miru-core`, `:miru-auth`, `:miru-analytics`, `:miru-persistence`, `:miru-adapters`, `:miru-importers`, `:miru-api`, `:miru-app`) enforcing compile-time hexagonal isolation via strict `implementation` deps; shared `miru.kotlin-conventions` (`allWarningsAsErrors=true`, `downloadDependencies`, parallel `test`, `integrationTest`, `detektMain`/`detektTest`), root merged Kover XML (`build/reports/kover/report.xml`, excluding `@Serializable` codegen) with `koverVerify` minimum branch coverage floor, and `:miru-app:shadowJar` (`miru-app/build/libs/miru-all.jar`) |
| Dependency catalog | `gradle/libs.versions.toml`, `.java-version`, `gradle.properties` | Single source of truth for JVM/Kotlin/Ktor/Exposed/Kotest versions; never duplicate versions in `.context/` |
| Static analysis | `config/detekt/detekt.yml` | Type-resolved Detekt rules (max line length 140, long method 120, cyclomatic complexity 30) |
| Frontend build | `web/package.json`, `web/vite.config.ts` | Bun scripts: `api:gen`, `api:check`, `palettes:gen`, `palettes:check`, `check`, `test`, `build`, `test:e2e` |
| Commit hook | `.githooks/commit-msg` | Enforces Conventional Commits locally (`git config core.hooksPath .githooks`) |
| Dependency updates | `renovate.json` | Extends `hononeko/renovate-config` with 7-day release age (exempts `ghcr.io/hononeko/**` and `gcr.io/distroless/**`; disables self-reference updates on `docs/docker-compose.yml`) |

## Companion Subsystems (`native/miru-img/`, `telemetry-worker/`)

| Subsystem | Path | Notes |
|---|---|---|
| Native image crate | `native/miru-img/Cargo.toml`, `native/miru-img/src/lib.rs` | Minimal Rust `cdylib` (`image`, `fast_image_resize`, `webp`, `jpeg-encoder`) invoked by `NativeImageTranscoder` via Java FFM; built into `/opt/miru/native/libmiru_img.so` in `Dockerfile` (`cd native/miru-img && cargo test`) |
| Telemetry worker | `telemetry-worker/wrangler.jsonc`, `telemetry-worker/src`, `telemetry-worker/migrations`, `telemetry-worker/grafana-dashboard.json` | Zero-PII Cloudflare Worker + D1 receiver for Miru's opt-in daily version heartbeat (`POST /v1/ping`, `GET /v1/stats`, 90-day daily prune cron); see `telemetry-worker/README.md` (`cd telemetry-worker && bun run typecheck && bun run test && bun run check`) |

## Container Image (`Dockerfile`)

Six-stage multi-arch build (`amd64` + `arm64`, nonroot UID/GID `10001`), plus optional `prebuilt-web` / `prebuilt-backend` CI fast-path stages selected via `WEB_STAGE` / `BACKEND_STAGE` build args:
1. `web-build` (Bun Alpine) -> builds precompressed static PWA (`web/build`)
2. `build` (JDK) -> `downloadDependencies` cached layer across `build-logic/` + all 8 subprojects, then `./gradlew :miru-app:shadowJar`
3. `app-prepare` -> extracts arch-specific `libsqlitejdbc.so` to `/opt/miru/native` and strips other native libs so `/tmp` can mount `noexec,nosuid,nodev`
4. `jre-build` -> trimmed `jlink` runtime
5. `native-img-build` (Rust Debian 13) -> compiles `native/miru-img/` into `/opt/miru/native/libmiru_img.so` (+ `libgcc_s.so.1` via `RPATH=$ORIGIN`)
6. Final runtime: Distroless `base-nossl-debian13:nonroot`, G1GC periodic heap-uncommit flags, `STATIC_WEB_DIR=/opt/miru/static`, `SQLITE_PATH=/data/miru.db`, `-Dmiru.image.lib.path=/opt/miru/native/libmiru_img.so`

## Helm Chart (`charts/miru/`)

`charts/miru/Chart.yaml` keeps `version: 0.0.0` and `appVersion: edge`, and `charts/miru/values.yaml`
keeps `image.tag: "edge"` in git; `.github/actions/publish-chart/action.yml` stamps all three when
publishing RCs (`main.yml`) or releases (`cd.yml`) to `oci://ghcr.io/hononeko/charts/miru`.

| File | Purpose |
|---|---|
| `charts/miru/values.yaml`, `charts/miru/values.schema.json`, `charts/miru/.helmignore` | Chart configuration defaults, strict JSON schema validation, and package ignore rules |
| `charts/miru/templates/_helpers.tpl`, `charts/miru/templates/NOTES.txt` | Name/label helpers (63-char safe), config validation `fail` guards, post-install notes |
| `charts/miru/templates/deployment.yaml`, `charts/miru/templates/statefulset.yaml`, `charts/miru/templates/serviceaccount.yaml` | `restricted` Pod Security Standard workload (`Deployment` default with `RollingUpdate` + `preStop` delay allowed on PostgreSQL when `leaderElection.enabled: true`, or `StatefulSet` with `volumeClaimTemplates` / `dataSourceRef`) |
| `charts/miru/templates/service.yaml`, `charts/miru/templates/service-headless.yaml`, `charts/miru/templates/service-metrics.yaml` | Main HTTP service, StatefulSet headless service, and optional dedicated Prometheus metrics service |
| `charts/miru/templates/configmap.yaml`, `charts/miru/templates/secret.yaml` | Non-secret env vars vs chart-managed secret (skipped when `existingSecret` is set) |
| `charts/miru/templates/pvc.yaml` | Persistent volume for SQLite `/data` under `Deployment` (supports `dataSourceRef`; omitted on PostgreSQL or `StatefulSet`) |
| `charts/miru/templates/ingress.yaml`, `charts/miru/templates/httproute.yaml` | Optional Ingress or Gateway API `HTTPRoute` |
| `charts/miru/templates/networkpolicy.yaml` | Optional default-deny ingress/egress `NetworkPolicy` |
| `charts/miru/templates/servicemonitor.yaml`, `charts/miru/templates/grafana-dashboard-configmap.yaml`, `charts/miru/templates/grafanadashboard.yaml` | Optional Prometheus Operator `ServiceMonitor`, Grafana sidecar dashboard `ConfigMap`, and Grafana Operator `GrafanaDashboard` (`grafana.integreatly.org/v1beta1`) from `charts/miru/files/miru-dashboard.json` |
| `charts/miru/tests` | `helm-unittest` suites (`deployment_test.yaml`, `grafanadashboard_test.yaml`, `image_test.yaml`, `networkpolicy_test.yaml`, `notes_test.yaml`, `statefulset_test.yaml`, `validation_test.yaml`) run in `validate.yml` |

## GitHub Actions Workflows & Composite Actions (`.github/`)

| File | Trigger | Role |
|---|---|---|
| `.github/workflows/pr.yml` | Pull requests | Read-only, path-filtered (`changes`): fans out `artifacts.yml` + `validate.yml` in parallel, then `e2e.yml` + `image.yml` (`push: false`; `amd64` by default or multi-arch for Dockerfile/Gradle/workflow PRs) in parallel |
| `.github/workflows/main.yml` | Push to `main`, `workflow_dispatch` | Computes version (`version.yml`) + RC target (`rc-target`); skips rebuilds on non-releasable pushes when prior RC exists; runs `artifacts.yml`/`validate.yml` then `e2e.yml`/`image.yml` in parallel; gates RC image & chart publishing on all checks; updates rolling Draft Release, publishes GitHub Pages reports (`publish-reports`, non-blocking), and prunes stale caches (`prune-caches`) |
| `.github/workflows/artifacts.yml` | Reusable (`workflow_call`) | Parallel `build-web` (static PWA `web-build` artifact) and `build-jar` (`shadowJar` `miru-jar` artifact using Gradle build cache) so `e2e.yml` and `image.yml` start immediately |
| `.github/workflows/validate.yml` | Reusable (`workflow_call`) | Parallel path-gated jobs: `lint` (actions, report builder tests, Dockerfile, `.context/sync-inventory.mjs --check`, `docs/docker-compose.yml`, Helm strict + kubeconform + `helm-unittest`), `frontend` (`api:check`, `check`, `test`), `detekt-main`/`detekt-test` (isolated caches pruned via `prune-gradle-cache`), 4 module-aligned `backend-unit` shards feeding offline `backend` (`:koverXmlReport`/`:koverVerify` + 80% changed-line gate), and `integration` (PostgreSQL Testcontainers `integrationTest`) |
| `.github/workflows/e2e.yml` | Reusable (`workflow_call`) | 3-shard balanced (`a11y`, `modals`, `core`), 4-worker Playwright suite reusing `miru-jar`, `web-build`, and `@playwright/test`-version-keyed cached Chromium (written by `core` shard only) with `-XX:TieredStopAtLevel=1` JVM startup, plus optional per-shard blob report upload (`upload-reports`) for merged HTML publishing |
| `.github/workflows/image.yml` | Reusable (`workflow_call`) | Multi-arch (or `amd64`-only) buildx build (reusing prebuilt JAR/PWA artifacts from the current run or an optional `artifacts-run-id` when `prebuilt: true`, writing BuildKit GHA cache only on `main` pushes when `Dockerfile` is unwarmed) + `/healthz` smoke test + Trivy CVE scan (`os,library` on `amd64`, `os` on `arm64`, `cache: false`) + optional per-arch GHCR digest push |
| `.github/workflows/version.yml` | Reusable (`workflow_call`) | Derives next semver / RC / snapshot tags and resolved `commit_sha` (supporting optional `ref` SHA) from Conventional Commits via `hononeko/actions/version@v1` |
| `.github/workflows/cd.yml` | Manual (`workflow_dispatch`) | Optional `sha` target (verified on `main`): `plan` (`rc-target` lookup, friendly notes + auto-detected Upgrade Notes) -> `release` Environment approval -> `promote` (Trivy CVE scan, floating `X`/`X.Y`/`X.Y.Z`/`latest` tags with retries, Helm chart via `publish-chart`, stamped `docker-compose.yml` + `SHA256SUMS` assets, merges manual draft highlights & deletes superseded draft on HEAD releases, injects Upgrade Notes/commands & collapsed digests via `release-upgrade-notes`) -> parallel `prune-images` & `prune-charts` (all `<= X.Y.Z` RC images/charts + aged untagged orphans) |
| `.github/workflows/snapshot.yml`, `.github/workflows/snapshot-cleanup.yml` | `workflow_run` (`PR Validation` completed) & PR `snapshot` label / PR close | Publishes on-demand multi-arch PR snapshot images strictly after `PR Validation` succeeds (reusing `miru-jar`/`web-build` artifacts from `PR Validation` when available and unexpired, otherwise building from source in `image.yml`), and deletes them when PR closes |
| `.github/workflows/codeql.yml` | Push, PR, weekly | Path-filtered on PRs and `main` pushes (all three languages on weekly schedule or fallback): CodeQL (`actions`, `java-kotlin`, `javascript-typescript`) using `.github/codeql/codeql-config.yml` |
| `.github/actions/prune-gradle-cache/action.yml` | Composite action | Backdates restored Gradle build-cache entry access times before builds (`prepare`) and prunes unused entries via `atime` (with a byte-budget `noatime` fallback) after builds (`prune`) |
| `.github/actions/publish-chart/action.yml` | Composite action | Packages, attests, and pushes `charts/miru` to `oci://ghcr.io/hononeko/charts/miru` for both RCs and stable releases |
| `.github/actions/rc-target/action.yml` | Composite action | Resolves the latest releasable commit SHA/tag in the current release range for `main.yml` RC reuse/rescue and `cd.yml` promotion |
| `.github/actions/release-upgrade-notes/action.yml` | Composite action | Auto-detects version-specific release notices (`docs/releases/<version>.md`), Flyway migrations, new/removed env vars, Helm values changes, and `docs/upgrading/<major>.<minor>.md` upgrade guides for GitHub Release notes, plus inserts Upgrade commands and collapsed Digests & Provenance Verification before Full Changelog |
| `.github/scripts/build-test-report.mjs`, `.github/scripts/build-test-report.test.mjs` | CI script + `node:test` suite | Zero-dependency static quality report generator invoked by `main.yml` (`publish-reports`) to parse Kotest/Helm JUnit XML, Kover XML, Vitest JSON, merged Playwright JSON, Trivy CVE JSON, Detekt Checkstyle XML, CodeQL status, and lint/typecheck summaries into GitHub Pages HTML, `summary.json`, Shields.io badge JSONs, and Step Summary Markdown |

## Docs

- Root design/product guides: `PRODUCT.md`, `DESIGN.md`, `README.md`, `SECURITY.md`.
- Technical references: `docs/environment-variables.md`, `docs/security.md`, `docs/compatibility.md`, `docs/integrating.md`, `docs/history-filtering.md`, `docs/webhooks.md`, `docs/backups.md`, `docs/tautulli-api.md`, `docs/benchmarks.md`, `docs/docker-compose.yml`, `docs/upgrading/2.0.md`, `docs/architecture/adr-001-atomic-write-through-rollups.md`, `docs/architecture/adr-002-postgres-brin-and-partitioning.md`, `docs/architecture/adr-003-external-integrations-and-api-edges.md`, `docs/architecture/adr-004-native-history-import-and-cross-server-dedup.md`, `docs/architecture/adr-005-sparse-play-upgrade-and-duplicate-reconciliation.md`, `docs/architecture/tracearr-import.md`, `docs/architecture/user-tracking-ignore.md`, `charts/miru/README.md`.
- Reproducible benchmark harness: `benchmarks/` (`run.mjs`, `compare.mjs`, `frontend-bench.mjs`, `mock-plex.mjs`, `seed-tautulli-db.mjs`, `lib/`, `targets/`).
- Expanded mock media server suite & zero-production-change public demo stack: `demo/` (`mocks/` for Plex, Jellyfin, Silo, Navidrome, Dispatcharr + shared catalog/artwork/users, `overlay/` + `Dockerfile.demo` thin static banner image built `FROM` the production Miru image, `proxy/server.mjs` fail-closed read-only edge proxy with cookie-backed preferences, `seed/seed-demo.mjs`, `dev-stack.sh`, `Dockerfile.mocks`, `docker-compose.yml`, `values-demo.yaml`, `k8s-mocks.yaml`, `README.md`).
