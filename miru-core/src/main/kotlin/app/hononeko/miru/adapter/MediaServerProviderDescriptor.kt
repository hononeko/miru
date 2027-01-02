package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.UserRecord
import java.util.Locale

/**
 * Provider-specific handling for placeholder local-owner identities (e.g., Plex's local account
 * ID `"1"` when `plex.tv` identity resolution is unavailable).
 */
data class LocalOwnerPolicy(
    val placeholderExternalId: String,
    val ignoredCandidateExternalIds: Set<String> = setOf(placeholderExternalId),
) {
    fun isPlaceholder(externalUserId: String): Boolean = externalUserId == placeholderExternalId

    fun hasResolvedAdmin(users: Collection<UserRecord>): Boolean =
        users.any { it.isAdmin && it.externalUserId != placeholderExternalId && !it.isDeactivated }

    fun isExemptFromDeactivation(
        user: UserRecord,
        skippedPlaceholderFallback: Boolean,
    ): Boolean =
        user.isAdmin && (user.externalUserId == placeholderExternalId || skippedPlaceholderFallback)

    fun findFallbackOwner(
        users: Collection<UserRecord>,
        username: String,
    ): UserRecord? {
        val candidates = users.filter { it.externalUserId !in ignoredCandidateExternalIds }
        val normalizedName = username.trim()
        return candidates.firstOrNull { candidate ->
            candidate.isAdmin &&
                normalizedName.isNotEmpty() &&
                (
                    candidate.username.equals(normalizedName, ignoreCase = true) ||
                        candidate.displayName?.equals(normalizedName, ignoreCase = true) == true
                )
        }
            ?: candidates.singleOrNull { it.isAdmin }
            ?: if (normalizedName.isNotEmpty()) {
                candidates.singleOrNull { it.username.equals(normalizedName, ignoreCase = true) }
            } else {
                null
            }
    }
}

/**
 * Context supplied to provider history-import preflight hooks for generating provider-specific
 * ordering hints without branching on `serverType` inside source-agnostic importers.
 */
data class HistoryImportContext(
    val serverName: String,
    val historyExportMode: HistoryExportMode,
    val multiServerContext: Boolean,
    val hasUnlinkedUsers: Boolean,
) {
    fun defaultMultiServerHintOrNull(): String? =
        if (multiServerContext) {
            "Migrating from an older server? Import your older server first and link matching users in People " +
                "before importing '$serverName'."
        } else {
            null
        }
}

/**
 * Single canonical metadata and behavior descriptor for a media server provider.
 *
 * [MediaServerProviderCatalog] derives all server type sets, feature gates, categories,
 * authentication methods, capabilities, avatar path allowlists, Tautulli compatibility flags,
 * local-owner resolution policies, and history-import hooks from one authoritative list of
 * [MediaServerProviderDescriptor] instances.
 */
data class MediaServerProviderDescriptor(
    val serverType: String,
    val displayName: String,
    val category: MediaServerCategory,
    val requiredFeature: MiruFeature? = null,
    val sortOrder: Int = MediaServerProvider.DEFAULT_SORT_ORDER,
    val supportedAuthMethods: Set<ServerAuthMethod> = linkedSetOf(ServerAuthMethod.TOKEN),
    val capabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
    val supportsTautulliCompat: Boolean = false,
    val supportsSelfLinking: Boolean = false,
    val localOwnerPolicy: LocalOwnerPolicy? = null,
    val relativeAvatarExactPaths: Set<String> = emptySet(),
    val relativeAvatarPathPrefixes: List<String> = emptyList(),
    val relativeAvatarPathPatterns: List<Regex> = emptyList(),
    private val historyUserIdNormalizer: (String) -> String = { it.trim() },
    private val fidelityNoticeProvider: ((HistoryExportMode) -> String)? = null,
    private val orderingHintsProvider: ((HistoryImportContext) -> List<String>)? = null,
) {
    val isBuiltIn: Boolean
        get() = requiredFeature == null

    fun isAllowedRelativeAvatarPath(path: String): Boolean {
        if ('?' in path) {
            return relativeAvatarPathPatterns.any { regex -> regex.matches(path) }
        }
        return path in relativeAvatarExactPaths ||
            relativeAvatarPathPrefixes.any { prefix -> path.startsWith(prefix) } ||
            relativeAvatarPathPatterns.any { regex -> regex.matches(path) }
    }

    fun normalizeHistoryUserId(externalUserId: String): String = historyUserIdNormalizer(externalUserId)

    fun historyFidelityNotice(mode: HistoryExportMode = capabilities.historyExportMode): String =
        fidelityNoticeProvider?.invoke(mode) ?: defaultHistoryFidelityNotice(mode)

    fun historyOrderingHints(context: HistoryImportContext): List<String> =
        orderingHintsProvider?.invoke(context) ?: listOfNotNull(context.defaultMultiServerHintOrNull())

    companion object {
        fun defaultHistoryFidelityNotice(mode: HistoryExportMode): String =
            if (mode == HistoryExportMode.LAST_PLAYED_ONLY) {
                "This server only exposes each item's most recent play date; earlier rewatches are not included."
            } else {
                "Imports dated play logs reported by this media server."
            }

        internal fun compactLowercaseUuid(raw: String): String =
            raw.trim().replace("-", "").lowercase(Locale.ROOT)
    }
}
