package app.hononeko.miru.importer.port

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ImportOperationCoordinatorTest :
    FunSpec({
        test("enforces single-flight exclusion, names active operation on conflict, and releases idempotently") {
            val coordinator = ImportOperationCoordinator()
            coordinator.currentActiveOperation().shouldBeNull()

            val lease1 = coordinator.tryAcquire("Tautulli import", "tautulli:job-1").shouldBeRight()
            coordinator.currentActiveOperation() shouldBe "Tautulli import"

            val conflict = coordinator.tryAcquire("Tracearr import", "tracearr:job-2").shouldBeLeft()
            conflict.message shouldContain "Tautulli import"
            conflict.message shouldContain "Tracearr import"

            lease1.release()
            coordinator.currentActiveOperation().shouldBeNull()

            val lease2 = coordinator.tryAcquire("Tracearr import", "tracearr:job-2").shouldBeRight()
            coordinator.currentActiveOperation() shouldBe "Tracearr import"

            // Releasing an already-released lease from an older owner must NOT release lease2
            lease1.close()
            coordinator.currentActiveOperation() shouldBe "Tracearr import"

            lease2.close()
            coordinator.currentActiveOperation().shouldBeNull()
        }
    })
