package app.hononeko.miru.metrics

import app.hononeko.miru.persistence.model.LibrarySectionRecord
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/**
 * Domain meter binder for per-library item count and storage footprint MultiGauges.
 */
class LibraryMetricsBinder(
    registry: PrometheusMeterRegistry,
    private val gaugePublishLock: Any = Any(),
) {
    private data class LibrarySeriesKey(
        val server: String,
        val library: String,
        val mediaType: String,
    )

    private data class LibraryTotals(
        val items: Long,
        val sizeBytes: Long,
    )

    private val libraryItemsGauge: MultiGauge =
        MultiGauge
            .builder(MiruMetricsService.METRIC_LIBRARY_ITEMS)
            .description("Total items tracked in each media library section")
            .register(registry)

    private val librarySizeBytesGauge: MultiGauge =
        MultiGauge
            .builder(MiruMetricsService.METRIC_LIBRARY_SIZE_BYTES)
            .description("Total storage size in bytes for each media library section")
            .register(registry)

    suspend fun publish(
        sections: List<LibrarySectionRecord>,
        resolveServerLabel: suspend (String) -> String,
    ) {
        if (sections.isEmpty()) {
            synchronized(gaugePublishLock) {
                libraryItemsGauge.register(emptyList(), true)
                librarySizeBytesGauge.register(emptyList(), true)
            }
            return
        }

        val aggregated = linkedMapOf<LibrarySeriesKey, LibraryTotals>()
        for (section in sections) {
            val server = resolveServerLabel(section.serverId)
            val library = MiruMetricsService.normalizeLibraryLabel(section.title, section.sectionKey)
            val mediaType = MiruMetricsService.normalizeSectionType(section.sectionType)
            val key = LibrarySeriesKey(server = server, library = library, mediaType = mediaType)
            val previous = aggregated[key]
            val items = section.itemCount.coerceAtLeast(0).toLong()
            val sizeBytes = section.totalSizeBytes.coerceAtLeast(0L)
            aggregated[key] =
                LibraryTotals(
                    items = (previous?.items ?: 0L) + items,
                    sizeBytes = (previous?.sizeBytes ?: 0L) + sizeBytes,
                )
        }

        val itemRows =
            aggregated.map { (key, totals) ->
                MultiGauge.Row.of(
                    Tags.of(
                        MiruMetricsService.TAG_SERVER,
                        key.server,
                        MiruMetricsService.TAG_LIBRARY,
                        key.library,
                        MiruMetricsService.TAG_MEDIA_TYPE,
                        key.mediaType,
                    ),
                    totals.items,
                )
            }
        val sizeRows =
            aggregated.map { (key, totals) ->
                MultiGauge.Row.of(
                    Tags.of(
                        MiruMetricsService.TAG_SERVER,
                        key.server,
                        MiruMetricsService.TAG_LIBRARY,
                        key.library,
                        MiruMetricsService.TAG_MEDIA_TYPE,
                        key.mediaType,
                    ),
                    totals.sizeBytes,
                )
            }

        synchronized(gaugePublishLock) {
            libraryItemsGauge.register(itemRows, true)
            librarySizeBytesGauge.register(sizeRows, true)
        }
    }
}
