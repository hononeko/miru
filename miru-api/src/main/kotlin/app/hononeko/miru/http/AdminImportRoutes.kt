package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.importer.port.DEFAULT_RECONCILE_PAIRS_LIMIT
import app.hononeko.miru.importer.port.DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.DuplicateReconciliationJobPort
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.InspectTracearrRequest
import app.hononeko.miru.importer.port.JellystatDirectImporter
import app.hononeko.miru.importer.port.JellystatImportJobPort
import app.hononeko.miru.importer.port.MAX_RECONCILE_PAIRS_LIMIT
import app.hononeko.miru.importer.port.PlaybackReportingDirectImporter
import app.hononeko.miru.importer.port.PlaybackReportingImportJobPort
import app.hononeko.miru.importer.port.RunTautulliImportRequest
import app.hononeko.miru.importer.port.ServerHistoryImportJobPort
import app.hononeko.miru.importer.port.StartReconcileApplyRequest
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
import app.hononeko.miru.importer.port.StartTautulliApiImportRequest
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.StreamystatsDirectImporter
import app.hononeko.miru.importer.port.StreamystatsImportJobPort
import app.hononeko.miru.importer.port.TAUTULLI_MAX_CHUNK_BYTES
import app.hononeko.miru.importer.port.TautulliDirectImporter
import app.hononeko.miru.importer.port.TautulliImportJobPort
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TracearrImportJobPort
import app.hononeko.miru.importer.port.tautulliUploadTooLarge
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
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
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Largest Tautulli database the admin import endpoint accepts. */
const val MAX_TAUTULLI_UPLOAD_BYTES: Long = 256L * 1024L * 1024L

/**
 * Headroom above the file limit for Ktor's own multipart limit. It covers boundaries, part headers,
 * and the small form fields, and also the parser reading ahead of the file copy: Ktor's limit must
 * never trip before Miru's own check, because its failure surfaces as an unhandled 500.
 */
const val MULTIPART_OVERHEAD_BYTES: Long = 16L * 1024L * 1024L
private const val TAUTULLI_CHUNK_OVERHEAD_BYTES: Long = 64L * 1024L
private const val STREAM_BUFFER_SIZE = 16 * 1024
/** Maximum character length of non-file multipart form fields accepted by the Tautulli upload endpoint. */
const val MAX_MULTIPART_FORM_FIELD_LENGTH: Int = 1_024
private const val MAX_MULTIPART_PARTS = 16

