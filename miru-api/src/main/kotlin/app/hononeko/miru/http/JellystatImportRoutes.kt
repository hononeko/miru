package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.importer.port.CreateJellystatUploadRequest
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.JELLYSTAT_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.JellystatDirectImporter
import app.hononeko.miru.importer.port.JellystatImportJobPort
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.JellystatImportReport
import app.hononeko.miru.importer.port.RunJellystatImportRequest
import app.hononeko.miru.importer.port.jellystatUploadTooLarge
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val JELLYSTAT_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L

private data class DirectJellystatQueryParams(
    val dryRun: Boolean?,
    val serverId: String?,
    val upgradeSparsePlays: Boolean?,
    val deduplicateExistingPlays: Boolean?,
)

@Suppress("LongParameterList")
internal fun Route.jellystatImportRoutes(
    directImporter: JellystatDirectImporter? = null,
    jobManager: JellystatImportJobPort? = null,
    watchedThresholdPercent: Int,
    maxUploadBytes: Long,
    importCoordinator: ImportOperationCoordinator,
    leadershipState: LeadershipState,
    tempDir: Path? = null,
) {
    leaderOnly(
        leadershipState = leadershipState,
        detail =
            "Jellystat imports are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
    ) {
        if (directImporter != null) {
            routeBodyLimit(
                maxBytes = maxUploadBytes + MULTIPART_OVERHEAD_BYTES,
                onPayloadTooLarge = { call ->
                    jellystatUploadTooLarge(maxUploadBytes, receivedBytes = call.request.contentLength())
                },
            ) {
                post("/jellystat") {
                    handleDirectJellystatUpload(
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
            route("/jellystat") {
                registerJellystatUploadRoutes(jobManager)
                registerJellystatJobRoutes(jobManager)
            }
        }
    }
}

private fun Route.registerJellystatUploadRoutes(jobManager: JellystatImportJobPort) {
    post("/uploads") {
        val request = call.receive<CreateJellystatUploadRequest>()
        val result =
            jobManager.createUpload(
                fileName = request.fileName,
                contentEncoding = request.contentEncoding,
                totalSizeBytes = request.totalSizeBytes,
            )
        call.respondEither(result, HttpStatusCode.Created)
    }

    routeBodyLimit(maxBytes = JELLYSTAT_MAX_CHUNK_BYTES + JELLYSTAT_CHUNK_OVERHEAD_BYTES) {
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
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                jobManager.deleteUpload(uploadId).bind()
            }
        result.fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }

    registerJellystatRunUploadRoute(jobManager)
}

private fun Route.registerJellystatJobRoutes(jobManager: JellystatImportJobPort) {
    get("/jobs/{jobId}") {
        val result =
            either {
                val jobId = call.requireNonBlankPathParam("jobId").bind()
                jobManager.getJob(jobId).bind()
            }
        call.respondEither(result)
    }

    delete("/jobs/{jobId}") {
        val result =
            either {
                val jobId = call.requireNonBlankPathParam("jobId").bind()
                jobManager.cancelOrDeleteJob(jobId).bind()
            }
        result.fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }
}

private fun Route.registerJellystatRunUploadRoute(jobManager: JellystatImportJobPort) {
    post("/uploads/{uploadId}/run") {
        val result =
            either {
                val uploadId = call.requireNonBlankPathParam("uploadId").bind()
                val request = call.receive<RunJellystatImportRequest>()
                val principal = call.requireMiruPrincipal().bind()
                jobManager
                    .startJob(
                        uploadId = uploadId,
                        dryRun = request.dryRun,
                        serverId = request.serverId,
                        upgradeSparsePlays = request.upgradeSparsePlays,
                        deduplicateExistingPlays = request.deduplicateExistingPlays,
                        actorAccountId = principal.interactiveAccountIdOrNull(),
                    ).bind()
            }
        call.respondEither(result, HttpStatusCode.Accepted)
    }
}

private fun ApplicationCall.requireNonBlankPathParam(name: String): Either<MiruError, String> =
    either {
        parameters[name]?.trim()?.takeIf { it.isNotEmpty() }
            ?: raise(
                MiruError.ValidationError(
                    "$name is required",
                    fieldErrors = mapOf(name to "is required"),
                ),
            )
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

private suspend fun RoutingContext.handleDirectJellystatUpload(
    directImporter: JellystatDirectImporter,
    watchedThresholdPercent: Int,
    maxUploadBytes: Long,
    importCoordinator: ImportOperationCoordinator,
    tempDir: Path?,
) {
    val tempFileRef = AtomicReference<Path?>(null)
    var lease: ImportOperationCoordinator.Lease? = null
    try {
        val result =
            either {
                val queryParams = parseDirectJellystatQueryParams(call.request.queryParameters).bind()
                val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
                validateMultipartHeaders(call, maxUploadBytes, requestLimit).bind()
                val parsedUpload =
                    readMultipartUpload(
                        multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                        maxUploadBytes = maxUploadBytes,
                        uploadTooLarge = { max -> jellystatUploadTooLarge(max) },
                    ) {
                        createUploadTempFile(tempDir, tempFileRef::set)
                    }.bind()
                executeDirectJellystatImport(
                    directImporter = directImporter,
                    importCoordinator = importCoordinator,
                    queryParams = queryParams,
                    parsedUpload = parsedUpload,
                    watchedThresholdPercent = watchedThresholdPercent,
                    onLeaseAcquired = { lease = it },
                ).bind()
            }
        call.respondEither(result)
    } finally {
        lease?.release()
        tempFileRef.getAndSet(null)?.let { deleteTempUploadQuietly(it) }
    }
}

private fun parseDirectJellystatQueryParams(query: Parameters): Either<MiruError, DirectJellystatQueryParams> =
    either {
        val dryRun = parseOptionalBooleanParam(query, "dryRun", message = "Invalid parameter 'dryRun'").bind()
        val upgradeSparse =
            parseOptionalBooleanParam(
                query,
                "upgradeSparsePlays",
                message = "Invalid parameter 'upgradeSparsePlays'",
            ).bind()
        val dedupExisting =
            parseOptionalBooleanParam(
                query,
                "deduplicateExistingPlays",
                message = "Invalid parameter 'deduplicateExistingPlays'",
            ).bind()
        DirectJellystatQueryParams(
            dryRun = dryRun,
            serverId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() },
            upgradeSparsePlays = upgradeSparse,
            deduplicateExistingPlays = dedupExisting,
        )
    }

private fun validateMultipartHeaders(
    call: ApplicationCall,
    maxUploadBytes: Long,
    requestLimit: Long,
): Either<MiruError, Unit> =
    either {
        ensure(call.request.contentType().match(ContentType.MultiPart.FormData)) {
            MiruError.ValidationError("Request must be multipart/form-data with a 'file' part")
        }
        val declaredLength = call.request.contentLength()
        ensure(declaredLength == null || declaredLength <= requestLimit) {
            jellystatUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength)
        }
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
                        Files.createTempFile(tempDir, "miru-jellystat-", ".backup")
                    } else {
                        Files.createTempFile("miru-jellystat-", ".backup")
                    }
                onCreated(created)
                created
            }.mapLeft { ex ->
                MiruError.InternalError(
                    "Failed to create temporary Jellystat upload file: ${ex.message ?: "I/O error"}",
                    ex,
                )
            }
    }

