# Domain: Persistence & Dual-DB Parity

Scope: `persistence/` (`table/`, `model/`, `repository/`), Flyway SQL migrations for SQLite and
PostgreSQL, and dual-DB repository tests. Adding a schema change: `flows/add-db-migration.md`.

## Database Infrastructure (`src/main/kotlin/app/hononeko/miru/persistence/`)

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Factory & Flyway | `src/main/kotlin/app/hononeko/miru/persistence/DatabaseFactory.kt`, `BackfillHistoryDimensionsMigration.kt` | `DatabaseDialect` (`SQLITE`, `POSTGRES`), `DatabaseHandle` (`database` + `readDatabase`), HikariCP + Flyway (`validateMigrationNaming(true)`, `BackfillHistoryDimensionsMigration` Java migration for `V50`). SQLite uses a single-writer pool (WAL, `foreign_keys=ON`) plus a dedicated WAL read-only pool (`PRAGMA query_only=ON`) for concurrent reads. Redacts passwords on init failure |
| Query & transaction helper | `src/main/kotlin/app/hononeko/miru/persistence/ExposedSupport.kt` | `DatabaseTransactionRunner` / `ExposedTransactionRunner` (`withTransaction`, `withReadTransaction`, coroutine-context propagation via `ActiveDbTransactionContext` + Exposed `TransactionContextElement`, `runAfterTransactionCommit` post-commit hooks), `Database.exposedQuery` & `exposedReadQuery` (join active tx or run standalone on `Dispatchers.IO`, wrap SQL errors into `MiruError.PersistenceError` with password redaction, rethrow `CancellationException`), and `escapeLikePattern()` |
| Readiness probe | `src/main/kotlin/app/hononeko/miru/persistence/DatabaseReadinessCheck.kt` | Executes lightweight connectivity probe for `/readyz` |
| Caching & snapshots | `src/main/kotlin/app/hononeko/miru/persistence/repository/ReferenceTableSnapshot.kt`, `CachingMediaServerRepository.kt`, `CachingWebhookTargetRepository.kt` | In-memory write-through snapshot wrappers for `media_servers` and `webhook_targets` to avoid repeated hot-path DB reads; bypassed on followers (`isCacheActive = isLeader`) and cleared on leadership handoff |
| Row mappers | `src/main/kotlin/app/hononeko/miru/persistence/repository/RowMappers.kt` | Shared Exposed `ResultRow` -> persistence model mappers |
| Stats rollups | `src/main/kotlin/app/hononeko/miru/analytics/rollup/StatsRollupSupport.kt`, `StatsRollupQueries.kt`, `WrappedPatternQueries.kt` | Write-through delta batching (sorted PK order), rollback drift check & atomic rebuild, boundary-split daily/monthly/yearly rollup, rewatch, and Personal Wrapped pattern queries |
| Analytics queries | `src/main/kotlin/app/hononeko/miru/analytics/persistence/AnalyticsQueryRepository.kt`, `WrappedSnapshotRepository.kt`, `PersonalHighlightsSnapshotRepository.kt` | `AnalyticsQueryRepository` + `ExposedAnalyticsQueryRepository` for SQL-pushed overview, heatmap, clients, wrapped, rewatch, highlights, and pattern queries; `WrappedSnapshotRepository` for persistent Personal Wrapped pattern snapshots; `PersonalHighlightsSnapshotRepository` for persistent Timely Personal Highlights snapshots |
| Models | `src/main/kotlin/app/hononeko/miru/persistence/model` | `PersistenceModels.kt` (servers, users, sessions, history, libraries, filters), `MediaServerSlug.kt` (canonical slug validation & collision-free generation), `AnalyticsPersistenceModels.kt` (SQL pushdown & rollup aggregations), `AuthPersistenceModels.kt`, `GuardrailPersistenceModels.kt`, `WebhookPersistenceModels.kt` |

## Tables & Repositories

