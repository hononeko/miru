package app.hononeko.miru.docs

import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason
import app.hononeko.miru.webhook.engine.FakeWebhookContextResolver
import app.hononeko.miru.webhook.RecordingWebhookEmitter
import app.hononeko.miru.webhook.engine.ServerHealthWebhookSource
import app.hononeko.miru.webhook.engine.SessionWebhookSource
import app.hononeko.miru.webhook.StaleMediaWebhookItem
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookSessionPayload
import app.hononeko.miru.webhook.WebhookUrlSafety
import app.hononeko.miru.webhook.WebhookUserPayload
import app.hononeko.miru.webhook.buildTestWebhookPayload
import app.hononeko.miru.webhook.engine.createInMemoryWebhookRail
import app.hononeko.miru.webhook.testActiveSession
import app.hononeko.miru.webhook.testPlaybackHistory
import app.hononeko.miru.webhook.testWebhookTarget
import app.hononeko.miru.webhook.toWebhookSessionPayload
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.webhook.engine.createInMemoryWebhookRail

private val defaultTestServer = WebhookServerPayload(id = "srv-1", name = "Main Plex", externalUrl = "https://plex.example.com")
private val defaultTestUser = WebhookUserPayload(id = "u-1", username = "alice", displayName = "Alice")

