package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.GuardrailsConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.toDto
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditFilter
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.ConnectMediaServerCommand
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.StreamGuardrailRunner
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.event.SessionEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private class CapabilityTestNotificationSource : MediaServerNotificationSource {
    val startCalls = AtomicInteger(0)
    override val events: SharedFlow<MediaServerEvent> = MutableSharedFlow()
    override val reconnected: Flow<Unit> = emptyFlow()
    override val connectionState: StateFlow<ConnectionState> = MutableStateFlow(ConnectionState.Disconnected)

    override fun wakeUp() = Unit

    override fun start(): Job {
        startCalls.incrementAndGet()
        return Job().apply { complete() }
    }

    override suspend fun stop() = Unit
}

private class CapabilityRecordingAdapter(
    override val serverType: String,
    override val declaredCapabilities: MediaServerCapabilities,
    private val machineId: String = "$serverType-mid-1",
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability {
    val librarySectionCalls = AtomicInteger(0)
    val libraryAccessCalls = AtomicInteger(0)
    val userRosterCalls = AtomicInteger(0)
    val mediaSectionKeyCalls = AtomicInteger(0)
    val terminateCalls = AtomicInteger(0)

    override val libraryCatalog: LibraryCatalogCapability?
        get() = if (declaredCapabilities.supportsLibraries) this else null

    override val userRoster: UserRosterCapability?
        get() = if (declaredCapabilities.supportsUserRoster) this else null

    override val sessionControl: SessionControlCapability?
        get() = if (declaredCapabilities.supportsTermination) this else null

    override val mediaDetails: MediaDetailsCapability?
        get() = if (declaredCapabilities.supportsMediaDetails) this else null

    override val realtimeEvents: RealtimeEventSource?
        get() = if (declaredCapabilities.supportsRealtime) RealtimeEventSource { emptyFlow() } else null

    override val imageScaling: ImageScalingCapability?
        get() =
            if (declaredCapabilities.serverSideImageScaling) {
                object : ImageScalingCapability {
                    override val scaleMode: ImageScaleMode = ImageScaleMode.NATIVE_DIMENSIONS
                }
            } else {
                null
            }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity(machineIdentifier = machineId, friendlyName = "$serverType Server", version = "1.0.0").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> {
        userRosterCalls.incrementAndGet()
        return emptyList<MediaUser>().right()
    }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> {
        userRosterCalls.incrementAndGet()
        return MediaUserRoster(emptyList(), complete = true).right()
    }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> {
        libraryAccessCalls.incrementAndGet()
        return emptyList<MediaUserLibraryAccess>().right()
    }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> {
        librarySectionCalls.incrementAndGet()
        return emptyList<LibrarySectionInfo>().right()
    }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MiruError.NotFound("Media", ratingKey).left()

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> {
        mediaSectionKeyCalls.incrementAndGet()
        return null.right()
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

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> {
        terminateCalls.incrementAndGet()
        return Unit.right()
    }
}

private class CapabilityTestProvider(
    override val serverType: String,
    override val displayName: String,
    override val capabilities: MediaServerCapabilities,
    override val sortOrder: Int = MediaServerProvider.DEFAULT_SORT_ORDER,
    val adapter: CapabilityRecordingAdapter = CapabilityRecordingAdapter(serverType, capabilities),
    val notificationSource: CapabilityTestNotificationSource? = CapabilityTestNotificationSource(),
) : MediaServerProvider {
    var lastOpenedConfig: ServerInstanceConnectionConfig? = null

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        lastOpenedConfig = config
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = notificationSource,
        )
    }
}

