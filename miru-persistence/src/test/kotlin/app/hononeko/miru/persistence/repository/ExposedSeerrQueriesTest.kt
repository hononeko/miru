package app.hononeko.miru.persistence.repository

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.sql.Connection

class ExposedSeerrQueriesTest :
    FunSpec({
        @Suppress("LongParameterList")
        fun seerrRecord(
            requestId: Long,
            mediaType: ExternalMediaType = ExternalMediaType.MOVIE,
            tmdbId: Long? = 100L + requestId,
            mediaEntityId: Long? = null,
            ratingKey: String? = null,
            ratingKey4k: String? = null,
            jellyfinMediaId: String? = null,
            jellyfinMediaId4k: String? = null,
            is4k: Boolean = false,
            seerrUserId: Long? = 1L,
            requesterDisplayName: String? = "Alice",
            miruUserId: String? = "u-alice",
            miruAccountId: String? = "acc-alice",
            requestedAtMs: Long = 1_000_000L,
            availableAtMs: Long? = 1_100_000L,
        ) = SeerrRequestCacheRecord(
            requestId = requestId,
            requestStatus = ExternalRequestStatus.APPROVED,
            mediaStatus = ExternalMediaAvailabilityStatus.AVAILABLE,
            is4k = is4k,
            mediaType = mediaType,
            tmdbId = tmdbId,
            tvdbId = null,
            ratingKey = ratingKey,
            ratingKey4k = ratingKey4k,
            jellyfinMediaId = jellyfinMediaId,
            jellyfinMediaId4k = jellyfinMediaId4k,
            mediaEntityId = mediaEntityId,
            seerrUserId = seerrUserId,
            requesterPlexId = null,
            requesterJellyfinUserId = null,
            requesterEmail = null,
            requesterDisplayName = requesterDisplayName,
            miruUserId = miruUserId,
            miruAccountId = miruAccountId,
            requestedAtMs = requestedAtMs,
            availableAtMs = availableAtMs,
            syncedAtMs = 2_000_000L,
        )

        test("ExposedMediaSeerrContextQueries resolves via grandparent, history dim, liveTmdbId, title, and fallbackKeys") {
            val dbFile = Files.createTempFile("miru-seerr-ctx-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                val repo = ExposedSeerrRequestRepository(handle)
                transaction(handle.database) {
                    val conn = TransactionManager.current().connection.connection as Connection
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-1', 'plex-1', 'Plex', 'plex', 'mach-1', 'http://plex.local:32400', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                                "VALUES ('u-alice', 'srv-1', '1', 'alice', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO auth_accounts " +
                                "(id, username, username_normalized, password_hash, role, created_at_ms, updated_at_ms) " +
                                "VALUES ('acc-alice', 'alice', 'alice', 'hash', 'USER', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                                "VALUES ('srv-1', 'sec-tv', 'TV', 'show', 100)",
                        )
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, live_server_id,
                               thumb_path, last_synced_at_ms)
                            VALUES
                              (101, 'show', 'tmdb://7001', 'show:7001', 'Unique Show', 'unique show', 2022, 'srv-1', '/s.jpg', 100),
                              (102, 'movie', 'tmdb://7002', 'movie:7002', 'History Movie', 'history movie', 2021, 'srv-1', '/m.jpg', 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, last_seen_at_ms)
                            VALUES ('srv-1', 'rk-show-101', 101, 'show', 1, 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entity_guids (media_type, provider_guid, entity_id)
                            VALUES ('movie', 'tmdb://7002', 102)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_items_cache
                              (server_id, rating_key, section_key, media_type, title, grandparent_rating_key, grandparent_title, added_at_ms, updated_at_ms)
                            VALUES
                              ('srv-1', 'rk-ep-101', 'sec-tv', 'episode', 'Pilot', 'rk-show-101', 'Unique Show', 1000, 1000)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO history_media_dim
                              (id, server_id, fingerprint, rating_key, media_type, title, duration_ms, media_entity_id)
                            VALUES
                              (501, 'srv-1', 'fp-501', 'rk-hist-mov', 'movie', 'History Movie', 7200000, 102)
                            """.trimIndent(),
                        )
                    }
                }
                repo
                    .upsertBatch(
                        listOf(
                            seerrRecord(requestId = 1L, mediaType = ExternalMediaType.TV, tmdbId = 7001L, mediaEntityId = 101L),
                            seerrRecord(requestId = 2L, mediaType = ExternalMediaType.MOVIE, tmdbId = 7002L, mediaEntityId = 102L),
                            seerrRecord(requestId = 3L, mediaType = ExternalMediaType.MOVIE, tmdbId = 9999L, mediaEntityId = null),
                            seerrRecord(
                                requestId = 4L,
                                mediaType = ExternalMediaType.MOVIE,
                                tmdbId = null,
                                mediaEntityId = null,
                                ratingKey = "rk-fallback-only",
                            ),
                        ),
                    ).shouldBeRight()

                // 1) TV episode itemRatingKey resolves show via media_items_cache.grandparent_rating_key
                val viaGrandparent =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.TV,
                                serverId = "srv-1",
                                rootRatingKey = "rk-unknown-root",
                                itemRatingKey = "rk-ep-101",
                            ),
                        ).shouldBeRight()
                viaGrandparent.mediaEntityId shouldBe 101L
                viaGrandparent.tmdbId shouldBe 7001L
                viaGrandparent.requests.map { it.requestId } shouldBe listOf(1L)

                // 2) History dim fallback resolves movie entity
                val viaHistory =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.MOVIE,
                                serverId = null,
                                rootRatingKey = "rk-hist-mov",
                                itemRatingKey = "rk-hist-mov",
                            ),
                        ).shouldBeRight()
                viaHistory.mediaEntityId shouldBe 102L
                viaHistory.requests.map { it.requestId } shouldBe listOf(2L)

                // 3) liveTmdbId resolves entity via lookupEntityByTmdbGuid
                val viaLiveTmdb =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.MOVIE,
                                serverId = "srv-1",
                                rootRatingKey = null,
                                itemRatingKey = "rk-missing",
                                liveTmdbId = 7002L,
                            ),
                        ).shouldBeRight()
                viaLiveTmdb.mediaEntityId shouldBe 102L
                viaLiveTmdb.requests.map { it.requestId } shouldBe listOf(2L)

                // 4) Unambiguous TV showTitleFallback resolves show entity
                val viaTitle =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.TV,
                                serverId = "srv-1",
                                rootRatingKey = null,
                                itemRatingKey = "rk-no-match",
                                showTitleFallback = "Unique Show",
                            ),
                        ).shouldBeRight()
                viaTitle.mediaEntityId shouldBe 101L

                // 5) tmdbId-only request lookup (no entity in graph)
                val viaTmdbOnly =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.MOVIE,
                                serverId = "srv-1",
                                rootRatingKey = null,
                                itemRatingKey = "rk-no-entity",
                                liveTmdbId = 9999L,
                            ),
                        ).shouldBeRight()
                viaTmdbOnly.mediaEntityId.shouldBeNull()
                viaTmdbOnly.requests.map { it.requestId } shouldBe listOf(3L)

                // 6) fallbackKeys-only request lookup (no entity, no tmdbId)
                val viaFallbackKey =
                    repo
                        .findMediaSeerrContext(
                            MediaSeerrLookupInput(
                                mediaType = ExternalMediaType.MOVIE,
                                serverId = "srv-1",
                                rootRatingKey = null,
                                itemRatingKey = "rk-fallback-only",
                            ),
                        ).shouldBeRight()
                viaFallbackKey.mediaEntityId.shouldBeNull()
                viaFallbackKey.requests.map { it.requestId } shouldBe listOf(4L)
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }

        test("ExposedZombieRequestQueries covers exact play-count window, requester filter, limit=0, and all sort orders with ties") {
            val dbFile = Files.createTempFile("miru-seerr-zombie-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                val repo = ExposedSeerrRequestRepository(handle)
                // Empty DB returns EMPTY immediately
                repo
                    .findZombieRequests(ZombieRequestFilter(unwatchedCutoffMs = 5_000_000L))
                    .shouldBeRight()
                    .totalZombieCount shouldBe 0

                transaction(handle.database) {
                    val conn = TransactionManager.current().connection.connection as Connection
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-1', 'plex-1', 'Plex', 'plex', 'mach-1', 'http://plex.local:32400', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                                "VALUES ('u-alice', 'srv-1', '1', 'alice', 100, 100), ('u-bob', 'srv-1', '2', 'bob', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO auth_accounts " +
                                "(id, username, username_normalized, password_hash, role, created_at_ms, updated_at_ms) " +
                                "VALUES ('acc-alice', 'alice', 'alice', 'hash', 'USER', 100, 100)",
                        )
                        st.execute(
                            "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                                "VALUES ('srv-1', 'sec-1', 'Movies', 'movie', 100)",
                        )
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, live_server_id,
                               thumb_path, last_synced_at_ms)
                            VALUES
                              (201, 'movie', 'tmdb://8001', 'mov:8001', 'Zombie A', 'zombie a', 2020, 'srv-1', '/a.jpg', 100),
                              (202, 'movie', 'tmdb://8002', 'mov:8002', 'Zombie B', 'zombie b', 2021, 'srv-1', '/b.jpg', 100),
                              (203, 'movie', 'tmdb://8003', 'mov:8003', 'Boundary Played', 'boundary played', 2022, 'srv-1', '/c.jpg', 100),
                              (204, 'movie', 'tmdb://8004', 'mov:8004', 'Pre-Avail Played', 'pre-avail played', 2022, 'srv-1', '/d.jpg', 100),
                              (205, 'show', 'tmdb://8005', 'show:8005', 'Zombie Show', 'zombie show', 2023, 'srv-1', '/s.jpg', 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, last_seen_at_ms)
                            VALUES
                              ('srv-1', 'rk-za', 201, 'movie', 1, 100),
                              ('srv-1', 'rk-zb', 202, 'movie', 1, 100),
                              ('srv-1', 'rk-zc', 203, 'movie', 1, 100),
                              ('srv-1', 'rk-zd', 204, 'movie', 1, 100),
                              ('srv-1', 'rk-zs', 205, 'show', 1, 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                                "VALUES ('srv-1', 'sec-tv', 'TV', 'show', 100)",
                        )
                        st.execute(
                            """
                            INSERT INTO media_items_cache
                              (server_id, rating_key, section_key, media_type, title, year, file_size_bytes,
                               video_resolution, grandparent_rating_key, grandparent_title, added_at_ms, updated_at_ms)
                            VALUES
                              ('srv-1', 'rk-za', 'sec-1', 'movie', 'Zombie A', 2020, 4000000, '1080', NULL, NULL, 1000000, 2000000),
                              ('srv-1', 'rk-zb', 'sec-1', 'movie', 'Zombie B', 2021, NULL, '1080', NULL, NULL, 1000000, 2000000),
                              ('srv-1', 'rk-zc', 'sec-1', 'movie', 'Boundary Played', 2022, 2000000, '1080', NULL, NULL, 1000000, 2000000),
                              ('srv-1', 'rk-zd', 'sec-1', 'movie', 'Pre-Avail Played', 2022, 3000000, '1080', NULL, NULL, 1000000, 2000000),
                              ('srv-1', 'rk-zs-e1', 'sec-tv', 'episode', 'Ep 1', 2023, 1500000, '4k', 'rk-zs', 'Zombie Show', 1000000, 2000000),
                              ('srv-1', 'rk-zs-e2', 'sec-tv', 'episode', 'Ep 2', 2023, 1500000, '1080', 'rk-zs', 'Zombie Show', 1050000, 2000000)
                            """.trimIndent(),
                        )
                        st.execute(
                            "INSERT INTO history_device_dim " +
                                "(id, fingerprint, player_name, player_product, player_platform, normalized_platform) " +
                                "VALUES (1, 'fp-dev', 'Apple TV', 'Plex', 'tvOS', 'tvOS')",
                        )
                        st.execute(
                            "INSERT INTO history_stream_profile_dim " +
                                "(id, fingerprint, media_type, stream_decision, hw_transcode, hdr_tone_mapped) " +
                                "VALUES (1, 'fp-prof', 'movie', 'direct_play', 0, 0)",
                        )
                        st.execute(
                            """
                            INSERT INTO history_media_dim
                              (id, server_id, fingerprint, rating_key, media_type, title, duration_ms, media_entity_id)
                            VALUES
                              (601, 'srv-1', 'fp-601', 'rk-zc', 'movie', 'Boundary Played', 100000, 203),
                              (602, 'srv-1', 'fp-602', 'rk-zd', 'movie', 'Pre-Avail Played', 100000, 204)
                            """.trimIndent(),
                        )
                        // Entity 203 has plays at 500_000 (before floor) AND 2_500_000 (after floor 1_500_000) -> triggers exactPlayCount!
                        // Entity 204 only has a play at 500_000 (before floor 1_500_000) -> floorMs > maxStoppedAtMs -> 0 plays (zombie!)
                        st.execute(
                            """
                            INSERT INTO playback_history
                              (id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec,
                               paused_duration_sec, completion_percent, is_watched, device_dim_id,
                               stream_profile_dim_id, media_dim_id, started_at_ms, stopped_at_ms)
                            VALUES
                              ('h-1', 'srv-1', 'u-bob', 'rk-zc', 95000, 95, 0, 95.0, 1, 1, 1, 601, 400000, 500000),
                              ('h-2', 'srv-1', 'u-bob', 'rk-zc', 95000, 95, 0, 95.0, 1, 1, 1, 601, 2400000, 2500000),
                              ('h-3', 'srv-1', 'u-bob', 'rk-zd', 95000, 95, 0, 95.0, 1, 1, 1, 602, 400000, 500000)
                            """.trimIndent(),
                        )
                    }
                }

                repo
                    .upsertBatch(
                        listOf(
                            seerrRecord(
                                requestId = 10L,
                                mediaEntityId = 201L,
                                ratingKey = "rk-za",
                                ratingKey4k = "rk-za-4k",
                                jellyfinMediaId = "jf-a",
                                jellyfinMediaId4k = "jf-a-4k",
                                miruUserId = "u-alice",
                                miruAccountId = "acc-alice",
                                availableAtMs = 1_500_000L,
                            ),
                            seerrRecord(
                                requestId = 11L,
                                mediaEntityId = 202L,
                                ratingKey = "rk-zb",
                                miruUserId = "u-bob",
                                miruAccountId = null,
                                seerrUserId = 2L,
                                requesterDisplayName = "Bob",
                                availableAtMs = 1_500_000L,
                            ),
                            seerrRecord(
                                requestId = 12L,
                                mediaEntityId = 203L,
                                ratingKey = "rk-zc",
                                miruUserId = "u-alice",
                                miruAccountId = "acc-alice",
                                availableAtMs = 1_500_000L,
                            ),
                            seerrRecord(
                                requestId = 13L,
                                mediaEntityId = 204L,
                                ratingKey = "rk-zd",
                                miruUserId = "u-alice",
                                miruAccountId = "acc-alice",
                                availableAtMs = 1_500_000L,
                            ),
                            seerrRecord(
                                requestId = 14L,
                                mediaType = ExternalMediaType.TV,
                                mediaEntityId = 205L,
                                ratingKey = "rk-zs",
                                miruUserId = "u-alice",
                                miruAccountId = "acc-alice",
                                availableAtMs = 1_500_000L,
                            ),
                        ),
                    ).shouldBeRight()

                // 203 was played after availableAtMs -> excluded under ANYONE; 201, 202, 204, 205 (TV) are zombies!
                for (sort in ZombieRequestSort.entries) {
                    val report =
                        repo
                            .findZombieRequests(
                                ZombieRequestFilter(
                                    scope = ZombieRequestScope.ANYONE,
                                    unwatchedCutoffMs = 2_000_000L,
                                    sort = sort,
                                    limit = 10,
                                ),
                            ).shouldBeRight()
                    report.totalZombieCount shouldBe 4
                    report.items shouldHaveSize 4
                }

                // limit = 0 returns empty items while preserving totalZombieCount
                val countOnly =
                    repo
                        .findZombieRequests(
                            ZombieRequestFilter(
                                unwatchedCutoffMs = 2_000_000L,
                                limit = 0,
                            ),
                        ).shouldBeRight()
                countOnly.totalZombieCount shouldBe 4
                countOnly.items.shouldBeEmpty()

                // Requester filter by account key, user id, and unmatched requester
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = 2_000_000L,
                            requesterId = "account:acc-alice",
                        ),
                    ).shouldBeRight()
                    .totalZombieCount shouldBe 3
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = 2_000_000L,
                            requesterId = "u-bob",
                        ),
                    ).shouldBeRight()
                    .totalZombieCount shouldBe 1
                repo
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = 2_000_000L,
                            requesterId = "nobody",
                        ),
                    ).shouldBeRight()
                    .totalZombieCount shouldBe 0
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }
    })
