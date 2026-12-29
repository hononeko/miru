package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.sql.Connection
import java.sql.PreparedStatement

class MediaGraphMergerTest :
    FunSpec({
        test("guidsConflict and EntityUnionFind handle disjoint schemes, same-scheme conflicts, and transitive merges") {
            guidsConflict(emptyList(), listOf("tmdb://1")).shouldBeFalse()
            guidsConflict(listOf("tmdb://1"), emptyList()).shouldBeFalse()
            guidsConflict(listOf("tmdb://1"), listOf("imdb://tt123")).shouldBeFalse()
            guidsConflict(listOf("tmdb://1", "imdb://tt1"), listOf("tmdb://1", "tvdb://9")).shouldBeFalse()
            guidsConflict(listOf("tmdb://1"), listOf("tmdb://2")).shouldBeTrue()

            val uf = EntityUnionFind()
            uf.find(42L) shouldBe 42L
            uf.union(30L, 20L) shouldBe 20L
            uf.union(20L, 10L) shouldBe 10L
            uf.union(30L, 10L) shouldBe 10L
            uf.find(30L) shouldBe 10L
            uf.toMergeMap() shouldBe mapOf(20L to 10L, 30L to 10L)
            uf.toMergeMap().keys.toList() shouldContainExactly listOf(20L, 30L)
        }

        test("mergeDuplicateEntities acquires shared rollup advisory lock before touching entity or rollup tables on PostgreSQL") {
            val dbFile = Files.createTempFile("miru-graph-merger-pg-lock-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                transaction(handle.database) {
                    val realConn = TransactionManager.current().connection.connection as Connection
                    realConn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-1', 'plex-1', 'Plex', 'plex', 'mach-1', 'http://plex.local:32400', 100, 100)",
                        )
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, last_synced_at_ms)
                            VALUES
                              (10, 'movie', 'tmdb://1', 'mov:10', 'Dune', 'dune', 2021, 100),
                              (20, 'movie', 'imdb://tt1', 'mov:20', 'Dune', 'dune', 2021, 100),
                              (30, 'movie', 'tvdb://2', 'mov:30', 'Arrival', 'arrival', 2016, 100),
                              (40, 'movie', 'imdb://tt2', 'mov:40', 'Arrival', 'arrival', 2016, 100)
                            """.trimIndent(),
                        )
                    }

                    val recordedSql = mutableListOf<String>()
                    val recordingConn =
                        Proxy.newProxyInstance(
                            Connection::class.java.classLoader,
                            arrayOf(Connection::class.java),
                        ) { _, method, args ->
                            if (method.name == "createArrayOf") {
                                return@newProxyInstance Proxy.newProxyInstance(
                                    java.sql.Array::class.java.classLoader,
                                    arrayOf(java.sql.Array::class.java),
                                ) { _, arrayMethod, _ ->
                                    when (arrayMethod.name) {
                                        "free" -> Unit
                                        "getArray" -> args?.get(1)
                                        else -> null
                                    }
                                }
                            }
                            val effectiveArgs = args?.copyOf()
                            if (method.name == "prepareStatement" && effectiveArgs != null && effectiveArgs.isNotEmpty()) {
                                val rawSql = effectiveArgs[0] as String
                                recordedSql += rawSql
                                if (rawSql.startsWith("WITH targets(dup_id, survivor_id)")) {
                                    // SQLite does not support PG UNNEST/FOR UPDATE OF/ctid; return a no-op statement
                                    // while preserving the recorded PostgreSQL SQL assertion below.
                                    return@newProxyInstance Proxy.newProxyInstance(
                                        PreparedStatement::class.java.classLoader,
                                        arrayOf(PreparedStatement::class.java),
                                    ) { _, stmtMethod, _ ->
                                        when (stmtMethod.name) {
                                            "executeUpdate" -> 0
                                            "close", "setArray" -> Unit
                                            else -> null
                                        }
                                    }
                                }
                                // Translate PostgreSQL-only syntax so SQLite executes the same path end-to-end
                                effectiveArgs[0] =
                                    rawSql
                                        .replace("SELECT pg_advisory_xact_lock_shared(?)", "SELECT ?")
                                        .replace(" FOR UPDATE", "")
                                        .replace("ON CONFLICT (media_type, provider_guid) DO NOTHING", "")
                                        .replace(
                                            "INSERT INTO media_entity_guids",
                                            "INSERT OR IGNORE INTO media_entity_guids",
                                        ).replace(" = TRUE", " = 1")
                                        .replace(" = FALSE", " = 0")
                            }
                            try {
                                @Suppress("SpreadOperator")
                                method.invoke(realConn, *effectiveArgs.orEmpty())
                            } catch (e: InvocationTargetException) {
                                throw e.targetException
                            }
                        } as Connection

                    val survivors =
                        mergeDuplicateEntities(
                            conn = recordingConn,
                            dialect = SqlDialectOps.POSTGRES,
                            hasGuidsTable = true,
                            rawMergeMap = mapOf(40L to 30L, 20L to 10L),
                            nowMs = 2_000L,
                        )
                    survivors.toList() shouldContainExactly listOf(10L, 30L)

                    val lockIdx = recordedSql.indexOfFirst { it == "SELECT pg_advisory_xact_lock_shared(?)" }
                    val firstWriteIdx = recordedSql.indexOfFirst { it.startsWith("UPDATE ") || it.startsWith("DELETE ") }
                    lockIdx shouldBe 0
                    lockIdx shouldBeLessThan firstWriteIdx
                    val rollupRepointSqls = recordedSql.filter { it.startsWith("WITH targets(dup_id, survivor_id)") }
                    rollupRepointSqls.size shouldBe 3
                    rollupRepointSqls[0].contains("FROM monthly_media_rollups r") shouldBe true
                    rollupRepointSqls[0].contains("ORDER BY r.utc_month, r.server_id, r.user_id, r.media_type, r.media_key") shouldBe true
                    rollupRepointSqls[0].contains("FOR UPDATE OF r") shouldBe true
                    rollupRepointSqls[1].contains("FROM server_monthly_media_rollups r") shouldBe true
                    rollupRepointSqls[1].contains("ORDER BY r.utc_month, r.server_id, r.media_type, r.media_key") shouldBe true
                    rollupRepointSqls[2].contains("FROM yearly_media_rollups r") shouldBe true
                    rollupRepointSqls[2].contains("ORDER BY r.utc_year, r.server_id, r.media_type, r.media_key") shouldBe true
                }
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }

        test("mergeDuplicateEntities fills survivor guid, parent, and thumb, repoints references, and updates guids table") {
            val dbFile = Files.createTempFile("miru-graph-merger-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                transaction(handle.database) {
                    val conn = TransactionManager.current().connection.connection as Connection

                    // Empty / self-only merge maps are no-ops
                    mergeDuplicateEntities(
                        conn,
                        dialect = SqlDialectOps.SQLITE,
                        hasGuidsTable = true,
                        rawMergeMap = emptyMap(),
                        nowMs = 1_000L,
                    ) shouldBe emptySet()
                    mergeDuplicateEntities(
                        conn,
                        dialect = SqlDialectOps.SQLITE,
                        hasGuidsTable = true,
                        rawMergeMap = mapOf(1L to 1L),
                        nowMs = 1_000L,
                    ) shouldBe emptySet()
                    fetchEntityGuidsByEntityIds(conn, hasGuidsTable = true, entityIds = emptyList()).shouldBeEmpty()

                    // Seed server + show (#10) + 3 episode entities (#20 survivor with null guid/parent/thumb, #30 guid+parent, #40 thumb)
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-1', 'plex-1', 'Plex', 'plex', 'mach-1', 'http://plex.local:32400', 100, 100)",
                        )
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, parent_entity_id, thumb_path, last_synced_at_ms)
                            VALUES
                              (10, 'show', 'tmdb://100', 'show:tmdb://100', 'Show A', 'show a', 2020, NULL, '/show.jpg', 100),
                              (20, 'episode', NULL, 'ep:20', 'Ep 1', 'ep 1', 2020, NULL, NULL, 100),
                              (30, 'episode', 'tmdb://200', 'ep:30', 'Ep 1', 'ep 1', 2020, 10, NULL, 100),
                              (40, 'episode', 'tvdb://300', 'ep:40', 'Ep 1', 'ep 1', 2020, NULL, '/ep1.jpg', 100),
                              (50, 'movie', NULL, 'mov:50', 'Movie Surv', 'movie surv', 2021, NULL, NULL, 100),
                              (60, 'movie', 'tmdb://500', 'mov:60', 'Movie Dup', 'movie dup', 2021, NULL, '/m.jpg', 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, thumb_path, last_seen_at_ms)
                            VALUES
                              ('srv-1', 'rk-ep-20', 20, 'episode', 1, NULL, 100),
                              ('srv-1', 'rk-ep-30', 30, 'episode', 1, NULL, 100),
                              ('srv-1', 'rk-ep-40', 40, 'episode', 1, '/ep1.jpg', 100),
                              ('srv-1', 'rk-mov-60', 60, 'movie', 1, NULL, 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_requests_cache
                              (id, source_type, source_instance_id, server_id, external_request_id,
                               request_status, media_status, is_4k, media_type, title, media_entity_id,
                               requested_at_ms, synced_at_ms)
                            VALUES
                              ('req-mov-60', 'silo', 'srv-1', 'srv-1', 'ext-60',
                               'completed', 'available', 0, 'movie', 'Movie Dup', 60, 100, 100)
                            """.trimIndent(),
                        )
                    }

                    // Transitive merge (40 -> 30 -> 20) + thumb-only merge (60 -> 50)
                    val survivors =
                        mergeDuplicateEntities(
                            conn = conn,
                            dialect = SqlDialectOps.SQLITE,
                            hasGuidsTable = true,
                            rawMergeMap = mapOf(40L to 30L, 30L to 20L, 60L to 50L),
                            nowMs = 2_000L,
                            hasMediaRequestsTable = true,
                        )
                    survivors shouldContainExactlyInAnyOrder setOf(20L, 50L)

                    conn
                        .prepareStatement("SELECT media_entity_id FROM media_requests_cache WHERE id = 'req-mov-60'")
                        .use { ps ->
                            ps.executeQuery().use { rs ->
                                rs.next().shouldBeTrue()
                                rs.getLong(1) shouldBe 50L
                            }
                        }

                    val guidsByEntity = fetchEntityGuidsByEntityIds(conn, hasGuidsTable = true, entityIds = listOf(20L, 50L))
                    guidsByEntity[20L].orEmpty() shouldContainExactlyInAnyOrder setOf("tmdb://200", "tvdb://300")
                    guidsByEntity[50L].orEmpty() shouldContainExactlyInAnyOrder setOf("tmdb://500")

                    val checkSql = "SELECT provider_guid, parent_entity_id, thumb_path FROM media_entities WHERE id = 20"
                    conn.prepareStatement(checkSql).use { ps ->
                        ps.executeQuery().use { rs ->
                            rs.next().shouldBeTrue()
                            (rs.getString(1) in setOf("tmdb://200", "tvdb://300")).shouldBeTrue()
                            rs.getLong(2) shouldBe 10L
                            rs.getString(3) shouldBe "/ep1.jpg"
                        }
                    }

                    // Also exercise fetchEntityGuidsByEntityIds with hasGuidsTable = false
                    val primaryOnly = fetchEntityGuidsByEntityIds(conn, hasGuidsTable = false, entityIds = listOf(50L))
                    primaryOnly[50L].orEmpty() shouldContainExactlyInAnyOrder setOf("tmdb://500")
                }
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }

        test("MediaGraphStore binds booleans via SqlDialectOps (setInt on SQLite, setBoolean on PostgreSQL)") {
            val dbFile = Files.createTempFile("miru-graph-bool-bind-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                transaction(handle.database) {
                    val realConn = TransactionManager.current().connection.connection as Connection
                    realConn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-b', 'plex-b', 'Plex B', 'plex', 'mach-b', 'http://plex-b.local:32400', 100, 100)",
                        )
                    }

                    val sqliteSetBooleanCalls = mutableListOf<String>()
                    val sqliteSetIntBindings = mutableListOf<Triple<String, Int, Int>>()
                    val sqliteProxy =
                        wrapBooleanRecordingConnection(
                            realConn = realConn,
                            translatePostgresSyntax = false,
                            onSetBoolean = { sql, idx, value -> sqliteSetBooleanCalls += "$sql [$idx=$value]" },
                            onSetInt = { sql, idx, value -> sqliteSetIntBindings += Triple(sql, idx, value) },
                        )

                    // 1) syncFromCacheItems exercises upsertEntityKeys(isLive=true) + refreshEntitiesLiveState(isAvailable=true)
                    MediaGraphStore.syncFromCacheItems(
                        conn = sqliteProxy,
                        items =
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-b",
                                    sectionKey = "sec-1",
                                    ratingKey = "rk-live",
                                    mediaType = "movie",
                                    title = "Arrival",
                                    year = 2016,
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                    providerGuid = "tmdb://329865",
                                ),
                            ),
                        nowMs = 1_000L,
                    )

                    // 2) markPrunedKeysOffline exercises refreshEntitiesLiveState(isAvailable=false)
                    MediaGraphStore.markPrunedKeysOffline(
                        conn = sqliteProxy,
                        serverId = "srv-b",
                        deletedRatingKeys = listOf("rk-live"),
                        deletedGrandparentKeys = emptyList(),
                        nowMs = 2_000L,
                    )

                    // 3) resolveEntitiesForHistoryMedia exercises insertEntityKeysIfAbsent(isLive=false)
                    val resolved =
                        MediaGraphStore.resolveEntitiesForHistoryMedia(
                            conn = sqliteProxy,
                            items =
                                listOf(
                                    HistoryMediaEntityInput(
                                        fingerprint = "fp-hist-1",
                                        serverId = "srv-b",
                                        ratingKey = "rk-hist-only",
                                        mediaType = "movie",
                                        title = "Interstellar",
                                        grandparentTitle = null,
                                        year = 2014,
                                        thumbPath = null,
                                        providerGuid = "tmdb://157336",
                                    ),
                                ),
                            nowMs = 3_000L,
                        )
                    val histEntityId = resolved.getValue("fp-hist-1")

                    // SQLite must NEVER receive direct PreparedStatement.setBoolean calls from MediaGraphStore
                    sqliteSetBooleanCalls.shouldBeEmpty()
                    sqliteSetIntBindings.any { (sql, idx, v) ->
                        sql.startsWith("INSERT INTO media_entity_keys") && idx == 5 && v == 1
                    }.shouldBeTrue()
                    sqliteSetIntBindings.any { (sql, idx, v) ->
                        sql.startsWith("INSERT OR IGNORE INTO media_entity_keys") && idx == 5 && v == 0
                    }.shouldBeTrue()
                    sqliteSetIntBindings.any { (sql, idx, v) ->
                        sql.startsWith("UPDATE media_entities SET live_server_id") && idx == 3 && v == 1
                    }.shouldBeTrue()
                    sqliteSetIntBindings.any { (sql, idx, v) ->
                        sql.startsWith("UPDATE media_entities SET live_server_id") && idx == 3 && v == 0
                    }.shouldBeTrue()

                    // 4) PostgreSQL dialect binds native booleans via PreparedStatement.setBoolean
                    realConn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET is_live = 1 WHERE server_id = 'srv-b' AND rating_key = 'rk-hist-only'",
                        )
                    }
                    val pgSetBooleanBindings = mutableListOf<Triple<String, Int, Boolean>>()
                    val pgProxy =
                        wrapBooleanRecordingConnection(
                            realConn = realConn,
                            translatePostgresSyntax = true,
                            onSetBoolean = { sql, idx, value -> pgSetBooleanBindings += Triple(sql, idx, value) },
                            onSetInt = { _, _, _ -> },
                        )
                    MediaGraphStore.refreshEntitiesLiveState(pgProxy, SqlDialectOps.POSTGRES, listOf(histEntityId), nowMs = 4_000L)
                    realConn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET is_live = 0 WHERE server_id = 'srv-b' AND rating_key = 'rk-hist-only'",
                        )
                    }
                    MediaGraphStore.refreshEntitiesLiveState(pgProxy, SqlDialectOps.POSTGRES, listOf(histEntityId), nowMs = 5_000L)

                    val pgAvailFlags =
                        pgSetBooleanBindings
                            .filter { (sql, idx, _) -> sql.startsWith("UPDATE media_entities SET live_server_id") && idx == 3 }
                            .map { it.third }
                    pgAvailFlags shouldContain true
                    pgAvailFlags shouldContain false
                }
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }

        test("loadPrimaryLiveKeysChunk and refreshEntitiesLiveState never mix thumb_path across servers") {
            val dbFile = Files.createTempFile("miru-graph-thumb-isolation-", ".db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbFile.toString())).shouldBeRight()
            try {
                transaction(handle.database) {
                    val conn = TransactionManager.current().connection.connection as Connection
                    conn.createStatement().use { st ->
                        st.execute(
                            """
                            INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms)
                            VALUES
                              ('0344-silo', 'silo', 'Silo', 'silo', 'mach-silo', 'http://silo.local:8080', 100, 100),
                              ('plex-srv', 'plex', 'Plex', 'plex', 'mach-plex', 'http://plex.local:32400', 100, 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, is_available, last_synced_at_ms)
                            VALUES
                              (100, 'movie', 'tmdb://15883', 'guid:movie:tmdb://15883', 'Heat', 'heat', 1995, 0, 100)
                            """.trimIndent(),
                        )
                        st.execute(
                            """
                            INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, thumb_path, last_seen_at_ms)
                            VALUES
                              ('0344-silo', 'silo-rk-1', 100, 'movie', 1, NULL, 100),
                              ('plex-srv', '15883', 100, 'movie', 1, '/library/metadata/15883/thumb/1', 100)
                            """.trimIndent(),
                        )
                    }

                    // 1) Prefers the live key WITH a non-empty thumb_path instead of copying Plex's thumb onto 0344-silo
                    MediaGraphStore.refreshEntitiesLiveState(conn, SqlDialectOps.SQLITE, listOf(100L), nowMs = 200L)
                    readEntityLiveState(conn, 100L) shouldBe Triple("plex-srv", "15883", "/library/metadata/15883/thumb/1")

                    // 2) Switching primary live server from Plex -> Silo (with null thumb_path) clears Plex's thumb_path
                    conn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET is_live = 0 WHERE server_id = 'plex-srv' AND rating_key = '15883'",
                        )
                    }
                    MediaGraphStore.refreshEntitiesLiveState(conn, SqlDialectOps.SQLITE, listOf(100L), nowMs = 300L)
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", null)

                    // 3) Switching from Plex (with thumb) -> Silo (with its own thumb) replaces thumb_path cleanly
                    conn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET is_live = 1 WHERE server_id = 'plex-srv' AND rating_key = '15883'",
                        )
                        st.execute(
                            "UPDATE media_entity_keys SET thumb_path = '/api/v2/item-posters/silo-1' " +
                                "WHERE server_id = '0344-silo' AND rating_key = 'silo-rk-1'",
                        )
                    }
                    MediaGraphStore.refreshEntitiesLiveState(conn, SqlDialectOps.SQLITE, listOf(100L), nowMs = 400L)
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", "/api/v2/item-posters/silo-1")

                    // 4) Syncing a secondary server item with a different thumb_path never poisons the live entity's thumb_path
                    conn.createStatement().use { st ->
                        st.execute(
                            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('zzz-plex', 'zzz-plex', 'Plex Z', 'plex', 'mach-z', 'http://plex-z.local:32400', 100, 100)",
                        )
                    }
                    MediaGraphStore.syncFromCacheItems(
                        conn = conn,
                        items =
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "zzz-plex",
                                    sectionKey = "sec-1",
                                    ratingKey = "99999",
                                    mediaType = "movie",
                                    title = "Heat (Remastered)",
                                    year = 1995,
                                    addedAtMs = 500L,
                                    updatedAtMs = 500L,
                                    thumbPath = "/library/metadata/99999/thumb/5",
                                    providerGuid = "tmdb://15883",
                                ),
                            ),
                        nowMs = 500L,
                    )
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", "/api/v2/item-posters/silo-1")

                    // 5) Whitespace-only thumb_path on 0344-silo is treated as empty so Plex's live key wins
                    conn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET thumb_path = '   ' " +
                                "WHERE server_id = '0344-silo' AND rating_key = 'silo-rk-1'",
                        )
                    }
                    MediaGraphStore.refreshEntitiesLiveState(conn, SqlDialectOps.SQLITE, listOf(100L), nowMs = 600L)
                    readEntityLiveState(conn, 100L) shouldBe Triple("plex-srv", "15883", "/library/metadata/15883/thumb/1")

                    // 6) Pre-poisoned row with matching live_server_id/live_rating_key self-heals to null when key thumb is null
                    conn.createStatement().use { st ->
                        st.execute(
                            "UPDATE media_entity_keys SET is_live = 0 WHERE server_id IN ('plex-srv', 'zzz-plex')",
                        )
                        st.execute(
                            "UPDATE media_entity_keys SET thumb_path = NULL WHERE server_id = '0344-silo' AND rating_key = 'silo-rk-1'",
                        )
                        st.execute(
                            "UPDATE media_entities SET live_server_id = '0344-silo', live_rating_key = 'silo-rk-1', " +
                                "is_available = 1, thumb_path = '/library/metadata/15883/thumb/1' WHERE id = 100",
                        )
                    }
                    MediaGraphStore.refreshEntitiesLiveState(conn, SqlDialectOps.SQLITE, listOf(100L), nowMs = 700L)
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", null)

                    // 7) History ingestion with Plex thumb_path never poisons a live Silo entity, while still filling offline entities
                    conn.createStatement().use { st ->
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, is_available, thumb_path, last_synced_at_ms)
                            VALUES
                              (101, 'movie', 'tmdb://200101', 'guid:movie:tmdb://200101', 'Offline Film', 'offline film', 2020, 0, NULL, 100)
                            """.trimIndent(),
                        )
                    }
                    MediaGraphStore.resolveEntitiesForHistoryMedia(
                        conn = conn,
                        items =
                            listOf(
                                HistoryMediaEntityInput(
                                    fingerprint = "fp-live-silo-hist",
                                    serverId = "plex-srv",
                                    ratingKey = "15883-hist",
                                    mediaType = "movie",
                                    title = "Heat",
                                    grandparentTitle = null,
                                    year = 1995,
                                    thumbPath = "/library/metadata/15883/thumb/99",
                                    providerGuid = "tmdb://15883",
                                ),
                                HistoryMediaEntityInput(
                                    fingerprint = "fp-offline-hist",
                                    serverId = "plex-srv",
                                    ratingKey = "200101-hist",
                                    mediaType = "movie",
                                    title = "Offline Film",
                                    grandparentTitle = null,
                                    year = 2020,
                                    thumbPath = "/library/metadata/200101/thumb/1",
                                    providerGuid = "tmdb://200101",
                                ),
                            ),
                        nowMs = 800L,
                    )
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", null)
                    readEntityLiveState(conn, 101L) shouldBe Triple(null, null, "/library/metadata/200101/thumb/1")

                    // 8) Merging an offline Plex duplicate with a thumb_path into a live Silo survivor never leaks Plex's thumb_path
                    conn.createStatement().use { st ->
                        st.execute(
                            """
                            INSERT INTO media_entities
                              (id, media_type, provider_guid, canonical_key, title, norm_title, year, is_available, thumb_path, last_synced_at_ms)
                            VALUES
                              (102, 'movie', 'imdb://tt0113277', 'guid:movie:imdb://tt0113277', 'Heat', 'heat', 1995, 0,
                               '/library/metadata/15883/thumb/dup', 100)
                            """.trimIndent(),
                        )
                    }
                    mergeDuplicateEntities(
                        conn = conn,
                        dialect = SqlDialectOps.SQLITE,
                        hasGuidsTable = true,
                        rawMergeMap = mapOf(102L to 100L),
                        nowMs = 900L,
                    )
                    readEntityLiveState(conn, 100L) shouldBe Triple("0344-silo", "silo-rk-1", null)
                }
            } finally {
                handle.close()
                Files.deleteIfExists(dbFile)
            }
        }
    })

private fun readEntityLiveState(
    conn: Connection,
    entityId: Long,
): Triple<String?, String?, String?> =
    conn
        .prepareStatement("SELECT live_server_id, live_rating_key, thumb_path FROM media_entities WHERE id = ?")
        .use { ps ->
            ps.setLong(1, entityId)
            ps.executeQuery().use { rs ->
                rs.next().shouldBeTrue()
                Triple(rs.getString(1), rs.getString(2), rs.getString(3))
            }
        }

private fun wrapBooleanRecordingConnection(
    realConn: Connection,
    translatePostgresSyntax: Boolean,
    onSetBoolean: (String, Int, Boolean) -> Unit,
    onSetInt: (String, Int, Int) -> Unit,
): Connection =
    Proxy.newProxyInstance(
        Connection::class.java.classLoader,
        arrayOf(Connection::class.java),
    ) { _, method, args ->
        val effectiveArgs = args?.copyOf()
        val rawSql =
            if (method.name == "prepareStatement" && effectiveArgs != null && effectiveArgs.isNotEmpty()) {
                (effectiveArgs[0] as String).also { sql ->
                    if (translatePostgresSyntax) {
                        effectiveArgs[0] = sql.replace(" = TRUE", " = 1").replace(" = FALSE", " = 0")
                    }
                }
            } else {
                null
            }
        val result =
            try {
                @Suppress("SpreadOperator")
                method.invoke(realConn, *effectiveArgs.orEmpty())
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        if (rawSql != null && result is PreparedStatement) {
            Proxy.newProxyInstance(
                PreparedStatement::class.java.classLoader,
                arrayOf(PreparedStatement::class.java),
            ) { _, stmtMethod, stmtArgs ->
                when (stmtMethod.name) {
                    "setBoolean" -> onSetBoolean(rawSql, stmtArgs[0] as Int, stmtArgs[1] as Boolean)
                    "setInt" -> onSetInt(rawSql, stmtArgs[0] as Int, stmtArgs[1] as Int)
                }
                try {
                    @Suppress("SpreadOperator")
                    stmtMethod.invoke(result, *stmtArgs.orEmpty())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        } else {
            result
        }
    } as Connection
