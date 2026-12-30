package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadRequest
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_TIMEZONE
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.PLAYBACK_REPORTING_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.PlaybackReportingDirectImporter
import app.hononeko.miru.importer.port.PlaybackReportingImportJobPort
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import app.hononeko.miru.importer.port.RunPlaybackReportingImportRequest
import app.hononeko.miru.importer.port.playbackReportingUploadTooLarge
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val PLAYBACK_REPORTING_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L
private const val PLAYBACK_REPORTING_STREAM_BUFFER_SIZE = 16 * 1024
private const val MAX_PLAYBACK_REPORTING_MULTIPART_PARTS = 16

private data class DirectUploadConfig(
    val importerService: PlaybackReportingDirectImporter,
    val watchedThresholdPercent: Int,
    val maxUploadBytes: Long,
    val importCoordinator: ImportOperationCoordinator,
    val tempDir: Path?,
)

private data class DirectImportQueryParams(
    val dryRun: Boolean?,
    val upgradeSparsePlays: Boolean?,
    val deduplicateExistingPlays: Boolean?,
    val serverId: String?,
    val sourceTimezone: String?,
)

private data class ParsedPlaybackReportingMultipart(
    val file: Path,
    val formDryRun: Boolean?,
    val formServerId: String?,
    val formTimezone: String?,
    val formUpgradeSparsePlays: Boolean?,
    val formDeduplicateExistingPlays: Boolean?,
)

private class MultipartUploadAccumulator {
    var tempFile: Path? = null
    var bytesWritten: Long = 0L
    var hasFilePart: Boolean = false
    var formDryRun: Boolean? = null
    var formServerId: String? = null
    var formTimezone: String? = null
    var formUpgradeSparsePlays: Boolean? = null
    var formDeduplicateExistingPlays: Boolean? = null
    var uploadError: MiruError? = null
    var partCount: Int = 0

    fun assignBoolean(
        name: String,
        raw: String,
        setter: (Boolean) -> Unit,
    ) {
        parseBooleanValue(name, raw, message = "Invalid parameter '$name'").fold(
            ifLeft = { uploadError = it },
            ifRight = setter,
        )
    }
}

internal fun Route.playbackReportingDirectUploadRoute(
    importerService: PlaybackReportingDirectImporter,
    watchedThresholdPercent: Int,
    maxUploadBytes: Long,
    importCoordinator: ImportOperationCoordinator,
    leadershipState: LeadershipState,
    tempDir: Path?,
) {
    val config =
        DirectUploadConfig(
            importerService = importerService,
            watchedThresholdPercent = watchedThresholdPercent,
            maxUploadBytes = maxUploadBytes,
            importCoordinator = importCoordinator,
            tempDir = tempDir,
        )
    leaderOnly(
        leadershipState = leadershipState,
        detail =
            "Playback Reporting imports are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
    ) {
        routeBodyLimit(
            maxBytes = maxUploadBytes + MULTIPART_OVERHEAD_BYTES,
            onPayloadTooLarge = { call ->
                playbackReportingUploadTooLarge(maxUploadBytes, receivedBytes = call.request.contentLength())
            },
        ) {
            post("/playback-reporting") {
                handleDirectPlaybackReportingUpload(call, config)
            }
        }
    }
}

private suspend fun handleDirectPlaybackReportingUpload(
    call: ApplicationCall,
    config: DirectUploadConfig,
) {
    val queryParams =
        either {
            val params = parseDirectImportQueryParams(call.request.queryParameters).bind()
            validateDirectUploadRequest(call, config.maxUploadBytes).bind()
            params
        }.fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )

    val requestLimit = config.maxUploadBytes + MULTIPART_OVERHEAD_BYTES
    val tempFileRef = AtomicReference<Path?>(null)
    var lease: ImportOperationCoordinator.Lease? = null
    try {
        val upload =
            readPlaybackReportingMultipart(
                multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                maxUploadBytes = config.maxUploadBytes,
            ) {
                createUploadTempFile(config.tempDir, tempFileRef)
            }
        val result =
            either {
                val parsed = upload.bind()
                executeDirectImport(
                    config = config,
                    parsed = parsed,
                    queryParams = queryParams,
                    onLeaseAcquired = { lease = it },
                ).bind()
            }
        call.respondEither(result)
    } finally {
        lease?.release()
        tempFileRef.get()?.let { deleteTempFileQuietly(it) }
    }
}

