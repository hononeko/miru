package app.hononeko.miru.auth.service

import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.auth.RoleMode
import app.hononeko.miru.auth.oidc.OidcAuthService.Companion.PROVIDER_OIDC
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED
import app.hononeko.miru.persistence.model.isLoginAccount
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebPushRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory
import java.util.UUID

private const val UNCLAIMED_USERNAME_PREFIX = "unclaimed-"
private const val SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH = 12

/**
 * Handles administrative account lifecycle: listing, creating, updating, deleting accounts,
 * managing unclaimed viewer profiles (create/activate/merge), and maintaining media-user links.
 */
class AccountManagementService(
    private val accountRepository: AuthAccountRepository,
    private val sessionRepository: AuthSessionRepository,
    private val userRepository: UserRepository,
    private val passwordExecutor: PasswordHashExecutor,
    private val credentialAuthService: CredentialAuthService,
    private val accountProfileService: AccountProfileService,
    private val authConfig: AuthConfig,
    private val emailLinker: EmailMediaUserLinker? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
    private val webPushRepository: WebPushRepository? = null,
) {
    private val logger = LoggerFactory.getLogger(AccountManagementService::class.java)

    suspend fun listAccounts(): Either<MiruError, List<AccountWithLinks>> =
        transactionRunner.withReadTransaction("auth_list_accounts") {
            val allAccounts = accountRepository.findAll().bind()
            val hasActiveLoginAdmin =
                allAccounts.any { it.isLoginAccount() && parseRole(it.role) == MiruRole.ADMIN && !it.disabled }
            val accounts =
                allAccounts.filter { account ->
                    !account.isNoAuth() || (authConfig.mode == AuthMode.NONE && !hasActiveLoginAdmin)
                }
            if (accounts.isEmpty()) {
                return@withReadTransaction emptyList()
            }
            val linkRecords = accountRepository.findAllMediaUserLinkRecords().bind()
            val linksByAccountId = HashMap<String, MutableSet<String>>()
            val sourcesByAccountId = HashMap<String, MutableMap<String, MediaUserLinkSource>>()
            for (record in linkRecords) {
                linksByAccountId.getOrPut(record.accountId) { linkedSetOf() }.add(record.mediaUserId)
                sourcesByAccountId.getOrPut(record.accountId) { linkedMapOf() }[record.mediaUserId] = record.linkSource
            }
            accounts.map { account ->
                AccountWithLinks(
                    account = account,
                    linkedMediaUserIds = linksByAccountId[account.id]?.toSet().orEmpty(),
                    linkedMediaUserSources = sourcesByAccountId[account.id]?.toMap().orEmpty(),
                )
            }
        }

    suspend fun createAccount(
        username: String,
        password: String,
        email: String? = null,
        role: MiruRole = MiruRole.USER,
        linkedMediaUserIds: Set<String> = emptySet(),
        displayName: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validated = validateCredentials(username, password, email).bind()
            val validatedDisplayName = validateOptionalDisplayName(displayName).bind()
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(linkedMediaUserIds).bind()
            // Hash password before opening the DB transaction so CPU-bound Argon2id never holds a DB connection.
            val passwordHash = passwordExecutor.hash(password)

            val created =
                transactionRunner
                    .withTransaction("auth_create_account") {
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = null).bind()

                        val existing = accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                        ensure(existing == null) {
                            MiruError.Conflict("Username '${validated.username}' already exists")
                        }

                        val now = clock()
                        val account =
                            AuthAccountRecord(
                                id = idGenerator(),
                                username = validated.username,
                                usernameNormalized = validated.usernameNormalized,
                                email = validated.email,
                                passwordHash = passwordHash,
                                role = role.name,
                                disabled = false,
                                displayName = validatedDisplayName,
                                createdAtMs = now,
                                updatedAtMs = now,
                            )
                        accountRepository.insert(account).map {}.bind()
                        val stored =
                            if (normalizedLinks.isNotEmpty()) {
                                replaceLinksOrConflict(account.id, normalizedLinks, now).bind()
                                accountRepository.findById(account.id).bind() ?: account
                            } else {
                                account
                            }
                        AccountWithLinks(
                            account = stored,
                            linkedMediaUserIds = normalizedLinks,
                            linkedMediaUserSources = normalizedLinks.associateWith { MediaUserLinkSource.ADMIN_MANUAL },
                        )
                    }.bind()
            accountProfileService.autoImportAvatarBestEffort(created, profileImport)
        }

    /**
     * Creates a non-login `UNCLAIMED` viewer profile linking one or more media users across servers.
     * Works in all auth modes (`LOCAL`, `OIDC`, `NONE`).
     */
    suspend fun createUnclaimedProfile(
        displayName: String,
        linkedMediaUserIds: Collection<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validatedDisplayName = validateExplicitDisplayName(displayName).bind()
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(linkedMediaUserIds).bind()
            ensure(normalizedLinks.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one media user must be linked to an unclaimed profile",
                    fieldErrors = mapOf("linkedMediaUserIds" to "must contain at least one media user"),
                )
            }

            val created =
                transactionRunner
                    .withTransaction("auth_create_unclaimed_profile") {
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = null).bind()

                        val now = clock()
                        val id = idGenerator()
                        val syntheticUsername = nextSyntheticUnclaimedUsername(id).bind()
                        val account =
                            AuthAccountRecord(
                                id = id,
                                username = syntheticUsername,
                                usernameNormalized = syntheticUsername.lowercase(),
                                email = null,
                                passwordHash = "",
                                role = MiruRole.USER.name,
                                disabled = true,
                                authProvider = PROVIDER_UNCLAIMED,
                                externalSubject = null,
                                mediaUserLinkMode = MediaUserLinkMode.MANUAL.name,
                                roleMode = RoleMode.MANUAL.name,
                                emailVerified = null,
                                displayName = validatedDisplayName,
                                createdAtMs = now,
                                updatedAtMs = now,
                            )
                        accountRepository.insert(account).map {}.bind()
                        replaceLinksOrConflict(account.id, normalizedLinks, now).bind()
                        val stored = accountRepository.findById(account.id).bind() ?: account
                        AccountWithLinks(
                            account = stored,
                            linkedMediaUserIds = normalizedLinks,
                            linkedMediaUserSources = normalizedLinks.associateWith { MediaUserLinkSource.ADMIN_MANUAL },
                        )
                    }.bind()
            accountProfileService.autoImportAvatarBestEffort(created, profileImport)
        }

    /**
     * Atomically promotes an `UNCLAIMED` profile in-place to a `LOCAL` login account, preserving its
     * ID, display name, avatar, and linked media users.
     */
    suspend fun activateUnclaimedProfile(
        id: String,
        username: String,
        password: String,
        email: String? = null,
        role: String = MiruRole.USER.name,
    ): Either<MiruError, AccountWithLinks> =
        either {
            ensure(authConfig.localLoginEnabled) {
                MiruError.Conflict("Local authentication is disabled")
            }

            val validated = validateCredentials(username, password, email).bind()
            val parsedRole =
                parseExplicitRole(role)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid account activation request",
                            fieldErrors = mapOf("role" to "must be 'ADMIN' or 'USER'"),
                        ),
                    )
            val passwordHash = passwordExecutor.hash(password)

            val activated =
                transactionRunner
                    .withTransaction("auth_activate_unclaimed_profile") {
                        val target =
                            accountRepository.findById(id).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = id))
                        ensure(target.isUnclaimed()) {
                            MiruError.Conflict("Account '${target.username}' is not an unclaimed profile")
                        }
                        val existingByUsername =
                            accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                        ensure(existingByUsername == null || existingByUsername.id == id) {
                            MiruError.Conflict("Username '${validated.username}' already exists")
                        }

                        val updated =
                            accountRepository
                                .activateUnclaimedAccount(
                                    id = id,
                                    username = validated.username,
                                    usernameNormalized = validated.usernameNormalized,
                                    email = validated.email,
                                    passwordHash = passwordHash,
                                    role = parsedRole.name,
                                    updatedAtMs = clock(),
                                ).mapLeft { err ->
                                    if (isUniqueConstraintError(err)) {
                                        MiruError.Conflict("Username '${validated.username}' already exists")
                                    } else {
                                        err
                                    }
                                }.bind()
                                ?: raise(MiruError.Conflict("Account is no longer an unclaimed profile"))
                        val linkRecords = accountRepository.findLinkedMediaUserLinks(id).bind()
                        AccountWithLinks(
                            account = updated,
                            linkedMediaUserIds = linkRecords.mapTo(LinkedHashSet()) { it.mediaUserId },
                            linkedMediaUserSources = linkRecords.associate { it.mediaUserId to it.linkSource },
                        )
                    }.bind()

            credentialAuthService.invalidateAccount(id)
            logger.info("Activated unclaimed profile '{}' as local account '{}'", id, activated.account.username)
            activated
        }

    /**
     * Atomically merges an `UNCLAIMED` profile into an existing real (`LOCAL` or `OIDC`) Miru account.
     */
    suspend fun mergeUnclaimedProfile(
        sourceId: String,
        targetAccountId: String,
        replaceConflictingServerLinks: Boolean = false,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val trimmedTargetId = targetAccountId.trim()
            ensure(trimmedTargetId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid merge request",
                    fieldErrors = mapOf("targetAccountId" to "must not be blank"),
                )
            }
            ensure(sourceId != trimmedTargetId) {
                MiruError.ValidationError(
                    message = "Cannot merge a profile into itself",
                    fieldErrors = mapOf("targetAccountId" to "must be a different account"),
                )
            }

            val (merged, hadTargetPreviousLinks) =
                transactionRunner
                    .withTransaction("auth_merge_unclaimed_profile") {
                        executeUnclaimedProfileMerge(
                            sourceId = sourceId,
                            targetAccountId = trimmedTargetId,
                            replaceConflictingServerLinks = replaceConflictingServerLinks,
                        ).bind()
                    }.bind()

            credentialAuthService.invalidateAccount(sourceId)
            credentialAuthService.invalidateAccount(trimmedTargetId)
            logger.info("Merged unclaimed profile '{}' into account '{}'", sourceId, merged.account.username)
            if (!hadTargetPreviousLinks) {
                accountProfileService.autoImportAvatarBestEffort(merged, profileImport)
            } else {
                merged
            }
        }

    @Suppress("LongParameterList")
    suspend fun updateAccount(
        id: String,
        actingAccountId: String,
        role: String? = null,
        roleMode: RoleMode? = null,
        disabled: Boolean? = null,
        password: String? = null,
        selfLinkLocked: Boolean? = null,
        displayName: String? = null,
        clearDisplayName: Boolean = false,
        clearAvatar: Boolean = false,
        importDisplayNameFromServerId: String? = null,
        importAvatarFromServerId: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val hasCoreChange = role != null || roleMode != null || disabled != null || password != null || selfLinkLocked != null
            val hasNameOrAvatarChange = displayName != null || clearDisplayName || clearAvatar
            val hasImportChange = importDisplayNameFromServerId != null || importAvatarFromServerId != null
            val hasProfileChange = hasNameOrAvatarChange || hasImportChange
            ensure(hasCoreChange || hasProfileChange) {
                MiruError.ValidationError("At least one field must be provided")
            }

            val corePlan = validateAccountCorePlan(role, roleMode, disabled, password, selfLinkLocked).bind()
            val profileMutations =
                if (hasProfileChange) {
                    accountProfileService
                        .resolveProfileMutations(
                            accountId = id,
                            displayName = displayName,
                            clearDisplayName = clearDisplayName,
                            clearAvatar = clearAvatar,
                            importDisplayNameFromServerId = importDisplayNameFromServerId,
                            importAvatarFromServerId = importAvatarFromServerId,
                            profileImport = profileImport,
                        ).bind()
                } else {
                    ProfileMutations(DisplayNameMutation.Keep, AvatarMutation.Keep)
                }
            val newPasswordHash = password?.let { passwordExecutor.hash(it) }

            val updatedWithLinks =
                transactionRunner
                    .withTransaction("auth_update_account") {
                        applyAccountUpdateTransaction(
                            id = id,
                            actingAccountId = actingAccountId,
                            hasCoreChange = hasCoreChange,
                            corePlan = corePlan,
                            profileMutations = profileMutations,
                            newPasswordHash = newPasswordHash,
                        ).bind()
                    }.bind()

            if (hasCoreChange) {
                credentialAuthService.invalidateAccount(id)
            } else {
                credentialAuthService.invalidateAccountCacheOnly(id)
            }
            updatedWithLinks
        }

    suspend fun deleteAccount(
        id: String,
        actingAccountId: String,
    ): Either<MiruError, Unit> =
        either {
            ensure(id != actingAccountId) {
                MiruError.Conflict("Cannot delete your own account")
            }
            transactionRunner
                .withTransaction("auth_delete_account") {
                    val target =
                        accountRepository.findById(id).bind()
                            ?: raise(MiruError.NotFound(resource = "Account", id = id))
                    val isActiveLoginAdmin =
                        target.isLoginAccount() && parseRole(target.role) == MiruRole.ADMIN && !target.disabled
                    if (isActiveLoginAdmin) {
                        val activeAdminCount = accountRepository.countActiveAdmins().bind()
                        ensure(activeAdminCount > 1L) {
                            MiruError.Conflict("Cannot delete the last remaining active admin account")
                        }
                    }
                    val deleted = accountRepository.delete(id).bind()
                    ensure(deleted) {
                        MiruError.NotFound(resource = "Account", id = id)
                    }
                }.bind()
            credentialAuthService.invalidateAccount(id)
        }

    /**
     * Replaces the account's linked media users with an admin's choice and switches the account to
     * [MediaUserLinkMode.MANUAL], so SSO sign-in never relinks it by email afterwards.
     */
    suspend fun setLinkedMediaUsers(
        accountId: String,
        mediaUserIds: Set<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(mediaUserIds).bind()
            val (updated, hadPreviousLinks) =
                transactionRunner
                    .withTransaction("auth_set_linked_media_users") {
                        val account =
                            accountRepository.findById(accountId).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
                        val previousLinks = accountRepository.findLinkedMediaUserIds(accountId).bind()
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = accountId).bind()
                        val now = clock()
                        val manual = MediaUserLinkMode.MANUAL.name
                        replaceLinksOrConflict(accountId, normalizedLinks, now, linkMode = manual).bind()
                        AccountWithLinks(
                            account =
                                accountRepository.findById(accountId).bind()
                                    ?: account.copy(mediaUserLinkMode = manual, updatedAtMs = now),
                            linkedMediaUserIds = normalizedLinks,
                            linkedMediaUserSources = normalizedLinks.associateWith { MediaUserLinkSource.ADMIN_MANUAL },
                        ) to previousLinks.isNotEmpty()
                    }.bind()
            credentialAuthService.invalidateAccount(accountId)
            if (!hadPreviousLinks) {
                accountProfileService.autoImportAvatarBestEffort(updated, profileImport)
            } else {
                updated
            }
        }

    /**
     * Sets how the account's linked media users are maintained. [MediaUserLinkMode.AUTO] applies only to SSO
     * accounts and relinks the account right away from the email its last sign-in recorded.
     */
    suspend fun setMediaUserLinkMode(
        accountId: String,
        mode: MediaUserLinkMode,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val account =
                accountRepository.findById(accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            ensure(mode == MediaUserLinkMode.MANUAL || account.authProvider.equals(PROVIDER_OIDC, ignoreCase = true)) {
                MiruError.Conflict("Automatic media user linking by email is only available for SSO accounts")
            }
            val hadPreviousLinks = accountRepository.findLinkedMediaUserIds(accountId).bind().isNotEmpty()
            val updated =
                accountRepository.updateMediaUserLinkMode(accountId, mode.name, clock()).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            credentialAuthService.invalidateAccount(accountId)
            val links =
                if (mode == MediaUserLinkMode.AUTO && emailLinker != null) {
                    emailLinker.relink(updated).bind()
                } else {
                    accountRepository.findLinkedMediaUserIds(accountId).bind()
                }
            val linkSources =
                accountRepository
                    .findLinkedMediaUserLinks(accountId)
                    .bind()
                    .associate { it.mediaUserId to it.linkSource }
            val reloaded = accountRepository.findById(accountId).bind() ?: updated
            val result =
                AccountWithLinks(
                    account = reloaded,
                    linkedMediaUserIds = links,
                    linkedMediaUserSources = linkSources,
                )
            if (mode == MediaUserLinkMode.AUTO && !hadPreviousLinks) {
                accountProfileService.autoImportAvatarBestEffort(result, profileImport)
            } else {
                result
            }
        }

    private suspend fun executeUnclaimedProfileMerge(
        sourceId: String,
        targetAccountId: String,
        replaceConflictingServerLinks: Boolean,
    ): Either<MiruError, Pair<AccountWithLinks, Boolean>> =
        either {
            val source =
                accountRepository.findById(sourceId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = sourceId))
            ensure(source.isUnclaimed()) {
                MiruError.Conflict("Only unclaimed profiles can be merged")
            }
            val target =
                accountRepository.findById(targetAccountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = targetAccountId))
            ensure(!target.isUnclaimed()) {
                MiruError.Conflict("Target account must be a real Miru account, not an unclaimed profile")
            }

            val sourceLinks = accountRepository.findLinkedMediaUserIds(source.id).bind()
            val targetLinks = accountRepository.findLinkedMediaUserIds(target.id).bind()
            val mergedLinks =
                computeMergedMediaUserLinks(
                    sourceLinks = sourceLinks,
                    targetLinks = targetLinks,
                    replaceConflictingServerLinks = replaceConflictingServerLinks,
                ).bind()

            val carriedDisplayName =
                if (target.displayName.isNullOrBlank() && !source.displayName.isNullOrBlank()) {
                    DisplayNameMutation.Set(source.displayName)
                } else {
                    DisplayNameMutation.Keep
                }
            val sourceAvatar =
                if (!target.hasCustomAvatar && source.hasCustomAvatar) {
                    accountRepository.findAvatarById(source.id).bind()
                } else {
                    null
                }
            val now = clock()
            val carriedAvatar =
                if (sourceAvatar != null) {
                    AvatarMutation.Set(
                        bytes = sourceAvatar.bytes,
                        contentType = sourceAvatar.contentType,
                        sourceServerId = sourceAvatar.sourceServerId,
                        avatarUpdatedAtMs = now,
                    )
                } else {
                    AvatarMutation.Keep
                }

            if (sourceLinks.isNotEmpty()) {
                accountRepository.replaceLinkedMediaUserIds(source.id, emptySet(), now).bind()
            }
            replaceLinksOrConflict(
                accountId = target.id,
                mediaUserIds = mergedLinks,
                createdAtMs = now,
                linkMode = MediaUserLinkMode.MANUAL.name,
            ).bind()
            if (carriedDisplayName != DisplayNameMutation.Keep || carriedAvatar != AvatarMutation.Keep) {
                accountRepository
                    .updateProfile(
                        id = target.id,
                        displayName = carriedDisplayName,
                        avatar = carriedAvatar,
                        updatedAtMs = now,
                    ).map {}
                    .bind()
            }
            accountRepository.delete(source.id).map {}.bind()

            val updatedTarget = accountRepository.findById(target.id).bind() ?: target
            AccountWithLinks(
                account = updatedTarget,
                linkedMediaUserIds = mergedLinks,
                linkedMediaUserSources = mergedLinks.associateWith { MediaUserLinkSource.ADMIN_MANUAL },
            ) to targetLinks.isNotEmpty()
        }

    private suspend fun applyAccountUpdateTransaction(
        id: String,
        actingAccountId: String,
        hasCoreChange: Boolean,
        corePlan: AccountCorePlan,
        profileMutations: ProfileMutations,
        newPasswordHash: String?,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val target =
                accountRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
            val resolvedCore = resolveAccountCoreUpdate(id, actingAccountId, target, corePlan).bind()

            val now = clock()
            var latest = target
            if (hasCoreChange) {
                latest =
                    accountRepository
                        .updateAccount(
                            id = id,
                            role = resolvedCore.nextRole.name,
                            disabled = resolvedCore.nextDisabled,
                            passwordHash = newPasswordHash,
                            roleMode = resolvedCore.nextRoleMode?.name,
                            selfLinkLocked = resolvedCore.nextSelfLinkLocked,
                            updatedAtMs = now,
                        ).bind()
                        ?: raise(MiruError.NotFound(resource = "Account", id = id))
            }
            val hasProfileMutation =
                profileMutations.displayName != DisplayNameMutation.Keep ||
                    profileMutations.avatar != AvatarMutation.Keep
            if (hasProfileMutation) {
                latest =
                    accountRepository
                        .updateProfile(
                            id = id,
                            displayName = profileMutations.displayName,
                            avatar = profileMutations.avatar,
                            updatedAtMs = now,
                        ).bind()
                        ?: raise(MiruError.NotFound(resource = "Account", id = id))
            }

            val revokesSessions = resolvedCore.nextDisabled || resolvedCore.roleDowngraded || newPasswordHash != null
            if (hasCoreChange && revokesSessions) {
                sessionRepository.deleteByAccountId(id).map {}.bind()
                webPushRepository?.deleteSubscriptionsForAccount(id)?.map {}?.bind()
            }

            val linkRecords = accountRepository.findLinkedMediaUserLinks(id).bind()
            AccountWithLinks(
                account = latest,
                linkedMediaUserIds = linkRecords.mapTo(LinkedHashSet()) { it.mediaUserId },
                linkedMediaUserSources = linkRecords.associate { it.mediaUserId to it.linkSource },
            )
        }

    private suspend fun nextSyntheticUnclaimedUsername(accountId: String): Either<MiruError, String> =
        either {
            val sanitized =
                accountId
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                    .take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH)
                    .ifEmpty { UUID.randomUUID().toString().replace("-", "").take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH) }
            val candidate = "$UNCLAIMED_USERNAME_PREFIX$sanitized"
            val existing = accountRepository.findByNormalizedUsername(candidate).bind()
            if (existing == null) {
                candidate
            } else {
                "$UNCLAIMED_USERNAME_PREFIX" +
                    UUID.randomUUID().toString().replace("-", "").take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH)
            }
        }

    private suspend fun computeMergedMediaUserLinks(
        sourceLinks: Set<String>,
        targetLinks: Set<String>,
        replaceConflictingServerLinks: Boolean,
    ): Either<MiruError, Set<String>> =
        either {
            val allIds = sourceLinks + targetLinks
            if (allIds.isEmpty()) return@either emptySet()
            val usersById = userRepository.findByIds(allIds).bind().associateBy { it.id }
            val sourceServerIds = sourceLinks.mapNotNull { usersById[it]?.serverId }.toSet()
            val conflictingTargetLinks =
                targetLinks.filter { targetLinkId ->
                    val serverId = usersById[targetLinkId]?.serverId
                    serverId != null && serverId in sourceServerIds && targetLinkId !in sourceLinks
                }
            if (conflictingTargetLinks.isNotEmpty() && !replaceConflictingServerLinks) {
                val conflictingServers =
                    conflictingTargetLinks
                        .mapNotNull { usersById[it]?.serverId }
                        .distinct()
                        .sorted()
                raise(
                    MiruError.Conflict(
                        "Target account already has linked media user(s) on server(s): " +
                            "${conflictingServers.joinToString(", ")}. " +
                            "Set replaceConflictingServerLinks=true to replace them.",
                    ),
                )
            }
            val retainedTargetLinks = targetLinks - conflictingTargetLinks.toSet()
            retainedTargetLinks + sourceLinks
        }

    private fun validateAccountCorePlan(
        role: String?,
        roleMode: RoleMode?,
        disabled: Boolean?,
        password: String?,
        selfLinkLocked: Boolean?,
    ): Either<MiruError.ValidationError, AccountCorePlan> =
        either {
            val errors = linkedMapOf<String, String>()
            val parsedRole =
                role?.let { raw ->
                    parseExplicitRole(raw).also { parsed ->
                        if (parsed == null) {
                            errors["role"] = "must be 'ADMIN' or 'USER'"
                        }
                    }
                }
            if (role != null && roleMode == RoleMode.AUTO) {
                errors["roleMode"] = "cannot be 'AUTO' when a role is given"
            }
            if (password != null) {
                PasswordPolicy.validationError(password)?.let { message ->
                    errors["password"] = message
                }
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid account update request", fieldErrors = errors)
            }
            AccountCorePlan(
                parsedRole = parsedRole,
                roleMode = roleMode,
                disabled = disabled,
                password = password,
                selfLinkLocked = selfLinkLocked,
            )
        }

    private suspend fun resolveAccountCoreUpdate(
        id: String,
        actingAccountId: String,
        target: AuthAccountRecord,
        plan: AccountCorePlan,
    ): Either<MiruError, ResolvedAccountCoreUpdate> =
        either {
            val hasCoreMutation =
                plan.parsedRole != null ||
                    plan.roleMode != null ||
                    plan.disabled != null ||
                    plan.password != null ||
                    plan.selfLinkLocked != null
            if (target.isUnclaimed()) {
                ensure(!hasCoreMutation) {
                    MiruError.Conflict(
                        "Unclaimed profiles cannot change role, enabled status, self-linking lock, or password; activate the profile first",
                    )
                }
                return@either ResolvedAccountCoreUpdate(
                    nextRole = MiruRole.USER,
                    nextRoleMode = null,
                    nextDisabled = true,
                    nextSelfLinkLocked = null,
                    roleDowngraded = false,
                )
            }
            if (target.isNoAuth()) {
                ensure(!hasCoreMutation) {
                    MiruError.Conflict(
                        "The no-auth admin account cannot change role, enabled status, self-linking lock, or password",
                    )
                }
                return@either ResolvedAccountCoreUpdate(
                    nextRole = MiruRole.ADMIN,
                    nextRoleMode = null,
                    nextDisabled = false,
                    nextSelfLinkLocked = null,
                    roleDowngraded = false,
                )
            }

            if (plan.password != null) {
                ensure(target.authProvider.equals("LOCAL", ignoreCase = true)) {
                    MiruError.Conflict("Password reset is only supported for local accounts")
                }
            }
            ensure(plan.roleMode != RoleMode.AUTO || target.authProvider.equals(PROVIDER_OIDC, ignoreCase = true)) {
                MiruError.Conflict("Only SSO accounts can take their role from groups")
            }

            val currentRole = parseRole(target.role)
            val nextRole = plan.parsedRole ?: currentRole
            val nextRoleMode = plan.roleMode ?: RoleMode.MANUAL.takeIf { plan.parsedRole != null }
            val handsRoleToGroups = nextRoleMode == RoleMode.AUTO && RoleMode.fromStored(target.roleMode) != RoleMode.AUTO
            val nextDisabled = plan.disabled ?: target.disabled

            if (id == actingAccountId) {
                ensure(nextRole == MiruRole.ADMIN) {
                    MiruError.Conflict("Cannot demote your own account")
                }
                ensure(!handsRoleToGroups) {
                    MiruError.Conflict("Cannot hand the role of your own account to its groups")
                }
                ensure(!nextDisabled) {
                    MiruError.Conflict("Cannot disable your own account")
                }
            }

            val isTargetActiveAdmin = currentRole == MiruRole.ADMIN && !target.disabled
            val losesAdmin = nextRole != MiruRole.ADMIN || nextDisabled || handsRoleToGroups
            if (isTargetActiveAdmin && losesAdmin) {
                val activeAdmins = accountRepository.countActiveAdmins().bind()
                ensure(activeAdmins > 1L) {
                    MiruError.Conflict("Cannot demote or disable the last active admin account")
                }
            }

            ResolvedAccountCoreUpdate(
                nextRole = nextRole,
                nextRoleMode = nextRoleMode,
                nextDisabled = nextDisabled,
                nextSelfLinkLocked = plan.selfLinkLocked,
                roleDowngraded = currentRole == MiruRole.ADMIN && nextRole != MiruRole.ADMIN,
            )
        }

    private suspend fun validateMediaUserLinks(
        mediaUserIds: Set<String>,
        excludingAccountId: String?,
    ): Either<MiruError, Unit> =
        either {
            if (mediaUserIds.isEmpty()) return@either
            val usersById = userRepository.findByIds(mediaUserIds).bind().associateBy { it.id }
            val users =
                mediaUserIds.map { mediaUserId ->
                    usersById[mediaUserId]
                        ?: raise(MiruError.NotFound(resource = "MediaUser", id = mediaUserId))
                }
            for (serverId in users.map { it.serverId }.distinct()) {
                ensure(supportsUserIdentityProvider(serverId)) {
                    val offending =
                        users
                            .filter { it.serverId == serverId }
                            .sortedBy { it.username }
                            .joinToString(", ") { "'${it.username}'" }
                    MiruError.ValidationError(
                        message = "Cannot link media users from a server that does not support user identity",
                        fieldErrors =
                            mapOf(
                                "linkedMediaUserIds" to
                                    "cannot link $offending because their media server does not support individual user identity",
                            ),
                    )
                }
            }
            val anonymousUsers = users.filter { ViewerIdentity.isAnonymousStorageId(it.externalUserId) }
            ensure(anonymousUsers.isEmpty()) {
                val offending = anonymousUsers.sortedBy { it.username }.joinToString(", ") { "'${it.username}'" }
                MiruError.ValidationError(
                    message = "Cannot link anonymous client profiles to a Miru account",
                    fieldErrors =
                        mapOf(
                            "linkedMediaUserIds" to
                                "cannot link $offending because anonymous client profiles do not represent individual users",
                        ),
                )
            }
            val sameServer = users.groupBy { it.serverId }.values.firstOrNull { it.size > 1 }
            ensure(sameServer == null) {
                val names = sameServer.sortedBy { it.username }.joinToString(" and ") { "'${it.username}'" }
                MiruError.ValidationError(
                    message = "A Miru account can be linked to only one media user on each media server",
                    fieldErrors = mapOf("linkedMediaUserIds" to "links $names, who are on the same media server"),
                )
            }
            val ownersByMediaUser = accountRepository.findAccountIdsByMediaUserIds(mediaUserIds).bind()
            val conflictEntry = ownersByMediaUser.entries.firstOrNull { (_, ownerId) -> ownerId != excludingAccountId }
            if (conflictEntry != null) {
                val (conflictingMediaUserId, ownerAccountId) = conflictEntry
                val conflictingUser = users.first { it.id == conflictingMediaUserId }
                val ownerAccount = accountRepository.findById(ownerAccountId).bind()
                val ownerLabel = resolveOwnerLabel(ownerAccount, ownerAccountId)
                raise(
                    MiruError.Conflict(
                        "Media user '${conflictingUser.username}' is already linked to account '$ownerLabel'",
                    ),
                )
            }
        }

    private fun resolveOwnerLabel(
        ownerAccount: AuthAccountRecord?,
        fallbackId: String,
    ): String =
        ownerAccount?.let {
            when {
                it.isUnclaimed() -> it.displayName?.takeIf { n -> n.isNotBlank() } ?: "Unclaimed profile"
                it.isNoAuth() -> it.displayName?.takeIf { n -> n.isNotBlank() } ?: "Admin"
                else -> it.username
            }
        } ?: fallbackId

    private suspend fun replaceLinksOrConflict(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String? = null,
    ): Either<MiruError, Unit> =
        accountRepository.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode).mapLeft { err ->
            if (isUniqueConstraintError(err)) {
                MiruError.Conflict("One or more media users are already linked to another account")
            } else {
                err
            }
        }

    private data class AccountCorePlan(
        val parsedRole: MiruRole?,
        val roleMode: RoleMode?,
        val disabled: Boolean?,
        val password: String?,
        val selfLinkLocked: Boolean? = null,
    )

    private data class ResolvedAccountCoreUpdate(
        val nextRole: MiruRole,
        val nextRoleMode: RoleMode?,
        val nextDisabled: Boolean,
        val nextSelfLinkLocked: Boolean? = null,
        val roleDowngraded: Boolean,
    )
}
