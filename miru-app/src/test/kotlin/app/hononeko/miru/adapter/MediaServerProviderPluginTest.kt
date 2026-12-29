package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaServerManagementService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private const val PLUGIN_ENC_KEY = "plugin-provider-test-encryption-key-32c"
private const val PLUGIN_SECRET = "emby-super-secret-api-key-999"

private class FakeNotificationSource : MediaServerNotificationSource {
    val mutableEvents = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableReconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val wakeUpCalls = AtomicInteger(0)
    val startCalls = AtomicInteger(0)
    val stopCalls = AtomicInteger(0)

    override val events: SharedFlow<MediaServerEvent> = mutableEvents.asSharedFlow()
    override val reconnected: Flow<Unit> = mutableReconnected.asSharedFlow()
    override val connectionState: StateFlow<ConnectionState> = mutableState.asStateFlow()

    override fun wakeUp() {
        wakeUpCalls.incrementAndGet()
    }

    override fun start(): Job {
        startCalls.incrementAndGet()
        mutableState.value = ConnectionState.Connected
        return Job().apply { complete() }
    }

    override suspend fun stop() {
        stopCalls.incrementAndGet()
        mutableState.value = ConnectionState.Stopped
    }
}

private class CustomEmbyAdapter(
    private val machineId: String = "emby-mid-1",
    private val friendlyName: String = "Living Room Emby",
    private val sectionKeyByRatingKey: Map<String, String> = mapOf("rk-emby-1" to "sec-emby-movies"),
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    RealtimeEventSource {
    override val serverType: String = "emby"

    override fun events(): Flow<MediaServerEvent> = emptyFlow()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity(machineIdentifier = machineId, friendlyName = friendlyName, version = "4.8.10").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        listOf(MediaUser(externalId = "emby-u1", username = "hana", displayName = "Hana")).right()

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        MediaUserRoster(users = listOf(MediaUser(externalId = "emby-u1", username = "hana", displayName = "Hana")), complete = true).right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        listOf(LibrarySectionInfo(sectionKey = "sec-emby-movies", title = "Emby Movies", type = LibrarySectionType.MOVIE)).right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 1.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        LibraryItemsPage(
            totalSize = 1,
            offset = start,
            items =
                if (start == 0) {
                    listOf(
                        LibraryItemInfo(
                            ratingKey = "rk-emby-1",
                            sectionKey = sectionKey,
                            mediaType = MediaType.MOVIE,
                            title = "Spirited Away",
                            addedAtEpochSeconds = 1_700_000_000L,
                        ),
                    )
                } else {
                    emptyList()
                },
        ).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MediaItemDetails(
            ratingKey = ratingKey,
            mediaType = MediaType.MOVIE,
            title = "Spirited Away",
            librarySectionId = sectionKeyByRatingKey[ratingKey],
        ).right()

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        sectionKeyByRatingKey[ratingKey].right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/emby/Items/$ratingKey/Images/${if (isBackdrop) "Backdrop" else "Primary"}"

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = ArtworkData(byteArrayOf(1, 2, 3), "image/png").right()

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        listOf(MediaUserLibraryAccess(externalUserId = "emby-u1", allLibraries = false, sectionKeys = setOf("sec-emby-movies"))).right()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()
}

private class CustomEmbyProvider(
    val onOpen: (ServerInstanceConnectionConfig) -> Pair<MediaServerAdapter, FakeNotificationSource>,
) : MediaServerProvider {
    override val serverType: String = "emby"
    override val displayName: String = "Emby"
    val closedConnections = AtomicInteger(0)
    val revokedSecrets = mutableListOf<String?>()

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val (adapter, source) = onOpen(config)
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = source,
            onClose = { closedConnections.incrementAndGet() },
        )
    }

    override suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult {
        revokedSecrets += plainSecret
        return CredentialRevocationResult(
            revoked = !plainSecret.isNullOrBlank(),
            notice = "Revoked Emby token for ${record.name}.",
        )
    }
}