private fun parseDirectImportQueryParams(query: Parameters): Either<MiruError, DirectImportQueryParams> =
    either {
        DirectImportQueryParams(
            dryRun = parseOptionalBooleanParam(query, "dryRun", message = "Invalid parameter 'dryRun'").bind(),
            upgradeSparsePlays =
                parseOptionalBooleanParam(
                    query,
                    "upgradeSparsePlays",
                    message = "Invalid parameter 'upgradeSparsePlays'",
                ).bind(),
            deduplicateExistingPlays =
                parseOptionalBooleanParam(
                    query,
                    "deduplicateExistingPlays",
                    message = "Invalid parameter 'deduplicateExistingPlays'",
                ).bind(),
            serverId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() },
            sourceTimezone = query["sourceTimezone"]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

private fun validateDirectUploadRequest(
    call: ApplicationCall,
    maxUploadBytes: Long,
): Either<MiruError, Unit> =
    either {
        ensure(call.request.contentType().match(ContentType.MultiPart.FormData)) {
            MiruError.ValidationError("Request must be multipart/form-data with a 'file' part")
        }
        val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
        val declaredLength = call.request.contentLength()
        ensure(declaredLength == null || declaredLength <= requestLimit) {
            playbackReportingUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength)
        }
    }

private suspend fun createUploadTempFile(
    tempDir: Path?,
    tempFileRef: AtomicReference<Path?>,
): Either<MiruError, Path> =
    withContext(Dispatchers.IO) {
        Either
            .catch {
                val created =
                    if (tempDir != null) {
                        Files.createDirectories(tempDir)
                        Files.createTempFile(tempDir, "miru-playback-reporting-", ".upload")
                    } else {
                        Files.createTempFile("miru-playback-reporting-", ".upload")
                    }
                tempFileRef.set(created)
                created
            }.mapLeft { ex ->
                MiruError.InternalError(
                    message = "Failed to create temporary upload file: ${ex.message ?: "I/O error"}",
                    cause = ex,
                )
            }
    }

private suspend fun deleteTempFileQuietly(path: Path) {
    withContext(NonCancellable + Dispatchers.IO) {
        Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
    }
}

private suspend fun executeDirectImport(
    config: DirectUploadConfig,
    parsed: ParsedPlaybackReportingMultipart,
    queryParams: DirectImportQueryParams,
    onLeaseAcquired: (ImportOperationCoordinator.Lease) -> Unit,
): Either<MiruError, PlaybackReportingImportReport> =
    either {
        val effectiveDryRun = queryParams.dryRun ?: parsed.formDryRun ?: false
        val effectiveServerId = queryParams.serverId ?: parsed.formServerId
        val effectiveTimezone = queryParams.sourceTimezone ?: parsed.formTimezone ?: DEFAULT_PLAYBACK_REPORTING_TIMEZONE
        val effectiveUpgradeSparse = queryParams.upgradeSparsePlays ?: parsed.formUpgradeSparsePlays ?: true
        val effectiveDedupExisting = queryParams.deduplicateExistingPlays ?: parsed.formDeduplicateExistingPlays ?: true
        if (!effectiveDryRun) {
            val acquired =
                config.importCoordinator
                    .tryAcquire("Playback Reporting import", "playback-reporting-direct:${UUID.randomUUID()}")
                    .bind()
            onLeaseAcquired(acquired)
        }
        withBackgroundWritePriority {
            config.importerService.import(
                file = parsed.file,
                options =
                    PlaybackReportingImportOptions(
                        dryRun = effectiveDryRun,
                        serverId = effectiveServerId,
                        sourceTimezone = effectiveTimezone,
                        watchedThresholdPercent = config.watchedThresholdPercent,
                        upgradeSparsePlays = effectiveUpgradeSparse,
                        deduplicateExistingPlays = effectiveDedupExisting,
                    ),
            )
        }.bind()
    }

internal fun Route.playbackReportingChunkedImportRoutes(
    jobManager: PlaybackReportingImportJobPort,
    leadershipState: LeadershipState,
) {
    leaderOnly(
        leadershipState = leadershipState,
        detail =
            "Playback Reporting import jobs are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
    ) {
        route("/playback-reporting") {
            registerPlaybackReportingUploadRoutes(jobManager)
            registerPlaybackReportingJobRoutes(jobManager)
        }
    }
}

