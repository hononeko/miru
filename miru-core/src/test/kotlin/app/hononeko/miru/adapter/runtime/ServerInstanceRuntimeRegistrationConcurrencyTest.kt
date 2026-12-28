package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class ProbeControlledAdapter(
    override val serverType: String = "plex",
    private val onFetchSessions: suspend () -> Either<MiruError, List<ActiveStreamSnapshot>> =
        { emptyList<ActiveStreamSnapshot>().right() },
    private val onCheckHealth: suspend () -> Either<MiruError, ServerIdentity>,
) : MediaServerAdapter {
    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = onCheckHealth()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = onFetchSessions()

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null
}

private fun createInMemoryServerRepo(
    initial: List<MediaServerRecord> = emptyList(),
): Pair<MediaServerRepository, ConcurrentHashMap<String, MediaServerRecord>> {
    val records = ConcurrentHashMap<String, MediaServerRecord>()
    initial.forEach { records[it.id] = it }
    val repo =
        mockk<MediaServerRepository>(relaxed = true) {
            coEvery { findAll() } answers { records.values.toList().right() }
            coEvery { findById(any()) } answers { records[firstArg<String>()].right() }
            coEvery { findByMachineId(any()) } answers {
                val mid = firstArg<String>()
                records.values.firstOrNull { rec -> rec.machineId == mid }.right()
            }
            coEvery { upsert(any()) } answers {
                val rec = firstArg<MediaServerRecord>()
                records[rec.id] = rec
                rec.right()
            }
        }
    return repo to records
}

private fun emptyActiveSessionRepo(): ActiveSessionRepository =
    mockk(relaxed = true) {
        coEvery { findByServer(any()) } returns emptyList<ActiveSessionRecord>().right()
    }

