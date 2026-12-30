package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.importer.port.CreateStreamystatsUploadRequest
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.RunStreamystatsImportRequest
import app.hononeko.miru.importer.port.STREAMYSTATS_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.StreamystatsDirectImporter
import app.hononeko.miru.importer.port.StreamystatsImportJobPort
import app.hononeko.miru.importer.port.StreamystatsImportOptions
import app.hononeko.miru.importer.port.streamystatsUploadTooLarge
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.catch
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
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

private const val STREAMYSTATS_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L
private const val STREAMYSTATS_STREAM_BUFFER_SIZE = 16 * 1024
private const val STREAMYSTATS_MAX_MULTIPART_PARTS = 16

@Suppress("LongMethod", "LongParameterList")
internal fun Route.streamystatsImportRoutes(
    directImporter: StreamystatsDirectImporter? = null,
    jobManager: StreamystatsImportJobPort? = null,
    watchedThresholdPercent: Int = DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT,
    maxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    tempDir: Path? = null,
) {
    route("/streamystats") {
        leaderOnly(
            leadershipState = leadershipState,
            detail =
                "Streamystats imports are temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
        ) {
            if (directImporter != null) {
                routeBodyLimit(
                    maxBytes = maxUploadBytes + MULTIPART_OVERHEAD_BYTES,
                    onPayloadTooLarge = { call ->
                        streamystatsUploadTooLarge(maxUploadBytes, receivedBytes = call.request.contentLength())
                    },
                ) {
                    post {
                        handleStreamystatsMultipartImport(
                            call = call,
                            directImporter = directImporter,
                            watchedThresholdPercent = watchedThresholdPercent,
                            maxUploadBytes = maxUploadBytes,
                            importCoordinator = importCoordinator,
                            tempDir = tempDir,
                        )
                    }
                }
            }

            if (jobManager != null) {
                registerStreamystatsChunkedRoutes(jobManager)
            }
        }
    }
}

@Suppress("LongMethod", "LongParameterList")
private suspend fun handleStreamystatsMultipartImport(
    call: io.ktor.server.application.ApplicationCall,
    directImporter: StreamystatsDirectImporter,
    watchedThresholdPercent: Int,
    maxUploadBytes: Long,
    importCoordinator: ImportOperationCoordinator,
    tempDir: Path?,
) {
    val query = call.request.queryParameters
    val queryDryRun =
        parseOptionalBooleanParam(query, "dryRun", message = "Invalid parameter 'dryRun'").fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )
    val queryIncludeInferred =
        parseOptionalBooleanParam(query, "includeInferred", message = "Invalid parameter 'includeInferred'").fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )
    val queryUpgradeSparse =
        parseOptionalBooleanParam(query, "upgradeSparsePlays", message = "Invalid parameter 'upgradeSparsePlays'").fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )
    val queryDedupExisting =
        parseOptionalBooleanParam(
            query,
            "deduplicateExistingPlays",
            message = "Invalid parameter 'deduplicateExistingPlays'",
        ).fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )
    val queryServerId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() }

    if (!call.request.contentType().match(ContentType.MultiPart.FormData)) {
        call.respondError(MiruError.ValidationError("Request must be multipart/form-data with a 'file' part"))
        return
    }

    val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
    val declaredLength = call.request.contentLength()
    if (declaredLength != null && declaredLength > requestLimit) {
        call.respondError(streamystatsUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength))
        return
    }

    var tempFile: Path? = null
    var lease: ImportOperationCoordinator.Lease? = null
    try {
        val upload =
            readStreamystatsMultipartUpload(
                multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                maxUploadBytes = maxUploadBytes,
            ) {
                withContext(Dispatchers.IO) {
                    Either
                        .catch {
                            val created =
                                if (tempDir != null) {
                                    Files.createDirectories(tempDir)
                                    Files.createTempFile(tempDir, "miru-streamystats-", ".json")
                                } else {
                                    Files.createTempFile("miru-streamystats-", ".json")
                                }
                            created.also { tempFile = it }
                        }.mapLeft { ex ->
                            MiruError.InternalError(
                                "Failed to create temp file for Streamystats upload: ${ex.message ?: "I/O error"}",
                                ex,
                            )
                        }
                }
            }
        val result =
            either {
                val parsed = upload.bind()
                val effectiveDryRun = queryDryRun ?: parsed.formDryRun ?: false
                val effectiveServerId = queryServerId ?: parsed.formServerId
                val effectiveIncludeInferred = queryIncludeInferred ?: parsed.formIncludeInferred ?: false
                val effectiveUpgradeSparse = queryUpgradeSparse ?: parsed.formUpgradeSparsePlays ?: true
                val effectiveDedupExisting = queryDedupExisting ?: parsed.formDeduplicateExistingPlays ?: true
                if (!effectiveDryRun) {
                    lease =
                        importCoordinator
                            .tryAcquire("Streamystats import", "streamystats-direct:${UUID.randomUUID()}")
                            .bind()
                }
                withBackgroundWritePriority {
                    directImporter.import(
                        file = parsed.file,
                        options =
                            StreamystatsImportOptions(
                                dryRun = effectiveDryRun,
                                serverId = effectiveServerId,
                                includeInferred = effectiveIncludeInferred,
                                watchedThresholdPercent = watchedThresholdPercent,
                                upgradeSparsePlays = effectiveUpgradeSparse,
                                deduplicateExistingPlays = effectiveDedupExisting,
                            ),
                    )
                }.bind()
            }
        call.respondEither(result)
    } finally {
        lease?.release()
        tempFile?.let { path ->
            withContext(NonCancellable + Dispatchers.IO) {
                Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
            }
        }
    }
}

