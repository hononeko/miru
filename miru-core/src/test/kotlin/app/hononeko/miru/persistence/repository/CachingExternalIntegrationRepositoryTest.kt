package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicInteger

class CachingExternalIntegrationRepositoryTest :
    FunSpec({
        test("serves reads from snapshot and invalidates on upsert, deleteByType, and explicit invalidateCache") {
            val store = LinkedHashMap<IntegrationType, ExternalIntegrationRecord>()
            val findAllCalls = AtomicInteger(0)
            val delegate =
                object : ExternalIntegrationRepository {
                    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> {
                        findAllCalls.incrementAndGet()
                        return store.values.toList().right()
                    }

                    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
                        store.values.firstOrNull { it.id == id }.right()

                    override suspend fun findByType(
                        type: IntegrationType,
                    ): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> = store[type].right()

                    override suspend fun upsert(
                        record: ExternalIntegrationRecord,
                    ): Either<MiruError.PersistenceError, ExternalIntegrationRecord> {
                        store[record.integrationType] = record
                        return record.right()
                    }

                    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> =
                        (store.remove(type) != null).right()
                }

            var active = true
            val repo = CachingExternalIntegrationRepository(delegate = delegate, isCacheActive = { active })
            repo.isCachingEnabled() shouldBe true

            val seerr =
                ExternalIntegrationRecord(
                    id = "int-seerr-1",
                    integrationType = IntegrationType.SEERR,
                    baseUrl = "http://seerr:5055",
                    encryptedSecret = null,
                    configJson = "{}",
                    enabled = true,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            repo.upsert(seerr).shouldBeRight()
            val genAfterUpsert = repo.snapshotGeneration()

            // Repeated reads hit the snapshot with only 1 delegate findAll()
            repeat(4) {
                repo.findAll().shouldBeRight() shouldContainExactly listOf(seerr)
                repo.findById("int-seerr-1").shouldBeRight() shouldBe seerr
                repo.findByType(IntegrationType.SEERR).shouldBeRight() shouldBe seerr
            }
            findAllCalls.get() shouldBe 1

            // Manual invalidation triggers a fresh reload
            repo.invalidateCache()
            repo.findByType(IntegrationType.SEERR).shouldBeRight() shouldBe seerr
            findAllCalls.get() shouldBe 2

            // Delete drops the snapshot and bumps generation
            repo.deleteByType(IntegrationType.SEERR).shouldBeRight() shouldBe true
            (repo.snapshotGeneration() > genAfterUpsert) shouldBe true
            repo.findByType(IntegrationType.SEERR).shouldBeRight().shouldBeNull()
            findAllCalls.get() shouldBe 3

            // Standby follower mode bypasses snapshot caching
            active = false
            repo.isCachingEnabled() shouldBe false
            repo.findAll().shouldBeRight() shouldBe emptyList()
            repo.findAll().shouldBeRight() shouldBe emptyList()
            findAllCalls.get() shouldBe 5
        }
    })
