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
import app.hononeko.miru.importer.port.StreamystatsImportReport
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

private const val STREAMYSTATS_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L
private const val STREAMYSTATS_STREAM_BUFFER_SIZE = 16 * 1024
private const val STREAMYSTATS_MAX_MULTIPART_PARTS = 16

private data class StreamystatsDirectImportConfig(
    val directImporter: StreamystatsDirectImporter,
    val watchedThresholdPercent: Int,
    val maxUploadBytes: Long,
    val importCoordinator: ImportOperationCoordinator,
    val tempDir: Path?,
)

private data class StreamystatsDirectQueryParams(
    val dryRun: Boolean?,
    val includeInferred: Boolean?,
    val upgradeSparsePlays: Boolean?,
    val deduplicateExistingPlays: Boolean?,
    val serverId: String?,
)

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
                val config =
                    StreamystatsDirectImportConfig(
                        directImporter = directImporter,
                        watchedThresholdPercent = watchedThresholdPercent,
                        maxUploadBytes = maxUploadBytes,
                        importCoordinator = importCoordinator,
                        tempDir = tempDir,
                    )
                routeBodyLimit(
                    maxBytes = maxUploadBytes + MULTIPART_OVERHEAD_BYTES,
                    onPayloadTooLarge = { call ->
                        streamystatsUploadTooLarge(maxUploadBytes, receivedBytes = call.request.contentLength())
                    },
                ) {
                    post { handleStreamystatsMultipartImport(call, config) }
                }
            }

            if (jobManager != null) {
                registerStreamystatsUploadRoutes(jobManager)
                registerStreamystatsJobRoutes(jobManager)
            }
        }
    }
}

private fun Route.registerStreamystatsUploadRoutes(jobManager: StreamystatsImportJobPort) {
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

    post("/uploads/{uploadId}/inspect") {
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                jobManager.inspectUpload(uploadId).bind()
            }
        call.respondEither(result)
    }

    post("/uploads/{uploadId}/run") {
        val request = call.receive<RunStreamystatsImportRequest>()
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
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
}

private fun Route.registerStreamystatsJobRoutes(jobManager: StreamystatsImportJobPort) {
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

private fun ApplicationCall.requireNonBlankPathParam(name: String): Either<MiruError, String> {
    val value = parameters[name]?.trim()?.takeIf { it.isNotEmpty() }
    return if (value != null) {
        Either.Right(value)
    } else {
        Either.Left(MiruError.ValidationError("$name is required", fieldErrors = mapOf(name to "is required")))
    }
}

private fun ApplicationCall.parseNonNegativeChunkIndex(): Either<MiruError, Int> {
    val index = parameters["index"]?.toIntOrNull()
    return if (index != null && index >= 0) {
        Either.Right(index)
    } else {
        Either.Left(
            MiruError.ValidationError(
                "Chunk index must be a non-negative integer",
                fieldErrors = mapOf("index" to "must be a non-negative integer"),
            ),
        )
    }
}

private suspend fun handleStreamystatsMultipartImport(
    call: ApplicationCall,
    config: StreamystatsDirectImportConfig,
) {
    val queryParams =
        parseStreamystatsDirectQueryParams(call.request.queryParameters).fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )
    val requestLimit =
        validateMultipartHeaders(call, config.maxUploadBytes).fold(
            ifLeft = {
                call.respondError(it)
                return
            },
            ifRight = { it },
        )

    val tempFile = AtomicReference<Path?>()
    try {
        val result =
            either {
                val parsed =
                    readStreamystatsMultipartUpload(
                        multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                        maxUploadBytes = config.maxUploadBytes,
                    ) {
                        createUploadTempFile(config.tempDir, tempFile::set)
                    }.bind()
                executeDirectImport(config, queryParams, parsed).bind()
            }
        call.respondEither(result)
    } finally {
        tempFile.get()?.let { path ->
            withContext(NonCancellable + Dispatchers.IO) {
                Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
            }
        }
    }
}

private fun parseStreamystatsDirectQueryParams(query: Parameters): Either<MiruError, StreamystatsDirectQueryParams> =
    either {
        StreamystatsDirectQueryParams(
            dryRun = parseOptionalBooleanParam(query, "dryRun", message = "Invalid parameter 'dryRun'").bind(),
            includeInferred =
                parseOptionalBooleanParam(query, "includeInferred", message = "Invalid parameter 'includeInferred'").bind(),
            upgradeSparsePlays =
                parseOptionalBooleanParam(query, "upgradeSparsePlays", message = "Invalid parameter 'upgradeSparsePlays'").bind(),
            deduplicateExistingPlays =
                parseOptionalBooleanParam(
                    query,
                    "deduplicateExistingPlays",
                    message = "Invalid parameter 'deduplicateExistingPlays'",
                ).bind(),
            serverId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

private fun validateMultipartHeaders(
    call: ApplicationCall,
    maxUploadBytes: Long,
): Either<MiruError, Long> =
    either {
        ensure(call.request.contentType().match(ContentType.MultiPart.FormData)) {
            MiruError.ValidationError("Request must be multipart/form-data with a 'file' part")
        }
        val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
        val declaredLength = call.request.contentLength()
        ensure(declaredLength == null || declaredLength <= requestLimit) {
            streamystatsUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength)
        }
        requestLimit
    }

private suspend fun createUploadTempFile(
    tempDir: Path?,
    onCreated: (Path) -> Unit,
): Either<MiruError, Path> =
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
                onCreated(created)
                created
            }.mapLeft { ex ->
                MiruError.InternalError(
                    "Failed to create temp file for Streamystats upload: ${ex.message ?: "I/O error"}",
                    ex,
                )
            }
    }

