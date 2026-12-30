package app.hononeko.miru.leadership

import app.hononeko.miru.MiruJson
import app.hononeko.miru.ServerRuntime
import app.hononeko.miru.adapter.EmbeddedPlexTestServer
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.LeaderElectionConfig
import app.hononeko.miru.config.MediaServersConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.createServerRuntime
import app.hononeko.miru.http.AccountResponse
import app.hononeko.miru.http.ActiveStreamsResponse
import app.hononeko.miru.http.CreateAccountRequest
import app.hononeko.miru.http.CreateApiKeyRequest
import app.hononeko.miru.http.CreateApiKeyResponse
import app.hononeko.miru.http.CreateInboundWebhookEndpointRequest
import app.hononeko.miru.http.CreateInboundWebhookEndpointResponse
import app.hononeko.miru.http.CreateWebhookTargetRequest
import app.hononeko.miru.http.InboundWebhookReceiptResponse
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.http.MediaServersResponse
import app.hononeko.miru.http.PrincipalResponse
import app.hononeko.miru.http.RotateInboundWebhookSecretResponse
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.http.SetLinkedMediaUsersRequest
import app.hononeko.miru.http.UpdateAccountRequest
import app.hononeko.miru.http.UpdateGuardrailRuleRequest
import app.hononeko.miru.http.UpdateWebhookTargetRequest
import app.hononeko.miru.http.WebhookTargetDto
import app.hononeko.miru.http.WebhookTargetsResponse
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SharedPostgresContainer
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookUrlSafety
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import app.hononeko.miru.persistence.leadership.PostgresAdvisoryLeaderLock

private const val IT_SESSION_SECRET = "miru-pg-ha-session-secret-32-chars!"
private const val IT_ADMIN_PASSWORD = "Very-strong-password-123"

private fun findLocalWebhookBindHost(): String {
    val candidates =
        NetworkInterface
            .getNetworkInterfaces()
            ?.asSequence()
            ?.filter { iface ->
                try {
                    iface.isUp && !iface.isLoopback
                } catch (_: SocketException) {
                    false
                }
            }
            ?.flatMap { it.inetAddresses.asSequence() }
            ?.filterIsInstance<Inet4Address>()
            ?.map { it.hostAddress }
            ?.filter { host -> WebhookUrlSafety.validateUrl("http://$host:8080/hook").isRight() }
            ?.toList()
            .orEmpty()
    return candidates.firstOrNull()
        ?: error("No non-loopback IPv4 interface available for EmbeddedWebhookReceiver")
}

private class EmbeddedWebhookReceiver : AutoCloseable {
    val payloads = CopyOnWriteArrayList<WebhookPayload>()

    private val bindHost: String = findLocalWebhookBindHost()

    private val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
        embeddedServer(Netty, host = bindHost, port = 0) {
            routing {
                post("/hook") {
                    val body = call.receiveText()
                    payloads += MiruJson.decodeFromString<WebhookPayload>(body)
                    call.respondText("ok", status = HttpStatusCode.OK)
                }
            }
        }.start(wait = false)

    val port: Int = runBlocking { server.engine.resolvedConnectors().first().port }
    val url: String = "http://$bindHost:$port/hook"

    override fun close() {
        server.stop(0, 1_000)
    }
}

private suspend fun pollUntilIt(
    timeoutMs: Long = 15_000L,
    condition: suspend () -> Boolean,
) {
    withTimeout(timeoutMs) {
        while (!condition()) {
            delay(40)
        }
    }
}

private fun plexSessionJson(
    sessionKey: String,
    sessionId: String,
    ratingKey: String,
    userId: String,
    username: String,
    videoResolution: String,
    transcodeVideo: Boolean,
    viewOffsetMs: Long,
): String {
    val partDecision = if (transcodeVideo) "transcode" else "directplay"
    val transcodeBlock =
        if (transcodeVideo) {
            ""","TranscodeSession":{"videoDecision":"transcode","audioDecision":"copy","videoCodec":"h264","sourceVideoCodec":"hevc"}"""
        } else {
            ""
        }
    return """{"MediaContainer":{"size":1,"Metadata":[{""" +
        """"sessionKey":"$sessionKey","ratingKey":"$ratingKey","type":"movie","title":"Spirited Away","year":2001,""" +
        """"duration":7500000,"viewOffset":$viewOffsetMs,"thumb":"/library/metadata/$ratingKey/thumb","librarySectionID":"1",""" +
        """"User":{"id":"$userId","title":"$username"},""" +
        """"Player":{"machineIdentifier":"appletv-1","product":"Apple TV","state":"playing","local":true,"address":"192.168.1.40"},""" +
        """"Session":{"id":"$sessionId","bandwidth":12000,"location":"lan"},""" +
        """"Media":[{"videoResolution":"$videoResolution","videoCodec":"hevc","audioCodec":"eac3",""" +
        """"container":"mkv","Part":[{"decision":"$partDecision"}]}]""" +
        transcodeBlock +
        """}]}}"""
}

