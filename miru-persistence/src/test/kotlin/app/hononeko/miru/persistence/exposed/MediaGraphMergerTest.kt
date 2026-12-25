package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.SqlDialectOps
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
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

        test("mergeDuplicateEntities acquires stats_rollup_state FOR UPDATE before touching entity or rollup tables on PostgreSQL") {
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
                            val effectiveArgs = args?.copyOf()
                            if (method.name == "prepareStatement" && effectiveArgs != null && effectiveArgs.isNotEmpty()) {
                                val rawSql = effectiveArgs[0] as String
                                recordedSql += rawSql
                                // Translate PostgreSQL-only syntax so SQLite executes the same path end-to-end
                                effectiveArgs[0] =
                                    rawSql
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

                    val lockIdx = recordedSql.indexOfFirst { it == "SELECT id FROM stats_rollup_state WHERE id = 1 FOR UPDATE" }
                    val firstWriteIdx = recordedSql.indexOfFirst { it.startsWith("UPDATE ") || it.startsWith("DELETE ") }
                    lockIdx shouldBe 0
                    lockIdx shouldBeLessThan firstWriteIdx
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
                            INSERT INTO media_entity_keys (server_id, rating_key, entity_id, media_type, is_live, last_seen_at_ms)
                            VALUES
                              ('srv-1', 'rk-ep-20', 20, 'episode', 1, 100),
                              ('srv-1', 'rk-ep-30', 30, 'episode', 1, 100),
                              ('srv-1', 'rk-mov-60', 60, 'movie', 1, 100)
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
                            hasSeerrRequestsTable = true,
                        )
                    survivors shouldContainExactlyInAnyOrder setOf(20L, 50L)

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
    })
