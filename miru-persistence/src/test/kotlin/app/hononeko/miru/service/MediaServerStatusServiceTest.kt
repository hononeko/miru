package app.hononeko.miru.service

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class StubProbeAdapter(
    override val serverType: String,
    private val onCheckHealth: suspend () -> Either<MiruError, ServerIdentity>,
    private val onFetchSessions: suspend () -> Either<MiruError, List<ActiveStreamSnapshot>> = {
        emptyList<ActiveStreamSnapshot>().right()
    },
) : MediaServerAdapter {
    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = onCheckHealth()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = onFetchSessions()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MiruError.NotFound("Media", ratingKey).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

private class StubProbeProvider(
    override val serverType: String,
    override val displayName: String,
    private val onCheckHealth: suspend () -> Either<MiruError, ServerIdentity>,
    private val onFetchSessions: suspend () -> Either<MiruError, List<ActiveStreamSnapshot>> = {
        emptyList<ActiveStreamSnapshot>().right()
    },
) : MediaServerProvider {
    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection =
        OpenedServerConnection(
            adapter =
                StubProbeAdapter(
                    serverType = serverType,
                    onCheckHealth = onCheckHealth,
                    onFetchSessions = onFetchSessions,
                ),
        )
}

class MediaServerStatusServiceTest :
    FunSpec({
        test("listAdminServers and adminServerStatus avoid blocking on hanging servers and coalesce probes") {
            val dir = Files.createTempDirectory("miru-admin-status-nonblocking-")
            val handle =
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val repo = ExposedMediaServerRepository(handle)
            val hangingGate = CompletableDeferred<Unit>()
            val hangingCalls = AtomicInteger(0)
            val fastCalls = AtomicInteger(0)

            val fastProvider =
                StubProbeProvider(
                    serverType = "plex",
                    displayName = "Plex",
                    onCheckHealth = {
                        fastCalls.incrementAndGet()
                        ServerIdentity("mid-fast", "Fast Plex", "1.41").right()
                    },
                )
            val slowProvider =
                StubProbeProvider(
                    serverType = "silo",
                    displayName = "Silo",
                    onCheckHealth = {
                        hangingCalls.incrementAndGet()
                        hangingGate.await()
                        ServerIdentity("mid-slow", "Dead Silo", "1.0").right()
                    },
                    onFetchSessions = {
                        hangingGate.await()
                        emptyList<ActiveStreamSnapshot>().right()
                    },
                )

            repo.upsert(
                MediaServerRecord(
                    id = "srv-fast",
                    slug = "fast-plex",
                    name = "Fast Plex",
                    serverType = "plex",
                    machineId = "mid-fast",
                    baseUrl = "http://fast.local:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            ).shouldBeRight()
            repo.upsert(
                MediaServerRecord(
                    id = "srv-dead",
                    slug = "dead-silo",
                    name = "Dead Silo",
                    serverType = "silo",
                    machineId = "mid-slow",
                    baseUrl = "http://dead.local:8080",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            ).shouldBeRight()

            fun newRuntime(
                provider: MediaServerProvider,
                options: ServerRuntimeOptions,
                handle: DatabaseHandle,
                repo: ExposedMediaServerRepository,
                targetServerId: String? = null,
            ): ServerInstanceRuntime =
                ServerInstanceRuntime(
                    provider = provider,
                    options = options,
                    mediaServerRepository = repo,
                    userRepository = ExposedUserRepository(handle),
                    activeSessionRepository = ExposedActiveSessionRepository(handle),
                    playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                    transactionRunner = ExposedTransactionRunner(handle),
                    targetServerId = targetServerId,
                )

            val fastRuntime =
                newRuntime(
                    provider = fastProvider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://fast.local:32400",
                                    secret = "tok-fast",
                                    name = "Fast Plex",
                                    envKey = "FAST",
                                ),
                            websocketEnabled = false,
                        ),
                    handle = handle,
                    repo = repo,
                    targetServerId = "srv-fast",
                )
            val deadRuntime =
                newRuntime(
                    provider = slowProvider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://dead.local:8080",
                                    secret = "tok-dead",
                                    name = "Dead Silo",
                                    envKey = "DEAD",
                                ),
                            websocketEnabled = false,
                        ),
                    handle = handle,
                    repo = repo,
                    targetServerId = "srv-dead",
                )

            fastRuntime.initialize().shouldBeRight()
            deadRuntime.initialize().shouldBeRight()

            val registry = MediaServerRegistry(runtimes = listOf(fastRuntime, deadRuntime), mediaServerRepository = repo)
            val initialProbeWaitMs = 50L
            val liveProbeTimeoutMs = 900L
            val statusService =
                MediaServerStatusService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    initialProbeWaitMs = initialProbeWaitMs,
                    liveProbeTimeoutMs = liveProbeTimeoutMs,
                )

            try {
                // Initial call waits at most initialProbeWaitMs (50ms) rather than blocking on the
                // hanging probe (liveProbeTimeoutMs = 900ms)
                val start1 = System.nanoTime()
                val first = statusService.listAdminServers()
                val elapsed1Ms = (System.nanoTime() - start1) / 1_000_000L
                elapsed1Ms shouldBeLessThan liveProbeTimeoutMs
                hangingGate.isCompleted shouldBe false

                val fastDto = first.servers.first { it.id == "srv-fast" }
                fastDto.reachable shouldBe true
                fastDto.lastCheckedAtMs.shouldNotBeNull()

                val deadDto = first.servers.first { it.id == "srv-dead" }
                deadDto.reachable shouldBe false
                deadDto.lastCheckedAtMs.shouldBeNull()
                deadDto.statusMessage shouldBe "Checking connectivity…"
                val callsAfterFirst = hangingCalls.get()
                (callsAfterFirst >= 1) shouldBe true

                // Concurrent second call and adminServerStatus() coalesce onto the single in-flight probe immediately
                val start2 = System.nanoTime()
                statusService.listAdminServers()
                val single = statusService.adminServerStatus("srv-dead").shouldNotBeNull()
                val elapsed2Ms = (System.nanoTime() - start2) / 1_000_000L
                elapsed2Ms shouldBeLessThan liveProbeTimeoutMs
                single.reachable shouldBe false
                hangingCalls.get() shouldBe callsAfterFirst

                // Wait for the bounded background probe timeout (900ms) to record the failure
                withTimeout(5.seconds) {
                    while (deadRuntime.lastReconcileHealth() == null) {
                        delay(15.milliseconds)
                    }
                }
                deadRuntime.lastReconcileHealth()?.reachable shouldBe false

                // Subsequent call returns cached timed-out health immediately without waiting even initialProbeWaitMs
                val start3 = System.nanoTime()
                val afterTimeout = statusService.listAdminServers()
                val elapsed3Ms = (System.nanoTime() - start3) / 1_000_000L
                elapsed3Ms shouldBeLessThan liveProbeTimeoutMs

                val deadAfter = afterTimeout.servers.first { it.id == "srv-dead" }
                deadAfter.reachable shouldBe false
                deadAfter.lastCheckedAtMs.shouldNotBeNull()
                deadAfter.statusMessage.orEmpty() shouldContain "timed out"
            } finally {
                hangingGate.complete(Unit)
                statusService.close()
                registry.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("cached reachability returns immediately while background probe handles errors and unexpected exceptions") {
            val dir = Files.createTempDirectory("miru-admin-status-bg-refresh-")
            val handle =
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val repo = ExposedMediaServerRepository(handle)
            val mode = AtomicReference("ok")
            val firstProbeStarted = CompletableDeferred<Unit>()
            val releaseSecondProbe = CompletableDeferred<Unit>()

            val provider =
                StubProbeProvider(
                    serverType = "silo",
                    displayName = "Silo",
                    onCheckHealth = {
                        when (mode.get()) {
                            "ok" -> {
                                firstProbeStarted.complete(Unit)
                                ServerIdentity("mid-1", "Home Silo", "1.0.0", platform = "Linux").right()
                            }

                            "throw" -> {
                                releaseSecondProbe.await()
                                throw IllegalStateException("socket boom")
                            }

                            else -> MiruError.UpstreamUnavailable("silo", "down").left()
                        }
                    },
                    onFetchSessions = {
                        if (mode.get() == "ok") {
                            emptyList<ActiveStreamSnapshot>().right()
                        } else {
                            MiruError.UpstreamUnavailable("silo", "down").left()
                        }
                    },
                )

            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://silo.local:8080",
                                    secret = "tok-1",
                                    name = "Home Silo",
                                    envKey = "SILO",
                                ),
                            websocketEnabled = false,
                        ),
                    mediaServerRepository = repo,
                    userRepository = ExposedUserRepository(handle),
                    activeSessionRepository = ExposedActiveSessionRepository(handle),
                    playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
                    transactionRunner = ExposedTransactionRunner(handle),
                )
            runtime.initialize().shouldBeRight()

            val registry = MediaServerRegistry(runtimes = listOf(runtime), mediaServerRepository = repo)
            val statusService =
                MediaServerStatusService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    initialProbeWaitMs = 200L,
                    liveProbeTimeoutMs = 2_000L,
                )

            try {
                // Warm initial healthy state and wait for the initial live probe to finish
                val initial = statusService.listAdminServers().servers.single()
                initial.reachable shouldBe true
                initial.version shouldBe "1.0.0"
                initial.platform shouldBe "Linux"
                withTimeout(2.seconds) { firstProbeStarted.await() }
                delay(30.milliseconds)

                // Next probe throws after a gate; listAdminServers returns cached healthy state immediately
                mode.set("throw")
                val cached = statusService.listAdminServers().servers.single()
                cached.reachable shouldBe true

                releaseSecondProbe.complete(Unit)
                withTimeout(2.seconds) {
                    while (runtime.lastReconcileHealth()?.reachable != false) {
                        delay(15.milliseconds)
                    }
                }

                val updated = statusService.listAdminServers().servers.single()
                updated.reachable shouldBe false
                updated.statusMessage.orEmpty() shouldContain "socket boom"
            } finally {
                releaseSecondProbe.complete(Unit)
                statusService.close()
                registry.stop()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
