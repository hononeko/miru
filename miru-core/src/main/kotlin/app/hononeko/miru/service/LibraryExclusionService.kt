package app.hononeko.miru.service

import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory

private const val MAX_SECTION_KEY_LENGTH = 256
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

data class AdminServerLibraryEntry(
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val lastSyncedAtMs: Long? = null,
    val synced: Boolean,
    val excluded: Boolean,
    val activeStreamCount: Int = 0,
    val bundleId: String? = null,
    val bundleName: String? = null,
    val bundleActiveMemberCount: Int? = null,
)

data class AdminServerLibrariesResult(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val liveFetchUnavailable: Boolean,
    val libraries: List<AdminServerLibraryEntry>,
)

data class UpdateExcludedLibrariesResult(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val liveFetchUnavailable: Boolean,
    val libraries: List<AdminServerLibraryEntry>,
    val discardedStreamCount: Int,
    val reEnabledSectionKeys: List<String>,
)

/**
 * Manages per-server library monitoring exclusions (MRU-246) for both UI-configured and
 * env-managed media servers.
 */
class LibraryExclusionService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val libraryExclusionRepository: LibraryExclusionRepository,
    private val libraryBundleRepository: LibraryBundleRepository? = null,
    private val onExclusionsChanged: suspend (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        mediaServerRegistry: MediaServerRegistry,
        mediaServerRepository: MediaServerRepository,
        libraryRepository: LibraryRepository,
        libraryExclusionRepository: LibraryExclusionRepository,
        libraryBundleRepository: LibraryBundleRepository? = null,
        onExclusionsChanged: suspend (String) -> Unit = {},
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        mediaServerRegistry = mediaServerRegistry,
        mediaServerRepository = mediaServerRepository,
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        libraryExclusionRepository = libraryExclusionRepository,
        libraryBundleRepository = libraryBundleRepository,
        onExclusionsChanged = onExclusionsChanged,
        clock = clock,
    )
    private val logger = LoggerFactory.getLogger(LibraryExclusionService::class.java)

    suspend fun listServerLibraries(serverId: String): Either<MiruError, AdminServerLibrariesResult> =
        either {
            val record = loadServer(serverId).bind()
            val featurePolicy = mediaServerRegistry.featurePolicy
            val (rawLiveSections, liveFetchUnavailable) = fetchLiveSections(record.id)
            val allCachedSections = libraryCatalogRepository.findSectionsByServerIncludingExcluded(record.id).bind()
            val disabledSectionKeys = collectDisabledSectionKeys(rawLiveSections, allCachedSections)
            val liveSections = rawLiveSections.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
            val cachedSections = allCachedSections.filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            val excludedKeys = libraryExclusionRepository.findByServer(record.id).bind() - disabledSectionKeys
            val activeStreamsBySection = countActiveStreamsBySection(record.id)
            val bundleMembership = loadBundleMembershipForServer(record.id).bind()

            val entries =
                mergeServerLibraryEntries(
                    liveSections = liveSections,
                    cachedSections = cachedSections,
                    excludedKeys = excludedKeys,
                    activeStreamsBySection = activeStreamsBySection,
                    bundleMembership = bundleMembership,
                )

            AdminServerLibrariesResult(
                serverId = record.id,
                serverName = record.name,
                serverType = record.serverType.lowercase(),
                liveFetchUnavailable = liveFetchUnavailable,
                libraries = entries,
            )
        }

    suspend fun replaceExcludedLibraries(
        principal: MiruPrincipal,
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, UpdateExcludedLibrariesResult> =
        either {
            val record = loadServer(serverId).bind()
            val normalizedRequested = validateExcludedSectionKeys(excludedSectionKeys).bind()
            val featurePolicy = mediaServerRegistry.featurePolicy
            val (rawLiveSections, liveFetchUnavailable) = fetchLiveSections(record.id)
            val allCachedSections = libraryCatalogRepository.findSectionsByServerIncludingExcluded(record.id).bind()
            val disabledSectionKeys = collectDisabledSectionKeys(rawLiveSections, allCachedSections)
            val previousExcluded = libraryExclusionRepository.findByServer(record.id).bind()
            val preservedDisabledExcluded = previousExcluded.filterTo(LinkedHashSet()) { it in disabledSectionKeys }
            val effectiveRequested = (normalizedRequested - disabledSectionKeys) + preservedDisabledExcluded

            val persisted = libraryExclusionRepository.replaceForServer(record.id, effectiveRequested, clock()).bind()
            val newlyExcluded = (persisted - previousExcluded) - disabledSectionKeys
            val reEnabled = (previousExcluded - persisted) - disabledSectionKeys

            val discardedStreamCount =
                if (newlyExcluded.isNotEmpty()) {
                    mediaServerRegistry.discardExcludedSessions(record.id, newlyExcluded).fold(
                        ifLeft = { err ->
                            logger.warn(
                                "Failed to discard active sessions for newly excluded sections on server '{}': {}",
                                record.id,
                                err.message,
                            )
                            0
                        },
                        ifRight = { it },
                    )
                } else {
                    0
                }

            if (reEnabled.isNotEmpty()) {
                mediaServerRegistry.triggerSectionsCatchUpSyncAsync(record.id, reEnabled)
            }

            onExclusionsChanged(record.id)

            logger.info(
                "Admin action=update_excluded_libraries admin={} serverId={} serverName={} serverType={} " +
                    "excludedCount={} newlyExcluded={} reEnabled={} discardedStreams={}",
                principal.username,
                record.id,
                record.name,
                record.serverType.lowercase(),
                persisted.size,
                newlyExcluded.size,
                reEnabled.size,
                discardedStreamCount,
            )

            val liveSections = rawLiveSections.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
            val cachedSections = allCachedSections.filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            val activeStreamsBySection = countActiveStreamsBySection(record.id)
            val bundleMembership = loadBundleMembershipForServer(record.id).bind()
            val entries =
                mergeServerLibraryEntries(
                    liveSections = liveSections,
                    cachedSections = cachedSections,
                    excludedKeys = persisted - disabledSectionKeys,
                    activeStreamsBySection = activeStreamsBySection,
                    bundleMembership = bundleMembership,
                )

            UpdateExcludedLibrariesResult(
                serverId = record.id,
                serverName = record.name,
                serverType = record.serverType.lowercase(),
                liveFetchUnavailable = liveFetchUnavailable,
                libraries = entries,
                discardedStreamCount = discardedStreamCount,
                reEnabledSectionKeys = reEnabled.sorted(),
            )
        }

    private fun collectDisabledSectionKeys(
        rawLiveSections: List<LibrarySectionInfo>,
        allCachedSections: List<LibrarySectionRecord>,
    ): Set<String> {
        val featurePolicy = mediaServerRegistry.featurePolicy
        return buildSet {
            for (section in rawLiveSections) {
                if (!featurePolicy.isLibrarySectionEnabled(section.type)) {
                    add(section.sectionKey)
                }
            }
            for (section in allCachedSections) {
                if (!featurePolicy.isLibrarySectionTypeAllowed(section.sectionType)) {
                    add(section.sectionKey)
                }
            }
        }
    }

    private suspend fun loadServer(serverId: String): Either<MiruError, MediaServerRecord> =
        either {
            val trimmedId = serverId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Server ID must not be empty",
                    fieldErrors = mapOf("id" to "must not be empty"),
                )
            }
            mediaServerRepository.findById(trimmedId).bind()
                ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))
        }

    private suspend fun fetchLiveSections(serverId: String): Pair<List<LibrarySectionInfo>, Boolean> {
        val runtime = mediaServerRegistry.runtimeForServerId(serverId)
        if (runtime == null || !runtime.isConfigured()) {
            return emptyList<LibrarySectionInfo>() to true
        }
        val catalog = runtime.adapter.libraryCatalog
        if (!runtime.capabilities.supportsLibraries || catalog == null) {
            return emptyList<LibrarySectionInfo>() to true
        }
        return catalog.fetchLibrarySections().fold(
            ifLeft = { err ->
                logger.debug("Live library section fetch unavailable for server '{}': {}", serverId, err.message)
                emptyList<LibrarySectionInfo>() to true
            },
            ifRight = { sections -> sections to false },
        )
    }

    private suspend fun countActiveStreamsBySection(serverId: String): Map<String, Int> {
        val counts = LinkedHashMap<String, Int>()
        val sessions = mediaServerRegistry.currentSessions().filter { it.serverId == serverId }
        for (session in sessions) {
            val sectionKey =
                session.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() }
                    ?: libraryAccessRepository
                        .findSectionKeyForRatingKey(serverId, session.media.ratingKey)
                        .getOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                    ?: continue
            counts[sectionKey] = (counts[sectionKey] ?: 0) + 1
        }
        return counts
    }

    private data class SectionBundleInfo(
        val bundleId: String,
        val bundleName: String,
        val activeMemberCount: Int,
    )

    private suspend fun loadBundleMembershipForServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, SectionBundleInfo>> =
        either {
            val repo = libraryBundleRepository ?: return@either emptyMap()
            val featurePolicy = mediaServerRegistry.featurePolicy
            val bundles = repo.findAll().bind().filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            if (bundles.isEmpty()) return@either emptyMap()
            val excludedByServer =
                libraryExclusionRepository
                    .findAll()
                    .bind()
                    .groupBy({ it.serverId }, { it.sectionKey })
                    .mapValues { it.value.toSet() }
            val result = LinkedHashMap<String, SectionBundleInfo>()
            for (bundle: LibraryBundleRecord in bundles) {
                val matchingMembers = bundle.members.filter { it.serverId == serverId }
                if (matchingMembers.isEmpty()) continue
                val activeMemberCount =
                    bundle.members.count { member ->
                        member.sectionKey !in excludedByServer[member.serverId].orEmpty()
                    }
                val info = SectionBundleInfo(bundle.id, bundle.name, activeMemberCount)
                for (member in matchingMembers) {
                    result[member.sectionKey] = info
                }
            }
            result
        }

    private fun mergeServerLibraryEntries(
        liveSections: List<LibrarySectionInfo>,
        cachedSections: List<LibrarySectionRecord>,
        excludedKeys: Set<String>,
        activeStreamsBySection: Map<String, Int>,
        bundleMembership: Map<String, SectionBundleInfo> = emptyMap(),
    ): List<AdminServerLibraryEntry> {
        val liveByKey = liveSections.associateBy { it.sectionKey }
        val cachedByKey = cachedSections.associateBy { it.sectionKey }
        val allKeys = linkedSetOf<String>()
        allKeys += liveByKey.keys
        allKeys += cachedByKey.keys
        allKeys += excludedKeys

        return allKeys
            .map { key ->
                val live = liveByKey[key]
                val cached = cachedByKey[key]
                val bundle = bundleMembership[key]
                AdminServerLibraryEntry(
                    sectionKey = key,
                    title = live?.title?.takeIf { it.isNotBlank() } ?: cached?.title?.takeIf { it.isNotBlank() } ?: key,
                    sectionType = live?.type?.name?.lowercase() ?: cached?.sectionType ?: "other",
                    itemCount = cached?.itemCount ?: live?.count ?: 0,
                    childCount = cached?.childCount ?: 0,
                    leafCount = cached?.leafCount ?: live?.count ?: 0,
                    totalSizeBytes = cached?.totalSizeBytes ?: 0L,
                    lastSyncedAtMs = cached?.lastSyncedAtMs,
                    synced = cached != null,
                    excluded = key in excludedKeys,
                    activeStreamCount = activeStreamsBySection[key] ?: 0,
                    bundleId = bundle?.bundleId,
                    bundleName = bundle?.bundleName,
                    bundleActiveMemberCount = bundle?.activeMemberCount,
                )
            }.sortedWith(
                compareBy<AdminServerLibraryEntry>({ it.title.lowercase() }, { it.sectionKey }),
            )
    }
}

internal fun validateExcludedSectionKeys(rawKeys: Collection<String>): Either<MiruError.ValidationError, Set<String>> =
    either {
        val normalized = LinkedHashSet<String>(rawKeys.size)
        for (raw in rawKeys) {
            val trimmed = raw.trim()
            val hasControl = raw.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_SECTION_KEY_LENGTH && !hasControl) {
                MiruError.ValidationError(
                    message = "Invalid excluded library section key",
                    fieldErrors =
                        mapOf(
                            "excludedSectionKeys" to
                                "each section key must be 1..$MAX_SECTION_KEY_LENGTH characters without control characters",
                        ),
                )
            }
            normalized += trimmed
        }
        normalized
    }
