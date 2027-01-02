package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val MANUAL_CONNECT_SCOPE = "server-manual-connect"
private const val MANUAL_PROBE_SCOPE = "server-manual-probe"
private const val MAX_TOKEN_LENGTH = 4096
private const val MAX_USERNAME_LENGTH = 256
private const val MAX_SERVER_NAME_LENGTH = 128
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val PROBE_COUNT_CONCURRENCY = 4
private const val DEFAULT_PROBE_COUNTS_TIMEOUT_MS = 3_000L

internal data class PersistServerCommand(
    val serverType: String,
    val machineId: String,
    val serverName: String,
    val explicitName: String? = null,
    val baseUrl: String,
    val externalUrl: String? = null,
    val explicitSlug: String? = null,
    val credentials: ServerCredentials,
    val clientIdentifier: String? = null,
    val excludedSectionKeys: Set<String>? = null,
) {
    /** Raw secret value derived from [credentials]. */
    val plaintextToken: String
        get() = credentials.secretValue()

    constructor(
        serverType: String,
        machineId: String,
        serverName: String,
        explicitName: String? = null,
        baseUrl: String,
        externalUrl: String? = null,
        explicitSlug: String? = null,
        plaintextToken: String,
        clientIdentifier: String? = null,
        excludedSectionKeys: Set<String>? = null,
    ) : this(
        serverType = serverType,
        machineId = machineId,
        serverName = serverName,
        explicitName = explicitName,
        baseUrl = baseUrl,
        externalUrl = externalUrl,
        explicitSlug = explicitSlug,
        credentials = ServerCredentials.Token(plaintextToken),
        clientIdentifier = clientIdentifier,
        excludedSectionKeys = excludedSectionKeys,
    )

    override fun toString(): String =
        "PersistServerCommand(serverType=$serverType, machineId=$machineId, serverName=$serverName, " +
            "explicitName=$explicitName, baseUrl=$baseUrl, externalUrl=$externalUrl, explicitSlug=$explicitSlug, " +
            "plaintextToken=***, credentials=$credentials, clientIdentifier=$clientIdentifier, excludedCount=${excludedSectionKeys?.size})"
}

internal data class ActivatedMediaServer(
    val record: MediaServerRecord,
    val hotReloaded: Boolean,
    val credentialSource: CredentialSource,
    val excludedLibraryCount: Int = 0,
)

internal data class ProbedServerLibraries(
    val supportsLibraries: Boolean,
    val librariesFetchUnavailable: Boolean,
    val libraries: List<DiscoveredServerLibrary>,
    val existingExcludedSectionKeys: List<String>,
)

/**
 * Unified server-onboarding service coordinating manual token/API-key server probing and connection
 * (`POST /api/v1/admin/servers/probe`, `POST /api/v1/admin/servers/connect`) as well as shared
 * URL/encryption validation, client identifier resolution, pre-save library discovery, atomic
 * exclusion persistence, encrypted credential storage, and runtime hot-activation reused by
 * [PlexOAuthService] and [JellyfinQuickConnectService].
 *
 * Raw tokens and API keys are encrypted immediately with [CredentialCrypto] before persistence and
 * are never logged or returned in API DTOs.
 */
