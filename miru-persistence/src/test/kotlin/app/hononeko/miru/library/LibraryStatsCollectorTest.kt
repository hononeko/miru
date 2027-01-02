@file:OptIn(ExperimentalCoroutinesApi::class)

package app.hononeko.miru.library

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryCursorPage
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.StubLibraryRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.library.collector.LibraryStatsCollector

private class CollectorHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val libraryRepository: ExposedLibraryRepository,
    val serverId: String = "srv-1",
    val clockMs: AtomicLong = AtomicLong(1_000_000L),
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private suspend fun createCollectorHarness(): CollectorHarness {
    val dir = Files.createTempDirectory("miru-collector-test-")
    val dbPath = dir.resolve("collector.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "Main Plex",
                serverType = "plex",
                machineId = "mach-1",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    return CollectorHarness(
        tempDir = dir,
        dbHandle = handle,
        libraryRepository = ExposedLibraryRepository(handle),
    )
}

private class FakeMediaServerAdapter(
    var sectionsResult: Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right(),
    var libraryAccessResult: Either<MiruError, List<MediaUserLibraryAccess>> = emptyList<MediaUserLibraryAccess>().right(),
    var countHandler: suspend (sectionKey: String, itemType: LibraryItemType?) -> Either<MiruError, Int> = { _, _ -> 0.right() },
    var itemsHandler: suspend (
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ) -> Either<MiruError, LibraryItemsPage> = { _, _, _, _ ->
        LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()
    },
    var recentItemsHandler: (
        suspend (
            sectionKey: String,
            start: Int,
            size: Int,
            itemType: LibraryItemType?,
        ) -> Either<MiruError, LibraryItemsPage>
    )? = null,
    val eventsFlow: MutableSharedFlow<MediaServerEvent> = MutableSharedFlow(extraBufferCapacity = 32),
    override val capabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    RealtimeEventSource {
    override val serverType: String = "plex"

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey, allLeaves)

    val countCalls = mutableListOf<Pair<String, LibraryItemType?>>()
    val itemsCalls = mutableListOf<Triple<String, Int, LibraryItemType?>>()
    val recentItemsCalls = mutableListOf<Triple<String, Int, LibraryItemType?>>()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = sectionsResult

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> = libraryAccessResult

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> {
        countCalls += sectionKey to itemType
        return countHandler(sectionKey, itemType)
    }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> {
        itemsCalls += Triple(sectionKey, start, itemType)
        return itemsHandler(sectionKey, start, size, itemType)
    }

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> {
        recentItemsCalls += Triple(sectionKey, start, itemType)
        val custom = recentItemsHandler
        return if (custom != null) {
            custom(sectionKey, start, size, itemType)
        } else {
            fetchLibraryItems(sectionKey, start, size, itemType)
        }
    }

    override fun events(): Flow<MediaServerEvent> = eventsFlow

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = error("unused")

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> = error("unused")

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = error("unused")

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Either.Right(Unit)
}

private class InMemoryLibraryRepository : StubLibraryRepository() {
    private val sections = linkedMapOf<Pair<String, String>, LibrarySectionRecord>()
    private val snapshots = mutableListOf<LibrarySnapshotRecord>()
    private val items = linkedMapOf<Pair<String, String>, MediaItemCacheRecord>()
    private val userAccess = linkedMapOf<Pair<String, String>, UserLibraryAccessRecord>()

    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> {
        sections[section.serverId to section.sectionKey] = section
        return Unit.right()
    }

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        sections.values.toList().right()

    override suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> = sections[serverId to sectionKey].right()

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        sections.values.filter { it.sectionKey == sectionKey }.right()

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        sections.values.filter { it.serverId == serverId }.right()

    override suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit> {
        snapshots += snapshot
        return Unit.right()
    }

    override suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>> =
        snapshots
            .filter {
                it.serverId == serverId &&
                    it.sectionKey == sectionKey &&
                    (fromMs == null || it.capturedAtMs >= fromMs) &&
                    (toMs == null || it.capturedAtMs <= toMs)
            }.sortedByDescending { it.capturedAtMs }
            .take(limit)
            .right()

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> {
        items.forEach { this.items[it.serverId to it.ratingKey] = it }
        return items.size.right()
    }

    override suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
        items.values
            .filter { it.serverId == serverId && (sectionKey == null || it.sectionKey == sectionKey) }
            .sortedByDescending { it.addedAtMs }
            .take(limit)
            .right()

    override suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int> {
        val toRemove =
            items.entries
                .filter { it.value.serverId == serverId && it.value.sectionKey == sectionKey && it.value.ratingKey !in activeRatingKeys }
                .map { it.key }
        toRemove.forEach { items.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun deleteItemsUpdatedBefore(
        serverId: String,
        sectionKey: String,
        updatedBeforeMs: Long,
    ): Either<MiruError.PersistenceError, Int> {
        val toRemove =
            items.entries
                .filter {
                    it.value.serverId == serverId &&
                        it.value.sectionKey == sectionKey &&
                        it.value.updatedAtMs < updatedBeforeMs
                }.map { it.key }
        toRemove.forEach { items.remove(it) }
        return toRemove.size.right()
    }

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> {
        userAccess.keys.filter { it.first == serverId }.forEach { userAccess.remove(it) }
        records.forEach { userAccess[serverId to it.externalUserId] = it }
        return Unit.right()
    }

    override suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>> =
        userAccess.values.filter { it.serverId == serverId }.right()

    override suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess> = ResolvedLibraryAccess.EMPTY.right()

    override suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>> =
        items.values
            .filter { it.serverId == serverId && it.sectionKey == sectionKey }
            .mapTo(linkedSetOf()) { it.ratingKey }
            .right()

    override suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> {
        val matching = items.values.filter { it.serverId == serverId && it.sectionKey == sectionKey }
        val totalSize = matching.sumOf { (it.tech.fileSizeBytes ?: 0L).coerceAtLeast(0L) }
        val totalDuration = matching.sumOf { (it.durationMs ?: 0L).coerceAtLeast(0L) }
        return (totalSize to totalDuration).right()
    }

    override suspend fun summarizeCachedSectionStats(
        serverId: String,
        sectionKey: String,
        sectionType: String,
    ): Either<MiruError.PersistenceError, CachedSectionStatsRecord> {
        val matching = items.values.filter { it.serverId == serverId && it.sectionKey == sectionKey }
        val totalSize = matching.sumOf { (it.tech.fileSizeBytes ?: 0L).coerceAtLeast(0L) }
        val totalDuration = matching.sumOf { (it.durationMs ?: 0L).coerceAtLeast(0L) }
        return when (sectionType.lowercase()) {
            "show" -> {
                val gps = matching.mapNotNull { it.grandparentRatingKey?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                val seasons =
                    matching
                        .mapNotNull { item ->
                            val gp = item.grandparentRatingKey?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                            val season = item.parentIndex ?: return@mapNotNull null
                            gp to season
                        }.toSet()
                CachedSectionStatsRecord(gps.size, seasons.size, matching.size, totalSize, totalDuration).right()
            }
            "artist" -> {
                val gps = matching.mapNotNull { it.grandparentRatingKey?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                val albums =
                    matching
                        .mapNotNull { item ->
                            val album = item.parentTitle?.trim()?.takeIf(String::isNotEmpty)?.lowercase() ?: return@mapNotNull null
                            val artist =
                                (item.grandparentRatingKey?.trim()?.takeIf(String::isNotEmpty)
                                    ?: item.grandparentTitle?.trim()?.takeIf(String::isNotEmpty))
                                    .orEmpty()
                                    .lowercase()
                            artist to album
                        }.toSet()
                CachedSectionStatsRecord(gps.size, albums.size, matching.size, totalSize, totalDuration).right()
            }
            else -> CachedSectionStatsRecord(matching.size, 0, matching.size, totalSize, totalDuration).right()
        }
    }

    override suspend fun findUnsnapshottedNonEmptySectionKeys(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val snapshotted = snapshots.asSequence().filter { it.serverId == serverId }.mapTo(HashSet()) { it.sectionKey }
        return sections.values
            .asSequence()
            .filter {
                it.serverId == serverId &&
                    (it.itemCount > 0 || it.childCount > 0 || it.leafCount > 0) &&
                    it.sectionKey !in snapshotted
            }.mapTo(LinkedHashSet()) { it.sectionKey }
            .right()
    }
}

private fun movieItem(
    ratingKey: String,
    sectionKey: String = "1",
    sizeBytes: Long? = 1_000L,
    durationMs: Long? = 6_000_000L,
    resolution: String? = "1080",
    videoCodec: String? = "h264",
    audioCodec: String? = "aac",
    addedAtSec: Long? = 1_700_000_000L,
): LibraryItemInfo =
    LibraryItemInfo(
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        mediaType = MediaType.MOVIE,
        title = "Movie $ratingKey",
        year = 2024,
        thumbPath = "/library/metadata/$ratingKey/thumb/1",
        durationMs = durationMs,
        fileSizeBytes = sizeBytes,
        videoResolution = resolution,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        addedAtEpochSeconds = addedAtSec,
    )

class LibraryStatsCollectorTest :
    FunSpec({
        test("normalizes resolutions and codecs consistently") {
            LibraryNormalizer.normalizeResolution("4k") shouldBe "4K"
            LibraryNormalizer.normalizeResolution("2160") shouldBe "4K"
            LibraryNormalizer.normalizeResolution("2160p") shouldBe "4K"
            LibraryNormalizer.normalizeResolution("1080") shouldBe "1080p"
            LibraryNormalizer.normalizeResolution("1080p") shouldBe "1080p"
            LibraryNormalizer.normalizeResolution("720") shouldBe "720p"
            LibraryNormalizer.normalizeResolution("480") shouldBe "SD"
            LibraryNormalizer.normalizeResolution("576") shouldBe "SD"
            LibraryNormalizer.normalizeResolution("sd") shouldBe "SD"
            LibraryNormalizer.normalizeResolution(null) shouldBe "Unknown"
            LibraryNormalizer.normalizeResolution("   ") shouldBe "Unknown"

            LibraryNormalizer.normalizeCodec("hevc") shouldBe "HEVC"
            LibraryNormalizer.normalizeCodec("h265") shouldBe "HEVC"
            LibraryNormalizer.normalizeCodec("h264") shouldBe "H.264"
            LibraryNormalizer.normalizeCodec("avc") shouldBe "H.264"
            LibraryNormalizer.normalizeCodec("av1") shouldBe "AV1"
            LibraryNormalizer.normalizeCodec("flac") shouldBe "FLAC"
            LibraryNormalizer.normalizeCodec("dts") shouldBe "DTS"
            LibraryNormalizer.normalizeCodec(null) shouldBe "Unknown"
            LibraryNormalizer.normalizeCodec("") shouldBe "Unknown"
        }

        test("syncFastCounts queries Size=0 counts only, resolves hierarchy for TV and Music, and preserves existing totals") {
            createCollectorHarness().use { harness ->
                runTest {
                    harness.libraryRepository
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = harness.serverId,
                                sectionKey = "1",
                                title = "Movies",
                                sectionType = "movie",
                                itemCount = 10,
                                childCount = 0,
                                leafCount = 10,
                                totalSizeBytes = 99_000_000_000L,
                                totalDurationMs = 500_000_000L,
                                lastSyncedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult =
                                listOf(
                                    LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                                    LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW),
                                    LibrarySectionInfo("3", "Music", LibrarySectionType.ARTIST),
                                    LibrarySectionInfo("4", "Photos", LibrarySectionType.PHOTO),
                                ).right(),
                            countHandler = { sectionKey, itemType ->
                                when (sectionKey to itemType) {
                                    "1" to null -> 250.right()
                                    "2" to LibraryItemType.SHOW -> 42.right()
                                    "2" to LibraryItemType.SEASON -> 115.right()
                                    "2" to LibraryItemType.EPISODE -> 1_240.right()
                                    "3" to LibraryItemType.ARTIST -> 80.right()
                                    "3" to LibraryItemType.ALBUM -> 310.right()
                                    "3" to LibraryItemType.TRACK -> 3_500.right()
                                    "4" to null -> 600.right()
                                    else -> error("Unexpected count query: $sectionKey / $itemType")
                                }
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                        )

                    val summary = collector.triggerSync(deep = false, sectionKey = null).shouldBeRight()
                    summary.mode shouldBe LibrarySyncMode.FAST
                    summary.syncedSections shouldBe 4
                    summary.totalItemsSynced shouldBe 0
                    summary.snapshotsCreated shouldBe 0
                    adapter.itemsCalls.shouldBeEmpty()

                    adapter.countCalls shouldContainExactly
                        listOf(
                            "1" to null,
                            "2" to LibraryItemType.SHOW,
                            "2" to LibraryItemType.SEASON,
                            "2" to LibraryItemType.EPISODE,
                            "3" to LibraryItemType.ARTIST,
                            "3" to LibraryItemType.ALBUM,
                            "3" to LibraryItemType.TRACK,
                            "4" to null,
                        )

                    val movies = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull()
                    movies.itemCount shouldBe 250
                    movies.leafCount shouldBe 250
                    movies.totalSizeBytes shouldBe 99_000_000_000L
                    movies.totalDurationMs shouldBe 500_000_000L

                    val shows = harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull()
                    shows.itemCount shouldBe 42
                    shows.childCount shouldBe 115
                    shows.leafCount shouldBe 1_240

                    val music = harness.libraryRepository.findSection(harness.serverId, "3").shouldBeRight().shouldNotBeNull()
                    music.itemCount shouldBe 80
                    music.childCount shouldBe 310
                    music.leafCount shouldBe 3_500

                    collector.syncFastCounts("missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                }
            }
        }

        test("syncDeep paginates pages, uses leaf type codes, normalizes aggregates, saves snapshots, and prunes items") {
            createCollectorHarness().use { harness ->
                runTest {
                    val movieItems =
                        listOf(
                            movieItem("m-1", "1", 10_000L, 1_000L, "4k", "hevc", "eac3"),
                            movieItem("m-2", "1", 20_000L, 2_000L, "2160", "h265", "dts"),
                            movieItem("m-3", "1", 30_000L, 3_000L, "1080", "h264", "aac"),
                            movieItem("m-4", "1", 40_000L, 4_000L, "720", "avc", "ac3"),
                            movieItem("m-5", "1", 50_000L, 5_000L, null, "av1", null),
                        )
                    val episodeItems =
                        listOf(
                            LibraryItemInfo(
                                ratingKey = "ep-1",
                                sectionKey = "2",
                                mediaType = MediaType.EPISODE,
                                title = "Pilot",
                                parentTitle = "Season 1",
                                grandparentTitle = "Show",
                                durationMs = 2_500L,
                                fileSizeBytes = 5_000L,
                                videoResolution = "480",
                                videoCodec = "mpeg4",
                                audioCodec = "mp3",
                                addedAtEpochSeconds = 1_700_000_100L,
                            ),
                        )

                    val trackItems =
                        listOf(
                            LibraryItemInfo(
                                ratingKey = "tr-1",
                                sectionKey = "3",
                                mediaType = MediaType.TRACK,
                                title = "Track 1",
                                durationMs = 3_000L,
                                fileSizeBytes = 8_000L,
                                audioCodec = "flac",
                                addedAtEpochSeconds = 1_700_000_200L,
                            ),
                        )

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult =
                                listOf(
                                    LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                                    LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW),
                                    LibrarySectionInfo("3", "Music", LibrarySectionType.ARTIST),
                                ).right(),
                            countHandler = { key, itemType ->
                                when (key to itemType) {
                                    "1" to null -> movieItems.size.right()
                                    "2" to LibraryItemType.SHOW -> 1.right()
                                    "2" to LibraryItemType.SEASON -> 1.right()
                                    "2" to LibraryItemType.EPISODE -> episodeItems.size.right()
                                    "3" to LibraryItemType.ARTIST -> 1.right()
                                    "3" to LibraryItemType.ALBUM -> 1.right()
                                    "3" to LibraryItemType.TRACK -> trackItems.size.right()
                                    else -> 0.right()
                                }
                            },
                            itemsHandler = { key, start, size, itemType ->
                                when (key) {
                                    "1" -> {
                                        itemType shouldBe null
                                        val slice = movieItems.drop(start).take(size)
                                        LibraryItemsPage(totalSize = movieItems.size, offset = start, items = slice).right()
                                    }
                                    "2" -> {
                                        when (itemType) {
                                            LibraryItemType.SHOW ->
                                                LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()
                                            LibraryItemType.EPISODE ->
                                                LibraryItemsPage(
                                                    totalSize = episodeItems.size,
                                                    offset = start,
                                                    items = episodeItems,
                                                ).right()
                                            else -> error("Unexpected itemType $itemType for TV section")
                                        }
                                    }
                                    "3" -> {
                                        when (itemType) {
                                            LibraryItemType.ARTIST ->
                                                LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()
                                            LibraryItemType.TRACK ->
                                                LibraryItemsPage(
                                                    totalSize = trackItems.size,
                                                    offset = start,
                                                    items = trackItems,
                                                ).right()
                                            else -> error("Unexpected itemType $itemType for Music section")
                                        }
                                    }
                                    else -> error("Unexpected section $key")
                                }
                            },
                        )

                    val seq = AtomicInteger(1)
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            pageSize = 2,
                            clock = { harness.clockMs.get() },
                            idGenerator = { "snap-${seq.getAndIncrement()}" },
                            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                        )

                    val summary = collector.triggerSync(deep = true, sectionKey = null).shouldBeRight()
                    summary.mode shouldBe LibrarySyncMode.DEEP
                    summary.syncedSections shouldBe 3
                    summary.totalItemsSynced shouldBe 7
                    summary.snapshotsCreated shouldBe 3
                    summary.prunedItems shouldBe 0

                    // Movies paginated 0, 2, 4; TV fetched SHOW + EPISODE; Music fetched ARTIST + TRACK
                    adapter.itemsCalls shouldContainExactly
                        listOf(
                            Triple("1", 0, null),
                            Triple("1", 2, null),
                            Triple("1", 4, null),
                            Triple("2", 0, LibraryItemType.SHOW),
                            Triple("2", 0, LibraryItemType.EPISODE),
                            Triple("3", 0, LibraryItemType.ARTIST),
                            Triple("3", 0, LibraryItemType.TRACK),
                        )

                    val moviesSection = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull()
                    moviesSection.totalSizeBytes shouldBe 150_000L
                    moviesSection.totalDurationMs shouldBe 15_000L
                    moviesSection.itemCount shouldBe 5

                    val movieSnaps = harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight()
                    movieSnaps shouldHaveSize 1
                    val movieAgg = MiruJson.decodeFromString<LibraryAggregates>(movieSnaps.first().aggregatesJson!!)
                    movieAgg.byResolution shouldContainExactly
                        mapOf(
                            "4K" to 2,
                            "1080p" to 1,
                            "720p" to 1,
                            "Unknown" to 1,
                        )
                    movieAgg.byVideoCodec shouldContainExactly
                        mapOf(
                            "HEVC" to 2,
                            "H.264" to 2,
                            "AV1" to 1,
                        )
                    movieAgg.byAudioCodec shouldContainExactly
                        mapOf(
                            "EAC3" to 1,
                            "DTS" to 1,
                            "AAC" to 1,
                            "AC3" to 1,
                            "Unknown" to 1,
                        )

                    val musicSnaps = harness.libraryRepository.findSnapshots(harness.serverId, "3").shouldBeRight()
                    val musicAgg = MiruJson.decodeFromString<LibraryAggregates>(musicSnaps.first().aggregatesJson!!)
                    musicAgg.byResolution shouldBe emptyMap()
                    musicAgg.byVideoCodec shouldBe emptyMap()
                    musicAgg.byAudioCodec shouldContainExactly mapOf("FLAC" to 1)

                    // Second deep scan where m-4 and m-5 were removed from Plex
                    val reducedMovies = movieItems.take(3)
                    adapter.itemsHandler = { key, start, size, _ ->
                        when (key) {
                            "1" -> {
                                val slice = reducedMovies.drop(start).take(size)
                                LibraryItemsPage(totalSize = reducedMovies.size, offset = start, items = slice).right()
                            }
                            else -> LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()
                        }
                    }
                    adapter.countHandler = { key, _ -> if (key == "1") 3.right() else 0.right() }
                    harness.clockMs.addAndGet(60_000L)

                    val secondSummary = collector.syncDeep(sectionKeyFilter = "1").shouldBeRight()
                    secondSummary.prunedItems shouldBe 2
                    val remaining = harness.libraryRepository.findRecentlyAdded(harness.serverId, "1", limit = 10).shouldBeRight()
                    remaining.map { it.ratingKey }.toSet() shouldBe setOf("m-1", "m-2", "m-3")
                }
            }
        }

        test("aborts section cleanly on mid-pagination Left without corrupting prior snapshots or pruning items") {
            createCollectorHarness().use { harness ->
                runTest {
                    val page1 = listOf(movieItem("m-1", sizeBytes = 10_000L), movieItem("m-2", sizeBytes = 20_000L))
                    val page2 = listOf(movieItem("m-3", sizeBytes = 30_000L))
                    var failSecondPage = false

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 3.right() },
                            itemsHandler = { _, start, _, _ ->
                                when (start) {
                                    0 -> LibraryItemsPage(totalSize = 3, offset = 0, items = page1).right()
                                    2 ->
                                        if (failSecondPage) {
                                            MiruError.UpstreamUnavailable("plex", "Connection reset").left()
                                        } else {
                                            LibraryItemsPage(totalSize = 3, offset = 2, items = page2).right()
                                        }
                                    else -> LibraryItemsPage(totalSize = 3, offset = start, items = emptyList()).right()
                                }
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            pageSize = 2,
                            clock = { harness.clockMs.get() },
                        )

                    collector.syncDeep().shouldBeRight()
                    val initialSnapshots = harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight()
                    initialSnapshots shouldHaveSize 1
                    val initialCached = harness.libraryRepository.findRecentlyAdded(harness.serverId, "1", limit = 10).shouldBeRight()
                    initialCached shouldHaveSize 3

                    // Now simulate transient Plex failure on page 2
                    failSecondPage = true
                    harness.clockMs.addAndGet(30_000L)

                    val error = collector.syncDeep().shouldBeLeft()
                    error.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                    // Prior snapshot and all 3 cached items must remain untouched!
                    val snapshotsAfterFailure = harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight()
                    snapshotsAfterFailure shouldBe initialSnapshots
                    val cachedAfterFailure = harness.libraryRepository.findRecentlyAdded(harness.serverId, "1", limit = 10).shouldBeRight()
                    cachedAfterFailure.map { it.ratingKey }.toSet() shouldBe setOf("m-1", "m-2", "m-3")
                }
            }
        }

        test("start triggers initial fast sync, debounces TimelineEvents with maxWait, runs periodic deep scan, and stops cleanly") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
                val repo = InMemoryLibraryRepository()
                val serverId = "srv-1"
                var failSections = true

                val adapter =
                    FakeMediaServerAdapter(
                        eventsFlow = eventStream,
                        countHandler = { _, _ -> 5.right() },
                        itemsHandler = { _, _, _, _ ->
                            LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(movieItem("m-1"))).right()
                        },
                    )
                adapter.sectionsResult = MiruError.UpstreamUnavailable("plex", "unreachable").left()

                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = {
                            if (failSections) {
                                MiruError.UpstreamUnavailable("plex", "unreachable").left()
                            } else {
                                serverId.right()
                            }
                        },
                        libraryRepository = repo,
                        scope = scope,
                        deepScanInterval = 6.hours,
                        timelineDebounceWindow = 10.seconds,
                        timelineMaxWait = 30.seconds,
                        clock = { testScheduler.currentTime },
                    )

                // Start does not throw or block when Plex is unreachable
                collector.start()
                runCurrent()
                repo.findAllSections().shouldBeRight().shouldBeEmpty()

                // Now Plex becomes reachable
                failSections = false
                adapter.sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right()

                // Burst of TimelineEvents inside debounce window collapses into 1 deep sync for section "1"
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "10", sectionId = "1"))
                advanceTimeBy(5.seconds)
                runCurrent()
                adapter.itemsCalls.shouldBeEmpty()

                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "11", sectionId = "1"))
                advanceTimeBy(5.seconds)
                runCurrent()
                // Quiet window hasn't completed since second event was at t=5s
                adapter.itemsCalls.shouldBeEmpty()

                advanceTimeBy(5.seconds)
                runCurrent()
                adapter.itemsCalls shouldHaveSize 1
                repo.findSnapshots(serverId, "1").shouldBeRight() shouldHaveSize 1

                // Continuous burst capped by timelineMaxWait (30s)
                repeat(4) { idx ->
                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "b-$idx", sectionId = "1"))
                    advanceTimeBy(8.seconds)
                    runCurrent()
                }
                // At 32s (> 30s maxWait), the debounced sync fired once
                adapter.itemsCalls shouldHaveSize 2

                // Periodic deep scan fires at 6 hours
                advanceTimeBy(6.hours)
                runCurrent()
                adapter.itemsCalls shouldHaveSize 3

                collector.stop()
                scope.isActive shouldBe true
            }
        }

        test("syncInitial scans the libraries once after an upgrade, to learn the shows of cached episodes") {
            createCollectorHarness().use { harness ->
                runTest {
                    val episode =
                        movieItem("201", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "200",
                        )
                    var sectionCount = 0
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, _ -> sectionCount.right() },
                            itemsHandler = { _, _, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(episode)).right()
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                        )

                    // Empty section: fast counts only
                    collector.syncInitial().shouldBeRight().mode shouldBe LibrarySyncMode.FAST
                    adapter.itemsCalls.shouldBeEmpty()

                    // Pre-upgrade server: already snapshotted, but episode cached without grandparentRatingKey
                    sectionCount = 1
                    harness.libraryRepository
                        .insertSnapshot(
                            LibrarySnapshotRecord("snap-pre", harness.serverId, "2", 1_000L, 1, 1, 1, 1_000L, 6_000_000L),
                        ).shouldBeRight()
                    harness.libraryRepository
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "201",
                                    sectionKey = "2",
                                    mediaType = "episode",
                                    title = "Good News",
                                    grandparentTitle = "Severance",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()
                    collector.syncInitial().shouldBeRight().mode shouldBe LibrarySyncMode.DEEP
                    adapter.itemsCalls shouldContainExactly
                        listOf(
                            Triple("2", 0, LibraryItemType.SHOW),
                            Triple("2", 0, LibraryItemType.EPISODE),
                        )
                    harness.libraryRepository.findGrandparentKeys(harness.serverId, setOf("201")).shouldBeRight() shouldBe
                        mapOf("201" to "200")

                    collector.syncInitial().shouldBeRight().mode shouldBe LibrarySyncMode.FAST
                    adapter.itemsCalls shouldHaveSize 2
                }
            }
        }

        test("syncLibraryAccess persists shared-library permissions, replaces revocations, and preserves existing rows on failure") {
            runTest {
                createCollectorHarness().use { harness ->
                    val userRepo = ExposedUserRepository(harness.dbHandle)
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "mu-bob",
                                serverId = harness.serverId,
                                externalUserId = "2002",
                                username = "bob",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    userRepo
                        .upsert(
                            UserRecord(
                                id = "mu-carol",
                                serverId = harness.serverId,
                                externalUserId = "3003",
                                username = "carol",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val adapter =
                        FakeMediaServerAdapter(
                            libraryAccessResult =
                                listOf(
                                    MediaUserLibraryAccess(
                                        externalUserId = "2002",
                                        allLibraries = false,
                                        sectionKeys = setOf("1", "3"),
                                    ),
                                    MediaUserLibraryAccess(
                                        externalUserId = "3003",
                                        allLibraries = true,
                                    ),
                                ).right(),
                        )
                    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = scope,
                            clock = { harness.clockMs.get() },
                        )

                    collector.syncLibraryAccess().shouldBeRight()
                    val bobAccess =
                        harness.libraryRepository.findAccessibleLibrariesForMediaUsers(setOf("mu-bob")).shouldBeRight()
                    bobAccess.canAccess(harness.serverId, "1") shouldBe true
                    bobAccess.canAccess(harness.serverId, "2") shouldBe false
                    bobAccess.canAccess(harness.serverId, "3") shouldBe true

                    val carolAccess =
                        harness.libraryRepository.findAccessibleLibrariesForMediaUsers(setOf("mu-carol")).shouldBeRight()
                    carolAccess.canAccess(harness.serverId, "2") shouldBe true

                    // Transient upstream failure preserves previously persisted rows
                    adapter.libraryAccessResult = MiruError.UpstreamUnavailable("plex", "plex.tv down").left()
                    collector.syncLibraryAccess().shouldBeLeft()
                    harness.libraryRepository.findAccessibleLibrariesForMediaUsers(setOf("mu-bob")).shouldBeRight()
                        .canAccess(harness.serverId, "1") shouldBe true

                    // Subsequent successful sync revokes Carol cleanly
                    adapter.libraryAccessResult =
                        listOf(
                            MediaUserLibraryAccess(
                                externalUserId = "2002",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                            ),
                        ).right()
                    harness.clockMs.set(2_000_000L)
                    collector.syncLibraryAccess().shouldBeRight()
                    harness.libraryRepository.findAccessibleLibrariesForMediaUsers(setOf("mu-carol")).shouldBeRight()
                        .canAccess(harness.serverId, "2") shouldBe false
                    harness.libraryRepository.findAccessibleLibrariesForMediaUsers(setOf("mu-bob")).shouldBeRight()
                        .canAccess(harness.serverId, "3") shouldBe false
                }
            }
        }

        test("rejects invalid incrementalMaxPages, snapshotRetentionDays, and compactionInterval") {
            runTest {
                val repo = InMemoryLibraryRepository()
                val adapter = FakeMediaServerAdapter()
                shouldThrow<IllegalArgumentException> {
                    LibraryStatsCollector(adapter, { "srv-1".right() }, repo, this, incrementalMaxPages = 0)
                }
                shouldThrow<IllegalArgumentException> {
                    LibraryStatsCollector(adapter, { "srv-1".right() }, repo, this, snapshotRetentionDays = 0)
                }
                shouldThrow<IllegalArgumentException> {
                    LibraryStatsCollector(adapter, { "srv-1".right() }, repo, this, compactionInterval = 0.seconds)
                }
            }
        }

        test("TimelineEvent runs incremental fetchRecentLibraryItems, emits LibraryItemAdded, and snapshots only on change") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
                val repo = InMemoryLibraryRepository()
                val webhookEvents = mutableListOf<WebhookEvent>()
                val emitter = WebhookEmitter { webhookEvents.add(it) }
                val serverId = "srv-1"

                val baseClockSec = 1_700_000_000L
                val clockMs = AtomicLong(baseClockSec * 1_000L)

                val initialMovies =
                    (1..6).map { idx ->
                        movieItem(
                            ratingKey = "m-$idx",
                            sectionKey = "1",
                            sizeBytes = 10_000L,
                            durationMs = 1_000L,
                            addedAtSec = baseClockSec - (10_000L + idx * 100L),
                        )
                    }
                var currentMovies = initialMovies

                val adapter =
                    FakeMediaServerAdapter(
                        eventsFlow = eventStream,
                        sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                        countHandler = { _, _ -> currentMovies.size.right() },
                        itemsHandler = { _, start, size, _ ->
                            val slice = currentMovies.drop(start).take(size)
                            LibraryItemsPage(totalSize = currentMovies.size, offset = start, items = slice).right()
                        },
                        recentItemsHandler = { _, start, size, _ ->
                            val sorted = currentMovies.sortedByDescending { it.addedAtEpochSeconds ?: 0L }
                            val slice = sorted.drop(start).take(size)
                            LibraryItemsPage(totalSize = sorted.size, offset = start, items = slice).right()
                        },
                    )

                val seq = AtomicInteger(1)
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { serverId.right() },
                        libraryRepository = repo,
                        scope = scope,
                        pageSize = 2,
                        incrementalMaxPages = 2,
                        timelineDebounceWindow = 10.seconds,
                        timelineMaxWait = 30.seconds,
                        clock = { clockMs.get() },
                        idGenerator = { "inc-snap-${seq.getAndIncrement()}" },
                        webhookEmitter = emitter,
                    )

                // 1) Initial baseline deep sync caches all 6 movies across 3 pages and creates 1 snapshot
                collector.syncDeep(sectionKeyFilter = "1").shouldBeRight()
                adapter.itemsCalls shouldHaveSize 3
                adapter.recentItemsCalls.shouldBeEmpty()
                val baselineSnapshot = repo.findSnapshots(serverId, "1").shouldBeRight().single()
                val baselineAggregates = baselineSnapshot.aggregatesJson

                adapter.itemsCalls.clear()
                adapter.recentItemsCalls.clear()
                webhookEvents.clear()

                collector.start()
                try {
                    runCurrent()

                    // 2) TimelineEvent with NO changes (all items already cached & older than lookback):
                    //    stops after 1 page of fetchRecentLibraryItems, does NOT full-scan, does NOT insert snapshot
                    clockMs.addAndGet(600_000L)
                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "m-1", sectionId = "1"))
                    advanceTimeBy(10.seconds)
                    runCurrent()

                    adapter.itemsCalls.shouldBeEmpty()
                    adapter.recentItemsCalls shouldContainExactly listOf(Triple("1", 0, null))
                    repo.findSnapshots(serverId, "1").shouldBeRight() shouldHaveSize 1
                    webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>().shouldBeEmpty()

                    // 3) Add a new movie m-7 with recent addedAt and emit TimelineEvent ->
                    //    bounded fetchRecentLibraryItems (page 0 has new item, page 1 is all cached & older -> stops at 2 pages)
                    //    emits LibraryItemAdded for m-7 only, updates section size, inserts 2nd snapshot reusing aggregatesJson!
                    adapter.recentItemsCalls.clear()
                    webhookEvents.clear()
                    clockMs.addAndGet(600_000L)
                    val newMovie =
                        movieItem(
                            ratingKey = "m-7",
                            sectionKey = "1",
                            sizeBytes = 25_000L,
                            durationMs = 2_000L,
                            addedAtSec = clockMs.get() / 1_000L,
                        )
                    currentMovies = currentMovies + newMovie

                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "m-7", sectionId = "1"))
                    advanceTimeBy(10.seconds)
                    runCurrent()

                    adapter.itemsCalls.shouldBeEmpty()
                    adapter.recentItemsCalls shouldContainExactly listOf(Triple("1", 0, null), Triple("1", 2, null))
                    val addedEvents = webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>()
                    addedEvents shouldHaveSize 1
                    addedEvents.single().ratingKey shouldBe "m-7"
                    addedEvents.single().addedCount shouldBe 1

                    val updatedSection = repo.findSection(serverId, "1").shouldBeRight().shouldNotBeNull()
                    updatedSection.itemCount shouldBe 7
                    updatedSection.totalSizeBytes shouldBe 85_000L
                    updatedSection.totalDurationMs shouldBe 8_000L

                    val snapsAfterAdd = repo.findSnapshots(serverId, "1").shouldBeRight()
                    snapsAfterAdd shouldHaveSize 2
                    snapsAfterAdd.first().itemCount shouldBe 7
                    snapsAfterAdd.first().totalSizeBytes shouldBe 85_000L
                    snapsAfterAdd.first().aggregatesJson shouldBe baselineAggregates
                } finally {
                    collector.stop()
                }
            }
        }

        test("syncTimelineIncremental caps pagination at incrementalMaxPages and works end-to-end with SQLite repository") {
            createCollectorHarness().use { harness ->
                runTest {
                    val webhookEvents = mutableListOf<WebhookEvent>()
                    val emitter = WebhookEmitter { webhookEvents.add(it) }
                    val baseClockSec = 1_700_000_000L
                    harness.clockMs.set(baseClockSec * 1_000L)

                    var currentMovies =
                        (1..4).map { idx ->
                            movieItem(
                                ratingKey = "m-$idx",
                                sectionKey = "1",
                                sizeBytes = 10_000L,
                                durationMs = 1_000L,
                                addedAtSec = baseClockSec - (10_000L + idx * 100L),
                            )
                        }

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> currentMovies.size.right() },
                            itemsHandler = { _, start, size, _ ->
                                val slice = currentMovies.drop(start).take(size)
                                LibraryItemsPage(totalSize = currentMovies.size, offset = start, items = slice).right()
                            },
                            recentItemsHandler = { _, start, size, _ ->
                                val sorted = currentMovies.sortedByDescending { it.addedAtEpochSeconds ?: 0L }
                                val slice = sorted.drop(start).take(size)
                                LibraryItemsPage(totalSize = sorted.size, offset = start, items = slice).right()
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            pageSize = 2,
                            incrementalMaxPages = 2,
                            clock = { harness.clockMs.get() },
                            webhookEmitter = emitter,
                        )

                    collector.syncDeep(sectionKeyFilter = "1").shouldBeRight()
                    adapter.itemsCalls.clear()
                    adapter.recentItemsCalls.clear()
                    webhookEvents.clear()

                    // Unchanged section -> 0 snapshots created
                    harness.clockMs.addAndGet(600_000L)
                    val unchanged = collector.syncTimelineIncremental("1").shouldBeRight()
                    unchanged.mode shouldBe LibrarySyncMode.FAST
                    unchanged.snapshotsCreated shouldBe 0
                    adapter.recentItemsCalls shouldHaveSize 1

                    // Burst of 6 brand new movies across 3+ pages -> capped at incrementalMaxPages (2 pages = 4 items)
                    adapter.recentItemsCalls.clear()
                    harness.clockMs.addAndGet(600_000L)
                    val burstMovies =
                        (5..10).map { idx ->
                            movieItem(
                                ratingKey = "m-$idx",
                                sectionKey = "1",
                                sizeBytes = 15_000L,
                                durationMs = 2_000L,
                                addedAtSec = harness.clockMs.get() / 1_000L + idx,
                            )
                        }
                    currentMovies = currentMovies + burstMovies

                    val burstSummary = collector.syncTimelineIncremental("1").shouldBeRight()
                    burstSummary.mode shouldBe LibrarySyncMode.FAST
                    burstSummary.totalItemsSynced shouldBe 4
                    burstSummary.snapshotsCreated shouldBe 1
                    adapter.itemsCalls.shouldBeEmpty()
                    adapter.recentItemsCalls shouldHaveSize 2
                    webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>() shouldHaveSize 4

                    val updatedSection = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull()
                    updatedSection.itemCount shouldBe 10
                    updatedSection.totalSizeBytes shouldBe (4 * 10_000L + 4 * 15_000L)
                }
            }
        }

        test("syncTimelineIncremental falls back to deep scan when section has never completed a deep scan and reports failures") {
            createCollectorHarness().use { harness ->
                runTest {
                    val webhookEvents = mutableListOf<WebhookEvent>()
                    val emitter = WebhookEmitter { webhookEvents.add(it) }
                    val movies = listOf(movieItem("m-1", sizeBytes = 5_000L), movieItem("m-2", sizeBytes = 7_000L))
                    var failRecent = false

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> movies.size.right() },
                            itemsHandler = { _, _, _, _ ->
                                LibraryItemsPage(totalSize = movies.size, offset = 0, items = movies).right()
                            },
                            recentItemsHandler = { _, _, _, _ ->
                                if (failRecent) {
                                    MiruError.UpstreamUnavailable("plex", "timeout").left()
                                } else {
                                    LibraryItemsPage(totalSize = movies.size, offset = 0, items = movies).right()
                                }
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            webhookEmitter = emitter,
                        )

                    // Missing section -> NotFound + LibrarySyncFailed
                    collector.syncTimelineIncremental("999").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                    webhookEvents.filterIsInstance<WebhookEvent.LibrarySyncFailed>() shouldHaveSize 1

                    // Unsynced section -> falls back to deep scan (fetchLibraryItems, not fetchRecentLibraryItems)
                    webhookEvents.clear()
                    val fallbackSummary = collector.syncTimelineIncremental("1").shouldBeRight()
                    fallbackSummary.mode shouldBe LibrarySyncMode.DEEP
                    fallbackSummary.totalItemsSynced shouldBe 2
                    fallbackSummary.snapshotsCreated shouldBe 1
                    adapter.itemsCalls shouldHaveSize 1
                    adapter.recentItemsCalls.shouldBeEmpty()

                    // Upstream failure during subsequent incremental sync -> Left + LibrarySyncFailed
                    failRecent = true
                    webhookEvents.clear()
                    collector.syncTimelineIncremental("1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    webhookEvents.filterIsInstance<WebhookEvent.LibrarySyncFailed>() shouldHaveSize 1
                }
            }
        }

        test("periodic full syncDeep compacts old library_snapshots once per compactionInterval and skips targeted scans") {
            createCollectorHarness().use { harness ->
                runTest {
                    val dayMs = 86_400_000L
                    val nowDay = 200L
                    harness.clockMs.set(nowDay * dayMs + 12L * 3_600_000L)

                    harness.libraryRepository
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = harness.serverId,
                                sectionKey = "1",
                                title = "Movies",
                                sectionType = "movie",
                                itemCount = 1,
                                leafCount = 1,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    // Seed 3 snapshots on an old day (40 days ago) and 2 on a recent day (5 days ago)
                    val oldDay = nowDay - 40L
                    val recentDay = nowDay - 5L
                    listOf(
                        LibrarySnapshotRecord("old-1", harness.serverId, "1", oldDay * dayMs + 1_000L, 10, 0, 10, 100L, 10L),
                        LibrarySnapshotRecord("old-2", harness.serverId, "1", oldDay * dayMs + 2_000L, 11, 0, 11, 110L, 11L),
                        LibrarySnapshotRecord("old-3", harness.serverId, "1", oldDay * dayMs + 3_000L, 12, 0, 12, 120L, 12L),
                        LibrarySnapshotRecord("rec-1", harness.serverId, "1", recentDay * dayMs + 1_000L, 13, 0, 13, 130L, 13L),
                        LibrarySnapshotRecord("rec-2", harness.serverId, "1", recentDay * dayMs + 2_000L, 14, 0, 14, 140L, 14L),
                    ).forEach { harness.libraryRepository.insertSnapshot(it).shouldBeRight() }

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, _, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(movieItem("m-1"))).right()
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            snapshotRetentionDays = 30,
                            compactionInterval = 24.hours,
                        )

                    // Targeted single-section syncDeep does NOT compact old snapshots
                    collector.syncDeep(sectionKeyFilter = "1").shouldBeRight()
                    harness.libraryRepository
                        .findSnapshots(harness.serverId, "1", limit = 20)
                        .shouldBeRight()
                        .map { it.id }
                        .filter { it.startsWith("old-") } shouldHaveSize 3

                    // Full syncDeep (sectionKeyFilter = null) triggers compaction: 3 old rows -> 1 (old-3), recent rows kept!
                    harness.clockMs.addAndGet(1_000L)
                    collector.syncDeep(sectionKeyFilter = null).shouldBeRight()
                    val afterFirstCompact =
                        harness.libraryRepository.findSnapshots(harness.serverId, "1", limit = 20).shouldBeRight().map { it.id }
                    afterFirstCompact.filter { it.startsWith("old-") } shouldContainExactly listOf("old-3")
                    afterFirstCompact.filter { it.startsWith("rec-") } shouldHaveSize 2

                    // Seed another old duplicate; within 24h compactionInterval, full syncDeep skips compaction
                    harness.libraryRepository
                        .insertSnapshot(
                            LibrarySnapshotRecord("old-4", harness.serverId, "1", oldDay * dayMs + 4_000L, 15, 0, 15, 150L, 15L),
                        ).shouldBeRight()
                    harness.clockMs.addAndGet(6L * 3_600_000L)
                    collector.syncDeep(sectionKeyFilter = null).shouldBeRight()
                    harness.libraryRepository
                        .findSnapshots(harness.serverId, "1", limit = 20)
                        .shouldBeRight()
                        .map { it.id }
                        .filter { it.startsWith("old-") } shouldHaveSize 2

                    // After 24h compactionInterval elapses, full syncDeep runs compaction again -> only old-4 remains for oldDay
                    harness.clockMs.addAndGet(24L * 3_600_000L)
                    collector.syncDeep(sectionKeyFilter = null).shouldBeRight()
                    harness.libraryRepository
                        .findSnapshots(harness.serverId, "1", limit = 20)
                        .shouldBeRight()
                        .map { it.id }
                        .filter { it.startsWith("old-") } shouldContainExactly listOf("old-4")

                    // Direct compactOldSnapshots() call returns 0 when already compacted
                    collector.compactOldSnapshots().shouldBeRight() shouldBe 0
                }
            }
        }

        test("syncDeep persists enriched metadata and enrichMetadataIfNeeded backfills only when metadata_synced_at_ms is null") {
            createCollectorHarness().use { harness ->
                runTest {
                    val movie =
                        LibraryItemInfo(
                            ratingKey = "meta-1",
                            sectionKey = "1",
                            mediaType = MediaType.MOVIE,
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_300_000L,
                            fileSizeBytes = 10_000_000_000L,
                            addedAtEpochSeconds = 1_700_000_000L,
                            genres = listOf("Sci-Fi", "Adventure"),
                            directors = listOf("Denis Villeneuve"),
                            cast = listOf("Timothée Chalamet", "Rebecca Ferguson"),
                            studio = "Warner Bros.",
                        )
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, start, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = start, items = listOf(movie)).right()
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                        )

                    // Seed a pre-V33 unenriched item (metadataSyncedAtMs = null)
                    harness.libraryRepository
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "meta-1",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    addedAtMs = 1_700_000_000_000L,
                                    updatedAtMs = 1_700_000_000_000L,
                                ),
                            ),
                        ).shouldBeRight()

                    // enrichMetadataIfNeeded detects pending items and runs deep sync
                    val enrichedSummary = collector.enrichMetadataIfNeeded().shouldBeRight().shouldNotBeNull()
                    enrichedSummary.totalItemsSynced shouldBe 1
                    adapter.itemsCalls shouldHaveSize 1

                    val cached = harness.libraryRepository.findRecentlyAdded(harness.serverId, "1", limit = 10).shouldBeRight().single()
                    cached.genres shouldContainExactly listOf("Sci-Fi", "Adventure")
                    cached.directors shouldContainExactly listOf("Denis Villeneuve")
                    cached.cast shouldContainExactly listOf("Timothée Chalamet", "Rebecca Ferguson")
                    cached.studio shouldBe "Warner Bros."
                    cached.metadataSyncedAtMs.shouldNotBeNull()

                    // Second enrichMetadataIfNeeded is a no-op (returns null, zero upstream calls)
                    adapter.itemsCalls.clear()
                    collector.enrichMetadataIfNeeded().shouldBeRight() shouldBe null
                    adapter.itemsCalls.shouldBeEmpty()
                }
            }
        }

        test("enrichMetadataIfNeeded scans only sections with unenriched items and skips already-enriched sections") {
            createCollectorHarness().use { harness ->
                runTest {
                    val sections =
                        listOf(
                            LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                            LibrarySectionInfo("2", "Anime", LibrarySectionType.MOVIE),
                        )
                    val animeMovie =
                        LibraryItemInfo(
                            ratingKey = "anime-1",
                            sectionKey = "2",
                            mediaType = MediaType.MOVIE,
                            title = "Spirited Away",
                            year = 2001,
                            durationMs = 7_500_000L,
                            fileSizeBytes = 5_000_000_000L,
                            addedAtEpochSeconds = 1_700_000_000L,
                            genres = listOf("Animation", "Fantasy"),
                            studio = "Studio Ghibli",
                        )
                    val fetchedSections = mutableListOf<String>()
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = sections.right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { sectionKey, start, _, _ ->
                                fetchedSections += sectionKey
                                val items = if (sectionKey == "2") listOf(animeMovie) else emptyList()
                                LibraryItemsPage(totalSize = items.size, offset = start, items = items).right()
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                        )

                    harness.libraryRepository
                        .upsertMediaItems(
                            listOf(
                                // Section 1 is already enriched
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "movie-1",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Arrival",
                                    year = 2016,
                                    addedAtMs = 1_700_000_000_000L,
                                    updatedAtMs = 1_700_000_000_000L,
                                    genres = listOf("Sci-Fi"),
                                    metadataSyncedAtMs = 1_700_000_000_000L,
                                ),
                                // Section 2 needs enrichment
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "anime-1",
                                    sectionKey = "2",
                                    mediaType = "movie",
                                    title = "Spirited Away",
                                    year = 2001,
                                    addedAtMs = 1_700_000_000_000L,
                                    updatedAtMs = 1_700_000_000_000L,
                                    metadataSyncedAtMs = null,
                                ),
                            ),
                        ).shouldBeRight()

                    val summary = collector.enrichMetadataIfNeeded().shouldBeRight().shouldNotBeNull()
                    summary.syncedSections shouldBe 1
                    summary.totalItemsSynced shouldBe 1
                    fetchedSections shouldContainExactly listOf("2")

                    val enriched = harness.libraryRepository.findRecentlyAdded(harness.serverId, "2", limit = 5).shouldBeRight().single()
                    enriched.studio shouldBe "Studio Ghibli"
                    enriched.metadataSyncedAtMs.shouldNotBeNull()
                }
            }
        }

        test("syncDeep propagates show genres, studio, and cast onto cached episodes and invokes onDeepSyncCompleted") {
            createCollectorHarness().use { harness ->
                runTest {
                    val show =
                        LibraryItemInfo(
                            ratingKey = "show-100",
                            sectionKey = "2",
                            mediaType = MediaType.SHOW,
                            title = "Ted Lasso",
                            year = 2020,
                            genres = listOf("Comedy", "Drama"),
                            cast = listOf("Jason Sudeikis", "Hannah Waddingham"),
                            studio = "Apple TV+",
                        )
                    val ep1 =
                        LibraryItemInfo(
                            ratingKey = "ep-101",
                            sectionKey = "2",
                            mediaType = MediaType.EPISODE,
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Ted Lasso",
                            grandparentRatingKey = "show-100",
                            durationMs = 1_800_000L,
                            fileSizeBytes = 1_500_000_000L,
                            addedAtEpochSeconds = 1_700_000_000L,
                            directors = listOf("Tom Marshall"),
                        )
                    val ep2 =
                        LibraryItemInfo(
                            ratingKey = "ep-102",
                            sectionKey = "2",
                            mediaType = MediaType.EPISODE,
                            title = "Biscuits",
                            parentTitle = "Season 1",
                            grandparentTitle = "Ted Lasso",
                            grandparentRatingKey = "show-100",
                            durationMs = 1_800_000L,
                            fileSizeBytes = 1_500_000_000L,
                            addedAtEpochSeconds = 1_700_001_000L,
                        )
                    var deepSyncCallbacks = 0
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW -> 1.right()
                                    LibraryItemType.SEASON -> 1.right()
                                    LibraryItemType.EPISODE -> 1.right()
                                    else -> 0.right()
                                }
                            },
                            itemsHandler = { _, start, _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW ->
                                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(show)).right()
                                    LibraryItemType.EPISODE ->
                                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(ep1)).right()
                                    else -> error("Unexpected itemType $itemType")
                                }
                            },
                            recentItemsHandler = { _, start, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = start, items = listOf(ep2)).right()
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            onDeepSyncCompleted = { deepSyncCallbacks++ },
                        )

                    val summary = collector.syncDeep().shouldBeRight()
                    summary.totalItemsSynced shouldBe 1
                    deepSyncCallbacks shouldBe 1

                    val cachedEp1 = harness.libraryRepository.findRecentlyAdded(harness.serverId, "2", limit = 10).shouldBeRight().single()
                    cachedEp1.ratingKey shouldBe "ep-101"
                    cachedEp1.genres shouldContainExactly listOf("Comedy", "Drama")
                    cachedEp1.studio shouldBe "Apple TV+"
                    cachedEp1.cast shouldContainExactly listOf("Jason Sudeikis", "Hannah Waddingham")
                    // Episode-level director is preserved
                    cachedEp1.directors shouldContainExactly listOf("Tom Marshall")
                    cachedEp1.metadataSyncedAtMs.shouldNotBeNull()

                    // Incremental timeline sync for a newly-added episode inherits sibling show metadata from cache
                    harness.clockMs.addAndGet(5_000L)
                    collector.syncTimelineIncremental("2").shouldBeRight()
                    val cachedItems = harness.libraryRepository.findRecentlyAdded(harness.serverId, "2", limit = 10).shouldBeRight()
                    val cachedEp2 = cachedItems.first { it.ratingKey == "ep-102" }
                    cachedEp2.genres shouldContainExactly listOf("Comedy", "Drama")
                    cachedEp2.studio shouldBe "Apple TV+"
                    cachedEp2.cast shouldContainExactly listOf("Jason Sudeikis", "Hannah Waddingham")
                    cachedEp2.metadataSyncedAtMs.shouldNotBeNull()
                }
            }
        }

        test("syncDeep continues episode sync gracefully when parent SHOW metadata fetch fails") {
            createCollectorHarness().use { harness ->
                runTest {
                    val ep1 =
                        LibraryItemInfo(
                            ratingKey = "ep-201",
                            sectionKey = "2",
                            mediaType = MediaType.EPISODE,
                            title = "Pilot",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "show-200",
                            addedAtEpochSeconds = 1_700_000_000L,
                        )
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, start, _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW ->
                                        MiruError.UpstreamUnavailable("plex", "temporary error").left()
                                    LibraryItemType.EPISODE ->
                                        LibraryItemsPage(totalSize = 1, offset = start, items = listOf(ep1)).right()
                                    else -> error("Unexpected itemType $itemType")
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                        )

                    val summary = collector.syncDeep().shouldBeRight()
                    summary.totalItemsSynced shouldBe 1
                    val cached = harness.libraryRepository.findRecentlyAdded(harness.serverId, "2", limit = 10).shouldBeRight().single()
                    cached.ratingKey shouldBe "ep-201"
                    cached.genres.shouldBeEmpty()
                }
            }
        }

        test("syncLibraryAccess invokes onLibrarySynced so cached library permissions invalidate immediately") {
            createCollectorHarness().use { harness ->
                runTest {
                    var invalidatedCount = 0
                    val adapter =
                        FakeMediaServerAdapter(
                            libraryAccessResult =
                                listOf(
                                    MediaUserLibraryAccess(
                                        externalUserId = "ext-user-1",
                                        allLibraries = false,
                                        sectionKeys = setOf("1"),
                                    ),
                                ).right(),
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            onLibrarySynced = { invalidatedCount++ },
                        )

                    collector.syncLibraryAccess().shouldBeRight() shouldBe 1
                    invalidatedCount shouldBe 1
                }
            }
        }

        test("timeline incremental syncs back off exponentially while upstream is failing and recover on success") {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
                val repo = InMemoryLibraryRepository()
                var failItems = true
                val itemFetches = AtomicInteger(0)

                val adapter =
                    FakeMediaServerAdapter(
                        sectionsResult = listOf(LibrarySectionInfo("6", "Movies", LibrarySectionType.MOVIE)).right(),
                        eventsFlow = eventStream,
                        countHandler = { _, _ -> 1.right() },
                        itemsHandler = { _, _, _, _ ->
                            itemFetches.incrementAndGet()
                            if (failItems) {
                                MiruError.UpstreamUnavailable("plex", "Request timeout has expired").left()
                            } else {
                                LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(movieItem("m-1"))).right()
                            }
                        },
                    )

                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        libraryRepository = repo,
                        scope = scope,
                        timelineDebounceWindow = 1.seconds,
                        timelineMaxWait = 2.seconds,
                        clock = { 1_000_000L + testScheduler.currentTime },
                        enablePeriodicLoop = false,
                    )

                collector.start()
                runCurrent()
                // Reset counter after initial bootstrap attempt so assertions isolate timeline backoff.
                itemFetches.set(0)

                // First timeline burst triggers 1 failed sync and activates 30s failure backoff.
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "10", sectionId = "6"))
                advanceTimeBy(1_500)
                runCurrent()
                itemFetches.get() shouldBe 1

                // Second burst 5s later (inside 30s backoff) is deferred without calling upstream.
                advanceTimeBy(5.seconds)
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "11", sectionId = "6"))
                advanceTimeBy(1_500)
                runCurrent()
                itemFetches.get() shouldBe 1

                // After the 30s backoff expires, the preserved dirty section automatically retries and resets backoff on success.
                failItems = false
                advanceTimeBy(30.seconds)
                runCurrent()
                itemFetches.get() shouldBe 2

                // Subsequent timeline events resume immediately without lingering backoff.
                eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "12", sectionId = "6"))
                advanceTimeBy(1_500)
                runCurrent()
                itemFetches.get() shouldBe 3

                collector.stop()
            }
        }

        test("skips excluded sections during fast, deep, explicit, and timeline syncs and syncs cleanly after re-enable") {
            runTest {
                createCollectorHarness().use { harness ->
                    val exclusionRepo = ExposedLibraryExclusionRepository(harness.dbHandle)
                    exclusionRepo.replaceForServer(harness.serverId, setOf("2"), 500L).shouldBeRight()

                    val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult =
                                listOf(
                                    LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE, count = 1),
                                    LibrarySectionInfo("2", "Home Videos", LibrarySectionType.MOVIE, count = 1),
                                ).right(),
                            eventsFlow = eventStream,
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { sectionKey, _, _, _ ->
                                val item = movieItem(if (sectionKey == "1") "m-1" else "m-2")
                                LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(item)).right()
                            },
                        )

                    val dispatcher = StandardTestDispatcher(testScheduler)
                    val scope = CoroutineScope(SupervisorJob() + dispatcher)
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = scope,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                            timelineDebounceWindow = 1.seconds,
                            timelineMaxWait = 2.seconds,
                            excludedSectionsProvider = { sid -> exclusionRepo.findByServer(sid).getOrNull().orEmpty() },
                        )

                    // Fast sync skips excluded section "2"
                    collector.syncFastCounts().shouldBeRight().syncedSections shouldBe 1
                    adapter.countCalls.map { it.first } shouldContainExactly listOf("1")

                    // Deep sync also skips excluded section "2"
                    adapter.itemsCalls.clear()
                    collector.syncDeep().shouldBeRight().syncedSections shouldBe 1
                    adapter.itemsCalls.map { it.first } shouldContainExactly listOf("1")

                    // Explicit single-section sync on excluded section returns 409 Conflict
                    collector.syncDeep(sectionKeyFilter = "2").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    collector.syncFastCounts(sectionKeyFilter = "2").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                    // Timeline events for excluded section "2" are dropped without calling upstream
                    adapter.itemsCalls.clear()
                    collector.start()
                    runCurrent()
                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "m-2", sectionId = "2"))
                    advanceTimeBy(3_000)
                    runCurrent()
                    adapter.itemsCalls.shouldBeEmpty()

                    // Stop the collector before re-enabling section "2" so syncInitial() cannot race replaceForServer/syncDeep.
                    collector.stop()
                    exclusionRepo.replaceForServer(harness.serverId, emptySet(), 600L).shouldBeRight()
                    collector.syncDeep(sectionKeyFilter = "2").shouldBeRight().syncedSections shouldBe 1
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().title shouldBe
                        "Home Videos"
                }
            }
        }

        test("syncDeep propagates show providerGuid onto episodes as grandparentProviderGuid without overwriting existing values") {
            runTest {
                createCollectorHarness().use { harness ->
                    val showMinimal =
                        movieItem("s-1", sectionKey = "2").copy(
                            mediaType = MediaType.SHOW,
                            title = "Breaking Bad",
                            providerGuid = "tmdb://1396",
                            genres = emptyList(),
                            directors = emptyList(),
                            cast = emptyList(),
                            studio = null,
                        )
                    val showEnriched =
                        movieItem("s-2", sectionKey = "2").copy(
                            mediaType = MediaType.SHOW,
                            title = "Better Call Saul",
                            providerGuid = "tvdb://273181",
                            genres = listOf("Drama"),
                        )
                    val episodeMissingGrandparentGuid =
                        movieItem("e-1", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            title = "Pilot",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "s-1",
                            grandparentProviderGuid = null,
                            genres = emptyList(),
                        )
                    val episodeWithGrandparentGuid =
                        movieItem("e-2", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            title = "Uno",
                            grandparentTitle = "Better Call Saul",
                            grandparentRatingKey = "s-2",
                            grandparentProviderGuid = "imdb://tt3032476",
                            genres = emptyList(),
                        )
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, _ -> 2.right() },
                            itemsHandler = { _, _, _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW ->
                                        LibraryItemsPage(
                                            totalSize = 2,
                                            offset = 0,
                                            items = listOf(showMinimal, showEnriched),
                                        ).right()
                                    else ->
                                        LibraryItemsPage(
                                            totalSize = 2,
                                            offset = 0,
                                            items = listOf(episodeMissingGrandparentGuid, episodeWithGrandparentGuid),
                                        ).right()
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    collector.syncDeep(sectionKeyFilter = "2").shouldBeRight().syncedSections shouldBe 1

                    val cached =
                        harness.libraryRepository
                            .findRecentlyAdded(harness.serverId, "2", limit = 10)
                            .shouldBeRight()
                            .associateBy { it.ratingKey }
                    cached["e-1"].shouldNotBeNull().grandparentProviderGuid shouldBe "tmdb://1396"
                    cached["e-2"].shouldNotBeNull().grandparentProviderGuid shouldBe "imdb://tt3032476"
                    cached["e-2"].shouldNotBeNull().grandparentExternalGuids shouldContainExactly
                        listOf("tvdb://273181", "imdb://tt3032476")
                    cached["e-2"].shouldNotBeNull().genres shouldContainExactly listOf("Drama")
                }
            }
        }

        test("syncDeep and incremental sync propagate all show TMDB, TVDB, and IMDb externalGuids onto episodes") {
            runTest {
                createCollectorHarness().use { harness ->
                    val showWithAllGuids =
                        movieItem("s-got", sectionKey = "2").copy(
                            mediaType = MediaType.SHOW,
                            title = "Game of Thrones",
                            providerGuid = "tmdb://1399",
                            externalGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947"),
                            genres = listOf("Drama"),
                            studio = "HBO",
                        )
                    val ep1 =
                        movieItem("ep-1", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            title = "Winter Is Coming",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "s-got",
                            addedAtEpochSeconds = 1_000L,
                            genres = emptyList(),
                            studio = null,
                        )
                    val ep2 =
                        movieItem("ep-2", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            title = "The Kingsroad",
                            grandparentTitle = "Game of Thrones",
                            grandparentRatingKey = "s-got",
                            addedAtEpochSeconds = 2_000L,
                            genres = emptyList(),
                            studio = null,
                        )
                    var includeSecondEpisode = false
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, _ -> (if (includeSecondEpisode) 2 else 1).right() },
                            itemsHandler = { _, _, _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW ->
                                        LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(showWithAllGuids)).right()
                                    else -> {
                                        val eps = if (includeSecondEpisode) listOf(ep2, ep1) else listOf(ep1)
                                        LibraryItemsPage(totalSize = eps.size, offset = 0, items = eps).right()
                                    }
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    collector.syncDeep(sectionKeyFilter = "2").shouldBeRight().syncedSections shouldBe 1

                    val expectedGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947")
                    val cachedAfterDeep =
                        harness.libraryRepository
                            .findRecentlyAdded(harness.serverId, "2", limit = 10)
                            .shouldBeRight()
                            .associateBy { it.ratingKey }
                    cachedAfterDeep["ep-1"].shouldNotBeNull().grandparentExternalGuids shouldContainExactly expectedGuids
                    for (guid in expectedGuids) {
                        val matches = harness.libraryRepository.findMediaByExternalGuid(guid, mediaType = "show").shouldBeRight()
                        matches.size shouldBe 1
                        matches.single().guids shouldContainExactly expectedGuids
                        matches.single().targets.map { it.ratingKey } shouldContainExactly listOf("s-got")
                    }

                    // Incremental sync inherits all show externalGuids onto newly added episodes
                    includeSecondEpisode = true
                    harness.clockMs.set(3_000_000L)
                    collector.syncTimelineIncremental(sectionKeyFilter = "2").shouldBeRight().syncedSections shouldBe 1

                    val cachedAfterInc =
                        harness.libraryRepository
                            .findRecentlyAdded(harness.serverId, "2", limit = 10)
                            .shouldBeRight()
                            .associateBy { it.ratingKey }
                    cachedAfterInc["ep-2"].shouldNotBeNull().grandparentProviderGuid shouldBe "tmdb://1399"
                    cachedAfterInc["ep-2"].shouldNotBeNull().grandparentExternalGuids shouldContainExactly expectedGuids
                }
            }
        }

        test("syncInitial runs one-time deep backfill when supportsMediaChildren is false and episodes lack indices") {
            createCollectorHarness().use { harness ->
                runTest {
                    harness.libraryRepository
                        .upsertSection(LibrarySectionRecord(harness.serverId, "2", "TV Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L))
                        .shouldBeRight()
                    harness.libraryRepository
                        .insertSnapshot(
                            LibrarySnapshotRecord("snap-pre-idx", harness.serverId, "2", 1_000L, 1, 1, 1, 1_000L, 6_000_000L),
                        ).shouldBeRight()
                    harness.libraryRepository
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "ep-1",
                                    sectionKey = "2",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    parentTitle = "Season 1",
                                    grandparentTitle = "Severance",
                                    grandparentRatingKey = "series-tmdb-95396",
                                    parentIndex = null,
                                    mediaIndex = null,
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()

                    val epWithIndices =
                        movieItem("ep-1", sectionKey = "2").copy(
                            mediaType = MediaType.EPISODE,
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Severance",
                            grandparentRatingKey = "series-tmdb-95396",
                            parentIndex = 1,
                            index = 1,
                        )
                    val adapter =
                        FakeMediaServerAdapter(
                            capabilities = MediaServerCapabilities.FULL.copy(supportsMediaChildren = false),
                            sectionsResult = listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, _, _, itemType ->
                                when (itemType) {
                                    LibraryItemType.SHOW -> LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()
                                    else -> LibraryItemsPage(totalSize = 1, offset = 0, items = listOf(epWithIndices)).right()
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    val first = collector.syncInitial().shouldBeRight()
                    first.mode shouldBe LibrarySyncMode.DEEP
                    val cached = harness.libraryRepository.findRecentlyAdded(harness.serverId, "2", limit = 10).shouldBeRight().single()
                    cached.parentIndex shouldBe 1
                    cached.mediaIndex shouldBe 1

                    // Subsequent startup skips deep scan now that indices are populated
                    val second = collector.syncInitial().shouldBeRight()
                    second.mode shouldBe LibrarySyncMode.FAST
                }
            }
        }

        test("R14: syncSectionDeep deduplicates overlapping items repeated across pages on mid-scan offset shift") {
            createCollectorHarness().use { harness ->
                runTest {
                    val m1 =
                        movieItem(
                            ratingKey = "m-1",
                            sectionKey = "1",
                            sizeBytes = 10_000L,
                            durationMs = 1_000L,
                            resolution = "4k",
                            videoCodec = "hevc",
                            audioCodec = "eac3",
                        )
                    val m2 =
                        movieItem(
                            ratingKey = "m-2",
                            sectionKey = "1",
                            sizeBytes = 20_000L,
                            durationMs = 2_000L,
                            resolution = "1080",
                            videoCodec = "h264",
                            audioCodec = "aac",
                        )
                    val m3 =
                        movieItem(
                            ratingKey = "m-3",
                            sectionKey = "1",
                            sizeBytes = 30_000L,
                            durationMs = 3_000L,
                            resolution = "720",
                            videoCodec = "av1",
                            audioCodec = "flac",
                        )

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 3.right() },
                            itemsHandler = { _, start, _, _ ->
                                when (start) {
                                    // Page 1 returns [m-1, m-2]; mid-scan insert shifts offset so Page 2 repeats m-2!
                                    0 -> LibraryItemsPage(totalSize = 4, offset = 0, items = listOf(m1, m2)).right()
                                    2 -> LibraryItemsPage(totalSize = 4, offset = 2, items = listOf(m2, m3)).right()
                                    else -> LibraryItemsPage(totalSize = 4, offset = start, items = emptyList()).right()
                                }
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            pageSize = 2,
                            clock = { harness.clockMs.get() },
                        )

                    val summary = collector.syncDeep(sectionKeyFilter = "1").shouldBeRight()
                    summary.totalItemsSynced shouldBe 3
                    summary.prunedItems shouldBe 0

                    val section = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull()
                    section.totalSizeBytes shouldBe 60_000L
                    section.totalDurationMs shouldBe 6_000L

                    val snap = harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight().single()
                    val agg = MiruJson.decodeFromString<LibraryAggregates>(snap.aggregatesJson!!)
                    agg.byResolution shouldContainExactly mapOf("4K" to 1, "1080p" to 1, "720p" to 1)
                    agg.byVideoCodec shouldContainExactly mapOf("HEVC" to 1, "H.264" to 1, "AV1" to 1)
                    agg.byAudioCodec shouldContainExactly mapOf("EAC3" to 1, "AAC" to 1, "FLAC" to 1)
                }
            }
        }

        test("L4: syncFastCounts and syncDeep run best-effort access writes at background priority and invoke onLibrarySynced once") {
            createCollectorHarness().use { harness ->
                runTest {
                    val observedPriorities = mutableListOf<app.hononeko.miru.persistence.port.WritePriority>()
                    val wrappedRepo =
                        object : app.hononeko.miru.persistence.repository.LibraryRepository by harness.libraryRepository {
                            override suspend fun replaceUserLibraryAccess(
                                serverId: String,
                                records: List<UserLibraryAccessRecord>,
                            ): Either<MiruError.PersistenceError, Unit> {
                                observedPriorities +=
                                    kotlin.coroutines.coroutineContext[app.hononeko.miru.persistence.port.DbWritePriorityContext]?.priority
                                        ?: app.hononeko.miru.persistence.port.WritePriority.HIGH
                                return harness.libraryRepository.replaceUserLibraryAccess(serverId, records)
                            }
                        }

                    var notifiedCount = 0
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            libraryAccessResult = listOf(MediaUserLibraryAccess("ext-1", allLibraries = true)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, start, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = start, items = listOf(movieItem("m-1"))).right()
                            },
                        )

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = wrappedRepo,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            onLibrarySynced = { notifiedCount++ },
                        )

                    collector.syncFastCounts().shouldBeRight()
                    notifiedCount shouldBe 1
                    observedPriorities shouldContainExactly listOf(app.hononeko.miru.persistence.port.WritePriority.BACKGROUND)

                    // Update grants so syncDeep exercises a real best-effort access write at background priority
                    adapter.libraryAccessResult =
                        listOf(MediaUserLibraryAccess("ext-1", allLibraries = false, sectionKeys = setOf("1"))).right()
                    collector.syncDeep().shouldBeRight()
                    notifiedCount shouldBe 2
                    observedPriorities shouldContainExactly
                        listOf(
                            app.hononeko.miru.persistence.port.WritePriority.BACKGROUND,
                            app.hononeko.miru.persistence.port.WritePriority.BACKGROUND,
                        )
                }
            }
        }

        test("syncInitial persists fast counts immediately, bootstraps unsnapshotted non-empty sections once, and skips restarts") {
            createCollectorHarness().use { harness ->
                runTest {
                    val exclusionRepo = ExposedLibraryExclusionRepository(harness.dbHandle)
                    exclusionRepo.replaceForServer(harness.serverId, setOf("4"), 500L).shouldBeRight()

                    val webhookEvents = mutableListOf<WebhookEvent>()
                    var notifiedCount = 0
                    var fastCountsVisibleBeforeDeep = false
                    var notifiedBeforeDeep = false

                    val sections =
                        mutableListOf(
                            LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                            LibrarySectionInfo("2", "Music", LibrarySectionType.ARTIST),
                            LibrarySectionInfo("3", "Empty Photos", LibrarySectionType.PHOTO),
                            LibrarySectionInfo("4", "Excluded", LibrarySectionType.MOVIE),
                        )
                    val trackItem =
                        LibraryItemInfo(
                            ratingKey = "track:1",
                            sectionKey = "2",
                            mediaType = MediaType.TRACK,
                            title = "Intro",
                            grandparentTitle = "Artist",
                            grandparentRatingKey = "artist:1",
                            durationMs = 200_000L,
                            fileSizeBytes = 12_000_000L,
                            audioCodec = "flac",
                            addedAtEpochSeconds = 1_700_000_000L,
                        )
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = sections.right(),
                            countHandler = { key, itemType ->
                                when (key to itemType) {
                                    "1" to null -> 2.right()
                                    "2" to LibraryItemType.ARTIST -> 1.right()
                                    "2" to LibraryItemType.ALBUM -> 1.right()
                                    "2" to LibraryItemType.TRACK -> 1.right()
                                    "3" to null -> 0.right()
                                    "5" to null -> 1.right()
                                    else -> 0.right()
                                }
                            },
                            itemsHandler = { key, start, _, itemType ->
                                if (!fastCountsVisibleBeforeDeep) {
                                    val moviesFast = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight()
                                    fastCountsVisibleBeforeDeep = moviesFast?.itemCount == 2 && moviesFast.totalSizeBytes == 0L
                                    notifiedBeforeDeep = notifiedCount == 1
                                }
                                when (key) {
                                    "1" ->
                                        LibraryItemsPage(
                                            totalSize = 2,
                                            offset = start,
                                            items = listOf(movieItem("m-1", "1", 5_000L), movieItem("m-2", "1", 7_000L)),
                                        ).right()
                                    "2" ->
                                        if (itemType == LibraryItemType.ARTIST) {
                                            LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()
                                        } else {
                                            LibraryItemsPage(totalSize = 1, offset = start, items = listOf(trackItem)).right()
                                        }
                                    "5" ->
                                        LibraryItemsPage(
                                            totalSize = 1,
                                            offset = start,
                                            items = listOf(movieItem("m-5", "5", 9_000L)),
                                        ).right()
                                    else -> error("Unexpected deep scan for section $key")
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            webhookEmitter = WebhookEmitter { webhookEvents.add(it) },
                            enablePeriodicLoop = false,
                            onLibrarySynced = { notifiedCount++ },
                            excludedSectionsProvider = { sid -> exclusionRepo.findByServer(sid).getOrNull().orEmpty() },
                            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                        )

                    // First syncInitial: fast counts committed & notified before deep scan; bootstraps "1" & "2" only
                    val first = collector.syncInitial().shouldBeRight()
                    first.mode shouldBe LibrarySyncMode.DEEP
                    first.syncedSections shouldBe 2
                    first.totalItemsSynced shouldBe 3
                    fastCountsVisibleBeforeDeep shouldBe true
                    notifiedBeforeDeep shouldBe true
                    notifiedCount shouldBe 2
                    adapter.itemsCalls.map { it.first }.distinct() shouldContainExactlyInAnyOrder listOf("1", "2")
                    webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>().shouldBeEmpty()

                    val movies = harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull()
                    movies.totalSizeBytes shouldBe 12_000L
                    val music = harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull()
                    music.totalSizeBytes shouldBe 12_000_000L
                    harness.libraryRepository.findSnapshots(harness.serverId, "3").shouldBeRight().shouldBeEmpty()
                    harness.libraryRepository.findSection(harness.serverId, "4").shouldBeRight() shouldBe null

                    // Subsequent restart stays fast-only with zero fetchLibraryItems calls
                    adapter.itemsCalls.clear()
                    val second = collector.syncInitial().shouldBeRight()
                    second.mode shouldBe LibrarySyncMode.FAST
                    second.syncedSections shouldBe 3
                    adapter.itemsCalls.shouldBeEmpty()

                    // Adding a new non-empty section "5" bootstraps ONLY "5" on next syncInitial
                    sections += LibrarySectionInfo("5", "Anime", LibrarySectionType.MOVIE)
                    adapter.sectionsResult = sections.toList().right()
                    val third = collector.syncInitial().shouldBeRight()
                    third.mode shouldBe LibrarySyncMode.DEEP
                    third.syncedSections shouldBe 1
                    adapter.itemsCalls.map { it.first } shouldContainExactly listOf("5")
                    harness.libraryRepository.findSection(harness.serverId, "5").shouldBeRight().shouldNotBeNull().totalSizeBytes shouldBe
                        9_000L
                }
            }
        }

        test("concurrent syncInitial calls deduplicate initial deep bootstrap and recover cleanly after transient failure") {
            createCollectorHarness().use { harness ->
                runTest {
                    var failDeep = true
                    val deepEntered = CompletableDeferred<Unit>()
                    val releaseDeep = CompletableDeferred<Unit>()
                    val deepCalls = AtomicInteger(0)

                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 1.right() },
                            itemsHandler = { _, start, _, _ ->
                                val call = deepCalls.incrementAndGet()
                                if (failDeep) {
                                    MiruError.UpstreamUnavailable("plex", "temporary error").left()
                                } else {
                                    if (call == 2) {
                                        deepEntered.complete(Unit)
                                        releaseDeep.await()
                                    }
                                    LibraryItemsPage(totalSize = 1, offset = start, items = listOf(movieItem("m-1", "1", 4_000L))).right()
                                }
                            },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    // Transient failure during Phase 2 preserves Phase 1 fast counts and leaves section unsnapshotted
                    collector.syncInitial().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull().itemCount shouldBe 1
                    harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight().shouldBeEmpty()

                    // Two concurrent syncInitial() calls recover and run the deep scan only once
                    failDeep = false
                    val firstJob = async { collector.syncInitial() }
                    deepEntered.await()
                    val secondJob = async { collector.syncInitial() }
                    runCurrent()
                    releaseDeep.complete(Unit)

                    val outcomes = listOf(firstJob.await().shouldBeRight(), secondJob.await().shouldBeRight())
                    outcomes.count { it.mode == LibrarySyncMode.DEEP } shouldBe 1
                    outcomes.count { it.mode == LibrarySyncMode.FAST } shouldBe 1
                    deepCalls.get() shouldBe 2
                    harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull().totalSizeBytes shouldBe
                        4_000L
                }
            }
        }

        test("unscoped TimelineEvent(sectionId = null) runs incremental sync across non-excluded sections with deep fallback and backoff") {
            runTest {
                val repo = InMemoryLibraryRepository()
                val serverId = "srv-1"
                val dispatcher = StandardTestDispatcher(testScheduler)
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val eventStream = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 32)
                val webhookEvents = mutableListOf<WebhookEvent>()
                var deepCompletedCallbacks = 0

                val baseClockSec = 1_700_000_000L
                val clockMs = AtomicLong(baseClockSec * 1_000L)

                var section1Items =
                    listOf(movieItem("m-1", "1", sizeBytes = 10_000L, durationMs = 1_000L, addedAtSec = baseClockSec - 10_000L))
                val section2Items =
                    listOf(movieItem("m-2", "2", sizeBytes = 20_000L, durationMs = 2_000L, addedAtSec = baseClockSec - 5_000L))
                var failSection1Recent = false

                val adapter =
                    FakeMediaServerAdapter(
                        eventsFlow = eventStream,
                        sectionsResult =
                            listOf(
                                LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                                LibrarySectionInfo("3", "Excluded", LibrarySectionType.MOVIE),
                            ).right(),
                        countHandler = { key, _ ->
                            when (key) {
                                "1" -> section1Items.size.right()
                                "2" -> section2Items.size.right()
                                else -> error("Unexpected count for excluded section $key")
                            }
                        },
                        itemsHandler = { key, start, size, _ ->
                            val list = if (key == "1") section1Items else section2Items
                            LibraryItemsPage(totalSize = list.size, offset = start, items = list.drop(start).take(size)).right()
                        },
                        recentItemsHandler = { key, start, size, _ ->
                            if (key == "1" && failSection1Recent) {
                                MiruError.UpstreamUnavailable("navidrome", "temporary failure").left()
                            } else {
                                val list =
                                    (if (key == "1") section1Items else section2Items).sortedByDescending {
                                        it.addedAtEpochSeconds ?: 0L
                                    }
                                LibraryItemsPage(totalSize = list.size, offset = start, items = list.drop(start).take(size)).right()
                            }
                        },
                    )

                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { serverId.right() },
                        libraryRepository = repo,
                        scope = scope,
                        timelineDebounceWindow = 1.seconds,
                        timelineMaxWait = 2.seconds,
                        clock = { clockMs.get() + testScheduler.currentTime },
                        webhookEmitter = WebhookEmitter { webhookEvents.add(it) },
                        enablePeriodicLoop = false,
                        onDeepSyncCompleted = { deepCompletedCallbacks++ },
                        excludedSectionsProvider = { setOf("3") },
                    )

                // Initial start bootstraps section "1"
                collector.start()
                try {
                    runCurrent()
                    adapter.itemsCalls.clear()
                    adapter.recentItemsCalls.clear()
                    webhookEvents.clear()
                    deepCompletedCallbacks = 0

                    // Add a new item in snapshotted section "1" AND introduce a brand-new unsnapshotted section "2"
                    clockMs.addAndGet(600_000L)
                    section1Items =
                        section1Items +
                        movieItem(
                            "m-1b",
                            "1",
                            sizeBytes = 15_000L,
                            durationMs = 1_500L,
                            addedAtSec = (clockMs.get() + testScheduler.currentTime) / 1_000L,
                        )
                    adapter.sectionsResult =
                        listOf(
                            LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                            LibrarySectionInfo("2", "Anime", LibrarySectionType.MOVIE),
                            LibrarySectionInfo("3", "Excluded", LibrarySectionType.MOVIE),
                        ).right()

                    // First unscoped TimelineEvent fails on section "1" -> activates backoff & requeues allSections
                    failSection1Recent = true
                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "scan", sectionId = null, metadataState = "finished"))
                    advanceTimeBy(1_500)
                    runCurrent()
                    // Section "2" deep fallback already succeeded, while section "1" failed and triggered requeue/backoff
                    val sec2 = repo.findSection(serverId, "2").shouldBeRight().shouldNotBeNull()
                    sec2.totalSizeBytes shouldBe 20_000L
                    deepCompletedCallbacks shouldBe 1

                    // Another unscoped event inside 30s backoff is deferred
                    val callsBeforeBackoff = adapter.recentItemsCalls.size
                    advanceTimeBy(5.seconds)
                    eventStream.emit(MediaServerEvent.TimelineEvent(itemId = "scan-2", sectionId = null, metadataState = "finished"))
                    advanceTimeBy(1_500)
                    runCurrent()
                    adapter.recentItemsCalls.size shouldBe callsBeforeBackoff

                    // After 30s backoff expires, requeued all-sections sync retries and incrementally updates section "1"
                    failSection1Recent = false
                    advanceTimeBy(30.seconds)
                    runCurrent()

                    val sec1 = repo.findSection(serverId, "1").shouldBeRight().shouldNotBeNull()
                    sec1.itemCount shouldBe 2
                    sec1.totalSizeBytes shouldBe 25_000L
                    webhookEvents.filterIsInstance<WebhookEvent.LibraryItemAdded>().map { it.ratingKey } shouldContainExactly
                        listOf("m-1b")
                    repo.findSection(serverId, "3").shouldBeRight() shouldBe null
                } finally {
                    collector.stop()
                }
            }
        }

        test("syncInitial skips Phase 2 deep bootstrap if server disconnects or changes between Phase 1 and Phase 2") {
            createCollectorHarness().use { harness ->
                runTest {
                    var activeServerId: Either<MiruError, String> = harness.serverId.right()
                    val adapter =
                        FakeMediaServerAdapter(
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> 2.right() },
                            itemsHandler = { _, _, _, _ -> error("Phase 2 deep scan must not run after server disconnect") },
                        )
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { activeServerId },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                            onLibrarySynced = {
                                // Simulate runtime disconnect between Phase 1 and Phase 2
                                activeServerId = MiruError.UpstreamUnavailable("plex", "disconnected").left()
                            },
                        )

                    val summary = collector.syncInitial().shouldBeRight()
                    summary.mode shouldBe LibrarySyncMode.FAST
                    summary.syncedSections shouldBe 1
                    adapter.itemsCalls.shouldBeEmpty()
                }
            }
        }

        test("MRU-377: deep sync derives counts without fetchLibraryCount for !hasFastSectionCounts and movies on fast servers") {
            createCollectorHarness().use { harness ->
                runTest {
                    val movie = movieItem("m-1", sectionKey = "1", sizeBytes = 5_000L, durationMs = 2_000L)
                    val fastMovieAdapter =
                        FakeMediaServerAdapter(
                            capabilities = MediaServerCapabilities.FULL.copy(hasFastSectionCounts = true),
                            sectionsResult = listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right(),
                            countHandler = { _, _ -> error("Movie deep sync must not pre-call fetchLibraryCount") },
                            itemsHandler = { _, start, _, _ ->
                                LibraryItemsPage(totalSize = 1, offset = start, items = listOf(movie)).right()
                            },
                        )
                    val fastCollector =
                        LibraryStatsCollector(
                            adapter = fastMovieAdapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )
                    fastCollector.syncDeep("1").shouldBeRight().totalItemsSynced shouldBe 1
                    fastMovieAdapter.countCalls.shouldBeEmpty()

                    // Now test a cursor-native !hasFastSectionCounts server across movies, shows, empty, and audiobooks
                    val cursorCalls = mutableListOf<Triple<String, LibraryItemType?, String?>>()
                    val shows =
                        listOf(
                            LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1"),
                            LibraryItemInfo("s-empty", "2", MediaType.SHOW, "Show With Zero Episodes"),
                        )
                    val episodes =
                        listOf(
                            movieItem("ep-1", "2", 100L, 1_000L).copy(
                                mediaType = MediaType.EPISODE,
                                grandparentRatingKey = "s-1",
                                parentIndex = 1,
                                index = 1,
                            ),
                            movieItem("ep-2", "2", 200L, 1_000L).copy(
                                mediaType = MediaType.EPISODE,
                                grandparentRatingKey = "s-1",
                                parentIndex = 1,
                                index = 2,
                            ),
                            movieItem("ep-3", "2", 300L, 1_000L).copy(
                                mediaType = MediaType.EPISODE,
                                grandparentRatingKey = "s-1",
                                parentIndex = null,
                                index = 3,
                            ),
                            movieItem("ep-orphan", "2", 400L, 1_000L).copy(
                                mediaType = MediaType.EPISODE,
                                grandparentRatingKey = null,
                                parentIndex = 2,
                                index = 1,
                            ),
                        )
                    val sections =
                        listOf(
                            LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE),
                            LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW),
                            LibrarySectionInfo("3", "Empty Photos", LibrarySectionType.PHOTO),
                            LibrarySectionInfo("4", "Audiobooks", LibrarySectionType.ARTIST, count = 27),
                        )
                    val siloLikeAdapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() = sections.right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) =
                                error("Deep sync must never call fetchLibraryCount when hasFastSectionCounts=false")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("Deep sync must use cursor pagination")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> {
                                cursorCalls += Triple(sectionKey, itemType, cursor)
                                return when (sectionKey to itemType) {
                                    "1" to null -> LibraryCursorPage(listOf(movie), nextCursor = null).right()
                                    "2" to LibraryItemType.SHOW -> LibraryCursorPage(shows, nextCursor = null).right()
                                    "2" to LibraryItemType.EPISODE ->
                                        if (cursor == null) {
                                            LibraryCursorPage(episodes.take(2), nextCursor = "ep-p2").right()
                                        } else {
                                            LibraryCursorPage(episodes.drop(2), nextCursor = null).right()
                                        }
                                    "3" to null -> LibraryCursorPage(emptyList(), nextCursor = null).right()
                                    "4" to LibraryItemType.ARTIST -> LibraryCursorPage(emptyList(), nextCursor = null).right()
                                    "4" to LibraryItemType.TRACK -> LibraryCursorPage(emptyList(), nextCursor = null).right()
                                    else -> error("Unexpected call: $sectionKey / $itemType")
                                }
                            }
                        }

                    val collector =
                        LibraryStatsCollector(
                            adapter = siloLikeAdapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            pageSize = 2,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                        )
                    val summary = collector.syncDeep().shouldBeRight()
                    summary.syncedSections shouldBe 4
                    summary.totalItemsSynced shouldBe 5

                    // Each catalog stream walked exactly once
                    cursorCalls shouldContainExactly
                        listOf(
                            Triple("1", null, null),
                            Triple("2", LibraryItemType.SHOW, null),
                            Triple("2", LibraryItemType.EPISODE, null),
                            Triple("2", LibraryItemType.EPISODE, "ep-p2"),
                            Triple("3", null, null),
                            Triple("4", LibraryItemType.ARTIST, null),
                            Triple("4", LibraryItemType.TRACK, null),
                        )

                    val showSec = harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull()
                    showSec.itemCount shouldBe 2
                    showSec.childCount shouldBe 1
                    showSec.leafCount shouldBe 4
                    val emptySec = harness.libraryRepository.findSection(harness.serverId, "3").shouldBeRight().shouldNotBeNull()
                    emptySec.itemCount shouldBe 0
                    emptySec.leafCount shouldBe 0
                    val audioSec = harness.libraryRepository.findSection(harness.serverId, "4").shouldBeRight().shouldNotBeNull()
                    audioSec.itemCount shouldBe 0
                    audioSec.childCount shouldBe 0
                    audioSec.leafCount shouldBe 27
                }
            }
        }

        test("MRU-377: incremental sync on !hasFastSectionCounts derives counts from cache without full count walks") {
            createCollectorHarness().use { harness ->
                runTest {
                    val baseSec = 1_700_000_000L
                    harness.clockMs.set(baseSec * 1_000L)
                    val shows =
                        listOf(
                            LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1"),
                            LibraryItemInfo("s-empty", "2", MediaType.SHOW, "Empty Show"),
                        )
                    val ep1 =
                        movieItem("ep-1", "2", 100L, 1_000L, addedAtSec = baseSec - 10_000L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-1",
                            parentIndex = 1,
                            index = 1,
                        )
                    val ep2 =
                        movieItem("ep-2", "2", 250L, 2_000L, addedAtSec = baseSec + 100L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-1",
                            parentIndex = 2,
                            index = 1,
                        )
                    var recentItems = listOf(ep1)
                    val adapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) =
                                error("Incremental sync must never call fetchLibraryCount when hasFastSectionCounts=false")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("Must use cursor pagination")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                when (itemType) {
                                    LibraryItemType.SHOW -> LibraryCursorPage(shows, nextCursor = null).right()
                                    else -> LibraryCursorPage(recentItems, nextCursor = null).right()
                                }
                            override suspend fun fetchRecentLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                LibraryCursorPage(recentItems, nextCursor = null).right()
                        }
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    collector.syncDeep("2").shouldBeRight()
                    harness.clockMs.addAndGet(600_000L)

                    // No-op incremental sync keeps itemCount=2 (including 0-episode show) and creates 0 snapshots
                    val unchanged = collector.syncTimelineIncremental("2").shouldBeRight()
                    unchanged.snapshotsCreated shouldBe 0
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2

                    // Adding ep-2 in Season 2 updates childCount and leafCount from media_items_cache and writes 1 snapshot
                    recentItems = listOf(ep2, ep1)
                    harness.clockMs.addAndGet(600_000L)
                    val changed = collector.syncTimelineIncremental("2").shouldBeRight()
                    changed.snapshotsCreated shouldBe 1
                    val updated = harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull()
                    updated.itemCount shouldBe 2
                    updated.childCount shouldBe 2
                    updated.leafCount shouldBe 2
                    updated.totalSizeBytes shouldBe 350L
                }
            }
        }

        test("MRU-377: cursor cycle aborts deep sync without pruning cached items or corrupting snapshots") {
            createCollectorHarness().use { harness ->
                runTest {
                    var cycleMode = false
                    val m1 = movieItem("m-1", sizeBytes = 100L)
                    val m2 = movieItem("m-2", sizeBytes = 200L)
                    val adapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) = error("unused")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("unused")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                if (!cycleMode) {
                                    LibraryCursorPage(listOf(m1, m2), nextCursor = null).right()
                                } else {
                                    when (cursor) {
                                        null -> LibraryCursorPage(listOf(m1), nextCursor = "c1").right()
                                        "c1" -> LibraryCursorPage(listOf(m2), nextCursor = "c2").right()
                                        "c2" -> LibraryCursorPage(listOf(m1), nextCursor = "c1").right()
                                        else -> error("Infinite loop reached cursor=$cursor")
                                    }
                                }
                        }
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    collector.syncDeep("1").shouldBeRight()
                    val beforeSnapshots = harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight()
                    beforeSnapshots shouldHaveSize 1

                    cycleMode = true
                    harness.clockMs.addAndGet(30_000L)
                    collector.syncDeep("1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    harness.libraryRepository.findSnapshots(harness.serverId, "1").shouldBeRight() shouldBe beforeSnapshots
                    harness.libraryRepository
                        .findRecentlyAdded(harness.serverId, "1", limit = 10)
                        .shouldBeRight()
                        .map { it.ratingKey }
                        .toSet() shouldBe setOf("m-1", "m-2")
                }
            }
        }

        test("MRU-377: empty mapped pages advance cursor in deep and incremental syncs, and endless empty pages abort safely") {
            createCollectorHarness().use { harness ->
                runTest {
                    val m1 = movieItem("m-1", sizeBytes = 100L, addedAtSec = 1_700_000_000L)
                    val m2 = movieItem("m-2", sizeBytes = 200L, addedAtSec = 1_700_000_100L)
                    var endlessEmptyMode = false
                    var emptyCounter = 0
                    val adapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)).right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) = error("unused")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("unused")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                if (endlessEmptyMode) {
                                    emptyCounter++
                                    LibraryCursorPage(emptyList(), nextCursor = "empty-$emptyCounter").right()
                                } else {
                                    when (cursor) {
                                        null -> LibraryCursorPage(emptyList(), nextCursor = "p2").right()
                                        "p2" -> LibraryCursorPage(listOf(m1, m2), nextCursor = null).right()
                                        else -> error("Unexpected cursor $cursor")
                                    }
                                }
                            override suspend fun fetchRecentLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                when (cursor) {
                                    null -> LibraryCursorPage(emptyList(), nextCursor = "inc-p2").right()
                                    "inc-p2" ->
                                        LibraryCursorPage(
                                            listOf(movieItem("m-3", sizeBytes = 300L, addedAtSec = 1_700_000_200L)),
                                            nextCursor = null,
                                        ).right()
                                    else -> error("Unexpected cursor $cursor")
                                }
                        }
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            incrementalMaxPages = 2,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    // Deep sync continues past empty mapped page 1 and syncs m-1 and m-2 from page 2
                    val deep = collector.syncDeep("1").shouldBeRight()
                    deep.totalItemsSynced shouldBe 2
                    deep.prunedItems shouldBe 0
                    harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2

                    // Incremental sync also continues past empty mapped page 1 and picks up m-3 on page 2
                    harness.clockMs.addAndGet(600_000L)
                    val inc = collector.syncTimelineIncremental("1").shouldBeRight()
                    inc.totalItemsSynced shouldBe 1
                    harness.libraryRepository.findSection(harness.serverId, "1").shouldBeRight().shouldNotBeNull().itemCount shouldBe 3

                    // Endless distinct-cursor empty pages abort cleanly with UpstreamUnavailable without pruning
                    endlessEmptyMode = true
                    harness.clockMs.addAndGet(30_000L)
                    collector.syncDeep("1").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    emptyCounter shouldBe 16
                    harness.libraryRepository
                        .findRecentlyAdded(harness.serverId, "1", limit = 10)
                        .shouldBeRight()
                        .map { it.ratingKey }
                        .toSet() shouldBe setOf("m-1", "m-2", "m-3")
                }
            }
        }

        test("MRU-377: incremental sync counts newly added shows accurately alongside empty shows and on cold restart") {
            createCollectorHarness().use { harness ->
                runTest {
                    val baseSec = 1_700_000_000L
                    harness.clockMs.set(baseSec * 1_000L)
                    val shows =
                        listOf(
                            LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1"),
                            LibraryItemInfo("s-empty", "2", MediaType.SHOW, "Empty Show"),
                        )
                    val ep1 =
                        movieItem("ep-1", "2", 100L, 1_000L, addedAtSec = baseSec - 10_000L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-1",
                            parentIndex = 1,
                            index = 1,
                        )
                    val epNewShow =
                        movieItem("ep-new-show", "2", 200L, 2_000L, addedAtSec = baseSec + 100L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-3",
                            parentIndex = 1,
                            index = 1,
                        )
                    val epEmptyShow =
                        movieItem("ep-empty-show", "2", 300L, 3_000L, addedAtSec = baseSec + 200L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-empty",
                            parentIndex = 1,
                            index = 1,
                        )
                    var recentItems = listOf(ep1)
                    val adapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) = error("unused")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("unused")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                if (itemType == LibraryItemType.SHOW) {
                                    LibraryCursorPage(shows, nextCursor = null).right()
                                } else {
                                    LibraryCursorPage(listOf(ep1), nextCursor = null).right()
                                }
                            override suspend fun fetchRecentLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> = LibraryCursorPage(recentItems, nextCursor = null).right()
                        }

                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )
                    // Deep sync: s-1 (populated) + s-empty (empty) => itemCount = 2
                    collector.syncDeep("2").shouldBeRight()
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2

                    // Adding an episode for a brand-new 3rd show s-3 => itemCount becomes 3 (not hidden by s-empty!)
                    recentItems = listOf(epNewShow, ep1)
                    harness.clockMs.addAndGet(600_000L)
                    collector.syncTimelineIncremental("2").shouldBeRight().snapshotsCreated shouldBe 1
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 3
                    harness.libraryRepository.findSnapshots(harness.serverId, "2").shouldBeRight().first().itemCount shouldBe 3

                    // Adding an episode for previously-empty s-empty => s-empty leaves tracked empty set, itemCount stays 3
                    recentItems = listOf(epEmptyShow, epNewShow, ep1)
                    harness.clockMs.addAndGet(600_000L)
                    collector.syncTimelineIncremental("2").shouldBeRight()
                    val afterEmptyPopulated = harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull()
                    afterEmptyPopulated.itemCount shouldBe 3
                    afterEmptyPopulated.leafCount shouldBe 3
                }
            }
        }

        test("MRU-377: cold restart disambiguates empty shows and fast count sync invalidates EmptyParentTracker") {
            runTest {
                val baseSec = 1_700_000_000L
                val ep1 =
                    movieItem("ep-1", "2", 100L, 1_000L, addedAtSec = baseSec - 10_000L).copy(
                        mediaType = MediaType.EPISODE,
                        grandparentRatingKey = "s-1",
                        parentIndex = 1,
                        index = 1,
                    )
                val epNewShow =
                    movieItem("ep-new-show", "2", 200L, 2_000L, addedAtSec = baseSec + 100L).copy(
                        mediaType = MediaType.EPISODE,
                        grandparentRatingKey = "s-3",
                        parentIndex = 1,
                        index = 1,
                    )
                val epEmptyShow =
                    movieItem("ep-empty-show", "2", 300L, 3_000L, addedAtSec = baseSec + 200L).copy(
                        mediaType = MediaType.EPISODE,
                        grandparentRatingKey = "s-empty",
                        parentIndex = 1,
                        index = 1,
                    )
                suspend fun seedColdShow(
                    harness: CollectorHarness,
                    snapId: String,
                    itemCount: Int,
                ) {
                    harness.libraryRepository
                        .upsertSection(
                            LibrarySectionRecord(harness.serverId, "2", "TV Shows", "show", itemCount, 1, 1, 100L, 1_000L, 1_000L, 1_000L),
                        ).shouldBeRight()
                    harness.libraryRepository
                        .insertSnapshot(LibrarySnapshotRecord(snapId, harness.serverId, "2", 1_000L, itemCount, 1, 1, 100L, 1_000L, "{}"))
                        .shouldBeRight()
                    harness.libraryRepository
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = harness.serverId,
                                    ratingKey = "ep-1",
                                    sectionKey = "2",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    grandparentRatingKey = "s-1",
                                    parentIndex = 1,
                                    mediaIndex = 1,
                                    addedAtMs = (baseSec - 10_000L) * 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()
                }
                var coldRecent = listOf(epNewShow, ep1)
                var remoteShowCount = 3
                val parentCountCalls = mutableListOf<LibraryItemType?>()
                val coldAdapter =
                    object : MediaServerAdapter, LibraryCatalogCapability {
                        override val serverType: String = "silo"
                        override val declaredCapabilities: MediaServerCapabilities =
                            MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                        override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                        override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                        override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                            error("unused")
                        override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                        override suspend fun fetchLibrarySections() =
                            listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                        override suspend fun fetchLibraryCount(
                            sectionKey: String,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, Int> {
                            if (itemType != LibraryItemType.SHOW) error("Must not walk episodes/seasons, got $itemType")
                            parentCountCalls += itemType
                            return remoteShowCount.right()
                        }
                        override suspend fun fetchLibraryItems(
                            sectionKey: String,
                            start: Int,
                            size: Int,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, LibraryItemsPage> = error("unused")
                        override suspend fun fetchLibraryItemsPage(
                            sectionKey: String,
                            cursor: String?,
                            size: Int,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, LibraryCursorPage> = error("unused")
                        override suspend fun fetchRecentLibraryItemsPage(
                            sectionKey: String,
                            cursor: String?,
                            size: Int,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, LibraryCursorPage> = LibraryCursorPage(coldRecent, nextCursor = null).right()
                    }
                suspend fun runColdCase(
                    snapId: String,
                    existingItems: Int,
                    recent: List<LibraryItemInfo>,
                    remoteCount: Int,
                ): Pair<Int, List<LibraryItemType?>> {
                    coldRecent = recent
                    remoteShowCount = remoteCount
                    parentCountCalls.clear()
                    return createCollectorHarness().use { h ->
                        seedColdShow(h, snapId, existingItems)
                        val c =
                            LibraryStatsCollector(
                                adapter = coldAdapter,
                                serverIdProvider = { h.serverId.right() },
                                libraryRepository = h.libraryRepository,
                                scope = this,
                                clock = { (baseSec + 600L) * 1_000L },
                                enablePeriodicLoop = false,
                            )
                        c.syncTimelineIncremental("2").shouldBeRight()
                        h.libraryRepository.findSection(h.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount to
                            parentCountCalls.toList()
                    }
                }
                // Case C1: existing=2, before=1, after=2, new 3rd show => queries SHOW count (3), saves 3
                runColdCase("snap-c1", 2, listOf(epNewShow, ep1), 3) shouldBe (3 to listOf(LibraryItemType.SHOW))
                // Case C2: existing=2, before=1, after=2, existing empty show gets first ep => queries SHOW count (2), saves 2
                runColdCase("snap-c2", 2, listOf(epEmptyShow, ep1), 2) shouldBe (2 to listOf(LibraryItemType.SHOW))
                // Case A: cold restart with NO empty shows (existing=1, before=1) adding 2nd show => 0 fetchLibraryCount calls
                runColdCase("snap-a", 1, listOf(epNewShow, ep1), 99) shouldBe (2 to emptyList())
            }
        }

        test("MRU-377: fast count sync invalidates EmptyParentTracker so incremental sync keeps discovered empty shows") {
            runTest {
                val baseSec = 1_700_000_000L
                val ep1 =
                    movieItem("ep-1", "2", 100L, 1_000L, addedAtSec = baseSec - 10_000L).copy(
                        mediaType = MediaType.EPISODE,
                        grandparentRatingKey = "s-1",
                        parentIndex = 1,
                        index = 1,
                    )
                // Case B + invalidation: deep scan (0 empty shows) -> fast sync finds 2nd empty show (itemCount=2)
                // -> incremental sync adds ep to existing show => itemCount stays 2 with 0 extra fetchLibraryCount calls
                createCollectorHarness().use { fh ->
                    var fastCountCalls = 0
                    val fastThenIncAdapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                            override suspend fun fetchLibraryCount(
                                sectionKey: String,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, Int> {
                                fastCountCalls++
                                return if (itemType == LibraryItemType.SHOW) 2.right() else 1.right()
                            }
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("unused")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                if (itemType == LibraryItemType.SHOW) {
                                    LibraryCursorPage(listOf(LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1")), null).right()
                                } else {
                                    LibraryCursorPage(listOf(ep1), null).right()
                                }
                            override suspend fun fetchRecentLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                LibraryCursorPage(
                                    listOf(ep1.copy(ratingKey = "ep-1b", addedAtEpochSeconds = baseSec + 300L), ep1),
                                    nextCursor = null,
                                ).right()
                        }
                    val fhCollector =
                        LibraryStatsCollector(
                            adapter = fastThenIncAdapter,
                            serverIdProvider = { fh.serverId.right() },
                            libraryRepository = fh.libraryRepository,
                            scope = this,
                            clock = { (baseSec + 600L) * 1_000L },
                            enablePeriodicLoop = false,
                        )
                    fhCollector.syncDeep("2").shouldBeRight()
                    fh.libraryRepository.findSection(fh.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 1
                    fhCollector.syncFastCounts("2").shouldBeRight()
                    fh.libraryRepository.findSection(fh.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2
                    val countCallsAfterFast = fastCountCalls
                    fhCollector.syncTimelineIncremental("2").shouldBeRight()
                    fastCountCalls shouldBe countCallsAfterFast
                    fh.libraryRepository.findSection(fh.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2
                }
            }
        }

        test("MRU-377: failed or incomplete parent metadata walk on deep sync preserves existing show count") {
            createCollectorHarness().use { harness ->
                runTest {
                    var parentFailureMode = "ok"
                    val shows =
                        listOf(
                            LibraryItemInfo("s-1", "2", MediaType.SHOW, "Show 1"),
                            LibraryItemInfo("s-empty", "2", MediaType.SHOW, "Empty Show"),
                        )
                    val ep1 =
                        movieItem("ep-1", "2", 100L, 1_000L).copy(
                            mediaType = MediaType.EPISODE,
                            grandparentRatingKey = "s-1",
                            parentIndex = 1,
                            index = 1,
                        )
                    val adapter =
                        object : MediaServerAdapter, LibraryCatalogCapability {
                            override val serverType: String = "silo"
                            override val declaredCapabilities: MediaServerCapabilities =
                                MediaServerCapabilities.FULL.copy(hasFastSectionCounts = false)
                            override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")
                            override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")
                            override suspend fun fetchArtwork(path: String, width: Int?, height: Int?): Either<MiruError, ArtworkData> =
                                error("unused")
                            override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                            override suspend fun fetchLibrarySections() =
                                listOf(LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)).right()
                            override suspend fun fetchLibraryCount(sectionKey: String, itemType: LibraryItemType?) = error("unused")
                            override suspend fun fetchLibraryItems(
                                sectionKey: String,
                                start: Int,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryItemsPage> = error("unused")
                            override suspend fun fetchLibraryItemsPage(
                                sectionKey: String,
                                cursor: String?,
                                size: Int,
                                itemType: LibraryItemType?,
                            ): Either<MiruError, LibraryCursorPage> =
                                when {
                                    itemType == LibraryItemType.SHOW && parentFailureMode == "error" ->
                                        MiruError.UpstreamUnavailable("silo", "series endpoint failed").left()
                                    itemType == LibraryItemType.SHOW && parentFailureMode == "cycle" ->
                                        when (cursor) {
                                            null -> LibraryCursorPage(listOf(shows.first()), nextCursor = "loop").right()
                                            else -> LibraryCursorPage(listOf(shows.first()), nextCursor = "loop").right()
                                        }
                                    itemType == LibraryItemType.SHOW -> LibraryCursorPage(shows, nextCursor = null).right()
                                    else -> LibraryCursorPage(listOf(ep1), nextCursor = null).right()
                                }
                        }
                    val collector =
                        LibraryStatsCollector(
                            adapter = adapter,
                            serverIdProvider = { harness.serverId.right() },
                            libraryRepository = harness.libraryRepository,
                            scope = this,
                            clock = { harness.clockMs.get() },
                            enablePeriodicLoop = false,
                        )

                    collector.syncDeep("2").shouldBeRight()
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2

                    // Error during parent SHOW fetch keeps itemCount = 2 instead of shrinking to 1
                    parentFailureMode = "error"
                    harness.clockMs.addAndGet(30_000L)
                    collector.syncDeep("2").shouldBeRight()
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2
                    harness.libraryRepository.findSnapshots(harness.serverId, "2").shouldBeRight().first().itemCount shouldBe 2

                    // Repeated cursor during parent SHOW fetch also keeps itemCount = 2 without double-counting
                    parentFailureMode = "cycle"
                    harness.clockMs.addAndGet(30_000L)
                    collector.syncDeep("2").shouldBeRight()
                    harness.libraryRepository.findSection(harness.serverId, "2").shouldBeRight().shouldNotBeNull().itemCount shouldBe 2
                    harness.libraryRepository.findSnapshots(harness.serverId, "2").shouldBeRight().first().itemCount shouldBe 2
                }
            }
        }
    })
