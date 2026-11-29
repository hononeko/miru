package app.hononeko.miru.adapter

import app.hononeko.miru.MiruJson
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.http.DisconnectServerResponse
import app.hononeko.miru.http.RemoveServerResponse
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.SharedPostgresContainer
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.session.ReconcileTrigger
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication

class MediaServerDisconnectAndRemoveIntegrationTest :
    FunSpec({
        test("disconnect and remove work end-to-end on PostgreSQL while isolating sibling server data") {
            val handle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_mgmt_test", maxPoolSize = 4))
                    .shouldBeRight()
            DisconnectHarness(
                dir = null,
                handle = handle,
                plexConfig = PlexConfig(encryptionKey = MGMT_ENCRYPTION_KEY, websocketEnabled = false),
                jfConfig = JellyfinConfig(websocketEnabled = false),
            ).use { harness ->
                val (adminKey, _) = harness.seedAdminAndUserKeys()
                seedStoredJellyfinServer(harness, id = "pg-jf")
                seedStoredPlexServer(harness, id = "pg-plex")
                harness.jfRuntime.initialize().shouldBeRight() shouldBe true
                harness.plexRuntime.initialize().shouldBeRight() shouldBe true

                val jfId = harness.jfRuntime.serverIdProvider().shouldBeRight()
                val plexId = harness.plexRuntime.serverIdProvider().shouldBeRight()
                harness.libraryRepo.upsertSection(
                    LibrarySectionRecord(jfId, "jf-l1", "JF Movies", "movie", updatedAtMs = 1L),
                ).shouldBeRight()
                harness.libraryRepo.upsertSection(
                    LibrarySectionRecord(plexId, "p-l1", "Plex Movies", "movie", updatedAtMs = 1L),
                ).shouldBeRight()

                harness.nowMs.set(1_700_000_000_000L)
                harness.jfRuntime.sessionEngine
                    .reconcile(listOf(snapshot("pg-s1", "pg-m1", "Arrival")), ReconcileTrigger.NOTIFICATION)
                    .shouldBeRight()
                harness.nowMs.set(1_700_000_120_000L)

                testApplication {
                    harness.setupInto(this)
                    val disc = client.post("/api/v1/admin/servers/$jfId/disconnect") { header("X-Api-Key", adminKey) }
                    disc.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<DisconnectServerResponse>(disc.bodyAsText()).closedSessions shouldBe 1

                    harness.historyRepo.query(HistoryFilter(serverId = jfId)).shouldBeRight().totalCount shouldBe 1L
                    harness.serverRepo.findById(jfId).shouldBeRight().shouldNotBeNull().encryptedToken.shouldBeNull()

                    val rem = client.delete("/api/v1/admin/servers/$jfId") { header("X-Api-Key", adminKey) }
                    rem.status shouldBe HttpStatusCode.OK
                    val remDto = MiruJson.decodeFromString<RemoveServerResponse>(rem.bodyAsText())
                    remDto.deletedPlays shouldBe 1L
                    remDto.deletedUsers shouldBe 1L
                    remDto.deletedLibraries shouldBe 1L

                    harness.serverRepo.findById(jfId).shouldBeRight().shouldBeNull()
                    harness.libraryRepo.findSectionsByServer(plexId).shouldBeRight() shouldHaveSize 1
                }
            }
        }
    })
