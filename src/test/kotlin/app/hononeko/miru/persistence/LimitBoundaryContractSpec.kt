package app.hononeko.miru.persistence

import app.hononeko.miru.auth.Argon2Params
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.GuardrailsConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StreamTerminationAuditRecord
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditFilter
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.repository.ExposedWebhookTargetRepository
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.service.LibraryQueryService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

private const val MILLIS_PER_DAY = 86_400_000L
private const val PLAYS = 3

private class LimitContext(
    handle: DatabaseHandle,
) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val apiKeys = ExposedApiKeyRepository(handle)
    val audit = ExposedStreamTerminationAuditRepository(handle)
    val webhookTargets = ExposedWebhookTargetRepository(handle)
    val deliveries = ExposedWebhookDeliveryRepository(handle)

    val authService =
        AuthService(
            accountRepository = accounts,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = apiKeys,
            userRepository = users,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "limit-boundary-session-secret-32-chars"),
        )

    suspend fun seedPlays() {
        servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
        users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
        repeat(PLAYS) { index ->
            history
                .insert(
                    sampleHistory(
                        id = "play-$index",
                        userId = "u-1",
                        ratingKey = "rk-$index",
                        startedAtMs = 1_000L + index,
                        stoppedAtMs = 2_000L + index,
                    ),
                ).shouldBeRight()
        }
    }
}

/**
 * The limits that the API enforces end in SQL: paging at the largest offsets and sizes that pass validation, and
 * text and numbers at their largest valid values, must behave the same on SQLite and PostgreSQL.
 */
fun limitBoundaryContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        lateinit var ctx: LimitContext

        beforeEach {
            val handle = handleProvider()
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM auth_accounts")
                    stmt.executeUpdate("DELETE FROM media_servers")
                    stmt.executeUpdate("DELETE FROM stream_termination_audit")
                    stmt.executeUpdate("DELETE FROM webhook_target_servers")
                    stmt.executeUpdate("DELETE FROM webhook_deliveries")
                    stmt.executeUpdate("DELETE FROM webhook_targets")
                }
            }
            ctx = LimitContext(handle)
        }

        historyPagingLimitTests { ctx }
        extremeValueLimitTests { ctx }
        textLengthLimitTests { ctx }
        webhookAndAuditLimitTests { ctx }
        libraryWindowLimitTests { ctx }
        idListLimitTests { ctx }
    }

private fun FunSpecRootScope.historyPagingLimitTests(ctxProvider: () -> LimitContext) {
    context("History paging limits at the database") {
        test("pages history at the smallest and largest page sizes and offsets the API accepts") {
            val ctx = ctxProvider()
            ctx.seedPlays()
            val service =
                HistoryQueryService(
                    historyReadRepository = ctx.history,
                    analyticsQueryRepository = ctx.history,
                    userRepository = ctx.users,
                )
            val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

            suspend fun page(
                page: Int,
                pageSize: Int,
            ) = service.queryHistory(admin, HistoryQueryParams(page = page, pageSize = pageSize)).shouldBeRight()

            page(1, 1).items.map { it.record.id } shouldContainExactly listOf("play-2")
            page(PLAYS, 1).items.map { it.record.id } shouldContainExactly listOf("play-0")
            page(PLAYS + 1, 1).items.shouldBeEmpty()
            page(1, 100).items shouldHaveSize PLAYS
            // The largest offset that is still an Int
            page(Int.MAX_VALUE, 1).let { last ->
                last.items.shouldBeEmpty()
                last.totalCount shouldBe PLAYS.toLong()
                last.totalPages shouldBe PLAYS
            }
            service
                .queryHistory(admin, HistoryQueryParams(page = Int.MAX_VALUE, pageSize = 2))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "page"

            // Tautulli's get_history passes its start and length straight through
            ctx.history.query(HistoryFilter(limit = 0)).shouldBeRight().let {
                it.items.shouldBeEmpty()
                it.totalCount shouldBe PLAYS.toLong()
            }
            ctx.history.query(HistoryFilter(limit = 1_000, offset = Int.MAX_VALUE)).shouldBeRight().let {
                it.items.shouldBeEmpty()
                it.totalCount shouldBe PLAYS.toLong()
            }
            ctx.history
                .query(HistoryFilter(startedFromMs = Long.MIN_VALUE, startedBeforeMs = Long.MAX_VALUE))
                .shouldBeRight()
                .totalCount shouldBe PLAYS.toLong()
        }
    }
}

