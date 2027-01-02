package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.ImageScaleMode
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.SecretDecryptor
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig

private val testEncryptionKey = TestCredentials.encryptionKey(seed = "media-server-provider-platform")

private class InMemoryPlatformServerRepository(
    initial: List<MediaServerRecord> = emptyList(),
) : MediaServerRepository {
    private val records = linkedMapOf<String, MediaServerRecord>()

    init {
        for (r in initial) {
            records[r.id] = r
        }
    }

    override suspend fun upsert(server: MediaServerRecord): Either<MiruError.PersistenceError, MediaServerRecord> {
        val existing = records[server.id] ?: records.values.firstOrNull { it.machineId == server.machineId }
        val resolvedSlug = server.slug.ifBlank { existing?.slug?.ifBlank { server.id } ?: server.id }
        val merged =
            server.copy(
                id = existing?.id ?: server.id,
                slug = resolvedSlug,
                encryptedToken = server.encryptedToken ?: existing?.encryptedToken,
            )
        records[merged.id] = merged
        return Either.Right(merged)
    }

    override suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> {
        val existing = records[id] ?: return Either.Right(null)
        val updated =
            existing.copy(
                name = name,
                baseUrl = baseUrl,
                encryptedToken = encryptedToken,
                clientIdentifier = clientIdentifier,
                updatedAtMs = updatedAtMs,
            )
        records[id] = updated
        return Either.Right(updated)
    }

    override suspend fun clearCredentials(
        id: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(records[id])

    override suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(records[id])

    override suspend fun updateSlug(
        id: String,
        slug: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(records[id])

    override suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        allowSelfLinking: app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(records[id])

    override suspend fun countServerData(id: String): Either<MiruError.PersistenceError, ServerDataCounts> =
        Either.Right(ServerDataCounts())

    override suspend fun countAllServerData(): Either<MiruError.PersistenceError, Map<String, ServerDataCounts>> =
        Either.Right(emptyMap())

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(records[id])

    override suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(records.values.firstOrNull { it.slug == slug })

    override suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(records[ref] ?: records.values.firstOrNull { it.slug == ref })

    override suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(records.values.firstOrNull { it.machineId == machineId })

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>> =
        Either.Right(records.values.toList())

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        Either.Right(records.remove(id) != null)
}

private class StubMusicProvider(
    override val serverType: String = MediaServerProviderCatalog.NAVIDROME,
    override val displayName: String = "Navidrome",
    val capturedConfigs: MutableList<ServerInstanceConnectionConfig> = mutableListOf(),
) : MediaServerProvider {
    override val category: MediaServerCategory = MediaServerCategory.MUSIC
    override val requiredFeature: MiruFeature = MiruFeature.MUSIC
    override val supportedAuthMethods: Set<ServerAuthMethod> =
        linkedSetOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)
    override val sortOrder: Int = 10
    override val capabilities: MediaServerCapabilities =
        MediaServerCapabilities(
            supportsLibraries = false,
            supportsLibraryAccess = false,
            supportsTermination = false,
            supportsRealtime = false,
            supportsPlaybackProgress = false,
            supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
        )

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        capturedConfigs += config
        val adapter =
            object : FullMediaServerAdapter {
                override val serverType: String = this@StubMusicProvider.serverType
                override val capabilities: MediaServerCapabilities = this@StubMusicProvider.capabilities
                override val scaleMode: ImageScaleMode = ImageScaleMode.NATIVE_DIMENSIONS

                override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                    Either.Right(
                        ServerIdentity(
                            machineIdentifier = "navi-machine-1",
                            friendlyName = "Home Navidrome",
                            version = "0.54.0",
                            platform = "Navidrome",
                        ),
                    )

                override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
                    Either.Right(emptyList())

                override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = Either.Right(emptyList())

                override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
                    Either.Right(emptyList())

                override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
                    Either.Right(emptyList())

                override suspend fun fetchLibraryCount(
                    sectionKey: String,
                    itemType: LibraryItemType?,
                ): Either<MiruError, Int> = Either.Right(0)

                override suspend fun fetchLibraryItems(
                    sectionKey: String,
                    start: Int,
                    size: Int,
                    itemType: LibraryItemType?,
                ): Either<MiruError, LibraryItemsPage> = Either.Right(LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()))

                override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
                    Either.Left(MiruError.NotFound("Media item", ratingKey))

                override suspend fun fetchArtwork(
                    path: String,
                    width: Int?,
                    height: Int?,
                ): Either<MiruError, ArtworkData> = Either.Left(MiruError.NotFound("Artwork", path))

                override fun mediaArtworkPath(
                    ratingKey: String,
                    isBackdrop: Boolean,
                ): String? = null

                override suspend fun terminateSession(
                    sessionId: String,
                    reason: String,
                ): Either<MiruError, Unit> = Either.Left(MiruError.Conflict("Unsupported"))

                override suspend fun fetchPlaybackHistory(
                    cursor: String?,
                    pageSize: Int,
                    sinceMs: Long?,
                    excludedSectionKeys: Set<String>,
                    allowedExternalUserIds: Set<String>?,
                ): Either<MiruError, MediaServerHistoryPage> =
                    Either.Left(MiruError.UpstreamUnavailable(serverType, "Unsupported"))

                override fun events(): Flow<MediaServerEvent> = emptyFlow()
            }
        return OpenedServerConnection(adapter = adapter)
    }
}

class MediaServerProviderPlatformTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
            )

        test("MediaServerProviderCatalog maps categories, features, auth methods, and enabledServerTypes") {
            MediaServerProviderCatalog.BUILT_IN_SERVER_TYPES shouldContainExactly listOf("plex", "jellyfin", "silo")
            MediaServerProviderCatalog.ALL_SERVER_TYPES shouldContainExactly
                listOf("plex", "jellyfin", "silo", "navidrome", "opensubsonic", "dispatcharr")

            MediaServerProviderCatalog.requiredFeatureFor("navidrome") shouldBe MiruFeature.MUSIC
            MediaServerProviderCatalog.requiredFeatureFor("opensubsonic") shouldBe MiruFeature.MUSIC
            MediaServerProviderCatalog.requiredFeatureFor("dispatcharr") shouldBe MiruFeature.LIVE_TV
            MediaServerProviderCatalog.requiredFeatureFor("nodecasttv") shouldBe null
            MediaServerProviderCatalog.isKnownServerType("nodecasttv") shouldBe false
            MediaServerProviderCatalog.requiredFeatureFor("plex") shouldBe null

            MediaServerProviderCatalog.enabledServerTypes(emptySet()) shouldContainExactly listOf("plex", "jellyfin", "silo")
            MediaServerProviderCatalog.enabledServerTypes(setOf(MiruFeature.MUSIC)) shouldContainExactly
                listOf("plex", "jellyfin", "silo", "navidrome", "opensubsonic")
            MediaServerProviderCatalog.enabledServerTypes(setOf(MiruFeature.LIVE_TV)) shouldContainExactly
                listOf("plex", "jellyfin", "silo", "dispatcharr")

            MediaServerProviderCatalog.categoryFor("navidrome") shouldBe MediaServerCategory.MUSIC
            MediaServerProviderCatalog.categoryFor("dispatcharr") shouldBe MediaServerCategory.LIVE_TV
            MediaServerProviderCatalog.supportedAuthMethodsFor("navidrome") shouldBe
                linkedSetOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)

            MediaServerCapabilities.MUSIC_MEDIA_TYPES shouldBe setOf(MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK)
            MediaServerCapabilities.LIVE_TV_MEDIA_TYPES shouldBe setOf(MediaType.LIVE_TV)
            MediaServerCapabilities.FULL.supportsMediaDetails shouldBe true
            MediaServerCapabilities.FULL.supportsPlaybackProgress shouldBe true
            MediaServerCapabilities.FULL.supportsUserIdentity shouldBe true
        }

        test("ServerCredentials and connection configs redact tokens and passwords in toString") {
            val token = TestCredentials.token()
            val tokenCreds = ServerCredentials.Token(token)
            tokenCreds.toString() shouldNotContain token

            val password = TestCredentials.password()
            val userPassCreds = ServerCredentials.UsernamePassword("alice", password)
            userPassCreds.toString() shouldContain "alice"
            userPassCreds.toString() shouldNotContain password

            val connConfig =
                ServerInstanceConnectionConfig(
                    baseUrl = "http://navidrome:4533",
                    credentials = userPassCreds,
                    pollIntervalSeconds = 20,
                    websocketEnabled = false,
                )
            connConfig.secret shouldBe password
            connConfig.toString() shouldNotContain password
        }

        test("preserves persisted gated server rows when feature flag is disabled and rejects probe/connect with 409 Conflict") {
            val naviPassword = TestCredentials.password()
            val encrypted =
                CredentialCrypto
                    .encrypt(
                        plaintext = ServerCredentialsCodec.encode(ServerCredentials.UsernamePassword("alice", naviPassword)),
                        encryptionKey = testEncryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = "navi-mach-99",
                    ).shouldBeRight()
            val storedMusicServer =
                MediaServerRecord(
                    id = "srv-navi-1",
                    slug = "home-music",
                    name = "Home Navidrome",
                    serverType = "navidrome",
                    machineId = "navi-mach-99",
                    baseUrl = "http://navidrome.local:4533",
                    encryptedToken = encrypted,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val repo = InMemoryPlatformServerRepository(listOf(storedMusicServer))
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = repo,
                    providers = emptyMap(),
                    runtimeFactory =
                        ServerRuntimeFactory { _, _, _, _, _ ->
                            error("Should not boot runtime for disabled music provider")
                        },
                    enabledFeatures = emptySet(),
                )

            registry.bootConfiguredServers(awaitInitialize = true)
            registry.runtimes shouldBe emptyList()
            repo.findById("srv-navi-1").shouldBeRight().shouldNotBeNull()

            val statusService = MediaServerStatusService(registry, repo, encryptionKey = testEncryptionKey)
            val adminList = statusService.listAdminServers()
            adminList.availableProviders shouldBe emptyList()
            adminList.activeCount shouldBe 0
            val entry = adminList.servers.single()
            entry.id shouldBe "srv-navi-1"
            entry.configured shouldBe false
            entry.authMethod shouldBe "USERNAME_PASSWORD"
            entry.authUsername shouldBe "alice"
            entry.statusMessage.orEmpty() shouldContain "ENABLE_MUSIC=false"
            statusService.close()

            val onboarding =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = testEncryptionKey,
                )
            val probeErr =
                onboarding
                    .probeServer(
                        admin,
                        ProbeMediaServerCommand(
                            serverType = "navidrome",
                            baseUrl = "http://navidrome.local:4533",
                            authMethod = "USERNAME_PASSWORD",
                            username = "alice",
                            password = TestCredentials.password(),
                        ),
                    ).shouldBeLeft()
            probeErr.shouldBeInstanceOf<MiruError.Conflict>()
            probeErr.message shouldContain "ENABLE_MUSIC=true"

            val connectErr =
                onboarding
                    .connectServer(
                        admin,
                        ConnectMediaServerCommand(
                            serverType = "dispatcharr",
                            baseUrl = "http://dispatcharr.local:9191",
                            token = TestCredentials.token(),
                        ),
                    ).shouldBeLeft()
            connectErr.shouldBeInstanceOf<MiruError.Conflict>()
            connectErr.message shouldContain "ENABLE_LIVE_TV=true"
        }

        test("connects USERNAME_PASSWORD provider, encrypts password, activates runtime with credentials, and exposes availableProviders") {
            val repo = InMemoryPlatformServerRepository()
            val provider = StubMusicProvider()
            val userRepo = mockk<UserRepository>(relaxed = true)
            val activeSessionRepo = mockk<ActiveSessionRepository>(relaxed = true)
            val playbackRepo = mockk<PlaybackWriteRepository>(relaxed = true)
            coEvery { activeSessionRepo.findByServer(any()) } returns Either.Right(emptyList())

            val decryptor =
                SecretDecryptor { encrypted, recordId ->
                    CredentialCrypto.decrypt(encrypted, testEncryptionKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId)
                }
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = repo,
                    providers = mapOf(provider.serverType to provider),
                    runtimeFactory =
                        ServerRuntimeFactory { p, runtimeKey, options, targetServerId, onResolved ->
                            ServerInstanceRuntime(
                                provider = p,
                                options = options,
                                mediaServerRepository = repo,
                                secretDecryptor = decryptor,
                                userRepository = userRepo,
                                activeSessionRepository = activeSessionRepo,
                                playbackHistoryRepository = playbackRepo,
                                targetServerId = targetServerId,
                                runtimeKey = runtimeKey,
                                onServerIdResolved = onResolved,
                            )
                        },
                    enabledFeatures = setOf(MiruFeature.MUSIC),
                )

            val onboarding =
                MediaServerOnboardingService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = repo,
                    encryptionKey = testEncryptionKey,
                    dnsResolver = { listOf(java.net.InetAddress.getByName("192.168.1.50")) },
                )

            val rawPassword = TestCredentials.password()
            val paddedPassword = " $rawPassword "
            val connectCmd =
                ConnectMediaServerCommand(
                    serverType = "navidrome",
                    baseUrl = "http://192.168.1.50:4533",
                    authMethod = "USERNAME_PASSWORD",
                    username = "alice",
                    password = paddedPassword,
                )
            connectCmd.toString() shouldNotContain rawPassword

            val connected = onboarding.connectServer(admin, connectCmd).shouldBeRight()
            connected.serverType shouldBe "navidrome"
            connected.hotReloaded shouldBe true

            val persisted = repo.findById(connected.serverId).shouldBeRight().shouldNotBeNull()
            val encryptedPayload = persisted.encryptedToken.shouldNotBeNull()
            encryptedPayload shouldNotContain rawPassword
            encryptedPayload shouldNotContain "alice"
            val decryptedEnvelope =
                CredentialCrypto
                    .decrypt(
                        encrypted = encryptedPayload,
                        encryptionKey = testEncryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = persisted.machineId,
                    ).shouldBeRight()
            ServerCredentialsCodec.decode(decryptedEnvelope).shouldBeRight() shouldBe
                ServerCredentials.UsernamePassword("alice", paddedPassword)

            // Both probe and runtime activation received typed UsernamePassword credentials with spaces preserved
            val runtimeConfig = provider.capturedConfigs.last()
            runtimeConfig.credentials shouldBe ServerCredentials.UsernamePassword("alice", paddedPassword)

            // Polling-only connection (notificationSource == null) disables websocketEnabled and realtime reporting
            val statusService = MediaServerStatusService(registry, repo, encryptionKey = testEncryptionKey)
            val adminList = statusService.listAdminServers()
            adminList.availableProviders.size shouldBe 1
            val descriptor = adminList.availableProviders.single()
            descriptor.serverType shouldBe "navidrome"
            descriptor.category shouldBe MediaServerCategory.MUSIC
            descriptor.authMethods shouldContainExactly listOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)

            val status = adminList.servers.single()
            status.authMethod shouldBe "USERNAME_PASSWORD"
            status.authUsername shouldBe "alice"
            status.websocketEnabled shouldBe false
            registry.currentWebsocketStates().isEmpty() shouldBe true

            // Known catalog provider with feature enabled but not installed returns honest "not installed" conflict
            val notInstalled =
                onboarding
                    .probeServer(
                        admin,
                        ProbeMediaServerCommand(
                            serverType = "opensubsonic",
                            baseUrl = "http://192.168.1.50:4747",
                            token = TestCredentials.apiKey(prefix = "sub"),
                        ),
                    ).shouldBeLeft()
            notInstalled.shouldBeInstanceOf<MiruError.Conflict>()
            notInstalled.message shouldContain "not installed"
            notInstalled.message shouldNotContain "ENABLE_MUSIC=true"

            statusService.close()
            registry.stop()
        }

        test("fails closed on unrecognized credential envelope type and uses fallback capabilities for disabled servers") {
            val repo = InMemoryPlatformServerRepository()
            val futureSecret = TestCredentials.password()
            val enc =
                CredentialCrypto
                    .encrypt(
                        plaintext = """${ServerCredentialsCodec.ENVELOPE_V1_PREFIX}{"type":"future_oauth2","token":"$futureSecret"}""",
                        encryptionKey = testEncryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = "mach-bad",
                    ).shouldBeRight()
            repo.upsert(
                MediaServerRecord(
                    id = "srv-bad-auth",
                    slug = "navi-bad",
                    name = "Corrupted Auth",
                    serverType = "navidrome",
                    machineId = "mach-bad",
                    baseUrl = "http://navidrome:4533",
                    encryptedToken = enc,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            )

            val decryptor =
                SecretDecryptor { encrypted, recordId ->
                    CredentialCrypto.decrypt(encrypted, testEncryptionKey, CredentialPurpose.MEDIA_SERVER_TOKEN, recordId)
                }
            val runtime =
                ServerInstanceRuntime(
                    provider = StubMusicProvider(),
                    mediaServerRepository = repo,
                    secretDecryptor = decryptor,
                    userRepository = mockk(relaxed = true),
                    activeSessionRepository = mockk(relaxed = true),
                    playbackHistoryRepository = mockk(relaxed = true),
                    targetServerId = "srv-bad-auth",
                    runtimeKey = "srv-bad-auth",
                )
            val err = runtime.initialize().shouldBeLeft()
            err.shouldBeInstanceOf<MiruError.ValidationError>()
            err.message shouldContain "future_oauth2"
            err.message shouldNotContain futureSecret

            // Disabled provider record gets conservative non-FULL fallback capabilities
            val disabledRegistry =
                MediaServerRegistry(
                    mediaServerRepository = repo,
                    providers = emptyMap(),
                    runtimeFactory =
                        ServerRuntimeFactory { _, _, _, _, _ ->
                            error("should not be called")
                        },
                    enabledFeatures = emptySet(),
                )
            val statusService = MediaServerStatusService(disabledRegistry, repo)
            val disabledCaps = statusService.listAdminServers().servers.single().capabilities
            disabledCaps.supportsTermination shouldBe false
            disabledCaps.supportsLibraries shouldBe false
            disabledCaps.supportsLibraryAccess shouldBe true
            disabledCaps.supportsRealtime shouldBe false
            disabledCaps.supportedMediaTypes shouldBe emptySet()
            statusService.close()

            // When ENABLE_MUSIC=true, fallback capabilities retain MUSIC_MEDIA_TYPES
            val enabledMusicRegistry =
                MediaServerRegistry(
                    mediaServerRepository = repo,
                    providers = emptyMap(),
                    runtimeFactory =
                        ServerRuntimeFactory { _, _, _, _, _ ->
                            error("should not be called")
                        },
                    enabledFeatures = setOf(MiruFeature.MUSIC),
                )
            val enabledStatusService = MediaServerStatusService(enabledMusicRegistry, repo)
            enabledStatusService.listAdminServers().servers.single().capabilities.supportedMediaTypes shouldBe
                MediaServerCapabilities.MUSIC_MEDIA_TYPES
            enabledStatusService.close()
        }
    })