private suspend fun loginCookie(
    http: HttpClient,
    baseUrl: String,
    username: String,
    password: String,
): String {
    val resp =
        http.post("$baseUrl/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(MiruJson.encodeToString(LoginRequest(username, password)))
        }
    resp.status shouldBe HttpStatusCode.OK
    val setCookie = resp.headers.getAll(HttpHeaders.SetCookie).orEmpty().joinToString(";")
    val prefix = "$SESSION_COOKIE_NAME="
    val start = setCookie.indexOf(prefix)
    check(start >= 0) { "Missing session cookie in login response: $setCookie" }
    val valueStart = start + prefix.length
    val end = setCookie.indexOf(';', valueStart).let { if (it < 0) setCookie.length else it }
    return setCookie.substring(valueStart, end)
}

private fun countHeldAdvisoryLocks(
    pgConfig: DatabaseConfig.Postgres,
    lockKey: Long,
): Int {
    val classId = (lockKey ushr 32).toInt()
    val objId = lockKey.toInt()
    return DriverManager.getConnection(pgConfig.url, pgConfig.user, pgConfig.password).use { conn ->
        conn.prepareStatement(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND granted AND classid = ? AND objid = ?",
        ).use { stmt ->
            stmt.setInt(1, classId)
            stmt.setInt(2, objId)
            stmt.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }
}

private fun newDirectConnection(
    pgConfig: DatabaseConfig.Postgres,
    capture: AtomicReference<Connection?>,
): Connection {
    val props =
        Properties().apply {
            setProperty("user", pgConfig.user)
            setProperty("password", pgConfig.password)
            setProperty("ApplicationName", "miru-leader-lock")
        }
    return DriverManager.getConnection(pgConfig.url, props).also { capture.set(it) }
}

private fun buildItAppConfig(
    pgConfig: DatabaseConfig.Postgres,
    plexServer: EmbeddedPlexTestServer,
    lockKey: Long,
    stagingDir: String,
): AppConfig =
    AppConfig(
        server = ServerConfig(host = "127.0.0.1", port = 0),
        database = pgConfig,
        mediaServers =
            MediaServersConfig(
                pollIntervalSeconds = 5,
                websocketEnabled = true,
                plexTvBaseUrl = plexServer.baseUrl,
            ),
        security = SecurityConfig(encryptionKey = "ha-it-encryption-key-at-least-32-chars!!"),
        session = SessionConfig(minPlayDurationSeconds = 0, resumeMergeWindowSeconds = 0, watchedThresholdPercent = 85),
        auth =
            AuthConfig(
                mode = AuthMode.LOCAL,
                sessionSecret = IT_SESSION_SECRET,
                adminUsername = "admin",
                adminPassword = IT_ADMIN_PASSWORD,
            ),
        metrics = MetricsConfig(enabled = false),
        tautulliImport = TautulliImportConfig(tmpDir = stagingDir),
        leaderElection =
            LeaderElectionConfig(
                enabled = true,
                lockKey = lockKey,
                retryIntervalSeconds = 1,
                healthCheckIntervalSeconds = 1,
            ),
    )

private data class HaClusterContext(
    val pgConfig: DatabaseConfig.Postgres,
    val plexServer: EmbeddedPlexTestServer,
    val webhookReceiver: EmbeddedWebhookReceiver,
    val http: HttpClient,
    val handle1: DatabaseHandle,
    val handle2: DatabaseHandle,
    val runtime1: ServerRuntime,
    val runtime2: ServerRuntime,
    val url1: String,
    val url2: String,
    val adminCookie: String,
    val serverId: String,
)

private suspend fun configureLeaderGuardrailAndWebhook(ctx: HaClusterContext): WebhookTargetDto {
    ctx.http.put("${ctx.url1}/api/v1/admin/guardrails/TRANSCODE_4K") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody(MiruJson.encodeToString(UpdateGuardrailRuleRequest(mode = GuardrailMode.ENFORCE)))
    }.status shouldBe HttpStatusCode.OK

    val createHookResp =
        ctx.http.post("${ctx.url1}/api/v1/admin/webhooks") {
            cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
            contentType(ContentType.Application.Json)
            setBody(
                MiruJson.encodeToString(
                    CreateWebhookTargetRequest(
                        name = "IT Hook",
                        url = ctx.webhookReceiver.url,
                        enabled = true,
                        subscribedEvents =
                            listOf(
                                WebhookEventType.TRANSCODE_STARTED.eventKey,
                                WebhookEventType.STREAM_TERMINATED.eventKey,
                                WebhookEventType.PLAYBACK_WATCHED.eventKey,
                            ),
                        cooldownSeconds = 0,
                    ),
                ),
            )
        }
    createHookResp.status shouldBe HttpStatusCode.Created
    return MiruJson.decodeFromString(createHookResp.bodyAsText())
}

