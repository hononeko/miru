package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.TelemetryStateRecord
import app.hononeko.miru.persistence.repository.TelemetryStateRepository
import app.hononeko.miru.scheduler.CronExpression
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours

private class InMemoryTelemetryStateRepository(
    var failReads: Boolean = false,
) : TelemetryStateRepository {
    var record: TelemetryStateRecord? = null
    val getOrCreateCalls = AtomicInteger(0)
    val recordSentCalls = AtomicInteger(0)

    override suspend fun get(): Either<MiruError.PersistenceError, TelemetryStateRecord?> =
        if (failReads) Either.Left(MiruError.PersistenceError("telemetry_state_get", "db down")) else Either.Right(record)

    override suspend fun getOrCreate(
        installationId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord> {
        getOrCreateCalls.incrementAndGet()
        if (failReads) return Either.Left(MiruError.PersistenceError("telemetry_state_get_or_create", "db down"))
        val existing = record
        if (existing != null) return Either.Right(existing)
        val created = TelemetryStateRecord(installationId = installationId, createdAtMs = nowMs, updatedAtMs = nowMs)
        record = created
        return Either.Right(created)
    }

    override suspend fun recordSent(
        version: String,
        sentAtMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord?> {
        recordSentCalls.incrementAndGet()
        val existing = record ?: return Either.Right(null)
        val updated =
            existing.copy(
                lastSentAtMs = sentAtMs,
                lastSentVersion = version,
                updatedAtMs = sentAtMs,
            )
        record = updated
        return Either.Right(updated)
    }
}

class VersionTelemetryServiceTest :
    FunSpec({
        test("isReportableVersion skips dev and blank, and reports SemVer, prereleases, and edge") {
            VersionTelemetryService.isReportableVersion("dev") shouldBe false
            VersionTelemetryService.isReportableVersion("DEV") shouldBe false
            VersionTelemetryService.isReportableVersion("  ") shouldBe false
            VersionTelemetryService.isReportableVersion("2.6.0") shouldBe true
            VersionTelemetryService.isReportableVersion("2.6.0-rc.9") shouldBe true
            VersionTelemetryService.isReportableVersion("edge") shouldBe true
            VersionTelemetryService.isReportableVersion("bad version!") shouldBe false
        }

        test("cronForInstallationId produces a valid deterministic daily UTC cron expression") {
            val id = "550e8400-e29b-41d4-a716-446655440000"
            val cron = VersionTelemetryService.cronForInstallationId(id)
            cron shouldBe VersionTelemetryService.cronForInstallationId(id)
            CronExpression.parse(cron).shouldBeRight()
        }

        test("never persists installationId or calls sender when disabled or running on in-memory DB") {
            val repo = InMemoryTelemetryStateRepository()
            val sendCalls = AtomicInteger(0)
            val sender = TelemetrySender { _, _, _ ->
                sendCalls.incrementAndGet()
                Either.Right(Unit)
            }

            val disabled =
                VersionTelemetryService(
                    currentVersion = "2.6.0",
                    enabled = false,
                    isInMemoryDatabase = false,
                    sender = sender,
                    stateRepository = repo,
                )
            disabled.resolveInstallationId().shouldBeNull()
            disabled.defaultCronExpression() shouldBe VersionTelemetryService.FALLBACK_CRON_EXPRESSION
            disabled.reportVersion(force = true).shouldBeRight() shouldBe "Anonymous version telemetry is disabled"
            repo.getOrCreateCalls.get() shouldBe 0
            sendCalls.get() shouldBe 0

            val inMemory =
                VersionTelemetryService(
                    currentVersion = "2.6.0",
                    enabled = true,
                    isInMemoryDatabase = true,
                    sender = sender,
                    stateRepository = repo,
                )
            inMemory.resolveInstallationId().shouldBeNull()
            inMemory.reportVersion(force = true).shouldBeRight() shouldBe "Skipped (in-memory database)"
            repo.getOrCreateCalls.get() shouldBe 0
            sendCalls.get() shouldBe 0
        }

        test("skips dev and blank versions without emitting pings") {
            val repo = InMemoryTelemetryStateRepository()
            val sendCalls = AtomicInteger(0)
            val service =
                VersionTelemetryService(
                    currentVersion = "dev",
                    enabled = true,
                    sender = { _, _, _ ->
                        sendCalls.incrementAndGet()
                        Either.Right(Unit)
                    },
                    stateRepository = repo,
                )
            service.reportVersion(force = true).shouldBeRight() shouldBe "Skipped (non-reportable version: dev)"
            sendCalls.get() shouldBe 0
        }

        test("enforces 20h cron cooldown, bypasses cooldown on manual run, and persists state on success") {
            val repo = InMemoryTelemetryStateRepository()
            val nowMs = AtomicLong(1_700_000_000_000L)
            val sent = mutableListOf<Triple<String, String, String>>()
            val fixedId = "11111111-2222-4333-8444-555555555555"

            val service =
                VersionTelemetryService(
                    currentVersion = "2.6.0-rc.9",
                    enabled = true,
                    sender = { url, id, version ->
                        sent += Triple(url, id, version)
                        Either.Right(Unit)
                    },
                    stateRepository = repo,
                    cronCooldown = 20.hours,
                    clockMs = { nowMs.get() },
                    installationIdGenerator = { fixedId },
                )

            service.resolveInstallationId() shouldBe fixedId
            service.defaultCronExpression() shouldBe VersionTelemetryService.cronForInstallationId(fixedId)

            // First CRON run sends ping
            service.reportVersion(force = false).shouldBeRight() shouldBe "Reported version 2.6.0-rc.9"
            sent.size shouldBe 1
            sent.single() shouldBe Triple(VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL, fixedId, "2.6.0-rc.9")
            repo.record?.lastSentVersion shouldBe "2.6.0-rc.9"
            repo.record?.lastSentAtMs shouldBe 1_700_000_000_000L

            // Within 20h cooldown -> CRON run skips
            nowMs.addAndGet(10.hours.inWholeMilliseconds)
            service.reportVersion(force = false).shouldBeRight() shouldBe "Skipped (reported recently; version 2.6.0-rc.9)"
            sent.size shouldBe 1

            // Manual run bypasses cooldown
            service.reportVersion(force = true).shouldBeRight() shouldBe "Reported version 2.6.0-rc.9"
            sent.size shouldBe 2

            // After 20h cooldown -> CRON run sends again
            nowMs.addAndGet(21.hours.inWholeMilliseconds)
            service.reportVersion(force = false).shouldBeRight() shouldBe "Reported version 2.6.0-rc.9"
            sent.size shouldBe 3
        }

        test("propagates upstream failure without updating lastSentAtMs and falls back on DB init error") {
            val repo = InMemoryTelemetryStateRepository(failReads = true)
            val failingRepoService =
                VersionTelemetryService(
                    currentVersion = "2.6.0",
                    enabled = true,
                    sender = { _, _, _ -> Either.Right(Unit) },
                    stateRepository = repo,
                )
            failingRepoService.resolveInstallationId().shouldBeNull()
            failingRepoService.defaultCronExpression() shouldBe VersionTelemetryService.FALLBACK_CRON_EXPRESSION

            repo.failReads = false
            val upstreamFailService =
                VersionTelemetryService(
                    currentVersion = "2.6.0",
                    enabled = true,
                    sender = { _, _, _ -> Either.Left(MiruError.UpstreamUnavailable("telemetry", "offline")) },
                    stateRepository = repo,
                )
            upstreamFailService.reportVersion(force = false).shouldBeLeft()
            repo.record?.lastSentAtMs.shouldBeNull()
        }
    })