| SQL Table | Exposed Object (`persistence/table/`) | Repository (`persistence/repository/`) | Notes |
|---|---|---|---|
| `media_servers` | `MediaServersTable` (`Tables.kt`) | `MediaServerRepository.kt` (+ `CachingMediaServerRepository.kt`) | PK `id`, unique `slug` (persistent URL-safe identifier), unique `machine_id`, optional `encrypted_token` (AES-GCM), cascade deletes server data |
| `users` | `UsersTable` (`Tables.kt`) | `UserRepository.kt` | PK `id`, unique `(server_id, external_user_id)`, admin-set `alias`, `deactivated_at_ms` for revoked server access |
| `active_sessions` | `ActiveSessionsTable` (`Tables.kt`) | `ActiveSessionRepository.kt` | Composite PK `(server_id, session_key, rating_key)` |
| `playback_history` | `PlaybackHistoryTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Narrow 19-column fact table (`id` PK, unique nullable `external_import_key`, partial unique live-play key, `NOT NULL` integer/bigint FKs `device_dim_id`, `stream_profile_dim_id`, `media_dim_id`), keyset cursor pagination on `(stopped_at_ms, id)`, rollup-backed O(1) unfiltered count, and indexed SQL pushdown for heatmap, clients, rewatch & watch-time queries |
| `history_device_dim` | `HistoryDeviceDimTable` (`Tables.kt`) | `HistoryDimensionStore.kt`, `PlaybackHistoryRepository.kt` | Content-addressed immutable player/device dimension (`fingerprint` SHA-256 unique, `player_name`, `player_product`, `player_platform`, `normalized_platform`, `player_machine_id`) |
| `history_stream_profile_dim` | `HistoryStreamProfileDimTable` (`Tables.kt`) | `HistoryDimensionStore.kt`, `PlaybackHistoryRepository.kt` | Content-addressed immutable stream/codec/transcode-cause dimension (`fingerprint` SHA-256 unique, 21 stream telemetry & cause fields) |
| `history_media_dim` | `HistoryMediaDimTable` (`Tables.kt`) | `HistoryDimensionStore.kt`, `PlaybackHistoryRepository.kt` | Content-addressed immutable server-scoped media metadata dimension (`server_id` cascade delete, `fingerprint` SHA-256 unique, rating key, type, titles, indices, year, thumb, section, duration), accelerated for substring search via SQLite FTS5 trigram (`history_media_dim_fts`) and PostgreSQL `pg_trgm` GIN |
| `daily_playback_rollups` | `DailyPlaybackRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through daily play/duration rollup PK `(utc_day, server_id, user_id)` with FK cascades |
| `hourly_playback_rollups` | `HourlyPlaybackRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through UTC-hourly per-user play/duration rollup PK `(utc_hour, server_id, user_id)` with FK cascades |
| `server_hourly_playback_rollups` | `ServerHourlyPlaybackRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through UTC-hourly server-scoped play/duration rollup PK `(utc_hour, server_id)` with FK cascade |
| `monthly_stream_tech_rollups` | `MonthlyStreamTechRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through monthly `(device_dim_id, stream_profile_dim_id)` play/duration rollup PK `(utc_month, server_id, user_id, device_dim_id, stream_profile_dim_id)` serving `stats/clients` and `stats/transcode-causes` |
| `monthly_decision_rollups` | `MonthlyDecisionRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through monthly stream decision/completion rollup PK `(utc_month, server_id, user_id, stream_decision, hw_transcode)` with FK cascades |
| `monthly_dimension_rollups` | `MonthlyDimensionRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through monthly platform/client/library rollup PK `(utc_month, server_id, user_id, dimension_type, dimension_key)` with FK cascades |
| `monthly_media_rollups` | `MonthlyMediaRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through monthly movie/show/track rollup PK `(utc_month, server_id, user_id, media_type, media_key)` with `completed_plays`, `watch_ratio_bp`, unified movie & track keys, and FK cascades |
| `server_monthly_media_rollups` | `ServerMonthlyMediaRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through monthly server-scoped movie/show/track rollup PK `(utc_month, server_id, media_type, media_key)` with `completed_plays`, `watch_ratio_bp`, unified movie & track keys, and FK cascades |
| `yearly_media_rollups` | `YearlyMediaRollupsTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Write-through yearly server-scoped movie/show/track rollup PK `(utc_year, server_id, media_type, media_key)` with `completed_plays`, `watch_ratio_bp`, unified movie & track keys, and FK cascades |
| `stats_rollup_state` | `StatsRollupStateTable` (`Tables.kt`) | `PlaybackHistoryRepository.kt` | Singleton (`id = 1`) rollup checksum/watermark, chunked resumable rebuild checkpoint (`rebuild_*`), and `enrichment_version` for O(1) startup/leader-takeover drift detection and bounded-memory recovery |
| `wrapped_insights_snapshots` | `WrappedInsightsSnapshotsTable` (`Tables.kt`) | `analytics/persistence/WrappedSnapshotRepository.kt` | Persistent Personal Wrapped pattern snapshots PK `(viewer_scope_key, utc_year, time_zone_id)` with `detector_version`, frozen past years, and 24h TTL on current year |
| `personal_highlights_snapshots` | `PersonalHighlightsSnapshotsTable` (`Tables.kt`) | `analytics/persistence/PersonalHighlightsSnapshotRepository.kt` | Persistent calendar-gated Timely Personal Highlights snapshots PK `(viewer_scope_key, window_key, time_zone_id)` with `detector_version`, 24h TTL, and nightly refresh |
| `library_sections` | `LibrarySectionsTable` (`Tables.kt`) | `LibraryRepository.kt` | Composite PK `(server_id, section_key)` |
| `library_snapshots` | `LibrarySnapshotsTable` (`Tables.kt`) | `LibraryRepository.kt` | FK `(server_id, section_key)` -> `library_sections`, stores `aggregates_json` |
| `media_items_cache` | `MediaItemsCacheTable` (`Tables.kt`) | `LibraryRepository.kt` | Composite PK `(server_id, rating_key)`, `grandparent_rating_key`, enriched metadata (`genres_json`, `directors_json`, `cast_json`, `studio`, `metadata_synced_at_ms`), single-query stale media join |
| `user_library_access` | `UserLibraryAccessTable` (`Tables.kt`) | `LibraryRepository.kt` | Composite PK `(server_id, external_user_id)`, `all_libraries` + `section_keys_json` |
| `guardrail_rules` | `GuardrailRulesTable` (`Tables.kt`) | `GuardrailRepository.kt` | PK `rule_type` (`TRANSCODE_4K`, `PAUSED_TIMEOUT`, `CONCURRENT_STREAMS`) |
| `stream_termination_audit` | `StreamTerminationAuditTable` (`Tables.kt`) | `GuardrailRepository.kt` | Append-only manual & guardrail termination/warning audit log with partial unique `idempotency_key` for deduplicated guardrail audits |
| `auth_accounts` | `AuthAccountsTable` (`AuthTables.kt`) | `AuthRepository.kt` (`AuthAccountRepository`) | Unique `username_normalized`, `role_mode`, `media_user_link_mode`, `email_verified`, `auth_provider`, account display name & stored avatar |
| `auth_account_media_users` | `AuthAccountMediaUsersTable` (`AuthTables.kt`) | `AuthRepository.kt` (`AuthAccountRepository`) | Join `(account_id, media_user_id)` with unique media-user ownership scoping `USER` visibility & unified stats |
| `auth_sessions` | `AuthSessionsTable` (`AuthTables.kt`) | `AuthRepository.kt` (`AuthSessionRepository`) | Stores hashed session token (`token_hash`), `expires_at_ms` |
| `api_keys` | `ApiKeysTable` (`AuthTables.kt`) | `AuthRepository.kt` (`ApiKeyRepository`) | Stores `key_prefix` + `key_hash`, `role`, `revoked_at_ms` |
| `user_preferences` | `UserPreferencesTable` (`AuthTables.kt`) | `AuthRepository.kt` (`UserPreferencesRepository`) | PK `account_id` (theme, time/date format, default stats range, analytics metric, motion preference, smooth live progress, dashboard highlights visibility, optional IANA `time_zone`) |
| `webhook_targets` | `WebhookTargetsTable` (`WebhookTables.kt`) | `WebhookRepository.kt` (+ `CachingWebhookTargetRepository.kt` with `invalidateCache()`) | Subscribed events, `server_scope` (`ALL`/`SELECTED`), thresholds/cooldowns, encrypted signing secret & auth header |
| `webhook_target_servers` | `WebhookTargetServersTable` (`WebhookTables.kt`) | `WebhookRepository.kt` (`WebhookTargetRepository`) | Composite PK `(target_id, server_id)` with `ON DELETE CASCADE` to both `webhook_targets` and `media_servers` (fail-closed on server delete) |
| `webhook_deliveries` | `WebhookDeliveriesTable` (`WebhookTables.kt`) | `WebhookRepository.kt` (`WebhookDeliveryRepository`) | Delivery log (status, attempts, HTTP status, duration, redacted error) |
| `scheduled_jobs` | `ScheduledJobsTable` (`ScheduledJobTables.kt`) | `ScheduledJobRepository.kt` | PK `job_id`, enabled flag, optional UTC cron override, optional `run_on_startup` override, last run status/duration/summary/error, `next_run_at_ms` |
| `scheduled_job_runs` | `ScheduledJobRunsTable` (`ScheduledJobTables.kt`) | `ScheduledJobRepository.kt` | PK `id`, FK `job_id` (`ON DELETE CASCADE`), trigger type (`CRON`/`MANUAL`/`STARTUP`), status, duration, summary/error, indexed `(job_id, started_at_ms DESC)` |
| `release_check_state` | `ReleaseCheckStateTable` (`Tables.kt`) | `ReleaseCheckStateRepository.kt` | Singleton (`id = 1`) persisted latest GitHub release snapshot & `checked_at_ms` written by leader's `release_update_check` job for non-blocking HA reads |