class ServerInstanceRuntimeRegistrationConcurrencyTest :
    FunSpec({
        test("slow checkHealth probe does not block serverIdProvider reads or reload and discards stale probe result") {
            val probe1Entered = CompletableDeferred<Unit>()
            val releaseProbe1 = CompletableDeferred<Either<MiruError, ServerIdentity>>()
            val resolvedCallbacks = CopyOnWriteArrayList<Pair<String, String?>>()
            val syncCallbacks = AtomicInteger(0)

            val (repo, records) = createInMemoryServerRepo()
            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "plex"
                    override val displayName: String = "Plex"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection {
                        val adapter =
                            if (config.baseUrl.contains("slow")) {
                                ProbeControlledAdapter {
                                    probe1Entered.complete(Unit)
                                    releaseProbe1.await()
                                }
                            } else {
                                ProbeControlledAdapter {
                                    ServerIdentity("mid-new", "Fast Plex", "1.42").right()
                                }
                            }
                        return OpenedServerConnection(adapter = adapter)
                    }
                }

            val idCounter = AtomicInteger(0)
            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://plex-slow.local:32400",
                                    secret = TestCredentials.plexToken(seed = "slow-1"),
                                    envKey = "SLOW_PLEX",
                                ),
                            websocketEnabled = false,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = repo,
                    idGenerator = { "srv-${idCounter.incrementAndGet()}" },
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository = emptyActiveSessionRepo(),
                    playbackHistoryRepository = mockk(relaxed = true),
                    onServerIdResolved = { _, serverId, machineId -> resolvedCallbacks += serverId to machineId },
                )
            runtime.setOnReloadLibrarySync { syncCallbacks.incrementAndGet() }

            try {
                // Start initialize() on the slow server; checkHealth() blocks outside reloadMutex & serverIdMutex.
                val initJob = async { runtime.initialize() }
                withTimeout(2.seconds) { probe1Entered.await() }

                // Identity read MUST complete immediately without blocking behind slow checkHealth().
                val readOutcome = withTimeout(1.seconds) { runtime.serverIdProvider() }
                readOutcome.shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

                // Concurrent reload to a fast server MUST complete immediately without blocking behind slow checkHealth().
                withTimeout(2.seconds) {
                    runtime.reload(
                        baseUrl = "http://plex-fast.local:32400",
                        secret = TestCredentials.plexToken(seed = "fast-2"),
                    )
                }

                val newServerId = runtime.cachedServerIdOrNull().shouldNotBeNull()
                runtime.currentMachineId() shouldBe "mid-new"
                runtime.lastServerIdentity()?.machineIdentifier shouldBe "mid-new"
                records.values.map { it.machineId } shouldContainExactly listOf("mid-new")

                // Unblock the stale slow probe with a valid identity; it MUST be discarded completely.
                releaseProbe1.complete(ServerIdentity("mid-stale", "Stale Plex", "1.40").right())
                withTimeout(2.seconds) { initJob.await().shouldBeRight() shouldBe true }

                runtime.cachedServerIdOrNull() shouldBe newServerId
                runtime.currentMachineId() shouldBe "mid-new"
                runtime.lastServerIdentity()?.machineIdentifier shouldBe "mid-new"
                records.values.map { it.machineId } shouldContainExactly listOf("mid-new")
                resolvedCallbacks shouldContainExactly listOf(newServerId to "mid-new")
            } finally {
                runtime.stop()
            }
        }

        test("disconnect completes immediately while checkHealth is blocked and discards late probe result") {
            val probeEntered = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Either<MiruError, ServerIdentity>>()
            val (repo, records) = createInMemoryServerRepo()

            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "plex"
                    override val displayName: String = "Plex"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection =
                        OpenedServerConnection(
                            adapter =
                                ProbeControlledAdapter {
                                    probeEntered.complete(Unit)
                                    releaseProbe.await()
                                },
                        )
                }

            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://plex-slow.local:32400",
                                    secret = TestCredentials.plexToken(seed = "disc-1"),
                                ),
                            websocketEnabled = false,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = repo,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository = emptyActiveSessionRepo(),
                    playbackHistoryRepository = mockk(relaxed = true),
                )

            try {
                val initJob = async { runtime.initialize() }
                withTimeout(2.seconds) { probeEntered.await() }

                val directProbe = async { runtime.ensureServerRegistered() }
                delay(20.milliseconds)

                // disconnect() must not stall behind the hung checkHealth() probe.
                withTimeout(2.seconds) { runtime.disconnect().shouldBeRight() }
                runtime.isConfigured() shouldBe false

                // Coalesced waiter wakes up immediately on disconnect and reports NOT_CONFIGURED.
                val waiterErr = withTimeout(1.seconds) { directProbe.await().shouldBeLeft() }
                waiterErr.shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                    UpstreamFailureReason.NOT_CONFIGURED

                // Release hung leader probe after disconnect -> must NOT persist record or populate cachedServerId.
                releaseProbe.complete(ServerIdentity("mid-late", "Late Plex", "1.41").right())
                withTimeout(2.seconds) { initJob.await().shouldBeRight() }

                records.isEmpty() shouldBe true
                runtime.cachedServerIdOrNull().shouldBeNull()
                runtime.lastServerIdentity().shouldBeNull()
            } finally {
                runtime.stop()
            }
        }

        test("concurrent ensureServerRegistered probes coalesce and recover cleanly if leader is cancelled") {
            val probeCalls = AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val firstHold = CompletableDeferred<Either<MiruError, ServerIdentity>>()
            val secondEntered = CompletableDeferred<Unit>()
            val secondHold = CompletableDeferred<Either<MiruError, ServerIdentity>>()
            val upsertCalls = AtomicInteger(0)

            val (baseRepo, _) = createInMemoryServerRepo()
            val countingRepo =
                object : MediaServerRepository by baseRepo {
                    override suspend fun upsert(server: MediaServerRecord): Either<MiruError.PersistenceError, MediaServerRecord> {
                        upsertCalls.incrementAndGet()
                        return baseRepo.upsert(server)
                    }
                }
            val isLeader = AtomicBoolean(true)
            val cachingRepo = CachingMediaServerRepository(countingRepo, isCacheActive = { isLeader.get() })

            val provider =
                object : MediaServerProvider {
                    override val serverType: String = "plex"
                    override val displayName: String = "Plex"

                    override fun openConnection(
                        config: ServerInstanceConnectionConfig,
                        pipelineScope: CoroutineScope,
                    ): OpenedServerConnection =
                        OpenedServerConnection(
                            adapter =
                                ProbeControlledAdapter(
                                    // Prevent background reconciler from stealing the leader slot during explicit probe test.
                                    onFetchSessions = { MiruError.UpstreamUnavailable("plex", "sessions unavailable").left() },
                                ) {
                                    when (probeCalls.incrementAndGet()) {
                                        1 -> MiruError.UpstreamUnavailable("plex", "initial offline").left()
                                        2 -> {
                                            firstEntered.complete(Unit)
                                            firstHold.await()
                                        }
                                        else -> {
                                            secondEntered.complete(Unit)
                                            secondHold.await()
                                        }
                                    }
                                },
                        )
                }

            val runtime =
                ServerInstanceRuntime(
                    provider = provider,
                    options =
                        ServerRuntimeOptions(
                            staticConfig =
                                StaticServerConfig(
                                    baseUrl = "http://plex.local:32400",
                                    secret = TestCredentials.plexToken(seed = "coal-1"),
                                    externalUrl = "https://plex.example.com",
                                ),
                            websocketEnabled = false,
                            pollIntervalSeconds = 60,
                        ),
                    mediaServerRepository = cachingRepo,
                    idGenerator = { "srv-coalesced" },
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository = emptyActiveSessionRepo(),
                    playbackHistoryRepository = mockk(relaxed = true),
                )

            try {
                // Initial attempt fails offline so runtime is configured with cachedServerId == null.
                runtime.initialize().shouldBeRight() shouldBe true
                runtime.cachedServerIdOrNull().shouldBeNull()

                // Launch leader + two waiters; leader is cancelled mid-probe so a waiter seamlessly takes over.
                val leader = async { runtime.ensureServerRegistered() }
                withTimeout(2.seconds) { firstEntered.await() }
                val waiter1 = async { runtime.ensureServerRegistered() }
                val waiter2 = async { runtime.ensureServerRegistered() }
                delay(30.milliseconds)
                probeCalls.get() shouldBe 2

                leader.cancel()
                withTimeout(2.seconds) { secondEntered.await() }
                secondHold.complete(ServerIdentity("mid-coal", "Coalesced Plex", "1.42").right())

                withTimeout(2.seconds) { waiter1.await().shouldBeRight() } shouldBe "srv-coalesced"
                withTimeout(2.seconds) { waiter2.await().shouldBeRight() } shouldBe "srv-coalesced"
                upsertCalls.get() shouldBe 1

                // ReferenceSnapshotMetadata caching invariant: leader serves cached summary, follower bypasses cache.
                runtime.currentServerSummary().shouldNotBeNull().externalUrl shouldBe "https://plex.example.com"
                isLeader.set(false)
                runtime.currentServerSummary().shouldNotBeNull().id shouldBe "srv-coalesced"
            } finally {
                runtime.stop()
            }
        }
    })
