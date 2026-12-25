package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.port.PostCommitCoroutineContext
import app.hononeko.miru.persistence.port.PostCommitHookRegistry
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class CachingGuardrailRuleRepositoryTest :
    FunSpec({
        test("caches findAll and findByRuleType, invalidates on upsert and invalidateCache, and bypasses when inactive") {
            val active = AtomicBoolean(true)
            val delegate = mockk<GuardrailRuleRepository>()
            val rule4k =
                GuardrailRuleRecord(
                    ruleType = GuardrailRuleType.TRANSCODE_4K,
                    mode = GuardrailMode.WARN,
                    thresholdInt = null,
                    message = "No 4K transcode",
                    updatedAtMs = 100L,
                    updatedBy = "admin",
                )
            val updatedRule4k = rule4k.copy(mode = GuardrailMode.ENFORCE, updatedAtMs = 200L)
            val rulePaused =
                GuardrailRuleRecord(
                    ruleType = GuardrailRuleType.PAUSED_TIMEOUT,
                    mode = GuardrailMode.DISABLED,
                    thresholdInt = 15,
                    message = "Paused too long",
                    updatedAtMs = 100L,
                    updatedBy = "admin",
                )

            var currentRows = listOf(rule4k)
            coEvery { delegate.findAll() } answers { currentRows.right() }
            coEvery { delegate.upsert(updatedRule4k) } answers {
                currentRows = listOf(updatedRule4k)
                updatedRule4k.right()
            }
            coEvery { delegate.upsert(rulePaused) } throws IllegalStateException("db write failed")

            val repo = CachingGuardrailRuleRepository(delegate = delegate, isCacheActive = { active.get() })
            repo.toString() shouldContain "CachingGuardrailRuleRepository"

            // Initial load populates snapshot; subsequent reads hit cache
            repo.findAll().shouldBeRight() shouldBe listOf(rule4k)
            repo.findByRuleType(GuardrailRuleType.TRANSCODE_4K).shouldBeRight() shouldBe rule4k
            repo.findByRuleType(GuardrailRuleType.CONCURRENT_STREAMS).shouldBeRight() shouldBe null
            coVerify(exactly = 1) { delegate.findAll() }

            // Deferred post-commit invalidation inside an active write transaction
            val hooks = mutableListOf<() -> Unit>()
            val postCommitRegistry =
                object : PostCommitHookRegistry {
                    override val isReadOnly: Boolean = false

                    override fun addPostCommitHook(action: () -> Unit) {
                        hooks += action
                    }
                }
            val genBeforeTx = repo.snapshotGeneration()
            withContext(PostCommitCoroutineContext(postCommitRegistry)) {
                repo.upsert(updatedRule4k).shouldBeRight() shouldBe updatedRule4k
                // Snapshot invalidation is deferred until commit runs hooks
                repo.snapshotGeneration() shouldBe genBeforeTx
            }
            hooks.forEach { it() }
            repo.snapshotGeneration() shouldBe genBeforeTx + 1
            repo.findByRuleType(GuardrailRuleType.TRANSCODE_4K).shouldBeRight() shouldBe updatedRule4k
            coVerify(exactly = 2) { delegate.findAll() }

            // Exception during upsert invalidates snapshot immediately
            val genBeforeThrow = repo.snapshotGeneration()
            shouldThrow<IllegalStateException> { repo.upsert(rulePaused) }
            repo.snapshotGeneration() shouldBe genBeforeThrow + 1
            repo.findAll().shouldBeRight()
            coVerify(exactly = 3) { delegate.findAll() }

            // Explicit invalidateCache drops snapshot
            val genBeforeClear = repo.snapshotGeneration()
            repo.invalidateCache()
            repo.snapshotGeneration() shouldBe genBeforeClear + 1
            repo.findAll().shouldBeRight()
            coVerify(exactly = 4) { delegate.findAll() }

            // Inactive cache (follower) reads straight through every time
            active.set(false)
            repo.findAll().shouldBeRight()
            repo.findByRuleType(GuardrailRuleType.TRANSCODE_4K).shouldBeRight() shouldBe updatedRule4k
            coVerify(exactly = 6) { delegate.findAll() }
        }
    })
