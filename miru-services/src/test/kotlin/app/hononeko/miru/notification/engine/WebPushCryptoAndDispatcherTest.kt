package app.hononeko.miru.notification.engine

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.WebPushConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import app.hononeko.miru.persistence.repository.WebPushRepository
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.auth.TestCredentials
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.WebPushUrlSafety

private class InMemoryWebPushRepository : WebPushRepository {
    private var vapidConfig: WebPushVapidConfigRecord? = null
    private val subscriptions = LinkedHashMap<String, WebPushSubscriptionRecord>()

    override suspend fun getVapidConfig(): Either<MiruError.PersistenceError, WebPushVapidConfigRecord?> =
        Either.Right(vapidConfig)

    override suspend fun insertVapidConfigIfAbsent(
        record: WebPushVapidConfigRecord,
    ): Either<MiruError.PersistenceError, Boolean> =
        if (vapidConfig == null) {
            vapidConfig = record
            Either.Right(true)
        } else {
            Either.Right(false)
        }

    override suspend fun findSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord?> =
        Either.Right(subscriptions.values.firstOrNull { it.accountId == accountId && it.endpointHash == endpointHash })

    override suspend fun listSubscriptionsForAccount(
        accountId: String,
    ): Either<MiruError.PersistenceError, List<WebPushSubscriptionRecord>> =
        Either.Right(subscriptions.values.filter { it.accountId == accountId }.sortedByDescending { it.updatedAtMs })

    override suspend fun upsertSubscription(
        record: WebPushSubscriptionRecord,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord> {
        subscriptions.entries.removeIf { (_, value) ->
            value.endpointHash == record.endpointHash && value.accountId != record.accountId
        }
        val existing = subscriptions.values.firstOrNull { it.accountId == record.accountId && it.endpointHash == record.endpointHash }
        val saved =
            if (existing != null) {
                existing.copy(
                    endpoint = record.endpoint,
                    encryptedKeys = record.encryptedKeys,
                    userAgent = record.userAgent,
                    updatedAtMs = record.updatedAtMs,
                    failureCount = 0,
                )
            } else {
                record
            }
        subscriptions[saved.id] = saved
        return Either.Right(saved)
    }

    override suspend fun deleteSubscription(
        accountId: String,
        id: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val current = subscriptions[id] ?: return Either.Right(false)
        if (current.accountId != accountId) return Either.Right(false)
        subscriptions.remove(id)
        return Either.Right(true)
    }

    override suspend fun deleteSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val match = subscriptions.values.firstOrNull { it.accountId == accountId && it.endpointHash == endpointHash }
            ?: return Either.Right(false)
        subscriptions.remove(match.id)
        return Either.Right(true)
    }

    override suspend fun deleteSubscriptionById(id: String): Either<MiruError.PersistenceError, Boolean> =
        Either.Right(subscriptions.remove(id) != null)

    override suspend fun deleteSubscriptionsForAccount(accountId: String): Either<MiruError.PersistenceError, Int> {
        var removed = 0
        val iter = subscriptions.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.accountId == accountId) {
                iter.remove()
                removed++
            }
        }
        return Either.Right(removed)
    }

    override suspend fun recordDeliverySuccess(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Unit> {
        subscriptions[id]?.let {
            subscriptions[id] = it.copy(lastSuccessAtMs = atMs, updatedAtMs = atMs, failureCount = 0)
        }
        return Either.Right(Unit)
    }

    override suspend fun recordDeliveryFailure(
        id: String,
        atMs: Long,
    ): Either<MiruError.PersistenceError, Int?> {
        val existing = subscriptions[id] ?: return Either.Right(null)
        val nextCount = existing.failureCount + 1
        subscriptions[id] = existing.copy(failureCount = nextCount)
        return Either.Right(nextCount)
    }

    override suspend fun trimAccountSubscriptions(
        accountId: String,
        maxKeep: Int,
    ): Either<MiruError.PersistenceError, Int> {
        val ordered =
            subscriptions.values
                .filter { it.accountId == accountId }
                .sortedWith(compareBy<WebPushSubscriptionRecord> { it.failureCount }.thenByDescending { it.updatedAtMs })
        val toRemove = ordered.drop(maxKeep.coerceAtLeast(0))
        toRemove.forEach { subscriptions.remove(it.id) }
        return Either.Right(toRemove.size)
    }
}

