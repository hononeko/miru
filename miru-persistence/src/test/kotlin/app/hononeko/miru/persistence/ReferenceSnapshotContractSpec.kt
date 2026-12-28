package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.CachingAuthAccountLinksRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingUserPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionStateEngine
import app.hononeko.miru.session.StoppedPlayback
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.util.concurrent.atomic.AtomicInteger

private const val STORED_TOKEN = "enc-stored-media-server-token"

private class CountingServers(
    private val delegate: MediaServerRepository,
) : MediaServerRepository by delegate {
    val reads = AtomicInteger()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>> {
        reads.incrementAndGet()
        return delegate.findAll()
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        reads.incrementAndGet()
        return delegate.findById(id)
    }

    override suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        reads.incrementAndGet()
        return delegate.findBySlug(slug)
    }

    override suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        reads.incrementAndGet()
        return delegate.findByIdOrSlug(ref)
    }

    override suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        reads.incrementAndGet()
        return delegate.findByMachineId(machineId)
    }
}

private class CountingTargets(
    private val delegate: WebhookTargetRepository,
) : WebhookTargetRepository by delegate {
    val reads = AtomicInteger()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> {
        reads.incrementAndGet()
        return delegate.findAll()
    }

    override suspend fun findEnabled(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> {
        reads.incrementAndGet()
        return delegate.findEnabled()
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, WebhookTargetRecord?> {
        reads.incrementAndGet()
        return delegate.findById(id)
    }
}

private class CountingSessions(
    private val delegate: ActiveSessionRepository,
) : ActiveSessionRepository by delegate {
    val findAllCalls = AtomicInteger()

    // Runs once, inside the next findAll, to change the engines between the view's two reads.
    var onNextFindAll: (suspend () -> Unit)? = null

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ActiveSessionRecord>> {
        findAllCalls.incrementAndGet()
        val result = delegate.findAll()
        onNextFindAll?.also { onNextFindAll = null }?.invoke()
        return result
    }
}

private fun snapshotServer(
    id: String,
    machineId: String = "mach-$id",
    name: String = "Server $id",
    serverType: String = "plex",
    encryptedToken: String? = null,
    createdAtMs: Long = 100L,
): MediaServerRecord =
    MediaServerRecord(
        id = id,
        name = name,
        serverType = serverType,
        machineId = machineId,
        baseUrl = "http://$id.local:32400",
        encryptedToken = encryptedToken,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

private fun snapshotTarget(
    id: String,
    name: String = "Target $id",
    enabled: Boolean = true,
    createdAtMs: Long = 100L,
): WebhookTargetRecord =
    WebhookTargetRecord(
        id = id,
        name = name,
        url = "https://hooks.example.com/$id",
        enabled = enabled,
        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

private fun persistedSession(
    serverId: String,
    sessionKey: String,
    userId: String,
    startedAtMs: Long,
): ActiveSessionRecord =
    ActiveSessionRecord(
        serverId = serverId,
        sessionKey = sessionKey,
        sessionId = "sess-$sessionKey",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = "rk-$sessionKey",
                mediaType = "movie",
                title = "Movie $sessionKey",
                durationMs = 1_000_000L,
            ),
        viewOffsetMs = 10_000L,
        state = "playing",
        streamTech = StreamTechRecord(streamDecision = "direct_play"),
        player = PlayerRecord(playerName = "Web", playerMachineId = "player-$sessionKey", location = "lan"),
        startedAtMs = startedAtMs,
        lastSeenAtMs = startedAtMs,
    )

private fun liveSnapshot(
    sessionKey: String,
    userExternalId: String,
    viewOffsetMs: Long = 0L,
    ratingKey: String = "rk-$sessionKey",
): ActiveStreamSnapshot =
    ActiveStreamSnapshot(
        sessionId = "sess-$sessionKey",
        sessionKey = sessionKey,
        state = PlaybackState.PLAYING,
        viewOffsetMs = viewOffsetMs,
        media = StreamMedia(ratingKey = ratingKey, mediaType = MediaType.MOVIE, title = "Movie $sessionKey", durationMs = 1_000_000L),
        user = StreamUser(externalId = userExternalId, username = "user-$userExternalId"),
        player =
            StreamPlayer(
                machineIdentifier = "player-$sessionKey",
                product = "Plex Web",
                location = StreamLocation.LAN,
                isLocal = true,
            ),
        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
    )

/**
 * The write-invalidated reference snapshots and the memory-backed `active_sessions` view, checked against the
 * real repositories on whichever database [handleProvider] opens.
 */
fun referenceSnapshotContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        beforeEach {
            handleProvider().dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    // Cascades to users, active sessions, and history.
                    stmt.executeUpdate("DELETE FROM media_servers")
                    stmt.executeUpdate("DELETE FROM auth_account_media_users")
                    stmt.executeUpdate("DELETE FROM user_preferences")
                    stmt.executeUpdate("DELETE FROM auth_accounts")
                    stmt.executeUpdate("DELETE FROM webhook_target_servers")
                    stmt.executeUpdate("DELETE FROM webhook_deliveries")
                    stmt.executeUpdate("DELETE FROM webhook_targets")
                }
            }
        }

        cachingMediaServerTests(handleProvider)
        cachingWriteTxIsolationTests(handleProvider)
        cachingWebhookTargetTests(handleProvider)
        liveActiveSessionTests(handleProvider)
    }

