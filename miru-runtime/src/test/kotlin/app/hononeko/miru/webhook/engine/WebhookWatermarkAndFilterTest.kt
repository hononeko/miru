package app.hononeko.miru.webhook.engine

import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import app.hononeko.miru.webhook.WebhookEventFilter
import app.hononeko.miru.webhook.eventFilterFor
import app.hononeko.miru.webhook.eventFilterOrNull
import app.hononeko.miru.webhook.eventFilters

class WebhookWatermarkAndFilterTest :
    FunSpec({
        fun sampleTarget(): WebhookTargetRecord =
            WebhookTargetRecord(
                id = "tgt-1",
                name = "Ops Hook",
                url = "https://hooks.example.test/miru",
                subscribedEvents = WebhookEventType.entries,
                concurrentStreamThreshold = 2,
                bufferingSpikeThreshold = 3,
                bufferingWindowSeconds = 60,
                transcode4kOnly = true,
                transcodeSwOnly = true,
                bandwidthThresholdMbps = 25,
                bandwidthWanOnly = true,
                staleMediaUnwatchedDays = 90,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        test("WebhookTargetRecord.eventFilters builds typed per-event filter map and evaluates rules accurately") {
            val target = sampleTarget()
            val filters = target.eventFilters()

            assertSoftly {
                filters shouldContainKey WebhookEventType.TRANSCODE_STARTED
                filters shouldContainKey WebhookEventType.STREAM_CONCURRENT_LIMIT
                filters shouldContainKey WebhookEventType.STREAM_BUFFERING_SPIKE
                filters shouldContainKey WebhookEventType.BANDWIDTH_THRESHOLD
                filters shouldContainKey WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED

                val transcode = target.eventFilterFor<WebhookEventFilter.Transcode>(WebhookEventType.TRANSCODE_STARTED).shouldNotBeNull()
                transcode.matches(is4k = true, hwTranscode = false) shouldBe true
                transcode.matches(is4k = false, hwTranscode = false) shouldBe false
                transcode.matches(is4k = true, hwTranscode = true) shouldBe false

                val concurrent =
                    target.eventFilterFor<WebhookEventFilter.ConcurrentStream>(WebhookEventType.STREAM_CONCURRENT_LIMIT).shouldNotBeNull()
                concurrent.exceeds(2) shouldBe false
                concurrent.exceeds(3) shouldBe true

                val buffer =
                    target.eventFilterFor<WebhookEventFilter.BufferingSpike>(WebhookEventType.STREAM_BUFFERING_SPIKE).shouldNotBeNull()
                val recent = buffer.countWithinWindow(listOf(10_000L, 50_000L, 70_000L, 95_000L), nowMs = 100_000L)
                recent shouldBe 3
                buffer.matchesCount(recent) shouldBe true

                val bw = target.eventFilterFor<WebhookEventFilter.Bandwidth>(WebhookEventType.BANDWIDTH_THRESHOLD).shouldNotBeNull()
                bw.effectiveKbps(wanBandwidthKbps = 30_000, totalBandwidthKbps = 80_000) shouldBe 30_000
                bw.exceeds(wanBandwidthKbps = 25_000, totalBandwidthKbps = 80_000) shouldBe false
                bw.exceeds(wanBandwidthKbps = 25_001, totalBandwidthKbps = 80_000) shouldBe true

                val stale =
                    target.eventFilterFor<WebhookEventFilter.StaleMedia>(WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED).shouldNotBeNull()
                stale.matches(90) shouldBe true
                stale.matches(180) shouldBe false

                target.eventFilterOrNull(WebhookEventType.STREAM_DECISION_CHANGED).shouldBeNull()
                target.eventFilterFor<WebhookEventFilter.Transcode>(WebhookEventType.STREAM_DECISION_CHANGED).shouldBeNull()
                target.eventFilterFor<WebhookEventFilter.Bandwidth>(WebhookEventType.TRANSCODE_STARTED).shouldBeNull()

                for (eventType in WebhookEventType.entries) {
                    target.eventFilterOrNull(eventType) shouldBe filters[eventType]
                }
            }
        }

        test("WebhookWatermarkTracker arms, suppresses, escalates, tolerates missed polls, and re-arms cleanly") {
            val tracker = WebhookWatermarkTracker()
            val concurrentFilter = WebhookEventFilter.ConcurrentStream(threshold = 2)

            // Below threshold -> no alert.
            tracker.shouldAlertConcurrentLimit("t1", "u1", concurrentFilter, activeStreamCount = 2, trackedStreamCount = 2) shouldBe false

            // Exceeds threshold -> alert and record watermark at 3.
            tracker.shouldAlertConcurrentLimit("t1", "u1", concurrentFilter, activeStreamCount = 3, trackedStreamCount = 3) shouldBe true
            tracker.recordConcurrentLimitAlert("t1", "u1", activeStreamCount = 3, filter = concurrentFilter)
            tracker.concurrentWatermark("t1", "u1") shouldBe ConcurrentAlertWatermark(alertedCount = 3, threshold = 2)

            // Same count -> suppressed.
            tracker.shouldAlertConcurrentLimit("t1", "u1", concurrentFilter, activeStreamCount = 3, trackedStreamCount = 3) shouldBe false

            // Single missed poll (active=2, tracked=3) must NOT clear watermark.
            tracker.shouldAlertConcurrentLimit("t1", "u1", concurrentFilter, activeStreamCount = 2, trackedStreamCount = 3) shouldBe false
            tracker.concurrentWatermark("t1", "u1").shouldNotBeNull()

            // Escalation to 4 -> alerts again and raises watermark.
            tracker.shouldAlertConcurrentLimit("t1", "u1", concurrentFilter, activeStreamCount = 4, trackedStreamCount = 4) shouldBe true
            tracker.recordConcurrentLimitAlert("t1", "u1", activeStreamCount = 4, filter = concurrentFilter)

            // Stop event dropping below alertedCount re-arms watermark.
            tracker.syncConcurrentStreams(userId = "u1", streamCount = 3, isStop = true)
            tracker.concurrentWatermark("t1", "u1").shouldBeNull()

            // Bandwidth watermark arms, suppresses while elevated, and clears on drop below threshold.
            val bwFilter = WebhookEventFilter.Bandwidth(thresholdMbps = 25, wanOnly = true)
            tracker.shouldAlertBandwidth("t1", "srv-1", bwFilter, wanBandwidthKbps = 30_000, totalBandwidthKbps = 40_000) shouldBe true
            tracker.recordBandwidthAlert("t1", "srv-1", bwFilter)
            tracker.shouldAlertBandwidth("t1", "srv-1", bwFilter, wanBandwidthKbps = 35_000, totalBandwidthKbps = 45_000) shouldBe false
            tracker.syncBandwidth(serverId = "srv-1", wanBandwidthKbps = 25_000, totalBandwidthKbps = 90_000)
            tracker.bandwidthWatermark("t1", "srv-1").shouldBeNull()
            tracker.shouldAlertBandwidth("t1", "srv-1", bwFilter, wanBandwidthKbps = 26_000, totalBandwidthKbps = 90_000) shouldBe true
        }
    })
