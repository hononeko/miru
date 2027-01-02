package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.persistence.rollup.RebuildChunkOutcome
import app.hononeko.miru.persistence.rollup.RebuildStartAction
import app.hononeko.miru.persistence.rollup.StatsQueryScope
import app.hononeko.miru.persistence.rollup.beginOrResumeRollupRebuildInTransaction
import app.hononeko.miru.persistence.rollup.lookupLatestMovieMetadataFromDims
import app.hononeko.miru.persistence.rollup.lookupLatestShowMetadataFromDims
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.persistence.rollup.processRollupRebuildChunkInTransaction
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.HistoryCursor
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackWriteEnricher
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.TimeToFirstPlayBucketKey
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.persistence.model.BackupSettingsRecord
import app.hononeko.miru.persistence.model.ReleaseCheckStateRecord
import app.hononeko.miru.persistence.model.TelemetryStateRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.model.StaleMediaItemRecord
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.StreamTerminationAuditRecord
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditFilter
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.exposed.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.GuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.HistoryDimensionStore
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.StreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.persistence.exposed.isCompilationArtistName
import app.hononeko.miru.persistence.exposed.ExposedAnalyticsQueryRepository
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRecord
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import app.hononeko.miru.session.event.StopReason
import arrow.core.right
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.string.shouldNotContain
import java.time.Instant
import java.util.UUID
import app.hononeko.miru.persistence.port.DatabaseDialect

private class ContractContext(
    val handle: DatabaseHandle,
) {
    val servers: MediaServerRepository = ExposedMediaServerRepository(handle)
    val users: UserRepository = ExposedUserRepository(handle)
    val sessions: ActiveSessionRepository = ExposedActiveSessionRepository(handle)
    val history: PlaybackHistoryRepository = ExposedPlaybackHistoryRepository(handle)
    val library: LibraryRepository = ExposedLibraryRepository(handle)
    val authAccounts: AuthAccountRepository = ExposedAuthAccountRepository(handle)
    val authSessions: AuthSessionRepository = ExposedAuthSessionRepository(handle)
    val apiKeys: ApiKeyRepository = ExposedApiKeyRepository(handle)
    val userPreferences: UserPreferencesRepository = ExposedUserPreferencesRepository(handle)
    val guardrails: GuardrailRuleRepository = ExposedGuardrailRuleRepository(handle)
    val terminationAudit: StreamTerminationAuditRepository = ExposedStreamTerminationAuditRepository(handle)
    val webhookTargets: WebhookTargetRepository = ExposedWebhookTargetRepository(handle)
    val webhookDeliveries: WebhookDeliveryRepository = ExposedWebhookDeliveryRepository(handle)
}

private fun contractSpecSuite(
    handleProvider: () -> DatabaseHandle,
    register: FunSpecRootScope.(() -> ContractContext) -> Unit,
): TestFactory =
    funSpec {
        lateinit var ctx: ContractContext

        beforeEach {
            val handle = handleProvider()
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM auth_accounts")
                    stmt.executeUpdate("DELETE FROM web_push_config")
                    stmt.executeUpdate("DELETE FROM media_servers")
                    stmt.executeUpdate(
                        "UPDATE stats_rollup_state SET history_row_count = 0, history_max_stopped_at_ms = NULL, " +
                            "history_sum_watched_sec = 0, history_sum_completion_bp = 0",
                    )
                    stmt.executeUpdate("DELETE FROM history_device_dim")
                    stmt.executeUpdate("DELETE FROM history_stream_profile_dim")
                    stmt.executeUpdate("DELETE FROM guardrail_rules")
                    stmt.executeUpdate("DELETE FROM stream_termination_audit")
                    stmt.executeUpdate("DELETE FROM webhook_target_servers")
                    stmt.executeUpdate("DELETE FROM webhook_deliveries")
                    stmt.executeUpdate("DELETE FROM webhook_targets")
                    stmt.executeUpdate("DELETE FROM scheduled_job_runs")
                    stmt.executeUpdate("DELETE FROM scheduled_jobs")
                    stmt.executeUpdate("DELETE FROM release_check_state")
                    stmt.executeUpdate("DELETE FROM media_requests_cache")
                    stmt.executeUpdate("DELETE FROM media_request_source_status")
                    stmt.executeUpdate("DELETE FROM media_request_source_settings")
                    stmt.executeUpdate("DELETE FROM external_integrations")
                }
            }
            ctx = ContractContext(handle)
        }

        register { ctx }
    }

private fun FunSpecRootScope.registerCoreContractTests(ctx: () -> ContractContext) {
    mediaServerTests(ctx)
    mediaServerMultiInstanceCredentialTests(ctx)
    mediaServerExternalUrlTests(ctx)
    mediaServerSlugGenerationTests(ctx)
    mediaServerSlugUpdateTests(ctx)
    userTests(ctx)
    userAliasInvariantTests(ctx)
    userTrackingIgnoreTests(ctx)
    activeSessionTests(ctx)
    playbackHistoryTests(ctx)
    ipv6PlaybackPersistenceTests(ctx)
    livePlayUniqueIndexAndConcurrencyTests(ctx)
    livePlayResumeMergeAndRecoveryTests(ctx)
    continuationMergeContractTests(ctx)
    playbackHistorySummaryTests(ctx)
    playbackHistoryDecisionClassificationTests(ctx)
    mediaPlaySummaryTests(ctx)
    mediaPlaySummaryTranscodeBreakdownTests(ctx)
    mediaRecentPlayTests(ctx)
    playbackHistorySortTieTests(ctx)
    playbackHistorySortAndStatsTests(ctx)
    libraryTests(ctx)
    libraryIncrementalHelperTests(ctx)
    libraryCachedSectionStatsTests(ctx)
    libraryGenerationPruneTests(ctx)
    libraryGrowthTests(ctx)
    librarySnapshotCompactionTests(ctx)
    libraryGrandparentTests(ctx)
    libraryBootstrapAndTimelineTests(ctx)
    libraryMediaAvailabilityTests(ctx)
    mediaPlayTests(ctx)
    watchTimePlayTests(ctx)
    staleMediaTests(ctx)
    staleMediaOrderingTests(ctx)
    crossLibraryRecentTests(ctx)
    sectionHygieneSummaryTests(ctx)
    storageRoiSummaryTests(ctx)
    queryIndexTests(ctx)
    cascadeTests(ctx)
    disconnectAndRemoveCascadeTests(ctx)
}

private fun FunSpecRootScope.registerHistoryGraphAndAnalyticsContractTests(ctx: () -> ContractContext) {
    librarySectionPlaySummaryTests(ctx)
    normalizedPlatformAndRollupSummaryTests(ctx)
    historyDimensionWriteAndRollbackTests(ctx)
    historyDimensionBackfillAndParityTests(ctx)
    historyMediaDimensionWriteAndCascadeTests(ctx)
    historyMediaDimensionSearchAndLookupParityTests(ctx)
    historyLegacyColumnsWipedParityTests(ctx)
    cqrsPlaybackWriteReadParityTests(ctx)
    semanticDedupPersistenceTests(ctx)
    listRecentByUsersBatchingTests(ctx)
    dimMetadataResolverBatchingTests(ctx)
    sparseUpgradeAndDuplicateReconcileContractTests { ctx().handle }
    enrichedMetadataPersistenceTests(ctx)
    mediaGraphWriteOptimizationTests(ctx)
    canonicalMediaGuidLookupTests(ctx)
    showMultiProviderGuidResolutionTests(ctx)
    cachedChildrenByGrandparentTests(ctx)
    mediaDetailedStatsAndGrandparentTests(ctx)
    topStatsPushdownParityTests(ctx)
    grandparentHistoryFilterTests(ctx)
    userDetailParityTests { ctx().handle }
    historyAndStatsServiceTests(ctx)
    advancedAnalyticsServiceTests(ctx)
    streamConversionTests(ctx)
    tinyPositivePercentTests(ctx)
    tautulliBatchAndImporterTests(ctx)
}

private fun FunSpecRootScope.registerAuthAndOpsContractTests(ctx: () -> ContractContext) {
    authAccountTests(ctx)
    authAccountRoleModeTests(ctx)
    authAccountLifecycleTests(ctx)
    authAccountLinkModeTests(ctx)
    authAccountNameTests(ctx)
    authAccountSelfLinkingTests(ctx)
    authAccountProfileTests(ctx)
    unifiedViewerProfileTests(ctx)
    wrappedPatternsPersistenceTests(ctx)
    personalHighlightsPersistenceTests(ctx)
    releaseCheckStatePersistenceTests(ctx)
    telemetryStatePersistenceTests(ctx)
    backupSettingsPersistenceTests(ctx)
    mediaRequestAnalyticsPersistenceTests(ctx)
    authSessionTests(ctx)
    authSessionContextTests(ctx)
    apiKeyTests(ctx)
    apiKeyContextTests(ctx)
    userPreferencesTests(ctx)
    webPushRepositoryTests { ctx().handle }
    userLibraryAccessTests(ctx)
    scheduledJobRepositoryTests { ctx().handle }
    guardrailAndAuditTests(ctx)
    guardrailAuditIdempotencyTests(ctx)
    webhookTests(ctx)
    webhookFinalDeliveryTests(ctx)
    webhookServerScopeTests(ctx)
}

fun repositoryCoreContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    contractSpecSuite(handleProvider) { ctx -> registerCoreContractTests(ctx) }

fun repositoryHistoryGraphAndAnalyticsContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    contractSpecSuite(handleProvider) { ctx -> registerHistoryGraphAndAnalyticsContractTests(ctx) }

fun repositoryAuthAndOpsContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    contractSpecSuite(handleProvider) { ctx -> registerAuthAndOpsContractTests(ctx) }

fun repositoryContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    contractSpecSuite(handleProvider) { ctx ->
        registerCoreContractTests(ctx)
        registerHistoryGraphAndAnalyticsContractTests(ctx)
        registerAuthAndOpsContractTests(ctx)
    }

private fun FunSpecRootScope.mediaServerTests(ctxProvider: () -> ContractContext) {
    context("MediaServerRepository") {
        test("upserts, retrieves, updates without changing createdAt, and deletes servers") {
            val ctx = ctxProvider()
            val s1 = sampleServer(id = "srv-1", name = "Home Plex", machineId = "mach-1", createdAtMs = 100L, updatedAtMs = 100L)
            val s2 = sampleServer(id = "srv-2", name = "Backup Plex", machineId = "mach-2", createdAtMs = 200L, updatedAtMs = 200L)
            val expectedS1 = s1.copy(slug = "home-plex")
            val expectedS2 = s2.copy(slug = "backup-plex")

            ctx.servers.upsert(s1).shouldBeRight() shouldBe expectedS1
            ctx.servers.upsert(s2).shouldBeRight() shouldBe expectedS2

            ctx.servers.findById("srv-1").shouldBeRight() shouldBe expectedS1
            ctx.servers.findByMachineId("mach-2").shouldBeRight() shouldBe expectedS2
            ctx.servers.findAll().shouldBeRight() shouldContainExactly listOf(expectedS1, expectedS2)

            val renamed = s1.copy(name = "Renamed Plex", baseUrl = "https://plex.internal:32400", updatedAtMs = 500L)
            val updated = ctx.servers.upsert(renamed).shouldBeRight()
            updated shouldBe renamed.copy(slug = "home-plex")

            val duplicateMachine =
                sampleServer(
                    id = "srv-ignored",
                    name = "Updated via Machine",
                    machineId = "mach-1",
                    createdAtMs = 999L,
                    updatedAtMs = 600L,
                )
            val merged = ctx.servers.upsert(duplicateMachine).shouldBeRight()
            merged.id shouldBe "srv-1"
            merged.createdAtMs shouldBe 100L
            merged.name shouldBe "Updated via Machine"
            merged.updatedAtMs shouldBe 600L

            ctx.servers.delete("srv-1").shouldBeRight() shouldBe true
            ctx.servers.delete("srv-1").shouldBeRight() shouldBe false
            ctx.servers.findById("srv-1").shouldBeRight().shouldBeNull()
        }

        test("persists encryptedToken and clientIdentifier, preserves them across null upserts, and supports updateCredentials") {
            val ctx = ctxProvider()
            val withCreds =
                sampleServer(
                    id = "srv-cred",
                    name = "OAuth Plex",
                    machineId = "mach-cred",
                    createdAtMs = 100L,
                    updatedAtMs = 100L,
                ).copy(
                    encryptedToken = "v1:ivdata.ciphertextdata",
                    clientIdentifier = "miru-client-xyz",
                )
            withCreds.toString() shouldNotContain "v1:ivdata.ciphertextdata"

            val expectedWithCreds = withCreds.copy(slug = "oauth-plex")
            ctx.servers.upsert(withCreds).shouldBeRight() shouldBe expectedWithCreds
            ctx.servers.findById("srv-cred").shouldBeRight() shouldBe expectedWithCreds

            // Routine health/metadata upsert by same id with null creds must preserve stored credentials
            val metadataUpsertById =
                sampleServer(
                    id = "srv-cred",
                    name = "Refreshed Plex",
                    machineId = "mach-cred",
                    createdAtMs = 100L,
                    updatedAtMs = 200L,
                ).copy(baseUrl = "https://plex.new:32400")
            val preservedById = ctx.servers.upsert(metadataUpsertById).shouldBeRight()
            preservedById.name shouldBe "Refreshed Plex"
            preservedById.encryptedToken shouldBe "v1:ivdata.ciphertextdata"
            preservedById.clientIdentifier shouldBe "miru-client-xyz"

            // Routine upsert matching machineId with different id and null creds must also preserve stored credentials
            val metadataUpsertByMachine =
                sampleServer(
                    id = "srv-other-id",
                    name = "Machine Upsert",
                    machineId = "mach-cred",
                    createdAtMs = 999L,
                    updatedAtMs = 300L,
                )
            val preservedByMachine = ctx.servers.upsert(metadataUpsertByMachine).shouldBeRight()
            preservedByMachine.id shouldBe "srv-cred"
            preservedByMachine.encryptedToken shouldBe "v1:ivdata.ciphertextdata"
            preservedByMachine.clientIdentifier shouldBe "miru-client-xyz"

            // Explicit updateCredentials replaces/clears stored credentials
            val rotated =
                ctx.servers
                    .updateCredentials(
                        id = "srv-cred",
                        name = "Rotated Plex",
                        baseUrl = "http://10.0.0.5:32400",
                        encryptedToken = "v1:newiv.newct",
                        clientIdentifier = "miru-client-rotated",
                        updatedAtMs = 400L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            rotated.name shouldBe "Rotated Plex"
            rotated.baseUrl shouldBe "http://10.0.0.5:32400"
            rotated.encryptedToken shouldBe "v1:newiv.newct"
            rotated.clientIdentifier shouldBe "miru-client-rotated"
            rotated.updatedAtMs shouldBe 400L

            ctx.servers
                .updateCredentials(
                    id = "missing-srv",
                    name = "Missing",
                    baseUrl = "http://localhost:32400",
                    encryptedToken = null,
                    clientIdentifier = null,
                    updatedAtMs = 500L,
                ).shouldBeRight()
                .shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.mediaServerExternalUrlTests(ctxProvider: () -> ContractContext) {
    context("MediaServerRepository") {
        test("persists externalUrl via V22, supports updateExternalUrl set/clear, and preserves it across syncs and credential ops") {
            val ctx = ctxProvider()
            val initial =
                sampleServer(
                    id = "srv-ext",
                    name = "External Server",
                    machineId = "mach-ext",
                    createdAtMs = 100L,
                    updatedAtMs = 100L,
                ).copy(
                    externalUrl = "https://media.example.com/plex",
                    encryptedToken = "v1:iv.ct",
                    clientIdentifier = "cid-ext",
                )
            val expectedInitial = initial.copy(slug = "external-server")
            ctx.servers.upsert(initial).shouldBeRight() shouldBe expectedInitial
            ctx.servers.findById("srv-ext").shouldBeRight()?.externalUrl shouldBe "https://media.example.com/plex"

            // Upsert by same id with null externalUrl preserves existing externalUrl
            val byId =
                ctx.servers
                    .upsert(initial.copy(name = "Renamed", externalUrl = null, updatedAtMs = 200L))
                    .shouldBeRight()
            byId.externalUrl shouldBe "https://media.example.com/plex"

            // Upsert by machineId with different id and null externalUrl preserves existing externalUrl
            val byMachine =
                ctx.servers
                    .upsert(initial.copy(id = "srv-other", name = "Machine Sync", externalUrl = null, updatedAtMs = 300L))
                    .shouldBeRight()
            byMachine.id shouldBe "srv-ext"
            byMachine.externalUrl shouldBe "https://media.example.com/plex"

            // upsert with null externalUrl preserves existing externalUrl
            val afterReUpsert =
                ctx.servers
                    .upsert(
                        initial.copy(id = "srv-ignored", encryptedToken = "v1:iv2.ct2", externalUrl = null, updatedAtMs = 350L),
                    ).shouldBeRight()
            afterReUpsert.externalUrl shouldBe "https://media.example.com/plex"

            // updateCredentials preserves existing externalUrl
            val afterCredUpdate =
                ctx.servers
                    .updateCredentials(
                        id = "srv-ext",
                        name = "Updated Creds",
                        baseUrl = "http://internal:32400",
                        encryptedToken = "v1:iv3.ct3",
                        clientIdentifier = "cid-2",
                        updatedAtMs = 400L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            afterCredUpdate.externalUrl shouldBe "https://media.example.com/plex"

            // clearCredentials preserves existing externalUrl
            val afterClearCreds = ctx.servers.clearCredentials("srv-ext", updatedAtMs = 450L).shouldBeRight().shouldNotBeNull()
            afterClearCreds.encryptedToken.shouldBeNull()
            afterClearCreds.externalUrl shouldBe "https://media.example.com/plex"

            // updateExternalUrl updates and clears externalUrl cleanly, returning null for unknown server
            val updated =
                ctx.servers
                    .updateExternalUrl("srv-ext", "https://app.plex.tv", updatedAtMs = 500L)
                    .shouldBeRight()
                    .shouldNotBeNull()
            updated.externalUrl shouldBe "https://app.plex.tv"
            updated.updatedAtMs shouldBe 500L

            val cleared =
                ctx.servers
                    .updateExternalUrl("srv-ext", null, updatedAtMs = 600L)
                    .shouldBeRight()
                    .shouldNotBeNull()
            cleared.externalUrl.shouldBeNull()
            cleared.updatedAtMs shouldBe 600L
            ctx.servers.findById("srv-ext").shouldBeRight()?.externalUrl.shouldBeNull()

            ctx.servers.updateExternalUrl("missing-srv", "https://plex.example.com", updatedAtMs = 700L).shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.mediaServerSlugGenerationTests(ctxProvider: () -> ContractContext) {
    context("MediaServerRepository slug lifecycle") {
        test("auto-generates unique slugs, preserves them across renames and reconnects, and supports slug/id lookups") {
            val ctx = ctxProvider()
            val first =
                ctx.servers
                    .upsert(
                        sampleServer(
                            id = "srv-a",
                            name = "Living Room Plex",
                            machineId = "m-a",
                            createdAtMs = 100L,
                            updatedAtMs = 100L,
                        ),
                    ).shouldBeRight()
            val second =
                ctx.servers
                    .upsert(
                        sampleServer(
                            id = "srv-b",
                            name = "Living Room Plex",
                            machineId = "m-b",
                            createdAtMs = 200L,
                            updatedAtMs = 200L,
                        ),
                    ).shouldBeRight()
            val nonAscii =
                ctx.servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-cjk",
                            name = "日本語メディア",
                            serverType = "JELLYFIN",
                            machineId = "m-cjk",
                            baseUrl = "http://jf.local:8096",
                            createdAtMs = 300L,
                            updatedAtMs = 300L,
                        ),
                    ).shouldBeRight()
            val explicit =
                ctx.servers
                    .upsert(
                        sampleServer(id = "srv-exp", name = "Ignored Name", machineId = "m-exp", createdAtMs = 400L, updatedAtMs = 400L)
                            .copy(slug = "custom-plex"),
                    ).shouldBeRight()

            first.slug shouldBe "living-room-plex"
            second.slug shouldBe "living-room-plex-2"
            nonAscii.slug shouldBe "jellyfin"
            explicit.slug shouldBe "custom-plex"
            first.toString() shouldBe
                "MediaServerRecord(id=srv-a, slug=living-room-plex, name=Living Room Plex, serverType=PLEX, " +
                "machineId=m-a, baseUrl=http://plex.local:32400, externalUrl=null, encryptedToken=null, " +
                "clientIdentifier=null, pollIntervalSeconds=null, websocketEnabled=null, allowSelfLinking=false, " +
                "createdAtMs=100, updatedAtMs=100)"

            // Reconnect by machineId with new id and renamed display name preserves both id and slug.
            val reconnected =
                ctx.servers
                    .upsert(
                        sampleServer(id = "srv-ignored", name = "Brand New Name", machineId = "m-a", createdAtMs = 999L, updatedAtMs = 500L)
                            .copy(slug = "should-not-overwrite", encryptedToken = "enc-tok"),
                    ).shouldBeRight()
            reconnected.id shouldBe "srv-a"
            reconnected.slug shouldBe "living-room-plex"
            reconnected.name shouldBe "Brand New Name"

            // Explicit duplicate slug on a brand-new server fails unique constraint.
            val dupErr =
                ctx.servers
                    .upsert(
                        sampleServer(id = "srv-dup", name = "Another", machineId = "m-dup", createdAtMs = 600L, updatedAtMs = 600L)
                            .copy(slug = "custom-plex"),
                    ).shouldBeLeft()
            isUniqueConstraintViolation(dupErr.cause) shouldBe true

            // Lookup by slug and by id-or-slug (case-insensitive for slug, blank returns null).
            ctx.servers.findBySlug("living-room-plex").shouldBeRight()?.id shouldBe "srv-a"
            ctx.servers.findBySlug("  LIVING-ROOM-PLEX-2 ").shouldBeRight()?.id shouldBe "srv-b"
            ctx.servers.findBySlug("   ").shouldBeRight().shouldBeNull()
            ctx.servers.findBySlug("missing").shouldBeRight().shouldBeNull()

            ctx.servers.findByIdOrSlug("srv-a").shouldBeRight()?.id shouldBe "srv-a"
            ctx.servers.findByIdOrSlug("CUSTOM-PLEX").shouldBeRight()?.id shouldBe "srv-exp"
            ctx.servers.findByIdOrSlug("   ").shouldBeRight().shouldBeNull()
            ctx.servers.findByIdOrSlug("nonexistent").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.mediaServerSlugUpdateTests(ctxProvider: () -> ContractContext) {
    context("MediaServerRepository slug updates") {
        test("updateSlug and updateSettings perform partial and combined updates and reject duplicate slugs") {
            val ctx = ctxProvider()
            val s1 =
                ctx.servers
                    .upsert(
                        sampleServer(id = "srv-u1", name = "Main Plex", machineId = "m-u1", createdAtMs = 100L, updatedAtMs = 100L)
                            .copy(externalUrl = "https://plex.example.com"),
                    ).shouldBeRight()
            val s2 =
                ctx.servers
                    .upsert(sampleServer(id = "srv-u2", name = "Backup Plex", machineId = "m-u2", createdAtMs = 200L, updatedAtMs = 200L))
                    .shouldBeRight()

            s1.slug shouldBe "main-plex"
            s2.slug shouldBe "backup-plex"

            // Updating slug alone preserves externalUrl.
            val slugOnly = ctx.servers.updateSlug("srv-u1", "plex-primary", 300L).shouldBeRight().shouldNotBeNull()
            slugOnly.slug shouldBe "plex-primary"
            slugOnly.externalUrl shouldBe "https://plex.example.com"
            ctx.servers.findBySlug("main-plex").shouldBeRight().shouldBeNull()
            ctx.servers.findBySlug("plex-primary").shouldBeRight()?.id shouldBe "srv-u1"

            // Updating externalUrl alone via updateSettings preserves customized slug.
            val extOnly =
                ctx.servers
                    .updateSettings(
                        id = "srv-u1",
                        externalUrl = ExternalUrlUpdate.Set("https://plex2.example.com"),
                        slug = SlugUpdate.Unchanged,
                        updatedAtMs = 400L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            extOnly.slug shouldBe "plex-primary"
            extOnly.externalUrl shouldBe "https://plex2.example.com"

            // Updating name alone via updateSettings preserves slug and externalUrl.
            val renamed =
                ctx.servers
                    .updateSettings(
                        id = "srv-u1",
                        name = NameUpdate.Set("  Living Room Plex  "),
                        updatedAtMs = 450L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            renamed.name shouldBe "Living Room Plex"
            renamed.slug shouldBe "plex-primary"
            renamed.externalUrl shouldBe "https://plex2.example.com"

            // Combined update changes externalUrl, slug, and name atomically (including clearing externalUrl).
            val both =
                ctx.servers
                    .updateSettings(
                        id = "srv-u1",
                        externalUrl = ExternalUrlUpdate.Set(null),
                        slug = SlugUpdate.Set("plex-prod"),
                        name = NameUpdate.Set("Production Plex"),
                        updatedAtMs = 500L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            both.name shouldBe "Production Plex"
            both.slug shouldBe "plex-prod"
            both.externalUrl.shouldBeNull()

            // No-op updateSettings returns current record without mutating.
            val noop =
                ctx.servers
                    .updateSettings(
                        id = "srv-u1",
                        externalUrl = ExternalUrlUpdate.Unchanged,
                        slug = SlugUpdate.Unchanged,
                        name = NameUpdate.Unchanged,
                        updatedAtMs = 600L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            noop.name shouldBe "Production Plex"
            noop.slug shouldBe "plex-prod"
            noop.updatedAtMs shouldBe 500L

            // Missing id returns null.
            ctx.servers.updateSlug("srv-missing", "fresh-slug", 700L).shouldBeRight().shouldBeNull()

            // Duplicate slug raises unique constraint violation.
            val conflictErr = ctx.servers.updateSlug("srv-u2", "plex-prod", 800L).shouldBeLeft()
            isUniqueConstraintViolation(conflictErr.cause) shouldBe true
        }
    }
}

private fun FunSpecRootScope.mediaServerMultiInstanceCredentialTests(ctxProvider: () -> ContractContext) {
    context("MediaServerRepository multi-instance stored credentials and V42 runtime settings") {
        test("additive upsert keeps multiple same-type stored credentials active and persists poll/ws overrides") {
            val ctx = ctxProvider()
            val plexA =
                sampleServer(
                    id = "srv-plex-a",
                    name = "Plex A",
                    machineId = "mach-plex-a",
                    createdAtMs = 100L,
                    updatedAtMs = 100L,
                ).copy(
                    serverType = "plex",
                    baseUrl = "http://plex-a.local:32400",
                    encryptedToken = "v1:iv-a.ct-a",
                    clientIdentifier = "cid-miru-a",
                    pollIntervalSeconds = 15,
                    websocketEnabled = false,
                )
            val jellyfin =
                sampleServer(
                    id = "srv-jf",
                    name = "Jellyfin",
                    machineId = "mach-jf",
                    createdAtMs = 150L,
                    updatedAtMs = 150L,
                ).copy(
                    serverType = "jellyfin",
                    baseUrl = "http://jf.local:8096",
                    encryptedToken = "v1:iv-jf.ct-jf",
                    clientIdentifier = "cid-jf",
                )

            val savedA = ctx.servers.upsert(plexA).shouldBeRight()
            savedA.pollIntervalSeconds shouldBe 15
            savedA.websocketEnabled shouldBe false
            val savedJf = ctx.servers.upsert(jellyfin).shouldBeRight()
            savedJf.pollIntervalSeconds.shouldBeNull()
            savedJf.websocketEnabled.shouldBeNull()

            val userA = sampleUser(id = "u-plex-a", serverId = "srv-plex-a", externalUserId = "1", username = "alice")
            ctx.users.upsert(userA).shouldBeRight()
            ctx.library.upsertSection(
                LibrarySectionRecord(
                    serverId = "srv-plex-a",
                    sectionKey = "1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 42,
                    updatedAtMs = 100L,
                ),
            ).shouldBeRight()
            ctx.history.insert(
                sampleHistory(
                    id = "hist-plex-a",
                    serverId = "srv-plex-a",
                    userId = "u-plex-a",
                    ratingKey = "mov-a1",
                    title = "Server A Movie",
                ),
            ).shouldBeRight()

            val plexB =
                sampleServer(
                    id = "srv-plex-b",
                    name = "Plex B",
                    machineId = "mach-plex-b",
                    createdAtMs = 200L,
                    updatedAtMs = 200L,
                ).copy(
                    serverType = "plex",
                    baseUrl = "http://plex-b.local:32400",
                    encryptedToken = "v1:iv-b.ct-b",
                    clientIdentifier = "cid-miru-b",
                    pollIntervalSeconds = 45,
                    websocketEnabled = true,
                )
            val savedB = ctx.servers.upsert(plexB).shouldBeRight()
            savedB.id shouldBe "srv-plex-b"
            savedB.encryptedToken shouldBe "v1:iv-b.ct-b"
            savedB.pollIntervalSeconds shouldBe 45
            savedB.websocketEnabled shouldBe true

            // Both Plex servers and Jellyfin retain their stored credentials and runtime settings concurrently
            val reloadedA = ctx.servers.findById("srv-plex-a").shouldBeRight().shouldNotBeNull()
            reloadedA.encryptedToken shouldBe "v1:iv-a.ct-a"
            reloadedA.clientIdentifier shouldBe "cid-miru-a"
            reloadedA.pollIntervalSeconds shouldBe 15
            reloadedA.websocketEnabled shouldBe false
            ctx.servers.findById("srv-jf").shouldBeRight().shouldNotBeNull().encryptedToken shouldBe "v1:iv-jf.ct-jf"
            ctx.users.findByServer("srv-plex-a").shouldBeRight() shouldHaveSize 1
            ctx.library.findSectionsByServer("srv-plex-a").shouldBeRight() shouldHaveSize 1
            ctx.history.query(HistoryFilter(serverId = "srv-plex-a")).shouldBeRight().totalCount shouldBe 1L

            // Re-upserting Plex A by machineId with null poll/ws preserves existing runtime settings and original id/createdAtMs
            val reactivatedA =
                ctx.servers.upsert(
                    plexA.copy(
                        id = "ignored-new-id",
                        name = "Plex A Returned",
                        baseUrl = "https://plex-a.example.com:32400",
                        encryptedToken = "v1:iv-a2.ct-a2",
                        pollIntervalSeconds = null,
                        websocketEnabled = null,
                        createdAtMs = 999L,
                        updatedAtMs = 300L,
                    ),
                ).shouldBeRight()
            reactivatedA.id shouldBe "srv-plex-a"
            reactivatedA.createdAtMs shouldBe 100L
            reactivatedA.encryptedToken shouldBe "v1:iv-a2.ct-a2"
            reactivatedA.pollIntervalSeconds shouldBe 15
            reactivatedA.websocketEnabled shouldBe false
            // Plex B remains untouched and active
            ctx.servers.findById("srv-plex-b").shouldBeRight().shouldNotBeNull().encryptedToken shouldBe "v1:iv-b.ct-b"
        }
    }
}

private fun FunSpecRootScope.userTests(ctxProvider: () -> ContractContext) {
    context("UserRepository") {
        test("upserts users idempotently by server and external id and updates last seen") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()

            val initial =
                UserRecord(
                    id = "user-1",
                    serverId = "srv-1",
                    externalUserId = "ext-42",
                    username = "alice",
                    displayName = "Alice",
                    email = "alice@example.com",
                    thumbUrl = "https://plex.tv/users/42/avatar",
                    isAdmin = true,
                    lastSeenAtMs = 1_000L,
                    createdAtMs = 500L,
                    updatedAtMs = 1_000L,
                )
            ctx.users.upsert(initial).shouldBeRight() shouldBe initial
            ctx.users.findById("user-1").shouldBeRight() shouldBe initial
            ctx.users.findByExternalId("srv-1", "ext-42").shouldBeRight() shouldBe initial

            val syncedWithoutLastSeen =
                initial.copy(
                    id = "user-new-uuid",
                    displayName = "Alice K.",
                    isAdmin = false,
                    lastSeenAtMs = null,
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_500L,
                )
            val updated = ctx.users.upsert(syncedWithoutLastSeen).shouldBeRight()
            updated.id shouldBe "user-1"
            updated.createdAtMs shouldBe 500L
            updated.lastSeenAtMs shouldBe 1_000L
            updated.displayName shouldBe "Alice K."
            updated.isAdmin shouldBe false

            ctx.users.updateLastSeen("user-1", lastSeenAtMs = 3_000L, updatedAtMs = 3_000L).shouldBeRight() shouldBe true
            ctx.users.updateLastSeen("missing", lastSeenAtMs = 3_000L).shouldBeRight() shouldBe false

            val byServer = ctx.users.findByServer("srv-1").shouldBeRight()
            byServer shouldHaveSize 1
            byServer.first().lastSeenAtMs shouldBe 3_000L

            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            val bob = sampleUser(id = "user-2", serverId = "srv-2", externalUserId = "ext-99", username = "bob")
            val anotherAlice = sampleUser(id = "user-0", serverId = "srv-2", externalUserId = "ext-01", username = "alice")
            ctx.users.upsert(bob).shouldBeRight()
            ctx.users.upsert(anotherAlice).shouldBeRight()

            ctx.users.findAll().shouldBeRight().map { it.id } shouldContainExactly listOf("user-0", "user-1", "user-2")
            ctx.users.findByIds(emptyList()).shouldBeRight().shouldBeEmpty()
            ctx.users
                .findByIds(listOf("user-2", "user-1", "user-2", "missing"))
                .shouldBeRight()
                .map { it.id }
                .sorted() shouldContainExactly listOf("user-1", "user-2")
        }

        test("stores, keeps, and clears deactivatedAtMs through both upsert paths") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            val active = sampleUser(id = "user-1", serverId = "srv-1", externalUserId = "ext-7", username = "roommate")
            ctx.users.upsert(active).shouldBeRight().deactivatedAtMs shouldBe null

            // Same id: the row is updated in place.
            val deactivated = ctx.users.upsert(active.copy(deactivatedAtMs = 5_000L, updatedAtMs = 5_000L)).shouldBeRight()
            deactivated.deactivatedAtMs shouldBe 5_000L
            deactivated.isDeactivated shouldBe true
            ctx.users.findByExternalId("srv-1", "ext-7").shouldBeRight()?.deactivatedAtMs shouldBe 5_000L
            ctx.users.findByServer("srv-1").shouldBeRight().single().deactivatedAtMs shouldBe 5_000L

            // Last-seen updates do not touch it.
            ctx.users.updateLastSeen("user-1", lastSeenAtMs = 6_000L, updatedAtMs = 6_000L).shouldBeRight() shouldBe true
            ctx.users.findById("user-1").shouldBeRight()?.deactivatedAtMs shouldBe 5_000L

            // Another id for the same server and external id: the existing row is updated on conflict.
            val viaConflict =
                ctx.users
                    .upsert(active.copy(id = "user-other-id", deactivatedAtMs = 7_000L, updatedAtMs = 7_000L))
                    .shouldBeRight()
            viaConflict.id shouldBe "user-1"
            viaConflict.deactivatedAtMs shouldBe 7_000L

            val reactivated = ctx.users.upsert(active.copy(deactivatedAtMs = null, updatedAtMs = 8_000L)).shouldBeRight()
            reactivated.deactivatedAtMs shouldBe null
            reactivated.isDeactivated shouldBe false
            ctx.users.findAll().shouldBeRight().single().deactivatedAtMs shouldBe null
        }

        test("stores and clears an alias, which upserts through either path keep while the synced name changes") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            val synced = sampleUser(id = "user-1", serverId = "srv-1", externalUserId = "ext-7", username = "mom42")
            ctx.users.upsert(synced).shouldBeRight().alias shouldBe null

            val aliased = ctx.users.updateAlias("user-1", "Mom", updatedAtMs = 2_000L).shouldBeRight().shouldNotBeNull()
            aliased.alias shouldBe "Mom"
            aliased.displayName shouldBe "Mom42"
            aliased.shownName shouldBe "Mom"
            aliased.updatedAtMs shouldBe 2_000L
            ctx.users.findById("user-1").shouldBeRight()?.alias shouldBe "Mom"
            ctx.users.findByIds(listOf("user-1")).shouldBeRight().single().alias shouldBe "Mom"
            ctx.users.findByExternalId("srv-1", "ext-7").shouldBeRight()?.alias shouldBe "Mom"
            ctx.users.findByServer("srv-1").shouldBeRight().single().alias shouldBe "Mom"
            ctx.users.findAll().shouldBeRight().single().alias shouldBe "Mom"

            // A sync renames the user in place; the record it writes carries no alias, and the stored one stays.
            val renamed = ctx.users.upsert(synced.copy(displayName = "Margaret", updatedAtMs = 3_000L)).shouldBeRight()
            renamed.displayName shouldBe "Margaret"
            renamed.alias shouldBe "Mom"
            // Another id for the same server and external id goes through the conflict path, which keeps it too.
            val viaConflict =
                ctx.users
                    .upsert(synced.copy(id = "user-other-id", displayName = "Maggie", updatedAtMs = 4_000L))
                    .shouldBeRight()
            viaConflict.id shouldBe "user-1"
            viaConflict.displayName shouldBe "Maggie"
            viaConflict.alias shouldBe "Mom"

            // An import only fills an alias that is missing.
            ctx.users.setAliasIfUnset("user-1", "Margaret T.", updatedAtMs = 5_000L).shouldBeRight() shouldBe false
            ctx.users.findById("user-1").shouldBeRight()?.alias shouldBe "Mom"

            val cleared = ctx.users.updateAlias("user-1", null, updatedAtMs = 6_000L).shouldBeRight().shouldNotBeNull()
            cleared.alias shouldBe null
            cleared.shownName shouldBe "Maggie"
            ctx.users.setAliasIfUnset("user-1", "Margaret T.", updatedAtMs = 7_000L).shouldBeRight() shouldBe true
            ctx.users.findById("user-1").shouldBeRight()?.alias shouldBe "Margaret T."

            ctx.users.updateAlias("missing", "Nobody", updatedAtMs = 8_000L).shouldBeRight() shouldBe null
            ctx.users.setAliasIfUnset("missing", "Nobody", updatedAtMs = 8_000L).shouldBeRight() shouldBe false
        }
    }
}

private fun FunSpecRootScope.userAliasInvariantTests(ctxProvider: () -> ContractContext) {
    context("UserRepository alias invariants") {
        test("linked media users never keep a stranded alias and updateProfile clears any pre-existing alias") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "user-linked", serverId = "srv-1", externalUserId = "10", username = "mom")).shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-mom",
                        username = "mom",
                        usernameNormalized = "mom",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-mom", setOf("user-linked"), createdAtMs = 2_000L).shouldBeRight()

            // setAliasIfUnset ignores linked media users
            ctx.users.setAliasIfUnset("user-linked", "Imported Mom", updatedAtMs = 3_000L).shouldBeRight() shouldBe false
            ctx.users.findById("user-linked").shouldBeRight()?.alias shouldBe null

            // updateAlias on a linked media user routes the name to the account and leaves users.alias null
            ctx.users.updateAlias("user-linked", "Grandma", updatedAtMs = 4_000L).shouldBeRight().shouldNotBeNull().alias shouldBe null
            ctx.authAccounts.findById("acc-mom").shouldBeRight()?.displayName shouldBe "Grandma"

            // Clearing via updateProfile also clears any alias on linked media users
            ctx.authAccounts
                .updateProfile(
                    id = "acc-mom",
                    displayName = DisplayNameMutation.Set(null),
                    avatar = AvatarMutation.Keep,
                    updatedAtMs = 5_000L,
                ).shouldBeRight()
                .shouldNotBeNull()
                .displayName shouldBe null
            ctx.users.findById("user-linked").shouldBeRight()?.alias shouldBe null
        }
    }
}

private fun FunSpecRootScope.userTrackingIgnoreTests(ctxProvider: () -> ContractContext) {
    context("UserRepository tracking ignore & cascade parity") {
        test("defaults trackingIgnored to false, toggles cleanly, and preserves flag across upserts") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()

            val probe =
                ctx.users
                    .upsert(sampleUser(id = "u-probe", serverId = "srv-1", externalUserId = "ext-probe", username = "probe"))
                    .shouldBeRight()
            val viewer =
                ctx.users
                    .upsert(sampleUser(id = "u-viewer", serverId = "srv-2", externalUserId = "ext-viewer", username = "viewer"))
                    .shouldBeRight()

            probe.trackingIgnored shouldBe false
            viewer.trackingIgnored shouldBe false
            ctx.users.findAllTrackingIgnored().shouldBeRight().shouldBeEmpty()

            // Unknown id returns null
            ctx.users.updateTrackingIgnored("missing-user", ignored = true, updatedAtMs = 5_000L).shouldBeRight().shouldBeNull()

            // Toggle true
            val ignoredProbe =
                ctx.users.updateTrackingIgnored(probe.id, ignored = true, updatedAtMs = 6_000L).shouldBeRight().shouldNotBeNull()
            ignoredProbe.trackingIgnored shouldBe true
            ignoredProbe.updatedAtMs shouldBe 6_000L
            ctx.users.findAllTrackingIgnored().shouldBeRight().map { it.id } shouldContainExactly listOf(probe.id)

            // Upsert by same ID (simulating MediaUserSyncService) never clobbers trackingIgnored
            val reupsertedById =
                ctx.users
                    .upsert(
                        probe.copy(
                            displayName = "Probe Renamed",
                            updatedAtMs = 7_000L,
                            trackingIgnored = false,
                        ),
                    ).shouldBeRight()
            reupsertedById.displayName shouldBe "Probe Renamed"
            reupsertedById.trackingIgnored shouldBe true

            // Conflict upsert by (serverId, externalUserId) with a different id also preserves trackingIgnored
            val reupsertedByExternal =
                ctx.users
                    .upsert(
                        sampleUser(
                            id = "u-probe-duplicate-id",
                            serverId = "srv-1",
                            externalUserId = "ext-probe",
                            username = "probe_new",
                        ).copy(updatedAtMs = 8_000L, trackingIgnored = false),
                    ).shouldBeRight()
            reupsertedByExternal.id shouldBe probe.id
            reupsertedByExternal.username shouldBe "probe_new"
            reupsertedByExternal.trackingIgnored shouldBe true

            // Toggle back to false
            val resumed =
                ctx.users.updateTrackingIgnored(probe.id, ignored = false, updatedAtMs = 9_000L).shouldBeRight().shouldNotBeNull()
            resumed.trackingIgnored shouldBe false
            ctx.users.findAllTrackingIgnored().shouldBeRight().shouldBeEmpty()
        }

        test("TrackingIgnoredUsersSnapshot caches on leader, bypasses on follower, and reflects server cascade delete") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "ext-1", username = "bot1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "ext-2", username = "bot2")).shouldBeRight()
            ctx.users.updateTrackingIgnored("u-1", ignored = true, updatedAtMs = 2_000L).shouldBeRight()

            var isLeader = true
            val snapshot =
                app.hononeko.miru.persistence.repository.TrackingIgnoredUsersSnapshot(
                    userRepository = ctx.users,
                    isCacheActive = { isLeader },
                )

            snapshot.ignoredUsersForServer("srv-1").shouldBeRight().map { it.id } shouldContainExactly listOf("u-1")
            snapshot.ignoredUsersForServer("srv-2").shouldBeRight().shouldBeEmpty()

            // Underlying write without invalidation is hidden while leader cache is warm
            ctx.users.updateTrackingIgnored("u-2", ignored = true, updatedAtMs = 3_000L).shouldBeRight()
            snapshot.ignoredUsersForServer("srv-2").shouldBeRight().shouldBeEmpty()

            // Follower bypasses cache immediately
            isLeader = false
            snapshot.ignoredUsersForServer("srv-2").shouldBeRight().map { it.id } shouldContainExactly listOf("u-2")

            // Back to leader after invalidation sees both
            isLeader = true
            snapshot.invalidate()
            snapshot.allIgnoredUsers().shouldBeRight().map { it.id } shouldContainExactly listOf("u-1", "u-2")

            // Deleting server cascades away its ignored user; invalidation clears it from snapshot
            ctx.servers.delete("srv-1").shouldBeRight() shouldBe true
            snapshot.invalidate()
            snapshot.allIgnoredUsers().shouldBeRight().map { it.id } shouldContainExactly listOf("u-2")
            snapshot.ignoredUsersForServer("srv-1").shouldBeRight().shouldBeEmpty()
        }

        test("ActiveSessionRepository.deleteByServerAndUsers scopes deletions strictly to server and user set") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-3", serverId = "srv-2", externalUserId = "3")).shouldBeRight()

            val s1a = sampleSession(serverId = "srv-1", sessionKey = "sk-1", ratingKey = "rk-1", userId = "u-1")
            val s1b = sampleSession(serverId = "srv-1", sessionKey = "sk-2", ratingKey = "rk-2", userId = "u-1")
            val s2 = sampleSession(serverId = "srv-1", sessionKey = "sk-3", ratingKey = "rk-3", userId = "u-2")
            val s3 = sampleSession(serverId = "srv-2", sessionKey = "sk-4", ratingKey = "rk-4", userId = "u-3")
            ctx.sessions.upsertBatch(listOf(s1a, s1b, s2, s3)).shouldBeRight()

            ctx.sessions.deleteByServerAndUsers("srv-1", emptySet()).shouldBeRight() shouldBe 0
            ctx.sessions.deleteByServerAndUsers("srv-1", setOf("u-1")).shouldBeRight() shouldBe 2
            ctx.sessions.findAll().shouldBeRight().map { it.key } shouldContainExactly listOf(s2.key, s3.key)
        }
    }
}

private fun FunSpecRootScope.activeSessionTests(ctxProvider: () -> ContractContext) {
    context("ActiveSessionRepository") {
        test("keeps separate rows for same sessionKey with different ratingKey and prunes stale sessions") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()

            val ep1 = sampleSession(serverId = "srv-1", sessionKey = "sess-1", ratingKey = "ep-101", userId = "u-1", startedAtMs = 1_000L)
            val ep2 = sampleSession(serverId = "srv-1", sessionKey = "sess-1", ratingKey = "ep-102", userId = "u-1", startedAtMs = 2_000L)
            val srv2Session =
                sampleSession(serverId = "srv-2", sessionKey = "sess-9", ratingKey = "mov-1", userId = "u-2", startedAtMs = 1_500L)

            ctx.sessions.upsert(ep1).shouldBeRight()
            ctx.sessions.upsert(ep2).shouldBeRight()
            ctx.sessions.upsert(srv2Session).shouldBeRight()

            ctx.sessions.findByKey(ep1.key).shouldBeRight() shouldBe ep1
            ctx.sessions.findByKey(ep2.key).shouldBeRight() shouldBe ep2
            ctx.sessions.findByServer("srv-1").shouldBeRight() shouldContainExactly listOf(ep2, ep1)
            ctx.sessions.findAll().shouldBeRight() shouldContainExactly listOf(ep2, srv2Session, ep1)

            val updatedEp2 =
                ep2.copy(
                    viewOffsetMs = 120_000L,
                    state = "paused",
                    pausedDurationSec = 15,
                    pausedAtMs = 4_000L,
                    missedPolls = 1,
                )
            ctx.sessions.upsert(updatedEp2).shouldBeRight()
            ctx.sessions.findByKey(ep2.key).shouldBeRight() shouldBe updatedEp2

            val resumedEp2 = updatedEp2.copy(state = "playing", pausedAtMs = null, missedPolls = 0)
            ctx.sessions.upsert(resumedEp2).shouldBeRight()
            ctx.sessions.findByKey(ep2.key).shouldBeRight() shouldBe resumedEp2

            ctx.sessions.upsert(updatedEp2).shouldBeRight()
            ctx.sessions.findByKey(ep2.key).shouldBeRight() shouldBe updatedEp2

            ctx.sessions.deleteStaleMissing("srv-1", setOf(ep2.key)).shouldBeRight() shouldBe 1
            ctx.sessions.findByKey(ep1.key).shouldBeRight().shouldBeNull()
            ctx.sessions.findByKey(ep2.key).shouldBeRight() shouldBe updatedEp2
            ctx.sessions.findByServer("srv-2").shouldBeRight() shouldContainExactly listOf(srv2Session)

            ctx.sessions.deleteByKey(ep2.key).shouldBeRight() shouldBe true
            ctx.sessions.deleteByKey(ep2.key).shouldBeRight() shouldBe false
            ctx.sessions.deleteStaleMissing("srv-2", emptySet()).shouldBeRight() shouldBe 1
            ctx.sessions.findAll().shouldBeRight() shouldHaveSize 0
        }

        test("upsertBatch handles empty input, inserts multiple rows, and updates existing rows atomically") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            ctx.sessions.upsertBatch(emptyList()).shouldBeRight()
            ctx.sessions.findAll().shouldBeRight().shouldBeEmpty()

            val s1 = sampleSession(serverId = "srv-1", sessionKey = "b-1", ratingKey = "m-1", userId = "u-1", startedAtMs = 1_000L)
            val s2 = sampleSession(serverId = "srv-1", sessionKey = "b-2", ratingKey = "m-2", userId = "u-1", startedAtMs = 2_000L)
            val s3 = sampleSession(serverId = "srv-1", sessionKey = "b-3", ratingKey = "m-3", userId = "u-1", startedAtMs = 3_000L)
            ctx.sessions.upsertBatch(listOf(s1, s2, s3)).shouldBeRight()
            ctx.sessions.findByServer("srv-1").shouldBeRight() shouldContainExactly listOf(s3, s2, s1)

            val updatedS1 = s1.copy(viewOffsetMs = 90_000L, state = "paused", pausedDurationSec = 12, lastSeenAtMs = 9_000L)
            val updatedS2 = s2.copy(missedPolls = 1, lastSeenAtMs = 9_000L)
            val s4 = sampleSession(serverId = "srv-1", sessionKey = "b-4", ratingKey = "m-4", userId = "u-1", startedAtMs = 4_000L)
            ctx.sessions.upsertBatch(listOf(updatedS1, updatedS2, s4)).shouldBeRight()

            ctx.sessions.findByKey(s1.key).shouldBeRight() shouldBe updatedS1
            ctx.sessions.findByKey(s2.key).shouldBeRight() shouldBe updatedS2
            ctx.sessions.findByKey(s3.key).shouldBeRight() shouldBe s3
            ctx.sessions.findByKey(s4.key).shouldBeRight() shouldBe s4

            // Single-element batch and duplicate composite PKs (last-write-wins for PG reWriteBatchedInserts safety)
            val s4Single = s4.copy(viewOffsetMs = 55_000L, lastSeenAtMs = 9_500L)
            ctx.sessions.upsertBatch(listOf(s4Single)).shouldBeRight()
            ctx.sessions.findByKey(s4.key).shouldBeRight() shouldBe s4Single

            val dupEarlier = updatedS1.copy(viewOffsetMs = 100_000L, lastSeenAtMs = 10_000L)
            val dupLatest = updatedS1.copy(viewOffsetMs = 120_000L, lastSeenAtMs = 11_000L)
            ctx.sessions.upsertBatch(listOf(dupEarlier, dupLatest)).shouldBeRight()
            ctx.sessions.findByKey(s1.key).shouldBeRight() shouldBe dupLatest
        }
    }
}

private fun FunSpecRootScope.playbackHistoryTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository") {
        test("supports idempotent external_import_key, merge candidates, filters, wildcards, and pagination") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()

            val r1 =
                sampleHistory(
                    id = "hist-1",
                    userId = "u-1",
                    ratingKey = "mov-1",
                    title = "100%_Match Movie",
                    mediaType = "movie",
                    sectionKey = "sec-movies",
                    streamDecision = "transcode",
                    hwTranscode = true,
                    playerMachineId = "player-1",
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                    externalImportKey = "tautulli:1001",
                )
            val r2 =
                sampleHistory(
                    id = "hist-2",
                    userId = "u-1",
                    ratingKey = "ep-1",
                    title = "Pilot Episode",
                    parentTitle = "Season 1",
                    grandparentTitle = "Frieren: Beyond Journey's End",
                    mediaType = "episode",
                    sectionKey = "sec-tv",
                    streamDecision = "direct_play",
                    startedAtMs = 3_000L,
                    stoppedAtMs = 4_000L,
                    externalImportKey = null,
                )
            val r3 =
                sampleHistory(
                    id = "hist-3",
                    userId = "u-2",
                    ratingKey = "ep-2",
                    title = "Second Episode",
                    parentTitle = "Season 1",
                    grandparentTitle = "Frieren: Beyond Journey's End",
                    mediaType = "episode",
                    sectionKey = "sec-tv",
                    streamDecision = "direct_play",
                    startedAtMs = 5_000L,
                    stoppedAtMs = 6_000L,
                    externalImportKey = null,
                )

            ctx.history.insertIfAbsentByImportKey(r1).shouldBeRight() shouldBe true
            ctx.history.insertIfAbsentByImportKey(r1.copy(id = "hist-dup")).shouldBeRight() shouldBe false
            ctx.history.findById("hist-1").shouldBeRight() shouldBe r1

            ctx.history.insert(r2).shouldBeRight() shouldBe r2
            ctx.history.insert(r3).shouldBeRight() shouldBe r3

            ctx.history.findLatestMergeCandidate("srv-1", "u-1", "mov-1", minStoppedAtMs = 2_500L).shouldBeRight().shouldBeNull()
            ctx.history
                .findLatestMergeCandidate("srv-1", "u-1", "mov-1", minStoppedAtMs = 1_500L, playerMachineId = "player-other")
                .shouldBeRight()
                .shouldBeNull()
            val mergeCandidateByPlayer =
                ctx.history
                    .findLatestMergeCandidate("srv-1", "u-1", "mov-1", minStoppedAtMs = 1_500L, playerMachineId = "player-1")
                    .shouldBeRight()
                    .shouldNotBeNull()
            mergeCandidateByPlayer.id shouldBe "hist-1"
            val mergeCandidate =
                ctx.history.findLatestMergeCandidate("srv-1", "u-1", "mov-1", minStoppedAtMs = 1_500L).shouldBeRight().shouldNotBeNull()
            mergeCandidate.id shouldBe "hist-1"

            val merged =
                mergeCandidate.copy(
                    viewOffsetMs = 95_000L,
                    watchedDurationSec = 300,
                    completionPercent = 92.5,
                    isWatched = true,
                    stoppedAtMs = 4_500L,
                    streamTech = mergeCandidate.streamTech.withDistinctConversionDetails(),
                )
            ctx.history.updateMergedSession(merged).shouldBeRight() shouldBe true
            ctx.history.findById("hist-1").shouldBeRight() shouldBe merged

            val wildcardPage = ctx.history.query(HistoryFilter(q = "100%_match")).shouldBeRight()
            wildcardPage.totalCount shouldBe 1L
            wildcardPage.items shouldContainExactly listOf(merged)

            val showPage =
                ctx.history
                    .query(
                        HistoryFilter(
                            mediaType = "episode",
                            librarySectionKey = "sec-tv",
                            streamDecision = "direct_play",
                            q = "FRIEREN",
                            fromMs = 3_500L,
                            toMs = 6_500L,
                            limit = 1,
                            offset = 1,
                        ),
                    ).shouldBeRight()
            showPage.totalCount shouldBe 2L
            showPage.items shouldContainExactly listOf(r2)

            val userParentPage =
                ctx.history
                    .query(
                        HistoryFilter(
                            userId = "u-2",
                            q = "season 1",
                        ),
                    ).shouldBeRight()
            userParentPage.totalCount shouldBe 1L
            userParentPage.items shouldContainExactly listOf(r3)
        }
    }
}

private fun FunSpecRootScope.ipv6PlaybackPersistenceTests(ctxProvider: () -> ContractContext) {
    context("IPv6 client address persistence") {
        test("persists and reads back full, compressed, and scoped IPv6 addresses across active sessions and history") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val fullIpv6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334"
            val compressedIpv6 = "2001:db8::cafe"
            val scopedLinkLocal = "fe80::1ff:fe23:4567:890a%eth0"

            val activeIpv6 =
                sampleSession(
                    serverId = "srv-1",
                    sessionKey = "sess-v6",
                    ratingKey = "ep-v6",
                    userId = "u-1",
                ).let { session ->
                    session.copy(player = session.player.copy(ipAddress = fullIpv6, location = "wan"))
                }
            ctx.sessions.upsert(activeIpv6).shouldBeRight()
            val storedActive = ctx.sessions.findAll().shouldBeRight().single()
            storedActive.player.ipAddress shouldBe fullIpv6
            storedActive.player.location shouldBe "wan"

            val historyFull =
                PlaybackWriteEnricher.enrich(
                    sampleHistory(
                        id = "hist-v6-full",
                        userId = "u-1",
                        ratingKey = "mov-v6-1",
                        startedAtMs = 10_000L,
                        stoppedAtMs = 20_000L,
                    ).let { rec -> rec.copy(player = rec.player.copy(ipAddress = " $fullIpv6 ", location = "WAN")) },
                )
            val historyCompressed =
                sampleHistory(
                    id = "hist-v6-short",
                    userId = "u-1",
                    ratingKey = "mov-v6-2",
                    startedAtMs = 21_000L,
                    stoppedAtMs = 30_000L,
                ).let { rec -> rec.copy(player = rec.player.copy(ipAddress = compressedIpv6, location = "wan")) }
            val historyLinkLocal =
                sampleHistory(
                    id = "hist-v6-ll",
                    userId = "u-1",
                    ratingKey = "mov-v6-3",
                    startedAtMs = 31_000L,
                    stoppedAtMs = 40_000L,
                ).let { rec -> rec.copy(player = rec.player.copy(ipAddress = scopedLinkLocal, location = "lan")) }

            ctx.history.insert(historyFull).shouldBeRight()
            ctx.history.insert(historyCompressed).shouldBeRight()
            ctx.history.insert(historyLinkLocal).shouldBeRight()

            ctx.history.findById("hist-v6-full").shouldBeRight().shouldNotBeNull().player.let { player ->
                player.ipAddress shouldBe fullIpv6
                player.location shouldBe "wan"
            }
            ctx.history.findById("hist-v6-short").shouldBeRight().shouldNotBeNull().player.ipAddress shouldBe
                compressedIpv6
            ctx.history.findById("hist-v6-ll").shouldBeRight().shouldNotBeNull().player.let { player ->
                player.ipAddress shouldBe scopedLinkLocal
                player.location shouldBe "lan"
            }
        }
    }
}

private fun contractSnapshot(
    sessionKey: String = "10",
    ratingKey: String = "mov-1",
    state: PlaybackState = PlaybackState.PLAYING,
    viewOffsetMs: Long = 100_000L,
    playerMachineId: String = "appletv-1",
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "plex-sess-$sessionKey",
        sessionKey = sessionKey,
        state = state,
        viewOffsetMs = viewOffsetMs,
        media =
            StreamMedia(
                ratingKey = ratingKey,
                mediaType = MediaType.MOVIE,
                title = "Live Movie $ratingKey",
                durationMs = 1_000_000L,
                librarySectionId = "sec-1",
            ),
        user = StreamUser(externalId = "1", username = "alice"),
        player =
            StreamPlayer(
                machineIdentifier = playerMachineId,
                product = "Plex for Apple TV",
                platform = "tvOS",
                location = StreamLocation.LAN,
                isLocal = true,
            ),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

private fun FunSpecRootScope.livePlayUniqueIndexAndConcurrencyTests(ctxProvider: () -> ContractContext) {
    context("Live play exactly-once finalization") {
        test("partial unique index rejects duplicate live_session_key plays while allowing multiple NULL live_session_key rows") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val live =
                sampleHistory(
                    id = "hist-live-1",
                    userId = "u-1",
                    ratingKey = "mov-1",
                    startedAtMs = 10_000L,
                    stoppedAtMs = 120_000L,
                ).copy(liveSessionKey = "sess-live")
            ctx.history.insert(live).shouldBeRight()
            ctx.history.insert(live.copy(id = "hist-live-dup", stoppedAtMs = 125_000L)).shouldBeLeft()
            ctx.history.insert(live.copy(id = "hist-live-diff-start", startedAtMs = 10_001L)).shouldBeRight()
            ctx.history.insert(live.copy(id = "hist-live-diff-key", liveSessionKey = "sess-live-2")).shouldBeRight()

            val nullLive1 = live.copy(id = "hist-null-1", liveSessionKey = null)
            val nullLive2 = live.copy(id = "hist-null-2", liveSessionKey = null)
            ctx.history.insert(nullLive1).shouldBeRight()
            ctx.history.insert(nullLive2).shouldBeRight()
            ctx.history.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().totalCount shouldBe 5L
        }

        test("two concurrent SessionStateEngine instances finalize the same active session once with one SessionStopped event") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            var nowMs = 10_000L
            val seq = AtomicInteger(0)
            fun buildEngine() =
                SessionStateEngine(
                    serverIdProvider = { "srv-1".right() },
                    userRepository = ctx.users,
                    activeSessionRepository = ctx.sessions,
                    playbackHistoryRepository = ctx.history,
                    config = SessionConfig(minPlayDurationSeconds = 60, watchedThresholdPercent = 85),
                    clock = { nowMs },
                    idGenerator = { "conc-hist-${seq.incrementAndGet()}" },
                )

            val engine1 = buildEngine()
            val engine2 = buildEngine()
            engine1.reconcile(listOf(contractSnapshot(viewOffsetMs = 10_000L)), ReconcileTrigger.NOTIFICATION).shouldBeRight()
            engine2.recoverFromPersistence().shouldBeRight()
            engine1.currentSessions() shouldHaveSize 1
            engine2.currentSessions() shouldHaveSize 1

            nowMs = 130_000L
            val stopSnap = listOf(contractSnapshot(state = PlaybackState.STOPPED, viewOffsetMs = 900_000L))
            val events =
                coroutineScope {
                    listOf(
                        async(Dispatchers.Default) { engine1.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                        async(Dispatchers.Default) { engine2.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                    ).awaitAll()
                }.flatMap { it.shouldBeRight() }

            val stopped = events.filterIsInstance<SessionEvent.SessionStopped>()
            stopped shouldHaveSize 1
            stopped.single().historyRecord.shouldNotBeNull().watchedDurationSec shouldBe 120
            stopped.single().historyRecord.shouldNotBeNull().liveSessionKey shouldBe "10"

            val page = ctx.history.query(HistoryFilter(serverId = "srv-1")).shouldBeRight()
            page.totalCount shouldBe 1L
            page.items.single().watchedDurationSec shouldBe 120
            ctx.sessions.findByServer("srv-1").shouldBeRight().shouldBeEmpty()
            engine1.currentSessions().shouldBeEmpty()
            engine2.currentSessions().shouldBeEmpty()
        }
    }
}

private fun FunSpecRootScope.livePlayResumeMergeAndRecoveryTests(ctxProvider: () -> ContractContext) {
    context("Live play resume-merge and recovery") {
        test("two concurrent SessionStateEngine instances resume-merging the same session do not double watch time") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "hist-prior",
                        userId = "u-1",
                        ratingKey = "mov-1",
                        playerMachineId = "appletv-1",
                        startedAtMs = 1_000L,
                        stoppedAtMs = 100_000L,
                    ).copy(watchedDurationSec = 180, pausedDurationSec = 10, liveSessionKey = "sess-prev"),
                ).shouldBeRight()

            var nowMs = 150_000L
            val seq = AtomicInteger(0)
            fun buildEngine() =
                SessionStateEngine(
                    serverIdProvider = { "srv-1".right() },
                    userRepository = ctx.users,
                    activeSessionRepository = ctx.sessions,
                    playbackHistoryRepository = ctx.history,
                    config = SessionConfig(minPlayDurationSeconds = 120, resumeMergeWindowSeconds = 120, watchedThresholdPercent = 85),
                    clock = { nowMs },
                    idGenerator = { "conc-merge-${seq.incrementAndGet()}" },
                )

            val engine1 = buildEngine()
            val engine2 = buildEngine()
            engine1
                .reconcile(listOf(contractSnapshot(sessionKey = "sess-cur", viewOffsetMs = 500_000L)), ReconcileTrigger.NOTIFICATION)
                .shouldBeRight()
            engine2.recoverFromPersistence().shouldBeRight()

            nowMs = 190_000L
            val stopSnap = listOf(contractSnapshot(sessionKey = "sess-cur", state = PlaybackState.STOPPED, viewOffsetMs = 900_000L))
            val events =
                coroutineScope {
                    listOf(
                        async(Dispatchers.Default) { engine1.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                        async(Dispatchers.Default) { engine2.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                    ).awaitAll()
                }.flatMap { it.shouldBeRight() }

            val stopped = events.filterIsInstance<SessionEvent.SessionStopped>()
            stopped shouldHaveSize 1
            stopped.single().mergedIntoHistory shouldBe true
            val merged = stopped.single().historyRecord.shouldNotBeNull()
            merged.id shouldBe "hist-prior"
            merged.watchedDurationSec shouldBe 220
            merged.startedAtMs shouldBe 1_000L
            merged.stoppedAtMs shouldBe 190_000L
            merged.liveSessionKey shouldBe "sess-prev"

            val page = ctx.history.query(HistoryFilter(serverId = "srv-1")).shouldBeRight()
            page.totalCount shouldBe 1L
            page.items.single().watchedDurationSec shouldBe 220
            page.items.single().liveSessionKey shouldBe "sess-prev"
        }

        test("enforces crash recovery, minPlayDurationSeconds, null playerMachineId match, and insertIgnore deduplication") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val crashed = sampleSession("srv-1", "sess-crash", "mov-crash", "u-1", startedAtMs = 10_000L).copy(lastSeenAtMs = 130_000L)
            ctx.sessions.upsert(crashed).shouldBeRight()
            val nowMs = 200_000L
            val recoveryEngine =
                SessionStateEngine(
                    serverIdProvider = { "srv-1".right() },
                    userRepository = ctx.users,
                    activeSessionRepository = ctx.sessions,
                    playbackHistoryRepository = ctx.history,
                    config = SessionConfig(minPlayDurationSeconds = 60),
                    clock = { nowMs },
                )
            val recoveryEvents = recoveryEngine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight()
            val crashedStop = recoveryEvents.single().shouldBeInstanceOf<SessionEvent.SessionStopped>()
            crashedStop.reason shouldBe StopReason.CRASH_RECOVERY
            crashedStop.historyRecord.shouldNotBeNull().liveSessionKey shouldBe "sess-crash"

            val shortSession = sampleSession("srv-1", "sess-short", "mov-short", "u-1", startedAtMs = 200_000L)
            ctx.sessions.upsert(shortSession).shouldBeRight()
            val shortReq =
                SessionFinalizationRequest(
                    session = shortSession,
                    watchedDurationSec = 15,
                    pausedDurationSec = 0,
                    completionPercent = 5.0,
                    isWatched = false,
                    peakStreamTech = shortSession.streamTech,
                    stoppedAtMs = 215_000L,
                    minPlayDurationSeconds = 60,
                    resumeMergeWindowSeconds = 120,
                    watchedThresholdPercent = 85,
                )
            ctx.history.finalizeActiveSession(shortReq).shouldBeRight() shouldBe SessionFinalizationOutcome.BelowMinDuration
            ctx.sessions.findByKey(shortSession.key).shouldBeRight().shouldBeNull()

            ctx.history
                .finalizeActiveSession(shortReq.copy(watchedDurationSec = 120, stoppedAtMs = 320_000L, resumeMergeWindowSeconds = 0))
                .shouldBeRight() shouldBe SessionFinalizationOutcome.AlreadyFinalized

            val nullPlayerSeed =
                sampleHistory(
                    id = "hist-null-player",
                    userId = "u-1",
                    ratingKey = "mov-nullp",
                    playerMachineId = null,
                    startedAtMs = 400_000L,
                    stoppedAtMs = 500_000L,
                ).copy(liveSessionKey = "sess-np-1")
            ctx.history.insert(nullPlayerSeed).shouldBeRight()
            val nullPlayerSession =
                sampleSession("srv-1", "sess-np-2", "mov-nullp", "u-1", startedAtMs = 520_000L).let {
                    it.copy(player = it.player.copy(playerMachineId = null))
                }
            ctx.sessions.upsert(nullPlayerSession).shouldBeRight()
            val mergedNullP =
                ctx.history
                    .finalizeActiveSession(shortReq.copy(session = nullPlayerSession, watchedDurationSec = 30, stoppedAtMs = 550_000L))
                    .shouldBeRight()
                    .shouldBeInstanceOf<SessionFinalizationOutcome.Merged>()
            mergedNullP.record.id shouldBe "hist-null-player"

            val dupSession = sampleSession("srv-1", "sess-np-1", "mov-nullp", "u-1", startedAtMs = 400_000L)
            ctx.sessions.upsert(dupSession).shouldBeRight()
            ctx.history
                .finalizeActiveSession(
                    shortReq.copy(session = dupSession, watchedDurationSec = 100, stoppedAtMs = 500_000L, resumeMergeWindowSeconds = 0),
                ).shouldBeRight() shouldBe SessionFinalizationOutcome.AlreadyFinalized
            ctx.sessions.findByKey(dupSession.key).shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.continuationMergeContractTests(ctxProvider: () -> ContractContext) {
    context("Position- and completion-aware continuation merge") {
        test("persists initialViewOffsetMs and merges position-continuous VOD continuations across extended window") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val firstHalf =
                sampleHistory(
                    id = "hist-cont-1",
                    userId = "u-1",
                    ratingKey = "mov-cont",
                    playerMachineId = "appletv-1",
                    startedAtMs = 1_000_000L,
                    stoppedAtMs = 3_474_000L,
                ).copy(
                    media =
                        MediaMetadataRecord(
                            ratingKey = "mov-cont",
                            mediaType = "movie",
                            title = "Continuation Movie",
                            durationMs = 8_195_000L,
                        ),
                    viewOffsetMs = 6_636_000L,
                    watchedDurationSec = 2_474,
                    pausedDurationSec = 81,
                    completionPercent = 80.98,
                    isWatched = false,
                    liveSessionKey = "sess-cont-1",
                )
            ctx.history.insert(firstHalf).shouldBeRight()

            // Resumed 5m 37s later at the exact previous stop offset
            val resumed =
                sampleSession("srv-1", "sess-cont-2", "mov-cont", "u-1", startedAtMs = 3_811_000L).copy(
                    media = firstHalf.media,
                    initialViewOffsetMs = 6_636_000L,
                    viewOffsetMs = 8_046_000L,
                    lastSeenAtMs = 5_222_000L,
                )
            ctx.sessions.upsert(resumed).shouldBeRight()
            ctx.sessions.findByKey(resumed.key).shouldBeRight().shouldNotBeNull().initialViewOffsetMs shouldBe 6_636_000L

            val mergedOutcome =
                ctx.history
                    .finalizeActiveSession(
                        SessionFinalizationRequest(
                            session = resumed,
                            watchedDurationSec = 1_411,
                            pausedDurationSec = 0,
                            completionPercent = 98.18,
                            isWatched = true,
                            peakStreamTech = resumed.streamTech,
                            stoppedAtMs = 5_222_000L,
                            minPlayDurationSeconds = 120,
                            resumeMergeWindowSeconds = 120,
                            continuationMergeWindowSeconds = 1_800,
                            watchedThresholdPercent = 85,
                        ),
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SessionFinalizationOutcome.Merged>()
            mergedOutcome.wasPreviouslyWatched shouldBe false
            mergedOutcome.record.id shouldBe "hist-cont-1"
            mergedOutcome.record.watchedDurationSec shouldBe 3_885
            mergedOutcome.record.pausedDurationSec shouldBe 81 + 337
            mergedOutcome.record.isWatched shouldBe true

            // Restart from 0:00 30s later must NOT merge into the finished play
            val restart =
                sampleSession("srv-1", "sess-cont-3", "mov-cont", "u-1", startedAtMs = 5_252_000L).copy(
                    media = firstHalf.media,
                    initialViewOffsetMs = 0L,
                    viewOffsetMs = 200_000L,
                    lastSeenAtMs = 5_452_000L,
                )
            ctx.sessions.upsert(restart).shouldBeRight()
            val restartOutcome =
                ctx.history
                    .finalizeActiveSession(
                        SessionFinalizationRequest(
                            session = restart,
                            watchedDurationSec = 200,
                            pausedDurationSec = 0,
                            completionPercent = 2.44,
                            isWatched = false,
                            peakStreamTech = restart.streamTech,
                            stoppedAtMs = 5_452_000L,
                            minPlayDurationSeconds = 120,
                            resumeMergeWindowSeconds = 120,
                            continuationMergeWindowSeconds = 1_800,
                            watchedThresholdPercent = 85,
                        ),
                    ).shouldBeRight()
                    .shouldBeInstanceOf<SessionFinalizationOutcome.Inserted>()
            restartOutcome.record.watchedDurationSec shouldBe 200
        }
    }
}

private const val ROLLUP_ANCHOR_JAN15_MS = 1_768_435_200_000L // 2026-01-15T00:00:00Z

private fun contractTechHistoryRecord(
    id: String,
    mediaType: String,
    ratingKey: String,
    tech: StreamTechRecord,
    offsetMs: Long,
): PlaybackHistoryRecord =
    sampleHistory(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        ratingKey = ratingKey,
        startedAtMs = ROLLUP_ANCHOR_JAN15_MS + offsetMs - 60_000L,
        stoppedAtMs = ROLLUP_ANCHOR_JAN15_MS + offsetMs,
    ).copy(
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = "Item $id",
                durationMs = 3_600_000L,
            ),
        streamTech = tech,
    )

private fun FunSpecRootScope.playbackHistorySummaryTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository aggregations") {
        test("summarizes and lists playback history per user") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()

            val h1 = sampleHistory(id = "hist-1", userId = "u-1", ratingKey = "mov-1", startedAtMs = 1_000L, stoppedAtMs = 2_000L)
            val h2 = sampleHistory(id = "hist-2", userId = "u-1", ratingKey = "mov-2", startedAtMs = 3_000L, stoppedAtMs = 4_000L)
            val h3 = sampleHistory(id = "hist-3", userId = "u-2", ratingKey = "mov-3", startedAtMs = 5_000L, stoppedAtMs = 6_000L)
            ctx.history.insert(h1.copy(watchedDurationSec = 300)).shouldBeRight()
            ctx.history.insert(h2.copy(watchedDurationSec = 100)).shouldBeRight()
            ctx.history.insert(h3.copy(watchedDurationSec = 150)).shouldBeRight()

            ctx.history.summarizeByUser(emptySet()).shouldBeRight() shouldBe emptyMap()
            val allSummaries = ctx.history.summarizeByUser().shouldBeRight()
            allSummaries["u-1"] shouldBe UserPlaybackSummary(userId = "u-1", totalPlays = 2L, totalWatchDurationSec = 400L)
            allSummaries["u-2"] shouldBe UserPlaybackSummary(userId = "u-2", totalPlays = 1L, totalWatchDurationSec = 150L)

            val filteredSummaries = ctx.history.summarizeByUser(setOf("u-2", "u-missing")).shouldBeRight()
            filteredSummaries.keys shouldContainExactly listOf("u-2")
            filteredSummaries["u-2"] shouldBe UserPlaybackSummary(userId = "u-2", totalPlays = 1L, totalWatchDurationSec = 150L)

            ctx.history.listRecentByUsers(setOf("u-1")).shouldBeRight().map { it.id } shouldContainExactly listOf("hist-2", "hist-1")
            ctx.history
                .listRecentByUsers(setOf("u-1", "u-2"), limit = 2)
                .shouldBeRight()
                .map { it.id } shouldContainExactly listOf("hist-3", "hist-2")
            ctx.history.listRecentByUsers(setOf("u-1", "u-2"), serverId = "srv-other").shouldBeRight() shouldHaveSize 0
            ctx.history.listRecentByUsers(setOf("u-1", "u-2"), limit = 0).shouldBeRight() shouldHaveSize 0
            ctx.history.listRecentByUsers(emptySet()).shouldBeRight() shouldHaveSize 0
            // The client falls back to the player name when no product was recorded
            ctx.history.summarizeUserPlaybackBreakdown(setOf("u-1", "u-2", "u-missing")).shouldBeRight() shouldContainExactly
                listOf(
                    UserPlaybackBreakdownRow(
                        clientName = "Web",
                        playerPlatform = null,
                        streamDecision = "direct_play",
                        hwTranscode = false,
                        librarySectionKey = "sec-1",
                        playCount = 3L,
                        watchDurationSec = 550L,
                        playerProduct = null,
                        playerName = "Web",
                        mediaType = "movie",
                        videoDecision = null,
                        audioDecision = null,
                        serverId = "srv-1",
                    ),
                )
            ctx.history.summarizeUserPlaybackBreakdown(setOf("u-1"), serverId = "srv-other").shouldBeRight().shouldBeEmpty()
            ctx.history.summarizeUserPlaybackBreakdown(emptySet()).shouldBeRight().shouldBeEmpty()
            ctx.history.listRecentByUser("u-1", limit = 1).shouldBeRight().map { it.id } shouldContainExactly listOf("hist-2")
            ctx.history.listRecentByUser("u-1", limit = 0).shouldBeRight() shouldHaveSize 0
        }
    }
}

private fun FunSpecRootScope.playbackHistoryDecisionClassificationTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository decision classification & rollups") {
        test("filters, summarizes, and rolls up video-copy audio transcodes as direct_stream and track transcodes as audio_transcode") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            // Anchor in mid-month so we can test both full-month rollup queries and partial-month raw queries
            val jan15Ms = ROLLUP_ANCHOR_JAN15_MS
            val records =
                listOf(
                    contractTechHistoryRecord(
                        "dp", "movie", "rk-1", StreamTechRecord("direct_play", "direct_play", "direct_play", false), 1_000L,
                    ),
                    contractTechHistoryRecord(
                        "ds-remux", "movie", "rk-1", StreamTechRecord("direct_stream", "direct_stream", "direct_stream", false), 2_000L,
                    ),
                    contractTechHistoryRecord(
                        "ds-audio", "movie", "rk-1", StreamTechRecord("transcode", "direct_stream", "transcode", false), 3_000L,
                    ),
                    contractTechHistoryRecord(
                        "ds-copy-audio", "episode", "rk-2", StreamTechRecord("transcode", "copy", "transcode", true), 4_000L,
                    ),
                    contractTechHistoryRecord(
                        "track-audio", "track", "rk-3", StreamTechRecord("transcode", null, "transcode", false), 5_000L,
                    ),
                    contractTechHistoryRecord(
                        "vid-hw", "movie", "rk-1", StreamTechRecord("transcode", "transcode", "transcode", true), 6_000L,
                    ),
                    contractTechHistoryRecord(
                        "vid-sw", "movie", "rk-1", StreamTechRecord("transcode", "transcode", "copy", false), 7_000L,
                    ),
                    contractTechHistoryRecord(
                        "legacy-tc", "movie", "rk-4", StreamTechRecord("transcode", null, null, false), 8_000L,
                    ),
                )
            records.forEach { ctx.history.insert(it).shouldBeRight() }

            // History filter: direct_stream includes pure remux + video-copy audio-only transcodes
            ctx.history
                .query(HistoryFilter(streamDecision = "direct_stream"))
                .shouldBeRight()
                .items
                .map { it.id }
                .toSet() shouldBe setOf("ds-remux", "ds-audio", "ds-copy-audio")

            // History filter: transcode excludes video-copy audio-only transcodes, includes track + video HW/SW + legacy
            ctx.history
                .query(HistoryFilter(streamDecision = "transcode"))
                .shouldBeRight()
                .items
                .map { it.id }
                .toSet() shouldBe setOf("track-audio", "vid-hw", "vid-sw", "legacy-tc")

            // Multi-value streamDecisions: direct_stream OR transcode combines both sets and excludes direct_play
            ctx.history
                .query(HistoryFilter(streamDecisions = setOf("direct_stream", "transcode")))
                .shouldBeRight()
                .items
                .map { it.id }
                .toSet() shouldBe setOf("ds-remux", "ds-audio", "ds-copy-audio", "track-audio", "vid-hw", "vid-sw", "legacy-tc")

            // Multi-value AND across facets: (movie OR episode) AND (direct_play OR direct_stream)
            ctx.history
                .query(
                    HistoryFilter(
                        mediaTypes = setOf("movie", "episode"),
                        streamDecisions = setOf("direct_play", "direct_stream"),
                    ),
                ).shouldBeRight()
                .items
                .map { it.id }
                .toSet() shouldBe setOf("dp", "ds-remux", "ds-audio", "ds-copy-audio")

            // Empty multi-value sets short-circuit to 0 results
            ctx.history.query(HistoryFilter(streamDecisions = emptySet())).shouldBeRight().totalCount shouldBe 0L
            ctx.history.query(HistoryFilter(transcodeCauses = emptySet())).shouldBeRight().totalCount shouldBe 0L
            ctx.history.query(HistoryFilter(players = emptySet())).shouldBeRight().totalCount shouldBe 0L
            ctx.history.query(HistoryFilter(platforms = emptySet())).shouldBeRight().totalCount shouldBe 0L

            // Media summary on rk-1: 1 direct_play, 2 direct_stream (ds-remux + ds-audio), 2 transcode (vid-hw + vid-sw)
            val summary =
                ctx.history
                    .summarizeByRatingKey(ratingKey = "rk-1", tenantScope = TenantScope.AllUsers, serverId = "srv-1")
                    .shouldBeRight()
            summary.directPlayCount shouldBe 1L
            summary.directStreamCount shouldBe 2L
            summary.transcodeCount shouldBe 2L

            // Full-month rollup query (fromMs=null, toMs=null) matches partial-month raw query (fromMs=jan15Ms)
            val fullRollup = ctx.history.aggregateDailyPlaybackStats(serverId = "srv-1").shouldBeRight()
            val partialRollup =
                ctx.history
                    .aggregateDailyPlaybackStats(serverId = "srv-1", fromMs = jan15Ms)
                    .shouldBeRight()
            for (rollup in listOf(fullRollup, partialRollup)) {
                val countsByKey = rollup.decisions.associate { (it.streamDecision to it.hwTranscode) to it.playCount }
                countsByKey["direct_play" to false] shouldBe 1L
                countsByKey["direct_stream" to false] shouldBe 3L
                countsByKey["audio_transcode" to false] shouldBe 1L
                countsByKey["transcode" to true] shouldBe 1L
                countsByKey["transcode" to false] shouldBe 2L
            }
        }
    }
}

private fun FunSpecRootScope.mediaPlaySummaryTranscodeBreakdownTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository transcode breakdown summaries") {
        test("separates HW, SW, Direct Stream, and Audio transcode counts in MediaPlaySummary") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(
                sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice"),
            ).shouldBeRight()
            ctx.users.upsert(
                sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2", username = "bob"),
            ).shouldBeRight()

            val hwPlay =
                contractMediaPlay(
                    "mix-hw", "u-1", "mov-mix-tc", "movie", "Dune", 10_000L, 11_000L, 600, 100.0, "transcode",
                ).let {
                    it.copy(streamTech = it.streamTech.copy(videoDecision = "transcode", hwTranscode = true))
                }
            val swPlay =
                contractMediaPlay(
                    "mix-sw", "u-1", "mov-mix-tc", "movie", "Dune", 12_000L, 13_000L, 600, 100.0, "transcode",
                ).let {
                    it.copy(streamTech = it.streamTech.copy(videoDecision = "transcode", hwTranscode = false))
                }
            val copyAudioPlay =
                contractMediaPlay(
                    "mix-ds", "u-2", "mov-mix-tc", "movie", "Dune", 14_000L, 15_000L, 600, 100.0, "transcode",
                ).let {
                    it.copy(
                        streamTech =
                            it.streamTech.copy(
                                videoDecision = "copy",
                                audioDecision = "transcode",
                                hwTranscode = false,
                            ),
                    )
                }
            val audioTrackPlay =
                contractMediaPlay(
                    "mix-aud", "u-2", "trk-aud-tc", "track", "Feather", 16_000L, 17_000L, 240, 100.0, "transcode",
                ).let {
                    it.copy(
                        streamTech =
                            it.streamTech.copy(
                                videoDecision = null,
                                audioDecision = "transcode",
                                hwTranscode = false,
                            ),
                    )
                }
            ctx.history.insert(hwPlay).shouldBeRight()
            ctx.history.insert(swPlay).shouldBeRight()
            ctx.history.insert(copyAudioPlay).shouldBeRight()
            ctx.history.insert(audioTrackPlay).shouldBeRight()

            val mixedSummary = ctx.history.summarizeByRatingKey("mov-mix-tc", TenantScope.AllUsers).shouldBeRight()
            mixedSummary.totalPlays shouldBe 3L
            mixedSummary.directStreamCount shouldBe 1L
            mixedSummary.transcodeCount shouldBe 2L
            mixedSummary.hwTranscodeCount shouldBe 1L
            mixedSummary.swTranscodeCount shouldBe 1L
            mixedSummary.audioTranscodeCount shouldBe 0L

            val trackSummary = ctx.history.summarizeByRatingKey("trk-aud-tc", TenantScope.AllUsers).shouldBeRight()
            trackSummary.totalPlays shouldBe 1L
            trackSummary.transcodeCount shouldBe 1L
            trackSummary.hwTranscodeCount shouldBe 0L
            trackSummary.swTranscodeCount shouldBe 0L
            trackSummary.audioTranscodeCount shouldBe 1L
        }
    }
}

private fun FunSpecRootScope.mediaPlaySummaryTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository media & series summaries") {
        test("summarizes playback by ratingKey and series title with RBAC scoping") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "machine-2")).shouldBeRight()
            ctx.users.upsert(
                sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")
                    .copy(displayName = null),
            ).shouldBeRight()
            ctx.users.upsert(
                sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2", username = "bob")
                    .copy(displayName = "Bob Builder"),
            ).shouldBeRight()

            ctx.history.summarizeByRatingKey("rk-missing", TenantScope.AllUsers).shouldBeRight() shouldBe MediaPlaySummary.EMPTY
            ctx.history.summarizeByRatingKey("", TenantScope.AllUsers).shouldBeRight() shouldBe MediaPlaySummary.EMPTY
            ctx.history.summarizeSeriesByTitle("Unknown Show", TenantScope.AllUsers).shouldBeRight() shouldBe MediaPlaySummary.EMPTY
            ctx.history.summarizeSeriesByTitle("  ", TenantScope.AllUsers).shouldBeRight() shouldBe MediaPlaySummary.EMPTY

            val ep1 = contractMediaPlay("ep-play-1", "u-1", "ep-54321", "episode", "Ozymandias", 1_000L, 2_000L, 1_200, 50.0, "direct_play")
            val ep2 = contractMediaPlay("ep-play-2", "u-2", "ep-54321", "episode", "Ozymandias", 3_000L, 5_000L, 2_400, 100.0, "transcode")
            val ep3 = contractMediaPlay("ep-play-3", "u-1", "ep-54322", "episode", "Felina", 6_000L, 7_000L, 3_000, 90.0, "direct_stream")
            val trackNoise = contractMediaPlay("trk-noise", "u-1", "trk-1", "track", "Song", 8_000L, 9_000L, 180, 100.0, "direct_play")

            ctx.history.insert(ep1).shouldBeRight()
            ctx.history.insert(ep2).shouldBeRight()
            ctx.history.insert(ep3).shouldBeRight()
            ctx.history.insert(trackNoise).shouldBeRight()

            val byRatingAll = ctx.history.summarizeByRatingKey("ep-54321", TenantScope.AllUsers).shouldBeRight()
            byRatingAll.totalPlays shouldBe 2L
            byRatingAll.uniqueUsers shouldBe 2
            byRatingAll.lastWatchedAtMs shouldBe 5_000L
            byRatingAll.lastWatchedUserId shouldBe "u-2"
            byRatingAll.lastWatchedUsername shouldBe "Bob Builder"
            byRatingAll.avgCompletionPercent shouldBe 75.0
            byRatingAll.directPlayCount shouldBe 1L
            byRatingAll.directStreamCount shouldBe 0L
            byRatingAll.transcodeCount shouldBe 1L
            byRatingAll.hwTranscodeCount shouldBe 0L
            byRatingAll.swTranscodeCount shouldBe 1L
            byRatingAll.audioTranscodeCount shouldBe 0L
            byRatingAll.totalWatchDurationSec shouldBe 3_600L

            val byRatingScoped = ctx.history.summarizeByRatingKey("ep-54321", tenantScope = TenantScope.of("u-1")).shouldBeRight()
            byRatingScoped.totalPlays shouldBe 1L
            byRatingScoped.uniqueUsers shouldBe 1
            byRatingScoped.lastWatchedUsername shouldBe "alice"
            byRatingScoped.avgCompletionPercent shouldBe 50.0
            byRatingScoped.directPlayCount shouldBe 1L
            byRatingScoped.transcodeCount shouldBe 0L

            ctx.history
                .summarizeByRatingKey("ep-54321", tenantScope = TenantScope.Users(emptySet()))
                .shouldBeRight() shouldBe MediaPlaySummary.EMPTY

            val seriesAll = ctx.history.summarizeSeriesByTitle("breaking bad", TenantScope.AllUsers).shouldBeRight()
            seriesAll.totalPlays shouldBe 3L
            seriesAll.uniqueUsers shouldBe 2
            seriesAll.lastWatchedAtMs shouldBe 7_000L
            seriesAll.lastWatchedUsername shouldBe "alice"
            seriesAll.avgCompletionPercent shouldBe 80.0
            seriesAll.directPlayCount shouldBe 1L
            seriesAll.directStreamCount shouldBe 1L
            seriesAll.transcodeCount shouldBe 1L
            seriesAll.totalWatchDurationSec shouldBe 6_600L

            val seriesScoped = ctx.history.summarizeSeriesByTitle("Breaking Bad", tenantScope = TenantScope.of("u-2")).shouldBeRight()
            seriesScoped.totalPlays shouldBe 1L
            seriesScoped.uniqueUsers shouldBe 1
            seriesScoped.lastWatchedUsername shouldBe "Bob Builder"
            seriesScoped.totalWatchDurationSec shouldBe 2_400L

            ctx.history
                .summarizeSeriesByTitle("Breaking Bad", tenantScope = TenantScope.Users(emptySet()))
                .shouldBeRight() shouldBe MediaPlaySummary.EMPTY

            // An alias wins over the synced name.
            ctx.users.updateAlias("u-2", "Uncle Bob", updatedAtMs = 2_000L).shouldBeRight()
            ctx.history.summarizeByRatingKey("ep-54321", TenantScope.AllUsers).shouldBeRight().lastWatchedUsername shouldBe "Uncle Bob"

            // Linked media users belonging to the same Miru account are deduplicated in uniqueUsers
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-shared-person",
                        username = "sharedperson",
                        usernameNormalized = "sharedperson",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.authAccounts
                .replaceLinkedMediaUserIds("acc-shared-person", setOf("u-1", "u-2"), createdAtMs = 2_000L)
                .shouldBeRight()

            val byRatingLinked = ctx.history.summarizeByRatingKey("ep-54321", TenantScope.AllUsers).shouldBeRight()
            byRatingLinked.totalPlays shouldBe 2L
            byRatingLinked.uniqueUsers shouldBe 1

            val seriesLinked = ctx.history.summarizeSeriesByTitle("Breaking Bad", TenantScope.AllUsers).shouldBeRight()
            seriesLinked.totalPlays shouldBe 3L
            seriesLinked.uniqueUsers shouldBe 1

            // Unlinking u-2 immediately separates uniqueUsers again without modifying playback_history
            ctx.authAccounts
                .replaceLinkedMediaUserIds("acc-shared-person", setOf("u-1"), createdAtMs = 3_000L)
                .shouldBeRight()
            ctx.history.summarizeByRatingKey("ep-54321", TenantScope.AllUsers).shouldBeRight().uniqueUsers shouldBe 2
            ctx.history.summarizeSeriesByTitle("Breaking Bad", TenantScope.AllUsers).shouldBeRight().uniqueUsers shouldBe 2
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.mediaRecentPlayTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository summarizeAndListRecent") {
        test("caps leaf plays at limit, respects RBAC/server scope, and matches show/season/album/artist containers") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-other", serverId = "srv-2", username = "charlie")).shouldBeRight()

            for (i in 1..6) {
                ctx.history
                    .insert(
                        sampleHistory(
                            id = "mov-p$i",
                            serverId = "srv-1",
                            userId = if (i % 2 == 0) "u-2" else "u-1",
                            ratingKey = "mov-100",
                            mediaType = "movie",
                            title = "Dune",
                            startedAtMs = 1_000L * i,
                            stoppedAtMs = 2_000L * i,
                        ),
                    ).shouldBeRight()
            }
            ctx.history
                .insert(
                    sampleHistory(
                        id = "mov-srv2",
                        serverId = "srv-2",
                        userId = "u-other",
                        ratingKey = "mov-100",
                        mediaType = "movie",
                        title = "Dune",
                        startedAtMs = 99_000L,
                        stoppedAtMs = 100_000L,
                    ),
                ).shouldBeRight()

            val leafAll =
                ctx.history
                    .summarizeAndListRecent(
                        criteria = MediaPlayMatchCriteria.ExactItem("mov-100"),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                        recentLimit = 5,
                    ).shouldBeRight()
            leafAll.summary.totalPlays shouldBe 6L
            leafAll.recentPlays.map { it.id } shouldBe listOf("mov-p6", "mov-p5", "mov-p4", "mov-p3", "mov-p2")

            val leafScoped =
                ctx.history
                    .summarizeAndListRecent(
                        criteria = MediaPlayMatchCriteria.ExactItem("mov-100"),
                        tenantScope = TenantScope.of("u-1"),
                        serverId = "srv-1",
                        recentLimit = 5,
                    ).shouldBeRight()
            leafScoped.summary.totalPlays shouldBe 3L
            leafScoped.recentPlays.map { it.id } shouldBe listOf("mov-p5", "mov-p3", "mov-p1")

            ctx.history
                .summarizeAndListRecent(
                    criteria = MediaPlayMatchCriteria.ExactItem("mov-100"),
                    tenantScope = TenantScope.Users(emptySet()),
                    serverId = "srv-1",
                ).shouldBeRight() shouldBe MediaPlaySummaryWithRecent.EMPTY

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-s1e1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Andor",
                            grandparentRatingKey = "show-andor",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-s2e1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "One Year Later",
                            parentTitle = "Season 2",
                            grandparentTitle = "Andor",
                            grandparentRatingKey = "show-andor",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            ctx.history
                .insert(
                    sampleHistory(
                        id = "ep-play-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "ep-s1e1",
                        mediaType = "episode",
                        title = "Pilot",
                        parentTitle = "Season 1",
                        grandparentTitle = "Andor",
                        stoppedAtMs = 10_000L,
                    ).let { it.copy(media = it.media.copy(parentIndex = 1, mediaIndex = 1)) },
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "ep-play-removed",
                        serverId = "srv-1",
                        userId = "u-2",
                        ratingKey = "ep-s1e2-deleted",
                        mediaType = "episode",
                        title = "That Would Be Me",
                        parentTitle = "Season 1",
                        grandparentTitle = "Andor",
                        stoppedAtMs = 20_000L,
                    ).let { it.copy(media = it.media.copy(parentIndex = 1, mediaIndex = 2)) },
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "ep-play-s2",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "ep-s2e1",
                        mediaType = "episode",
                        title = "One Year Later",
                        parentTitle = "Season 2",
                        grandparentTitle = "Andor",
                        stoppedAtMs = 30_000L,
                    ).let { it.copy(media = it.media.copy(parentIndex = 2, mediaIndex = 1)) },
                ).shouldBeRight()

            val showResult =
                ctx.history
                    .summarizeAndListRecent(
                        criteria = MediaPlayMatchCriteria.Show(showRatingKey = "show-andor", seriesTitle = "Andor"),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            showResult.summary.totalPlays shouldBe 3L
            showResult.recentPlays.map { it.id } shouldBe listOf("ep-play-s2", "ep-play-removed", "ep-play-1")

            val season1Result =
                ctx.history
                    .summarizeAndListRecent(
                        criteria =
                            MediaPlayMatchCriteria.Season(
                                seasonRatingKey = "season-andor-1",
                                showRatingKey = "show-andor",
                                seriesTitle = "Andor",
                                seasonIndex = 1,
                                seasonTitle = "Season 1",
                            ),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            season1Result.summary.totalPlays shouldBe 2L
            season1Result.recentPlays.map { it.id } shouldBe listOf("ep-play-removed", "ep-play-1")

            val seasonByTitleResult =
                ctx.history
                    .summarizeAndListRecent(
                        criteria =
                            MediaPlayMatchCriteria.Season(
                                seasonRatingKey = "season-andor-2",
                                showRatingKey = "show-andor",
                                seriesTitle = "Andor",
                                seasonIndex = null,
                                seasonTitle = "Season 2",
                            ),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            seasonByTitleResult.summary.totalPlays shouldBe 1L
            seasonByTitleResult.recentPlays.map { it.id } shouldBe listOf("ep-play-s2")

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "trk-1",
                            sectionKey = "sec-music",
                            mediaType = "track",
                            title = "Feather",
                            parentTitle = "Modal Soul",
                            grandparentTitle = "Nujabes",
                            grandparentRatingKey = "artist-nujabes",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "trk-2",
                            sectionKey = "sec-music",
                            mediaType = "track",
                            title = "Aruarian Dance",
                            parentTitle = "Departure",
                            grandparentTitle = "Nujabes",
                            grandparentRatingKey = "artist-nujabes",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            ctx.history
                .insert(
                    sampleHistory(
                        id = "trk-play-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "trk-1",
                        mediaType = "track",
                        title = "Feather",
                        parentTitle = "Modal Soul",
                        grandparentTitle = "Nujabes",
                        stoppedAtMs = 40_000L,
                    ).let { it.copy(media = it.media.copy(mediaIndex = 1)) },
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "trk-play-2",
                        serverId = "srv-1",
                        userId = "u-2",
                        ratingKey = "trk-2",
                        mediaType = "track",
                        title = "Aruarian Dance",
                        parentTitle = "Departure",
                        grandparentTitle = "Nujabes",
                        stoppedAtMs = 50_000L,
                    ).let { it.copy(media = it.media.copy(mediaIndex = 2)) },
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "trk-play-other-artist",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "trk-other",
                        mediaType = "track",
                        title = "Other",
                        parentTitle = "Modal Soul",
                        grandparentTitle = "Someone Else",
                        stoppedAtMs = 60_000L,
                    ).let { it.copy(media = it.media.copy(mediaIndex = 1)) },
                ).shouldBeRight()

            val albumResult =
                ctx.history
                    .summarizeAndListRecent(
                        criteria =
                            MediaPlayMatchCriteria.Album(
                                albumRatingKey = "album-modal-soul",
                                albumTitle = "Modal Soul",
                                artistRatingKey = "artist-nujabes",
                                artistName = "Nujabes",
                            ),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            albumResult.summary.totalPlays shouldBe 1L
            albumResult.recentPlays.map { it.id } shouldBe listOf("trk-play-1")

            val artistResult =
                ctx.history
                    .summarizeAndListRecent(
                        criteria =
                            MediaPlayMatchCriteria.Artist(
                                artistRatingKey = "artist-nujabes",
                                artistName = "Nujabes",
                            ),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            artistResult.summary.totalPlays shouldBe 2L
            artistResult.recentPlays.map { it.id } shouldBe listOf("trk-play-2", "trk-play-1")
        }

        test(
            "buildAlbumPredicate fallback handles compilation artists and summarizeMatching returns null avgCompletionPercent for live_tv",
        ) {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()

            isCompilationArtistName("Various Artists") shouldBe true
            isCompilationArtistName("VA") shouldBe true
            isCompilationArtistName("Kavinsky") shouldBe false

            ctx.history
                .insert(
                    sampleHistory(
                        id = "comp-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "trk-comp-1",
                        mediaType = "track",
                        title = "Nightcall",
                        parentTitle = "Drive OST",
                        grandparentTitle = "Kavinsky",
                        stoppedAtMs = 10_000L,
                    ).copy(completionPercent = 100.0),
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "comp-2",
                        serverId = "srv-1",
                        userId = "u-2",
                        ratingKey = "trk-comp-2",
                        mediaType = "track",
                        title = "A Real Hero",
                        parentTitle = "Drive OST",
                        grandparentTitle = "College",
                        stoppedAtMs = 20_000L,
                    ).copy(completionPercent = 80.0),
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "ltv-sum-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "channel:espn",
                        mediaType = "live_tv",
                        title = "SportsCenter",
                        grandparentTitle = "ESPN HD",
                        stoppedAtMs = 30_000L,
                    ).copy(watchedDurationSec = 1_800, completionPercent = 50.0, isWatched = true),
                ).shouldBeRight()

            val compilationCriteria =
                MediaPlayMatchCriteria.Album(
                    albumRatingKey = "alb-drive",
                    albumTitle = "Drive OST",
                    artistRatingKey = "art-va",
                    artistName = "Various Artists",
                )
            val compSummary =
                ctx.history
                    .summarizeAndListRecent(compilationCriteria, tenantScope = TenantScope.AllUsers, serverId = "srv-1")
                    .shouldBeRight()
            compSummary.summary.totalPlays shouldBe 2L
            compSummary.summary.avgCompletionPercent shouldBe 90.0
            compSummary.recentPlays.map { it.id } shouldBe listOf("comp-2", "comp-1")

            // Exercise ExposedHistoryReadRepository.buildAlbumPredicate directly (the >2,000 dims SQL fallback path)
            val readRepo = ExposedHistoryReadRepository(ctx.handle.readDatabase)
            val fallbackCompPredicate = readRepo.buildAlbumPredicate(compilationCriteria).shouldNotBeNull()
            val fallbackMatchedIds =
                transaction(ctx.handle.readDatabase) {
                    PlaybackHistoryTable
                        .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                        .select(PlaybackHistoryTable.id)
                        .where { fallbackCompPredicate }
                        .map { it[PlaybackHistoryTable.id] }
                        .toSet()
                }
            fallbackMatchedIds shouldBe setOf("comp-1", "comp-2")

            // Non-compilation artist in buildAlbumPredicate still narrows by grandparentTitle
            val singleArtistPredicate =
                readRepo
                    .buildAlbumPredicate(
                        MediaPlayMatchCriteria.Album(
                            albumRatingKey = "alb-drive",
                            albumTitle = "Drive OST",
                            artistRatingKey = "art-kav",
                            artistName = "Kavinsky",
                        ),
                    ).shouldNotBeNull()
            val singleArtistIds =
                transaction(ctx.handle.readDatabase) {
                    PlaybackHistoryTable
                        .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                        .select(PlaybackHistoryTable.id)
                        .where { singleArtistPredicate }
                        .map { it[PlaybackHistoryTable.id] }
                        .toSet()
                }
            singleArtistIds shouldBe setOf("comp-1")

            // Live TV summary returns avgCompletionPercent = null instead of 0.0 (even when row has completionPercent = 50.0)
            val liveSummary =
                ctx.history
                    .summarizeAndListRecent(
                        MediaPlayMatchCriteria.ExactItem("channel:espn"),
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            liveSummary.summary.totalPlays shouldBe 1L
            liveSummary.summary.totalWatchDurationSec shouldBe 1_800L
            liveSummary.summary.avgCompletionPercent.shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.watchTimePlayTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository plays for watch time") {
        test("streams the watch time plays of a user, or of an item by its key, its cached show, or its show's title") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-9", serverId = "srv-2", username = "other")).shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        cachedItem("201", "episode", "2", "Severance", "200"),
                        cachedItem("202", "episode", "2", "Severance", "200"),
                        // Another show with the same title, in another section
                        cachedItem("301", "episode", "3", "Severance", "300"),
                        cachedItem("201", "episode", "8", "Elsewhere", "900", serverId = "srv-2"),
                    ),
                ).shouldBeRight()

            fun episode(
                id: String,
                userId: String,
                ratingKey: String,
                sectionKey: String,
                startedAtMs: Long,
                serverId: String = "srv-1",
            ) = sampleHistory(
                id = id, serverId = serverId, userId = userId, ratingKey = ratingKey, mediaType = "episode",
                grandparentTitle = "Severance", sectionKey = sectionKey, startedAtMs = startedAtMs, stoppedAtMs = startedAtMs + 500L,
            )
            listOf(
                sampleHistory(id = "h-movie", userId = "u-1", ratingKey = "11", startedAtMs = 1_000L, stoppedAtMs = 1_500L),
                episode("h-201", "u-1", "201", "2", startedAtMs = 2_000L),
                episode("h-202", "u-2", "202", "2", startedAtMs = 3_000L),
                // No longer in the library: found by the title of its show
                episode("h-gone", "u-1", "299", "2", startedAtMs = 4_000L),
                episode("h-301", "u-2", "301", "3", startedAtMs = 5_000L),
                episode("h-other", "u-9", "201", "8", startedAtMs = 6_000L, serverId = "srv-2"),
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            suspend fun started(
                userId: String? = null,
                itemRatingKey: String? = null,
                grandparentTitle: String? = null,
                mediaTypes: Set<String>? = null,
            ): List<Long> {
                val rows = mutableListOf<MediaPlayRow>()
                ctx.history
                    .forEachWatchTimePlay("srv-1", userId, itemRatingKey, grandparentTitle, mediaTypes) { rows += it }
                    .shouldBeRight()
                return rows.map { it.startedAtMs }
            }

            started() shouldContainExactlyInAnyOrder listOf(1_000L, 2_000L, 3_000L, 4_000L, 5_000L)
            started(itemRatingKey = "11") shouldContainExactlyInAnyOrder listOf(1_000L)
            started(itemRatingKey = "201") shouldContainExactlyInAnyOrder listOf(2_000L)
            started(itemRatingKey = "200") shouldContainExactlyInAnyOrder listOf(2_000L, 3_000L)
            started(itemRatingKey = "200", grandparentTitle = "Severance") shouldContainExactlyInAnyOrder
                listOf(2_000L, 3_000L, 4_000L, 5_000L)
            started(userId = "u-2") shouldContainExactlyInAnyOrder listOf(3_000L, 5_000L)
            started(userId = "u-2", itemRatingKey = "200") shouldContainExactlyInAnyOrder listOf(3_000L)
            started(mediaTypes = setOf("movie")) shouldContainExactlyInAnyOrder listOf(1_000L)
            started(userId = "u-9") shouldHaveSize 0
            started(itemRatingKey = "404") shouldHaveSize 0

            // Targeted grandparent lookup returns empty for movies and returns same-title siblings for shows
            ctx.library.findGrandparentsForRatingKey("srv-1", "11").shouldBeRight().shouldBeEmpty()
            ctx.library.findGrandparentsForRatingKey("srv-1", "200").shouldBeRight() shouldContainExactlyInAnyOrder
                listOf(
                    GrandparentItemRecord(sectionKey = "2", title = "Severance", ratingKey = "200"),
                    GrandparentItemRecord(sectionKey = "3", title = "Severance", ratingKey = "300"),
                )

            val rows = mutableListOf<MediaPlayRow>()
            ctx.history.forEachWatchTimePlay("srv-1", itemRatingKey = "202") { rows += it }.shouldBeRight()
            rows.single().let { row ->
                row.stoppedAtMs shouldBe 3_500L
                row.watchedDurationSec shouldBe 100
                row.grandparentRatingKey shouldBe "200"
                row.sectionKey shouldBe "2"
            }
        }
    }
}

private fun contractMediaPlay(
    id: String,
    userId: String,
    ratingKey: String,
    mediaType: String,
    title: String,
    startedAtMs: Long,
    stoppedAtMs: Long,
    watchedDurationSec: Int,
    completionPercent: Double,
    decision: String,
): PlaybackHistoryRecord =
    sampleHistory(
        id = id,
        userId = userId,
        ratingKey = ratingKey,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    ).let {
        it.copy(
            media =
                it.media.copy(
                    mediaType = mediaType,
                    title = title,
                    parentTitle = if (mediaType == "episode") "Season 5" else null,
                    grandparentTitle = "Breaking Bad",
                ),
            watchedDurationSec = watchedDurationSec,
            completionPercent = completionPercent,
            streamTech = it.streamTech.copy(streamDecision = decision),
        )
    }

private fun FunSpecRootScope.playbackHistorySortTieTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository sorting ties") {
        test("lists plays that tie on the sorted column newest first, in either direction and whatever their ids") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            listOf("t-a" to 30_000L, "t-c" to 32_000L, "t-b" to 31_000L).forEach { (id, stoppedAtMs) ->
                ctx.history
                    .insert(
                        contractMediaPlay(
                            id = id,
                            userId = "u-1",
                            ratingKey = "m-1",
                            mediaType = "movie",
                            title = "Rewatched",
                            startedAtMs = 25_000L,
                            stoppedAtMs = stoppedAtMs,
                            watchedDurationSec = 600,
                            completionPercent = 100.0,
                            decision = "direct_play",
                        ),
                    ).shouldBeRight()
            }

            for (sortBy in HistorySortField.entries.filter { it != HistorySortField.STOPPED_AT }) {
                for (sortDir in HistorySortDirection.entries) {
                    ctx.history
                        .query(HistoryFilter(sortBy = sortBy, sortDir = sortDir))
                        .shouldBeRight()
                        .items
                        .map { it.id } shouldContainExactly listOf("t-c", "t-b", "t-a")
                }
            }
        }

        test("lists plays that stopped at the same time by id when sorted by when they stopped, and pages through them") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            // Written out of id order, so no tie can fall back to the order the rows were written in
            listOf(
                Triple("p-e", 50_000L, 900),
                Triple("p-b", 40_000L, 600),
                Triple("p-d", 50_000L, 300),
                Triple("p-a", 40_000L, 600),
                Triple("p-c", 30_000L, 600),
            ).forEach { (id, stoppedAtMs, watchedDurationSec) ->
                ctx.history
                    .insert(
                        contractMediaPlay(
                            id = id,
                            userId = "u-1",
                            ratingKey = "m-1",
                            mediaType = "movie",
                            title = "Rewatched",
                            startedAtMs = 25_000L,
                            stoppedAtMs = stoppedAtMs,
                            watchedDurationSec = watchedDurationSec,
                            completionPercent = 100.0,
                            decision = "direct_play",
                        ),
                    ).shouldBeRight()
            }

            suspend fun ids(
                sortBy: HistorySortField,
                sortDir: HistorySortDirection,
                limit: Int = 50,
                offset: Int = 0,
            ): List<String> =
                ctx.history
                    .query(HistoryFilter(sortBy = sortBy, sortDir = sortDir, limit = limit, offset = offset))
                    .shouldBeRight()
                    .items
                    .map { it.id }

            ids(HistorySortField.STOPPED_AT, HistorySortDirection.DESC) shouldContainExactly listOf("p-d", "p-e", "p-a", "p-b", "p-c")
            ids(HistorySortField.STOPPED_AT, HistorySortDirection.ASC) shouldContainExactly listOf("p-c", "p-a", "p-b", "p-d", "p-e")
            ids(HistorySortField.STOPPED_AT, HistorySortDirection.DESC, limit = 2, offset = 1) shouldContainExactly listOf("p-e", "p-a")
            ids(HistorySortField.STOPPED_AT, HistorySortDirection.ASC, limit = 2, offset = 2) shouldContainExactly listOf("p-b", "p-d")
            // Other sorts still list their ties newest first, then by id
            ids(HistorySortField.WATCHED_DURATION, HistorySortDirection.DESC) shouldContainExactly
                listOf("p-e", "p-a", "p-b", "p-c", "p-d")
            ids(HistorySortField.WATCHED_DURATION, HistorySortDirection.ASC) shouldContainExactly
                listOf("p-d", "p-a", "p-b", "p-c", "p-e")
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.playbackHistorySortAndStatsTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository sorting and stats") {
        test("supports userIds filtering, all sortBy/sortDir combinations, date ranges, empty datasets, and listForStats") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-3", serverId = "srv-1", externalUserId = "3", username = "carol")).shouldBeRight()

            // Empty dataset behavior
            val emptyQuery = ctx.history.query(HistoryFilter()).shouldBeRight()
            emptyQuery.totalCount shouldBe 0L
            emptyQuery.items.shouldBeEmpty()
            ctx.history.listForStats().shouldBeRight().shouldBeEmpty()

            seedSortAndStatsRecords(ctx)

            // userIds empty set returns empty immediately
            val emptyUsersPage = ctx.history.query(HistoryFilter(userIds = emptySet())).shouldBeRight()
            emptyUsersPage.totalCount shouldBe 0L
            emptyUsersPage.items.shouldBeEmpty()
            ctx.history.listForStats(userIds = emptySet()).shouldBeRight().shouldBeEmpty()

            // userIds non-empty filters properly
            val scopedPage = ctx.history.query(HistoryFilter(userIds = setOf("u-1", "u-3"))).shouldBeRight()
            scopedPage.totalCount shouldBe 2L
            scopedPage.items.map { it.id } shouldContainExactly listOf("h-3", "h-1")

            // All sortBy / sortDir combinations
            val expectedOrders =
                listOf(
                    HistorySortField.STOPPED_AT to HistorySortDirection.ASC to listOf("h-1", "h-3", "h-2"),
                    HistorySortField.STOPPED_AT to HistorySortDirection.DESC to listOf("h-2", "h-3", "h-1"),
                    HistorySortField.STARTED_AT to HistorySortDirection.ASC to listOf("h-2", "h-1", "h-3"),
                    HistorySortField.STARTED_AT to HistorySortDirection.DESC to listOf("h-3", "h-1", "h-2"),
                    HistorySortField.WATCHED_DURATION to HistorySortDirection.ASC to listOf("h-3", "h-1", "h-2"),
                    HistorySortField.WATCHED_DURATION to HistorySortDirection.DESC to listOf("h-2", "h-1", "h-3"),
                    HistorySortField.COMPLETION_PERCENT to HistorySortDirection.ASC to listOf("h-2", "h-3", "h-1"),
                    HistorySortField.COMPLETION_PERCENT to HistorySortDirection.DESC to listOf("h-1", "h-3", "h-2"),
                    HistorySortField.TITLE to HistorySortDirection.ASC to listOf("h-2", "h-3", "h-1"),
                    HistorySortField.TITLE to HistorySortDirection.DESC to listOf("h-1", "h-3", "h-2"),
                )
            for ((sortSpec, expectedIds) in expectedOrders) {
                val (sortBy, sortDir) = sortSpec
                val page = ctx.history.query(HistoryFilter(sortBy = sortBy, sortDir = sortDir)).shouldBeRight()
                page.items.map { it.id } shouldContainExactly expectedIds
            }

            // Date range filtering
            val rangedPage = ctx.history.query(HistoryFilter(fromMs = 12_000L, toMs = 18_000L)).shouldBeRight()
            rangedPage.totalCount shouldBe 1L
            rangedPage.items.map { it.id } shouldContainExactly listOf("h-3")

            // listForStats filters & projection
            val allStats = ctx.history.listForStats(serverId = "srv-1").shouldBeRight()
            allStats.map { it.ratingKey } shouldContainExactly listOf("m-1", "e-1", "m-2")
            allStats.first().thumbPath shouldBe "/library/metadata/m-1/thumb"
            allStats.last().hwTranscode shouldBe true
            allStats.last().playerPlatform shouldBe "iOS"

            val filteredStats =
                ctx.history
                    .listForStats(
                        serverId = "srv-1",
                        userIds = setOf("u-2", "u-3"),
                        fromMs = 15_000L,
                        toMs = 19_000L,
                    ).shouldBeRight()
            filteredStats.map { it.ratingKey } shouldContainExactly listOf("e-1")

            // Streaming stats projections match listForStats and skip empty userIds
            val overviewKeys = mutableListOf<String>()
            ctx.history.forEachOverviewStatsRow(serverId = "srv-1") { overviewKeys += it.ratingKey }.shouldBeRight()
            overviewKeys shouldContainExactly listOf("m-1", "e-1", "m-2")

            val clientPlatforms = mutableListOf<String?>()
            ctx.history.forEachClientStatsRow(serverId = "srv-1") { clientPlatforms += it.playerPlatform }.shouldBeRight()
            clientPlatforms.toSet() shouldBe allStats.map { it.playerPlatform }.toSet()

            val heatmapSamples = mutableListOf<Pair<Long, Int>>()
            ctx.history.forEachHeatmapSample(serverId = "srv-1") { ts, dur -> heatmapSamples += ts to dur }.shouldBeRight()
            heatmapSamples.toSet() shouldBe allStats.map { it.stoppedAtMs to it.watchedDurationSec }.toSet()

            var emptyCallbackCalls = 0
            ctx.history.forEachStatsRow(userIds = emptySet()) { emptyCallbackCalls++ }.shouldBeRight()
            ctx.history.forEachOverviewStatsRow(userIds = emptySet()) { emptyCallbackCalls++ }.shouldBeRight()
            ctx.history.forEachClientStatsRow(userIds = emptySet()) { emptyCallbackCalls++ }.shouldBeRight()
            ctx.history.forEachHeatmapSample(userIds = emptySet()) { _, _ -> emptyCallbackCalls++ }.shouldBeRight()
            emptyCallbackCalls shouldBe 0
        }

        test("sorts titles as displayed: episodes under their show, in season and episode order") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            suspend fun insert(
                id: String,
                title: String,
                show: String? = null,
                season: Int? = null,
                episode: Int? = null,
            ) {
                val record = sampleHistory(id = id, userId = "u-1", ratingKey = id, startedAtMs = 1_000L, stoppedAtMs = 2_000L)
                ctx.history
                    .insert(
                        record.copy(
                            media =
                                record.media.copy(
                                    mediaType = if (show != null) "episode" else "movie",
                                    title = title,
                                    grandparentTitle = show,
                                    parentIndex = season,
                                    mediaIndex = episode,
                                ),
                        ),
                    ).shouldBeRight()
            }
            insert(id = "toy", title = "Toy Story")
            insert(id = "sev-1-10", title = "Aardvark", show = "Severance", season = 1, episode = 10)
            insert(id = "rocky", title = "rocky")
            insert(id = "sev-2-1", title = "Hello", show = "Severance", season = 2, episode = 1)
            insert(id = "sev-1-2", title = "Zebra", show = "Severance", season = 1, episode = 2)
            // Same name as the show
            insert(id = "sev-movie", title = "Severance")

            val ascending = listOf("rocky", "sev-movie", "sev-1-2", "sev-1-10", "sev-2-1", "toy")
            val filter = HistoryFilter(sortBy = HistorySortField.TITLE, sortDir = HistorySortDirection.ASC)
            ctx.history.query(filter).shouldBeRight().items.map { it.id } shouldContainExactly ascending
            ctx.history
                .query(filter.copy(sortDir = HistorySortDirection.DESC))
                .shouldBeRight()
                .items
                .map { it.id } shouldContainExactly ascending.reversed()
        }

        test("filters audio_transcode streamDecision exclusively to transcoded music tracks") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            listOf(
                sampleHistory(
                    id = "h-trk-at",
                    userId = "u-1",
                    ratingKey = "t-1",
                    mediaType = "track",
                    streamDecision = "transcode",
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            audioDecision = "transcode",
                            audioCodec = "flac",
                            transcodeAudioCodec = "aac",
                        ),
                ),
                sampleHistory(
                    id = "h-trk-dp",
                    userId = "u-1",
                    ratingKey = "t-2",
                    mediaType = "track",
                    streamDecision = "direct_play",
                    startedAtMs = 3_000L,
                    stoppedAtMs = 4_000L,
                ),
                sampleHistory(
                    id = "h-mov-tx",
                    userId = "u-1",
                    ratingKey = "m-1",
                    mediaType = "movie",
                    streamDecision = "transcode",
                    startedAtMs = 5_000L,
                    stoppedAtMs = 6_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "transcode",
                        ),
                ),
                sampleHistory(
                    id = "h-mov-ds",
                    userId = "u-1",
                    ratingKey = "m-2",
                    mediaType = "movie",
                    streamDecision = "transcode",
                    startedAtMs = 7_000L,
                    stoppedAtMs = 8_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "copy",
                            audioDecision = "transcode",
                        ),
                ),
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            ctx.history.query(HistoryFilter(streamDecision = "audio_transcode")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-trk-at")
            ctx.history.query(HistoryFilter(streamDecision = "transcode")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-mov-tx", "h-trk-at")
            ctx.history.query(HistoryFilter(streamDecision = "direct_stream")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-mov-ds")
        }

        test("filters hw_transcode and sw_transcode exclusively to matching video transcodes") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            listOf(
                sampleHistory(
                    id = "h-hw-video",
                    userId = "u-1",
                    ratingKey = "m-1",
                    mediaType = "movie",
                    streamDecision = "transcode",
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            hwTranscode = true,
                        ),
                ),
                sampleHistory(
                    id = "h-sw-video",
                    userId = "u-1",
                    ratingKey = "m-2",
                    mediaType = "movie",
                    streamDecision = "transcode",
                    startedAtMs = 3_000L,
                    stoppedAtMs = 4_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "transcode",
                            hwTranscode = false,
                        ),
                ),
                sampleHistory(
                    id = "h-legacy-sw",
                    userId = "u-1",
                    ratingKey = "m-3",
                    mediaType = "episode",
                    streamDecision = "transcode",
                    startedAtMs = 5_000L,
                    stoppedAtMs = 6_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            hwTranscode = false,
                        ),
                ),
                sampleHistory(
                    id = "h-audio-only-copy",
                    userId = "u-1",
                    ratingKey = "m-4",
                    mediaType = "movie",
                    streamDecision = "transcode",
                    startedAtMs = 7_000L,
                    stoppedAtMs = 8_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "copy",
                            audioDecision = "transcode",
                            hwTranscode = true,
                        ),
                ),
                sampleHistory(
                    id = "h-track-at",
                    userId = "u-1",
                    ratingKey = "t-1",
                    mediaType = "track",
                    streamDecision = "transcode",
                    startedAtMs = 9_000L,
                    stoppedAtMs = 10_000L,
                ).copy(
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            audioDecision = "transcode",
                            hwTranscode = false,
                        ),
                ),
                sampleHistory(
                    id = "h-direct-play",
                    userId = "u-1",
                    ratingKey = "m-5",
                    mediaType = "movie",
                    streamDecision = "direct_play",
                    startedAtMs = 11_000L,
                    stoppedAtMs = 12_000L,
                ),
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            ctx.history.query(HistoryFilter(streamDecision = "hw_transcode")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-hw-video")
            ctx.history.query(HistoryFilter(streamDecision = "sw_transcode")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-legacy-sw", "h-sw-video")
            ctx.history
                .query(HistoryFilter(streamDecisions = setOf("hw_transcode", "sw_transcode")))
                .shouldBeRight()
                .items
                .map { it.id } shouldContainExactly listOf("h-legacy-sw", "h-sw-video", "h-hw-video")
            ctx.history.query(HistoryFilter(streamDecision = "transcode")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-track-at", "h-legacy-sw", "h-sw-video", "h-hw-video")

            // Verify SQL fallback predicate matches HistoryDimensionStore identically
            val readRepo = ExposedHistoryReadRepository(ctx.handle)
            val sqlJoin =
                PlaybackHistoryTable.join(
                    HistoryStreamProfileDimTable,
                    JoinType.INNER,
                    onColumn = PlaybackHistoryTable.streamProfileDimId,
                    otherColumn = HistoryStreamProfileDimTable.id,
                )
            val sqlHwIds =
                ctx.handle.readDatabase
                    .exposedReadQuery("test_sql_hw_transcode") {
                        sqlJoin
                            .select(PlaybackHistoryTable.id)
                            .where { readRepo.buildStreamDecisionCondition("hw_transcode") }
                            .map { it[PlaybackHistoryTable.id] }
                    }.shouldBeRight()
            val sqlSwIds =
                ctx.handle.readDatabase
                    .exposedReadQuery("test_sql_sw_transcode") {
                        sqlJoin
                            .select(PlaybackHistoryTable.id)
                            .where { readRepo.buildStreamDecisionCondition("sw_transcode") }
                            .map { it[PlaybackHistoryTable.id] }
                    }.shouldBeRight()
            sqlHwIds shouldContainExactlyInAnyOrder listOf("h-hw-video")
            sqlSwIds shouldContainExactlyInAnyOrder listOf("h-legacy-sw", "h-sw-video")
        }

        test("paginates history via keyset cursor in DESC and ASC order with tie-breaking") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            val records =
                listOf(
                    sampleHistory(id = "h-old", userId = "u-1", ratingKey = "m-1", startedAtMs = 500L, stoppedAtMs = 1_000L),
                    sampleHistory(id = "h-tie-c", userId = "u-1", ratingKey = "m-2", startedAtMs = 1_500L, stoppedAtMs = 5_000L),
                    sampleHistory(id = "h-tie-a", userId = "u-1", ratingKey = "m-3", startedAtMs = 1_500L, stoppedAtMs = 5_000L),
                    sampleHistory(id = "h-tie-b", userId = "u-1", ratingKey = "m-4", startedAtMs = 1_500L, stoppedAtMs = 5_000L),
                    sampleHistory(id = "h-mid", userId = "u-1", ratingKey = "m-5", startedAtMs = 5_500L, stoppedAtMs = 6_000L),
                    sampleHistory(id = "h-new", userId = "u-1", ratingKey = "m-6", startedAtMs = 8_500L, stoppedAtMs = 9_000L),
                )
            records.forEach { ctx.history.insert(it).shouldBeRight() }

            val descIds = mutableListOf<String>()
            var descCursor: HistoryCursor? = null
            var descPages = 0
            do {
                val page =
                    ctx.history
                        .query(
                            HistoryFilter(
                                sortBy = HistorySortField.STOPPED_AT,
                                sortDir = HistorySortDirection.DESC,
                                limit = 2,
                                cursor = descCursor,
                            ),
                        ).shouldBeRight()
                page.totalCount shouldBe 6L
                descIds += page.items.map { it.id }
                descCursor = page.nextCursor
                descPages++
            } while (descCursor != null)
            descPages shouldBe 3
            descIds shouldContainExactly listOf("h-new", "h-mid", "h-tie-a", "h-tie-b", "h-tie-c", "h-old")

            val ascIds = mutableListOf<String>()
            var ascCursor: HistoryCursor? = null
            do {
                val page =
                    ctx.history
                        .query(
                            HistoryFilter(
                                sortBy = HistorySortField.STOPPED_AT,
                                sortDir = HistorySortDirection.ASC,
                                limit = 2,
                                cursor = ascCursor,
                                includeTotal = false,
                            ),
                        ).shouldBeRight()
                page.totalCount shouldBe 0L
                ascIds += page.items.map { it.id }
                ascCursor = page.nextCursor
            } while (ascCursor != null)
            ascIds shouldContainExactly listOf("h-old", "h-tie-a", "h-tie-b", "h-tie-c", "h-mid", "h-new")

            val titlePage =
                ctx.history
                    .query(HistoryFilter(sortBy = HistorySortField.TITLE, limit = 2))
                    .shouldBeRight()
            titlePage.nextCursor.shouldBeNull()

            // Codec validation & round-trip (including IDs with colons)
            val colonCursor = HistoryCursor(stoppedAtMs = 123_456_789L, id = "srv:play:42")
            HistoryCursor.decode(colonCursor.encode()) shouldBe colonCursor
            HistoryCursor.decode("").shouldBeNull()
            HistoryCursor.decode("not valid base64!!!").shouldBeNull()
            HistoryCursor.decode("djI6MTAwOmE").shouldBeNull() // v2:100:a
            HistoryCursor.decode("djE6bm90YW51bTph").shouldBeNull() // v1:notanum:a
            HistoryCursor.decode("djE6MTAwOg").shouldBeNull() // v1:100:
            HistoryCursor.decode("a".repeat(600)).shouldBeNull()
        }

        test("accelerates substring search across title, parent_title, and grandparent_title and stays synced on cascade delete") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2", username = "bob")).shouldBeRight()

            val plays =
                listOf(
                    sampleHistory(
                        id = "h-interstellar",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "m-1",
                        title = "Interstellar",
                        startedAtMs = 1_000L,
                        stoppedAtMs = 2_000L,
                    ),
                    sampleHistory(
                        id = "h-shield",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "e-1",
                        mediaType = "episode",
                        title = "100% \"Quoted\" _Test_",
                        parentTitle = "Season 2",
                        grandparentTitle = "Agents of S.H.I.E.L.D.",
                        startedAtMs = 2_000L,
                        stoppedAtMs = 3_000L,
                    ),
                    sampleHistory(
                        id = "h-up",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "m-2",
                        title = "Up",
                        startedAtMs = 3_000L,
                        stoppedAtMs = 4_000L,
                    ),
                    sampleHistory(
                        id = "h-cross",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "e-2",
                        mediaType = "episode",
                        title = "Alpha",
                        parentTitle = "Beta",
                        grandparentTitle = "Gamma",
                        startedAtMs = 4_000L,
                        stoppedAtMs = 5_000L,
                    ),
                    sampleHistory(
                        id = "h-srv2",
                        serverId = "srv-2",
                        userId = "u-2",
                        ratingKey = "m-9",
                        title = "Interstellar Bonus",
                        startedAtMs = 5_000L,
                        stoppedAtMs = 6_000L,
                    ),
                )
            plays.forEach { ctx.history.insert(it).shouldBeRight() }

            ctx.history.query(HistoryFilter(q = "stellar")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-srv2", "h-interstellar")
            ctx.history.query(HistoryFilter(q = "stellar", serverId = "srv-1")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-interstellar")
            ctx.history.query(HistoryFilter(q = "s.h.i.e.l.d.")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-shield")
            ctx.history.query(HistoryFilter(q = "100%")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-shield")
            ctx.history.query(HistoryFilter(q = "\"quoted\"")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-shield")
            ctx.history.query(HistoryFilter(q = "_test_")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-shield")
            ctx.history.query(HistoryFilter(q = "season 2")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-shield")
            // < 3 code-point query falls back cleanly to LIKE
            ctx.history.query(HistoryFilter(q = "up")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-up")
            // Does not falsely match across separate columns
            ctx.history.query(HistoryFilter(q = "alpha beta")).shouldBeRight().items shouldHaveSize 0

            // Rollup-backed counts match unfiltered, server-scoped, and user-scoped totals
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 5L
            ctx.history.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(userId = "u-1")).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(userIds = setOf("u-1", "u-2"))).shouldBeRight().totalCount shouldBe 5L
            ctx.history.query(HistoryFilter(serverId = "srv-1", userIds = setOf("u-1", "u-2"))).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(userId = "u-1", userIds = setOf("u-1", "u-2"))).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(userId = "u-1", userIds = setOf("u-2"))).shouldBeRight().totalCount shouldBe 0L

            // Deleting srv-2 cascades cleanly through history_media_dim -> FTS5 and updates stats_rollup_state
            ctx.servers.delete("srv-2").shouldBeRight() shouldBe true
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(q = "stellar")).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("h-interstellar")
            if (ctx.handle.dialect == DatabaseDialect.SQLITE) {
                ctx.handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("INSERT INTO history_media_dim_fts(history_media_dim_fts) VALUES ('integrity-check')")
                    }
                }
            }

            // Drifted stats_rollup_state falls back cleanly to exact COUNT(*)
            ctx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("UPDATE stats_rollup_state SET history_row_count = 99999, history_max_stopped_at_ms = 1")
                }
            }
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 4L
            ctx.history.query(HistoryFilter(serverId = "srv-1")).shouldBeRight().totalCount shouldBe 4L
            ctx.history.reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe true
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 4L
        }

        test("reconciles stats rollups in bounded resumable chunks with live writes and server deletes mid-rebuild") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2", username = "bob")).shouldBeRight()

            val baseMs = Instant.parse("2025-06-01T12:00:00Z").toEpochMilli()
            val seeded =
                (1..12).map { i ->
                    val onSrv2 = i % 4 == 0
                    val stoppedAt = if (i in 5..7) baseMs + 50_000L else baseMs + i.toLong() * 10_000L
                    sampleHistory(
                        id = "h-chunk-${i.toString().padStart(2, '0')}",
                        serverId = if (onSrv2) "srv-2" else "srv-1",
                        userId = if (onSrv2) "u-2" else "u-1",
                        ratingKey = "m-$i",
                        title = "Chunk Movie $i",
                        startedAtMs = stoppedAt - 1_000L,
                        stoppedAtMs = stoppedAt,
                    ).copy(watchedDurationSec = 100 + i * 10, completionPercent = 80.0 + (i % 10))
                }
            seeded.forEach { ctx.history.insert(it).shouldBeRight() }

            // 1. Full chunked rebuild on exact multiple of chunkSize (12 / 4 -> 3 data chunks + 1 finalizing chunk)
            ctx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
            }
            val fullSummary =
                ctx.history
                    .reconcileStatsRollupsChunked(nowMs = baseMs + 500_000L, chunkSize = 4, interChunkDelayMs = 1L)
                    .shouldBeRight()
            fullSummary.rebuilt shouldBe true
            fullSummary.resumed shouldBe false
            fullSummary.chunksProcessed shouldBe 4
            fullSummary.rowsProcessed shouldBe 12L
            ctx.history.reconcileStatsRollupsChunked(chunkSize = 4).shouldBeRight().rebuilt shouldBe false

            // 2. Simulate crash after chunk 1, execute live writes above and below cursor, then resume cleanly
            ctx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
            }
            org.jetbrains.exposed.v1.jdbc.transactions.transaction(ctx.handle.database) {
                beginOrResumeRollupRebuildInTransaction(baseMs + 600_000L) shouldBe RebuildStartAction.StartedFresh
            }
            org.jetbrains.exposed.v1.jdbc.transactions.transaction(ctx.handle.database) {
                processRollupRebuildChunkInTransaction(chunkSize = 4, nowMs = baseMs + 600_000L) shouldBe
                    RebuildChunkOutcome.MoreChunks(rowsProcessed = 4L)
            }

            // Mid-rebuild history count falls back to exact COUNT(*)
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 12L

            // Live insert ABOVE DESC cursor (newer play) + historical insert BELOW DESC cursor (older play)
            val liveAbove =
                sampleHistory(
                    id = "h-live-above",
                    serverId = "srv-1",
                    userId = "u-1",
                    ratingKey = "m-live",
                    title = "Live Above Cursor",
                    startedAtMs = baseMs + 900_000L,
                    stoppedAtMs = baseMs + 901_000L,
                ).copy(watchedDurationSec = 450, completionPercent = 95.0)
            val histBelow =
                sampleHistory(
                    id = "h-hist-below",
                    serverId = "srv-1",
                    userId = "u-1",
                    ratingKey = "m-old",
                    title = "Hist Below Cursor",
                    startedAtMs = baseMs - 900_000L,
                    stoppedAtMs = baseMs - 899_000L,
                ).copy(watchedDurationSec = 220, completionPercent = 60.0)
            ctx.history.insert(liveAbove).shouldBeRight()
            ctx.history.insert(histBelow).shouldBeRight()

            // Live merge ABOVE cursor and merge BELOW cursor
            val mergedAbove = liveAbove.copy(watchedDurationSec = 500, stoppedAtMs = baseMs + 905_000L, completionPercent = 100.0)
            val mergedBelow = histBelow.copy(watchedDurationSec = 260, completionPercent = 70.0)
            ctx.history.updateMergedSession(mergedAbove).shouldBeRight() shouldBe true
            ctx.history.updateMergedSession(mergedBelow).shouldBeRight() shouldBe true

            // Resume from checkpoint -> finishes remaining chunks without restarting from scratch
            val resumedSummary =
                ctx.history
                    .reconcileStatsRollupsChunked(nowMs = baseMs + 910_000L, chunkSize = 4)
                    .shouldBeRight()
            resumedSummary.rebuilt shouldBe true
            resumedSummary.resumed shouldBe true
            resumedSummary.rowsProcessed shouldBe 14L
            ctx.history.reconcileStatsRollupsChunked(chunkSize = 4).shouldBeRight().rebuilt shouldBe false

            val expectedTotalWatched =
                seeded.sumOf { it.watchedDurationSec.toLong() } +
                    mergedAbove.watchedDurationSec.toLong() +
                    mergedBelow.watchedDurationSec.toLong()
            val dailyStats = ctx.history.aggregateDailyPlaybackStats().shouldBeRight()
            dailyStats.decisions.sumOf { it.playCount } shouldBe 14L
            dailyStats.decisions.sumOf { it.watchDurationSec } shouldBe expectedTotalWatched
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 14L

            // 3. Server deletion mid-rebuild invalidates checkpoint and triggers clean restart
            ctx.handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
            }
            org.jetbrains.exposed.v1.jdbc.transactions.transaction(ctx.handle.database) {
                beginOrResumeRollupRebuildInTransaction(baseMs + 920_000L) shouldBe RebuildStartAction.StartedFresh
            }
            org.jetbrains.exposed.v1.jdbc.transactions.transaction(ctx.handle.database) {
                processRollupRebuildChunkInTransaction(chunkSize = 4, nowMs = baseMs + 920_000L) shouldBe
                    RebuildChunkOutcome.MoreChunks(rowsProcessed = 4L)
            }
            ctx.servers.delete("srv-2").shouldBeRight() shouldBe true

            val afterDeleteSummary =
                ctx.history
                    .reconcileStatsRollupsChunked(nowMs = baseMs + 930_000L, chunkSize = 4)
                    .shouldBeRight()
            afterDeleteSummary.rebuilt shouldBe true
            afterDeleteSummary.resumed shouldBe false
            afterDeleteSummary.rowsProcessed shouldBe 11L
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 11L

            // 4. Concurrent inserts across separate connections never lose stats_rollup_state increments
            coroutineScope {
                (1..16)
                    .map { idx ->
                        async(Dispatchers.IO) {
                            val stoppedAt = baseMs + 2_000_000L + idx.toLong() * 1_000L
                            ctx.history
                                .insert(
                                    sampleHistory(
                                        id = "h-conc-rollup-$idx",
                                        serverId = "srv-1",
                                        userId = "u-1",
                                        ratingKey = "m-conc-$idx",
                                        title = "Concurrent Rollup $idx",
                                        startedAtMs = stoppedAt - 1_000L,
                                        stoppedAtMs = stoppedAt,
                                    ).copy(watchedDurationSec = 100),
                                ).shouldBeRight()
                        }
                    }.awaitAll()
            }
            ctx.history.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 27L
            ctx.history.reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe false
        }
    }
}

private suspend fun seedSortAndStatsRecords(ctx: ContractContext) {
    val h1 =
        sampleHistory(
            id = "h-1",
            userId = "u-1",
            ratingKey = "m-1",
            title = "Zeta Movie",
            mediaType = "movie",
            sectionKey = "sec-movies",
            streamDecision = "direct_play",
            hwTranscode = false,
            startedAtMs = 5_000L,
            stoppedAtMs = 10_000L,
        ).copy(
            watchedDurationSec = 300,
            completionPercent = 90.0,
            media =
                MediaMetadataRecord(
                    ratingKey = "m-1",
                    mediaType = "movie",
                    title = "Zeta Movie",
                    thumbPath = "/library/metadata/m-1/thumb",
                    librarySectionKey = "sec-movies",
                    durationMs = 100_000L,
                ),
            player = PlayerRecord(playerPlatform = "Web", playerProduct = "Plex Web"),
        )
    val h2 =
        sampleHistory(
            id = "h-2",
            userId = "u-2",
            ratingKey = "m-2",
            title = "alpha Movie",
            mediaType = "movie",
            sectionKey = "sec-movies",
            streamDecision = "transcode",
            hwTranscode = true,
            startedAtMs = 2_000L,
            stoppedAtMs = 20_000L,
        ).copy(
            watchedDurationSec = 600,
            completionPercent = 40.0,
            player = PlayerRecord(playerPlatform = "iOS", playerProduct = "Plex for iOS"),
        )
    val h3 =
        sampleHistory(
            id = "h-3",
            userId = "u-3",
            ratingKey = "e-1",
            title = "Beta Episode",
            grandparentTitle = "Show B",
            mediaType = "episode",
            sectionKey = "sec-tv",
            streamDecision = "direct_stream",
            hwTranscode = false,
            startedAtMs = 8_000L,
            stoppedAtMs = 15_000L,
        ).copy(
            watchedDurationSec = 150,
            completionPercent = 75.0,
            player = PlayerRecord(playerPlatform = "Android", playerProduct = "Plex for Android"),
        )
    ctx.history.insert(h1).shouldBeRight()
    ctx.history.insert(h2).shouldBeRight()
    ctx.history.insert(h3).shouldBeRight()
}
private fun FunSpecRootScope.libraryTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository") {
        test("upserts sections with 64-bit sizes, orders snapshots descending, and upserts/prunes cached items") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()

            val movies =
                LibrarySectionRecord(
                    serverId = "srv-1",
                    sectionKey = "sec-1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 120,
                    childCount = 120,
                    leafCount = 120,
                    totalSizeBytes = 12_000_000_000L,
                    totalDurationMs = 720_000_000L,
                    lastSyncedAtMs = 10_000L,
                    updatedAtMs = 10_000L,
                )
            ctx.library.upsertSection(movies).shouldBeRight()
            ctx.library.upsertSection(movies.copy(itemCount = 125, updatedAtMs = 11_000L)).shouldBeRight()

            val sections = ctx.library.findSectionsByServer("srv-1").shouldBeRight()
            sections shouldHaveSize 1
            sections.first().itemCount shouldBe 125
            sections.first().totalSizeBytes shouldBe 12_000_000_000L

            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            val sec2OnSrv2 =
                movies.copy(
                    serverId = "srv-2",
                    sectionKey = "sec-1",
                    title = "Movies 2",
                    itemCount = 50,
                    updatedAtMs = 12_000L,
                )
            ctx.library.upsertSection(sec2OnSrv2).shouldBeRight()

            ctx.library.findSection("srv-1", "sec-1").shouldBeRight()?.itemCount shouldBe 125
            ctx.library.findSection("srv-1", "missing").shouldBeRight().shouldBeNull()
            ctx.library.findSectionsByKey("sec-1").shouldBeRight().map { it.serverId } shouldContainExactly listOf("srv-1", "srv-2")
            ctx.library.findSectionsByKey("missing").shouldBeRight() shouldHaveSize 0
            ctx.library.findAllSections().shouldBeRight().map { it.serverId to it.sectionKey } shouldContainExactly
                listOf("srv-1" to "sec-1", "srv-2" to "sec-1")

            val snap1 = sampleSnapshot(id = "sn-1", sectionKey = "sec-1", capturedAtMs = 1_000L, itemCount = 100)
            val snap2 = sampleSnapshot(id = "sn-2", sectionKey = "sec-1", capturedAtMs = 3_000L, itemCount = 125)
            val snap3 = sampleSnapshot(id = "sn-3", sectionKey = "sec-1", capturedAtMs = 2_000L, itemCount = 110)
            ctx.library.insertSnapshot(snap1).shouldBeRight()
            ctx.library.insertSnapshot(snap2).shouldBeRight()
            ctx.library.insertSnapshot(snap3).shouldBeRight()

            ctx.library.findSnapshots("srv-1", "sec-1", limit = 2).shouldBeRight() shouldContainExactly listOf(snap2, snap3)
            ctx.library.findSnapshots("srv-1", "sec-1", fromMs = 1_500L, toMs = 2_500L).shouldBeRight() shouldContainExactly listOf(snap3)

            // All three snapshots are from one day: +10 then +15 after the baseline
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 10).shouldBeRight() shouldContainExactly
                listOf(LibraryGrowthDayRecord(epochDay = 0L, added = 25L, removed = 0L, sizeDeltaBytes = 0L))

            val items =
                (1..5).map { idx ->
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "item-$idx",
                        sectionKey = if (idx <= 3) "sec-1" else "sec-2",
                        mediaType = "movie",
                        title = "Movie $idx",
                        year = 2020 + idx,
                        durationMs = 5_400_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L, videoResolution = "4k", videoCodec = "hevc"),
                        addedAtMs = idx * 1_000L,
                        updatedAtMs = idx * 1_000L,
                    )
                }
            ctx.library.upsertMediaItems(items).shouldBeRight() shouldBe 5
            ctx.library
                .upsertMediaItems(
                    listOf(
                        items[1].copy(title = "Movie 2 Draft", updatedAtMs = 8_000L),
                        items[1].copy(title = "Movie 2 Remastered", updatedAtMs = 9_999L),
                    ),
                ).shouldBeRight() shouldBe 2
            ctx.library.findRecentlyAdded("srv-1", sectionKey = "sec-1", limit = 2).shouldBeRight()
                .map { it.ratingKey } shouldContainExactly listOf("item-3", "item-2")

            ctx.library.deleteItemsNotIn("srv-1", "sec-1", setOf("item-2")).shouldBeRight() shouldBe 2
            val remainingSec1 = ctx.library.findRecentlyAdded("srv-1", sectionKey = "sec-1").shouldBeRight()
            remainingSec1.map { it.ratingKey to it.title } shouldContainExactly listOf("item-2" to "Movie 2 Remastered")
            ctx.library.findRecentlyAdded("srv-1", sectionKey = "sec-2").shouldBeRight() shouldHaveSize 2

            ctx.library.deleteItemsNotIn("srv-1", "sec-1", emptySet()).shouldBeRight() shouldBe 1
            ctx.library.findRecentlyAdded("srv-1", sectionKey = "sec-1").shouldBeRight() shouldHaveSize 0
        }
    }
}

private fun FunSpecRootScope.libraryIncrementalHelperTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository incremental helpers") {
        test("findExistingRatingKeys and summarizeCachedSectionMedia scope accurately and handle chunked lookups") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()

            ctx.library.findExistingRatingKeys("srv-1", "sec-1", emptySet()).shouldBeRight().shouldBeEmpty()
            ctx.library.summarizeCachedSectionMedia("srv-1", "sec-1").shouldBeRight() shouldBe (0L to 0L)

            val records =
                listOf(
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "k-1",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "M1",
                        durationMs = 100_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 1_500_000_000L),
                        addedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "k-2",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "M2",
                        durationMs = 200_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 2_500_000_000L),
                        addedAtMs = 2_000L,
                        updatedAtMs = 2_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "k-null",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "M3",
                        durationMs = null,
                        tech = MediaItemTechRecord(fileSizeBytes = null),
                        addedAtMs = 3_000L,
                        updatedAtMs = 3_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "k-other-sec",
                        sectionKey = "sec-2",
                        mediaType = "movie",
                        title = "Other Section",
                        durationMs = 999_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 9_999_000_000L),
                        addedAtMs = 4_000L,
                        updatedAtMs = 4_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-2",
                        ratingKey = "k-1",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "Other Server",
                        durationMs = 888_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 8_888_000_000L),
                        addedAtMs = 5_000L,
                        updatedAtMs = 5_000L,
                    ),
                )
            ctx.library.upsertMediaItems(records).shouldBeRight() shouldBe 5

            ctx.library
                .findExistingRatingKeys("srv-1", "sec-1", setOf("k-1", "k-2", "k-other-sec", "missing"))
                .shouldBeRight() shouldBe setOf("k-1", "k-2")

            // Chunked lookup spanning > 500 keys
            val largeQuery = (1..650).map { "probe-$it" }.toSet() + setOf("k-1", "k-null")
            ctx.library.findExistingRatingKeys("srv-1", "sec-1", largeQuery).shouldBeRight() shouldBe setOf("k-1", "k-null")

            ctx.library.summarizeCachedSectionMedia("srv-1", "sec-1").shouldBeRight() shouldBe (4_000_000_000L to 300_000L)
            ctx.library.summarizeCachedSectionMedia("srv-1", "sec-2").shouldBeRight() shouldBe (9_999_000_000L to 999_000L)
            ctx.library.summarizeCachedSectionMedia("srv-2", "sec-1").shouldBeRight() shouldBe (8_888_000_000L to 888_000L)
        }
    }
}

private fun FunSpecRootScope.libraryCachedSectionStatsTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository cached section stats") {
        test("summarizeCachedSectionStats derives movie, show, artist, and empty counts accurately across edge cases") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-stats", machineId = "m-stats")).shouldBeRight()
            ctx.library.summarizeCachedSectionStats("srv-stats", "empty", "show").shouldBeRight() shouldBe
                CachedSectionStatsRecord(0, 0, 0, 0L, 0L)

            fun cached(
                key: String,
                section: String,
                type: String,
                size: Long,
                dur: Long,
                gpKey: String? = null,
                gpTitle: String? = null,
                parentTitle: String? = null,
                parentIndex: Int? = null,
            ) = MediaItemCacheRecord(
                serverId = "srv-stats",
                ratingKey = key,
                sectionKey = section,
                mediaType = type,
                title = key,
                parentTitle = parentTitle,
                grandparentTitle = gpTitle,
                grandparentRatingKey = gpKey,
                parentIndex = parentIndex,
                durationMs = dur,
                tech = MediaItemTechRecord(fileSizeBytes = size),
                addedAtMs = 1L,
                updatedAtMs = 1L,
            )

            val records =
                listOf(
                    cached("m-1", "movies", "movie", 100L, 1_000L),
                    cached("m-2", "movies", "movie", 200L, 2_000L),
                    // Show section: colons in gp key, season 0, duplicate season, null parentIndex, blank gp key
                    cached("ep-1", "shows", "episode", 10L, 100L, gpKey = "show:a", parentIndex = 1),
                    cached("ep-2", "shows", "episode", 20L, 200L, gpKey = "show:a", parentIndex = 1),
                    cached("ep-3", "shows", "episode", 30L, 300L, gpKey = "show:a", parentIndex = 0),
                    cached("ep-4", "shows", "episode", 40L, 400L, gpKey = "show:b", parentIndex = null),
                    cached("ep-5", "shows", "episode", 50L, 500L, gpKey = "   ", parentIndex = 2),
                    // Music section: 2 artists, 3 distinct albums (case-insensitive dedup + blank gp key fallback to title)
                    cached("t-1", "music", "track", 10L, 100L, gpKey = "artist:1", gpTitle = "Artist One", parentTitle = "Greatest Hits"),
                    cached("t-2", "music", "track", 20L, 200L, gpKey = "artist:1", gpTitle = "Artist One", parentTitle = "greatest hits"),
                    cached("t-3", "music", "track", 30L, 300L, gpKey = "artist:2", gpTitle = "Artist Two", parentTitle = "Greatest Hits"),
                    cached("t-4", "music", "track", 40L, 400L, gpKey = " ", gpTitle = "Unknown Artist", parentTitle = "Solo Album"),
                )
            ctx.library.upsertMediaItems(records).shouldBeRight()

            ctx.library.summarizeCachedSectionStats("srv-stats", "movies", "movie").shouldBeRight() shouldBe
                CachedSectionStatsRecord(itemCount = 2, childCount = 0, leafCount = 2, totalSizeBytes = 300L, totalDurationMs = 3_000L)
            ctx.library.summarizeCachedSectionStats("srv-stats", "shows", "show").shouldBeRight() shouldBe
                CachedSectionStatsRecord(itemCount = 2, childCount = 2, leafCount = 5, totalSizeBytes = 150L, totalDurationMs = 1_500L)
            ctx.library.summarizeCachedSectionStats("srv-stats", "music", "artist").shouldBeRight() shouldBe
                CachedSectionStatsRecord(itemCount = 2, childCount = 3, leafCount = 4, totalSizeBytes = 100L, totalDurationMs = 1_000L)
        }
    }
}

private fun FunSpecRootScope.libraryGenerationPruneTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository generation pruning") {
        test("deleteItemsUpdatedBefore prunes only stale items in target server and section while preserving newer and sibling items") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()

            val seeded =
                listOf(
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "stale-1",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "Old Movie",
                        addedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "fresh-1",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "Fresh Movie",
                        addedAtMs = 1_000L,
                        updatedAtMs = 2_000L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "other-sec",
                        sectionKey = "sec-2",
                        mediaType = "movie",
                        title = "Other Section Stale",
                        addedAtMs = 1_000L,
                        updatedAtMs = 500L,
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-2",
                        ratingKey = "other-srv",
                        sectionKey = "sec-1",
                        mediaType = "movie",
                        title = "Other Server Stale",
                        addedAtMs = 1_000L,
                        updatedAtMs = 500L,
                    ),
                )
            ctx.library.upsertMediaItems(seeded).shouldBeRight() shouldBe 4

            ctx.library.deleteItemsUpdatedBefore("srv-1", "sec-1", updatedBeforeMs = 2_000L).shouldBeRight() shouldBe 1
            ctx.library.findCachedRatingKeys("srv-1", "sec-1").shouldBeRight() shouldBe setOf("fresh-1")
            ctx.library.findCachedRatingKeys("srv-1", "sec-2").shouldBeRight() shouldBe setOf("other-sec")
            ctx.library.findCachedRatingKeys("srv-2", "sec-1").shouldBeRight() shouldBe setOf("other-srv")

            // Idempotent when nothing is older than cutoff
            ctx.library.deleteItemsUpdatedBefore("srv-1", "sec-1", updatedBeforeMs = 2_000L).shouldBeRight() shouldBe 0
        }
    }
}

private fun cachedItem(
    ratingKey: String,
    mediaType: String,
    sectionKey: String,
    grandparentTitle: String? = null,
    grandparentRatingKey: String? = null,
    serverId: String = "srv-1",
): MediaItemCacheRecord =
    MediaItemCacheRecord(
        serverId = serverId,
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        mediaType = mediaType,
        title = "Item $ratingKey",
        grandparentTitle = grandparentTitle,
        addedAtMs = 1_000L,
        updatedAtMs = 1_000L,
        grandparentRatingKey = grandparentRatingKey,
    )

private fun FunSpecRootScope.libraryGrandparentTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository shows and artists") {
        test("keeps the show or artist of cached items per server, and takes over a changed one") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        cachedItem("201", "episode", "2", "Severance", "200"),
                        cachedItem("202", "episode", "2", "Severance", "200"),
                        cachedItem("601", "track", "3", "Autechre", "600"),
                        cachedItem("209", "episode", "2", "Unscanned"),
                        cachedItem("11", "movie", "1"),
                        cachedItem("201", "episode", "2", "Elsewhere", "900", serverId = "srv-2"),
                    ),
                ).shouldBeRight()

            ctx.library.findGrandparentKeys("srv-1", setOf("201", "601", "209", "11", "missing")).shouldBeRight() shouldBe
                mapOf("201" to "200", "601" to "600")
            ctx.library.findGrandparentKeys("srv-1", emptySet()).shouldBeRight() shouldBe emptyMap()
            // More keys than fit in one statement
            ctx.library.findGrandparentKeys("srv-1", (1..2_500).map { "$it" }.toSet()).shouldBeRight() shouldBe
                mapOf("201" to "200", "202" to "200", "601" to "600")
            ctx.library.findGrandparents("srv-1").shouldBeRight() shouldContainExactlyInAnyOrder
                listOf(
                    GrandparentItemRecord(sectionKey = "2", title = "Severance", ratingKey = "200"),
                    GrandparentItemRecord(sectionKey = "3", title = "Autechre", ratingKey = "600"),
                )

            ctx.library.upsertMediaItems(listOf(cachedItem("201", "episode", "2", "Severance", "250"))).shouldBeRight()
            ctx.library.findGrandparentKeys("srv-1", setOf("201")).shouldBeRight() shouldBe mapOf("201" to "250")
            ctx.library.findRecentlyAdded("srv-1").shouldBeRight().single { it.ratingKey == "201" }.grandparentRatingKey shouldBe "250"
        }

        test("knows when no cached item has its show or artist yet") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.library.lacksGrandparentKeys("srv-1").shouldBeRight() shouldBe false

            ctx.library.upsertMediaItems(listOf(cachedItem("11", "movie", "1"))).shouldBeRight()
            ctx.library.lacksGrandparentKeys("srv-1").shouldBeRight() shouldBe false

            ctx.library.upsertMediaItems(listOf(cachedItem("201", "episode", "2", "Severance"))).shouldBeRight()
            ctx.library.lacksGrandparentKeys("srv-1").shouldBeRight() shouldBe true
            ctx.library.lacksGrandparentKeys("srv-2").shouldBeRight() shouldBe false

            ctx.library.upsertMediaItems(listOf(cachedItem("202", "episode", "2", "Severance", "200"))).shouldBeRight()
            ctx.library.lacksGrandparentKeys("srv-1").shouldBeRight() shouldBe false
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.libraryBootstrapAndTimelineTests(ctxProvider: () -> ContractContext) {
    context("LibraryCatalogRepository initial bootstrap and unscoped timeline sync") {
        test("findUnsnapshottedNonEmptySectionKeys filters empty, excluded, snapshotted, and other-server sections") {
            val ctx = ctxProvider()
            val exclusions = ExposedLibraryExclusionRepository(ctx.handle)
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "mach-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()

            ctx.library.findUnsnapshottedNonEmptySectionKeys("   ").shouldBeRight().shouldBeEmpty()
            ctx.library.findUnsnapshottedNonEmptySectionKeys("srv-1").shouldBeRight().shouldBeEmpty()

            ctx.library.upsertSection(LibrarySectionRecord("srv-1", "empty", "Empty", "movie", 0, 0, 0, 0L, 0L, 1L, 1L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-1", "movies", "Movies", "movie", 5, 0, 5, 0L, 0L, 1L, 1L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-1", "shows", "Shows", "show", 0, 2, 0, 0L, 0L, 1L, 1L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-1", "music", "Music", "artist", 0, 0, 10, 0L, 0L, 1L, 1L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-1", "excl", "Excluded", "movie", 3, 0, 3, 0L, 0L, 1L, 1L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-2", "other", "Other", "movie", 9, 0, 9, 0L, 0L, 1L, 1L)).shouldBeRight()
            exclusions.replaceForServer("srv-1", setOf("excl"), 1_000L).shouldBeRight()

            ctx.library.findUnsnapshottedNonEmptySectionKeys("srv-1").shouldBeRight() shouldContainExactlyInAnyOrder
                listOf("movies", "shows", "music")
            ctx.library.findUnsnapshottedNonEmptySectionKeys("srv-2").shouldBeRight() shouldContainExactlyInAnyOrder listOf("other")

            // Snapshotting "movies" removes it from unsnapshotted keys (restart idempotency)
            ctx.library
                .insertSnapshot(LibrarySnapshotRecord("snap-m1", "srv-1", "movies", 2_000L, 5, 0, 5, 1_000L, 500L))
                .shouldBeRight()
            ctx.library.findUnsnapshottedNonEmptySectionKeys("srv-1").shouldBeRight() shouldContainExactlyInAnyOrder
                listOf("shows", "music")
        }

        test("LibraryStatsCollector initial bootstrap, restart idempotency, exclusions, and unscoped timeline sync work across dialects") {
            val ctx = ctxProvider()
            val exclusions = ExposedLibraryExclusionRepository(ctx.handle)
            ctx.servers.upsert(sampleServer(id = "srv-boot", machineId = "mach-boot")).shouldBeRight()
            exclusions.replaceForServer("srv-boot", setOf("3"), 500L).shouldBeRight()

            var nowMs = 1_700_000_000_000L
            val itemsFetched = mutableListOf<String>()
            val recentFetched = mutableListOf<String>()
            var movies =
                listOf(
                    LibraryItemInfo(
                        ratingKey = "m-1",
                        sectionKey = "1",
                        mediaType = MediaType.MOVIE,
                        title = "Movie 1",
                        durationMs = 1_000L,
                        fileSizeBytes = 10_000L,
                        addedAtEpochSeconds = 1_699_990_000L,
                    ),
                )
            var sections =
                listOf(
                    LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                    LibrarySectionInfo("3", "Excluded", LibrarySectionType.MOVIE),
                )
            val adapter =
                object : MediaServerAdapter, LibraryCatalogCapability {
                    override val serverType: String = "plex"
                    override val declaredCapabilities: MediaServerCapabilities = MediaServerCapabilities.FULL
                    override suspend fun checkHealth(): arrow.core.Either<MiruError, ServerIdentity> = error("unused")
                    override suspend fun fetchActiveSessions(): arrow.core.Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                    override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): arrow.core.Either<MiruError, ArtworkData> =
                        error("unused")
                    override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    override suspend fun fetchLibrarySections() = sections.right()
                    override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) =
                        when (sectionKey) {
                            "1" -> movies.size.right()
                            "2" -> 1.right()
                            else -> error("Excluded section $sectionKey must not be queried")
                        }
                    override suspend fun fetchLibraryItems(sectionKey: String, start: Int, size: Int, itemType: LibraryItemType?) =
                        run {
                            itemsFetched += sectionKey
                            val list =
                                if (sectionKey == "1") {
                                    movies
                                } else {
                                    listOf(
                                        LibraryItemInfo(
                                            ratingKey = "a-1",
                                            sectionKey = "2",
                                            mediaType = MediaType.MOVIE,
                                            title = "Anime 1",
                                            durationMs = 2_000L,
                                            fileSizeBytes = 20_000L,
                                            addedAtEpochSeconds = 1_699_995_000L,
                                        ),
                                    )
                                }
                            LibraryItemsPage(totalSize = list.size, offset = start, items = list.drop(start).take(size)).right()
                        }
                    override suspend fun fetchRecentLibraryItems(sectionKey: String, start: Int, size: Int, itemType: LibraryItemType?) =
                        run {
                            recentFetched += sectionKey
                            val sorted = movies.sortedByDescending { it.addedAtEpochSeconds ?: 0L }
                            LibraryItemsPage(totalSize = sorted.size, offset = start, items = sorted.drop(start).take(size)).right()
                        }
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-boot".right() },
                        libraryRepository = ctx.library,
                        scope = scope,
                        clock = { nowMs },
                        enablePeriodicLoop = false,
                        excludedSectionsProvider = { sid -> exclusions.findByServer(sid).getOrNull().orEmpty() },
                    )

                // Initial bootstrap deep scans non-excluded non-empty section "1" and skips excluded "3"
                val initial = collector.syncInitial().shouldBeRight()
                initial.mode shouldBe LibrarySyncMode.DEEP
                initial.syncedSections shouldBe 1
                itemsFetched shouldContainExactly listOf("1")
                ctx.library.findSection("srv-boot", "1").shouldBeRight().shouldNotBeNull().totalSizeBytes shouldBe 10_000L
                ctx.library.findSection("srv-boot", "3").shouldBeRight().shouldBeNull()

                // Restart stays fast-only
                itemsFetched.clear()
                val restart = collector.syncInitial().shouldBeRight()
                restart.mode shouldBe LibrarySyncMode.FAST
                itemsFetched.shouldBeEmpty()

                // Unscoped timeline sync incrementally refreshes "1" and deep-falls back on new unsnapshotted "2"
                nowMs += 600_000L
                movies =
                    movies +
                    LibraryItemInfo(
                        ratingKey = "m-2",
                        sectionKey = "1",
                        mediaType = MediaType.MOVIE,
                        title = "Movie 2",
                        durationMs = 1_500L,
                        fileSizeBytes = 15_000L,
                        addedAtEpochSeconds = nowMs / 1_000L,
                    )
                sections = sections + LibrarySectionInfo("2", "Anime", LibrarySectionType.MOVIE)

                val timeline = collector.syncTimelineIncremental(sectionKeyFilter = null).shouldBeRight()
                timeline.mode shouldBe LibrarySyncMode.DEEP
                timeline.syncedSections shouldBe 2
                recentFetched shouldContainExactly listOf("1")
                itemsFetched shouldContainExactly listOf("2")
                ctx.library.findSection("srv-boot", "1").shouldBeRight().shouldNotBeNull().totalSizeBytes shouldBe 25_000L
                ctx.library.findSection("srv-boot", "2").shouldBeRight().shouldNotBeNull().totalSizeBytes shouldBe 20_000L
                ctx.library.findSection("srv-boot", "3").shouldBeRight().shouldBeNull()
            } finally {
                scope.cancel()
            }
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.libraryMediaAvailabilityTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository findMediaAvailability and PlaybackHistoryRepository findLatestByRatingKey") {
        test("returns null (omitted) for unsynced or partially synced servers, and true/false once deep synced") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-unsynced", machineId = "mach-unsynced")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-fast", machineId = "mach-fast")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-partial", machineId = "mach-partial")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-synced", machineId = "mach-synced")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-empty", machineId = "mach-empty")).shouldBeRight()

            fun section(
                serverId: String,
                sectionKey: String,
                title: String,
            ) = LibrarySectionRecord(
                serverId = serverId,
                sectionKey = sectionKey,
                title = title,
                sectionType = "movie",
                lastSyncedAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

            ctx.library.findMediaAvailability(emptySet()).shouldBeRight() shouldBe emptyMap()
            ctx.library.findMediaAvailability(setOf("srv-unsynced" to "   ")).shouldBeRight() shouldBe emptyMap()

            // Unsynced server: never returns false
            ctx.library
                .findMediaAvailability(setOf("srv-unsynced" to "rk-missing"))
                .shouldBeRight() shouldBe emptyMap()

            // Fast-count only server (library_sections populated, no snapshots or media_items_cache): never returns false
            ctx.library.upsertSection(section("srv-fast", "1", "Movies")).shouldBeRight()
            ctx.library
                .findMediaAvailability(setOf("srv-fast" to "rk-missing"))
                .shouldBeRight() shouldBe emptyMap()

            // Partially synced server (sec-1 synced, sec-2 not yet deep synced): present -> true, absent -> null
            ctx.library.upsertSection(section("srv-partial", "1", "Movies")).shouldBeRight()
            ctx.library.upsertSection(section("srv-partial", "2", "Shows")).shouldBeRight()
            ctx.library
                .upsertMediaItems(listOf(cachedItem("p-1", "movie", "1", serverId = "srv-partial")))
                .shouldBeRight()
            ctx.library
                .findMediaAvailability(setOf("srv-partial" to "p-1", "srv-partial" to "p-unknown"))
                .shouldBeRight() shouldBe mapOf(("srv-partial" to "p-1") to true)

            // Fully synced server (every section has snapshot or cache): matches rating_key and grandparent_rating_key
            ctx.library.upsertSection(section("srv-synced", "1", "Movies")).shouldBeRight()
            ctx.library.upsertSection(section("srv-synced", "2", "Shows")).shouldBeRight()
            ctx.library
                .insertSnapshot(sampleSnapshot(id = "snap-s1", serverId = "srv-synced", sectionKey = "1", capturedAtMs = 1_000L))
                .shouldBeRight()
            ctx.library
                .insertSnapshot(sampleSnapshot(id = "snap-s2", serverId = "srv-synced", sectionKey = "2", capturedAtMs = 1_000L))
                .shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        cachedItem("m-1", "movie", "1", serverId = "srv-synced"),
                        cachedItem("ep-1", "episode", "2", "Severance", "show-1", serverId = "srv-synced"),
                    ),
                ).shouldBeRight()

            // Empty deep-synced server (snapshot exists, cache emptied after deletion): missing -> false
            ctx.library.upsertSection(section("srv-empty", "1", "Movies")).shouldBeRight()
            ctx.library
                .insertSnapshot(sampleSnapshot(id = "snap-e1", serverId = "srv-empty", sectionKey = "1", capturedAtMs = 1_000L))
                .shouldBeRight()

            ctx.library
                .findMediaAvailability(
                    setOf(
                        "srv-synced" to "m-1",
                        "srv-synced" to "ep-1",
                        "srv-synced" to "show-1",
                        "srv-synced" to "deleted-1",
                        "srv-empty" to "deleted-2",
                        null to "m-1",
                        null to "show-1",
                        null to "missing-global",
                    ),
                ).shouldBeRight() shouldBe
                mapOf(
                    ("srv-synced" to "m-1") to true,
                    ("srv-synced" to "ep-1") to true,
                    ("srv-synced" to "show-1") to true,
                    ("srv-synced" to "deleted-1") to false,
                    ("srv-empty" to "deleted-2") to false,
                    (null to "m-1") to true,
                    (null to "show-1") to true,
                    // null to "missing-global" is omitted because srv-fast and srv-partial are not fully deep-synced
                )

            // Once all servers with sections have snapshots, unscoped missing key resolves to false
            ctx.library
                .insertSnapshot(sampleSnapshot(id = "snap-fast", serverId = "srv-fast", sectionKey = "1", capturedAtMs = 1_000L))
                .shouldBeRight()
            ctx.library
                .insertSnapshot(sampleSnapshot(id = "snap-p2", serverId = "srv-partial", sectionKey = "2", capturedAtMs = 1_000L))
                .shouldBeRight()
            ctx.library
                .findMediaAvailability(setOf(null to "missing-global", null to "m-1"))
                .shouldBeRight() shouldBe
                mapOf(
                    (null to "m-1") to true,
                    (null to "missing-global") to false,
                )
        }

        test("findLatestByRatingKey returns latest play respecting serverId and TenantScope") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "mach-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-3", serverId = "srv-2", externalUserId = "3", username = "carol")).shouldBeRight()

            ctx.history.findLatestByRatingKey("", TenantScope.AllUsers).shouldBeRight().shouldBeNull()
            ctx.history.findLatestByRatingKey("rk-1", tenantScope = TenantScope.Users(emptySet())).shouldBeRight().shouldBeNull()

            ctx.history
                .insert(
                    sampleHistory(
                        id = "h-old",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "rk-1",
                        title = "Old Title",
                        stoppedAtMs = 10_000L,
                    ),
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "h-new",
                        serverId = "srv-1",
                        userId = "u-2",
                        ratingKey = "rk-1",
                        title = "Newer Title",
                        stoppedAtMs = 20_000L,
                    ),
                ).shouldBeRight()
            ctx.history
                .insert(
                    sampleHistory(
                        id = "h-srv2",
                        serverId = "srv-2",
                        userId = "u-3",
                        ratingKey = "rk-1",
                        title = "Server 2 Title",
                        stoppedAtMs = 30_000L,
                    ),
                ).shouldBeRight()

            ctx.history.findLatestByRatingKey("rk-1", TenantScope.AllUsers).shouldBeRight()?.id shouldBe "h-srv2"
            ctx.history.findLatestByRatingKey("rk-1", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight()?.id shouldBe "h-new"
            ctx.history
                .findLatestByRatingKey("rk-1", tenantScope = TenantScope.of("u-1"), serverId = "srv-1")
                .shouldBeRight()
                ?.id shouldBe "h-old"
            ctx.history
                .findLatestByRatingKey("rk-1", tenantScope = TenantScope.of("u-1"), serverId = "srv-2")
                .shouldBeRight()
                .shouldBeNull()
        }

        test(
            "resolveLiveShowTargets, resolveLiveMovieTargets, and findSectionKeysByRatingKey " +
                "handle live, stale, Unicode, and multi-server targets",
        ) {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "mach-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-live-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "The Mentalist",
                            grandparentRatingKey = "show-mentalist-1",
                            thumbPath = "/library/metadata/show-mentalist-1/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "ep-live-2",
                            sectionKey = "20",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "The Mentalist",
                            grandparentRatingKey = "show-mentalist-2",
                            thumbPath = null,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-poke",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "I Choose You",
                            grandparentTitle = "Pokémon",
                            grandparentRatingKey = "show-pokemon",
                            thumbPath = "/library/metadata/show-pokemon/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "show-direct",
                            sectionKey = "2",
                            mediaType = "show",
                            title = "Andor",
                            thumbPath = "/library/metadata/show-direct/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-live",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Inception",
                            year = 2010,
                            thumbPath = "/library/metadata/mov-live/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-dune-1984",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 1984,
                            thumbPath = "/library/metadata/mov-dune-1984/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-dune-2021",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            thumbPath = "/library/metadata/mov-dune-2021/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "mov-amelie",
                            sectionKey = "10",
                            mediaType = "movie",
                            title = "Amélie",
                            year = 2001,
                            thumbPath = "/library/metadata/mov-amelie/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            val lookupAlreadyShow = ShowTargetLookup("srv-1", "show-mentalist-1", "The Mentalist")
            val lookupDirectShowRow = ShowTargetLookup("srv-1", "show-direct", "Andor")
            val lookupLiveEp = ShowTargetLookup("srv-1", "ep-live-1", "The Mentalist")
            val lookupStalePreferSrv2 = ShowTargetLookup("srv-2", "ep-stale-99", "  the mentalist  ")
            val lookupStaleUnicode = ShowTargetLookup("srv-1", "ep-stale-poke", "POKÉMON")
            val lookupDeletedShow = ShowTargetLookup("srv-1", "ep-deleted", "Deleted Forever")

            val showResolved =
                ctx.library
                    .resolveLiveShowTargets(
                        listOf(
                            lookupAlreadyShow,
                            lookupDirectShowRow,
                            lookupLiveEp,
                            lookupStalePreferSrv2,
                            lookupStaleUnicode,
                            lookupDeletedShow,
                        ),
                    ).shouldBeRight()
            showResolved[lookupAlreadyShow] shouldBe ResolvedMediaTarget("srv-1", "show-mentalist-1", hasThumb = true)
            showResolved[lookupDirectShowRow] shouldBe ResolvedMediaTarget("srv-1", "show-direct", hasThumb = true)
            showResolved[lookupLiveEp] shouldBe ResolvedMediaTarget("srv-1", "show-mentalist-1", hasThumb = true)
            showResolved[lookupStalePreferSrv2] shouldBe ResolvedMediaTarget("srv-2", "show-mentalist-2", hasThumb = false)
            showResolved[lookupStaleUnicode] shouldBe ResolvedMediaTarget("srv-1", "show-pokemon", hasThumb = true)
            showResolved[lookupDeletedShow].shouldBeNull()

            // Respects scopeServerId
            val scopedShows =
                ctx.library.resolveLiveShowTargets(listOf(lookupStalePreferSrv2), scopeServerId = "srv-1").shouldBeRight()
            scopedShows[lookupStalePreferSrv2] shouldBe ResolvedMediaTarget("srv-1", "show-mentalist-1", hasThumb = true)

            // Movie target resolution
            val movLive = MovieTargetLookup("srv-1", "mov-live", "Inception", 2010)
            val movStaleYear = MovieTargetLookup("srv-1", "mov-old-dune", "Dune", 2021)
            val movStaleAmbiguousNullYear = MovieTargetLookup("srv-1", "mov-old-dune-2", "Dune", null)
            val movStaleUnambiguousNullYear = MovieTargetLookup("srv-1", "mov-old-amelie", "AMÉLIE", null)
            val movieResolved =
                ctx.library
                    .resolveLiveMovieTargets(
                        listOf(movLive, movStaleYear, movStaleAmbiguousNullYear, movStaleUnambiguousNullYear),
                    ).shouldBeRight()
            movieResolved[movLive].shouldBeNull() // Already live -> skipped
            movieResolved[movStaleYear] shouldBe ResolvedMediaTarget("srv-1", "mov-dune-2021", hasThumb = true)
            movieResolved[movStaleAmbiguousNullYear].shouldBeNull() // Ambiguous remakes
            movieResolved[movStaleUnambiguousNullYear] shouldBe ResolvedMediaTarget("srv-2", "mov-amelie", hasThumb = true)

            // findSectionKeysByRatingKey resolves grandparentRatingKey straight from media_items_cache
            ctx.library.findSectionKeysByRatingKey("show-mentalist-1").shouldBeRight() shouldBe setOf("srv-1" to "2")

            // Track target resolution: live, re-scanned stale, Unicode/case artist+title, ambiguous null artist, and scopeServerId
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "trk-live-1",
                            sectionKey = "3",
                            mediaType = "track",
                            title = "Feather",
                            parentTitle = "Modal Soul",
                            grandparentTitle = "Nujabes",
                            thumbPath = "/library/metadata/trk-live-1/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "trk-live-2",
                            sectionKey = "30",
                            mediaType = "track",
                            title = "Intro",
                            grandparentTitle = "Artist A",
                            thumbPath = "/library/metadata/trk-live-2/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "trk-live-3",
                            sectionKey = "30",
                            mediaType = "track",
                            title = "Intro",
                            grandparentTitle = "Artist B",
                            thumbPath = "/library/metadata/trk-live-3/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            val trkAlreadyLive = TrackTargetLookup("srv-1", "trk-live-1", "Feather", "Nujabes")
            val trkStaleMatch = TrackTargetLookup("srv-1", "trk-stale-99", "  FEATHER ", "nujabes")
            val trkStaleAmbiguousNoArtist = TrackTargetLookup("srv-2", "trk-stale-intro", "Intro", null)
            val trkStaleDisambiguated = TrackTargetLookup("srv-2", "trk-stale-intro-b", "Intro", "Artist B")
            val trackResolved =
                ctx.library
                    .resolveLiveTrackTargets(
                        listOf(trkAlreadyLive, trkStaleMatch, trkStaleAmbiguousNoArtist, trkStaleDisambiguated),
                    ).shouldBeRight()
            trackResolved[trkAlreadyLive].shouldBeNull()
            trackResolved[trkStaleMatch] shouldBe ResolvedMediaTarget("srv-1", "trk-live-1", hasThumb = true)
            trackResolved[trkStaleAmbiguousNoArtist].shouldBeNull()
            trackResolved[trkStaleDisambiguated] shouldBe ResolvedMediaTarget("srv-2", "trk-live-3", hasThumb = true)
            ctx.library.resolveLiveTrackTargets(listOf(trkStaleMatch), scopeServerId = "srv-2").shouldBeRight() shouldBe emptyMap()
        }

        test("Canonical Media Graph maintains GUID re-matches, title renames, multi-server failover, and partial episode pruning") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "mach-mg-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-mg-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            fun sec(
                serverId: String,
                sectionKey: String,
                type: String,
            ) = LibrarySectionRecord(
                serverId = serverId,
                sectionKey = sectionKey,
                title = "Sec $sectionKey",
                sectionType = type,
                lastSyncedAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
            ctx.library.upsertSection(sec("srv-1", "1", "movie")).shouldBeRight()
            ctx.library.upsertSection(sec("srv-1", "2", "show")).shouldBeRight()
            ctx.library.upsertSection(sec("srv-1", "3", "artist")).shouldBeRight()
            ctx.library.upsertSection(sec("srv-2", "10", "movie")).shouldBeRight()
            ctx.library.upsertSection(sec("srv-2", "20", "show")).shouldBeRight()
            for ((sid, sk) in listOf("srv-1" to "1", "srv-1" to "2", "srv-1" to "3", "srv-2" to "10", "srv-2" to "20")) {
                ctx.library
                    .insertSnapshot(sampleSnapshot(id = "snap-mg-$sid-$sk", serverId = sid, sectionKey = sk, capturedAtMs = 1_000L))
                    .shouldBeRight()
            }

            // 1. Active session persists providerGuid + grandparentProviderGuid cleanly
            val activeSession =
                ActiveSessionRecord(
                    serverId = "srv-1",
                    sessionKey = "sess-guid",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "ep-sess-1",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            durationMs = 3_000_000L,
                            providerGuid = "tvdb://349232",
                            grandparentProviderGuid = "tvdb://81189",
                        ),
                    viewOffsetMs = 100_000L,
                    state = "playing",
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Apple TV"),
                    startedAtMs = 1_000L,
                    lastSeenAtMs = 2_000L,
                )
            ctx.sessions.upsert(activeSession).shouldBeRight()
            val reloadedSession = ctx.sessions.findByKey(activeSession.key).shouldBeRight()!!
            reloadedSession.media.providerGuid shouldBe "tvdb://349232"
            reloadedSession.media.grandparentProviderGuid shouldBe "tvdb://81189"

            // 2. Historical play WITHOUT GUID -> later library sync WITH GUID enriches entity in place ->
            //    Radarr upgrade renames movie & changes rating_key with SAME tmdb:// GUID -> resolves via PK join!
            ctx.history
                .insert(
                    sampleHistory(
                        id = "h-dune-old",
                        serverId = "srv-1",
                        userId = "u-1",
                        ratingKey = "mov-dune-old",
                        title = "Dune",
                        stoppedAtMs = 10_000L,
                    ).let { rec -> rec.copy(media = rec.media.copy(year = 2021)) },
                ).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-dune-old",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            thumbPath = "/thumb/dune-v1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            providerGuid = "tmdb://438631",
                            externalGuids = listOf("tmdb://438631", "imdb://tt1160419"),
                        ),
                    ),
                ).shouldBeRight()

            val cachedDune = ctx.library.findRecentlyAdded("srv-1", "1", limit = 5).shouldBeRight().single()
            cachedDune.providerGuid shouldBe "tmdb://438631"
            cachedDune.externalGuids shouldBe listOf("tmdb://438631", "imdb://tt1160419")

            // Radarr upgrades & Plex re-matches with a new ratingKey AND renamed title "Dune: Part One"
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-dune-4k",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Dune: Part One",
                            year = 2021,
                            thumbPath = "/thumb/dune-4k",
                            addedAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                            providerGuid = "tmdb://438631",
                            externalGuids = listOf("tmdb://438631", "imdb://tt1160419"),
                        ),
                    ),
                ).shouldBeRight()
            ctx.library.deleteItemsNotIn("srv-1", "1", setOf("mov-dune-4k")).shouldBeRight() shouldBe 1

            val renamedLookup = MovieTargetLookup("srv-1", "mov-dune-old", "Dune", 2021)
            ctx.library.resolveLiveMovieTargets(listOf(renamedLookup)).shouldBeRight()[renamedLookup] shouldBe
                ResolvedMediaTarget("srv-1", "mov-dune-4k", hasThumb = true)
            ctx.library
                .findMediaAvailability(setOf("srv-1" to "mov-dune-old", "srv-1" to "mov-dune-4k"))
                .shouldBeRight() shouldBe mapOf(("srv-1" to "mov-dune-old") to false, ("srv-1" to "mov-dune-4k") to true)

            // 3. Episode partial pruning preserves live show key until the last episode is removed;
            //    multi-server show fails over to srv-2 when srv-1 is pruned!
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-bb-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "show-bb-1",
                            grandparentProviderGuid = "tvdb://81189",
                            thumbPath = "/thumb/bb-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-bb-2",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Cat's in the Bag...",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "show-bb-1",
                            grandparentProviderGuid = "tvdb://81189",
                            thumbPath = "/thumb/bb-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "ep-bb-s2",
                            sectionKey = "20",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "show-bb-2",
                            grandparentProviderGuid = "tvdb://81189",
                            thumbPath = "/thumb/bb-2",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            // Prune ep-bb-1 only -> show-bb-1 MUST remain live on srv-1
            ctx.library.deleteItemsNotIn("srv-1", "2", setOf("ep-bb-2")).shouldBeRight() shouldBe 1
            ctx.library
                .findMediaAvailability(setOf("srv-1" to "ep-bb-1", "srv-1" to "ep-bb-2", "srv-1" to "show-bb-1"))
                .shouldBeRight() shouldBe
                mapOf(("srv-1" to "ep-bb-1") to false, ("srv-1" to "ep-bb-2") to true, ("srv-1" to "show-bb-1") to true)

            // Prune ep-bb-2 too -> show-bb-1 goes offline on srv-1, stale lookup fails over to srv-2!
            ctx.library.deleteItemsNotIn("srv-1", "2", emptySet()).shouldBeRight() shouldBe 1
            ctx.library.findMediaAvailability(setOf("srv-1" to "show-bb-1")).shouldBeRight() shouldBe
                mapOf(("srv-1" to "show-bb-1") to false)
            val failoverShowLookup = ShowTargetLookup("srv-1", "ep-bb-1", "Breaking Bad")
            ctx.library.resolveLiveShowTargets(listOf(failoverShowLookup)).shouldBeRight()[failoverShowLookup] shouldBe
                ResolvedMediaTarget("srv-2", "show-bb-2", hasThumb = true)

            // 4. Track GUID re-match across title rename + artist grandparent availability
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "trk-old",
                            sectionKey = "3",
                            mediaType = "track",
                            title = "Jóga",
                            grandparentTitle = "Björk",
                            grandparentRatingKey = "artist-bjork",
                            providerGuid = "mbid://track-joga-1",
                            thumbPath = "/thumb/joga-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "trk-new",
                            sectionKey = "3",
                            mediaType = "track",
                            title = "Jóga (Remastered)",
                            grandparentTitle = "Björk",
                            grandparentRatingKey = "artist-bjork",
                            providerGuid = "mbid://track-joga-1",
                            thumbPath = "/thumb/joga-2",
                            addedAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ),
                ).shouldBeRight()
            ctx.library.deleteItemsNotIn("srv-1", "3", setOf("trk-new")).shouldBeRight() shouldBe 1
            val trackRenameLookup = TrackTargetLookup("srv-1", "trk-old", "Jóga", "Björk")
            ctx.library.resolveLiveTrackTargets(listOf(trackRenameLookup)).shouldBeRight()[trackRenameLookup] shouldBe
                ResolvedMediaTarget("srv-1", "trk-new", hasThumb = true)
            ctx.library.findMediaAvailability(setOf("srv-1" to "artist-bjork")).shouldBeRight() shouldBe
                mapOf(("srv-1" to "artist-bjork") to true)

            // 5. Server deletion refreshes media_entities live state onto remaining live server
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "mov-dune-srv2",
                            sectionKey = "10",
                            mediaType = "movie",
                            title = "Dune: Part One",
                            year = 2021,
                            thumbPath = "/thumb/dune-srv2",
                            addedAtMs = 3_000L,
                            updatedAtMs = 3_000L,
                            providerGuid = "tmdb://438631",
                        ),
                    ),
                ).shouldBeRight()
            ctx.servers.delete("srv-1").shouldBeRight() shouldBe true
            val postDeleteLookup = MovieTargetLookup(null, "mov-missing", "Dune: Part One", 2021)
            ctx.library.resolveLiveMovieTargets(listOf(postDeleteLookup)).shouldBeRight()[postDeleteLookup] shouldBe
                ResolvedMediaTarget("srv-2", "mov-dune-srv2", hasThumb = true)
        }
    }
}

private fun FunSpecRootScope.mediaPlayTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository plays with their library items") {
        test("streams the plays of a server oldest first, with the show and section that the library cache knows") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-9", serverId = "srv-2", username = "other")).shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        cachedItem("201", "episode", "2", "Severance", "200"),
                        cachedItem("201", "episode", "8", "Elsewhere", "900", serverId = "srv-2"),
                    ),
                ).shouldBeRight()

            val episode =
                sampleHistory(
                    id = "h-ep", userId = "u-1", ratingKey = "201", title = "Pilot", mediaType = "episode",
                    grandparentTitle = "Severance", sectionKey = "2", startedAtMs = 3_000L, stoppedAtMs = 4_000L,
                )
            val records =
                listOf(
                    episode,
                    episode.copy(
                        id = "h-ep-nosection",
                        userId = "u-2",
                        media = episode.media.copy(librarySectionKey = null),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 9_000L,
                    ),
                    episode.copy(
                        id = "h-ep-unknown",
                        media = episode.media.copy(ratingKey = "299"),
                        startedAtMs = 5_000L,
                        stoppedAtMs = 6_000L,
                    ),
                    sampleHistory(
                        id = "h-old",
                        userId = "u-1",
                        ratingKey = "201",
                        mediaType = "episode",
                        startedAtMs = 1L,
                        stoppedAtMs = 2L,
                    ),
                    sampleHistory(id = "h-movie", userId = "u-1", ratingKey = "11", startedAtMs = 2_000L, stoppedAtMs = 5_000L),
                    sampleHistory(
                        id = "h-other", serverId = "srv-2", userId = "u-9", ratingKey = "201", mediaType = "episode",
                        startedAtMs = 2_000L, stoppedAtMs = 5_000L,
                    ),
                )
            records.forEach { ctx.history.insert(it).shouldBeRight() }

            suspend fun plays(
                mediaTypes: Set<String>,
                userIds: Set<String>? = null,
            ): List<MediaPlayRow> {
                val rows = mutableListOf<MediaPlayRow>()
                ctx.history.forEachMediaPlay("srv-1", mediaTypes, fromMs = 4_000L, userIds = userIds) { rows += it }.shouldBeRight()
                return rows
            }

            plays(setOf("episode")).map { listOf(it.userId, it.ratingKey, it.sectionKey, it.grandparentRatingKey) } shouldContainExactly
                listOf(
                    listOf("u-2", "201", "2", "200"),
                    listOf("u-1", "201", "2", "200"),
                    listOf("u-1", "299", "2", null),
                )
            plays(setOf("episode", "movie")).map { it.startedAtMs } shouldContainExactly listOf(1_000L, 2_000L, 3_000L, 5_000L)
            plays(setOf("episode"), userIds = setOf("u-2")).map { it.startedAtMs } shouldContainExactly listOf(1_000L)
            plays(setOf("episode"), userIds = emptySet()) shouldHaveSize 0
            plays(emptySet()) shouldHaveSize 0
        }

        test("filters the history by several rating keys, sections and media types, and by when plays started") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
            listOf(
                sampleHistory(id = "a", userId = "u-1", ratingKey = "1", sectionKey = "1", startedAtMs = 1_000L, stoppedAtMs = 9_000L),
                sampleHistory(id = "b", userId = "u-1", ratingKey = "2", sectionKey = "2", mediaType = "episode", startedAtMs = 2_000L),
                sampleHistory(id = "c", userId = "u-1", ratingKey = "3", sectionKey = "3", mediaType = "track", startedAtMs = 3_000L),
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            suspend fun ids(filter: HistoryFilter): List<String> =
                ctx.history
                    .query(filter.copy(sortBy = HistorySortField.STARTED_AT, sortDir = HistorySortDirection.ASC))
                    .shouldBeRight()
                    .items
                    .map { it.id }

            ids(HistoryFilter(ratingKeys = setOf("1", "3", "9"))) shouldContainExactly listOf("a", "c")
            ids(HistoryFilter(librarySectionKeys = setOf("2", "3"))) shouldContainExactly listOf("b", "c")
            ids(HistoryFilter(mediaTypes = setOf("movie", "track"))) shouldContainExactly listOf("a", "c")
            ids(HistoryFilter(startedFromMs = 2_000L)) shouldContainExactly listOf("b", "c")
            ids(HistoryFilter(startedBeforeMs = 2_000L)) shouldContainExactly listOf("a")
            ids(HistoryFilter(ratingKeys = setOf("1", "2"), librarySectionKeys = setOf("2"))) shouldContainExactly listOf("b")
            for (empty in listOf(
                HistoryFilter(ratingKeys = emptySet()),
                HistoryFilter(librarySectionKeys = emptySet()),
                HistoryFilter(mediaTypes = emptySet()),
            )) {
                ctx.history.query(empty).shouldBeRight().totalCount shouldBe 0L
            }
        }
    }
}

private fun FunSpecRootScope.libraryGrowthTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository daily growth") {
        test("groups snapshot changes by UTC day, skips unchanged days, and treats the first snapshot as a baseline") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            listOf("sec-1", "sec-2").forEach { key ->
                ctx.library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = key,
                            title = key,
                            sectionType = "movie",
                            itemCount = 1,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
            }

            val dayMs = 86_400_000L

            suspend fun snapshot(
                day: Long,
                offsetMs: Long,
                count: Int,
                sizeBytes: Long,
                sectionKey: String = "sec-1",
            ) {
                ctx.library
                    .insertSnapshot(
                        sampleSnapshot(
                            id = "$sectionKey-$day-$offsetMs",
                            sectionKey = sectionKey,
                            capturedAtMs = day * dayMs + offsetMs,
                            itemCount = count,
                        ).copy(totalSizeBytes = sizeBytes),
                    ).shouldBeRight()
            }

            // Day 100: baseline only
            snapshot(day = 100, offsetMs = 0, count = 50, sizeBytes = 5_000L)
            // Day 101: rescans without changes
            snapshot(day = 101, offsetMs = 0, count = 50, sizeBytes = 5_000L)
            snapshot(day = 101, offsetMs = 1, count = 50, sizeBytes = 5_000L)
            // Day 102: +3, unchanged, -1
            snapshot(day = 102, offsetMs = 0, count = 53, sizeBytes = 5_300L)
            snapshot(day = 102, offsetMs = 1, count = 53, sizeBytes = 5_300L)
            snapshot(day = 102, offsetMs = dayMs - 1, count = 52, sizeBytes = 5_200L)
            // Day 103: a file replaced by a larger one, no item added or removed
            snapshot(day = 103, offsetMs = 0, count = 52, sizeBytes = 9_000L)
            // Day 105: -2
            snapshot(day = 105, offsetMs = 0, count = 50, sizeBytes = 8_800L)
            // Another section does not leak in
            snapshot(day = 102, offsetMs = 0, count = 1, sizeBytes = 1L, sectionKey = "sec-2")
            snapshot(day = 105, offsetMs = 0, count = 900, sizeBytes = 1L, sectionKey = "sec-2")

            val day102 = LibraryGrowthDayRecord(epochDay = 102L, added = 3L, removed = 1L, sizeDeltaBytes = 200L)
            val day105 = LibraryGrowthDayRecord(epochDay = 105L, added = 0L, removed = 2L, sizeDeltaBytes = -200L)
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 10).shouldBeRight() shouldContainExactly listOf(day105, day102)
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 1).shouldBeRight() shouldContainExactly listOf(day105)
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 0).shouldBeRight().shouldBeEmpty()
            ctx.library.findDailyGrowth("srv-1", "sec-9", limit = 10).shouldBeRight().shouldBeEmpty()

            // A window keeps its deltas relative to the snapshot before it
            ctx.library
                .findDailyGrowth("srv-1", "sec-1", limit = 10, fromMs = 102L * dayMs, toMs = 103L * dayMs - 1L)
                .shouldBeRight() shouldContainExactly listOf(day102)
            ctx.library
                .findDailyGrowth("srv-1", "sec-1", limit = 10, fromMs = 104L * dayMs)
                .shouldBeRight() shouldContainExactly listOf(day105)
            ctx.library
                .findDailyGrowth("srv-1", "sec-1", limit = 10, toMs = 104L * dayMs)
                .shouldBeRight() shouldContainExactly listOf(day102)
            // Windows starting before the first snapshot, inside a day, and after the last one
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 10, fromMs = 0L).shouldBeRight() shouldContainExactly
                listOf(day105, day102)
            ctx.library
                .findDailyGrowth("srv-1", "sec-1", limit = 10, fromMs = 102L * dayMs + 1L, toMs = 103L * dayMs - 1L)
                .shouldBeRight() shouldContainExactly
                listOf(LibraryGrowthDayRecord(epochDay = 102L, added = 0L, removed = 1L, sizeDeltaBytes = -100L))
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 10, fromMs = 106L * dayMs).shouldBeRight().shouldBeEmpty()

            // The service returns days oldest first
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            LibraryQueryService(ctx.library)
                .getLibraryStats(principal = admin, sectionId = "sec-1")
                .shouldBeRight()
                .growth shouldContainExactly listOf(day102, day105)
            LibraryQueryService(ctx.library)
                .getLibraryStats(principal = admin, sectionId = "sec-1", limit = 1)
                .shouldBeRight()
                .growth shouldContainExactly listOf(day105)
        }
    }
}

private fun FunSpecRootScope.librarySnapshotCompactionTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository snapshot compaction") {
        test("compactSnapshots retains recent snapshots, compacts older days to last per UTC day, and preserves daily growth parity") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "mach-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            listOf("srv-1" to "sec-1", "srv-1" to "sec-2", "srv-2" to "sec-1").forEach { (serverId, sectionKey) ->
                ctx.library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = serverId,
                            sectionKey = sectionKey,
                            title = "$serverId-$sectionKey",
                            sectionType = "movie",
                            itemCount = 10,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
            }

            val dayMs = 86_400_000L

            suspend fun insertSnap(
                id: String,
                day: Long,
                offsetMs: Long,
                count: Int,
                sizeBytes: Long,
                serverId: String = "srv-1",
                sectionKey: String = "sec-1",
            ) {
                ctx.library
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = id,
                            serverId = serverId,
                            sectionKey = sectionKey,
                            capturedAtMs = day * dayMs + offsetMs,
                            itemCount = count,
                            childCount = 0,
                            leafCount = count,
                            totalSizeBytes = sizeBytes,
                            totalDurationMs = count * 1_000L,
                        ),
                    ).shouldBeRight()
            }

            // Old baseline day 100 (3 snapshots including timestamp tie -> keep id "d100-c")
            insertSnap("d100-a", day = 100, offsetMs = 1_000L, count = 50, sizeBytes = 5_000L)
            insertSnap("d100-b", day = 100, offsetMs = 5_000L, count = 50, sizeBytes = 5_000L)
            insertSnap("d100-c", day = 100, offsetMs = 5_000L, count = 50, sizeBytes = 5_000L)

            // Old day 102: monotonic additions 50 -> 52 -> 55 (keep "d102-c")
            insertSnap("d102-a", day = 102, offsetMs = 1_000L, count = 52, sizeBytes = 5_200L)
            insertSnap("d102-b", day = 102, offsetMs = 2_000L, count = 54, sizeBytes = 5_400L)
            insertSnap("d102-c", day = 102, offsetMs = dayMs - 1L, count = 55, sizeBytes = 5_500L)

            // Old day 104: monotonic removals 55 -> 53 -> 51 (keep "d104-b")
            insertSnap("d104-a", day = 104, offsetMs = 1_000L, count = 53, sizeBytes = 5_300L)
            insertSnap("d104-b", day = 104, offsetMs = 9_000L, count = 51, sizeBytes = 5_100L)

            // Cutoff day 120 (mid-day cutoff = day 120 + 12h): must NOT partially compact day 120!
            insertSnap("d120-a", day = 120, offsetMs = 1_000L, count = 52, sizeBytes = 5_200L)
            insertSnap("d120-b", day = 120, offsetMs = 2_000L, count = 53, sizeBytes = 5_300L)
            insertSnap("d120-c", day = 120, offsetMs = 50_000_000L, count = 54, sizeBytes = 5_400L)

            // Recent day 125 (< 30d window): keep ALL snapshots
            insertSnap("d125-a", day = 125, offsetMs = 1_000L, count = 55, sizeBytes = 5_500L)
            insertSnap("d125-b", day = 125, offsetMs = 2_000L, count = 56, sizeBytes = 5_600L)

            // Other section & other server on old day 102: each keeps its own last snapshot
            insertSnap("s1-sec2-a", day = 102, offsetMs = 1_000L, count = 10, sizeBytes = 100L, sectionKey = "sec-2")
            insertSnap("s1-sec2-b", day = 102, offsetMs = 2_000L, count = 12, sizeBytes = 120L, sectionKey = "sec-2")
            insertSnap("s2-sec1-a", day = 102, offsetMs = 1_000L, count = 20, sizeBytes = 200L, serverId = "srv-2")
            insertSnap("s2-sec1-b", day = 102, offsetMs = 2_000L, count = 21, sizeBytes = 210L, serverId = "srv-2")

            val fullGrowthBefore = ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 20).shouldBeRight()
            val windowedGrowthBefore =
                ctx.library
                    .findDailyGrowth("srv-1", "sec-1", limit = 20, fromMs = 102L * dayMs, toMs = 125L * dayMs + dayMs)
                    .shouldBeRight()

            // Cutoff mid-way through day 120 -> aligns to start of day 120 (120 * dayMs)
            val cutoffMs = 120L * dayMs + 12L * 3_600_000L
            // Deletions: d100 (2) + d102 (2) + d104 (1) + s1-sec2 (1) + s2-sec1 (1) = 7
            ctx.library.compactSnapshots(cutoffMs).shouldBeRight() shouldBe 7
            // Second run is idempotent
            ctx.library.compactSnapshots(cutoffMs).shouldBeRight() shouldBe 0

            val remainingSec1 = ctx.library.findSnapshots("srv-1", "sec-1", limit = 50).shouldBeRight().map { it.id }
            remainingSec1 shouldContainExactly
                listOf(
                    "d125-b",
                    "d125-a",
                    "d120-c",
                    "d120-b",
                    "d120-a",
                    "d104-b",
                    "d102-c",
                    "d100-c",
                )
            ctx.library.findSnapshots("srv-1", "sec-2", limit = 10).shouldBeRight().map { it.id } shouldContainExactly
                listOf("s1-sec2-b")
            ctx.library.findSnapshots("srv-2", "sec-1", limit = 10).shouldBeRight().map { it.id } shouldContainExactly
                listOf("s2-sec1-b")

            // Daily growth is identical before and after compaction (including baseline before window!)
            ctx.library.findDailyGrowth("srv-1", "sec-1", limit = 20).shouldBeRight() shouldContainExactly fullGrowthBefore
            ctx.library
                .findDailyGrowth("srv-1", "sec-1", limit = 20, fromMs = 102L * dayMs, toMs = 125L * dayMs + dayMs)
                .shouldBeRight() shouldContainExactly windowedGrowthBefore
        }
    }
}

private fun FunSpecRootScope.staleMediaTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository stale media hygiene") {
        test("cross-references media_items_cache against playback_history for stale and unwatched media") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            val section =
                LibrarySectionRecord(
                    serverId = "srv-1",
                    sectionKey = "sec-movies",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 4,
                    leafCount = 4,
                    updatedAtMs = 10_000L,
                )
            ctx.library.upsertSection(section).shouldBeRight()

            val dayMs = 86_400_000L
            val nowMs = 1_000L * dayMs
            ctx.library.upsertMediaItems(buildStaleTestCacheItems(nowMs, dayMs)).shouldBeRight() shouldBe 4
            seedStaleTestHistory(ctx, nowMs, dayMs)

            val queryService = LibraryQueryService(ctx.library, clock = { nowMs })
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

            // 180d threshold sorted by size_desc -> mov-stale-large (35 GB), mov-never-medium (15 GB), mov-never-oldest (8 GB)
            val stale180 =
                queryService
                    .getStaleMedia(
                        principal = admin,
                        sectionId = "sec-movies",
                        unwatchedDays = 180,
                        sortRaw = "size_desc",
                    ).shouldBeRight()
            stale180.report.totalStaleCount shouldBe 3
            stale180.report.neverPlayedCount shouldBe 2
            stale180.report.totalReclaimableBytes shouldBe 58_000_000_000L
            stale180.report.items.map { it.item.ratingKey } shouldContainExactly
                listOf("mov-stale-large", "mov-never-medium", "mov-never-oldest")
            stale180.report.items.first().playCount shouldBe 2L
            stale180.report.items.first().lastPlayedAtMs shouldBe (nowMs - 200L * dayMs)

            // Sorted by age_desc (Oldest first) -> mov-never-oldest, mov-never-medium, mov-stale-large
            val staleOldest =
                queryService
                    .getStaleMedia(
                        principal = admin,
                        sectionId = "sec-movies",
                        unwatchedDays = 180,
                        sortRaw = "age_desc",
                    ).shouldBeRight()
            staleOldest.report.items.map { it.item.ratingKey } shouldContainExactly
                listOf("mov-never-oldest", "mov-never-medium", "mov-stale-large")

            // USER principals never see the report
            queryService
                .getStaleMedia(
                    principal = admin.copy(role = MiruRole.USER, linkedMediaUserIds = setOf("u-1")),
                    sectionId = "sec-movies",
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // Never played only (unwatchedDays = 0)
            val neverPlayed =
                queryService
                    .getStaleMedia(
                        principal = admin,
                        sectionId = "sec-movies",
                        unwatchedDays = 0,
                        sortRaw = "size_desc",
                    ).shouldBeRight()
            neverPlayed.report.totalStaleCount shouldBe 2
            neverPlayed.report.neverPlayedCount shouldBe 2
            neverPlayed.report.totalReclaimableBytes shouldBe 23_000_000_000L
            neverPlayed.report.items.map { it.item.ratingKey } shouldContainExactly
                listOf("mov-never-medium", "mov-never-oldest")

            // Direct repository sort modes (SIZE_ASC, AGE_ASC, and limit=0 summary-only)
            ctx.library
                .findStaleMedia(
                    serverId = "srv-1",
                    sectionKey = "sec-movies",
                    unwatchedCutoffMs = nowMs - 180L * dayMs,
                    sort = StaleMediaSort.SIZE_ASC,
                ).shouldBeRight()
                .items
                .map { it.item.ratingKey } shouldContainExactly
                listOf("mov-never-oldest", "mov-never-medium", "mov-stale-large")

            ctx.library
                .findStaleMedia(
                    serverId = "srv-1",
                    sectionKey = "sec-movies",
                    unwatchedCutoffMs = nowMs - 180L * dayMs,
                    sort = StaleMediaSort.AGE_ASC,
                ).shouldBeRight()
                .items
                .map { it.item.ratingKey } shouldContainExactly
                listOf("mov-stale-large", "mov-never-medium", "mov-never-oldest")

            val summaryOnly =
                ctx.library
                    .findStaleMedia(
                        serverId = "srv-1",
                        sectionKey = "sec-movies",
                        unwatchedCutoffMs = nowMs - 180L * dayMs,
                        limit = 0,
                    ).shouldBeRight()
            summaryOnly.items.shouldBeEmpty()
            summaryOnly.totalStaleCount shouldBe 3
            summaryOnly.neverPlayedCount shouldBe 2
            summaryOnly.totalReclaimableBytes shouldBe 58_000_000_000L
        }
    }
}

private fun buildStaleTestCacheItems(
    nowMs: Long,
    dayMs: Long,
): List<MediaItemCacheRecord> =
    listOf(
        MediaItemCacheRecord(
            serverId = "srv-1",
            ratingKey = "mov-recent",
            sectionKey = "sec-movies",
            mediaType = "movie",
            title = "Watched Recently",
            year = 2024,
            tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
            addedAtMs = nowMs - 400L * dayMs,
            updatedAtMs = nowMs,
        ),
        MediaItemCacheRecord(
            serverId = "srv-1",
            ratingKey = "mov-stale-large",
            sectionKey = "sec-movies",
            mediaType = "movie",
            title = "Stale Large",
            year = 2019,
            thumbPath = "/library/metadata/mov-stale-large/thumb",
            tech = MediaItemTechRecord(fileSizeBytes = 35_000_000_000L, videoResolution = "4k", videoCodec = "hevc"),
            addedAtMs = nowMs - 500L * dayMs,
            updatedAtMs = nowMs,
        ),
        MediaItemCacheRecord(
            serverId = "srv-1",
            ratingKey = "mov-never-medium",
            sectionKey = "sec-movies",
            mediaType = "movie",
            title = "Never Watched Medium",
            year = 2021,
            tech = MediaItemTechRecord(fileSizeBytes = 15_000_000_000L, videoResolution = "1080p", videoCodec = "h264"),
            addedAtMs = nowMs - 300L * dayMs,
            updatedAtMs = nowMs,
        ),
        MediaItemCacheRecord(
            serverId = "srv-1",
            ratingKey = "mov-never-oldest",
            sectionKey = "sec-movies",
            mediaType = "movie",
            title = "Never Watched Oldest",
            year = 1995,
            tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L, videoResolution = "1080p"),
            addedAtMs = nowMs - 800L * dayMs,
            updatedAtMs = nowMs,
        ),
    )

private suspend fun seedStaleTestHistory(
    ctx: ContractContext,
    nowMs: Long,
    dayMs: Long,
) {
    ctx.history
        .insert(
            sampleHistory(
                id = "h-recent",
                userId = "u-1",
                ratingKey = "mov-recent",
                startedAtMs = nowMs - 10L * dayMs - 3_600_000L,
                stoppedAtMs = nowMs - 10L * dayMs,
            ),
        ).shouldBeRight()
    ctx.history
        .insert(
            sampleHistory(
                id = "h-stale-1",
                userId = "u-1",
                ratingKey = "mov-stale-large",
                startedAtMs = nowMs - 250L * dayMs - 3_600_000L,
                stoppedAtMs = nowMs - 250L * dayMs,
            ),
        ).shouldBeRight()
    ctx.history
        .insert(
            sampleHistory(
                id = "h-stale-2",
                userId = "u-1",
                ratingKey = "mov-stale-large",
                startedAtMs = nowMs - 200L * dayMs - 3_600_000L,
                stoppedAtMs = nowMs - 200L * dayMs,
            ),
        ).shouldBeRight()
}

private fun FunSpecRootScope.staleMediaOrderingTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository stale media ordering") {
        test("keeps the totals, sort orders, tie-breaks and pages of the stale media report") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()
            val dayMs = 86_400_000L
            val nowMs = 1_000L * dayMs
            val cutoffMs = nowMs - 180L * dayMs
            val items = buildStaleOrderingItems(nowMs, dayMs)
            ctx.library.upsertMediaItems(items).shouldBeRight() shouldBe items.size
            seedStaleOrderingHistory(ctx, nowMs, dayMs)

            suspend fun report(
                sort: StaleMediaSort,
                limit: Int = 100,
                unwatchedCutoffMs: Long? = cutoffMs,
                neverPlayedOnly: Boolean = false,
                offset: Int = 0,
            ): StaleMediaReportRecord =
                ctx.library
                    .findStaleMedia("srv-1", "sec-stale", unwatchedCutoffMs, neverPlayedOnly, sort, limit, offset)
                    .shouldBeRight()

            // Ties on size or age fall back to when items were added, then to the rating key
            val expectedOrders =
                mapOf(
                    StaleMediaSort.SIZE_DESC to "a b c h i f n j k m l d e",
                    StaleMediaSort.SIZE_ASC to "d e l k m j n f h i a b c",
                    StaleMediaSort.AGE_DESC to "n d e i a b c f k m l h j",
                    StaleMediaSort.AGE_ASC to "j h l k m f c a b i n d e",
                ).mapValues { (_, keys) -> keys.split(" ").map { "st-$it" } }
            for ((sort, keys) in expectedOrders) {
                for (limit in listOf(100, 13, 4, 1)) {
                    val page = report(sort, limit)
                    page.items.map { it.item.ratingKey } shouldContainExactly keys.take(limit)
                    page.totalStaleCount shouldBe 13
                    page.neverPlayedCount shouldBe 8
                    page.totalReclaimableBytes shouldBe 61_000_000_000L
                }
            }

            // Every column of each item, with the count and the last of its plays on srv-1 alone
            val playsOnServer =
                mapOf(
                    "st-f" to (2L to nowMs - 260L * dayMs),
                    "st-h" to (3L to nowMs - 190L * dayMs),
                    "st-j" to (1L to cutoffMs),
                    "st-k" to (1L to nowMs - 200L * dayMs),
                    "st-m" to (1L to nowMs - 200L * dayMs),
                )
            val itemsByKey = items.filter { it.serverId == "srv-1" }.associateBy { it.ratingKey }
            report(StaleMediaSort.SIZE_DESC).items shouldContainExactly
                expectedOrders.getValue(StaleMediaSort.SIZE_DESC).map { key ->
                    StaleMediaItemRecord(
                        item = itemsByKey.getValue(key),
                        playCount = playsOnServer[key]?.first ?: 0L,
                        lastPlayedAtMs = playsOnServer[key]?.second,
                    )
                }

            report(StaleMediaSort.AGE_DESC, limit = 0) shouldBe
                StaleMediaReportRecord(
                    items = emptyList(),
                    totalStaleCount = 13,
                    totalReclaimableBytes = 61_000_000_000L,
                    neverPlayedCount = 8,
                )

            // Offset pagination walks every stale item without gaps or duplicates and keeps totals past the end
            val pagedKeys = mutableListOf<String>()
            var offset = 0
            while (offset < 13) {
                val page = report(StaleMediaSort.SIZE_DESC, limit = 4, offset = offset)
                page.totalStaleCount shouldBe 13
                page.neverPlayedCount shouldBe 8
                page.totalReclaimableBytes shouldBe 61_000_000_000L
                pagedKeys += page.items.map { it.item.ratingKey }
                offset += 4
            }
            pagedKeys shouldContainExactly expectedOrders.getValue(StaleMediaSort.SIZE_DESC)

            report(StaleMediaSort.SIZE_DESC, limit = 4, offset = 50) shouldBe
                StaleMediaReportRecord(
                    items = emptyList(),
                    totalStaleCount = 13,
                    totalReclaimableBytes = 61_000_000_000L,
                    neverPlayedCount = 8,
                )

            val neverPlayed = report(StaleMediaSort.SIZE_DESC, unwatchedCutoffMs = null, neverPlayedOnly = true)
            neverPlayed.items.map { it.item.ratingKey } shouldContainExactly
                listOf("st-a", "st-b", "st-c", "st-i", "st-n", "st-l", "st-d", "st-e")
            neverPlayed.totalStaleCount shouldBe 8
            neverPlayed.neverPlayedCount shouldBe 8
            neverPlayed.totalReclaimableBytes shouldBe 42_000_000_000L

            val unplayed = report(StaleMediaSort.AGE_DESC, limit = 3, unwatchedCutoffMs = null)
            unplayed.items.map { it.item.ratingKey } shouldContainExactly listOf("st-n", "st-d", "st-e")
            unplayed.totalStaleCount shouldBe 8
            unplayed.neverPlayedCount shouldBe 8
            unplayed.totalReclaimableBytes shouldBe 42_000_000_000L

            ctx.library.findStaleMedia("srv-1", "sec-empty", cutoffMs).shouldBeRight() shouldBe
                StaleMediaReportRecord(items = emptyList(), totalStaleCount = 0, totalReclaimableBytes = 0L, neverPlayedCount = 0)
            ctx.library.findStaleMedia("srv-1", "sec-empty", cutoffMs, limit = 10, offset = 5).shouldBeRight() shouldBe
                StaleMediaReportRecord(items = emptyList(), totalStaleCount = 0, totalReclaimableBytes = 0L, neverPlayedCount = 0)
        }
    }
}

private fun FunSpecRootScope.crossLibraryRecentTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository cross-library recently added") {
        test("returns recently added items across allowed server/section pairs with deterministic tie-breaking") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2")).shouldBeRight()

            fun item(
                serverId: String,
                sectionKey: String,
                ratingKey: String,
                addedAtMs: Long,
            ) = MediaItemCacheRecord(
                serverId = serverId,
                ratingKey = ratingKey,
                sectionKey = sectionKey,
                mediaType = "movie",
                title = "Item $serverId-$ratingKey",
                addedAtMs = addedAtMs,
                updatedAtMs = addedAtMs,
            )

            ctx.library
                .upsertMediaItems(
                    listOf(
                        item("srv-1", "sec-1", "rk-a", 1_000L),
                        item("srv-1", "sec-2", "rk-b", 3_000L),
                        item("srv-2", "sec-1", "rk-c", 2_000L),
                        item("srv-1", "sec-1", "rk-d", 2_000L),
                        item("srv-2", "sec-2", "rk-e", 4_000L),
                    ),
                ).shouldBeRight()

            ctx.library.findRecentlyAddedAcrossSections(emptySet(), limit = 10).shouldBeRight().shouldBeEmpty()
            ctx.library.findRecentlyAddedAcrossSections(setOf("srv-1" to "sec-1"), limit = 0).shouldBeRight().shouldBeEmpty()

            val all =
                ctx.library
                    .findRecentlyAddedAcrossSections(
                        sections = setOf("srv-1" to "sec-1", "srv-1" to "sec-2", "srv-2" to "sec-1", "srv-2" to "sec-2"),
                        limit = 10,
                    ).shouldBeRight()
            all.map { it.serverId to it.ratingKey } shouldContainExactly
                listOf(
                    "srv-2" to "rk-e",
                    "srv-1" to "rk-b",
                    "srv-1" to "rk-d",
                    "srv-2" to "rk-c",
                    "srv-1" to "rk-a",
                )

            val scoped =
                ctx.library
                    .findRecentlyAddedAcrossSections(
                        sections = setOf("srv-1" to "sec-1", "srv-2" to "sec-1"),
                        limit = 2,
                    ).shouldBeRight()
            scoped.map { it.serverId to it.ratingKey } shouldContainExactly
                listOf(
                    "srv-1" to "rk-d",
                    "srv-2" to "rk-c",
                )
        }
    }
}

private fun FunSpecRootScope.sectionHygieneSummaryTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository section hygiene summary") {
        test("summarizes stale media by section across all servers or a single server") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()
            val dayMs = 86_400_000L
            val nowMs = 1_000L * dayMs
            val cutoffMs = nowMs - 180L * dayMs

            val items = buildStaleOrderingItems(nowMs, dayMs)
            ctx.library.upsertMediaItems(items).shouldBeRight() shouldBe items.size
            seedStaleOrderingHistory(ctx, nowMs, dayMs)

            // Across all servers: srv-2/sec-stale (100 GB, 2 never played), srv-1/sec-stale (61 GB, 13 stale, 8 never played),
            // srv-1/sec-other (50 GB, 1 never played).
            ctx.library
                .summarizeStaleMediaBySection(
                    serverId = null,
                    unwatchedCutoffMs = cutoffMs,
                    neverPlayedOnly = false,
                ).shouldBeRight() shouldContainExactly
                listOf(
                    SectionStaleSummaryRecord(
                        serverId = "srv-2",
                        sectionKey = "sec-stale",
                        staleCount = 2,
                        reclaimableBytes = 100_000_000_000L,
                        neverPlayedCount = 2,
                    ),
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-stale",
                        staleCount = 13,
                        reclaimableBytes = 61_000_000_000L,
                        neverPlayedCount = 8,
                    ),
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-other",
                        staleCount = 1,
                        reclaimableBytes = 50_000_000_000L,
                        neverPlayedCount = 1,
                    ),
                )

            // Filtered to srv-1 only
            ctx.library
                .summarizeStaleMediaBySection(
                    serverId = "srv-1",
                    unwatchedCutoffMs = cutoffMs,
                    neverPlayedOnly = false,
                ).shouldBeRight() shouldContainExactly
                listOf(
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-stale",
                        staleCount = 13,
                        reclaimableBytes = 61_000_000_000L,
                        neverPlayedCount = 8,
                    ),
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-other",
                        staleCount = 1,
                        reclaimableBytes = 50_000_000_000L,
                        neverPlayedCount = 1,
                    ),
                )

            // Never played only (unwatchedCutoffMs = null, neverPlayedOnly = true)
            ctx.library
                .summarizeStaleMediaBySection(
                    serverId = "srv-1",
                    unwatchedCutoffMs = null,
                    neverPlayedOnly = true,
                ).shouldBeRight() shouldContainExactly
                listOf(
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-other",
                        staleCount = 1,
                        reclaimableBytes = 50_000_000_000L,
                        neverPlayedCount = 1,
                    ),
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-stale",
                        staleCount = 8,
                        reclaimableBytes = 42_000_000_000L,
                        neverPlayedCount = 8,
                    ),
                )

            // Null cutoff without neverPlayedOnly falls back to unplayed
            ctx.library
                .summarizeStaleMediaBySection(
                    serverId = "srv-1",
                    unwatchedCutoffMs = null,
                    neverPlayedOnly = false,
                ).shouldBeRight() shouldContainExactly
                listOf(
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-other",
                        staleCount = 1,
                        reclaimableBytes = 50_000_000_000L,
                        neverPlayedCount = 1,
                    ),
                    SectionStaleSummaryRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-stale",
                        staleCount = 8,
                        reclaimableBytes = 42_000_000_000L,
                        neverPlayedCount = 8,
                    ),
                )

            // Server with no stale items returns empty list
            ctx.library
                .summarizeStaleMediaBySection(
                    serverId = "srv-nonexistent",
                    unwatchedCutoffMs = cutoffMs,
                    neverPlayedOnly = false,
                ).shouldBeRight()
                .shouldBeEmpty()
        }
    }
}

private fun FunSpecRootScope.storageRoiSummaryTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository storage ROI summary") {
        test("summarizeStorageRoi aggregates disk footprint, archive/never-played bytes, and delivery stats") {
            val ctx = ctxProvider()
            val dayMs = 86_400_000L
            val nowMs = 2_000L * dayMs
            val window90dFromMs = nowMs - 90L * dayMs
            seedStorageRoiItems(ctx, nowMs, dayMs)
            seedStorageRoiHistory(ctx, nowMs, dayMs)

            val unknownBucket =
                StorageRoiBucketRecord("srv-1", "sec-movies", null, 1, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
            val fourKBucket =
                StorageRoiBucketRecord(
                    "srv-1",
                    "sec-movies",
                    "4k",
                    2,
                    80_000_000_000L,
                    50_000_000_000L,
                    0L,
                    30_000_000_000L,
                    30_000_000_000L,
                    2L,
                    7_200L,
                    1L,
                    1L,
                )

            // 90d window across all servers: m-1080-old is archive (played before 90d), m-4k-dormant is never played
            ctx.library.summarizeStorageRoi(fromMs = window90dFromMs).shouldBeRight() shouldContainExactly
                listOf(
                    unknownBucket,
                    StorageRoiBucketRecord(
                        "srv-1",
                        "sec-movies",
                        "1080",
                        1,
                        10_000_000_000L,
                        0L,
                        10_000_000_000L,
                        0L,
                        10_000_000_000L,
                        0L,
                        0L,
                        0L,
                        0L,
                    ),
                    fourKBucket,
                    StorageRoiBucketRecord(
                        "srv-2",
                        "sec-music",
                        null,
                        1,
                        50_000_000L,
                        50_000_000L,
                        0L,
                        0L,
                        0L,
                        1L,
                        300L,
                        0L,
                        0L,
                    ),
                )

            // All-time window filtered to srv-1 / sec-movies: m-1080-old becomes active, archive is 0
            ctx.library
                .summarizeStorageRoi(serverId = "srv-1", sectionKey = "sec-movies", fromMs = null)
                .shouldBeRight() shouldContainExactly
                listOf(
                    unknownBucket,
                    StorageRoiBucketRecord(
                        "srv-1",
                        "sec-movies",
                        "1080",
                        1,
                        10_000_000_000L,
                        10_000_000_000L,
                        0L,
                        0L,
                        0L,
                        1L,
                        5_400L,
                        0L,
                        0L,
                    ),
                    fourKBucket,
                )

            // Unknown server returns empty list
            ctx.library.summarizeStorageRoi(serverId = "srv-missing", fromMs = null).shouldBeRight().shouldBeEmpty()
        }
    }
}

private suspend fun seedStorageRoiItems(
    ctx: ContractContext,
    nowMs: Long,
    dayMs: Long,
) {
    ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
    ctx.servers.upsert(sampleServer(id = "srv-2")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "ext-1")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "ext-2")).shouldBeRight()

    ctx.library.upsertMediaItems(
        listOf(
            // srv-1 / sec-movies: active + dormant 4K, old-play 1080p, and null-size unknown
            MediaItemCacheRecord(
                serverId = "srv-1",
                ratingKey = "m-4k-active",
                sectionKey = "sec-movies",
                mediaType = "movie",
                title = "Dune 4K",
                tech = MediaItemTechRecord(fileSizeBytes = 50_000_000_000L, videoResolution = "4k"),
                addedAtMs = nowMs - 200L * dayMs,
                updatedAtMs = nowMs,
            ),
            MediaItemCacheRecord(
                serverId = "srv-1",
                ratingKey = "m-4k-dormant",
                sectionKey = "sec-movies",
                mediaType = "movie",
                title = "Unwatched 4K",
                tech = MediaItemTechRecord(fileSizeBytes = 30_000_000_000L, videoResolution = "4k"),
                addedAtMs = nowMs - 200L * dayMs,
                updatedAtMs = nowMs,
            ),
            MediaItemCacheRecord(
                serverId = "srv-1",
                ratingKey = "m-1080-old",
                sectionKey = "sec-movies",
                mediaType = "movie",
                title = "Old Play 1080p",
                tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                addedAtMs = nowMs - 400L * dayMs,
                updatedAtMs = nowMs,
            ),
            MediaItemCacheRecord(
                serverId = "srv-1",
                ratingKey = "m-unknown-zero",
                sectionKey = "sec-movies",
                mediaType = "movie",
                title = "Unknown Size",
                tech = MediaItemTechRecord(fileSizeBytes = null, videoResolution = null),
                addedAtMs = nowMs - 10L * dayMs,
                updatedAtMs = nowMs,
            ),
            MediaItemCacheRecord(
                serverId = "srv-2",
                ratingKey = "t-flac-1",
                sectionKey = "sec-music",
                mediaType = "track",
                title = "Track One",
                tech = MediaItemTechRecord(fileSizeBytes = 50_000_000L, videoResolution = null, audioCodec = "flac"),
                addedAtMs = nowMs - 50L * dayMs,
                updatedAtMs = nowMs,
            ),
        ),
    ).shouldBeRight() shouldBe 5
}

private suspend fun seedStorageRoiHistory(
    ctx: ContractContext,
    nowMs: Long,
    dayMs: Long,
) {
    // Two plays on m-4k-active within 90d (total 7200s): 1 audio-only transcode (video copy), 1 downscaled 4K->1080p
    ctx.history.insert(
        sampleHistory(
            id = "h-1",
            serverId = "srv-1",
            userId = "u-1",
            ratingKey = "m-4k-active",
            sectionKey = "sec-movies",
            streamDecision = "transcode",
            startedAtMs = nowMs - 10L * dayMs,
            stoppedAtMs = nowMs - 10L * dayMs + 3_600_000L,
        ).let { base ->
            base.copy(
                watchedDurationSec = 3_600,
                streamTech = base.streamTech.copy(videoDecision = "copy", videoResolution = "4k"),
            )
        },
    ).shouldBeRight()
    ctx.history.insert(
        sampleHistory(
            id = "h-2",
            serverId = "srv-1",
            userId = "u-1",
            ratingKey = "m-4k-active",
            sectionKey = "sec-movies",
            streamDecision = "transcode",
            startedAtMs = nowMs - 5L * dayMs,
            stoppedAtMs = nowMs - 5L * dayMs + 3_600_000L,
        ).let { base ->
            base.copy(
                watchedDurationSec = 3_600,
                streamTech =
                    base.streamTech.copy(
                        videoDecision = "transcode",
                        videoResolution = "4k",
                        transcodeVideoResolution = "1080",
                    ),
            )
        },
    ).shouldBeRight()
    ctx.history.insert(
        sampleHistory(
            id = "h-3",
            serverId = "srv-1",
            userId = "u-1",
            ratingKey = "m-1080-old",
            sectionKey = "sec-movies",
            startedAtMs = nowMs - 200L * dayMs,
            stoppedAtMs = nowMs - 200L * dayMs + 5_400_000L,
        ).copy(watchedDurationSec = 5_400),
    ).shouldBeRight()
    ctx.history.insert(
        sampleHistory(
            id = "h-4",
            serverId = "srv-2",
            userId = "u-2",
            ratingKey = "t-flac-1",
            sectionKey = "sec-music",
            mediaType = "track",
            startedAtMs = nowMs - 2L * dayMs,
            stoppedAtMs = nowMs - 2L * dayMs + 300_000L,
        ).copy(watchedDurationSec = 300),
    ).shouldBeRight()
}

private fun buildStaleOrderingItems(
    nowMs: Long,
    dayMs: Long,
): List<MediaItemCacheRecord> {
    fun item(
        ratingKey: String,
        gigabytes: Long?,
        addedDaysAgo: Long,
        serverId: String = "srv-1",
        sectionKey: String = "sec-stale",
    ) = MediaItemCacheRecord(
        serverId = serverId,
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        mediaType = "movie",
        title = "Movie $ratingKey",
        year = 2000 + (addedDaysAgo % 20).toInt(),
        thumbPath = "/library/metadata/$ratingKey/thumb",
        durationMs = 5_400_000L + addedDaysAgo,
        tech =
            MediaItemTechRecord(
                fileSizeBytes = gigabytes?.let { it * 1_000_000_000L },
                videoResolution = "1080p",
                videoCodec = "h264",
                audioCodec = "aac",
            ),
        addedAtMs = nowMs - addedDaysAgo * dayMs,
        updatedAtMs = nowMs,
    )

    // Out of rating key order, so no tie can fall back to the order the rows were written in
    return listOf(
        item("st-m", 2, 250),
        item("st-b", 10, 400),
        item("st-e", 0, 500),
        item("st-a", 10, 400),
        item("st-k", 2, 250),
        item("st-d", null, 500),
        item("st-n", 4, 500),
        item("st-c", 10, 300),
        item("st-i", 7, 450),
        item("st-h", 7, 700).copy(mediaType = "episode", parentTitle = "Season 1", grandparentTitle = "Show H"),
        item("st-f", 5, 350),
        item("st-l", 1, 200),
        item("st-j", 3, 365),
        item("st-g", 5, 600),
        item("st-other", 50, 900, sectionKey = "sec-other"),
        item("st-a", 50, 900, serverId = "srv-2"),
        item("st-x", 50, 900, serverId = "srv-2"),
    )
}

private suspend fun seedStaleOrderingHistory(
    ctx: ContractContext,
    nowMs: Long,
    dayMs: Long,
) {
    val plays =
        listOf(
            Triple("srv-1", "st-f", 300L),
            Triple("srv-1", "st-f", 260L),
            Triple("srv-1", "st-g", 100L),
            Triple("srv-1", "st-h", 650L),
            Triple("srv-1", "st-h", 400L),
            Triple("srv-1", "st-h", 190L),
            Triple("srv-1", "st-j", 180L),
            Triple("srv-1", "st-k", 200L),
            Triple("srv-1", "st-m", 200L),
            // Recent plays of the same rating keys on another server leave the srv-1 items stale
            Triple("srv-2", "st-h", 10L),
            Triple("srv-2", "st-i", 5L),
        )
    plays.forEachIndexed { index, (serverId, ratingKey, daysAgo) ->
        val stoppedAtMs = nowMs - daysAgo * dayMs
        ctx.history
            .insert(
                sampleHistory(
                    id = "h-stale-order-$index",
                    serverId = serverId,
                    userId = if (serverId == "srv-1") "u-1" else "u-2",
                    ratingKey = ratingKey,
                    startedAtMs = stoppedAtMs - 3_600_000L,
                    stoppedAtMs = stoppedAtMs,
                ),
            ).shouldBeRight()
    }
}

private fun FunSpecRootScope.queryIndexTests(ctxProvider: () -> ContractContext) {
    context("Query indexes") {
        test("indexes plays by when they stopped and by server and rating key, and library items by rating key") {
            val handle = ctxProvider().handle
            indexColumns(handle, "idx_playback_history_stopped_at") shouldContainExactly
                listOf("stopped_at_ms DESC", "id ASC")
            indexColumns(handle, "idx_playback_history_server_rating_stopped") shouldContainExactly
                listOf("server_id ASC", "rating_key ASC", "stopped_at_ms DESC")
            indexColumns(handle, "idx_media_items_cache_rating_key") shouldContainExactly
                listOf("rating_key ASC", "server_id ASC", "section_key ASC")
            indexColumns(handle, "idx_media_items_cache_server_grandparent_key") shouldContainExactly
                listOf("server_id ASC", "grandparent_rating_key ASC", "rating_key ASC")
            indexColumns(handle, "idx_media_items_cache_server_grandparent_title") shouldContainExactly
                listOf("server_id ASC", "grandparent_title ASC", "section_key ASC", "grandparent_rating_key ASC")
            indexColumns(handle, "idx_playback_history_server_grandparent_title") shouldContainExactly emptyList()
            indexColumns(handle, "idx_history_media_dim_type_grandparent").size shouldBe 3
        }
    }
}

private fun FunSpecRootScope.cascadeTests(ctxProvider: () -> ContractContext) {
    context("Foreign key cascades") {
        test("deleting a media server cascades across all child tables") {
            val ctx = ctxProvider()
            val server = sampleServer(id = "srv-cascade")
            val user = sampleUser(id = "u-cascade", serverId = server.id)
            ctx.servers.upsert(server).shouldBeRight()
            ctx.users.upsert(user).shouldBeRight()
            ctx.sessions.upsert(sampleSession(serverId = server.id, sessionKey = "s1", ratingKey = "r1", userId = user.id)).shouldBeRight()
            ctx.history.insert(sampleHistory(id = "h1", serverId = server.id, userId = user.id, ratingKey = "r1")).shouldBeRight()
            ctx.library.upsertSection(
                LibrarySectionRecord(
                    serverId = server.id,
                    sectionKey = "sec-1",
                    title = "Anime",
                    sectionType = "show",
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
            ctx.library.insertSnapshot(sampleSnapshot(id = "sn-1", serverId = server.id, sectionKey = "sec-1", capturedAtMs = 1_000L))
                .shouldBeRight()
            ctx.library.upsertMediaItems(
                listOf(
                    MediaItemCacheRecord(
                        serverId = server.id,
                        ratingKey = "r1",
                        sectionKey = "sec-1",
                        mediaType = "show",
                        title = "Spy x Family",
                        addedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ),
            ).shouldBeRight()

            ctx.servers.delete(server.id).shouldBeRight() shouldBe true

            ctx.users.findByServer(server.id).shouldBeRight() shouldHaveSize 0
            ctx.sessions.findByServer(server.id).shouldBeRight() shouldHaveSize 0
            ctx.history.query(HistoryFilter(serverId = server.id)).shouldBeRight().totalCount shouldBe 0L
            ctx.library.findSectionsByServer(server.id).shouldBeRight() shouldHaveSize 0
            ctx.library.findSnapshots(server.id, "sec-1").shouldBeRight() shouldHaveSize 0
            ctx.library.findRecentlyAdded(server.id).shouldBeRight() shouldHaveSize 0
        }
    }
}

private data class DisconnectCascadeFixtureIds(
    val targetServerId: String,
    val survivorServerId: String,
    val survivorUserId: String,
    val accountId: String,
)

private suspend fun seedDisconnectCascadeFixtures(ctx: ContractContext): DisconnectCascadeFixtureIds {
    val target =
        sampleServer(id = "srv-target", name = "Target JF", machineId = "m-target")
            .copy(serverType = "jellyfin", encryptedToken = "v1:iv.secret", clientIdentifier = "dev-target", updatedAtMs = 100L)
    val survivor =
        sampleServer(id = "srv-keep", name = "Keep Plex", machineId = "m-keep")
            .copy(serverType = "plex", encryptedToken = "v1:iv.keep", clientIdentifier = "dev-keep", updatedAtMs = 200L)
    ctx.servers.upsert(target).shouldBeRight()
    ctx.servers.upsert(survivor).shouldBeRight()

    val targetUser = sampleUser(id = "u-target", serverId = target.id, externalUserId = "ext-t", username = "target_user")
    val survivorUser = sampleUser(id = "u-keep", serverId = survivor.id, externalUserId = "ext-k", username = "keep_user")
    ctx.users.upsert(targetUser).shouldBeRight()
    ctx.users.upsert(survivorUser).shouldBeRight()

    val acc =
        AuthAccountRecord(
            id = "acc-link",
            username = "viewer",
            usernameNormalized = "viewer",
            passwordHash = "hash",
            role = "USER",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )
    ctx.authAccounts.insert(acc).shouldBeRight()
    ctx.authAccounts.replaceLinkedMediaUserIds(acc.id, setOf(targetUser.id, survivorUser.id), 1_000L).shouldBeRight()

    ctx.sessions.upsert(sampleSession(serverId = target.id, sessionKey = "st-1", ratingKey = "rt-1", userId = targetUser.id))
        .shouldBeRight()
    ctx.sessions.upsert(sampleSession(serverId = survivor.id, sessionKey = "sk-1", ratingKey = "rk-1", userId = survivorUser.id))
        .shouldBeRight()

    ctx.history.insert(sampleHistory(id = "ht-1", serverId = target.id, userId = targetUser.id, ratingKey = "rt-1")).shouldBeRight()
    ctx.history.insert(sampleHistory(id = "ht-2", serverId = target.id, userId = targetUser.id, ratingKey = "rt-2")).shouldBeRight()
    ctx.history.insert(sampleHistory(id = "hk-1", serverId = survivor.id, userId = survivorUser.id, ratingKey = "rk-1")).shouldBeRight()

    ctx.library.upsertSection(
        LibrarySectionRecord(serverId = target.id, sectionKey = "lib-t1", title = "JF Movies", sectionType = "movie", updatedAtMs = 1_000L),
    ).shouldBeRight()
    ctx.library.upsertSection(
        LibrarySectionRecord(
            serverId = survivor.id,
            sectionKey = "lib-k1",
            title = "Plex Movies",
            sectionType = "movie",
            updatedAtMs = 1_000L,
        ),
    ).shouldBeRight()
    ctx.library.insertSnapshot(sampleSnapshot(id = "snt-1", serverId = target.id, sectionKey = "lib-t1", capturedAtMs = 1_000L))
        .shouldBeRight()
    ctx.library.upsertMediaItems(
        listOf(
            MediaItemCacheRecord(
                serverId = target.id,
                ratingKey = "rt-1",
                sectionKey = "lib-t1",
                mediaType = "movie",
                title = "Target Film",
                addedAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ),
    ).shouldBeRight()
    ctx.library.replaceUserLibraryAccess(
        target.id,
        listOf(UserLibraryAccessRecord(serverId = target.id, externalUserId = "ext-t", allLibraries = true, updatedAtMs = 1_000L)),
    ).shouldBeRight()
    ctx.library.replaceUserLibraryAccess(
        survivor.id,
        listOf(UserLibraryAccessRecord(serverId = survivor.id, externalUserId = "ext-k", allLibraries = true, updatedAtMs = 1_000L)),
    ).shouldBeRight()

    ctx.guardrails.upsert(
        GuardrailRuleRecord(
            ruleType = GuardrailRuleType.PAUSED_TIMEOUT,
            mode = GuardrailMode.WARN,
            thresholdInt = 15,
            message = "Paused",
            updatedAtMs = 1_000L,
            updatedBy = "admin",
        ),
    ).shouldBeRight()
    ctx.terminationAudit.insert(
        StreamTerminationAuditRecord(
            id = "aud-keep",
            createdAtMs = 1_000L,
            serverId = target.id,
            sessionId = "st-1",
            sessionKey = "st-1",
            source = TerminationAuditSource.MANUAL,
            action = TerminationAuditAction.TERMINATED,
            ruleType = null,
            actorAccountId = acc.id,
            actorName = "admin",
            targetUserId = targetUser.id,
            targetUsername = "target_user",
            mediaRatingKey = "rt-1",
            mediaTitle = "Target Film",
            streamDecision = "direct_play",
            videoResolution = "1080p",
            reason = "Test",
            errorDetail = null,
        ),
    ).shouldBeRight()

    return DisconnectCascadeFixtureIds(target.id, survivor.id, survivorUser.id, acc.id)
}

private fun FunSpecRootScope.disconnectAndRemoveCascadeTests(ctxProvider: () -> ContractContext) {
    context("Disconnect credential clearing and isolated cascade removal") {
        test("clearCredentials preserves row and history while deleting a disconnected server cascades only that server") {
            val ctx = ctxProvider()
            val ids = seedDisconnectCascadeFixtures(ctx)
            val targetId = ids.targetServerId
            val survivorId = ids.survivorServerId

            // 1. Disconnecting (clearCredentials) keeps server row + data counts, drops active token
            val cleared = ctx.servers.clearCredentials(targetId, updatedAtMs = 500L).shouldBeRight().shouldNotBeNull()
            cleared.encryptedToken.shouldBeNull()
            cleared.updatedAtMs shouldBe 500L
            ctx.servers.findAll().shouldBeRight().findActiveStoredServer("jellyfin").shouldBeNull()
            ctx.servers.countServerData(targetId).shouldBeRight() shouldBe ServerDataCounts(plays = 2L, users = 1L, libraries = 1L)
            ctx.servers.countAllServerData().shouldBeRight() shouldBe
                mapOf(
                    targetId to ServerDataCounts(plays = 2L, users = 1L, libraries = 1L),
                    survivorId to ServerDataCounts(plays = 1L, users = 1L, libraries = 1L),
                )

            // 2. Removing the target server deletes all of target's data across child tables, leaving survivor & global tables intact
            ctx.servers.delete(targetId).shouldBeRight() shouldBe true
            ctx.servers.findById(targetId).shouldBeRight().shouldBeNull()
            ctx.users.findByServer(targetId).shouldBeRight().shouldBeEmpty()
            ctx.sessions.findByServer(targetId).shouldBeRight().shouldBeEmpty()
            ctx.history.query(HistoryFilter(serverId = targetId)).shouldBeRight().totalCount shouldBe 0L
            ctx.library.findSectionsByServer(targetId).shouldBeRight().shouldBeEmpty()
            ctx.library.findSnapshots(targetId, "lib-t1").shouldBeRight().shouldBeEmpty()
            ctx.library.findRecentlyAdded(targetId).shouldBeRight().shouldBeEmpty()
            ctx.library.findUserLibraryAccessByServer(targetId).shouldBeRight().shouldBeEmpty()

            ctx.authAccounts.findLinkedMediaUserIds(ids.accountId).shouldBeRight() shouldContainExactly listOf(ids.survivorUserId)

            ctx.servers.findById(survivorId).shouldBeRight().shouldNotBeNull()
            ctx.users.findByServer(survivorId).shouldBeRight() shouldHaveSize 1
            ctx.sessions.findByServer(survivorId).shouldBeRight() shouldHaveSize 1
            ctx.history.query(HistoryFilter(serverId = survivorId)).shouldBeRight().totalCount shouldBe 1L
            ctx.library.findSectionsByServer(survivorId).shouldBeRight() shouldHaveSize 1
            ctx.library.findUserLibraryAccessByServer(survivorId).shouldBeRight() shouldHaveSize 1

            ctx.guardrails.findByRuleType(GuardrailRuleType.PAUSED_TIMEOUT).shouldBeRight().shouldNotBeNull()
            ctx.terminationAudit.query(TerminationAuditFilter()).shouldBeRight().totalCount shouldBe 1L
        }
    }
}

private fun FunSpecRootScope.authAccountLinkModeTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository media user link mode") {
        test("persists media user link mode, defaults it to MANUAL, and updates it with or without the links") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-link-mode")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "mu-1", serverId = "srv-link-mode", externalUserId = "10", username = "alice")).shouldBeRight()

            val local =
                AuthAccountRecord(
                    id = "acc-local",
                    username = "local",
                    usernameNormalized = "local",
                    passwordHash = "hash",
                    role = "USER",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val sso =
                local.copy(
                    id = "acc-sso",
                    username = "sso",
                    usernameNormalized = "sso",
                    passwordHash = "",
                    authProvider = "OIDC",
                    externalSubject = "sub-link-mode",
                    mediaUserLinkMode = "AUTO",
                )
            ctx.authAccounts.insert(local).shouldBeRight()
            ctx.authAccounts.insert(sso).shouldBeRight()

            ctx.authAccounts.findById("acc-local").shouldBeRight().shouldNotBeNull().mediaUserLinkMode shouldBe "MANUAL"
            ctx.authAccounts.findById("acc-sso").shouldBeRight().shouldNotBeNull().mediaUserLinkMode shouldBe "AUTO"

            // Replacing links without a mode (email sync) leaves the mode alone.
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-sso", setOf("mu-1"), createdAtMs = 2_000L).shouldBeRight()
            ctx.authAccounts.findById("acc-sso").shouldBeRight() shouldBe sso
            ctx.authAccounts.findLinkedMediaUserIds("acc-sso").shouldBeRight() shouldBe setOf("mu-1")

            // An admin edit sets links and mode together.
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-sso", emptySet(), createdAtMs = 3_000L, linkMode = "MANUAL").shouldBeRight()
            ctx.authAccounts.findById("acc-sso").shouldBeRight() shouldBe sso.copy(mediaUserLinkMode = "MANUAL", updatedAtMs = 3_000L)
            ctx.authAccounts.findLinkedMediaUserIds("acc-sso").shouldBeRight() shouldBe emptySet()

            ctx.authAccounts.updateMediaUserLinkMode("acc-sso", "AUTO", updatedAtMs = 4_000L).shouldBeRight() shouldBe
                sso.copy(updatedAtMs = 4_000L)
            ctx.authAccounts.updateMediaUserLinkMode("missing", "AUTO", updatedAtMs = 4_000L).shouldBeRight().shouldBeNull()

            // Email sync writes only while the account is still AUTO, so a concurrent admin edit wins.
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-sso", setOf("mu-1"), createdAtMs = 5_000L)
                .shouldBeRight() shouldBe true
            ctx.authAccounts.findLinkedMediaUserIds("acc-sso").shouldBeRight() shouldBe setOf("mu-1")
            ctx.authAccounts.findById("acc-sso").shouldBeRight() shouldBe sso.copy(updatedAtMs = 4_000L)
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-local", setOf("mu-1"), createdAtMs = 5_000L)
                .shouldBeRight() shouldBe false
            ctx.authAccounts.findLinkedMediaUserIds("acc-local").shouldBeRight() shouldBe emptySet()
        }
    }
}

private fun FunSpecRootScope.authAccountNameTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository person names") {
        test("linking moves the first alias to an account without a name and clears every linked alias") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-plex")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-jf", machineId = "machine-jf")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-other", machineId = "machine-other")).shouldBeRight()
            // Jellyfin's user was seen first, so its alias comes first.
            ctx.users.upsert(sampleUser(id = "mu-jf", serverId = "srv-jf", username = "vehkiya").copy(createdAtMs = 500L)).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "mu-plex", serverId = "srv-plex", username = "Vehkiya")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "mu-other", serverId = "srv-other", username = "other")).shouldBeRight()
            ctx.users.updateAlias("mu-plex", "Sergiu", updatedAtMs = 1_100L).shouldBeRight()
            ctx.users.updateAlias("mu-jf", "Serghei", updatedAtMs = 1_100L).shouldBeRight()
            ctx.users.updateAlias("mu-other", "Someone", updatedAtMs = 1_100L).shouldBeRight()
            val account =
                AuthAccountRecord(
                    id = "acc-person",
                    username = "person",
                    usernameNormalized = "person",
                    passwordHash = "hash",
                    role = "USER",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            ctx.authAccounts.insert(account).shouldBeRight()

            ctx.authAccounts.replaceLinkedMediaUserIds("acc-person", setOf("mu-plex", "mu-jf"), createdAtMs = 2_000L).shouldBeRight()
            ctx.authAccounts.findById("acc-person").shouldBeRight().shouldNotBeNull().displayName shouldBe "Serghei"
            ctx.users.findByIds(listOf("mu-plex", "mu-jf")).shouldBeRight().map { it.alias } shouldBe listOf(null, null)
            // Users the change does not link keep theirs.
            ctx.users.findById("mu-other").shouldBeRight()?.alias shouldBe "Someone"

            // An account that has a name keeps it; the alias of a user joining it is dropped, not kept out of sight.
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-person", setOf("mu-plex", "mu-jf", "mu-other"), createdAtMs = 3_000L)
                .shouldBeRight()
            ctx.authAccounts.findById("acc-person").shouldBeRight().shouldNotBeNull().displayName shouldBe "Serghei"
            ctx.users.findById("mu-other").shouldBeRight()?.alias.shouldBeNull()

            // Email sync of an AUTO account moves aliases the same way.
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-person", emptySet(), createdAtMs = 4_000L).shouldBeRight()
            ctx.users.updateAlias("mu-other", "Someone", updatedAtMs = 4_100L).shouldBeRight()
            ctx.authAccounts
                .insert(account.copy(id = "acc-auto", username = "auto", usernameNormalized = "auto", mediaUserLinkMode = "AUTO"))
                .shouldBeRight()
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-auto", setOf("mu-other"), createdAtMs = 5_000L)
                .shouldBeRight() shouldBe true
            ctx.authAccounts.findById("acc-auto").shouldBeRight().shouldNotBeNull().let {
                it.displayName shouldBe "Someone"
                it.updatedAtMs shouldBe 5_000L
            }
            ctx.users.findById("mu-other").shouldBeRight()?.alias.shouldBeNull()
        }

        test("sets an account's name only when it has none") {
            val ctx = ctxProvider()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-named",
                        username = "named",
                        usernameNormalized = "named",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            ctx.authAccounts.setDisplayNameIfUnset("acc-named", "Alice K", updatedAtMs = 2_000L).shouldBeRight() shouldBe true
            ctx.authAccounts.findById("acc-named").shouldBeRight().shouldNotBeNull().let {
                it.displayName shouldBe "Alice K"
                it.updatedAtMs shouldBe 2_000L
            }
            ctx.authAccounts.setDisplayNameIfUnset("acc-named", "Someone else", updatedAtMs = 3_000L).shouldBeRight() shouldBe false
            ctx.authAccounts.findById("acc-named").shouldBeRight()?.displayName shouldBe "Alice K"
            ctx.authAccounts.setDisplayNameIfUnset("missing", "Nobody", updatedAtMs = 3_000L).shouldBeRight() shouldBe false
        }
    }
}

private fun FunSpecRootScope.authAccountSelfLinkingTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository self-service linking") {
        test("enforces atomic outcomes, preserves aliases and SELF_VERIFIED links across AUTO relinks") {
            val ctx = ctxProvider()
            val plex =
                ctx.servers
                    .upsert(sampleServer(id = "srv-sl-plex", machineId = "mach-sl-plex").copy(allowSelfLinking = true))
                    .shouldBeRight()
            plex.allowSelfLinking shouldBe true
            // Upsert on existing machineId preserves allowSelfLinking
            ctx.servers
                .upsert(sampleServer(id = "srv-sl-plex", machineId = "mach-sl-plex").copy(allowSelfLinking = false))
                .shouldBeRight()
                .allowSelfLinking shouldBe true
            ctx.servers
                .updateSettings(
                    id = "srv-sl-plex",
                    allowSelfLinking = app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate.Set(false),
                    updatedAtMs = 2_000L,
                ).shouldBeRight()
                .shouldNotBeNull()
                .allowSelfLinking shouldBe false

            ctx.servers.upsert(sampleServer(id = "srv-sl-jf", machineId = "mach-sl-jf")).shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-sl-plex-1", serverId = "srv-sl-plex", externalUserId = "101", username = "p1"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-sl-plex-2", serverId = "srv-sl-plex", externalUserId = "102", username = "p2"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-sl-jf-1", serverId = "srv-sl-jf", externalUserId = "jf-1", username = "j1"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-sl-jf-2", serverId = "srv-sl-jf", externalUserId = "jf-2", username = "j2"))
                .shouldBeRight()
            ctx.users.updateAlias("mu-sl-jf-1", "Keep My Alias", updatedAtMs = 1_100L).shouldBeRight()

            val accA =
                AuthAccountRecord(
                    id = "acc-sl-a",
                    username = "sla",
                    usernameNormalized = "sla",
                    passwordHash = "hash",
                    role = "USER",
                    mediaUserLinkMode = "AUTO",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val accB =
                accA.copy(id = "acc-sl-b", username = "slb", usernameNormalized = "slb")
            val accDisabled =
                accA.copy(id = "acc-sl-dis", username = "sldis", usernameNormalized = "sldis", disabled = true)
            ctx.authAccounts.insert(accA).shouldBeRight()
            ctx.authAccounts.insert(accB).shouldBeRight()
            ctx.authAccounts.insert(accDisabled).shouldBeRight()

            // AccountNotFound & AccountDisabled
            ctx.authAccounts.addSelfVerifiedMediaUserLink("missing", "mu-sl-jf-1", "srv-sl-jf", 2_000L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AccountNotFound
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-dis", "mu-sl-jf-1", "srv-sl-jf", 2_000L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AccountDisabled

            // SelfLinkLocked blocks self-linking until unlocked
            ctx.authAccounts
                .updateAccount(id = "acc-sl-a", role = "USER", disabled = false, updatedAtMs = 1_500L, selfLinkLocked = true)
                .shouldBeRight()
                .shouldNotBeNull()
                .selfLinkLocked shouldBe true
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-jf-1", "srv-sl-jf", 2_000L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.SelfLinkLocked
            ctx.authAccounts
                .updateAccount(id = "acc-sl-a", role = "USER", disabled = false, updatedAtMs = 1_600L, selfLinkLocked = false)
                .shouldBeRight()
                .shouldNotBeNull()
                .selfLinkLocked shouldBe false

            // MediaUserUnavailable for missing user, wrong server, and deactivated user
            ctx.authAccounts
                .addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-missing", "srv-sl-jf", 2_000L)
                .shouldBeRight() shouldBe app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.MediaUserUnavailable
            ctx.authAccounts
                .addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-plex-1", "srv-sl-jf", 2_000L)
                .shouldBeRight() shouldBe app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.MediaUserUnavailable
            ctx.users
                .upsert(
                    sampleUser(id = "mu-sl-deact", serverId = "srv-sl-jf", externalUserId = "jf-deact", username = "jdeact")
                        .copy(deactivatedAtMs = 1_900L),
                ).shouldBeRight()
            ctx.authAccounts
                .addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-deact", "srv-sl-jf", 2_000L)
                .shouldBeRight() shouldBe app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.MediaUserUnavailable

            // Happy path Linked: does NOT mutate existing media user alias
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-jf-1", "srv-sl-jf", 2_000L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.Linked
            ctx.users.findById("mu-sl-jf-1").shouldBeRight()?.alias shouldBe "Keep My Alias"

            // Idempotent AlreadyLinked, AlreadyOwnedByAnotherAccount, AccountAlreadyLinkedOnServer
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-jf-1", "srv-sl-jf", 2_100L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AlreadyLinked
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-b", "mu-sl-jf-1", "srv-sl-jf", 2_200L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AlreadyOwnedByAnotherAccount
            ctx.authAccounts.addSelfVerifiedMediaUserLink("acc-sl-a", "mu-sl-jf-2", "srv-sl-jf", 2_300L).shouldBeRight() shouldBe
                app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AccountAlreadyLinkedOnServer

            // replaceLinkedMediaUserIdsIfAuto preserves SELF_VERIFIED on srv-sl-jf, skips mu-sl-jf-2, adds mu-sl-plex-1 as AUTO_EMAIL
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-sl-a", setOf("mu-sl-plex-1", "mu-sl-jf-2"), createdAtMs = 3_000L)
                .shouldBeRight() shouldBe true
            val links = ctx.authAccounts.findLinkedMediaUserLinks("acc-sl-a").shouldBeRight()
            links.associate { it.mediaUserId to it.linkSource } shouldBe
                mapOf(
                    "mu-sl-jf-1" to app.hononeko.miru.auth.MediaUserLinkSource.SELF_VERIFIED,
                    "mu-sl-plex-1" to app.hononeko.miru.auth.MediaUserLinkSource.AUTO_EMAIL,
                )
            // No-op repeat returns false
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-sl-a", setOf("mu-sl-plex-1"), createdAtMs = 3_100L)
                .shouldBeRight() shouldBe false
            // Removing AUTO_EMAIL keeps SELF_VERIFIED intact
            ctx.authAccounts
                .replaceLinkedMediaUserIdsIfAuto("acc-sl-a", emptySet(), createdAtMs = 3_200L)
                .shouldBeRight() shouldBe true
            ctx.authAccounts.findLinkedMediaUserLinks("acc-sl-a").shouldBeRight().map { it.mediaUserId } shouldBe listOf("mu-sl-jf-1")
        }
    }
}

private suspend fun verifyMediaUserLinkUniqueness(ctx: ContractContext) {
    ctx.authAccounts.replaceLinkedMediaUserIds("acc-2", setOf("mu-1", "mu-2"), createdAtMs = 2_500L).shouldBeRight()
    ctx.authAccounts.findLinkedMediaUserIds("acc-2").shouldBeRight() shouldBe setOf("mu-1", "mu-2")
    ctx.authAccounts.findAllMediaUserLinks().shouldBeRight() shouldBe mapOf("mu-1" to "acc-2", "mu-2" to "acc-2")
    ctx.authAccounts.findAccountIdByMediaUserId("mu-1").shouldBeRight() shouldBe "acc-2"
    ctx.authAccounts.findAccountIdByMediaUserId("mu-missing").shouldBeRight().shouldBeNull()
    ctx.authAccounts.findAccountIdsByMediaUserIds(listOf("mu-1", "mu-missing")).shouldBeRight() shouldBe mapOf("mu-1" to "acc-2")
    ctx.authAccounts.findAccountIdsByMediaUserIds(emptyList()).shouldBeRight() shouldBe emptyMap()

    // Enforces unique media_user_id ownership at the DB level
    ctx.authAccounts.replaceLinkedMediaUserIds("acc-1", setOf("mu-1"), createdAtMs = 2_600L).shouldBeLeft()

    ctx.authAccounts.replaceLinkedMediaUserIds("acc-2", setOf("mu-2"), createdAtMs = 3_000L).shouldBeRight()
    ctx.authAccounts.findLinkedMediaUserIds("acc-2").shouldBeRight() shouldBe setOf("mu-2")
    ctx.authAccounts.findAccountIdByMediaUserId("mu-1").shouldBeRight().shouldBeNull()
    // After unlinking from acc-2, acc-1 can claim mu-1
    ctx.authAccounts.replaceLinkedMediaUserIds("acc-1", setOf("mu-1"), createdAtMs = 3_100L).shouldBeRight()
    ctx.authAccounts.findAccountIdByMediaUserId("mu-1").shouldBeRight() shouldBe "acc-1"
}

private fun FunSpecRootScope.authAccountTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository") {
        test("persists accounts, linked media users, and cascades on media user or account deletion") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-auth")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-auth-2", machineId = "machine-auth-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "mu-1", serverId = "srv-auth", externalUserId = "10", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "mu-2", serverId = "srv-auth-2", externalUserId = "20", username = "bob")).shouldBeRight()

            val admin =
                AuthAccountRecord(
                    id = "acc-1",
                    username = "AdminUser",
                    usernameNormalized = "adminuser",
                    email = "admin@miru.local",
                    passwordHash = $$"$argon2id$v=19$m=1024,t=1,p=1$c2FsdA$aGFzaA",
                    role = "ADMIN",
                    disabled = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val viewer =
                AuthAccountRecord(
                    id = "acc-2",
                    username = "viewer",
                    usernameNormalized = "viewer",
                    passwordHash = $$"$argon2id$v=19$m=1024,t=1,p=1$c2FsdDI$aGFzaDI",
                    role = "USER",
                    disabled = true,
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )

            ctx.authAccounts.insert(admin).shouldBeRight() shouldBe admin
            ctx.authAccounts.insert(viewer).shouldBeRight() shouldBe viewer

            ctx.authAccounts.findById("acc-1").shouldBeRight() shouldBe admin
            ctx.authAccounts.findByNormalizedUsername("adminuser").shouldBeRight() shouldBe admin
            ctx.authAccounts.findAll().shouldBeRight() shouldContainExactly listOf(admin, viewer)
            ctx.authAccounts.count().shouldBeRight() shouldBe 2L
            ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 1L

            verifyMediaUserLinkUniqueness(ctx)

            // Deleting media servers cascades to users and auth_account_media_users
            ctx.servers.delete("srv-auth").shouldBeRight() shouldBe true
            ctx.servers.delete("srv-auth-2").shouldBeRight() shouldBe true
            ctx.authAccounts.findLinkedMediaUserIds("acc-2").shouldBeRight() shouldBe emptySet()

            ctx.authAccounts.delete("acc-2").shouldBeRight() shouldBe true
            ctx.authAccounts.delete("acc-2").shouldBeRight() shouldBe false
            ctx.authAccounts.findById("acc-2").shouldBeRight().shouldBeNull()
        }

        test("persists OIDC provider and external subject, supports lookup, and updates profile") {
            val ctx = ctxProvider()
            val oidcUser =
                AuthAccountRecord(
                    id = "acc-oidc-1",
                    username = "oidc.user",
                    usernameNormalized = "oidc.user",
                    email = "oidc@miru.local",
                    passwordHash = "",
                    role = "USER",
                    disabled = false,
                    authProvider = "OIDC",
                    externalSubject = "sub-abc-123",
                    roleMode = "AUTO",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val localWithNullSubject =
                AuthAccountRecord(
                    id = "acc-local-1",
                    username = "local1",
                    usernameNormalized = "local1",
                    passwordHash = "hash-1",
                    role = "ADMIN",
                    createdAtMs = 1_100L,
                    updatedAtMs = 1_100L,
                )
            val localWithNullSubject2 =
                AuthAccountRecord(
                    id = "acc-local-2",
                    username = "local2",
                    usernameNormalized = "local2",
                    passwordHash = "hash-2",
                    role = "USER",
                    createdAtMs = 1_200L,
                    updatedAtMs = 1_200L,
                )

            ctx.authAccounts.insert(oidcUser).shouldBeRight() shouldBe oidcUser
            // Multiple LOCAL rows with external_subject = NULL must be allowed by partial unique index
            ctx.authAccounts.insert(localWithNullSubject).shouldBeRight()
            ctx.authAccounts.insert(localWithNullSubject2).shouldBeRight()

            ctx.authAccounts.findByProviderAndSubject("OIDC", "sub-abc-123").shouldBeRight() shouldBe oidcUser
            ctx.authAccounts.findByProviderAndSubject("OIDC", "missing").shouldBeRight().shouldBeNull()

            val updated =
                ctx.authAccounts
                    .updateOidcProfile(
                        id = "acc-oidc-1",
                        username = "oidc.renamed",
                        usernameNormalized = "oidc.renamed",
                        email = "renamed@miru.local",
                        emailVerified = true,
                        role = "ADMIN",
                        updatedAtMs = 5_000L,
                    ).shouldBeRight()
            updated shouldBe
                oidcUser.copy(
                    username = "oidc.renamed",
                    usernameNormalized = "oidc.renamed",
                    email = "renamed@miru.local",
                    emailVerified = true,
                    role = "ADMIN",
                    updatedAtMs = 5_000L,
                )
            val unverified =
                localWithNullSubject.copy(id = "acc-local-3", usernameNormalized = "local3", role = "USER", emailVerified = false)
            ctx.authAccounts.insert(unverified).shouldBeRight()
            ctx.authAccounts.findById("acc-local-3").shouldBeRight().shouldNotBeNull().emailVerified shouldBe false
            ctx.authAccounts.findById("acc-local-1").shouldBeRight().shouldNotBeNull().emailVerified shouldBe null
            ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 2L
        }
    }
}

private fun FunSpecRootScope.authAccountRoleModeTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository role mode") {
        test("stores the role of an SSO sign-in only while the account is in AUTO role mode") {
            val ctx = ctxProvider()
            val account =
                AuthAccountRecord(
                    id = "acc-role-mode",
                    username = "sso.role",
                    usernameNormalized = "sso.role",
                    passwordHash = "",
                    role = "USER",
                    authProvider = "OIDC",
                    externalSubject = "sub-role-mode",
                    roleMode = "AUTO",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            ctx.authAccounts.insert(account).shouldBeRight()

            suspend fun signInAs(role: String) =
                ctx.authAccounts
                    .updateOidcProfile(
                        id = account.id,
                        username = "sso.renamed",
                        usernameNormalized = "sso.renamed",
                        email = "renamed@miru.local",
                        emailVerified = true,
                        role = role,
                        updatedAtMs = 2_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()

            suspend fun adminSets(
                role: String,
                roleMode: String?,
            ) = ctx.authAccounts
                .updateAccount(id = account.id, role = role, disabled = false, roleMode = roleMode, updatedAtMs = 3_000L)
                .shouldBeRight()
                .shouldNotBeNull()

            signInAs("ADMIN").role shouldBe "ADMIN"
            signInAs("USER").role shouldBe "USER"

            // The role an admin set stays, and the rest of the profile is still updated
            adminSets("ADMIN", "MANUAL").roleMode shouldBe "MANUAL"
            signInAs("USER") shouldBe
                account.copy(
                    username = "sso.renamed",
                    usernameNormalized = "sso.renamed",
                    email = "renamed@miru.local",
                    emailVerified = true,
                    role = "ADMIN",
                    roleMode = "MANUAL",
                    updatedAtMs = 2_000L,
                )

            // An update that does not mention the mode keeps it, and AUTO follows the sign-in again
            adminSets("ADMIN", null).roleMode shouldBe "MANUAL"
            adminSets("ADMIN", "AUTO").roleMode shouldBe "AUTO"
            signInAs("USER").role shouldBe "USER"
        }
    }
}

private fun FunSpecRootScope.authAccountLifecycleTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository lifecycle updates") {
        test("counts active admins separately and updates password hash, role, and disabled status") {
            val ctx = ctxProvider()
            val admin1 =
                AuthAccountRecord(
                    id = "acc-active-admin",
                    username = "activeadmin",
                    usernameNormalized = "activeadmin",
                    passwordHash = "hash-1",
                    role = "ADMIN",
                    disabled = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val admin2 =
                AuthAccountRecord(
                    id = "acc-oidc-admin",
                    username = "oidcadmin",
                    usernameNormalized = "oidcadmin",
                    passwordHash = "",
                    role = "ADMIN",
                    disabled = false,
                    authProvider = "OIDC",
                    externalSubject = "sub-active-1",
                    createdAtMs = 1_100L,
                    updatedAtMs = 1_100L,
                )
            val viewer =
                AuthAccountRecord(
                    id = "acc-local-viewer",
                    username = "localviewer",
                    usernameNormalized = "localviewer",
                    passwordHash = "hash-2",
                    role = "USER",
                    disabled = false,
                    createdAtMs = 1_200L,
                    updatedAtMs = 1_200L,
                )
            ctx.authAccounts.insert(admin1).shouldBeRight()
            ctx.authAccounts.insert(admin2).shouldBeRight()
            ctx.authAccounts.insert(viewer).shouldBeRight()

            ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 2L
            ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 2L

            val updatedPassword =
                ctx.authAccounts
                    .updatePasswordHash("acc-active-admin", "updated-hash-1", updatedAtMs = 6_000L)
                    .shouldBeRight()
                    .shouldNotBeNull()
            updatedPassword.passwordHash shouldBe "updated-hash-1"
            updatedPassword.updatedAtMs shouldBe 6_000L
            ctx.authAccounts.updatePasswordHash("missing-id", "x", updatedAtMs = 6_000L).shouldBeRight().shouldBeNull()

            val disabledAdmin =
                ctx.authAccounts
                    .updateAccount(
                        id = "acc-oidc-admin",
                        role = "ADMIN",
                        disabled = true,
                        passwordHash = null,
                        updatedAtMs = 7_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            disabledAdmin.disabled shouldBe true
            disabledAdmin.role shouldBe "ADMIN"
            disabledAdmin.updatedAtMs shouldBe 7_000L
            ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 2L
            ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 1L

            val promotedWithReset =
                ctx.authAccounts
                    .updateAccount(
                        id = "acc-local-viewer",
                        role = "ADMIN",
                        disabled = false,
                        passwordHash = "reset-hash-2",
                        updatedAtMs = 8_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            promotedWithReset.role shouldBe "ADMIN"
            promotedWithReset.disabled shouldBe false
            promotedWithReset.passwordHash shouldBe "reset-hash-2"
            ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 2L

            ctx.authAccounts
                .updateAccount(
                    id = "missing-id",
                    role = "USER",
                    disabled = false,
                    passwordHash = null,
                    updatedAtMs = 9_000L,
                ).shouldBeRight()
                .shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.authSessionTests(ctxProvider: () -> ContractContext) {
    context("AuthSessionRepository") {
        test("persists auth sessions, touches last seen, deletes by token/account/expiry, and cascades on account delete") {
            val ctx = ctxProvider()
            val account =
                AuthAccountRecord(
                    id = "acc-sess",
                    username = "sessuser",
                    usernameNormalized = "sessuser",
                    passwordHash = "hash",
                    role = "ADMIN",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            ctx.authAccounts.insert(account).shouldBeRight()

            val s1 =
                AuthSessionRecord(
                    id = "sess-1",
                    accountId = "acc-sess",
                    tokenHash = "tok-hash-1",
                    createdAtMs = 1_000L,
                    expiresAtMs = 5_000L,
                    lastSeenAtMs = 1_000L,
                )
            val s2 =
                AuthSessionRecord(
                    id = "sess-2",
                    accountId = "acc-sess",
                    tokenHash = "tok-hash-2",
                    createdAtMs = 2_000L,
                    expiresAtMs = 20_000L,
                    lastSeenAtMs = 2_000L,
                )
            ctx.authSessions.insert(s1).shouldBeRight() shouldBe s1
            ctx.authSessions.insert(s2).shouldBeRight() shouldBe s2

            ctx.authSessions.findByTokenHash("tok-hash-1").shouldBeRight() shouldBe s1
            ctx.authSessions.touchLastSeen("sess-2", 3_500L).shouldBeRight() shouldBe true
            ctx.authSessions.touchLastSeen("sess-1", 5_000L).shouldBeRight() shouldBe false
            ctx.authSessions.findByTokenHash("tok-hash-2").shouldBeRight()?.lastSeenAtMs shouldBe 3_500L

            ctx.authSessions.deleteExpired(nowMs = 5_000L).shouldBeRight() shouldBe 1
            ctx.authSessions.findByTokenHash("tok-hash-1").shouldBeRight().shouldBeNull()
            ctx.authSessions.findByTokenHash("tok-hash-2").shouldBeRight().shouldNotBeNull()

            ctx.authSessions.deleteByTokenHash("tok-hash-2").shouldBeRight() shouldBe true
            ctx.authSessions.deleteByTokenHash("tok-hash-2").shouldBeRight() shouldBe false

            val s3 = s2.copy(id = "sess-3", tokenHash = "tok-hash-3")
            ctx.authSessions.insert(s3).shouldBeRight()
            ctx.authSessions.deleteByAccountId("acc-sess").shouldBeRight() shouldBe 1
            ctx.authSessions.findByTokenHash("tok-hash-3").shouldBeRight().shouldBeNull()

            val s4 = s2.copy(id = "sess-4", tokenHash = "tok-hash-4")
            ctx.authSessions.insert(s4).shouldBeRight()
            ctx.authAccounts.delete("acc-sess").shouldBeRight() shouldBe true
            ctx.authSessions.findByTokenHash("tok-hash-4").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.authSessionContextTests(ctxProvider: () -> ContractContext) {
    context("AuthSessionRepository consolidated context") {
        test("findSessionAuthContextByTokenHash loads session, account, and linked media users in one query") {
            val ctx = ctxProvider()
            ctx.authSessions.findSessionAuthContextByTokenHash("missing-tok-hash").shouldBeRight().shouldBeNull()

            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-ctx-sess",
                        name = "Ctx Plex",
                        serverType = "PLEX",
                        machineId = "mach-ctx-sess",
                        baseUrl = "http://plex.ctx:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.servers
                .upsert(sampleServer(id = "srv-ctx-sess-2", machineId = "mach-ctx-sess-2"))
                .shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "mu-ctx-b",
                        serverId = "srv-ctx-sess",
                        externalUserId = "ext-b",
                        username = "userb",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "mu-ctx-a",
                        serverId = "srv-ctx-sess-2",
                        externalUserId = "ext-a",
                        username = "usera",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val noLinksAccount =
                AuthAccountRecord(
                    id = "acc-ctx-nolinks",
                    username = "ctxnolinks",
                    usernameNormalized = "ctxnolinks",
                    passwordHash = "hash-1",
                    role = "USER",
                    disabled = false,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val withLinksAccount =
                AuthAccountRecord(
                    id = "acc-ctx-links",
                    username = "ctxlinks",
                    usernameNormalized = "ctxlinks",
                    email = "ctx@miru.local",
                    passwordHash = "hash-2",
                    role = "ADMIN",
                    disabled = true,
                    authProvider = "OIDC",
                    externalSubject = "oidc-sub-ctx",
                    mediaUserLinkMode = "AUTO",
                    roleMode = "AUTO",
                    emailVerified = true,
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_500L,
                )
            ctx.authAccounts.insert(noLinksAccount).shouldBeRight()
            ctx.authAccounts.insert(withLinksAccount).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-ctx-links", setOf("mu-ctx-b", "mu-ctx-a"), 3_000L).shouldBeRight()

            val sessNoLinks =
                AuthSessionRecord(
                    id = "sess-ctx-1",
                    accountId = "acc-ctx-nolinks",
                    tokenHash = "tok-ctx-1",
                    createdAtMs = 4_000L,
                    expiresAtMs = 50_000L,
                    lastSeenAtMs = 4_500L,
                )
            val sessWithLinks =
                AuthSessionRecord(
                    id = "sess-ctx-2",
                    accountId = "acc-ctx-links",
                    tokenHash = "tok-ctx-2",
                    createdAtMs = 5_000L,
                    expiresAtMs = 60_000L,
                    lastSeenAtMs = 5_500L,
                )
            ctx.authSessions.insert(sessNoLinks).shouldBeRight()
            ctx.authSessions.insert(sessWithLinks).shouldBeRight()

            val noLinksContext = ctx.authSessions.findSessionAuthContextByTokenHash("tok-ctx-1").shouldBeRight().shouldNotBeNull()
            noLinksContext.session shouldBe sessNoLinks
            noLinksContext.account shouldBe noLinksAccount
            noLinksContext.linkedMediaUserIds shouldBe emptySet()

            val withLinksContext = ctx.authSessions.findSessionAuthContextByTokenHash("tok-ctx-2").shouldBeRight().shouldNotBeNull()
            withLinksContext.session shouldBe sessWithLinks
            withLinksContext.account shouldBe withLinksAccount
            withLinksContext.linkedMediaUserIds shouldContainExactly listOf("mu-ctx-a", "mu-ctx-b")
        }
    }
}

private fun FunSpecRootScope.apiKeyTests(ctxProvider: () -> ContractContext) {
    context("ApiKeyRepository") {
        test("persists API keys, updates lastUsed, revokes, deletes, and cascades on account delete") {
            val ctx = ctxProvider()
            val a1 =
                AuthAccountRecord(
                    id = "acc-k1",
                    username = "keyuser1",
                    usernameNormalized = "keyuser1",
                    passwordHash = "hash",
                    role = "ADMIN",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val a2 =
                AuthAccountRecord(
                    id = "acc-k2",
                    username = "keyuser2",
                    usernameNormalized = "keyuser2",
                    passwordHash = "hash",
                    role = "USER",
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )
            ctx.authAccounts.insert(a1).shouldBeRight()
            ctx.authAccounts.insert(a2).shouldBeRight()

            val k1 =
                ApiKeyRecord(
                    id = "key-1",
                    accountId = "acc-k1",
                    name = "CLI Key",
                    keyPrefix = "miru_abcdefg",
                    keyHash = "key-hash-1",
                    role = "ADMIN",
                    expiresAtMs = 99_000L,
                    createdAtMs = 1_500L,
                )
            val k2 =
                ApiKeyRecord(
                    id = "key-2",
                    accountId = "acc-k2",
                    name = "Readonly Key",
                    keyPrefix = "miru_1234567",
                    keyHash = "key-hash-2",
                    role = "USER",
                    createdAtMs = 2_500L,
                )

            ctx.apiKeys.insert(k1).shouldBeRight() shouldBe k1
            ctx.apiKeys.insert(k2).shouldBeRight() shouldBe k2

            ctx.apiKeys.findByKeyHash("key-hash-1").shouldBeRight() shouldBe k1
            ctx.apiKeys.findById("key-2").shouldBeRight() shouldBe k2
            ctx.apiKeys.findAll().shouldBeRight() shouldContainExactly listOf(k2, k1)
            ctx.apiKeys.findAll(accountId = "acc-k2").shouldBeRight() shouldContainExactly listOf(k2)

            ctx.apiKeys.updateLastUsed("key-1", 4_000L).shouldBeRight() shouldBe true
            ctx.apiKeys.findById("key-1").shouldBeRight()?.lastUsedAtMs shouldBe 4_000L

            // Revoking the newest key moves it below active keys; revoked keys stay newest-first at the bottom
            ctx.apiKeys.revoke("key-2", 4_500L).shouldBeRight() shouldBe true
            ctx.apiKeys.findAll().shouldBeRight().map { it.id } shouldContainExactly listOf("key-1", "key-2")

            ctx.apiKeys.revoke("key-1", 5_000L).shouldBeRight() shouldBe true
            ctx.apiKeys.findById("key-1").shouldBeRight()?.revokedAtMs shouldBe 5_000L
            ctx.apiKeys.findAll().shouldBeRight().map { it.id } shouldContainExactly listOf("key-2", "key-1")
            ctx.apiKeys.updateLastUsed("key-1", 6_000L).shouldBeRight() shouldBe false

            ctx.apiKeys.delete("key-1").shouldBeRight() shouldBe true
            ctx.apiKeys.delete("key-1").shouldBeRight() shouldBe false
            ctx.apiKeys.findById("key-1").shouldBeRight().shouldBeNull()

            ctx.authAccounts.delete("acc-k2").shouldBeRight() shouldBe true
            ctx.apiKeys.findById("key-2").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.apiKeyContextTests(ctxProvider: () -> ContractContext) {
    context("ApiKeyRepository consolidated context") {
        test("findApiKeyAuthContextByKeyHash loads api key, account, and linked media users in one query") {
            val ctx = ctxProvider()
            ctx.apiKeys.findApiKeyAuthContextByKeyHash("missing-key-hash").shouldBeRight().shouldBeNull()

            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-ctx-key",
                        name = "Ctx Key Plex",
                        serverType = "PLEX",
                        machineId = "mach-ctx-key",
                        baseUrl = "http://plex.ctxkey:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.servers
                .upsert(sampleServer(id = "srv-ctx-key-2", machineId = "mach-ctx-key-2"))
                .shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "mu-key-2",
                        serverId = "srv-ctx-key",
                        externalUserId = "ext-k2",
                        username = "kuser2",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "mu-key-1",
                        serverId = "srv-ctx-key-2",
                        externalUserId = "ext-k1",
                        username = "kuser1",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val accNoLinks =
                AuthAccountRecord(
                    id = "acc-key-ctx-1",
                    username = "keyctx1",
                    usernameNormalized = "keyctx1",
                    passwordHash = "hash-k1",
                    role = "USER",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val accWithLinks =
                AuthAccountRecord(
                    id = "acc-key-ctx-2",
                    username = "keyctx2",
                    usernameNormalized = "keyctx2",
                    email = "keyctx2@miru.local",
                    passwordHash = "hash-k2",
                    role = "ADMIN",
                    disabled = false,
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )
            ctx.authAccounts.insert(accNoLinks).shouldBeRight()
            ctx.authAccounts.insert(accWithLinks).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-key-ctx-2", setOf("mu-key-2", "mu-key-1"), 3_000L).shouldBeRight()

            val key1 =
                ApiKeyRecord(
                    id = "key-ctx-1",
                    accountId = "acc-key-ctx-1",
                    name = "Key No Links",
                    keyPrefix = "miru_nolink1",
                    keyHash = "key-ctx-hash-1",
                    role = "USER",
                    lastUsedAtMs = null,
                    expiresAtMs = null,
                    revokedAtMs = null,
                    createdAtMs = 3_500L,
                )
            val key2 =
                ApiKeyRecord(
                    id = "key-ctx-2",
                    accountId = "acc-key-ctx-2",
                    name = "Key With Links",
                    keyPrefix = "miru_wlink22",
                    keyHash = "key-ctx-hash-2",
                    role = "ADMIN",
                    lastUsedAtMs = 4_000L,
                    expiresAtMs = 80_000L,
                    revokedAtMs = 70_000L,
                    createdAtMs = 3_800L,
                )
            ctx.apiKeys.insert(key1).shouldBeRight()
            ctx.apiKeys.insert(key2).shouldBeRight()

            val ctx1 = ctx.apiKeys.findApiKeyAuthContextByKeyHash("key-ctx-hash-1").shouldBeRight().shouldNotBeNull()
            ctx1.apiKey shouldBe key1
            ctx1.account shouldBe accNoLinks
            ctx1.linkedMediaUserIds shouldBe emptySet()

            val ctx2 = ctx.apiKeys.findApiKeyAuthContextByKeyHash("key-ctx-hash-2").shouldBeRight().shouldNotBeNull()
            ctx2.apiKey shouldBe key2
            ctx2.account shouldBe accWithLinks
            ctx2.linkedMediaUserIds shouldContainExactly listOf("mu-key-1", "mu-key-2")
        }
    }
}

private fun FunSpecRootScope.userPreferencesTests(ctxProvider: () -> ContractContext) {
    context("UserPreferencesRepository") {
        test("upserts, updates, reads back user preferences, and cascades on account deletion") {
            val ctx = ctxProvider()
            val account =
                AuthAccountRecord(
                    id = "acc-pref-1",
                    username = "prefuser",
                    usernameNormalized = "prefuser",
                    passwordHash = "hash",
                    role = "USER",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            ctx.authAccounts.insert(account).shouldBeRight()

            ctx.userPreferences.findByAccountId("acc-pref-1").shouldBeRight().shouldBeNull()

            val initial =
                UserPreferencesRecord(
                    accountId = "acc-pref-1",
                    theme = "dark",
                    palette = "oled-cobalt",
                    timeFormat = "12h",
                    dateFormat = "mdy",
                    defaultStatsRange = "7d",
                    relativeTimestamps = false,
                    analyticsMetric = "duration",
                    motionPreference = "reduced",
                    smoothLiveProgress = true,
                    showDashboardHighlights = false,
                    timeZone = "America/New_York",
                    updatedAtMs = 2_000L,
                )
            ctx.userPreferences.upsert(initial).shouldBeRight() shouldBe initial
            ctx.userPreferences.findByAccountId("acc-pref-1").shouldBeRight() shouldBe initial

            val updated =
                initial.copy(
                    theme = "light",
                    palette = "catppuccin",
                    timeFormat = "24h",
                    dateFormat = "dmy",
                    defaultStatsRange = "all",
                    relativeTimestamps = true,
                    analyticsMetric = "plays",
                    motionPreference = "full",
                    smoothLiveProgress = false,
                    showDashboardHighlights = true,
                    timeZone = null,
                    updatedAtMs = 5_000L,
                )
            ctx.userPreferences.upsert(updated).shouldBeRight() shouldBe updated
            ctx.userPreferences.findByAccountId("acc-pref-1").shouldBeRight() shouldBe updated

            ctx.authAccounts.delete("acc-pref-1").shouldBeRight() shouldBe true
            ctx.userPreferences.findByAccountId("acc-pref-1").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.historyAndStatsServiceTests(ctxProvider: () -> ContractContext) {
    context("HistoryAndStatsService") {
        test("filters, paginates, aggregates stats across UTC dates, and handles empty datasets") {
            val ctx = ctxProvider()
            val nowMs = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
            val service =
                createTestAnalyticsServices(
                    playbackHistoryRepository = ctx.history,
                    userRepository = ctx.users,
                    clock = { nowMs },
                )
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            val userAlice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice-acct",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-alice"),
                )

            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-alice", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-bob", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()

            // Empty dataset behavior
            val emptyHistory = service.history.queryHistory(admin, HistoryQueryParams()).shouldBeRight()
            emptyHistory.totalCount shouldBe 0L
            emptyHistory.totalPages shouldBe 0
            emptyHistory.items.shouldBeEmpty()

            val emptyOverview = service.statsOverview.getOverviewStats(admin, "30d").shouldBeRight()
            emptyOverview.totalPlays shouldBe 0L
            emptyOverview.activeUsers shouldBe 0
            emptyOverview.playsPerDay.shouldBeEmpty()
            emptyOverview.decisionBreakdown.directPlayPercent shouldBe 0.0

            val emptyUserStats = service.statsOverview.getUserStats(userAlice, "u-alice", "all").shouldBeRight()
            emptyUserStats.totalPlays shouldBe 0L
            emptyUserStats.topPlatforms.shouldBeEmpty()
            emptyUserStats.topPlayerPlatforms.shouldBeEmpty()
            emptyUserStats.libraryBreakdown.shouldBeEmpty()

            // Seed multi-day playback across 7d, 30d, and >90d
            seedHistoryForServiceTests(ctx)

            // Pagination + filtering + username/thumbUrl enrichment
            val page1 =
                service.history
                    .queryHistory(
                        admin,
                        HistoryQueryParams(page = 1, pageSize = 2, sortBy = "stopped_at", sortDir = "desc"),
                    ).shouldBeRight()
            page1.totalCount shouldBe 4L
            page1.totalPages shouldBe 2
            page1.items.map { it.record.id } shouldContainExactly listOf("p-2", "p-1")
            page1.items[0].user?.username shouldBe "alice"
            app.hononeko.miru.domain.buildThumbUrl(
                page1.items[0].record.media.ratingKey,
                page1.items[0].record.media.thumbPath,
                page1.items[0].record.serverId,
            ) shouldBe "/api/v1/media/ep-10/thumb?serverId=srv-1"

            // RBAC scoping for non-admin
            val aliceHistory = service.history.queryHistory(userAlice, HistoryQueryParams()).shouldBeRight()
            aliceHistory.totalCount shouldBe 2L
            aliceHistory.items.map { it.record.id } shouldContainExactly listOf("p-2", "p-1")
            service.history.queryHistory(userAlice, HistoryQueryParams(userId = "u-bob")).shouldBeLeft()

            // Date-range aggregation on overview (7d vs 30d vs all)
            val stats7d = service.statsOverview.getOverviewStats(admin, "7d").shouldBeRight()
            stats7d.totalPlays shouldBe 2L
            stats7d.activeUsers shouldBe 1
            stats7d.playsPerDay.map { it.date to it.playCount } shouldContainExactly
                listOf("2026-04-08" to 1L, "2026-04-09" to 1L)
            stats7d.decisionBreakdown.directPlay shouldBe 1L
            stats7d.decisionBreakdown.transcode shouldBe 1L
            stats7d.decisionBreakdown.hwTranscode shouldBe 1L
            stats7d.decisionBreakdown.directPlayPercent shouldBe 50.0

            val stats30d = service.statsOverview.getOverviewStats(admin, null).shouldBeRight()
            stats30d.range shouldBe "30d"
            stats30d.totalPlays shouldBe 3L
            stats30d.activeUsers shouldBe 2
            stats30d.topMovies.first().ratingKey shouldBe "mov-10"
            stats30d.topMovies.first().playCount shouldBe 2L
            stats30d.topMovies.first().thumbUrl shouldBe "/api/v1/media/mov-10/thumb?serverId=srv-1"
            stats30d.topShows.first().title shouldBe "Severance"

            val statsAll = service.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
            statsAll.totalPlays shouldBe 4L

            // Per-user stats
            val aliceStats = service.statsOverview.getUserStats(userAlice, "u-alice", "30d").shouldBeRight()
            aliceStats.totalPlays shouldBe 2L
            aliceStats.totalWatchDurationSec shouldBe 3_000L
            aliceStats.averageCompletionPercent shouldBe 91.5
            aliceStats.completedPlays shouldBe 2L
            aliceStats.longestBingeStreakDays shouldBe 2
            aliceStats.maxDailyPlays shouldBe 1
            aliceStats.mostRewatched.shouldBeEmpty()
            aliceStats.topPlatforms.map { it.platform } shouldContainExactly listOf("tvOS", "Web")
            aliceStats.topPlayerPlatforms.map { it.player to it.platform } shouldContainExactly
                listOf("Plex for Apple TV" to "tvOS", "Plex Web" to "Web")
            aliceStats.libraryBreakdown.map { it.librarySectionKey } shouldContainExactly listOf("sec-movies", "sec-tv")
        }
    }
}

private fun FunSpecRootScope.streamConversionTests(ctxProvider: () -> ContractContext) {
    context("Stream conversion details") {
        test("persists conversion details on active sessions and history and names what each session changed") {
            val ctx = ctxProvider()
            val nowMs = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            val service = StatsOverviewService(analyticsQueryRepository = ctx.history, userRepository = ctx.users, clock = { nowMs })
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()

            val fullTranscode =
                StreamTechRecord(
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    audioDecision = "transcode",
                    videoCodec = "hevc",
                    transcodeVideoCodec = "h264",
                    audioCodec = "truehd",
                    transcodeAudioCodec = "aac",
                    container = "mkv",
                    transcodeContainer = "mpegts",
                    subtitleDecision = "burn",
                )

            val session = sampleSession(serverId = "srv-1", sessionKey = "k-1", ratingKey = "rk-1", userId = "u-1")
            ctx.sessions.upsert(session.copy(streamTech = fullTranscode)).shouldBeRight()
            ctx.sessions
                .findByKey(ActiveSessionKey("srv-1", "k-1", "rk-1"))
                .shouldBeRight()
                .shouldNotBeNull()
                .streamTech shouldBe fullTranscode

            val stoppedAt = Instant.parse("2026-04-09T22:00:00Z").toEpochMilli()
            fun play(
                id: String,
                streamTech: StreamTechRecord,
            ) = sampleHistory(id = id, userId = "u-1", ratingKey = "rk-$id", stoppedAtMs = stoppedAt).copy(streamTech = streamTech)

            listOf(
                play("full", fullTranscode),
                play(
                    "same-codec",
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        audioDecision = "copy",
                        videoCodec = "avc",
                        transcodeVideoCodec = "h264",
                    ),
                ),
                play(
                    "unknown-source",
                    StreamTechRecord(streamDecision = "transcode", videoDecision = "transcode", transcodeVideoCodec = "hevc"),
                ),
                play(
                    "remux",
                    StreamTechRecord(
                        streamDecision = "direct_stream",
                        videoDecision = "copy",
                        audioDecision = "copy",
                        container = "mkv",
                        transcodeContainer = "mp4",
                    ),
                ),
                play("remux-unknown", StreamTechRecord(streamDecision = "direct_stream", videoDecision = "copy")),
                play("legacy-video", StreamTechRecord(streamDecision = "transcode", videoDecision = "transcode", videoCodec = "hevc")),
                play("legacy-stream", StreamTechRecord(streamDecision = "transcode")),
                play(
                    "starred",
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        videoCodec = "hevc",
                        transcodeVideoCodec = "*",
                    ),
                ),
                // Burning subtitles forces the re-encode, so it is not counted a second time as one,
                // including when the source video codec is unknown.
                play(
                    "burn-same-codec",
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        videoCodec = "h264",
                        transcodeVideoCodec = "h264",
                        subtitleDecision = "burn",
                    ),
                ),
                play(
                    "burn-unknown-source",
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        videoCodec = null,
                        transcodeVideoCodec = "h264",
                        subtitleDecision = "burn",
                    ),
                ),
                play(
                    "subtitle-transcode",
                    StreamTechRecord(
                        streamDecision = "transcode",
                        videoDecision = "copy",
                        audioDecision = "copy",
                        subtitleDecision = "transcode",
                    ),
                ),
                play("direct", StreamTechRecord(streamDecision = "direct_play", subtitleDecision = "burn")),
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            ctx.history.findById("full").shouldBeRight().shouldNotBeNull().streamTech shouldBe fullTranscode

            val clients = service.getClientStats(admin, "30d").shouldBeRight()
            clients.transcodeOrRemuxPlays shouldBe 11L
            clients.transcodeReasons.associate { it.name to it.playCount } shouldBe
                mapOf(
                    "Subtitle Burn-in" to 3L,
                    "Subtitle Transcode" to 1L,
                    "Video HEVC → H.264" to 1L,
                    "Audio TRUEHD → AAC" to 1L,
                    "Video Re-encode (H.264)" to 1L,
                    "Video → HEVC" to 1L,
                    "Container MKV → MP4" to 1L,
                    "Container Remux" to 1L,
                    "Video Transcode" to 3L,
                )
            // Shares are of the 11 non-Direct-Play sessions; one session can count toward several changes.
            clients.transcodeReasons.single { it.name == "Video Transcode" }.percent shouldBe 27.27
        }
    }
}

private fun FunSpecRootScope.tinyPositivePercentTests(ctxProvider: () -> ContractContext) {
    context("Statistic percentage rounding") {
        test("never rounds a strictly positive stat share down to 0.0%") {
            val ctx = ctxProvider()
            val nowMs = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            val service = StatsOverviewService(analyticsQueryRepository = ctx.history, userRepository = ctx.users, clock = { nowMs })
            ctx.servers.upsert(sampleServer(id = "srv-tiny")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-tiny", serverId = "srv-tiny", externalUserId = "1", username = "alice")).shouldBeRight()

            val stoppedAt = Instant.parse("2026-04-09T22:00:00Z").toEpochMilli()
            val longPlay =
                sampleHistory(id = "long-play", serverId = "srv-tiny", userId = "u-tiny", ratingKey = "rk-long", stoppedAtMs = stoppedAt)
                    .copy(watchedDurationSec = 100_000, player = PlayerRecord(playerProduct = "Apple TV"))
            val tinyPlay =
                sampleHistory(id = "tiny-play", serverId = "srv-tiny", userId = "u-tiny", ratingKey = "rk-tiny", stoppedAtMs = stoppedAt)
                    .copy(watchedDurationSec = 1, player = PlayerRecord(playerProduct = "Plexamp"))
            ctx.history.insert(longPlay).shouldBeRight()
            ctx.history.insert(tinyPlay).shouldBeRight()

            val clients = service.getClientStats(admin, "30d", metricRaw = "duration").shouldBeRight()
            // 1 / 100_001 = 0.000999% -> clamped to 0.01% instead of 0.0% so UI renders "<1%" with a hairline bar.
            clients.players.single { it.name == "Plexamp" }.percent shouldBe 0.01
        }
    }
}

private fun FunSpecRootScope.advancedAnalyticsServiceTests(ctxProvider: () -> ContractContext) {
    context("HistoryAndStatsService advanced analytics") {
        test("computes heatmap, client/codec/transcode breakdowns, mostRewatched, and annual wrapped stats") {
            val ctx = ctxProvider()
            val nowMs = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
            val service =
                createTestAnalyticsServices(
                    playbackHistoryRepository = ctx.history,
                    userRepository = ctx.users,
                    clock = { nowMs },
                )
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            val userAlice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice-acct",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-alice"),
                )

            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-alice", serverId = "srv-1", externalUserId = "1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-bob", serverId = "srv-1", externalUserId = "2", username = "bob")).shouldBeRight()
            seedHistoryForServiceTests(ctx)

            // Add a rewatch for Alice on mov-10 to verify mostRewatched, heatmap, clients, and wrapped on both DBs
            ctx.history
                .insert(
                    sampleHistory(
                        id = "p-5",
                        userId = "u-alice",
                        ratingKey = "mov-10",
                        title = "Dune",
                        mediaType = "movie",
                        sectionKey = "sec-movies",
                        streamDecision = "direct_stream",
                        startedAtMs = Instant.parse("2026-04-09T20:00:00Z").toEpochMilli(),
                        stoppedAtMs = Instant.parse("2026-04-09T22:00:00Z").toEpochMilli(),
                    ).copy(
                        watchedDurationSec = 7_200,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "direct_stream",
                                videoDecision = "copy",
                                audioDecision = "transcode",
                                hwTranscode = false,
                                videoCodec = "hevc",
                                audioCodec = "truehd",
                                videoResolution = "4k",
                            ),
                        player = PlayerRecord(playerPlatform = "Apple TV", playerProduct = "Plex for Apple TV"),
                    ),
                ).shouldBeRight()

            val aliceStatsWithRewatch = service.statsOverview.getUserStats(userAlice, "u-alice", "30d").shouldBeRight()
            aliceStatsWithRewatch.totalPlays shouldBe 3L
            aliceStatsWithRewatch.longestBingeStreakDays shouldBe 2
            aliceStatsWithRewatch.maxDailyPlays shouldBe 2
            aliceStatsWithRewatch.mostRewatched.single().let { item ->
                item.ratingKey shouldBe "mov-10"
                item.title shouldBe "Dune"
                item.playCount shouldBe 2L
                item.watchDurationSec shouldBe 9_000L
            }

            // Heatmap stats
            val heatmap = service.statsOverview.getHeatmapStats(admin, "30d").shouldBeRight()
            heatmap.range shouldBe "30d"
            heatmap.fromMs shouldBe Instant.parse("2026-03-12T00:00:00Z").toEpochMilli()
            heatmap.cells shouldHaveSize 30 * 24
            heatmap.cells.first().date shouldBe "2026-03-12"
            heatmap.cells.last().date shouldBe "2026-04-10"
            heatmap.cells.sumOf { it.playCount } shouldBe heatmap.totalPlays
            heatmap.maxCellPlays shouldBe 1L
            heatmap.cells
                .single { it.date == "2026-04-09" && it.hour == 22 }
                .let { cell ->
                    cell.dayName shouldBe "Thu"
                    cell.dayOfWeek shouldBe 3
                    cell.playCount shouldBe 1L
                    cell.watchDurationSec shouldBe 7_200L
                }
            heatmap.peakDate shouldBe "2026-04-09"
            heatmap.peakDayName shouldBe "Thu"
            heatmap.peakHour shouldBe 22

            val weekHeatmap = service.statsOverview.getHeatmapStats(admin, null).shouldBeRight()
            weekHeatmap.range shouldBe "7d"
            weekHeatmap.cells.map { it.date }.distinct() shouldContainExactly
                (4..10).map { "2026-04-" + it.toString().padStart(2, '0') }
            listOf("90d", "365d", "all").forEach { range ->
                service.statsOverview.getHeatmapStats(admin, range).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            }

            // Client & codec breakdown stats (plays vs duration metric)
            val clients = service.statsOverview.getClientStats(admin, "90d").shouldBeRight()
            clients.totalPlays shouldBe 4L
            clients.transcodeOrRemuxPlays shouldBe 3L
            clients.players.first().name shouldBe "Plex for Apple TV"
            clients.players.first().playCount shouldBe 2L
            clients.players.first().percent shouldBe 50.0
            clients.platforms.first().name shouldBe "tvOS"
            clients.videoCodecs.any { it.name == "HEVC" } shouldBe true
            clients.transcodeReasons.map { it.name }.toSet() shouldBe
                setOf("Video Transcode", "Audio Transcode", "Container Remux")

            val clientsByDuration = service.statsOverview.getClientStats(admin, "90d", metricRaw = "duration").shouldBeRight()
            clientsByDuration.players.first().name shouldBe "Plex for Apple TV"
            clientsByDuration.players.first().watchDurationSec shouldBe 9_000L
            clientsByDuration.players.first().percent shouldBe 73.77

            // Wrapped annual summary
            val wrapped2026 = service.wrapped.getWrappedStats(userAlice, "2026", userId = "u-alice", metricRaw = "duration").shouldBeRight()
            wrapped2026.year shouldBe 2026
            wrapped2026.userId shouldBe "u-alice"
            wrapped2026.totalPlays shouldBe 3L
            wrapped2026.uniqueMoviesCount shouldBe 1
            wrapped2026.uniqueShowsCount shouldBe 1
            wrapped2026.longestBingeStreakDays shouldBe 2
            wrapped2026.peakMonth shouldBe "Apr"
            wrapped2026.mostRewatched.single().ratingKey shouldBe "mov-10"
            wrapped2026.playsByMonth shouldHaveSize 12
            wrapped2026.playsByMonth.first { it.month == 4 }.playCount shouldBe 3L
        }
    }
}

private suspend fun seedHistoryForServiceTests(ctx: ContractContext) {
    val dayInWindow1 = Instant.parse("2026-04-08T22:00:00Z").toEpochMilli()
    val dayInWindow2 = Instant.parse("2026-04-09T09:00:00Z").toEpochMilli()
    val day20DaysAgo = Instant.parse("2026-03-21T15:00:00Z").toEpochMilli()
    val day120DaysAgo = Instant.parse("2025-12-11T10:00:00Z").toEpochMilli()

    val plays =
        listOf(
            sampleHistory(
                id = "p-1",
                userId = "u-alice",
                ratingKey = "mov-10",
                title = "Dune",
                mediaType = "movie",
                sectionKey = "sec-movies",
                streamDecision = "direct_play",
                startedAtMs = dayInWindow1 - 3_600_000L,
                stoppedAtMs = dayInWindow1,
            ).copy(
                watchedDurationSec = 1_800,
                completionPercent = 95.0,
                isWatched = true,
                media =
                    MediaMetadataRecord(
                        ratingKey = "mov-10",
                        mediaType = "movie",
                        title = "Dune",
                        thumbPath = "/library/metadata/mov-10/thumb",
                        librarySectionKey = "sec-movies",
                        durationMs = 1_800_000L,
                    ),
                player = PlayerRecord(playerPlatform = "Apple TV", playerProduct = "Plex for Apple TV"),
            ),
            sampleHistory(
                id = "p-2",
                userId = "u-alice",
                ratingKey = "ep-10",
                title = "Episode 1",
                grandparentTitle = "Severance",
                mediaType = "episode",
                sectionKey = "sec-tv",
                streamDecision = "transcode",
                hwTranscode = true,
                startedAtMs = dayInWindow2 - 1_800_000L,
                stoppedAtMs = dayInWindow2,
            ).copy(
                watchedDurationSec = 1_200,
                completionPercent = 88.0,
                isWatched = true,
                media =
                    MediaMetadataRecord(
                        ratingKey = "ep-10",
                        mediaType = "episode",
                        title = "Episode 1",
                        grandparentTitle = "Severance",
                        thumbPath = "/library/metadata/ep-10/thumb",
                        librarySectionKey = "sec-tv",
                        durationMs = 3_000_000L,
                    ),
                player = PlayerRecord(playerPlatform = "Web", playerProduct = "Plex Web"),
            ),
            sampleHistory(
                id = "p-3",
                userId = "u-bob",
                ratingKey = "mov-10",
                title = "Dune",
                mediaType = "movie",
                sectionKey = "sec-movies",
                streamDecision = "direct_stream",
                startedAtMs = day20DaysAgo - 2_000_000L,
                stoppedAtMs = day20DaysAgo,
            ).copy(
                watchedDurationSec = 2_000,
                completionPercent = 60.0,
                player = PlayerRecord(playerPlatform = "Android", playerProduct = "Plex for Android"),
            ),
            sampleHistory(
                id = "p-4",
                userId = "u-bob",
                ratingKey = "mov-99",
                title = "Old Movie",
                mediaType = "movie",
                sectionKey = "sec-movies",
                streamDecision = "direct_play",
                startedAtMs = day120DaysAgo - 1_000_000L,
                stoppedAtMs = day120DaysAgo,
            ).copy(
                watchedDurationSec = 900,
                completionPercent = 50.0,
            ),
        )
    plays.forEach { ctx.history.insert(it).shouldBeRight() }
}

internal fun sampleServer(
    id: String = UUID.randomUUID().toString(),
    name: String = "Primary Plex",
    machineId: String = "machine-$id",
    createdAtMs: Long = 1_000L,
    updatedAtMs: Long = 1_000L,
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        name = name,
        serverType = "PLEX",
        machineId = machineId,
        baseUrl = "http://plex.local:32400",
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )

internal fun sampleUser(
    id: String,
    serverId: String,
    externalUserId: String = "ext-$id",
    username: String = "alice",
): UserRecord =
    UserRecord(
        id = id,
        serverId = serverId,
        externalUserId = externalUserId,
        username = username,
        displayName = username.replaceFirstChar { it.uppercase() },
        isAdmin = false,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

private fun sampleSession(
    serverId: String,
    sessionKey: String,
    ratingKey: String,
    userId: String,
    startedAtMs: Long = 1_000L,
): ActiveSessionRecord =
    ActiveSessionRecord(
        serverId = serverId,
        sessionKey = sessionKey,
        sessionId = "plex-sess-$sessionKey",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "episode",
                title = "Episode $ratingKey",
                parentTitle = "Season 1",
                grandparentTitle = "Frieren",
                parentIndex = 1,
                mediaIndex = 1,
                year = 2023,
                thumbPath = "/library/metadata/$ratingKey/thumb",
                librarySectionKey = "sec-1",
                durationMs = 1_440_000L,
            ),
        viewOffsetMs = 60_000L,
        state = "playing",
        streamTech =
            StreamTechRecord(
                streamDecision = "transcode",
                videoDecision = "transcode",
                audioDecision = "copy",
                hwTranscode = true,
                videoCodec = "h264",
                audioCodec = "aac",
                videoResolution = "1080p",
                bandwidthKbps = 8_500,
            ),
        player =
            PlayerRecord(
                playerName = "Living Room TV",
                playerPlatform = "Apple TV",
                playerProduct = "Plex for Apple TV",
                playerMachineId = "appletv-1",
                ipAddress = "10.10.2.55",
                location = "lan",
            ),
        startedAtMs = startedAtMs,
        lastSeenAtMs = startedAtMs + 20_000L,
        pausedDurationSec = 0,
        missedPolls = 0,
    )

/** A distinct value in every conversion column, so a column swapped by a write or read shows up in an equality check. */
private fun StreamTechRecord.withDistinctConversionDetails(): StreamTechRecord =
    copy(
        transcodeVideoCodec = "h264",
        transcodeAudioCodec = "aac",
        container = "mkv",
        transcodeContainer = "mpegts",
        subtitleDecision = "burn",
    )

@Suppress("LongParameterList")
internal fun sampleHistory(
    id: String,
    serverId: String = "srv-1",
    userId: String,
    ratingKey: String,
    title: String = "Sample Title",
    parentTitle: String? = null,
    grandparentTitle: String? = null,
    mediaType: String = "movie",
    sectionKey: String = "sec-1",
    streamDecision: String = "direct_play",
    hwTranscode: Boolean = false,
    playerMachineId: String? = null,
    startedAtMs: Long = 1_000L,
    stoppedAtMs: Long = 2_000L,
    externalImportKey: String? = null,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        externalImportKey = externalImportKey,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                librarySectionKey = sectionKey,
                durationMs = 100_000L,
            ),
        viewOffsetMs = 50_000L,
        watchedDurationSec = 100,
        pausedDurationSec = 5,
        completionPercent = 50.0,
        isWatched = false,
        streamTech = StreamTechRecord(streamDecision = streamDecision, hwTranscode = hwTranscode),
        player = PlayerRecord(playerName = "Web", playerMachineId = playerMachineId, location = "lan"),
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )

private fun sampleSnapshot(
    id: String,
    serverId: String = "srv-1",
    sectionKey: String,
    capturedAtMs: Long,
    itemCount: Int = 10,
): LibrarySnapshotRecord =
    LibrarySnapshotRecord(
        id = id,
        serverId = serverId,
        sectionKey = sectionKey,
        capturedAtMs = capturedAtMs,
        itemCount = itemCount,
        childCount = itemCount,
        leafCount = itemCount,
        totalSizeBytes = 5_000_000_000L,
        totalDurationMs = 120_000_000L,
        aggregatesJson = """{"4k":$itemCount}""",
    )

private fun FunSpecRootScope.tautulliBatchAndImporterTests(ctxProvider: () -> ContractContext) {
    context("Tautulli import batch & parity") {
        test("insertBatchIfAbsentByImportKey and findExistingImportKeys handle chunking and duplicates") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            ctx.history.hasAnyForServer("   ").shouldBeRight() shouldBe false
            ctx.history.hasAnyForServer("srv-1").shouldBeRight() shouldBe false
            ctx.history.insertBatchIfAbsentByImportKey(emptyList()).shouldBeRight() shouldBe 0
            ctx.history.findExistingImportKeys(emptySet()).shouldBeRight().shouldBeEmpty()

            val batch =
                (1..600).map { idx ->
                    sampleHistory(
                        id = "hist-batch-$idx",
                        userId = "u-1",
                        ratingKey = "rk-$idx",
                        startedAtMs = 1_000L + idx,
                        stoppedAtMs = 2_000L + idx,
                        externalImportKey = "tautulli:$idx",
                    )
                }
            ctx.history.insertBatchIfAbsentByImportKey(batch).shouldBeRight() shouldBe 600
            ctx.history.hasAnyForServer("srv-1").shouldBeRight() shouldBe true
            ctx.history.hasAnyForServer("srv-other").shouldBeRight() shouldBe false
            ctx.history.insertBatchIfAbsentByImportKey(batch.take(50).map { it.copy(id = "dup-${it.id}") }).shouldBeRight() shouldBe 0

            val lookupKeys = (550..650).map { "tautulli:$it" }.toSet() + (1..520).map { "tautulli:$it" }
            val existing = ctx.history.findExistingImportKeys(lookupKeys).shouldBeRight()
            existing shouldHaveSize 571
            existing shouldContainExactlyInAnyOrder ((1..520).map { "tautulli:$it" } + (550..600).map { "tautulli:$it" })
        }
    }
}

private fun FunSpecRootScope.userLibraryAccessTests(ctxProvider: () -> ContractContext) {
    context("UserLibraryAccess") {
        test("replaces per-server library shares, resolves union across linked users + owners, and cascades on server delete") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", name = "Main", machineId = "mach-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", name = "Backup", machineId = "mach-2")).shouldBeRight()

            ctx.users
                .upsert(
                    sampleUser(id = "mu-owner", serverId = "srv-1", externalUserId = "1", username = "owner")
                        .copy(isAdmin = true),
                ).shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-bob", serverId = "srv-1", externalUserId = "1002", username = "bob"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-carol", serverId = "srv-1", externalUserId = "1003", username = "carol"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "mu-dave", serverId = "srv-2", externalUserId = "1004", username = "dave"))
                .shouldBeRight()

            ctx.library
                .replaceUserLibraryAccess(
                    serverId = "srv-1",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "1002",
                                allLibraries = false,
                                sectionKeys = setOf("1", "3"),
                                updatedAtMs = 5_000L,
                            ),
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "1003",
                                allLibraries = true,
                                sectionKeys = emptySet(),
                                updatedAtMs = 5_000L,
                            ),
                        ),
                ).shouldBeRight()
            ctx.library
                .replaceUserLibraryAccess(
                    serverId = "srv-2",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-2",
                                externalUserId = "1004",
                                allLibraries = false,
                                sectionKeys = setOf("2"),
                                updatedAtMs = 5_000L,
                            ),
                        ),
                ).shouldBeRight()

            val srv1Rows = ctx.library.findUserLibraryAccessByServer("srv-1").shouldBeRight()
            srv1Rows shouldHaveSize 2
            srv1Rows.first { it.externalUserId == "1002" }.sectionKeys shouldContainExactlyInAnyOrder listOf("1", "3")
            srv1Rows.first { it.externalUserId == "1003" }.allLibraries shouldBe true

            ctx.library.findAccessibleLibrariesForMediaUsers(emptySet()).shouldBeRight() shouldBe ResolvedLibraryAccess.EMPTY

            val bobAccess = ctx.library.findAccessibleLibrariesForMediaUsers(setOf("mu-bob")).shouldBeRight()
            bobAccess.canAccess("srv-1", "1") shouldBe true
            bobAccess.canAccess("srv-1", "2") shouldBe false
            bobAccess.canAccess("srv-1", "3") shouldBe true
            bobAccess.canAccess("srv-2", "1") shouldBe false

            val carolAccess = ctx.library.findAccessibleLibrariesForMediaUsers(setOf("mu-carol")).shouldBeRight()
            carolAccess.allLibrariesServerIds shouldContainExactlyInAnyOrder listOf("srv-1")
            carolAccess.canAccess("srv-1", "999") shouldBe true
            carolAccess.canAccess("srv-2", "1") shouldBe false

            // Owner (isAdmin = true) receives allLibraries access on srv-1 even without explicit row
            val ownerAccess = ctx.library.findAccessibleLibrariesForMediaUsers(setOf("mu-owner")).shouldBeRight()
            ownerAccess.allLibrariesServerIds shouldContainExactlyInAnyOrder listOf("srv-1")
            ownerAccess.canAccess("srv-1", "2") shouldBe true

            // Union across multiple linked media users spans servers
            val unionAccess = ctx.library.findAccessibleLibrariesForMediaUsers(setOf("mu-bob", "mu-dave")).shouldBeRight()
            unionAccess.canAccess("srv-1", "1") shouldBe true
            unionAccess.canAccess("srv-2", "2") shouldBe true
            unionAccess.canAccess("srv-1", "2") shouldBe false

            // Atomically replacing srv-1 revokes missing users without disturbing srv-2
            ctx.library
                .replaceUserLibraryAccess(
                    serverId = "srv-1",
                    records =
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "1002",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = 6_000L,
                            ),
                        ),
                ).shouldBeRight()
            ctx.library.findUserLibraryAccessByServer("srv-1") shouldBeRight
                listOf(
                    UserLibraryAccessRecord(
                        serverId = "srv-1",
                        externalUserId = "1002",
                        allLibraries = false,
                        sectionKeys = setOf("1"),
                        updatedAtMs = 6_000L,
                    ),
                )
            ctx.library.findUserLibraryAccessByServer("srv-2").shouldBeRight() shouldHaveSize 1
            ctx.library.findAccessibleLibrariesForMediaUsers(setOf("mu-carol")).shouldBeRight() shouldBe ResolvedLibraryAccess.EMPTY

            // Deleting srv-1 cascades user_library_access rows
            ctx.servers.delete("srv-1").shouldBeRight() shouldBe true
            ctx.library.findUserLibraryAccessByServer("srv-1").shouldBeRight().shouldBeEmpty()
            ctx.library.findUserLibraryAccessByServer("srv-2").shouldBeRight() shouldHaveSize 1
        }
    }
}

private fun FunSpecRootScope.guardrailAndAuditTests(ctxProvider: () -> ContractContext) {
    context("GuardrailRuleRepository and StreamTerminationAuditRepository") {
        test("upserts guardrail rules and queries termination audit log with filters and pagination") {
            val ctx = ctxProvider()

            ctx.guardrails.findAll().shouldBeRight().shouldBeEmpty()
            ctx.guardrails.findByRuleType(GuardrailRuleType.PAUSED_TIMEOUT).shouldBeRight().shouldBeNull()

            val paused =
                GuardrailRuleRecord(
                    ruleType = GuardrailRuleType.PAUSED_TIMEOUT,
                    mode = GuardrailMode.WARN,
                    thresholdInt = 25,
                    message = "Stream paused too long",
                    updatedAtMs = 1_000L,
                    updatedBy = "admin",
                )
            ctx.guardrails.upsert(paused).shouldBeRight() shouldBe paused
            ctx.guardrails.findByRuleType(GuardrailRuleType.PAUSED_TIMEOUT).shouldBeRight() shouldBe paused

            val updatedPaused =
                paused.copy(
                    mode = GuardrailMode.ENFORCE,
                    thresholdInt = 40,
                    updatedAtMs = 2_000L,
                    updatedBy = "admin2",
                )
            ctx.guardrails.upsert(updatedPaused).shouldBeRight() shouldBe updatedPaused

            val transcode4k =
                GuardrailRuleRecord(
                    ruleType = GuardrailRuleType.TRANSCODE_4K,
                    mode = GuardrailMode.WARN,
                    thresholdInt = null,
                    message = "No 4K transcode",
                    updatedAtMs = 1_500L,
                    updatedBy = "admin",
                )
            ctx.guardrails.upsert(transcode4k).shouldBeRight()

            val allRules = ctx.guardrails.findAll().shouldBeRight()
            allRules shouldHaveSize 2
            allRules.first { it.ruleType == GuardrailRuleType.PAUSED_TIMEOUT } shouldBe updatedPaused

            val e1 =
                StreamTerminationAuditRecord(
                    id = "aud-1",
                    createdAtMs = 1_000L,
                    serverId = "srv-1",
                    sessionId = "plex-1",
                    sessionKey = "10",
                    source = TerminationAuditSource.MANUAL,
                    action = TerminationAuditAction.TERMINATED,
                    ruleType = null,
                    actorAccountId = "acc-1",
                    actorName = "admin",
                    targetUserId = "u-1",
                    targetUsername = "Alice",
                    mediaRatingKey = "mov-1",
                    mediaTitle = "Spirited Away",
                    streamDecision = "transcode",
                    videoResolution = "4k",
                    reason = "Maintenance",
                )
            val e2 =
                StreamTerminationAuditRecord(
                    id = "aud-2",
                    createdAtMs = 2_000L,
                    serverId = "srv-1",
                    sessionId = "plex-2",
                    sessionKey = "11",
                    source = TerminationAuditSource.GUARDRAIL,
                    action = TerminationAuditAction.WARNED,
                    ruleType = GuardrailRuleType.TRANSCODE_4K,
                    actorAccountId = null,
                    actorName = "Guardrail: 4K Transcode",
                    targetUserId = "u-2",
                    targetUsername = "Bob",
                    mediaRatingKey = "mov-2",
                    mediaTitle = "Dune",
                    streamDecision = "transcode",
                    videoResolution = "4k",
                    reason = "No 4K transcode",
                )
            val e3 =
                e2.copy(
                    id = "aud-3",
                    createdAtMs = 3_000L,
                    action = TerminationAuditAction.TERMINATE_FAILED,
                    ruleType = GuardrailRuleType.PAUSED_TIMEOUT,
                    actorName = "Guardrail: Paused Timeout",
                    errorDetail = "Plex returned HTTP 502",
                )

            ctx.terminationAudit.insert(e1).shouldBeRight()
            ctx.terminationAudit.insert(e2).shouldBeRight()
            ctx.terminationAudit.insert(e3).shouldBeRight()

            val allAudit = ctx.terminationAudit.query(TerminationAuditFilter(limit = 2, offset = 0)).shouldBeRight()
            allAudit.totalCount shouldBe 3L
            allAudit.items shouldContainExactly listOf(e3, e2)

            val page2 = ctx.terminationAudit.query(TerminationAuditFilter(limit = 2, offset = 2)).shouldBeRight()
            page2.totalCount shouldBe 3L
            page2.items shouldContainExactly listOf(e1)

            val manualOnly =
                ctx.terminationAudit
                    .query(TerminationAuditFilter(source = TerminationAuditSource.MANUAL))
                    .shouldBeRight()
            manualOnly.totalCount shouldBe 1L
            manualOnly.items shouldContainExactly listOf(e1)

            val warnedOnly =
                ctx.terminationAudit
                    .query(
                        TerminationAuditFilter(
                            source = TerminationAuditSource.GUARDRAIL,
                            action = TerminationAuditAction.WARNED,
                        ),
                    ).shouldBeRight()
            warnedOnly.totalCount shouldBe 1L
            warnedOnly.items shouldContainExactly listOf(e2)
        }
    }
}

private fun FunSpecRootScope.guardrailAuditIdempotencyTests(ctxProvider: () -> ContractContext) {
    context("StreamTerminationAuditRepository idempotency") {
        test("insertIfAbsent deduplicates identical idempotencyKey concurrently and allows multiple NULL keys") {
            val ctx = ctxProvider()
            val key = "guardrail:TRANSCODE_4K:srv-1:10:mov-1:1000:WARNED"
            val base =
                StreamTerminationAuditRecord(
                    id = "aud-idem-1",
                    createdAtMs = 1_000L,
                    serverId = "srv-1",
                    sessionId = "plex-1",
                    sessionKey = "10",
                    source = TerminationAuditSource.GUARDRAIL,
                    action = TerminationAuditAction.WARNED,
                    ruleType = GuardrailRuleType.TRANSCODE_4K,
                    actorName = "Guardrail: 4K Transcode",
                    mediaRatingKey = "mov-1",
                    mediaTitle = "Dune",
                    reason = "No 4K transcode",
                    idempotencyKey = key,
                )

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.Default) { ctx.terminationAudit.insertIfAbsent(base).shouldBeRight() },
                        async(Dispatchers.Default) {
                            ctx.terminationAudit.insertIfAbsent(base.copy(id = "aud-idem-2")).shouldBeRight()
                        },
                    ).awaitAll()
                }
            results.count { it } shouldBe 1
            results.count { !it } shouldBe 1
            ctx.terminationAudit.existsByIdempotencyKey(key).shouldBeRight() shouldBe true
            ctx.terminationAudit.existsByIdempotencyKey("$key:missing").shouldBeRight() shouldBe false

            ctx.terminationAudit.insertIfAbsent(base.copy(id = "aud-null-1", idempotencyKey = null)).shouldBeRight() shouldBe true
            ctx.terminationAudit.insertIfAbsent(base.copy(id = "aud-null-2", idempotencyKey = null)).shouldBeRight() shouldBe true

            val all = ctx.terminationAudit.query(TerminationAuditFilter()).shouldBeRight()
            all.totalCount shouldBe 3L
            all.items.single { it.idempotencyKey == key }.idempotencyKey shouldBe key
        }
    }
}

private fun FunSpecRootScope.webhookTests(ctxProvider: () -> ContractContext) {
    context("WebhookTargetRepository and WebhookDeliveryRepository") {
        test("supports target CRUD and redacts sensitive fields in toString") {
            val ctx = ctxProvider()
            ctx.webhookTargets.findAll().shouldBeRight().shouldBeEmpty()
            ctx.webhookTargets.findById("missing").shouldBeRight().shouldBeNull()

            val t1 = sampleWebhookTarget("wh-1", "Media Notifier", enabled = true, createdAtMs = 1_000L)
            val t2 =
                WebhookTargetRecord(
                    id = "wh-2",
                    name = "Disabled Hook",
                    url = "https://hooks.example.test/events",
                    enabled = false,
                    subscribedEvents = listOf(WebhookEventType.SERVER_UNREACHABLE, WebhookEventType.SERVER_RECOVERED),
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )

            t1.toString() shouldNotContain "secret-query"
            t1.toString() shouldNotContain "v1:enc-secret"
            t1.toString() shouldNotContain "v1:enc-auth"

            ctx.webhookTargets.insert(t1).shouldBeRight() shouldBe t1
            ctx.webhookTargets.insert(t2).shouldBeRight() shouldBe t2
            ctx.webhookTargets.findById("wh-1").shouldBeRight() shouldBe t1
            ctx.webhookTargets.findAll().shouldBeRight() shouldContainExactly listOf(t1, t2)
            ctx.webhookTargets.findEnabled().shouldBeRight() shouldContainExactly listOf(t1)

            val updatedT1 = t1.copy(name = "Media Notifier Renamed", cooldownSeconds = 30, transcode4kOnly = false, updatedAtMs = 3_000L)
            ctx.webhookTargets.update(updatedT1).shouldBeRight() shouldBe true
            ctx.webhookTargets.findById("wh-1").shouldBeRight() shouldBe updatedT1
            ctx.webhookTargets.update(updatedT1.copy(id = "missing")).shouldBeRight() shouldBe false
        }

        test("supports delivery insert, update, filtering, pagination, pruning, and cascade delete") {
            val ctx = ctxProvider()
            val t1 = sampleWebhookTarget("wh-1", "Media Notifier", enabled = true, createdAtMs = 1_000L)
            val t2 = sampleWebhookTarget("wh-2", "Backup Hook", enabled = false, createdAtMs = 2_000L)
            ctx.webhookTargets.insert(t1).shouldBeRight()
            ctx.webhookTargets.insert(t2).shouldBeRight()

            val d1 =
                WebhookDeliveryRecord(
                    id = "del-1",
                    targetId = "wh-1",
                    targetName = "Media Notifier",
                    eventId = "evt-1",
                    eventType = "transcode.started",
                    status = WebhookDeliveryStatus.RETRYING,
                    attemptCount = 1,
                    httpStatus = 503,
                    durationMs = 45,
                    errorMessage = "HTTP 503: upstream busy",
                    createdAtMs = 10_000L,
                    completedAtMs = null,
                )
            val d2 =
                WebhookDeliveryRecord(
                    id = "del-2",
                    targetId = "wh-1",
                    targetName = "Media Notifier",
                    eventId = "evt-2",
                    eventType = "stream.terminated",
                    status = WebhookDeliveryStatus.FAILED,
                    attemptCount = 3,
                    httpStatus = 500,
                    durationMs = 80,
                    errorMessage = "HTTP 500",
                    createdAtMs = 20_000L,
                    completedAtMs = 28_000L,
                )
            val d3 =
                WebhookDeliveryRecord(
                    id = "del-3",
                    targetId = "wh-2",
                    targetName = "Backup Hook",
                    eventId = "evt-3",
                    eventType = "webhook.test",
                    status = WebhookDeliveryStatus.DELIVERED,
                    attemptCount = 1,
                    httpStatus = 200,
                    durationMs = 12,
                    errorMessage = null,
                    createdAtMs = 30_000L,
                    completedAtMs = 30_012L,
                )

            ctx.webhookDeliveries.insert(d1).shouldBeRight()
            ctx.webhookDeliveries.insert(d2).shouldBeRight()
            ctx.webhookDeliveries.insert(d3).shouldBeRight()

            val d1Delivered =
                d1.copy(
                    status = WebhookDeliveryStatus.DELIVERED,
                    attemptCount = 2,
                    httpStatus = 200,
                    errorMessage = null,
                    completedAtMs = 12_020L,
                )
            ctx.webhookDeliveries.update(d1Delivered).shouldBeRight() shouldBe true

            val page1 = ctx.webhookDeliveries.query(WebhookDeliveryFilter(limit = 2, offset = 0)).shouldBeRight()
            page1.totalCount shouldBe 3L
            page1.items shouldContainExactly listOf(d3, d2)

            val filtered =
                ctx.webhookDeliveries
                    .query(
                        WebhookDeliveryFilter(
                            targetId = "wh-1",
                            eventType = "stream.terminated",
                            status = WebhookDeliveryStatus.FAILED,
                        ),
                    ).shouldBeRight()
            filtered.totalCount shouldBe 1L
            filtered.items shouldContainExactly listOf(d2)

            ctx.webhookDeliveries.pruneOldest(2).shouldBeRight() shouldBe 1
            val afterPrune = ctx.webhookDeliveries.query().shouldBeRight()
            afterPrune.totalCount shouldBe 2L
            afterPrune.items shouldContainExactly listOf(d3, d2)

            ctx.webhookTargets.deleteById("wh-1").shouldBeRight() shouldBe true
            ctx.webhookTargets.deleteById("wh-1").shouldBeRight() shouldBe false
            val afterCascade = ctx.webhookDeliveries.query().shouldBeRight()
            afterCascade.totalCount shouldBe 1L
            afterCascade.items shouldContainExactly listOf(d3)
        }
    }
}

private fun FunSpecRootScope.webhookFinalDeliveryTests(ctxProvider: () -> ContractContext) {
    context("WebhookDeliveryRepository atomic recordFinalDelivery and no-op prune") {
        test("combines final delivery insert/update with retention pruning and skips no-op prune") {
            val ctx = ctxProvider()
            ctx.webhookTargets
                .insert(sampleWebhookTarget("wh-final", "Final Hook", enabled = true, createdAtMs = 1_000L))
                .shouldBeRight()

            ctx.webhookDeliveries.pruneOldest(2).shouldBeRight() shouldBe 0

            fun makeDelivery(
                id: String,
                createdAtMs: Long,
                status: WebhookDeliveryStatus = WebhookDeliveryStatus.DELIVERED,
                attemptCount: Int = 1,
                httpStatus: Int = 200,
            ) = WebhookDeliveryRecord(
                id = id,
                targetId = "wh-final",
                targetName = "Final Hook",
                eventId = "evt-$id",
                eventType = "library.item_added",
                status = status,
                attemptCount = attemptCount,
                httpStatus = httpStatus,
                durationMs = 25,
                errorMessage = null,
                createdAtMs = createdAtMs,
                completedAtMs = createdAtMs + 25L,
            )

            val d1 = makeDelivery("final-1", 10_000L)
            val d2 = makeDelivery("final-2", 20_000L)
            val d3 = makeDelivery("final-3", 30_000L, status = WebhookDeliveryStatus.RETRYING)
            ctx.webhookDeliveries.recordFinalDelivery(d1, alreadyInserted = false, maxRetainedRows = 2).shouldBeRight() shouldBe 0
            ctx.webhookDeliveries.recordFinalDelivery(d2, alreadyInserted = false, maxRetainedRows = 2).shouldBeRight() shouldBe 0
            ctx.webhookDeliveries.pruneOldest(2).shouldBeRight() shouldBe 0

            // Third insert atomically prunes oldest row (d1)
            ctx.webhookDeliveries.recordFinalDelivery(d3, alreadyInserted = false, maxRetainedRows = 2).shouldBeRight() shouldBe 1
            val afterInsertPrune = ctx.webhookDeliveries.query().shouldBeRight()
            afterInsertPrune.totalCount shouldBe 2L
            afterInsertPrune.items shouldContainExactly listOf(d3, d2)

            // Updating an existing retrying row keeps row count at cap
            val d3Delivered = d3.copy(status = WebhookDeliveryStatus.DELIVERED, attemptCount = 2, httpStatus = 204)
            ctx.webhookDeliveries
                .recordFinalDelivery(d3Delivered, alreadyInserted = true, maxRetainedRows = 2)
                .shouldBeRight() shouldBe 0
            val afterUpdate = ctx.webhookDeliveries.query().shouldBeRight()
            afterUpdate.totalCount shouldBe 2L
            afterUpdate.items shouldContainExactly listOf(d3Delivered, d2)
        }
    }
}

private fun FunSpecRootScope.webhookServerScopeTests(ctxProvider: () -> ContractContext) {
    context("WebhookTargetRepository server scoping") {
        test("persists serverScope and serverIds, clears links on ALL, and fails closed when a scoped server is deleted") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer("srv-a", "mach-a")).shouldBeRight()
            ctx.servers.upsert(sampleServer("srv-b", "mach-b")).shouldBeRight()

            val scoped =
                sampleWebhookTarget("wh-scoped", "Scoped Hook", enabled = true, createdAtMs = 1_000L).copy(
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-b", "srv-a", "srv-a"),
                )
            val inserted = ctx.webhookTargets.insert(scoped).shouldBeRight()
            inserted.serverScope shouldBe WebhookServerScope.SELECTED
            inserted.serverIds shouldContainExactly listOf("srv-a", "srv-b")
            ctx.webhookTargets.findById("wh-scoped").shouldBeRight() shouldBe inserted
            ctx.webhookTargets.findEnabled().shouldBeRight() shouldContainExactly listOf(inserted)
            inserted.matchesServer("srv-a") shouldBe true
            inserted.matchesServer("srv-c") shouldBe false
            inserted.matchesServer(null) shouldBe false

            // Switching to ALL clears stored server links
            val switchedAll = inserted.copy(serverScope = WebhookServerScope.ALL, serverIds = emptyList(), updatedAtMs = 2_000L)
            ctx.webhookTargets.update(switchedAll).shouldBeRight() shouldBe true
            ctx.webhookTargets.findById("wh-scoped").shouldBeRight().shouldNotBeNull().let { reloaded ->
                reloaded.serverScope shouldBe WebhookServerScope.ALL
                reloaded.serverIds.shouldBeEmpty()
                reloaded.matchesServer("srv-a") shouldBe true
                reloaded.matchesServer(null) shouldBe true
            }

            // Re-scope to only srv-a, then remove srv-a -> target stays SELECTED with empty serverIds (fail-closed!)
            val singleScoped =
                switchedAll.copy(
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-a"),
                    updatedAtMs = 3_000L,
                )
            ctx.webhookTargets.update(singleScoped).shouldBeRight() shouldBe true
            ctx.servers.delete("srv-a").shouldBeRight() shouldBe true

            ctx.webhookTargets.findById("wh-scoped").shouldBeRight().shouldNotBeNull().let { afterServerDelete ->
                afterServerDelete.serverScope shouldBe WebhookServerScope.SELECTED
                afterServerDelete.serverIds.shouldBeEmpty()
                afterServerDelete.matchesServer("srv-a") shouldBe false
                afterServerDelete.matchesServer("srv-b") shouldBe false
                afterServerDelete.matchesServer(null) shouldBe false
            }

            // V24 & V40 target fields: transcodeSwOnly, bandwidthThresholdMbps, bandwidthWanOnly, staleMediaUnwatchedDays
            singleScoped.staleMediaUnwatchedDays shouldBe WebhookTargetRecord.DEFAULT_STALE_MEDIA_UNWATCHED_DAYS
            val withFilters =
                singleScoped.copy(
                    serverScope = WebhookServerScope.ALL,
                    serverIds = emptyList(),
                    subscribedEvents = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                    transcodeSwOnly = true,
                    bandwidthThresholdMbps = 125,
                    bandwidthWanOnly = false,
                    staleMediaUnwatchedDays = 90,
                    updatedAtMs = 4_000L,
                )
            ctx.webhookTargets.update(withFilters).shouldBeRight() shouldBe true
            ctx.webhookTargets.findById("wh-scoped").shouldBeRight().shouldNotBeNull().let { reloaded ->
                reloaded.subscribedEvents shouldBe listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED)
                reloaded.transcodeSwOnly shouldBe true
                reloaded.bandwidthThresholdMbps shouldBe 125
                reloaded.bandwidthWanOnly shouldBe false
                reloaded.staleMediaUnwatchedDays shouldBe 90
            }
        }

        test("hasUserSeenDevice and findCachedRatingKeys report existing devices and cached library keys") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer("srv-dev", "mach-dev")).shouldBeRight()
            ctx.users
                .upsert(UserRecord("u-dev", "srv-dev", "ext-dev", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
                .shouldBeRight()
            ctx.history.hasUserSeenDevice("u-dev", "dev-1").shouldBeRight() shouldBe false
            ctx.history.hasUserSeenDevice("u-dev", "   ").shouldBeRight() shouldBe false
            ctx.history
                .insert(
                    PlaybackHistoryRecord(
                        id = "h-dev-1",
                        serverId = "srv-dev",
                        userId = "u-dev",
                        media = MediaMetadataRecord(ratingKey = "rk-1", mediaType = "movie", title = "Dune", durationMs = 1_000_000L),
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerMachineId = "dev-1", location = "lan"),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 2_000L,
                        viewOffsetMs = 900_000L,
                        watchedDurationSec = 100,
                        completionPercent = 90.0,
                        isWatched = true,
                    ),
                ).shouldBeRight()
            ctx.history.hasUserSeenDevice("u-dev", "dev-1").shouldBeRight() shouldBe true
            ctx.history.hasUserSeenDevice("u-dev", "dev-2").shouldBeRight() shouldBe false

            ctx.library.findCachedRatingKeys("srv-dev", "sec-1").shouldBeRight().shouldBeEmpty()
            ctx.library
                .upsertSection(LibrarySectionRecord("srv-dev", "sec-1", "Movies", "movie", 2, 0, 2, 0L, 0L, 1_000L, 1_000L))
                .shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord("srv-dev", "rk-1", "sec-1", "movie", "Dune", addedAtMs = 1_000L, updatedAtMs = 1_000L),
                        MediaItemCacheRecord("srv-dev", "rk-2", "sec-1", "movie", "Arrival", addedAtMs = 1_000L, updatedAtMs = 1_000L),
                    ),
                ).shouldBeRight()
            ctx.library.findCachedRatingKeys("srv-dev", "sec-1").shouldBeRight() shouldBe setOf("rk-1", "rk-2")
        }
    }
}

internal fun sampleWebhookTarget(
    id: String,
    name: String,
    enabled: Boolean,
    createdAtMs: Long,
): WebhookTargetRecord =
    WebhookTargetRecord(
        id = id,
        name = name,
        url = "http://media-webhook-notifier.media.svc.cluster.local:8080/hook?token=secret-query",
        enabled = enabled,
        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED, WebhookEventType.STREAM_TERMINATED),
        encryptedSigningSecret = "v1:enc-secret",
        authHeaderName = "Authorization",
        encryptedAuthHeaderValue = "v1:enc-auth",
        cooldownSeconds = 90,
        concurrentStreamThreshold = 4,
        bufferingSpikeThreshold = 5,
        bufferingWindowSeconds = 180,
        transcode4kOnly = true,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

/** Every byte value, so a BLOB or BYTEA column that mangles bytes (sign, encoding, NULs) shows up. */
private val ALL_BYTE_VALUES = ByteArray(256) { it.toByte() }

private fun profileAccount(
    id: String,
    username: String,
    createdAtMs: Long = 1_000L,
): AuthAccountRecord =
    AuthAccountRecord(
        id = id,
        username = username,
        usernameNormalized = username,
        passwordHash = "hash-$id",
        role = "USER",
        disabled = false,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

private fun FunSpecRootScope.authAccountProfileTests(ctxProvider: () -> ContractContext) {
    context("AuthAccountRepository profile") {
        test("stores, keeps, and clears display names and avatar bytes, and reads them without loading the bytes") {
            val ctx = ctxProvider()
            ctx.authAccounts.insert(profileAccount("acc-prof-1", "elena")).shouldBeRight()
            ctx.authAccounts.insert(profileAccount("acc-prof-2", "omar", createdAtMs = 1_100L)).shouldBeRight()

            val fresh = ctx.authAccounts.findById("acc-prof-1").shouldBeRight().shouldNotBeNull()
            fresh.displayName.shouldBeNull()
            fresh.hasCustomAvatar shouldBe false
            ctx.authAccounts.findAvatarById("acc-prof-1").shouldBeRight().shouldBeNull()

            val avatarBytes = ALL_BYTE_VALUES + ByteArray(512 * 1024 - ALL_BYTE_VALUES.size) { (it % 251).toByte() }
            val updated =
                ctx.authAccounts
                    .updateProfile(
                        id = "acc-prof-1",
                        displayName = DisplayNameMutation.Set("Elena Kovač"),
                        avatar =
                            AvatarMutation.Set(
                                bytes = avatarBytes,
                                contentType = "image/png",
                                sourceServerId = "srv-prof",
                                avatarUpdatedAtMs = 5_000L,
                            ),
                        updatedAtMs = 5_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            updated.displayName shouldBe "Elena Kovač"
            updated.avatarBytes.shouldBeNull()
            updated.avatarContentType shouldBe "image/png"
            updated.avatarSourceServerId shouldBe "srv-prof"
            updated.avatarUpdatedAtMs shouldBe 5_000L
            updated.hasCustomAvatar shouldBe true
            updated.updatedAtMs shouldBe 5_000L

            val avatar = ctx.authAccounts.findAvatarById("acc-prof-1").shouldBeRight().shouldNotBeNull()
            avatar.bytes.contentEquals(avatarBytes) shouldBe true
            avatar.contentType shouldBe "image/png"
            avatar.sourceServerId shouldBe "srv-prof"
            avatar.updatedAtMs shouldBe 5_000L
            avatar.toString().contains("bytes=<${avatarBytes.size} bytes>") shouldBe true

            // Every account lookup carries the profile, never the bytes
            listOf(
                ctx.authAccounts.findByNormalizedUsername("elena").shouldBeRight().shouldNotBeNull(),
                ctx.authAccounts.findAll().shouldBeRight().single { it.id == "acc-prof-1" },
            ).forEach { record ->
                record.displayName shouldBe "Elena Kovač"
                record.avatarBytes.shouldBeNull()
                record.avatarUpdatedAtMs shouldBe 5_000L
            }

            ctx.authSessions
                .insert(
                    AuthSessionRecord(
                        id = "sess-prof-1",
                        accountId = "acc-prof-1",
                        tokenHash = "tok-prof-1",
                        createdAtMs = 5_000L,
                        expiresAtMs = 60_000L,
                        lastSeenAtMs = 5_000L,
                    ),
                ).shouldBeRight()
            val sessionAccount =
                ctx.authSessions
                    .findSessionAuthContextByTokenHash("tok-prof-1")
                    .shouldBeRight()
                    .shouldNotBeNull()
                    .account
            sessionAccount.displayName shouldBe "Elena Kovač"
            sessionAccount.avatarUpdatedAtMs shouldBe 5_000L
            sessionAccount.avatarBytes.shouldBeNull()

            val profiles = ctx.authAccounts.findProfilesByIds(listOf("acc-prof-1", "missing", "acc-prof-1")).shouldBeRight()
            profiles.keys shouldContainExactly setOf("acc-prof-1")
            profiles.getValue("acc-prof-1").displayName shouldBe "Elena Kovač"
            profiles.getValue("acc-prof-1").hasCustomAvatar shouldBe true
            ctx.authAccounts.findProfilesByIds(emptyList()).shouldBeRight() shouldBe emptyMap()
            val allProfiles = ctx.authAccounts.findAllAccountProfiles().shouldBeRight()
            allProfiles.keys shouldContainExactly setOf("acc-prof-1", "acc-prof-2")
            allProfiles.getValue("acc-prof-2").displayName.shouldBeNull()
            allProfiles.getValue("acc-prof-2").hasCustomAvatar shouldBe false

            // Keep leaves both alone; only the account's update time moves
            val kept = ctx.authAccounts.updateProfile(id = "acc-prof-1", updatedAtMs = 6_000L).shouldBeRight().shouldNotBeNull()
            kept.displayName shouldBe "Elena Kovač"
            kept.avatarUpdatedAtMs shouldBe 5_000L
            kept.updatedAtMs shouldBe 6_000L
            ctx.authAccounts
                .findAvatarById("acc-prof-1")
                .shouldBeRight()
                .shouldNotBeNull()
                .bytes
                .contentEquals(avatarBytes) shouldBe true

            // The display name and avatar change independently
            val renamed =
                ctx.authAccounts
                    .updateProfile(id = "acc-prof-1", displayName = DisplayNameMutation.Set(null), updatedAtMs = 7_000L)
                    .shouldBeRight()
                    .shouldNotBeNull()
            renamed.displayName.shouldBeNull()
            renamed.avatarUpdatedAtMs shouldBe 5_000L

            val cleared =
                ctx.authAccounts
                    .updateProfile(id = "acc-prof-1", avatar = AvatarMutation.Clear, updatedAtMs = 8_000L)
                    .shouldBeRight()
                    .shouldNotBeNull()
            cleared.hasCustomAvatar shouldBe false
            cleared.avatarContentType.shouldBeNull()
            cleared.avatarSourceServerId.shouldBeNull()
            ctx.authAccounts.findAvatarById("acc-prof-1").shouldBeRight().shouldBeNull()

            ctx.authAccounts.updateProfile(id = "missing", displayName = DisplayNameMutation.Set("x"), updatedAtMs = 9_000L)
                .shouldBeRight()
                .shouldBeNull()
            ctx.authAccounts.findAvatarById("missing").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.unifiedViewerProfileTests(ctxProvider: () -> ContractContext) {
    context("Unified viewer profile") {
        test("history, the users list, and user detail show the account's own display name and avatar across servers") {
            val ctx = ctxProvider()
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
            ctx.servers.upsert(sampleServer(id = "srv-plex", name = "Plex")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-jelly", name = "Jellyfin")).shouldBeRight()
            ctx.users
                .upsert(
                    sampleUser(id = "u-elena-plex", serverId = "srv-plex", username = "elena")
                        .copy(displayName = "Elena P", thumbUrl = "https://plex.tv/users/1/avatar"),
                ).shouldBeRight()
            // Jellyfin repeats the username as the display name and has no picture
            ctx.users
                .upsert(
                    sampleUser(id = "u-elena-jelly", serverId = "srv-jelly", username = "elena", externalUserId = "jf-1")
                        .copy(displayName = "elena", createdAtMs = 500L),
                ).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-carol", serverId = "srv-plex", username = "carol").copy(displayName = null)).shouldBeRight()
            ctx.authAccounts.insert(profileAccount("acc-elena", "elena.k")).shouldBeRight()
            ctx.authAccounts
                .replaceLinkedMediaUserIds("acc-elena", setOf("u-elena-plex", "u-elena-jelly"), createdAtMs = 1_000L)
                .shouldBeRight()
            ctx.history
                .insert(sampleHistory(id = "h-jelly", serverId = "srv-jelly", userId = "u-elena-jelly", ratingKey = "jf-movie"))
                .shouldBeRight()
            ctx.history
                .insert(sampleHistory(id = "h-carol", serverId = "srv-plex", userId = "u-carol", ratingKey = "plex-movie"))
                .shouldBeRight()

            val history =
                HistoryQueryService(
                    historyReadRepository = ctx.history,
                    analyticsQueryRepository = ctx.history,
                    userRepository = ctx.users,
                    mediaServerRepository = ctx.servers,
                    authAccountRepository = ctx.authAccounts,
                )
            val streamsAndUsers =
                StreamsAndUsersService(
                    activeSessionRepository = ctx.sessions,
                    userRepository = ctx.users,
                    playbackHistoryRepository = ctx.history,
                    mediaServerRepository = ctx.servers,
                    authAccountRepository = ctx.authAccounts,
                )

            suspend fun historyNames(): Map<String, String?> =
                history.queryHistory(admin, HistoryQueryParams()).shouldBeRight().items.associate { it.record.id to it.user?.shownName }

            suspend fun elenaSummary() =
                streamsAndUsers.listUsers(admin).shouldBeRight().users.single { it.accountId == "acc-elena" }

            // Without an own profile, the linked server's real name wins over one that only repeats the username,
            // while an account's avatar stays null until uploaded or imported.
            historyNames() shouldBe mapOf("h-jelly" to "Elena P", "h-carol" to null)
            elenaSummary().displayName shouldBe "Elena P"
            elenaSummary().avatarUrl.shouldBeNull()
            val identities =
                ViewerIdentityResolver
                    .resolveMediaUserIdentities(ctx.users, ctx.authAccounts, listOf("u-elena-jelly", "u-carol", "u-missing"))
                    .shouldBeRight()
            identities.getValue("u-elena-jelly").avatarUrl.shouldBeNull()
            identities.getValue("u-carol").displayName.shouldBeNull()
            identities.getValue("u-carol").avatarUrl.shouldBeNull()
            identities.getValue("u-missing").user.shouldBeNull()

            ctx.authAccounts
                .updateProfile(
                    id = "acc-elena",
                    displayName = DisplayNameMutation.Set("Elena K"),
                    avatar = AvatarMutation.Set(ALL_BYTE_VALUES, "image/png", sourceServerId = null, avatarUpdatedAtMs = 7_000L),
                    updatedAtMs = 7_000L,
                ).shouldBeRight()

            // The account's own name and versioned avatar now show on every server's rows
            historyNames() shouldBe mapOf("h-jelly" to "Elena K", "h-carol" to null)
            history.getHistoryDetail(admin, "h-jelly").shouldBeRight().user?.shownName shouldBe "Elena K"
            elenaSummary().displayName shouldBe "Elena K"
            elenaSummary().avatarUrl shouldBe "/api/v1/users/acc-elena/avatar?v=7000"
            ViewerIdentityResolver
                .resolveMediaUserIdentities(ctx.users, ctx.authAccounts, listOf("u-elena-plex", "u-elena-jelly"))
                .shouldBeRight()
                .values
                .map { it.displayName to it.avatarUrl }
                .toSet() shouldBe setOf("Elena K" to "/api/v1/users/acc-elena/avatar?v=7000")

            val scopedToJellyfin = streamsAndUsers.getUserDetail(admin, "acc-elena", serverId = "srv-jelly").shouldBeRight().user
            scopedToJellyfin.displayName shouldBe "Elena K"
            scopedToJellyfin.avatarUrl shouldBe "/api/v1/users/acc-elena/avatar?v=7000"

            // The unmerged list is the raw per-server profiles the admin links accounts from
            val raw = streamsAndUsers.listUsers(admin, merged = false).shouldBeRight().users.associateBy { it.id }
            raw.getValue("u-elena-plex").displayName shouldBe "Elena P"
            raw.getValue("u-elena-plex").avatarUrl shouldBe "/api/v1/users/u-elena-plex/avatar"
            raw.getValue("u-elena-jelly").avatarUrl.shouldBeNull()
        }
    }
    unclaimedProfileRepositoryTests(ctxProvider)
    noAuthAdminRepositoryTests(ctxProvider)
}

@Suppress("LongMethod")
private fun FunSpecRootScope.noAuthAdminRepositoryTests(ctxProvider: () -> ContractContext) {
    test("no-auth admin repository insertIfAbsent, primary login admin lookup, and atomic promotions across SQLite and PostgreSQL") {
        val ctx = ctxProvider()
        ctx.servers.upsert(sampleServer("srv-plex")).shouldBeRight()
        ctx.users.upsert(sampleUser(id = "u-noauth-1", serverId = "srv-plex", username = "owner")).shouldBeRight()

        val noAuthRow =
            AuthAccountRecord(
                id = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID,
                username = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME,
                usernameNormalized = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME,
                email = null,
                passwordHash = "",
                role = "ADMIN",
                disabled = false,
                authProvider = app.hononeko.miru.persistence.model.PROVIDER_NONE,
                mediaUserLinkMode = "MANUAL",
                roleMode = "MANUAL",
                displayName = "Home Owner",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        // insertIfAbsent is race-safe and idempotent.
        ctx.authAccounts.insertIfAbsent(noAuthRow).shouldBeRight() shouldBe true
        ctx.authAccounts.insertIfAbsent(noAuthRow).shouldBeRight() shouldBe false

        // Attach links, avatar, preferences, and an API key to verify preservation across promotion.
        ctx.authAccounts.replaceLinkedMediaUserIds(noAuthRow.id, setOf("u-noauth-1"), createdAtMs = 1_100L).shouldBeRight()
        ctx.authAccounts
            .updateProfile(
                id = noAuthRow.id,
                avatar = AvatarMutation.Set(byteArrayOf(9, 8, 7, 6), "image/png", sourceServerId = null, avatarUpdatedAtMs = 1_200L),
                updatedAtMs = 1_200L,
            ).shouldBeRight()
        ctx.userPreferences
            .upsert(
                UserPreferencesRecord(
                    accountId = noAuthRow.id,
                    theme = "dark",
                    timeFormat = "12h",
                    dateFormat = "dmy",
                    defaultStatsRange = "90d",
                    relativeTimestamps = false,
                    timeZone = "Europe/Helsinki",
                    updatedAtMs = 1_300L,
                ),
            ).shouldBeRight()
        ctx.apiKeys
            .insert(
                ApiKeyRecord(
                    id = "key-noauth-1",
                    accountId = noAuthRow.id,
                    name = "NoAuth Key",
                    keyPrefix = "miru_noau",
                    keyHash = "hash-noauth-1",
                    role = "ADMIN",
                    createdAtMs = 1_400L,
                ),
            ).shouldBeRight()

        // PROVIDER_NONE does not count as a login account or login admin.
        ctx.authAccounts.count().shouldBeRight() shouldBe 1L
        ctx.authAccounts.countLoginAccounts().shouldBeRight() shouldBe 0L
        ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 0L
        ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 0L
        ctx.authAccounts.findPrimaryActiveLoginAdmin().shouldBeRight().shouldBeNull()

        // Atomic promoteNoAuthToLocal preserves ID, displayName, avatar, links, preferences, and API keys.
        val promotedLocal =
            ctx.authAccounts
                .promoteNoAuthToLocal(
                    id = noAuthRow.id,
                    username = "admin",
                    usernameNormalized = "admin",
                    email = "admin@miru.local",
                    passwordHash = "hashed-local-pw",
                    updatedAtMs = 2_000L,
                ).shouldBeRight()
                .shouldNotBeNull()
        promotedLocal.id shouldBe noAuthRow.id
        promotedLocal.authProvider shouldBe "LOCAL"
        promotedLocal.username shouldBe "admin"
        promotedLocal.email shouldBe "admin@miru.local"
        promotedLocal.role shouldBe "ADMIN"
        promotedLocal.disabled shouldBe false
        promotedLocal.displayName shouldBe "Home Owner"
        promotedLocal.hasCustomAvatar shouldBe true
        ctx.authAccounts.findLinkedMediaUserIds(noAuthRow.id).shouldBeRight() shouldBe setOf("u-noauth-1")
        ctx.userPreferences.findByAccountId(noAuthRow.id).shouldBeRight()?.timeZone shouldBe "Europe/Helsinki"
        ctx.apiKeys.findById("key-noauth-1").shouldBeRight().shouldNotBeNull().accountId shouldBe noAuthRow.id
        ctx.authAccounts.countLoginAccounts().shouldBeRight() shouldBe 1L
        ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 1L
        ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 1L

        // Second promotion on an already-LOCAL row is a no-op returning null.
        ctx.authAccounts
            .promoteNoAuthToLocal(
                id = noAuthRow.id,
                username = "admin2",
                usernameNormalized = "admin2",
                email = null,
                passwordHash = "other-hash",
                updatedAtMs = 2_100L,
            ).shouldBeRight()
            .shouldBeNull()

        // Primary login admin lookup respects preferred username and createdAtMs/id ordering while skipping disabled admins.
        ctx.authAccounts
            .insert(
                AuthAccountRecord(
                    id = "acc-disabled-admin",
                    username = "disabledadmin",
                    usernameNormalized = "disabledadmin",
                    passwordHash = "hash",
                    role = "ADMIN",
                    disabled = true,
                    authProvider = "LOCAL",
                    createdAtMs = 500L,
                    updatedAtMs = 500L,
                ),
            ).shouldBeRight()
        ctx.authAccounts
            .insert(
                AuthAccountRecord(
                    id = "acc-second-admin",
                    username = "secondadmin",
                    usernameNormalized = "secondadmin",
                    passwordHash = "hash",
                    role = "ADMIN",
                    disabled = false,
                    authProvider = "LOCAL",
                    createdAtMs = 3_000L,
                    updatedAtMs = 3_000L,
                ),
            ).shouldBeRight()
        ctx.authAccounts.findPrimaryActiveLoginAdmin().shouldBeRight()?.id shouldBe noAuthRow.id
        ctx.authAccounts.findPrimaryActiveLoginAdmin("secondadmin").shouldBeRight()?.id shouldBe "acc-second-admin"
        ctx.authAccounts.findPrimaryActiveLoginAdmin("disabledadmin").shouldBeRight()?.id shouldBe noAuthRow.id

        // Atomic promoteNoAuthToOidc works on a fresh PROVIDER_NONE row and preserves profile state.
        val oidcSource =
            noAuthRow.copy(
                id = "system-noauth-oidc-test",
                username = "__miru_noauth_oidc__",
                usernameNormalized = "__miru_noauth_oidc__",
                displayName = "SSO Owner",
            )
        ctx.authAccounts.insertIfAbsent(oidcSource).shouldBeRight() shouldBe true
        val promotedOidc =
            ctx.authAccounts
                .promoteNoAuthToOidc(
                    id = oidcSource.id,
                    username = "sso_owner",
                    usernameNormalized = "sso_owner",
                    email = "owner@example.com",
                    emailVerified = true,
                    externalSubject = "oidc-sub-1",
                    mediaUserLinkMode = "MANUAL",
                    updatedAtMs = 4_000L,
                ).shouldBeRight()
                .shouldNotBeNull()
        promotedOidc.id shouldBe oidcSource.id
        promotedOidc.authProvider shouldBe "OIDC"
        promotedOidc.externalSubject shouldBe "oidc-sub-1"
        promotedOidc.email shouldBe "owner@example.com"
        promotedOidc.emailVerified shouldBe true
        promotedOidc.roleMode shouldBe "AUTO"
        promotedOidc.mediaUserLinkMode shouldBe "MANUAL"
        promotedOidc.displayName shouldBe "SSO Owner"

        // Second OIDC promotion on already-OIDC row returns null.
        ctx.authAccounts
            .promoteNoAuthToOidc(
                id = oidcSource.id,
                username = "sso_owner2",
                usernameNormalized = "sso_owner2",
                email = null,
                emailVerified = null,
                externalSubject = "oidc-sub-2",
                mediaUserLinkMode = "AUTO",
                updatedAtMs = 4_100L,
            ).shouldBeRight()
            .shouldBeNull()
    }
}

private fun FunSpecRootScope.unclaimedProfileRepositoryTests(ctxProvider: () -> ContractContext) {
    test("unclaimed profile repository counts, atomic activation, and dual-DB parity") {
        val ctx = ctxProvider()
        ctx.servers.upsert(sampleServer("srv-plex")).shouldBeRight()
        ctx.servers.upsert(sampleServer("srv-jelly", machineId = "mach-jf").copy(serverType = "JELLYFIN")).shouldBeRight()
        ctx.users.upsert(sampleUser(id = "u-p1", serverId = "srv-plex", username = "sam_p")).shouldBeRight()
        ctx.users.upsert(sampleUser(id = "u-j1", serverId = "srv-jelly", username = "sam_j", externalUserId = "jf-1")).shouldBeRight()

        val unclaimed =
            AuthAccountRecord(
                id = "acc-unclaimed-1",
                username = "unclaimed-accunclaimed",
                usernameNormalized = "unclaimed-accunclaimed",
                email = null,
                passwordHash = "",
                role = "USER",
                disabled = true,
                authProvider = app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED,
                mediaUserLinkMode = "MANUAL",
                roleMode = "MANUAL",
                displayName = "Sam Family",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        ctx.authAccounts.insert(unclaimed).shouldBeRight()
        ctx.authAccounts.replaceLinkedMediaUserIds(unclaimed.id, setOf("u-p1", "u-j1"), createdAtMs = 1_000L).shouldBeRight()
        ctx.authAccounts
            .updateProfile(
                id = unclaimed.id,
                avatar = AvatarMutation.Set(byteArrayOf(1, 2, 3, 4), "image/png", sourceServerId = null, avatarUpdatedAtMs = 2_000L),
                updatedAtMs = 2_000L,
            ).shouldBeRight()

        // Unclaimed rows do not count as login accounts or admins.
        ctx.authAccounts.count().shouldBeRight() shouldBe 1L
        ctx.authAccounts.countLoginAccounts().shouldBeRight() shouldBe 0L
        ctx.authAccounts.countAdmins().shouldBeRight() shouldBe 0L
        ctx.authAccounts.countActiveAdmins().shouldBeRight() shouldBe 0L

        // Atomic activation promotes in-place and preserves displayName, avatar, and links.
        val activated =
            ctx.authAccounts
                .activateUnclaimedAccount(
                    id = unclaimed.id,
                    username = "sam",
                    usernameNormalized = "sam",
                    email = "sam@miru.local",
                    passwordHash = "hashed-pw",
                    role = "USER",
                    updatedAtMs = 3_000L,
                ).shouldBeRight()
                .shouldNotBeNull()
        activated.id shouldBe unclaimed.id
        activated.authProvider shouldBe "LOCAL"
        activated.disabled shouldBe false
        activated.username shouldBe "sam"
        activated.email shouldBe "sam@miru.local"
        activated.displayName shouldBe "Sam Family"
        activated.hasCustomAvatar shouldBe true
        ctx.authAccounts.findLinkedMediaUserIds(unclaimed.id).shouldBeRight() shouldBe setOf("u-p1", "u-j1")
        ctx.authAccounts.countLoginAccounts().shouldBeRight() shouldBe 1L

        // Second activation on an already-LOCAL account is a no-op returning null.
        ctx.authAccounts
            .activateUnclaimedAccount(
                id = unclaimed.id,
                username = "sam2",
                usernameNormalized = "sam2",
                email = null,
                passwordHash = "hashed-pw-2",
                role = "ADMIN",
                updatedAtMs = 4_000L,
            ).shouldBeRight()
            .shouldBeNull()
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.wrappedPatternsPersistenceTests(ctxProvider: () -> ContractContext) {
    context("Wrapped snapshots and pattern queries") {
        test("WrappedSnapshotRepository supports CRUD, upsert, and viewer-scoped/global deletion across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val snapshots = ExposedWrappedSnapshotRepository(ctx.handle)

            snapshots.find("account:a1", 2024, "").shouldBeRight().shouldBeNull()

            val snap1 =
                WrappedSnapshotRecord(
                    viewerScopeKey = "account:a1",
                    utcYear = 2024,
                    timeZoneId = "",
                    detectorVersion = 1,
                    payloadJson = """{"patterns":[]}""",
                    computedAtMs = 10_000L,
                    sourcePlayCount = 12L,
                    sourceMaxStoppedAtMs = 9_500L,
                )
            snapshots.upsert(snap1).shouldBeRight() shouldBe snap1
            snapshots.find("account:a1", 2024, "").shouldBeRight() shouldBe snap1

            val updatedSnap1 = snap1.copy(detectorVersion = 2, computedAtMs = 20_000L, sourcePlayCount = 15L)
            snapshots.upsert(updatedSnap1).shouldBeRight() shouldBe updatedSnap1
            snapshots.find("account:a1", 2024, "").shouldBeRight() shouldBe updatedSnap1

            val snap1Tz = snap1.copy(timeZoneId = "America/New_York", utcYear = 2025)
            val snap2 = snap1.copy(viewerScopeKey = "account:a2", utcYear = 2024)
            val snap3 = snap1.copy(viewerScopeKey = "account:a3", utcYear = 2024)
            snapshots.upsert(snap1Tz).shouldBeRight()
            snapshots.upsert(snap2).shouldBeRight()
            snapshots.upsert(snap3).shouldBeRight()

            snapshots.deleteByViewerScopeKey("account:a1").shouldBeRight() shouldBe 2
            snapshots.find("account:a1", 2024, "").shouldBeRight().shouldBeNull()
            snapshots.find("account:a1", 2025, "America/New_York").shouldBeRight().shouldBeNull()
            snapshots.find("account:a2", 2024, "").shouldBeRight() shouldBe snap2

            snapshots.deleteByViewerScopeKeys(emptyList()).shouldBeRight() shouldBe 0
            snapshots.deleteByViewerScopeKeys(listOf("account:a2")).shouldBeRight() shouldBe 1
            snapshots.find("account:a2", 2024, "").shouldBeRight().shouldBeNull()
            snapshots.find("account:a3", 2024, "").shouldBeRight() shouldBe snap3

            val snap3Current = snap3.copy(utcYear = 2026)
            snapshots.upsert(snap3Current).shouldBeRight()
            snapshots.deleteForYear(2026).shouldBeRight() shouldBe 1
            snapshots.find("account:a3", 2026, "").shouldBeRight().shouldBeNull()
            snapshots.find("account:a3", 2024, "").shouldBeRight() shouldBe snap3

            snapshots.deleteAll().shouldBeRight() shouldBe 1
            snapshots.find("account:a3", 2024, "").shouldBeRight().shouldBeNull()
        }

        test("pattern data queries join media_items_cache and return prior history and active users across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            ctx.servers
                .upsert(MediaServerRecord("srv-pat", "Plex", "PLEX", "mach-pat", "http://plex.pat", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            ctx.users
                .upsert(UserRecord("u-pat", "srv-pat", "ext-pat", "pat", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            ctx.library
                .upsertSection(LibrarySectionRecord("srv-pat", "sec-m", "Movies", "movie", updatedAtMs = 1L))
                .shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-pat",
                            ratingKey = "rk-pat-1",
                            sectionKey = "sec-m",
                            mediaType = "movie",
                            title = "Cached Film",
                            tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L),
                            addedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                        ),
                    ),
                ).shouldBeRight()
            ctx.history
                .insert(
                    PlaybackHistoryRecord(
                        id = "pat-prior",
                        serverId = "srv-pat",
                        userId = "u-pat",
                        media = MediaMetadataRecord("rk-pat-0", "movie", "Old Film", year = 2010, durationMs = 7_200_000L),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7_000,
                        completionPercent = 97.0,
                        isWatched = true,
                        streamTech = StreamTechRecord("direct_play", bandwidthKbps = 10_000),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 2_000L,
                    ),
                ).shouldBeRight()
            ctx.history
                .insert(
                    PlaybackHistoryRecord(
                        id = "pat-curr",
                        serverId = "srv-pat",
                        userId = "u-pat",
                        media = MediaMetadataRecord("rk-pat-1", "movie", "Cached Film", year = 2020, durationMs = 7_200_000L),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7_000,
                        completionPercent = 97.0,
                        isWatched = true,
                        streamTech = StreamTechRecord("direct_play", videoResolution = "4k", bandwidthKbps = 20_000),
                        player =
                            PlayerRecord(
                                playerName = "Living Room Apple TV",
                                playerPlatform = "tvOS",
                                playerProduct = "Plex for Apple TV",
                                location = "lan",
                            ),
                        startedAtMs = 10_000L,
                        stoppedAtMs = 20_000L,
                    ),
                ).shouldBeRight()

            val currentPlays = ctx.history.listPersonalPlaysForPatterns(setOf("u-pat"), fromMs = 5_000L, toMs = 30_000L).shouldBeRight()
            currentPlays shouldHaveSize 1
            currentPlays.single().addedAtMs shouldBe 5_000L
            currentPlays.single().fileSizeBytes shouldBe 8_000_000_000L
            currentPlays.single().bandwidthKbps shouldBe 20_000
            currentPlays.single().videoResolution shouldBe "4k"
            currentPlays.single().playerPlatform shouldBe "tvOS"
            currentPlays.single().playerName shouldBe "Living Room Apple TV"
            currentPlays.single().location shouldBe "lan"
            currentPlays.single().playerProduct shouldBe "Plex for Apple TV"

            val priorPlays = ctx.history.listPersonalPriorHistoryForPatterns(setOf("u-pat"), beforeMs = 5_000L).shouldBeRight()
            priorPlays shouldHaveSize 1
            priorPlays.single().title shouldBe "Old Film"

            val activeUsers = ctx.history.findActiveUserIdsInWindow(fromMs = 5_000L, toMs = 30_000L).shouldBeRight()
            activeUsers shouldContainExactly setOf("u-pat")
        }
    }
}

private fun FunSpecRootScope.enrichedMetadataPersistenceTests(ctxProvider: () -> ContractContext) {
    context("Enriched media item metadata") {
        test("persists enriched media item metadata, preserves it on unenriched upserts, and tracks backfill queue") {
            val ctx = ctxProvider()
            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-meta",
                        name = "Meta Plex",
                        serverType = "plex",
                        machineId = "mach-meta",
                        baseUrl = "http://plex:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            // Insert one enriched item and one unenriched item
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-meta",
                            ratingKey = "m-enriched",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Sci-Fi", "Adventure", "Sci-Fi"),
                            directors = listOf("Denis Villeneuve"),
                            cast = listOf("Timothée Chalamet", "Rebecca Ferguson"),
                            studio = "Warner Bros.",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-meta",
                            ratingKey = "m-pending",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            addedAtMs = 1_500L,
                            updatedAtMs = 1_500L,
                        ),
                    ),
                ).shouldBeRight() shouldBe 2

            ctx.library.countItemsNeedingMetadataEnrichment("srv-meta").shouldBeRight() shouldBe 1L
            ctx.library.countItemsNeedingMetadataEnrichment().shouldBeRight() shouldBe 1L
            ctx.library.findServerIdsNeedingMetadataEnrichment().shouldBeRight() shouldContainExactly setOf("srv-meta")
            ctx.library.findSectionKeysNeedingMetadataEnrichment("srv-meta").shouldBeRight() shouldContainExactly setOf("sec-1")
            ctx.library.findSectionKeysNeedingMetadataEnrichment("   ").shouldBeRight() shouldBe emptySet()

            val loaded =
                ctx.library
                    .findEnrichedMetadata(
                        setOf(
                            "srv-meta" to "m-enriched",
                            "srv-meta" to "m-pending",
                            "srv-meta" to "missing",
                        ),
                    ).shouldBeRight()
            loaded.keys shouldBe setOf("srv-meta" to "m-enriched")
            val duneMeta = loaded.getValue("srv-meta" to "m-enriched")
            duneMeta.genres shouldBe listOf("Sci-Fi", "Adventure")
            duneMeta.directors shouldBe listOf("Denis Villeneuve")
            duneMeta.cast shouldBe listOf("Timothée Chalamet", "Rebecca Ferguson")
            duneMeta.studio shouldBe "Warner Bros."
            duneMeta.metadataSyncedAtMs shouldBe 2_000L

            // Unenriched upsert (metadataSyncedAtMs == null) must preserve existing enriched metadata
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-meta",
                            ratingKey = "m-enriched",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Dune (Updated)",
                            year = 2021,
                            addedAtMs = 1_000L,
                            updatedAtMs = 3_000L,
                            metadataSyncedAtMs = null,
                        ),
                    ),
                ).shouldBeRight()

            val afterUnenrichedUpsert = ctx.library.findRecentlyAdded("srv-meta", limit = 10).shouldBeRight()
            val duneRow = afterUnenrichedUpsert.first { it.ratingKey == "m-enriched" }
            duneRow.title shouldBe "Dune (Updated)"
            duneRow.genres shouldBe listOf("Sci-Fi", "Adventure")
            duneRow.directors shouldBe listOf("Denis Villeneuve")
            duneRow.studio shouldBe "Warner Bros."
            duneRow.metadataSyncedAtMs shouldBe 2_000L

            // Backfilling the pending item clears the backfill queue
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-meta",
                            ratingKey = "m-pending",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            addedAtMs = 1_500L,
                            updatedAtMs = 4_000L,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Denis Villeneuve"),
                            studio = "Paramount",
                            metadataSyncedAtMs = 4_000L,
                        ),
                    ),
                ).shouldBeRight()

            ctx.library.countItemsNeedingMetadataEnrichment("srv-meta").shouldBeRight() shouldBe 0L
            ctx.library.findServerIdsNeedingMetadataEnrichment().shouldBeRight() shouldBe emptySet()
            ctx.library.findSectionKeysNeedingMetadataEnrichment("srv-meta").shouldBeRight() shouldBe emptySet()
            ctx.library.findEnrichedMetadata(emptySet()).shouldBeRight() shouldBe emptyMap()
            verifyShowEnrichedMetadata(ctx)
        }
    }
}

private fun FunSpecRootScope.mediaGraphWriteOptimizationTests(ctxProvider: () -> ContractContext) {
    context("Canonical Media Graph write optimization and merge repointing") {
        test("MediaGraphStore skips no-op re-sync writes, applies real updates, and repoints Seerr & rollup links on merge") {
            val ctx = ctxProvider()
            verifyMediaGraphNoOpReSync(ctx)
            verifyMediaGraphMergeRepointsSeerrAndRollups(ctx)
        }
    }
}

private suspend fun verifyMediaGraphNoOpReSync(ctx: ContractContext) {
    ctx.servers.upsert(sampleServer("srv-mg-1", "Plex A", "mach-mg-1")).shouldBeRight()
    ctx.servers.upsert(sampleServer("srv-mg-2", "Jellyfin B", "mach-mg-2")).shouldBeRight()
    ctx.users.upsert(sampleUser("u-mg-1", "srv-mg-1", "1", "alice")).shouldBeRight()
    ctx.library
        .upsertSection(
            LibrarySectionRecord(
                serverId = "srv-mg-1",
                sectionKey = "1",
                title = "Movies",
                sectionType = "movie",
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    ctx.library
        .upsertSection(
            LibrarySectionRecord(
                serverId = "srv-mg-2",
                sectionKey = "1",
                title = "Movies",
                sectionType = "movie",
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    val baseMovie =
        MediaItemCacheRecord(
            serverId = "srv-mg-1",
            ratingKey = "rk-noop",
            sectionKey = "1",
            mediaType = "movie",
            title = "Interstellar",
            year = 2014,
            thumbPath = "/thumb/interstellar-1",
            addedAtMs = 1_000L,
            updatedAtMs = 1_000L,
            providerGuid = "tmdb://157336",
            externalGuids = listOf("tmdb://157336", "imdb://tt0816692"),
            metadataSyncedAtMs = 1_000L,
        )
    ctx.library.upsertMediaItems(listOf(baseMovie)).shouldBeRight() shouldBe 1

    fun readEntityTimestamps(providerGuid: String): Pair<Long, Long> =
        ctx.handle.dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    "SELECT e.last_synced_at_ms, k.last_seen_at_ms FROM media_entities e " +
                        "JOIN media_entity_keys k ON k.entity_id = e.id " +
                        "WHERE e.provider_guid = ? AND k.server_id = 'srv-mg-1' AND k.rating_key = 'rk-noop'",
                ).use { stmt ->
                    stmt.setString(1, providerGuid)
                    stmt.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getLong(1) to rs.getLong(2)
                    }
                }
        }

    val initialTimestamps = readEntityTimestamps("tmdb://157336")

    // Identical re-sync with a much later updatedAtMs must not touch media_entities or media_entity_keys
    ctx.library.upsertMediaItems(listOf(baseMovie.copy(updatedAtMs = 999_999_999_999L))).shouldBeRight() shouldBe 1
    readEntityTimestamps("tmdb://157336") shouldBe initialTimestamps

    // Real metadata change (title + thumb) updates media_entities and media_entity_keys
    ctx.library
        .upsertMediaItems(
            listOf(
                baseMovie.copy(
                    title = "Interstellar (IMAX)",
                    thumbPath = "/thumb/interstellar-2",
                    updatedAtMs = 999_999_999_999L,
                ),
            ),
        ).shouldBeRight() shouldBe 1
    ctx.handle.dataSource.connection.use { conn ->
        conn
            .prepareStatement("SELECT title, thumb_path FROM media_entities WHERE provider_guid = 'tmdb://157336'")
            .use { stmt ->
                stmt.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1) shouldBe "Interstellar (IMAX)"
                    rs.getString(2) shouldBe "/thumb/interstellar-2"
                }
            }
    }
}

private suspend fun verifyMediaGraphMergeRepointsSeerrAndRollups(ctx: ContractContext) {
    // Two separate entities (different primary GUIDs) merge when a later sync carries both GUIDs,
    // repointing media_requests_cache.media_entity_id and media rollups to the canonical survivor.
    ctx.library
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-mg-1",
                    ratingKey = "rk-dup-a",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Blade Runner 2049",
                    year = 2017,
                    addedAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                    providerGuid = "tmdb://335984",
                    metadataSyncedAtMs = 2_000L,
                ),
                MediaItemCacheRecord(
                    serverId = "srv-mg-2",
                    ratingKey = "rk-dup-b",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "BR2049 Alternate",
                    year = 2017,
                    addedAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                    providerGuid = "imdb://tt1856101",
                    metadataSyncedAtMs = 2_000L,
                ),
            ),
        ).shouldBeRight() shouldBe 2

    val entityIdA =
        ctx.library
            .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://335984"))
            .shouldBeRight()
            .getValue("tmdb://335984")
    val entityIdB =
        ctx.library
            .resolveMediaEntityIdsByExternalGuids("movie", listOf("imdb://tt1856101"))
            .shouldBeRight()
            .getValue("imdb://tt1856101")
    val survivorId = minOf(entityIdA, entityIdB)
    val duplicateId = maxOf(entityIdA, entityIdB)
    (survivorId < duplicateId) shouldBe true

    val requestRepo = ExposedMediaRequestRepository(ctx.handle)
    requestRepo
        .upsertBatch(
            listOf(
                MediaRequestCacheRecord(
                    id = "seerr-int-mg-9001",
                    sourceType = "seerr",
                    sourceInstanceId = "int-mg",
                    externalRequestId = "9001",
                    requestStatus = CanonicalRequestStatus.APPROVED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    is4k = false,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    tmdbId = 335984L,
                    ratingKey = "rk-dup-b",
                    mediaEntityId = duplicateId,
                    requesterDisplayName = "Alice",
                    requestedAtMs = 2_000L,
                    syncedAtMs = 2_000L,
                ),
            ),
        ).shouldBeRight()
    ctx.history
        .insert(
            sampleHistory(
                id = "h-mg-merge",
                serverId = "srv-mg-1",
                userId = "u-mg-1",
                ratingKey = "rk-dup-b",
                mediaType = "movie",
                title = "BR2049 Alternate",
                sectionKey = "1",
                startedAtMs = 1_750_000_000_000L,
                stoppedAtMs = 1_750_003_600_000L,
            ).let {
                it.copy(
                    media = it.media.copy(year = 2017, providerGuid = "imdb://tt1856101"),
                )
            },
        ).shouldBeRight()

    // Upsert item linking both GUIDs -> triggers mergeDuplicateEntities(duplicateId -> survivorId)
    ctx.library
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-mg-1",
                    ratingKey = "rk-dup-a",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Blade Runner 2049",
                    year = 2017,
                    addedAtMs = 2_000L,
                    updatedAtMs = 3_000L,
                    providerGuid = "tmdb://335984",
                    externalGuids = listOf("tmdb://335984", "imdb://tt1856101"),
                    metadataSyncedAtMs = 3_000L,
                ),
            ),
        ).shouldBeRight() shouldBe 1

    requestRepo.findById("seerr-int-mg-9001").shouldBeRight().shouldNotBeNull().mediaEntityId shouldBe survivorId
    ctx.handle.dataSource.connection.use { conn ->
        for (table in listOf("monthly_media_rollups", "server_monthly_media_rollups", "yearly_media_rollups")) {
            conn
                .prepareStatement("SELECT COUNT(*) FROM $table WHERE media_entity_id = ?")
                .use { stmt ->
                    stmt.setLong(1, survivorId)
                    stmt.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 1
                    }
                }
        }
    }
}

private suspend fun verifyShowEnrichedMetadata(ctx: ContractContext) {
    // Show-level enriched metadata lookup merges across cached episodes by (serverId, grandparentRatingKey)
    ctx.library
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-meta",
                    ratingKey = "ep-s1e1",
                    sectionKey = "sec-1",
                    mediaType = "episode",
                    title = "Pilot",
                    grandparentTitle = "Severance",
                    grandparentRatingKey = "show-sev",
                    addedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    directors = listOf("Ben Stiller"),
                    metadataSyncedAtMs = 5_000L,
                ),
                MediaItemCacheRecord(
                    serverId = "srv-meta",
                    ratingKey = "ep-s1e2",
                    sectionKey = "sec-1",
                    mediaType = "episode",
                    title = "Half Loop",
                    grandparentTitle = "Severance",
                    grandparentRatingKey = "show-sev",
                    addedAtMs = 1_100L,
                    updatedAtMs = 1_100L,
                    genres = listOf("Drama", "Sci-Fi"),
                    cast = listOf("Adam Scott"),
                    studio = "Apple TV+",
                    metadataSyncedAtMs = 5_000L,
                ),
            ),
        ).shouldBeRight()

    val showMeta =
        ctx.library
            .findShowEnrichedMetadata(setOf("srv-meta" to "show-sev", "srv-meta" to "missing-show"))
            .shouldBeRight()
    showMeta.keys shouldBe setOf("srv-meta" to "show-sev")
    val sevMeta = showMeta.getValue("srv-meta" to "show-sev")
    sevMeta.genres shouldBe listOf("Drama", "Sci-Fi")
    sevMeta.studio shouldBe "Apple TV+"
    sevMeta.cast shouldBe listOf("Adam Scott")
    sevMeta.directors shouldBe listOf("Ben Stiller")
    ctx.library.findShowEnrichedMetadata(emptySet()).shouldBeRight() shouldBe emptyMap()
}

private fun FunSpecRootScope.personalHighlightsPersistenceTests(ctxProvider: () -> ContractContext) {
    context("Personal highlights snapshots") {
        test("PersonalHighlightsSnapshotRepository supports CRUD, upsert, and viewer-scoped/global deletion across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(ctx.handle)

            snapshots.find("account:h1", "2026:halloween", "").shouldBeRight().shouldBeNull()

            val snap1 =
                PersonalHighlightsSnapshotRecord(
                    viewerScopeKey = "account:h1",
                    windowKey = "2026:halloween",
                    timeZoneId = "",
                    detectorVersion = 1,
                    payloadJson = """{"window":"halloween","title":"Spooky Season","theme":"halloween","patterns":[]}""",
                    computedAtMs = 10_000L,
                    sourcePlayCount = 8L,
                    sourceMaxStoppedAtMs = 9_500L,
                )
            snapshots.upsert(snap1).shouldBeRight() shouldBe snap1
            snapshots.find("account:h1", "2026:halloween", "").shouldBeRight() shouldBe snap1

            val updatedSnap1 = snap1.copy(detectorVersion = 2, computedAtMs = 20_000L, sourcePlayCount = 10L)
            snapshots.upsert(updatedSnap1).shouldBeRight() shouldBe updatedSnap1
            snapshots.find("account:h1", "2026:halloween", "").shouldBeRight() shouldBe updatedSnap1

            val snap1Tz = snap1.copy(timeZoneId = "America/New_York", windowKey = "2026-05:evergreen")
            val snap2 = snap1.copy(viewerScopeKey = "account:h2", windowKey = "2026:halloween")
            val snap3 = snap1.copy(viewerScopeKey = "account:h3", windowKey = "2026:halloween")
            snapshots.upsert(snap1Tz).shouldBeRight()
            snapshots.upsert(snap2).shouldBeRight()
            snapshots.upsert(snap3).shouldBeRight()

            snapshots.deleteByViewerScopeKey("account:h1").shouldBeRight() shouldBe 2
            snapshots.find("account:h1", "2026:halloween", "").shouldBeRight().shouldBeNull()
            snapshots.find("account:h1", "2026-05:evergreen", "America/New_York").shouldBeRight().shouldBeNull()
            snapshots.find("account:h2", "2026:halloween", "").shouldBeRight() shouldBe snap2

            snapshots.deleteByViewerScopeKeys(emptyList()).shouldBeRight() shouldBe 0
            snapshots.deleteByViewerScopeKeys(listOf("account:h2")).shouldBeRight() shouldBe 1
            snapshots.find("account:h2", "2026:halloween", "").shouldBeRight().shouldBeNull()
            snapshots.find("account:h3", "2026:halloween", "").shouldBeRight() shouldBe snap3

            snapshots.deleteAll().shouldBeRight() shouldBe 1
            snapshots.find("account:h3", "2026:halloween", "").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.releaseCheckStatePersistenceTests(ctxProvider: () -> ContractContext) {
    context("Release check state persistence") {
        test("ReleaseCheckStateRepository supports singleton get and upsert across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedReleaseCheckStateRepository(ctx.handle)

            repo.get().shouldBeRight().shouldBeNull()

            val initial =
                ReleaseCheckStateRecord(
                    latestVersion = "1.8.0",
                    latestTagName = "v1.8.0",
                    latestName = "Miru v1.8.0",
                    latestBody = "## Highlights\n- Scheduled release checks",
                    latestHtmlUrl = "https://github.com/hononeko/miru/releases/tag/v1.8.0",
                    latestPublishedAtMs = 1_796_040_000_000L,
                    checkedAtMs = 1_796_050_000_000L,
                    updatedAtMs = 1_796_050_000_000L,
                )
            repo.upsert(initial).shouldBeRight() shouldBe initial
            repo.get().shouldBeRight() shouldBe initial

            val updated =
                initial.copy(
                    latestVersion = "1.9.0",
                    latestTagName = "v1.9.0",
                    latestName = "Miru v1.9.0",
                    latestPublishedAtMs = null,
                    checkedAtMs = 1_796_100_000_000L,
                    updatedAtMs = 1_796_100_000_000L,
                )
            repo.upsert(updated).shouldBeRight() shouldBe updated
            repo.get().shouldBeRight() shouldBe updated
        }
    }
}

private fun FunSpecRootScope.telemetryStatePersistenceTests(ctxProvider: () -> ContractContext) {
    context("Telemetry state persistence") {
        test("TelemetryStateRepository supports singleton get, getOrCreate, and recordSent across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedTelemetryStateRepository(ctx.handle)

            repo.get().shouldBeRight().shouldBeNull()
            repo.recordSent(version = "2.6.0", sentAtMs = 1_796_040_000_000L).shouldBeRight().shouldBeNull()

            val created =
                repo
                    .getOrCreate(
                        installationId = "550e8400-e29b-41d4-a716-446655440000",
                        nowMs = 1_796_050_000_000L,
                    ).shouldBeRight()
            created shouldBe
                TelemetryStateRecord(
                    installationId = "550e8400-e29b-41d4-a716-446655440000",
                    lastSentAtMs = null,
                    lastSentVersion = null,
                    createdAtMs = 1_796_050_000_000L,
                    updatedAtMs = 1_796_050_000_000L,
                )
            repo.get().shouldBeRight() shouldBe created

            // Second getOrCreate preserves the original installationId and timestamps
            val second =
                repo
                    .getOrCreate(
                        installationId = "11111111-2222-4333-8444-555555555555",
                        nowMs = 1_796_060_000_000L,
                    ).shouldBeRight()
            second shouldBe created

            val recorded =
                repo.recordSent(version = "2.6.0-rc.9", sentAtMs = 1_796_100_000_000L).shouldBeRight()
            recorded shouldBe
                created.copy(
                    lastSentAtMs = 1_796_100_000_000L,
                    lastSentVersion = "2.6.0-rc.9",
                    updatedAtMs = 1_796_100_000_000L,
                )
            repo.get().shouldBeRight() shouldBe recorded
        }
    }
}

private fun FunSpecRootScope.backupSettingsPersistenceTests(ctxProvider: () -> ContractContext) {
    context("Backup settings persistence") {
        test("BackupSettingsRepository supports singleton get, upsert, and null reset across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedBackupSettingsRepository(ctx.handle)

            repo.get().shouldBeRight().shouldBeNull()

            val initial = BackupSettingsRecord(retentionCount = 14, retentionDays = 45, updatedAtMs = 1_796_050_000_000L)
            repo.upsert(initial).shouldBeRight() shouldBe initial
            repo.get().shouldBeRight() shouldBe initial

            val reset = BackupSettingsRecord(retentionCount = null, retentionDays = 10, updatedAtMs = 1_796_100_000_000L)
            repo.upsert(reset).shouldBeRight() shouldBe reset
            repo.get().shouldBeRight() shouldBe reset
        }

        test("BackupS3ConfigRepository supports singleton get, upsert, update, and delete across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedBackupS3ConfigRepository(ctx.handle)

            repo.get().shouldBeRight().shouldBeNull()

            val initial =
                BackupS3ConfigRecord(
                    enabled = true,
                    endpoint = "https://s3.us-east-1.amazonaws.com",
                    region = "us-east-1",
                    bucket = "miru-backups",
                    prefix = "miru/prod/",
                    forcePathStyle = false,
                    storageMode = BackupS3StorageMode.MIRROR,
                    clientEncryption = true,
                    encryptedAccessKeyId = "enc-ak-v1",
                    encryptedSecretAccessKey = "enc-sk-v1",
                    retentionCount = 14,
                    retentionDays = 60,
                    updatedAtMs = 1_796_050_000_000L,
                )
            repo.upsert(initial).shouldBeRight() shouldBe initial
            repo.get().shouldBeRight() shouldBe initial

            val updated =
                initial.copy(
                    enabled = false,
                    endpoint = "http://minio.storage.svc:9000",
                    forcePathStyle = true,
                    storageMode = BackupS3StorageMode.UPLOAD_ONLY,
                    retentionCount = null,
                    retentionDays = null,
                    updatedAtMs = 1_796_100_000_000L,
                )
            repo.upsert(updated).shouldBeRight() shouldBe updated
            repo.get().shouldBeRight() shouldBe updated

            repo.delete().shouldBeRight()
            repo.get().shouldBeRight().shouldBeNull()
        }

        test("ExternalIntegrationRepository supports CRUD, stable id updates, and UNIQUE(integration_type) across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedExternalIntegrationRepository(ctx.handle)

            repo.findAll().shouldBeRight().shouldBeEmpty()
            repo.findById("int-missing").shouldBeRight().shouldBeNull()
            repo.findByType(IntegrationType.SEERR).shouldBeRight().shouldBeNull()

            val initial =
                ExternalIntegrationRecord(
                    id = "int-seerr-1",
                    integrationType = IntegrationType.SEERR,
                    baseUrl = "http://seerr.local:5055",
                    encryptedSecret = "v2:enc-secret-1",
                    configJson = """{"syncIntervalMinutes":60}""",
                    enabled = true,
                    createdAtMs = 1_796_050_000_000L,
                    updatedAtMs = 1_796_050_000_000L,
                )
            initial.toString() shouldNotContain "v2:enc-secret-1"

            repo.upsert(initial).shouldBeRight() shouldBe initial
            repo.findById("int-seerr-1").shouldBeRight() shouldBe initial
            repo.findByType(IntegrationType.SEERR).shouldBeRight() shouldBe initial
            repo.findAll().shouldBeRight() shouldContainExactly listOf(initial)

            // Updating with the same id preserves createdAtMs and updates mutable fields
            val updated =
                initial.copy(
                    baseUrl = "https://seerr.example.internal",
                    encryptedSecret = null,
                    configJson = "{}",
                    enabled = false,
                    updatedAtMs = 1_796_100_000_000L,
                )
            repo.upsert(updated).shouldBeRight() shouldBe updated
            repo.findByType(IntegrationType.SEERR).shouldBeRight() shouldBe updated

            // Inserting a second distinct id with the same integrationType violates UNIQUE(integration_type)
            val duplicateType =
                updated.copy(
                    id = "int-seerr-2",
                    updatedAtMs = 1_796_150_000_000L,
                )
            val conflictErr = repo.upsert(duplicateType).shouldBeLeft()
            conflictErr.isUniqueViolation shouldBe true

            // Delete by type
            repo.deleteByType(IntegrationType.SEERR).shouldBeRight() shouldBe true
            repo.deleteByType(IntegrationType.SEERR).shouldBeRight() shouldBe false
            repo.findByType(IntegrationType.SEERR).shouldBeRight().shouldBeNull()
            repo.findAll().shouldBeRight().shouldBeEmpty()
        }
    }
}

@Suppress("LongParameterList")
private fun seerrMediaReq(
    requestId: Long,
    requestStatus: ExternalRequestStatus,
    mediaStatus: ExternalMediaAvailabilityStatus,
    is4k: Boolean,
    mediaType: ExternalMediaType,
    tmdbId: Long? = null,
    tvdbId: Long? = null,
    ratingKey: String? = null,
    mediaEntityId: Long? = null,
    seerrUserId: Long? = null,
    requesterDisplayName: String? = null,
    miruUserId: String? = null,
    miruAccountId: String? = null,
    requestedAtMs: Long,
    availableAtMs: Long? = null,
    syncedAtMs: Long,
): MediaRequestCacheRecord =
    MediaRequestCacheRecord(
        id = "seerr-int-seerr-$requestId",
        sourceType = "seerr",
        sourceInstanceId = "int-seerr",
        externalRequestId = requestId.toString(),
        requestStatus =
            when (requestStatus) {
                ExternalRequestStatus.PENDING -> CanonicalRequestStatus.PENDING
                ExternalRequestStatus.APPROVED -> CanonicalRequestStatus.APPROVED
                ExternalRequestStatus.COMPLETED -> CanonicalRequestStatus.COMPLETED
                ExternalRequestStatus.DECLINED -> CanonicalRequestStatus.DECLINED
                ExternalRequestStatus.FAILED -> CanonicalRequestStatus.FAILED
                ExternalRequestStatus.UNKNOWN -> CanonicalRequestStatus.UNKNOWN
            },
        mediaStatus =
            when (mediaStatus) {
                ExternalMediaAvailabilityStatus.PENDING -> CanonicalMediaAvailabilityStatus.PENDING
                ExternalMediaAvailabilityStatus.PROCESSING -> CanonicalMediaAvailabilityStatus.PROCESSING
                ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE -> CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
                ExternalMediaAvailabilityStatus.AVAILABLE -> CanonicalMediaAvailabilityStatus.AVAILABLE
                ExternalMediaAvailabilityStatus.DELETED -> CanonicalMediaAvailabilityStatus.DELETED
                ExternalMediaAvailabilityStatus.UNKNOWN -> CanonicalMediaAvailabilityStatus.UNKNOWN
            },
        is4k = is4k,
        mediaType =
            if (mediaType == ExternalMediaType.TV) CanonicalRequestMediaType.TV else CanonicalRequestMediaType.MOVIE,
        tmdbId = tmdbId,
        tvdbId = tvdbId,
        ratingKey = ratingKey,
        mediaEntityId = mediaEntityId,
        externalRequesterId = seerrUserId?.toString(),
        requesterDisplayName = requesterDisplayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        requestedAtMs = requestedAtMs,
        availableAtMs = availableAtMs,
        syncedAtMs = syncedAtMs,
    )

@Suppress("LongMethod")
private fun FunSpecRootScope.mediaRequestAnalyticsPersistenceTests(ctxProvider: () -> ContractContext) {
    context("MediaRequestRepository analytics parity") {
        test("supports batch upsert, prune, FK ON DELETE SET NULL, and batch Media Graph lookups across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val repo = ExposedMediaRequestRepository(ctx.handle)

            repo.findAll().shouldBeRight().shouldBeEmpty()
            repo.count().shouldBeRight() shouldBe 0L
            repo.upsertBatch(emptyList()).shouldBeRight() shouldBe 0

            // Seed server, user, auth account, and cached movie/show items to populate media_entities
            ctx.servers.upsert(sampleServer(id = "srv-seerr")).shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "u-req", serverId = "srv-seerr", externalUserId = "ext-req", username = "requester"))
                .shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-req",
                        username = "requester",
                        usernameNormalized = "requester",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-seerr", "1", "Movies", "movie", updatedAtMs = 1_000L)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-seerr", "2", "TV Shows", "show", updatedAtMs = 1_000L)).shouldBeRight()
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-seerr",
                            ratingKey = "rk-movie-1",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "The Matrix",
                            year = 1999,
                            providerGuid = "tmdb://603",
                            externalGuids = listOf("tmdb://603", "imdb://tt0133093"),
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-seerr",
                            ratingKey = "ep-bb-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "rk-show-bb",
                            grandparentProviderGuid = "tvdb://81189",
                            year = 2008,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            // Verify batch Media Graph resolution by external GUID and rating key
            val movieGuidMap =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://603", "tmdb://999999"))
                    .shouldBeRight()
            val movieEntityId = movieGuidMap["tmdb://603"].shouldNotBeNull()
            movieGuidMap.containsKey("tmdb://999999") shouldBe false

            val showGuidMap =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("show", listOf("tvdb://81189"))
                    .shouldBeRight()
            val showEntityId = showGuidMap["tvdb://81189"].shouldNotBeNull()

            ctx.library
                .resolveMediaEntityIdsByRatingKeys("movie", listOf("rk-movie-1", "missing"))
                .shouldBeRight() shouldBe mapOf("rk-movie-1" to movieEntityId)
            ctx.library
                .resolveMediaEntityIdsByRatingKeys("show", listOf("rk-show-bb"))
                .shouldBeRight() shouldBe mapOf("rk-show-bb" to showEntityId)

            val rec1 =
                seerrMediaReq(
                    requestId = 101L,
                    requestStatus = ExternalRequestStatus.APPROVED,
                    mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                    is4k = false,
                    mediaType = ExternalMediaType.MOVIE,
                    tmdbId = 603L,
                    ratingKey = "rk-movie-1",
                    mediaEntityId = movieEntityId,
                    seerrUserId = 7L,
                    requesterDisplayName = "Requester",
                    miruUserId = "u-req",
                    miruAccountId = "acc-req",
                    requestedAtMs = 10_000L,
                    availableAtMs = 12_000L,
                    syncedAtMs = 20_000L,
                )
            val rec2 =
                seerrMediaReq(
                    requestId = 102L,
                    requestStatus = ExternalRequestStatus.PENDING,
                    mediaStatus = ExternalMediaAvailabilityStatus.PROCESSING,
                    is4k = true,
                    mediaType = ExternalMediaType.TV,
                    tvdbId = 81189L,
                    mediaEntityId = showEntityId,
                    requestedAtMs = 15_000L,
                    availableAtMs = null,
                    syncedAtMs = 20_000L,
                )

            repo.upsertBatch(listOf(rec1, rec2)).shouldBeRight() shouldBe 2
            repo.count().shouldBeRight() shouldBe 2L
            repo.findByExternalKey("seerr", "int-seerr", "101").shouldBeRight() shouldBe rec1
            repo.findAll().shouldBeRight().map { it.legacyNumericRequestId() } shouldContainExactly listOf(102L, 101L)

            // Idempotent update in place
            val updated1 = rec1.copy(mediaStatus = CanonicalMediaAvailabilityStatus.DELETED, syncedAtMs = 30_000L)
            repo.upsertBatch(listOf(updated1)).shouldBeRight() shouldBe 1
            repo.findByExternalKey("seerr", "int-seerr", "101").shouldBeRight() shouldBe updated1

            // FK ON DELETE SET NULL: deleting account and media server nulls miru_account_id & miru_user_id without deleting cache row
            ctx.authAccounts.delete("acc-req").shouldBeRight() shouldBe true
            ctx.servers.delete("srv-seerr").shouldBeRight() shouldBe true
            val afterFkDelete = repo.findByExternalKey("seerr", "int-seerr", "101").shouldBeRight().shouldNotBeNull()
            afterFkDelete.miruAccountId.shouldBeNull()
            afterFkDelete.miruUserId.shouldBeNull()
            afterFkDelete.mediaEntityId shouldBe movieEntityId

            // Prune stale request IDs
            repo.pruneNotInForSource("seerr", "int-seerr", setOf("101")).shouldBeRight() shouldBe 1
            repo.findAll().shouldBeRight().map { it.legacyNumericRequestId() } shouldContainExactly listOf(101L)

            // Empty active set prunes everything
            repo.pruneNotInForSource("seerr", "int-seerr", emptySet()).shouldBeRight() shouldBe 1
            repo.count().shouldBeRight() shouldBe 0L

            // deleteAll
            repo.upsertBatch(listOf(rec2.copy(mediaEntityId = null))).shouldBeRight() shouldBe 1
            repo.deleteBySourceType("seerr").shouldBeRight() shouldBe 1
            repo.count().shouldBeRight() shouldBe 0L
        }

        test("findZombieRequests flags movies and TV shows across anyone/requester scopes, linked accounts, and exclusions") {
            val ctx = ctxProvider()
            val repo = ExposedMediaRequestRepository(ctx.handle)
            val exclusions = ExposedLibraryExclusionRepository(ctx.handle)
            val dayMs = 86_400_000L
            val nowMs = 1_760_000_000_000L
            val cutoff60d = nowMs - 60 * dayMs

            ctx.servers.upsert(sampleServer(id = "srv-plex", machineId = "mach-zp-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-jf", machineId = "mach-zp-2").copy(serverType = "jellyfin")).shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "u-alice-p", serverId = "srv-plex", externalUserId = "p-alice", username = "alice"))
                .shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "u-alice-j", serverId = "srv-jf", externalUserId = "j-alice", username = "alice_jf"))
                .shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-bob", serverId = "srv-plex", externalUserId = "p-bob", username = "bob")).shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = nowMs - 200 * dayMs,
                        updatedAtMs = nowMs - 200 * dayMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-alice-p", "u-alice-j"), nowMs).shouldBeRight()

            ctx.library.upsertSection(LibrarySectionRecord("srv-plex", "1", "Movies", "movie", updatedAtMs = nowMs)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-plex", "2", "TV", "show", updatedAtMs = nowMs)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-plex", "3", "Excluded", "movie", updatedAtMs = nowMs)).shouldBeRight()
            ctx.library.upsertSection(LibrarySectionRecord("srv-jf", "1", "JF Movies", "movie", updatedAtMs = nowMs)).shouldBeRight()
            exclusions.replaceForServer("srv-plex", setOf("3"), nowMs).shouldBeRight()

            val gib = 1_073_741_824L
            ctx.library
                .upsertMediaItems(
                    listOf(
                        // Movie A: 4K 45 GB, 0 plays by anyone
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-a",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Zombie Dune",
                            year = 2024,
                            thumbPath = "/thumb/a",
                            tech = MediaItemTechRecord(fileSizeBytes = 45 * gib, videoResolution = "4k"),
                            providerGuid = "tmdb://91001",
                            addedAtMs = nowMs - 95 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Movie B: 12 GB, watched by Bob (not Alice)
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-b",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Zombie Arrival",
                            year = 2016,
                            tech = MediaItemTechRecord(fileSizeBytes = 12 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91002",
                            addedAtMs = nowMs - 80 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Movie C: 8 GB, watched by Alice on linked Jellyfin server
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-c-p",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Zombie Interstellar",
                            year = 2014,
                            tech = MediaItemTechRecord(fileSizeBytes = 8 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91003",
                            addedAtMs = nowMs - 85 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-jf",
                            ratingKey = "rk-c-j",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Zombie Interstellar",
                            year = 2014,
                            tech = MediaItemTechRecord(fileSizeBytes = 8 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91003",
                            addedAtMs = nowMs - 85 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Show D: 3 episodes summing to 15 GB, 0 plays
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "ep-d-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Ep 1",
                            grandparentTitle = "Zombie Andor",
                            grandparentRatingKey = "rk-show-d",
                            grandparentProviderGuid = "tvdb://92001",
                            year = 2022,
                            thumbPath = "/thumb/d",
                            tech = MediaItemTechRecord(fileSizeBytes = 5 * gib, videoResolution = "4k"),
                            addedAtMs = nowMs - 75 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "ep-d-2",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Ep 2",
                            grandparentTitle = "Zombie Andor",
                            grandparentRatingKey = "rk-show-d",
                            grandparentProviderGuid = "tvdb://92001",
                            year = 2022,
                            tech = MediaItemTechRecord(fileSizeBytes = 6 * gib, videoResolution = "1080"),
                            addedAtMs = nowMs - 74 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "ep-d-3",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Ep 3",
                            grandparentTitle = "Zombie Andor",
                            grandparentRatingKey = "rk-show-d",
                            grandparentProviderGuid = "tvdb://92001",
                            year = 2022,
                            tech = MediaItemTechRecord(fileSizeBytes = 4 * gib, videoResolution = "1080"),
                            addedAtMs = nowMs - 73 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Excluded library movie -> must not be flagged
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-ex",
                            sectionKey = "3",
                            mediaType = "movie",
                            title = "Hidden Film",
                            year = 2020,
                            tech = MediaItemTechRecord(fileSizeBytes = 20 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91004",
                            addedAtMs = nowMs - 100 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Too recent (available 10d ago)
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-new",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Brand New",
                            year = 2025,
                            tech = MediaItemTechRecord(fileSizeBytes = 10 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91005",
                            addedAtMs = nowMs - 10 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        // Unmatched Seerr user movies: J1 unwatched, J2 watched by Bob
                        MediaItemCacheRecord(
                            serverId = "srv-jf",
                            ratingKey = "rk-j1",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Unmatched Unwatched",
                            year = 2021,
                            tech = MediaItemTechRecord(fileSizeBytes = 7 * gib, videoResolution = "720"),
                            providerGuid = "tmdb://91006",
                            addedAtMs = nowMs - 120 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-j2",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Unmatched Watched",
                            year = 2021,
                            tech = MediaItemTechRecord(fileSizeBytes = 9 * gib, videoResolution = "1080"),
                            providerGuid = "tmdb://91007",
                            addedAtMs = nowMs - 120 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            val movieGuids =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids(
                        "movie",
                        listOf(
                            "tmdb://91001",
                            "tmdb://91002",
                            "tmdb://91003",
                            "tmdb://91004",
                            "tmdb://91005",
                            "tmdb://91006",
                            "tmdb://91007",
                        ),
                    ).shouldBeRight()
            val showGuids = ctx.library.resolveMediaEntityIdsByExternalGuids("show", listOf("tvdb://92001")).shouldBeRight()

            // Plays: Bob watched Movie B & Movie J2; Alice watched Movie C on linked Jellyfin profile;
            // Movie A had an ancient play BEFORE it was re-requested (must NOT suppress 2026 zombie!)
            listOf(
                sampleHistory(
                    id = "h-b-bob",
                    serverId = "srv-plex",
                    userId = "u-bob",
                    ratingKey = "rk-b",
                    mediaType = "movie",
                    title = "Zombie Arrival",
                    startedAtMs = nowMs - 20 * dayMs,
                    stoppedAtMs = nowMs - 20 * dayMs + 3_600_000L,
                ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://91002")) },
                sampleHistory(
                    id = "h-c-alice-jf",
                    serverId = "srv-jf",
                    userId = "u-alice-j",
                    ratingKey = "rk-c-j",
                    mediaType = "movie",
                    title = "Zombie Interstellar",
                    startedAtMs = nowMs - 15 * dayMs,
                    stoppedAtMs = nowMs - 15 * dayMs + 3_600_000L,
                ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://91003")) },
                sampleHistory(
                    id = "h-a-old",
                    serverId = "srv-plex",
                    userId = "u-alice-p",
                    ratingKey = "rk-a",
                    mediaType = "movie",
                    title = "Zombie Dune",
                    startedAtMs = nowMs - 400 * dayMs,
                    stoppedAtMs = nowMs - 400 * dayMs + 3_600_000L,
                ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://91001")) },
                sampleHistory(
                    id = "h-j2-bob",
                    serverId = "srv-plex",
                    userId = "u-bob",
                    ratingKey = "rk-j2",
                    mediaType = "movie",
                    title = "Unmatched Watched",
                    startedAtMs = nowMs - 30 * dayMs,
                    stoppedAtMs = nowMs - 30 * dayMs + 3_600_000L,
                ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://91007")) },
            ).forEach { ctx.history.insert(it).shouldBeRight() }

            repo
                .upsertBatch(
                    listOf(
                        seerrMediaReq(
                            requestId = 1L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = true,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91001"],
                            miruUserId = "u-alice-p",
                            miruAccountId = "acc-alice",
                            requesterDisplayName = "Alice",
                            requestedAtMs = nowMs - 96 * dayMs,
                            availableAtMs = nowMs - 90 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 2L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91002"],
                            miruUserId = "u-alice-p",
                            miruAccountId = null, // resolved dynamically via auth_account_media_users!
                            requesterDisplayName = "Alice",
                            requestedAtMs = nowMs - 82 * dayMs,
                            availableAtMs = nowMs - 80 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 3L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91003"],
                            miruUserId = "u-alice-p",
                            miruAccountId = "acc-alice",
                            requesterDisplayName = "Alice",
                            requestedAtMs = nowMs - 86 * dayMs,
                            availableAtMs = nowMs - 85 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Two season requests for Show D -> disk space deduplicated in totalReclaimableBytes
                        seerrMediaReq(
                            requestId = 4L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            mediaEntityId = showGuids["tvdb://92001"],
                            miruUserId = "u-bob",
                            requesterDisplayName = "Bob",
                            requestedAtMs = nowMs - 76 * dayMs,
                            availableAtMs = null, // falls back to MIN(media_items_cache.added_at_ms) = nowMs - 75d
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 5L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            tmdbId = 83867L,
                            mediaEntityId = showGuids["tvdb://92001"],
                            miruUserId = "u-bob",
                            requesterDisplayName = "Bob",
                            requestedAtMs = nowMs - 74 * dayMs,
                            availableAtMs = nowMs - 70 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Excluded library request
                        seerrMediaReq(
                            requestId = 6L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91004"],
                            miruUserId = "u-bob",
                            requesterDisplayName = "Bob",
                            requestedAtMs = nowMs - 101 * dayMs,
                            availableAtMs = nowMs - 100 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Too recent (10d < 60d)
                        seerrMediaReq(
                            requestId = 7L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91005"],
                            miruUserId = "u-bob",
                            requesterDisplayName = "Bob",
                            requestedAtMs = nowMs - 11 * dayMs,
                            availableAtMs = nowMs - 10 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Declined request -> ignored
                        seerrMediaReq(
                            requestId = 8L,
                            requestStatus = ExternalRequestStatus.DECLINED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91001"],
                            miruUserId = "u-bob",
                            requesterDisplayName = "Bob",
                            requestedAtMs = nowMs - 98 * dayMs,
                            availableAtMs = nowMs - 90 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Unmatched Seerr user: J1 (0 plays) flagged; J2 (watched by Bob) NOT flagged even in requester scope
                        seerrMediaReq(
                            requestId = 9L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91006"],
                            seerrUserId = 999L,
                            requesterDisplayName = "External Guest",
                            requestedAtMs = nowMs - 121 * dayMs,
                            availableAtMs = nowMs - 120 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 10L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            mediaEntityId = movieGuids["tmdb://91007"],
                            seerrUserId = 999L,
                            requesterDisplayName = "External Guest",
                            requestedAtMs = nowMs - 121 * dayMs,
                            availableAtMs = nowMs - 120 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            // Scope = ANYONE: req 1 (45G), req 4 (15G show, 3 eps), req 5 (15G same show), req 9 (7G on JF)
            // Deduplicated reclaimable bytes = 45 + 15 + 7 = 67 GiB
            val anyone =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, scope = ZombieRequestScope.ANYONE),
                    ).shouldBeRight()
            anyone.totalZombieCount shouldBe 4
            anyone.totalReclaimableBytes shouldBe 67 * gib
            anyone.items.map { it.requestId } shouldContainExactly listOf(1L, 4L, 5L, 9L)
            anyone.items.first { it.requestId == 1L }.tmdbId shouldBe 91001L
            val showItem = anyone.items.first { it.requestId == 4L }
            showItem.mediaType shouldBe ExternalMediaType.TV
            showItem.ratingKey shouldBe "rk-show-d"
            showItem.tmdbId shouldBe null
            anyone.items.first { it.requestId == 5L }.tmdbId shouldBe 83867L
            showItem.fileSizeBytes shouldBe 15 * gib
            showItem.episodeCount shouldBe 3
            showItem.videoResolution shouldBe "4k"
            showItem.availableAtMs shouldBe nowMs - 75 * dayMs
            anyone.requesterBreakdown.map { it.requesterKey to it.totalReclaimableBytes } shouldContainExactly
                listOf("account:acc-alice" to 45 * gib, "user:u-bob" to 15 * gib, "seerr:999" to 7 * gib)

            // Scope = REQUESTER: flags req 2 (12G watched by Bob, 0 plays by Alice),
            // NOT req 3 (Alice watched on JF), NOT req 10 (unmatched)
            val requesterScope =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, scope = ZombieRequestScope.REQUESTER),
                    ).shouldBeRight()
            requesterScope.totalZombieCount shouldBe 5
            requesterScope.totalReclaimableBytes shouldBe 79 * gib
            requesterScope.items.map { it.requestId } shouldContainExactly listOf(1L, 4L, 5L, 2L, 9L)
            val req2 = requesterScope.items.first { it.requestId == 2L }
            req2.totalPlayCount shouldBe 1L
            req2.requesterPlayCount shouldBe 0L
            req2.miruAccountId shouldBe "acc-alice"

            // Filters: serverId, mediaType, requesterId (preserves full requesterBreakdown!), sorting, and pagination
            val jfOnly =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, serverId = "srv-jf"),
                    ).shouldBeRight()
            jfOnly.items.map { it.requestId } shouldContainExactly listOf(9L)

            val tvOnly =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, mediaType = ExternalMediaType.TV),
                    ).shouldBeRight()
            tvOnly.items.map { it.requestId } shouldContainExactly listOf(4L, 5L)

            val aliceFiltered =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = cutoff60d,
                            scope = ZombieRequestScope.REQUESTER,
                            requesterId = "acc-alice",
                            sort = ZombieRequestSort.AGE_DESC,
                            limit = 1,
                            offset = 1,
                        ),
                    ).shouldBeRight()
            aliceFiltered.totalZombieCount shouldBe 2
            aliceFiltered.totalReclaimableBytes shouldBe 57 * gib
            aliceFiltered.items.map { it.requestId } shouldContainExactly listOf(2L)
            aliceFiltered.requesterBreakdown.map { it.requesterKey } shouldContainExactly
                listOf("account:acc-alice", "user:u-bob", "seerr:999")

            // AGE_ASC and SIZE_ASC deterministic ordering
            val bySizeAsc =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, sort = ZombieRequestSort.SIZE_ASC),
                    ).shouldBeRight()
            bySizeAsc.items.map { it.requestId } shouldContainExactly listOf(9L, 4L, 5L, 1L)

            val byAgeAsc =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(unwatchedCutoffMs = cutoff60d, sort = ZombieRequestSort.AGE_ASC),
                    ).shouldBeRight()
            byAgeAsc.items.map { it.requestId } shouldContainExactly listOf(5L, 4L, 1L, 9L)
        }

        test("analyzeRequestFunnel computes monotonic stages, negative-delta guards, time-to-play buckets, and requester stats") {
            val ctx = ctxProvider()
            val repo = ExposedMediaRequestRepository(ctx.handle)
            val nowMs = 1_800_000_000_000L
            val hourMs = 3_600_000L
            val dayMs = 86_400_000L
            val gib = 1024L * 1024L * 1024L

            ctx.servers.upsert(sampleServer(id = "srv-f1", machineId = "mach-f1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-f2", machineId = "mach-f2")).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-f1",
                        sectionKey = "movies",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 4,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-f1",
                        sectionKey = "shows",
                        title = "Shows",
                        sectionType = "show",
                        itemCount = 1,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-f2",
                        sectionKey = "movies-2",
                        title = "Jellyfin Movies",
                        sectionType = "movie",
                        itemCount = 1,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()

            // Linked account acc-alice -> u-alice-1 (srv-f1) + u-alice-2 (srv-f2); u-bob on srv-f1
            ctx.users
                .upsert(
                    UserRecord(
                        id = "u-alice-1",
                        serverId = "srv-f1",
                        externalUserId = "e-a1",
                        username = "alice",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "u-alice-2",
                        serverId = "srv-f2",
                        externalUserId = "e-a2",
                        username = "alice_jf",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "u-bob",
                        serverId = "srv-f1",
                        externalUserId = "e-bob",
                        username = "bob",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-alice-1", "u-alice-2"), nowMs).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-f1",
                            sectionKey = "movies",
                            ratingKey = "rk-fast",
                            mediaType = "movie",
                            title = "Fast Movie",
                            year = 2025,
                            providerGuid = "tmdb://1001",
                            addedAtMs = nowMs - 20 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 20 * gib, videoResolution = "4k"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-f1",
                            sectionKey = "movies",
                            ratingKey = "rk-reupgrade",
                            mediaType = "movie",
                            title = "Re-requested 4K",
                            year = 2024,
                            providerGuid = "tmdb://1002",
                            addedAtMs = nowMs - 15 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 50 * gib, videoResolution = "4k"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-f1",
                            sectionKey = "movies",
                            ratingKey = "rk-slow",
                            mediaType = "movie",
                            title = "Slow Burn",
                            year = 2023,
                            providerGuid = "tmdb://1003",
                            addedAtMs = nowMs - 60 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 12 * gib, videoResolution = "1080"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-f1",
                            sectionKey = "movies",
                            ratingKey = "rk-unwatched",
                            mediaType = "movie",
                            title = "Never Watched",
                            year = 2022,
                            providerGuid = "tmdb://1004",
                            addedAtMs = nowMs - 50 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 18 * gib, videoResolution = "1080"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-f1",
                            sectionKey = "shows",
                            ratingKey = "ep-s1",
                            grandparentRatingKey = "show-s1",
                            grandparentTitle = "Space Show",
                            grandparentProviderGuid = "tmdb://2001",
                            mediaType = "episode",
                            title = "Pilot",
                            year = 2024,
                            addedAtMs = nowMs - 40 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 5 * gib, videoResolution = "1080"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-f2",
                            sectionKey = "movies-2",
                            ratingKey = "jf-fast",
                            mediaType = "movie",
                            title = "Fast Movie",
                            year = 2025,
                            providerGuid = "tmdb://1001",
                            addedAtMs = nowMs - 20 * dayMs,
                            updatedAtMs = nowMs,
                            tech = MediaItemTechRecord(fileSizeBytes = 10 * gib, videoResolution = "1080"),
                        ),
                    ),
                ).shouldBeRight()

            val movieEntities =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://1001", "tmdb://1002", "tmdb://1003", "tmdb://1004"))
                    .shouldBeRight()
            val showEntities =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("show", listOf("tmdb://2001"))
                    .shouldBeRight()

            val fastEntity = movieEntities.getValue("tmdb://1001")
            val reupgradeEntity = movieEntities.getValue("tmdb://1002")
            val slowEntity = movieEntities.getValue("tmdb://1003")
            val unwatchedEntity = movieEntities.getValue("tmdb://1004")
            val showEntity = showEntities.getValue("tmdb://2001")

            repo
                .upsertBatch(
                    listOf(
                        // 1: Alice 4K Fast Movie — watched by Alice on linked srv-f2 2 minutes BEFORE Seerr available_at_ms
                        //    -> negative lag clamps to 0s (< 24h) and is_watched=true (completed)
                        seerrMediaReq(
                            requestId = 101L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = true,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 1001L,
                            mediaEntityId = fastEntity,
                            seerrUserId = 10L,
                            requesterDisplayName = "Alice",
                            miruUserId = "u-alice-1",
                            miruAccountId = "acc-alice",
                            requestedAtMs = nowMs - 21 * dayMs,
                            availableAtMs = nowMs - 20 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // 2: Alice re-requested 4K — has a PRE-REQUEST play 100d ago (must be ignored!) and a real play 3d after available
                        //    -> 1-7d bucket, started only (is_watched=false)
                        seerrMediaReq(
                            requestId = 102L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = true,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 1002L,
                            mediaEntityId = reupgradeEntity,
                            seerrUserId = 10L,
                            requesterDisplayName = "Alice",
                            miruUserId = "u-alice-1",
                            miruAccountId = "acc-alice",
                            requestedAtMs = nowMs - 16 * dayMs,
                            availableAtMs = nowMs - 15 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // 3: Alice pending request (not yet available -> counts in Requested only)
                        seerrMediaReq(
                            requestId = 103L,
                            requestStatus = ExternalRequestStatus.PENDING,
                            mediaStatus = ExternalMediaAvailabilityStatus.PENDING,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 9999L,
                            mediaEntityId = null,
                            seerrUserId = 10L,
                            requesterDisplayName = "Alice",
                            miruUserId = "u-alice-1",
                            miruAccountId = "acc-alice",
                            requestedAtMs = nowMs - 5 * dayMs,
                            availableAtMs = null,
                            syncedAtMs = nowMs,
                        ),
                        // 4: Bob Slow Burn — watched by Bob 35d after available (> 30d bucket), completed
                        seerrMediaReq(
                            requestId = 104L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 1003L,
                            mediaEntityId = slowEntity,
                            seerrUserId = 20L,
                            requesterDisplayName = "Bob",
                            miruUserId = "u-bob",
                            miruAccountId = null,
                            requestedAtMs = nowMs - 61 * dayMs,
                            availableAtMs = nowMs - 60 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // 5: Bob TV show — watched by Alice (not Bob) 10d after available (8-30d bucket for anyone; never for requester!)
                        seerrMediaReq(
                            requestId = 105L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            tmdbId = 2001L,
                            mediaEntityId = showEntity,
                            seerrUserId = 20L,
                            requesterDisplayName = "Bob",
                            miruUserId = "u-bob",
                            miruAccountId = null,
                            requestedAtMs = nowMs - 41 * dayMs,
                            availableAtMs = nowMs - 40 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // 6: Unmapped Seerr user — Never Watched movie (available, 0 plays, requesterMatched=false)
                        seerrMediaReq(
                            requestId = 106L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 1004L,
                            mediaEntityId = unwatchedEntity,
                            seerrUserId = 99L,
                            requesterDisplayName = "External Guest",
                            miruUserId = null,
                            miruAccountId = null,
                            requestedAtMs = nowMs - 51 * dayMs,
                            availableAtMs = nowMs - 50 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // 7: Declined request — must be excluded completely from funnel
                        seerrMediaReq(
                            requestId = 107L,
                            requestStatus = ExternalRequestStatus.DECLINED,
                            mediaStatus = ExternalMediaAvailabilityStatus.UNKNOWN,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 8888L,
                            mediaEntityId = null,
                            seerrUserId = 20L,
                            requesterDisplayName = "Bob",
                            miruUserId = "u-bob",
                            miruAccountId = null,
                            requestedAtMs = nowMs - 10 * dayMs,
                            availableAtMs = null,
                            syncedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            // Seed plays
            val plays =
                listOf(
                    // Fast Movie: Alice watches on linked srv-f2 2 minutes before available_at_ms -> clamps to 0s, completed
                    sampleHistory(
                        id = "fp-1",
                        serverId = "srv-f2",
                        userId = "u-alice-2",
                        ratingKey = "jf-fast",
                        title = "Fast Movie",
                        mediaType = "movie",
                        sectionKey = "movies-2",
                        startedAtMs = nowMs - 20 * dayMs - 120_000L,
                        stoppedAtMs = nowMs - 20 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://1001"), isWatched = true) },
                    // Re-requested 4K: old pre-request play 100d ago (MUST BE IGNORED) + new play 3d after available (not completed)
                    sampleHistory(
                        id = "fp-2-old",
                        serverId = "srv-f1",
                        userId = "u-alice-1",
                        ratingKey = "rk-reupgrade",
                        title = "Re-requested 4K",
                        mediaType = "movie",
                        sectionKey = "movies",
                        startedAtMs = nowMs - 100 * dayMs,
                        stoppedAtMs = nowMs - 100 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://1002"), isWatched = true) },
                    sampleHistory(
                        id = "fp-2-new",
                        serverId = "srv-f1",
                        userId = "u-alice-1",
                        ratingKey = "rk-reupgrade",
                        title = "Re-requested 4K",
                        mediaType = "movie",
                        sectionKey = "movies",
                        startedAtMs = nowMs - 12 * dayMs,
                        stoppedAtMs = nowMs - 12 * dayMs + 600_000L,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://1002"), isWatched = false) },
                    // Slow Burn: Bob watches 35d after available -> > 30d bucket, completed
                    sampleHistory(
                        id = "fp-3",
                        serverId = "srv-f1",
                        userId = "u-bob",
                        ratingKey = "rk-slow",
                        title = "Slow Burn",
                        mediaType = "movie",
                        sectionKey = "movies",
                        startedAtMs = nowMs - 25 * dayMs,
                        stoppedAtMs = nowMs - 25 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://1003"), isWatched = true) },
                    // Space Show: Alice (not requester Bob!) watches episode 10d after available -> 8-30d for anyone, completed
                    sampleHistory(
                        id = "fp-4",
                        serverId = "srv-f1",
                        userId = "u-alice-1",
                        ratingKey = "ep-s1",
                        title = "Pilot",
                        grandparentTitle = "Space Show",
                        mediaType = "episode",
                        sectionKey = "shows",
                        startedAtMs = nowMs - 30 * dayMs,
                        stoppedAtMs = nowMs - 30 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(grandparentProviderGuid = "tmdb://2001"), isWatched = true) },
                )
            plays.forEach { ctx.history.insert(it).shouldBeRight() }

            // All-time report across all servers
            val allReport = repo.analyzeRequestFunnel(RequestFunnelFilter()).shouldBeRight()
            allReport.stages.requestedCount shouldBe 6
            allReport.stages.availableCount shouldBe 5
            allReport.stages.startedByAnyoneCount shouldBe 4
            allReport.stages.completedByAnyoneCount shouldBe 3
            allReport.stages.startedByRequesterCount shouldBe 3
            allReport.stages.completedByRequesterCount shouldBe 2
            allReport.totalRequestedBytes shouldBe (20 + 50 + 12 + 18 + 5) * gib

            // Any-user deltas (sec): [0, 3d, 10d, 35d] -> median = (3d + 10d)/2 = 6.5d, p90 = 35d
            allReport.medianTimeToFirstPlaySec shouldBe (3L * 86_400L + 10L * 86_400L) / 2L
            allReport.p90TimeToFirstPlaySec shouldBe 35L * 86_400L
            // Requester deltas (sec): [0, 3d, 35d] -> median = 3d, p90 = 35d
            allReport.requesterMedianTimeToFirstPlaySec shouldBe 3L * 86_400L
            allReport.requesterP90TimeToFirstPlaySec shouldBe 35L * 86_400L

            allReport.timeToFirstPlayBuckets.associate { it.key to it.count } shouldBe
                mapOf(
                    TimeToFirstPlayBucketKey.UNDER_24H to 1,
                    TimeToFirstPlayBucketKey.ONE_TO_7D to 1,
                    TimeToFirstPlayBucketKey.EIGHT_TO_30D to 1,
                    TimeToFirstPlayBucketKey.OVER_30D to 1,
                    TimeToFirstPlayBucketKey.NEVER_WATCHED to 1,
                )
            allReport.requesterTimeToFirstPlayBuckets.associate { it.key to it.count } shouldBe
                mapOf(
                    TimeToFirstPlayBucketKey.UNDER_24H to 1,
                    TimeToFirstPlayBucketKey.ONE_TO_7D to 1,
                    TimeToFirstPlayBucketKey.EIGHT_TO_30D to 0,
                    TimeToFirstPlayBucketKey.OVER_30D to 1,
                    TimeToFirstPlayBucketKey.NEVER_WATCHED to 2,
                )

            val byRequester = allReport.requesters.associateBy { it.requesterKey }
            val alice = byRequester.getValue("account:acc-alice")
            alice.totalRequests shouldBe 3
            alice.availableCount shouldBe 2
            alice.watchedByRequesterCount shouldBe 2
            alice.completedByRequesterCount shouldBe 1
            alice.watchedByAnyoneCount shouldBe 2
            alice.unwatchedCount shouldBe 0
            alice.medianTimeToFirstPlaySec shouldBe (0L + 3L * 86_400L) / 2L
            alice.totalRequestedBytes shouldBe 70 * gib

            val bob = byRequester.getValue("user:u-bob")
            bob.totalRequests shouldBe 2
            bob.availableCount shouldBe 2
            bob.watchedByRequesterCount shouldBe 1
            bob.watchedByAnyoneCount shouldBe 2
            bob.unwatchedCount shouldBe 0
            bob.requesterMedianTimeToFirstPlaySec shouldBe 35L * 86_400L

            val guest = byRequester.getValue("seerr:99")
            guest.requesterMatched shouldBe false
            guest.totalRequests shouldBe 1
            guest.availableCount shouldBe 1
            guest.watchedByRequesterCount shouldBe 0
            guest.watchedByAnyoneCount shouldBe 0
            guest.unwatchedCount shouldBe 1
            guest.medianTimeToFirstPlaySec shouldBe null

            // Range filter (30d): only Alice's 3 requests (101, 102, 103) fall in last 30d
            val last30d = repo.analyzeRequestFunnel(RequestFunnelFilter(fromMs = nowMs - 30 * dayMs)).shouldBeRight()
            last30d.stages.requestedCount shouldBe 3
            last30d.stages.availableCount shouldBe 2
            last30d.stages.startedByAnyoneCount shouldBe 2

            // Media type filter (tv): only Space Show
            val tvOnly = repo.analyzeRequestFunnel(RequestFunnelFilter(mediaType = ExternalMediaType.TV)).shouldBeRight()
            tvOnly.stages.requestedCount shouldBe 1
            tvOnly.stages.availableCount shouldBe 1
            tvOnly.stages.startedByAnyoneCount shouldBe 1
            tvOnly.stages.startedByRequesterCount shouldBe 0

            // Server filter (srv-f2): only Fast Movie lives on srv-f2 (10 GiB 1080p) and was watched there
            val srv2Only = repo.analyzeRequestFunnel(RequestFunnelFilter(serverId = "srv-f2")).shouldBeRight()
            srv2Only.stages.requestedCount shouldBe 1
            srv2Only.stages.availableCount shouldBe 1
            srv2Only.stages.startedByRequesterCount shouldBe 1
            srv2Only.totalRequestedBytes shouldBe 10 * gib

            // Future range with zero matching requests returns clean empty report
            val emptyRange = repo.analyzeRequestFunnel(RequestFunnelFilter(fromMs = nowMs + dayMs)).shouldBeRight()
            emptyRange.stages.requestedCount shouldBe 0
            emptyRange.medianTimeToFirstPlaySec shouldBe null
            emptyRange.requesters shouldBe emptyList()
        }

        test("findMediaSeerrContext resolves movie, parent show, non-requested TMDB, and multi-request ordering") {
            val ctx = ctxProvider()
            val repo = ExposedMediaRequestRepository(ctx.handle)
            val nowMs = 1_820_000_000_000L

            ctx.servers.upsert(sampleServer(id = "srv-ctx", machineId = "mach-ctx")).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-ctx",
                        sectionKey = "1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 2,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-ctx",
                        sectionKey = "2",
                        title = "TV",
                        sectionType = "show",
                        itemCount = 2,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(sampleUser(id = "u-ctx-alice", serverId = "srv-ctx", externalUserId = "ext-a", username = "alice"))
                .shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-ctx-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        displayName = "Alice",
                        role = "USER",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-ctx-alice", setOf("u-ctx-alice"), nowMs).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-ctx",
                            sectionKey = "1",
                            ratingKey = "rk-movie-req",
                            mediaType = "movie",
                            title = "Requested Movie",
                            year = 2024,
                            providerGuid = "tmdb://693134",
                            externalGuids = listOf("tmdb://693134", "imdb://tt15239678"),
                            addedAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-ctx",
                            sectionKey = "1",
                            ratingKey = "rk-movie-unreq",
                            mediaType = "movie",
                            title = "Organic Movie",
                            year = 1999,
                            providerGuid = "imdb://tt0137523",
                            externalGuids = listOf("imdb://tt0137523", "tmdb://550"),
                            addedAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-ctx",
                            sectionKey = "2",
                            ratingKey = "rk-ep-1",
                            grandparentRatingKey = "rk-show-bb",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            year = 2008,
                            grandparentProviderGuid = "tmdb://1396",
                            addedAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            val movieEntityId =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://693134"))
                    .shouldBeRight()["tmdb://693134"]
                    .shouldNotBeNull()
            val showEntityId =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("show", listOf("tmdb://1396"))
                    .shouldBeRight()["tmdb://1396"]
                    .shouldNotBeNull()

            // Seed multi-request movie (newest 4K, older 1080p, plus declined & failed which MUST be excluded) + TV show request
            repo
                .upsertBatch(
                    listOf(
                        seerrMediaReq(
                            requestId = 501L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 693134L,
                            mediaEntityId = movieEntityId,
                            miruUserId = "u-ctx-alice",
                            miruAccountId = null, // resolved via auth_account_media_users LEFT JOIN
                            requesterDisplayName = "Alice",
                            requestedAtMs = nowMs - 50_000L,
                            availableAtMs = nowMs - 40_000L,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 502L,
                            requestStatus = ExternalRequestStatus.COMPLETED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = true,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 693134L,
                            mediaEntityId = movieEntityId,
                            requesterDisplayName = "Bob 4K",
                            requestedAtMs = nowMs - 10_000L,
                            availableAtMs = nowMs - 5_000L,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 503L,
                            requestStatus = ExternalRequestStatus.DECLINED,
                            mediaStatus = ExternalMediaAvailabilityStatus.UNKNOWN,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 693134L,
                            mediaEntityId = movieEntityId,
                            requesterDisplayName = "Declined User",
                            requestedAtMs = nowMs - 1_000L,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 504L,
                            requestStatus = ExternalRequestStatus.FAILED,
                            mediaStatus = ExternalMediaAvailabilityStatus.UNKNOWN,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 693134L,
                            mediaEntityId = movieEntityId,
                            requesterDisplayName = "Failed User",
                            requestedAtMs = nowMs - 500L,
                            syncedAtMs = nowMs,
                        ),
                        seerrMediaReq(
                            requestId = 601L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            tmdbId = 1396L,
                            mediaEntityId = showEntityId,
                            miruUserId = "u-ctx-alice",
                            miruAccountId = "acc-ctx-alice",
                            requesterDisplayName = "Alice",
                            requestedAtMs = nowMs - 20_000L,
                            syncedAtMs = nowMs,
                        ),
                        // Request without media_entity_id matched via ratingKey fallback
                        seerrMediaReq(
                            requestId = 701L,
                            requestStatus = ExternalRequestStatus.PENDING,
                            mediaStatus = ExternalMediaAvailabilityStatus.PENDING,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 998877L,
                            ratingKey = "rk-unlinked-movie",
                            mediaEntityId = null,
                            requesterDisplayName = "Fallback User",
                            requestedAtMs = nowMs - 15_000L,
                            syncedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            // 1. Movie with multiple requests -> DESC order, excludes declined/failed, resolves effective accountId via join
            val movieCtx =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.MOVIE,
                            serverId = "srv-ctx",
                            rootRatingKey = "rk-movie-req",
                            itemRatingKey = "rk-movie-req",
                        ),
                    ).shouldBeRight()
            movieCtx.mediaEntityId shouldBe movieEntityId
            movieCtx.tmdbId shouldBe 693134L
            movieCtx.requests.map { it.legacyRequestId } shouldContainExactly listOf(502L, 501L)
            movieCtx.requests[0].is4k shouldBe true
            movieCtx.requests[1].miruAccountId shouldBe "acc-ctx-alice"

            // 2. Non-requested movie -> resolves TMDB ID from media_entity_guids with empty requests
            val unreqCtx =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.MOVIE,
                            serverId = "srv-ctx",
                            rootRatingKey = "rk-movie-unreq",
                            itemRatingKey = "rk-movie-unreq",
                        ),
                    ).shouldBeRight()
            unreqCtx.tmdbId shouldBe 550L
            unreqCtx.requests shouldBe emptyList()

            // 3. Episode lookup without rootRatingKey -> resolves parent show entity, show TMDB ID, and show requests
            val episodeCtx =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.TV,
                            serverId = "srv-ctx",
                            rootRatingKey = null,
                            itemRatingKey = "rk-ep-1",
                        ),
                    ).shouldBeRight()
            episodeCtx.mediaEntityId shouldBe showEntityId
            episodeCtx.tmdbId shouldBe 1396L
            episodeCtx.requests.map { it.legacyRequestId } shouldContainExactly listOf(601L)

            // 4. Archived season/episode fallback by unambiguous show title
            val titleFallbackCtx =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.TV,
                            serverId = "srv-ctx",
                            rootRatingKey = null,
                            itemRatingKey = "rk-deleted-season",
                            showTitleFallback = "Breaking Bad",
                        ),
                    ).shouldBeRight()
            titleFallbackCtx.mediaEntityId shouldBe showEntityId
            titleFallbackCtx.tmdbId shouldBe 1396L
            titleFallbackCtx.requests.map { it.legacyRequestId } shouldContainExactly listOf(601L)

            // 5. Fallback lookup by Seerr rating_key when media_entity_id is null
            val fallbackCtx =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.MOVIE,
                            serverId = "srv-ctx",
                            rootRatingKey = "rk-unlinked-movie",
                            itemRatingKey = "rk-unlinked-movie",
                        ),
                    ).shouldBeRight()
            fallbackCtx.mediaEntityId shouldBe null
            fallbackCtx.tmdbId shouldBe 998877L
            fallbackCtx.requests.map { it.legacyRequestId } shouldContainExactly listOf(701L)
        }

        test("analyzePersonalRequestFunnel scopes to caller plays, preserves hasAnyRequests, and sorts waiting newest-first") {
            val ctx = ctxProvider()
            val repo = ExposedMediaRequestRepository(ctx.handle)
            val nowMs = 1_850_000_000_000L
            val dayMs = 86_400_000L
            val hourMs = 3_600_000L

            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-pf1",
                        name = "Plex Home",
                        serverType = "plex",
                        machineId = "mach-pf1",
                        baseUrl = "http://plex-pf1:32400",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "u-pf-alice",
                        serverId = "srv-pf1",
                        externalUserId = "ext-alice",
                        username = "alice",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.users
                .upsert(
                    UserRecord(
                        id = "u-pf-bob",
                        serverId = "srv-pf1",
                        externalUserId = "ext-bob",
                        username = "bob",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-pf-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-pf-alice", setOf("u-pf-alice"), nowMs).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-pf1",
                            sectionKey = "sec-movies",
                            ratingKey = "rk-pf-watched",
                            mediaType = "movie",
                            title = "Watched Film",
                            year = 2024,
                            thumbPath = "/library/metadata/rk-pf-watched/thumb/10",
                            providerGuid = "tmdb://5001",
                            addedAtMs = nowMs - 20 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-pf1",
                            sectionKey = "sec-movies",
                            ratingKey = "rk-pf-wait-old",
                            mediaType = "movie",
                            title = "Older Waiting Film",
                            year = 2023,
                            thumbPath = "/library/metadata/rk-pf-wait-old/thumb/11",
                            providerGuid = "tmdb://5002",
                            addedAtMs = nowMs - 150 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-pf1",
                            sectionKey = "sec-shows",
                            ratingKey = "ep-pf-show",
                            grandparentRatingKey = "show-pf-1",
                            grandparentTitle = "Waiting Show",
                            grandparentProviderGuid = "tmdb://5003",
                            mediaType = "episode",
                            title = "Pilot",
                            year = 2025,
                            thumbPath = "/library/metadata/show-pf-1/thumb/12",
                            addedAtMs = nowMs - 10 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-pf1",
                            sectionKey = "sec-shows",
                            ratingKey = "ep-pf-watched-show",
                            grandparentRatingKey = "show-pf-2",
                            grandparentTitle = "Watched Show",
                            grandparentProviderGuid = "tmdb://5004",
                            mediaType = "episode",
                            title = "Episode 1",
                            year = 2024,
                            addedAtMs = nowMs - 30 * dayMs,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            val movieIds =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://5001", "tmdb://5002"))
                    .shouldBeRight()
            val showIds =
                ctx.library
                    .resolveMediaEntityIdsByExternalGuids("show", listOf("tmdb://5003", "tmdb://5004"))
                    .shouldBeRight()

            repo
                .upsertBatch(
                    listOf(
                        // Alice watched & completed 2 days after available
                        seerrMediaReq(
                            requestId = 201L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 5001L,
                            mediaEntityId = movieIds.getValue("tmdb://5001"),
                            miruAccountId = "acc-pf-alice",
                            miruUserId = null,
                            requestedAtMs = nowMs - 22 * dayMs,
                            availableAtMs = nowMs - 20 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Alice older waiting movie (150d ago; Bob watched it, Alice has NOT -> still waiting for Alice!)
                        seerrMediaReq(
                            requestId = 202L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = true,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 5002L,
                            mediaEntityId = movieIds.getValue("tmdb://5002"),
                            miruUserId = "u-pf-alice",
                            miruAccountId = null,
                            requestedAtMs = nowMs - 155 * dayMs,
                            availableAtMs = nowMs - 150 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Alice newer waiting TV show (10d ago -> appears AFTER 202)
                        seerrMediaReq(
                            requestId = 203L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            tmdbId = 5003L,
                            mediaEntityId = showIds.getValue("tmdb://5003"),
                            miruAccountId = "acc-pf-alice",
                            miruUserId = "u-pf-alice",
                            requestedAtMs = nowMs - 12 * dayMs,
                            availableAtMs = nowMs - 10 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Alice watched show episode 4 days after available (started, not completed)
                        seerrMediaReq(
                            requestId = 204L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.TV,
                            tmdbId = 5004L,
                            mediaEntityId = showIds.getValue("tmdb://5004"),
                            miruAccountId = "acc-pf-alice",
                            requestedAtMs = nowMs - 32 * dayMs,
                            availableAtMs = nowMs - 30 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                        // Alice pending request
                        seerrMediaReq(
                            requestId = 205L,
                            requestStatus = ExternalRequestStatus.PENDING,
                            mediaStatus = ExternalMediaAvailabilityStatus.PENDING,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 5099L,
                            mediaEntityId = null,
                            miruAccountId = "acc-pf-alice",
                            requestedAtMs = nowMs - 5 * dayMs,
                            availableAtMs = null,
                            syncedAtMs = nowMs,
                        ),
                        // Alice declined request -> excluded
                        seerrMediaReq(
                            requestId = 206L,
                            requestStatus = ExternalRequestStatus.DECLINED,
                            mediaStatus = ExternalMediaAvailabilityStatus.UNKNOWN,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 5098L,
                            mediaEntityId = null,
                            miruAccountId = "acc-pf-alice",
                            requestedAtMs = nowMs - 4 * dayMs,
                            availableAtMs = null,
                            syncedAtMs = nowMs,
                        ),
                        // Bob's request -> excluded from Alice's personal funnel
                        seerrMediaReq(
                            requestId = 207L,
                            requestStatus = ExternalRequestStatus.APPROVED,
                            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
                            is4k = false,
                            mediaType = ExternalMediaType.MOVIE,
                            tmdbId = 5001L,
                            mediaEntityId = movieIds.getValue("tmdb://5001"),
                            miruUserId = "u-pf-bob",
                            requestedAtMs = nowMs - 10 * dayMs,
                            availableAtMs = nowMs - 9 * dayMs,
                            syncedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            val plays =
                listOf(
                    // Alice completes Watched Film 2d after available
                    sampleHistory(
                        id = "pf-play-1",
                        serverId = "srv-pf1",
                        userId = "u-pf-alice",
                        ratingKey = "rk-pf-watched",
                        title = "Watched Film",
                        mediaType = "movie",
                        sectionKey = "sec-movies",
                        startedAtMs = nowMs - 18 * dayMs,
                        stoppedAtMs = nowMs - 18 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://5001"), isWatched = true) },
                    // Bob watches Older Waiting Film -> MUST NOT count for Alice!
                    sampleHistory(
                        id = "pf-play-2",
                        serverId = "srv-pf1",
                        userId = "u-pf-bob",
                        ratingKey = "rk-pf-wait-old",
                        title = "Older Waiting Film",
                        mediaType = "movie",
                        sectionKey = "sec-movies",
                        startedAtMs = nowMs - 140 * dayMs,
                        stoppedAtMs = nowMs - 140 * dayMs + hourMs,
                    ).let { it.copy(media = it.media.copy(providerGuid = "tmdb://5002"), isWatched = true) },
                    // Alice starts Watched Show episode 4d after available (not completed)
                    sampleHistory(
                        id = "pf-play-3",
                        serverId = "srv-pf1",
                        userId = "u-pf-alice",
                        ratingKey = "ep-pf-watched-show",
                        title = "Episode 1",
                        grandparentTitle = "Watched Show",
                        mediaType = "episode",
                        sectionKey = "sec-shows",
                        startedAtMs = nowMs - 26 * dayMs,
                        stoppedAtMs = nowMs - 26 * dayMs + 600_000L,
                    ).let {
                        it.copy(
                            media = it.media.copy(grandparentProviderGuid = "tmdb://5004"),
                            isWatched = false,
                        )
                    },
                )
            for (play in plays) {
                ctx.history.insert(play).shouldBeRight()
            }

            // All-time report for Alice
            val allTime =
                repo
                    .analyzePersonalRequestFunnel(
                        PersonalRequestFunnelFilter(
                            accountId = "acc-pf-alice",
                            linkedMediaUserIds = setOf("u-pf-alice"),
                        ),
                    ).shouldBeRight()
            allTime.hasAnyRequests shouldBe true
            allTime.requestedCount shouldBe 5
            allTime.availableCount shouldBe 4
            allTime.watchedByYouCount shouldBe 2
            allTime.completedByYouCount shouldBe 1
            allTime.unwatchedAvailableCount shouldBe 2
            allTime.medianTimeToFirstPlaySec shouldBe (2L * 86_400L + 4L * 86_400L) / 2L
            allTime.waitingCandidates.map { it.requestId } shouldBe listOf(203L, 202L)
            allTime.waitingCandidates[0].sectionKey shouldBe "sec-shows"
            allTime.waitingCandidates[0].mediaType shouldBe ExternalMediaType.TV
            allTime.waitingCandidates[1].sectionKey shouldBe "sec-movies"
            allTime.waitingCandidates[1].is4k shouldBe true
            allTime.waitingCandidates[1].title shouldBe "Older Waiting Film"

            // Narrowed 90d range excludes request 202 (155d ago) while keeping 201, 203, 204, 205
            val last90d =
                repo
                    .analyzePersonalRequestFunnel(
                        PersonalRequestFunnelFilter(
                            accountId = "acc-pf-alice",
                            linkedMediaUserIds = setOf("u-pf-alice"),
                            fromMs = nowMs - 90 * dayMs,
                        ),
                    ).shouldBeRight()
            last90d.hasAnyRequests shouldBe true
            last90d.requestedCount shouldBe 4
            last90d.waitingCandidates.map { it.requestId } shouldBe listOf(203L)

            // Narrowed range with 0 matching requests preserves hasAnyRequests = true
            val emptyWindow =
                repo
                    .analyzePersonalRequestFunnel(
                        PersonalRequestFunnelFilter(
                            accountId = "acc-pf-alice",
                            linkedMediaUserIds = setOf("u-pf-alice"),
                            fromMs = nowMs - 1 * dayMs,
                        ),
                    ).shouldBeRight()
            emptyWindow.hasAnyRequests shouldBe true
            emptyWindow.requestedCount shouldBe 0
            emptyWindow.waitingCandidates shouldBe emptyList()

            // Blank filter returns EMPTY
            val blank =
                repo
                    .analyzePersonalRequestFunnel(PersonalRequestFunnelFilter(accountId = "", linkedMediaUserIds = emptySet()))
                    .shouldBeRight()
            blank.hasAnyRequests shouldBe false
            blank.requestedCount shouldBe 0
        }
    }
}

private fun FunSpecRootScope.librarySectionPlaySummaryTests(ctxProvider: () -> ContractContext) {
    context("Library section play summaries") {
        test("summarizeByLibrarySection aggregates plays, duration and latest play per server across SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            val srv1 =
                ctx.servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-lib-sum-1",
                            name = "Plex 1",
                            serverType = "plex",
                            machineId = "mach-lib-sum-1",
                            baseUrl = "http://plex1:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            val srv2 =
                ctx.servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-lib-sum-2",
                            name = "Plex 2",
                            serverType = "plex",
                            machineId = "mach-lib-sum-2",
                            baseUrl = "http://plex2:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            val u1 =
                ctx.users
                    .upsert(
                        UserRecord(
                            id = "u-lib-sum-1",
                            serverId = srv1.id,
                            externalUserId = "101",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            val u2 =
                ctx.users
                    .upsert(
                        UserRecord(
                            id = "u-lib-sum-2",
                            serverId = srv2.id,
                            externalUserId = "101",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

            ctx.history.summarizeByLibrarySection(srv1.id).shouldBeRight() shouldBe emptyMap()

            fun record(
                id: String,
                serverId: String,
                userId: String,
                sectionKey: String?,
                ratingKey: String,
                mediaType: String,
                title: String,
                grandparentTitle: String? = null,
                watchedSec: Int,
                startedAtMs: Long,
                stoppedAtMs: Long,
            ) = PlaybackHistoryRecord(
                id = id,
                serverId = serverId,
                userId = userId,
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = mediaType,
                        title = title,
                        grandparentTitle = grandparentTitle,
                        librarySectionKey = sectionKey,
                        durationMs = 3_600_000L,
                    ),
                viewOffsetMs = 3_600_000L,
                watchedDurationSec = watchedSec,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerName = "Apple TV", location = "lan"),
                startedAtMs = startedAtMs,
                stoppedAtMs = stoppedAtMs,
            )

            ctx.history.insert(record("p-1", srv1.id, u1.id, "1", "10", "movie", "Akira", null, 300, 10_000L, 10_300L)).shouldBeRight()
            ctx.history.insert(record("p-2", srv1.id, u1.id, "1", "11", "movie", "Heat", null, 700, 20_000L, 20_700L)).shouldBeRight()
            // Tie on started_at_ms resolved by stopped_at_ms DESC, then id DESC
            ctx.history
                .insert(record("p-3a", srv1.id, u1.id, "2", "20", "episode", "Ep 1", "Severance", 400, 30_000L, 30_400L))
                .shouldBeRight()
            ctx.history
                .insert(record("p-3b", srv1.id, u1.id, "2", "21", "episode", "Ep 2", "Severance", 500, 30_000L, 30_500L))
                .shouldBeRight()
            // Null and blank library_section_key must be ignored
            ctx.history.insert(record("p-null", srv1.id, u1.id, null, "90", "live_tv", "News", null, 999, 40_000L, 40_999L)).shouldBeRight()
            ctx.history.insert(record("p-blank", srv1.id, u1.id, "", "91", "movie", "Blank", null, 999, 41_000L, 41_999L)).shouldBeRight()
            // Other server plays in section "1" must not bleed into srv1
            ctx.history.insert(record("p-other", srv2.id, u2.id, "1", "99", "movie", "Other", null, 9999, 99_000L, 99_999L)).shouldBeRight()

            ctx.history.summarizeByLibrarySection(srv1.id).shouldBeRight() shouldBe
                mapOf(
                    "1" to
                        LibrarySectionPlaySummary(
                            sectionKey = "1",
                            plays = 2L,
                            durationSec = 1000L,
                            lastStartedAtMs = 20_000L,
                            lastRatingKey = "11",
                            lastMediaType = "movie",
                            lastTitle = "Heat",
                            lastGrandparentTitle = null,
                        ),
                    "2" to
                        LibrarySectionPlaySummary(
                            sectionKey = "2",
                            plays = 2L,
                            durationSec = 900L,
                            lastStartedAtMs = 30_000L,
                            lastRatingKey = "21",
                            lastMediaType = "episode",
                            lastTitle = "Ep 2",
                            lastGrandparentTitle = "Severance",
                        ),
                )

            // Scoped and fail-closed empty TenantScope checks across both SQLite and PostgreSQL
            ctx.history.summarizeByLibrarySections(tenantScope = TenantScope.Users(emptySet())).shouldBeRight() shouldBe emptyMap()
            ctx.history
                .summarizeByLibrarySections(tenantScope = TenantScope.of(u2.id))
                .shouldBeRight()
                .keys shouldBe setOf(srv2.id to "1")
            ctx.history
                .summarizeByLibrarySections(tenantScope = TenantScope.AllUsers)
                .shouldBeRight()
                .keys shouldBe setOf(srv1.id to "1", srv1.id to "2", srv2.id to "1")
        }
    }
}

private fun FunSpecRootScope.normalizedPlatformAndRollupSummaryTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository normalized platform backfill and rollup summaries") {
        test("summarizeByUser scopes by serverId using daily_playback_rollups") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()

            ctx.history
                .insert(sampleHistory(id = "s-1", userId = "u-1", ratingKey = "m-1").copy(watchedDurationSec = 300))
                .shouldBeRight()
            ctx.history
                .insert(sampleHistory(id = "s-2", serverId = "srv-2", userId = "u-2", ratingKey = "m-2").copy(watchedDurationSec = 500))
                .shouldBeRight()

            ctx.history.summarizeByUser(setOf("u-1", "u-2"), serverId = "srv-1").shouldBeRight() shouldBe
                mapOf("u-1" to UserPlaybackSummary(userId = "u-1", totalPlays = 1L, totalWatchDurationSec = 300L))
            ctx.history.summarizeByUser(setOf("u-1", "u-2"), serverId = "srv-2").shouldBeRight() shouldBe
                mapOf("u-2" to UserPlaybackSummary(userId = "u-2", totalPlays = 1L, totalWatchDurationSec = 500L))
            ctx.history.summarizeByUser(setOf("u-1", "u-2"), serverId = "srv-other").shouldBeRight() shouldBe emptyMap()
        }

        test("history platform filter resolves normalized platforms from history_device_dim including Unknown") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val p1 =
                sampleHistory(
                    id = "bf-1",
                    userId = "u-1",
                    ratingKey = "m-1",
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                ).copy(player = PlayerRecord(playerName = "Living Room", playerPlatform = "tvOS", playerProduct = "Plex for Apple TV"))
            val p2 =
                sampleHistory(
                    id = "bf-2",
                    userId = "u-1",
                    ratingKey = "m-2",
                    startedAtMs = 3_000L,
                    stoppedAtMs = 4_000L,
                ).copy(player = PlayerRecord(playerName = null, playerPlatform = null, playerProduct = null))
            ctx.history.insert(p1).shouldBeRight()
            ctx.history.insert(p2).shouldBeRight()

            val tvosPage = ctx.history.query(HistoryFilter(platforms = setOf("tvOS"))).shouldBeRight()
            tvosPage.totalCount shouldBe 1L
            tvosPage.items.map { it.id } shouldContainExactly listOf("bf-1")

            val unknownPage = ctx.history.query(HistoryFilter(platforms = setOf("Unknown"))).shouldBeRight()
            unknownPage.totalCount shouldBe 1L
            unknownPage.items.map { it.id } shouldContainExactly listOf("bf-2")
        }
    }
}

private fun FunSpecRootScope.historyDimensionWriteAndRollbackTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository star-schema device and stream-profile dimensions") {
        test("dual-writes deduplicated dim IDs, distinguishes null vs empty strings, and is rollback-safe") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()

            val base =
                sampleHistory(
                    id = "dim-1",
                    userId = "u-1",
                    ratingKey = "m-1",
                    startedAtMs = 10_000L,
                    stoppedAtMs = 20_000L,
                ).copy(
                    player =
                        PlayerRecord(
                            playerName = "Living Room",
                            playerPlatform = "tvOS",
                            playerProduct = "Plex for Apple TV",
                            playerMachineId = "apple-tv-1",
                        ),
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            hwTranscode = true,
                            videoCodec = "hevc",
                            transcodeVideoCodec = "h264",
                            videoResolution = "4k",
                            transcodeVideoResolution = "1080p",
                            audioCodec = "eac3",
                            audioChannels = 6,
                            container = "mkv",
                            transcodeContainer = "mp4",
                            subtitleDecision = "burn",
                            subtitleCodec = "pgs",
                            hdrToneMapped = true,
                            serverTranscodeReasons = "SubtitleCodecNotSupported",
                        ),
                    primaryTranscodeCause = "subtitle_burn",
                    transcodeCauses = "subtitle_burn,hdr_tone_map",
                )

            // Same device & stream profile written via insert, insertIfAbsentByImportKey, and batch insert share dim IDs
            ctx.history.insert(base).shouldBeRight()
            ctx.history
                .insertIfAbsentByImportKey(
                    base.copy(id = "dim-2", externalImportKey = "imp-2", startedAtMs = 30_000L, stoppedAtMs = 40_000L),
                ).shouldBeRight() shouldBe true
            ctx.history
                .insertBatchIfAbsentByImportKey(
                    listOf(
                        base.copy(id = "dim-3", externalImportKey = "imp-3", startedAtMs = 50_000L, stoppedAtMs = 60_000L),
                        base.copy(
                            id = "dim-null-name",
                            externalImportKey = "imp-4",
                            player = base.player.copy(playerName = null),
                            streamTech = base.streamTech.copy(serverTranscodeReasons = null),
                            startedAtMs = 70_000L,
                            stoppedAtMs = 80_000L,
                        ),
                        base.copy(
                            id = "dim-empty-name",
                            externalImportKey = "imp-5",
                            player = base.player.copy(playerName = ""),
                            streamTech = base.streamTech.copy(serverTranscodeReasons = ""),
                            startedAtMs = 90_000L,
                            stoppedAtMs = 100_000L,
                        ),
                    ),
                ).shouldBeRight() shouldBe 3

            // Verify rollback does not poison the dimension cache with an uncommitted ID
            val txRunner = ExposedTransactionRunner(ctx.handle)
            val rolledBackRecord =
                base.copy(
                    id = "dim-rollback",
                    player = PlayerRecord(playerName = "Rollback Box", playerPlatform = "Roku", playerProduct = "Plex for Roku"),
                    startedAtMs = 110_000L,
                    stoppedAtMs = 120_000L,
                )
            txRunner
                .withTransaction("test_dim_rollback") {
                    ctx.history.insert(rolledBackRecord).map {}.bind()
                    raise(MiruError.ValidationError("force rollback"))
                }.shouldBeLeft()

            // Re-inserting the exact same player after rollback must succeed (no stale FK ID in cache)
            ctx.history.insert(rolledBackRecord.copy(id = "dim-after-rollback")).shouldBeRight()

            // Verify updateMergedSession updates dim IDs when stream tech changes
            val updatedMerged =
                base.copy(
                    id = "dim-1",
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    primaryTranscodeCause = null,
                    transcodeCauses = null,
                )
            ctx.history.updateMergedSession(updatedMerged).shouldBeRight() shouldBe true

            val dimCounts =
                ctx.handle.readDatabase
                    .exposedReadQuery("check_dim_counts") {
                        val deviceRows = HistoryDeviceDimTable.selectAll().count()
                        val profileRows = HistoryStreamProfileDimTable.selectAll().count()
                        deviceRows to profileRows
                    }.shouldBeRight()

            // 4 distinct devices: Living Room, null-name, empty-name, Rollback Box
            dimCounts.first shouldBe 4L
            // 4 distinct stream profiles: original transcode, null reasons, empty reasons, merged direct_play
            dimCounts.second shouldBe 4L
        }
    }
}

private fun sampleStarSchemaParityRecords(): List<PlaybackHistoryRecord> =
    listOf(
        sampleHistory(
            id = "star-1",
            userId = "u-1",
            ratingKey = "m-1",
            startedAtMs = 10_000L,
            stoppedAtMs = 20_000L,
        ).copy(
            watchedDurationSec = 1200,
            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex for Apple TV"),
            streamTech =
                StreamTechRecord(
                    streamDecision = "direct_play",
                    videoCodec = "hevc",
                    audioCodec = "eac3",
                    container = "mkv",
                ),
        ),
        sampleHistory(
            id = "star-2",
            userId = "u-1",
            ratingKey = "m-2",
            startedAtMs = 30_000L,
            stoppedAtMs = 40_000L,
        ).copy(
            watchedDurationSec = 600,
            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Chrome", playerProduct = "Plex Web"),
            streamTech =
                StreamTechRecord(
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    audioDecision = "transcode",
                    hwTranscode = true,
                    videoCodec = "hevc",
                    transcodeVideoCodec = "h264",
                    videoResolution = "4k",
                    transcodeVideoResolution = "1080p",
                    audioCodec = "truehd",
                    transcodeAudioCodec = "aac",
                    audioChannels = 8,
                    transcodeAudioChannels = 2,
                    container = "mkv",
                    transcodeContainer = "mp4",
                    subtitleDecision = "burn",
                    subtitleCodec = "pgs",
                    hdrToneMapped = true,
                ),
            primaryTranscodeCause = "subtitle_burn_in",
            transcodeCauses = "subtitle_burn_in,hdr_tone_map",
        ),
        sampleHistory(
            id = "star-3",
            userId = "u-1",
            ratingKey = "m-3",
            startedAtMs = 50_000L,
            stoppedAtMs = 60_000L,
        ).copy(
            watchedDurationSec = 900,
            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Chrome", playerProduct = "Plex Web"),
            streamTech =
                StreamTechRecord(
                    streamDecision = "transcode",
                    videoDecision = "copy",
                    audioDecision = "transcode",
                    videoCodec = "h264",
                    audioCodec = "dts",
                    transcodeAudioCodec = "aac",
                    container = "mkv",
                    transcodeContainer = "mp4",
                ),
            primaryTranscodeCause = null,
            transcodeCauses = null,
        ),
    )

private fun FunSpecRootScope.historyDimensionBackfillAndParityTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository star-schema dim-backed analytics and filters") {
        test("dim-backed analytics, breakdowns, and filters work accurately from cold dim cache") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            sampleStarSchemaParityRecords().forEach { ctx.history.insert(it).shouldBeRight() }

            // Query using a fresh repo (cold in-memory dim cache) to verify DB-backed dim loading
            val freshRepo = ExposedPlaybackHistoryRepository(ctx.handle)
            val dimClients = mutableListOf<ClientStatsGroup>()
            freshRepo.forEachClientStatsGroup { dimClients += it }.shouldBeRight()
            dimClients.sumOf { it.playCount } shouldBe 3L
            dimClients.sumOf { it.watchDurationSec } shouldBe 2700L

            val dimCausesExcl = mutableListOf<TranscodeCauseStatsGroup>()
            freshRepo.forEachTranscodeCauseStatsGroup(excludeDirectPlay = true) { dimCausesExcl += it }.shouldBeRight()
            dimCausesExcl.sumOf { it.playCount } shouldBe 2L

            val dimCausesAll = mutableListOf<TranscodeCauseStatsGroup>()
            freshRepo.forEachTranscodeCauseStatsGroup(excludeDirectPlay = false) { dimCausesAll += it }.shouldBeRight()
            dimCausesAll.sumOf { it.playCount } shouldBe 3L

            val dimBreakdown = freshRepo.summarizeUserPlaybackBreakdown(setOf("u-1"), serverId = "srv-1").shouldBeRight()
            dimBreakdown.sumOf { it.playCount } shouldBe 3L

            freshRepo.query(HistoryFilter(platforms = setOf("tvOS"))).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("star-1")
            freshRepo.query(HistoryFilter(players = setOf("Plex Web"))).shouldBeRight().items.map { it.id } shouldContainExactly
                listOf("star-3", "star-2")
            val burnInIds =
                freshRepo.query(HistoryFilter(transcodeCauses = setOf("subtitle_burn_in"))).shouldBeRight().items.map { it.id }
            burnInIds shouldContainExactly listOf("star-2")
            val audioIds =
                freshRepo.query(HistoryFilter(transcodeCauses = setOf("audio_codec"))).shouldBeRight().items.map { it.id }
            audioIds shouldContainExactly listOf("star-3")

            // Non-matching filters short-circuit cleanly to empty page
            freshRepo.query(HistoryFilter(platforms = setOf("PlayStation"))).shouldBeRight().totalCount shouldBe 0L
            freshRepo.query(HistoryFilter(players = setOf("NoSuchPlayer"))).shouldBeRight().totalCount shouldBe 0L
            freshRepo.query(HistoryFilter(transcodeCauses = setOf("bandwidth_limit"))).shouldBeRight().totalCount shouldBe 0L
        }
    }
}

private fun FunSpecRootScope.historyMediaDimensionWriteAndCascadeTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository history_media_dim dual-write and server cascade") {
        test("deduplicates identical media rows per server and cascades cleanly on server delete and re-create") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1", machineId = "m-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()

            val m1 =
                sampleHistory(
                    id = "md-1",
                    serverId = "srv-1",
                    userId = "u-1",
                    ratingKey = "rk-1",
                    startedAtMs = 1_000L,
                    stoppedAtMs = 2_000L,
                )
            ctx.history.insert(m1).shouldBeRight()
            ctx.history
                .insertIfAbsentByImportKey(
                    m1.copy(id = "md-2", externalImportKey = "m-imp-2", startedAtMs = 3_000L, stoppedAtMs = 4_000L),
                ).shouldBeRight() shouldBe true
            ctx.history
                .insertBatchIfAbsentByImportKey(
                    listOf(
                        m1.copy(id = "md-3", externalImportKey = "m-imp-3", startedAtMs = 5_000L, stoppedAtMs = 6_000L),
                        m1.copy(
                            id = "md-4",
                            serverId = "srv-2",
                            userId = "u-2",
                            externalImportKey = "m-imp-4",
                            startedAtMs = 7_000L,
                            stoppedAtMs = 8_000L,
                        ),
                    ),
                ).shouldBeRight() shouldBe 2

            val initialMediaRows =
                ctx.handle.readDatabase
                    .exposedReadQuery("check_media_dim_counts") { HistoryMediaDimTable.selectAll().count() }
                    .shouldBeRight()
            // 1 media dim for srv-1 + 1 distinct media dim for srv-2
            initialMediaRows shouldBe 2L

            // Deleting srv-2 cascades cleanly to history_media_dim and playback_history
            ctx.servers.delete("srv-2").shouldBeRight() shouldBe true
            val afterDeleteCount =
                ctx.handle.readDatabase
                    .exposedReadQuery("check_media_dim_after_delete") { HistoryMediaDimTable.selectAll().count() }
                    .shouldBeRight()
            afterDeleteCount shouldBe 1L

            // Re-creating srv-2 with the same ID and inserting the same media succeeds (no stale cached FK)
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "m-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", externalUserId = "2")).shouldBeRight()
            ctx.history
                .insert(m1.copy(id = "md-5", serverId = "srv-2", userId = "u-2", startedAtMs = 9_000L, stoppedAtMs = 10_000L))
                .shouldBeRight()
        }
    }
}

private fun sampleMediaDimParityRecords(): List<PlaybackHistoryRecord> =
    listOf(
        sampleHistory(id = "mp-mov", userId = "u-1", ratingKey = "rk-mov", startedAtMs = 10_000L, stoppedAtMs = 20_000L).copy(
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-mov",
                    mediaType = "movie",
                    title = "Dune: Part Two",
                    year = 2024,
                    librarySectionKey = "1",
                    durationMs = 9_960_000L,
                ),
            watchedDurationSec = 3600,
        ),
        sampleHistory(id = "mp-ep", userId = "u-1", ratingKey = "rk-ep-1", startedAtMs = 30_000L, stoppedAtMs = 40_000L).copy(
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-ep-1",
                    mediaType = "episode",
                    title = "Good News About Hell",
                    parentTitle = "Season 1",
                    grandparentTitle = "Severance",
                    parentIndex = 1,
                    mediaIndex = 1,
                    year = 2022,
                    librarySectionKey = "2",
                    durationMs = 3_420_000L,
                ),
            watchedDurationSec = 3000,
        ),
        sampleHistory(id = "mp-trk", userId = "u-1", ratingKey = "rk-trk-1", startedAtMs = 50_000L, stoppedAtMs = 60_000L).copy(
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-trk-1",
                    mediaType = "track",
                    title = "Time",
                    parentTitle = "The Dark Side of the Moon",
                    grandparentTitle = "Pink Floyd",
                    parentIndex = 1,
                    mediaIndex = 4,
                    year = 1973,
                    librarySectionKey = "3",
                    durationMs = 413_000L,
                ),
            watchedDurationSec = 413,
        ),
    )

private fun FunSpecRootScope.historyMediaDimensionSearchAndLookupParityTests(ctxProvider: () -> ContractContext) {
    context("PlaybackHistoryRepository history_media_dim search and media summaries") {
        test("media search, rating-key lookups, and hierarchical summaries resolve via history_media_dim") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            sampleMediaDimParityRecords().forEach { ctx.history.insert(it).shouldBeRight() }

            val showCrit = MediaPlayMatchCriteria.Show(showRatingKey = "rk-show-1", seriesTitle = "Severance")
            val seasonCrit = MediaPlayMatchCriteria.Season("rk-s1", "rk-show-1", "Severance", 1, "Season 1")
            val albumCrit = MediaPlayMatchCriteria.Album("rk-alb-1", "The Dark Side of the Moon", "rk-art-1", "Pink Floyd")
            val artistCrit = MediaPlayMatchCriteria.Artist("rk-art-1", "Pink Floyd")
            val exactCrit = MediaPlayMatchCriteria.ExactItem("rk-mov")

            ctx.history.query(HistoryFilter(q = "dune")).shouldBeRight().items.map { it.id } shouldContainExactly listOf("mp-mov")
            ctx.history.query(HistoryFilter(q = "severance")).shouldBeRight().items.map { it.id } shouldContainExactly listOf("mp-ep")
            ctx.history.query(HistoryFilter(q = "dark side")).shouldBeRight().items.map { it.id } shouldContainExactly listOf("mp-trk")
            ctx.history.query(HistoryFilter(q = "no-such-title-xyz")).shouldBeRight().totalCount shouldBe 0L
            ctx.history.summarizeByRatingKey("rk-mov", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight().totalPlays shouldBe 1L
            ctx.history.summarizeByRatingKey("rk-missing", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight() shouldBe
                MediaPlaySummary.EMPTY
            ctx.history.summarizeSeriesByTitle("Severance", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight().totalPlays shouldBe 1L
            ctx.history.summarizeSeriesByTitle("Missing Show", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight() shouldBe
                MediaPlaySummary.EMPTY
            ctx.history.findLatestByRatingKey("rk-mov", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight()?.id shouldBe "mp-mov"
            ctx.history.findLatestByRatingKey("rk-missing", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight().shouldBeNull()
            ctx.history.summarizeAndListRecent(showCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5)
                .shouldBeRight().summary.totalPlays shouldBe 1L
            ctx.history.summarizeAndListRecent(seasonCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5)
                .shouldBeRight().summary.totalPlays shouldBe 1L
            ctx.history.summarizeAndListRecent(albumCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5)
                .shouldBeRight().summary.totalPlays shouldBe 1L
            ctx.history.summarizeAndListRecent(artistCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5)
                .shouldBeRight().summary.totalPlays shouldBe 1L
            ctx.history.summarizeAndListRecent(exactCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5)
                .shouldBeRight().summary.totalPlays shouldBe 1L
        }
    }
}

private data class StarSchemaReadSnapshot(
    val byId: PlaybackHistoryRecord?,
    val queryTitleSorted: List<String>,
    val queryFiltered: List<String>,
    val recentByUser: List<PlaybackHistoryRecord>,
    val seenDevice: Boolean,
    val mergeCandidate: PlaybackHistoryRecord?,
    val byRatingKey: MediaPlaySummary,
    val bySeries: MediaPlaySummary,
    val latestByRk: PlaybackHistoryRecord?,
    val showRecent: MediaPlaySummaryWithRecent,
    val breakdown: Set<UserPlaybackBreakdownRow>,
    val bySection: Map<String, LibrarySectionPlaySummary>,
    val watchTimePlays: Set<MediaPlayRow>,
    val statsRows: List<app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow>,
    val overviewRows: List<app.hononeko.miru.persistence.model.OverviewStatsRow>,
    val clientRows: Set<app.hononeko.miru.persistence.model.ClientStatsRow>,
    val dailyMediaRows: Set<app.hononeko.miru.persistence.model.DailyMediaPlayRow>,
    val dailyPlayback: app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup,
    val dailyDimensions: app.hononeko.miru.persistence.model.DailyDimensionStatsRollup,
    val topMedia: app.hononeko.miru.persistence.model.TopMediaStatsRollup,
    val mostRewatched: List<app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate>,
    val topMusic: app.hononeko.miru.persistence.model.TopMusicStatsRollup,
    val highlightMovies: List<app.hononeko.miru.persistence.model.PersonalMoviePlayRow>,
    val patternPlays: List<app.hononeko.miru.persistence.model.PersonalPatternPlayRow>,
    val priorPlays: List<app.hononeko.miru.persistence.model.PriorMediaPlayRow>,
)

private suspend fun captureStarSchemaReadSnapshot(
    history: PlaybackHistoryRepository,
    fromMs: Long,
    toMs: Long,
): StarSchemaReadSnapshot {
    val watchTime = mutableListOf<MediaPlayRow>()
    history.forEachWatchTimePlay("srv-1", "u-1", "rk-ep-1", "It\u2019s Always Sunny", setOf("episode")) { watchTime += it }.shouldBeRight()
    val stats = mutableListOf<app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow>()
    history.forEachStatsRow(serverId = "srv-1") { stats += it }.shouldBeRight()
    val overview = mutableListOf<app.hononeko.miru.persistence.model.OverviewStatsRow>()
    history.forEachOverviewStatsRow(serverId = "srv-1") { overview += it }.shouldBeRight()
    val clients = mutableListOf<app.hononeko.miru.persistence.model.ClientStatsRow>()
    history.forEachClientStatsRow(serverId = "srv-1") { clients += it }.shouldBeRight()
    val dailyMedia = mutableListOf<app.hononeko.miru.persistence.model.DailyMediaPlayRow>()
    history.forEachDailyMediaPlay(serverId = "srv-1") { dailyMedia += it }.shouldBeRight()
    val showCrit = MediaPlayMatchCriteria.Show("rk-show-1", "It\u2019s Always Sunny")
    return StarSchemaReadSnapshot(
        byId = history.findById("wipe-mov-1").shouldBeRight(),
        queryTitleSorted =
            history
                .query(HistoryFilter(sortBy = HistorySortField.TITLE, sortDir = HistorySortDirection.ASC))
                .shouldBeRight()
                .items
                .map { it.id },
        queryFiltered =
            history
                .query(HistoryFilter(mediaType = "movie", librarySectionKey = "1", streamDecision = "transcode", q = "am\u00e9lie"))
                .shouldBeRight()
                .items
                .map { it.id },
        recentByUser = history.listRecentByUser("u-1", limit = 10).shouldBeRight(),
        seenDevice = history.hasUserSeenDevice("u-1", "mach-atv").shouldBeRight(),
        mergeCandidate = history.findLatestMergeCandidate("srv-1", "u-1", "rk-mov", 0L, "mach-atv").shouldBeRight(),
        byRatingKey = history.summarizeByRatingKey("rk-mov", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight(),
        bySeries = history.summarizeSeriesByTitle("It\u2019s Always Sunny", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight(),
        latestByRk = history.findLatestByRatingKey("rk-mov", TenantScope.AllUsers, serverId = "srv-1").shouldBeRight(),
        showRecent = history.summarizeAndListRecent(showCrit, TenantScope.AllUsers, serverId = "srv-1", recentLimit = 5).shouldBeRight(),
        breakdown = history.summarizeUserPlaybackBreakdown(setOf("u-1"), serverId = "srv-1").shouldBeRight().toSet(),
        bySection = history.summarizeByLibrarySection("srv-1").shouldBeRight(),
        watchTimePlays = watchTime.toSet(),
        statsRows = stats,
        overviewRows = overview,
        clientRows = clients.toSet(),
        dailyMediaRows = dailyMedia.toSet(),
        dailyPlayback = history.aggregateDailyPlaybackStats("srv-1", fromMs = fromMs, toMs = toMs).shouldBeRight(),
        dailyDimensions =
            history
                .aggregateDailyDimensionStats("srv-1", fromMs = fromMs, toMs = toMs, includeLibraries = true, includeClients = true)
                .shouldBeRight(),
        topMedia = history.aggregateTopMediaStats("srv-1", fromMs = fromMs, toMs = toMs, limit = 10).shouldBeRight(),
        mostRewatched = history.aggregateMostRewatched("srv-1", fromMs = fromMs, toMs = toMs, limit = 10).shouldBeRight(),
        topMusic = history.aggregateTopMusicStats("srv-1", fromMs = fromMs, toMs = toMs, limit = 10).shouldBeRight(),
        highlightMovies = history.listPersonalMoviePlaysForHighlights("srv-1", setOf("u-1"), fromMs, toMs).shouldBeRight(),
        patternPlays = history.listPersonalPlaysForPatterns(setOf("u-1"), fromMs, toMs).shouldBeRight(),
        priorPlays = history.listPersonalPriorHistoryForPatterns(setOf("u-1"), toMs + 1L).shouldBeRight(),
    )
}

private fun sampleLegacyWipeRecords(): List<PlaybackHistoryRecord> {
    val movMeta =
        MediaMetadataRecord(
            ratingKey = "rk-mov",
            mediaType = "movie",
            title = "Am\u00e9lie",
            year = 2001,
            thumbPath = "/thumb/amelie",
            librarySectionKey = "1",
            durationMs = 7_200_000L,
        )
    val asciiMovMeta =
        MediaMetadataRecord(
            ratingKey = "rk-mov-2",
            mediaType = "movie",
            title = "Inception",
            year = 2010,
            thumbPath = "/thumb/inception",
            librarySectionKey = "1",
            durationMs = 8_880_000L,
        )
    val epMeta =
        MediaMetadataRecord(
            ratingKey = "rk-ep-1",
            mediaType = "episode",
            title = "Ep 1",
            parentTitle = "Season 1",
            grandparentTitle = "It\u2019s Always Sunny",
            parentIndex = 1,
            mediaIndex = 1,
            year = 2005,
            thumbPath = "/thumb/sunny",
            librarySectionKey = "2",
            durationMs = 1_800_000L,
        )
    val asciiEpMeta =
        MediaMetadataRecord(
            ratingKey = "rk-ep-2",
            mediaType = "episode",
            title = "Good News About Hell",
            parentTitle = "Season 1",
            grandparentTitle = "Severance",
            parentIndex = 1,
            mediaIndex = 1,
            year = 2022,
            thumbPath = "/thumb/severance",
            librarySectionKey = "2",
            durationMs = 3_400_000L,
        )
    val trkMeta = MediaMetadataRecord("rk-trk-1", "track", "Time", "Dark Side", "Pink Floyd", 1, 4, 1973, "/thumb/pf", "3", 413_000L)
    val atv = PlayerRecord("Apple TV", "tvOS", "Plex for Apple TV", "mach-atv")
    val web = PlayerRecord("Chrome", "Chrome", "Plex Web", "mach-web")
    val tc =
        StreamTechRecord(
            streamDecision = "transcode",
            videoDecision = "transcode",
            audioDecision = "copy",
            hwTranscode = true,
            videoCodec = "hevc",
            audioCodec = "eac3",
            videoResolution = "4k",
            transcodeVideoCodec = "h264",
            container = "mkv",
            transcodeContainer = "mp4",
        )
    fun play(
        id: String,
        media: MediaMetadataRecord,
        startedAtMs: Long,
        watchedSec: Int,
        player: PlayerRecord,
        tech: StreamTechRecord = StreamTechRecord("direct_play"),
        cause: String? = null,
    ) = sampleHistory(id = id, userId = "u-1", ratingKey = media.ratingKey, startedAtMs = startedAtMs, stoppedAtMs = startedAtMs + 60_000L)
        .copy(
            media = media,
            watchedDurationSec = watchedSec,
            isWatched = true,
            completionPercent = 97.0,
            player = player,
            streamTech = tech,
            primaryTranscodeCause = cause,
            transcodeCauses = cause,
        )
    return listOf(
        play("wipe-mov-1", movMeta, 1_750_000_000_000L, 7000, atv, tc, "video_codec"),
        play("wipe-mov-2", movMeta.copy(thumbPath = null), 1_750_100_000_000L, 7000, atv),
        play("wipe-mov-3", asciiMovMeta, 1_750_150_000_000L, 8800, atv),
        play("wipe-ep-1", epMeta, 1_750_200_000_000L, 1700, web),
        play("wipe-ep-2", epMeta.copy(thumbPath = null), 1_750_300_000_000L, 1700, web),
        play("wipe-ep-3", asciiEpMeta, 1_750_350_000_000L, 3300, web),
        play("wipe-trk-1", trkMeta, 1_750_400_000_000L, 413, web),
    )
}

private fun FunSpecRootScope.historyLegacyColumnsWipedParityTests(ctxProvider: () -> ContractContext) {
    context("Star Schema Slice 3C: narrow 19-column playback_history fact table & dim metadata lookup parity") {
        test("playback_history exposes only the 19 narrow fact columns and all reads, rollup rebuild, and metadata lookups work cleanly") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", externalUserId = "1")).shouldBeRight()
            sampleLegacyWipeRecords().forEach { ctx.history.insert(it).shouldBeRight() }

            // Verify V51 physically dropped all 35 legacy denormalized columns on both SQLite and PostgreSQL
            val columnNames =
                ctx.handle.readDatabase
                    .exposedReadQuery("inspect_playback_history_columns") {
                        val jdbc = connection.connection as java.sql.Connection
                        val sql =
                            if (ctx.handle.dialect == DatabaseDialect.POSTGRES) {
                                "SELECT column_name FROM information_schema.columns " +
                                    "WHERE table_schema = current_schema() AND table_name = 'playback_history'"
                            } else {
                                "SELECT name FROM pragma_table_info('playback_history')"
                            }
                        jdbc.createStatement().use { stmt ->
                            stmt.executeQuery(sql).use { rs ->
                                buildSet { while (rs.next()) add(rs.getString(1).lowercase()) }
                            }
                        }
                    }.shouldBeRight()
            columnNames shouldBe
                setOf(
                    "id",
                    "server_id",
                    "user_id",
                    "external_import_key",
                    "live_session_key",
                    "rating_key",
                    "view_offset_ms",
                    "watched_duration_sec",
                    "paused_duration_sec",
                    "completion_percent",
                    "is_watched",
                    "bandwidth_kbps",
                    "ip_address",
                    "location",
                    "device_dim_id",
                    "stream_profile_dim_id",
                    "media_dim_id",
                    "started_at_ms",
                    "stopped_at_ms",
                )

            val fromMs = 1_749_999_000_000L
            val toMs = 1_750_500_000_000L
            val before = captureStarSchemaReadSnapshot(ctx.history, fromMs, toMs)

            // Force full rollup rebuild from the 19-column fact table + 3 dimension tables
            ctx.handle.database
                .exposedQuery("reset_stats_rollup_state") { exec("DELETE FROM stats_rollup_state") }
                .shouldBeRight()

            ctx.history.reconcileStatsRollupsIfNeeded().shouldBeRight() shouldBe true
            val after = captureStarSchemaReadSnapshot(ExposedPlaybackHistoryRepository(ctx.handle), fromMs, toMs)
            after shouldBe before

            // Verify recent-window scan (Phase 1), hybrid fallback, and pure dim-index fallback (Phase 2) match identically
            val showKeys = listOf(normalizeShowKey("It\u2019s Always Sunny", "Ep 1"), normalizeShowKey("Severance", "Good News About Hell"))
            val movieKeys = listOf(normalizeMovieKey("Am\u00e9lie", 2001), normalizeMovieKey("Inception", 2010))
            val scope = StatsQueryScope(serverId = "srv-1", userIds = null, fromMs = fromMs, toMs = toMs)
            ctx.handle.database
                .exposedReadQuery("verify_dim_metadata_lookup_modes") {
                    val jdbc = connection.connection as java.sql.Connection
                    val showsFull = lookupLatestShowMetadataFromDims(jdbc, scope, showKeys, recentScanLimit = 2_500)
                    val showsHybrid = lookupLatestShowMetadataFromDims(jdbc, scope, showKeys, recentScanLimit = 2)
                    val showsDimOnly = lookupLatestShowMetadataFromDims(jdbc, scope, showKeys, recentScanLimit = 0)
                    showsHybrid shouldBe showsFull
                    showsDimOnly shouldBe showsFull
                    showsFull[showKeys[0]]?.thumbPath shouldBe "/thumb/sunny"
                    showsFull[showKeys[1]]?.thumbPath shouldBe "/thumb/severance"

                    val moviesFull = lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys, recentScanLimit = 2_500)
                    val moviesHybrid = lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys, recentScanLimit = 2)
                    val moviesDimOnly = lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys, recentScanLimit = 0)
                    moviesHybrid shouldBe moviesFull
                    moviesDimOnly shouldBe moviesFull
                    moviesFull[movieKeys[0]]?.thumbPath shouldBe "/thumb/amelie"
                    moviesFull[movieKeys[1]]?.thumbPath shouldBe "/thumb/inception"
                }.shouldBeRight()
        }
    }
}

private fun FunSpecRootScope.cqrsPlaybackWriteReadParityTests(ctxProvider: () -> ContractContext) {
    context("MRU-239 CQRS PlaybackWriteRepository / HistoryReadRepository / AnalyticsQueryRepository dual-DB parity") {
        test("standalone CQRS write, read, and analytics ports share dimensions and unify live + import enrichment") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-cqrs")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-cqrs", serverId = "srv-cqrs", externalUserId = "ext-cqrs")).shouldBeRight()

            val dimStore = HistoryDimensionStore()
            val writeRepo = ExposedPlaybackWriteRepository(ctx.handle, dimStore)
            val readRepo = ExposedHistoryReadRepository(ctx.handle, dimStore)
            val analyticsRepo = ExposedAnalyticsQueryRepository(ctx.handle.readDatabase, dimStore)

            val activeSession =
                ActiveSessionRecord(
                    serverId = "srv-cqrs",
                    sessionKey = "sess-cqrs-1",
                    userId = "u-cqrs",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "rk-cqrs-1",
                            mediaType = "EPISODE",
                            title = "  The Pilot  ",
                            parentTitle = "Season 1",
                            grandparentTitle = "Andor",
                            year = 2022,
                            librarySectionKey = "2",
                            durationMs = 2_700_000L,
                            providerGuid = "plex://episode/ep1",
                        ),
                    player =
                        PlayerRecord(
                            playerName = "Shield TV",
                            playerPlatform = null,
                            playerProduct = "Plex for Android (TV)",
                            playerMachineId = "shield-cqrs",
                            location = "lan",
                        ),
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            hwTranscode = true,
                            videoCodec = "hevc",
                            audioCodec = "eac3",
                            videoResolution = "4k",
                            container = "mkv",
                            transcodeVideoCodec = "h264",
                            transcodeContainer = "mp4",
                        ),
                    state = "playing",
                    viewOffsetMs = 2_600_000L,
                    startedAtMs = 1_751_000_000_000L,
                    lastSeenAtMs = 1_751_002_600_000L,
                )
            ctx.sessions.upsert(activeSession).shouldBeRight()
            val outcome =
                writeRepo
                    .finalizeActiveSession(
                        request =
                            SessionFinalizationRequest(
                                session = activeSession,
                                stoppedAtMs = 1_751_002_600_000L,
                                watchedDurationSec = 2_600,
                                pausedDurationSec = 0,
                                completionPercent = 96.3,
                                isWatched = true,
                                peakStreamTech = activeSession.streamTech,
                                minPlayDurationSeconds = 30,
                                resumeMergeWindowSeconds = 0,
                                watchedThresholdPercent = 85,
                            ),
                        historyIdGenerator = { "cqrs-live-1" },
                    ).shouldBeRight()
            outcome.shouldBeInstanceOf<SessionFinalizationOutcome.Inserted>()

            val importedRecord =
                PlaybackWriteEnricher.enrich(
                    PlaybackHistoryRecord(
                        id = "cqrs-imp-1",
                        serverId = "srv-cqrs",
                        userId = "u-cqrs",
                        externalImportKey = "cqrs-ext-1",
                        media = activeSession.media,
                        player = activeSession.player,
                        streamTech = activeSession.streamTech,
                        viewOffsetMs = 2_600_000L,
                        watchedDurationSec = 2_600,
                        completionPercent = 96.3,
                        isWatched = true,
                        startedAtMs = 1_751_100_000_000L,
                        stoppedAtMs = 1_751_102_600_000L,
                    ),
                )
            writeRepo.insertBatchIfAbsentByImportKey(listOf(importedRecord)).shouldBeRight() shouldBe 1

            val liveRow = readRepo.findById("cqrs-live-1").shouldBeRight().shouldNotBeNull()
            val impRow = readRepo.findById("cqrs-imp-1").shouldBeRight().shouldNotBeNull()
            liveRow.media.mediaType shouldBe "episode"
            liveRow.media.title shouldBe "The Pilot"
            liveRow.player.playerPlatform shouldBe "Android TV"
            impRow.media shouldBe liveRow.media
            impRow.player.playerPlatform shouldBe liveRow.player.playerPlatform
            impRow.primaryTranscodeCause shouldBe liveRow.primaryTranscodeCause
            impRow.transcodeCauses shouldBe liveRow.transcodeCauses

            readRepo.query(HistoryFilter(serverId = "srv-cqrs")).shouldBeRight().totalCount shouldBe 2L
            readRepo.hasUserSeenDevice("u-cqrs", "shield-cqrs").shouldBeRight() shouldBe true
            readRepo.summarizeByUser(setOf("u-cqrs"), serverId = "srv-cqrs").shouldBeRight()["u-cqrs"]?.totalPlays shouldBe 2L

            val dims =
                analyticsRepo
                    .aggregateDailyDimensionStats(
                        serverId = "srv-cqrs",
                        userIds = null,
                        fromMs = 1_750_999_000_000L,
                        toMs = 1_751_200_000_000L,
                    ).shouldBeRight()
            dims.platforms["Android TV"]?.playCount shouldBe 2L
        }
    }
}

private fun FunSpecRootScope.canonicalMediaGuidLookupTests(ctxProvider: () -> ContractContext) {
    context("LibraryRepository findMediaByExternalGuid") {
        test("resolves cross-server entities by any GUID, disambiguates mediaType, and filters by server") {
            val ctx = ctxProvider()
            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-plex",
                        slug = "plex-main",
                        name = "Plex",
                        serverType = "plex",
                        machineId = "mach-plex",
                        baseUrl = "http://plex:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-jf",
                        slug = "jf-main",
                        name = "Jellyfin",
                        serverType = "jellyfin",
                        machineId = "mach-jf",
                        baseUrl = "http://jf:8096",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-plex", "2", "Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-jf", "jf-mov", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L),
                ).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "p-mov-1",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Collision Movie",
                            year = 2015,
                            thumbPath = "/library/metadata/p-mov-1/thumb/1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            providerGuid = "tmdb://1399",
                            externalGuids = listOf("tmdb://1399", "imdb://tt1111111"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-jf",
                            ratingKey = "jf-mov-1",
                            sectionKey = "jf-mov",
                            mediaType = "movie",
                            title = "Collision Movie",
                            year = 2015,
                            thumbPath = "/Items/jf-mov-1/Images/Primary",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            providerGuid = "imdb://tt1111111",
                            externalGuids = listOf("imdb://tt1111111", "tmdb://1399"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "p-ep-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "p-show-1",
                            year = 2011,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            grandparentProviderGuid = "tmdb://1399",
                        ),
                    ),
                ).shouldBeRight()

            val allMatches = ctx.library.findMediaByExternalGuid("tmdb://1399").shouldBeRight()
            allMatches.map { it.mediaType } shouldBe listOf("movie", "show")

            val movieMatch = allMatches.first { it.mediaType == "movie" }
            movieMatch.title shouldBe "Collision Movie"
            movieMatch.guids shouldBe listOf("tmdb://1399", "imdb://tt1111111")
            movieMatch.targets.map { it.serverId to it.ratingKey } shouldBe listOf("srv-jf" to "jf-mov-1", "srv-plex" to "p-mov-1")
            movieMatch.targets.associate { it.serverId to it.sectionKey } shouldBe mapOf("srv-jf" to "jf-mov", "srv-plex" to "1")

            val showMatch = allMatches.first { it.mediaType == "show" }
            showMatch.targets.single().let { target ->
                target.serverId shouldBe "srv-plex"
                target.ratingKey shouldBe "p-show-1"
                target.sectionKey shouldBe "2"
            }

            // Secondary GUID resolves same cross-server movie entity
            val byImdb = ctx.library.findMediaByExternalGuid("imdb://tt1111111", mediaType = "movie").shouldBeRight()
            byImdb.size shouldBe 1
            byImdb.single().targets.size shouldBe 2

            // Server filter narrows targets cleanly
            val jfOnly = ctx.library.findMediaByExternalGuid("tmdb://1399", serverId = "srv-jf").shouldBeRight()
            jfOnly.size shouldBe 1
            jfOnly.single().targets.map { it.serverId } shouldBe listOf("srv-jf")
        }
    }
}

private fun FunSpecRootScope.showMultiProviderGuidResolutionTests(ctxProvider: () -> ContractContext) {
    context("Show multi-provider GUID indexing (TMDB/TVDB/IMDb)") {
        test("indexes and resolves show TMDB, TVDB, and IMDb GUIDs from episodes and preserves them on incremental sync") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-plex", name = "Plex")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-jf", name = "Jellyfin")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-silo", name = "Silo")).shouldBeRight()
            ctx.library
                .upsertSection(LibrarySectionRecord("srv-plex", "2", "TV", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
                .shouldBeRight()
            ctx.library
                .upsertSection(LibrarySectionRecord("srv-jf", "tv", "TV", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
                .shouldBeRight()
            ctx.library
                .upsertSection(LibrarySectionRecord("srv-silo", "s-tv", "TV", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
                .shouldBeRight()

            // First sync creates a TVDB-only show entity on Jellyfin and TMDB-only on Silo, then Plex supplies TMDB+TVDB+IMDb
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-jf",
                            ratingKey = "jf-ep-1",
                            sectionKey = "tv",
                            mediaType = "episode",
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "jf-show-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            metadataSyncedAtMs = 1_000L,
                            grandparentProviderGuid = "tvdb://121361",
                            grandparentExternalGuids = listOf("tvdb://121361"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "silo-ep-1",
                            sectionKey = "s-tv",
                            mediaType = "episode",
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "silo-show-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            metadataSyncedAtMs = 1_000L,
                            grandparentProviderGuid = "tmdb://1399",
                            grandparentExternalGuids = listOf("tmdb://1399"),
                        ),
                    ),
                ).shouldBeRight()

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "p-ep-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "p-show-1",
                            addedAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                            metadataSyncedAtMs = 2_000L,
                            grandparentProviderGuid = "tmdb://1399",
                            grandparentExternalGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947"),
                        ),
                    ),
                ).shouldBeRight()

            val expectedGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947")
            val expectedTargets = listOf("srv-jf" to "jf-show-1", "srv-plex" to "p-show-1", "srv-silo" to "silo-show-1")
            for (lookupGuid in expectedGuids) {
                val matches = ctx.library.findMediaByExternalGuid(lookupGuid, mediaType = "show").shouldBeRight()
                matches.size shouldBe 1
                matches.single().guids shouldBe expectedGuids
                matches.single().targets.map { it.serverId to it.ratingKey } shouldBe expectedTargets
            }

            // findShowEnrichedMetadata exposes grandparent GUIDs for incremental sync inheritance
            val inherited = ctx.library.findShowEnrichedMetadata(setOf("srv-plex" to "p-show-1")).shouldBeRight()
            inherited["srv-plex" to "p-show-1"].shouldNotBeNull().let { meta ->
                meta.providerGuid shouldBe "tmdb://1399"
                meta.externalGuids shouldBe expectedGuids
            }

            // Unenriched incremental upsert (metadataSyncedAtMs = null) preserves existing grandparent GUID columns
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "p-ep-1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "p-show-1",
                            addedAtMs = 2_000L,
                            updatedAtMs = 3_000L,
                            metadataSyncedAtMs = null,
                            grandparentProviderGuid = null,
                            grandparentExternalGuids = emptyList(),
                        ),
                    ),
                ).shouldBeRight()
            val reloaded = ctx.library.findRecentlyAdded("srv-plex", "2", limit = 10).shouldBeRight().single()
            reloaded.grandparentProviderGuid shouldBe "tmdb://1399"
            reloaded.grandparentExternalGuids shouldBe expectedGuids
        }
    }
}

@Suppress("LongMethod")
private fun FunSpecRootScope.cachedChildrenByGrandparentTests(ctxProvider: () -> ContractContext) {
    context("Cached children by grandparent & episode index parity") {
        test("orders by season/episode with NULLS LAST, scopes by server/sections, and excludes hidden libraries") {
            val ctx = ctxProvider()
            val nowMs = 1_750_000_000_000L

            ctx.servers.upsert(sampleServer(id = "srv-silo").copy(slug = "silo-main", serverType = "silo")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-other", machineId = "mach-other").copy(slug = "plex-other")).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-silo", "tv-1", "TV Shows", "show", 1, 2, 4, 0L, 0L, nowMs, nowMs),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-silo", "tv-2", "Anime", "show", 1, 1, 1, 0L, 0L, nowMs, nowMs),
                ).shouldBeRight()
            ctx.library
                .upsertSection(
                    LibrarySectionRecord("srv-silo", "tv-excl", "Excluded TV", "show", 1, 1, 1, 0L, 0L, nowMs, nowMs),
                ).shouldBeRight()
            ExposedLibraryExclusionRepository(ctx.handle).replaceForServer("srv-silo", setOf("tv-excl"), nowMs).shouldBeRight()

            // Before any episode has indices -> lacksEpisodeIndices is true once an episode exists
            ctx.library.lacksEpisodeIndices("srv-silo").shouldBeRight() shouldBe false
            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-unnumbered",
                            sectionKey = "tv-1",
                            mediaType = "episode",
                            title = "Special",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()
            ctx.library.lacksEpisodeIndices("srv-silo").shouldBeRight() shouldBe true

            ctx.library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-s2e1",
                            sectionKey = "tv-1",
                            mediaType = "episode",
                            title = "Hello, Ms. Cobel",
                            parentTitle = "Season 2",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 2,
                            mediaIndex = 1,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-s1e2",
                            sectionKey = "tv-1",
                            mediaType = "episode",
                            title = "Half Loop",
                            parentTitle = "Season 1",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            mediaIndex = 2,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-s1e1",
                            sectionKey = "tv-1",
                            mediaType = "episode",
                            title = "Good News About Hell",
                            parentTitle = "Season 1",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            mediaIndex = 1,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-sec2",
                            sectionKey = "tv-2",
                            mediaType = "episode",
                            title = "Bonus",
                            parentTitle = "Season 3",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 3,
                            mediaIndex = 1,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "ep-excluded",
                            sectionKey = "tv-excl",
                            mediaType = "episode",
                            title = "Hidden",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            mediaIndex = 3,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-silo",
                            ratingKey = "track-same-gp",
                            sectionKey = "tv-1",
                            mediaType = "track",
                            title = "Soundtrack",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            mediaIndex = 1,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-other",
                            ratingKey = "ep-other-server",
                            sectionKey = "tv-1",
                            mediaType = "episode",
                            title = "Other Server Ep",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            mediaIndex = 1,
                            addedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

            ctx.library.lacksEpisodeIndices("srv-silo").shouldBeRight() shouldBe false

            val allEpisodes =
                ctx.library
                    .findCachedChildrenByGrandparent(
                        serverId = "srv-silo",
                        grandparentRatingKey = "series-tmdb-95396",
                        mediaType = "episode",
                        allowedSectionKeys = null,
                        limit = 10,
                    ).shouldBeRight()
            allEpisodes.map { Triple(it.ratingKey, it.parentIndex, it.mediaIndex) } shouldBe
                listOf(
                    Triple("ep-s1e1", 1, 1),
                    Triple("ep-s1e2", 1, 2),
                    Triple("ep-s2e1", 2, 1),
                    Triple("ep-sec2", 3, 1),
                    Triple("ep-unnumbered", null, null),
                )

            val scopedToTv1 =
                ctx.library
                    .findCachedChildrenByGrandparent(
                        serverId = "srv-silo",
                        grandparentRatingKey = "series-tmdb-95396",
                        mediaType = "episode",
                        allowedSectionKeys = setOf("tv-1"),
                        limit = 10,
                    ).shouldBeRight()
            scopedToTv1.map { it.ratingKey } shouldBe listOf("ep-s1e1", "ep-s1e2", "ep-s2e1", "ep-unnumbered")

            val limited =
                ctx.library
                    .findCachedChildrenByGrandparent(
                        serverId = "srv-silo",
                        grandparentRatingKey = "series-tmdb-95396",
                        mediaType = "episode",
                        limit = 2,
                    ).shouldBeRight()
            limited.map { it.ratingKey } shouldBe listOf("ep-s1e1", "ep-s1e2")

            ctx.library
                .findCachedChildrenByGrandparent(
                    serverId = "srv-silo",
                    grandparentRatingKey = "series-tmdb-95396",
                    mediaType = "episode",
                    allowedSectionKeys = emptySet(),
                    limit = 10,
                ).shouldBeRight()
                .shouldBeEmpty()
            ctx.library
                .findCachedChildrenByGrandparent(
                    serverId = "srv-silo",
                    grandparentRatingKey = "series-tmdb-95396",
                    mediaType = "episode",
                    limit = 0,
                ).shouldBeRight()
                .shouldBeEmpty()
        }
    }
}

private suspend fun seedMediaDetailedStatsFixture(
    ctx: ContractContext,
    nowMs: Long,
    dayMs: Long,
) {
    ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", username = "alice")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()
    ctx.library
        .upsertSection(LibrarySectionRecord("srv-1", "2", "TV Shows", "show", 1, 1, 2, 0L, 0L, nowMs, nowMs))
        .shouldBeRight()
    ctx.library
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-1",
                    ratingKey = "ep-1",
                    sectionKey = "2",
                    mediaType = "episode",
                    title = "Pilot",
                    grandparentTitle = "Severance",
                    grandparentRatingKey = "show-1",
                    addedAtMs = nowMs - 60 * dayMs,
                    updatedAtMs = nowMs,
                ),
                MediaItemCacheRecord(
                    serverId = "srv-1",
                    ratingKey = "ep-2",
                    sectionKey = "2",
                    mediaType = "episode",
                    title = "Half Loop",
                    grandparentTitle = "Severance",
                    grandparentRatingKey = "show-1",
                    addedAtMs = nowMs - 60 * dayMs,
                    updatedAtMs = nowMs,
                ),
            ),
        ).shouldBeRight()
    listOf(
        sampleHistory(
            id = "h-1",
            serverId = "srv-1",
            userId = "u-1",
            ratingKey = "ep-1",
            mediaType = "episode",
            title = "Pilot",
            grandparentTitle = "Severance",
            startedAtMs = nowMs - 2 * 3_600_000L,
            stoppedAtMs = nowMs - 3_600_000L,
        ).copy(watchedDurationSec = 1_800),
        sampleHistory(
            id = "h-2",
            serverId = "srv-1",
            userId = "u-1",
            ratingKey = "ep-2",
            mediaType = "episode",
            title = "Half Loop",
            grandparentTitle = "Severance",
            startedAtMs = nowMs - 5 * dayMs - 3_600_000L,
            stoppedAtMs = nowMs - 5 * dayMs,
        ).copy(watchedDurationSec = 2_000),
        sampleHistory(
            id = "h-3",
            serverId = "srv-1",
            userId = "u-2",
            ratingKey = "ep-1",
            mediaType = "episode",
            title = "Pilot",
            grandparentTitle = "Severance",
            startedAtMs = nowMs - 45 * dayMs - 3_600_000L,
            stoppedAtMs = nowMs - 45 * dayMs,
        ).copy(watchedDurationSec = 1_500),
    ).forEach { ctx.history.insert(it).shouldBeRight() }
}

private fun FunSpecRootScope.mediaDetailedStatsAndGrandparentTests(ctxProvider: () -> ContractContext) {
    context("Media detailed stats & grandparent lookup parity") {
        test("summarizes per-window and per-user stats for movies and shows, and resolves grandparent/leaf keys") {
            val ctx = ctxProvider()
            val nowMs = 1_750_000_000_000L
            val dayMs = 86_400_000L

            seedMediaDetailedStatsFixture(ctx, nowMs, dayMs)

            val gpMap = ctx.library.findGrandparentKeysForItems(setOf("srv-1" to "ep-1", "srv-1" to "ep-2")).shouldBeRight()
            gpMap shouldBe mapOf(("srv-1" to "ep-1") to "show-1", ("srv-1" to "ep-2") to "show-1")
            val leaves = ctx.library.findLeafRatingKeysByGrandparentKeys("srv-1", setOf("show-1")).shouldBeRight()
            leaves shouldBe setOf("ep-1", "ep-2")

            val showStats =
                ctx.history
                    .summarizeMediaDetailedStats(
                        criteria = MediaPlayMatchCriteria.Show(showRatingKey = "show-1", seriesTitle = "Severance"),
                        windowDays = listOf(1, 7, 30, 0),
                        nowMs = nowMs,
                        tenantScope = TenantScope.AllUsers,
                        serverId = "srv-1",
                    ).shouldBeRight()
            showStats.windows.associate { it.days to (it.totalPlays to it.totalWatchDurationSec) } shouldBe
                mapOf(
                    1 to (1L to 1_800L),
                    7 to (2L to 3_800L),
                    30 to (2L to 3_800L),
                    0 to (3L to 5_300L),
                )
            showStats.users.map { it.userId to it.totalPlays } shouldBe listOf("u-1" to 2L, "u-2" to 1L)

            val scoped =
                ctx.history
                    .summarizeMediaDetailedStats(
                        criteria = MediaPlayMatchCriteria.Show(showRatingKey = "show-1", seriesTitle = "Severance"),
                        windowDays = listOf(1, 0),
                        nowMs = nowMs,
                        tenantScope = TenantScope.of("u-2"),
                        serverId = "srv-1",
                    ).shouldBeRight()
            scoped.windows.associate { it.days to it.totalPlays } shouldBe mapOf(1 to 0L, 0 to 1L)
            scoped.users.map { it.userId } shouldBe listOf("u-2")

            val emptyScoped =
                ctx.history
                    .summarizeMediaDetailedStats(
                        criteria = MediaPlayMatchCriteria.Show(showRatingKey = "show-1", seriesTitle = "Severance"),
                        windowDays = listOf(1, 0),
                        nowMs = nowMs,
                        tenantScope = TenantScope.Users(emptySet()),
                        serverId = "srv-1",
                    ).shouldBeRight()
            emptyScoped.windows.associate { it.days to it.totalPlays } shouldBe mapOf(1 to 0L, 0 to 0L)
            emptyScoped.users shouldBe emptyList()
        }
    }
}

private fun FunSpecRootScope.topStatsPushdownParityTests(ctxProvider: () -> ContractContext) {
    context("AnalyticsQueryRepository queryTopStats parity") {
        test("queryTopStats SQL pushdown matches raw-row fallback across entities, sort orders, filters, and pagination") {
            val ctx = ctxProvider()
            val nowMs = 1_750_000_000_000L
            val dayMs = 86_400_000L
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.servers.upsert(sampleServer(id = "srv-2", machineId = "mach-2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", username = "alice")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1b", serverId = "srv-2", username = "alice2")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-1", username = "bob")).shouldBeRight()
            ctx.authAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            ctx.authAccounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1", "u-1b"), nowMs).shouldBeRight()

            val plays =
                listOf(
                    sampleHistory(
                        "m-1", "srv-1", "u-1", "rk-dune",
                        title = "Dune", mediaType = "movie", sectionKey = "1",
                        startedAtMs = nowMs - 3 * dayMs, stoppedAtMs = nowMs - 2 * dayMs,
                    ).copy(watchedDurationSec = 3_000),
                    sampleHistory(
                        "m-2", "srv-2", "u-1b", "rk-dune-2",
                        title = "Dune", mediaType = "movie", sectionKey = "1",
                        startedAtMs = nowMs - 2 * dayMs, stoppedAtMs = nowMs - dayMs,
                    ).copy(watchedDurationSec = 4_000),
                    sampleHistory(
                        "m-3", "srv-1", "u-1", "rk-arr",
                        title = "Arrival", mediaType = "movie", sectionKey = "1",
                        startedAtMs = nowMs - 4 * dayMs, stoppedAtMs = nowMs - 3 * dayMs,
                    ).copy(watchedDurationSec = 5_000),
                    sampleHistory(
                        "m-4", "srv-1", "u-2", "rk-arr",
                        title = "Arrival", mediaType = "movie", sectionKey = "1",
                        startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 1_000L,
                    ).copy(watchedDurationSec = 5_000),
                    sampleHistory(
                        "e-1", "srv-1", "u-1", "ep-1",
                        title = "Pilot", grandparentTitle = "Severance", mediaType = "episode", sectionKey = "2",
                        startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 5_000L,
                    ).copy(watchedDurationSec = 3_600),
                    sampleHistory(
                        "t-1", "srv-1", "u-2", "tr-1",
                        title = "Joga", grandparentTitle = "Bjork", mediaType = "track", sectionKey = "3",
                        startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 3_000L,
                    ).copy(watchedDurationSec = 300),
                )
            plays.forEach { ctx.history.insert(it).shouldBeRight() }

            val analyticsRepo = ExposedAnalyticsQueryRepository(ctx.handle)
            // In-memory raw-row reference wrapper delegates raw reads to analyticsRepo
            val fallbackRepo = app.hononeko.miru.analytics.persistence.InMemoryAnalyticsQueryRepository(analyticsRepo)

            val queries =
                listOf(
                    TopStatsQuery(entity = TopStatsEntity.MOVIES, sortBy = TopStatsSortBy.PLAYS, limit = 10, offset = 0),
                    TopStatsQuery(entity = TopStatsEntity.MOVIES, sortBy = TopStatsSortBy.DURATION, limit = 1, offset = 1),
                    TopStatsQuery(entity = TopStatsEntity.MOVIES, sortBy = TopStatsSortBy.UNIQUE_VIEWERS, limit = 10, offset = 0),
                    TopStatsQuery(entity = TopStatsEntity.SHOWS, sortBy = TopStatsSortBy.PLAYS, librarySectionKey = "2"),
                    TopStatsQuery(entity = TopStatsEntity.ARTISTS, sortBy = TopStatsSortBy.DURATION, serverId = "srv-1"),
                    TopStatsQuery(entity = TopStatsEntity.USERS, sortBy = TopStatsSortBy.PLAYS),
                    TopStatsQuery(entity = TopStatsEntity.USERS, sortBy = TopStatsSortBy.DURATION, serverId = "srv-1"),
                    TopStatsQuery(entity = TopStatsEntity.MOVIES, sortBy = TopStatsSortBy.PLAYS, limit = 10, offset = 50),
                )
            for (q in queries) {
                val sqlResult = analyticsRepo.queryTopStats(q).shouldBeRight()
                val rawResult = fallbackRepo.queryTopStats(q).shouldBeRight()
                sqlResult shouldBe rawResult
            }

            // Arrival has 2 distinct canonical viewers (acc-alice + u-2); Dune has 1 (acc-alice linked across u-1 & u-1b)
            val byViewers =
                analyticsRepo
                    .queryTopStats(TopStatsQuery(entity = TopStatsEntity.MOVIES, sortBy = TopStatsSortBy.UNIQUE_VIEWERS))
                    .shouldBeRight()
            byViewers.items.map { it.title to it.uniqueViewers } shouldBe listOf("Arrival" to 2, "Dune" to 1)

            // Anonymous server exclusion parity: unlinked synthetic users excluded from USERS and uniqueViewers; linked kept
            assertAnonymousServerTopStatsParity(ctx, analyticsRepo, fallbackRepo, nowMs, dayMs)
        }
    }
}

private suspend fun assertAnonymousServerTopStatsParity(
    ctx: ContractContext,
    analyticsRepo: ExposedAnalyticsQueryRepository,
    fallbackRepo: app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository,
    nowMs: Long,
    dayMs: Long,
) {
    ctx.servers
        .upsert(sampleServer(id = "srv-disp", name = "Dispatcharr", machineId = "m-d").copy(serverType = "dispatcharr"))
        .shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-disp-unlinked", serverId = "srv-disp", externalUserId = "client:tv", username = "TV"))
        .shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-disp-linked", serverId = "srv-disp", externalUserId = "client:a", username = "AliceTV"))
        .shouldBeRight()
    ctx.authAccounts
        .replaceLinkedMediaUserIds("acc-alice", setOf("u-1", "u-1b", "u-disp-linked"), nowMs)
        .shouldBeRight()
    listOf(
        sampleHistory(
            "c-1", "srv-disp", "u-disp-unlinked", "channel:espn",
            title = "SportsCenter", grandparentTitle = "ESPN HD", mediaType = "live_tv",
            startedAtMs = nowMs - 2 * dayMs, stoppedAtMs = nowMs - dayMs,
        ).copy(watchedDurationSec = 3_600),
        sampleHistory(
            "c-2", "srv-disp", "u-disp-linked", "channel:espn",
            title = "NFL Live", grandparentTitle = "ESPN HD", mediaType = "live_tv",
            startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 2_000L,
        ).copy(watchedDurationSec = 1_800),
        sampleHistory(
            "c-3", "srv-disp", "u-disp-unlinked", "channel:bbc",
            title = "World News", grandparentTitle = "BBC News", mediaType = "live_tv",
            startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 1_500L,
        ).copy(watchedDurationSec = 1_200),
    ).forEach { ctx.history.insert(it).shouldBeRight() }

    val anonymousServers = setOf("srv-disp")
    val anonymousQueries =
        listOf(
            TopStatsQuery(entity = TopStatsEntity.USERS, sortBy = TopStatsSortBy.PLAYS),
            TopStatsQuery(entity = TopStatsEntity.USERS, sortBy = TopStatsSortBy.PLAYS, serverId = "srv-disp"),
            TopStatsQuery(entity = TopStatsEntity.CHANNELS, sortBy = TopStatsSortBy.DURATION),
            TopStatsQuery(entity = TopStatsEntity.CHANNELS, sortBy = TopStatsSortBy.UNIQUE_VIEWERS),
        )
    for (q in anonymousQueries) {
        analyticsRepo.queryTopStats(q, anonymousServers).shouldBeRight() shouldBe
            fallbackRepo.queryTopStats(q, anonymousServers).shouldBeRight()
    }
    val filteredUsers =
        analyticsRepo.queryTopStats(TopStatsQuery(entity = TopStatsEntity.USERS), anonymousServers).shouldBeRight()
    filteredUsers.items.none { it.userId == "u-disp-unlinked" || it.key == "u-disp-unlinked" } shouldBe true
    val filteredDispUsers =
        analyticsRepo
            .queryTopStats(TopStatsQuery(entity = TopStatsEntity.USERS, serverId = "srv-disp"), anonymousServers)
            .shouldBeRight()
    filteredDispUsers.items.map { it.userId } shouldBe listOf("u-disp-linked")

    val filteredChannels =
        analyticsRepo
            .queryTopStats(
                TopStatsQuery(entity = TopStatsEntity.CHANNELS, sortBy = TopStatsSortBy.UNIQUE_VIEWERS),
                anonymousServers,
            ).shouldBeRight()
    filteredChannels.items.map { Triple(it.title, it.playCount, it.uniqueViewers) } shouldBe
        listOf(Triple("ESPN HD", 2L, 1), Triple("BBC News", 1L, 0))

    // Hybrid server (supportsUserIdentity = true, anonymousServers = emptySet()): authenticated Dispatcharr user
    // appears in top/users & uniqueViewers while unlinked client:* rows stay excluded on both SQLite and PostgreSQL.
    ctx.users
        .upsert(sampleUser(id = "u-disp-auth", serverId = "srv-disp", externalUserId = "7", username = "xcviewer"))
        .shouldBeRight()
    ctx.history
        .insert(
            sampleHistory(
                "c-4", "srv-disp", "u-disp-auth", "channel:bbc",
                title = "Evening Bulletin", grandparentTitle = "BBC News", mediaType = "live_tv",
                startedAtMs = nowMs - dayMs, stoppedAtMs = nowMs - 1_000L,
            ).copy(watchedDurationSec = 900),
        ).shouldBeRight()

    val hybridDispUsers =
        analyticsRepo
            .queryTopStats(TopStatsQuery(entity = TopStatsEntity.USERS, serverId = "srv-disp"), emptySet())
            .shouldBeRight()
    hybridDispUsers.items.map { it.userId }.toSet() shouldBe setOf("u-disp-linked", "u-disp-auth")
    hybridDispUsers.items.none { it.userId == "u-disp-unlinked" } shouldBe true

    val hybridChannels =
        analyticsRepo
            .queryTopStats(
                TopStatsQuery(entity = TopStatsEntity.CHANNELS, sortBy = TopStatsSortBy.UNIQUE_VIEWERS, serverId = "srv-disp"),
                emptySet(),
            ).shouldBeRight()
    hybridChannels.items.map { Triple(it.title, it.playCount, it.uniqueViewers) }.toSet() shouldBe
        setOf(Triple("ESPN HD", 2L, 1), Triple("BBC News", 2L, 1))
}

private suspend fun seedLargeGrandparentHistoryFixture(
    ctx: ContractContext,
    nowMs: Long,
) {
    ctx.servers.upsert(sampleServer(id = "srv-1", name = "Plex 1")).shouldBeRight()
    ctx.servers.upsert(sampleServer(id = "srv-2", name = "Plex 2")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1", username = "alice")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-2", serverId = "srv-2", username = "bob")).shouldBeRight()
    ctx.library.upsertSection(LibrarySectionRecord("srv-1", "1", "TV", "show", 1, 1, 5_005, 0L, 0L, nowMs, nowMs)).shouldBeRight()
    ctx.library.upsertSection(LibrarySectionRecord("srv-2", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, nowMs, nowMs)).shouldBeRight()
    val cachedItems =
        buildList(5_006) {
            add(MediaItemCacheRecord("srv-1", "123", "1", "show", "Long Running Series", addedAtMs = nowMs, updatedAtMs = nowMs))
            for (n in 1..5_005) {
                add(
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "9${n.toString().padStart(4, '0')}",
                        sectionKey = "1",
                        mediaType = "episode",
                        title = "Episode $n",
                        grandparentTitle = "Long Running Series",
                        grandparentRatingKey = "123",
                        addedAtMs = nowMs,
                        updatedAtMs = nowMs,
                    ),
                )
            }
        }
    ctx.library.upsertMediaItems(cachedItems).shouldBeRight()
    listOf(
        sampleHistory(
            "play-ep-5005", "srv-1", "u-1", "95005",
            mediaType = "episode", title = "Episode 5005", grandparentTitle = "Long Running Series", sectionKey = "1",
            startedAtMs = nowMs - 60_000L, stoppedAtMs = nowMs,
        ),
        sampleHistory(
            "play-srv2-collision", "srv-2", "u-2", "95005",
            mediaType = "movie", title = "Unrelated Movie", sectionKey = "1",
            startedAtMs = nowMs - 120_000L, stoppedAtMs = nowMs - 60_000L,
        ),
        sampleHistory(
            "play-live-extra", "srv-1", "u-1", "ep-uncached-1",
            mediaType = "episode", title = "Uncached Episode", grandparentTitle = "Uncached Show", sectionKey = "1",
            startedAtMs = nowMs - 180_000L, stoppedAtMs = nowMs - 120_000L,
        ),
    ).forEach { ctx.history.insert(it).shouldBeRight() }
}

private fun FunSpecRootScope.grandparentHistoryFilterTests(ctxProvider: () -> ContractContext) {
    context("HistoryFilter grandparentRatingKeys SQL pushdown parity") {
        test("HistoryFilter grandparentRatingKeys matches plays beyond 5,000 cached episodes and correlates server_id") {
            val ctx = ctxProvider()
            seedLargeGrandparentHistoryFixture(ctx, nowMs = 1_710_000_000_000L)

            ctx.library.findCachedGrandparentKeys("srv-1", setOf("123", "999", "  ")).shouldBeRight() shouldBe setOf("123")
            ctx.library.findCachedGrandparentKeys("srv-2", setOf("123")).shouldBeRight() shouldBe emptySet()

            // Server-scoped query finds the 5,005th episode play
            val scopedPage =
                ctx.history.query(HistoryFilter(serverId = "srv-1", grandparentRatingKeys = setOf("123"), limit = 10)).shouldBeRight()
            scopedPage.totalCount shouldBe 1L
            scopedPage.items.map { it.id } shouldBe listOf("play-ep-5005")

            // Unscoped (serverId = null) query correlates server_id and does NOT leak srv-2's colliding ratingKey
            val unscopedPage =
                ctx.history.query(HistoryFilter(serverId = null, grandparentRatingKeys = setOf("123"), limit = 10)).shouldBeRight()
            unscopedPage.totalCount shouldBe 1L
            unscopedPage.items.map { it.id } shouldBe listOf("play-ep-5005")

            // Intersection with ratingKeys works in SQL
            val intersectedEmpty =
                ctx.history
                    .query(HistoryFilter(serverId = "srv-1", ratingKeys = setOf("90001"), grandparentRatingKeys = setOf("123")))
                    .shouldBeRight()
            intersectedEmpty.totalCount shouldBe 0L
            intersectedEmpty.items shouldBe emptyList()

            // Union with grandparentExtraRatingKeys matches both cached and live-fallback leaves
            val mixedPage =
                ctx.history
                    .query(
                        HistoryFilter(
                            serverId = "srv-1",
                            grandparentRatingKeys = setOf("123", "uncached-show"),
                            grandparentExtraRatingKeys = setOf("ep-uncached-1"),
                        ),
                    ).shouldBeRight()
            mixedPage.totalCount shouldBe 2L
            mixedPage.items.map { it.id } shouldBe listOf("play-ep-5005", "play-live-extra")

            // Empty grandparentRatingKeys short-circuits cleanly
            val emptyPage =
                ctx.history.query(HistoryFilter(serverId = "srv-1", grandparentRatingKeys = emptySet())).shouldBeRight()
            emptyPage.totalCount shouldBe 0L
            emptyPage.items shouldBe emptyList()
        }
    }
}

private suspend fun seedSemanticDedupFixture(ctx: ContractContext) {
    ctx.servers.upsert(sampleServer(id = "srv-plex", machineId = "mach-plex-dedup")).shouldBeRight()
    ctx.servers
        .upsert(sampleServer(id = "srv-silo", machineId = "mach-silo-dedup").copy(serverType = "silo", slug = "silo-dedup"))
        .shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-plex-1", serverId = "srv-plex", externalUserId = "ext-1")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-plex-2", serverId = "srv-plex", externalUserId = "ext-2")).shouldBeRight()

    ctx.library
        .upsertSection(LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1_000L, 1_000L))
        .shouldBeRight()
    ctx.library
        .upsertSection(LibrarySectionRecord("srv-plex", "2", "Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
        .shouldBeRight()
    ctx.library
        .upsertSection(LibrarySectionRecord("srv-silo", "s-2", "Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
        .shouldBeRight()

    ctx.library
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-plex",
                    ratingKey = "p-mov-inception",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Inception",
                    year = 2010,
                    addedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    providerGuid = "tmdb://27205",
                    externalGuids = listOf("tmdb://27205", "imdb://tt1375666"),
                ),
                MediaItemCacheRecord(
                    serverId = "srv-plex",
                    ratingKey = "p-ep-101",
                    sectionKey = "2",
                    mediaType = "episode",
                    title = "Kassa",
                    grandparentTitle = "Andor",
                    grandparentRatingKey = "p-show-andor",
                    parentIndex = 1,
                    mediaIndex = 1,
                    year = 2022,
                    addedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    providerGuid = "tvdb://90001",
                    grandparentProviderGuid = "tvdb://393189",
                    grandparentExternalGuids = listOf("tvdb://393189", "tmdb://83867"),
                ),
                MediaItemCacheRecord(
                    serverId = "srv-silo",
                    ratingKey = "s-ep-101",
                    sectionKey = "s-2",
                    mediaType = "episode",
                    title = "Kassa",
                    grandparentTitle = "Andor",
                    grandparentRatingKey = "s-show-andor",
                    parentIndex = 1,
                    mediaIndex = 1,
                    year = 2022,
                    addedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                    providerGuid = "tvdb://90001",
                    grandparentProviderGuid = "tvdb://393189",
                    grandparentExternalGuids = listOf("tvdb://393189", "tmdb://83867"),
                ),
            ),
        ).shouldBeRight()

    val oldPlay =
        sampleHistory(
            id = "ph-old-mov",
            serverId = "srv-plex",
            userId = "u-plex-1",
            ratingKey = "p-mov-inception",
            mediaType = "movie",
            title = "Inception",
            startedAtMs = 1_700_000_000_000L,
            stoppedAtMs = 1_700_007_000_000L,
        ).let { it.copy(media = it.media.copy(year = 2010, providerGuid = "tmdb://27205")) }
    val recentEpPlay =
        sampleHistory(
            id = "ph-recent-ep",
            serverId = "srv-plex",
            userId = "u-plex-1",
            ratingKey = "p-ep-101",
            mediaType = "episode",
            title = "Kassa",
            grandparentTitle = "Andor",
            startedAtMs = 1_750_000_000_000L,
            stoppedAtMs = 1_750_002_400_000L,
        ).let { it.copy(media = it.media.copy(parentIndex = 1, mediaIndex = 1, grandparentProviderGuid = "tvdb://393189")) }
    val trackPlay =
        sampleHistory(
            id = "ph-track-1",
            serverId = "srv-plex",
            userId = "u-plex-1",
            ratingKey = "p-track-1",
            mediaType = "track",
            title = "Time",
            grandparentTitle = "Hans Zimmer",
            startedAtMs = 1_750_010_000_000L,
            stoppedAtMs = 1_750_010_275_000L,
        )
    val otherUserPlay =
        sampleHistory(
            id = "ph-other-user",
            serverId = "srv-plex",
            userId = "u-plex-2",
            ratingKey = "p-mov-inception",
            mediaType = "movie",
            title = "Inception",
            startedAtMs = 1_750_020_000_000L,
            stoppedAtMs = 1_750_027_000_000L,
        ).let { it.copy(media = it.media.copy(year = 2010, providerGuid = "tmdb://27205")) }
    listOf(oldPlay, recentEpPlay, trackPlay, otherUserPlay).forEach { ctx.history.insert(it).shouldBeRight() }
}

private suspend fun countMediaEntities(ctx: ContractContext): Long =
    ctx.handle.database
        .exposedQuery("count_media_entities") {
            (connection.connection as java.sql.Connection)
                .prepareStatement("SELECT COUNT(*) FROM media_entities")
                .use { stmt -> stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L } }
        }.shouldBeRight()

private fun buildSemanticDedupLookupInputs(): List<CanonicalMediaEntityLookupInput> =
    listOf(
        // 0: Movie by (server_id, rating_key)
        CanonicalMediaEntityLookupInput("srv-plex", "p-mov-inception", "movie", "Inception", year = 2010),
        // 1: Movie on another server by secondary IMDB GUID
        CanonicalMediaEntityLookupInput(
            "srv-silo",
            "s-mov-unknown",
            "movie",
            "Inception",
            year = 2010,
            externalGuids = listOf("imdb://tt1375666"),
        ),
        // 2: Movie on another server by title+year fallback ONLY (no GUID, even though DB entity is GUID-keyed)
        CanonicalMediaEntityLookupInput("srv-silo", "s-mov-noguid", "movie", "INCEPTION", year = 2010),
        // 3: Movie with same title+year but CONFLICTING tmdb GUID must NOT match
        CanonicalMediaEntityLookupInput(
            "srv-silo",
            "s-mov-conflict",
            "movie",
            "Inception",
            year = 2010,
            providerGuid = "tmdb://999999",
        ),
        // 4: Episode on Silo via live media_entity_keys -> dereferences parent_entity_id to SHOW entity
        CanonicalMediaEntityLookupInput("srv-silo", "s-ep-101", "episode", "Kassa", grandparentTitle = "Andor"),
        // 5: Episode on uncached server by grandparentProviderGuid -> matches SHOW entity
        CanonicalMediaEntityLookupInput(
            "srv-silo",
            "s-ep-uncached",
            "episode",
            "That Would Be Me",
            grandparentTitle = "Andor",
            grandparentProviderGuid = "tvdb://393189",
        ),
        // 6: Episode on uncached server by show title fallback -> matches SHOW entity
        CanonicalMediaEntityLookupInput("srv-silo", "s-ep-fallback", "episode", "Reckoning", grandparentTitle = "Andor"),
        // 7: Track by (artist, title) fallback
        CanonicalMediaEntityLookupInput("srv-silo", "s-track-9", "track", "Time", grandparentTitle = "Hans Zimmer"),
        // 8: Brand-new unknown movie -> omitted from map, never inserted
        CanonicalMediaEntityLookupInput("srv-silo", "s-new-movie", "movie", "Brand New Film Never Seen", year = 2026),
        // 9: Episode on uncached server matching ONLY via secondary grandparentExternalGuids (cross-scheme tmdb://)
        CanonicalMediaEntityLookupInput(
            "srv-silo",
            "s-ep-alt-guid",
            "episode",
            "Aldhani",
            grandparentTitle = "Andor (Localized)",
            grandparentProviderGuid = "imdb://tt0000000",
            grandparentExternalGuids = listOf("tmdb://83867"),
        ),
    )

private fun FunSpecRootScope.semanticDedupPersistenceTests(ctxProvider: () -> ContractContext) {
    context("MRU-280 HistoryReadRepository semantic dedup queries dual-DB parity") {
        test("listSemanticDedupPlays filters properly and resolveExistingMediaEntityIds is read-only and show-consistent") {
            val ctx = ctxProvider()
            seedSemanticDedupFixture(ctx)
            val readRepo = ExposedHistoryReadRepository(ctx.handle)

            readRepo.listSemanticDedupPlays(emptySet()).shouldBeRight() shouldBe emptyList()

            val allU1 = readRepo.listSemanticDedupPlays(setOf("u-plex-1")).shouldBeRight()
            allU1.size shouldBe 3
            allU1.all { it.userId == "u-plex-1" } shouldBe true
            val movieRow = allU1.single { it.mediaType == "movie" }
            val epRow = allU1.single { it.mediaType == "episode" }
            val trackRow = allU1.single { it.mediaType == "track" }
            epRow.parentIndex shouldBe 1
            epRow.mediaIndex shouldBe 1
            epRow.title shouldBe "Kassa"

            val recentU1 =
                readRepo.listSemanticDedupPlays(setOf("u-plex-1"), minStoppedAtMs = 1_750_000_000_000L).shouldBeRight()
            recentU1.size shouldBe 2
            recentU1.map { it.mediaType }.toSet() shouldBe setOf("episode", "track")

            val entitiesBefore = countMediaEntities(ctx)
            val resolved = readRepo.resolveExistingMediaEntityIds(buildSemanticDedupLookupInputs()).shouldBeRight()
            resolved[0] shouldBe movieRow.mediaEntityId
            resolved[1] shouldBe movieRow.mediaEntityId
            resolved[2] shouldBe movieRow.mediaEntityId
            resolved[3] shouldBe null
            resolved[4] shouldBe epRow.mediaEntityId
            resolved[5] shouldBe epRow.mediaEntityId
            resolved[6] shouldBe epRow.mediaEntityId
            resolved[7] shouldBe trackRow.mediaEntityId
            resolved[8] shouldBe null
            resolved[9] shouldBe epRow.mediaEntityId
            countMediaEntities(ctx) shouldBe entitiesBefore
        }

        test("findHistoryHydrationByServer and countCachedItemsByServer project media_items_cache per server") {
            val ctx = ctxProvider()
            seedSemanticDedupFixture(ctx)
            val libRepo = ctx.library

            libRepo.countCachedItemsByServer("   ").shouldBeRight() shouldBe 0L
            libRepo.findHistoryHydrationByServer("   ").shouldBeRight() shouldBe emptyMap()
            libRepo.countCachedItemsByServer("srv-unknown").shouldBeRight() shouldBe 0L

            libRepo.countCachedItemsByServer("srv-plex").shouldBeRight() shouldBe 2L
            libRepo.countCachedItemsByServer("srv-silo").shouldBeRight() shouldBe 1L

            val plexHydration = libRepo.findHistoryHydrationByServer("srv-plex").shouldBeRight()
            plexHydration.keys shouldBe setOf("p-mov-inception", "p-ep-101")
            val inception = plexHydration["p-mov-inception"].shouldNotBeNull()
            inception.sectionKey shouldBe "1"
            inception.providerGuid shouldBe "tmdb://27205"
            inception.externalGuids shouldBe listOf("tmdb://27205", "imdb://tt1375666")
            inception.year shouldBe 2010

            val andor = plexHydration["p-ep-101"].shouldNotBeNull()
            andor.grandparentProviderGuid shouldBe "tvdb://393189"
            andor.grandparentExternalGuids shouldBe listOf("tvdb://393189", "tmdb://83867")
            andor.parentIndex shouldBe 1
            andor.mediaIndex shouldBe 1

            val siloHydration = libRepo.findHistoryHydrationByServer("srv-silo").shouldBeRight()
            siloHydration.keys shouldBe setOf("s-ep-101")
            siloHydration["s-ep-101"].shouldNotBeNull().grandparentProviderGuid shouldBe "tvdb://393189"

            libRepo.findHistoryHydrationByRatingKeys("   ", listOf("p-mov-inception")).shouldBeRight() shouldBe emptyMap()
            libRepo.findHistoryHydrationByRatingKeys("srv-plex", emptyList()).shouldBeRight() shouldBe emptyMap()
            libRepo.findHistoryHydrationByRatingKeys("srv-plex", listOf("   ")).shouldBeRight() shouldBe emptyMap()
            val targeted =
                libRepo
                    .findHistoryHydrationByRatingKeys("srv-plex", listOf("p-mov-inception", "s-ep-101", "missing"))
                    .shouldBeRight()
            targeted.keys shouldBe setOf("p-mov-inception")
            targeted["p-mov-inception"] shouldBe inception
        }
    }
}

private fun FunSpecRootScope.listRecentByUsersBatchingTests(ctxProvider: () -> ContractContext) {
    context("HistoryReadRepository listRecentByUsers UNION ALL batching") {
        test("listRecentByUsers handles >100 profiles via chunked UNION ALL and preserves deterministic order") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-many")).shouldBeRight()
            val allUserIds = LinkedHashSet<String>()
            for (i in 1..115) {
                val uid = "u-many-${i.toString().padStart(3, '0')}"
                allUserIds += uid
                ctx.users.upsert(sampleUser(id = uid, serverId = "srv-many", externalUserId = "ext-$i", username = uid)).shouldBeRight()
                ctx.history
                    .insert(
                        sampleHistory(
                            id = "h-many-${i.toString().padStart(3, '0')}",
                            serverId = "srv-many",
                            userId = uid,
                            ratingKey = "rk-$i",
                            startedAtMs = i * 1_000L,
                            stoppedAtMs = (i / 2) * 1_000L + 500L,
                        ),
                    ).shouldBeRight()
            }
            val topFive = ctx.history.listRecentByUsers(allUserIds, serverId = "srv-many", limit = 5).shouldBeRight()
            topFive.map { it.id } shouldContainExactly
                listOf("h-many-114", "h-many-115", "h-many-112", "h-many-113", "h-many-110")

            val firstThreeUsers = setOf("u-many-001", "u-many-002", "u-many-003")
            ctx.history
                .listRecentByUsers(firstThreeUsers, serverId = "srv-many", limit = 2)
                .shouldBeRight()
                .map { it.id } shouldContainExactly listOf("h-many-002", "h-many-003")
        }
    }
}

private suspend fun seedDimMetadataFixture(ctx: ContractContext) {
    ctx.servers.upsert(sampleServer(id = "srv-dim-a")).shouldBeRight()
    ctx.servers.upsert(sampleServer(id = "srv-dim-b")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-dim-1", serverId = "srv-dim-a", externalUserId = "1", username = "alice")).shouldBeRight()
    ctx.users.upsert(sampleUser(id = "u-dim-2", serverId = "srv-dim-b", externalUserId = "2", username = "bob")).shouldBeRight()

    fun dimHistory(
        id: String,
        serverId: String,
        userId: String,
        ratingKey: String,
        mediaType: String,
        title: String,
        grandparentTitle: String? = null,
        year: Int? = null,
        thumbPath: String? = null,
        startedAtMs: Long,
        stoppedAtMs: Long,
    ): PlaybackHistoryRecord {
        val base =
            sampleHistory(
                id = id,
                serverId = serverId,
                userId = userId,
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                grandparentTitle = grandparentTitle,
                startedAtMs = startedAtMs,
                stoppedAtMs = stoppedAtMs,
            )
        return base.copy(media = base.media.copy(year = year, thumbPath = thumbPath))
    }

    val records =
        listOf(
            dimHistory(
                "d-tv-bbc-old", "srv-dim-a", "u-dim-1", "ch-bbc", "live_tv",
                "Evening News", "BBC One", null, "/thumb/bbc", 1_000L, 2_000L,
            ),
            dimHistory(
                "d-tv-bbc-new", "srv-dim-a", "u-dim-1", "ch-bbc", "live_tv",
                "Late News", "BBC One", null, null, 3_000L, 4_000L,
            ),
            dimHistory(
                "d-tv-espn", "srv-dim-a", "u-dim-1", "ch-espn", "live_tv",
                "SportsCenter", "ESPN", null, "/thumb/espn", 5_000L, 6_000L,
            ),
            dimHistory(
                "d-tv-tele", "srv-dim-a", "u-dim-1", "ch-tele", "live_tv",
                "Journal", "Télé France", null, "/thumb/tele", 7_000L, 8_000L,
            ),
            dimHistory(
                "d-tv-ignored", "srv-dim-a", "u-dim-1", "ch-other", "live_tv",
                "Ignored", "OtherNet", null, "/thumb/other", 9_000L, 10_000L,
            ),
            dimHistory(
                "d-ep-a-old", "srv-dim-a", "u-dim-1", "rk-show-a", "episode",
                "Pilot", "Show Alpha", null, "/thumb/alpha", 11_000L, 12_000L,
            ),
            dimHistory(
                "d-ep-a-new", "srv-dim-a", "u-dim-1", "rk-show-a", "episode",
                "Episode 2", "Show Alpha", null, null, 13_000L, 14_000L,
            ),
            dimHistory(
                "d-ep-b-old", "srv-dim-b", "u-dim-2", "rk-show-b", "episode",
                "First", "Show Beta", null, "/thumb/beta", 15_000L, 16_000L,
            ),
            dimHistory(
                "d-ep-b-new", "srv-dim-b", "u-dim-2", "rk-show-b", "episode",
                "Second", "Show Beta", null, null, 17_000L, 18_000L,
            ),
            dimHistory("d-mov-a-old", "srv-dim-a", "u-dim-1", "rk-mov-a", "movie", "Heat", null, 1995, "/thumb/heat", 19_000L, 20_000L),
            dimHistory("d-mov-a-new", "srv-dim-a", "u-dim-1", "rk-mov-a", "movie", "Heat", null, 1995, null, 21_000L, 22_000L),
        )
    records.forEach { ctx.history.insert(it).shouldBeRight() }
}

private fun FunSpecRootScope.dimMetadataResolverBatchingTests(ctxProvider: () -> ContractContext) {
    context("DimMetadataResolver batched dual-DB parity") {
        test("batches channel, scoped ratingKey, thumb fallback, and unresolved dim-bucket lookups") {
            val ctx = ctxProvider()
            seedDimMetadataFixture(ctx)
            ctx.handle.dataSource.connection.use { conn ->
                val scope = StatsQueryScope(serverId = null, userIds = null, fromMs = null, toMs = null)

                val asciiChannels =
                    app.hononeko.miru.persistence.rollup
                        .lookupLatestChannelMetadataFromDims(conn, scope, listOf("bbc one", "espn"))
                asciiChannels.keys shouldBe setOf("bbc one", "espn")
                asciiChannels.getValue("bbc one").thumbPath shouldBe "/thumb/bbc"
                asciiChannels.getValue("espn").thumbPath shouldBe "/thumb/espn"

                val unicodeChannels =
                    app.hononeko.miru.persistence.rollup
                        .lookupLatestChannelMetadataFromDims(conn, scope, listOf("télé france"))
                unicodeChannels.keys shouldBe setOf("télé france")
                unicodeChannels.getValue("télé france").thumbPath shouldBe "/thumb/tele"

                val kA =
                    app.hononeko.miru.persistence.rollup
                        .encodeServerRatingKey("srv-dim-a", "rk-show-a")
                val kB =
                    app.hononeko.miru.persistence.rollup
                        .encodeServerRatingKey("srv-dim-b", "rk-show-b")
                val scoped =
                    app.hononeko.miru.persistence.rollup
                        .lookupLatestScopedRatingKeyMetadata(conn, scope, listOf(kA, kB), mediaTypeLower = "episode")
                scoped.keys shouldBe setOf(kA, kB)
                scoped.getValue(kA).title shouldBe "Episode 2"
                scoped.getValue(kA).thumbPath shouldBe "/thumb/alpha"
                scoped.getValue(kB).title shouldBe "Second"
                scoped.getValue(kB).thumbPath shouldBe "/thumb/beta"

                val shows =
                    lookupLatestShowMetadataFromDims(
                        conn,
                        scope,
                        listOf(normalizeShowKey("Show Alpha", "Episode 2"), normalizeShowKey("Show Beta", "Second")),
                        recentScanLimit = 0,
                    )
                shows.getValue(normalizeShowKey("Show Alpha", "Episode 2")).thumbPath shouldBe "/thumb/alpha"
                shows.getValue(normalizeShowKey("Show Beta", "Second")).thumbPath shouldBe "/thumb/beta"

                val movies =
                    lookupLatestMovieMetadataFromDims(
                        conn,
                        scope,
                        listOf(normalizeMovieKey("Heat", 1995)),
                        recentScanLimit = 0,
                    )
                movies.getValue(normalizeMovieKey("Heat", 1995)).thumbPath shouldBe "/thumb/heat"
            }
        }
    }
}