private suspend fun deleteTempUploadQuietly(path: Path) {
    withContext(NonCancellable + Dispatchers.IO) {
        Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
    }
}

@Suppress("LongParameterList")
private suspend fun executeDirectJellystatImport(
    directImporter: JellystatDirectImporter,
    importCoordinator: ImportOperationCoordinator,
    queryParams: DirectJellystatQueryParams,
    parsedUpload: ParsedMultipartUpload,
    watchedThresholdPercent: Int,
    onLeaseAcquired: (ImportOperationCoordinator.Lease) -> Unit,
): Either<MiruError, JellystatImportReport> =
    either {
        val effectiveDryRun = queryParams.dryRun ?: parsedUpload.formDryRun ?: false
        val effectiveServerId = queryParams.serverId ?: parsedUpload.formServerId
        val effectiveUpgradeSparse = queryParams.upgradeSparsePlays ?: parsedUpload.formUpgradeSparsePlays ?: true
        val effectiveDedupExisting =
            queryParams.deduplicateExistingPlays ?: parsedUpload.formDeduplicateExistingPlays ?: true
        if (!effectiveDryRun) {
            val lease =
                importCoordinator
                    .tryAcquire("Jellystat import", "jellystat-direct:${UUID.randomUUID()}")
                    .bind()
            onLeaseAcquired(lease)
        }
        withBackgroundWritePriority {
            directImporter.import(
                file = parsedUpload.file,
                options =
                    JellystatImportOptions(
                        dryRun = effectiveDryRun,
                        serverId = effectiveServerId,
                        watchedThresholdPercent = watchedThresholdPercent,
                        upgradeSparsePlays = effectiveUpgradeSparse,
                        deduplicateExistingPlays = effectiveDedupExisting,
                    ),
            )
        }.bind()
    }