private fun FunSpecRootScope.cachingMediaServerTests(handleProvider: () -> DatabaseHandle) {
    context("CachingMediaServerRepository") {
        test("serves reads from one snapshot and reloads after every kind of write") {
            val handle = handleProvider()
            val raw = ExposedMediaServerRepository(handle)
            val counted = CountingServers(raw)
            val servers = CachingMediaServerRepository(counted)

            suspend fun shouldMatchDatabase() {
                val expected = raw.findAll().shouldBeRight()
                servers.findAll().shouldBeRight() shouldContainExactly expected
                for (record in expected) {
                    servers.findById(record.id).shouldBeRight() shouldBe record
                    servers.findBySlug(record.slug).shouldBeRight() shouldBe record
                    servers.findByIdOrSlug(record.id).shouldBeRight() shouldBe record
                    servers.findByIdOrSlug(record.slug).shouldBeRight() shouldBe record
                    servers.findByMachineId(record.machineId).shouldBeRight() shouldBe record
                }
            }

            suspend fun readsAfter(write: suspend () -> Unit): Int {
                write()
                val before = counted.reads.get()
                shouldMatchDatabase()
                shouldMatchDatabase()
                return counted.reads.get() - before
            }

            servers.findAll().shouldBeRight() shouldBe emptyList()
            readsAfter { servers.upsert(snapshotServer("srv-1", encryptedToken = STORED_TOKEN)).shouldBeRight() } shouldBe 1
            readsAfter { servers.upsert(snapshotServer("srv-2", createdAtMs = 200L)).shouldBeRight() } shouldBe 1
            // Rename through the upsert the runtimes run on every activation.
            readsAfter { servers.upsert(snapshotServer("srv-1", name = "Renamed", encryptedToken = null)).shouldBeRight() } shouldBe 1
            servers.findById("srv-1").shouldBeRight()?.name shouldBe "Renamed"
            readsAfter {
                servers.upsert(snapshotServer("srv-2", encryptedToken = "enc-other")).shouldBeRight()
            } shouldBe 1
            servers.findById("srv-1").shouldBeRight()?.encryptedToken shouldBe STORED_TOKEN
            servers.findById("srv-2").shouldBeRight()?.encryptedToken shouldBe "enc-other"
            readsAfter {
                servers
                    .updateCredentials("srv-1", "Updated", "http://srv-1.lan:32400", STORED_TOKEN, "client-1", 300L)
                    .shouldBeRight()
            } shouldBe 1
            servers.findById("srv-1").shouldBeRight()?.baseUrl shouldBe "http://srv-1.lan:32400"
            readsAfter {
                servers.updateExternalUrl("srv-1", "https://plex.example.com", 350L).shouldBeRight()
            } shouldBe 1
            servers.findById("srv-1").shouldBeRight()?.externalUrl shouldBe "https://plex.example.com"
            readsAfter {
                servers.updateExternalUrl("srv-1", null, 360L).shouldBeRight()
            } shouldBe 1
            servers.findById("srv-1").shouldBeRight()?.externalUrl.shouldBeNull()
            readsAfter {
                servers.updateSlug("srv-1", "custom-plex-1", 370L).shouldBeRight()
            } shouldBe 1
            servers.findBySlug("custom-plex-1").shouldBeRight()?.id shouldBe "srv-1"
            servers.findByIdOrSlug("CUSTOM-PLEX-1").shouldBeRight()?.id shouldBe "srv-1"
            servers.findBySlug("   ").shouldBeRight().shouldBeNull()
            servers.findByIdOrSlug("   ").shouldBeRight().shouldBeNull()
            readsAfter {
                servers
                    .updateSettings(
                        id = "srv-1",
                        externalUrl = ExternalUrlUpdate.Set("https://plex.custom"),
                        slug = SlugUpdate.Set("plex-one"),
                        name = NameUpdate.Set("Renamed Plex"),
                        updatedAtMs = 380L,
                    ).shouldBeRight()
            } shouldBe 1
            servers.findBySlug("plex-one").shouldBeRight()?.externalUrl shouldBe "https://plex.custom"
            servers.findBySlug("plex-one").shouldBeRight()?.name shouldBe "Renamed Plex"
            readsAfter { servers.clearCredentials("srv-2", 400L).shouldBeRight() } shouldBe 1
            servers.findById("srv-2").shouldBeRight()?.encryptedToken.shouldBeNull()
            readsAfter { servers.delete("srv-2").shouldBeRight() shouldBe true } shouldBe 1
            servers.findById("srv-2").shouldBeRight().shouldBeNull()
            servers.findByMachineId("mach-srv-2").shouldBeRight().shouldBeNull()
            // A write that changes nothing still drops the snapshot rather than guessing.
            readsAfter { servers.delete("srv-missing").shouldBeRight() shouldBe false } shouldBe 1

            servers.toString() shouldNotContain STORED_TOKEN
        }
    }
}

