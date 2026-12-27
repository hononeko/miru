package app.hononeko.miru.notification

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first

class UserNotificationBusTest :
    FunSpec({
        test("assigns monotonic boot-scoped IDs and replays only strictly newer events for the same account") {
            var nowMs = 1_000L
            val bus = UserNotificationBus(clock = { nowMs }, bootNonce = "boot1234")
            val initialCursor = bus.currentCursor()
            initialCursor shouldBe "boot1234-0"

            bus.emit(
                UserNotification(
                    targetAccountId = "acc-a",
                    kind = UserNotificationKind.LIBRARY_SYNC_COMPLETED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Libraries synced",
                    detail = "2 sections (40 items)",
                    inlineScope = "libraries:sync",
                    actionHref = "/libraries",
                    actionLabel = "View libraries",
                    createdAtMs = nowMs,
                ),
            )
            nowMs += 500L
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-b",
                    kind = UserNotificationKind.BACKUP_CREATED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Backup created",
                    createdAtMs = nowMs,
                ),
            )
            nowMs += 500L
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-a",
                    kind = UserNotificationKind.BACKUP_VERIFIED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Backup verified",
                    createdAtMs = nowMs,
                ),
            )

            // Fresh tab without cursor gets no stale replay.
            bus.recentForAccount("acc-a", afterId = null).shouldBeEmpty()
            bus.recentForAccount("acc-a", afterId = "  ").shouldBeEmpty()

            // Replay from initial cursor returns only acc-a's two notifications in order.
            val fromInitial = bus.recentForAccount("acc-a", afterId = initialCursor)
            fromInitial.map { it.id } shouldContainExactly listOf("boot1234-1", "boot1234-3")
            fromInitial.map { it.title } shouldContainExactly listOf("Libraries synced", "Backup verified")

            // Replay from first notification returns only the second.
            val afterFirst = bus.recentForAccount("acc-a", afterId = "boot1234-1")
            afterFirst.map { it.id } shouldContainExactly listOf("boot1234-3")

            // Replay from latest returns empty.
            bus.recentForAccount("acc-a", afterId = "boot1234-3").shouldBeEmpty()

            // Different account cannot read acc-a's events.
            val accB = bus.recentForAccount("acc-b", afterId = initialCursor)
            accB.map { it.id } shouldContainExactly listOf("boot1234-2")
        }

        test("replays unexpired events across a restart when boot nonce changes and honors TTL") {
            var nowMs = 10_000L
            val bus = UserNotificationBus(retentionTtlMs = 60_000L, clock = { nowMs }, bootNonce = "newboot1")
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-a",
                    kind = UserNotificationKind.IMPORT_COMPLETED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "Import complete",
                    createdAtMs = nowMs,
                ),
            )

            // Cursor from a previous boot replays unexpired entries for the account.
            bus.recentForAccount("acc-a", afterId = "oldboot9-42").map { it.id } shouldContainExactly listOf("newboot1-1")

            // Malformed cursors are rejected rather than triggering replay.
            bus.recentForAccount("acc-a", afterId = "not-a-valid-cursor").shouldBeEmpty()
            bus.recentForAccount("acc-a", afterId = "bad/cursor-1").shouldBeEmpty()

            // Once TTL elapses, entries expire and are no longer replayed.
            nowMs += 60_000L
            bus.recentForAccount("acc-a", afterId = "oldboot9-42").shouldBeEmpty()
        }

        test("enforces per-account cap, max tracked accounts LRU, and clear()") {
            var nowMs = 1_000L
            val bus =
                UserNotificationBus(
                    maxPerAccount = 2,
                    maxTrackedAccounts = 2,
                    retentionTtlMs = 60_000L,
                    clock = { nowMs },
                    bootNonce = "cap00001",
                )
            val start = bus.currentCursor()

            repeat(3) { idx ->
                nowMs += 10L
                bus.emit(
                    UserNotification(
                        targetAccountId = "acc-1",
                        kind = UserNotificationKind.SCHEDULED_JOB_COMPLETED,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Run ${idx + 1}",
                        createdAtMs = nowMs,
                    ),
                )
            }
            bus.recentForAccount("acc-1", afterId = start).map { it.title } shouldContainExactly listOf("Run 2", "Run 3")

            // Emit for acc-2 and acc-3: acc-1 should be evicted as least-recently-used.
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-2",
                    kind = UserNotificationKind.BACKUP_CREATED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "B2",
                    createdAtMs = nowMs,
                ),
            )
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-3",
                    kind = UserNotificationKind.BACKUP_CREATED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "B3",
                    createdAtMs = nowMs,
                ),
            )
            bus.recentForAccount("acc-1", afterId = start).shouldBeEmpty()
            bus.recentForAccount("acc-2", afterId = start) shouldHaveSize 1
            bus.recentForAccount("acc-3", afterId = start) shouldHaveSize 1

            bus.clear()
            bus.recentForAccount("acc-2", afterId = start).shouldBeEmpty()
            bus.recentForAccount("acc-3", afterId = start).shouldBeEmpty()
        }

        test("sanitizes text, strips control characters, rejects unsafe actionHref, and emits live flow events") {
            val bus = UserNotificationBus(bootNonce = "live0001")
            val next = async(start = CoroutineStart.UNDISPATCHED) { bus.events.first() }

            // Blank account or blank title is dropped silently.
            bus.emit(
                UserNotification(
                    targetAccountId = "   ",
                    kind = UserNotificationKind.BACKUP_FAILED,
                    severity = UserNotificationSeverity.ERROR,
                    title = "Ignored",
                    createdAtMs = 1L,
                ),
            )
            bus.emit(
                UserNotification(
                    targetAccountId = "acc-1",
                    kind = UserNotificationKind.BACKUP_FAILED,
                    severity = UserNotificationSeverity.ERROR,
                    title = "\n\t  ",
                    createdAtMs = 1L,
                ),
            )

            bus.emit(
                UserNotification(
                    targetAccountId = " acc-1 ",
                    kind = UserNotificationKind.IMPORT_FAILED,
                    severity = UserNotificationSeverity.ERROR,
                    title = "  Import\nfailed\tbadly  ",
                    detail = "Line1\r\nLine2",
                    actionHref = "https://evil.example/phish",
                    actionLabel = "Click",
                    createdAtMs = 5_000L,
                ),
            )

            val received = next.await()
            received.targetAccountId shouldBe "acc-1"
            received.title shouldBe "Import failed badly"
            received.detail shouldBe "Line1 Line2"
            received.actionHref.shouldBeNull()
            received.actionLabel.shouldBeNull()

            sanitizeNotificationHref("//evil.example") shouldBe null
            sanitizeNotificationHref("/\\evil") shouldBe null
            sanitizeNotificationHref("/admin?section=import&source=tautulli") shouldBe "/admin?section=import&source=tautulli"
            sanitizeNotificationHref("/admin#backups") shouldBe "/admin#backups"
            sanitizeNotificationText("abcdef", maxLength = 4) shouldBe "abc…"
        }

        test("interactiveAccountIdOrNull excludes API_KEY principals and includes SESSION_COOKIE and NO_AUTH") {
            MiruPrincipal(accountId = "admin-1", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.SESSION_COOKIE)
                .interactiveAccountIdOrNull() shouldBe "admin-1"
            MiruPrincipal(accountId = "system-noauth-admin", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.NO_AUTH)
                .interactiveAccountIdOrNull() shouldBe "system-noauth-admin"
            MiruPrincipal(accountId = "admin-1", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.API_KEY)
                .interactiveAccountIdOrNull()
                .shouldBeNull()
        }
    })
