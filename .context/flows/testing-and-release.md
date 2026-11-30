# Flow: Local Verification, Invariants & Releases

Quick reference for quality gates, automated cross-file parity checks, and the release pipeline.
Build/CI inventory: `domains/build-deploy-and-ci.md`.

## 1. Local Verification Matrix

Run the subsets matching what you changed (and all backend gates in `AGENTS.md` before committing):

| Scope | Command | Mirrors CI Job |
|---|---|---|
| Context map drift | `bun .context/sync-inventory.mjs --check` (or `node ...`) | `validate.yml` (`lint`) |
| Backend quality & unit tests | `./gradlew check && ./gradlew test && ./gradlew shadowJar` | `validate.yml` (`backend`, `build-jar`) |
| Coverage gate (local) | `./gradlew test koverXmlReport koverVerify` (unit tests only; `integrationTest` is excluded from Kover instrumentation) | `validate.yml` (`backend`: >= 80% changed-line unit-test coverage on `build/reports/kover/report.xml` for PRs touching `src/` or Gradle scripts) |
| PostgreSQL integration tests | `./gradlew integrationTest` (needs Docker for Testcontainers) | `validate.yml` (`backend`) |
| Frontend schema, types, tests, build | `cd web && bun run api:check && bun run check && bun run test && bun run build` | `validate.yml` (`frontend`) |
| Playwright E2E | `./gradlew shadowJar && (cd web && bun run build && bun run test:e2e)` | `validate.yml` (`e2e`) |
| Helm chart lint & render | `helm lint charts/miru --strict --set auth.sessionSecret=ci-session-secret-0123456789abcdefghij` | `validate.yml` (`lint`: kubeconform matrix, `helm-unittest` in `charts/miru/tests`, negative cases) |

## 2. Automated Cross-File Parity Invariants

These pairs are enforced by tests or CI — changing one without the other breaks the build:

| Source of Truth | Must Stay In Sync With | Enforced By |
|---|---|---|
| `src/main/resources/openapi/openapi.yaml` | `web/src/lib/api/schema.d.ts` (`cd web && bun run api:gen`) | `validate.yml` (`bun run api:check`) |
| `src/main/resources/db/migration/sqlite/` | `src/main/resources/db/migration/postgres/` | `SqliteRepositoryTest` + `PostgresRepositoryIntegrationTest` + `sync-inventory.mjs --check` |
| `docs/grafana/miru-dashboard.json` | `charts/miru/files/miru-dashboard.json` & `MiruMetricsService.kt` | `MiruMetricsServiceTest.kt` (registered as Gradle `test` input in `build.gradle.kts`) |
| `src/main/kotlin/app/hononeko/miru/config/AppConfig.kt` & `logback.xml` | `docs/environment-variables.md` & `.env.example` | `AppConfigLoaderTest.kt` (registered as Gradle `test` input in `build.gradle.kts`) |
| `src/main/kotlin/app/hononeko/miru/webhook/WebhookModels.kt` | `docs/webhooks.md` | `WebhookRailTest.kt` (registered as Gradle `test` input in `build.gradle.kts`) |
| Repo structure & `.context/` | `.context/domains/*.md`, `.context/flows/*.md`, `AGENTS.md` | `validate.yml` (`lint`: `node .context/sync-inventory.mjs --check`) |

## 3. Commits, Snapshots & Release Flow

```
PR branch (Conventional Commits via .githooks/commit-msg)
  ├── pr.yml: path-filtered validate (incl. integrationTest) + image smoke test
  ├── (optional) label "snapshot" -> snapshot.yml publishes ghcr.io/hononeko/miru:pr-<N>
  └── merge to main
        └── main.yml: version.yml + plan (`rc-target` + path-filtered validate)
              ├── updates rolling Draft GitHub Release (friendly notes + auto Upgrade Notes)
              ├── publishes `edge` + `X.Y.Z-rc.N` image & chart (skipped when non-releasable & RC exists)
              └── manual cd.yml (workflow_dispatch, optional `sha`):
                    ├── plan: verifies `sha` on `main`, renders friendly notes & Upgrade Notes, resolves `rc-target`, checks Compose & Helm
                    ├── promote (`release` GitHub Environment approval):
                    │     ├── Trivy CVE scan -> promotes RC -> `X.Y.Z`, `X.Y`, `X`, `latest`
                    │     ├── publishes Helm chart `X.Y.Z` -> oci://ghcr.io/hononeko/charts/miru
                    │     └── creates GitHub Release (chart, `docker-compose.yml`, `SHA256SUMS`, draft highlights, Upgrade Notes/commands, collapsed digests)
                    └── prune: removes `<= X.Y.Z` RC images/charts + aged untagged orphans
```

## 4. Release Pitfalls

- **Never bump chart/image placeholders by hand:** Keep `version: 0.0.0` and `appVersion: edge` in
  `charts/miru/Chart.yaml` and `image.tag: "edge"` in `charts/miru/values.yaml`; `publish-chart`
  stamps all three for RCs and releases.
- **Pin GitHub Actions by commit SHA** (with a version comment), except first-party
  `hononeko/actions/*@v1` (whitelisted in `.github/codeql/codeql-config.yml`).
- **Compiler warnings are fatal:** `build.gradle.kts` sets `allWarningsAsErrors = true` and runs
  type-resolved `detektMain` + `detektTest`.
- **SQLite native lib in Docker:** `Dockerfile` pre-extracts `libsqlitejdbc.so` into
  `/opt/miru/native` so containers run with `readOnlyRootFilesystem: true` and `noexec` `/tmp`.