private suspend fun verifySingleLeaderExecution(ctx: HaClusterContext) {
    ctx.plexServer.setActiveSessionsJson(
        plexSessionJson("sk-ha-1", "ps-ha-1", "pm-1", "1", "alice", "4k", transcodeVideo = true, viewOffsetMs = 6_800_000L),
    )
    ctx.plexServer.pushPlayingNotification("sk-ha-1", "pm-1", "playing", 6_800_000L)
    pollUntilIt {
        ctx.plexServer.terminatedSessions.size == 1 &&
            ExposedStreamTerminationAuditRepository(ctx.handle1).query().shouldBeRight().totalCount == 1L &&
            ctx.webhookReceiver.payloads.any { it.event == WebhookEventType.TRANSCODE_STARTED.eventKey } &&
            ctx.webhookReceiver.payloads.any { it.event == WebhookEventType.STREAM_TERMINATED.eventKey }
    }

    val followerStreams =
        MiruJson.decodeFromString<ActiveStreamsResponse>(
            ctx.http.get("${ctx.url2}/api/v1/streams") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.bodyAsText(),
        )
    followerStreams.totalCount shouldBe 1

    ctx.plexServer.setActiveSessionsJson("""{"MediaContainer":{"size":0,"Metadata":[]}}""")
    ctx.plexServer.pushPlayingNotification("sk-ha-1", "pm-1", "stopped", 6_800_000L)
    val historyRepo = ExposedPlaybackHistoryRepository(ctx.handle1)
    pollUntilIt {
        historyRepo.query(HistoryFilter()).shouldBeRight().totalCount == 1L &&
            ctx.webhookReceiver.payloads.any { it.event == WebhookEventType.PLAYBACK_WATCHED.eventKey }
    }
    delay(300)
    historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 1L
    ExposedStreamTerminationAuditRepository(ctx.handle1).query().shouldBeRight().totalCount shouldBe 1L
    ctx.webhookReceiver.payloads.count { it.event == WebhookEventType.TRANSCODE_STARTED.eventKey } shouldBe 1
    ctx.webhookReceiver.payloads.count { it.event == WebhookEventType.STREAM_TERMINATED.eventKey } shouldBe 1
    ctx.webhookReceiver.payloads.count { it.event == WebhookEventType.PLAYBACK_WATCHED.eventKey } shouldBe 1
}