@Suppress("LongMethod", "LongParameterList")
fun Route.adminImportRoutes(
    tautulliImporterService: TautulliDirectImporter? = null,
    watchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    maxUploadBytes: Long = MAX_TAUTULLI_UPLOAD_BYTES,
    tautulliImportJobManager: TautulliImportJobPort? = null,
    jellystatImporterService: JellystatDirectImporter? = null,
    jellystatImportJobManager: JellystatImportJobPort? = null,
    tracearrImportJobManager: TracearrImportJobPort? = null,
    streamystatsImporterService: StreamystatsDirectImporter? = null,
    streamystatsImportJobManager: StreamystatsImportJobPort? = null,
    serverHistoryImportJobManager: ServerHistoryImportJobPort? = null,
    duplicateReconciliationJobManager: DuplicateReconciliationJobPort? = null,
    playbackReportingImporterService: PlaybackReportingDirectImporter? = null,
    playbackReportingImportJobManager: PlaybackReportingImportJobPort? = null,
    importCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    tempDir: Path? = null,
) {
    requireAdmin {
        route("/api/v1/admin/imports") {
            if (tautulliImporterService != null) {
                leaderOnly(
                    leadershipState = leadershipState,
                    detail =
                        "Tautulli imports are temporarily unavailable while this instance is standing by " +
                            "during a rolling update; please retry shortly.",
                ) {
                    routeBodyLimit(
                        maxBytes = maxUploadBytes + MULTIPART_OVERHEAD_BYTES,
                        onPayloadTooLarge = { call ->
                            tautulliUploadTooLarge(maxUploadBytes, receivedBytes = call.request.contentLength())
                        },
                    ) {
                        post("/tautulli") {
                        val query = call.request.queryParameters
                        val queryDryRun =
                            parseOptionalBooleanParam(query, "dryRun", message = "Invalid parameter 'dryRun'").fold(
                                ifLeft = {
                                    call.respondError(it)
                                    return@post
                                },
                                ifRight = { it },
                            )
                        val queryUpgradeSparse =
                            parseOptionalBooleanParam(
                                query,
                                "upgradeSparsePlays",
                                message = "Invalid parameter 'upgradeSparsePlays'",
                            ).fold(
                                ifLeft = {
                                    call.respondError(it)
                                    return@post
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
                                    return@post
                                },
                                ifRight = { it },
                            )
                        val queryServerId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() }

                        if (!call.request.contentType().match(ContentType.MultiPart.FormData)) {
                            call.respondError(
                                MiruError.ValidationError("Request must be multipart/form-data with a 'file' part"),
                            )
                            return@post
                        }

                        // Ktor's multipart limit (50 MiB by default) must stay looser than Miru's file limit.
                        val requestLimit = maxUploadBytes + MULTIPART_OVERHEAD_BYTES
                        val declaredLength = call.request.contentLength()
                        if (declaredLength != null && declaredLength > requestLimit) {
                            call.respondError(tautulliUploadTooLarge(maxUploadBytes, receivedBytes = declaredLength))
                            return@post
                        }

                        var tempFile: Path? = null
                        var lease: ImportOperationCoordinator.Lease? = null
                        try {
                            val upload =
                                readMultipartUpload(
                                    multipart = call.receiveMultipart(formFieldLimit = requestLimit),
                                    maxUploadBytes = maxUploadBytes,
                                ) {
                                    Either.Right(
                                        run {
                                            val created =
                                                if (tempDir != null) {
                                                    Files.createDirectories(tempDir)
                                                    Files.createTempFile(tempDir, "miru-tautulli-", ".db")
                                                } else {
                                                    Files.createTempFile("miru-tautulli-", ".db")
                                                }
                                            created.also { tempFile = it }
                                        },
                                    )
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
                                                .tryAcquire("Tautulli import", "tautulli-direct:${UUID.randomUUID()}")
                                                .bind()
                                    }
                                    withBackgroundWritePriority {
                                        tautulliImporterService
                                            .import(
                                                file = parsedUpload.file,
                                                options =
                                                    TautulliImportOptions(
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
                                Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
                            }
                        }
                    }
                    }
                }
            }

            if (tautulliImportJobManager != null) {
                leaderOnly(
                    leadershipState = leadershipState,
                    detail = "Tautulli import jobs are temporarily unavailable while this instance is standing by " +
                        "during a rolling update; please retry shortly.",
                ) {
                    tautulliChunkedImportRoutes(tautulliImportJobManager, probeRateLimiter)
                }
            }

            if (jellystatImporterService != null || jellystatImportJobManager != null) {
                jellystatImportRoutes(
                    directImporter = jellystatImporterService,
                    jobManager = jellystatImportJobManager,
                    watchedThresholdPercent = watchedThresholdPercent,
                    maxUploadBytes = maxUploadBytes,
                    importCoordinator = importCoordinator,
                    leadershipState = leadershipState,
                    tempDir = tempDir,
                )
            }

            if (tracearrImportJobManager != null) {
                tracearrImportRoutes(
                    jobManager = tracearrImportJobManager,
                    probeRateLimiter = probeRateLimiter,
                    leadershipState = leadershipState,
                )
            }

            if (streamystatsImporterService != null || streamystatsImportJobManager != null) {
                streamystatsImportRoutes(
                    directImporter = streamystatsImporterService,
                    jobManager = streamystatsImportJobManager,
                    watchedThresholdPercent = watchedThresholdPercent,
                    maxUploadBytes = maxUploadBytes,
                    importCoordinator = importCoordinator,
                    leadershipState = leadershipState,
                    tempDir = tempDir,
                )
            }

            if (serverHistoryImportJobManager != null) {
                serverHistoryImportRoutes(
                    jobManager = serverHistoryImportJobManager,
                    probeRateLimiter = probeRateLimiter,
                    leadershipState = leadershipState,
                )
            }

            if (duplicateReconciliationJobManager != null) {
                duplicateReconciliationRoutes(
                    jobManager = duplicateReconciliationJobManager,
                    probeRateLimiter = probeRateLimiter,
                    leadershipState = leadershipState,
                )
            }

            if (playbackReportingImporterService != null) {
                playbackReportingDirectUploadRoute(
                    importerService = playbackReportingImporterService,
                    watchedThresholdPercent = watchedThresholdPercent,
                    maxUploadBytes = maxUploadBytes,
                    importCoordinator = importCoordinator,
                    leadershipState = leadershipState,
                    tempDir = tempDir,
                )
            }

            if (playbackReportingImportJobManager != null) {
                playbackReportingChunkedImportRoutes(
                    jobManager = playbackReportingImportJobManager,
                    leadershipState = leadershipState,
                )
            }
        }
    }
}

@Suppress("LongMethod")
private fun Route.duplicateReconciliationRoutes(
    jobManager: DuplicateReconciliationJobPort,
    probeRateLimiter: AdminProbeRateLimiter,
    leadershipState: LeadershipState,
) {
    route("/reconcile") {
        leaderOnly(
            leadershipState = leadershipState,
            detail = "Duplicate reconciliation is temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            post("/preview") {
                val request = call.receive<StartReconcilePreviewRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        probeRateLimiter.checkAndRecord("reconcile-preview", principal.accountId).bind()
                        jobManager.startPreview(request, actorAccountId = principal.interactiveAccountIdOrNull()).bind()
                    }
                call.respondEither(result, HttpStatusCode.Accepted)
            }

            get("/previews/{previewId}") {
                val previewId = call.parameters["previewId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (previewId == null) {
                    call.respondError(
                        MiruError.ValidationError("previewId is required", fieldErrors = mapOf("previewId" to "is required")),
                    )
                    return@get
                }
                call.respondEither(jobManager.getPreview(previewId))
            }

            get("/previews/{previewId}/pairs") {
                val previewId = call.parameters["previewId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (previewId == null) {
                    call.respondError(
                        MiruError.ValidationError("previewId is required", fieldErrors = mapOf("previewId" to "is required")),
                    )
                    return@get
                }
                val rawOffset = call.request.queryParameters["offset"]?.trim()?.takeIf { it.isNotEmpty() }
                val offset =
                    if (rawOffset == null) {
                        0
                    } else {
                        rawOffset.toIntOrNull()?.takeIf { it >= 0 }
                            ?: run {
                                call.respondError(
                                    MiruError.ValidationError(
                                        "offset must be a non-negative integer",
                                        fieldErrors = mapOf("offset" to "must be >= 0"),
                                    ),
                                )
                                return@get
                            }
                    }
                val rawLimit = call.request.queryParameters["limit"]?.trim()?.takeIf { it.isNotEmpty() }
                val limit =
                    if (rawLimit == null) {
                        DEFAULT_RECONCILE_PAIRS_LIMIT
                    } else {
                        rawLimit.toIntOrNull()?.takeIf { it in 1..MAX_RECONCILE_PAIRS_LIMIT }
                            ?: run {
                                call.respondError(
                                    MiruError.ValidationError(
                                        "limit must be between 1 and $MAX_RECONCILE_PAIRS_LIMIT",
                                        fieldErrors = mapOf("limit" to "must be between 1 and $MAX_RECONCILE_PAIRS_LIMIT"),
                                    ),
                                )
                                return@get
                            }
                    }
                call.respondEither(jobManager.listPreviewPairs(previewId, offset = offset, limit = limit))
            }

            delete("/previews/{previewId}") {
                val previewId = call.parameters["previewId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (previewId == null) {
                    call.respondError(
                        MiruError.ValidationError("previewId is required", fieldErrors = mapOf("previewId" to "is required")),
                    )
                    return@delete
                }
                jobManager.cancelOrDeletePreview(previewId).fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { call.respond(HttpStatusCode.NoContent) },
                )
            }

            post("/apply") {
                val request = call.receive<StartReconcileApplyRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        probeRateLimiter.checkAndRecord("reconcile-apply", principal.accountId).bind()
                        jobManager
                            .startApply(
                                request = request,
                                actorAccountId = principal.accountId,
                                actorUsername = principal.username,
                                notifyAccountId = principal.interactiveAccountIdOrNull(),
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
                call.respondEither(jobManager.getApplyJob(jobId))
            }

            delete("/jobs/{jobId}") {
                val jobId = call.parameters["jobId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (jobId == null) {
                    call.respondError(
                        MiruError.ValidationError("jobId is required", fieldErrors = mapOf("jobId" to "is required")),
                    )
                    return@delete
                }
                jobManager.cancelOrDeleteApplyJob(jobId).fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { call.respond(HttpStatusCode.NoContent) },
                )
            }
        }
    }
}

