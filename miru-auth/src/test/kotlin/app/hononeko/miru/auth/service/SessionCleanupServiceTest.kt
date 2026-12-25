package app.hononeko.miru.auth.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.hours

private class FakeAuthSessionRepository(
    var nextDeleteExpiredResult: (Long) -> Either<MiruError.PersistenceError, Int>,
) : AuthSessionRepository {
    val deleteExpiredCalls = mutableListOf<Long>()
    val observedPriorities = mutableListOf<WritePriority?>()

    override suspend fun insert(session: AuthSessionRecord): Either<MiruError.PersistenceError, AuthSessionRecord> =
        session.right()

    override suspend fun findByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, AuthSessionRecord?> =
        null.right()

    override suspend fun findSessionAuthContextByTokenHash(
        tokenHash: String,
    ): Either<MiruError.PersistenceError, SessionAuthContext?> = null.right()

    override suspend fun touchLastSeen(
        id: String,
        lastSeenAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> = false.right()

    override suspend fun deleteByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, Boolean> =
        false.right()

    override suspend fun deleteByAccountId(accountId: String): Either<MiruError.PersistenceError, Int> = 0.right()

    override suspend fun deleteExpired(nowMs: Long): Either<MiruError.PersistenceError, Int> {
        deleteExpiredCalls += nowMs
        observedPriorities += coroutineContext[DbWritePriorityContext]?.priority
        return nextDeleteExpiredResult(nowMs)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionCleanupServiceTest :
    FunSpec({
        test("runs startup and periodic hourly sweeps, handles Left and exceptions without crashing, and stops cleanly") {
            runTest {
                val nowMs = AtomicLong(10_000L)
                val step = AtomicInteger(0)
                val repo =
                    FakeAuthSessionRepository {
                        when (step.getAndIncrement()) {
                            0 -> 3.right()
                            1 -> 0.right()
                            2 -> MiruError.PersistenceError("deleteExpired", "temporary db busy").left()
                            3 -> throw IllegalStateException("unexpected driver failure")
                            else -> 2.right()
                        }
                    }

                val cleanedTimestamps = mutableListOf<Long>()
                val service =
                    SessionCleanupService(
                        sessionRepository = repo,
                        scope = this,
                        clock = { nowMs.get() },
                        onExpiredCleaned = { ts -> cleanedTimestamps += ts },
                    )

                // Idempotent start() runs startup sweep immediately
                service.start()
                service.start()
                runCurrent()
                repo.deleteExpiredCalls shouldBe listOf(10_000L)

                // Tick 1 (0 deleted)
                nowMs.addAndGet(3_600_000L)
                advanceTimeBy(1.hours)
                runCurrent()
                repo.deleteExpiredCalls shouldBe listOf(10_000L, 3_610_000L)

                // Tick 2 (PersistenceError Left -> loop stays alive)
                nowMs.addAndGet(3_600_000L)
                advanceTimeBy(1.hours)
                runCurrent()
                repo.deleteExpiredCalls shouldBe listOf(10_000L, 3_610_000L, 7_210_000L)

                // Tick 3 (unexpected Exception -> loop stays alive)
                nowMs.addAndGet(3_600_000L)
                advanceTimeBy(1.hours)
                runCurrent()
                repo.deleteExpiredCalls shouldBe listOf(10_000L, 3_610_000L, 7_210_000L, 10_810_000L)

                // Tick 4 (recovers and deletes 2)
                nowMs.addAndGet(3_600_000L)
                advanceTimeBy(1.hours)
                runCurrent()
                repo.deleteExpiredCalls shouldBe listOf(10_000L, 3_610_000L, 7_210_000L, 10_810_000L, 14_410_000L)
                cleanedTimestamps shouldBe listOf(10_000L, 3_610_000L, 14_410_000L)

                service.stop()

                // Advancing time after stop triggers no further sweeps
                advanceTimeBy(2.hours)
                runCurrent()
                repo.deleteExpiredCalls.size shouldBe 5

                // cleanupOnce returns typed Left on error
                repo.nextDeleteExpiredResult = { MiruError.PersistenceError("deleteExpired", "boom").left() }
                service.cleanupOnce().shouldBeLeft().shouldBeInstanceOf<MiruError.PersistenceError>()
                repo.observedPriorities.all { it == WritePriority.BACKGROUND } shouldBe true
            }
        }
    })
