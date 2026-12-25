# Flow: Add a Database Migration & Repository Change

Dual-DB parity checklist for SQLite and PostgreSQL. Domain map: `domains/persistence.md`.

## 1. Dual-DB Flyway Migrations (1:1 Parity Required)

Create matching versioned scripts with the **exact same filename** (`V<next>__<snake_case>.sql`) in
both directories:
- `miru-persistence/src/main/resources/db/migration/sqlite`
- `miru-persistence/src/main/resources/db/migration/postgres`

Never modify an already-shipped migration file (Flyway checksum validation fails on existing
installs).

Keep migrations expand/contract compatible with the previous release's running code (during a
PostgreSQL `RollingUpdate`, old leader pods still run until the new pod takes over): add columns as
nullable/defaulted first and defer drops or renames to a follow-up release. For large PostgreSQL
indexes, use `CREATE INDEX CONCURRENTLY` with Flyway `executeInTransaction=false` (`*.sql.conf`).

### SQLite vs. PostgreSQL Dialect Gotchas

| Concern | SQLite | PostgreSQL |
|---|---|---|
| Booleans | `INTEGER NOT NULL DEFAULT 0` (`0`/`1`) | `BOOLEAN NOT NULL DEFAULT FALSE` |
| Timestamps | Stored as epoch milliseconds `INTEGER` (`*_ms`) | Stored as epoch milliseconds `BIGINT` (`*_ms`) |
| Strings | `TEXT` | `TEXT` |
| `ALTER TABLE` | Limited (`ADD COLUMN` works; dropping/modifying constraints needs table-rebuild pattern) | Full `ALTER TABLE` support |
| Foreign keys | `PRAGMA foreign_keys = ON` is set per connection in `DatabaseFactory.kt`; test `ON DELETE CASCADE` on both engines | Enforced natively |
| `LIKE` queries | Case-insensitive for ASCII; escape wildcards with `escapeLikePattern()` | Case-sensitive (`ILIKE` / `lowerCase()`); escape wildcards with `escapeLikePattern()` |

## 2. Exposed Schema, Models & Repositories

| Step | Where | Contract |
|---|---|---|
| Table object | `miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/table/Tables.kt` (or `AuthTables.kt` / `WebhookTables.kt` / `ScheduledJobTables.kt`) | Mirror column names, nullability, defaults, PKs, FKs, and indexes exactly |
| Persistence model | `miru-core/src/main/kotlin/app/hononeko/miru/persistence/model/` | Pure Kotlin data classes; redact secrets in `toString()` if storing credentials |
| Row mapper | `miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/exposed/RowMappers.kt` | Map `ResultRow` cleanly without swallowing nullability |
| Repository | `miru-core/src/main/kotlin/app/hononeko/miru/persistence/repository/*Repository.kt` & `miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/exposed/Exposed*Repository.kt` | Define pure port interface in `:miru-core` + `Exposed*Repository(handle: DatabaseHandle)` in `:miru-persistence` returning `Either<MiruError, T>` via `handle.database.exposedQuery("op_name") { ... }` (or `exposedReadQuery` for read-only paths, `SqlDialectOps` / `SqlBuilder` for dialect-specific SQL, and `ExposedTransactionRunner` for multi-repo transactions) |

## 3. Dual-DB Verification & Tests

1. Add test cases to the shared Kotest contract spec:
   `miru-persistence/src/test/kotlin/app/hononeko/miru/persistence/RepositoryContractSpec.kt`
   — this automatically runs every new test against **both**:
   - SQLite suites (`SqliteCoreContractTest.kt`, `SqliteHistoryAndGraphContractTest.kt`, `SqliteAuthAndAnalyticsContractTest.kt`, `SqliteRepositoryTest.kt` in `miru-persistence/src/test/kotlin/app/hononeko/miru/persistence/`, run via `./gradlew :miru-persistence:test`)
   - `miru-persistence/src/test/kotlin/app/hononeko/miru/persistence/PostgresRepositoryIntegrationTest.kt` (`./gradlew integrationTest`, requires Docker/Testcontainers)
2. If the migration backfills or transforms existing rows, add an upgrade-path test (see reference
   `miru-persistence/src/test/kotlin/app/hononeko/miru/persistence/MediaUserLinkModeMigrationCheck.kt`).
3. Run both suites before committing:
   ```bash
   ./gradlew test
   ./gradlew integrationTest
   ```

## 4. Keep Context in Sync

If you added a new SQL table or `*Repository.kt` file, add it to `.context/domains/persistence.md`
and run `bun .context/sync-inventory.mjs --check` (which also enforces 1:1 filename parity between
`sqlite/` and `postgres/` migrations).
