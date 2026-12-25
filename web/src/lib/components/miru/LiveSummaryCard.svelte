<script lang="ts" module>
	export type LiveDeliveryKind =
		| 'direct_play'
		| 'direct_stream'
		| 'audio_transcode'
		| 'hw_transcode'
		| 'sw_transcode';

	export type LiveTriageFilter = LiveDeliveryKind | 'buffering';
</script>

<script lang="ts">
	import type { ActiveStreamDto } from '$api/types';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatBandwidthKbps, formatStatPercent, statBarWidth } from '$lib/format/numbers';
	import { getDecisionMeta } from '$lib/format/streams';
	import { cn } from '$lib/utils';
	import Gauge from '@lucide/svelte/icons/gauge';
	import Play from '@lucide/svelte/icons/play';
	import Radio from '@lucide/svelte/icons/radio';

	type Props = {
		streams: ActiveStreamDto[];
		totalCount: number;
		totalBandwidthKbps: number;
		lanBandwidthKbps: number;
		wanBandwidthKbps: number;
		stale?: boolean;
		/** All media servers in the current scope are unreachable, so 0 streams is an outage rather than idle */
		offline?: boolean;
		/** Suppresses height-clipping smoothResize until initial SSE data has hydrated */
		hydrated?: boolean;
		/** Active delivery/buffering triage filter when wired to interactive filtering */
		selectedTriage?: LiveTriageFilter | null;
		/** Called when the user clicks a delivery bucket or buffering count to isolate matching streams */
		onSelectTriage?: (next: LiveTriageFilter | null) => void;
	};

	let {
		streams,
		totalCount,
		totalBandwidthKbps,
		lanBandwidthKbps,
		wanBandwidthKbps,
		stale = false,
		offline = false,
		hydrated = true,
		selectedTriage = null,
		onSelectTriage
	}: Props = $props();

	const playingCount = $derived(
		streams.filter((s) => s.state.toLowerCase() === 'playing').length
	);
	const pausedCount = $derived(
		streams.filter((s) => s.state.toLowerCase() === 'paused').length
	);
	const bufferingCount = $derived(
		streams.filter((s) => s.state.toLowerCase() === 'buffering').length
	);

	const bandwidthParts = $derived.by(() => {
		const formatted = formatBandwidthKbps(totalBandwidthKbps);
		const spaceIdx = formatted.indexOf(' ');
		if (spaceIdx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, spaceIdx), unit: formatted.slice(spaceIdx + 1) };
	});

	const splitTotalKbps = $derived(lanBandwidthKbps + wanBandwidthKbps);
	const lanPct = $derived(splitTotalKbps > 0 ? (lanBandwidthKbps / splitTotalKbps) * 100 : 0);
	const wanPct = $derived(splitTotalKbps > 0 ? (wanBandwidthKbps / splitTotalKbps) * 100 : 0);
	const highWanShare = $derived(wanPct >= 50 && !stale);

	const activeBreakdown = $derived.by(() => {
		let dpCount = 0;
		let dpKbps = 0;
		let dsCount = 0;
		let dsKbps = 0;
		let audioCount = 0;
		let audioKbps = 0;
		let hwCount = 0;
		let hwKbps = 0;
		let swCount = 0;
		let swKbps = 0;
		for (const s of streams) {
			const bw = s.technical.bandwidthKbps ?? 0;
			const kind = getDecisionMeta(s.technical.streamDecision, s.technical.hwTranscode, {
				videoDecision: s.technical.videoDecision,
				audioDecision: s.technical.audioDecision,
				mediaType: s.media.mediaType
			}).kind;
			if (kind === 'direct_play') {
				dpCount++;
				dpKbps += bw;
			} else if (kind === 'direct_stream') {
				dsCount++;
				dsKbps += bw;
			} else if (kind === 'audio_transcode') {
				audioCount++;
				audioKbps += bw;
			} else if (kind === 'hw_transcode') {
				hwCount++;
				hwKbps += bw;
			} else {
				swCount++;
				swKbps += bw;
			}
		}
		const countDenom = Math.max(1, streams.length);
		const sharePct = (count: number) => (count / countDenom) * 100;
		const rows: Array<{
			kind: LiveDeliveryKind;
			label: string;
			count: number;
			kbps: number;
			pct: number;
			barClass: string;
			swatchClass: string;
		}> = [
			{
				kind: 'direct_play',
				label: 'Direct Play',
				count: dpCount,
				kbps: dpKbps,
				pct: sharePct(dpCount),
				barClass: 'bg-direct-play',
				swatchClass: 'bg-direct-play'
			},
			{
				kind: 'direct_stream',
				label: 'Direct Stream',
				count: dsCount,
				kbps: dsKbps,
				pct: sharePct(dsCount),
				barClass: 'bg-direct-stream',
				swatchClass: 'bg-direct-stream'
			},
			{
				kind: 'audio_transcode',
				label: 'Audio Transcode',
				count: audioCount,
				kbps: audioKbps,
				pct: sharePct(audioCount),
				barClass: 'bg-direct-stream-soft ring-[1.5px] ring-inset ring-direct-stream',
				swatchClass: 'bg-direct-stream-soft ring-[1.5px] ring-inset ring-direct-stream'
			},
			{
				kind: 'hw_transcode',
				label: 'HW Transcode',
				count: hwCount,
				kbps: hwKbps,
				pct: sharePct(hwCount),
				barClass: 'bg-hw-transcode',
				swatchClass: 'bg-hw-transcode'
			},
			{
				kind: 'sw_transcode',
				label: 'SW Transcode',
				count: swCount,
				kbps: swKbps,
				pct: sharePct(swCount),
				barClass: 'bg-sw-transcode',
				swatchClass: 'bg-sw-transcode'
			}
		];
		return rows.filter((row) => row.count > 0);
	});

	function toggleTriage(kind: LiveTriageFilter) {
		if (!onSelectTriage) return;
		onSelectTriage(selectedTriage === kind ? null : kind);
	}