class MediaServerOnboardingService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val encryptionKey: String? = null,
    private val libraryExclusionRepository: LibraryExclusionRepository? = null,
    private val onExclusionsChanged: suspend (String) -> Unit = {},
    private val onServerActivated: (MediaServerRecord) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    private val probeCountsTimeoutMs: Long = DEFAULT_PROBE_COUNTS_TIMEOUT_MS,
) {
    private val logger = LoggerFactory.getLogger(MediaServerOnboardingService::class.java)
    private val persistMutex = Mutex()

    private data class ValidatedConnectInput(
        val serverType: String,
        val baseUrl: String,
        val credentials: ServerCredentials,
        val externalUrl: String?,
        val slug: String?,
        val nameOverride: String?,
        val excludedSectionKeys: Set<String>?,
    ) {
        override fun toString(): String =
            "ValidatedConnectInput(serverType=$serverType, baseUrl=$baseUrl, credentials=$credentials, " +
                "externalUrl=$externalUrl, slug=$slug, nameOverride=$nameOverride, " +
                "excludedCount=${excludedSectionKeys?.size})"
    }

    private data class ExclusionUpdateOutcome(
        val excludedCount: Int,
        val reEnabledSectionKeys: Set<String>,
        val changed: Boolean,
    )

    fun validateEncryptionKey(): Either<MiruError, String> = CredentialCrypto.validateKey(encryptionKey)

    suspend fun resolveClientIdentifier(
        serverType: String,
        configuredClientId: String?,
    ): Either<MiruError, String> =
        either {
            val fromConfig = configuredClientId?.trim()?.takeIf { it.isNotEmpty() }
            if (fromConfig != null) return@either fromConfig

            val fromDb =
                mediaServerRepository
                    .findAll()
                    .bind()
                    .firstOrNull {
                        it.serverType.equals(serverType, ignoreCase = true) && !it.clientIdentifier.isNullOrBlank()
                    }?.clientIdentifier
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            fromDb ?: "miru-${idGenerator()}"
        }

    internal suspend fun checkOnboardingConstraints(
        serverType: String,
        machineId: String,
        serverName: String,
        baseUrl: String,
        explicitSlug: String?,
    ): Either<MiruError, MediaServerRecord?> =
        either {
            val allServers = mediaServerRepository.findAll().bind()
            val existing = allServers.firstOrNull { it.machineId == machineId }
            val envKey =
                existing?.let { mediaServerRegistry.envKeyForRecord(it) }
                    ?: mediaServerRegistry.envKeyForMachineId(
                        machineId = machineId,
                        serverType = serverType,
                        baseUrl = baseUrl,
                    )
            ensure(envKey == null) {
                val varHint = if (envKey == "ENV") "" else " (MEDIA_SERVER_${envKey}_*)"
                MiruError.Conflict(
                    "Server '${existing?.name ?: serverName}' is managed via environment variables$varHint " +
                        "and cannot be overwritten from the Admin UI.",
                )
            }

            val activeCountExcludingTarget =
                mediaServerRegistry.activeServerCount(
                    dbServers = allServers,
                    excludingMachineId = machineId,
                )
            val maxServers = mediaServerRegistry.maxServers
            ensure(activeCountExcludingTarget < maxServers) {
                MiruError.Conflict(
                    "Maximum number of monitored media servers ($maxServers) reached. " +
                        "Disconnect a server or increase MIRU_MAX_MEDIA_SERVERS.",
                )
            }

            if (explicitSlug != null) {
                val conflicting = allServers.firstOrNull { it.slug == explicitSlug }
                ensure(conflicting == null || conflicting.id == existing?.id) {
                    MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                }
            }

            existing
        }

    internal suspend fun probeLibrariesForServer(
        serverType: String,
        machineId: String,
        serverName: String,
        baseUrl: String,
        token: String,
        clientIdentifier: String,
        explicitSlug: String? = null,
    ): Either<MiruError, ProbedServerLibraries> =
        either {
            val existing =
                checkOnboardingConstraints(
                    serverType = serverType,
                    machineId = machineId,
                    serverName = serverName,
                    baseUrl = baseUrl,
                    explicitSlug = explicitSlug,
                ).bind()
            val existingExcluded = loadExistingExclusions(existing?.id).bind()
            val provider =
                mediaServerRegistry.providerForType(serverType)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unsupported media server type '$serverType'",
                            fieldErrors = mapOf("serverType" to "unsupported media server type"),
                        ),
                    )
            if (!provider.capabilities.supportsLibraries) {
                return@either ProbedServerLibraries(
                    supportsLibraries = false,
                    librariesFetchUnavailable = false,
                    libraries = emptyList(),
                    existingExcludedSectionKeys = existingExcluded,
                )
            }
            val (libraries, fetchUnavailable) =
                withTemporaryConnection(provider, baseUrl, ServerCredentials.Token(token), clientIdentifier) { adapter ->
                    probeLibrariesWithAdapter(adapter, ServerCredentials.Token(token))
                }
            ProbedServerLibraries(
                supportsLibraries = true,
                librariesFetchUnavailable = fetchUnavailable,
                libraries = libraries,
                existingExcludedSectionKeys = existingExcluded,
            )
        }

    internal suspend fun persistAndActivate(command: PersistServerCommand): Either<MiruError, ActivatedMediaServer> =
        persistMutex.withLock {
            either {
                val validEncryptionKey = validateEncryptionKey().bind()
                val normalizedExcluded = command.excludedSectionKeys?.let { validateExcludedSectionKeys(it).bind() }
                val existing =
                    checkOnboardingConstraints(
                        serverType = command.serverType,
                        machineId = command.machineId,
                        serverName = command.serverName,
                        baseUrl = command.baseUrl,
                        explicitSlug = command.explicitSlug,
                    ).bind()

                val encryptedToken =
                    CredentialCrypto
                        .encrypt(
                            plaintext = ServerCredentialsCodec.encode(command.credentials),
                            encryptionKey = validEncryptionKey,
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = command.machineId,
                        ).bind()

                val resolvedName =
                    command.explicitName
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: existing?.name?.trim()?.takeIf { it.isNotEmpty() }
                        ?: command.serverName

                val nowMs = clock()
                val explicitSlug = command.explicitSlug
                val savedRecord =
                    mediaServerRepository
                        .upsert(
                            MediaServerRecord(
                                id = existing?.id ?: idGenerator(),
                                slug = explicitSlug.orEmpty(),
                                name = resolvedName,
                                serverType = command.serverType,
                                machineId = command.machineId,
                                baseUrl = command.baseUrl,
                                externalUrl = command.externalUrl,
                                encryptedToken = encryptedToken,
                                clientIdentifier = command.clientIdentifier,
                                pollIntervalSeconds = existing?.pollIntervalSeconds,
                                websocketEnabled = existing?.websocketEnabled,
                                allowSelfLinking = existing?.allowSelfLinking ?: false,
                                createdAtMs = existing?.createdAtMs ?: nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).mapLeft { err ->
                            if (explicitSlug != null && isUniqueConstraintError(err)) {
                                MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                            } else {
                                err
                            }
                        }.bind()

                val finalRecord =
                    if (existing != null && explicitSlug != null && savedRecord.slug != explicitSlug) {
                        mediaServerRepository
                            .updateSlug(savedRecord.id, explicitSlug, nowMs)
                            .mapLeft { err ->
                                if (isUniqueConstraintError(err)) {
                                    MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                                } else {
                                    err
                                }
                            }.bind() ?: savedRecord
                    } else {
                        savedRecord
                    }

                // Persist library exclusions before activating the runtime so excluded sections
                // are never fast-synced, deep-synced, or tracked on initial connect.
                val exclusionOutcome =
                    applyPreActivationExclusions(
                        serverId = finalRecord.id,
                        isReconnect = existing != null,
                        normalizedExcluded = normalizedExcluded,
                        nowMs = nowMs,
                    ).bind()

                val hotReloaded = mediaServerRegistry.activateStoredServer(finalRecord).bind()
                if (existing != null && exclusionOutcome.reEnabledSectionKeys.isNotEmpty()) {
                    mediaServerRegistry.triggerSectionsCatchUpSyncAsync(
                        finalRecord.id,
                        exclusionOutcome.reEnabledSectionKeys,
                    )
                }
                if (exclusionOutcome.changed) {
                    onExclusionsChanged(finalRecord.id)
                }
                mediaServerRegistry.notifyServerStatusChanged()
                onServerActivated(finalRecord)

                ActivatedMediaServer(
                    record = finalRecord,
                    hotReloaded = hotReloaded,
                    credentialSource = CredentialSource.STORED_ENCRYPTED,
                    excludedLibraryCount = exclusionOutcome.excludedCount,
                )
            }
        }

    suspend fun probeServer(
        principal: MiruPrincipal,
        request: ProbeMediaServerCommand,
    ): Either<MiruError, ProbeMediaServerResult> =
        either {
            probeRateLimiter.checkAndRecord(MANUAL_PROBE_SCOPE, principal.accountId).bind()
            ensureProviderEnabled(request.serverType).bind()
            val validated =
                validateConnectRequest(
                    ConnectMediaServerCommand(
                        serverType = request.serverType,
                        baseUrl = request.baseUrl,
                        token = request.token,
                        authMethod = request.authMethod,
                        username = request.username,
                        password = request.password,
                        externalUrl = request.externalUrl,
                        slug = request.slug,
                        name = request.name,
                    ),
                ).bind()
            validateEncryptionKey().map {}.bind()

            val validatedBaseUrl =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = validated.baseUrl,
                        fieldName = "baseUrl",
                        provider = validated.serverType,
                        dnsResolver = dnsResolver,
                    ).bind()

            val provider =
                mediaServerRegistry.providerForType(validated.serverType)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unsupported media server type '${validated.serverType}'",
                            fieldErrors = mapOf("serverType" to "unsupported media server type"),
                        ),
                    )

            val defaultClientId = mediaServerRegistry.runtimeForServerType(validated.serverType)?.defaultClientIdentifier()
            val clientIdentifier = resolveClientIdentifier(validated.serverType, defaultClientId).bind()

            val probeOutcome =
                withTemporaryConnection(provider, validatedBaseUrl, validated.credentials, clientIdentifier) { adapter ->
                    val identity =
                        adapter.checkHealth().mapLeft { err -> redactSecretsFromError(err, validated.credentials) }.fold(
                            ifLeft = { return@withTemporaryConnection Either.Left(it) },
                            ifRight = { it },
                        )
                    val machineId = identity.machineIdentifier.trim()
                    if (machineId.isEmpty() || machineId.equals("unknown", ignoreCase = true)) {
                        return@withTemporaryConnection Either.Left(
                            MiruError.UpstreamUnavailable(
                                provider = validated.serverType,
                                message = "Upstream ${validated.serverType} server did not return a valid machine identifier",
                            ),
                        )
                    }
                    val upstreamServerName =
                        identity.friendlyName.trim().takeIf { it.isNotEmpty() }
                            ?: provider.displayName
                    val existing =
                        checkOnboardingConstraints(
                            serverType = validated.serverType,
                            machineId = machineId,
                            serverName = upstreamServerName,
                            baseUrl = validatedBaseUrl,
                            explicitSlug = validated.slug,
                        ).fold(
                            ifLeft = { return@withTemporaryConnection Either.Left(it) },
                            ifRight = { it },
                        )
                    val existingExcluded =
                        loadExistingExclusions(existing?.id).fold(
                            ifLeft = { return@withTemporaryConnection Either.Left(it) },
                            ifRight = { it },
                        )
                    val resolvedName =
                        validated.nameOverride
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?: existing?.name?.trim()?.takeIf { it.isNotEmpty() }
                            ?: upstreamServerName

                    val supportsLibraries = provider.capabilities.supportsLibraries
                    val (libraries, fetchUnavailable) =
                        if (supportsLibraries) {
                            probeLibrariesWithAdapter(adapter, validated.credentials)
                        } else {
                            emptyList<DiscoveredServerLibrary>() to false
                        }

                    Either.Right(
                        ProbeMediaServerResult(
                            serverName = resolvedName,
                            serverType = validated.serverType,
                            machineId = machineId,
                            baseUrl = validatedBaseUrl,
                            supportsLibraries = supportsLibraries,
                            librariesFetchUnavailable = fetchUnavailable,
                            libraries = libraries,
                            existingExcludedSectionKeys = existingExcluded,
                        ),
                    )
                }

            probeOutcome.bind()
        }

    suspend fun connectServer(
        principal: MiruPrincipal,
        request: ConnectMediaServerCommand,
    ): Either<MiruError, ConnectMediaServerResult> =
        either {
            probeRateLimiter.checkAndRecord(MANUAL_CONNECT_SCOPE, principal.accountId).bind()
            ensureProviderEnabled(request.serverType).bind()
            val validated = validateConnectRequest(request).bind()
            validateEncryptionKey().map {}.bind()

            val validatedBaseUrl =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = validated.baseUrl,
                        fieldName = "baseUrl",
                        provider = validated.serverType,
                        dnsResolver = dnsResolver,
                    ).bind()

            val provider =
                mediaServerRegistry.providerForType(validated.serverType)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unsupported media server type '${validated.serverType}'",
                            fieldErrors = mapOf("serverType" to "unsupported media server type"),
                        ),
                    )

            val defaultClientId = mediaServerRegistry.runtimeForServerType(validated.serverType)?.defaultClientIdentifier()
            val clientIdentifier = resolveClientIdentifier(validated.serverType, defaultClientId).bind()
            val identity =
                probeServerIdentity(
                    provider = provider,
                    baseUrl = validatedBaseUrl,
                    credentials = validated.credentials,
                    clientIdentifier = clientIdentifier,
                ).bind()

            val machineId = identity.machineIdentifier.trim()
            ensure(machineId.isNotEmpty() && !machineId.equals("unknown", ignoreCase = true)) {
                MiruError.UpstreamUnavailable(
                    provider = validated.serverType,
                    message = "Upstream ${validated.serverType} server did not return a valid machine identifier",
                )
            }

            val upstreamServerName =
                identity.friendlyName.trim().takeIf { it.isNotEmpty() }
                    ?: provider.displayName

            val activated =
                persistAndActivate(
                    PersistServerCommand(
                        serverType = validated.serverType,
                        machineId = machineId,
                        serverName = upstreamServerName,
                        explicitName = validated.nameOverride,
                        baseUrl = validatedBaseUrl,
                        externalUrl = validated.externalUrl,
                        explicitSlug = validated.slug,
                        credentials = validated.credentials,
                        clientIdentifier = clientIdentifier,
                        excludedSectionKeys = validated.excludedSectionKeys,
                    ),
                ).bind()

            logger.info(
                "Admin action=connect_manual admin={} serverId={} slug={} serverName={} serverType={} " +
                    "machineId={} baseUrl={} hotReloaded={} excludedLibraries={}",
                principal.username,
                activated.record.id,
                activated.record.slug,
                activated.record.name,
                activated.record.serverType.lowercase(Locale.ROOT),
                activated.record.machineId,
                activated.record.baseUrl,
                activated.hotReloaded,
                activated.excludedLibraryCount,
            )

            ConnectMediaServerResult(
                serverId = activated.record.id,
                slug = activated.record.slug,
                serverName = activated.record.name,
                serverType = activated.record.serverType.lowercase(Locale.ROOT),
                machineId = activated.record.machineId,
                baseUrl = activated.record.baseUrl,
                externalUrl = activated.record.externalUrl,
                hotReloaded = activated.hotReloaded,
                reachable = true,
                excludedLibraryCount = activated.excludedLibraryCount,
            )
        }

    private suspend fun applyPreActivationExclusions(
        serverId: String,
        isReconnect: Boolean,
        normalizedExcluded: Set<String>?,
        nowMs: Long,
    ): Either<MiruError, ExclusionUpdateOutcome> =
        either {
            val repo = libraryExclusionRepository
            if (repo == null) {
                return@either ExclusionUpdateOutcome(
                    excludedCount = normalizedExcluded?.size ?: 0,
                    reEnabledSectionKeys = emptySet(),
                    changed = false,
                )
            }
            if (normalizedExcluded == null) {
                val existingCount = repo.findByServer(serverId).bind().size
                return@either ExclusionUpdateOutcome(
                    excludedCount = existingCount,
                    reEnabledSectionKeys = emptySet(),
                    changed = false,
                )
            }
            val previousExcluded = if (isReconnect) repo.findByServer(serverId).bind() else emptySet()
            val persisted = repo.replaceForServer(serverId, normalizedExcluded, nowMs).bind()
            val newlyExcluded = persisted - previousExcluded
            val reEnabled = previousExcluded - persisted
            if (isReconnect && newlyExcluded.isNotEmpty()) {
                mediaServerRegistry.discardExcludedSessions(serverId, newlyExcluded).onLeft { err ->
                    logger.warn(
                        "Failed to discard active sessions for newly excluded sections on reconnect for server '{}': {}",
                        serverId,
                        err.message,
                    )
                }
            }
            ExclusionUpdateOutcome(
                excludedCount = persisted.size,
                reEnabledSectionKeys = reEnabled,
                changed = persisted != previousExcluded,
            )
        }

    private suspend fun loadExistingExclusions(serverId: String?): Either<MiruError.PersistenceError, List<String>> =
        if (serverId == null || libraryExclusionRepository == null) {
            Either.Right(emptyList())
        } else {
            libraryExclusionRepository.findByServer(serverId).map { it.sorted() }
        }

    private suspend fun probeLibrariesWithAdapter(
        adapter: MediaServerAdapter,
        credentials: ServerCredentials,
    ): Pair<List<DiscoveredServerLibrary>, Boolean> {
        val catalog = adapter.libraryCatalog ?: return emptyList<DiscoveredServerLibrary>() to false
        val sections =
            catalog
                .fetchLibrarySections()
                .fold(
                    ifLeft = { err ->
                        val redacted = redactSecretsFromError(err, credentials)
                        logger.debug(
                            "Pre-save library section probe unavailable for {}: {}",
                            adapter.serverType,
                            redacted.message,
                        )
                        return emptyList<DiscoveredServerLibrary>() to true
                    },
                    ifRight = { it },
                ).filter { mediaServerRegistry.featurePolicy.isLibrarySectionEnabled(it.type) }
        if (sections.isEmpty()) {
            return emptyList<DiscoveredServerLibrary>() to false
        }

        val resolvedCounts = fetchFastSectionCounts(catalog, sections)
        val entries =
            sections
                .map { section ->
                    DiscoveredServerLibrary(
                        sectionKey = section.sectionKey,
                        title = section.title.ifBlank { section.sectionKey },
                        sectionType = section.type.name.lowercase(Locale.ROOT),
                        itemCount = resolvedCounts[section.sectionKey],
                    )
                }.sortedWith(
                    compareBy<DiscoveredServerLibrary>({ it.title.lowercase(Locale.ROOT) }, { it.sectionKey }),
                )
        return entries to false
    }

    private suspend fun fetchFastSectionCounts(
        catalog: LibraryCatalogCapability,
        sections: List<LibrarySectionInfo>,
    ): Map<String, Int> {
        val resolvedCounts = ConcurrentHashMap<String, Int>()
        val semaphore = Semaphore(PROBE_COUNT_CONCURRENCY)
        withTimeoutOrNull(probeCountsTimeoutMs) {
            coroutineScope {
                for (section in sections) {
                    val inlineCount = section.count
                    if (inlineCount != null) {
                        resolvedCounts[section.sectionKey] = inlineCount.coerceAtLeast(0)
                    } else {
                        launch {
                            semaphore.withPermit {
                                catalog
                                    .fetchLibraryCount(
                                        sectionKey = section.sectionKey,
                                        itemType = primaryCountItemType(section.type),
                                    ).onRight { count ->
                                        resolvedCounts[section.sectionKey] = count.coerceAtLeast(0)
                                    }
                            }
                        }
                    }
                }
            }
        }
        return resolvedCounts
    }

    private fun primaryCountItemType(sectionType: LibrarySectionType): LibraryItemType? =
        when (sectionType) {
            LibrarySectionType.SHOW -> LibraryItemType.SHOW
            LibrarySectionType.ARTIST -> LibraryItemType.ARTIST
            LibrarySectionType.MOVIE,
            LibrarySectionType.PHOTO,
            LibrarySectionType.OTHER,
            -> null
        }

    private fun ensureProviderEnabled(serverType: String): Either<MiruError.Conflict, Unit> =
        either {
            val normalized = serverType.trim().lowercase(Locale.ROOT)
            if (mediaServerRegistry.providerForType(normalized) != null) {
                return@either
            }
            val disabledFeature = mediaServerRegistry.disabledFeatureForType(normalized)
            if (disabledFeature != null) {
                val envFlag = disabledFeature.envVar ?: disabledFeature.name
                raise(
                    MiruError.Conflict(
                        "${disabledFeature.displayName} is disabled on this instance. " +
                            "Set $envFlag=true to connect '$normalized' servers.",
                    ),
                )
            }
            if (MediaServerProviderCatalog.requiredFeatureFor(normalized) != null) {
                raise(
                    MiruError.Conflict(
                        "Media server provider '$normalized' is not installed in this build.",
                    ),
                )
            }
        }

    @Suppress("CyclomaticComplexMethod")
    private fun validateConnectRequest(request: ConnectMediaServerCommand): Either<MiruError.ValidationError, ValidatedConnectInput> =
        either {
            val errors = linkedMapOf<String, String>()
            val supportedTypes = mediaServerRegistry.supportedServerTypes()
            val normalizedType = request.serverType.trim().lowercase(Locale.ROOT)
            if (normalizedType.isEmpty() || normalizedType !in supportedTypes) {
                errors["serverType"] =
                    if (supportedTypes.isEmpty()) {
                        "no media server providers are registered"
                    } else {
                        "must be one of: ${supportedTypes.joinToString(", ")}"
                    }
            }

            val normalizedBaseUrl =
                MediaServerUrlSafety.validateBaseUrlSyntax(request.baseUrl, fieldName = "baseUrl").fold(
                    ifLeft = { err ->
                        errors.putAll(err.fieldErrors)
                        ""
                    },
                    ifRight = { it },
                )

            val supportedAuthMethods =
                mediaServerRegistry.providerForType(normalizedType)?.supportedAuthMethods?.takeIf { it.isNotEmpty() }
                    ?: setOf(ServerAuthMethod.TOKEN)
            val credentials = validateConnectCredentials(request, normalizedType, supportedAuthMethods, errors)

            val normalizedExternalUrl =
                MediaServerExternalUrl.validate(request.externalUrl).fold(
                    ifLeft = { err ->
                        errors.putAll(err.fieldErrors)
                        null
                    },
                    ifRight = { it },
                )

            val normalizedSlug =
                request.slug?.let { rawSlug ->
                    MediaServerSlug.validate(rawSlug).fold(
                        ifLeft = { err ->
                            errors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                }

            val normalizedName = validateOptionalName(request.name, errors)

            val normalizedExcluded =
                request.excludedSectionKeys?.let { keys ->
                    validateExcludedSectionKeys(keys).fold(
                        ifLeft = { err ->
                            errors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                }

            ensure(errors.isEmpty() && credentials != null) {
                MiruError.ValidationError(
                    message = "Invalid media server connection parameters",
                    fieldErrors = errors,
                )
            }

            ValidatedConnectInput(
                serverType = normalizedType,
                baseUrl = normalizedBaseUrl,
                credentials = credentials,
                externalUrl = normalizedExternalUrl,
                slug = normalizedSlug,
                nameOverride = normalizedName,
                excludedSectionKeys = normalizedExcluded,
            )
        }

    @Suppress("CyclomaticComplexMethod")
    private fun validateConnectCredentials(
        request: ConnectMediaServerCommand,
        serverType: String,
        supportedAuthMethods: Set<ServerAuthMethod>,
        errors: MutableMap<String, String>,
    ): ServerCredentials? {
        val explicitMethod =
            request.authMethod?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                ServerAuthMethod.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: run {
                        errors["authMethod"] =
                            "must be one of: ${ServerAuthMethod.entries.joinToString(", ") { it.name }}"
                        return null
                    }
            }

        val hasToken = !request.token.isNullOrBlank()
        val hasUsernameOrPassword = !request.username.isNullOrBlank() || !request.password.isNullOrBlank()
        if (hasToken && hasUsernameOrPassword) {
            errors["authMethod"] = "provide either token or username/password, not both"
            return null
        }

        val resolvedMethod =
            explicitMethod ?: if (hasUsernameOrPassword) {
                ServerAuthMethod.USERNAME_PASSWORD
            } else {
                ServerAuthMethod.TOKEN
            }

        if (resolvedMethod !in supportedAuthMethods) {
            errors["authMethod"] =
                "authentication method '${resolvedMethod.name}' is not supported for '$serverType'; " +
                "supported: ${supportedAuthMethods.joinToString(", ") { it.name }}"
            return null
        }

        return when (resolvedMethod) {
            ServerAuthMethod.TOKEN -> {
                val rawToken = request.token.orEmpty()
                val trimmedToken = rawToken.trim()
                if (trimmedToken.isEmpty() || trimmedToken.length > MAX_TOKEN_LENGTH || hasControlChars(rawToken)) {
                    errors["token"] = "must be 1..$MAX_TOKEN_LENGTH characters without control characters"
                    null
                } else {
                    ServerCredentials.Token(trimmedToken)
                }
            }

            ServerAuthMethod.USERNAME_PASSWORD -> {
                var ok = true
                val rawUsername = request.username.orEmpty()
                val trimmedUsername = rawUsername.trim()
                if (trimmedUsername.isEmpty() || trimmedUsername.length > MAX_USERNAME_LENGTH || hasControlChars(rawUsername)) {
                    errors["username"] = "must be 1..$MAX_USERNAME_LENGTH characters without control characters"
                    ok = false
                }
                val rawPassword = request.password.orEmpty()
                if (rawPassword.isEmpty() || rawPassword.length > MAX_TOKEN_LENGTH || hasControlChars(rawPassword)) {
                    errors["password"] = "must be 1..$MAX_TOKEN_LENGTH characters without control characters"
                    ok = false
                }
                if (ok) ServerCredentials.UsernamePassword(username = trimmedUsername, password = rawPassword) else null
            }
        }
    }

    private fun validateOptionalName(
        rawName: String?,
        errors: MutableMap<String, String>,
    ): String? {
        if (rawName == null) return null
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_SERVER_NAME_LENGTH || hasControlChars(rawName)) {
            errors["name"] = "must be at most $MAX_SERVER_NAME_LENGTH characters without control characters"
            return null
        }
        return trimmed
    }

    private suspend fun probeServerIdentity(
        provider: MediaServerProvider,
        baseUrl: String,
        credentials: ServerCredentials,
        clientIdentifier: String,
    ): Either<MiruError, ServerIdentity> =
        withTemporaryConnection(provider, baseUrl, credentials, clientIdentifier) { adapter ->
            adapter.checkHealth().mapLeft { err -> redactSecretsFromError(err, credentials) }
        }

    private suspend fun <T> withTemporaryConnection(
        provider: MediaServerProvider,
        baseUrl: String,
        credentials: ServerCredentials,
        clientIdentifier: String,
        block: suspend (MediaServerAdapter) -> T,
    ): T {
        val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("server-connect-probe-${provider.serverType}"))
        val connection =
            provider.openConnection(
                config =
                    ServerInstanceConnectionConfig(
                        baseUrl = baseUrl,
                        credentials = credentials,
                        pollIntervalSeconds = ServerRuntimeOptions.DEFAULT_POLL_INTERVAL_SECONDS,
                        websocketEnabled = false,
                        clientIdentifier = clientIdentifier,
                    ),
                pipelineScope = probeScope,
            )
        return try {
            block(connection.adapter)
        } finally {
            Either.catch { connection.onClose() }.onLeft { err ->
                logger.debug("Failed to close temporary probe connection for {}: {}", provider.serverType, err.message)
            }
            probeScope.cancel()
        }
    }

    private fun redactSecretsFromError(
        error: MiruError,
        credentials: ServerCredentials,
    ): MiruError {
        val secrets = listOf(credentials.secretValue()).filter { it.isNotEmpty() }
        val redact: (String) -> String = { text -> UrlRedactor.sanitizeErrorText(text, secrets) }
        return when (error) {
            is MiruError.UpstreamAuthError ->
                error.copy(message = redact(error.message), detail = error.detail?.let(redact))
            is MiruError.UpstreamUnavailable ->
                error.copy(message = redact(error.message), cause = null)
            is MiruError.ValidationError ->
                error.copy(message = redact(error.message), fieldErrors = error.fieldErrors.mapValues { (_, v) -> redact(v) })
            is MiruError.Conflict ->
                error.copy(message = redact(error.message))
            is MiruError.Forbidden ->
                error.copy(message = redact(error.message))
            is MiruError.NotFound ->
                error.copy(resource = redact(error.resource), id = error.id?.let(redact))
            is MiruError.InternalError ->
                error.copy(message = redact(error.message), cause = null)
            else -> error
        }
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }
}