private fun FunSpecRootScope.extremeValueLimitTests(ctxProvider: () -> LimitContext) {
    context("Largest values at the database") {
        test("keeps the largest valid numbers of a play and reads them back unchanged") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            ctx.users.upsert(sampleUser(id = "u-1", serverId = "srv-1")).shouldBeRight()
            val base = sampleHistory(id = "play-max", userId = "u-1", ratingKey = "rk-max")
            val extreme =
                base.copy(
                    media = base.media.copy(durationMs = Long.MAX_VALUE, parentIndex = Int.MAX_VALUE, mediaIndex = Int.MAX_VALUE),
                    viewOffsetMs = Long.MAX_VALUE,
                    watchedDurationSec = Int.MAX_VALUE,
                    pausedDurationSec = Int.MAX_VALUE,
                    completionPercent = 100.0,
                    streamTech = base.streamTech.copy(bandwidthKbps = Int.MAX_VALUE),
                    startedAtMs = 0L,
                    stoppedAtMs = Long.MAX_VALUE,
                )
            ctx.history.insert(extreme).shouldBeRight()
            val stored = ctx.history.findById("play-max").shouldBeRight().shouldNotBeNull()
            stored.media.durationMs shouldBe Long.MAX_VALUE
            stored.media.parentIndex shouldBe Int.MAX_VALUE
            stored.media.mediaIndex shouldBe Int.MAX_VALUE
            stored.viewOffsetMs shouldBe Long.MAX_VALUE
            stored.watchedDurationSec shouldBe Int.MAX_VALUE
            stored.pausedDurationSec shouldBe Int.MAX_VALUE
            stored.streamTech.bandwidthKbps shouldBe Int.MAX_VALUE
            stored.stoppedAtMs shouldBe Long.MAX_VALUE
        }
    }
}

private fun FunSpecRootScope.textLengthLimitTests(ctxProvider: () -> LimitContext) {
    context("Longest text at the database") {
        test("stores accounts, display names and API key names at their longest, also in characters outside ASCII") {
            val ctx = ctxProvider()
            val username = "u".repeat(AuthService.MAX_USERNAME_LENGTH)
            // Two UTF-16 units each, as String.length counts them
            val displayName = "🌸".repeat(AuthService.MAX_DISPLAY_NAME_LENGTH / 2)
            val created =
                ctx.authService
                    .createAccount(username = username, password = "Valid-pass-123", displayName = displayName)
                    .shouldBeRight()
            val stored = ctx.accounts.findById(created.account.id).shouldBeRight().shouldNotBeNull()
            stored.username shouldBe username
            stored.displayName shouldBe displayName
            ctx.authService
                .createAccount(username = "named", password = "Valid-pass-123", displayName = displayName + "x")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val keyName = "名".repeat(AuthService.MAX_API_KEY_NAME_LENGTH)
            val key =
                ctx.authService
                    .createApiKey(accountId = created.account.id, name = keyName, role = MiruRole.USER, expiresAtMs = Long.MAX_VALUE)
                    .shouldBeRight()
            val storedKey = ctx.apiKeys.findById(key.record.id).shouldBeRight().shouldNotBeNull()
            storedKey.name shouldBe keyName
            storedKey.expiresAtMs shouldBe Long.MAX_VALUE
        }
    }
}

