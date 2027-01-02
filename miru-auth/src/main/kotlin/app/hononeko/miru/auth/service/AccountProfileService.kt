package app.hononeko.miru.auth.service

import app.hononeko.miru.artwork.AvatarImageValidator
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory

internal data class ProfileMutations(
    val displayName: DisplayNameMutation,
    val avatar: AvatarMutation,
)

/**
 * Resolves account viewer profiles and handles display-name/avatar mutations and server profile imports.
 */
class AccountProfileService(
    private val accountRepository: AuthAccountRepository,
    private val userRepository: UserRepository,
    private val credentialAuthService: CredentialAuthService,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = LoggerFactory.getLogger(AccountProfileService::class.java)

    /** The `/auth/me` domain view of [principal]: its own display name and avatar, else those of its linked media users. */
    suspend fun resolvePrincipalProfile(principal: MiruPrincipal): Either<MiruError, ResolvedPrincipalProfile> =
        either {
            val orderedProfiles =
                if (principal.linkedMediaUserIds.isNotEmpty()) {
                    userRepository
                        .findByIds(principal.linkedMediaUserIds)
                        .bind()
                        .sortedWith(ViewerIdentityResolver.stableProfileComparator)
                } else {
                    emptyList()
                }

            val linkSourceByMediaUserId =
                if (principal.linkedMediaUserIds.isNotEmpty()) {
                    accountRepository
                        .findLinkedMediaUserLinks(principal.accountId)
                        .bind()
                        .associate { it.mediaUserId to it.linkSource }
                } else {
                    emptyMap()
                }
            val resolvedDisplayName = ViewerIdentityResolver.resolveDisplayName(principal.displayName, orderedProfiles)
            val avatarUrl = ViewerIdentityResolver.accountAvatarUrl(principal.accountId, principal.avatarUpdatedAtMs)
            val linkedMediaUsers =
                orderedProfiles.map { profile ->
                    LinkedMediaUserSummary(
                        id = profile.id,
                        serverId = profile.serverId,
                        username = profile.username,
                        displayName = profile.shownName,
                        linkSource = linkSourceByMediaUserId[profile.id] ?: MediaUserLinkSource.ADMIN_MANUAL,
                    )
                }

            ResolvedPrincipalProfile(
                principal = principal,
                avatarUrl = avatarUrl,
                resolvedDisplayName = resolvedDisplayName,
                linkedMediaUsers = linkedMediaUsers,
            )
        }

    /** Sets or clears the caller's own display name or avatar; importing from a server is an admin action. */
    suspend fun updateOwnProfile(
        principal: MiruPrincipal,
        command: UpdateOwnProfileCommand,
    ): Either<MiruError, ResolvedPrincipalProfile> =
        either {
            val hasChange = command.displayName != null || command.clearDisplayName || command.clearAvatar
            ensure(hasChange) {
                MiruError.ValidationError(message = "At least one profile field must be provided")
            }

            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val mutations =
                resolveProfileMutations(
                    accountId = account.id,
                    displayName = command.displayName,
                    clearDisplayName = command.clearDisplayName,
                    clearAvatar = command.clearAvatar,
                    importDisplayNameFromServerId = null,
                    importAvatarFromServerId = null,
                ).bind()

            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        displayName = mutations.displayName,
                        avatar = mutations.avatar,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            credentialAuthService.invalidateAccountCacheOnly(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalProfile(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    suspend fun uploadOwnAvatar(
        principal: MiruPrincipal,
        bytes: ByteArray,
        declaredContentType: String? = null,
    ): Either<MiruError, ResolvedPrincipalProfile> =
        either {
            val validated = AvatarImageValidator.validate(bytes, declaredContentType).bind()
            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val now = clock()
            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        avatar =
                            AvatarMutation.Set(
                                bytes = validated.bytes,
                                contentType = validated.contentType,
                                sourceServerId = null,
                                avatarUpdatedAtMs = now,
                            ),
                        updatedAtMs = now,
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            credentialAuthService.invalidateAccountCacheOnly(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalProfile(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    suspend fun deleteOwnAvatar(principal: MiruPrincipal): Either<MiruError, ResolvedPrincipalProfile> =
        either {
            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        avatar = AvatarMutation.Clear,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            credentialAuthService.invalidateAccountCacheOnly(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalProfile(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    /**
     * Copies the display name and/or avatar of the account's linked media user on [serverId] into the
     * account itself, as an admin import does, for automatic imports (see [AccountProfileAutoImporter]).
     */
    suspend fun importProfileFromServer(
        accountId: String,
        serverId: String,
        importDisplayName: Boolean,
        importAvatar: Boolean,
        profileImport: ProfileImportSources,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val mutations =
                resolveProfileMutations(
                    accountId = accountId,
                    displayName = null,
                    clearDisplayName = false,
                    clearAvatar = false,
                    importDisplayNameFromServerId = serverId.takeIf { importDisplayName },
                    importAvatarFromServerId = serverId.takeIf { importAvatar },
                    profileImport = profileImport,
                ).bind()
            val updated =
                accountRepository
                    .updateProfile(
                        id = accountId,
                        displayName = mutations.displayName,
                        avatar = mutations.avatar,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            credentialAuthService.invalidateAccountCacheOnly(accountId)
            val linkRecords = accountRepository.findLinkedMediaUserLinks(accountId).bind()
            AccountWithLinks(
                account = updated,
                linkedMediaUserIds = linkRecords.mapTo(LinkedHashSet()) { it.mediaUserId },
                linkedMediaUserSources = linkRecords.associate { it.mediaUserId to it.linkSource },
            )
        }

    suspend fun uploadAccountAvatar(
        id: String,
        bytes: ByteArray,
        declaredContentType: String? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validated = AvatarImageValidator.validate(bytes, declaredContentType).bind()
            val now = clock()
            val updated =
                accountRepository
                    .updateProfile(
                        id = id,
                        avatar =
                            AvatarMutation.Set(
                                bytes = validated.bytes,
                                contentType = validated.contentType,
                                sourceServerId = null,
                                avatarUpdatedAtMs = now,
                            ),
                        updatedAtMs = now,
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
            credentialAuthService.invalidateAccountCacheOnly(id)
            val linkRecords = accountRepository.findLinkedMediaUserLinks(id).bind()
            AccountWithLinks(
                account = updated,
                linkedMediaUserIds = linkRecords.mapTo(LinkedHashSet()) { it.mediaUserId },
                linkedMediaUserSources = linkRecords.associate { it.mediaUserId to it.linkSource },
            )
        }

    suspend fun deleteAccountAvatar(id: String): Either<MiruError, AccountWithLinks> =
        either {
            val updated =
                accountRepository
                    .updateProfile(
                        id = id,
                        avatar = AvatarMutation.Clear,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
            credentialAuthService.invalidateAccountCacheOnly(id)
            val linkRecords = accountRepository.findLinkedMediaUserLinks(id).bind()
            AccountWithLinks(
                account = updated,
                linkedMediaUserIds = linkRecords.mapTo(LinkedHashSet()) { it.mediaUserId },
                linkedMediaUserSources = linkRecords.associate { it.mediaUserId to it.linkSource },
            )
        }

    /**
     * Best-effort one-time avatar import when an account without an avatar is first linked to media user(s).
     * Never fails the linking call if the upstream media server is unreachable or has no avatar.
     */
    internal suspend fun autoImportAvatarBestEffort(
        accountWithLinks: AccountWithLinks,
        profileImport: ProfileImportSources?,
    ): AccountWithLinks {
        val artworkProxy = profileImport?.artworkProxyService ?: return accountWithLinks
        if (accountWithLinks.account.hasCustomAvatar || accountWithLinks.linkedMediaUserIds.isEmpty()) {
            return accountWithLinks
        }
        val candidate =
            userRepository
                .findByIds(accountWithLinks.linkedMediaUserIds)
                .getOrNull()
                ?.filter { !it.thumbUrl.isNullOrBlank() }
                ?.minWithOrNull(ViewerIdentityResolver.stableProfileComparator)
                ?: return accountWithLinks

        return importProfileFromServer(
            accountId = accountWithLinks.account.id,
            serverId = candidate.serverId,
            importDisplayName = false,
            importAvatar = true,
            profileImport = ProfileImportSources(artworkProxyService = artworkProxy),
        ).fold(
            ifLeft = { err ->
                logger.warn(
                    "Could not auto-import avatar on initial link for account '{}': {}",
                    accountWithLinks.account.id,
                    err.message,
                )
                accountWithLinks
            },
            ifRight = { it },
        )
    }

    internal suspend fun resolveProfileMutations(
        accountId: String,
        displayName: String?,
        clearDisplayName: Boolean,
        clearAvatar: Boolean,
        importDisplayNameFromServerId: String?,
        importAvatarFromServerId: String?,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, ProfileMutations> =
        either {
            val validatedExplicitDisplayName =
                validateProfileMutationFlags(
                    displayName = displayName,
                    clearDisplayName = clearDisplayName,
                    clearAvatar = clearAvatar,
                    importDisplayNameFromServerId = importDisplayNameFromServerId,
                    importAvatarFromServerId = importAvatarFromServerId,
                ).bind()

            // Import what the server has now, not what the last scheduled user sync saw.
            setOfNotNull(importDisplayNameFromServerId, importAvatarFromServerId)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { serverId -> profileImport?.syncServerUsers?.invoke(serverId) }

            val displayNameMutation =
                resolveDisplayNameMutation(
                    accountId = accountId,
                    validatedExplicitDisplayName = validatedExplicitDisplayName,
                    clearDisplayName = clearDisplayName,
                    importDisplayNameFromServerId = importDisplayNameFromServerId,
                ).bind()

            val avatarMutation =
                resolveAvatarMutation(
                    accountId = accountId,
                    clearAvatar = clearAvatar,
                    importAvatarFromServerId = importAvatarFromServerId,
                    profileImport = profileImport,
                ).bind()

            ProfileMutations(displayName = displayNameMutation, avatar = avatarMutation)
        }

    private fun validateProfileMutationFlags(
        displayName: String?,
        clearDisplayName: Boolean,
        clearAvatar: Boolean,
        importDisplayNameFromServerId: String?,
        importAvatarFromServerId: String?,
    ): Either<MiruError.ValidationError, String?> =
        either {
            val errors = linkedMapOf<String, String>()
            val hasNameInput = displayName != null || importDisplayNameFromServerId != null
            if (clearDisplayName && hasNameInput) {
                errors["clearDisplayName"] = "cannot be combined with displayName or importDisplayNameFromServerId"
            }
            if (displayName != null && importDisplayNameFromServerId != null) {
                errors["displayName"] = "cannot be combined with importDisplayNameFromServerId"
            }
            if (clearAvatar && importAvatarFromServerId != null) {
                errors["clearAvatar"] = "cannot be combined with importAvatarFromServerId"
            }
            val shouldValidateExplicit = displayName != null && !clearDisplayName && importDisplayNameFromServerId == null
            val validatedExplicit =
                if (shouldValidateExplicit) {
                    validateExplicitDisplayName(displayName).fold(
                        ifLeft = { err ->
                            errors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                } else {
                    null
                }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid profile update request", fieldErrors = errors)
            }
            validatedExplicit
        }

    private suspend fun resolveDisplayNameMutation(
        accountId: String,
        validatedExplicitDisplayName: String?,
        clearDisplayName: Boolean,
        importDisplayNameFromServerId: String?,
    ): Either<MiruError, DisplayNameMutation> =
        either {
            when {
                clearDisplayName -> DisplayNameMutation.Set(null)
                importDisplayNameFromServerId != null -> {
                    val linkedUser =
                        resolveLinkedUserForServer(
                            accountId = accountId,
                            serverId = importDisplayNameFromServerId,
                            fieldName = "importDisplayNameFromServerId",
                        ).bind()
                    val importedName =
                        sanitizeImportedDisplayName(linkedUser.displayName)
                            ?: sanitizeImportedDisplayName(linkedUser.username)
                            ?: raise(
                                MiruError.ValidationError(
                                    message = "Linked user on server '${linkedUser.serverId}' has no display name or username",
                                    fieldErrors = mapOf("importDisplayNameFromServerId" to "no display name available"),
                                ),
                            )
                    DisplayNameMutation.Set(importedName)
                }
                validatedExplicitDisplayName != null -> DisplayNameMutation.Set(validatedExplicitDisplayName)
                else -> DisplayNameMutation.Keep
            }
        }

    private suspend fun resolveAvatarMutation(
        accountId: String,
        clearAvatar: Boolean,
        importAvatarFromServerId: String?,
        profileImport: ProfileImportSources?,
    ): Either<MiruError, AvatarMutation> =
        either {
            when {
                clearAvatar -> AvatarMutation.Clear
                importAvatarFromServerId != null -> {
                    val linkedUser =
                        resolveLinkedUserForServer(
                            accountId = accountId,
                            serverId = importAvatarFromServerId,
                            fieldName = "importAvatarFromServerId",
                        ).bind()
                    val proxy =
                        profileImport?.artworkProxyService
                            ?: raise(
                                MiruError.UpstreamUnavailable(
                                    provider = "media_server",
                                    message = "Artwork proxy service is not configured for avatar import",
                                ),
                            )
                    val fetched =
                        proxy
                            .fetchMediaUserAvatarFromSource(linkedUser, preferredMaxBytes = AvatarImageValidator.MAX_AVATAR_BYTES)
                            .bind()
                    val validated =
                        AvatarImageValidator
                            .validate(fetched.bytes, maxBytes = AvatarImageValidator.MAX_IMPORTED_AVATAR_BYTES)
                            .bind()
                    AvatarMutation.Set(
                        bytes = validated.bytes,
                        contentType = validated.contentType,
                        sourceServerId = linkedUser.serverId,
                        avatarUpdatedAtMs = clock(),
                    )
                }
                else -> AvatarMutation.Keep
            }
        }

    private suspend fun resolveLinkedUserForServer(
        accountId: String,
        serverId: String,
        fieldName: String,
    ): Either<MiruError, UserRecord> =
        either {
            val trimmedServerId = serverId.trim()
            ensure(trimmedServerId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid server id",
                    fieldErrors = mapOf(fieldName to "must not be blank"),
                )
            }
            val linkedIds = accountRepository.findLinkedMediaUserIds(accountId).bind()
            if (linkedIds.isEmpty()) {
                raise(MiruError.NotFound(resource = "Linked media user on server", id = trimmedServerId))
            }
            val linkedUsers =
                userRepository.findByIds(linkedIds).bind().sortedWith(ViewerIdentityResolver.stableProfileComparator)
            linkedUsers.firstOrNull { it.serverId == trimmedServerId }
                ?: raise(MiruError.NotFound(resource = "Linked media user on server", id = trimmedServerId))
        }
}
