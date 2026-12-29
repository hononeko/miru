package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.backup.BackupDeleteScope
import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupPolicyUpdate
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupS3ConfigUpdate
import app.hononeko.miru.backup.BackupS3TestRequest
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.BackupVerificationResult
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.scheduler.engine.ScheduledJobService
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
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.StandardOpenOption

private const val BACKUPS_LEADER_ONLY_DETAIL =
    "Database backup creation, verification, policy/S3 updates, and deletion are only accepted by the active leader instance."
private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
private const val HEADER_BACKUP_SHA256 = "X-Miru-Backup-Sha256"
private const val BACKUP_S3_TEST_PROBE_SCOPE = "backup-s3-test"
private const val S3_TEST_RATE_LIMIT_MAX_ATTEMPTS = 10

@Suppress("LongMethod")
fun Route.backupRoutes(
    backupService: DatabaseBackupService,
    scheduledJobService: ScheduledJobService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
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

            get("/s3") {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        backupService.getS3Config().bind().toDto()
                    }
                call.respondEither(result)
            }

            get("/{id}/download") {
                val id = call.parameters["id"].orEmpty()
                val location = call.request.queryParameters["location"]
                val handleResult =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        backupService.prepareDownload(id, location = location).bind()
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
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val createdResult =
                                backupService.createBackup(
                                    trigger = BackupTrigger.MANUAL,
                                    note = request.note,
                                )
                            emitBackupCreatedNotification(
                                emitter = userNotificationEmitter,
                                accountId = principal.interactiveAccountIdOrNull(),
                                result = createdResult,
                            )
                            createdResult.bind().toDto()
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

                put("/s3") {
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            val update = call.receiveBackupS3ConfigUpdate().bind()
                            backupService.saveS3Config(update).bind().toDto()
                        }
                    call.respondEither(result)
                }

                delete("/s3") {
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            backupService.deleteS3Config().bind()
                        }
                    result.fold(
                        ifLeft = { error -> call.respondError(error) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }

                post("/s3/test") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            probeRateLimiter
                                .checkAndRecord(
                                    scope = BACKUP_S3_TEST_PROBE_SCOPE,
                                    accountId = principal.accountId,
                                    maxRequestsOverride = S3_TEST_RATE_LIMIT_MAX_ATTEMPTS,
                                ).bind()
                            val draft = call.receiveOptionalBackupS3TestRequest().bind()
                            backupService.testS3Connection(draft).bind().toDto()
                        }
                    call.respondEither(result)
                }

                post("/{id}/verify") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val verifyResult = backupService.verifyBackup(id)
                            emitBackupVerifyNotification(
                                emitter = userNotificationEmitter,
                                accountId = principal.interactiveAccountIdOrNull(),
                                backupId = id,
                                result = verifyResult,
                            )
                            verifyResult.bind().toDto()
                        }
                    call.respondEither(result)
                }

                post("/{id}/upload-s3") {
                    val id = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val uploadResult = backupService.uploadBackupToS3(id)
                            emitBackupS3UploadNotification(
                                emitter = userNotificationEmitter,
                                accountId = principal.interactiveAccountIdOrNull(),
                                backupId = id,
                                result = uploadResult,
                            )
                            uploadResult.bind().toDto()
                        }
                    call.respondEither(result)
                }

                delete("/{id}") {
                    val id = call.parameters["id"].orEmpty()
                    val rawLocation = call.request.queryParameters["location"]
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            val scope =
                                BackupDeleteScope.fromWireOrNull(rawLocation)
                                    ?: raise(
                                        MiruError.ValidationError(
                                            message = "Invalid delete location",
                                            fieldErrors = mapOf("location" to "must be 'local', 's3', or 'all'"),
                                        ),
                                    )
                            backupService.deleteBackup(id, scope = scope).bind()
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

private fun emitBackupCreatedNotification(
    emitter: UserNotificationEmitter,
    accountId: String?,
    result: Either<MiruError, BackupRecord>,
) {
    if (accountId == null) return
    val nowMs = System.currentTimeMillis()
    result.fold(
        ifLeft = { error ->
            if (error !is MiruError.ValidationError && error !is MiruError.Conflict) {
                emitBackupFailureNotification(emitter, accountId, "Backup creation failed", error, "admin:backup:create", nowMs)
            }
        },
        ifRight = { record ->
            emitter.emit(
                UserNotification(
                    targetAccountId = accountId,
                    kind = UserNotificationKind.BACKUP_CREATED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Backup created",
                    detail = "${record.filename} (${formatBinarySize(record.compressedSizeBytes)})",
                    dedupeKey = "admin:backup:create:${record.id}",
                    inlineScope = "admin:backups",
                    actionHref = "/admin#backups",
                    actionLabel = "View backups",
                    createdAtMs = nowMs,
                ),
            )
        },
    )
}

private fun emitBackupVerifyNotification(
    emitter: UserNotificationEmitter,
    accountId: String?,
    backupId: String,
    result: Either<MiruError, BackupVerificationResult>,
) {
    if (accountId == null) return
    val nowMs = System.currentTimeMillis()
    val dedupeKey = "admin:backup:verify:$backupId"
    result.fold(
        ifLeft = { error ->
            if (error !is MiruError.NotFound && error !is MiruError.ValidationError) {
                emitBackupFailureNotification(emitter, accountId, "Backup verification failed", error, dedupeKey, nowMs)
            }
        },
        ifRight = { verification ->
            if (verification.valid) {
                emitter.emit(
                    UserNotification(
                        targetAccountId = accountId,
                        kind = UserNotificationKind.BACKUP_VERIFIED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Backup verified",
                        detail = "${verification.filename} passed integrity check",
                        dedupeKey = dedupeKey,
                        inlineScope = "admin:backups",
                        actionHref = "/admin#backups",
                        actionLabel = "View backups",
                        createdAtMs = nowMs,
                    ),
                )
            } else {
                val reason =
                    if (verification.checksumMatched == false) {
                        "SHA-256 checksum mismatch"
                    } else {
                        verification.quickCheckMessage
                    }
                emitter.emit(
                    UserNotification(
                        targetAccountId = accountId,
                        kind = UserNotificationKind.BACKUP_FAILED,
                        severity = UserNotificationSeverity.ERROR,
                        title = "Backup verification failed",
                        detail = "${verification.filename}: $reason",
                        dedupeKey = dedupeKey,
                        inlineScope = "admin:backups",
                        actionHref = "/admin#backups",
                        actionLabel = "View backups",
                        createdAtMs = nowMs,
                    ),
                )
            }
        },
    )
}

private fun emitBackupS3UploadNotification(
    emitter: UserNotificationEmitter,
    accountId: String?,
    backupId: String,
    result: Either<MiruError, BackupRecord>,
) {
    if (accountId == null) return
    val nowMs = System.currentTimeMillis()
    val dedupeKey = "admin:backup:s3:$backupId"
    result.fold(
        ifLeft = { error ->
            if (error !is MiruError.NotFound && error !is MiruError.ValidationError) {
                emitBackupFailureNotification(emitter, accountId, "Backup S3 upload failed", error, dedupeKey, nowMs)
            }
        },
        ifRight = { uploaded ->
            val encSuffix = if (uploaded.encrypted) " (encrypted)" else ""
            emitter.emit(
                UserNotification(
                    targetAccountId = accountId,
                    kind = UserNotificationKind.BACKUP_S3_UPLOADED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Backup uploaded to S3",
                    detail = "${uploaded.filename}$encSuffix",
                    dedupeKey = dedupeKey,
                    inlineScope = "admin:backups",
                    actionHref = "/admin#backups",
                    actionLabel = "View backups",
                    createdAtMs = nowMs,
                ),
            )
        },
    )
}

@Suppress("LongParameterList")
private fun emitBackupFailureNotification(
    emitter: UserNotificationEmitter,
    accountId: String,
    title: String,
    error: MiruError,
    dedupeKey: String,
    createdAtMs: Long,
) {
    emitter.emit(
        UserNotification(
            targetAccountId = accountId,
            kind = UserNotificationKind.BACKUP_FAILED,
            severity = UserNotificationSeverity.ERROR,
            title = title,
            detail = error.toProblemDetails().detail,
            dedupeKey = dedupeKey,
            inlineScope = "admin:backups",
            actionHref = "/admin#backups",
            actionLabel = "View backups",
            createdAtMs = createdAtMs,
        ),
    )
}

private suspend fun ApplicationCall.streamBackupDownload(handle: BackupDownloadHandle) {
    val disposition =
        ContentDisposition.Attachment
            .withParameter(ContentDisposition.Parameters.FileName, handle.filename)
            .toString()
    response.header(HttpHeaders.ContentDisposition, disposition)
    handle.sizeBytes?.let { response.header(HttpHeaders.ContentLength, it.toString()) }
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    handle.sha256?.takeIf { it.isNotBlank() }?.let { sha ->
        response.header(HttpHeaders.ETag, "\"$sha\"")
        response.header(HEADER_BACKUP_SHA256, sha)
    }
    val contentType =
        if (handle.encrypted) ContentType.Application.OctetStream else ContentType.Application.GZip
    when (handle) {
        is BackupDownloadHandle.LocalFile -> {
            respondOutputStream(contentType = contentType, status = HttpStatusCode.OK) {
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

        is BackupDownloadHandle.RemoteStream -> {
            handle.downloadStream.use { remote ->
                respondOutputStream(contentType = contentType, status = HttpStatusCode.OK) {
                    val out = this
                    withContext(Dispatchers.IO) {
                        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                        val input = remote.stream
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
        if (!rawBody.startsWith('{')) {
            raise(MiruError.ValidationError("Request body must be a JSON object"))
        }
        val dto =
            Either
                .catch { MiruJson.decodeFromString(UpdateBackupPolicyRequest.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError("Invalid backup policy payload: ${ex.message ?: "malformed JSON"}")
                }.bind()
        val retentionCount = dto.retentionCount.toOptionalPolicyInt("retentionCount").bind()
        val retentionDays = dto.retentionDays.toOptionalPolicyInt("retentionDays").bind()
        BackupPolicyUpdate(
            enabled = dto.enabled,
            cronExpression = dto.cronExpression,
            runOnStartup = dto.runOnStartup,
            updateRetentionCount = dto.retentionCount !is PatchField.Absent,
            retentionCount = retentionCount,
            updateRetentionDays = dto.retentionDays !is PatchField.Absent,
            retentionDays = retentionDays,
        )
    }

private fun PatchField<Int?>.toOptionalPolicyInt(field: String): Either<MiruError.ValidationError, Int?> =
    when (this) {
        PatchField.Absent -> Either.Right(null)
        is PatchField.Present -> Either.Right(value)
        is PatchField.Invalid ->
            Either.Left(
                MiruError.ValidationError(
                    message = "Invalid backup policy payload",
                    fieldErrors = mapOf(field to reason),
                ),
            )
    }

private suspend fun ApplicationCall.receiveBackupS3ConfigUpdate(): Either<MiruError.ValidationError, BackupS3ConfigUpdate> =
    either {
        val rawBody = receiveText().trim()
        val dto =
            Either
                .catch { MiruJson.decodeFromString(UpsertBackupS3ConfigRequest.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError("Invalid S3 configuration payload: ${ex.message ?: "malformed JSON"}")
                }.bind()
        val storageMode =
            BackupS3StorageMode.fromWireOrNull(dto.storageMode)
                ?: raise(
                    MiruError.ValidationError(
                        message = "Invalid storageMode",
                        fieldErrors = mapOf("storageMode" to "must be 'mirror' or 'upload_only'"),
                    ),
                )
        BackupS3ConfigUpdate(
            enabled = dto.enabled,
            endpoint = dto.endpoint,
            region = dto.region,
            bucket = dto.bucket,
            prefix = dto.prefix,
            accessKeyId = dto.accessKeyId,
            secretAccessKey = dto.secretAccessKey,
            forcePathStyle = dto.forcePathStyle,
            storageMode = storageMode,
            clientEncryption = dto.clientEncryption,
            retentionCount = dto.retentionCount,
            retentionDays = dto.retentionDays,
        )
    }

private suspend fun ApplicationCall.receiveOptionalBackupS3TestRequest(): Either<MiruError.ValidationError, BackupS3TestRequest?> =
    either {
        val rawBody = receiveText().trim()
        if (rawBody.isEmpty()) {
            return@either null
        }
        val dto =
            Either
                .catch { MiruJson.decodeFromString(TestBackupS3Request.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError("Invalid S3 test payload: ${ex.message ?: "malformed JSON"}")
                }.bind()
        BackupS3TestRequest(
            endpoint = dto.endpoint,
            region = dto.region,
            bucket = dto.bucket,
            prefix = dto.prefix,
            accessKeyId = dto.accessKeyId,
            secretAccessKey = dto.secretAccessKey,
            forcePathStyle = dto.forcePathStyle,
        )
    }
