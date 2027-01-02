package app.hononeko.miru.http

import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.http.auth.installMiruAuthForTests
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaItemDetailedStatsRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.persistence.model.ApiKeyAuthContext
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountAvatarRecord
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import arrow.core.Either
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private class StubMediaServerRepo(
    private val servers: List<MediaServerRecord>,
) : MediaServerRepository {
    override suspend fun upsert(server: MediaServerRecord) = Either.Right(server)

    override suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(null)

    override suspend fun clearCredentials(id: String, updatedAtMs: Long): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(null)

    override suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(null)

    override suspend fun updateSlug(id: String, slug: String, updatedAtMs: Long): Either<MiruError.PersistenceError, MediaServerRecord?> =
        Either.Right(null)

    override suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        allowSelfLinking: app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> = Either.Right(null)

    override suspend fun findById(id: String) = Either.Right(servers.firstOrNull { it.id == id })

    override suspend fun findBySlug(slug: String) = Either.Right(servers.firstOrNull { it.slug == slug.lowercase() })

    override suspend fun findByIdOrSlug(ref: String) =
        Either.Right(servers.firstOrNull { it.id == ref } ?: servers.firstOrNull { it.slug == ref.lowercase() })

    override suspend fun findByMachineId(machineId: String) = Either.Right(servers.firstOrNull { it.machineId == machineId })

    override suspend fun findAll() = Either.Right(servers)

    override suspend fun delete(id: String) = Either.Right(false)

    override suspend fun countServerData(id: String) = Either.Right(ServerDataCounts())

    override suspend fun countAllServerData() = Either.Right(emptyMap<String, ServerDataCounts>())
}

private class MinimalActiveSessionRepo : ActiveSessionRepository {
    override suspend fun upsert(session: ActiveSessionRecord) = Either.Right(Unit)

    override suspend fun findByKey(key: ActiveSessionKey): Either<MiruError.PersistenceError, ActiveSessionRecord?> = Either.Right(null)

    override suspend fun findByServer(serverId: String) = Either.Right(emptyList<ActiveSessionRecord>())

    override suspend fun findAll() = Either.Right(emptyList<ActiveSessionRecord>())

    override suspend fun deleteByKey(key: ActiveSessionKey) = Either.Right(false)

    override suspend fun deleteStaleMissing(serverId: String, activeKeys: Set<ActiveSessionKey>) = Either.Right(0)
}

private class MinimalUserRepo : UserRepository {
    override suspend fun upsert(user: UserRecord) = Either.Right(user)

    override suspend fun updateLastSeen(id: String, lastSeenAtMs: Long, updatedAtMs: Long) = Either.Right(false)

    override suspend fun updateAlias(id: String, alias: String?, updatedAtMs: Long): Either<MiruError.PersistenceError, UserRecord?> =
        Either.Right(null)

    override suspend fun setAliasIfUnset(id: String, alias: String, updatedAtMs: Long) = Either.Right(false)

    override suspend fun updateTrackingIgnored(
        id: String,
        ignored: Boolean,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> = Either.Right(null)

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?> = Either.Right(null)

    override suspend fun findByIds(ids: Collection<String>) = Either.Right(emptyList<UserRecord>())

    override suspend fun findByExternalId(serverId: String, externalUserId: String): Either<MiruError.PersistenceError, UserRecord?> =
        Either.Right(null)

    override suspend fun findByServer(serverId: String) = Either.Right(emptyList<UserRecord>())

    override suspend fun findAll() = Either.Right(emptyList<UserRecord>())
}

private class MinimalHistoryReadRepo : HistoryReadRepository {
    override suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> = Either.Right(null)

    override suspend fun query(filter: HistoryFilter) = Either.Right(HistoryPage(emptyList(), 0L, 1, 50))

    override suspend fun summarizeByUser(userIds: Set<String>?, serverId: String?) =
        Either.Right(emptyMap<String, UserPlaybackSummary>())

    override suspend fun summarizeByRatingKey(ratingKey: String, tenantScope: TenantScope, serverId: String?) =
        Either.Right(MediaPlaySummary.EMPTY)

    override suspend fun summarizeSeriesByTitle(seriesTitle: String, tenantScope: TenantScope, serverId: String?) =
        Either.Right(MediaPlaySummary.EMPTY)

    override suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        tenantScope: TenantScope,
        serverId: String?,
        recentLimit: Int,
    ) = Either.Right(MediaPlaySummaryWithRecent.EMPTY)

