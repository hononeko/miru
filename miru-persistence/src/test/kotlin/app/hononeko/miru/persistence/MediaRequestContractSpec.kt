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

            // Batch upsert with duplicate external keys deduplicates (last-write-wins) and preserves stable id
            val batchCount =
                repo
                    .upsertBatch(
                        listOf(
                            rec1.copy(
                                id = "mr-uuid-dup-1",
                                requestStatus = CanonicalRequestStatus.APPROVED,
                                syncedAtMs = 31_000L,
                            ),
                            rec1.copy(
                                id = "mr-uuid-dup-2",
                                requestStatus = CanonicalRequestStatus.COMPLETED,
                                syncedAtMs = 32_000L,
                            ),
                        ),
                    ).shouldBeRight()
            batchCount shouldBe 1
            val afterBatch = repo.findById("mr-uuid-1").shouldBeRight().shouldNotBeNull()
            afterBatch.requestStatus shouldBe CanonicalRequestStatus.COMPLETED
            afterBatch.syncedAtMs shouldBe 32_000L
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

        test("merging duplicate media_entities repoints media_requests_cache.media_entity_id to the surviving entity") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val repo = ExposedMediaRequestRepository(handle)

            val srv1 = "mr-merge-srv-1"
            val srv2 = "mr-merge-srv-2"
            val nowMs = 1_750_100_000_000L
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = srv1,
                        name = "Plex Merge A",
                        serverType = "PLEX",
                        machineId = "mr-merge-mach-1",
                        baseUrl = "http://plex-merge-a.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = srv2,
                        name = "Silo Merge B",
                        serverType = "SILO",
                        machineId = "mr-merge-mach-2",
                        baseUrl = "http://silo-merge-b.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            libraryRepo.upsertSection(LibrarySectionRecord(srv1, "sec-1", "Movies", "movie", updatedAtMs = 1_000L)).shouldBeRight()
            libraryRepo.upsertSection(LibrarySectionRecord(srv2, "sec-1", "Movies", "movie", updatedAtMs = 1_000L)).shouldBeRight()

            // Seed two separate entities with disjoint single GUIDs and distinct titles
            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srv1,
                            sectionKey = "sec-1",
                            ratingKey = "rk-merge-a",
                            mediaType = "movie",
                            title = "Merge Entity Repoint Alpha",
                            year = 2025,
                            addedAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                            providerGuid = "tmdb://99887766",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = srv2,
                            sectionKey = "sec-1",
                            ratingKey = "rk-merge-b",
                            mediaType = "movie",
                            title = "Merge Entity Repoint Beta",
                            year = 2025,
                            addedAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                            providerGuid = "imdb://tt99887766",
                            metadataSyncedAtMs = 2_000L,
                        ),
                    ),
                ).shouldBeRight() shouldBe 2

            val entityIdA =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://99887766"))
                    .shouldBeRight()
                    .getValue("tmdb://99887766")
            val entityIdB =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("imdb://tt99887766"))
                    .shouldBeRight()
                    .getValue("imdb://tt99887766")
            val survivorId = minOf(entityIdA, entityIdB)
            val duplicateId = maxOf(entityIdA, entityIdB)
            (survivorId < duplicateId) shouldBe true

            // Attach media_requests_cache rows to the higher-ID duplicate entity that will be deleted on merge
            val siloReq =
                MediaRequestCacheRecord(
                    id = "mr-merge-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = srv2,
                    serverId = srv2,
                    externalRequestId = "silo-merge-repoint-1",
                    requestStatus = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    is4k = false,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Merge Entity Repoint Alpha",
                    year = 2025,
                    tmdbId = 99887766L,
                    ratingKey = "rk-merge-b",
                    mediaEntityId = duplicateId,
                    requesterDisplayName = "Alice",
                    requestedAtMs = nowMs - MR_TEST_DAY_MS,
                    availableAtMs = nowMs - 1_000L,
                    syncedAtMs = nowMs,
                )
            val seerrReq =
                siloReq.copy(
                    id = "mr-merge-seerr-1",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-merge",
                    serverId = null,
                    externalRequestId = "7701",
                )
            repo.upsertBatch(listOf(siloReq, seerrReq)).shouldBeRight() shouldBe 2

            // Upsert an item carrying both GUIDs -> triggers mergeDuplicateEntities(duplicateId -> survivorId)
            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srv1,
                            sectionKey = "sec-1",
                            ratingKey = "rk-merge-a",
                            mediaType = "movie",
                            title = "Merge Entity Repoint Alpha",
                            year = 2025,
                            addedAtMs = 2_000L,
                            updatedAtMs = 3_000L,
                            providerGuid = "tmdb://99887766",
                            externalGuids = listOf("tmdb://99887766", "imdb://tt99887766"),
                            metadataSyncedAtMs = 3_000L,
                        ),
                    ),
                ).shouldBeRight() shouldBe 1

            // media_requests_cache.media_entity_id must be repointed to survivorId, never nulled by ON DELETE SET NULL
            repo.findById("mr-merge-silo-1").shouldBeRight().shouldNotBeNull().mediaEntityId shouldBe survivorId
            repo.findById("mr-merge-seerr-1").shouldBeRight().shouldNotBeNull().mediaEntityId shouldBe survivorId

            val resolvedAfterMerge =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://99887766", "imdb://tt99887766"))
                    .shouldBeRight()
            resolvedAfterMerge["tmdb://99887766"] shouldBe survivorId
            resolvedAfterMerge["imdb://tt99887766"] shouldBe survivorId

            // Media details request context still resolves through the surviving entity
            val context =
                repo
                    .findMediaRequestContext(
                        MediaSeerrLookupInput(
                            mediaType = ExternalMediaType.MOVIE,
                            serverId = srv1,
                            rootRatingKey = "rk-merge-a",
                            itemRatingKey = "rk-merge-a",
                            liveTmdbId = 99887766L,
                        ),
                    ).shouldBeRight()
            context.mediaEntityId shouldBe survivorId
            context.requests.any { it.id == "mr-merge-silo-1" || it.id == "mr-merge-seerr-1" } shouldBe true

            // Cleanup
            repo.deleteById("mr-merge-silo-1").shouldBeRight()
            repo.deleteById("mr-merge-seerr-1").shouldBeRight()
            serverRepo.delete(srv1).shouldBeRight()
            serverRepo.delete(srv2).shouldBeRight()
        }

        test("resolveMediaMetadataForEntities self-heals pre-poisoned media_entities and isolates thumb_path on read") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val libraryRepo = ExposedLibraryRepository(handle)
            val repo = ExposedMediaRequestRepository(handle)

            val siloId = "0344-mr-heal-silo"
            val plexId = "plex-mr-heal"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = siloId,
                        name = "Silo Heal",
                        serverType = "SILO",
                        machineId = "mr-heal-silo-mach",
                        baseUrl = "http://silo-heal.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = plexId,
                        name = "Plex Heal",
                        serverType = "PLEX",
                        machineId = "mr-heal-plex-mach",
                        baseUrl = "http://plex-heal.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            libraryRepo.upsertSection(LibrarySectionRecord(siloId, "sec-1", "Movies", "movie", updatedAtMs = 1_000L)).shouldBeRight()
            libraryRepo.upsertSection(LibrarySectionRecord(plexId, "sec-1", "Movies", "movie", updatedAtMs = 1_000L)).shouldBeRight()

            libraryRepo
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = siloId,
                            sectionKey = "sec-1",
                            ratingKey = "silo-rk-15883",
                            mediaType = "movie",
                            title = "Heal Test Movie",
                            year = 2024,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            thumbPath = null,
                            providerGuid = "tmdb://515883",
                        ),
                        MediaItemCacheRecord(
                            serverId = plexId,
                            sectionKey = "sec-1",
                            ratingKey = "15883",
                            mediaType = "movie",
                            title = "Heal Test Movie",
                            year = 2024,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            thumbPath = "/library/metadata/15883/thumb/1",
                            providerGuid = "tmdb://515883",
                        ),
                    ),
                ).shouldBeRight()

            val entityId =
                libraryRepo
                    .resolveMediaEntityIdsByExternalGuids("movie", listOf("tmdb://515883"))
                    .shouldBeRight()
                    .getValue("tmdb://515883")

            val dialect = SqlDialectOps.forDatabase(handle.database)
            // Simulate a pre-fix poisoned row in media_entities (Silo server paired with Plex's thumb_path)
            handle.database
                .exposedQuery("seed_poisoned_entity") {
                    PreparedQuery(
                        sql = "UPDATE media_entities SET live_server_id = ?, live_rating_key = ?, thumb_path = ? WHERE id = ?",
                        params =
                            listOf(
                                SqlParam.Str(siloId),
                                SqlParam.Str("silo-rk-15883"),
                                SqlParam.Str("/library/metadata/15883/thumb/1"),
                                SqlParam.LongVal(entityId),
                            ),
                    ).executeUpdate(this, dialect)
                }.shouldBeRight()

            // 1) Self-heals to Plex's coherent (server, ratingKey, thumbPath) from media_entity_keys
            val healed = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight().getValue(entityId)
            healed.liveServerId shouldBe plexId
            healed.liveRatingKey shouldBe "15883"
            healed.thumbPath shouldBe "/library/metadata/15883/thumb/1"
            healed.isAvailable shouldBe true

            // 2) With Plex offline, returns Silo with null thumbPath instead of leaking Plex's poisoned thumb_path
            handle.database
                .exposedQuery("mark_plex_key_offline") {
                    PreparedQuery(
                        sql =
                            "UPDATE media_entity_keys SET is_live = ${dialect.falseLiteral} " +
                                "WHERE server_id = ? AND rating_key = ?",
                        params = listOf(SqlParam.Str(plexId), SqlParam.Str("15883")),
                    ).executeUpdate(this, dialect)
                }.shouldBeRight()
            val siloOnly = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight().getValue(entityId)
            siloOnly.liveServerId shouldBe siloId
            siloOnly.liveRatingKey shouldBe "silo-rk-15883"
            siloOnly.thumbPath.shouldBeNull()
            siloOnly.isAvailable shouldBe true

            // 3) Zombie & personal funnel queries ignore poisoned media_entities.thumb_path when footprint thumb is null
            val userRepo = ExposedUserRepository(handle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            userRepo
                .upsert(
                    UserRecord(
                        id = "mr-heal-user",
                        serverId = siloId,
                        externalUserId = "ext-heal-1",
                        username = "heal-user",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accountRepo
                .insert(
                    AuthAccountRecord(
                        id = "mr-heal-acc",
                        username = "heal-acc",
                        usernameNormalized = "heal-acc",
                        passwordHash = "synthetic-hash",
                        role = "USER",
                        authProvider = "LOCAL",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accountRepo.replaceLinkedMediaUserIds("mr-heal-acc", setOf("mr-heal-user"), 1_000L).shouldBeRight()
            repo
                .upsertOne(
                    MediaRequestCacheRecord(
                        id = "mr-heal-req",
                        sourceType = "silo",
                        sourceInstanceId = siloId,
                        serverId = siloId,
                        externalRequestId = "ext-heal-req",
                        requestStatus = CanonicalRequestStatus.COMPLETED,
                        mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        title = "Heal Test Movie",
                        tmdbId = 515883L,
                        mediaEntityId = entityId,
                        miruUserId = "mr-heal-user",
                        miruAccountId = "mr-heal-acc",
                        requestedAtMs = 1_000L,
                        availableAtMs = 2_000L,
                        syncedAtMs = 3_000L,
                    ),
                ).shouldBeRight()

            val zombies =
                repo
                    .findZombieRequests(ZombieRequestFilter(unwatchedCutoffMs = 10_000L, serverId = siloId))
                    .shouldBeRight()
            zombies.items.single().thumbPath.shouldBeNull()

            val personal =
                repo
                    .analyzePersonalRequestFunnel(
                        PersonalRequestFunnelFilter(accountId = "mr-heal-acc", linkedMediaUserIds = setOf("mr-heal-user")),
                    ).shouldBeRight()
            personal.waitingCandidates.single().thumbPath.shouldBeNull()

            // 4) Minimal fixture with is_available = true and no media_entity_keys row falls back to media_entities
            handle.database
                .exposedQuery("delete_entity_keys") {
                    PreparedQuery(
                        sql = "DELETE FROM media_entity_keys WHERE entity_id = ?",
                        params = listOf(SqlParam.LongVal(entityId)),
                    ).executeUpdate(this, dialect)
                }.shouldBeRight()
            val fallback = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight().getValue(entityId)
            fallback.liveServerId shouldBe siloId
            fallback.liveRatingKey shouldBe "silo-rk-15883"
            fallback.thumbPath shouldBe "/library/metadata/15883/thumb/1"
            fallback.isAvailable shouldBe true

            // 5) Archived/offline entity (is_available = false, no live keys) returns null live fields
            handle.database
                .exposedQuery("mark_entity_unavailable") {
                    PreparedQuery(
                        sql = "UPDATE media_entities SET is_available = ${dialect.falseLiteral} WHERE id = ?",
                        params = listOf(SqlParam.LongVal(entityId)),
                    ).executeUpdate(this, dialect)
                }.shouldBeRight()
            val offline = repo.resolveMediaMetadataForEntities(listOf(entityId)).shouldBeRight().getValue(entityId)
            offline.liveServerId.shouldBeNull()
            offline.liveRatingKey.shouldBeNull()
            offline.thumbPath.shouldBeNull()
            offline.isAvailable shouldBe false

            repo.deleteById("mr-heal-req").shouldBeRight()
            accountRepo.delete("mr-heal-acc").shouldBeRight()
            serverRepo.delete(siloId).shouldBeRight()
            serverRepo.delete(plexId).shouldBeRight()
        }

        test("V87 media_request_source_settings baseline_required round-trip, clearBaselineRequired, and countBySource") {
            val handle = handleProvider()
            val serverRepo = ExposedMediaServerRepository(handle)
            val repo = ExposedMediaRequestRepository(handle)
            val serverId = "mr-v87-silo"
            serverRepo
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        name = "V87 Silo",
                        serverType = "SILO",
                        machineId = "mr-v87-mach",
                        baseUrl = "http://silo-v87.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val saved =
                repo
                    .upsertSourceSettings(
                        MediaRequestSourceSettingsRecord(
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            syncEnabled = true,
                            showExternalUrlToViewers = true,
                            baselineRequired = true,
                            updatedAtMs = 5_000L,
                        ),
                    ).shouldBeRight()
            saved.baselineRequired shouldBe true
            repo.findSourceSettings("silo", serverId).shouldBeRight()?.baselineRequired shouldBe true

            repo.clearBaselineRequired("silo", serverId).shouldBeRight() shouldBe true
            repo.findSourceSettings("silo", serverId).shouldBeRight()?.baselineRequired shouldBe false
            repo.clearBaselineRequired("silo", serverId).shouldBeRight() shouldBe false

            repo
                .upsertOne(
                    MediaRequestCacheRecord(
                        id = "mr-v87-rec",
                        sourceType = "silo",
                        sourceInstanceId = serverId,
                        serverId = serverId,
                        externalRequestId = "ext-v87",
                        requestStatus = CanonicalRequestStatus.PENDING,
                        mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                        mediaType = CanonicalRequestMediaType.MOVIE,
                        title = "V87 Film",
                        requestedAtMs = 1_000L,
                        syncedAtMs = 2_000L,
                    ),
                ).shouldBeRight()
            repo.countBySource().shouldBeRight()["silo" to serverId] shouldBe 1L

            serverRepo.delete(serverId).shouldBeRight()
            repo.findSourceSettings("silo", serverId).shouldBeRight().shouldBeNull()
        }

        test("findMirrorCandidates scopes lookups to compatible mediaType + shared identity IDs and short-circuits null-identity rows") {
            val handle = handleProvider()
            val repo = ExposedMediaRequestRepository(handle)

            val siloReq =
                MediaRequestCacheRecord(
                    id = "mr-cand-silo",
                    sourceType = "silo",
                    sourceInstanceId = "srv-cand-1",
                    externalRequestId = "silo-100",
                    requestStatus = CanonicalRequestStatus.PENDING,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PENDING,
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    title = "Arrival",
                    tmdbId = 329865L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                    requestedAtMs = 5_000L,
                    syncedAtMs = 5_000L,
                )
            val seerrMirror =
                siloReq.copy(
                    id = "mr-cand-seerr",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-cand",
                    externalRequestId = "42",
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                    requestedAtMs = 4_900L,
                )
            val unrelatedMovie =
                siloReq.copy(
                    id = "mr-cand-other",
                    externalRequestId = "silo-200",
                    title = "Dune",
                    tmdbId = 438631L,
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                )
            val sameTmdbTvShow =
                siloReq.copy(
                    id = "mr-cand-tv",
                    externalRequestId = "silo-300",
                    mediaType = CanonicalRequestMediaType.TV,
                    title = "Same TMDB TV",
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                )
            val noIdentityReq =
                siloReq.copy(
                    id = "mr-cand-noid",
                    externalRequestId = "silo-400",
                    tmdbId = null,
                    tvdbId = null,
                    mediaEntityId = null,
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                )
            repo.upsertBatch(listOf(siloReq, seerrMirror, unrelatedMovie, sameTmdbTvShow, noIdentityReq)).shouldBeRight() shouldBe 5

            val candidates = repo.findMirrorCandidates(siloReq).shouldBeRight().map { it.id }
            candidates shouldContainExactly listOf("mr-cand-silo", "mr-cand-seerr")

            // 2-hop multi-partner bridge: partner B (tmdbId) discovers Origin A (tmdbId+tvdbId) and expands to partner C (tvdbId)
            val bridgeOrigin =
                siloReq.copy(
                    id = "mr-bridge-origin",
                    externalRequestId = "silo-bridge",
                    tmdbId = 700001L,
                    tvdbId = 800001L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "b1",
                    requestedAtMs = 6_000L,
                )
            val bridgePartnerB =
                bridgeOrigin.copy(
                    id = "mr-bridge-b",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-b",
                    externalRequestId = "b1",
                    tmdbId = 700001L,
                    tvdbId = null,
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                    requestedAtMs = 5_900L,
                )
            val bridgePartnerC =
                bridgeOrigin.copy(
                    id = "mr-bridge-c",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-c",
                    externalRequestId = "c1",
                    tmdbId = null,
                    tvdbId = 800001L,
                    mirroredProviderHint = null,
                    mirroredExternalId = null,
                    requestedAtMs = 5_800L,
                )
            repo.upsertBatch(listOf(bridgeOrigin, bridgePartnerB, bridgePartnerC)).shouldBeRight() shouldBe 3
            repo.findMirrorCandidates(bridgePartnerB).shouldBeRight().map { it.id } shouldContainExactly
                listOf("mr-bridge-origin", "mr-bridge-b", "mr-bridge-c")

            val shortCircuited = repo.findMirrorCandidates(noIdentityReq).shouldBeRight().map { it.id }
            shortCircuited shouldContainExactly listOf("mr-cand-noid")

            repo.deleteBySourceType("silo").shouldBeRight()
            repo.deleteBySourceType("seerr").shouldBeRight()
        }
    }