private fun FunSpecRootScope.webhookAndAuditLimitTests(ctxProvider: () -> LimitContext) {
    context("Webhook and audit limits at the database") {
        test("stores webhook targets at every largest value, and pages deliveries and the audit log at their limits") {
            val ctx = ctxProvider()
            val target =
                sampleWebhookTarget(id = "wh-max", name = "名".repeat(100), enabled = true, createdAtMs = 1_000L).copy(
                    url = "http://192.168.1.50/" + "a".repeat(2048 - 20),
                    authHeaderName = "X".repeat(128),
                    cooldownSeconds = WebhookTargetRecord.MAX_COOLDOWN_SECONDS,
                    concurrentStreamThreshold = WebhookTargetRecord.MAX_CONCURRENT_STREAM_THRESHOLD,
                    bufferingSpikeThreshold = WebhookTargetRecord.MAX_BUFFERING_SPIKE_THRESHOLD,
                    bufferingWindowSeconds = WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS,
                )
            ctx.webhookTargets.insert(target).shouldBeRight()
            ctx.webhookTargets.findById(target.id).shouldBeRight() shouldBe target

            val delivery =
                WebhookDeliveryRecord(
                    id = "del-max",
                    targetId = target.id,
                    targetName = target.name,
                    eventId = "evt-max",
                    eventType = "transcode.started",
                    status = WebhookDeliveryStatus.FAILED,
                    attemptCount = Int.MAX_VALUE,
                    httpStatus = 599,
                    durationMs = Int.MAX_VALUE,
                    errorMessage = "e".repeat(500),
                    createdAtMs = Long.MAX_VALUE,
                    completedAtMs = Long.MAX_VALUE,
                )
            ctx.deliveries.insert(delivery).shouldBeRight()
            ctx.deliveries
                .query(WebhookDeliveryFilter(limit = WebhookDeliveryFilter.MAX_LIMIT))
                .shouldBeRight()
                .items shouldContainExactly listOf(delivery)
            ctx.deliveries.query(WebhookDeliveryFilter(limit = 1, offset = Int.MAX_VALUE)).shouldBeRight().let {
                it.items.shouldBeEmpty()
                it.totalCount shouldBe 1L
            }

            val entry =
                StreamTerminationAuditRecord(
                    id = "aud-max",
                    createdAtMs = Long.MAX_VALUE,
                    sessionId = "s".repeat(256),
                    source = TerminationAuditSource.MANUAL,
                    action = TerminationAuditAction.TERMINATED,
                    actorName = "admin",
                    mediaTitle = "Film",
                    reason = "r".repeat(GuardrailsConfig.MAX_MESSAGE_LENGTH),
                )
            ctx.audit.insert(entry).shouldBeRight()
            ctx.audit.query(TerminationAuditFilter(limit = 100)).shouldBeRight().items shouldContainExactly listOf(entry)
            ctx.audit.query(TerminationAuditFilter(limit = 1, offset = Int.MAX_VALUE)).shouldBeRight().let {
                it.items.shouldBeEmpty()
                it.totalCount shouldBe 1L
            }
        }
    }
}

