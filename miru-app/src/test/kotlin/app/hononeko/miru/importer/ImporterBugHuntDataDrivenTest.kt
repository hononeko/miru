package app.hononeko.miru.importer

import app.hononeko.miru.runtime.AdminImportRuntime
import app.hononeko.miru.ImportCli
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.importer.core.HistoryBatchImportSink
import app.hononeko.miru.importer.reconcile.ReconcilePreviewSnapshot
import app.hononeko.miru.importer.reconcile.StoredDuplicateCluster
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.runtime.resolveEffectiveImportRuntime
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CancellationException
import java.net.InetAddress
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.jellyfin.JellyfinBaseItemDto
import app.hononeko.miru.adapter.jellyfin.JellyfinMapper
import app.hononeko.miru.adapter.jellyfin.JellyfinUserItemDataDto
import app.hononeko.miru.adapter.plex.PlexHistoryContainer
import app.hononeko.miru.adapter.plex.PlexHistoryMetadataDto
import app.hononeko.miru.adapter.plex.PlexMapper
import app.hononeko.miru.adapter.silo.SiloAdminPlaybackHistoryEntryDto
import app.hononeko.miru.adapter.silo.SiloConfig
import app.hononeko.miru.adapter.silo.SiloMapper
import app.hononeko.miru.adapter.silo.SiloMediaServerAdapter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.adminImportRoutes
import app.hononeko.miru.importer.cli.ServerHistoryCli
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.SemanticDeduplicator
import app.hononeko.miru.importer.core.SemanticPlayWindow
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.ReconcilePreviewSummaryDto
import app.hononeko.miru.importer.port.ServerHistoryImportProgress
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
import app.hononeko.miru.importer.port.TautulliDirectImporter
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TautulliImportProgress
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.importer.port.TracearrServerMappingRequest
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationService
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImporterService
import app.hononeko.miru.importer.server.ServerHistoryImportOptions
import app.hononeko.miru.importer.server.toCanonicalPlay
import app.hononeko.miru.importer.tracearr.TracearrDataSource
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrImportOptions
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrInspectSnapshot
import app.hononeko.miru.importer.tracearr.TracearrPublicApiClient
import app.hononeko.miru.importer.tracearr.TracearrSourceHistoryRow
import app.hononeko.miru.importer.tracearr.TracearrSourceServer
import app.hononeko.miru.importer.tracearr.TracearrSourceUserIdentity
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.datatest.withTests
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private const val BASE_TS_MS = 1_750_000_000_000L
private const val ONE_SEC_MS = 1_000L
private const val ONE_MIN_MS = 60_000L

private data class MinDurationCase(
    val label: String,
    val mediaType: String,
    val watchedDurationSec: Int,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val reportedWatched: Boolean?,
    val hasMeasuredDuration: Boolean,
    val minPlayDurationSec: Int,
    val expectedImported: Int,
    val expectedSkippedShort: Int,
)

private data class ConcurrentTwoUserCase(
    val label: String,
    val linkAlice: Boolean,
    val linkBob: Boolean,
    val expectedTotalPlays: Long,
    val expectedDuplicateClusters: Int,
)

private data class UnmappableMediaCase(
    val label: String,
    val first: CanonicalImportMedia,
    val second: CanonicalImportMedia,
    val expectedImported: Int,
    val expectedSemanticSkipped: Int,
)

private data class WindowSymmetryCase(
    val label: String,
    val a: SemanticPlayWindow,
    val b: SemanticPlayWindow,
    val isTrack: Boolean,
    val expectedMatch: Boolean,
)

private data class SiloDurationMappingCase(
    val label: String,
    val dto: SiloAdminPlaybackHistoryEntryDto,
    val expectedHasMeasured: Boolean,
    val expectedWatchedSec: Int?,
    val expectedHydratedWatchedSec: Int,
)