private fun FunSpecRootScope.cachingWriteTxIsolationTests(handleProvider: () -> DatabaseHandle) {
    context("Write-TX snapshot isolation") {
        test("read-your-own-writes inside withTransaction and cold rollback read never poisons snapshot caches") {
            val handle = handleProvider()
            val runner = ExposedTransactionRunner(handle)
            val rawServers = ExposedMediaServerRepository(handle)
            val cachingServers = CachingMediaServerRepository(rawServers)
            val rawUsers = ExposedUserRepository(handle)
            val rawAccounts = ExposedAuthAccountRepository(handle)
            val cachingAccounts = CachingAuthAccountLinksRepository(rawAccounts)
            val rawPrefs = ExposedUserPreferencesRepository(handle)
            val cachingPrefs = CachingUserPreferencesRepository(rawPrefs)

            // (a) Cold cache read inside a rolling-back Either.Left write TX must NOT cache phantom rows
            runner
                .withTransaction<Unit>("cold_rollback_no_poison") {
                    cachingServers.upsert(snapshotServer("srv-phantom")).map {}.bind()
                    // Read-your-own-writes inside the TX sees the uncommitted row
                    cachingServers.findById("srv-phantom").bind()?.id shouldBe "srv-phantom"
                    cachingServers.findAll().bind().map { it.id } shouldContainExactly listOf("srv-phantom")
                    raise(MiruError.Conflict("abort after read"))
                }.shouldBeLeft()

            // Outside the rolled-back TX, phantom row must NOT be served from cache
            cachingServers.findById("srv-phantom").shouldBeRight().shouldBeNull()
            cachingServers.findAll().shouldBeRight() shouldBe emptyList()

            // (b) Warm cache read-your-own-writes inside committing withTransaction
            cachingServers.upsert(snapshotServer("srv-base")).shouldBeRight()
            cachingServers.findAll().shouldBeRight().map { it.id } shouldContainExactly listOf("srv-base")

            runner
                .withTransaction("warm_ryow_commit") {
                    cachingServers.upsert(snapshotServer("srv-ryow")).map {}.bind()
                    // Even with warm cache, in-TX read sees both committed and uncommitted rows
                    cachingServers.findById("srv-ryow").bind()?.id shouldBe "srv-ryow"
                    cachingServers.findAll().bind().map { it.id }.toSet() shouldBe setOf("srv-base", "srv-ryow")
                }.shouldBeRight()

            cachingServers.findById("srv-ryow").shouldBeRight()?.id shouldBe "srv-ryow"

            // (c) Same rollback non-poisoning guarantee for CachingAuthAccountLinksRepository & CachingUserPreferencesRepository
            rawUsers
                .upsert(
                    UserRecord(
                        id = "mu-tx-1",
                        serverId = "srv-base",
                        externalUserId = "ext-tx-1",
                        username = "txuser",
                        createdAtMs = 100L,
                        updatedAtMs = 100L,
                    ),
                ).shouldBeRight()
            rawAccounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-tx-1",
                        username = "txadmin",
                        usernameNormalized = "txadmin",
                        passwordHash = "hash",
                        role = "ADMIN",
                        createdAtMs = 100L,
                        updatedAtMs = 100L,
                    ),
                ).shouldBeRight()

            runner
                .withTransaction<Unit>("auth_caches_rollback_no_poison") {
                    cachingAccounts.replaceLinkedMediaUserIds("acc-tx-1", setOf("mu-tx-1"), 200L).bind()
                    cachingAccounts.findLinkedMediaUserIds("acc-tx-1").bind() shouldBe setOf("mu-tx-1")
                    cachingAccounts.findAccountIdByMediaUserId("mu-tx-1").bind() shouldBe "acc-tx-1"

                    val phantomPrefs = UserPreferencesRecord(accountId = "acc-tx-1", theme = "light", updatedAtMs = 200L)
                    cachingPrefs.upsert(phantomPrefs).map {}.bind()
                    cachingPrefs.findByAccountId("acc-tx-1").bind()?.theme shouldBe "light"

                    raise(MiruError.Conflict("abort auth writes"))
                }.shouldBeLeft()

            cachingAccounts.findLinkedMediaUserIds("acc-tx-1").shouldBeRight() shouldBe emptySet()
            cachingAccounts.findAccountIdByMediaUserId("mu-tx-1").shouldBeRight().shouldBeNull()
            cachingPrefs.findByAccountId("acc-tx-1").shouldBeRight().shouldBeNull()
        }
    }
}

