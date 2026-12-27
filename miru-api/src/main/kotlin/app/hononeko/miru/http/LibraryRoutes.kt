package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.service.LibrarySyncTrigger
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.Parameters
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private val SECTION_KEY_REGEX = Regex("^[A-Za-z0-9_-]+$")

fun Route.libraryRoutes(
    libraryQueryService: LibraryQueryService,
    librarySyncTrigger: LibrarySyncTrigger?,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
) {
    route("/api/v1/libraries") {
        requireAuth {
            registerLibraryReadRoutes(libraryQueryService)
        }

        requireAdmin {
            registerLibraryAdminRoutes(libraryQueryService)

            if (librarySyncTrigger != null) {
                leaderOnly(
                    leadershipState = leadershipState,
                    detail = "Library sync is temporarily unavailable while this instance is standing by " +
                        "during a rolling update; please retry shortly.",
                ) {
                    post("/sync") {
                        val query = call.request.queryParameters
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val deep = parseOptionalBooleanParam(query, "deep", defaultValue = true).bind()
                                val sectionKey = parseOptionalSectionKeyParam(query, "sectionKey").bind()
                                val serverId = query["serverId"]?.trim()?.takeIf { it.isNotEmpty() }
                                val syncResult =
                                    librarySyncTrigger.triggerSync(
                                        deep = deep,
                                        sectionKey = sectionKey,
                                        serverId = serverId,
                                    )
                                emitLibrarySyncNotification(
                                    emitter = userNotificationEmitter,
                                    accountId = principal.interactiveAccountIdOrNull(),
                                    serverId = serverId,
                                    result = syncResult,
                                )
                                syncResult.bind().toResponse()
                            }
                        call.respondEither(result)
                    }
                }
            }
        }
    }
}

private fun emitLibrarySyncNotification(
    emitter: UserNotificationEmitter,
    accountId: String?,
    serverId: String?,
    result: Either<MiruError, LibrarySyncSummary>,
) {
    if (accountId == null) return
    val dedupeKey = "libraries:sync:${serverId ?: "all"}"
    val nowMs = System.currentTimeMillis()
    result.fold(
        ifLeft = { error ->
            if (error !is MiruError.ValidationError && error !is MiruError.NotFound && error !is MiruError.Conflict) {
                emitter.emit(
                    UserNotification(
                        targetAccountId = accountId,
                        kind = UserNotificationKind.LIBRARY_SYNC_FAILED,
                        severity = UserNotificationSeverity.ERROR,
                        title = "Library sync failed",
                        detail = error.toProblemDetails().detail,
                        dedupeKey = dedupeKey,
                        inlineScope = "libraries:sync",
                        actionHref = "/libraries",
                        actionLabel = "View libraries",
                        createdAtMs = nowMs,
                    ),
                )
            }
        },
        ifRight = { summary ->
            val sectionsLabel = if (summary.syncedSections == 1) "section" else "sections"
            val itemsLabel = if (summary.totalItemsSynced == 1) "item" else "items"
            val hasFailures = summary.failedSections > 0
            val syncChannels =
                if (summary.mode == LibrarySyncMode.DEEP || hasFailures) {
                    NotificationChannel.IN_APP_AND_PUSH
                } else {
                    NotificationChannel.IN_APP_ONLY
                }
            val failedSuffix =
                if (hasFailures) {
                    val failedLabel = if (summary.failedSections == 1) "section" else "sections"
                    "; ${summary.failedSections} $failedLabel failed"
                } else {
                    ""
                }
            emitter.emit(
                UserNotification(
                    targetAccountId = accountId,
                    kind = UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                    severity = if (hasFailures) UserNotificationSeverity.WARNING else UserNotificationSeverity.SUCCESS,
                    title = if (hasFailures) "Library sync completed with warnings" else "Libraries synced",
                    detail =
                        "Synced ${summary.syncedSections} $sectionsLabel " +
                            "(${summary.totalItemsSynced} $itemsLabel)$failedSuffix",
                    dedupeKey = dedupeKey,
                    inlineScope = "libraries:sync",
                    actionHref = "/libraries",
                    actionLabel = "View libraries",
                    createdAtMs = nowMs,
                    channels = syncChannels,
                ),
            )
        },
    )
}

