package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.importer.port.CreateJellystatUploadRequest
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.JELLYSTAT_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.JellystatDirectImporter
import app.hononeko.miru.importer.port.JellystatImportJobPort
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.RunJellystatImportRequest
import app.hononeko.miru.importer.port.jellystatUploadTooLarge
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val JELLYSTAT_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L

@Suppress("LongParameterList", "LongMethod")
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
                        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
                        if (uploadId == null) {
                            call.respondError(
                                MiruError.ValidationError(
                                    "uploadId is required",
                                    fieldErrors = mapOf("uploadId" to "is required"),
                                ),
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

                registerJellystatRunUploadRoute(jobManager)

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
        }
    }
}

private fun Route.registerJellystatRunUploadRoute(jobManager: JellystatImportJobPort) {
    post("/uploads/{uploadId}/run") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@post
        }
        val request = call.receive<RunJellystatImportRequest>()
        val result =
            either {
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

private suspend fun io.ktor.server.routing.RoutingContext.handleDirectJellystatUpload(
    directImporter: JellystatDirectImporter,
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
        call.respondError(
            MiruError.ValidationError("Request must be multipart/form-data with a 'file' part"),
        )
        return
    }

    val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
    val declaredLength = call.request.contentLength()
    if (declaredLength != null && declaredLength > requestLimit) {
        call.respondError(jellystatUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength))
        return
    }

    var tempFile: Path? = null
    var lease: ImportOperationCoordinator.Lease? = null
    try {
        val upload =
            readMultipartUpload(
                multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                maxUploadBytes = maxUploadBytes,
                uploadTooLarge = { max -> jellystatUploadTooLarge(max) },
            ) {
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
                            created.also { tempFile = it }
                        }.mapLeft { ex ->
                            MiruError.InternalError(
                                "Failed to create temporary Jellystat upload file: ${ex.message ?: "I/O error"}",
                                ex,
                            )
                        }
                }
            }
        val result =
            either {
                val parsedUpload = upload.bind()
                val effectiveDryRun = queryDryRun ?: parsedUpload.formDryRun ?: false
                val effectiveServerId = queryServerId ?: parsedUpload.formServerId
                val effectiveUpgradeSparse = queryUpgradeSparse ?: parsedUpload.formUpgradeSparsePlays ?: true
                val effectiveDedupExisting = queryDedupExisting ?: parsedUpload.formDeduplicateExistingPlays ?: true
                if (!effectiveDryRun) {
                    lease =
                        importCoordinator
                            .tryAcquire("Jellystat import", "jellystat-direct:${UUID.randomUUID()}")
                            .bind()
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