private suspend fun executeDirectImport(
    config: StreamystatsDirectImportConfig,
    query: StreamystatsDirectQueryParams,
    parsed: ParsedStreamystatsMultipartUpload,
): Either<MiruError, StreamystatsImportReport> =
    either {
        val effectiveDryRun = query.dryRun ?: parsed.formDryRun ?: false
        val lease =
            if (!effectiveDryRun) {
                config.importCoordinator
                    .tryAcquire("Streamystats import", "streamystats-direct:${UUID.randomUUID()}")
                    .bind()
            } else {
                null
            }
        try {
            withBackgroundWritePriority {
                config.directImporter.import(
                    file = parsed.file,
                    options =
                        StreamystatsImportOptions(
                            dryRun = effectiveDryRun,
                            serverId = query.serverId ?: parsed.formServerId,
                            includeInferred = query.includeInferred ?: parsed.formIncludeInferred ?: false,
                            watchedThresholdPercent = config.watchedThresholdPercent,
                            upgradeSparsePlays = query.upgradeSparsePlays ?: parsed.formUpgradeSparsePlays ?: true,
                            deduplicateExistingPlays = query.deduplicateExistingPlays ?: parsed.formDeduplicateExistingPlays ?: true,
                        ),
                )
            }.bind()
        } finally {
            lease?.release()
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

private class StreamystatsMultipartUploadAccumulator {
    var tempFile: Path? = null
    var bytesWritten: Long = 0L
    var hasFilePart: Boolean = false
    var formDryRun: Boolean? = null
    var formServerId: String? = null
    var formIncludeInferred: Boolean? = null
    var formUpgradeSparsePlays: Boolean? = null
    var formDeduplicateExistingPlays: Boolean? = null
    var uploadError: MiruError? = null
    var partCount: Int = 0

    fun toParsedUpload(): Either<MiruError, ParsedStreamystatsMultipartUpload> =
        either {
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

private suspend fun readStreamystatsMultipartUpload(
    multipart: MultiPartData,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
): Either<MiruError, ParsedStreamystatsMultipartUpload> {
    val acc = StreamystatsMultipartUploadAccumulator()
    try {
        while (acc.uploadError !is MiruError.PayloadTooLarge) {
            val part = multipart.readPart() ?: break
            try {
                handleMultipartPart(part, acc, maxUploadBytes, tempFileSupplier)
            } finally {
                part.release()
            }
        }
    } catch (e: IOException) {
        acc.uploadError = if (isLimitExceededIo(e)) streamystatsUploadTooLarge(maxUploadBytes) else throw e
    }
    return acc.toParsedUpload()
}

private suspend fun handleMultipartPart(
    part: PartData,
    acc: StreamystatsMultipartUploadAccumulator,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
) {
    if (acc.uploadError != null) return
    acc.partCount++
    if (acc.partCount > STREAMYSTATS_MAX_MULTIPART_PARTS) {
        acc.uploadError =
            MiruError.ValidationError(
                message = "Multipart upload exceeds maximum supported part count ($STREAMYSTATS_MAX_MULTIPART_PARTS)",
                fieldErrors = mapOf("multipart" to "must contain at most $STREAMYSTATS_MAX_MULTIPART_PARTS parts"),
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
    acc: StreamystatsMultipartUploadAccumulator,
    maxUploadBytes: Long,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
) {
    if (part.name != "file" || acc.hasFilePart) return
    acc.hasFilePart = true
    tempFileSupplier().fold(
        ifLeft = { acc.uploadError = it },
        ifRight = { target ->
            acc.tempFile = target
            copyStreamystatsPartWithLimit(part, target, maxUploadBytes).fold(
                ifLeft = { acc.uploadError = it },
                ifRight = { acc.bytesWritten = it },
            )
        },
    )
}

private fun handleMultipartFormField(
    part: PartData.FormItem,
    acc: StreamystatsMultipartUploadAccumulator,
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
        "dryRun" -> parseFormBoolean("dryRun", fieldValue, acc) { acc.formDryRun = it }
        "serverId" -> acc.formServerId = fieldValue.trim().takeIf { it.isNotEmpty() }
        "includeInferred" -> parseFormBoolean("includeInferred", fieldValue, acc) { acc.formIncludeInferred = it }
        "upgradeSparsePlays" -> parseFormBoolean("upgradeSparsePlays", fieldValue, acc) { acc.formUpgradeSparsePlays = it }
        "deduplicateExistingPlays" ->
            parseFormBoolean("deduplicateExistingPlays", fieldValue, acc) { acc.formDeduplicateExistingPlays = it }
    }
}

private inline fun parseFormBoolean(
    name: String,
    value: String,
    acc: StreamystatsMultipartUploadAccumulator,
    assign: (Boolean) -> Unit,
) {
    parseBooleanValue(name, value, message = "Invalid parameter '$name'").fold(
        ifLeft = { acc.uploadError = it },
        ifRight = assign,
    )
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
