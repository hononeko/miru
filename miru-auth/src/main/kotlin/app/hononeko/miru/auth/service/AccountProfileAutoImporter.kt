package app.hononeko.miru.auth.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * Gives an account that SSO matched to media users by email the avatar of its linked user on the media server
 * connected to Miru first, unless it has one of its own. It copies no name: without one of its own, the account
 * already goes by its media users' names, and those keep following renames on the servers.
 */
class AccountProfileAutoImporter(
    private val accountProfileService: AccountProfileService,
    private val accountRepository: AuthAccountRepository,
    private val userRepository: UserRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val profileImport: ProfileImportSources,
    private val scope: CoroutineScope,
) {
    constructor(
        authService: AuthService,
        accountRepository: AuthAccountRepository,
        userRepository: UserRepository,
        mediaServerRepository: MediaServerRepository,
        profileImport: ProfileImportSources,
        scope: CoroutineScope,
    ) : this(
        accountProfileService = authService.accountProfiles,
        accountRepository = accountRepository,
        userRepository = userRepository,
        mediaServerRepository = mediaServerRepository,
        profileImport = profileImport,
        scope = scope,
    )

    private val logger = LoggerFactory.getLogger(AccountProfileAutoImporter::class.java)

    /** Triggers a background avatar import when an account establishes its initial links. */
    fun onInitialLinks(accountId: String) {
        scope.launch {
            importMissing(accountId).onLeft { error ->
                logger.warn("Could not import a profile for an email-linked account: {}", error.message)
            }
        }
    }

    /** Imports in the background when [emailLinker] establishes an account's initial links. */
    fun attachTo(emailLinker: EmailMediaUserLinker) {
        emailLinker.addOnInitialLinksListener(::onInitialLinks)
    }

    /** Imports the avatar [accountId] lacks from its first-connected server; Right(false) when there was nothing to do. */
    suspend fun importMissing(accountId: String): Either<MiruError, Boolean> =
        either {
            val account = accountRepository.findById(accountId).bind() ?: return@either false
            if (account.hasCustomAvatar) return@either false

            val linkedIds = accountRepository.findLinkedMediaUserIds(accountId).bind()
            if (linkedIds.isEmpty()) return@either false
            val connectedAtByServer = mediaServerRepository.findAll().bind().associate { it.id to it.createdAtMs }
            val firstServerUser =
                userRepository
                    .findByIds(linkedIds)
                    .bind()
                    .filter { !it.thumbUrl.isNullOrBlank() }
                    .minWithOrNull(
                        compareBy<UserRecord> { connectedAtByServer[it.serverId] ?: Long.MAX_VALUE }
                            .thenBy { it.serverId }
                            .thenBy { it.createdAtMs },
                    ) ?: return@either false

            accountProfileService
                .importProfileFromServer(
                    accountId = accountId,
                    serverId = firstServerUser.serverId,
                    importDisplayName = false,
                    importAvatar = true,
                    profileImport = profileImport,
                ).map {}
                .bind()
            logger.info("Imported the avatar of an email-linked account from its first-connected server")
            true
        }
}
