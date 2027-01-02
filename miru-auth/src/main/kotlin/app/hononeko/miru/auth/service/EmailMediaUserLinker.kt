package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.oidc.OidcAuthService.Companion.PROVIDER_OIDC
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MediaUserLinkSource

/**
 * Links SSO accounts in [MediaUserLinkMode.AUTO] to the media users that share their verified email.
 *
 * Only the identity provider knows whether an email is verified, and Miru hears from it only at sign-in, which
 * records the answer on the account ([AuthAccountRecord.emailVerified]). Linking then runs when that record
 * changes at sign-in, when an admin switches an account back to AUTO, and after every media user sync, so Plex
 * users who are added or change their email are picked up without waiting for anyone to sign in again.
 *
 * An account whose email is recorded as unverified has no email links; one with nothing recorded yet keeps
 * whatever links it has until its next sign-in records the answer.
 */
class EmailMediaUserLinker(
    private val accountRepository: AuthAccountRepository,
    private val userRepository: UserRepository,
    private val authConfig: AuthConfig,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onAccountLinksChanged: ((String) -> Unit)? = null,
    private val onInitialLinks: ((String) -> Unit)? = null,
) {
    private val logger = LoggerFactory.getLogger(EmailMediaUserLinker::class.java)
    private val linksChangedListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val initialLinksListeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun addOnLinksChangedListener(listener: (String) -> Unit) {
        linksChangedListeners.add(listener)
    }

    /** Notified only when an account transitions from 0 links to >= 1 links. */
    fun addOnInitialLinksListener(listener: (String) -> Unit) {
        initialLinksListeners.add(listener)
    }

    /** Whether email linking is on: SSO enabled and OIDC_AUTO_LINK_BY_EMAIL true. */
    val enabled: Boolean
        get() = authConfig.oidcEnabled && authConfig.oidc.autoLinkByEmail

    /** Whether this account's links follow its verified email. */
    fun manages(account: AuthAccountRecord): Boolean =
        enabled &&
            account.authProvider.equals(PROVIDER_OIDC, ignoreCase = true) &&
            MediaUserLinkMode.fromStored(account.mediaUserLinkMode) == MediaUserLinkMode.AUTO

    /** Brings one account's links in line with its recorded email and returns its links afterwards. */
    suspend fun relink(account: AuthAccountRecord): Either<MiruError, Set<String>> =
        either {
            if (!manages(account) || account.emailVerified == null) {
                return@either accountRepository.findLinkedMediaUserIds(account.id).bind()
            }
            val mediaUsers = userRepository.findAll().bind()
            val allLinks = accountRepository.findAllMediaUserLinks().bind().toMutableMap()
            syncAccount(account, mediaUsers, allLinks).bind().links
        }

    /** Relinks every account this linker manages and returns how many accounts' links changed. */
    suspend fun relinkAll(): Either<MiruError, Int> =
        either {
            val accounts = accountRepository.findAll().bind().filter { manages(it) && it.emailVerified != null }
            if (accounts.isEmpty()) return@either 0
            val mediaUsers = userRepository.findAll().bind()
            val allLinks = accountRepository.findAllMediaUserLinks().bind().toMutableMap()
            accounts.count { account -> syncAccount(account, mediaUsers, allLinks).bind().changed }
        }

    private suspend fun syncAccount(
        account: AuthAccountRecord,
        mediaUsers: List<UserRecord>,
        allLinks: MutableMap<String, String>,
    ): Either<MiruError, LinkResult> =
        either {
            val currentLinks = accountRepository.findLinkedMediaUserLinks(account.id).bind()
            val currentIds = currentLinks.mapTo(LinkedHashSet()) { it.mediaUserId }
            val usersById = mediaUsers.associateBy { it.id }
            val preservedServerIds = HashSet<String>()
            val currentReplaceableIds = LinkedHashSet<String>()
            var hasNonAutoReplaceable = false
            for (link in currentLinks) {
                if (link.linkSource == MediaUserLinkSource.SELF_VERIFIED) {
                    val effectiveServerId = link.serverId ?: usersById[link.mediaUserId]?.serverId
                    if (effectiveServerId != null) {
                        preservedServerIds += effectiveServerId
                    }
                } else {
                    currentReplaceableIds += link.mediaUserId
                    if (link.linkSource != MediaUserLinkSource.AUTO_EMAIL) {
                        hasNonAutoReplaceable = true
                    }
                }
            }

            val expectedAuto = expectedAutoLinks(account, mediaUsers, currentReplaceableIds, preservedServerIds, allLinks)
            if (expectedAuto == currentReplaceableIds && !hasNonAutoReplaceable) {
                return@either LinkResult(currentIds, changed = false)
            }
            val applied = accountRepository.replaceLinkedMediaUserIdsIfAuto(account.id, expectedAuto, clock()).bind()
            if (!applied) {
                // An admin made the account MANUAL or a concurrent self-link made this write a no-op.
                return@either LinkResult(accountRepository.findLinkedMediaUserIds(account.id).bind(), changed = false)
            }
            val effectiveLinks = accountRepository.findLinkedMediaUserIds(account.id).bind()
            allLinks.entries.removeAll { it.value == account.id }
            effectiveLinks.forEach { allLinks[it] = account.id }
            onAccountLinksChanged?.invoke(account.id)
            linksChangedListeners.forEach { listener -> listener(account.id) }
            if (currentIds.isEmpty() && effectiveLinks.isNotEmpty()) {
                onInitialLinks?.invoke(account.id)
                initialLinksListeners.forEach { listener -> listener(account.id) }
            }
            logger.info("Updated email-linked media users for SSO account '{}' ({} linked)", account.username, effectiveLinks.size)
            LinkResult(effectiveLinks, changed = true)
        }

    private fun expectedAutoLinks(
        account: AuthAccountRecord,
        mediaUsers: List<UserRecord>,
        currentAuto: Set<String>,
        preservedServerIds: Set<String>,
        allLinks: Map<String, String>,
    ): Set<String> {
        val verifiedEmail = account.email?.takeIf { it.isNotBlank() && account.emailVerified == true } ?: return emptySet()
        val matchesByServer =
            mediaUsers
                .filter { it.email != null && it.email.equals(verifiedEmail, ignoreCase = true) }
                .groupBy { it.serverId }
        // An account is linked to at most one user per server, and each media user belongs to at most
        // one Miru account. Servers that already have a SELF_VERIFIED or ADMIN_MANUAL link are preserved
        // untouched. When several users on one server share the email, Miru keeps the one already
        // auto-linked, if any, and otherwise links none there.
        return matchesByServer
            .mapNotNull { (serverId, users) ->
                if (serverId in preservedServerIds) {
                    return@mapNotNull null
                }
                val activeUsers = users.filter { !it.isDeactivated }
                val candidate =
                    activeUsers.singleOrNull()?.id
                        ?: activeUsers.map { it.id }.singleOrNull { it in currentAuto }
                        ?: users.map { it.id }.singleOrNull { it in currentAuto }
                        ?: null.also {
                            if (activeUsers.size > 1) {
                                logger.warn(
                                    "Not linking SSO account '{}' by email on server {}: {} active media users there share its email",
                                    account.username,
                                    serverId,
                                    activeUsers.size,
                                )
                            }
                        }
                candidate?.takeIf { candidateId ->
                    val owner = allLinks[candidateId]
                    if (owner != null && owner != account.id) {
                        logger.warn(
                            "Not linking SSO account '{}' to media user {} on server {}: already linked to another account",
                            account.username,
                            candidateId,
                            serverId,
                        )
                        false
                    } else {
                        true
                    }
                }
            }.toSet()
    }

    private data class LinkResult(
        val links: Set<String>,
        val changed: Boolean,
    )
}