private fun Route.registerStreamystatsChunkedRoutes(jobManager: StreamystatsImportJobPort) {
    post("/uploads") {
        val request = call.receive<CreateStreamystatsUploadRequest>()
        val result =
            jobManager.createUpload(
                fileName = request.fileName,
                contentEncoding = request.contentEncoding,
                totalSizeBytes = request.totalSizeBytes,
            )
        call.respondEither(result, HttpStatusCode.Created)
    }

    routeBodyLimit(maxBytes = STREAMYSTATS_MAX_CHUNK_BYTES + STREAMYSTATS_CHUNK_OVERHEAD_BYTES) {
        put("/uploads/{uploadId}/chunks/{index}") {
            val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
            if (uploadId == null) {
                call.respondError(
                    MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
                )
                return@put
            }
            val chunkIndex = call.parameters["index"]?.toIntOrNull()
            if (chunkIndex == null || chunkIndex < 0) {
                call.respondError(
                    MiruError.ValidationError(
                        "Chunk index must be a non-negative integer",
                        fieldErrors = mapOf("index" to "must be a non-negative integer"),
                    ),
                )
                return@put
            }
            val result =
                jobManager.appendChunk(
                    uploadId = uploadId,
                    chunkIndex = chunkIndex,
                    reader = call.receiveChannel().asImportChunkReader(),
                    declaredLength = call.request.contentLength(),
                )
            call.respondEither(result)
        }
    }

    post("/uploads/{uploadId}/finalize") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@post
        }
        call.respondEither(jobManager.finalizeUpload(uploadId))
    }

    delete("/uploads/{uploadId}") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@delete
        }
        jobManager.deleteUpload(uploadId).fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }

    post("/uploads/{uploadId}/inspect") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@post
        }
        call.respondEither(jobManager.inspectUpload(uploadId))
    }

    post("/uploads/{uploadId}/run") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@post
        }
        val request = call.receive<RunStreamystatsImportRequest>()
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                jobManager
                    .startJob(
                        uploadId = uploadId,
                        request = request,
                        actorAccountId = principal.interactiveAccountIdOrNull(),
                    ).bind()
            }
        call.respondEither(result, HttpStatusCode.Accepted)
    }

    get("/jobs/{jobId}") {
        val jobId = call.parameters["jobId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (jobId == null) {
            call.respondError(
                MiruError.ValidationError("jobId is required", fieldErrors = mapOf("jobId" to "is required")),
            )
            return@get
        }
        call.respondEither(jobManager.getJob(jobId))
    }

    delete("/jobs/{jobId}") {
        val jobId = call.parameters["jobId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (jobId == null) {
            call.respondError(
                MiruError.ValidationError("jobId is required", fieldErrors = mapOf("jobId" to "is required")),
            )
            return@delete
        }
        jobManager.cancelOrDeleteJob(jobId).fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }
}

private data class ParsedStreamystatsMultipartUpload(
    val file: Path,
    val formDryRun: Boolean?,
    val formServerId: String?,
    val formIncludeInferred: Boolean?,
    val formUpgradeSparsePlays: Boolean?,
    val formDeduplicateExistingPlays: Boolean?,
)

@Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
private suspend fun readStreamystatsMultipartUpload(
    multipart: MultiPartData,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
): Either<MiruError, ParsedStreamystatsMultipartUpload> {
    var tempFile: Path? = null
    var bytesWritten = 0L
    var hasFilePart = false
    var formDryRun: Boolean? = null
    var formServerId: String? = null
    var formIncludeInferred: Boolean? = null
    var formUpgradeSparsePlays: Boolean? = null
    var formDeduplicateExistingPlays: Boolean? = null
    var uploadError: MiruError? = null
    var partCount = 0

    try {
        while (uploadError !is MiruError.PayloadTooLarge) {
            val part = multipart.readPart() ?: break
            try {
                if (uploadError != null) continue
                partCount++
                if (partCount > STREAMYSTATS_MAX_MULTIPART_PARTS) {
                    uploadError =
                        MiruError.ValidationError(
                            message =
                                "Multipart upload exceeds maximum supported part count ($STREAMYSTATS_MAX_MULTIPART_PARTS)",
                            fieldErrors = mapOf("multipart" to "must contain at most $STREAMYSTATS_MAX_MULTIPART_PARTS parts"),
                        )
                    continue
                }
                when (part) {
                    is PartData.FileItem -> {
                        if (part.name == "file" && !hasFilePart) {
                            hasFilePart = true
                            tempFileSupplier().fold(
                                ifLeft = { uploadError = it },
                                ifRight = { target ->
                                    tempFile = target
                                    copyStreamystatsPartWithLimit(part, target, maxUploadBytes).fold(
                                        ifLeft = { uploadError = it },
                                        ifRight = { bytesWritten = it },
                                    )
                                },
                            )
                        }
                    }

                    is PartData.FormItem -> {
                        val fieldName = part.name?.takeIf { it.isNotBlank() } ?: "form"
                        val fieldValue = part.value
                        if (fieldValue.length > MAX_MULTIPART_FORM_FIELD_LENGTH) {
                            uploadError =
                                MiruError.ValidationError(
                                    message =
                                        "Multipart form field '$fieldName' exceeds maximum length " +
                                            "($MAX_MULTIPART_FORM_FIELD_LENGTH characters)",
                                    fieldErrors = mapOf(fieldName to "must be <= $MAX_MULTIPART_FORM_FIELD_LENGTH characters"),
                                )
                            continue
                        }
                        when (part.name) {
                            "dryRun" ->
                                parseBooleanValue("dryRun", fieldValue, message = "Invalid parameter 'dryRun'").fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formDryRun = it },
                                )
                            "serverId" -> formServerId = fieldValue.trim().takeIf { it.isNotEmpty() }
                            "includeInferred" ->
                                parseBooleanValue(
                                    "includeInferred",
                                    fieldValue,
                                    message = "Invalid parameter 'includeInferred'",
                                ).fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formIncludeInferred = it },
                                )
                            "upgradeSparsePlays" ->
                                parseBooleanValue(
                                    "upgradeSparsePlays",
                                    fieldValue,
                                    message = "Invalid parameter 'upgradeSparsePlays'",
                                ).fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formUpgradeSparsePlays = it },
                                )
                            "deduplicateExistingPlays" ->
                                parseBooleanValue(
                                    "deduplicateExistingPlays",
                                    fieldValue,
                                    message = "Invalid parameter 'deduplicateExistingPlays'",
                                ).fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formDeduplicateExistingPlays = it },
                                )
                        }
                    }

                    else -> Unit
                }
            } finally {
                part.release()
            }
        }
    } catch (e: IOException) {
        uploadError = if (isLimitExceededIo(e)) streamystatsUploadTooLarge(maxUploadBytes) else throw e
    }

    return either {
        uploadError?.let { raise(it) }
        val file = tempFile
        ensure(hasFilePart && file != null && bytesWritten > 0L) {
            MiruError.ValidationError(
                message = "Missing or empty 'file' part in multipart upload",
                fieldErrors = mapOf("file" to "is required and must not be empty"),
            )
        }
        ParsedStreamystatsMultipartUpload(
            file = file,
            formDryRun = formDryRun,
            formServerId = formServerId,
            formIncludeInferred = formIncludeInferred,
            formUpgradeSparsePlays = formUpgradeSparsePlays,
            formDeduplicateExistingPlays = formDeduplicateExistingPlays,
        )
    }
}

private fun isLimitExceededIo(e: IOException): Boolean =
    generateSequence<Throwable>(e) { it.cause }.any { cause ->
        val msg = cause.message.orEmpty()
        msg.contains("limit", ignoreCase = true) && msg.contains("exceeded", ignoreCase = true)
    }

private suspend fun copyStreamystatsPartWithLimit(
    part: PartData.FileItem,
    target: Path,
    maxUploadBytes: Long,
): Either<MiruError, Long> =
    withContext(Dispatchers.IO) {
        either {
            var totalBytes = 0L
            val buffer = ByteArray(STREAMYSTATS_STREAM_BUFFER_SIZE)
            val channel = part.provider()

            catch({
                Files.newOutputStream(target).use { output ->
                    while (!channel.isClosedForRead) {
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read < 0) break
                        if (read == 0) continue
                        totalBytes += read
                        ensure(totalBytes <= maxUploadBytes) { streamystatsUploadTooLarge(maxUploadBytes) }
                        output.write(buffer, 0, read)
                    }
                }
            }) { ex: IOException ->
                if (isLimitExceededIo(ex)) {
                    raise(streamystatsUploadTooLarge(maxUploadBytes))
                }
                raise(
                    MiruError.InternalError(
                        "Failed to write Streamystats upload file: ${ex.message ?: "I/O error"}",
                        ex,
                    ),
                )
            }
            totalBytes
        }
    }