private fun Route.registerLibraryReadRoutes(libraryQueryService: LibraryQueryService) {
    get {
        val query = call.request.queryParameters
        val serverId = query["serverId"]
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val includeStats = parseOptionalBooleanParam(query, "includeStats", defaultValue = false).bind()
                val listed =
                    libraryQueryService
                        .listLibrariesWithBundles(
                            principal = principal,
                            serverId = serverId,
                            includeStats = includeStats,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                LibraryListResponse(
                    libraries =
                        listed.sections.map { section ->
                            val sectionKeyPair = section.serverId to section.sectionKey
                            section.toResponse(
                                server = serversById[section.serverId],
                                bundleId = listed.bundleIdBySection[sectionKeyPair],
                                playStats = listed.playStatsBySection[sectionKeyPair],
                            )
                        },
                    bundles = listed.bundles.map { it.toResponse() },
                )
            }
        call.respondEither(result)
    }

    get("/recent") {
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val limit =
                    parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_CROSS_LIBRARY_RECENT_LIMIT).bind()
                val bundled = parseOptionalBooleanParam(query, "bundled", defaultValue = true).bind()
                val serverId = query["serverId"]
                val recent =
                    libraryQueryService
                        .getRecentlyAddedAcrossLibraries(
                            principal = principal,
                            serverId = serverId,
                            limit = limit,
                            bundled = bundled,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                recent.toResponse(serversById)
            }
        call.respondEither(result)
    }

    registerLibraryBundleReadRoutes(libraryQueryService)
    registerLibrarySectionReadRoutes(libraryQueryService)
}

private fun Route.registerLibrarySectionReadRoutes(libraryQueryService: LibraryQueryService) {
    get("/{id}") {
        val sectionId = call.parameters["id"].orEmpty()
        val serverId = call.request.queryParameters["serverId"]
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val section =
                    libraryQueryService
                        .getLibrarySection(
                            principal = principal,
                            sectionId = sectionId,
                            serverId = serverId,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                section.toResponse(serversById[section.serverId])
            }
        call.respondEither(result)
    }

    get("/{id}/stats") {
        val sectionId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val fromMs = parseOptionalLongParam(query, "from").bind()
                val toMs = parseOptionalLongParam(query, "to").bind()
                val limit =
                    parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_STATS_LIMIT).bind()
                val serverId = query["serverId"]
                val stats =
                    libraryQueryService
                        .getLibraryStats(
                            principal = principal,
                            sectionId = sectionId,
                            serverId = serverId,
                            fromMs = fromMs,
                            toMs = toMs,
                            limit = limit,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                stats.toResponse(serversById[stats.section.serverId])
            }
        call.respondEither(result)
    }

    get("/{id}/recent") {
        val sectionId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val limit =
                    parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_RECENT_LIMIT).bind()
                val serverId = query["serverId"]
                val recent =
                    libraryQueryService
                        .getRecentlyAdded(
                            principal = principal,
                            sectionId = sectionId,
                            serverId = serverId,
                            limit = limit,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                recent.toResponse(serversById[recent.section.serverId])
            }
        call.respondEither(result)
    }
}

private fun Route.registerLibraryBundleReadRoutes(libraryQueryService: LibraryQueryService) {
    get("/bundles/{id}") {
        val bundleId = call.parameters["id"].orEmpty()
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val detail = libraryQueryService.getBundleDetail(principal = principal, bundleId = bundleId).bind()
                val serversById = libraryQueryService.loadServersById()
                detail.toResponse(serversById)
            }
        call.respondEither(result)
    }

    get("/bundles/{id}/recent") {
        val bundleId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val limit = parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_RECENT_LIMIT).bind()
                val recent =
                    libraryQueryService
                        .getBundleRecent(principal = principal, bundleId = bundleId, limit = limit)
                        .bind()
                val serversById = libraryQueryService.loadServersById()
                recent.toResponse(serversById)
            }
        call.respondEither(result)
    }
}