class RepoDocumentationParityTest :
    FunSpec({
        val validSecret = TestCredentials.sessionSecret()

        test("docs/environment-variables.md and .env.example cover every AppConfig and logback env var") {
            class RecordingEnvMap(
                private val delegate: Map<String, String>,
            ) : java.util.AbstractMap<String, String>() {
                val accessedKeys = linkedSetOf<String>()

                override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
                    get() = delegate.toMutableMap().entries

                override fun get(key: String): String? {
                    accessedKeys.add(key)
                    return delegate[key]
                }
            }

            val sqliteEnv =
                RecordingEnvMap(
                    mapOf(
                        "AUTH_SESSION_SECRET" to validSecret,
                        "AUTH_MODE" to "local",
                        "OIDC_ENABLED" to "true",
                        "OIDC_ISSUER_URL" to "https://sso.example.com/application/o/miru",
                        "OIDC_CLIENT_ID" to "miru-client",
                        "OIDC_REDIRECT_URI" to "https://miru.example.com/api/v1/auth/oidc/callback",
                        "OIDC_ADMIN_GROUPS" to "miru-admins",
                    ),
                )
            AppConfigLoader.load(env = sqliteEnv).shouldBeRight()

            val postgresEnv =
                RecordingEnvMap(
                    mapOf(
                        "DB_ENGINE" to "postgres",
                        "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                        "DATABASE_USER" to "miru",
                        "DATABASE_PASSWORD" to TestCredentials.password(),
                        "AUTH_MODE" to "none",
                    ),
                )
            AppConfigLoader.load(env = postgresEnv).shouldBeRight()

            // PORT is the fallback env key for MIRU_PORT, documented inline rather than as a table row.
            val runtimeAppConfigKeys = (sqliteEnv.accessedKeys + postgresEnv.accessedKeys) - "PORT"
            val logbackXml =
                requireNotNull(RepoDocumentationParityTest::class.java.getResourceAsStream("/logback.xml")) {
                    "Missing /logback.xml classpath resource"
                }.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val logbackKeys =
                Regex("""\$\{([A-Z][A-Z0-9_]*):-""")
                    .findAll(logbackXml)
                    .map { it.groupValues[1] }
                    .toSet()
            val expectedVars = runtimeAppConfigKeys + logbackKeys

            val docsText = Files.readString(Path.of("docs/environment-variables.md"))
            val containerOnlyDocVars =
                setOf(
                    "JDK_JAVA_OPTIONS",
                    "MALLOC_ARENA_MAX",
                    "MALLOC_TRIM_THRESHOLD_",
                    "MIRU_BUILD_VERSION",
                    "MIRU_VERSION",
                )
            val docsVars =
                Regex("""(?m)^\| `([A-Z][A-Z0-9_]*)`(?:\s*🔒)? \|""")
                    .findAll(docsText)
                    .map { it.groupValues[1] }
                    .toSet()
            withClue("docs/environment-variables.md must document every AppConfig and logback env var") {
                (docsVars - containerOnlyDocVars) shouldBe expectedVars
            }
            docsText shouldContain "`MIRU_BUILD_VERSION`"
            docsText shouldContain "`MIRU_VERSION`"
            docsText shouldContain "`PORT`"

            val envExampleText = Files.readString(Path.of(".env.example"))
            val envExampleVars =
                Regex("""(?m)^(?:#\s*)?([A-Z][A-Z0-9_]*)=.*$""")
                    .findAll(envExampleText)
                    .map { it.groupValues[1] }
                    .toSet()
            withClue(".env.example must list every AppConfig and logback env var") {
                envExampleVars shouldBe expectedVars
            }

            // Also verify every keyed MEDIA_SERVER_<KEY>_* suffix is documented in both docs and .env.example
            val expectedDeclaredTemplates =
                listOf(
                    "MEDIA_SERVER_<KEY>_TYPE",
                    "MEDIA_SERVER_<KEY>_URL",
                    "MEDIA_SERVER_<KEY>_TOKEN",
                    "MEDIA_SERVER_<KEY>_USERNAME",
                    "MEDIA_SERVER_<KEY>_PASSWORD",
                    "MEDIA_SERVER_<KEY>_NAME",
                    "MEDIA_SERVER_<KEY>_SLUG",
                    "MEDIA_SERVER_<KEY>_EXTERNAL_URL",
                    "MEDIA_SERVER_<KEY>_POLL_INTERVAL_SECONDS",
                    "MEDIA_SERVER_<KEY>_REQUEST_TIMEOUT_SECONDS",
                    "MEDIA_SERVER_<KEY>_WEBSOCKET_ENABLED",
                    "MEDIA_SERVER_<KEY>_CLIENT_IDENTIFIER",
                    "MEDIA_SERVER_<KEY>_ALLOW_SELF_LINKING",
                )
            for (template in expectedDeclaredTemplates) {
                withClue("docs/environment-variables.md must document $template") {
                    docsText shouldContain "`$template`"
                }
                withClue(".env.example must list $template") {
                    envExampleText shouldContain "$template="
                }
            }
        }

        test("docs/webhooks.md describes the payloads Miru sends") {
            val docs = File("docs/webhooks.md").readText()
            val sent = samplePayloadOfEveryEvent()
            sent.keys shouldBe WebhookEventType.allKeys.toSet() + WebhookEventType.TEST_EVENT_KEY

            val documentedDetails =
                Regex("""(?m)^\| `([a-z_]+\.[a-z_]+)` \| .* \| (.*) \|$""")
                    .findAll(docs)
                    .associate { row ->
                        row.groupValues[1] to Regex("""`(\w+)`""").findAll(row.groupValues[2]).map { it.groupValues[1] }.toSet()
                    }
            documentedDetails shouldBe sent.mapValues { (_, payload) -> payload.details.keys }

            // Every field has a row with its type, and no row is about a field that is not sent
            val documentedTypes =
                Regex("""(?m)^\| `(\w+)` \| (string|integer|number|boolean|object|array) \| .* \|$""")
                    .findAll(docs)
                    .map { it.groupValues[1] to it.groupValues[2] }
                    .toSet()
            documentedTypes shouldBe sent.values.flatMap { typesOf(MiruJson.encodeToJsonElement(it).jsonObject) }.toSet()

            val (signature, body, secret) =
                Regex("""X-Miru-Signature-256: (sha256=\w+)\n```\n\nThis is the signature of the body `(.*)` with the secret `(\w+)`""")
                    .find(docs)
                    .shouldNotBeNull()
                    .destructured
            WebhookUrlSafety.signPayload(secret, body.toByteArray()) shouldBe signature

            // The examples are complete: nothing unknown, and all that Miru sends for that event
            val examples =
                Regex("(?s)```json\n(.*?)```")
                    .findAll(docs)
                    .map { MiruJson.parseToJsonElement(it.groupValues[1]).jsonObject }
                    .toList()
            examples shouldHaveSize 3
            for (example in examples) {
                val event = example.getValue("event").jsonPrimitive.content
                val actual = MiruJson.encodeToJsonElement(sent.getValue(event)).jsonObject
                example.keys shouldBe actual.keys
                listOf("server", "user", "session", "details").filter { it in actual }.forEach { part ->
                    example.getValue(part).jsonObject.keys shouldBe actual.getValue(part).jsonObject.keys
                }
            }
            sent.values.forEach { it.schemaVersion shouldBe 1 }

            // Without optional values, only the fields the docs call permanent are left
            val bareSession =
                WebhookSessionPayload(
                    sessionKey = "1",
                    state = "playing",
                    mediaType = "movie",
                    title = "t",
                    streamDecision = "direct_play",
                )
            MiruJson.encodeToJsonElement(bareSession).jsonObject.keys shouldBe
                setOf("sessionKey", "state", "mediaType", "title", "streamDecision", "hwTranscode")

            val bareServer = WebhookServerPayload(id = "srv-bare", name = "Bare Server", externalUrl = null)
            MiruJson.encodeToJsonElement(bareServer).jsonObject shouldNotContainKey "externalUrl"
            MiruJson.encodeToJsonElement(defaultTestServer).jsonObject["externalUrl"]?.jsonPrimitive?.content shouldBe
                "https://plex.example.com"
        }
    })

