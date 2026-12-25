package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.math.min
import kotlin.math.round

private const val MAX_BUNDLE_NAME_LENGTH = 128
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val HIGH_OVERLAP_THRESHOLD_PCT = 50.0
private const val MIN_SHARED_ITEMS_FOR_MODERATE_OVERLAP = 10
private const val MODERATE_OVERLAP_THRESHOLD_PCT = 30.0
private const val PERCENT_SCALE = 100.0
private const val ROUND_TENTHS = 10.0

enum class BundleMemberStatus {
    ACTIVE,
    EXCLUDED,
    DISCONNECTED,
    MISSING,
}

data class AdminBundleMemberDetail(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val sectionKey: String,
    val title: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val status: BundleMemberStatus,
)

data class AdminLibraryBundleDetail(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<AdminBundleMemberDetail>,
    val activeMemberCount: Int,
    val degraded: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

data class BundleSuggestionMember(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val sectionKey: String,
    val title: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
)

data class LibraryBundleSuggestion(
    val suggestedName: String,
    val sectionType: String,
    val members: List<BundleSuggestionMember>,
    val sharedEntityCount: Int,
    val overlapPercent: Double,
)

/**
 * Manages opt-in Cross-Server Library Bundles for admins running multiple media servers over shared storage.
 */
class LibraryBundleService(
    private val libraryBundleRepository: LibraryBundleRepository,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAnalyticsRepository: LibraryAnalyticsRepository,
    private val libraryExclusionRepository: LibraryExclusionRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    constructor(
        libraryBundleRepository: LibraryBundleRepository,
        libraryRepository: LibraryRepository,
        libraryExclusionRepository: LibraryExclusionRepository,
        mediaServerRepository: MediaServerRepository,
        clock: () -> Long = System::currentTimeMillis,
        idGenerator: () -> String = { UUID.randomUUID().toString() },
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        libraryBundleRepository = libraryBundleRepository,
        libraryCatalogRepository = libraryRepository,
        libraryAnalyticsRepository = libraryRepository,
        libraryExclusionRepository = libraryExclusionRepository,
        mediaServerRepository = mediaServerRepository,
        clock = clock,
        idGenerator = idGenerator,
        featurePolicy = featurePolicy,
    )
    private val logger = LoggerFactory.getLogger(LibraryBundleService::class.java)

    suspend fun listBundles(): Either<MiruError, List<AdminLibraryBundleDetail>> =
        either {
            val bundles =
                libraryBundleRepository
                    .findAll()
                    .bind()
                    .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            if (bundles.isEmpty()) return@either emptyList()

            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            val excludedByServer =
                libraryExclusionRepository
                    .findAll()
                    .bind()
                    .groupBy({ it.serverId }, { it.sectionKey })
                    .mapValues { it.value.toSet() }
            val sectionsByKey = loadAllSectionsIncludingExcluded(serversById.keys).bind()

            bundles.map { bundle ->
                enrichBundle(bundle, serversById, sectionsByKey, excludedByServer)
            }
        }

    suspend fun createBundle(
        principal: MiruPrincipal,
        rawName: String,
        rawMembers: List<LibraryBundleMemberRefRecord>,
    ): Either<MiruError, AdminLibraryBundleDetail> =
        either {
            val name = validateName(rawName).bind()
            val normalizedMembers = validateMemberRefs(rawMembers).bind()
            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            val excludedByServer =
                libraryExclusionRepository
                    .findAll()
                    .bind()
                    .groupBy({ it.serverId }, { it.sectionKey })
                    .mapValues { it.value.toSet() }
            val sectionsByKey = loadAllSectionsIncludingExcluded(serversById.keys).bind()

            val sectionType =
                validateMemberConsistency(
                    members = normalizedMembers,
                    serversById = serversById,
                    sectionsByKey = sectionsByKey,
                    excludedByServer = excludedByServer,
                    existingMembers = emptySet(),
                ).bind()

            val bundleId = idGenerator()
            val created =
                libraryBundleRepository
                    .create(
                        id = bundleId,
                        name = name,
                        sectionType = sectionType,
                        members = normalizedMembers,
                        nowMs = clock(),
                    ).bind()

            logger.info(
                "Admin action=create_library_bundle admin={} bundleId={} name={} sectionType={} memberCount={}",
                principal.username,
                created.id,
                created.name,
                created.sectionType,
                created.members.size,
            )

            enrichBundle(created, serversById, sectionsByKey, excludedByServer)
        }

    suspend fun updateBundle(
        principal: MiruPrincipal,
        bundleId: String,
        rawName: String?,
        rawMembers: List<LibraryBundleMemberRefRecord>?,
    ): Either<MiruError, AdminLibraryBundleDetail> =
        either {
            val trimmedId = bundleId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Bundle ID must not be empty", mapOf("id" to "must not be empty"))
            }
            val existing =
                libraryBundleRepository.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Library bundle", id = trimmedId))
            if (!featurePolicy.isLibrarySectionTypeAllowed(existing.sectionType)) {
                raise(
                    MiruError.Conflict(
                        "Music is disabled (ENABLE_MUSIC=false); music library bundles cannot be modified",
                    ),
                )
            }

            val name = if (rawName != null) validateName(rawName).bind() else existing.name
            val existingMemberKeys = existing.members.map { it.serverId to it.sectionKey }.toSet()
            val targetMembers =
                if (rawMembers != null) {
                    validateMemberRefs(rawMembers).bind()
                } else {
                    existing.members.map { LibraryBundleMemberRefRecord(it.serverId, it.sectionKey) }
                }

            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            val excludedByServer =
                libraryExclusionRepository
                    .findAll()
                    .bind()
                    .groupBy({ it.serverId }, { it.sectionKey })
                    .mapValues { it.value.toSet() }
            val sectionsByKey = loadAllSectionsIncludingExcluded(serversById.keys).bind()

            val sectionType =
                if (rawMembers != null) {
                    validateMemberConsistency(
                        members = targetMembers,
                        serversById = serversById,
                        sectionsByKey = sectionsByKey,
                        excludedByServer = excludedByServer,
                        existingMembers = existingMemberKeys,
                    ).bind()
                } else {
                    existing.sectionType
                }

            val updated =
                libraryBundleRepository
                    .update(
                        id = trimmedId,
                        name = name,
                        sectionType = sectionType,
                        members = targetMembers,
                        nowMs = clock(),
                    ).bind()

            logger.info(
                "Admin action=update_library_bundle admin={} bundleId={} name={} sectionType={} memberCount={}",
                principal.username,
                updated.id,
                updated.name,
                updated.sectionType,
                updated.members.size,
            )

            enrichBundle(updated, serversById, sectionsByKey, excludedByServer)
        }

    suspend fun deleteBundle(
        principal: MiruPrincipal,
        bundleId: String,
    ): Either<MiruError, Unit> =
        either {
            val trimmedId = bundleId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Bundle ID must not be empty", mapOf("id" to "must not be empty"))
            }
            val deleted = libraryBundleRepository.delete(trimmedId).bind()
            ensure(deleted) { MiruError.NotFound(resource = "Library bundle", id = trimmedId) }
            logger.info("Admin action=delete_library_bundle admin={} bundleId={}", principal.username, trimmedId)
        }

    suspend fun suggestBundles(): Either<MiruError, List<LibraryBundleSuggestion>> =
        either {
            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            if (serversById.size < 2) return@either emptyList()

            val existingBundles = libraryBundleRepository.findAll().bind()
            val bundledKeys =
                existingBundles
                    .flatMap { it.members }
                    .map { it.serverId to it.sectionKey }
                    .toSet()

            // findAllSections() already excludes admin-excluded libraries.
            val activeSections =
                libraryCatalogRepository
                    .findAllSections()
                    .bind()
                    .filter {
                        featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) &&
                            (it.serverId to it.sectionKey) !in bundledKeys
                    }
            if (activeSections.size < 2) return@either emptyList()

            val sectionsByKey = activeSections.associateBy { it.serverId to it.sectionKey }
            val candidates = activeSections.map { Triple(it.serverId, it.sectionKey, it.sectionType.lowercase()) }
            val rawPairs = libraryAnalyticsRepository.findBundleOverlapPairs(candidates).bind()
            val qualifyingEdges = rawPairs.filter(::qualifiesForSuggestion)
            if (qualifyingEdges.isEmpty()) return@either emptyList()

            buildSuggestionsFromEdges(qualifyingEdges, sectionsByKey, serversById)
        }

    private fun qualifiesForSuggestion(pair: LibraryBundleOverlapPairRecord): Boolean {
        val minCount = min(pair.totalEntitiesA, pair.totalEntitiesB)
        if (minCount <= 0 || pair.sharedEntityCount <= 0) return false
        val overlapPct = (pair.sharedEntityCount.toDouble() / minCount.toDouble()) * PERCENT_SCALE
        return overlapPct >= HIGH_OVERLAP_THRESHOLD_PCT ||
            (pair.sharedEntityCount >= MIN_SHARED_ITEMS_FOR_MODERATE_OVERLAP && overlapPct >= MODERATE_OVERLAP_THRESHOLD_PCT)
    }

    private fun buildSuggestionsFromEdges(
        edges: List<LibraryBundleOverlapPairRecord>,
        sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
        serversById: Map<String, MediaServerRecord>,
    ): List<LibraryBundleSuggestion> {
        val suggestions = mutableListOf<LibraryBundleSuggestion>()
        for ((sectionType, typeEdges) in edges.groupBy { it.sectionType.lowercase() }) {
            for (componentNodes in findConnectedComponents(typeEdges)) {
                buildComponentSuggestion(sectionType, componentNodes, typeEdges, sectionsByKey, serversById)
                    ?.let { suggestions += it }
            }
        }
        return suggestions.sortedWith(
            compareByDescending<LibraryBundleSuggestion> { it.overlapPercent }
                .thenByDescending { it.sharedEntityCount }
                .thenBy { it.suggestedName.lowercase() },
        )
    }

    private fun findConnectedComponents(
        typeEdges: List<LibraryBundleOverlapPairRecord>,
    ): List<List<Pair<String, String>>> {
        val adjacency = LinkedHashMap<Pair<String, String>, MutableList<Pair<String, String>>>()
        for (edge in typeEdges) {
            val a = edge.serverIdA to edge.sectionKeyA
            val b = edge.serverIdB to edge.sectionKeyB
            adjacency.getOrPut(a) { mutableListOf() }.add(b)
            adjacency.getOrPut(b) { mutableListOf() }.add(a)
        }
        val visited = HashSet<Pair<String, String>>()
        val components = mutableListOf<List<Pair<String, String>>>()
        for (startNode in adjacency.keys) {
            if (!visited.add(startNode)) continue
            val component = ArrayList<Pair<String, String>>()
            val queue = ArrayDeque<Pair<String, String>>()
            queue.add(startNode)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                component += current
                for (neighbor in adjacency[current].orEmpty()) {
                    if (visited.add(neighbor)) queue.add(neighbor)
                }
            }
            components += component
        }
        return components
    }

    private fun buildComponentSuggestion(
        sectionType: String,
        componentNodes: List<Pair<String, String>>,
        typeEdges: List<LibraryBundleOverlapPairRecord>,
        sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
        serversById: Map<String, MediaServerRecord>,
    ): LibraryBundleSuggestion? {
        val componentSet = componentNodes.toSet()
        val componentEdges =
            typeEdges.filter { edge ->
                (edge.serverIdA to edge.sectionKeyA) in componentSet &&
                    (edge.serverIdB to edge.sectionKeyB) in componentSet
            }
        if (componentEdges.isEmpty()) return null

        val scoreByNode = HashMap<Pair<String, String>, Int>()
        for (edge in componentEdges) {
            val a = edge.serverIdA to edge.sectionKeyA
            val b = edge.serverIdB to edge.sectionKeyB
            scoreByNode[a] = (scoreByNode[a] ?: 0) + edge.sharedEntityCount
            scoreByNode[b] = (scoreByNode[b] ?: 0) + edge.sharedEntityCount
        }
        val chosenNodes =
            componentNodes
                .groupBy { it.first }
                .values
                .map { serverNodes ->
                    serverNodes.maxWith(
                        compareBy<Pair<String, String>>({ scoreByNode[it] ?: 0 }, { sectionsByKey[it]?.itemCount ?: 0 }),
                    )
                }.sortedWith(compareBy({ serversById[it.first]?.name?.lowercase() ?: it.first }, { it.second }))

        if (chosenNodes.size < 2) return null
        val chosenSet = chosenNodes.toSet()
        val relevantEdges =
            componentEdges.filter { edge ->
                (edge.serverIdA to edge.sectionKeyA) in chosenSet &&
                    (edge.serverIdB to edge.sectionKeyB) in chosenSet
            }
        if (relevantEdges.isEmpty()) return null

        val sharedEntityCount = relevantEdges.minOf { it.sharedEntityCount }
        val overlapPercent =
            relevantEdges
                .map { edge ->
                    val denom = min(edge.totalEntitiesA, edge.totalEntitiesB).coerceAtLeast(1)
                    (edge.sharedEntityCount.toDouble() / denom.toDouble()) * PERCENT_SCALE
                }.minOrNull()
                ?.coerceIn(0.0, PERCENT_SCALE)
                ?.let { round(it * ROUND_TENTHS) / ROUND_TENTHS }
                ?: 0.0

        val members =
            chosenNodes.mapNotNull { key ->
                val section = sectionsByKey[key] ?: return@mapNotNull null
                val server = serversById[key.first]
                BundleSuggestionMember(
                    serverId = key.first,
                    serverName = server?.name ?: key.first,
                    serverType = server?.serverType?.lowercase() ?: UNKNOWN_SERVER_TYPE,
                    sectionKey = key.second,
                    title = section.title,
                    itemCount = section.itemCount,
                    totalSizeBytes = section.totalSizeBytes,
                )
            }
        if (members.size < 2) return null
        return LibraryBundleSuggestion(
            suggestedName = pickSuggestedName(members, sectionType),
            sectionType = sectionType,
            members = members,
            sharedEntityCount = sharedEntityCount,
            overlapPercent = overlapPercent,
        )
    }

    private fun pickSuggestedName(
        members: List<BundleSuggestionMember>,
        sectionType: String,
    ): String {
        val frequency = members.groupingBy { it.title.trim() }.eachCount()
        val mostCommon =
            frequency.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key.length })
                .firstOrNull()
                ?.key
                ?.takeIf { it.isNotEmpty() }
        if (mostCommon != null) return mostCommon
        return when (sectionType.lowercase()) {
            "movie" -> "Movies"
            "show" -> "TV Shows"
            "artist" -> "Music"
            "photo" -> "Photos"
            else -> "Bundled Library"
        }
    }

    private suspend fun loadAllSectionsIncludingExcluded(
        serverIds: Set<String>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionRecord>> =
        either {
            val map = LinkedHashMap<Pair<String, String>, LibrarySectionRecord>()
            for (serverId in serverIds) {
                val sections = libraryCatalogRepository.findSectionsByServerIncludingExcluded(serverId).bind()
                for (section in sections) {
                    map[section.serverId to section.sectionKey] = section
                }
            }
            map
        }

    private fun enrichBundle(
        bundle: LibraryBundleRecord,
        serversById: Map<String, MediaServerRecord>,
        sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
        excludedByServer: Map<String, Set<String>>,
    ): AdminLibraryBundleDetail {
        val members =
            bundle.members.map { member ->
                val server = serversById[member.serverId]
                val section = sectionsByKey[member.serverId to member.sectionKey]
                val isExcluded = member.sectionKey in excludedByServer[member.serverId].orEmpty()
                val status =
                    when {
                        server == null -> BundleMemberStatus.MISSING
                        isExcluded -> BundleMemberStatus.EXCLUDED
                        server.encryptedToken.isNullOrBlank() && section == null -> BundleMemberStatus.DISCONNECTED
                        section == null -> BundleMemberStatus.MISSING
                        else -> BundleMemberStatus.ACTIVE
                    }
                AdminBundleMemberDetail(
                    serverId = member.serverId,
                    serverName = server?.name ?: member.serverId,
                    serverType = server?.serverType?.lowercase() ?: UNKNOWN_SERVER_TYPE,
                    sectionKey = member.sectionKey,
                    title = section?.title ?: member.sectionKey,
                    itemCount = section?.itemCount ?: 0,
                    totalSizeBytes = section?.totalSizeBytes ?: 0L,
                    status = status,
                )
            }
        val activeCount = members.count { it.status == BundleMemberStatus.ACTIVE }
        return AdminLibraryBundleDetail(
            id = bundle.id,
            name = bundle.name,
            sectionType = bundle.sectionType,
            members = members,
            activeMemberCount = activeCount,
            degraded = activeCount < 2,
            createdAtMs = bundle.createdAtMs,
            updatedAtMs = bundle.updatedAtMs,
        )
    }

    private fun validateName(rawName: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = rawName.trim()
            val hasControl = rawName.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_BUNDLE_NAME_LENGTH && !hasControl) {
                MiruError.ValidationError(
                    message = "Invalid library bundle name",
                    fieldErrors = mapOf("name" to "must be 1..$MAX_BUNDLE_NAME_LENGTH characters without control characters"),
                )
            }
            trimmed
        }

    private fun validateMemberRefs(
        rawMembers: List<LibraryBundleMemberRefRecord>,
    ): Either<MiruError.ValidationError, List<LibraryBundleMemberRefRecord>> =
        either {
            val normalized = LinkedHashSet<LibraryBundleMemberRefRecord>()
            for (member in rawMembers) {
                val serverId = member.serverId.trim()
                val sectionKey = member.sectionKey.trim()
                ensure(serverId.isNotEmpty() && sectionKey.isNotEmpty()) {
                    MiruError.ValidationError(
                        message = "Invalid library bundle member",
                        fieldErrors = mapOf("members" to "each member must specify non-empty serverId and sectionKey"),
                    )
                }
                normalized += LibraryBundleMemberRefRecord(serverId = serverId, sectionKey = sectionKey)
            }
            ensure(normalized.size >= 2) {
                MiruError.ValidationError(
                    message = "A library bundle requires at least 2 distinct libraries",
                    fieldErrors = mapOf("members" to "select at least 2 libraries"),
                )
            }
            normalized.toList()
        }

    private fun validateMemberConsistency(
        members: List<LibraryBundleMemberRefRecord>,
        serversById: Map<String, MediaServerRecord>,
        sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
        excludedByServer: Map<String, Set<String>>,
        existingMembers: Set<Pair<String, String>>,
    ): Either<MiruError, String> =
        either {
            val resolvedTypes = LinkedHashSet<String>()
            for (member in members) {
                val key = member.serverId to member.sectionKey
                ensure(member.serverId in serversById) {
                    MiruError.NotFound(resource = "Media server", id = member.serverId)
                }
                val section =
                    sectionsByKey[key]
                        ?: raise(MiruError.NotFound(resource = "Library section", id = "${member.serverId}:${member.sectionKey}"))
                if (!featurePolicy.isLibrarySectionTypeAllowed(section.sectionType)) {
                    raise(
                        MiruError.Conflict(
                            "Music is disabled (ENABLE_MUSIC=false); library '${section.title}' cannot be bundled",
                        ),
                    )
                }
                val isExcluded = member.sectionKey in excludedByServer[member.serverId].orEmpty()
                if (isExcluded && key !in existingMembers) {
                    raise(
                        MiruError.Conflict(
                            "Library '${section.title}' is currently excluded from monitoring; monitor it before adding to a bundle",
                        ),
                    )
                }
                resolvedTypes += section.sectionType.lowercase()
            }
            ensure(resolvedTypes.size == 1) {
                MiruError.ValidationError(
                    message = "All libraries in a bundle must have the same media type",
                    fieldErrors = mapOf("members" to "cannot mix library types: ${resolvedTypes.joinToString(", ")}"),
                )
            }
            resolvedTypes.first()
        }

    private companion object {
        const val UNKNOWN_SERVER_TYPE = "unknown"
    }
}