private fun Route.registerLibraryAdminRoutes(libraryQueryService: LibraryQueryService) {
    get("/hygiene") {
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val unwatchedDays =
                    parseOptionalIntParam(
                        query,
                        "unwatchedDays",
                        LibraryQueryService.DEFAULT_STALE_UNWATCHED_DAYS,
                    ).bind()
                val bundled = parseOptionalBooleanParam(query, "bundled", defaultValue = true).bind()
                val serverId = query["serverId"]
                val summary =
                    libraryQueryService
                        .getHygieneSummary(
                            principal = principal,
                            serverId = serverId,
                            unwatchedDays = unwatchedDays,
                            bundled = bundled,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                summary.toResponse(serversById)
            }
        call.respondEitherStreaming(result)
    }

    get("/storage-roi") {
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val bundled = parseOptionalBooleanParam(query, "bundled", defaultValue = true).bind()
                libraryQueryService
                    .getStorageRoiEncoded(
                        principal = principal,
                        serverId = query["serverId"],
                        rangeRaw = query["range"],
                        bundled = bundled,
                    ).bind()
            }
        call.respondCachedStats(result)
    }

    registerLibraryBundleAdminRoutes(libraryQueryService)

    get("/{id}/storage-roi") {
        val sectionId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                libraryQueryService
                    .getSectionStorageRoiEncoded(
                        principal = principal,
                        sectionId = sectionId,
                        serverId = query["serverId"],
                        rangeRaw = query["range"],
                    ).bind()
            }
        call.respondCachedStats(result)
    }

    get("/{id}/stale") {
        val sectionId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val unwatchedDays =
                    parseOptionalIntParam(
                        query,
                        "unwatchedDays",
                        LibraryQueryService.DEFAULT_STALE_UNWATCHED_DAYS,
                    ).bind()
                val limit =
                    parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_STALE_LIMIT).bind()
                val offset = parseOptionalIntParam(query, "offset", 0).bind()
                val sort = query["sort"]
                val serverId = query["serverId"]
                val stale =
                    libraryQueryService
                        .getStaleMedia(
                            principal = principal,
                            sectionId = sectionId,
                            serverId = serverId,
                            unwatchedDays = unwatchedDays,
                            sortRaw = sort,
                            limit = limit,
                            offset = offset,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                stale.toResponse(serversById[stale.section.serverId])
            }
        call.respondEitherStreaming(result)
    }
}

private fun Route.registerLibraryBundleAdminRoutes(libraryQueryService: LibraryQueryService) {
    get("/bundles/{id}/storage-roi") {
        val bundleId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                libraryQueryService
                    .getBundleStorageRoiEncoded(
                        principal = principal,
                        bundleId = bundleId,
                        rangeRaw = query["range"],
                    ).bind()
            }
        call.respondCachedStats(result)
    }

    get("/bundles/{id}/stale") {
        val bundleId = call.parameters["id"].orEmpty()
        val query = call.request.queryParameters
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val unwatchedDays =
                    parseOptionalIntParam(
                        query,
                        "unwatchedDays",
                        LibraryQueryService.DEFAULT_STALE_UNWATCHED_DAYS,
                    ).bind()
                val limit =
                    parseOptionalIntParam(query, "limit", LibraryQueryService.DEFAULT_STALE_LIMIT).bind()
                val offset = parseOptionalIntParam(query, "offset", 0).bind()
                val sort = query["sort"]
                val stale =
                    libraryQueryService
                        .getBundleStaleMedia(
                            principal = principal,
                            bundleId = bundleId,
                            unwatchedDays = unwatchedDays,
                            sortRaw = sort,
                            limit = limit,
                            offset = offset,
                        ).bind()
                val serversById = libraryQueryService.loadServersById()
                stale.toResponse(serversById)
            }
        call.respondEitherStreaming(result)
    }
}

private fun parseOptionalLongParam(
    params: Parameters,
    name: String,
): Either<MiruError.ValidationError, Long?> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        raw.toLongOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid query parameter '$name'",
                    fieldErrors = mapOf(name to "must be a valid 64-bit integer"),
                ),
            )
    }

private fun parseOptionalIntParam(
    params: Parameters,
    name: String,
    defaultValue: Int,
): Either<MiruError.ValidationError, Int> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either defaultValue
        raw.toIntOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid query parameter '$name'",
                    fieldErrors = mapOf(name to "must be a valid integer"),
                ),
            )
    }

private fun parseOptionalBooleanParam(
    params: Parameters,
    name: String,
    defaultValue: Boolean,
): Either<MiruError.ValidationError, Boolean> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either defaultValue
        when (raw.lowercase()) {
            "true" -> true
            "false" -> false
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid query parameter '$name'",
                        fieldErrors = mapOf(name to "must be 'true' or 'false'"),
                    ),
                )
        }
    }

private fun parseOptionalSectionKeyParam(
    params: Parameters,
    name: String,
): Either<MiruError.ValidationError, String?> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        ensure(SECTION_KEY_REGEX.matches(raw)) {
            MiruError.ValidationError(
                message = "Invalid query parameter '$name'",
                fieldErrors = mapOf(name to "must be a non-empty alphanumeric section key"),
            )
        }
        raw
    }