private suspend fun verifyFollowerFreshnessAndIsolation(
    ctx: HaClusterContext,
    createdHookId: String,
) {
    val allUsers = ExposedUserRepository(ctx.handle1).findAll().shouldBeRight()
    val aliceMediaId = allUsers.first { it.username == "alice" }.id
    val bobMediaId = allUsers.first { it.username == "bob" }.id

    val viewerAResp =
        ctx.http.post("${ctx.url1}/api/v1/admin/accounts") {
            cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
            contentType(ContentType.Application.Json)
            setBody(
                MiruJson.encodeToString(
                    CreateAccountRequest(
                        username = "viewera",
                        password = IT_ADMIN_PASSWORD,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf(aliceMediaId),
                    ),
                ),
            )
        }
    viewerAResp.status shouldBe HttpStatusCode.Created
    val viewerA = MiruJson.decodeFromString<AccountResponse>(viewerAResp.bodyAsText())

    val viewerBResp =
        ctx.http.post("${ctx.url1}/api/v1/admin/accounts") {
            cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
            contentType(ContentType.Application.Json)
            setBody(
                MiruJson.encodeToString(
                    CreateAccountRequest(
                        username = "viewerb",
                        password = IT_ADMIN_PASSWORD,
                        role = MiruRole.USER,
                        linkedMediaUserIds = emptySet(),
                    ),
                ),
            )
        }
    viewerBResp.status shouldBe HttpStatusCode.Created
    val viewerB = MiruJson.decodeFromString<AccountResponse>(viewerBResp.bodyAsText())

    val viewerACookie = loginCookie(ctx.http, ctx.url2, "viewera", IT_ADMIN_PASSWORD)
    val viewerBCookie = loginCookie(ctx.http, ctx.url2, "viewerb", IT_ADMIN_PASSWORD)

    MiruJson.decodeFromString<OverviewStatsResponse>(
        ctx.http.get("${ctx.url2}/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, viewerACookie) }.bodyAsText(),
    ).totalPlays shouldBe 1L
    MiruJson.decodeFromString<OverviewStatsResponse>(
        ctx.http.get("${ctx.url2}/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, viewerBCookie) }.bodyAsText(),
    ).totalPlays shouldBe 0L

    // Media-user link change on leader propagates to follower via PostgreSQL LISTEN/NOTIFY
    ctx.http.put("${ctx.url1}/api/v1/admin/accounts/${viewerA.id}/media-users") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(setOf(bobMediaId))))
    }.status shouldBe HttpStatusCode.OK
    pollUntilIt(timeoutMs = 3_000L) {
        MiruJson.decodeFromString<OverviewStatsResponse>(
            ctx.http.get("${ctx.url2}/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, viewerACookie) }.bodyAsText(),
        ).totalPlays == 0L
    }

    // Account disable on leader propagates to follower and rejects cookie
    ctx.http.patch("${ctx.url1}/api/v1/admin/accounts/${viewerB.id}") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody(MiruJson.encodeToString(UpdateAccountRequest(disabled = true)))
    }.status shouldBe HttpStatusCode.OK
    pollUntilIt(timeoutMs = 3_000L) {
        ctx.http.get("${ctx.url2}/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, viewerBCookie) }.status ==
            HttpStatusCode.Unauthorized
    }

    // Server externalUrl edit on leader shows immediately on follower
    ctx.http.get("${ctx.url2}/api/v1/servers") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.status shouldBe HttpStatusCode.OK
    ctx.http.patch("${ctx.url1}/api/v1/admin/servers/${ctx.serverId}") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody("""{"externalUrl":"https://plex-ext.example.com"}""")
    }.status shouldBe HttpStatusCode.OK
    MiruJson.decodeFromString<MediaServersResponse>(
        ctx.http.get("${ctx.url2}/api/v1/servers") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.bodyAsText(),
    ).servers.single().externalUrl shouldBe "https://plex-ext.example.com"

    // Webhook target edit on leader shows immediately on follower
    ctx.http.patch("${ctx.url1}/api/v1/admin/webhooks/$createdHookId") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody(MiruJson.encodeToString(UpdateWebhookTargetRequest(name = "Renamed HA Hook")))
    }.status shouldBe HttpStatusCode.OK
    MiruJson.decodeFromString<WebhookTargetsResponse>(
        ctx.http.get("${ctx.url2}/api/v1/admin/webhooks") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.bodyAsText(),
    ).targets.single().name shouldBe "Renamed HA Hook"

    // New play recorded by leader appears immediately in follower stats
    ctx.plexServer.setActiveSessionsJson(
        plexSessionJson("sk-ha-2", "ps-ha-2", "pe-1", "2002", "bob", "1080", transcodeVideo = false, viewOffsetMs = 1_000_000L),
    )
    ctx.plexServer.pushPlayingNotification("sk-ha-2", "pe-1", "playing", 1_000_000L)
    pollUntilIt {
        MiruJson.decodeFromString<ActiveStreamsResponse>(
            ctx.http.get("${ctx.url2}/api/v1/streams") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.bodyAsText(),
        ).totalCount == 1
    }
    ctx.plexServer.setActiveSessionsJson("""{"MediaContainer":{"size":0,"Metadata":[]}}""")
    ctx.plexServer.pushPlayingNotification("sk-ha-2", "pe-1", "stopped", 1_000_000L)
    val historyRepo = ExposedPlaybackHistoryRepository(ctx.handle1)
    pollUntilIt { historyRepo.query(HistoryFilter()).shouldBeRight().totalCount == 2L }
    MiruJson.decodeFromString<OverviewStatsResponse>(
        ctx.http.get("${ctx.url2}/api/v1/stats/overview") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }.bodyAsText(),
    ).totalPlays shouldBe 2L
}