Exact paths for table files:
- `src/main/kotlin/app/hononeko/miru/persistence/table/Tables.kt`
- `src/main/kotlin/app/hononeko/miru/persistence/table/AuthTables.kt`
- `src/main/kotlin/app/hononeko/miru/persistence/table/WebhookTables.kt`
- `src/main/kotlin/app/hononeko/miru/persistence/table/ScheduledJobTables.kt`

## Migrations & Dual-DB Test Contract

| Concern | Path | Contract |
|---|---|---|
| SQLite migrations | `src/main/resources/db/migration/sqlite` | Versioned `V<N>__<desc>.sql`; must match `postgres/` 1:1 in filename and semantics |
| PostgreSQL migrations | `src/main/resources/db/migration/postgres` | Versioned `V<N>__<desc>.sql`; must match `sqlite/` 1:1 |
| Shared contract specs | `src/test/kotlin/app/hononeko/miru/persistence/RepositoryContractSpec.kt`, `AnalyticsPushdownParitySpec.kt`, `LimitBoundaryContractSpec.kt`, `ReferenceSnapshotContractSpec.kt`, `StatsCacheContractSpec.kt`, `TransactionRunnerContractSpec.kt` | Shared Kotest specs included by both SQLite and PostgreSQL test suites |
| SQLite & Postgres suites | `src/test/kotlin/app/hononeko/miru/persistence/SqliteRepositoryTest.kt`, `SqliteReadPoolTest.kt`, `PostgresRepositoryIntegrationTest.kt` | SQLite runs in `./gradlew test`; PostgreSQL runs in `./gradlew integrationTest` via Testcontainers |
| Migration checks | `src/test/kotlin/app/hononeko/miru/persistence/MediaUserLinkModeMigrationCheck.kt`, `MediaServerSlugMigrationCheck.kt`, `QueryIndexMigrationCheck.kt`, `StarSchemaUpgradeMigrationCheck.kt` | Verifies upgrade-path migrations and query indexes across both dialects |