private fun Route.registerPlaybackReportingUploadRoutes(jobManager: PlaybackReportingImportJobPort) {
    post("/uploads") {
        val request = call.receive<CreatePlaybackReportingUploadRequest>()
        val result =
            jobManager.createUpload(
                fileName = request.fileName,
                contentEncoding = request.contentEncoding,
                totalSizeBytes = request.totalSizeBytes,
            )
        call.respondEither(result, HttpStatusCode.Created)
    }

    routeBodyLimit(maxBytes = PLAYBACK_REPORTING_MAX_CHUNK_BYTES + PLAYBACK_REPORTING_CHUNK_OVERHEAD_BYTES) {
        put("/uploads/{uploadId}/chunks/{index}") {
            val result =
                either {
                    val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                    val chunkIndex = call.parseNonNegativeChunkIndex().bind()
                    jobManager
                        .appendChunk(
                            uploadId = uploadId,
                            chunkIndex = chunkIndex,
                            reader = call.receiveChannel().asImportChunkReader(),
                            declaredLength = call.request.contentLength(),
                        ).bind()
                }
            call.respondEither(result)
        }
    }

    post("/uploads/{uploadId}/finalize") {
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                jobManager.finalizeUpload(uploadId).bind()
            }
        call.respondEither(result)
    }

    delete("/uploads/{uploadId}") {
        either {
            val uploadId = call.requireNonBlankPathParam("uploadId").bind()
            jobManager.deleteUpload(uploadId).bind()
        }.fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }

    post("/uploads/{uploadId}/run") {
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                val request = call.receive<RunPlaybackReportingImportRequest>()
                val principal = call.requireMiruPrincipal().bind()
                jobManager
                    .startJob(
                        uploadId = uploadId,
                        dryRun = request.dryRun,
                        serverId = request.serverId,
                        sourceTimezone = request.sourceTimezone,
                        upgradeSparsePlays = request.upgradeSparsePlays,
                        deduplicateExistingPlays = request.deduplicateExistingPlays,
                        actorAccountId = principal.interactiveAccountIdOrNull(),
                    ).bind()
            }
        call.respondEither(result, HttpStatusCode.Accepted)
    }
}

private fun Route.registerPlaybackReportingJobRoutes(jobManager: PlaybackReportingImportJobPort) {
    get("/jobs/{jobId}") {
        val result =
            either {
                val jobId = call.requireNonBlankPathParam("jobId").bind()
                jobManager.getJob(jobId).bind()
            }
        call.respondEither(result)
    }

    delete("/jobs/{jobId}") {
        either {
            val jobId = call.requireNonBlankPathParam("jobId").bind()
            jobManager.cancelOrDeleteJob(jobId).bind()
        }.fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }
}

private fun ApplicationCall.requireNonBlankPathParam(name: String): Either<MiruError, String> =
    either {
        parameters[name]?.trim()?.takeIf { it.isNotEmpty() }
            ?: raise(MiruError.ValidationError("$name is required", fieldErrors = mapOf(name to "is required")))
    }

private fun ApplicationCall.parseNonNegativeChunkIndex(): Either<MiruError, Int> =
    either {
        val chunkIndex = parameters["index"]?.toIntOrNull()
        ensure(chunkIndex != null && chunkIndex >= 0) {
            MiruError.ValidationError(
                "Chunk index must be a non-negative integer",
                fieldErrors = mapOf("index" to "must be a non-negative integer"),
            )
        }
        chunkIndex
    }

private suspend fun readPlaybackReportingMultipart(
    multipart: MultiPartData,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
): Either<MiruError, ParsedPlaybackReportingMultipart> {
    val acc = MultipartUploadAccumulator()
    try {
        while (acc.uploadError !is MiruError.PayloadTooLarge) {
            val part = multipart.readPart() ?: break
            try {
                processMultipartPart(part, acc, maxUploadBytes, tempFileSupplier)
            } finally {
                part.release()
            }
        }
    } catch (e: IOException) {
        acc.uploadError = if (isMultipartLimitExceeded(e)) playbackReportingUploadTooLarge(maxUploadBytes) else throw e
    }
    return finalizeMultipartUpload(acc)
}

private suspend fun processMultipartPart(
    part: PartData,
    acc: MultipartUploadAccumulator,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
) {
    if (acc.uploadError != null) return
    acc.partCount++
    if (acc.partCount > MAX_PLAYBACK_REPORTING_MULTIPART_PARTS) {
        acc.uploadError =
            MiruError.ValidationError(
                message = "Multipart upload exceeds maximum supported part count ($MAX_PLAYBACK_REPORTING_MULTIPART_PARTS)",
                fieldErrors = mapOf("multipart" to "must contain at most $MAX_PLAYBACK_REPORTING_MULTIPART_PARTS parts"),
            )
        return
    }
    when (part) {
        is PartData.FileItem -> handleMultipartFilePart(part, acc, maxUploadBytes, tempFileSupplier)
        is PartData.FormItem -> handleMultipartFormField(part, acc)
        else -> Unit
    }
}