    override suspend fun summarizeMediaDetailedStats(
        criteria: MediaPlayMatchCriteria,
        windowDays: List<Int>,
        nowMs: Long,
        tenantScope: TenantScope,
        serverId: String?,
    ) = Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))

    override suspend fun findLatestByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> = Either.Right(null)

    override suspend fun listRecentByUser(userId: String, limit: Int) = Either.Right(emptyList<PlaybackHistoryRecord>())

    override suspend fun summarizeUserPlaybackBreakdown(userIds: Set<String>, serverId: String?) =
        Either.Right(emptyList<UserPlaybackBreakdownRow>())

    override suspend fun listRecentByUsers(userIds: Set<String>, serverId: String?, limit: Int) =
        Either.Right(emptyList<PlaybackHistoryRecord>())

    override suspend fun summarizeByLibrarySection(serverId: String) =
        Either.Right(emptyMap<String, LibrarySectionPlaySummary>())

    override suspend fun summarizeByLibrarySections(tenantScope: TenantScope, serverId: String?) =
        Either.Right(emptyMap<Pair<String, String>, LibrarySectionPlaySummary>())

    override suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) = Either.Right(Unit)

    override suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String?,
        itemRatingKey: String?,
        grandparentTitle: String?,
        mediaTypes: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) = Either.Right(Unit)

    override suspend fun hasUserSeenDevice(userId: String, playerMachineId: String) = Either.Right(false)
}

