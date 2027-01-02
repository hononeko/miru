package app.hononeko.miru.service

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.createSyncServices
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.registerLifecycleHandlers
import app.hononeko.miru.runtime.testLifecycleBundle
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import app.hononeko.miru.adapter.runtime.MediaUserSyncService

private class InMemorySyncUserRepository : UserRepository {
    private val byId = linkedMapOf<String, UserRecord>()

    // Like the real repository, upsert keeps the stored alias.
    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> {
        val saved = user.copy(alias = byId[user.id]?.alias)
        byId[user.id] = saved
        return saved.right()
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?> = byId[id].right()

    override suspend fun findByIds(ids: Collection<String>): Either<MiruError.PersistenceError, List<UserRecord>> =
        ids.distinct().mapNotNull { byId[it] }.right()

    override suspend fun findByExternalId(
        serverId: String,
        externalUserId: String,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        byId.values.firstOrNull { it.serverId == serverId && it.externalUserId == externalUserId }.right()

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>> =
        byId.values.filter { it.serverId == serverId }.right()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<UserRecord>> = byId.values.toList().right()

    override suspend fun updateLastSeen(
        id: String,
        lastSeenAtMs: Long,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> = false.right()

    override suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> {
        val updated = byId[id]?.copy(alias = alias, updatedAtMs = updatedAtMs) ?: return null.right()
        byId[id] = updated
        return updated.right()
    }

    override suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> {
        val user = byId[id]?.takeIf { it.alias == null } ?: return false.right()
        byId[id] = user.copy(alias = alias, updatedAtMs = updatedAtMs)
        return true.right()
    }
}

private class FakeUserAdapter(
    var rosterComplete: Boolean = false,
    var nextResult: () -> Either<MiruError, List<MediaUser>>,
) : MediaServerAdapter,
    UserRosterCapability {
    override val serverType: String = "plex"
    val fetchCalls = AtomicInteger(0)

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        fetchUsers().map { MediaUserRoster(users = it, complete = rosterComplete) }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("mach-1", "Main Plex", "1.41.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> {
        fetchCalls.incrementAndGet()
        return nextResult()
    }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()
}

@OptIn(ExperimentalCoroutinesApi::class)
class MediaUserSyncServiceTest :
    FunSpec({
        test("syncOnce upserts users, refreshes thumbUrl/displayName/email/username/isAdmin, and preserves omitted fields") {
            val dir = Files.createTempDirectory("miru-user-sync-test-")
            val dbPath = dir.resolve("sync.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                // Seed existing user that was previously discovered via active session without avatar/email
                userRepo
                    .upsert(
                        UserRecord(
                            id = "existing-yuki-id",
                            serverId = "srv-1",
                            externalUserId = "2002",
                            username = "yuki",
                            displayName = "Old Yuki",
                            email = "old-yuki@example.com",
                            thumbUrl = null,
                            isAdmin = false,
                            lastSeenAtMs = 50_000L,
                            createdAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                        ),
                    ).shouldBeRight()

                val nowMs = AtomicLong(100_000L)
                var currentUsers =
                    listOf(
                        MediaUser(
                            externalId = "99887766",
                            username = "kerrlab",
                            displayName = "Alex Kerr",
                            email = "alex@kerrlab.app",
                            thumbUrl = "https://plex.tv/users/owner/avatar?c=1",
                            isAdmin = true,
                        ),
                        MediaUser(
                            externalId = "2002",
                            username = "yuki_new",
                            displayName = "Yuki Tanaka",
                            email = "yuki@example.com",
                            thumbUrl = "https://plex.tv/users/yuki/avatar?c=2",
                            isAdmin = false,
                        ),
                    )

                val adapter = FakeUserAdapter { currentUsers.right() }
                val service =
                    MediaUserSyncService(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        userRepository = userRepo,
                        clock = { nowMs.get() },
                    )

                service.syncOnce().shouldBeRight() shouldBe 2

                val afterFirst = userRepo.findByServer("srv-1").shouldBeRight()
                afterFirst shouldHaveSize 2

                val yuki = userRepo.findByExternalId("srv-1", "2002").shouldBeRight()!!
                yuki.id shouldBe "existing-yuki-id"
                yuki.username shouldBe "yuki_new"
                yuki.displayName shouldBe "Yuki Tanaka"
                yuki.email shouldBe "yuki@example.com"
                yuki.thumbUrl shouldBe "https://plex.tv/users/yuki/avatar?c=2"
                yuki.lastSeenAtMs shouldBe 50_000L
                yuki.createdAtMs shouldBe 10_000L
                yuki.updatedAtMs shouldBe 100_000L

                val owner = userRepo.findByExternalId("srv-1", "99887766").shouldBeRight()!!
                owner.isAdmin shouldBe true
                owner.thumbUrl shouldBe "https://plex.tv/users/owner/avatar?c=1"

                // Subsequent sync where upstream omits thumbUrl/email/displayName preserves existing non-null fields,
                // while refreshing non-null fields like updated avatar URL or admin flag
                nowMs.set(200_000L)
                currentUsers =
                    listOf(
                        MediaUser(
                            externalId = "99887766",
                            username = "kerrlab",
                            displayName = "",
                            email = null,
                            thumbUrl = "https://plex.tv/users/owner/avatar?c=99",
                            isAdmin = true,
                        ),
                        MediaUser(
                            externalId = "2002",
                            username = "yuki_new",
                            displayName = "",
                            email = null,
                            thumbUrl = null,
                            isAdmin = false,
                        ),
                    )

                service.syncOnce().shouldBeRight() shouldBe 2

                val ownerAfterSecond = userRepo.findByExternalId("srv-1", "99887766").shouldBeRight()!!
                ownerAfterSecond.displayName shouldBe "Alex Kerr"
                ownerAfterSecond.email shouldBe "alex@kerrlab.app"
                ownerAfterSecond.thumbUrl shouldBe "https://plex.tv/users/owner/avatar?c=99"
                ownerAfterSecond.updatedAtMs shouldBe 200_000L

                val yukiAfterSecond = userRepo.findByExternalId("srv-1", "2002").shouldBeRight()!!
                yukiAfterSecond.displayName shouldBe "Yuki Tanaka"
                yukiAfterSecond.email shouldBe "yuki@example.com"
                yukiAfterSecond.thumbUrl shouldBe "https://plex.tv/users/yuki/avatar?c=2"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("syncOnce keeps an admin's alias while the synced name follows renames, and never copies the alias into it") {
            val dir = Files.createTempDirectory("miru-user-sync-alias-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("sync.db").toString())).shouldBeRight()
            try {
                ExposedMediaServerRepository(handle)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val userRepo = ExposedUserRepository(handle)
                var plexName = "mom42"
                val adapter =
                    FakeUserAdapter {
                        listOf(
                            MediaUser(
                                externalId = "3003",
                                username = "mom42",
                                displayName = plexName,
                                email = null,
                                thumbUrl = null,
                                isAdmin = false,
                            ),
                        ).right()
                    }
                val service =
                    MediaUserSyncService(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        userRepository = userRepo,
                        clock = { 100_000L },
                    )

                service.syncOnce().shouldBeRight() shouldBe 1
                val synced = userRepo.findByExternalId("srv-1", "3003").shouldBeRight().shouldNotBeNull()
                userRepo.updateAlias(synced.id, "Mom", updatedAtMs = 150_000L).shouldBeRight()

                // Renamed on Plex: the synced name follows, the alias stays and is still what Miru shows.
                plexName = "Margaret"
                service.syncOnce().shouldBeRight() shouldBe 1
                val renamed = userRepo.findById(synced.id).shouldBeRight().shouldNotBeNull()
                renamed.displayName shouldBe "Margaret"
                renamed.alias shouldBe "Mom"
                renamed.shownName shouldBe "Mom"

                // Plex sends no name: the last synced name stays, not the alias.
                plexName = ""
                service.syncOnce().shouldBeRight() shouldBe 1
                val unnamed = userRepo.findById(synced.id).shouldBeRight().shouldNotBeNull()
                unnamed.displayName shouldBe "Margaret"
                unnamed.alias shouldBe "Mom"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("syncOnce does not re-create Plex users who lost access to the server and never deletes existing ones") {
            val userRepo = InMemorySyncUserRepository()
            // A former user who watched something before access was removed: kept so the history stays attached.
            userRepo
                .upsert(
                    UserRecord(
                        id = "old-roommate-id",
                        serverId = "srv-1",
                        externalUserId = "4004",
                        username = "old_roommate",
                        displayName = "Old Roommate",
                        email = null,
                        thumbUrl = null,
                        isAdmin = false,
                        lastSeenAtMs = 40_000L,
                        createdAtMs = 10_000L,
                        updatedAtMs = 10_000L,
                    ),
                ).shouldBeRight()

            val xml = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString())
            val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val engine =
                MockEngine { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respond("""{"id":99887766,"username":"kerrlab","title":"Alex Kerr"}""", headers = json)
                        // old_roommate (4004) is still a plex.tv friend, but the server is no longer shared with them.
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respond(
                                """<MediaContainer size="2"><User id="2002" username="yuki" title="Yuki"/>""" +
                                    """<User id="4004" username="old_roommate" title="Old Roommate"/></MediaContainer>""",
                                headers = xml,
                            )
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/servers/mach-1/shared_servers" ->
                            respond(
                                """<MediaContainer size="1"><SharedServer userID="2002" allLibraries="1" shared="1"/></MediaContainer>""",
                                headers = xml,
                            )
                        request.url.encodedPath == "/" ->
                            respond(
                                """{"MediaContainer":{"machineIdentifier":"mach-1","friendlyName":"Main Plex","version":"1.41.0"}}""",
                                headers = json,
                            )
                        request.url.encodedPath == "/accounts" ->
                            respond(
                                """{"MediaContainer":{"Account":[{"id":0,"name":""},{"id":1,"name":"kerrlab"},""" +
                                    """{"id":2002,"name":"yuki"},{"id":4004,"name":"old_roommate"},{"id":5005,"name":"ex_friend"}]}}""",
                                headers = json,
                            )
                        else -> error("Unexpected path: ${request.url}")
                    }
                }
            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://plex.local:32400", token = "sync-test-token"),
                    httpClient = createPlexHttpClient(engine = engine),
                    plexTvBaseUrl = "https://plex.tv",
                )
            val nowMs = AtomicLong(100_000L)
            val service =
                MediaUserSyncService(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    userRepository = userRepo,
                    clock = { nowMs.get() },
                )

            // Two hourly syncs in a row: the former users must not come back on either one.
            service.syncOnce().shouldBeRight() shouldBe 2
            nowMs.set(3_700_000L)
            service.syncOnce().shouldBeRight() shouldBe 2

            val users = userRepo.findByServer("srv-1").shouldBeRight()
            users.map { it.externalUserId }.toSet() shouldBe setOf("4004", "99887766", "2002")
            userRepo.findByExternalId("srv-1", "5005").shouldBeRight() shouldBe null

            // Kept with the same id, so their history stays attached, but deactivated by the first sync and left so.
            val oldRoommate = userRepo.findByExternalId("srv-1", "4004").shouldBeRight()!!
            oldRoommate.id shouldBe "old-roommate-id"
            oldRoommate.lastSeenAtMs shouldBe 40_000L
            oldRoommate.deactivatedAtMs shouldBe 100_000L
            oldRoommate.updatedAtMs shouldBe 100_000L
            users.filterNot { it.isDeactivated }.map { it.externalUserId }.toSet() shouldBe setOf("99887766", "2002")
        }

        test("syncOnce deactivates users a complete roster leaves out, never admins, and reactivates them when listed again") {
            val userRepo = InMemorySyncUserRepository()
            fun seed(
                id: String,
                externalId: String,
                isAdmin: Boolean = false,
                deactivatedAtMs: Long? = null,
            ) = UserRecord(
                id = id,
                serverId = "srv-1",
                externalUserId = externalId,
                username = id,
                isAdmin = isAdmin,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                deactivatedAtMs = deactivatedAtMs,
            )
            // The owner under the local id "1" from before plex.tv was reachable: never deactivated.
            userRepo.upsert(seed("legacy-owner", "1", isAdmin = true)).shouldBeRight()
            userRepo.upsert(seed("yuki", "2002")).shouldBeRight()
            userRepo.upsert(seed("roommate", "4004")).shouldBeRight()
            userRepo.upsert(seed("ex-friend", "5005", deactivatedAtMs = 2_000L)).shouldBeRight()
            // Another server's users are not this sync's business.
            userRepo.upsert(seed("other-server-user", "4004").copy(id = "other", serverId = "srv-2")).shouldBeRight()

            val owner = MediaUser(externalId = "99887766", username = "kerrlab", displayName = "Alex", isAdmin = true)
            val yuki = MediaUser(externalId = "2002", username = "yuki", displayName = "Yuki")
            val roommate = MediaUser(externalId = "4004", username = "roommate", displayName = "Roommate")
            var listed = listOf(owner, yuki)
            val adapter = FakeUserAdapter(nextResult = { listed.right() }, rosterComplete = true)
            val nowMs = AtomicLong(10_000L)
            val service =
                MediaUserSyncService(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    userRepository = userRepo,
                    clock = { nowMs.get() },
                )
            suspend fun deactivatedAt(externalId: String, serverId: String = "srv-1") =
                userRepo.findByExternalId(serverId, externalId).shouldBeRight()!!.deactivatedAtMs

            service.syncOnce().shouldBeRight() shouldBe 2
            deactivatedAt("4004") shouldBe 10_000L
            deactivatedAt("5005") shouldBe 2_000L
            deactivatedAt("1") shouldBe null
            deactivatedAt("2002") shouldBe null
            deactivatedAt("99887766") shouldBe null
            deactivatedAt("4004", serverId = "srv-2") shouldBe null

            // An incomplete roster (plex.tv unreachable) deactivates no one, not even the owner it leaves out.
            nowMs.set(20_000L)
            adapter.rosterComplete = false
            listed = listOf(yuki)
            service.syncOnce().shouldBeRight() shouldBe 1
            deactivatedAt("99887766") shouldBe null
            deactivatedAt("4004") shouldBe 10_000L

            // Listed again: access is back.
            nowMs.set(30_000L)
            adapter.rosterComplete = true
            listed = listOf(owner, yuki, roommate)
            service.syncOnce().shouldBeRight() shouldBe 3
            deactivatedAt("4004") shouldBe null
            userRepo.findByExternalId("srv-1", "4004").shouldBeRight()!!.id shouldBe "roommate"
        }

        test("syncOnce skips creating a duplicate local Plex owner id 1 when a resolved Plex admin already exists") {
            val userRepo = InMemorySyncUserRepository()
            userRepo
                .upsert(
                    UserRecord(
                        id = "owner-id",
                        serverId = "srv-1",
                        externalUserId = "99887766",
                        username = "Vehkiya",
                        displayName = "Sergiu",
                        email = "sergiu@kerrlab.app",
                        isAdmin = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val adapter =
                FakeUserAdapter(rosterComplete = true) {
                    listOf(
                        MediaUser(externalId = "1", username = "Vehkiya", displayName = "Vehkiya", isAdmin = true),
                        MediaUser(externalId = "2002", username = "yuki", displayName = "Yuki", isAdmin = false),
                    ).right()
                }
            val service =
                MediaUserSyncService(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    userRepository = userRepo,
                    clock = { 10_000L },
                )

            service.syncOnce().shouldBeRight() shouldBe 1
            userRepo.findByExternalId("srv-1", "1").shouldBeRight() shouldBe null
            userRepo.findByExternalId("srv-1", "99887766").shouldBeRight()!!.deactivatedAtMs shouldBe null
            userRepo.findByExternalId("srv-1", "2002").shouldBeRight()!!.username shouldBe "yuki"

            // Offline server with no resolved Plex admin yet still allows local owner id 1.
            val offlineRepo = InMemorySyncUserRepository()
            val offlineService =
                MediaUserSyncService(
                    adapter = adapter,
                    serverIdProvider = { "srv-offline".right() },
                    userRepository = offlineRepo,
                    clock = { 10_000L },
                )
            offlineService.syncOnce().shouldBeRight() shouldBe 2
            offlineRepo.findByExternalId("srv-offline", "1").shouldBeRight()!!.isAdmin shouldBe true
        }

        test("handles unconfigured or failing adapter cleanly and runs periodic 1-hour loop") {
            runTest {
                val userRepo = InMemorySyncUserRepository()
                var configured = false
                val adapter =
                    FakeUserAdapter {
                        if (!configured) {
                            MiruError
                                .UpstreamUnavailable(
                                    provider = "plex",
                                    message = "Plex server is not configured",
                                    reason = UpstreamFailureReason.NOT_CONFIGURED,
                                ).left()
                        } else {
                            listOf(
                                MediaUser(
                                    externalId = "42",
                                    username = "alice",
                                    displayName = "Alice",
                                    thumbUrl = "https://plex.tv/users/alice/avatar",
                                    isAdmin = false,
                                ),
                            ).right()
                        }
                    }

                var afterSyncRuns = 0
                val service =
                    MediaUserSyncService(
                        adapter = adapter,
                        serverIdProvider = {
                            if (!configured) {
                                MiruError
                                    .UpstreamUnavailable(
                                        provider = "plex",
                                        message = "Plex server is not configured",
                                        reason = UpstreamFailureReason.NOT_CONFIGURED,
                                    ).left()
                            } else {
                                "srv-1".right()
                            }
                        },
                        userRepository = userRepo,
                        scope = this,
                        onUsersSynced = { afterSyncRuns++ },
                    )

                // Unconfigured syncOnce returns Left cleanly without throwing, and skips the after-sync hook
                service.syncOnce().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                afterSyncRuns shouldBe 0

                // Start loop while unconfigured, then configure and advance 1 hour
                service.start()
                runCurrent()
                userRepo.findByServer("srv-1").shouldBeRight() shouldHaveSize 0

                configured = true
                advanceTimeBy(1.hours)
                runCurrent()

                val synced = userRepo.findByServer("srv-1").shouldBeRight()
                synced shouldHaveSize 1
                synced.single().thumbUrl shouldBe "https://plex.tv/users/alice/avatar"
                afterSyncRuns shouldBe 1

                // Failing adapter on next tick does not crash loop
                adapter.nextResult = { MiruError.UpstreamUnavailable("plex", "timeout").left() }
                advanceTimeBy(1.hours)
                runCurrent()
                adapter.fetchCalls.get() shouldBe 2

                // Unexpected exception during periodic sync is caught without terminating loop,
                // and blank usernames fall back cleanly to existing username or externalId
                adapter.nextResult = { throw IllegalStateException("unexpected boom") }
                advanceTimeBy(1.hours)
                runCurrent()

                adapter.nextResult = {
                    listOf(
                        MediaUser(
                            externalId = "42",
                            username = "   ",
                            displayName = "Alice",
                            isAdmin = false,
                        ),
                        MediaUser(
                            externalId = "99",
                            username = "",
                            displayName = "",
                            isAdmin = false,
                        ),
                    ).right()
                }
                advanceTimeBy(1.hours)
                runCurrent()

                userRepo.findByExternalId("srv-1", "42").shouldBeRight()!!.username shouldBe "alice"
                userRepo.findByExternalId("srv-1", "99").shouldBeRight()!!.username shouldBe "99"

                service.stop()
            }
        }

        test("Application sync wiring creates, starts, stops, and cleans up sync services cleanly") {
            val dir = Files.createTempDirectory("miru-app-sync-wiring-")
            val dbPath = dir.resolve("wiring.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val mediaServerRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val runtimeManager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(baseUrl = "", token = "").toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = mediaServerRepo,
                    )
                val registry = MediaServerRegistry(listOf(runtimeManager), mediaServerRepo)

                val syncServices = createSyncServices(registry, libraryRepo, userRepo)
                val bundle =
                    testLifecycleBundle(
                        name = "sync-wiring",
                        syncServices = syncServices,
                        realtime = registry,
                        databaseHandle = handle,
                        extraCloseables = listOf(AutoCloseable { }),
                    )
                testApplication {
                    application {
                        registerLifecycleHandlers(bundles = listOf(bundle))
                    }
                    startApplication()
                }

                // Also verify cleanupOnStartupFailure closes resources safely when startup fails
                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("wiring2.db").toString())).shouldBeRight()
                val serverRepo2 = ExposedMediaServerRepository(handle2)
                val runtimeManager2 =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(baseUrl = "", token = "").toRuntimeOptions(),
                        databaseHandle = handle2,
                        mediaServerRepository = serverRepo2,
                    )
                val registry2 = MediaServerRegistry(listOf(runtimeManager2), serverRepo2)
                val syncServices2 =
                    createSyncServices(
                        registry2,
                        ExposedLibraryRepository(handle2),
                        ExposedUserRepository(handle2),
                    )
                val bundle2 =
                    testLifecycleBundle(
                        name = "sync-wiring-failure",
                        syncServices = syncServices2,
                        realtime = registry2,
                        databaseHandle = handle2,
                        extraCloseables = listOf(AutoCloseable { throw IllegalStateException("close error") }),
                    )
                cleanupOnStartupFailure(bundles = listOf(bundle2))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("syncOnce skips userRepository.upsert when user fields are unchanged despite advancing clock") {
            val baseRepo = InMemorySyncUserRepository()
            val upsertCount = AtomicInteger(0)
            val countingRepo =
                object : UserRepository by baseRepo {
                    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> {
                        upsertCount.incrementAndGet()
                        return baseRepo.upsert(user)
                    }
                }
            val nowMs = AtomicLong(100_000L)
            val users =
                listOf(
                    MediaUser(
                        externalId = "u-1",
                        username = "alice",
                        displayName = "Alice",
                        email = "alice@example.com",
                        thumbUrl = "https://plex.tv/u/1",
                        isAdmin = false,
                    ),
                )
            val service =
                MediaUserSyncService(
                    adapter = FakeUserAdapter(rosterComplete = true) { users.right() },
                    serverIdProvider = { "srv-1".right() },
                    userRepository = countingRepo,
                    clock = { nowMs.get() },
                )

            service.syncOnce().shouldBeRight() shouldBe 1
            upsertCount.get() shouldBe 1

            nowMs.set(500_000L)
            service.syncOnce().shouldBeRight() shouldBe 1
            upsertCount.get() shouldBe 1
        }
    })
