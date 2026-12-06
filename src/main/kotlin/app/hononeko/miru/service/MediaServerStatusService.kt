package app.hononeko.miru.service

import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.AdminServerStatusDto
import app.hononeko.miru.http.AdminServersResponse
import app.hononeko.miru.http.MediaServerSummaryDto
import app.hononeko.miru.http.MediaServersResponse
import app.hononeko.miru.http.ServerDataSummaryDto
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either

/**
 * Projects public and admin media server status DTOs from [MediaServerRegistry] runtimes and
 * persisted [MediaServerRecord]s, keeping HTTP/auth DTO projection out of the `adapter/` layer.
 */
class MediaServerStatusService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository? = null,
) {
    suspend fun listPublicServersFor(principal: MiruPrincipal): Either<MiruError, MediaServersResponse> {
        if (principal.isAdmin()) {
            return Either.Right(listPublicServers())
        }
        if (principal.linkedMediaUserIds.isEmpty()) {
            return Either.Right(MediaServersResponse(servers = emptyList()))
        }
        val repo = userRepository ?: return Either.Right(MediaServersResponse(servers = emptyList()))
        return either {
            val linkedUsers = repo.findByIds(principal.linkedMediaUserIds).bind()
            val allowedServerIds = linkedUsers.map { it.serverId }.toSet()
            if (allowedServerIds.isEmpty()) {
                MediaServersResponse(servers = emptyList())
            } else {
                listPublicServers(allowedServerIds = allowedServerIds)
            }
        }
    }

    suspend fun listPublicServers(allowedServerIds: Set<String>? = null): MediaServersResponse {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val matchedIds = linkedSetOf<String>()
        val summaries = mutableListOf<MediaServerSummaryDto>()

        for (runtime in mediaServerRegistry.runtimes) {
            val matchedRecord =
                mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                    ?: runtime.cachedServerIdOrNull()?.let { id -> dbServers.firstOrNull { it.id == id } }
            val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
            if (!runtime.isConfigured() && resolvedId == null) {
                continue
            }
            if (allowedServerIds != null && (resolvedId == null || resolvedId !in allowedServerIds)) {
                continue
            }
            if (resolvedId != null) {
                matchedIds += resolvedId
            }
            val configured = runtime.isConfigured()
            val reachable =
                if (configured) {
                    runtime.lastReconcileHealth()?.reachable
                        ?: (runtime.connectionState() == ConnectionState.Connected)
                } else {
                    false
                }
            summaries +=
                MediaServerSummaryDto(
                    id = resolvedId ?: runtime.serverType,
                    slug = matchedRecord?.slug?.takeIf { it.isNotBlank() },
                    name = matchedRecord?.name ?: runtime.displayName,
                    serverType = runtime.serverType,
                    configured = configured,
                    reachable = reachable,
                    websocketEnabled = if (configured) runtime.websocketEnabled() else false,
                    websocketState = if (configured) runtime.connectionState().toStatusLabel() else "DISCONNECTED",
                    externalUrl = matchedRecord?.externalUrl,
                )
        }

        for (record in dbServers) {
            if (record.id !in matchedIds && (allowedServerIds == null || record.id in allowedServerIds)) {
                summaries +=
                    MediaServerSummaryDto(
                        id = record.id,
                        slug = record.slug.takeIf { it.isNotBlank() },
                        name = record.name,
                        serverType = record.serverType.lowercase(),
                        configured = false,
                        reachable = false,
                        websocketEnabled = false,
                        websocketState = "DISCONNECTED",
                        externalUrl = record.externalUrl,
                    )
            }
        }

        return MediaServersResponse(servers = summaries)
    }

    suspend fun listAdminServers(): AdminServersResponse {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val dataCounts = mediaServerRepository.countAllServerData().getOrNull().orEmpty()
        val matchedIds = linkedSetOf<String>()
        val items = mutableListOf<AdminServerStatusDto>()

        for (runtime in mediaServerRegistry.runtimes) {
            val matchedRecord =
                mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                    ?: runtime.cachedServerIdOrNull()?.let { id -> dbServers.firstOrNull { it.id == id } }
            val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
            if (resolvedId != null) {
                matchedIds += resolvedId
            }
            items += buildRuntimeAdminStatus(runtime, matchedRecord, resolvedId, dataCounts)
        }

        for (record in dbServers) {
            if (record.id !in matchedIds) {
                items += buildUnmatchedAdminStatus(record, dataCounts)
            }
        }

        return AdminServersResponse(servers = items)
    }

    suspend fun adminServerStatus(serverId: String): AdminServerStatusDto? {
        val dbServers = mediaServerRepository.findAll().getOrNull().orEmpty()
        val record = dbServers.firstOrNull { it.id == serverId } ?: return null
        val counts = mediaServerRepository.countServerData(serverId).getOrNull() ?: ServerDataCounts()
        val dataCounts = mapOf(serverId to counts)
        val matchedRuntime =
            mediaServerRegistry.runtimes.firstOrNull { runtime ->
                val matchedRecord = mediaServerRegistry.matchRecordForRuntime(runtime, dbServers)
                val resolvedId = runtime.cachedServerIdOrNull() ?: matchedRecord?.id
                resolvedId == serverId
            }
        return if (matchedRuntime != null) {
            buildRuntimeAdminStatus(matchedRuntime, record, serverId, dataCounts)
        } else {
            buildUnmatchedAdminStatus(record, dataCounts)
        }
    }

    private suspend fun buildRuntimeAdminStatus(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
        resolvedId: String?,
        dataCounts: Map<String, ServerDataCounts>,
    ): AdminServerStatusDto {
        val configured = runtime.isConfigured()
        val credentialSource = resolveCredentialSource(runtime, matchedRecord)
        val baseUrl = runtime.currentBaseUrl() ?: matchedRecord?.baseUrl
        val machineId = runtime.currentMachineId() ?: matchedRecord?.machineId
        val healthResult = if (configured) runtime.adapter.checkHealth() else null
        if (healthResult != null) {
            runtime.recordHealthCheck(healthResult)
        }
        val lastHealth = runtime.lastReconcileHealth()

        val reachable = healthResult?.isRight() ?: false
        val statusMessage =
            when {
                !configured -> unconfiguredStatusMessage(runtime.displayName, matchedRecord)
                healthResult is Either.Left -> healthResult.value.message
                lastHealth != null && !lastHealth.reachable -> lastHealth.errorMessage
                else -> null
            }
        val serverName =
            matchedRecord?.name?.takeIf { it.isNotBlank() }
                ?: healthResult?.getOrNull()?.friendlyName?.takeIf { it.isNotBlank() }
                ?: runtime.displayName

        val envManaged =
            (matchedRecord != null && mediaServerRegistry.isEnvManaged(matchedRecord)) ||
                credentialSource == CredentialSource.ENV_OVERRIDE
        val hasStoredToken = matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank()
        val canDisconnect = matchedRecord != null && !envManaged && (configured || hasStoredToken)
        val canRemove = matchedRecord != null && !envManaged && !configured && !hasStoredToken

        return AdminServerStatusDto(
            id = resolvedId,
            slug = matchedRecord?.slug?.takeIf { it.isNotBlank() },
            name = serverName,
            serverType = runtime.serverType,
            configured = configured,
            credentialSource = credentialSource,
            machineId = machineId,
            baseUrl = baseUrl,
            externalUrl = matchedRecord?.externalUrl,
            reachable = reachable,
            websocketEnabled = if (configured) runtime.websocketEnabled() else false,
            websocketState = if (configured) runtime.connectionState().toStatusLabel() else "DISCONNECTED",
            statusMessage = statusMessage,
            lastCheckedAtMs = lastHealth?.timestampMs,
            canDisconnect = canDisconnect,
            canRemove = canRemove,
            dataSummary = resolvedId?.let { (dataCounts[it] ?: ServerDataCounts()).toSummaryDto() },
        )
    }

    private fun buildUnmatchedAdminStatus(
        record: MediaServerRecord,
        dataCounts: Map<String, ServerDataCounts>,
    ): AdminServerStatusDto {
        val envManaged = mediaServerRegistry.isEnvManaged(record)
        val hasStoredToken = !record.encryptedToken.isNullOrBlank()
        return AdminServerStatusDto(
            id = record.id,
            slug = record.slug.takeIf { it.isNotBlank() },
            name = record.name,
            serverType = record.serverType.lowercase(),
            configured = false,
            credentialSource =
                when {
                    envManaged -> CredentialSource.ENV_OVERRIDE
                    hasStoredToken -> CredentialSource.STORED_ENCRYPTED
                    else -> CredentialSource.NOT_CONFIGURED
                },
            machineId = record.machineId,
            baseUrl = record.baseUrl,
            externalUrl = record.externalUrl,
            reachable = false,
            websocketEnabled = false,
            websocketState = "DISCONNECTED",
            statusMessage = "Historical or unconfigured server record",
            canDisconnect = !envManaged && hasStoredToken,
            canRemove = !envManaged && !hasStoredToken,
            dataSummary = (dataCounts[record.id] ?: ServerDataCounts()).toSummaryDto(),
        )
    }

    private fun ServerDataCounts.toSummaryDto(): ServerDataSummaryDto =
        ServerDataSummaryDto(plays = plays, users = users, libraries = libraries)

    private fun resolveCredentialSource(
        runtime: ManagedMediaServerRuntime,
        matchedRecord: MediaServerRecord?,
    ): CredentialSource =
        when {
            runtime.isEnvConfigured() -> CredentialSource.ENV_OVERRIDE
            runtime.isConfigured() -> runtime.currentCredentialSource()
            matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank() -> CredentialSource.STORED_ENCRYPTED
            else -> runtime.currentCredentialSource()
        }

    private fun unconfiguredStatusMessage(
        displayName: String,
        matchedRecord: MediaServerRecord?,
    ): String =
        when {
            matchedRecord != null && !matchedRecord.encryptedToken.isNullOrBlank() -> "$displayName adapter is not active"
            matchedRecord != null -> "Disconnected — playback history, users, and libraries are kept"
            else -> "No $displayName server configured"
        }

    private fun ConnectionState.toStatusLabel(): String =
        when (this) {
            ConnectionState.Connected -> "CONNECTED"
            is ConnectionState.Connecting -> "CONNECTING"
            is ConnectionState.Backoff -> "BACKOFF"
            ConnectionState.Disconnected -> "DISCONNECTED"
            ConnectionState.Stopped -> "STOPPED"
        }
}