class MediaServerProviderPluginTest :
    FunSpec({
        test("a custom third MediaServerProvider works end-to-end across runtime, registry, status, management, and sync") {
            val dir = Files.createTempDirectory("miru-custom-provider-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                var latestSource: FakeNotificationSource? = null
                val provider =
                    CustomEmbyProvider { _ ->
                        val src = FakeNotificationSource().also { latestSource = it }
                        CustomEmbyAdapter() to src
                    }

                val runtime =
                    ServerInstanceRuntime(
                        provider = provider,
                        options = ServerRuntimeOptions(pollIntervalSeconds = 60, websocketEnabled = true),
                        databaseHandle = handle,
                        sessionConfig = SessionConfig(),
                        mediaServerRepository = serverRepo,
                        secretDecryptor = mediaServerSecretDecryptor(PLUGIN_ENC_KEY),
                        userRepository = userRepo,
                    )
                val collector =
                    LibraryStatsCollector(
                        adapter = runtime.adapter,
                        serverIdProvider = runtime.serverIdProvider,
                        libraryRepository = libraryRepo,
                        scope = workerScope,
                        enablePeriodicLoop = false,
                    )
                val userSync =
                    MediaUserSyncService(
                        adapter = runtime.adapter,
                        serverIdProvider = runtime.serverIdProvider,
                        userRepository = userRepo,
                        scope = workerScope,
                        enablePeriodicLoop = false,
                    )
                runtime.attachSyncWorkers(collector, userSync)

                val registry = MediaServerRegistry(listOf(runtime), serverRepo)
                val statusService = MediaServerStatusService(registry, serverRepo, userRepo)
                val managementService =
                    MediaServerManagementService(
                        mediaServerRegistry = registry,
                        mediaServerRepository = serverRepo,
                        mediaServerStatusService = statusService,
                        encryptionKey = PLUGIN_ENC_KEY,
                    )
                val adminPrincipal =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        email = null,
                        role = MiruRole.ADMIN,
                        linkedMediaUserIds = emptySet(),
                        authSource = AuthSource.API_KEY,
                    )

                // Dormant status uses provider.displayName with zero hardcoded provider names
                val dormantAdmin = statusService.listAdminServers().servers.single()
                dormantAdmin.serverType shouldBe "emby"
                dormantAdmin.name shouldBe "Emby"
                dormantAdmin.statusMessage shouldBe "No Emby server configured"

                // Seed encrypted Emby server row -> initialize activates provider + sync workers
                val encrypted =
                    CredentialCrypto
                        .encrypt(PLUGIN_SECRET, PLUGIN_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId = "emby-mid-1")
                        .shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-emby-1",
                            name = "Living Room Emby",
                            serverType = "emby",
                            machineId = "emby-mid-1",
                            baseUrl = "http://emby.local:8096",
                            encryptedToken = encrypted,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                runtime.initialize().shouldBeRight() shouldBe true
                runtime.isConfigured() shouldBe true
                runtime.serverIdProvider().shouldBeRight() shouldBe "srv-emby-1"
                registry.adapterForServer("srv-emby-1")?.serverType shouldBe "emby"
                registry.providerForType("emby") shouldBe provider

                // Notification source events and reconnect signals flow uniformly through ServerInstanceRuntime
                val src = latestSource.shouldNotBeNull()
                withTimeout(2_000) { runtime.websocketConnected.first { it } shouldBe true }
                val reconnectSeen = async { runtime.websocketReconnected.first() }
                kotlinx.coroutines.yield()
                src.mutableReconnected.tryEmit(Unit)
                withTimeout(2_000) { reconnectSeen.await() }

                // Quiesce the background startup bootstrap (postReloadSyncJob -> syncInitial -> deep scan
                // on unsnapshotted sections) before invoking explicit sync helpers so fail-fast deep-sync
                // Conflict protection does not race with startup initialization.
                runtime.awaitPostReloadSync()
                collector.stop()

                // Registry scheduled sync helpers and LibrarySyncTrigger operate over runtime-owned workers
                val syncEventSeen = async { registry.librarySyncEvents().first() }
                registry.runDeepLibraryScanAll().shouldBeRight() shouldContain "Scanned 1 server"
                withTimeout(2_000) { syncEventSeen.await().syncedSections shouldBe 1 }
                registry.runLibraryAccessSyncAll().shouldBeRight() shouldContain "Synced library access"
                registry.runLibraryMetadataEnrichAll().shouldBeRight()
                registry.runUserSyncAll().shouldBeRight() shouldContain "Synced 1 user"
                registry.syncUsersOf("srv-emby-1")
                registry.triggerSync(deep = false, sectionKey = null, serverId = "srv-emby-1").shouldBeRight().syncedSections shouldBe 1

                // MediaSectionAccessChecker resolves across non-Plex servers when serverId is omitted
                val checker = MediaSectionAccessChecker(libraryRepository = libraryRepo, adapterResolver = registry)
                val syncedUser = userRepo.findByServer("srv-emby-1").shouldBeRight().single()
                libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-emby-1", "sec-emby-movies", "Emby Movies", "movie", 1, updatedAtMs = 1L),
                    ).shouldBeRight()
                libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-emby-1",
                        listOf(
                            UserLibraryAccessRecord("srv-emby-1", syncedUser.externalUserId, false, setOf("sec-emby-movies"), 1L),
                        ),
                    ).shouldBeRight()
                val viewer =
                    MiruPrincipal(
                        accountId = "acc-hana",
                        username = "hana",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf(syncedUser.id),
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                checker.requireAccessForRatingKey(viewer, "rk-emby-1", serverId = null).shouldBeRight()
                statusService.listPublicServersFor(viewer).shouldBeRight().servers.single().serverType shouldBe "emby"

                // Disconnect delegates credential revocation to CustomEmbyProvider and closes connection resources
                val disconnected = managementService.disconnectServer(adminPrincipal, "srv-emby-1").shouldBeRight()
                disconnected.credentialRevoked shouldBe true
                disconnected.revocationNotice shouldBe "Revoked Emby token for Living Room Emby."
                provider.revokedSecrets shouldBe listOf(PLUGIN_SECRET)
                provider.closedConnections.get() shouldBe 1

                // Remove server cleanly succeeds once disconnected
                val removed = managementService.removeServer(adminPrincipal, "srv-emby-1").shouldBeRight()
                removed.removed shouldBe true
                removed.serverType shouldBe "emby"

                registry.stop()
            } finally {
                workerScope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("connection config toString redacts secrets and Jellyfin/Plex providers handle revocation notices safely") {
            val connCfg =
                ServerInstanceConnectionConfig(
                    baseUrl = "http://srv.local:8096",
                    secret = PLUGIN_SECRET,
                    pollIntervalSeconds = 15,
                    websocketEnabled = true,
                    clientIdentifier = "dev-1",
                )
            connCfg.toString() shouldNotContain PLUGIN_SECRET
            connCfg.toString() shouldContain "secret=***"

            val staticCfg = StaticServerConfig(baseUrl = "http://srv.local:8096", secret = PLUGIN_SECRET)
            staticCfg.toString() shouldNotContain PLUGIN_SECRET
            staticCfg.toString() shouldContain "secret=***"

            val sampleRecord =
                MediaServerRecord(
                    id = "srv-1",
                    name = "Test Server",
                    serverType = "jellyfin",
                    machineId = "mid-1",
                    baseUrl = "http://jf.local:8096",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )

            val plexRevoke = PlexMediaServerProvider().revokeCredentials(sampleRecord.copy(serverType = "plex"), "plex-tok")
            plexRevoke.revoked shouldBe false
            plexRevoke.notice.shouldNotBeNull() shouldContain "Authorized Devices"

            val jfMissingKey = JellyfinMediaServerProvider().revokeCredentials(sampleRecord, null)
            jfMissingKey.revoked shouldBe false
            jfMissingKey.notice.shouldNotBeNull() shouldContain "could not be decrypted"

            val jfFailed =
                JellyfinMediaServerProvider(
                    revokeApiKey = { _, key, _ -> MiruError.UpstreamUnavailable("jellyfin", "Failed with $key").left() },
                ).revokeCredentials(sampleRecord, PLUGIN_SECRET)
            jfFailed.revoked shouldBe false
            jfFailed.notice.shouldNotBeNull() shouldNotContain PLUGIN_SECRET

            val jfSucceeded =
                JellyfinMediaServerProvider(
                    revokeApiKey = { _, _, _ -> Unit.right() },
                ).revokeCredentials(sampleRecord, PLUGIN_SECRET)
            jfSucceeded.revoked shouldBe true
            jfSucceeded.notice shouldBe "The Miru API key was revoked on Jellyfin."

            // Empty registry triggerSync returns UpstreamUnavailable
            val dir = Files.createTempDirectory("miru-empty-reg-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val emptyReg = MediaServerRegistry(emptyList(), ExposedMediaServerRepository(handle))
                emptyReg.triggerSync(deep = false, sectionKey = null).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                val startedDeferred = CompletableDeferred<Unit>()
                startedDeferred.complete(Unit)
                startedDeferred.await()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