private suspend fun withBugHuntDb(block: suspend (DatabaseHandle) -> Unit) {
    val dir = withContext(Dispatchers.IO) { Files.createTempDirectory("miru-bughunt-test-") }
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    try {
        block(handle)
    } finally {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private suspend fun seedServerAndUsers(
    handle: DatabaseHandle,
    serverId: String,
    slug: String,
    serverType: String,
    users: List<Pair<String, String>>,
) {
    ExposedMediaServerRepository(handle)
        .upsert(
            MediaServerRecord(
                id = serverId,
                slug = slug,
                name = slug,
                serverType = serverType,
                machineId = "mach-$serverId",
                baseUrl = "http://$slug.local:8080",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    val userRepo = ExposedUserRepository(handle)
    for ((id, ext) in users) {
        userRepo
            .upsert(
                UserRecord(
                    id = id,
                    serverId = serverId,
                    externalUserId = ext,
                    username = ext,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
}

class ImporterBugHuntDataDrivenTest :
    FunSpec({
        context("Data-driven minPlayDurationSeconds & hasMeasuredDuration matrix") {
            withTests(
                nameFn = { it.label },
                listOf(
                    MinDurationCase(
                        label = "measured movie 119s unwatched is skipped under 120s minimum",
                        mediaType = "movie",
                        watchedDurationSec = 119,
                        durationMs = 7_200_000L,
                        viewOffsetMs = 119_000L,
                        reportedWatched = false,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 0,
                        expectedSkippedShort = 1,
                    ),
                    MinDurationCase(
                        label = "measured movie 119s marked watched is STILL skipped under 120s minimum",
                        mediaType = "movie",
                        watchedDurationSec = 119,
                        durationMs = 7_200_000L,
                        viewOffsetMs = 119_000L,
                        reportedWatched = true,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 0,
                        expectedSkippedShort = 1,
                    ),
                    MinDurationCase(
                        label = "measured movie at exact 120s boundary is imported",
                        mediaType = "movie",
                        watchedDurationSec = 120,
                        durationMs = 7_200_000L,
                        viewOffsetMs = 120_000L,
                        reportedWatched = false,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 1,
                        expectedSkippedShort = 0,
                    ),
                    MinDurationCase(
                        label = "measured 119s movie with minPlayDurationSeconds=0 override is imported",
                        mediaType = "movie",
                        watchedDurationSec = 119,
                        durationMs = 7_200_000L,
                        viewOffsetMs = 119_000L,
                        reportedWatched = false,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 0,
                        expectedImported = 1,
                        expectedSkippedShort = 0,
                    ),
                    MinDurationCase(
                        label = "unmeasured point-in-time manual mark (0s) bypasses minPlayDurationSeconds",
                        mediaType = "movie",
                        watchedDurationSec = 0,
                        durationMs = 0L,
                        viewOffsetMs = 0L,
                        reportedWatched = true,
                        hasMeasuredDuration = false,
                        minPlayDurationSec = 120,
                        expectedImported = 1,
                        expectedSkippedShort = 0,
                    ),
                    MinDurationCase(
                        label = "measured completed track at 9s is skipped under 10s completed track floor",
                        mediaType = "track",
                        watchedDurationSec = 9,
                        durationMs = 9_000L,
                        viewOffsetMs = 9_000L,
                        reportedWatched = true,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 0,
                        expectedSkippedShort = 1,
                    ),
                    MinDurationCase(
                        label = "measured completed track at 10s passes track exemption",
                        mediaType = "track",
                        watchedDurationSec = 10,
                        durationMs = 10_000L,
                        viewOffsetMs = 10_000L,
                        reportedWatched = true,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 1,
                        expectedSkippedShort = 0,
                    ),
                    MinDurationCase(
                        label = "measured incomplete track at 29s is skipped under 30s track floor",
                        mediaType = "track",
                        watchedDurationSec = 29,
                        durationMs = 240_000L,
                        viewOffsetMs = 29_000L,
                        reportedWatched = false,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 0,
                        expectedSkippedShort = 1,
                    ),
                    MinDurationCase(
                        label = "measured incomplete track at 30s passes track exemption",
                        mediaType = "track",
                        watchedDurationSec = 30,
                        durationMs = 240_000L,
                        viewOffsetMs = 30_000L,
                        reportedWatched = false,
                        hasMeasuredDuration = true,
                        minPlayDurationSec = 120,
                        expectedImported = 1,
                        expectedSkippedShort = 0,
                    ),
                ),
            ) { tc ->
                withBugHuntDb { handle ->
                    seedServerAndUsers(handle, "srv-1", "silo-1", "silo", listOf("u-1" to "ext-1"))
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                            historyReadRepository = ExposedHistoryReadRepository(handle),
                            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                        )
                    val manifest = CanonicalImportRecord.Manifest(source = "silo-native", exportedAtMs = BASE_TS_MS + ONE_MIN_MS)
                    val play =
                        CanonicalImportRecord.Play(
                            sourcePlayId = "p-1",
                            userExternalId = "ext-1",
                            userName = "alice",
                            media =
                                CanonicalImportMedia(
                                    ratingKey = "rk-1",
                                    mediaType = tc.mediaType,
                                    title = "Sample Item",
                                    durationMs = tc.durationMs,
                                ),
                            viewOffsetMs = tc.viewOffsetMs,
                            watchedDurationSec = tc.watchedDurationSec,
                            reportedWatched = tc.reportedWatched,
                            hasMeasuredDuration = tc.hasMeasuredDuration,
                            startedAtMs = BASE_TS_MS,
                            stoppedAtMs = BASE_TS_MS + tc.watchedDurationSec * ONE_SEC_MS,
                        )
                    val res =
                        port
                            .importRecords(
                                records = sequenceOf(manifest, play),
                                options =
                                    CanonicalImportOptions(
                                        serverId = "srv-1",
                                        minPlayDurationSeconds = tc.minPlayDurationSec,
                                    ),
                            ).shouldBeRight()
                    res.playsImported shouldBe tc.expectedImported
                    res.playsSkippedShort shouldBe tc.expectedSkippedShort
                }
            }
        }

        context("Data-driven 2 users playing the same media at the exact same time") {
            withTests(
                nameFn = { it.label },
                listOf(
                    ConcurrentTwoUserCase(
                        label = "both unlinked: simultaneous identical movie plays stay isolated on same server",
                        linkAlice = false,
                        linkBob = false,
                        expectedTotalPlays = 2L,
                        expectedDuplicateClusters = 0,
                    ),
                    ConcurrentTwoUserCase(
                        label = "Alice linked cross-server, Bob unlinked: Alice dedups cross-server without affecting Bob",
                        linkAlice = true,
                        linkBob = false,
                        expectedTotalPlays = 3L,
                        expectedDuplicateClusters = 0,
                    ),
                    ConcurrentTwoUserCase(
                        label = "both linked to distinct Miru accounts: each account keeps its own simultaneous play",
                        linkAlice = true,
                        linkBob = true,
                        expectedTotalPlays = 2L,
                        expectedDuplicateClusters = 0,
                    ),
                ),
            ) { tc ->
                withBugHuntDb { handle ->
                    seedServerAndUsers(
                        handle,
                        "srv-plex",
                        "plex",
                        "plex",
                        listOf("u-p-alice" to "alice", "u-p-bob" to "bob"),
                    )
                    seedServerAndUsers(
                        handle,
                        "srv-silo",
                        "silo",
                        "silo",
                        listOf("u-s-alice" to "alice", "u-s-bob" to "bob"),
                    )
                    val accounts = ExposedAuthAccountRepository(handle)
                    if (tc.linkAlice) {
                        accounts
                            .insert(
                                AuthAccountRecord(
                                    id = "acct-alice",
                                    username = "alice",
                                    usernameNormalized = "alice",
                                    passwordHash = "",
                                    role = "USER",
                                    createdAtMs = 1L,
                                    updatedAtMs = 1L,
                                ),
                            ).shouldBeRight()
                        accounts.replaceLinkedMediaUserIds("acct-alice", setOf("u-p-alice", "u-s-alice"), 1L).shouldBeRight()
                    }
                    if (tc.linkBob) {
                        accounts
                            .insert(
                                AuthAccountRecord(
                                    id = "acct-bob",
                                    username = "bob",
                                    usernameNormalized = "bob",
                                    passwordHash = "",
                                    role = "USER",
                                    createdAtMs = 1L,
                                    updatedAtMs = 1L,
                                ),
                            ).shouldBeRight()
                        accounts.replaceLinkedMediaUserIds("acct-bob", setOf("u-p-bob", "u-s-bob"), 1L).shouldBeRight()
                    }

                    val readRepo = ExposedHistoryReadRepository(handle)
                    val writeRepo = ExposedPlaybackWriteRepository(handle)
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = writeRepo,
                            authAccountRepository = accounts,
                            historyReadRepository = readRepo,
                        )
                    val movie =
                        CanonicalImportMedia(
                            ratingKey = "rk-shared",
                            mediaType = "movie",
                            title = "Parasite",
                            year = 2019,
                            durationMs = 132 * ONE_MIN_MS,
                            providerGuid = "tmdb://496243",
                        )
                    val plexManifest = CanonicalImportRecord.Manifest(source = "plex-native", exportedAtMs = BASE_TS_MS)
                    port
                        .importRecords(
                            records =
                                sequenceOf(
                                    plexManifest,
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "p-alice",
                                        userExternalId = "alice",
                                        media = movie,
                                        startedAtMs = BASE_TS_MS,
                                        stoppedAtMs = BASE_TS_MS + 132 * ONE_MIN_MS,
                                        watchedDurationSec = 7920,
                                    ),
                                    CanonicalImportRecord.Play(
                                        sourcePlayId = "p-bob",
                                        userExternalId = "bob",
                                        media = movie,
                                        startedAtMs = BASE_TS_MS,
                                        stoppedAtMs = BASE_TS_MS + 132 * ONE_MIN_MS,
                                        watchedDurationSec = 7920,
                                    ),
                                ),
                            options = CanonicalImportOptions(serverId = "srv-plex", deduplicateCrossServer = true),
                        ).shouldBeRight()
                        .playsImported shouldBe 2

                    if (tc.linkAlice || tc.linkBob) {
                        val siloManifest = CanonicalImportRecord.Manifest(source = "silo-native", exportedAtMs = BASE_TS_MS)
                        port
                            .importRecords(
                                records =
                                    sequenceOf(
                                        siloManifest,
                                        CanonicalImportRecord.Play(
                                            sourcePlayId = "s-alice",
                                            userExternalId = "alice",
                                            media = movie.copy(ratingKey = "silo-rk-shared"),
                                            startedAtMs = BASE_TS_MS + 2 * ONE_SEC_MS,
                                            stoppedAtMs = BASE_TS_MS + 132 * ONE_MIN_MS,
                                            watchedDurationSec = 7918,
                                        ),
                                        CanonicalImportRecord.Play(
                                            sourcePlayId = "s-bob",
                                            userExternalId = "bob",
                                            media = movie.copy(ratingKey = "silo-rk-shared"),
                                            startedAtMs = BASE_TS_MS + 2 * ONE_SEC_MS,
                                            stoppedAtMs = BASE_TS_MS + 132 * ONE_MIN_MS,
                                            watchedDurationSec = 7918,
                                        ),
                                    ),
                                options = CanonicalImportOptions(serverId = "srv-silo", deduplicateCrossServer = true),
                            ).shouldBeRight()
                    }

                    readRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe tc.expectedTotalPlays

                    val reconcile =
                        DuplicateReconciliationService(
                            historyReadRepository = readRepo,
                            playbackWriteRepository = writeRepo,
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            authAccountRepository = accounts,
                        )
                    val snap =
                        reconcile
                            .scanDuplicates("prev-2u", StartReconcilePreviewRequest(includeSameServer = true))
                            .shouldBeRight()
                    snap.summary.duplicateClusterCount shouldBe tc.expectedDuplicateClusters
                }
            }
        }

        context("Data-driven unmappable / deleted media (no IMDB/TMDB/TVDB GUIDs) matrix") {
            withTests(
                nameFn = { it.label },
                listOf(
                    UnmappableMediaCase(
                        label = "guidless indie movie with same title+year deduplicates via normalized title fallback",
                        first = CanonicalImportMedia("plex-deleted:1", "movie", "Café Unlisted", year = 2014, durationMs = 5_400_000L),
                        second = CanonicalImportMedia("silo-99", "movie", "Cafe Unlisted", year = 2014, durationMs = 5_400_000L),
                        expectedImported = 1,
                        expectedSemanticSkipped = 1,
                    ),
                    UnmappableMediaCase(
                        label = "guidless movies with same title but different years stay distinct",
                        first = CanonicalImportMedia("p-1", "movie", "Suspiria", year = 1977, durationMs = 5_400_000L),
                        second = CanonicalImportMedia("p-2", "movie", "Suspiria", year = 2018, durationMs = 5_400_000L),
                        expectedImported = 2,
                        expectedSemanticSkipped = 0,
                    ),
                    UnmappableMediaCase(
                        label = "guidless Season 0 special deduplicates against matching Season 0 special",
                        first =
                            CanonicalImportMedia(
                                ratingKey = "ep-sp-1",
                                mediaType = "episode",
                                title = "OVA Special",
                                grandparentTitle = "Obscure Anime",
                                parentIndex = 0,
                                mediaIndex = 1,
                                durationMs = 1_500_000L,
                            ),
                        second =
                            CanonicalImportMedia(
                                ratingKey = "ep-sp-2",
                                mediaType = "episode",
                                title = "OVA Special",
                                grandparentTitle = "Obscure Anime",
                                parentIndex = 0,
                                mediaIndex = 1,
                                durationMs = 1_500_000L,
                            ),
                        expectedImported = 1,
                        expectedSemanticSkipped = 1,
                    ),
                    UnmappableMediaCase(
                        label = "same episode title Pilot across S01E01 and S02E01 does NOT collide",
                        first =
                            CanonicalImportMedia(
                                ratingKey = "ep-101",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "Anthology Show",
                                parentIndex = 1,
                                mediaIndex = 1,
                                durationMs = 2_400_000L,
                            ),
                        second =
                            CanonicalImportMedia(
                                ratingKey = "ep-201",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "Anthology Show",
                                parentIndex = 2,
                                mediaIndex = 1,
                                durationMs = 2_400_000L,
                            ),
                        expectedImported = 2,
                        expectedSemanticSkipped = 0,
                    ),
                    UnmappableMediaCase(
                        label = "guidless episode with indices deduplicates against guidless episode without indices by title",
                        first =
                            CanonicalImportMedia(
                                ratingKey = "ep-idx",
                                mediaType = "episode",
                                title = "The Unmapped Episode",
                                grandparentTitle = "Deleted Show",
                                parentIndex = 1,
                                mediaIndex = 4,
                                durationMs = 2_400_000L,
                            ),
                        second =
                            CanonicalImportMedia(
                                ratingKey = "ep-noidx",
                                mediaType = "episode",
                                title = "The Unmapped Episode",
                                grandparentTitle = "Deleted Show",
                                parentIndex = null,
                                mediaIndex = null,
                                durationMs = 2_400_000L,
                            ),
                        expectedImported = 1,
                        expectedSemanticSkipped = 1,
                    ),
                ),
            ) { tc ->
                withBugHuntDb { handle ->
                    seedServerAndUsers(handle, "srv-1", "plex-1", "plex", listOf("u-1" to "ext-1"))
                    val port =
                        MiruCanonicalHistoryImportPort(
                            mediaServerRepository = ExposedMediaServerRepository(handle),
                            userRepository = ExposedUserRepository(handle),
                            playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                            historyReadRepository = ExposedHistoryReadRepository(handle),
                        )
                    val manifest = CanonicalImportRecord.Manifest(source = "plex-native", exportedAtMs = BASE_TS_MS)
                    val p1 =
                        CanonicalImportRecord.Play(
                            sourcePlayId = "id-1",
                            userExternalId = "ext-1",
                            media = tc.first,
                            startedAtMs = BASE_TS_MS,
                            stoppedAtMs = BASE_TS_MS + tc.first.durationMs,
                            watchedDurationSec = (tc.first.durationMs / ONE_SEC_MS).toInt(),
                        )
                    val p2 =
                        CanonicalImportRecord.Play(
                            sourcePlayId = "id-2",
                            userExternalId = "ext-1",
                            media = tc.second,
                            startedAtMs = BASE_TS_MS + 10 * ONE_SEC_MS,
                            stoppedAtMs = BASE_TS_MS + tc.second.durationMs + 10 * ONE_SEC_MS,
                            watchedDurationSec = (tc.second.durationMs / ONE_SEC_MS).toInt(),
                        )
                    val dry =
                        port
                            .importRecords(
                                sequenceOf(manifest, p1, p2),
                                CanonicalImportOptions(serverId = "srv-1", dryRun = true, batchSize = 1, deduplicateCrossServer = true),
                            ).shouldBeRight()
                    dry.playsImported shouldBe tc.expectedImported
                    dry.playsSkippedSemanticDuplicate shouldBe tc.expectedSemanticSkipped

                    val real =
                        port
                            .importRecords(
                                sequenceOf(manifest, p1, p2),
                                CanonicalImportOptions(serverId = "srv-1", dryRun = false, batchSize = 1, deduplicateCrossServer = true),
                            ).shouldBeRight()
                    real.playsImported shouldBe tc.expectedImported
                    real.playsSkippedSemanticDuplicate shouldBe tc.expectedSemanticSkipped
                }
            }
        }

        context("Data-driven SiloMapper measured vs unmeasured & pausedSeconds + Play->Unwatched->119s->Watched") {
            val cachedMovie =
                MediaItemHistoryHydrationRecord(
                    ratingKey = "mov-1",
                    sectionKey = "lib-1",
                    durationMs = 5_400_000L,
                    year = 2024,
                    parentIndex = null,
                    mediaIndex = null,
                    thumbPath = null,
                    providerGuid = "tmdb://1234",
                )
            withTests(
                nameFn = { it.label },
                listOf(
                    SiloDurationMappingCase(
                        label = "measured 119s play marked completed stays hasMeasuredDuration=true (filtered by 120s floor)",
                        dto =
                            SiloAdminPlaybackHistoryEntryDto(
                                sessionId = "s-119",
                                userId = "u1",
                                username = "alice",
                                mediaItemId = "mov-1",
                                mediaTitle = "Test Movie",
                                mediaType = "movie",
                                startedAt = "2025-07-01T20:00:00Z",
                                endedAt = "2025-07-01T20:01:59Z",
                                playedSeconds = 119.0,
                                completed = true,
                                measured = true,
                            ),
                        expectedHasMeasured = true,
                        expectedWatchedSec = 119,
                        expectedHydratedWatchedSec = 119,
                    ),
                    SiloDurationMappingCase(
                        label = "unmeasured single-timestamp manual mark has hasMeasuredDuration=false and hydrates runtime from cache",
                        dto =
                            SiloAdminPlaybackHistoryEntryDto(
                                sessionId = "s-mark",
                                userId = "u1",
                                username = "alice",
                                mediaItemId = "mov-1",
                                mediaTitle = "Test Movie",
                                mediaType = "movie",
                                startedAt = null,
                                endedAt = "2025-07-01T22:00:00Z",
                                playedSeconds = 0.0,
                                completed = true,
                                measured = false,
                            ),
                        expectedHasMeasured = false,
                        expectedWatchedSec = null,
                        expectedHydratedWatchedSec = 5_400,
                    ),
                    SiloDurationMappingCase(
                        label = "unmeasured wall-clock span subtracts pausedSeconds and sets hasMeasuredDuration=false",
                        dto =
                            SiloAdminPlaybackHistoryEntryDto(
                                sessionId = "s-paused",
                                userId = "u1",
                                username = "alice",
                                mediaItemId = "mov-1",
                                mediaTitle = "Test Movie",
                                mediaType = "movie",
                                startedAt = "2025-07-01T20:00:00Z",
                                endedAt = "2025-07-01T21:00:00Z",
                                pausedSeconds = 1800.0,
                                completed = false,
                                measured = false,
                            ),
                        expectedHasMeasured = false,
                        expectedWatchedSec = 1800,
                        expectedHydratedWatchedSec = 1800,
                    ),
                ),
            ) { tc ->
                val mapped = SiloMapper.mapPlaybackHistoryEntry(tc.dto)!!
                mapped.hasMeasuredDuration shouldBe tc.expectedHasMeasured
                mapped.watchedDurationSec shouldBe tc.expectedWatchedSec
                val canonical = mapped.toCanonicalPlay(cachedMovie)
                canonical.hasMeasuredDuration shouldBe tc.expectedHasMeasured
                canonical.watchedDurationSec shouldBe tc.expectedHydratedWatchedSec
            }
        }

        test("Jellyfin missing RunTimeTicks hydrates full duration from media_items_cache and Plex mark-watched bypasses minDuration") {
            val jfUser = MediaUser(externalId = "aabbccdd11223344556677889900aabb", username = "alice", displayName = "Alice")
            val jfItem =
                JellyfinBaseItemDto(
                    id = "jf-mov-1",
                    name = "Hydrated Movie",
                    type = "Movie",
                    runTimeTicks = null,
                    userData = JellyfinUserItemDataDto(played = true, lastPlayedDate = "2025-07-01T22:00:00Z"),
                )
            val jfEntry =
                JellyfinMapper
                    .mapHistoryItems(
                        user = jfUser,
                        sectionKey = "sec-1",
                        items = listOf(jfItem),
                        sinceMs = null,
                    ).entries
                    .single()
            jfEntry.watchedDurationSec shouldBe null
            val hydratedJf =
                jfEntry.toCanonicalPlay(
                    MediaItemHistoryHydrationRecord(
                        ratingKey = "jf-mov-1",
                        sectionKey = "sec-1",
                        durationMs = 6_000_000L,
                        year = 2023,
                        parentIndex = null,
                        mediaIndex = null,
                        thumbPath = null,
                        providerGuid = "tmdb://555",
                    ),
                )
            hydratedJf.watchedDurationSec shouldBe 6_000
            hydratedJf.startedAtMs shouldBe hydratedJf.stoppedAtMs - 6_000_000L
            hydratedJf.viewOffsetMs shouldBe 6_000_000L
            hydratedJf.hasMeasuredDuration shouldBe false

            val plexEntry =
                PlexMapper
                    .mapHistoryPage(
                        container =
                            PlexHistoryContainer(
                                totalSize = 1,
                                metadata =
                                    listOf(
                                        PlexHistoryMetadataDto(
                                            historyKey = "/status/sessions/history/99",
                                            ratingKey = "rk-plex-mark",
                                            type = "movie",
                                            title = "Marked Watched",
                                            accountID = "100",
                                            viewedAt = 1_750_000_000L,
                                        ),
                                    ),
                            ),
                        offset = 0,
                        pageSize = 50,
                        sinceMs = null,
                        excludedSectionKeys = emptySet(),
                        devicesById = emptyMap(),
                        ownerUser = null,
                    ).items
                    .single()
            plexEntry.hasMeasuredDuration shouldBe false
            plexEntry.reportedWatched shouldBe true
        }

        context("Data-driven SemanticDeduplicator symmetry & short-play adjacency (B-24)") {
            val interval = SemanticPlayWindow(BASE_TS_MS + 10 * ONE_MIN_MS, BASE_TS_MS + 12 * ONE_MIN_MS)
            withTests(
                nameFn = { it.label },
                listOf(
                    WindowSymmetryCase(
                        label = "disjoint 40s short play ending 5s BEFORE 2m interval does NOT match",
                        a =
                            SemanticPlayWindow(
                                BASE_TS_MS + 9 * ONE_MIN_MS + 15 * ONE_SEC_MS,
                                BASE_TS_MS + 9 * ONE_MIN_MS + 55 * ONE_SEC_MS,
                            ),
                        b = interval,
                        isTrack = false,
                        expectedMatch = false,
                    ),
                    WindowSymmetryCase(
                        label = "disjoint 40s short play starting 5s AFTER 2m interval does NOT match",
                        a =
                            SemanticPlayWindow(
                                BASE_TS_MS + 12 * ONE_MIN_MS + 5 * ONE_SEC_MS,
                                BASE_TS_MS + 12 * ONE_MIN_MS + 45 * ONE_SEC_MS,
                            ),
                        b = interval,
                        isTrack = false,
                        expectedMatch = false,
                    ),
                    WindowSymmetryCase(
                        label = "overlapping 40s short play inside 2m interval matches symmetrically",
                        a = SemanticPlayWindow(BASE_TS_MS + 10 * ONE_MIN_MS + 20 * ONE_SEC_MS, BASE_TS_MS + 11 * ONE_MIN_MS),
                        b = interval,
                        isTrack = false,
                        expectedMatch = true,
                    ),
                    WindowSymmetryCase(
                        label = "back-to-back 3m music tracks separated by 1s stay distinct",
                        a = SemanticPlayWindow(BASE_TS_MS, BASE_TS_MS + 3 * ONE_MIN_MS),
                        b = SemanticPlayWindow(BASE_TS_MS + 3 * ONE_MIN_MS + ONE_SEC_MS, BASE_TS_MS + 6 * ONE_MIN_MS + ONE_SEC_MS),
                        isTrack = true,
                        expectedMatch = false,
                    ),
                ),
            ) { tc ->
                SemanticDeduplicator.isMatch(tc.a, tc.b, isTrack = tc.isTrack) shouldBe tc.expectedMatch
                SemanticDeduplicator.isMatch(tc.b, tc.a, isTrack = tc.isTrack) shouldBe tc.expectedMatch
            }
        }

        test("SiloMediaServerAdapter enforces pre-credential origin guard on API and artwork calls (B-01)") {
            val engine = MockEngine { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = "http://silo.local:8080", apiKey = "silo-secret-key"),
                    httpClient = HttpClient(engine),
                )
            // Absolute cross-origin artwork path must be blocked BEFORE sending credentials
            val artErr = adapter.fetchArtwork("http://evil.example/steal").shouldBeLeft()
            artErr.shouldBeInstanceOf<MiruError.ValidationError>()
            engine.requestHistory.shouldBeEmpty()
        }

        test("Jellyfin hyphenated --user UUID matches filter and progress counters stay aligned (B-08, B-25)") {
            withBugHuntDb { handle ->
                val compactId = "550e8400e29b41d4a716446655440000"
                val hyphenatedUpper = "550E8400-E29B-41D4-A716-446655440000"
                seedServerAndUsers(handle, "srv-jf", "jf-home", "jellyfin", listOf("u-jf-1" to compactId))

                val libraryRepo = ExposedLibraryRepository(handle)
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-jf", "sec-excl", "Excluded", "movie", 1, 0, 1, 0L, 0L, 1L, 1L))
                    .shouldBeRight()
                ExposedLibraryExclusionRepository(handle)
                    .replaceForServer("srv-jf", setOf("sec-excl"), 1L)
                    .shouldBeRight()

                val fakeAdapter = mockk<FullMediaServerAdapter>()
                every { fakeAdapter.capabilities } returns
                    MediaServerCapabilities(historyExportMode = HistoryExportMode.LAST_PLAYED_ONLY)
                every { fakeAdapter.historyExport } returns fakeAdapter
                coEvery { fakeAdapter.probePlaybackHistoryAvailability() } returns Either.Right(Unit)
                coEvery { fakeAdapter.fetchPlaybackHistory(any(), any(), any(), any(), any()) } returns
                    Either.Right(
                        MediaServerHistoryPage(
                            items =
                                listOf(
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "$compactId:rk-ok:1",
                                        userExternalId = compactId,
                                        userName = "alice",
                                        media =
                                            StreamMedia(
                                                "rk-ok",
                                                MediaType.MOVIE,
                                                "Valid Movie",
                                                librarySectionId = "sec-ok",
                                                durationMs = 5_400_000L,
                                            ),
                                        startedAtMs = BASE_TS_MS,
                                        stoppedAtMs = BASE_TS_MS + 5_400_000L,
                                        watchedDurationSec = 5_400,
                                        hasMeasuredDuration = false,
                                    ),
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "$compactId:rk-excl:2",
                                        userExternalId = compactId,
                                        userName = "alice",
                                        media =
                                            StreamMedia(
                                                "rk-excl",
                                                MediaType.MOVIE,
                                                "Excluded Short",
                                                librarySectionId = "sec-excl",
                                                durationMs = 5_400_000L,
                                            ),
                                        startedAtMs = BASE_TS_MS,
                                        stoppedAtMs = BASE_TS_MS + 30 * ONE_SEC_MS,
                                        watchedDurationSec = 30,
                                        hasMeasuredDuration = true,
                                    ),
                                ),
                            nextCursor = null,
                        ),
                    )

                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )
                val service =
                    MediaServerHistoryImporterService(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        adapterResolver =
                            object : ServerAdapterResolver {
                                override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                                    if (serverId == "srv-jf") fakeAdapter else null

                                override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                                    listOf("srv-jf" to fakeAdapter)
                            },
                        importPort = port,
                        userRepository = ExposedUserRepository(handle),
                        libraryRepository = libraryRepo,
                        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                    )

                val progressSnapshots = mutableListOf<ServerHistoryImportProgress>()
                val report =
                    service
                        .importServerHistory(
                            serverRef = "jf-home",
                            options = ServerHistoryImportOptions(userIds = setOf(hyphenatedUpper)),
                            onProgress = { progressSnapshots += it },
                        ).shouldBeRight()

                report.playsImported shouldBe 1
                report.playsSkippedExcludedLibrary shouldBe 1
                report.playsSkippedShort shouldBe 0
                val lastImportingProgress = progressSnapshots.last { it.phase.name == "IMPORTING_HISTORY" }
                lastImportingProgress.playsSkippedExcludedLibrary shouldBe 1
                lastImportingProgress.playsSkippedShort shouldBe 0
            }
        }

        test("TracearrPublicApiClient stops on rotating empty-page cursors and avoids Retry-After Long overflow (B-12)") {
            TracearrPublicApiClient.parseRetryAfterMs("9223372036854775807", nowMs = BASE_TS_MS) shouldBe 60_000L
            TracearrPublicApiClient.parseRetryAfterMs("-5", nowMs = BASE_TS_MS) shouldBe 1_000L

            var reqCount = 0
            val engine =
                MockEngine { _ ->
                    reqCount++
                    respond(
                        content = """{"data":[],"meta":{"nextCursor":"cursor-$reqCount"}}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val client =
                TracearrPublicApiClient
                    .create(
                        rawBaseUrl = "http://tracearr.local:3000",
                        rawApiToken = "trr_pub_test_token",
                        engine = engine,
                        minRequestSpacingMs = 0L,
                        validateSsrfDns = false,
                    ).shouldBeRight()
            client.use {
                it.fetchUsers().shouldBeRight().shouldBeEmpty()
                reqCount shouldBe 2
                var rows = 0
                it.streamHistory("srv-1") {
                    rows++
                    Either.Right(Unit)
                }.shouldBeRight()
                rows shouldBe 0
                reqCount shouldBe 4
            }
        }

        test("Partial commit failure still invalidates caches in CanonicalPort and TracearrImporter (B-07)") {
            withBugHuntDb { handle ->
                seedServerAndUsers(handle, "srv-1", "plex-1", "plex", listOf("u-1" to "ext-1"))
                seedServerAndUsers(handle, "srv-2", "plex-2", "plex", listOf("u-2" to "ext-2"))
                val invalidations = AtomicInteger(0)
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        onHistoryImported = { invalidations.incrementAndGet() },
                        historyReadRepository = ExposedHistoryReadRepository(handle),
                    )

                // 1) Single-stream failure after batch 1 commits
                val manifest = CanonicalImportRecord.Manifest(source = "plex-native", exportedAtMs = BASE_TS_MS)
                port
                    .importStream(
                        manifest = manifest,
                        options = CanonicalImportOptions(serverId = "srv-1", batchSize = 1, invalidateAfterImport = true),
                    ) { writer ->
                        writer
                            .emitPlay(
                                CanonicalImportRecord.Play(
                                    sourcePlayId = "p-commit-1",
                                    userExternalId = "ext-1",
                                    media = CanonicalImportMedia("rk-1", "movie", "Committed Movie", durationMs = 5_400_000L),
                                    startedAtMs = BASE_TS_MS,
                                    stoppedAtMs = BASE_TS_MS + 5_400_000L,
                                    watchedDurationSec = 5_400,
                                ),
                            ).shouldBeRight()
                        Either.Left(MiruError.UpstreamUnavailable("plex", "simulated mid-stream failure"))
                    }.shouldBeLeft()
                invalidations.get() shouldBe 1

                // 2) Multi-server Tracearr failure on server 2 after server 1 commits
                val fakeSource =
                    object : TracearrDataSource {
                        override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
                            Either.Right(
                                TracearrInspectSnapshot(
                                    tracearrVersion = "2.1.0",
                                    servers =
                                        listOf(
                                            TracearrSourceServer("t-1", "Plex 1", "plex", historical = false),
                                            TracearrSourceServer("t-2", "Plex 2", "plex", historical = false),
                                        ),
                                ),
                            )

                        override suspend fun fetchUsers(
                            onRateLimitWait: (Long) -> Unit,
                        ): Either<MiruError, List<TracearrSourceUserIdentity>> = Either.Right(emptyList())

                        override suspend fun streamHistory(
                            tracearrServerId: String,
                            sinceMs: Long?,
                            onRateLimitWait: (Long) -> Unit,
                            onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                        ): Either<MiruError, Unit> =
                            if (tracearrServerId == "t-1") {
                                onRow(
                                    TracearrSourceHistoryRow(
                                        id = "tr-1",
                                        mediaType = "movie",
                                        mediaTitle = "Server 1 Movie",
                                        ratingKey = "rk-tr-1",
                                        startedAt = "2025-07-02T20:00:00Z",
                                        stoppedAt = "2025-07-02T21:30:00Z",
                                        totalDurationMs = 5_400_000L,
                                        progressMs = 5_400_000L,
                                        watched = true,
                                    ),
                                )
                            } else {
                                Either.Left(MiruError.UpstreamUnavailable("tracearr", "server 2 timeout"))
                            }

                        override fun close() = Unit
                    }
                val tracearr =
                    TracearrImporterService(
                        dataSourceFactory = TracearrDataSourceFactory { _, _ -> Either.Right(fakeSource) },
                        importPort = port,
                    )
                tracearr
                    .import(
                        dataSource = fakeSource,
                        options =
                            TracearrImportOptions(
                                dryRun = false,
                                serverMappings =
                                    listOf(
                                        TracearrServerMappingRequest("t-1", TracearrServerTargetMode.EXISTING_SERVER, "srv-1"),
                                        TracearrServerMappingRequest("t-2", TracearrServerTargetMode.EXISTING_SERVER, "srv-2"),
                                    ),
                            ),
                    ).shouldBeLeft()
                invalidations.get() shouldBe 2
            }
        }

        test("Legacy POST /api/v1/admin/imports/tautulli enforces leaderOnly and ImportOperationCoordinator exclusion (B-02)") {
            val followerLeadership =
                object : LeadershipState {
                    private val flow = MutableStateFlow(false)
                    override val isLeader: Boolean = false
                    override val state: StateFlow<Boolean> = flow
                }
            val authService = mockk<AuthService>()
            coEvery { authService.authenticateApiKey(any()) } returns
                Either.Right(
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        displayName = null,
                        role = MiruRole.ADMIN,
                        linkedMediaUserIds = emptySet(),
                    ),
                )
            val dummyImporter =
                object : TautulliDirectImporter {
                    override suspend fun import(
                        file: java.nio.file.Path,
                        options: TautulliImportOptions,
                        onProgress: (TautulliImportProgress) -> Unit,
                    ): Either<MiruError, TautulliImportReport> =
                        Either.Left(MiruError.ValidationError("should not be reached"))
                }

            // 1) Follower pod returns 503 Service Unavailable
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    installMiruAuth(
                        authService = authService,
                        authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "test-secret-32-chars-minimum-length"),
                    )
                    routing {
                        adminImportRoutes(
                            tautulliImporterService = dummyImporter,
                            leadershipState = followerLeadership,
                        )
                    }
                }
                val res =
                    client.post("/api/v1/admin/imports/tautulli") {
                        header("X-API-Key", "miru_admin_test")
                    }
                res.status shouldBe HttpStatusCode.ServiceUnavailable
            }

            // 2) Leader with active ImportOperationCoordinator lease returns 409 Conflict
            val coordinator = ImportOperationCoordinator()
            val heldLease = coordinator.tryAcquire("Tracearr import", "tracearr:active").shouldBeRight()
            try {
                testApplication {
                    application {
                        install(ContentNegotiation) { json(MiruJson) }
                        installMiruAuth(
                            authService = authService,
                            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "test-secret-32-chars-minimum-length"),
                        )
                        routing {
                            adminImportRoutes(
                                tautulliImporterService = dummyImporter,
                                importCoordinator = coordinator,
                            )
                        }
                    }
                    val res =
                        client.post("/api/v1/admin/imports/tautulli") {
                            header("X-API-Key", "miru_admin_test")
                            setBody(
                                MultiPartFormDataContent(
                                    formData {
                                        append(
                                            "file",
                                            "SQLite format 3\u0000".toByteArray(),
                                            Headers.build {
                                                append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                                append(HttpHeaders.ContentDisposition, "filename=\"tautulli.db\"")
                                            },
                                        )
                                    },
                                ),
                            )
                        }
                    res.status shouldBe HttpStatusCode.Conflict
                }
            } finally {
                heldLease.release()
            }
        }

        test("Job manager cancelOrDeleteJob does not release ImportOperationCoordinator lease before a slow coroutine exits (B-03)") {
            withBugHuntDb { handle ->
                seedServerAndUsers(handle, "srv-1", "plex-1", "plex", listOf("u-1" to "ext-1"))
                val inFlight = CompletableDeferred<Unit>()
                val releaseSlowWork = CompletableDeferred<Unit>()
                val slowAdapter = mockk<FullMediaServerAdapter>()
                every { slowAdapter.capabilities } returns MediaServerCapabilities(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
                every { slowAdapter.historyExport } returns slowAdapter
                coEvery { slowAdapter.probePlaybackHistoryAvailability() } returns Either.Right(Unit)
                coEvery { slowAdapter.fetchPlaybackHistory(any(), any(), any(), any(), any()) } coAnswers {
                    withContext(NonCancellable) {
                        inFlight.complete(Unit)
                        releaseSlowWork.await()
                    }
                    Either.Right(MediaServerHistoryPage(emptyList(), null))
                }

                val service =
                    MediaServerHistoryImporterService(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        adapterResolver =
                            object : ServerAdapterResolver {
                                override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                                    if (serverId == "srv-1") slowAdapter else null

                                override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                                    listOf("srv-1" to slowAdapter)
                            },
                        importPort =
                            MiruCanonicalHistoryImportPort(
                                mediaServerRepository = ExposedMediaServerRepository(handle),
                                userRepository = ExposedUserRepository(handle),
                                playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                                historyReadRepository = ExposedHistoryReadRepository(handle),
                            ),
                        userRepository = ExposedUserRepository(handle),
                        libraryRepository = ExposedLibraryRepository(handle),
                        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
                        activeSessionRepository = ExposedActiveSessionRepository(handle),
                    )
                val coordinator = ImportOperationCoordinator()
                val manager = MediaServerHistoryImportJobManager(service, importCoordinator = coordinator)
                try {
                    val started = manager.startJob("srv-1", StartServerHistoryImportRequest(dryRun = false)).shouldBeRight()
                    inFlight.await()

                    // Cancel times out while NonCancellable block is still executing -> lease MUST remain held!
                    manager.cancelOrDeleteJob("srv-1", started.jobId).shouldBeRight()
                    coordinator.currentActiveOperation() shouldBe "server history import"

                    // Once the slow block exits, invokeOnCompletion/finally releases the lease cleanly
                    releaseSlowWork.complete(Unit)
                    io.kotest.assertions.nondeterministic.eventually(kotlin.time.Duration.parse("5s")) {
                        coordinator.currentActiveOperation() shouldBe null
                    }
                } finally {
                    releaseSlowWork.complete(Unit)
                    manager.stop()
                }
            }
        }

        test("CLI regressions: case-insensitive Tautulli subcommand and blank --user / pre-epoch --since rejection (B-11, B-26)") {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val exitTautulli =
                ImportCli.run(
                    args = listOf("Tautulli", "--help"),
                    out = PrintStream(out, true, StandardCharsets.UTF_8),
                    err = PrintStream(err, true, StandardCharsets.UTF_8),
                )
            exitTautulli shouldBe 0

            val blankUserErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "plex", "--user", "   "),
                out = PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                err = PrintStream(blankUserErr, true, StandardCharsets.UTF_8),
            ) shouldBe 1
            blankUserErr.toString(StandardCharsets.UTF_8) shouldContain "blank"

            val blankEqualsErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "plex", "--user="),
                out = PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                err = PrintStream(blankEqualsErr, true, StandardCharsets.UTF_8),
            ) shouldBe 1
            blankEqualsErr.toString(StandardCharsets.UTF_8) shouldContain "blank"

            val preEpochErr = ByteArrayOutputStream()
            ServerHistoryCli.run(
                args = listOf("--server", "plex", "--since", "1969-12-31T23:59:59Z"),
                out = PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                err = PrintStream(preEpochErr, true, StandardCharsets.UTF_8),
            ) shouldBe 1
            preEpochErr.toString(StandardCharsets.UTF_8) shouldContain "Invalid --since"
        }

        test("resolveEffectiveImportRuntime forwards shared ImportOperationCoordinator") {
            val shared = ImportOperationCoordinator()
            testApplication {
                application {
                    val resolved =
                        resolveEffectiveImportRuntime(
                            config =
                                AppConfig(
                                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                                    database = DatabaseConfig.Sqlite(":memory:"),
                                    session = SessionConfig(),
                                    auth = AuthConfig(mode = AuthMode.NONE),
                                ),
                            importRuntime = AdminImportRuntime(importOperationCoordinator = shared),
                            tautulliImporterService = null,
                            tautulliImportJobManager = null,
                            tracearrImportJobManager = null,
                        )
                    (resolved.importOperationCoordinator === shared) shouldBe true
                }
            }
        }

        test("unmeasured Silo play with equal timestamps and completed=false does not hydrate into full-duration watched play") {
            val dto =
                SiloAdminPlaybackHistoryEntryDto(
                    sessionId = "silo-zero-1",
                    userId = "u-silo-1",
                    username = "alice",
                    mediaItemId = "m-1",
                    mediaTitle = "Long Movie",
                    mediaType = "movie",
                    durationSeconds = 5_400.0,
                    endPositionSeconds = 0.0,
                    startedAt = "2026-01-01T12:00:00Z",
                    endedAt = "2026-01-01T12:00:00Z",
                    measured = false,
                    completed = false,
                )
            val entry = SiloMapper.mapPlaybackHistoryEntry(dto)
            entry.shouldBeInstanceOf<MediaServerHistoryEntry>()
            val canonical = entry.toCanonicalPlay(cached = null)
            canonical.watchedDurationSec shouldBe 0
            canonical.viewOffsetMs shouldBe 0L
            canonical.startedAtMs shouldBe canonical.stoppedAtMs
            canonical.reportedWatched shouldBe false
        }

        test("DuplicateReconciliationService.applyClusters invokes onHistoryReconciled on partial failure after chunk commit") {
            val writeRepo = mockk<PlaybackWriteRepository>()
            val calls = AtomicInteger(0)
            coEvery { writeRepo.deleteDuplicatesBatch(any()) } coAnswers {
                if (calls.incrementAndGet() == 1) {
                    Either.Right(500)
                } else {
                    Either.Left(MiruError.PersistenceError("delete_duplicates_batch", "simulated chunk 2 failure"))
                }
            }
            var invalidated = 0
            val service =
                DuplicateReconciliationService(
                    historyReadRepository = mockk(relaxed = true),
                    playbackWriteRepository = writeRepo,
                    mediaServerRepository = mockk(relaxed = true),
                    userRepository = mockk(relaxed = true),
                    onHistoryReconciled = { invalidated++ },
                )
            val clusters =
                (1..501).map { i ->
                    StoredDuplicateCluster(
                        clusterId = "c-$i",
                        keeperId = "k-$i",
                        keeperServerId = "srv-1",
                        loserIds = listOf("l-$i"),
                        loserServerIds = listOf("srv-2"),
                        watchDurationSecToRemove = 60L,
                    )
                }
            val snapshot =
                ReconcilePreviewSnapshot(
                    previewId = "prev-1",
                    includeSameServer = false,
                    preferredServerId = null,
                    toleranceSeconds = 300,
                    clusters = clusters,
                    summary =
                        ReconcilePreviewSummaryDto(
                            scannedPlays = 1002L,
                            duplicateClusterCount = 501,
                            playsToRemoveCount = 501,
                            watchDurationSecToRemove = 501L * 60L,
                            ambiguousClusterCount = 0,
                            linkedMultiServerAccountCount = 1,
                            unlinkedMultiServerUserCount = 0,
                            serverBreakdown = emptyList(),
                        ),
                    createdAtMs = 1_000L,
                )

            service.applyClusters(snapshot, emptySet()).shouldBeLeft().shouldBeInstanceOf<MiruError.PersistenceError>()
            invalidated shouldBe 1
        }

        test("HistoryBatchImportSink records importedCount before post-commit yield cancellation") {
            val writeRepo = mockk<PlaybackWriteRepository>()
            val sink =
                HistoryBatchImportSink(
                    playbackHistoryRepository = writeRepo,
                    batchSize = 1,
                    dryRun = false,
                )
            val record =
                PlaybackHistoryRecord(
                    id = "rec-1",
                    serverId = "srv-1",
                    userId = "u-1",
                    externalImportKey = "tautulli:srv-1:1",
                    media =
                        app.hononeko.miru.persistence.model.MediaMetadataRecord(
                            ratingKey = "rk-1",
                            mediaType = "movie",
                            title = "Movie",
                            durationMs = 3_600_000L,
                        ),
                    player = PlayerRecord(),
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    viewOffsetMs = 3_600_000L,
                    watchedDurationSec = 3600,
                    pausedDurationSec = 0,
                    completionPercent = 100.0,
                    isWatched = true,
                    startedAtMs = 1_000L,
                    stoppedAtMs = 3_601_000L,
                )
            val parentJob = kotlinx.coroutines.Job()
            coEvery { writeRepo.insertBatchIfAbsentByImportKey(any()) } coAnswers {
                // Cancel the import coroutine right after the DB commit completes, before yield()
                parentJob.cancel(CancellationException("cancelled after commit"))
                Either.Right(1)
            }
            val caught =
                try {
                    withContext(parentJob) {
                        sink.add(record)
                    }
                    false
                } catch (_: CancellationException) {
                    true
                }
            caught shouldBe true
            sink.importedCount shouldBe 1
        }

        test("TracearrPublicApiClient caps response body size and re-validates DNS per request") {
            val lanDns = DnsResolver { listOf(InetAddress.getByName("10.0.10.25")) }
            val oversizedEngine =
                MockEngine {
                    respond(
                        content = """{"data":[${"x".repeat(512)}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            TracearrPublicApiClient
                .create(
                    rawBaseUrl = "http://tracearr.local:3000",
                    rawApiToken = "tok-secret-1",
                    engine = oversizedEngine,
                    dnsResolver = lanDns,
                    maxResponseBytes = 128,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    val err = client.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "exceeded maximum supported size"
                    err.cause shouldBe null
                }

            val dnsCalls = AtomicInteger(0)
            val rebindingDns =
                DnsResolver {
                    if (dnsCalls.incrementAndGet() <= 2) {
                        listOf(InetAddress.getByName("10.0.10.25"))
                    } else {
                        listOf(InetAddress.getByName("169.254.169.254"))
                    }
                }
            val okEngine =
                MockEngine {
                    respond(
                        content = """{"data":[],"tracearrVersion":"1.2.0"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            TracearrPublicApiClient
                .create(
                    rawBaseUrl = "http://tracearr.local:3000",
                    rawApiToken = "tok-secret-1",
                    engine = okEngine,
                    dnsResolver = rebindingDns,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    client.inspect().shouldBeRight()
                    client.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                }
        }

        test("MiruCanonicalHistoryImportPort enforces live_tv zero completionPercent and duration-threshold isWatched") {
            withBugHuntDb { handle ->
                seedServerAndUsers(handle, "srv-live", "plex-live", "plex", listOf("u-1" to "ext-1"))
                val readRepo = ExposedHistoryReadRepository(handle)
                val port =
                    MiruCanonicalHistoryImportPort(
                        mediaServerRepository = ExposedMediaServerRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                        historyReadRepository = readRepo,
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )
                val manifest = CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = BASE_TS_MS + ONE_MIN_MS)

                val shortUnmeasuredLive =
                    CanonicalImportRecord.Play(
                        sourcePlayId = "live-short-unmeasured",
                        userExternalId = "ext-1",
                        userName = "alice",
                        media =
                            CanonicalImportMedia(
                                ratingKey = "live-ch-1",
                                mediaType = "live_tv",
                                title = "Evening News",
                                grandparentTitle = "NBC",
                                durationMs = 1_800_000L,
                            ),
                        viewOffsetMs = 1_800_000L,
                        watchedDurationSec = 10,
                        reportedCompletionPercent = 100.0,
                        reportedWatched = true,
                        hasMeasuredDuration = false,
                        startedAtMs = BASE_TS_MS,
                        stoppedAtMs = BASE_TS_MS + 10 * ONE_SEC_MS,
                    )
                val longUnmeasuredLive =
                    CanonicalImportRecord.Play(
                        sourcePlayId = "live-long-unmeasured",
                        userExternalId = "ext-1",
                        userName = "alice",
                        media =
                            CanonicalImportMedia(
                                ratingKey = "live-ch-2",
                                mediaType = "live_tv",
                                title = "Championship Final",
                                grandparentTitle = "ESPN",
                                durationMs = 3_600_000L,
                            ),
                        viewOffsetMs = 0L,
                        watchedDurationSec = 600,
                        reportedCompletionPercent = 0.0,
                        reportedWatched = false,
                        hasMeasuredDuration = false,
                        startedAtMs = BASE_TS_MS + 5 * ONE_MIN_MS,
                        stoppedAtMs = BASE_TS_MS + 15 * ONE_MIN_MS,
                    )
                val shortMeasuredLive =
                    shortUnmeasuredLive.copy(
                        sourcePlayId = "live-short-measured",
                        hasMeasuredDuration = true,
                        startedAtMs = BASE_TS_MS + 20 * ONE_MIN_MS,
                        stoppedAtMs = BASE_TS_MS + 20 * ONE_MIN_MS + 10 * ONE_SEC_MS,
                    )

                val result =
                    port
                        .importRecords(
                            records = sequenceOf(manifest, shortUnmeasuredLive, longUnmeasuredLive, shortMeasuredLive),
                            options = CanonicalImportOptions(serverId = "srv-live", minPlayDurationSeconds = 120),
                        ).shouldBeRight()
                result.playsImported shouldBe 2
                result.playsSkippedShort shouldBe 1

                val stored =
                    readRepo
                        .query(HistoryFilter(serverId = "srv-live"))
                        .shouldBeRight()
                        .items
                        .associateBy { it.externalImportKey }

                val shortStored = stored.getValue("tautulli:srv-live:live-short-unmeasured")
                shortStored.media.mediaType shouldBe "live_tv"
                shortStored.completionPercent shouldBe 0.0
                shortStored.isWatched shouldBe false

                val longStored = stored.getValue("tautulli:srv-live:live-long-unmeasured")
                longStored.media.mediaType shouldBe "live_tv"
                longStored.completionPercent shouldBe 0.0
                longStored.isWatched shouldBe true

                // When minPlayDurationSeconds is 0, a short live_tv play still forces completionPercent=0.0 and uses >= 0
                val zeroFloorPlay =
                    shortUnmeasuredLive.copy(
                        sourcePlayId = "live-zero-floor",
                        startedAtMs = BASE_TS_MS + 40 * ONE_MIN_MS,
                        stoppedAtMs = BASE_TS_MS + 40 * ONE_MIN_MS + 10 * ONE_SEC_MS,
                    )
                port
                    .importRecords(
                        records = sequenceOf(manifest, zeroFloorPlay),
                        options = CanonicalImportOptions(serverId = "srv-live", minPlayDurationSeconds = 0),
                    ).shouldBeRight()
                    .playsImported shouldBe 1

                val zeroFloorStored =
                    readRepo
                        .query(HistoryFilter(serverId = "srv-live"))
                        .shouldBeRight()
                        .items
                        .single { it.externalImportKey == "tautulli:srv-live:live-zero-floor" }
                zeroFloorStored.completionPercent shouldBe 0.0
                zeroFloorStored.isWatched shouldBe true
            }
        }
    })
