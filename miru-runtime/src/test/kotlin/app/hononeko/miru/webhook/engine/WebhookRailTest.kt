package app.hononeko.miru.webhook.engine

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookServerScope
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookUserPayload
import app.hononeko.miru.webhook.toWebhookUserPayload
import app.hononeko.miru.webhook.StaleMediaWebhookItem
import app.hononeko.miru.webhook.buildTestWebhookPayload
import app.hononeko.miru.webhook.testActiveSession
import app.hononeko.miru.webhook.testWebhookTarget
import app.hononeko.miru.webhook.testWebhookUser

private val defaultTestServer = WebhookServerPayload(id = "srv-1", name = "Main Plex", externalUrl = "https://plex.example.com")
private val defaultTestUser = WebhookUserPayload(id = "u-1", username = "alice", displayName = "Alice")

class WebhookRailTest :
    FunSpec({
        test("WebhookCooldownTracker enforces per-scope cooldown and evicts oldest entry past maxEntries") {
            val tracker = WebhookCooldownTracker(maxEntries = 2)

            tracker.tryAcquire("wh-1", "stream.terminated", "s1", cooldownSeconds = 60, nowMs = 1_000L) shouldBe true
            tracker.tryAcquire("wh-1", "stream.terminated", "s1", cooldownSeconds = 60, nowMs = 30_000L) shouldBe false
            tracker.tryAcquire("wh-1", "stream.terminated", "s1", cooldownSeconds = 60, nowMs = 61_000L) shouldBe true

            // Adding two more distinct scopes evicts the oldest key ("s1")
            tracker.tryAcquire("wh-1", "stream.terminated", "s2", cooldownSeconds = 60, nowMs = 62_000L) shouldBe true
            tracker.tryAcquire("wh-1", "stream.terminated", "s3", cooldownSeconds = 60, nowMs = 63_000L) shouldBe true
            tracker.size shouldBe 2

            // "s1" was evicted, so it can acquire immediately even though < 60s elapsed since 61_000
            tracker.tryAcquire("wh-1", "stream.terminated", "s1", cooldownSeconds = 60, nowMs = 64_000L) shouldBe true
        }

        test("resolves server and user context lazily only when at least one target matches, and only once across multiple targets") {
            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-1" to defaultTestServer),
                    users = mapOf("u-1" to defaultTestUser),
                )
            val only4k =
                testWebhookTarget(
                    id = "wh-4k",
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                    cooldownSeconds = 60,
                    transcode4kOnly = true,
                )
            val disabled =
                testWebhookTarget(
                    id = "wh-off",
                    enabled = false,
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                )
            val (rail, sink, provider) = createInMemoryWebhookRail(listOf(only4k, disabled), resolver = resolver)

            val transcode1080 =
                WebhookEvent.TranscodeStarted.fromSession(
                    session = testActiveSession(streamDecision = "transcode", videoDecision = "transcode", videoResolution = "1080p"),
                    is4k = false,
                    timestampMs = 10_000L,
                )

            // Filtered out by transcode4kOnly and disabled -> zero context lookups
            rail.process(transcode1080).shouldBeEmpty()
            sink.deliveries.shouldBeEmpty()
            resolver.serverResolveCount shouldBe 0
            resolver.userResolveCount shouldBe 0

            // Enable two matching targets -> resolves server & user exactly ONCE for both targets
            val second =
                testWebhookTarget(
                    id = "wh-all",
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                    cooldownSeconds = 60,
                )
            provider.setTargets(listOf(only4k, second))

            val transcode4k =
                WebhookEvent.TranscodeStarted.fromSession(
                    session =
                        testActiveSession(
                            sessionKey = "11",
                            ratingKey = "rk-4k",
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            videoResolution = "4k",
                        ),
                    is4k = true,
                    timestampMs = 20_000L,
                )
            val matches = rail.process(transcode4k)
            matches.map { it.target.id } shouldBe listOf("wh-4k", "wh-all")
            sink.deliveries shouldHaveSize 2
            resolver.serverResolveCount shouldBe 1
            resolver.userResolveCount shouldBe 1

            // Repeat within cooldown -> zero additional context lookups
            rail.process(transcode4k.copy(timestampMs = 30_000L)).shouldBeEmpty()
            resolver.serverResolveCount shouldBe 1
            resolver.userResolveCount shouldBe 1
        }

        test("stream.terminated emits structured details for manual and guardrail terminations and honors user alias precedence") {
            val session = testActiveSession(streamDecision = "transcode", videoDecision = "transcode", videoResolution = "4k")
            val target = testWebhookTarget(events = listOf(WebhookEventType.STREAM_TERMINATED), cooldownSeconds = 60)
            val (rail, sink) = createInMemoryWebhookRail(listOf(target))

            val guardrailEvent =
                WebhookEvent.StreamTerminated.fromSession(
                    session = session,
                    reason = "4K transcode blocked",
                    source = TerminationAuditSource.GUARDRAIL,
                    ruleType = GuardrailRuleType.TRANSCODE_4K,
                    actorName = "Guardrail: 4K Transcode",
                    timestampMs = 50_000L,
                )
            val matches = rail.process(guardrailEvent)
            matches shouldHaveSize 1
            val payload = matches[0].payload
            payload.event shouldBe "stream.terminated"
            payload.details["reason"]?.jsonPrimitive?.content shouldBe "4K transcode blocked"
            payload.details["source"]?.jsonPrimitive?.content shouldBe "GUARDRAIL"
            payload.details["ruleType"]?.jsonPrimitive?.content shouldBe "TRANSCODE_4K"
            payload.details["actorName"]?.jsonPrimitive?.content shouldBe "Guardrail: 4K Transcode"
            payload.user.shouldNotBeNull().username shouldBe "alice"
            payload.user.shouldNotBeNull().displayName shouldBe "Alice"
            payload.session.shouldNotBeNull().title shouldBe "Dune: Part Two"
            sink.deliveries shouldHaveSize 1

            // Manual termination omits ruleType
            val manualEvent =
                WebhookEvent.StreamTerminated.fromSession(
                    session = session.copy(sessionKey = "99"),
                    reason = "Maintenance",
                    source = TerminationAuditSource.MANUAL,
                    actorName = "admin",
                    timestampMs = 60_000L,
                )
            val manualMatches = rail.process(manualEvent)
            manualMatches shouldHaveSize 1
            manualMatches[0].payload.details shouldNotContainKey "ruleType"
            manualMatches[0].payload.details["source"]?.jsonPrimitive?.content shouldBe "MANUAL"

            // UserRecord.toWebhookUserPayload respects admin alias over synced displayName
            val rawUser = testWebhookUser(displayName = "Alice", alias = null)
            rawUser.toWebhookUserPayload().displayName shouldBe "Alice"
            rawUser.copy(alias = "Ally").toWebhookUserPayload().displayName shouldBe "Ally"
            rawUser.copy(displayName = " ", alias = " ").toWebhookUserPayload().displayName shouldBe null
        }

        test("buildTestWebhookPayload emits schemaVersion 1 webhook.test payload") {
            val payload = buildTestWebhookPayload(defaultTestServer, 1_700_000_000_000L, eventId = "evt-test")
            payload.schemaVersion shouldBe 1
            payload.event shouldBe "webhook.test"
            payload.eventId shouldBe "evt-test"
            payload.server shouldBe defaultTestServer
            payload.details["message"]?.jsonPrimitive?.content shouldBe "Test webhook delivery from Miru"
        }

        test("populates server.externalUrl when present and omits it from JSON when null") {
            val resolver =
                FakeWebhookContextResolver(
                    servers =
                        mapOf(
                            "srv-1" to WebhookServerPayload("srv-1", "Main Plex", "https://plex.example.com"),
                            "srv-2" to WebhookServerPayload("srv-2", "No External", null),
                        ),
                )
            val target =
                testWebhookTarget(
                    events = listOf(WebhookEventType.SERVER_UNREACHABLE, WebhookEventType.SERVER_RECOVERED),
                    cooldownSeconds = 0,
                )
            val (rail, sink) = createInMemoryWebhookRail(listOf(target), resolver = resolver)

            rail.process(WebhookEvent.ServerUnreachable("srv-1", consecutiveFailures = 3, reason = "timeout", timestampMs = 1_000L))
            rail.process(WebhookEvent.ServerUnreachable("srv-2", consecutiveFailures = 3, reason = "timeout", timestampMs = 2_000L))

            sink.deliveries shouldHaveSize 2
            val srv1Json = MiruJson.encodeToJsonElement(sink.deliveries[0].payload).jsonObject
            srv1Json["server"]!!.jsonObject["externalUrl"]?.jsonPrimitive?.content shouldBe "https://plex.example.com"

            val srv2Json = MiruJson.encodeToJsonElement(sink.deliveries[1].payload).jsonObject
            srv2Json["server"]!!.jsonObject shouldNotContainKey "externalUrl"
        }

        test("scopes targets by serverScope/serverIds, skips enrichment when filtered, fails closed when empty, and isolates cooldowns") {
            val resolver =
                FakeWebhookContextResolver(
                    servers =
                        mapOf(
                            "srv-1" to WebhookServerPayload("srv-1", "Main Plex"),
                            "srv-2" to WebhookServerPayload("srv-2", "Studio Jellyfin"),
                        ),
                    users = mapOf("u-1" to defaultTestUser),
                )
            val allTarget = testWebhookTarget(id = "wh-all", cooldownSeconds = 60, serverScope = WebhookServerScope.ALL)
            val plexOnly =
                testWebhookTarget(
                    id = "wh-plex",
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-1"),
                )
            val removedServerTarget =
                testWebhookTarget(
                    id = "wh-empty",
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = emptyList(),
                )
            val (rail, _, provider) = createInMemoryWebhookRail(listOf(plexOnly, removedServerTarget), resolver = resolver)

            // Jellyfin event excluded by plexOnly and removedServerTarget -> zero enrichment lookups
            val jfTranscode =
                WebhookEvent.TranscodeStarted.fromSession(
                    session =
                        testActiveSession(
                            serverId = "srv-2",
                            sessionKey = "1",
                            ratingKey = "rk-1",
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                        ),
                    is4k = false,
                    timestampMs = 10_000L,
                )
            rail.process(jfTranscode).shouldBeEmpty()
            resolver.serverResolveCount shouldBe 0
            resolver.userResolveCount shouldBe 0

            // Unscoped (serverId = null) event excluded by SELECTED targets
            rail.process(WebhookEvent.ServerRecovered(serverId = null, outageDurationSec = 5L, timestampMs = 11_000L)).shouldBeEmpty()
            resolver.serverResolveCount shouldBe 0

            // Enable allTarget alongside plexOnly and removedServerTarget
            provider.setTargets(listOf(allTarget, plexOnly, removedServerTarget))

            // Plex event with sessionKey="1", ratingKey="rk-1" matches allTarget + plexOnly (never removedServerTarget)
            val plexTranscode =
                WebhookEvent.TranscodeStarted.fromSession(
                    session =
                        testActiveSession(
                            serverId = "srv-1",
                            sessionKey = "1",
                            ratingKey = "rk-1",
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                        ),
                    is4k = false,
                    timestampMs = 12_000L,
                )
            rail.process(plexTranscode).map { it.target.id } shouldBe listOf("wh-all", "wh-plex")

            // Jellyfin event with the SAME sessionKey="1", ratingKey="rk-1" still fires on allTarget (server-scoped cooldown!)
            rail.process(jfTranscode.copy(timestampMs = 15_000L)).map { it.target.id } shouldBe listOf("wh-all")

            // Unscoped (serverId = null) event still reaches ALL target
            rail.process(WebhookEvent.ServerRecovered(serverId = null, outageDurationSec = 5L, timestampMs = 20_000L))
                .map { it.target.id } shouldBe listOf("wh-all")
        }

        test("async rail processes emitted events in FIFO order, drops when queue is full, and stops cleanly") {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sink = RecordingWebhookDeliverySink()
            val target = testWebhookTarget(events = listOf(WebhookEventType.SERVER_RECOVERED), cooldownSeconds = 0)
            val (rail, _, _) =
                createInMemoryWebhookRail(
                    targets = listOf(target),
                    sink = sink,
                    scope = scope,
                    queueCapacity = 2,
                )
            try {
                // Before start(): bounded capacity accepts 2, drops the 3rd
                rail.emit(WebhookEvent.ServerRecovered("srv-1", outageDurationSec = 10L, timestampMs = 1_000L)) shouldBe true
                rail.emit(WebhookEvent.ServerRecovered("srv-1", outageDurationSec = 20L, timestampMs = 2_000L)) shouldBe true
                rail.emit(WebhookEvent.ServerRecovered("srv-1", outageDurationSec = 30L, timestampMs = 3_000L)) shouldBe false

                rail.start()
                withTimeout(5_000L) {
                    while (sink.deliveries.size < 2) {
                        delay(10L)
                    }
                }
                sink.deliveries.map { it.payload.details["outageDurationSec"]?.jsonPrimitive?.longOrNull } shouldBe listOf(10L, 20L)

                rail.stop()
                rail.start()
                rail.emit(WebhookEvent.ServerRecovered("srv-1", outageDurationSec = 40L, timestampMs = 4_000L)) shouldBe true
                withTimeout(5_000L) {
                    while (sink.deliveries.size < 3) {
                        delay(10L)
                    }
                }
                sink.deliveries.last().payload.details["outageDurationSec"]?.jsonPrimitive?.longOrNull shouldBe 40L
                rail.stop()
            } finally {
                scope.cancel()
            }
        }

        test("enforces transcodeSwOnly filter, bandwidth threshold hysteresis, and omits server on Miru-wide auth events") {
            val swOnly =
                testWebhookTarget(
                    id = "wh-sw",
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                    transcodeSwOnly = true,
                    cooldownSeconds = 0,
                )
            val swAnd4k =
                testWebhookTarget(
                    id = "wh-sw-4k",
                    events = listOf(WebhookEventType.TRANSCODE_STARTED),
                    transcode4kOnly = true,
                    transcodeSwOnly = true,
                    cooldownSeconds = 0,
                )
            val wanBw =
                testWebhookTarget(
                    id = "wh-wan-bw",
                    events = listOf(WebhookEventType.BANDWIDTH_THRESHOLD),
                    bandwidthThresholdMbps = 25,
                    bandwidthWanOnly = true,
                    cooldownSeconds = 0,
                )
            val totalBw =
                testWebhookTarget(
                    id = "wh-total-bw",
                    events = listOf(WebhookEventType.BANDWIDTH_THRESHOLD),
                    bandwidthThresholdMbps = 40,
                    bandwidthWanOnly = false,
                    cooldownSeconds = 0,
                )
            val allAuth =
                testWebhookTarget(
                    id = "wh-all-auth",
                    events = listOf(WebhookEventType.AUTH_RATE_LIMITED, WebhookEventType.AUTH_UNLINKED_USER_LOGIN),
                    serverScope = WebhookServerScope.ALL,
                    cooldownSeconds = 0,
                )
            val scopedAuth =
                testWebhookTarget(
                    id = "wh-scoped-auth",
                    events = listOf(WebhookEventType.AUTH_RATE_LIMITED, WebhookEventType.AUTH_UNLINKED_USER_LOGIN),
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-1"),
                    cooldownSeconds = 0,
                )

            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-1" to defaultTestServer),
                    defaultServer = defaultTestServer,
                    users = mapOf("u-1" to defaultTestUser),
                )
            val (rail, _) =
                createInMemoryWebhookRail(
                    targets = listOf(swOnly, swAnd4k, wanBw, totalBw, allAuth, scopedAuth),
                    resolver = resolver,
                )

            // HW 4K transcode -> excluded by both SW-only targets
            val hw4k =
                testActiveSession(
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    videoResolution = "4k",
                    hwTranscode = true,
                )
            rail.process(WebhookEvent.TranscodeStarted.fromSession(hw4k, is4k = true, timestampMs = 1_000L)).shouldBeEmpty()

            // SW 1080p transcode -> matches wh-sw only
            val sw1080 =
                testActiveSession(
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    videoResolution = "1080p",
                    hwTranscode = false,
                )
            rail.process(WebhookEvent.TranscodeStarted.fromSession(sw1080, is4k = false, timestampMs = 2_000L))
                .map { it.target.id } shouldBe listOf("wh-sw")

            // SW 4K transcode -> matches both wh-sw and wh-sw-4k
            val sw4k = sw4kSession()
            rail.process(WebhookEvent.TranscodeStarted.fromSession(sw4k, is4k = true, timestampMs = 3_000L))
                .map { it.target.id } shouldBe listOf("wh-sw", "wh-sw-4k")

            // Bandwidth: 30 Mbps WAN + 20 Mbps LAN = 50 Mbps total -> triggers both wh-wan-bw (>25) and wh-total-bw (>40)
            val bwMatches =
                rail.process(
                    WebhookEvent.BandwidthThreshold(
                        serverId = "srv-1",
                        wanBandwidthKbps = 30_000,
                        totalBandwidthKbps = 50_000,
                        wanStreamCount = 2,
                        activeStreamCount = 3,
                        timestampMs = 4_000L,
                    ),
                )
            bwMatches.map { it.target.id } shouldBe listOf("wh-wan-bw", "wh-total-bw")
            bwMatches[0].payload.details["bandwidthMbps"]?.jsonPrimitive?.double shouldBe 30.0
            bwMatches[0].payload.details["wanOnly"]?.jsonPrimitive?.boolean shouldBe true
            bwMatches[0].payload.details["streamCount"]?.jsonPrimitive?.int shouldBe 2
            bwMatches[1].payload.details["bandwidthMbps"]?.jsonPrimitive?.double shouldBe 50.0
            bwMatches[1].payload.details["wanOnly"]?.jsonPrimitive?.boolean shouldBe false
            bwMatches[1].payload.details["streamCount"]?.jsonPrimitive?.int shouldBe 3

            // Still elevated -> watermark suppresses repeat even with cooldownSeconds=0
            rail
                .process(
                    WebhookEvent.BandwidthThreshold("srv-1", 32_000, 52_000, 2, 3, timestampMs = 5_000L),
                ).shouldBeEmpty()

            // Drop WAN below 25 Mbps while total stays 45 Mbps -> only wh-wan-bw re-arms
            rail.syncBandwidthNow("srv-1", wanBandwidthKbps = 20_000, totalBandwidthKbps = 45_000)
            val rearmedMatches =
                rail.process(
                    WebhookEvent.BandwidthThreshold("srv-1", 28_000, 48_000, 2, 3, timestampMs = 6_000L),
                )
            rearmedMatches.map { it.target.id } shouldBe listOf("wh-wan-bw")

            // Miru-wide auth events match ALL targets only and omit `server` from payload JSON
            val rateLimited =
                rail.process(
                    WebhookEvent.AuthRateLimited(
                        endpoint = "login",
                        limitType = "ip",
                        clientIp = "203.0.113.5",
                        retryAfterSeconds = 60,
                        timestampMs = 7_000L,
                    ),
                )
            rateLimited.map { it.target.id } shouldBe listOf("wh-all-auth")
            rateLimited[0].payload.server shouldBe null
            MiruJson.encodeToJsonElement(rateLimited[0].payload).jsonObject shouldNotContainKey "server"
        }

        test("routes library.stale_media_detected by per-target unwatchedDays threshold and server scope") {
            val target90 =
                testWebhookTarget(
                    id = "wh-90",
                    events = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                    staleMediaUnwatchedDays = 90,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-1"),
                    cooldownSeconds = 0,
                )
            val target180 =
                testWebhookTarget(
                    id = "wh-180",
                    events = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                    staleMediaUnwatchedDays = 180,
                    serverScope = WebhookServerScope.ALL,
                    cooldownSeconds = 0,
                )
            val targetOtherServer =
                testWebhookTarget(
                    id = "wh-srv2",
                    events = listOf(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED),
                    staleMediaUnwatchedDays = 90,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-2"),
                    cooldownSeconds = 0,
                )
            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-1" to defaultTestServer),
                    defaultServer = defaultTestServer,
                    users = mapOf("u-1" to defaultTestUser),
                )
            val (rail, _) =
                createInMemoryWebhookRail(
                    targets = listOf(target90, target180, targetOtherServer),
                    resolver = resolver,
                )

            val event90 =
                WebhookEvent.LibraryStaleMediaDetected(
                    serverId = "srv-1",
                    sectionKey = "1",
                    sectionTitle = "Movies",
                    sectionType = "movie",
                    unwatchedDays = 90,
                    totalStaleCount = 52L,
                    totalReclaimableBytes = 500_000_000_000L,
                    neverPlayedCount = 20L,
                    truncated = true,
                    items =
                        listOf(
                            StaleMediaWebhookItem(
                                ratingKey = "m-1",
                                mediaType = "movie",
                                title = "Big Movie",
                                year = 2020,
                                fileSizeBytes = 25_000_000_000L,
                                videoResolution = "4k",
                                addedAtMs = 1_000L,
                                lastPlayedAtMs = null,
                                daysSinceAdded = 200L,
                                daysSinceLastPlayed = null,
                                playCount = 0L,
                            ),
                        ),
                    timestampMs = 10_000L,
                )

            val delivered = rail.process(event90)
            delivered.map { it.target.id } shouldBe listOf("wh-90")
            val details = delivered.single().payload.details
            details["sectionKey"]?.jsonPrimitive?.content shouldBe "1"
            details["sectionTitle"]?.jsonPrimitive?.content shouldBe "Movies"
            details["sectionType"]?.jsonPrimitive?.content shouldBe "movie"
            details["unwatchedDays"]?.jsonPrimitive?.int shouldBe 90
            details["totalStaleCount"]?.jsonPrimitive?.long shouldBe 52L
            details["totalReclaimableBytes"]?.jsonPrimitive?.long shouldBe 500_000_000_000L
            details["neverPlayedCount"]?.jsonPrimitive?.long shouldBe 20L
            details["truncated"]?.jsonPrimitive?.boolean shouldBe true
            val firstItem = details["items"]!!.jsonArray.single().jsonObject
            firstItem["ratingKey"]?.jsonPrimitive?.content shouldBe "m-1"
            firstItem["title"]?.jsonPrimitive?.content shouldBe "Big Movie"
            firstItem["daysSinceAdded"]?.jsonPrimitive?.long shouldBe 200L
            firstItem shouldNotContainKey "grandparentTitle"
            firstItem shouldNotContainKey "lastPlayedAtMs"
            firstItem shouldNotContainKey "daysSinceLastPlayed"
        }

        test("routes media_request.created by serverId scope and enforces per-request cooldown") {
            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-silo" to defaultTestServer.copy(id = "srv-silo", name = "Home Silo")),
                    users = mapOf("u-1" to defaultTestUser),
                )
            val allTarget =
                testWebhookTarget(
                    id = "wh-all",
                    events = listOf(WebhookEventType.MEDIA_REQUEST_CREATED),
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.ALL,
                )
            val siloTarget =
                testWebhookTarget(
                    id = "wh-silo",
                    events = listOf(WebhookEventType.MEDIA_REQUEST_CREATED),
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-silo"),
                )
            val otherTarget =
                testWebhookTarget(
                    id = "wh-other",
                    events = listOf(WebhookEventType.MEDIA_REQUEST_CREATED),
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-other"),
                )
            val (rail, sink) = createInMemoryWebhookRail(listOf(allTarget, siloTarget, otherTarget), resolver = resolver)

            val siloReq =
                WebhookEvent.MediaRequestCreated(
                    requestId = "req-silo-1",
                    externalRequestId = "ext-1",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "tv",
                    title = "Severance",
                    year = 2025,
                    is4k = true,
                    seasons = listOf(2),
                    requestStatus = "pending",
                    needsApproval = true,
                    requesterName = "Alice",
                    userId = "u-1",
                    timestampMs = 10_000L,
                )
            val seerrReq =
                WebhookEvent.MediaRequestCreated(
                    requestId = "req-seerr-1",
                    externalRequestId = "42",
                    sourceType = "seerr",
                    sourceDisplayName = "Seerr",
                    serverId = null,
                    mediaType = "movie",
                    title = "Dune: Part Two",
                    year = 2024,
                    is4k = false,
                    seasons = emptyList(),
                    requestStatus = "approved",
                    needsApproval = false,
                    requesterName = "Bob",
                    userId = null,
                    timestampMs = 10_500L,
                )

            // Silo event reaches ALL + matching SELECTED target only, with server & user enriched
            rail.process(siloReq).map { it.target.id } shouldBe listOf("wh-all", "wh-silo")
            // Duplicate same requestId within cooldown window is suppressed
            rail.process(siloReq.copy(timestampMs = 20_000L)).shouldBeEmpty()
            // Distinct Seerr request within same window reaches ALL target only (server == null)
            val seerrMatches = rail.process(seerrReq)
            seerrMatches.map { it.target.id } shouldBe listOf("wh-all")
            seerrMatches.single().payload.server shouldBe null
            seerrMatches.single().payload.user shouldBe null
            seerrMatches.single().payload.details["title"]?.jsonPrimitive?.content shouldBe "Dune: Part Two"
            sink.deliveries shouldHaveSize 3
        }

        test("routes media_request.failed and media_request.available by serverId scope and enforces per-request cooldown") {
            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-silo" to defaultTestServer.copy(id = "srv-silo", name = "Home Silo")),
                    users = mapOf("u-1" to defaultTestUser),
                )
            val lifecycleEvents = listOf(WebhookEventType.MEDIA_REQUEST_FAILED, WebhookEventType.MEDIA_REQUEST_AVAILABLE)
            val allTarget =
                testWebhookTarget(
                    id = "wh-all",
                    events = lifecycleEvents,
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.ALL,
                )
            val siloTarget =
                testWebhookTarget(
                    id = "wh-silo",
                    events = lifecycleEvents,
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-silo"),
                )
            val (rail, sink) = createInMemoryWebhookRail(listOf(allTarget, siloTarget), resolver = resolver)

            val failedEvent =
                WebhookEvent.MediaRequestFailed(
                    requestId = "req-fail-1",
                    externalRequestId = "ext-fail-1",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "movie",
                    title = "Arrival",
                    year = 2016,
                    is4k = true,
                    requestStatus = "failed",
                    requesterName = "Alice",
                    outcomeReason = "No 4K release found",
                    userId = "u-1",
                    timestampMs = 20_000L,
                )
            val availableEvent =
                WebhookEvent.MediaRequestAvailable(
                    requestId = "req-avail-1",
                    externalRequestId = "ext-avail-1",
                    sourceType = "seerr",
                    sourceDisplayName = "Main Seerr",
                    serverId = null,
                    mediaType = "movie",
                    title = "Dune: Part Two",
                    year = 2024,
                    is4k = false,
                    requestStatus = "completed",
                    requesterName = "Bob",
                    userId = null,
                    timestampMs = 20_500L,
                )

            val failedMatches = rail.process(failedEvent)
            failedMatches.map { it.target.id } shouldBe listOf("wh-all", "wh-silo")
            failedMatches.first().payload.details["outcomeReason"]?.jsonPrimitive?.content shouldBe "No 4K release found"
            // Duplicate failed event within cooldown is suppressed
            rail.process(failedEvent.copy(timestampMs = 25_000L)).shouldBeEmpty()
            // Distinct event type on same requestId is not blocked by failed cooldown
            val availMatches = rail.process(availableEvent)
            availMatches.map { it.target.id } shouldBe listOf("wh-all")
            availMatches.single().payload.server shouldBe null
            availMatches.single().payload.user shouldBe null
            rail.process(availableEvent.copy(timestampMs = 25_500L)).shouldBeEmpty()
            sink.deliveries shouldHaveSize 3
        }

        test("routes media.issue_reported by serverId scope and enforces per-issue cooldown") {
            val resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-silo" to defaultTestServer.copy(id = "srv-silo", name = "Home Silo")),
                    users = mapOf("u-1" to defaultTestUser),
                )
            val allTarget =
                testWebhookTarget(
                    id = "wh-all",
                    events = listOf(WebhookEventType.MEDIA_ISSUE_REPORTED),
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.ALL,
                )
            val siloTarget =
                testWebhookTarget(
                    id = "wh-silo",
                    events = listOf(WebhookEventType.MEDIA_ISSUE_REPORTED),
                    cooldownSeconds = 60,
                    serverScope = WebhookServerScope.SELECTED,
                    serverIds = listOf("srv-silo"),
                )
            val (rail, sink) = createInMemoryWebhookRail(listOf(allTarget, siloTarget), resolver = resolver)

            val issueEvent =
                WebhookEvent.MediaIssueReported(
                    issueId = "iss-1",
                    externalIssueId = "ext-iss-1",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "movie",
                    title = "Arrival",
                    year = 2016,
                    category = "audio",
                    status = "open",
                    reportCount = 2,
                    reporterName = "Alice",
                    summaryText = "Center channel distorted",
                    userId = "u-1",
                    timestampMs = 30_000L,
                )

            val matches = rail.process(issueEvent)
            matches.map { it.target.id } shouldBe listOf("wh-all", "wh-silo")
            matches.first().payload.details["category"]?.jsonPrimitive?.content shouldBe "audio"
            matches.first().payload.details["reportCount"]?.jsonPrimitive?.content shouldBe "2"
            rail.process(issueEvent.copy(timestampMs = 35_000L)).shouldBeEmpty()
            rail.process(issueEvent.copy(issueId = "iss-2", timestampMs = 36_000L)) shouldHaveSize 2
            sink.deliveries shouldHaveSize 4
        }
    })

private fun sw4kSession() =
    testActiveSession(
        sessionKey = "15",
        ratingKey = "rk-sw-4k",
        streamDecision = "transcode",
        videoDecision = "transcode",
        videoResolution = "4k",
        hwTranscode = false,
    )
