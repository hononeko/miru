# Flow: Local Verification, Invariants & Releases

Quick reference for quality gates, automated cross-file parity checks, and the release pipeline.
Build/CI inventory: `domains/build-deploy-and-ci.md`.

## 1. Local Verification Matrix

Run the subsets matching what you changed (and all backend gates in `AGENTS.md` before committing):

| Scope | Command | Mirrors CI Job |
|---|---|---|
| Context map drift | `bun .context/sync-inventory.mjs --check` (or `node ...`) | `validate.yml` (`lint`) |
| Backend quality, tests, coverage & JAR | `./gradlew check test koverXmlReport koverVerify shadowJar` (`integrationTest` is excluded from Kover instrumentation) | `validate.yml` (`detekt` matrix, `backend` incl. >= 80% changed-line unit-test coverage on `build/reports/kover/report.xml` for PRs touching `miru-*/` or Gradle scripts), `artifacts.yml` (`build-jar`) |
| PostgreSQL integration tests | `./gradlew integrationTest` (needs Docker for Testcontainers) | `validate.yml` (`integration`) |
| Frontend schema, types, tests, build | `cd web && bun run api:check && bun run check && bun run test && bun run build` | `validate.yml` (`frontend`), `artifacts.yml` (`build-web`) |
| Playwright E2E | `./gradlew shadowJar && (cd web && bun run build && bun run test:e2e)` | `e2e.yml` (`e2e`: 3 balanced shards) |
| Helm chart lint & render | `helm lint charts/miru --strict --set auth.sessionSecret=ci-session-secret-0123456789abcdefghij` | `validate.yml` (`lint`: kubeconform matrix, `helm-unittest` in `charts/miru/tests`, negative cases) |

## 2. Automated Cross-File Parity Invariants

These pairs are enforced by tests or CI — changing one without the other breaks the build:

| Source of Truth | Must Stay In Sync With | Enforced By |
|---|---|---|
| `miru-api/src/main/resources/openapi/openapi.yaml` | Ktor mounted `/api/v1` routes & `web/src/lib/api/schema.d.ts` (`cd web && bun run api:gen`) | `OpenApiRouteParityTest.kt` & `validate.yml` (`bun run api:check`) |
| `miru-persistence/src/main/resources/db/migration/sqlite/` | `miru-persistence/src/main/resources/db/migration/postgres/` | `SqliteRepositoryTest` + `PostgresRepositoryIntegrationTest` + `sync-inventory.mjs --check` |
| `docs/grafana/miru-dashboard.json` | `charts/miru/files/miru-dashboard.json` & `MiruMetricsService.kt` | `MiruMetricsServiceTest.kt` (registered as Gradle `test` input in `miru-app/build.gradle.kts`) |
| `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigLoader.kt` & `logback.xml` | `docs/environment-variables.md`, `.env.example`, & `charts/miru/` | `RepoDocumentationParityTest.kt` & `HelmChartConfigParityTest.kt` (registered as Gradle `test` inputs in `miru-app/build.gradle.kts`) |
| `miru-core/src/main/kotlin/app/hononeko/miru/webhook/WebhookModels.kt` | `docs/webhooks.md` | `RepoDocumentationParityTest.kt` (registered as Gradle `test` input in `miru-app/build.gradle.kts`) |
| Repo structure & `.context/` | `.context/domains/*.md`, `.context/flows/*.md`, `AGENTS.md` | `validate.yml` (`lint`: `node .context/sync-inventory.mjs --check`) |

## 3. Commits, Snapshots & Release Flow

```
PR branch (Conventional Commits via .githooks/commit-msg)
  ├── pr.yml: read-only path-filtered validate (incl. integrationTest) + E2E + image smoke test
  ├── (optional) label "snapshot" -> snapshot.yml publishes ghcr.io/hononeko/miru:pr-<N> after PR Validation succeeds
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
                    └── prune-images & prune-charts (parallel): removes `<= X.Y.Z` RC images/charts + aged untagged orphans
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

## 5. Synthetic Test Credential Helpers

Avoid hardcoding credential-like string literals (passwords, tokens, API keys, JWTs, webhook/session/encryption secrets) in new or updated tests:

- **Backend (Kotlin):** `TestCredentials` in `miru-core/src/testFixtures/kotlin/app/hononeko/miru/auth/TestCredentials.kt` (exposed to all subprojects via `testFixtures(project(":miru-core"))`). Provides `password()`, `weakPassword()`, `username()`, `token()`, `apiKey()`, `plexToken()`, `jellyfinApiKey()`, `siloApiKey()`, `encryptionKey()`, `sessionSecret()`, `webhookSecret()`, `s3AccessKeyId()`, `s3SecretKey()`, and `jwt()`, each with optional `seed` for deterministic round-trip/redaction assertions.
- **Frontend (TypeScript):** `web/src/testing/testCredentials.ts` (imported via `$testing/testCredentials` in Vitest or relative path in Playwright). Provides matching `testPassword()`, `testWeakPassword()`, `testUsername()`, `testToken()`, `testApiKey()`, `testPlexToken()`, `testJellyfinApiKey()`, `testSiloApiKey()`, `testEncryptionKey()`, `testSessionSecret()`, `testWebhookSecret()`, `testS3AccessKeyId()`, `testS3SecretKey()`, `testJwt()`, `testCredentialsPair()`, and the grouped `testCredentials` object.