/** The names and types of the fields in [json] and in the objects it contains. */
private fun typesOf(json: JsonObject): List<Pair<String, String>> =
    json.flatMap { (name, value) ->
        when {
            value is JsonObject -> listOf(name to "object") + typesOf(value)
            value is JsonArray -> listOf(name to "array")
            value.jsonPrimitive.isString -> listOf(name to "string")
            value.jsonPrimitive.booleanOrNull != null -> listOf(name to "boolean")
            value.jsonPrimitive.longOrNull != null -> listOf(name to "integer")
            else -> listOf(name to "number")
        }
    }

private suspend fun samplePayloadOfEveryEvent(): Map<String, WebhookPayload> {
    val seq = AtomicInteger(0)
    val target =
        testWebhookTarget(
            cooldownSeconds = 0,
            concurrentStreamThreshold = 2,
            bufferingSpikeThreshold = 2,
            bandwidthThresholdMbps = 20,
            bandwidthWanOnly = false,
        )
    val (rail, sink) =
        createInMemoryWebhookRail(
            targets = listOf(target),
            resolver =
                FakeWebhookContextResolver(
                    servers = mapOf("srv-1" to defaultTestServer),
                    users = mapOf("u-1" to defaultTestUser),
                ),
            idGenerator = { "evt-${seq.incrementAndGet()}" },
        )
    val emitted = RecordingWebhookEmitter()
    val sessionSource = SessionWebhookSource(emitter = emitted, deviceSeenChecker = { _, _ -> false })
    val healthSource = ServerHealthWebhookSource(emitter = emitted)

    val base = testActiveSession(streamDecision = "transcode", videoDecision = "transcode", videoResolution = "4k", hwTranscode = true)
    val richMedia =
        MediaMetadataRecord(
            ratingKey = base.media.ratingKey,
            mediaType = "episode",
            title = "Half Loop",
            parentTitle = "Season 1",
            grandparentTitle = "Severance",
            parentIndex = 1,
            mediaIndex = 2,
            year = 2022,
            librarySectionKey = "2",
            durationMs = 3_000_000L,
        )
    val session =
        base.copy(
            media = richMedia,
            streamTech = base.streamTech.copy(bandwidthKbps = 25_000, audioCodec = "flac", transcodeAudioCodec = "aac"),
            player = base.player.copy(playerMachineId = "dev-tv-1", playerProduct = "Plex for Apple TV"),
        )
    val others = listOf(testActiveSession(sessionKey = "11"), testActiveSession(sessionKey = "12"))
    val paused = session.copy(state = "paused", pausedDurationSec = 15)
    val buffering = session.copy(state = "buffering")
    val watchedHistory =
        testPlaybackHistory(
            media = richMedia,
            streamTech = session.streamTech,
            startedAtMs = 10_000L,
            stoppedAtMs = 45_000L,
        )

    sessionSource.onSessionEvent(SessionEvent.SessionStarted("srv-1", session.key, 10_000L, session), others + session)
    sessionSource.onSessionEvent(
        SessionEvent.SessionUpdated("srv-1", paused.key, 12_000L, paused, "playing", "direct_play", true),
        listOf(paused),
    )
    sessionSource.onSessionEvent(
        SessionEvent.SessionUpdated("srv-1", session.key, 15_000L, session, "paused", "transcode", false),
        listOf(session),
    )
    for (atMs in listOf(20_000L, 30_000L)) {
        sessionSource.onSessionEvent(
            SessionEvent.SessionUpdated("srv-1", buffering.key, atMs, buffering, "playing", "transcode", false),
            listOf(buffering),
        )
    }
    emitSampleOperationalEvents(emitted, session)
    sessionSource.onSessionEvent(
        SessionEvent.SessionStopped("srv-1", session.key, 45_000L, session, watchedHistory, false, StopReason.EXPLICIT_STOP, true),
        emptyList(),
    )
    for (atMs in listOf(50_000L, 60_000L, 70_000L)) {
        healthSource.onHealthSignal(ReconcileHealthSignal(reachable = false, errorMessage = "down", timestampMs = atMs, serverId = "srv-1"))
    }
    healthSource.onHealthSignal(ReconcileHealthSignal(reachable = true, timestampMs = 80_000L, serverId = "srv-1"))

    for (event in emitted.events) {
        rail.process(event)
    }
    val payloads = sink.deliveries.map { it.payload } + buildTestWebhookPayload(defaultTestServer, 90_000L, eventId = "evt-test")
    return payloads.associateBy { it.event }
}