private fun Route.serverHistoryImportRoutes(
    jobManager: ServerHistoryImportJobPort,
    probeRateLimiter: AdminProbeRateLimiter,
    leadershipState: LeadershipState,
) {
    route("/servers/{serverRef}") {
        get("/preflight") {
            val serverRef = call.parameters["serverRef"]?.trim()?.takeIf { it.isNotEmpty() }
            if (serverRef == null) {
                call.respondError(
                    MiruError.ValidationError("serverRef is required", fieldErrors = mapOf("serverRef" to "is required")),
                )
                return@get
            }
            call.respondEither(jobManager.inspectPreflight(serverRef))
        }

        get("/sparse-count") {
            val serverRef = call.parameters["serverRef"]?.trim()?.takeIf { it.isNotEmpty() }
            if (serverRef == null) {
                call.respondError(
                    MiruError.ValidationError("serverRef is required", fieldErrors = mapOf("serverRef" to "is required")),
                )
                return@get
            }
            call.respondEither(jobManager.countSparseNativePlays(serverRef))
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Media server history import jobs are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            post("/jobs") {
                val serverRef = call.parameters["serverRef"]?.trim()?.takeIf { it.isNotEmpty() }
                if (serverRef == null) {
                    call.respondError(
                        MiruError.ValidationError("serverRef is required", fieldErrors = mapOf("serverRef" to "is required")),
                    )
                    return@post
                }
                val request = call.receive<StartServerHistoryImportRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        probeRateLimiter.checkAndRecord("server-history-job", principal.accountId).bind()
                        jobManager.startJob(serverRef, request, actorAccountId = principal.interactiveAccountIdOrNull()).bind()
                    }
                call.respondEither(result, HttpStatusCode.Accepted)
            }

            get("/jobs/{jobId}") {
                val serverRef = call.parameters["serverRef"]?.trim()?.takeIf { it.isNotEmpty() }
                val jobId = call.parameters["jobId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (serverRef == null || jobId == null) {
                    call.respondError(
                        MiruError.ValidationError(
                            "serverRef and jobId are required",
                            fieldErrors =
                                buildMap {
                                    if (serverRef == null) put("serverRef", "is required")
                                    if (jobId == null) put("jobId", "is required")
                                },
                        ),
                    )
                    return@get
                }
                call.respondEither(jobManager.getJob(serverRef, jobId))
            }

            delete("/jobs/{jobId}") {
                val serverRef = call.parameters["serverRef"]?.trim()?.takeIf { it.isNotEmpty() }
                val jobId = call.parameters["jobId"]?.trim()?.takeIf { it.isNotEmpty() }
                if (serverRef == null || jobId == null) {
                    call.respondError(
                        MiruError.ValidationError(
                            "serverRef and jobId are required",
                            fieldErrors =
                                buildMap {
                                    if (serverRef == null) put("serverRef", "is required")
                                    if (jobId == null) put("jobId", "is required")
                                },
                        ),
                    )
                    return@delete
                }
                jobManager.cancelOrDeleteJob(serverRef, jobId).fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { call.respond(HttpStatusCode.NoContent) },
                )
            }
        }
    }
}

