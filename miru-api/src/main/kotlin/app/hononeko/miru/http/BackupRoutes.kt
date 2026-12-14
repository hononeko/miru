package app.hononeko.miru.http

import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupPolicyUpdate
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.service.DatabaseBackupService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.StandardOpenOption

private const val BACKUPS_LEADER_ONLY_DETAIL =
    "Database backup creation, verification, policy updates, and deletion are only accepted by the active leader instance."
private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
private const val HEADER_BACKUP_SHA256 = "X-Miru-Backup-Sha256"

fun Route.backupRoutes(
    backupService: DatabaseBackupService,
    scheduledJobService: ScheduledJobService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/backups") {
            get {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val scheduleView =
                            scheduledJobService
                                ?.listJobs()
                                ?.bind()
                                ?.firstOrNull { it.id == DatabaseBackupService.DATABASE_BACKUP_JOB_ID }
                        backupService.getOverview(scheduleView = scheduleView).bind().toDto()
                    }
                call.respondEither(result)
            }

            get("/{id}/download") {
                val id = call.parameters["id"].orEmpty()
                val handleResult =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        backupService.prepareDownload(id).bind()
                    }
                handleResult.fold(
                    ifLeft = { error -> call.respondError(error) },
                    ifRight = { handle -> call.streamBackupDownload(handle) },
                )
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = BACKUPS_LEADER_ONLY_DETAIL,
            ) {
                post {
                    val request = call.receiveOptionalCreateBackupRequest()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService
                                .createBackup(
                                    trigger = BackupTrigger.MANUAL,
                                    note = request.note,
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result, successStatus = HttpStatusCode.Created)
                }

                patch("/policy") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val update = call.receiveBackupPolicyUpdate().bind()
                            backupService
                                .updatePolicy(
                                    update = update,
                                    scheduledJobService = scheduledJobService,
                                    actor = principal.username,
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result)
                }

                post("/{id}/verify") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService.verifyBackup(id).bind().toDto()
                        }
                    call.respondEither(result)
                }

                delete("/{id}") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService.deleteBackup(id).bind()
                        }
                    result.fold(
                        ifLeft = { error -> call.respondError(error) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }
            }
        }
    }
}

private suspend fun ApplicationCall.streamBackupDownload(handle: BackupDownloadHandle) {
    val disposition =
        ContentDisposition.Attachment
            .withParameter(ContentDisposition.Parameters.FileName, handle.filename)
            .toString()
    response.header(HttpHeaders.ContentDisposition, disposition)
    response.header(HttpHeaders.ContentLength, handle.sizeBytes.toString())
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    handle.sha256?.takeIf { it.isNotBlank() }?.let { sha ->
        response.header(HttpHeaders.ETag, "\"$sha\"")
        response.header(HEADER_BACKUP_SHA256, sha)
    }
    respondOutputStream(
        contentType = ContentType.Application.GZip,
        status = HttpStatusCode.OK,
    ) {
        val out = this
        withContext(Dispatchers.IO) {
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            Files.newInputStream(handle.path, StandardOpenOption.READ).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        }
    }
}

private suspend fun ApplicationCall.receiveOptionalCreateBackupRequest(): CreateBackupRequest {
    val contentLength = request.contentLength()
    val hasContentType = request.contentType() != ContentType.Any
    if ((contentLength == null || contentLength == 0L) && !hasContentType) {
        return CreateBackupRequest()
    }
    if (contentLength == 0L) {
        return CreateBackupRequest()
    }
    return receive<CreateBackupRequest>()
}

private suspend fun ApplicationCall.receiveBackupPolicyUpdate(): Either<MiruError.ValidationError, BackupPolicyUpdate> =
    either {
        val rawBody = receiveText().trim()
        if (rawBody.isEmpty()) {
            return@either BackupPolicyUpdate()
        }
        val parsedElement =
            Either
                .catch { MiruJson.parseToJsonElement(rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError("Invalid backup policy payload: ${ex.message ?: "malformed JSON"}")
                }.bind()
        val jsonObj =
            (parsedElement as? JsonObject)
                ?: raise(MiruError.ValidationError("Request body must be a JSON object"))
        val dto =
            Either
                .catch { MiruJson.decodeFromString(UpdateBackupPolicyRequest.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError("Invalid backup policy payload: ${ex.message ?: "malformed JSON"}")
                }.bind()
        BackupPolicyUpdate(
            enabled = dto.enabled,
            cronExpression = dto.cronExpression,
            runOnStartup = dto.runOnStartup,
            updateRetentionCount = "retentionCount" in jsonObj,
            retentionCount = dto.retentionCount,
            updateRetentionDays = "retentionDays" in jsonObj,
            retentionDays = dto.retentionDays,
        )
    }
