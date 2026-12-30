package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalExistingUserHint
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportKeyBuilder
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportResult
import app.hononeko.miru.importer.core.CanonicalImportTargetServer
import app.hononeko.miru.importer.core.CanonicalImportUserSummary
import app.hononeko.miru.importer.core.CanonicalImportWriter
import app.hononeko.miru.importer.core.CanonicalMediaCacheHint
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.sql.DriverManager
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.GZIPOutputStream

private class RecordingImportPort(
    val servers: MutableList<CanonicalImportTargetServer> = mutableListOf(),
    val existingUsersByServer: Map<String, List<CanonicalExistingUserHint>> = emptyMap(),
    val cacheHintsByServer: Map<String, Map<String, CanonicalMediaCacheHint>> = emptyMap(),
) : CanonicalHistoryImportPort {
    val emittedUsers = mutableListOf<CanonicalImportRecord.User>()
    val emittedPlays = mutableListOf<CanonicalImportRecord.Play>()
    val persistedKeys = linkedSetOf<String>()
    var lastOptions: CanonicalImportOptions? = null
    var lastManifest: CanonicalImportRecord.Manifest? = null

    override suspend fun listTargetServers(): Either<MiruError, List<CanonicalImportTargetServer>> = Either.Right(servers.toList())

    override suspend fun findTargetServerById(id: String): Either<MiruError, CanonicalImportTargetServer?> =
        Either.Right(servers.firstOrNull { it.id == id })

    override suspend fun findTargetServerByMachineId(machineId: String): Either<MiruError, CanonicalImportTargetServer?> =
        Either.Right(servers.firstOrNull { it.machineId == machineId })

    override suspend fun createPlaceholderServer(
        request: CanonicalPlaceholderServerRequest,
    ): Either<MiruError, CanonicalImportTargetServer> {
        val created =
            CanonicalImportTargetServer(
                id = "placeholder-jf-1",
                name = request.name,
                serverType = request.serverType,
                machineId = request.machineId,
            )
        servers += created
        return Either.Right(created)
    }

    override suspend fun listExistingUsers(serverId: String): Either<MiruError, List<CanonicalExistingUserHint>> =
        Either.Right(existingUsersByServer[serverId].orEmpty())

    override suspend fun findCachedMediaHints(
        serverId: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError, Map<String, CanonicalMediaCacheHint>> {
        val serverHints = cacheHintsByServer[serverId].orEmpty()
        return Either.Right(serverHints.filterKeys { it in ratingKeys })
    }

    override suspend fun importStream(
        manifest: CanonicalImportRecord.Manifest,
        options: CanonicalImportOptions,
        produce: suspend (CanonicalImportWriter) -> Either<MiruError, Unit>,
    ): Either<MiruError, CanonicalImportResult> {
        lastManifest = manifest
        lastOptions = options
        val users = mutableListOf<CanonicalImportRecord.User>()
        val plays = mutableListOf<CanonicalImportRecord.Play>()
        val writer =
            object : CanonicalImportWriter {
                override suspend fun emitUser(user: CanonicalImportRecord.User): Either<MiruError, Unit> {
                    users += user
                    emittedUsers += user
                    return Either.Right(Unit)
                }

                override suspend fun emitPlay(play: CanonicalImportRecord.Play): Either<MiruError, Unit> {
                    plays += play
                    emittedPlays += play
                    return Either.Right(Unit)
                }
            }
        val produced = produce(writer)
        if (produced is Either.Left) return produced

        var imported = 0
        var skipped = 0
        val summariesByExtUser = linkedMapOf<String, MutableList<Boolean>>()
        for (play in plays) {
            val key = CanonicalImportKeyBuilder.resolveImportKey(manifest.source, options.serverId, play)
            val isNew = if (options.dryRun) key !in persistedKeys else persistedKeys.add(key)
            if (isNew) imported++ else skipped++
            summariesByExtUser.getOrPut(play.userExternalId) { mutableListOf() }.add(isNew)
        }
        val userByExtId = users.associateBy { it.externalUserId }
        val summaries =
            summariesByExtUser.map { (extId, outcomes) ->
                CanonicalImportUserSummary(
                    userId = "miru-$extId",
                    externalUserId = extId,
                    username = userByExtId[extId]?.username ?: extId,
                    playsRead = outcomes.size,
                    playsImported = outcomes.count { it },
                    playsSkippedExactDuplicate = outcomes.count { !it },
                )
            }
        return Either.Right(
            CanonicalImportResult(
                serverId = options.serverId,
                dryRun = options.dryRun,
                source = manifest.source,
                usersDiscovered = users.size,
                usersUpserted = if (options.dryRun) 0 else users.size,
                playsRead = plays.size,
                playsImported = imported,
                playsSkippedDuplicate = skipped,
                malformedPlays = 0,
                warnings = emptyList(),
                playsSkippedShort = if (options.dryRun) 1 else 0,
                playsSkippedUnsupportedMedia = if (options.dryRun) 2 else 0,
                userSummaries = summaries,
            ),
        )
    }

    override suspend fun importRecords(
        records: Sequence<CanonicalImportRecord>,
        options: CanonicalImportOptions,
    ): Either<MiruError, CanonicalImportResult> = Either.Left(MiruError.ValidationError("unused"))

    override suspend fun notifyHistoryImported() = Unit
}

class PlaybackReportingImporterServiceTest :
    FunSpec({
        test("imports SQLite with TZ conversion, user matching, cache enrichment, episode parsing, and idempotency") {
            val dir = Files.createTempDirectory("miru-pr-svc-sqlite-")
            try {
                val dbFile = dir.resolve("playback_reporting.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                                "ItemType TEXT, ItemName TEXT, PlaybackMethod TEXT, ClientName TEXT, DeviceName TEXT, PlayDuration INT)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 20:00:00', 'ABCD-1234-EF56', 'ITEM-1111-AAAA', " +
                                "'Movie', 'Dune', 'Transcode (v:h264 a:direct)', 'Jellyfin Web', 'Chrome', 5400)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 22:00:00', '9999888877776666', 'ITEM-2222-BBBB', " +
                                "'Episode', 'Severance - s01e02 - Half Loop', 'DirectPlay', 'Infuse', 'Apple TV', 2400)",
                        )
                        // Duplicate identical row within same file gets deterministic :1 suffix
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 22:00:00', '9999888877776666', 'ITEM-2222-BBBB', " +
                                "'Episode', 'Severance - s01e02 - Half Loop', 'DirectPlay', 'Infuse', 'Apple TV', 2400)",
                        )
                        // Malformed row (bad date)
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('bad-date', 'u1', 'i1', 'Movie', 'Broken', " +
                                "'DirectPlay', 'Web', 'PC', 100)",
                        )
                    }
                }

                val port =
                    RecordingImportPort(
                        servers = mutableListOf(CanonicalImportTargetServer("jf-1", "Home JF", "jellyfin", "m-jf-1")),
                        existingUsersByServer =
                            mapOf(
                                "jf-1" to listOf(CanonicalExistingUserHint("abcd-1234-ef56", "alice", isAdmin = true)),
                            ),
                        cacheHintsByServer =
                            mapOf(
                                "jf-1" to
                                    mapOf(
                                        "item1111aaaa" to
                                            CanonicalMediaCacheHint(
                                                ratingKey = "item1111aaaa",
                                                sectionKey = "movies",
                                                durationMs = 9_000_000L,
                                                year = 2021,
                                                thumbPath = "/Items/item1111aaaa/Images/Primary",
                                                providerGuid = "tmdb://438631",
                                                externalGuids = listOf("tmdb://438631"),
                                            ),
                                    ),
                            ),
                    )
                val service = PlaybackReportingImporterService(importPort = port, clock = { 1_700_000_000_000L })

                val firstReport =
                    service.import(
                        file = dbFile,
                        options = PlaybackReportingImportOptions(dryRun = false, serverId = "jf-1", sourceTimezone = "America/New_York"),
                    ).shouldBeRight()

                firstReport.format shouldBe PlaybackReportingFormat.SQLITE
                firstReport.sourceTimezone shouldBe "America/New_York"
                firstReport.historyRowsRead shouldBe 4
                firstReport.historyImported shouldBe 3
                firstReport.historySkippedDuplicate shouldBe 0
                firstReport.malformedRows shouldBe 1
                firstReport.userSummaries shouldHaveSize 2

                val aliceSummary = firstReport.userSummaries.single { it.username == "alice" }
                aliceSummary.resolvedFromServer shouldBe true
                aliceSummary.externalUserId shouldBe "abcd-1234-ef56"

                val legacySummary = firstReport.userSummaries.single { it.username == "jellyfin-user-99998888" }
                legacySummary.resolvedFromServer shouldBe false
                legacySummary.playsImported shouldBe 2

                port.lastManifest?.source shouldBe "jellyfin-playback-reporting"
                port.lastOptions?.upgradeSparsePlays shouldBe true
                port.lastOptions?.deduplicateCrossServer shouldBe true
                port.lastOptions?.deduplicateWithinImport shouldBe false

                val expectedStart =
                    LocalDateTime.of(2025, 1, 15, 20, 0, 0).atZone(ZoneId.of("America/New_York")).toInstant().toEpochMilli()
                val moviePlay = port.emittedPlays[0]
                moviePlay.startedAtMs shouldBe expectedStart
                moviePlay.stoppedAtMs shouldBe expectedStart + 5_400_000L
                moviePlay.hasMeasuredDuration shouldBe true
                moviePlay.viewOffsetMs shouldBe 5_400_000L
                moviePlay.media.durationMs shouldBe 9_000_000L
                moviePlay.media.year shouldBe 2021
                moviePlay.media.librarySectionKey shouldBe "movies"
                moviePlay.media.providerGuid shouldBe "tmdb://438631"
                moviePlay.streamTech.streamDecision shouldBe "transcode"
                moviePlay.streamTech.videoDecision shouldBe "transcode"
                moviePlay.streamTech.audioDecision shouldBe "direct_play"
                moviePlay.streamTech.transcodeVideoCodec shouldBe "h264"

                val epPlay1 = port.emittedPlays[1]
                val epPlay2 = port.emittedPlays[2]
                epPlay1.media.grandparentTitle shouldBe "Severance"
                epPlay1.media.parentIndex shouldBe 1
                epPlay1.media.mediaIndex shouldBe 2
                epPlay1.media.title shouldBe "Half Loop"
                epPlay1.media.durationMs shouldBe 0L
                epPlay1.viewOffsetMs shouldBe 0L
                epPlay2.sourcePlayId shouldBe "${epPlay1.sourcePlayId}:1"

                // Re-importing the exact same file is 100% idempotent
                val secondReport =
                    service.import(
                        file = dbFile,
                        options = PlaybackReportingImportOptions(dryRun = false, serverId = "jf-1", sourceTimezone = "America/New_York"),
                    ).shouldBeRight()
                secondReport.historyImported shouldBe 0
                secondReport.historySkippedDuplicate shouldBe 3
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("imports gzipped TSV and handles server resolution and invalid timezone errors") {
            val dir = Files.createTempDirectory("miru-pr-svc-tsv-")
            try {
                val tsvGz = dir.resolve("PlaybackReportingBackup-2025.tsv.gz")
                val rawTsv =
                    (
                        listOf("2025-02-01 12:00:00", "u1", "i1", "Movie", "Arrival", "DirectPlay", "Jellyfin Web", "Firefox", "6000")
                            .joinToString("\t") + "\n"
                    ).toByteArray(Charsets.UTF_8)
                val gzBytes =
                    ByteArrayOutputStream().use { out ->
                        GZIPOutputStream(out).use { it.write(rawTsv) }
                        out.toByteArray()
                    }
                Files.write(tsvGz, gzBytes)

                val emptyPort = RecordingImportPort()
                val service = PlaybackReportingImporterService(importPort = emptyPort)

                // Invalid timezone fails cleanly
                service.import(
                    tsvGz,
                    PlaybackReportingImportOptions(sourceTimezone = "Not/A_Zone"),
                ).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Unknown explicit serverId returns NotFound
                service.import(
                    tsvGz,
                    PlaybackReportingImportOptions(serverId = "missing"),
                ).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                // Explicit non-Jellyfin serverId is rejected
                emptyPort.servers += CanonicalImportTargetServer("plex-1", "Home Plex", "plex", "m-plex-1")
                val wrongTypeErr =
                    service.import(
                        tsvGz,
                        PlaybackReportingImportOptions(serverId = "plex-1"),
                    ).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                wrongTypeErr.fieldErrors["serverId"] shouldBe "must reference a Jellyfin server"
                emptyPort.servers.clear()

                // Zero servers + dryRun uses dry-run-server without creating placeholder
                val dryReport = service.import(tsvGz, PlaybackReportingImportOptions(dryRun = true)).shouldBeRight()
                dryReport.format shouldBe PlaybackReportingFormat.TSV
                dryReport.serverId shouldBe "dry-run-server"
                dryReport.historyImported shouldBe 1
                dryReport.historySkippedShort shouldBe 1
                dryReport.historySkippedUnsupportedMedia shouldBe 2
                emptyPort.servers shouldHaveSize 0

                // Zero servers + commit creates placeholder Jellyfin server
                val commitReport = service.import(tsvGz, PlaybackReportingImportOptions(dryRun = false)).shouldBeRight()
                commitReport.serverId shouldBe "placeholder-jf-1"
                emptyPort.servers shouldHaveSize 1

                // Multiple Jellyfin servers require explicit serverId
                emptyPort.servers += CanonicalImportTargetServer("jf-2", "Second JF", "jellyfin", "m-jf-2")
                service.import(tsvGz, PlaybackReportingImportOptions(dryRun = true))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