private fun FunSpecRootScope.cachingWebhookTargetTests(handleProvider: () -> DatabaseHandle) {
    context("CachingWebhookTargetRepository") {
        test("serves the runner's enabled-target lookup from a snapshot and reloads after create, edit, toggle, and delete") {
            val handle = handleProvider()
            val raw = ExposedWebhookTargetRepository(handle)
            val counted = CountingTargets(raw)
            val targets = CachingWebhookTargetRepository(counted)

            suspend fun readsAfter(write: suspend () -> Unit): Int {
                write()
                val before = counted.reads.get()
                repeat(3) {
                    targets.findEnabled().shouldBeRight() shouldContainExactly raw.findEnabled().shouldBeRight()
                    targets.findAll().shouldBeRight() shouldContainExactly raw.findAll().shouldBeRight()
                    for (record in raw.findAll().shouldBeRight()) {
                        targets.findById(record.id).shouldBeRight() shouldBe record
                    }
                }
                return counted.reads.get() - before
            }

            readsAfter { targets.insert(snapshotTarget("t-1")).shouldBeRight() } shouldBe 1
            readsAfter { targets.insert(snapshotTarget("t-2", enabled = false, createdAtMs = 50L)).shouldBeRight() } shouldBe 1
            targets.findEnabled().shouldBeRight().map { it.id } shouldContainExactly listOf("t-1")
            readsAfter { targets.update(snapshotTarget("t-2", enabled = true, createdAtMs = 50L)).shouldBeRight() } shouldBe 1
            targets.findEnabled().shouldBeRight().map { it.id } shouldContainExactly listOf("t-2", "t-1")
            readsAfter { targets.update(snapshotTarget("t-1", name = "Renamed")).shouldBeRight() } shouldBe 1
            targets.findById("t-1").shouldBeRight()?.name shouldBe "Renamed"
            readsAfter { targets.update(snapshotTarget("t-1", name = "Renamed", enabled = false)).shouldBeRight() } shouldBe 1
            targets.findEnabled().shouldBeRight().map { it.id } shouldContainExactly listOf("t-2")
            readsAfter { targets.deleteById("t-2").shouldBeRight() shouldBe true } shouldBe 1
            targets.findById("t-2").shouldBeRight().shouldBeNull()
            targets.findEnabled().shouldBeRight() shouldBe emptyList()
        }

        test("invalidateCache reloads cached serverIds after a scoped media server is deleted") {
            val handle = handleProvider()
            val servers = ExposedMediaServerRepository(handle)
            val raw = ExposedWebhookTargetRepository(handle)
            val counted = CountingTargets(raw)
            val targets = CachingWebhookTargetRepository(counted)

            servers.upsert(snapshotServer("srv-1")).shouldBeRight()
            val scoped =
                snapshotTarget("t-scoped").copy(
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-1"),
                )
            targets.insert(scoped).shouldBeRight()
            targets.findEnabled().shouldBeRight().single().serverIds shouldContainExactly listOf("srv-1")

            servers.delete("srv-1").shouldBeRight() shouldBe true
            targets.invalidateCache()
            val reloaded = targets.findEnabled().shouldBeRight().single()
            reloaded.serverScope shouldBe WebhookServerScope.SELECTED
            reloaded.serverIds shouldBe emptyList()
        }
    }
}

