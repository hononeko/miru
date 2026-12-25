package app.hononeko.miru.domain

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class TenantScopeTest :
    FunSpec({
        test("TenantScope distinguishes AllUsers, non-empty Users, and fail-closed empty Users") {
            TenantScope.AllUsers.isFailClosedEmpty.shouldBeFalse()
            TenantScope.AllUsers.toUserIdsOrNull().shouldBeNull()

            val empty = TenantScope.NONE
            empty shouldBe TenantScope.Users(emptySet())
            empty.isEmpty.shouldBeTrue()
            empty.isFailClosedEmpty.shouldBeTrue()
            empty.toUserIdsOrNull() shouldBe emptySet()

            val scoped = TenantScope.of("u-1", "u-2")
            scoped shouldBe TenantScope.of(setOf("u-1", "u-2"))
            scoped.isEmpty.shouldBeFalse()
            scoped.isFailClosedEmpty.shouldBeFalse()
            scoped.toUserIdsOrNull() shouldBe setOf("u-1", "u-2")
        }

        test("MiruPrincipal.tenantScope maps ADMIN to AllUsers and USER to linked Users fail-closed") {
            val admin =
                MiruPrincipal(
                    accountId = "acc-admin",
                    username = "admin",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = setOf("u-1"),
                )
            admin.tenantScope() shouldBe TenantScope.AllUsers
            admin.scopedMediaUserIds().shouldBeNull()

            val linkedUser =
                MiruPrincipal(
                    accountId = "acc-user",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1", "u-2"),
                )
            linkedUser.tenantScope() shouldBe TenantScope.Users(setOf("u-1", "u-2"))
            linkedUser.scopedMediaUserIds() shouldBe setOf("u-1", "u-2")

            val unlinkedUser =
                MiruPrincipal(
                    accountId = "acc-unlinked",
                    username = "bob",
                    role = MiruRole.USER,
                    linkedMediaUserIds = emptySet(),
                )
            unlinkedUser.tenantScope() shouldBe TenantScope.NONE
            unlinkedUser.tenantScope().isFailClosedEmpty.shouldBeTrue()
            unlinkedUser.scopedMediaUserIds() shouldBe emptySet()
        }
    })
