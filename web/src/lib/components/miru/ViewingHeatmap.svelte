<script lang="ts">
	import type {
		AnalyticsMetricPreference,
		HeatmapRange,
		HeatmapStatsResponse
	} from '$api/types';
	import ViewingHeatmapDesktop from './ViewingHeatmapDesktop.svelte';
	import ViewingHeatmapMobile from './ViewingHeatmapMobile.svelte';
	import { COMPACT_HEATMAP_QUERY, useMediaQuery } from '$lib/viewport';

	type Props = {
		heatmap: HeatmapStatsResponse | null;
		range: HeatmapRange;
		metric?: AnalyticsMetricPreference;
		loading?: boolean;
		/** The server the heatmap is filtered to, so a cell lists the same plays it counts. */
		serverId?: string | null;
		onchangeRange: (range: HeatmapRange) => void;
		onInspectHour?: (window: { from: string; to: string }) => void;
	};

	let {
		heatmap,
		range,
		metric = 'plays',
		loading = false,
		serverId = null,
		onchangeRange,
		onInspectHour
	}: Props = $props();

	const isCompact = useMediaQuery(COMPACT_HEATMAP_QUERY);
</script>

{#if isCompact.current}
	<ViewingHeatmapMobile {heatmap} {range} {metric} {loading} {serverId} {onchangeRange} {onInspectHour} />
{:else}
	<ViewingHeatmapDesktop {heatmap} {range} {metric} {loading} {serverId} {onchangeRange} {onInspectHour} />
{/if}