class WebPushCryptoAndDispatcherTest :
    FunSpec({
        val base64Url = Base64.getUrlEncoder().withoutPadding()
        val base64UrlDecoder = Base64.getUrlDecoder()

        test("WebPushCrypto generates P-256 VAPID keys, signs verifiable ES256 JWTs, and round-trips RFC 8291 aes128gcm") {
            val vapid = WebPushCrypto.generateVapidKeyPair()
            vapid.toString() shouldNotContain vapid.privateKeyPkcs8Base64Url
            val pubKey = WebPushCrypto.decodeSubscriberPublicKey(vapid.publicKeyBase64Url).shouldBeRight()
            val privKey = WebPushCrypto.decodeVapidPrivateKey(vapid.privateKeyPkcs8Base64Url).shouldBeRight()

            val authHeader =
                WebPushCrypto
                    .buildVapidAuthorizationHeader(
                        endpointUrl = "https://fcm.googleapis.com:443/fcm/send/abc-123?token=xyz",
                        subject = "mailto:admin@example.com",
                        publicKeyBase64Url = vapid.publicKeyBase64Url,
                        privateKey = privKey,
                        nowMs = 1_700_000_000_000L,
                    ).shouldBeRight()

            authHeader shouldStartWith "vapid t="
            authHeader shouldContain ", k=${vapid.publicKeyBase64Url}"
            val jwt = authHeader.substringAfter("vapid t=").substringBefore(", k=")
            val parts = jwt.split('.')
            parts shouldHaveSize 3

            val claims = MiruJson.decodeFromString<JsonObject>(String(base64UrlDecoder.decode(parts[1]), Charsets.UTF_8))
            claims["aud"]?.jsonPrimitive?.content shouldBe "https://fcm.googleapis.com"
            claims["sub"]?.jsonPrimitive?.content shouldBe "mailto:admin@example.com"

            val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
            verifier.initVerify(pubKey)
            verifier.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
            verifier.verify(base64UrlDecoder.decode(parts[2])) shouldBe true

            // RFC 8291 aes128gcm encrypt/decrypt round-trip
            val subscriberPair = WebPushCrypto.generateEcKeyPair()
            val subscriberAuth = ByteArray(16) { (it + 1).toByte() }
            val plaintext = """{"id":"boot-1","title":"Import complete","detail":"120 plays imported"}""".toByteArray(Charsets.UTF_8)

            val encrypted =
                WebPushCrypto
                    .encryptPayload(
                        plaintext = plaintext,
                        subscriberPublicKey = subscriberPair.public as ECPublicKey,
                        subscriberAuthSecret = subscriberAuth,
                    ).shouldBeRight()
            val decrypted = WebPushCrypto.decryptPayloadForTest(encrypted, subscriberPair, subscriberAuth).shouldBeRight()
            String(decrypted, Charsets.UTF_8) shouldBe String(plaintext, Charsets.UTF_8)
        }

        test("WebPushCrypto rejects malformed keys, off-curve points, wrong auth length, and oversized payloads") {
            WebPushCrypto.decodeSubscriberPublicKey("not-valid-key").shouldBeLeft()
            WebPushCrypto.decodeSubscriberPublicKey("A".repeat(200)).shouldBeLeft()
            WebPushCrypto.decodeSubscriberAuthSecret("A".repeat(100)).shouldBeLeft()
            val offCurve = ByteArray(65).apply {
                this[0] = 0x04
                this[1] = 1
                this[33] = 1
            }
            WebPushCrypto.decodeSubscriberPublicKey(base64Url.encodeToString(offCurve)).shouldBeLeft()
            WebPushCrypto.decodeSubscriberAuthSecret(base64Url.encodeToString(ByteArray(8))).shouldBeLeft()

            val subscriberPair = WebPushCrypto.generateEcKeyPair()
            val tooLarge = ByteArray(WebPushCrypto.MAX_PLAINTEXT_BYTES + 1)
            WebPushCrypto
                .encryptPayload(tooLarge, subscriberPair.public as ECPublicKey, ByteArray(16) { 2 })
                .shouldBeLeft()
        }

        test("WebPushUrlSafety enforces HTTPS-only public endpoints and blocks SSRF targets") {
            val valid = "https://updates.push.services.mozilla.com/wpush/v2/token-abc?k=1"
            WebPushUrlSafety.validateEndpointSyntax(valid).shouldBeRight() shouldBe valid

            WebPushUrlSafety.validateEndpointSyntax("http://updates.push.services.mozilla.com/wpush/v2/abc").shouldBeLeft()
            WebPushUrlSafety.validateEndpointSyntax("https://127.0.0.1/push").shouldBeLeft()
            WebPushUrlSafety.validateEndpointSyntax("https://localhost/push").shouldBeLeft()
            WebPushUrlSafety.validateEndpointSyntax("https://10.0.0.5/push").shouldBeLeft()
            WebPushUrlSafety.validateEndpointSyntax("https://169.254.169.254/latest/meta-data").shouldBeLeft()

            WebPushUrlSafety
                .resolveAndValidateEndpoint(valid) { arrayOf(InetAddress.getByName("192.168.1.10")) }
                .shouldBeLeft()
            WebPushUrlSafety
                .resolveAndValidateEndpoint(valid) { arrayOf(InetAddress.getByName("93.184.216.34")) }
                .shouldBeRight() shouldHaveSize 1
        }

        test("WebPushService and WebPushDispatcher deliver encrypted payloads, prune 410 Gone, and skip unsubscribed accounts") {
            val repo = InMemoryWebPushRepository()
            val encryptionKey = TestCredentials.encryptionKey()
            val nowMs = 1_700_000_000_000L
            val service =
                WebPushService(
                    repository = repo,
                    config = WebPushConfig(enabled = true, subject = "mailto:ops@example.com"),
                    encryptionKey = encryptionKey,
                    clock = { nowMs },
                )

            val user = MiruPrincipal(accountId = "acc-1", username = "alice", role = MiruRole.USER, authSource = AuthSource.SESSION_COOKIE)
            val apiCaller = MiruPrincipal(accountId = "acc-1", username = "alice", role = MiruRole.ADMIN, authSource = AuthSource.API_KEY)

            val config = service.getAccountConfig(user).shouldBeRight()
            config.enabled shouldBe true
            config.vapidPublicKey shouldNotBe null
            config.subscriptions.shouldBeEmpty()

            // API key sessions cannot register interactive browser push subscriptions
            val subscriberPair = WebPushCrypto.generateEcKeyPair()
            val p256dh = base64Url.encodeToString(WebPushCrypto.encodeUncompressedPublicKey(subscriberPair.public as ECPublicKey))
            val authSecret = ByteArray(16) { (it + 7).toByte() }
            val authB64 = base64Url.encodeToString(authSecret)

            service
                .subscribe(apiCaller, "https://push.example/device-1", p256dh, authB64)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            val sub1 =
                service
                    .subscribe(user, "https://push.example/device-1", p256dh, authB64, "Mozilla/5.0")
                    .shouldBeRight()
            val sub2 =
                service
                    .subscribe(user, "https://push.example/device-gone", p256dh, authB64, "Safari/17")
                    .shouldBeRight()

            val requests = CopyOnWriteArrayList<WebPushHttpRequest>()
            val deliveredCount = AtomicInteger(0)
            val allDelivered = CompletableDeferred<Unit>()
            val bus = UserNotificationBus(clock = { nowMs })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dispatcher =
                WebPushDispatcher(
                    notificationBus = bus,
                    webPushService = service,
                    poster = { req, _ ->
                        requests += req
                        val status = if (req.endpointUrl.endsWith("device-gone")) 410 else 201
                        if (deliveredCount.incrementAndGet() >= 2) {
                            allDelivered.complete(Unit)
                        }
                        WebPushHttpResponse(status)
                    },
                    scope = scope,
                    dnsResolver = { arrayOf(InetAddress.getByName("93.184.216.34")) },
                    clock = { nowMs },
                )

            try {
                dispatcher.start()
                // Toast-only (IN_APP_ONLY) notifications must never trigger outbound Web Push traffic.
                bus.emit(
                    UserNotification(
                        targetAccountId = "acc-1",
                        kind = UserNotificationKind.BACKUP_VERIFIED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Backup verified",
                        createdAtMs = nowMs,
                    ),
                )
                bus.emit(
                    UserNotification(
                        targetAccountId = "acc-1",
                        kind = UserNotificationKind.SCHEDULED_JOB_COMPLETED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Auth Session Cleanup completed",
                        createdAtMs = nowMs,
                    ),
                )
                dispatcher.dispatchNotification(
                    UserNotification(
                        id = "direct-toast-only",
                        targetAccountId = "acc-1",
                        kind = UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Libraries synced",
                        createdAtMs = nowMs,
                        channels = NotificationChannel.IN_APP_ONLY,
                    ),
                )
                // Unsubscribed account triggers zero outbound push calls
                bus.emit(
                    UserNotification(
                        targetAccountId = "acc-unsubscribed",
                        kind = UserNotificationKind.BACKUP_CREATED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Backup created",
                        createdAtMs = nowMs,
                    ),
                )
                bus.emit(
                    UserNotification(
                        targetAccountId = "acc-1",
                        kind = UserNotificationKind.IMPORT_COMPLETED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Tautulli import complete",
                        detail = "42 plays imported",
                        actionHref = "/admin?section=import&source=tautulli",
                        actionLabel = "View import",
                        createdAtMs = nowMs,
                    ),
                )

                withTimeout(5_000L) { allDelivered.await() }
                requests shouldHaveSize 2

                val firstBody =
                    WebPushCrypto
                        .decryptPayloadForTest(requests.first().encryptedBody, subscriberPair, authSecret)
                        .shouldBeRight()
                val payloadJson = MiruJson.decodeFromString<JsonObject>(String(firstBody, Charsets.UTF_8))
                payloadJson["title"]?.jsonPrimitive?.content shouldBe "Tautulli import complete"
                payloadJson["detail"]?.jsonPrimitive?.content shouldBe "42 plays imported"
                payloadJson["actionHref"]?.jsonPrimitive?.content shouldBe "/admin?section=import&source=tautulli"

                // Wait briefly for post-response DB updates to settle by stopping dispatcher cleanly
                dispatcher.stop()
                val remaining = service.getAccountConfig(user).shouldBeRight().subscriptions
                remaining.map { it.id } shouldBe listOf(sub1.id)
                remaining.single().lastSuccessAtMs shouldBe nowMs
                sub2.id shouldNotBe sub1.id
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

        test("WebPushService disables cleanly when off or missing key and AppConfigLoader validates subject") {
            val disabledService =
                WebPushService(
                    repository = InMemoryWebPushRepository(),
                    config = WebPushConfig(enabled = false),
                    encryptionKey = TestCredentials.encryptionKey(),
                )
            val principal = MiruPrincipal(accountId = "acc-1", username = "alice", role = MiruRole.USER)
            disabledService.getAccountConfig(principal).shouldBeRight().enabled shouldBe false
            disabledService
                .subscribe(principal, "https://push.example/x", "abc", "def")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            val noKeyService =
                WebPushService(
                    repository = InMemoryWebPushRepository(),
                    config = WebPushConfig(enabled = true),
                    encryptionKey = null,
                )
            noKeyService.isAvailable shouldBe false

            // Read-only follower getAccountConfig(allowProvision = false) does not write VAPID config when absent,
            // and reads persisted VAPID config once provisioned on the leader.
            val sharedRepo = InMemoryWebPushRepository()
            val followerService =
                WebPushService(
                    repository = sharedRepo,
                    config = WebPushConfig(enabled = true),
                    encryptionKey = TestCredentials.encryptionKey(),
                )
            val followerBefore = followerService.getAccountConfig(principal, allowProvision = false).shouldBeRight()
            followerBefore.enabled shouldBe false
            sharedRepo.getVapidConfig().shouldBeRight() shouldBe null

            followerService.ensureVapidProvisioned().shouldBeRight()
            val followerAfter = followerService.getAccountConfig(principal, allowProvision = false).shouldBeRight()
            followerAfter.enabled shouldBe true
            followerAfter.vapidPublicKey shouldNotBe null

            val loaded =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_MODE" to "NONE",
                                "WEB_PUSH_ENABLED" to "false",
                                "WEB_PUSH_SUBJECT" to "https://miru.example.com",
                            ),
                    ).shouldBeRight()
            loaded.webPush.enabled shouldBe false
            loaded.webPush.subject shouldBe "https://miru.example.com"

            AppConfigLoader
                .load(
                    env =
                        mapOf(
                            "AUTH_MODE" to "NONE",
                            "WEB_PUSH_SUBJECT" to "http://insecure.example.com",
                        ),
                ).shouldBeLeft()
        }

        test("WebPushDispatcher isolates per-target timeouts without cancelling healthy sibling devices") {
            val repo = InMemoryWebPushRepository()
            val service =
                WebPushService(
                    repository = repo,
                    config = WebPushConfig(enabled = true),
                    encryptionKey = TestCredentials.encryptionKey(),
                    clock = { 1_700_000_000_000L },
                )
            val user =
                MiruPrincipal(
                    accountId = "acc-timeout",
                    username = "bob",
                    role = MiruRole.USER,
                    authSource = AuthSource.SESSION_COOKIE,
                )
            val p256dh = WebPushCrypto.generateVapidKeyPair().publicKeyBase64Url
            val authB64 = base64Url.encodeToString(ByteArray(16) { 5 })

            val slowSub = service.subscribe(user, "https://push.example/slow-tarpit", p256dh, authB64).shouldBeRight()
            val fastSub = service.subscribe(user, "https://push.example/fast-phone", p256dh, authB64).shouldBeRight()

            val fastDelivered = CompletableDeferred<Unit>()
            val bus = UserNotificationBus(clock = { 1_700_000_000_000L })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dispatcher =
                WebPushDispatcher(
                    notificationBus = bus,
                    webPushService = service,
                    poster = { req, _ ->
                        if (req.endpointUrl.endsWith("slow-tarpit")) {
                            delay(5_000L)
                            WebPushHttpResponse(201)
                        } else {
                            fastDelivered.complete(Unit)
                            WebPushHttpResponse(201)
                        }
                    },
                    scope = scope,
                    dnsResolver = { arrayOf(InetAddress.getByName("93.184.216.34")) },
                    clock = { 1_700_000_000_000L },
                    deliveryTimeout = 100.milliseconds,
                )

            try {
                dispatcher.dispatchNotification(
                    UserNotification(
                        id = "n-timeout-1",
                        targetAccountId = "acc-timeout",
                        kind = UserNotificationKind.BACKUP_CREATED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Backup created",
                        createdAtMs = 1_700_000_000_000L,
                    ),
                )
                fastDelivered.isCompleted shouldBe true
                val rows = repo.listSubscriptionsForAccount("acc-timeout").shouldBeRight().associateBy { it.id }
                rows[slowSub.id]?.failureCount shouldBe 1
                rows[fastSub.id]?.failureCount shouldBe 0
                rows[fastSub.id]?.lastSuccessAtMs shouldBe 1_700_000_000_000L
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

        test("WebPushDispatcher.sendTestPush delivers forceVisible test payloads, scopes by endpoint, and reports failures/pruning") {
            val repo = InMemoryWebPushRepository()
            val nowMs = 1_700_000_100_000L
            val service =
                WebPushService(
                    repository = repo,
                    config = WebPushConfig(enabled = true),
                    encryptionKey = TestCredentials.encryptionKey(),
                    clock = { nowMs },
                )
            val user =
                MiruPrincipal(
                    accountId = "acc-test-push",
                    username = "alice",
                    role = MiruRole.USER,
                    authSource = AuthSource.SESSION_COOKIE,
                )
            val apiCaller = user.copy(authSource = AuthSource.API_KEY)
            val subscriberPair = WebPushCrypto.generateEcKeyPair()
            val p256dh = base64Url.encodeToString(WebPushCrypto.encodeUncompressedPublicKey(subscriberPair.public as ECPublicKey))
            val authSecret = ByteArray(16) { (it + 9).toByte() }
            val authB64 = base64Url.encodeToString(authSecret)

            val okEndpoint = "https://fcm.googleapis.com/fcm/send/ok-device"
            val rejectEndpoint = "https://fcm.googleapis.com/fcm/send/reject-device"
            val goneEndpoint = "https://fcm.googleapis.com/fcm/send/gone-device"
            val errEndpoint = "https://fcm.googleapis.com/fcm/send/error-device"

            val sentRequests = CopyOnWriteArrayList<WebPushHttpRequest>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dispatcher =
                WebPushDispatcher(
                    notificationBus = UserNotificationBus(clock = { nowMs }),
                    webPushService = service,
                    poster = { req, _ ->
                        sentRequests += req
                        when (req.endpointUrl) {
                            okEndpoint -> WebPushHttpResponse(201)
                            rejectEndpoint -> WebPushHttpResponse(403, errorBodySnippet = "VapidPkHashMismatch")
                            goneEndpoint -> WebPushHttpResponse(410, errorBodySnippet = "Unregistered")
                            else -> throw java.io.IOException("connect timed out")
                        }
                    },
                    scope = scope,
                    dnsResolver = { arrayOf(InetAddress.getByName("93.184.216.34")) },
                    clock = { nowMs },
                )

            try {
                // API key sessions forbidden; unsubscribed interactive account returns NotFound
                dispatcher.sendTestPush(apiCaller).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
                dispatcher.sendTestPush(user).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                service.subscribe(user, okEndpoint, p256dh, authB64).shouldBeRight()
                service.subscribe(user, rejectEndpoint, p256dh, authB64).shouldBeRight()
                service.subscribe(user, goneEndpoint, p256dh, authB64).shouldBeRight()
                service.subscribe(user, errEndpoint, p256dh, authB64).shouldBeRight()

                // Targeting a single device delivers only to that endpoint with forceVisible = true
                val singleResult = dispatcher.sendTestPush(user, okEndpoint).shouldBeRight()
                singleResult.attempted shouldBe 1
                singleResult.delivered shouldBe 1
                singleResult.failed shouldBe 0
                singleResult.pruned shouldBe 0
                singleResult.lastError shouldBe null
                sentRequests shouldHaveSize 1

                val decrypted =
                    WebPushCrypto
                        .decryptPayloadForTest(sentRequests.single().encryptedBody, subscriberPair, authSecret)
                        .shouldBeRight()
                val json = MiruJson.decodeFromString<JsonObject>(String(decrypted, Charsets.UTF_8))
                json["kind"]?.jsonPrimitive?.content shouldBe "web_push_test"
                json["forceVisible"]?.jsonPrimitive?.content shouldBe "true"
                json["actionHref"]?.jsonPrimitive?.content shouldBe "/settings#notifications"

                // Unknown endpoint returns NotFound
                dispatcher
                    .sendTestPush(user, "https://fcm.googleapis.com/fcm/send/other")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()

                // Fan-out across all subscriptions reports delivered, failed, and pruned counts cleanly
                val allResult = dispatcher.sendTestPush(user).shouldBeRight()
                allResult.attempted shouldBe 4
                allResult.delivered shouldBe 1
                allResult.failed shouldBe 2
                allResult.pruned shouldBe 1
                allResult.lastError shouldNotBe null
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }
    })
