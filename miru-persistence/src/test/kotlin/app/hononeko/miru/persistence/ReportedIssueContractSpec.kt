package app.hononeko.miru.persistence

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedReportedIssueRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.AdminTrackerStatusDecisionOutcome
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.table.UsersTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import app.hononeko.miru.persistence.model.ReportedIssueDetailPayload
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

private const val RI_DAY_MS = 86_400_000L

@Suppress("LongMethod")
fun reportedIssueContractSpec(handleProvider: () -> DatabaseHandle) =
    funSpec {
        test("reported_issues_cache CRUD, batch dedup, stable id/firstSeenAtMs, pruning, cascade delete, and source status") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)

            val serverId = "ri-srv-silo-1"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo Issues",
                        serverType = "SILO",
                        machineId = "ri-mach-silo-1",
                        baseUrl = "http://silo-ri.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            userRepo
                .upsert(
                    UserRecord(
                        id = "ri-user-1",
                        serverId = serverId,
                        externalUserId = "ext-u-1",
                        username = "alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accountRepo
                .insert(
                    AuthAccountRecord(
                        id = "ri-acc-1",
                        username = "alice-ri",
                        usernameNormalized = "alice-ri",
                        passwordHash = "",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val rec1 =
                ReportedIssueCacheRecord(
                    id = "ri-id-1",
                    sourceType = "SILO",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    externalIssueId = "ext-1",
                    revision = "etag-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Arrival",
                    year = 2016,
                    tmdbId = 329865L,
                    imdbId = "tt2543164",
                    miruUserId = "ri-user-1",
                    miruAccountId = "ri-acc-1",
                    reporterDisplayName = "Alice",
                    reportCount = 1,
                    summaryText = "Audio crackle",
                    playbackSessionId = "sess-123",
                    detail =
                        ReportedIssueDetailPayload(
                            detailFetched = true,
                            files = listOf(CanonicalIssueFile(fileId = "f1", filePath = "/movies/arrival.mkv")),
                        ),
                    reportedAtMs = 10_000L,
                    updatedAtMs = 12_000L,
                    firstSeenAtMs = 15_000L,
                    syncedAtMs = 15_000L,
                )

            // Duplicate external key inside same batch uses last-write-wins without PG 21000 error
            val dupUpdate = rec1.copy(id = "ri-id-dup", reportCount = 2, summaryText = "Audio crackle x2", updatedAtMs = 14_000L)
            repo.upsertBatch(listOf(rec1, dupUpdate)).shouldBeRight() shouldBe 1

            // Subsequent upsertOne with different candidate id and firstSeenAtMs preserves both original values
            val persisted =
                repo
                    .upsertOne(
                        rec1.copy(
                            id = "ri-id-should-not-win",
                            status = CanonicalIssueStatus.RESOLVED,
                            reportCount = 3,
                            firstSeenAtMs = 99_999L,
                            resolvedAtMs = 25_000L,
                            syncedAtMs = 25_000L,
                        ),
                    ).shouldBeRight()
            persisted.id shouldBe "ri-id-dup"
            persisted.firstSeenAtMs shouldBe 15_000L
            persisted.status shouldBe CanonicalIssueStatus.RESOLVED
            persisted.reportCount shouldBe 3
            persisted.sourceType shouldBe "silo"
            persisted.detail.files shouldHaveSize 1

            repo.findByExternalKey("silo", serverId, "ext-1").shouldBeRight().shouldNotBeNull().id shouldBe "ri-id-dup"
            repo.count().shouldBeRight() shouldBe 1L

            // Deleting referenced user & account sets FKs to NULL instead of cascading issue deletion
            handle.database.exposedQuery("delete_ri_user") {
                UsersTable.deleteWhere { UsersTable.id eq "ri-user-1" }
            }.shouldBeRight()
            accountRepo.delete("ri-acc-1").shouldBeRight()
            val afterUserDelete = repo.findById("ri-id-dup").shouldBeRight().shouldNotBeNull()
            afterUserDelete.miruUserId.shouldBeNull()
            afterUserDelete.miruAccountId.shouldBeNull()

            // Source status CRUD
            val status =
                ReportedIssueSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    reportingEnabled = true,
                    accessMode = CanonicalAccessMode.FULL,
                    openCount = 2,
                    resolvedCount = 1,
                    dismissedCount = 0,
                    lastSyncedAtMs = 30_000L,
                )
            repo.upsertSourceStatus(status).shouldBeRight()
            repo.findSourceStatus("silo", serverId).shouldBeRight() shouldBe status
            repo.findAllSourceStatuses().shouldBeRight() shouldHaveSize 1

            // Prune removes stale rows for this source
            repo.pruneNotInForSource("silo", serverId, setOf("other")).shouldBeRight() shouldBe 1
            repo.findById("ri-id-dup").shouldBeRight().shouldBeNull()

            // Re-insert and verify ON DELETE CASCADE from media_servers
            repo.upsertOne(rec1.copy(miruUserId = null, miruAccountId = null)).shouldBeRight()
            serverRepo.delete(serverId).shouldBeRight()
            repo.findByExternalKey("silo", serverId, "ext-1").shouldBeRight().shouldBeNull()
            repo.findSourceStatus("silo", serverId).shouldBeRight().shouldBeNull()
        }

        test("findCorrelatedPlays and findOpenIssuesForMedia work identically on SQLite and PostgreSQL") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val historyRepo = ExposedPlaybackWriteRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)

            val serverId = "ri-corr-srv"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo Corr",
                        serverType = "SILO",
                        machineId = "ri-corr-mach",
                        baseUrl = "http://silo-corr.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            userRepo
                .upsert(
                    UserRecord(
                        id = "ri-corr-u1",
                        serverId = serverId,
                        externalUserId = "u1",
                        username = "alice",
                        displayName = "Alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            userRepo
                .upsert(
                    UserRecord(
                        id = "ri-corr-u2",
                        serverId = serverId,
                        externalUserId = "u2",
                        username = "bob",
                        displayName = "Bob",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            libraryRepo
                .upsertSection(LibrarySectionRecord(serverId, "sec-1", "Movies", "movie", updatedAtMs = 1_000L))
                .shouldBeRight()
            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = serverId,
                            ratingKey = "rk-ri-corr-movie-1",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Miru Issue Correlation Film",
                            year = 2024,
                            providerGuid = "tmdb://991122334",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()
            val entityId =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", setOf("tmdb://991122334"))
                    .shouldBeRight()["tmdb://991122334"]
                    .shouldNotBeNull()

            val reportTimeMs = 100L * RI_DAY_MS
            val mediaMeta =
                MediaMetadataRecord(
                    ratingKey = "rk-ri-corr-movie-1",
                    mediaType = "movie",
                    title = "Miru Issue Correlation Film",
                    year = 2024,
                    durationMs = 9_000_000L,
                )
            val playExactSession =
                PlaybackHistoryRecord(
                    id = "play-exact",
                    serverId = serverId,
                    userId = "ri-corr-u2",
                    externalImportKey = "silo-native:$serverId:sess-exact",
                    media = mediaMeta,
                    viewOffsetMs = 100_000L,
                    watchedDurationSec = 100,
                    completionPercent = 10.0,
                    isWatched = false,
                    streamTech = StreamTechRecord(streamDecision = "transcode", videoCodec = "hevc"),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = reportTimeMs - 20L * RI_DAY_MS,
                    stoppedAtMs = reportTimeMs - 20L * RI_DAY_MS + 100_000L,
                )
            val playReporterRecent =
                playExactSession.copy(
                    id = "play-recent",
                    userId = "ri-corr-u1",
                    externalImportKey = "silo-native:$serverId:sess-other",
                    startedAtMs = reportTimeMs - 2L * RI_DAY_MS,
                    stoppedAtMs = reportTimeMs - 2L * RI_DAY_MS + 200_000L,
                )
            val playTooOld =
                playExactSession.copy(
                    id = "play-old",
                    userId = "ri-corr-u1",
                    externalImportKey = "silo-native:$serverId:sess-old",
                    startedAtMs = reportTimeMs - 10L * RI_DAY_MS,
                    stoppedAtMs = reportTimeMs - 10L * RI_DAY_MS + 100_000L,
                )
            historyRepo.insertBatchIfAbsentByImportKey(listOf(playExactSession, playReporterRecent, playTooOld)).shouldBeRight() shouldBe 3

            val openIssue =
                ReportedIssueCacheRecord(
                    id = "ri-corr-open",
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    externalIssueId = "iss-open-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.VIDEO,
                    mediaType = CanonicalMediaType.MOVIE,
                    title = "Miru Issue Correlation Film",
                    tmdbId = 991122334L,
                    imdbId = "tt991122334",
                    mediaEntityId = entityId,
                    miruUserId = "ri-corr-u1",
                    playbackSessionId = "sess-exact",
                    reportedAtMs = reportTimeMs,
                    updatedAtMs = reportTimeMs,
                    firstSeenAtMs = reportTimeMs,
                    syncedAtMs = reportTimeMs,
                )
            val resolvedIssue =
                openIssue.copy(
                    id = "ri-corr-resolved",
                    externalIssueId = "iss-resolved-1",
                    status = CanonicalIssueStatus.RESOLVED,
                )
            val fallbackIssue =
                openIssue.copy(
                    id = "ri-corr-fallback",
                    externalIssueId = "iss-fallback-1",
                    tmdbId = null,
                    tvdbId = null,
                    imdbId = null,
                    mediaEntityId = null,
                    sourceContentId = "rk-ri-unmapped",
                )
            val collidingShowIssue =
                openIssue.copy(
                    id = "ri-corr-show-collision",
                    externalIssueId = "iss-show-collision-1",
                    mediaType = CanonicalMediaType.SHOW,
                    title = "Unrelated Show Same TMDB",
                    tmdbId = 991122334L,
                    imdbId = null,
                    mediaEntityId = null,
                )
            val otherServerId = "ri-corr-srv-b"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = otherServerId,
                        name = "Silo Corr B",
                        serverType = "SILO",
                        machineId = "ri-corr-mach-b",
                        baseUrl = "http://silo-corr-b.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            val otherServerFallbackIssue =
                fallbackIssue.copy(
                    id = "ri-corr-fallback-srv-b",
                    sourceInstanceId = otherServerId,
                    serverId = otherServerId,
                    externalIssueId = "iss-fallback-srv-b",
                )
            repo
                .upsertBatch(listOf(openIssue, resolvedIssue, fallbackIssue, collidingShowIssue, otherServerFallbackIssue))
                .shouldBeRight()

            val correlated = repo.findCorrelatedPlays(openIssue, emptySet(), limit = 10).shouldBeRight()
            // Exact session match is ordered first even though older; recent reporter play is second; old non-matching play excluded.
            correlated.map { it.id } shouldContainExactly listOf("play-exact", "play-recent")
            correlated.first().matchedBySessionId shouldBe true
            correlated.last().matchedBySessionId shouldBe false

            val mediaIssues =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverId,
                            rootRatingKey = "rk-ri-corr-movie-1",
                            itemRatingKey = "rk-ri-corr-movie-1",
                            liveTmdbId = 991122334L,
                        ),
                    ).shouldBeRight()
            mediaIssues.map { it.id } shouldContainExactly listOf("ri-corr-open")

            val showMediaIssues =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.SHOW,
                            serverId = serverId,
                            rootRatingKey = "rk-ri-show-none",
                            itemRatingKey = "rk-ri-show-none",
                            liveTmdbId = 991122334L,
                        ),
                    ).shouldBeRight()
            showMediaIssues.map { it.id } shouldContainExactly listOf("ri-corr-show-collision")

            val fallbackIssues =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverId,
                            rootRatingKey = "rk-ri-unmapped",
                            itemRatingKey = "rk-ri-unmapped",
                        ),
                    ).shouldBeRight()
            fallbackIssues.map { it.id } shouldContainExactly listOf("ri-corr-fallback")

            val entityMeta = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight()
            entityMeta[entityId]?.title shouldBe "Miru Issue Correlation Film"
            entityMeta[entityId]?.liveRatingKey shouldBe "rk-ri-corr-movie-1"
            entityMeta[entityId]?.isAvailable shouldBe true

            // deleteBySourceType / deleteSourceStatusesByType remove only the targeted source type
            repo
                .upsertOne(
                    openIssue.copy(
                        id = "ri-corr-seerr-1",
                        sourceType = "seerr",
                        sourceInstanceId = "seerr-inst-1",
                        serverId = null,
                        externalIssueId = "777",
                    ),
                ).shouldBeRight()
            repo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "seerr",
                        sourceInstanceId = "seerr-inst-1",
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        lastSyncedAtMs = reportTimeMs,
                    ),
                ).shouldBeRight()
            repo.deleteBySourceType("seerr").shouldBeRight() shouldBe 1
            repo.deleteSourceStatusesByType("seerr").shouldBeRight() shouldBe 1
            repo.findById("ri-corr-seerr-1").shouldBeRight().shouldBeNull()
            repo.findSourceStatus("seerr", "seerr-inst-1").shouldBeRight().shouldBeNull()
            repo.findById("ri-corr-open").shouldBeRight().shouldNotBeNull()

            serverRepo.delete(serverId).shouldBeRight()
            serverRepo.delete(otherServerId).shouldBeRight()
        }

        test("V87 reported_issue_source_settings CRUD, baseline_required clearing, countBySource, and activeSources SQL filtering") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)
            val serverId = "ri-v87-silo"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "V87 Silo Issues",
                        serverType = "SILO",
                        machineId = "ri-v87-mach",
                        baseUrl = "http://silo-ri-v87.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val settings =
                app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord(
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    enabled = true,
                    baselineRequired = true,
                    updatedAtMs = 8_000L,
                )
            repo.upsertSourceSettings(settings).shouldBeRight()
            repo.findSourceSettings("silo", serverId).shouldBeRight() shouldBe settings
            repo.findAllSourceSettings().shouldBeRight().any { it.sourceInstanceId == serverId } shouldBe true

            repo.clearBaselineRequired("silo", serverId).shouldBeRight() shouldBe true
            repo.findSourceSettings("silo", serverId).shouldBeRight()?.baselineRequired shouldBe false
            repo.clearBaselineRequired("silo", serverId).shouldBeRight() shouldBe false

            repo
                .upsertOne(
                    ReportedIssueCacheRecord(
                        id = "ri-v87-issue",
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        serverId = serverId,
                        externalIssueId = "ext-ri-v87",
                        status = CanonicalIssueStatus.OPEN,
                        category = CanonicalIssueCategory.VIDEO,
                        mediaType = CanonicalMediaType.MOVIE,
                        title = "V87 Issue Film",
                        tmdbId = 445566L,
                        reportedAtMs = 5_000L,
                        updatedAtMs = 5_000L,
                        firstSeenAtMs = 5_000L,
                        syncedAtMs = 5_000L,
                    ),
                ).shouldBeRight()
            repo.countBySource().shouldBeRight()["silo" to serverId] shouldBe 1L

            // activeSources filtering in findOpenIssuesForMedia excludes disabled sources in SQL
            val matching =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverId,
                            rootRatingKey = "rk-none",
                            itemRatingKey = "rk-none",
                            liveTmdbId = 445566L,
                            activeSources = setOf("silo" to serverId),
                        ),
                    ).shouldBeRight()
            matching.map { it.id } shouldContainExactly listOf("ri-v87-issue")

            val filteredOut =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverId,
                            rootRatingKey = "rk-none",
                            itemRatingKey = "rk-none",
                            liveTmdbId = 445566L,
                            activeSources = setOf("seerr" to "other"),
                        ),
                    ).shouldBeRight()
            filteredOut shouldHaveSize 0

            serverRepo.delete(serverId).shouldBeRight()
            repo.findSourceSettings("silo", serverId).shouldBeRight().shouldBeNull()
        }

        test("MediaGraphMerger repoints reported_issues_cache.media_entity_id and includeNonOpen returns all statuses") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)
            val serverA = "ri-merge-a"
            val serverB = "ri-merge-b"
            for ((sid, mach) in listOf(serverA to "ri-merge-m-a", serverB to "ri-merge-m-b")) {
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = sid,
                            name = "Merge $sid",
                            serverType = "PLEX",
                            machineId = mach,
                            baseUrl = "http://$sid.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            }

            // Create two distinct entities (one with TMDB only, one with IMDB only) and link a reported issue to the second.
            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = serverA,
                            ratingKey = "rk-a",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Merge Film A",
                            year = 2024,
                            providerGuid = "tmdb://901234",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = serverB,
                            ratingKey = "rk-b",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Merge Film B",
                            year = 2024,
                            providerGuid = "imdb://tt9012340",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            val entityA =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", setOf("tmdb://901234"))
                    .shouldBeRight()["tmdb://901234"]
                    .shouldNotBeNull()
            val entityB =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", setOf("imdb://tt9012340"))
                    .shouldBeRight()["imdb://tt9012340"]
                    .shouldNotBeNull()
            (entityA != entityB) shouldBe true

            repo
                .upsertOne(
                    ReportedIssueCacheRecord(
                        id = "ri-merge-repoint",
                        sourceType = "silo",
                        sourceInstanceId = serverB,
                        serverId = serverB,
                        externalIssueId = "ext-merge-1",
                        status = CanonicalIssueStatus.OPEN,
                        category = CanonicalIssueCategory.AUDIO,
                        mediaType = CanonicalMediaType.MOVIE,
                        title = "Merge Film B",
                        mediaEntityId = entityB,
                        sourceContentId = "rk-b",
                        reportedAtMs = 2_000L,
                        updatedAtMs = 2_000L,
                        firstSeenAtMs = 2_000L,
                        syncedAtMs = 2_000L,
                    ),
                ).shouldBeRight()

            // Now sync an item bearing BOTH GUIDs to trigger MediaGraphMerger combining entityB -> entityA.
            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = serverB,
                            ratingKey = "rk-b",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Merge Film B",
                            year = 2024,
                            providerGuid = "tmdb://901234",
                            externalGuids = listOf("tmdb://901234", "imdb://tt9012340"),
                            addedAtMs = 1_000L,
                            updatedAtMs = 3_000L,
                        ),
                    ),
                ).shouldBeRight()

            val survivorId = minOf(entityA, entityB)
            val repointed = repo.findById("ri-merge-repoint").shouldBeRight().shouldNotBeNull()
            repointed.mediaEntityId shouldBe survivorId

            // Verify includeNonOpen=true returns closed mirror partners alongside open issues
            // without letting unrelated newer closed issues consume the open-issue limit.
            for (idx in 1..4) {
                repo
                    .upsertOne(
                        repointed.copy(
                            id = "ri-merge-closed-unrelated-$idx",
                            externalIssueId = "ext-closed-unrelated-$idx",
                            status = CanonicalIssueStatus.RESOLVED,
                            reportedAtMs = 10_000L + idx,
                            updatedAtMs = 10_000L + idx,
                        ),
                    ).shouldBeRight()
            }
            repo
                .upsertOne(
                    repointed.copy(
                        id = "ri-merge-resolved-mirror",
                        sourceType = "seerr",
                        sourceInstanceId = "seerr-1",
                        serverId = null,
                        externalIssueId = "seerr-ext-1",
                        mirroredProviderHint = "silo",
                        mirroredExternalId = "ext-merge-1",
                        status = CanonicalIssueStatus.RESOLVED,
                        reportedAtMs = 9_000L,
                        updatedAtMs = 9_000L,
                    ),
                ).shouldBeRight()
            val openOnly =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverB,
                            rootRatingKey = "rk-b",
                            itemRatingKey = "rk-b",
                            liveTmdbId = 901234L,
                            limit = 1,
                        ),
                    ).shouldBeRight()
            openOnly.map { it.id } shouldContainExactly listOf("ri-merge-repoint")

            val openWithClosedMirror =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            serverId = serverB,
                            rootRatingKey = "rk-b",
                            itemRatingKey = "rk-b",
                            liveTmdbId = 901234L,
                            includeNonOpen = true,
                            limit = 1,
                        ),
                    ).shouldBeRight()
            openWithClosedMirror.map { it.id }.toSet() shouldBe setOf("ri-merge-repoint", "ri-merge-resolved-mirror")

            serverRepo.delete(serverA).shouldBeRight()
            serverRepo.delete(serverB).shouldBeRight()
        }

        test("V92 effectiveDecisions, tracker filings fence, monotonic status_generation, and cursor message relay") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)

            val serverId = "ri-v92-srv-1"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo V92",
                        serverType = "SILO",
                        machineId = "ri-v92-mach-1",
                        baseUrl = "http://silo-v92.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val expectedDecisions =
                setOf(
                    CanonicalIssueDecisionKind.RESOLVE,
                    CanonicalIssueDecisionKind.DISMISS,
                    CanonicalIssueDecisionKind.REOPEN,
                    CanonicalIssueDecisionKind.REPLY,
                )
            repo
                .upsertSourceStatus(
                    ReportedIssueSourceStatusRecord(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        serverId = serverId,
                        reportingEnabled = true,
                        accessMode = CanonicalAccessMode.FULL,
                        effectiveDecisions = expectedDecisions,
                        openCount = 1,
                        resolvedCount = 0,
                        dismissedCount = 0,
                        lastSyncedAtMs = 5_000L,
                    ),
                ).shouldBeRight()
            repo
                .findSourceStatus("silo", serverId)
                .shouldBeRight()
                .shouldNotBeNull()
                .effectiveDecisions shouldBe expectedDecisions

            val trackedIssue =
                repo
                    .upsertOne(
                        ReportedIssueCacheRecord(
                            id = "ri-v92-issue-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            externalIssueId = "silo-issue-101",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.VIDEO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "Dune",
                            reportedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            firstSeenAtMs = 10_000L,
                            syncedAtMs = 10_000L,
                            filingRef = "filing-ref-101",
                            statusGeneration = 0L,
                            trackerManaged = true,
                        ),
                    ).shouldBeRight()
            trackedIssue.filingRef shouldBe "filing-ref-101"
            trackedIssue.statusGeneration shouldBe 0L
            trackedIssue.trackerManaged shouldBe true

            repo.findByFilingRef("silo", serverId, "filing-ref-101").shouldBeRight().shouldNotBeNull().id shouldBe trackedIssue.id
            repo
                .findByIdsForSource("silo", serverId, listOf(trackedIssue.id, "missing-id"))
                .shouldBeRight()
                .map { it.id } shouldContainExactly listOf(trackedIssue.id)

            // Tracker filings table: FILED + SETTLED fence
            repo
                .upsertTrackerFiling(
                    ReportedIssueTrackerFilingRecord(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        filingRef = "filing-ref-101",
                        issueId = trackedIssue.id,
                        siloIssueId = "silo-issue-101",
                        state = ReportedIssueTrackerFilingState.FILED,
                        createdAtMs = 10_000L,
                    ),
                ).shouldBeRight()
            repo
                .upsertTrackerFiling(
                    ReportedIssueTrackerFilingRecord(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        filingRef = "filing-ref-settled",
                        issueId = null,
                        siloIssueId = "silo-issue-gone",
                        state = ReportedIssueTrackerFilingState.SETTLED,
                        settledAtMs = 11_000L,
                        createdAtMs = 11_000L,
                    ),
                ).shouldBeRight()
            val settled = repo.findTrackerFiling("silo", serverId, "filing-ref-settled").shouldBeRight().shouldNotBeNull()
            settled.state shouldBe ReportedIssueTrackerFilingState.SETTLED
            settled.settledAtMs shouldBe 11_000L

            // Monotonic status_generation: apply gen 2, reject stale gen 1 & equal gen 2, accept gen 3
            val gen2 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = trackedIssue.id,
                        status = CanonicalIssueStatus.RESOLVED,
                        generation = 2L,
                        updatedAtMs = 20_000L,
                        resolvedAtMs = 20_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            gen2.applied shouldBe true
            gen2.previousStatus shouldBe CanonicalIssueStatus.OPEN
            gen2.record.status shouldBe CanonicalIssueStatus.RESOLVED
            gen2.record.statusGeneration shouldBe 2L
            gen2.record.resolvedAtMs shouldBe 20_000L

            val staleGen1 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = trackedIssue.id,
                        status = CanonicalIssueStatus.OPEN,
                        generation = 1L,
                        updatedAtMs = 21_000L,
                        resolvedAtMs = null,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            staleGen1.applied shouldBe false
            staleGen1.record.status shouldBe CanonicalIssueStatus.RESOLVED
            staleGen1.record.statusGeneration shouldBe 2L

            val gen3 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = trackedIssue.id,
                        status = CanonicalIssueStatus.OPEN,
                        generation = 3L,
                        updatedAtMs = 25_000L,
                        resolvedAtMs = null,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            gen3.applied shouldBe true
            gen3.previousStatus shouldBe CanonicalIssueStatus.RESOLVED
            gen3.record.status shouldBe CanonicalIssueStatus.OPEN
            gen3.record.statusGeneration shouldBe 3L
            gen3.record.resolvedAtMs.shouldBeNull()

            // Cursor-ordered comment relay + silo_message_id lookup
            val inboundMsg =
                repo
                    .insertTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "msg-ext-1",
                            issueId = trackedIssue.id,
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.INBOUND,
                            siloMessageId = "silo-msg-1",
                            siloSeq = 1L,
                            authorRole = "reporter",
                            authorLabel = "Alice",
                            body = "Audio drops at 12:34",
                            reporterVisible = true,
                            createdAtMs = 30_000L,
                        ),
                    ).shouldBeRight()
            val outboundMsg =
                repo
                    .insertTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "msg-ext-2",
                            issueId = trackedIssue.id,
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                            siloMessageId = null,
                            authorRole = "admin",
                            authorLabel = "Admin",
                            body = "Replacing release now",
                            reporterVisible = true,
                            createdAtMs = 31_000L,
                        ),
                    ).shouldBeRight()
            (outboundMsg.cursorId > inboundMsg.cursorId) shouldBe true

            repo.findTrackerMessageBySiloId(trackedIssue.id, "silo-msg-1").shouldBeRight().shouldNotBeNull().externalMessageId shouldBe
                "msg-ext-1"
            repo
                .findTrackerMessagesAfterCursor(
                    issueId = trackedIssue.id,
                    afterCursorId = 0L,
                    limit = 10,
                    direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                ).shouldBeRight()
                .map { it.externalMessageId } shouldContainExactly listOf("msg-ext-2")
            repo
                .findTrackerMessagesAfterCursor(
                    issueId = trackedIssue.id,
                    afterCursorId = outboundMsg.cursorId,
                    limit = 10,
                    direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                ).shouldBeRight() shouldHaveSize 0

            // Deleting issue cascades messages and nulls filing.issueId
            repo.deleteById(trackedIssue.id).shouldBeRight() shouldBe true
            repo.findTrackerMessagesForIssue(trackedIssue.id).shouldBeRight() shouldHaveSize 0
            repo.findTrackerFiling("silo", serverId, "filing-ref-101").shouldBeRight().shouldNotBeNull().issueId.shouldBeNull()

            serverRepo.delete(serverId).shouldBeRight()
        }

        test("V92/V93 atomic filing fence, tracker-safe sync upsert/prune, atomic message dedup, and trackerOnly media lookup") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)

            val serverId = "ri-v93-srv-1"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo V93",
                        serverType = "SILO",
                        machineId = "ri-v93-mach-1",
                        baseUrl = "http://silo-v93.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            // 1. FindIssue settles absent ref; subsequent CreateIssue never clobbers SETTLED -> FILED
            val findAbsent =
                repo
                    .settleOrFindTrackerFiling("silo", serverId, serverId, "f-settled-1", "silo-ext-settled", 5_000L)
                    .shouldBeRight()
            (findAbsent is TrackerFindAttemptResult.NotFound) shouldBe true
            val lateCreate =
                repo
                    .fileTrackerIssue(
                        filing =
                            ReportedIssueTrackerFilingRecord(
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                filingRef = "f-settled-1",
                                siloIssueId = "silo-ext-settled",
                                state = ReportedIssueTrackerFilingState.FILED,
                                createdAtMs = 6_000L,
                            ),
                        candidateIssue =
                            ReportedIssueCacheRecord(
                                id = "ri-v93-late",
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                externalIssueId = "silo-ext-settled",
                                status = CanonicalIssueStatus.OPEN,
                                category = CanonicalIssueCategory.VIDEO,
                                mediaType = CanonicalMediaType.MOVIE,
                                title = "Late Movie",
                                reportedAtMs = 6_000L,
                                updatedAtMs = 6_000L,
                                firstSeenAtMs = 6_000L,
                                syncedAtMs = 6_000L,
                                filingRef = "f-settled-1",
                                trackerManaged = true,
                            ),
                    ).shouldBeRight()
            (lateCreate is TrackerFilingAttemptResult.Settled) shouldBe true
            repo.findById("ri-v93-late").shouldBeRight().shouldBeNull()

            // 2. Atomic fileTrackerIssue creates once and returns Existing on replay
            val createdAttempt =
                repo
                    .fileTrackerIssue(
                        filing =
                            ReportedIssueTrackerFilingRecord(
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                filingRef = "f-live-1",
                                siloIssueId = "silo-ext-live-1",
                                state = ReportedIssueTrackerFilingState.FILED,
                                createdAtMs = 7_000L,
                            ),
                        candidateIssue =
                            ReportedIssueCacheRecord(
                                id = "ri-v93-live-1",
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                externalIssueId = "silo-ext-live-1",
                                status = CanonicalIssueStatus.OPEN,
                                category = CanonicalIssueCategory.AUDIO,
                                mediaType = CanonicalMediaType.MOVIE,
                                title = "Dune Part Two",
                                tmdbId = 693134L,
                                resolutionNote = "Initial note",
                                reportedAtMs = 7_000L,
                                updatedAtMs = 7_000L,
                                firstSeenAtMs = 7_000L,
                                syncedAtMs = 7_000L,
                                filingRef = "f-live-1",
                                trackerManaged = true,
                            ),
                    ).shouldBeRight()
            (createdAttempt is TrackerFilingAttemptResult.Created) shouldBe true
            val replayAttempt =
                repo
                    .fileTrackerIssue(
                        filing =
                            ReportedIssueTrackerFilingRecord(
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                filingRef = "f-live-1",
                                siloIssueId = "silo-ext-live-1",
                                state = ReportedIssueTrackerFilingState.FILED,
                                createdAtMs = 8_000L,
                            ),
                        candidateIssue = (createdAttempt as TrackerFilingAttemptResult.Created).issue.copy(id = "ri-v93-dup"),
                    ).shouldBeRight()
            (replayAttempt is TrackerFilingAttemptResult.Existing) shouldBe true
            (replayAttempt as TrackerFilingAttemptResult.Existing).issue.id shouldBe "ri-v93-live-1"

            // 3. pruneNotInForSource never deletes tracker_managed rows
            repo.pruneNotInForSource("silo", serverId, emptySet()).shouldBeRight() shouldBe 0
            repo.findById("ri-v93-live-1").shouldBeRight().shouldNotBeNull()

            // 4. Advance generation to 4 and verify stale REST upsertBatch preserves trackerManaged, filingRef, and gen 4
            val gen4Result =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = "ri-v93-live-1",
                        status = CanonicalIssueStatus.RESOLVED,
                        generation = 4L,
                        updatedAtMs = 20_000L,
                        resolvedAtMs = 20_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            val gen4 = gen4Result.record
            gen4Result.applied shouldBe true
            gen4.statusGeneration shouldBe 4L
            gen4.detail.activity.any { it.kind == "status_change" && it.statusTo == "resolved" } shouldBe true

            // Equal gen 4 is ignored
            val equalGen =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = "ri-v93-live-1",
                        status = CanonicalIssueStatus.OPEN,
                        generation = 4L,
                        updatedAtMs = 21_000L,
                        resolvedAtMs = null,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            equalGen.applied shouldBe false
            equalGen.record.status shouldBe CanonicalIssueStatus.RESOLVED

            // Stale REST snapshot (both gen 0 and equal gen 4) cannot wipe trackerManaged, filingRef, or tracker status
            repo
                .upsertBatch(
                    listOf(
                        gen4.copy(
                            status = CanonicalIssueStatus.OPEN,
                            statusGeneration = 4L,
                            filingRef = null,
                            trackerManaged = false,
                            updatedAtMs = 15_000L,
                            resolvedAtMs = null,
                            resolutionNote = null,
                        ),
                    ),
                ).shouldBeRight()
            val afterStaleBatch = repo.findById("ri-v93-live-1").shouldBeRight().shouldNotBeNull()
            afterStaleBatch.trackerManaged shouldBe true
            afterStaleBatch.filingRef shouldBe "f-live-1"
            afterStaleBatch.statusGeneration shouldBe 4L
            afterStaleBatch.status shouldBe CanonicalIssueStatus.RESOLVED
            afterStaleBatch.resolutionNote shouldBe "Initial note"
            afterStaleBatch.updatedAtMs shouldBe 20_000L

            // Reopen via gen 5 clears resolutionNote
            val gen5 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = "ri-v93-live-1",
                        status = CanonicalIssueStatus.OPEN,
                        generation = 5L,
                        updatedAtMs = 25_000L,
                        resolvedAtMs = null,
                    ).shouldBeRight()
                    .shouldNotBeNull()
                    .record
            gen5.status shouldBe CanonicalIssueStatus.OPEN
            gen5.resolutionNote.shouldBeNull()

            // 5. findOpenIssuesForMedia returns tracker-managed issue via trackerOnlySources and hydrates V92 columns
            val mediaOpen =
                repo
                    .findOpenIssuesForMedia(
                        ReportedIssueMediaLookupInput(
                            mediaType = CanonicalMediaType.MOVIE,
                            itemRatingKey = "movie-dune",
                            liveTmdbId = 693134L,
                            activeSources = emptySet(),
                            trackerOnlySources = setOf("silo" to serverId),
                        ),
                    ).shouldBeRight()
            mediaOpen shouldHaveSize 1
            mediaOpen.single().trackerManaged shouldBe true
            mediaOpen.single().filingRef shouldBe "f-live-1"
            mediaOpen.single().statusGeneration shouldBe 5L

            // 6. insertOrGetTrackerMessage handles duplicate silo_message_id atomically and permits multiple NULLs
            val (msg1, inserted1) =
                repo
                    .insertOrGetTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "m-dedup-1",
                            issueId = "ri-v93-live-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.INBOUND,
                            siloMessageId = "silo-dup-1",
                            authorRole = "reporter",
                            authorLabel = "Viewer",
                            body = "First",
                            createdAtMs = 30_000L,
                        ),
                    ).shouldBeRight()
            inserted1 shouldBe true
            val (msg1Dup, inserted1Dup) =
                repo
                    .insertOrGetTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "m-dedup-2",
                            issueId = "ri-v93-live-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.INBOUND,
                            siloMessageId = "silo-dup-1",
                            authorRole = "reporter",
                            authorLabel = "Viewer",
                            body = "First",
                            createdAtMs = 30_000L,
                        ),
                    ).shouldBeRight()
            inserted1Dup shouldBe false
            msg1Dup.externalMessageId shouldBe msg1.externalMessageId

            val (nullMsg1, nullIns1) =
                repo
                    .insertOrGetTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "m-null-1",
                            issueId = "ri-v93-live-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                            siloMessageId = null,
                            authorRole = "admin",
                            authorLabel = "Admin",
                            body = "Out 1",
                            createdAtMs = 31_000L,
                        ),
                    ).shouldBeRight()
            val (nullMsg2, nullIns2) =
                repo
                    .insertOrGetTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = "m-null-2",
                            issueId = "ri-v93-live-1",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                            siloMessageId = null,
                            authorRole = "admin",
                            authorLabel = "Admin",
                            body = "Out 2",
                            createdAtMs = 32_000L,
                        ),
                    ).shouldBeRight()
            nullIns1 shouldBe true
            nullIns2 shouldBe true
            (nullMsg2.cursorId > nullMsg1.cursorId) shouldBe true
            repo.getMaxTrackerMessageCursorId("ri-v93-live-1").shouldBeRight() shouldBe nullMsg2.cursorId
            repo.getMaxTrackerMessageCursorId("ri-v93-other-issue").shouldBeRight().shouldBeNull()

            // 7. touchIssueUpdatedAt bumps updatedAtMs without clobbering status or generation
            repo.touchIssueUpdatedAt("ri-v93-live-1", updatedAtMs = 40_000L, syncedAtMs = 40_000L).shouldBeRight() shouldBe true
            val touched = repo.findById("ri-v93-live-1").shouldBeRight().shouldNotBeNull()
            touched.updatedAtMs shouldBe 40_000L
            touched.statusGeneration shouldBe 5L

            // 8. Deleting server cascades tracker filings
            serverRepo.delete(serverId).shouldBeRight()
            repo.findTrackerFiling("silo", serverId, "f-live-1").shouldBeRight().shouldBeNull()
        }

        test("V92/V93 admin atomic decisions, DISMISSED preservation, FK error handling, filing_ref uniqueness, and deleted-issue fence") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedReportedIssueRepository(handle)

            val serverId = "ri-v93-pass2-srv"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo Pass2",
                        serverType = "SILO",
                        machineId = "ri-v93-pass2-mach",
                        baseUrl = "http://silo-v93-p2.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            // Seed one non-tracker issue and one tracker-managed issue (gen=0)
            val restOnly =
                repo
                    .upsertOne(
                        ReportedIssueCacheRecord(
                            id = "ri-p2-rest",
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            externalIssueId = "ext-p2-rest",
                            status = CanonicalIssueStatus.OPEN,
                            category = CanonicalIssueCategory.AUDIO,
                            mediaType = CanonicalMediaType.MOVIE,
                            title = "REST Movie",
                            reportedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            firstSeenAtMs = 1_000L,
                            syncedAtMs = 1_000L,
                            trackerManaged = false,
                        ),
                    ).shouldBeRight()
            val filed =
                repo
                    .fileTrackerIssue(
                        filing =
                            ReportedIssueTrackerFilingRecord(
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                filingRef = "f-p2-1",
                                siloIssueId = "ext-p2-tracked",
                                state = ReportedIssueTrackerFilingState.FILED,
                                createdAtMs = 2_000L,
                            ),
                        candidateIssue =
                            ReportedIssueCacheRecord(
                                id = "ri-p2-tracked",
                                sourceType = "silo",
                                sourceInstanceId = serverId,
                                serverId = serverId,
                                externalIssueId = "ext-p2-tracked",
                                status = CanonicalIssueStatus.OPEN,
                                category = CanonicalIssueCategory.VIDEO,
                                mediaType = CanonicalMediaType.MOVIE,
                                title = "Tracked Movie",
                                reportedAtMs = 2_000L,
                                updatedAtMs = 2_000L,
                                firstSeenAtMs = 2_000L,
                                syncedAtMs = 2_000L,
                                filingRef = "f-p2-1",
                                statusGeneration = 0L,
                                trackerManaged = true,
                            ),
                    ).shouldBeRight()
            filed.shouldBeInstanceOf<TrackerFilingAttemptResult.Created>()

            // Non-tracker and missing issues rejected atomically
            repo
                .applyAdminTrackerStatusDecision(
                    issueId = "missing-id",
                    nextStatus = CanonicalIssueStatus.DISMISSED,
                    resolutionNote = null,
                    authorLabel = "Admin",
                    activityId = "act-dismiss-missing",
                    nowMs = 5_000L,
                ).shouldBeRight() shouldBe AdminTrackerStatusDecisionOutcome.NotFound
            repo
                .applyAdminTrackerStatusDecision(
                    issueId = restOnly.id,
                    nextStatus = CanonicalIssueStatus.DISMISSED,
                    resolutionNote = null,
                    authorLabel = "Admin",
                    activityId = "act-dismiss-rest",
                    nowMs = 5_000L,
                ).shouldBeRight() shouldBe AdminTrackerStatusDecisionOutcome.NotTrackerManaged

            // Admin dismisses gen=0 tracker issue
            val dismissedOutcome =
                repo
                    .applyAdminTrackerStatusDecision(
                        issueId = "ri-p2-tracked",
                        nextStatus = CanonicalIssueStatus.DISMISSED,
                        resolutionNote = "Duplicate report",
                        authorLabel = "Admin",
                        activityId = "act-dismiss-1",
                        nowMs = 5_000L,
                    ).shouldBeRight()
                    .shouldBeInstanceOf<AdminTrackerStatusDecisionOutcome.Applied>()
            dismissedOutcome.previousStatus shouldBe CanonicalIssueStatus.OPEN
            dismissedOutcome.record.status shouldBe CanonicalIssueStatus.DISMISSED
            dismissedOutcome.record.resolutionNote shouldBe "Duplicate report"
            dismissedOutcome.record.resolvedAtMs shouldBe 5_000L

            // Duplicate dismiss is rejected as InvalidTransition
            repo
                .applyAdminTrackerStatusDecision(
                    issueId = "ri-p2-tracked",
                    nextStatus = CanonicalIssueStatus.DISMISSED,
                    resolutionNote = null,
                    authorLabel = "Admin",
                    activityId = "act-dismiss-2",
                    nowMs = 6_000L,
                ).shouldBeRight()
                .shouldBeInstanceOf<AdminTrackerStatusDecisionOutcome.InvalidTransition>()
                .currentStatus shouldBe CanonicalIssueStatus.DISMISSED

            // REST sync with equal statusGeneration=0 preserves DISMISSED status & note
            repo
                .upsertBatch(
                    listOf(
                        dismissedOutcome.record.copy(
                            status = CanonicalIssueStatus.OPEN,
                            resolutionNote = null,
                            resolvedAtMs = null,
                            statusGeneration = 0L,
                            trackerManaged = false,
                        ),
                    ),
                ).shouldBeRight()
            val afterRestSync = repo.findById("ri-p2-tracked").shouldBeRight().shouldNotBeNull()
            afterRestSync.status shouldBe CanonicalIssueStatus.DISMISSED
            afterRestSync.resolutionNote shouldBe "Duplicate report"
            afterRestSync.resolvedAtMs shouldBe 5_000L

            // Incoming gen=0 is blocked after local admin mutation
            val blockedGen0 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = "ri-p2-tracked",
                        status = CanonicalIssueStatus.OPEN,
                        generation = 0L,
                        updatedAtMs = 7_000L,
                        resolvedAtMs = null,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            blockedGen0.applied shouldBe false
            blockedGen0.record.status shouldBe CanonicalIssueStatus.DISMISSED

            // Incoming gen=1 "resolved" echo preserves DISMISSED and original resolvedAtMs (5_000L)
            val echoGen1 =
                repo
                    .applyTrackerStatusGeneration(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        issueId = "ri-p2-tracked",
                        status = CanonicalIssueStatus.RESOLVED,
                        generation = 1L,
                        updatedAtMs = 9_000L,
                        resolvedAtMs = 9_000L,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            echoGen1.applied shouldBe true
            echoGen1.record.status shouldBe CanonicalIssueStatus.DISMISSED
            echoGen1.record.resolvedAtMs shouldBe 5_000L
            echoGen1.record.statusGeneration shouldBe 1L

            // insertOrGetTrackerMessage with invalid issue FK surfaces Either.Left(PersistenceError) (not NoSuchElementException)
            repo
                .insertOrGetTrackerMessage(
                    ReportedIssueTrackerMessageRecord(
                        externalMessageId = "m-fk-bad",
                        issueId = "non-existent-issue-id",
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        direction = ReportedIssueTrackerMessageDirection.INBOUND,
                        siloMessageId = "silo-fk-bad",
                        authorRole = "reporter",
                        body = "Should fail FK cleanly",
                        createdAtMs = 10_000L,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.PersistenceError>()

            // V93 partial unique index permits multiple NULL filing_refs and rejects duplicate non-null filing_ref
            repo
                .upsertOne(
                    restOnly.copy(
                        id = "ri-p2-null-ref-2",
                        externalIssueId = "ext-p2-null-2",
                        filingRef = null,
                    ),
                ).shouldBeRight()
            repo
                .upsertOne(
                    restOnly.copy(
                        id = "ri-p2-dup-ref",
                        externalIssueId = "ext-p2-dup-ref",
                        filingRef = "f-p2-1",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.PersistenceError>()

            // Deleting tracked issue + calling settleOrFindTrackerFiling transitions FILED -> SETTLED
            repo.deleteById("ri-p2-tracked").shouldBeRight() shouldBe true
            val settledAfterDelete =
                repo
                    .settleOrFindTrackerFiling("silo", serverId, serverId, "f-p2-1", "ext-p2-tracked", 12_000L)
                    .shouldBeRight()
                    .shouldBeInstanceOf<TrackerFindAttemptResult.NotFound>()
            settledAfterDelete.filing.state shouldBe ReportedIssueTrackerFilingState.SETTLED
            settledAfterDelete.filing.settledAtMs shouldBe 12_000L

            // deleteBySourceType cleans up tracker filings too
            repo.deleteBySourceType("silo").shouldBeRight()
            repo.findTrackerFiling("silo", serverId, "f-p2-1").shouldBeRight().shouldBeNull()

            serverRepo.delete(serverId).shouldBeRight()
        }

        test("findMirrorCandidates scopes across TV family, case-insensitive imdbId, and mirror external IDs") {
            val handle = handleProvider()
            val repo = ExposedReportedIssueRepository(handle)

            val showIssue =
                ReportedIssueCacheRecord(
                    id = "ri-cand-show",
                    sourceType = "silo",
                    sourceInstanceId = "srv-cand-ri",
                    externalIssueId = "silo-iss-1",
                    status = CanonicalIssueStatus.OPEN,
                    category = CanonicalIssueCategory.AUDIO,
                    mediaType = CanonicalMediaType.EPISODE,
                    title = "Andor",
                    seasonNumber = 1,
                    episodeNumber = 1,
                    imdbId = "TT9253284",
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "99",
                    reportedAtMs = 5_000L,
                    updatedAtMs = 5_000L,
                    firstSeenAtMs = 5_000L,
                    syncedAtMs = 5_000L,
                )
            val seerrMirror =
                showIssue.copy(
                    id = "ri-cand-seerr",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-ri",
                    externalIssueId = "99",
                    mediaType = CanonicalMediaType.SHOW,
                    imdbId = "tt9253284",
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                    reportedAtMs = 4_900L,
                )
            val urlMirrorOnly =
                showIssue.copy(
                    id = "ri-cand-url",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-ri-2",
                    externalIssueId = "100",
                    mediaType = CanonicalMediaType.SHOW,
                    imdbId = null,
                    mirroredProviderHint = "silo",
                    mirroredExternalId = "silo-iss-1",
                    reportedAtMs = 4_800L,
                )
            val unrelatedMovie =
                showIssue.copy(
                    id = "ri-cand-movie",
                    externalIssueId = "silo-iss-2",
                    mediaType = CanonicalMediaType.MOVIE,
                    imdbId = "tt0000001",
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                )
            repo.upsertBatch(listOf(showIssue, seerrMirror, urlMirrorOnly, unrelatedMovie)).shouldBeRight() shouldBe 4

            val candidates = repo.findMirrorCandidates(showIssue).shouldBeRight().map { it.id }
            candidates shouldContainExactly listOf("ri-cand-show", "ri-cand-seerr", "ri-cand-url")

            // Querying by partner B (imdbId) expands through showIssue to also pull URL-only partner C
            repo.findMirrorCandidates(seerrMirror).shouldBeRight().map { it.id } shouldContainExactly
                listOf("ri-cand-show", "ri-cand-seerr", "ri-cand-url")

            repo.deleteBySourceType("silo").shouldBeRight()
            repo.deleteBySourceType("seerr").shouldBeRight()
        }
    }
