package app.hononeko.miru.health

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException

class ReadinessServiceTest :
    FunSpec({
        test("propagates CancellationException instead of swallowing it as an unhealthy probe") {
            val service =
                ReadinessService(
                    listOf(
                        NamedReadinessCheck("cancelling-probe") {
                            throw CancellationException("caller cancelled readiness probe")
                        },
                    ),
                )

            shouldThrow<CancellationException> {
                service.evaluate()
            }
        }

        test("catches non-cancellation exceptions as unhealthy with sanitized detail and reports healthy checks") {
            val service =
                ReadinessService(
                    listOf(
                        NamedReadinessCheck("ok") { Either.Right(Unit) },
                        NamedReadinessCheck("throwing") { throw IllegalStateException("secret sql details") },
                        NamedReadinessCheck("db") { Either.Left(MiruError.PersistenceError("ping", "timeout")) },
                    ),
                )

            val (ready, response) = service.evaluate()
            ready shouldBe false
            response.status shouldBe "not_ready"
            response.checks["ok"] shouldBe DependencyCheckStatus(status = "healthy")
            response.checks["throwing"] shouldBe DependencyCheckStatus(status = "unhealthy", detail = "Internal dependency check failed")
            response.checks["db"] shouldBe DependencyCheckStatus(status = "unhealthy", detail = "Database check 'ping' failed")
        }
    })