private suspend fun handleMultipartFilePart(
    part: PartData.FileItem,
    acc: MultipartUploadAccumulator,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
) {
    if (part.name != "file" || acc.hasFilePart) return
    acc.hasFilePart = true
    tempFileSupplier().fold(
        ifLeft = { acc.uploadError = it },
        ifRight = { target ->
            acc.tempFile = target
            copyPlaybackReportingPart(part, target, maxUploadBytes).fold(
                ifLeft = { acc.uploadError = it },
                ifRight = { acc.bytesWritten = it },
            )
        },
    )
}

private fun handleMultipartFormField(
    part: PartData.FormItem,
    acc: MultipartUploadAccumulator,
) {
    val fieldName = part.name?.takeIf { it.isNotBlank() } ?: "form"
    val fieldValue = part.value
    if (fieldValue.length > MAX_MULTIPART_FORM_FIELD_LENGTH) {
        acc.uploadError =
            MiruError.ValidationError(
                message =
                    "Multipart form field '$fieldName' exceeds maximum length " +
                        "($MAX_MULTIPART_FORM_FIELD_LENGTH characters)",
                fieldErrors = mapOf(fieldName to "must be <= $MAX_MULTIPART_FORM_FIELD_LENGTH characters"),
            )
        return
    }
    when (part.name) {
        "dryRun" -> acc.assignBoolean("dryRun", fieldValue) { acc.formDryRun = it }
        "serverId" -> acc.formServerId = fieldValue.trim().takeIf { it.isNotEmpty() }
        "sourceTimezone" -> acc.formTimezone = fieldValue.trim().takeIf { it.isNotEmpty() }
        "upgradeSparsePlays" -> acc.assignBoolean("upgradeSparsePlays", fieldValue) { acc.formUpgradeSparsePlays = it }
        "deduplicateExistingPlays" ->
            acc.assignBoolean("deduplicateExistingPlays", fieldValue) { acc.formDeduplicateExistingPlays = it }
    }
}

private fun isMultipartLimitExceeded(ex: IOException): Boolean =
    generateSequence<Throwable>(ex) { it.cause }.any { cause ->
        val message = cause.message.orEmpty()
        message.contains("limit", ignoreCase = true) && message.contains("exceeded", ignoreCase = true)
    }

private fun finalizeMultipartUpload(acc: MultipartUploadAccumulator): Either<MiruError, ParsedPlaybackReportingMultipart> =
    either {
        acc.uploadError?.let { raise(it) }
        val file = acc.tempFile
        ensure(acc.hasFilePart && file != null && acc.bytesWritten > 0L) {
            MiruError.ValidationError(
                message = "Missing or empty 'file' part in multipart upload",
                fieldErrors = mapOf("file" to "is required and must not be empty"),
            )
        }
        ParsedPlaybackReportingMultipart(
            file = file,
            formDryRun = acc.formDryRun,
            formServerId = acc.formServerId,
            formTimezone = acc.formTimezone,
            formUpgradeSparsePlays = acc.formUpgradeSparsePlays,
            formDeduplicateExistingPlays = acc.formDeduplicateExistingPlays,
        )
    }

private suspend fun copyPlaybackReportingPart(
    part: PartData.FileItem,
    target: Path,
    maxUploadBytes: Long,
): Either<MiruError, Long> =
    withContext(Dispatchers.IO) {
        either {
            var totalBytes = 0L
            val buffer = ByteArray(PLAYBACK_REPORTING_STREAM_BUFFER_SIZE)
            val channel = part.provider()
            var exceeded = false
            val ioResult =
                Either.catch {
                    Files.newOutputStream(target).use { output ->
                        while (!channel.isClosedForRead) {
                            val read = channel.readAvailable(buffer, 0, buffer.size)
                            if (read < 0) break
                            if (read == 0) continue
                            totalBytes += read
                            if (totalBytes > maxUploadBytes) {
                                exceeded = true
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                    totalBytes
                }
            val written =
                ioResult
                    .mapLeft { ex ->
                        MiruError.InternalError(
                            message = "Failed to write uploaded file: ${ex.message ?: "I/O error"}",
                            cause = ex,
                        )
                    }.bind()
            ensure(!exceeded) { playbackReportingUploadTooLarge(maxUploadBytes) }
            written
        }
    }