private suspend fun verifyFollower503AndFailover(
    ctx: HaClusterContext,
    onStoppedLeader: () -> Unit,
) {
    val sse503 = ctx.http.get("${ctx.url2}/api/v1/streams/events") { cookie(SESSION_COOKIE_NAME, ctx.adminCookie) }
    sse503.status shouldBe HttpStatusCode.ServiceUnavailable
    sse503.headers[HttpHeaders.RetryAfter] shouldBe "2"
    MiruJson.decodeFromString<ProblemDetails>(sse503.bodyAsText()).status shouldBe 503

    val upload503 =
        ctx.http.post("${ctx.url2}/api/v1/admin/imports/tautulli/uploads") {
            cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
            contentType(ContentType.Application.Json)
            setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("tautulli.db")))
        }
    upload503.status shouldBe HttpStatusCode.ServiceUnavailable
    upload503.headers[HttpHeaders.RetryAfter] shouldBe "2"

    // Stop leader -> follower promotes, invalidates caches, starts workers, serves SSE & chunked uploads
    ctx.runtime1.server.stop(200, 1_000)
    onStoppedLeader()

    pollUntilIt(timeoutMs = 10_000L) { ctx.runtime2.leaderElectionCoordinator!!.isLeader }
    ctx.plexServer.waitForWsConnected(minConnections = 2)

    ctx.http.prepareGet("${ctx.url2}/api/v1/streams/events") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
    }.execute { sseResp ->
        sseResp.status shouldBe HttpStatusCode.OK
        sseResp.contentType()?.withoutParameters() shouldBe ContentType.Text.EventStream
        sseResp.bodyAsChannel().readLine() shouldContain "event: snapshot"
    }

    ctx.http.post("${ctx.url2}/api/v1/admin/imports/tautulli/uploads") {
        cookie(SESSION_COOKIE_NAME, ctx.adminCookie)
        contentType(ContentType.Application.Json)
        setBody(MiruJson.encodeToString(CreateTautulliUploadRequest("tautulli.db")))
    }.status shouldBe HttpStatusCode.Created
}

