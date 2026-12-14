package app.hononeko.miru.persistence

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryPage
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.repository.WebhookDeliveryRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class WebhookRepositoryDefaultTest :
    FunSpec({
        test("default recordFinalDelivery delegates to insert/update followed by pruneOldest") {
            val calls = mutableListOf<String>()
            val repo =
                object : WebhookDeliveryRepository {
                    override suspend fun insert(
                        record: WebhookDeliveryRecord,
                    ): Either<MiruError.PersistenceError, WebhookDeliveryRecord> {
                        calls += "insert:${record.id}"
                        return record.right()
                    }

                    override suspend fun update(
                        record: WebhookDeliveryRecord,
                    ): Either<MiruError.PersistenceError, Boolean> {
                        calls += "update:${record.id}"
                        return true.right()
                    }

                    override suspend fun query(
                        filter: WebhookDeliveryFilter,
                    ): Either<MiruError.PersistenceError, WebhookDeliveryPage> =
                        WebhookDeliveryPage(emptyList(), 0L, filter.limit, filter.offset).right()

                    override suspend fun pruneOldest(maxRows: Int): Either<MiruError.PersistenceError, Int> {
                        calls += "prune:$maxRows"
                        return 2.right()
                    }
                }

            val record =
                WebhookDeliveryRecord(
                    id = "del-default-1",
                    targetId = "wh-1",
                    targetName = "Notifier",
                    eventId = "evt-1",
                    eventType = "playback.started",
                    status = WebhookDeliveryStatus.DELIVERED,
                    attemptCount = 1,
                    httpStatus = 200,
                    durationMs = 20,
                    errorMessage = null,
                    createdAtMs = 1_000L,
                    completedAtMs = 1_020L,
                )

            repo.recordFinalDelivery(record, alreadyInserted = false, maxRetainedRows = 50).shouldBeRight() shouldBe 2
            repo.recordFinalDelivery(record, alreadyInserted = true, maxRetainedRows = 25).shouldBeRight() shouldBe 2

            calls shouldContainExactly listOf(
                "insert:del-default-1",
                "prune:50",
                "update:del-default-1",
                "prune:25",
            )
        }
    })
