package app.hononeko.miru.persistence

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDetailPayload
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDownload
import app.hononeko.miru.requests.CanonicalRequestSeasonProgress
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

private const val MR_TEST_DAY_MS = 86_400_000L

@Suppress("LongMethod")
fun mediaRequestContractSpec(handleProvider: () -> DatabaseHandle) =
    funSpec {
        test("media_requests_cache CRUD, stable ID preservation, per-source pruning, and source status round-trip") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedMediaRequestRepository(handle)

            val serverId = "mr-srv-silo-1"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo One",
                        serverType = "SILO",
                        machineId = "mr-mach-silo-1",
                        baseUrl = "http://silo-mr.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val rec1 =
                MediaRequestCacheRecord(
                    id = "mr-uuid-1",
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    externalRequestId = "silo-req-1",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    is4k = true,
                    mediaType = CanonicalRequestMediaType.TV,
                    title = "Severance",
                    year = 2022,
                    seasons = listOf(1, 2),
                    tmdbId = 95396L,
                    tvdbId = 371980L,
                    sourceOrigin = CanonicalRequestSourceOrigin.DIRECT,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                    detail =
                        MediaRequestDetailPayload(
                            outcomeReason = null,
                            targets =
                                listOf(
                                    CanonicalRequestTarget(
                                        id = "t-1",
                                        quality = "4k",
                                        status = "queued",
                                        integrationKind = "seerr",
                                        externalId = "42",
                                    ),
                                ),
                            download = CanonicalRequestDownload(phase = "downloading", downloads = 2, percent = 45),
                            seasonProgress = listOf(CanonicalRequestSeasonProgress(1, 9, 9)),
                            mirrorRefs = listOfNotNull(CanonicalMirrorRef.of("seerr", "42")),
                        ),
                    requestedAtMs = 10_000L,
                    syncedAtMs = 20_000L,
                )
            repo.upsertBatch(listOf(rec1)).shouldBeRight() shouldBe 1

            // Re-upserting with a different candidate id preserves the original id for stable URLs
            val updated =
                repo
                    .upsertOne(
                        rec1.copy(
                            id = "mr-uuid-should-not-overwrite",
                            requestStatus = CanonicalRequestStatus.DOWNLOADING,
                            syncedAtMs = 30_000L,
                        ),
                    ).shouldBeRight()
            updated.id shouldBe "mr-uuid-1"
            updated.requestStatus shouldBe CanonicalRequestStatus.DOWNLOADING

            val fetched = repo.findById("mr-uuid-1").shouldBeRight().shouldNotBeNull()
            fetched.seasons shouldContainExactly listOf(1, 2)
            fetched.detail.download?.percent shouldBe 45
            fetched.detail.seasonProgress shouldHaveSize 1
            fetched.detail.targets shouldHaveSize 1
            fetched.mirroredProviderHint shouldBe "seerr"
            fetched.mirroredExternalId shouldBe "42"

            // Source status upsert + read
            val status =
                MediaRequestSourceStatusRecord(
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    requestsEnabled = true,
                    accessMode = CanonicalAccessMode.FULL,
                    effectiveDecisions = setOf(CanonicalRequestDecisionKind.APPROVE, CanonicalRequestDecisionKind.DECLINE),
                    needsApprovalCount = 1,
                    inProgressCount = 2,
                    failedCount = 0,
                    doneCount = 5,
                    lastSyncedAtMs = 30_000L,
                )
            repo.upsertSourceStatus(status).shouldBeRight()
            val loadedStatus = repo.findSourceStatus("silo", serverId).shouldBeRight().shouldNotBeNull()
            loadedStatus.accessMode shouldBe CanonicalAccessMode.FULL
            loadedStatus.effectiveDecisions shouldBe
                setOf(CanonicalRequestDecisionKind.APPROVE, CanonicalRequestDecisionKind.DECLINE)

            // Pruning scoped to one source does not touch other sources
            val seerrRec =
                rec1.copy(
                    id = "mr-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-mr",
                    serverId = null,
                    externalRequestId = "42",
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                    detail = MediaRequestDetailPayload.EMPTY,
                )
            repo.upsertBatch(listOf(seerrRec)).shouldBeRight() shouldBe 1
            repo.pruneNotInForSource("silo", serverId, emptySet()).shouldBeRight() shouldBe 1
            repo.findById("mr-uuid-1").shouldBeRight().shouldBeNull()
            repo.findById("mr-seerr-42").shouldBeRight().shouldNotBeNull()
            repo.deleteById("mr-seerr-42").shouldBeRight() shouldBe true
            repo.deleteById("mr-seerr-42").shouldBeRight() shouldBe false
            repo.findById("mr-seerr-42").shouldBeRight().shouldBeNull()

            // Cleanup
            repo.deleteBySourceType("seerr").shouldBeRight()
            repo.deleteSourceStatus("silo", serverId).shouldBeRight() shouldBe true
            serverRepo.delete(serverId).shouldBeRight()
        }

        test("unified analytics deduplicate mirrored Silo + Seerr pairs across Zombie, Funnel, Personal, and MediaDetails") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val repo = ExposedMediaRequestRepository(handle)

            val serverId = "mr-analytics-srv"
            val nowMs = 1_750_000_000_000L
            val requestedAtMs = nowMs - 100L * MR_TEST_DAY_MS
            val availableAtMs = nowMs - 90L * MR_TEST_DAY_MS

            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "Silo Analytics",
                        serverType = "SILO",
                        machineId = "mr-analytics-mach",
                        baseUrl = "http://silo-analytics.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            libraryRepo
                .upsertSection(LibrarySectionRecord(serverId, "movies-1", "Movies", "movie", updatedAtMs = 1_000L))
                .shouldBeRight()
            libraryRepo
                .upsertMediaItems(
                    items =
                        listOf(
                            MediaItemCacheRecord(
                                serverId = serverId,
                                sectionKey = "movies-1",
                                ratingKey = "rk-dune-1",
                                mediaType = "movie",
                                title = "Dune: Part Two",
                                year = 2024,
                                addedAtMs = availableAtMs,
                                thumbPath = "/thumb/dune",
                                tech = MediaItemTechRecord(fileSizeBytes = 12_000_000_000L, videoResolution = "4k"),
                                providerGuid = "tmdb://693134",
                                updatedAtMs = availableAtMs,
                            ),
                        ),
                ).shouldBeRight()

            val entityId =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://693134"))
                    .shouldBeRight()["tmdb://693134"]
                    .shouldNotBeNull()

            userRepo
                .upsert(
                    UserRecord(
                        id = "mr-user-1",
                        serverId = serverId,
                        externalUserId = "ext-mr-1",
                        username = "alice",
                        displayName = "Alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accountRepo
                .insert(
                    AuthAccountRecord(
                        id = "mr-acc-1",
                        username = "alice-mr",
                        usernameNormalized = "alice-mr",
                        passwordHash = "synthetic-hash",
                        role = "USER",
                        authProvider = "LOCAL",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accountRepo.replaceLinkedMediaUserIds("mr-acc-1", setOf("mr-user-1"), 1_000L).shouldBeRight()

            val siloRow =
                MediaRequestCacheRecord(
                    id = "mr-dedup-silo",
                    sourceType = "silo",
                    sourceInstanceId = serverId,
                    serverId = serverId,
                    externalRequestId = "silo-dune",
                    requestStatus = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    is4k = true,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Dune: Part Two",
                    year = 2024,
                    tmdbId = 693134L,
                    mediaEntityId = entityId,
                    miruUserId = "mr-user-1",
                    miruAccountId = "mr-acc-1",
                    requesterDisplayName = "Alice",
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "9001",
                    requestedAtMs = requestedAtMs,
                    availableAtMs = availableAtMs,
                    syncedAtMs = nowMs,
                )
            val seerrMirrorRow =
                MediaRequestCacheRecord(
                    id = "mr-dedup-seerr",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-analytics",
                    serverId = null,
                    externalRequestId = "9001",
                    requestStatus = CanonicalRequestStatus.APPROVED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    is4k = true,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = null,
                    year = null,
                    tmdbId = 693134L,
                    mediaEntityId = entityId,
                    miruUserId = "mr-user-1",
                    miruAccountId = "mr-acc-1",
                    requesterDisplayName = "Alice",
                    requestedAtMs = requestedAtMs,
                    availableAtMs = availableAtMs,
                    syncedAtMs = nowMs,
                )
            repo.upsertBatch(listOf(siloRow, seerrMirrorRow)).shouldBeRight() shouldBe 2

            // Entity metadata batch lookup works without N+1
            val meta = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight()
            meta[entityId].shouldNotBeNull().title shouldBe "Dune: Part Two"

            // Zombie Requests: counts as 1 logical zombie, not 2!
            val zombies =
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = nowMs - 30L * MR_TEST_DAY_MS,
                            serverId = serverId,
                        ),
                    ).shouldBeRight()
            zombies.totalZombieCount shouldBe 1
            zombies.totalReclaimableBytes shouldBe 12_000_000_000L
            zombies.items.single().canonicalId shouldBe "mr-dedup-silo"
            zombies.items.single().sourceType shouldBe "silo"

            // Request Funnel: counts as 1 requested & 1 available, not 2!
            val funnel = repo.analyzeRequestFunnel(RequestFunnelFilter(serverId = serverId)).shouldBeRight()
            funnel.stages.requestedCount shouldBe 1
            funnel.stages.availableCount shouldBe 1
            funnel.stages.startedByAnyoneCount shouldBe 0

            // Personal Request Funnel: counts as 1 waiting-to-watch request for Alice
            val personal =
                repo
                    .analyzePersonalRequestFunnel(
                        PersonalRequestFunnelFilter(
                            accountId = "mr-acc-1",
                            linkedMediaUserIds = setOf("mr-user-1"),
                        ),
                    ).shouldBeRight()
            personal.hasAnyRequests shouldBe true
            personal.requestedCount shouldBe 1
            personal.availableCount shouldBe 1
            personal.waitingCandidates shouldHaveSize 1
            personal.waitingCandidates.single().canonicalId shouldBe "mr-dedup-silo"

            // MediaDetails provenance: returns 1 deduplicated provenance record with mirrored Seerr partner attached
            val context =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.MOVIE,
                            serverId = serverId,
                            rootRatingKey = "rk-dune-1",
                            itemRatingKey = "rk-dune-1",
                            liveTmdbId = 693134L,
                        ),
                    ).shouldBeRight()
            context.mediaEntityId shouldBe entityId
            context.requests shouldHaveSize 1
            context.requests.single().id shouldBe "mr-dedup-silo"
            context.requests.single().mirroredSources shouldHaveSize 1
            context.requests.single().mirroredSources.single().sourceType shouldBe "seerr"

            // Per-source settings CRUD + countBySource + cascade delete when media server is removed
            val countsMap = repo.countBySource().shouldBeRight()
            countsMap["silo" to serverId] shouldBe 1L
            countsMap["seerr" to "int-seerr-analytics"] shouldBe 1L

            repo
                .upsertSourceSettings(
                    MediaRequestSourceSettingsRecord(
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        serverId = serverId,
                        syncEnabled = true,
                        allowTriage = false,
                        showExternalUrlToViewers = true,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
            val loadedSettings = repo.findSourceSettings("silo", serverId).shouldBeRight().shouldNotBeNull()
            loadedSettings.syncEnabled shouldBe true
            loadedSettings.allowTriage shouldBe false
            loadedSettings.showExternalUrlToViewers shouldBe true
            repo.findAllSourceSettings().shouldBeRight().any { it.sourceInstanceId == serverId } shouldBe true

            // Update existing settings row
            repo
                .upsertSourceSettings(loadedSettings.copy(syncEnabled = false, updatedAtMs = nowMs + 10L))
                .shouldBeRight()
            repo.findSourceSettings("silo", serverId).shouldBeRight().shouldNotBeNull().syncEnabled shouldBe false

            // Clearing server externalUrl resets showExternalUrlToViewers so new URLs are not silently exposed
            repo.clearViewerExternalUrlByServerId(serverId, nowMs + 20L).shouldBeRight() shouldBe 1
            repo
                .findSourceSettings("silo", serverId)
                .shouldBeRight()
                .shouldNotBeNull()
                .showExternalUrlToViewers shouldBe false

            // Cleanup (and verify server delete cascades silo request & settings rows while keeping seerr row untouched until cleaned)
            serverRepo.delete(serverId).shouldBeRight()
            repo.findById("mr-dedup-silo").shouldBeRight().shouldBeNull()
            repo.findSourceSettings("silo", serverId).shouldBeRight().shouldBeNull()
            repo.deleteBySourceType("seerr").shouldBeRight()
            accountRepo.delete("mr-acc-1").shouldBeRight()
        }
    }
