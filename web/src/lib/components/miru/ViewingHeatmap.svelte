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
		refreshing?: boolean;
		error?: string | null;
		onRetry?: () => void;
		/** The server the heatmap is filtered to, so a cell lists the same plays it counts. */
		serverId?: string | null;
		/** Show viewer usernames inside cell play lists (hide for scoped non-admin viewers). */
		showUser?: boolean;
		/** Optional note shown in subtitle when overview range exceeds the 30d heatmap cap. */
		rangeNote?: string | null;
		onchangeRange: (range: HeatmapRange) => void;
		onInspectHour?: (window: { from: string; to: string }) => void;
	};

	let {
		heatmap,
		range,
		metric = 'plays',
		loading = false,
		refreshing = false,
		error = null,
		onRetry,
		serverId = null,
		showUser = true,
		rangeNote = null,
		onchangeRange,
		onInspectHour
	}: Props = $props();

	const isCompact = useMediaQuery(COMPACT_HEATMAP_QUERY);
</script>

{#if isCompact.current}
	<ViewingHeatmapMobile {heatmap} {range} {metric} {loading} {refreshing} {error} {onRetry} {serverId} {showUser} {rangeNote} {onchangeRange} {onInspectHour} />
{:else}
	<ViewingHeatmapDesktop {heatmap} {range} {metric} {loading} {refreshing} {error} {onRetry} {serverId} {showUser} {rangeNote} {onchangeRange} {onInspectHour} />
{/if}
