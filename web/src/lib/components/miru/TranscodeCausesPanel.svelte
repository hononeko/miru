<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Info from '@lucide/svelte/icons/info';
	import X from '@lucide/svelte/icons/x';
	import type {
		AnalyticsMetricPreference,
		TranscodeCauseCode,
		TranscodeCausesScope,
		TranscodeCausesStatsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import SegmentedBar, { type ShareSegment } from './SegmentedBar.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { modeCrossfadeIn, modeCrossfadeOut } from '$lib/motion';
	import { useMediaQuery } from '$lib/viewport';
	import { formatDurationSec } from '$lib/format/datetime';
	import { formatCount, formatStatPercent, statBarScale } from '$lib/format/numbers';
	import { cn } from '$lib/utils';

	export type TranscodeCauseDrilldown = {
		transcodeCause: TranscodeCauseCode;
		player?: string | null;
		platform?: string | null;
		scope: TranscodeCausesScope;
		range?: TranscodeCausesStatsResponse['range'];
		fromMs?: number | null;
	};

	export type TranscodeDecisionDrilldown = {
		decision: 'hw_transcode' | 'sw_transcode';
		range?: TranscodeCausesStatsResponse['range'];
		fromMs?: number | null;
	};

	export type ActiveTranscodeFilter = {
		transcodeCause: TranscodeCauseCode | null;
		player: string | null;
		platform: string | null;
		decision: string;
	};

	type Props = {
		stats: TranscodeCausesStatsResponse | null;
		scope: TranscodeCausesScope;
		metric?: AnalyticsMetricPreference;
		loading?: boolean;
		refreshing?: boolean;
		error?: string | null;
		onRetry?: () => void;
		activeFilter?: ActiveTranscodeFilter | null;
		activeDecisionFilter?: 'hw_transcode' | 'sw_transcode' | null;
		onchangeScope: (scope: TranscodeCausesScope) => void;
		onInspectCause?: (target: TranscodeCauseDrilldown) => void;
		onInspectDecision?: (target: TranscodeDecisionDrilldown) => void;
	};

	let {
		stats,
		scope,
		metric = 'plays',
		loading = false,
		refreshing = false,
		error = null,
		onRetry,
		activeFilter = null,
		activeDecisionFilter = null,
		onchangeScope,
		onInspectCause,
		onInspectDecision
	}: Props = $props();

	const isNarrow = useMediaQuery('(max-width: 639px)');
	let hoveredCauseLabel = $state<string | null>(null);

	const CAUSE_COLORS = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4'];
	const REMAINING_COLOR = 'bg-fg-muted';

	const FORMAT_KIND_LABELS: Record<string, string> = {
		video_codec: 'Video',
		subtitle: 'Subtitle',
		audio_codec: 'Audio',
		container: 'Container'
	};

	const scopeOptions = $derived<SegmentOption<TranscodeCausesScope>[]>([
		{
			value: 'video_transcode',
			label: stats ? `Video Transcodes (${stats.videoTranscodePlays ?? 0})` : 'Video Transcodes'
		},
		{
			value: 'all_conversions',
			label: stats
				? `All Conversions (${(stats.videoTranscodePlays ?? 0) + (stats.lightweightConversionPlays ?? 0)})`
				: 'All Conversions'
		}
	]);

	const takeaways = $derived(stats?.takeaways ?? []);
	const causes = $derived(stats?.causes ?? []);
	const clientCauses = $derived(stats?.clientCauses ?? []);
	const affectedFormats = $derived(stats?.affectedFormats ?? []);
	const analyzedPlays = $derived(stats?.analyzedPlays ?? 0);
	// Interpret rendered counts/empty-states from the loaded payload's scope so keepPreviousData never
	// flashes a misleading "100% Direct Play" state while a scope switch is still in flight.
	const displayScope = $derived<TranscodeCausesScope>(stats?.scope ?? scope);

	type PanelBodyMode = 'error' | 'loading' | 'zero-video' | 'all-direct' | 'empty' | 'breakdown';

	const bodyMode = $derived.by<PanelBodyMode>(() => {
		if (error && !stats) return 'error';
		if (loading && !stats) return 'loading';
		if (!stats || analyzedPlays === 0) {
			if (stats && displayScope === 'video_transcode' && (stats.lightweightConversionPlays ?? 0) > 0) {
				return 'zero-video';
			}
			if (stats && (stats.totalPlays ?? 0) > 0) return 'all-direct';
			return 'empty';
		}
		return 'breakdown';
	});

	const transcodeSharePercent = $derived.by(() => {
		if (!stats || stats.totalPlays <= 0) return 0;
		return (stats.analyzedPlays / stats.totalPlays) * 100;
	});

	const hwSharePercent = $derived.by(() => {
		if (!stats || stats.videoTranscodePlays <= 0) return 0;
		return (stats.hwTranscodePlays / stats.videoTranscodePlays) * 100;
	});

	const causeSegments = $derived.by<ShareSegment[]>(() => {
		const items = stats?.causes ?? [];
		if (items.length === 0) return [];
		const primary = items.slice(0, CAUSE_COLORS.length).map((item, idx) => ({
			name: item.label,
			percent: item.percent,
			colorClass: CAUSE_COLORS[idx],
			title: `${formatCount(item.playCount, 'play', 'plays')} · ${formatDurationSec(item.watchDurationSec)}`
		}));
		const remaining = items.slice(CAUSE_COLORS.length);
		if (remaining.length === 0) return primary;
		const remPlays = remaining.reduce((sum, item) => sum + item.playCount, 0);
		const remDuration = remaining.reduce((sum, item) => sum + item.watchDurationSec, 0);
		const remPct = remaining.reduce((sum, item) => sum + item.percent, 0);
		return [
			...primary,
			{
				name: remaining.length === 1 ? remaining[0].label : 'Other causes',
				percent: remPct,
				colorClass: REMAINING_COLOR,
				title: `${formatCount(remPlays, 'play', 'plays')} · ${formatDurationSec(remDuration)}`,
				items:
					remaining.length > 1
						? remaining.map((item) => ({
								name: item.label,
								summary: `${formatCount(item.playCount, 'play', 'plays')} · ${formatStatPercent(item.percent, 0)}`
							}))
						: undefined
			}
		];
	});

	function distinctPlatform(player?: string | null, platform?: string | null): string | null {
		const p = player?.trim() || null;
		const plat = platform?.trim() || null;
		if (!plat) return null;
		if (p && p.toLowerCase() === plat.toLowerCase()) return null;
		return plat;
	}

	function sameFilterText(a?: string | null, b?: string | null): boolean {
		const left = a?.trim().toLowerCase() || null;
		const right = b?.trim().toLowerCase() || null;
		return left === right;
	}

	function activeMatchesScope(): boolean {
		if (!activeFilter?.transcodeCause) return false;
		if (scope === 'video_transcode') return activeFilter.decision === 'transcode';
		return activeFilter.decision !== 'direct_play';
	}

	function isCauseRowActive(cause: TranscodeCauseCode): boolean {
		return (
			activeMatchesScope() &&
			activeFilter?.transcodeCause === cause &&
			!activeFilter.player &&
			!activeFilter.platform
		);
	}

	function isClientCauseRowActive(
		cause: TranscodeCauseCode,
		player?: string | null,
		platform?: string | null
	): boolean {
		return (
			activeMatchesScope() &&
			activeFilter?.transcodeCause === cause &&
			sameFilterText(activeFilter.player, player) &&
			sameFilterText(activeFilter.platform, distinctPlatform(player, platform))
		);
	}

	function inspect(target: {
		transcodeCause: TranscodeCauseCode;
		player?: string | null;
		platform?: string | null;
	}) {
		const player = target.player?.trim() || null;
		const platform = distinctPlatform(player, target.platform);
		onInspectCause?.({
			transcodeCause: target.transcodeCause,
			...(player ? { player } : {}),
			...(platform ? { platform } : {}),
			scope,
			...(stats?.range ? { range: stats.range } : {}),
			...(stats?.fromMs != null ? { fromMs: stats.fromMs } : {})
		});
	}
</script>

<section
	use:smoothResize={{ duration: 230, collapseDuration: 175 }}
	aria-label="Transcode root causes"
	data-testid="transcode-causes-panel"
	class={cn(
		'flex flex-col gap-4 overflow-hidden rounded-xl border border-border bg-surface p-4 shadow-xs transition-opacity duration-150 dark:shadow-none',
		refreshing && stats && 'opacity-65'
	)}
>
	<div class="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
		<div class="flex flex-col gap-1">
			<h3 class="font-heading text-sm font-semibold text-fg-primary">Transcode Root Causes</h3>
			{#if stats && stats.totalPlays > 0}
				<div class="flex flex-wrap items-center gap-x-1.5 gap-y-1 text-xs text-fg-muted tabular-nums">
					<span>
						{displayScope === 'video_transcode'
							? formatCount(stats.analyzedPlays, 'video transcode', 'video transcodes')
							: formatCount(stats.analyzedPlays, 'conversion', 'conversions')}
						({formatStatPercent(transcodeSharePercent)} of {formatCount(stats.totalPlays, 'play', 'plays')})
					</span>
					{#if stats.videoTranscodePlays > 0}
						<span aria-hidden="true">·</span>
						<span class="inline-flex flex-wrap items-center gap-1" data-testid="transcode-hw-sw-summary">
							{#if onInspectDecision && stats.hwTranscodePlays > 0}
								<button
									type="button"
									data-testid="filter-hw-transcode"
									aria-pressed={activeDecisionFilter === 'hw_transcode'}
									aria-label={`HW ${stats.hwTranscodePlays} — filter Playback Log to HW transcodes`}
									onclick={() =>
										onInspectDecision({
											decision: 'hw_transcode',
											...(stats?.range ? { range: stats.range } : {}),
											...(stats?.fromMs != null ? { fromMs: stats.fromMs } : {})
										})}
									class={cn(
										'inline-flex min-h-6 cursor-pointer items-center rounded border px-1.5 py-0.5 font-mono text-xs font-medium tabular-nums transition-colors focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
										activeDecisionFilter === 'hw_transcode'
											? 'border-hw-transcode/60 bg-hw-transcode-soft text-hw-transcode'
											: 'border-input-border bg-elevated text-fg-primary hover:border-hw-transcode/50 hover:bg-hw-transcode-soft/70 hover:text-hw-transcode'
									)}
								>
									HW {stats.hwTranscodePlays}
								</button>
							{:else}
								<span class="font-mono">HW {stats.hwTranscodePlays}</span>
							{/if}
							<span aria-hidden="true">/</span>
							{#if onInspectDecision && stats.swTranscodePlays > 0}
								<button
									type="button"
									data-testid="filter-sw-transcode"
									aria-pressed={activeDecisionFilter === 'sw_transcode'}
									aria-label={`SW ${stats.swTranscodePlays} — filter Playback Log to SW transcodes`}
									onclick={() =>
										onInspectDecision({
											decision: 'sw_transcode',
											...(stats?.range ? { range: stats.range } : {}),
											...(stats?.fromMs != null ? { fromMs: stats.fromMs } : {})
										})}
									class={cn(
										'inline-flex min-h-6 cursor-pointer items-center rounded border px-1.5 py-0.5 font-mono text-xs font-medium tabular-nums transition-colors focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
										activeDecisionFilter === 'sw_transcode'
											? 'border-sw-transcode/60 bg-sw-transcode-soft text-sw-transcode'
											: 'border-input-border bg-elevated text-fg-primary hover:border-sw-transcode/50 hover:bg-sw-transcode-soft/70 hover:text-sw-transcode'
									)}
								>
									SW {stats.swTranscodePlays}
								</button>
							{:else}
								<span class="font-mono">SW {stats.swTranscodePlays}</span>
							{/if}
							<span>({formatStatPercent(hwSharePercent, 0)} HW)</span>
						</span>
					{:else if displayScope === 'all_conversions' && (stats.lightweightConversionPlays ?? 0) > 0}
						<span aria-hidden="true">·</span>
						<span
							data-testid="zero-video-transcodes-pill"
							class="inline-flex items-center gap-1 rounded-md bg-success-soft px-1.5 py-0.5 font-heading text-xs font-medium text-success"
						>
							<CheckCircle2 class="h-3 w-3 shrink-0" aria-hidden="true" />
							<span>0 video transcodes</span>
						</span>
					{/if}
				</div>
			{:else if stats}
				<p class="text-xs text-fg-muted">No plays in this range</p>
			{/if}
		</div>

		<SegmentedControl
			options={scopeOptions}
			value={scope}
			onchange={onchangeScope}
			label="Transcode analysis scope"
			idPrefix="transcode-scope"
			fullWidth={isNarrow.current}
			class="sm:shrink-0"
		/>
	</div>

	<div class="relative">
		{#key bodyMode}
			<div
				class="flex flex-col gap-4"
				in:modeCrossfadeIn={{ duration: 145, delay: 60, y: 3 }}
				out:modeCrossfadeOut={{ duration: 55 }}
			>
				{#if bodyMode === 'error'}
					<div
						role="alert"
						class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger"
					>
						<span>{error}</span>
						{#if onRetry}
							<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
						{/if}
					</div>
				{:else if bodyMode === 'loading'}
					<div role="status" aria-busy="true" class="flex flex-col gap-3 py-1">
						<span class="sr-only">Loading transcode root causes…</span>
						<Skeleton rounded="full" class="h-2.5 w-full" />
						<div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
							{#each [72, 48, 34, 22] as barPct, idx (idx)}
								<div class="flex flex-col gap-2 rounded-lg bg-elevated p-3">
									<div class="flex items-center justify-between gap-2">
										<Skeleton class="h-3.5 w-32" />
										<Skeleton class="h-3.5 w-14" />
									</div>
									<Skeleton rounded="full" class="h-1.5" style={`width: ${barPct}%`} />
									<Skeleton class="h-3 w-44 max-w-full" />
								</div>
							{/each}
						</div>
					</div>
				{:else if bodyMode === 'zero-video' && stats}
					<div
						data-testid="transcode-zero-video-well"
						class="flex flex-wrap items-center justify-between gap-3 rounded-lg bg-elevated/55 px-3.5 py-3 text-xs"
					>
						<div class="flex min-w-0 items-center gap-2.5">
							<CheckCircle2 class="h-4 w-4 shrink-0 text-success" aria-hidden="true" />
							<div class="min-w-0">
								<p class="font-heading font-semibold text-fg-primary">Zero video transcodes</p>
								<p class="text-fg-secondary">
									{formatCount(stats.lightweightConversionPlays, 'Direct Stream or audio-only play', 'Direct Stream or audio-only plays')} in this range.
								</p>
							</div>
						</div>
						<Button variant="outline" size="sm" onclick={() => onchangeScope('all_conversions')}>
							View All Conversions
						</Button>
					</div>
				{:else if bodyMode === 'all-direct'}
					<div
						data-testid="transcode-all-direct-play-well"
						class="flex items-center gap-2.5 rounded-lg bg-elevated/55 px-3.5 py-3 text-xs"
					>
						<CheckCircle2 class="h-4 w-4 shrink-0 text-success" aria-hidden="true" />
						<div class="min-w-0">
							<p class="font-heading font-semibold text-fg-primary">100% Direct Play</p>
							<p class="text-fg-secondary">
								Every play in this range streamed directly without transcoding or remuxing.
							</p>
						</div>
					</div>
				{:else if bodyMode === 'empty'}
					<p class="rounded-lg bg-elevated/50 px-3 py-6 text-center text-xs text-fg-muted">
						No plays in this range
					</p>
				{:else}
					{#if takeaways.length > 0}
						<div class="flex flex-col gap-1.5" aria-label="Key takeaways" data-testid="transcode-takeaways">
							{#each takeaways as takeaway, idx (`${takeaway.cause}-${idx}`)}
								<button
									type="button"
									onclick={() =>
										inspect({
											transcodeCause: takeaway.cause,
											player: takeaway.player,
											platform: takeaway.platform
										})}
									class="group flex min-h-10 w-full cursor-pointer items-center justify-between gap-3 rounded-lg bg-accent-soft/70 px-3 py-2 text-left text-xs text-fg-primary transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-accent-soft active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100"
								>
									<span class="flex min-w-0 items-center gap-2">
										<Info class="h-3.5 w-3.5 shrink-0 text-accent-hi" aria-hidden="true" />
										<span class="text-pretty">{takeaway.text}</span>
									</span>
									<span class="inline-flex shrink-0 items-center gap-1 font-heading font-semibold text-accent-hi">
										<span>Filter log</span>
										<ArrowRight class="h-3.5 w-3.5 transition-transform group-hover:translate-x-0.5 motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
									</span>
								</button>
							{/each}
						</div>
					{/if}

					<SegmentedBar segments={causeSegments} showLegend={false} highlightedName={hoveredCauseLabel} />

					<div class="grid grid-cols-1 gap-5 lg:grid-cols-12">
						<!-- Ranked causes -->
						<div class="flex flex-col gap-2 lg:col-span-7">
							<div class="flex items-center justify-between gap-2">
								<h4 class="font-heading text-xs font-semibold text-fg-secondary">Primary Causes</h4>
								{#if onInspectCause}
									<span class="text-xs text-fg-muted">Click a cause to filter log</span>
								{/if}
							</div>
							<div class="flex flex-col gap-1.5" data-testid="transcode-causes-list">
								{#each causes as item, idx (idx)}
									{@const active = isCauseRowActive(item.cause)}
									{@const segmentName =
										idx < CAUSE_COLORS.length
											? item.label
											: causes.length - CAUSE_COLORS.length === 1
												? item.label
												: 'Other causes'}
									<button
										type="button"
										data-cause-row={item.cause}
										aria-current={active ? 'true' : undefined}
										aria-pressed={active}
										onmouseenter={() => (hoveredCauseLabel = segmentName)}
										onmouseleave={() => {
											if (hoveredCauseLabel === segmentName) hoveredCauseLabel = null;
										}}
										onfocus={() => (hoveredCauseLabel = segmentName)}
										onblur={() => {
											if (hoveredCauseLabel === segmentName) hoveredCauseLabel = null;
										}}
										onclick={() => inspect({ transcodeCause: item.cause })}
										class={cn(
											'group flex w-full cursor-pointer flex-col gap-1.5 rounded-lg border px-3 py-2.5 text-left transition-[background-color,border-color,box-shadow,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100',
											active
												? 'border-accent/50 bg-accent-soft/60 hover:bg-accent-soft/80'
												: 'border-transparent bg-elevated/55 hover:border-border-strong hover:bg-elevated'
										)}
									>
										<div class="flex items-center justify-between gap-2 text-xs">
											<div class="flex min-w-0 items-center gap-2">
												<span
													aria-hidden="true"
													class={cn(
														'h-2 w-2 shrink-0 -translate-y-[0.5px] rounded-full',
														CAUSE_COLORS[idx] ?? REMAINING_COLOR
													)}
												></span>
												<span
													class={cn(
														'truncate font-medium transition-colors group-hover:text-accent-hi',
														active ? 'text-accent-hi' : 'text-fg-primary'
													)}
												>
													{item.label}
												</span>
												{#if item.hwCount > 0 || item.swCount > 0}
													<span class="hidden shrink-0 rounded bg-subtle/80 px-1.5 py-0.5 font-mono text-xs text-fg-secondary tabular-nums sm:inline">
														{#if item.hwCount > 0 && item.swCount > 0}
															HW {item.hwCount} · SW {item.swCount}
														{:else if item.hwCount > 0}
															HW {item.hwCount}
														{:else}
															SW {item.swCount}
														{/if}
													</span>
												{/if}
											</div>
											<div class="flex shrink-0 items-center gap-2">
												<span class="font-mono text-xs text-fg-secondary tabular-nums">
													{metric === 'duration' ? formatDurationSec(item.watchDurationSec) : item.playCount} · {formatStatPercent(item.percent)}
												</span>
												{#if onInspectCause}
													{#if active}
														<span
															aria-hidden="true"
															class="inline-flex items-center gap-0.5 rounded bg-accent/20 px-1.5 py-0.5 font-heading text-xs font-semibold text-accent-hi"
														>
															<X class="h-3 w-3" />
															<span class="hidden sm:inline">Clear</span>
														</span>
													{:else}
														<ArrowRight
															aria-hidden="true"
															class="h-3.5 w-3.5 text-fg-muted opacity-55 transition-all group-hover:translate-x-0.5 group-hover:text-accent-hi group-hover:opacity-100 group-focus-visible:text-accent-hi group-focus-visible:opacity-100 motion-reduce:transition-colors motion-reduce:group-hover:translate-x-0"
														/>
													{/if}
												{/if}
											</div>
										</div>

										<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
											<div
												class={cn(
													'h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
													CAUSE_COLORS[idx] ?? REMAINING_COLOR
												)}
												style:transform={statBarScale(item.percent)}
											></div>
										</div>

										{#if item.topDetails.length > 0 || item.topPlayers.length > 0 || item.hwCount > 0 || item.swCount > 0}
											<div class="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-fg-muted">
												{#if item.hwCount > 0 || item.swCount > 0}
													<span
														data-testid={`cause-mobile-hw-sw-${item.cause}`}
														class="inline-flex shrink-0 rounded bg-subtle/80 px-1.5 py-0.5 font-mono text-xs text-fg-secondary tabular-nums sm:hidden"
													>
														{#if item.hwCount > 0 && item.swCount > 0}
															HW {item.hwCount} · SW {item.swCount}
														{:else if item.hwCount > 0}
															HW {item.hwCount}
														{:else}
															SW {item.swCount}
														{/if}
													</span>
												{/if}
												{#if item.topDetails.length > 0}
													<span class="font-mono text-fg-secondary">
														{item.topDetails.map((d) => d.label).join(', ')}
													</span>
												{/if}
												{#if item.topDetails.length > 0 && item.topPlayers.length > 0}
													<span aria-hidden="true">·</span>
												{/if}
												{#if item.topPlayers.length > 0}
													<span class="truncate">
														Top clients: {item.topPlayers.join(', ')}
													</span>
												{/if}
											</div>
										{/if}
									</button>
								{/each}
							</div>
						</div>

						<!-- Client x Cause & Offending Formats -->
						<div class="flex flex-col gap-5 lg:col-span-5">
							{#if clientCauses.length > 0}
								<div class="flex flex-col gap-2">
									<h4 class="font-heading text-xs font-semibold text-fg-secondary">Clients by Cause</h4>
									<div class="flex flex-col gap-1" data-testid="transcode-client-causes">
										{#each clientCauses.slice(0, 6) as cc (`${cc.player}-${cc.platform ?? ''}-${cc.cause}`)}
											{@const active = isClientCauseRowActive(cc.cause, cc.player, cc.platform)}
											{@const displayPlatform = distinctPlatform(cc.player, cc.platform)}
											<button
												type="button"
												aria-current={active ? 'true' : undefined}
												aria-pressed={active}
												onclick={() =>
													inspect({
														transcodeCause: cc.cause,
														player: cc.player,
														platform: cc.platform
													})}
												class={cn(
													'group flex min-h-10 w-full cursor-pointer items-center justify-between gap-2 rounded-lg border px-2.5 py-2 text-left text-xs transition-[background-color,border-color,box-shadow,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100',
													active
														? 'border-accent/50 bg-accent-soft/60 hover:bg-accent-soft/80'
														: 'border-transparent hover:border-border-strong hover:bg-elevated'
												)}
											>
												<div class="min-w-0">
													<p
														class={cn(
															'truncate font-medium transition-colors group-hover:text-accent-hi',
															active ? 'text-accent-hi' : 'text-fg-primary'
														)}
													>
														{cc.player}
														<span class="font-normal text-fg-muted">· {cc.causeLabel}</span>
													</p>
													{#if cc.topDetail || displayPlatform}
														<p class="truncate text-xs text-fg-muted">
															{#if displayPlatform}{displayPlatform}{/if}{#if displayPlatform && cc.topDetail}{' · '}{/if}{#if cc.topDetail}<span class="font-mono">{cc.topDetail}</span>{/if}
														</p>
													{/if}
												</div>
												<div class="flex shrink-0 items-center gap-1.5">
													<span class="font-mono text-xs text-fg-secondary tabular-nums">
														{metric === 'duration' ? formatDurationSec(cc.watchDurationSec) : cc.playCount} · {formatStatPercent(cc.percent, 0)}
													</span>
													{#if onInspectCause}
														{#if active}
															<X aria-hidden="true" class="h-3.5 w-3.5 text-accent-hi" />
														{:else}
															<ArrowRight
																aria-hidden="true"
																class="h-3.5 w-3.5 text-fg-muted opacity-45 transition-all group-hover:translate-x-0.5 group-hover:text-accent-hi group-hover:opacity-100 group-focus-visible:text-accent-hi group-focus-visible:opacity-100 motion-reduce:transition-colors motion-reduce:group-hover:translate-x-0"
															/>
														{/if}
													{/if}
												</div>
											</button>
										{/each}
									</div>
								</div>
							{/if}

							{#if affectedFormats.length > 0}
								<div class="flex flex-col gap-2">
									<h4 class="font-heading text-xs font-semibold text-fg-secondary">Most Transcoded Formats</h4>
									<div class="flex flex-wrap gap-1.5" data-testid="transcode-affected-formats">
										{#each affectedFormats as fmt (`${fmt.kind}-${fmt.format}`)}
											<Tag tone="neutral" class="cursor-default border border-dashed border-border-strong/70 bg-canvas/55">
												<span class="font-mono font-semibold text-fg-primary">{fmt.format}</span>
												<span class="text-fg-muted">
													· {FORMAT_KIND_LABELS[fmt.kind] ?? fmt.kind} · <span class="font-mono tabular-nums">{metric === 'duration' ? formatDurationSec(fmt.watchDurationSec) : fmt.playCount}</span>
												</span>
											</Tag>
										{/each}
									</div>
								</div>
							{/if}
						</div>
					</div>
				{/if}
			</div>
		{/key}
	</div>
</section>