private fun FunSpecRootScope.liveActiveSessionTests(handleProvider: () -> DatabaseHandle) {
    context("LiveActiveSessionRepository") {
        test("returns exactly what active_sessions holds through restore, start, update, stop, and server removal") {
            val handle = handleProvider()
            val rawServers = ExposedMediaServerRepository(handle)
            val servers = CachingMediaServerRepository(rawServers)
            val users = ExposedUserRepository(handle)
            val rawSessions = ExposedActiveSessionRepository(handle)
            servers.upsert(snapshotServer("srv-live")).shouldBeRight()
            servers.upsert(snapshotServer("srv-gone", serverType = "jellyfin", createdAtMs = 200L)).shouldBeRight()
            for ((id, serverId) in listOf("mu-restored" to "srv-live", "mu-ghost" to "srv-gone")) {
                users
                    .upsert(
                        UserRecord(
                            id = id,
                            serverId = serverId,
                            externalUserId = "ext-$id",
                            username = id,
                            createdAtMs = 100L,
                            updatedAtMs = 100L,
                        ),
                    ).shouldBeRight()
            }
            // Left by an earlier run: one the live engine will restore, one for a server no runtime points at.
            rawSessions.upsert(persistedSession("srv-live", "7", "mu-restored", startedAtMs = 5_000L)).shouldBeRight()
            rawSessions.upsert(persistedSession("srv-gone", "3", "mu-ghost", startedAtMs = 6_000L)).shouldBeRight()

            var nowMs = 10_000L
            val ids = AtomicInteger()
            val engine =
                SessionStateEngine(
                    serverIdProvider = { "srv-live".right() },
                    userRepository = users,
                    activeSessionRepository = rawSessions,
                    playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    clock = { nowMs },
                    idGenerator = { "id-${ids.incrementAndGet()}" },
                )
            val counted = CountingSessions(rawSessions)
            val view = LiveActiveSessionRepository(delegate = counted, engines = listOf(engine), mediaServerRepository = servers)

            suspend fun shouldMatchTable() {
                view.findAll().shouldBeRight() shouldContainExactly rawSessions.findAll().shouldBeRight()
            }

            // Before the engine's first reconcile its memory is empty; the restored rows still show.
            shouldMatchTable()
            view.findAll().shouldBeRight().map { it.sessionKey } shouldContainExactly listOf("3", "7")

            // Three sessions starting in one poll share startedAtMs, so the tie-break order is what is compared.
            val restored = liveSnapshot("7", "ext-mu-restored", viewOffsetMs = 20_000L)
            val started =
                listOf(liveSnapshot("9", "ext-a"), liveSnapshot("10", "ext-b"), liveSnapshot("11", "ext-a", ratingKey = "rk-0"))
            engine.reconcile(listOf(restored) + started, ReconcileTrigger.PERIODIC).shouldBeRight()
            shouldMatchTable()
            view.findAll().shouldBeRight().map { it.sessionKey } shouldContainExactly listOf("10", "11", "9", "3", "7")

            // Progress-only polls change no session set: served from memory, fresh, with no table read.
            val readsBefore = counted.findAllCalls.get()
            nowMs = 20_000L
            engine
                .reconcile(listOf(restored.copy(viewOffsetMs = 90_000L)) + started, ReconcileTrigger.PERIODIC)
                .shouldBeRight()
            repeat(3) { shouldMatchTable() }
            view.findAll().shouldBeRight().single { it.sessionKey == "7" }.viewOffsetMs shouldBe 90_000L
            counted.findAllCalls.get() shouldBe readsBefore

            // A stop is visible on the next read.
            nowMs = 30_000L
            engine
                .reconcile(listOf(restored) + started.drop(1), ReconcileTrigger.NOTIFICATION, setOf(StoppedPlayback("9")))
                .shouldBeRight()
            shouldMatchTable()
            view.findAll().shouldBeRight().map { it.sessionKey } shouldContainExactly listOf("10", "11", "3", "7")

            // Removing the ghost's server cascades its row away without any engine noticing.
            servers.delete("srv-gone").shouldBeRight() shouldBe true
            shouldMatchTable()
            view.findAll().shouldBeRight().map { it.sessionKey } shouldContainExactly listOf("10", "11", "7")
        }

        test("rereads when a session starts between its table read and its memory read") {
            val handle = handleProvider()
            val servers = ExposedMediaServerRepository(handle)
            val users = ExposedUserRepository(handle)
            val rawSessions = ExposedActiveSessionRepository(handle)
            servers.upsert(snapshotServer("srv-live")).shouldBeRight()
            val engine =
                SessionStateEngine(
                    serverIdProvider = { "srv-live".right() },
                    userRepository = users,
                    activeSessionRepository = rawSessions,
                    playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
                    clock = { 10_000L },
                )
            engine.reconcile(listOf(liveSnapshot("1", "ext-a")), ReconcileTrigger.PERIODIC).shouldBeRight()
            val counted = CountingSessions(rawSessions)
            val view = LiveActiveSessionRepository(delegate = counted, engines = listOf(engine), mediaServerRepository = servers)
            counted.onNextFindAll = {
                engine
                    .reconcile(listOf(liveSnapshot("1", "ext-a"), liveSnapshot("2", "ext-b")), ReconcileTrigger.NOTIFICATION)
                    .shouldBeRight()
            }

            view.findAll().shouldBeRight() shouldContainExactly rawSessions.findAll().shouldBeRight()
            view.findAll().shouldBeRight().map { it.sessionKey } shouldContainExactly listOf("1", "2")
            // The first attempt's two reads disagreed, so it read the table again before trusting it.
            counted.findAllCalls.get() shouldBe 2
        }
    }
}