private class MinimalNoAuthAccountRepo : AuthAccountRepository {
    private val admin =
        AuthAccountRecord(
            id = AuthService.SYSTEM_NOAUTH_ADMIN_ID,
            username = AuthService.SYSTEM_NOAUTH_ADMIN_USERNAME,
            usernameNormalized = AuthService.SYSTEM_NOAUTH_ADMIN_USERNAME,
            email = null,
            passwordHash = "",
            role = MiruRole.ADMIN.name,
            disabled = false,
            authProvider = AuthService.PROVIDER_NONE,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

    override suspend fun insert(account: AuthAccountRecord) = Either.Right(account)

    override suspend fun insertIfAbsent(account: AuthAccountRecord) = Either.Right(false)

    override suspend fun findById(id: String) = Either.Right(admin.takeIf { it.id == id })

    override suspend fun findAvatarById(id: String): Either<MiruError.PersistenceError, AuthAccountAvatarRecord?> = Either.Right(null)

    override suspend fun findProfilesByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> = Either.Right(emptyMap())

    override suspend fun findAllAccountProfiles(): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> =
        Either.Right(emptyMap())

    override suspend fun findByNormalizedUsername(usernameNormalized: String): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        Either.Right(null)

    override suspend fun findByProviderAndSubject(
        authProvider: String,
        externalSubject: String,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun findAll() = Either.Right(listOf(admin))

    override suspend fun count() = Either.Right(1L)

    override suspend fun countLoginAccounts() = Either.Right(0L)

    override suspend fun countAdmins() = Either.Right(0L)

    override suspend fun countActiveAdmins() = Either.Right(0L)

    override suspend fun findPrimaryActiveLoginAdmin(
        preferredNormalizedUsername: String?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun promoteNoAuthToOidc(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        externalSubject: String,
        mediaUserLinkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun updatePasswordHash(
        id: String,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String?,
        roleMode: String?,
        updatedAtMs: Long,
        selfLinkLocked: Boolean?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun delete(id: String) = Either.Right(false)

    override suspend fun findLinkedMediaUserIds(accountId: String) = Either.Right(emptySet<String>())

    override suspend fun findLinkedMediaUserLinks(accountId: String) =
        Either.Right(emptyList<app.hononeko.miru.persistence.model.MediaUserLinkRecord>())

    override suspend fun findAllMediaUserLinks() = Either.Right(emptyMap<String, String>())

    override suspend fun findAllMediaUserLinkRecords() =
        Either.Right(emptyList<app.hononeko.miru.persistence.model.MediaUserLinkRecord>())

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> = Either.Right(null)

    override suspend fun findAccountIdsByMediaUserIds(mediaUserIds: Collection<String>) = Either.Right(emptyMap<String, String>())

    override suspend fun replaceLinkedMediaUserIds(accountId: String, mediaUserIds: Set<String>, createdAtMs: Long, linkMode: String?) =
        Either.Right(Unit)

    override suspend fun replaceLinkedMediaUserIdsIfAuto(accountId: String, mediaUserIds: Set<String>, createdAtMs: Long) =
        Either.Right(false)

    override suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome> =
        Either.Right(app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.AccountNotFound)

    override suspend fun updateMediaUserLinkMode(
        id: String,
        linkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun updateProfile(
        id: String,
        displayName: DisplayNameMutation,
        avatar: AvatarMutation,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(null)

    override suspend fun setDisplayNameIfUnset(id: String, displayName: String, updatedAtMs: Long) = Either.Right(false)
}

private class MinimalSessionRepo : AuthSessionRepository {
    override suspend fun insert(session: AuthSessionRecord) = Either.Right(session)

    override suspend fun findByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, AuthSessionRecord?> = Either.Right(null)

    override suspend fun findSessionAuthContextByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, SessionAuthContext?> =
        Either.Right(null)

    override suspend fun touchLastSeen(id: String, lastSeenAtMs: Long) = Either.Right(false)

    override suspend fun deleteByTokenHash(tokenHash: String) = Either.Right(false)

    override suspend fun deleteByAccountId(accountId: String) = Either.Right(0)

    override suspend fun deleteExpired(nowMs: Long) = Either.Right(0)
}

private class MinimalApiKeyRepo : ApiKeyRepository {
    override suspend fun insert(apiKey: ApiKeyRecord) = Either.Right(apiKey)

    override suspend fun findByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyRecord?> = Either.Right(null)

    override suspend fun findApiKeyAuthContextByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyAuthContext?> =
        Either.Right(null)

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ApiKeyRecord?> = Either.Right(null)

    override suspend fun findAll(accountId: String?) = Either.Right(emptyList<ApiKeyRecord>())

    override suspend fun updateLastUsed(id: String, lastUsedAtMs: Long) = Either.Right(false)

    override suspend fun revoke(id: String, revokedAtMs: Long) = Either.Right(false)

    override suspend fun delete(id: String) = Either.Right(false)
}

class SseOptimizationTest :
    FunSpec({
        test("HeartbeatFrames shares one pre-encoded event per interval across subscribers") {
            val hbScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                shouldThrow<IllegalArgumentException> {
                    HeartbeatFrames(interval = 0.milliseconds, scope = hbScope)
                }
                val clockCalls = AtomicInteger(0)
                val nowMs = AtomicLong(10_000L)
                val heartbeats =
                    HeartbeatFrames(
                        interval = 120.milliseconds,
                        scope = hbScope,
                        clock = {
                            clockCalls.incrementAndGet()
                            nowMs.get()
                        },
                    )

                val ready1 = CompletableDeferred<Unit>()
                val ready2 = CompletableDeferred<Unit>()
                val sub1 =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ready1.complete(Unit)
                        heartbeats.frames.first()
                    }
                val sub2 =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        ready2.complete(Unit)
                        heartbeats.frames.first()
                    }

                withTimeout(5.seconds) {
                    ready1.await()
                    ready2.await()
                    val first = sub1.await()
                    val second = sub2.await()
                    first shouldBeSameInstanceAs second
                    first.event shouldBe "heartbeat"
                    MiruJson.decodeFromString<HeartbeatEventDto>(first.data!!).serverTimeMs shouldBe 10_000L
                    clockCalls.get() shouldBe 1
                }
            } finally {
                hbScope.cancel()
            }
        }

        test("ServerStatusSnapshot memoizes filtered lists and encoded events per allowedServerIds scope") {
            val s1 =
                MediaServerSummaryDto(
                    id = "srv-1",
                    name = "One",
                    serverType = "plex",
                    configured = true,
                    reachable = true,
                    websocketEnabled = false,
                    websocketState = "DISCONNECTED",
                )
            val s2 = s1.copy(id = "srv-2", name = "Two")
            val adminEvent = ServerSentEvent(event = "server_status", data = "admin")
            val snapshot = ServerStatusSnapshot(servers = listOf(s1, s2), adminEvent = adminEvent)
            val encodeCount = AtomicInteger(0)
            val encode: (List<MediaServerSummaryDto>) -> ServerSentEvent = { list ->
                encodeCount.incrementAndGet()
                ServerSentEvent(event = "server_status", data = list.joinToString(",") { it.id })
            }

            // Unfiltered admin reuses adminEvent with zero encodes.
            val adminResult = snapshot.scopedResultFor(null, encode)
            adminResult.second shouldBeSameInstanceAs adminEvent
            encodeCount.get() shouldBe 0

            // Two callers sharing the same scope (even with different input set instances/order) share one encode.
            val scopeA = linkedSetOf("srv-1", "srv-2")
            val scopeB = linkedSetOf("srv-2", "srv-1")
            val resA = snapshot.scopedResultFor(scopeA, encode)
            val resB = snapshot.scopedResultFor(scopeB, encode)
            resA.second shouldBeSameInstanceAs resB.second
            encodeCount.get() shouldBe 1

            // Mutating caller's set after memoization does not affect cached key.
            scopeA.clear()
            snapshot.scopedResultFor(setOf("srv-1", "srv-2"), encode).second shouldBeSameInstanceAs resB.second
            encodeCount.get() shouldBe 1

            // Distinct scopes encode once each; empty scope returns empty list.
            val onlyOne = snapshot.scopedResultFor(setOf("srv-1"), encode)
            onlyOne.first.map { it.id } shouldBe listOf("srv-1")
            val emptyRes = snapshot.scopedResultFor(emptySet(), encode)
            emptyRes.first shouldBe emptyList()
            encodeCount.get() shouldBe 3
        }

        test("GET /api/v1/streams/events validates serverId pre-upgrade with 400/404 Problem Details and upgrades valid ID/slug") {
            val server =
                MediaServerRecord(
                    id = "srv-uuid-1",
                    slug = "home-plex",
                    name = "Home Plex",
                    serverType = "plex",
                    machineId = "mid-1",
                    baseUrl = "http://plex.local:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val streamsService =
                StreamsAndUsersService(
                    activeSessionRepository = MinimalActiveSessionRepo(),
                    userRepository = MinimalUserRepo(),
                    playbackHistoryRepository = MinimalHistoryReadRepo(),
                    mediaServerRepository = StubMediaServerRepo(listOf(server)),
                )
            val authConfig = AuthConfig(mode = AuthMode.NONE, sessionSecret = TestCredentials.sessionSecret())
            val authService =
                AuthService(
                    accountRepository = MinimalNoAuthAccountRepo(),
                    sessionRepository = MinimalSessionRepo(),
                    apiKeyRepository = MinimalApiKeyRepo(),
                    userRepository = MinimalUserRepo(),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = authConfig,
                )
            val leadership = MutableLeadershipState(initialLeader = true)

            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    install(SSE)
                    installMiruAuthForTests(authService = authService, authConfig = authConfig)
                    routing {
                        streamsAndUsersRoutes(
                            streamsAndUsersService = streamsService,
                            keepaliveInterval = 10.seconds,
                            leadershipState = leadership,
                        )
                    }
                }

                // Non-GET requests bypass SseServerIdValidationPlugin and return 405 Method Not Allowed.
                client.post("/api/v1/streams/events?serverId=bad").status shouldBe HttpStatusCode.MethodNotAllowed
                client.post("/api/v1/streams/events").status shouldBe HttpStatusCode.MethodNotAllowed

                // Blank serverId -> 400 Problem Details (not SSE).
                val blankResp = client.get("/api/v1/streams/events?serverId=")
                blankResp.status shouldBe HttpStatusCode.BadRequest
                blankResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                MiruJson.decodeFromString<ProblemDetails>(blankResp.bodyAsText()).status shouldBe 400

                // Control char serverId -> 400 Problem Details.
                val ctrlResp = client.get("/api/v1/streams/events?serverId=bad%0Aid")
                ctrlResp.status shouldBe HttpStatusCode.BadRequest
                ctrlResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                // Overlong serverId -> 400 Problem Details.
                val longResp = client.get("/api/v1/streams/events?serverId=${"a".repeat(129)}")
                longResp.status shouldBe HttpStatusCode.BadRequest

                // Unknown serverId -> 404 Problem Details pre-upgrade.
                val unknownResp = client.get("/api/v1/streams/events?serverId=unknown-server")
                unknownResp.status shouldBe HttpStatusCode.NotFound
                unknownResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                MiruJson.decodeFromString<ProblemDetails>(unknownResp.bodyAsText()).status shouldBe 404

                // Follower 503 still takes precedence before serverId validation.
                leadership.setLeader(false)
                client.get("/api/v1/streams/events?serverId=unknown-server").status shouldBe HttpStatusCode.ServiceUnavailable
                leadership.setLeader(true)

                // Valid slug upgrades cleanly to 200 text/event-stream and emits snapshot.
                client.prepareGet("/api/v1/streams/events?serverId=home-plex").execute { resp ->
                    resp.status shouldBe HttpStatusCode.OK
                    resp.contentType()?.withoutParameters() shouldBe ContentType.Text.EventStream
                    resp.bodyAsChannel().readLine() shouldBe "event: snapshot"
                }

                // Valid UUID upgrades cleanly too.
                client.prepareGet("/api/v1/streams/events?serverId=srv-uuid-1").execute { resp ->
                    resp.status shouldBe HttpStatusCode.OK
                    resp.contentType()?.withoutParameters() shouldBe ContentType.Text.EventStream
                    resp.bodyAsChannel().readLine() shouldBe "event: snapshot"
                }
            }
        }
    })