@Suppress("LongMethod")
private fun emitSampleOperationalEvents(
    emitted: RecordingWebhookEmitter,
    session: ActiveSessionRecord,
) {
    emitted.emit(
        WebhookEvent.StreamTerminated.fromSession(
            session = session,
            reason = "4K",
            source = TerminationAuditSource.GUARDRAIL,
            ruleType = GuardrailRuleType.TRANSCODE_4K,
            actorName = "guardrail",
            timestampMs = 40_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.StreamTerminateFailed(
            serverId = "srv-1",
            userId = session.userId,
            sessionKey = session.sessionKey,
            ratingKey = session.media.ratingKey,
            session = session.toWebhookSessionPayload(),
            reason = "4K",
            source = TerminationAuditSource.GUARDRAIL,
            ruleType = GuardrailRuleType.TRANSCODE_4K,
            actorName = "guardrail",
            errorMessage = "upstream 502",
            timestampMs = 41_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.GuardrailWarned(
            serverId = "srv-1",
            userId = session.userId,
            sessionKey = session.sessionKey,
            ratingKey = session.media.ratingKey,
            session = session.toWebhookSessionPayload(),
            ruleType = GuardrailRuleType.TRANSCODE_4K,
            reason = "4K dry-run warning",
            actorName = "guardrail",
            timestampMs = 42_000L,
        ),
    )
    emitted.emit(WebhookEvent.ServerRealtimeDegraded("srv-1", "BACKOFF", 60L, 4, 81_000L))
    emitted.emit(WebhookEvent.ServerRealtimeRestored("srv-1", 120L, 82_000L))
    emitted.emit(
        WebhookEvent.LibraryItemAdded(
            serverId = "srv-1",
            sectionKey = "2",
            sectionTitle = "TV Shows",
            mediaType = "episode",
            ratingKey = "ep-1",
            title = "Hello, Ms. Cobel",
            grandparentTitle = "Severance",
            parentTitle = "Season 2",
            year = 2025,
            videoResolution = "4k",
            addedCount = 2,
            itemTitles = listOf("Hello, Ms. Cobel", "Goodbye, Mrs. Selvig"),
            timestampMs = 83_000L,
        ),
    )
    emitted.emit(WebhookEvent.LibrarySyncCompleted("srv-1", "DEEP", 2, 150, 2, 1, 84_000L))
    emitted.emit(WebhookEvent.LibrarySyncFailed("srv-1", "DEEP", 1, 1, "timeout", 85_000L))
    emitted.emit(
        WebhookEvent.LibraryStaleMediaDetected(
            serverId = "srv-1",
            sectionKey = "1",
            sectionTitle = "Movies",
            sectionType = "movie",
            unwatchedDays = 180,
            totalStaleCount = 2L,
            totalReclaimableBytes = 30_000_000_000L,
            neverPlayedCount = 1L,
            truncated = false,
            items =
                listOf(
                    StaleMediaWebhookItem(
                        ratingKey = "m-10",
                        mediaType = "movie",
                        title = "Old Sci-Fi",
                        year = 2019,
                        fileSizeBytes = 20_000_000_000L,
                        videoResolution = "4k",
                        addedAtMs = 1_000L,
                        lastPlayedAtMs = 2_000L,
                        daysSinceAdded = 365L,
                        daysSinceLastPlayed = 200L,
                        playCount = 1L,
                    ),
                ),
            timestampMs = 85_500L,
        ),
    )
    emitted.emit(WebhookEvent.UserAdded("srv-1", "u-1", "ext-1", "alice", false, 86_000L))
    emitted.emit(WebhookEvent.UserAccessRevoked("srv-1", "u-1", "ext-1", "alice", 87_000L))
    emitted.emit(WebhookEvent.AuthUnlinkedUserLogin("acc-1", "carol", "OIDC", "carol@example.com", true, 88_000L))
    emitted.emit(WebhookEvent.AuthRateLimited("login", "account", "203.0.113.5", "alice", 60, 89_000L))
    emitted.emit(WebhookEvent.ImportCompleted("srv-1", "job-1", false, 10, 500, 3, 1, 4_200L, 90_000L, "tautulli"))
    emitted.emit(WebhookEvent.ImportFailed("srv-1", "job-2", false, "corrupt sqlite", 300L, 91_000L, "tautulli"))
    emitted.emit(
        WebhookEvent.BackupCompleted(
            backupId = "miru-backup-20261214T120000Z-manual-abcd1234",
            filename = "miru-backup-20261214T120000Z-manual-abcd1234.db.gz",
            trigger = "manual",
            compressedSizeBytes = 123_456L,
            uncompressedSizeBytes = 654_321L,
            sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            schemaVersion = "64",
            durationMs = 820L,
            verified = true,
            prunedCount = 0,
            storageLocations = listOf("local", "s3"),
            s3Key = "miru/backups/miru-backup-20261214T120000Z-manual-abcd1234.db.gz.enc",
            encrypted = true,
            s3PrunedCount = 1,
            timestampMs = 92_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.BackupFailed(
            trigger = "manual",
            error = "Insufficient disk space",
            durationMs = 45L,
            timestampMs = 93_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.MediaRequestCreated(
            requestId = "req-1",
            externalRequestId = "ext-1",
            sourceType = "silo",
            sourceDisplayName = "Home Silo",
            serverId = "srv-1",
            mediaType = "tv",
            title = "Severance",
            year = 2025,
            is4k = true,
            seasons = listOf(1, 2),
            requestStatus = "pending",
            needsApproval = true,
            requesterName = "Alice",
            userId = "u-1",
            timestampMs = 94_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.MediaRequestFailed(
            requestId = "req-1",
            externalRequestId = "ext-1",
            sourceType = "silo",
            sourceDisplayName = "Home Silo",
            serverId = "srv-1",
            mediaType = "tv",
            title = "Severance",
            year = 2025,
            is4k = true,
            seasons = listOf(1, 2),
            requestStatus = "failed",
            requesterName = "Alice",
            outcomeReason = "Indexer returned 500",
            userId = "u-1",
            timestampMs = 95_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.MediaRequestAvailable(
            requestId = "req-1",
            externalRequestId = "ext-1",
            sourceType = "silo",
            sourceDisplayName = "Home Silo",
            serverId = "srv-1",
            mediaType = "tv",
            title = "Severance",
            year = 2025,
            is4k = true,
            seasons = listOf(1, 2),
            requestStatus = "completed",
            requesterName = "Alice",
            userId = "u-1",
            timestampMs = 96_000L,
        ),
    )
    emitted.emit(
        WebhookEvent.MediaIssueReported(
            issueId = "iss-1",
            externalIssueId = "ext-iss-1",
            sourceType = "silo",
            sourceDisplayName = "Home Silo",
            serverId = "srv-1",
            mediaType = "episode",
            title = "Severance",
            episodeTitle = "Hello, Ms. Cobel",
            year = 2025,
            seasonNumber = 2,
            episodeNumber = 1,
            category = "subtitles",
            status = "open",
            reportCount = 2,
            reporterName = "Alice",
            summaryText = "English subtitles drift out of sync",
            userId = "u-1",
            timestampMs = 97_000L,
        ),
    )
}