class PostgresLeaderElectionIntegrationTest :
    FunSpec({
        test("two PostgresAdvisoryLeaderLock coordinators enforce mutual exclusion, detect unlock_all, stop before unlock, and hand off") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig("miru_leader_lock_it", maxPoolSize = 4)
            DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight().close()
            val lockKey = 0x4D495255_00000001L
            val conn1Ref = AtomicReference<Connection?>(null)
            val conn2Ref = AtomicReference<Connection?>(null)
            val lock1 = PostgresAdvisoryLeaderLock(lockKey = lockKey, connectionFactory = { newDirectConnection(pgConfig, conn1Ref) })
            val lock2 = PostgresAdvisoryLeaderLock(lockKey = lockKey, connectionFactory = { newDirectConnection(pgConfig, conn2Ref) })
            val events = CopyOnWriteArrayList<String>()

            val coord1 =
                LeaderElectionCoordinator(
                    leaderLock = lock1,
                    retryInterval = 100.milliseconds,
                    healthCheckInterval = 200.milliseconds,
                    onLeadershipAcquired = { events += "c1:acquired" },
                    onLeadershipLost = {
                        events += "c1:lost(locks=${countHeldAdvisoryLocks(pgConfig, lockKey)})"
                    },
                )
            val coord2 =
                LeaderElectionCoordinator(
                    leaderLock = lock2,
                    retryInterval = 100.milliseconds,
                    healthCheckInterval = 200.milliseconds,
                    onLeadershipAcquired = { events += "c2:acquired" },
                    onLeadershipLost = { events += "c2:lost" },
                )

            try {
                coord1.start()
                pollUntilIt { coord1.isLeader }
                lock1.verifyHeld() shouldBe true
                countHeldAdvisoryLocks(pgConfig, lockKey) shouldBe 1

                coord2.start()
                delay(400)
                coord2.isLeader shouldBe false

                // Simulate external advisory unlock on leader connection -> verifyHeld() detects it
                conn1Ref.get()!!.createStatement().use { stmt ->
                    stmt.execute("SELECT pg_advisory_unlock_all()")
                }
                pollUntilIt { events.any { it.startsWith("c1:lost") } }

                pollUntilIt { coord1.isLeader || coord2.isLeader }
                val activeLeader = if (coord1.isLeader) coord1 else coord2
                val activeFollower = if (coord1.isLeader) coord2 else coord1
                val activeName = if (coord1.isLeader) "c1" else "c2"
                activeFollower.isLeader shouldBe false

                activeLeader.stop()
                if (activeName == "c1") {
                    events.last { it.startsWith("c1:lost") } shouldBe "c1:lost(locks=1)"
                }
                pollUntilIt(timeoutMs = 5_000L) { activeFollower.isLeader }
                countHeldAdvisoryLocks(pgConfig, lockKey) shouldBe 1
            } finally {
                coord1.stop()
                coord2.stop()
            }
        }

        test("two full Miru instances on PostgreSQL run background work only on leader, bypass caches on follower, and fail over cleanly") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig("miru_ha_rollout_it", maxPoolSize = 4)
            val plexServer = EmbeddedPlexTestServer()
            val webhookReceiver = EmbeddedWebhookReceiver()
            val http = HttpClient(OkHttp)
            val tempDir1 = Files.createTempDirectory("miru-it-pod1-")
            val tempDir2 = Files.createTempDirectory("miru-it-pod2-")

            val lockKey = 0x4D495255_00000002L
            val handle1: DatabaseHandle = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val handle2: DatabaseHandle = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val rt1Ref = AtomicReference<ServerRuntime?>(null)
            val rt2Ref = AtomicReference<ServerRuntime?>(null)

            try {
                val encryptedPlexToken =
                    CredentialCrypto
                        .encrypt(
                            plaintext = plexServer.token,
                            encryptionKey = "ha-it-encryption-key-at-least-32-chars!!",
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = plexServer.machineId,
                        ).shouldBeRight()
                ExposedMediaServerRepository(handle1)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-ha-plex",
                            name = plexServer.serverName,
                            serverType = "plex",
                            machineId = plexServer.machineId,
                            baseUrl = plexServer.baseUrl,
                            encryptedToken = encryptedPlexToken,
                            clientIdentifier = "miru-ha-it",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val rt1 =
                    createServerRuntime(
                        appConfig = buildItAppConfig(pgConfig, plexServer, lockKey, tempDir1.toString()),
                        appVersion = "1.0.0-ha-it",
                        databaseHandle = handle1,
                    ).shouldBeRight()
                rt1Ref.set(rt1)
                rt1.server.start(wait = false)
                val url1 = "http://127.0.0.1:${rt1.server.engine.resolvedConnectors().first().port}"

                pollUntilIt {
                    rt1.leaderElectionCoordinator!!.isLeader &&
                        http.get("$url1/readyz").status == HttpStatusCode.OK
                }
                plexServer.waitForWsConnected(1)
                pollUntilIt {
                    rt1.coreRuntime.mediaInfrastructure.mediaServerRegistry.runtimes.firstOrNull()?.cachedServerIdOrNull() != null &&
                        ExposedUserRepository(handle1).findAll().shouldBeRight().size >= 2
                }

                val rt2 =
                    createServerRuntime(
                        appConfig = buildItAppConfig(pgConfig, plexServer, lockKey, tempDir2.toString()),
                        appVersion = "1.0.0-ha-it",
                        databaseHandle = handle2,
                    ).shouldBeRight()
                rt2Ref.set(rt2)
                rt2.server.start(wait = false)
                val url2 = "http://127.0.0.1:${rt2.server.engine.resolvedConnectors().first().port}"

                http.get("$url1/readyz").status shouldBe HttpStatusCode.OK
                http.get("$url2/readyz").status shouldBe HttpStatusCode.OK
                rt1.leaderElectionCoordinator!!.isLeader shouldBe true
                rt2.leaderElectionCoordinator!!.isLeader shouldBe false
                delay(400)
                plexServer.wsConnectionCount.get() shouldBe 1

                val ctx =
                    HaClusterContext(
                        pgConfig = pgConfig,
                        plexServer = plexServer,
                        webhookReceiver = webhookReceiver,
                        http = http,
                        handle1 = handle1,
                        handle2 = handle2,
                        runtime1 = rt1,
                        runtime2 = rt2,
                        url1 = url1,
                        url2 = url2,
                        adminCookie = loginCookie(http, url1, "admin", IT_ADMIN_PASSWORD),
                        serverId = rt1.coreRuntime.mediaInfrastructure.mediaServerRegistry.runtimes.first().cachedServerIdOrNull()!!,
                    )

                val createdHook = configureLeaderGuardrailAndWebhook(ctx)
                verifySingleLeaderExecution(ctx)
                verifyFollowerFreshnessAndIsolation(ctx, createdHook.id)
                verifyFollower503AndFailover(ctx) { rt1Ref.set(null) }
            } finally {
                rt1Ref.get()?.let { runCatching { it.server.stop(100, 500) }.fold(onSuccess = {}, onFailure = {}) }
                rt2Ref.get()?.let { runCatching { it.server.stop(100, 500) }.fold(onSuccess = {}, onFailure = {}) }
                runCatching { handle1.close() }.fold(onSuccess = {}, onFailure = {})
                runCatching { handle2.close() }.fold(onSuccess = {}, onFailure = {})
                http.close()
                webhookReceiver.close()
                plexServer.close()
                tempDir1.toFile().deleteRecursively()
                tempDir2.toFile().deleteRecursively()
            }
        }

        test("two HA Miru instances share auth caches safely and invalidate cross-replica via PostgreSQL LISTEN/NOTIFY") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig("miru_ha_listen_notify_it", maxPoolSize = 4)
            val plexServer = EmbeddedPlexTestServer()
            val http = HttpClient(OkHttp)
            val tempDir1 = Files.createTempDirectory("miru-ln-pod1-")
            val tempDir2 = Files.createTempDirectory("miru-ln-pod2-")
            val lockKey = 0x4D495255_00000003L
            val handle1: DatabaseHandle = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val handle2: DatabaseHandle = DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight()
            val rt1Ref = AtomicReference<ServerRuntime?>(null)
            val rt2Ref = AtomicReference<ServerRuntime?>(null)

            try {
                ExposedMediaServerRepository(handle1)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-ln-1",
                            name = "LN Plex",
                            serverType = "plex",
                            machineId = "ln-mid-1",
                            baseUrl = plexServer.baseUrl,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                ExposedUserRepository(handle1)
                    .upsert(
                        app.hononeko.miru.persistence.model.UserRecord(
                            id = "mu-ln-1",
                            serverId = "srv-ln-1",
                            externalUserId = "ext-ln-1",
                            username = "lnuser1",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val rt1 =
                    createServerRuntime(
                        appConfig = buildItAppConfig(pgConfig, plexServer, lockKey, tempDir1.toString()),
                        appVersion = "1.0.0-ln-it",
                        databaseHandle = handle1,
                    ).shouldBeRight()
                rt1Ref.set(rt1)
                rt1.server.start(wait = false)
                val url1 = "http://127.0.0.1:${rt1.server.engine.resolvedConnectors().first().port}"
                pollUntilIt { rt1.leaderElectionCoordinator!!.isLeader }

                val rt2 =
                    createServerRuntime(
                        appConfig = buildItAppConfig(pgConfig, plexServer, lockKey, tempDir2.toString()),
                        appVersion = "1.0.0-ln-it",
                        databaseHandle = handle2,
                    ).shouldBeRight()
                rt2Ref.set(rt2)
                rt2.server.start(wait = false)
                val url2 = "http://127.0.0.1:${rt2.server.engine.resolvedConnectors().first().port}"

                // Wait until both PG LISTEN/NOTIFY buses are healthy and caching is active on both replicas.
                val adminCookie = loginCookie(http, url1, "admin", IT_ADMIN_PASSWORD)
                pollUntilIt {
                    http.get("$url1/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status == HttpStatusCode.OK &&
                        http.get("$url2/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, adminCookie) }.status == HttpStatusCode.OK &&
                        rt1.authRuntime.authService.principalCacheSize() > 0 &&
                        rt2.authRuntime.authService.principalCacheSize() > 0
                }

                // 1. Create viewer + API key on leader, log in on follower, warm caches on both replicas.
                val viewerResp =
                    http.post("$url1/api/v1/admin/accounts") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                CreateAccountRequest(
                                    username = "lnviewer",
                                    password = IT_ADMIN_PASSWORD,
                                    role = MiruRole.USER,
                                    linkedMediaUserIds = setOf("mu-ln-1"),
                                ),
                            ),
                        )
                    }
                viewerResp.status shouldBe HttpStatusCode.Created
                val viewer = MiruJson.decodeFromString<AccountResponse>(viewerResp.bodyAsText())
                val viewerCookie = loginCookie(http, url2, "lnviewer", IT_ADMIN_PASSWORD)
                val keyResp =
                    http.post("$url1/api/v1/admin/api-keys") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(CreateApiKeyRequest(name = "ln-key", role = MiruRole.ADMIN)))
                    }
                keyResp.status shouldBe HttpStatusCode.Created
                val createdKey = MiruJson.decodeFromString<CreateApiKeyResponse>(keyResp.bodyAsText())

                http.get("$url1/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, viewerCookie) }.status shouldBe HttpStatusCode.OK
                http.get("$url2/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, viewerCookie) }.status shouldBe HttpStatusCode.OK
                http.get("$url2/api/v1/auth/me") { header("X-Api-Key", createdKey.rawKey) }.status shouldBe HttpStatusCode.OK

                // 2. Link mutation on leader invalidates both principal cache and account-links cache on follower immediately.
                http.put("$url1/api/v1/admin/accounts/${viewer.id}/media-users") {
                    cookie(SESSION_COOKIE_NAME, adminCookie)
                    contentType(ContentType.Application.Json)
                    setBody(MiruJson.encodeToString(SetLinkedMediaUsersRequest(emptySet())))
                }.status shouldBe HttpStatusCode.OK
                pollUntilIt(timeoutMs = 2_000L) {
                    val body =
                        http.get("$url2/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, viewerCookie) }.bodyAsText()
                    MiruJson.decodeFromString<PrincipalResponse>(body).linkedMediaUserIds.isEmpty()
                }

                // 3. Logout on FOLLOWER invalidates session cached on LEADER well before 5s TTL.
                http.post("$url2/api/v1/auth/logout") {
                    cookie(SESSION_COOKIE_NAME, viewerCookie)
                }.status shouldBe HttpStatusCode.NoContent
                pollUntilIt(timeoutMs = 2_000L) {
                    http.get("$url1/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, viewerCookie) }.status ==
                        HttpStatusCode.Unauthorized
                }

                // 4. API key revoke on LEADER invalidates key cached on FOLLOWER well before 5s TTL.
                http.delete("$url1/api/v1/admin/api-keys/${createdKey.apiKey.id}") {
                    cookie(SESSION_COOKIE_NAME, adminCookie)
                }.status shouldBe HttpStatusCode.NoContent
                pollUntilIt(timeoutMs = 2_000L) {
                    http.get("$url2/api/v1/auth/me") { header("X-Api-Key", createdKey.rawKey) }.status ==
                        HttpStatusCode.Unauthorized
                }

                // 5. Inbound webhook posted to FOLLOWER authenticates directly against PG, relays to LEADER via LISTEN/NOTIFY,
                //    and reflects secret rotation immediately with zero cache lag (ADR-006).
                val leaderReceivedTriggers = CopyOnWriteArrayList<InboundWebhookTrigger>()
                rt1.coreRuntime.inboundTriggerCoordinator!!.registerHandler(
                    InboundWebhookTopic.MEDIA_REQUESTS,
                    InboundWebhookHandler { trigger ->
                        leaderReceivedTriggers += trigger
                        Unit.right()
                    },
                )
                val createInboundResp =
                    http.post("$url1/api/v1/admin/webhooks/inbound") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                CreateInboundWebhookEndpointRequest(
                                    name = "HA Follower Relay Hook",
                                    allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                                    authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                                ),
                            ),
                        )
                    }
                createInboundResp.status shouldBe HttpStatusCode.Created
                val createdInbound =
                    MiruJson.decodeFromString<CreateInboundWebhookEndpointResponse>(createInboundResp.bodyAsText())

                val followerDeliverResp =
                    http.post("$url2${createdInbound.endpoint.receiverPath}") {
                        header(HttpHeaders.Authorization, "Bearer ${createdInbound.secret}")
                    }
                followerDeliverResp.status shouldBe HttpStatusCode.Accepted
                MiruJson.decodeFromString<InboundWebhookReceiptResponse>(followerDeliverResp.bodyAsText()).relayed shouldBe true
                pollUntilIt(timeoutMs = 6_000L) {
                    leaderReceivedTriggers.any { it.endpointId == createdInbound.endpoint.id }
                }

                // Secret rotation on LEADER takes effect immediately on FOLLOWER (zero cache lag)
                val rotateResp =
                    http.post("$url1/api/v1/admin/webhooks/inbound/${createdInbound.endpoint.id}/rotate-secret") {
                        cookie(SESSION_COOKIE_NAME, adminCookie)
                    }
                rotateResp.status shouldBe HttpStatusCode.OK
                val rotatedInbound =
                    MiruJson.decodeFromString<RotateInboundWebhookSecretResponse>(rotateResp.bodyAsText())
                http.post("$url2${createdInbound.endpoint.receiverPath}") {
                    header(HttpHeaders.Authorization, "Bearer ${createdInbound.secret}")
                }.status shouldBe HttpStatusCode.Unauthorized
                http.post("$url2${createdInbound.endpoint.receiverPath}") {
                    header(HttpHeaders.Authorization, "Bearer ${rotatedInbound.secret}")
                }.status shouldBe HttpStatusCode.Accepted
            } finally {
                rt1Ref.get()?.let { runCatching { it.server.stop(100, 500) }.fold(onSuccess = {}, onFailure = {}) }
                rt2Ref.get()?.let { runCatching { it.server.stop(100, 500) }.fold(onSuccess = {}, onFailure = {}) }
                runCatching { handle1.close() }.fold(onSuccess = {}, onFailure = {})
                runCatching { handle2.close() }.fold(onSuccess = {}, onFailure = {})
                http.close()
                plexServer.close()
                tempDir1.toFile().deleteRecursively()
                tempDir2.toFile().deleteRecursively()
            }
        }
    })
