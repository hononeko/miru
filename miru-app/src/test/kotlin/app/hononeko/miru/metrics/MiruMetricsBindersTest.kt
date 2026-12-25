package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

class MiruMetricsBindersTest :
    FunSpec({
        test("all five domain meter binders register bounded Prometheus metrics independently") {
            val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            try {
                val liveBinder =
                    LiveStreamMetricsBinder(
                        registry = registry,
                        allServerNamesProvider = { mapOf("srv-1111" to "Plex", "srv-2222" to "Plex") },
                        useMultiServerWebsocket = true,
                    )
                val libraryBinder = LibraryMetricsBinder(registry = registry)
                val cacheBinder = CacheAndAnalyticsMetricsBinder(registry = registry)
                val dbBinder = DatabaseAndJobMetricsBinder(registry = registry)
                val backupBinder = SystemAndBackupMetricsBinder(registry = registry)

                liveBinder.replaceActiveSessions(
                    listOf(
                        ActiveSessionRecord(
                            serverId = "srv-1111",
                            sessionKey = "s-1",
                            sessionId = "plex-1",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-1",
                                    mediaType = "movie",
                                    title = "Heat",
                                    durationMs = 7_200_000L,
                                ),
                            viewOffsetMs = 1_000L,
                            state = "playing",
                            streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true, bandwidthKbps = 9_500),
                            player = PlayerRecord(playerName = "ATV", location = "wan"),
                            startedAtMs = 1_000L,
                            lastSeenAtMs = 2_000L,
                        ),
                    ),
                )
                liveBinder.onWebsocketStateEvent(
                    ServerWebsocketStateEvent(runtimeKey = "srv-1111", serverId = "srv-1111", serverName = "Plex", connected = true),
                )
                liveBinder.recordServerWebsocketReconnect(
                    ServerWebsocketReconnectEvent(runtimeKey = "srv-1111", serverId = "srv-1111", serverName = "Plex"),
                )

                libraryBinder.publish(
                    listOf(
                        LibrarySectionRecord(
                            serverId = "srv-1111",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 120,
                            totalSizeBytes = 42_000_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ) { serverId -> liveBinder.resolveServerLabel(serverId) }

                cacheBinder.registerArtworkCacheGauges { tier ->
                    ArtworkCacheTierStats(bytes = if (tier == ArtworkCacheTier.L1) 4_096L else 8_192L, entries = 3)
                }
                cacheBinder.registerStatsCacheGauges(bytesProvider = { 2_048L }, entriesProvider = { 5 })
                // Idempotent duplicate registration should be ignored safely.
                cacheBinder.registerStatsCacheGauges(bytesProvider = { 9_999L }, entriesProvider = { 99 })
                cacheBinder.recordStatsCacheLookup("overview", hit = true)
                cacheBinder.recordStatsCacheStaleHit("overview")
                cacheBinder.recordStatsCacheEviction(StatsCacheEvictionReason.CAPACITY)
                cacheBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.PLAYBACK)
                cacheBinder.recordAnalyticsQueryDuration("overview", "30d", 5_000_000L)
                cacheBinder.recordArtworkCacheLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.HIT)

                dbBinder.recordCoreWriteDuration("history_insert", 2_000_000L)
                dbBinder.recordDbWriteWaitDuration("high", 1_000_000L)
                dbBinder.recordDbBusyRetry()
                dbBinder.recordSessionReconcileDuration("poll", 3_000_000L)
                dbBinder.setRollupDriftPending(true)
                dbBinder.recordRollupMaintenanceDuration(4_000_000L, rebuilt = true)

                backupBinder.recordBackupRun(
                    trigger = "scheduled",
                    success = true,
                    durationNanos = 10_000_000L,
                    compressedSizeBytes = 1_234L,
                    completedAtEpochSeconds = 1_700_000_000L,
                )
                backupBinder.updateBackupStoredInventory(storedCount = 2, storedBytes = 2_468L)
                backupBinder.recordBackupsPruned(1)
                backupBinder.recordBackupS3Upload("scheduled", success = true, durationNanos = 5_000_000L)
                backupBinder.recordBackupS3Pruned(1)

                val scraped = registry.scrape()
                assertSoftly(scraped) {
                    shouldContain(
                        """miru_active_streams{decision="transcode",hw_transcode="true",location="wan",""" +
                            """media_type="movie",server="Plex (srv-1111)"} 1.0""",
                    )
                    shouldContain("""miru_active_bandwidth_kbps{location="wan",server="Plex (srv-1111)"} 9500.0""")
                    shouldContain("""miru_websocket_connected{server="Plex (srv-1111)"} 1.0""")
                    shouldContain("""miru_websocket_reconnects_total{server="Plex (srv-1111)"} 1.0""")
                    shouldContain("""miru_library_items{library="Movies",media_type="movie",server="Plex (srv-1111)"} 120.0""")
                    shouldContain("""miru_stats_cache_bytes 2048.0""")
                    shouldContain("""miru_stats_cache_entries 5.0""")
                    shouldContain("""miru_stats_cache_hits_total{endpoint="overview"} 1.0""")
                    shouldContain("""miru_artwork_cache_requests_total{result="hit",tier="l2"} 1.0""")
                    shouldContain("""miru_db_busy_retries_total 1.0""")
                    shouldContain("""miru_rollup_drift_pending 1.0""")
                    shouldContain("""miru_backups_total{status="success",trigger="scheduled"} 1.0""")
                    shouldContain("""miru_backup_stored_count 2.0""")
                    shouldContain("""miru_backup_s3_uploads_total{status="success",trigger="scheduled"} 1.0""")
                    shouldContain("""miru_backup_s3_pruned_total 1.0""")
                }
            } finally {
                registry.close()
            }
        }

        test("MetricTagNormalizer bounds every label dimension and MiruMetricNames exposes canonical series names") {
            assertSoftly {
                MetricTagNormalizer.normalizeDecision("DIRECT_PLAY") shouldBe "direct_play"
                MetricTagNormalizer.normalizeDecision("direct_stream") shouldBe "direct_stream"
                MetricTagNormalizer.normalizeDecision("transcode") shouldBe "transcode"
                MetricTagNormalizer.normalizeDecision("unmapped") shouldBe "unknown"

                MetricTagNormalizer.normalizeLocation("LAN") shouldBe "lan"
                MetricTagNormalizer.normalizeLocation("wan") shouldBe "wan"
                MetricTagNormalizer.normalizeLocation("cellular") shouldBe "unknown"

                MetricTagNormalizer.normalizeMediaType("EPISODE") shouldBe "episode"
                MetricTagNormalizer.normalizeMediaType("track") shouldBe "track"
                MetricTagNormalizer.normalizeMediaType("podcast") shouldBe "unknown"

                MetricTagNormalizer.normalizeSectionType("MOVIE") shouldBe "movie"
                MetricTagNormalizer.normalizeSectionType("show") shouldBe "show"
                MetricTagNormalizer.normalizeSectionType("comics") shouldBe "other"

                MetricTagNormalizer.normalizeLibraryLabel("  Movies ", "1") shouldBe "Movies"
                MetricTagNormalizer.normalizeLibraryLabel("", " 2 ") shouldBe "2"
                MetricTagNormalizer.normalizeLibraryLabel("   ", "   ") shouldBe "unknown"

                MetricTagNormalizer.normalizeCoreWriteOperation("MEDIA_GRAPH_UPSERT") shouldBe "media_graph_upsert"
                MetricTagNormalizer.normalizeCoreWriteOperation("arbitrary_sql") shouldBe "other"

                MetricTagNormalizer.normalizeWritePriority("BACKGROUND") shouldBe "background"
                MetricTagNormalizer.normalizeWritePriority("high") shouldBe "high"
                MetricTagNormalizer.normalizeWritePriority("urgent") shouldBe "high"

                MetricTagNormalizer.normalizeReconcileTrigger("NOTIFICATION") shouldBe "notification"
                MetricTagNormalizer.normalizeReconcileTrigger("manual") shouldBe "other"

                MetricTagNormalizer.normalizeStatsEndpoint("bundle_storage_roi") shouldBe "bundle_storage_roi"
                MetricTagNormalizer.normalizeStatsEndpoint("overview") shouldBe "overview"
                MetricTagNormalizer.normalizeStatsEndpoint("/api/v1/secret") shouldBe "other"

                MetricTagNormalizer.normalizeBackupTrigger("MANUAL") shouldBe "manual"
                MetricTagNormalizer.normalizeBackupTrigger("scheduled") shouldBe "scheduled"
                MetricTagNormalizer.normalizeBackupTrigger("cron") shouldBe "manual"

                MetricTagNormalizer.disambiguateServerLabels(
                    mapOf("srv-aaaa" to "Plex", "srv-bbbb" to "Plex", "srv-cccc" to "Jellyfin"),
                ) shouldBe
                    mapOf("srv-aaaa" to "Plex (srv-aaaa)", "srv-bbbb" to "Plex (srv-bbbb)", "srv-cccc" to "Jellyfin")

                MiruMetricNames.METRIC_ACTIVE_STREAMS shouldBe "miru_active_streams"
                MiruMetricNames.METRIC_ARTWORK_TRANSCODES_TOTAL shouldBe "miru_artwork_transcodes_total"
                MiruMetricNames.TAG_SERVER shouldBe "server"
            }

            val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
            try {
                val binder = CacheAndAnalyticsMetricsBinder(registry)
                binder.recordArtworkTranscodeSuccess(ImageOutputFormat.WEBP, 5_000_000L)
                binder.recordArtworkTranscodeFailure(ImageOutputFormat.JPEG, ImageTranscodeFailureReason.DECODE_FAILED, 2_000_000L)
                val out = registry.scrape()
                out shouldContain """${MiruMetricNames.METRIC_ARTWORK_TRANSCODES_TOTAL}{format="webp",outcome="success"} 1.0"""
                out shouldContain
                    """${MiruMetricNames.METRIC_ARTWORK_TRANSCODE_FAILURES_TOTAL}{format="jpeg",reason="decode_failed"} 1.0"""
            } finally {
                registry.close()
            }
        }
    })