private fun Route.tracearrImportRoutes(
    jobManager: TracearrImportJobPort,
    probeRateLimiter: AdminProbeRateLimiter,
    leadershipState: LeadershipState,
) {
    route("/tracearr") {
        leaderOnly(
            leadershipState = leadershipState,
            detail = "Tracearr import inspection and jobs are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            post("/inspect") {
                val request = call.receive<InspectTracearrRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        probeRateLimiter.checkAndRecord("tracearr-inspect", principal.accountId).bind()
                        jobManager.inspect(request).bind()
                    }
                call.respondEither(result)
            }

            post("/jobs") {
                val request = call.receive<StartTracearrImportRequest>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        probeRateLimiter.checkAndRecord("tracearr-job", principal.accountId).bind()
                        jobManager.startJob(request, actorAccountId = principal.interactiveAccountIdOrNull()).bind()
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
    }
}

private fun Route.tautulliChunkedImportRoutes(
    jobManager: TautulliImportJobPort,
    probeRateLimiter: AdminProbeRateLimiter,
) {
    route("/tautulli") {
        post("/api/jobs") {
            val request = call.receive<StartTautulliApiImportRequest>()
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    probeRateLimiter.checkAndRecord("tautulli-api-job", principal.accountId).bind()
                    jobManager.startApiJob(request, actorAccountId = principal.interactiveAccountIdOrNull()).bind()
                }
            call.respondEither(result, HttpStatusCode.Accepted)
        }

        post("/uploads") {
            val request = call.receive<CreateTautulliUploadRequest>()
            val result =
                jobManager.createUpload(
                    fileName = request.fileName,
                    contentEncoding = request.contentEncoding,
                    totalSizeBytes = request.totalSizeBytes,
                )
            call.respondEither(result, HttpStatusCode.Created)
        }

        routeBodyLimit(maxBytes = TAUTULLI_MAX_CHUNK_BYTES + TAUTULLI_CHUNK_OVERHEAD_BYTES) {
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

        registerTautulliRunUploadRoute(jobManager)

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

private fun Route.registerTautulliRunUploadRoute(jobManager: TautulliImportJobPort) {
    post("/uploads/{uploadId}/run") {
        val uploadId = call.parameters["uploadId"]?.trim()?.takeIf { it.isNotEmpty() }
        if (uploadId == null) {
            call.respondError(
                MiruError.ValidationError("uploadId is required", fieldErrors = mapOf("uploadId" to "is required")),
            )
            return@post
        }
        val request = call.receive<RunTautulliImportRequest>()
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

internal data class ParsedMultipartUpload(
    val file: Path,
    val formDryRun: Boolean?,
    val formServerId: String?,
    val formUpgradeSparsePlays: Boolean? = null,
    val formDeduplicateExistingPlays: Boolean? = null,
)

/**
 * Reads the multipart body part by part. It stops at a size error, so that an oversized file is not
 * drained to its end before Miru answers.
 */
@Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
internal suspend fun readMultipartUpload(
    multipart: MultiPartData,
    maxUploadBytes: Long,
    uploadTooLarge: (Long) -> MiruError.PayloadTooLarge = ::tautulliUploadTooLarge,
    tempFileSupplier: suspend () -> Either<MiruError, Path>,
): Either<MiruError, ParsedMultipartUpload> {
    var tempFile: Path? = null
    var bytesWritten = 0L
    var hasFilePart = false
    var formDryRun: Boolean? = null
    var formServerId: String? = null
    var formUpgradeSparsePlays: Boolean? = null
    var formDeduplicateExistingPlays: Boolean? = null
    var uploadError: MiruError? = null
    var partCount = 0

    try {
        // Other errors still read (and discard) the remaining parts, so the client can finish sending.
        while (uploadError !is MiruError.PayloadTooLarge) {
            val part = multipart.readPart() ?: break
            try {
                if (uploadError != null) continue
                partCount++
                if (partCount > MAX_MULTIPART_PARTS) {
                    uploadError =
                        MiruError.ValidationError(
                            message = "Multipart upload exceeds maximum supported part count ($MAX_MULTIPART_PARTS)",
                            fieldErrors = mapOf("multipart" to "must contain at most $MAX_MULTIPART_PARTS parts"),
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
                                    copyPartWithLimit(part, target, maxUploadBytes, uploadTooLarge).fold(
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
                            "dryRun" -> {
                                parseBooleanValue("dryRun", fieldValue, message = "Invalid parameter 'dryRun'").fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formDryRun = it },
                                )
                            }

                            "serverId" -> {
                                formServerId = fieldValue.trim().takeIf { it.isNotEmpty() }
                            }

                            "upgradeSparsePlays" -> {
                                parseBooleanValue(
                                    name = "upgradeSparsePlays",
                                    raw = fieldValue,
                                    message = "Invalid parameter 'upgradeSparsePlays'",
                                ).fold(
                                    ifLeft = { uploadError = it },
                                    ifRight = { formUpgradeSparsePlays = it },
                                )
                            }

                            "deduplicateExistingPlays" -> {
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
                    }

                    else -> Unit
                }
            } finally {
                part.release()
            }
        }
    } catch (e: IOException) {
        uploadError = multipartLimitError(e, maxUploadBytes, uploadTooLarge) ?: throw e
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
        ParsedMultipartUpload(
            file = file,
            formDryRun = formDryRun,
            formServerId = formServerId,
            formUpgradeSparsePlays = formUpgradeSparsePlays,
            formDeduplicateExistingPlays = formDeduplicateExistingPlays,
        )
    }
}

/**
 * The 413 for an [IOException] that Ktor's multipart parser throws once a part exceeds
 * `formFieldLimit`, or null for any other failure, which must stay a 500.
 */
fun multipartLimitError(
    error: IOException,
    maxUploadBytes: Long,
    uploadTooLarge: (Long) -> MiruError.PayloadTooLarge = ::tautulliUploadTooLarge,
): MiruError.PayloadTooLarge? {
    val limitExceeded =
        generateSequence<Throwable>(error) { it.cause }.any { cause ->
            val message = cause.message.orEmpty()
            message.contains("limit", ignoreCase = true) && message.contains("exceeded", ignoreCase = true)
        }
    return if (limitExceeded) uploadTooLarge(maxUploadBytes) else null
}

private suspend fun copyPartWithLimit(
    part: PartData.FileItem,
    target: Path,
    maxUploadBytes: Long,
    uploadTooLarge: (Long) -> MiruError.PayloadTooLarge = ::tautulliUploadTooLarge,
): Either<MiruError, Long> =
    either {
        var totalBytes = 0L
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        val channel = part.provider()

        Files.newOutputStream(target).use { output ->
            while (!channel.isClosedForRead) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                totalBytes += read
                ensure(totalBytes <= maxUploadBytes) { uploadTooLarge(maxUploadBytes) }
                output.write(buffer, 0, read)
            }
        }
        totalBytes
    }

internal fun ByteReadChannel.asImportChunkReader(): ImportChunkReader = KtorByteReadChannelChunkReader(this)

private class KtorByteReadChannelChunkReader(
    private val channel: ByteReadChannel,
) : ImportChunkReader {
    override val isClosedForRead: Boolean
        get() = channel.isClosedForRead

    override suspend fun readAvailable(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ): Int = channel.readAvailable(dst, offset, length)
}