</script>

<section
	use:smoothResize={{ enabled: hydrated }}
	aria-label="Live metrics"
	data-stale={stale ? 'true' : undefined}
	data-offline={offline ? 'true' : undefined}
	class={cn(
		'overflow-hidden rounded-xl border shadow-xs transition-[border-color,background-color] duration-150 dark:shadow-none',
		offline && totalCount === 0
			? 'border-dashed border-danger/50 bg-surface'
			: stale
				? 'border-dashed border-border-strong bg-canvas'
				: totalCount > 0
					? 'border-border-strong/75 bg-surface'
					: 'border-border bg-surface'
	)}
>
	<h2 class="sr-only">Live summary</h2>
	<div class="grid grid-cols-2 divide-x divide-border">
		<!-- Active Streams -->
		<div class="flex flex-col gap-1.5 px-3 py-2.5 sm:gap-2 sm:px-4 sm:py-3">
			<div class="flex min-h-5 items-center justify-between gap-2">
				<h3 class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
					<Radio class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					Streams
				</h3>
				{#if offline && totalCount === 0}
					<span class="font-heading text-xs font-semibold text-danger">Offline</span>
				{:else if stale}
					<span class="font-heading text-xs font-medium text-fg-muted">Last seen</span>
				{/if}
			</div>

			<p class="leading-none">
				<span class="font-mono text-2xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
					{offline && totalCount === 0 ? '—' : totalCount}
				</span>{' '}<span
					class={cn(
						'font-sans text-xs font-medium',
						offline && totalCount === 0 ? 'text-danger' : 'text-fg-muted'
					)}
				>
					{offline && totalCount === 0 ? 'unreachable' : totalCount === 0 ? 'idle' : 'active'}
				</span>
			</p>

			<div class="mt-auto pt-0.5">
				<div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs tabular-nums">
					<span class="inline-flex items-center gap-1.5 whitespace-nowrap">
						<Play
							aria-hidden="true"
							class={cn(
								'h-2.5 w-2.5 shrink-0 fill-current transition-colors duration-200 motion-reduce:transition-none',
								playingCount > 0 && !stale ? 'text-success' : 'text-border-strong'
							)}
						/>
						<span class={cn('transition-colors duration-200 motion-reduce:transition-none', playingCount > 0 && !stale ? 'text-fg-primary' : playingCount > 0 ? 'text-fg-secondary' : 'text-fg-muted')}>
							<span class="font-mono font-semibold">{playingCount}</span> playing
						</span>
					</span>
					{#if pausedCount > 0 || totalCount === 0}
						<span class="inline-flex items-center gap-1.5 whitespace-nowrap">
							<span
								aria-hidden="true"
								class={cn(
									'h-2 w-2 shrink-0 rounded-full transition-colors duration-200 motion-reduce:transition-none',
									pausedCount > 0 ? 'bg-fg-muted' : 'bg-border-strong'
								)}
							></span>
							<span class={cn('transition-colors duration-200 motion-reduce:transition-none', pausedCount > 0 ? 'text-fg-secondary' : 'text-fg-muted')}>
								<span class="font-mono font-semibold">{pausedCount}</span> paused
							</span>
						</span>
					{/if}
					{#if bufferingCount > 0}
						{#if onSelectTriage}
							<button
								type="button"
								aria-pressed={selectedTriage === 'buffering'}
								onclick={() => toggleTriage('buffering')}
								class={cn(
									'-mx-1.5 -my-2.5 inline-flex min-h-11 cursor-pointer items-center gap-1.5 rounded-md px-1.5 py-0.5 whitespace-nowrap transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:my-0 sm:min-h-0 [-webkit-tap-highlight-color:transparent]',
									selectedTriage === 'buffering'
										? 'bg-warning-soft ring-1 ring-warning/60'
										: 'hover:bg-elevated'
								)}
							>
								<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', stale ? 'bg-border-strong' : 'bg-warning')}></span>
								<span class={cn('font-semibold', stale ? 'text-fg-secondary' : 'text-warning')}>
									<span class="font-mono font-semibold">{bufferingCount}</span> buffering
								</span>
							</button>
						{:else}
							<span class="inline-flex items-center gap-1.5 whitespace-nowrap">
								<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', stale ? 'bg-border-strong' : 'bg-warning')}></span>
								<span class={cn('font-semibold', stale ? 'text-fg-secondary' : 'text-warning')}>
									<span class="font-mono font-semibold">{bufferingCount}</span> buffering
								</span>
							</span>
						{/if}
					{/if}
				</div>
			</div>
		</div>

		<!-- Total Bandwidth + LAN / WAN split -->
		<div class="flex flex-col gap-1.5 px-3 py-2.5 sm:gap-2 sm:px-4 sm:py-3">
			<div class="flex min-h-5 items-center justify-between gap-1.5">
				<h3 class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
					<Gauge class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					Bandwidth
				</h3>
				<div class="flex items-center gap-1.5">
					{#if offline && totalCount === 0}
						<span class="font-heading text-xs font-semibold text-danger">Offline</span>
					{:else}
						{#if wanBandwidthKbps > 0}
							<span
								data-testid="wan-share-badge"
								class={cn(
									'hidden rounded-md px-1.5 py-0.5 font-mono text-xs font-semibold tabular-nums sm:inline-flex',
									highWanShare
										? 'bg-primary-soft text-primary-text'
										: 'bg-elevated text-fg-secondary'
								)}
							>
								WAN {formatStatPercent(wanPct, 0)}
							</span>
						{/if}
						{#if stale}
							<span
								data-testid="bandwidth-stale-label"
								class="font-heading text-xs font-medium text-fg-muted"
							>
								Last seen
							</span>
						{/if}
					{/if}
				</div>
			</div>

			{#if offline && totalCount === 0}
				<p class="leading-none">
					<span class="font-mono text-2xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
						—
					</span>{' '}<span class="font-sans text-xs font-medium text-danger">unreachable</span>
				</p>
			{:else}
				<p class="font-mono leading-none tabular-nums">
					<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
						{bandwidthParts.value}
					</span>{#if bandwidthParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
						{bandwidthParts.unit}
					</span>{/if}
				</p>
			{/if}

			{#if !(offline && totalCount === 0)}
				<div class="mt-auto flex flex-col gap-1.5 pt-0.5">
					<div
						data-testid="bandwidth-split-bar"
						aria-hidden="true"
						class={cn(
							'flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle transition-opacity duration-200 motion-reduce:transition-none',
							stale && 'opacity-60 saturate-50'
						)}
					>
						{#if lanPct > 0}
							<div
								data-testid="bandwidth-lan-segment"
								class="h-full min-w-1 rounded-full bg-accent transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
								style:width={statBarWidth(lanPct)}
							></div>
						{/if}
						{#if wanPct > 0}
							<div
								data-testid="bandwidth-wan-segment"
								class="h-full min-w-1 rounded-full bg-chart-1 transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
								style:width={statBarWidth(wanPct)}
							></div>
						{/if}
					</div>

					<p class="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs tabular-nums">
						<span class="inline-flex items-center gap-1.5 whitespace-nowrap">
							<span
								aria-hidden="true"
								class={cn(
									'h-2 w-2 shrink-0 rounded-full',
									lanBandwidthKbps > 0 && !stale ? 'bg-accent' : 'bg-border-strong'
								)}
							></span>
							<span class={lanBandwidthKbps > 0 ? 'text-fg-secondary' : 'text-fg-muted'}>
								<span class="font-medium">LAN</span>
								<span class="font-mono">{formatBandwidthKbps(lanBandwidthKbps)}</span>
							</span>
						</span>
						<span class="inline-flex items-center gap-1.5 whitespace-nowrap">
							<span
								aria-hidden="true"
								class={cn(
									'h-2 w-2 shrink-0 rounded-full',
									wanBandwidthKbps > 0 && !stale ? 'bg-chart-1' : 'bg-border-strong'
								)}
							></span>
							<span
								class={wanBandwidthKbps > 0
									? highWanShare
										? 'font-semibold text-primary-text'
										: 'font-medium text-fg-secondary'
									: 'text-fg-muted'}
							>
								<span class={highWanShare ? 'font-semibold' : 'font-medium'}>WAN</span>
								<span class="font-mono">{formatBandwidthKbps(wanBandwidthKbps)}</span>{#if wanBandwidthKbps > 0}<span class="ml-1 font-mono sm:hidden">({formatStatPercent(wanPct, 0)})</span>{/if}
							</span>
						</span>
					</p>
				</div>
			{/if}
		</div>

		<!-- Stream Delivery (compact full-width footer beneath Streams & Bandwidth) -->
		{#if activeBreakdown.length > 0}
			<div
				data-testid="live-delivery-breakdown"
				data-stale={stale ? 'true' : undefined}
				class="animate-panel-in col-span-2 grid grid-cols-1 gap-1.5 border-t border-border bg-elevated/35 px-3 py-2 sm:grid-cols-[auto_minmax(0,1fr)] sm:items-center sm:gap-x-3 sm:gap-y-1.5 sm:px-4 sm:py-2"
			>
				<div class="flex min-h-5 items-center justify-between gap-2">
					<div class="flex items-baseline gap-1.5">
						<h3 class="font-heading text-xs font-semibold text-fg-secondary">Stream Delivery</h3>
						<span
							class="text-xs text-fg-muted"
							data-testid="delivery-basis"
							title="Proportional bar weighted by stream count"
						>
							by stream
						</span>
					</div>
					{#if stale && !(offline && totalCount === 0)}
						<span class="font-heading text-xs font-medium text-fg-muted">Last seen</span>
					{/if}
				</div>

				<div
					data-testid="delivery-breakdown-bar"
					aria-hidden="true"
					class={cn(
						'flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle transition-opacity duration-200 motion-reduce:transition-none sm:h-[5px]',
						stale && 'opacity-60 saturate-50'
					)}
				>
					{#each activeBreakdown as row (row.kind)}
						<div
							class={cn(
								'h-full min-w-1 rounded-full transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								row.barClass
							)}
							style:width={statBarWidth(row.pct)}
						></div>
					{/each}
				</div>

				<div class="grid grid-cols-2 gap-x-2.5 gap-y-0.5 text-xs sm:col-span-full sm:flex sm:flex-wrap sm:items-center sm:gap-x-4 sm:gap-y-1">
					{#each activeBreakdown as row (row.kind)}
						{#snippet itemContent()}
							<span
								aria-hidden="true"
								class={cn('h-2 w-2 shrink-0 rounded-full', row.swatchClass, stale && 'opacity-60 saturate-50')}
							></span>
							<span class={cn('truncate font-medium', stale ? 'text-fg-secondary' : 'text-fg-primary')}>
								{row.label}
							</span>
							<span class="shrink-0 font-sans text-fg-secondary">
								<span class="font-mono tabular-nums">{row.count}</span><span class="hidden sm:inline">{' '}{row.count === 1 ? 'stream' : 'streams'} · <span class="font-mono tabular-nums">{formatBandwidthKbps(row.kbps)}</span></span>
							</span>
						{/snippet}
						{#if onSelectTriage}
							{@const isSelected = selectedTriage === row.kind}
							<button
								type="button"
								aria-pressed={isSelected}
								title={isSelected ? `Clear ${row.label} filter` : `Filter streams to ${row.label}`}
								onclick={() => toggleTriage(row.kind)}
								class={cn(
									'-mx-1 inline-flex min-h-11 min-w-0 cursor-pointer items-center gap-1.5 rounded-md px-1 py-1 text-left transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:min-h-0 sm:py-0.5 [-webkit-tap-highlight-color:transparent]',
									isSelected
										? 'bg-accent-soft ring-1 ring-accent/60'
										: 'hover:bg-elevated'
								)}
							>
								{@render itemContent()}
							</button>
						{:else}
							<span class="inline-flex min-w-0 items-center gap-1.5">
								{@render itemContent()}
							</span>
						{/if}
					{/each}
				</div>
			</div>
		{/if}
	</div>
</section>