private fun FunSpecRootScope.libraryWindowLimitTests(ctxProvider: () -> LimitContext) {
    context("Library limits at the database") {
        test("answers library windows and stale media reports at their widest") {
            val ctx = ctxProvider()
            ctx.servers.upsert(sampleServer(id = "srv-1")).shouldBeRight()
            val section =
                LibrarySectionRecord(serverId = "srv-1", sectionKey = "1", title = "Movies", sectionType = "movie", updatedAtMs = 1_000L)
            ctx.library.upsertSection(section).shouldBeRight()
            val nowMs = 1_800_000_000_000L
            withClue("snapshots and growth over every millisecond") {
                ctx.library
                    .findSnapshots("srv-1", "1", limit = LibraryQueryService.MAX_STATS_LIMIT, fromMs = 0L, toMs = Long.MAX_VALUE)
                    .shouldBeRight()
                    .shouldBeEmpty()
                ctx.library
                    .findDailyGrowth("srv-1", "1", limit = LibraryQueryService.MAX_STATS_LIMIT, fromMs = 0L, toMs = Long.MAX_VALUE)
                    .shouldBeRight()
                    .shouldBeEmpty()
            }
            for (sort in StaleMediaSort.entries) {
                withClue("stale media sorted $sort, unwatched for the longest allowed time") {
                    ctx.library
                        .findStaleMedia(
                            serverId = "srv-1",
                            sectionKey = "1",
                            unwatchedCutoffMs = nowMs - LibraryQueryService.MAX_STALE_UNWATCHED_DAYS * MILLIS_PER_DAY,
                            sort = sort,
                            limit = LibraryQueryService.MAX_STALE_LIMIT,
                        ).shouldBeRight()
                        .totalStaleCount shouldBe 0
                }
            }
        }
    }
}

private fun FunSpecRootScope.idListLimitTests(ctxProvider: () -> LimitContext) {
    context("ID-list count limits at the database") {
        test("accepts linkedMediaUserIds at MAX_LINKED_MEDIA_USER_IDS and rejects one past it across account flows") {
            val ctx = ctxProvider()
            val maxLinks = AuthService.MAX_LINKED_MEDIA_USER_IDS
            val allUserIds =
                (1..maxLinks)
                    .map { i ->
                        val serverId = "srv-cap-$i"
                        val userId = "u-cap-$i"
                        ctx.servers.upsert(sampleServer(id = serverId, machineId = "machine-cap-$i")).shouldBeRight()
                        ctx.users
                            .upsert(sampleUser(id = userId, serverId = serverId, externalUserId = "ext-$i", username = "user$i"))
                            .shouldBeRight()
                        userId
                    }.toSet()
            val overLimitIds = (1..(maxLinks + 1)).map { "u-cap-$it" }.toSet()

            // createAccount: at limit succeeds; one past limit returns 400 ValidationError before lookup
            ctx.authService
                .createAccount("at-limit", "Strong-pass-1234", linkedMediaUserIds = allUserIds)
                .shouldBeRight()
                .linkedMediaUserIds shouldHaveSize maxLinks
            ctx.authService
                .createAccount("over-limit", "Strong-pass-1234", linkedMediaUserIds = overLimitIds)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"

            // setLinkedMediaUsers: one past limit fails before lookup
            val account =
                ctx.authService
                    .createAccount("relink-target", "Strong-pass-1234")
                    .shouldBeRight()
                    .account
            ctx.authService
                .setLinkedMediaUsers(account.id, overLimitIds)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"

            // createUnclaimedProfile: one past limit fails even with duplicate entries
            val overLimitDuplicates = List(maxLinks + 1) { "u-cap-1" }
            ctx.authService
                .createUnclaimedProfile("Too Many Links", overLimitDuplicates)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors shouldContainKey "linkedMediaUserIds"
        }

        test("executes history IN-list filters at the 100-ID Tautulli boundary on SQLite and PostgreSQL") {
            val ctx = ctxProvider()
            ctx.seedPlays()
            val hundredUserIds = setOf("u-1") + (2..100).map { "u-missing-$it" }
            val hundredRatingKeys = setOf("rk-0") + (2..100).map { "rk-missing-$it" }
            val hundredSections = setOf("sec-1") + (2..100).map { "sec-missing-$it" }

            val page =
                ctx.history
                    .query(
                        HistoryFilter(
                            serverId = "srv-1",
                            userIds = hundredUserIds,
                            ratingKeys = hundredRatingKeys,
                            librarySectionKeys = hundredSections,
                        ),
                    ).shouldBeRight()
            page.items.map { it.id } shouldContainExactly listOf("play-0")
        }
    }
}