class MediaServerCapabilitiesTest :
    FunSpec({
        val adminPrincipal =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                email = null,
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )

        val limitedLiveTvCapabilities =
            MediaServerCapabilities(
                supportsLibraries = false,
                supportsLibraryAccess = false,
                supportsUserRoster = false,
                supportsTermination = false,
                supportsRealtime = false,
                supportsDeepLinks = false,
                supportedMediaTypes = setOf(MediaType.LIVE_TV),
            )

        test("ServerInstanceRuntime and MediaServerRegistry gate realtime, library sync, user sync, and WS telemetry on capabilities") {
            val dir = Files.createTempDirectory("miru-caps-runtime-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val libraryRepo = ExposedLibraryRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)

                val liveTvProvider =
                    CapabilityTestProvider(
                        serverType = "dispatcharr",
                        displayName = "Dispatcharr",
                        capabilities = limitedLiveTvCapabilities,
                        sortOrder = 20,
                    )
                val runtime =
                    ServerInstanceRuntime(
                        provider = liveTvProvider,
                        options =
                            ServerRuntimeOptions(
                                pollIntervalSeconds = 60,
                                websocketEnabled = true,
                                staticConfig = StaticServerConfig(baseUrl = "http://dispatcharr.local:9191", secret = "tok"),
                            ),
                        databaseHandle = dbHandle,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                        featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV)),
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
                runtime.attachSyncWorkers(libraryStatsCollector = collector, userSyncService = userSync)
                runtime.libraryStatsCollector.shouldBeNull()
                runtime.userSyncService.shouldBeNull()

                val registry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf(liveTvProvider.serverType to liveTvProvider),
                        staticRuntimes = listOf(runtime),
                        enabledFeatures = setOf(MiruFeature.LIVE_TV),
                    )
                runtime.initialize().shouldBeRight() shouldBe true

                // Realtime is gated off even though options.websocketEnabled = true
                liveTvProvider.lastOpenedConfig.shouldNotBeNull().websocketEnabled shouldBe false
                runtime.websocketEnabled() shouldBe false
                liveTvProvider.notificationSource!!.startCalls.get() shouldBe 0
                registry.currentWebsocketStates().shouldBeEmpty()

                // Direct collector & userSync calls also short-circuit cleanly without upstream calls
                collector.syncInitial().shouldBeRight().syncedSections shouldBe 0
                collector.syncDeep().shouldBeRight().syncedSections shouldBe 0
                collector.syncFastCounts().shouldBeRight().syncedSections shouldBe 0
                collector.syncLibraryAccess().shouldBeRight() shouldBe 0
                collector.enrichMetadataIfNeeded().shouldBeRight().shouldBeNull()
                userSync.syncOnce().shouldBeRight() shouldBe 0
                userSync.syncIfServes("any").shouldBeRight() shouldBe false
                liveTvProvider.adapter.librarySectionCalls.get() shouldBe 0
                liveTvProvider.adapter.libraryAccessCalls.get() shouldBe 0
                liveTvProvider.adapter.userRosterCalls.get() shouldBe 0

                // Registry scheduled runners skip unsupported servers cleanly
                registry.runDeepLibraryScanAll().shouldBeRight() shouldContain "support library"
                registry.runLibraryAccessSyncAll().shouldBeRight() shouldContain "support library access"
                registry.runLibraryMetadataEnrichAll().shouldBeRight() shouldContain "support library"
                registry.runUserSyncAll().shouldBeRight() shouldContain "support user roster"

                // Explicit sync API returns 409 Conflict for unsupported server
                val serverId = runtime.serverIdProvider().shouldBeRight()
                registry.triggerSync(deep = true, sectionKey = null, serverId = serverId)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                registry.triggerSync(deep = true, sectionKey = null, serverId = null)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()

                // Status service & DTOs expose capabilities accurately under MediaFeaturePolicy
                MediaServerStatusService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                ).use { statusService ->
                    val pub = statusService.listPublicServers().servers.single()
                    pub.capabilities shouldBe limitedLiveTvCapabilities
                    pub.websocketEnabled shouldBe false
                    val pubDto = pub.toDto()
                    pubDto.capabilities.supportsLibraries shouldBe false
                    pubDto.capabilities.supportsTermination shouldBe false
                    pubDto.capabilities.supportsRealtime shouldBe false
                    pubDto.capabilities.supportedMediaTypes shouldContainExactly listOf("live_tv")

                    val admin = statusService.listAdminServers().servers.single()
                    admin.capabilities shouldBe limitedLiveTvCapabilities
                    admin.websocketEnabled shouldBe false
                    admin.toDto().capabilities.supportedMediaTypes shouldContainExactly listOf("live_tv")
                }

                // When ENABLE_LIVE_TV is disabled, effective capabilities strip live_tv
                val disabledRegistry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf(liveTvProvider.serverType to liveTvProvider),
                        staticRuntimes = listOf(runtime),
                        enabledFeatures = emptySet(),
                    )
                MediaServerStatusService(
                    mediaServerRegistry = disabledRegistry,
                    mediaServerRepository = serverRepo,
                ).use { disabledStatusService ->
                    disabledStatusService
                        .listPublicServers()
                        .servers
                        .single()
                        .capabilities
                        .supportedMediaTypes
                        .shouldBeEmpty()
                }

                registry.stop()
            } finally {
                workerScope.cancel()
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("MediaServerRegistry sorts dynamic runtimes by provider.sortOrder and onboarding derives allowed types from providers") {
            val dir = Files.createTempDirectory("miru-caps-sort-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)

                val navidrome =
                    CapabilityTestProvider(
                        serverType = "navidrome",
                        displayName = "Navidrome",
                        capabilities = MediaServerCapabilities(supportsTermination = false, supportedMediaTypes = setOf(MediaType.TRACK)),
                        sortOrder = 5,
                    )
                val dispatcharr =
                    CapabilityTestProvider(
                        serverType = "dispatcharr",
                        displayName = "Dispatcharr",
                        capabilities = limitedLiveTvCapabilities,
                        sortOrder = 1,
                    )

                val registry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf("navidrome" to navidrome, "dispatcharr" to dispatcharr),
                        mediaServersConfig =
                            MediaServersConfig(
                                servers =
                                    listOf(
                                        app.hononeko.miru.config.DeclaredMediaServerConfig(
                                            key = "MUSIC",
                                            serverType = "navidrome",
                                            baseUrl = "http://navidrome.local:4533",
                                            token = "nav-tok",
                                        ),
                                        app.hononeko.miru.config.DeclaredMediaServerConfig(
                                            key = "TV",
                                            serverType = "dispatcharr",
                                            baseUrl = "http://dispatcharr.local:9191",
                                            token = "tv-tok",
                                        ),
                                    ),
                            ),
                        runtimeFactory =
                            ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onResolved ->
                                ServerInstanceRuntime(
                                    provider = provider,
                                    options = options,
                                    databaseHandle = dbHandle,
                                    mediaServerRepository = serverRepo,
                                    userRepository = userRepo,
                                    targetServerId = targetServerId,
                                    runtimeKey = runtimeKey,
                                    onServerIdResolved = onResolved,
                                )
                            },
                    )
                registry.bootConfiguredServers(awaitInitialize = true)
                registry.runtimes.map { it.serverType } shouldContainExactly listOf("dispatcharr", "navidrome")

                // Onboarding validates against registered providers only
                val onboarding =
                    MediaServerOnboardingService(
                        mediaServerRegistry = registry,
                        mediaServerRepository = serverRepo,
                        encryptionKey = "test-encryption-key-with-32-plus-chars",
                    )
                val err =
                    onboarding
                        .connectServer(
                            adminPrincipal,
                            ConnectMediaServerCommand(
                                serverType = "plex",
                                baseUrl = "http://192.168.1.10:32400",
                                token = "secret-tok",
                            ),
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                err.fieldErrors["serverType"].shouldNotBeNull() shouldContain "navidrome"
                err.fieldErrors["serverType"].shouldNotBeNull() shouldContain "dispatcharr"

                // AppConfigLoader honors custom supportedServerTypes catalog
                val customEnv =
                    mapOf(
                        "DB_ENGINE" to "sqlite",
                        "AUTH_MODE" to "none",
                        "MEDIA_SERVER_TV_TYPE" to "dispatcharr",
                        "MEDIA_SERVER_TV_URL" to "http://dispatcharr.local:9191",
                        "MEDIA_SERVER_TV_TOKEN" to "tok-123",
                    )
                val rejectedDefault = AppConfigLoader.load(env = customEnv).shouldBeLeft()
                rejectedDefault.fieldErrors shouldContainKey "MEDIA_SERVER_TV_TYPE"
                val acceptedCustom =
                    AppConfigLoader.load(env = customEnv, supportedServerTypes = setOf("dispatcharr")).shouldBeRight()
                acceptedCustom.mediaServers.servers.single().serverType shouldBe "dispatcharr"

                registry.stop()
            } finally {
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("StreamControlService and StreamGuardrailRunner respect supportsTermination without noisy failures") {
            val dir = Files.createTempDirectory("miru-caps-control-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)
                val activeRepo = ExposedActiveSessionRepository(dbHandle)
                val guardrailRepo = ExposedGuardrailRuleRepository(dbHandle)
                val auditRepo = ExposedStreamTerminationAuditRepository(dbHandle)

                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-ltv",
                        name = "Live TV",
                        serverType = "dispatcharr",
                        machineId = "ltv-m1",
                        baseUrl = "http://dispatcharr.local:9191",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        id = "u-ltv",
                        serverId = "srv-ltv",
                        externalUserId = "ext-1",
                        username = "viewer",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                val session =
                    ActiveSessionRecord(
                        serverId = "srv-ltv",
                        sessionKey = "sk-1",
                        sessionId = "sid-1",
                        userId = "u-ltv",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "ch-1",
                                mediaType = "live_tv",
                                title = "News 4K",
                                durationMs = 0L,
                            ),
                        player = PlayerRecord(playerProduct = "TiviMate", location = "lan"),
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                videoResolution = "4k",
                            ),
                        state = "playing",
                        viewOffsetMs = 10_000L,
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    )
                activeRepo.upsert(session).shouldBeRight()

                val adapter = CapabilityRecordingAdapter("dispatcharr", limitedLiveTvCapabilities)
                val enforceService =
                    StreamControlService(
                        adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-ltv"),
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = guardrailRepo,
                        auditRepository = auditRepo,
                        guardrailsConfig = GuardrailsConfig(transcode4kMode = GuardrailMode.ENFORCE),
                    )

                // Manual termination returns 409 Conflict cleanly without calling adapter or logging TERMINATE_FAILED
                enforceService.terminateStream(adminPrincipal, "sid-1", "Maintenance", serverId = "srv-ltv")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
                adapter.terminateCalls.get() shouldBe 0
                auditRepo.query(TerminationAuditFilter()).shouldBeRight().items.shouldBeEmpty()

                // StreamGuardrailRunner in ENFORCE mode skips termination cleanly for unsupported server
                val sessionEvents = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 4)
                val runner =
                    StreamGuardrailRunner(
                        sessionEvents = sessionEvents,
                        currentSessionsProvider = { listOf(session) },
                        streamControlService = enforceService,
                        scope = runnerScope,
                    )
                runner.start()
                sessionEvents.emit(
                    SessionEvent.SessionStarted(
                        serverId = session.serverId,
                        key = ActiveSessionKey(session.serverId, session.sessionKey, session.media.ratingKey),
                        timestampMs = 2_000L,
                        session = session,
                    ),
                )
                delay(150)
                runner.stop()
                adapter.terminateCalls.get() shouldBe 0
                auditRepo.query(TerminationAuditFilter()).shouldBeRight().items.shouldBeEmpty()

                // WARN mode still records a warning audit entry without calling terminateSession
                val warnService =
                    StreamControlService(
                        adapterResolver = ServerAdapterResolver.single(adapter, serverId = "srv-ltv"),
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = guardrailRepo,
                        auditRepository = auditRepo,
                        guardrailsConfig = GuardrailsConfig(transcode4kMode = GuardrailMode.WARN),
                    )
                warnService.evaluateActiveSessions(listOf(session))
                adapter.terminateCalls.get() shouldBe 0
                val audits = auditRepo.query(TerminationAuditFilter()).shouldBeRight().items
                audits shouldHaveSize 1
                audits.single().action shouldBe TerminationAuditAction.WARNED
            } finally {
                runnerScope.cancel()
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "MediaSectionAccessChecker allows linked users when supportsLibraryAccess=false while staying fail-closed for others",
        ) {
            val dir = Files.createTempDirectory("miru-caps-access-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)
                val libraryRepo = ExposedLibraryRepository(dbHandle)

                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-ltv",
                        name = "Live TV",
                        serverType = "dispatcharr",
                        machineId = "ltv-m1",
                        baseUrl = "http://dispatcharr.local:9191",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-plex",
                        name = "Plex",
                        serverType = "plex",
                        machineId = "plex-m1",
                        baseUrl = "http://plex.local:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                val ltvUser =
                    userRepo.upsert(
                        UserRecord(
                            id = "u-carol",
                            serverId = "srv-ltv",
                            externalUserId = "carol-ext",
                            username = "carol",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val plexUser =
                    userRepo.upsert(
                        UserRecord(
                            id = "u-bob",
                            serverId = "srv-plex",
                            externalUserId = "bob-ext",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val ltvAdapter = CapabilityRecordingAdapter("dispatcharr", limitedLiveTvCapabilities)
                val plexAdapter = CapabilityRecordingAdapter("plex", MediaServerCapabilities.FULL)
                val resolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid ->
                            when (sid) {
                                "srv-ltv" -> ltvAdapter
                                "srv-plex" -> plexAdapter
                                else -> null
                            }
                        },
                        activeServerAdapters = { listOf("srv-ltv" to ltvAdapter, "srv-plex" to plexAdapter) },
                    )
                val checker =
                    MediaSectionAccessChecker(
                        libraryRepository = libraryRepo,
                        adapterResolver = resolver,
                        userRepository = userRepo,
                    )

                val carol =
                    MiruPrincipal(
                        accountId = "acc-carol",
                        username = "carol",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf(ltvUser.id),
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val bob =
                    MiruPrincipal(
                        accountId = "acc-bob",
                        username = "bob",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf(plexUser.id),
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val unlinked =
                    MiruPrincipal(
                        accountId = "acc-unlinked",
                        username = "guest",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = emptySet(),
                        authSource = AuthSource.SESSION_COOKIE,
                    )

                // Linked user on server without library-access RBAC is authorized without calling fetchMediaSectionKey
                checker.requireAccessForRatingKey(carol, "ch-4", serverId = "srv-ltv").shouldBeRight()
                ltvAdapter.mediaSectionKeyCalls.get() shouldBe 0

                // User linked only to Plex stays forbidden from Live TV server (fail-closed)
                checker.requireAccessForRatingKey(bob, "ch-4", serverId = "srv-ltv")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()

                // Unlinked user stays forbidden
                checker.requireAccessForRatingKey(unlinked, "ch-4", serverId = "srv-ltv")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
            } finally {
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("MediaServerRegistry clears stale active_sessions for skipped disabled-feature servers on boot") {
            val dir = Files.createTempDirectory("miru-caps-zombie-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)
                val activeRepo = ExposedActiveSessionRepository(dbHandle)

                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-disp-1",
                        name = "Dispatcharr",
                        serverType = "dispatcharr",
                        machineId = "disp-m1",
                        baseUrl = "http://dispatcharr.local:9191",
                        encryptedToken = "enc-dummy",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-disp-env",
                        name = "Dispatcharr Env",
                        serverType = "dispatcharr",
                        machineId = "disp-env-m2",
                        baseUrl = "http://dispatcharr-env.local:9191",
                        encryptedToken = null,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        id = "u-client-tivimate",
                        serverId = "srv-disp-1",
                        externalUserId = "client:tivimate",
                        username = "TiviMate",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        id = "u-client-env",
                        serverId = "srv-disp-env",
                        externalUserId = "client:kodi",
                        username = "Kodi",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-disp-1",
                        sessionKey = "disp:ch-1:hash",
                        sessionId = "disp:ch-1:hash",
                        userId = "u-client-tivimate",
                        media = MediaMetadataRecord(ratingKey = "channel:ch-1", mediaType = "live_tv", title = "ESPN HD", durationMs = 0L),
                        viewOffsetMs = 0L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                        player = PlayerRecord(playerName = "TiviMate", playerProduct = "TiviMate"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()
                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-disp-env",
                        sessionKey = "disp-env:ch-2:hash",
                        sessionId = "disp-env:ch-2:hash",
                        userId = "u-client-env",
                        media = MediaMetadataRecord(ratingKey = "channel:ch-2", mediaType = "live_tv", title = "BBC", durationMs = 0L),
                        viewOffsetMs = 0L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                        player = PlayerRecord(playerName = "Kodi", playerProduct = "Kodi"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    ),
                ).shouldBeRight()
                activeRepo.findAll().shouldBeRight() shouldHaveSize 2

                val gatedProvider =
                    object : MediaServerProvider {
                        override val serverType = "dispatcharr"
                        override val displayName = "Dispatcharr"
                        override val category = MediaServerCategory.LIVE_TV
                        override val requiredFeature = MiruFeature.LIVE_TV
                        override val capabilities = limitedLiveTvCapabilities.copy(supportsUserIdentity = false)

                        override fun openConnection(
                            config: ServerInstanceConnectionConfig,
                            pipelineScope: CoroutineScope,
                        ): OpenedServerConnection = error("Must not start disabled provider")
                    }

                val skippedIds = mutableListOf<String>()
                val registry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf(gatedProvider.serverType to gatedProvider),
                        runtimeFactory =
                            ServerRuntimeFactory { _, _, _, _, _ ->
                                error("Must not start disabled provider")
                            },
                        enabledFeatures = emptySet(),
                        onSkippedDisabledServer = { sid ->
                            skippedIds += sid
                            activeRepo.deleteStaleMissing(sid, emptySet()).fold(ifLeft = {}, ifRight = {})
                        },
                    )
                registry.bootConfiguredServers()

                skippedIds.toSet() shouldBe setOf("srv-disp-1", "srv-disp-env")
                activeRepo.findAll().shouldBeRight().shouldBeEmpty()
            } finally {
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test(
            "StreamControlService skips CONCURRENT_STREAMS guardrail and listUsers hides unlinked synthetic users " +
                "when supportsUserIdentity=false",
        ) {
            val dir = Files.createTempDirectory("miru-caps-anon-")
            val dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val runnerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val serverRepo = ExposedMediaServerRepository(dbHandle)
                val userRepo = ExposedUserRepository(dbHandle)
                val activeRepo = ExposedActiveSessionRepository(dbHandle)
                val historyRepo = ExposedPlaybackHistoryRepository(dbHandle)
                val ruleRepo = ExposedGuardrailRuleRepository(dbHandle)
                val auditRepo = ExposedStreamTerminationAuditRepository(dbHandle)

                val anonCaps = limitedLiveTvCapabilities.copy(supportsUserIdentity = false)
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-disp-anon",
                        name = "Dispatcharr",
                        serverType = "dispatcharr",
                        machineId = "disp-anon-1",
                        baseUrl = "http://dispatcharr.local:9191",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-plex-real",
                        name = "Plex",
                        serverType = "plex",
                        machineId = "plex-real-1",
                        baseUrl = "http://plex.local:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                userRepo.upsert(
                    UserRecord(
                        id = "u-synth-1",
                        serverId = "srv-disp-anon",
                        externalUserId = "client:tivimate",
                        username = "TiviMate",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        id = "u-real-1",
                        serverId = "srv-plex-real",
                        externalUserId = "100",
                        username = "alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                val sessions =
                    listOf(1, 2, 3).map { idx ->
                        ActiveSessionRecord(
                            serverId = "srv-disp-anon",
                            sessionKey = "sk-$idx",
                            sessionId = "sid-$idx",
                            userId = "u-synth-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "ch-$idx",
                                    mediaType = "live_tv",
                                    title = "Channel $idx",
                                    durationMs = 0L,
                                ),
                            viewOffsetMs = 0L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                            player = PlayerRecord(playerName = "TiviMate", playerProduct = "TiviMate"),
                            startedAtMs = 1_000L * idx,
                            lastSeenAtMs = 2_000L * idx,
                        )
                    }
                sessions.forEach { activeRepo.upsert(it).shouldBeRight() }

                val dispAdapter = CapabilityRecordingAdapter("dispatcharr", anonCaps)
                val plexAdapter = CapabilityRecordingAdapter("plex", MediaServerCapabilities.FULL)
                val resolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid -> if (sid == "srv-disp-anon") dispAdapter else plexAdapter },
                        capabilitiesForServer = { sid -> if (sid == "srv-disp-anon") anonCaps else MediaServerCapabilities.FULL },
                        activeServerAdapters = { listOf("srv-disp-anon" to dispAdapter, "srv-plex-real" to plexAdapter) },
                    )
                val controlService =
                    StreamControlService(
                        adapterResolver = resolver,
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = ruleRepo,
                        auditRepository = auditRepo,
                        guardrailsConfig =
                            GuardrailsConfig(
                                concurrentStreamsMode = GuardrailMode.WARN,
                                concurrentStreamsMax = 1,
                            ),
                        clock = { 10_000L },
                    )
                controlService.evaluateActiveSessions(sessions)
                auditRepo.query(TerminationAuditFilter()).shouldBeRight().items.shouldBeEmpty()

                val streamsAndUsers =
                    StreamsAndUsersService(
                        activeSessionRepository = activeRepo,
                        playbackHistoryRepository = historyRepo,
                        userRepository = userRepo,
                        mediaServerRepository = serverRepo,
                        capabilitiesForServer = { sid -> if (sid == "srv-disp-anon") anonCaps else MediaServerCapabilities.FULL },
                    )
                val listedUsers = streamsAndUsers.listUsers(adminPrincipal, includeStats = false).shouldBeRight()
                listedUsers.users.map { it.username } shouldContainExactly listOf("alice")
            } finally {
                runnerScope.cancel()
                dbHandle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
