<script lang="ts">
	import type { StorageRoiQualityTierResponse } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import {
		formatRoiActivePercent,
		formatRoiWatchTime,
		formatWatchHoursPerTiB
	} from '$lib/storageRoi';
	import { formatBytes, formatCount, formatStatPercent, statBarScale } from '$lib/format/numbers';
	import { cn } from '$lib/utils';

	type Props = {
		tiers: ReadonlyArray<StorageRoiQualityTierResponse>;
		title?: string;
		subtitle?: string;
		compact?: boolean;
		class?: string;
	};

	let {
		tiers,
		title = 'Video Quality Tiers',
		subtitle = 'Disk share vs. watch-time share across video resolutions',
		compact = false,
		class: className = ''
	}: Props = $props();
</script>

{#if tiers.length > 0}
	<div class={cn('flex flex-col gap-3', className)}>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="min-w-0">
				<h3 class="font-heading text-xs font-semibold text-fg-primary sm:text-sm">
					{title}
				</h3>
				{#if !compact && subtitle}
					<p class="text-xs text-fg-muted">{subtitle}</p>
				{/if}
			</div>

			<div class="flex shrink-0 items-center gap-3 text-xs text-fg-secondary">
				<span class="inline-flex items-center gap-1.5">
					<span class="h-2 w-2 rounded-full bg-chart-1" aria-hidden="true"></span>
					Disk share
				</span>
				<span class="inline-flex items-center gap-1.5">
					<span class="h-2 w-2 rounded-full bg-chart-2" aria-hidden="true"></span>
					Watch share
				</span>
			</div>
		</div>

		<div class="flex flex-col divide-y divide-border/80 rounded-lg bg-elevated/45">
			{#each tiers as tier (tier.tier)}
				{@const isUnknownTier = tier.tier.trim().toLowerCase() === 'unknown'}
				{@const highDownscaleShare = (tier.downscaledPercent ?? 0) >= 10}
				{@const highTranscodeShare = (tier.videoTranscodePercent ?? 0) >= 10}
				<div class={cn('flex flex-col gap-2', compact ? 'px-3 py-2.5' : 'px-3.5 py-3')}>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<Tag tone="neutral" mono class="px-2 py-0.5 font-semibold">
								{tier.tier}
							</Tag>
							<span class="font-mono text-xs text-fg-secondary tabular-nums">
								{formatBytes(tier.sizeBytes)}
							</span>
							<span class="text-xs text-fg-muted">
								· {formatCount(tier.itemCount, 'item', 'items')}
							</span>
						</div>

						<div class="flex flex-wrap items-center gap-x-2 gap-y-1 font-mono text-xs tabular-nums">
							<span class="whitespace-nowrap font-semibold text-fg-primary">
								{formatWatchHoursPerTiB(tier.watchHoursPerTiB)}
							</span>
							<span aria-hidden="true" class="text-fg-muted">·</span>
							<span class="whitespace-nowrap text-fg-secondary">
								{tier.watchDurationSec > 0
									? `${formatRoiWatchTime(tier.watchDurationSec)} watched`
									: 'No watch time'}
							</span>
							<span aria-hidden="true" class="text-fg-muted">·</span>
							<span class="whitespace-nowrap text-fg-muted">
								{formatRoiActivePercent(tier.activePercent)} active
							</span>
						</div>
					</div>
					{#if isUnknownTier}
						<p data-testid="unknown-tier-hint" class="text-xs text-fg-muted text-pretty">
							Items without resolution metadata — run a deep library sync to classify them.
						</p>
					{/if}

					<div class="flex flex-col gap-1.5">
						<div class="flex items-center gap-2.5">
							<span class="w-12 shrink-0 text-xs font-medium text-fg-muted">Disk</span>
							<div aria-hidden="true" class="h-2 flex-1 overflow-hidden rounded-full bg-subtle">
								<div
									class="h-full w-full origin-left rounded-full bg-chart-1 transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
									style:transform={statBarScale(tier.sizeSharePercent)}
								></div>
							</div>
							<span class="w-12 shrink-0 text-right font-mono text-xs font-medium text-fg-secondary tabular-nums">
								{formatStatPercent(tier.sizeSharePercent, 1)}
							</span>
						</div>

						<div class="flex items-center gap-2.5">
							<span class="w-12 shrink-0 text-xs font-medium text-fg-muted">Watch</span>
							<div aria-hidden="true" class="h-2 flex-1 overflow-hidden rounded-full bg-subtle">
								<div
									class="h-full w-full origin-left rounded-full bg-chart-2 transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
									style:transform={statBarScale(tier.watchSharePercent)}
								></div>
							</div>
							<span class="w-12 shrink-0 text-right font-mono text-xs font-medium text-fg-secondary tabular-nums">
								{formatStatPercent(tier.watchSharePercent, 1)}
							</span>
						</div>
					</div>

					{#if tier.playCount > 0 || tier.sizeBytes > 0}
						<div class="flex flex-wrap items-center justify-between gap-x-3 gap-y-1.5 border-t border-border/60 pt-2 text-xs">
							<div class="flex flex-wrap items-center gap-1.5">
								{#if tier.playCount === 0}
									<span class="text-fg-muted">No plays in this window</span>
								{:else if tier.downscaledPlayCount > 0}
									<Tag tone={highDownscaleShare ? 'warning' : 'neutral'} mono class="px-1.5 py-0.5">
										{formatStatPercent(tier.downscaledPercent, 0)} downscaled
									</Tag>
									<span class="text-fg-muted">
										{formatStatPercent(tier.videoTranscodePercent, 0)} video transcoded · {formatCount(tier.directVideoPlayCount, 'native play', 'native plays')}
									</span>
								{:else if tier.videoTranscodePlayCount > 0}
									<Tag tone={highTranscodeShare ? 'warning' : 'neutral'} mono class="px-1.5 py-0.5">
										{formatStatPercent(tier.videoTranscodePercent, 0)} video transcoded
									</Tag>
									<span class="text-fg-muted">
										{formatCount(tier.directVideoPlayCount, 'native play', 'native plays')}
									</span>
								{:else}
									<Tag tone="success" mono class="px-1.5 py-0.5">
										100% native video
									</Tag>
									<span class="text-fg-muted">
										{formatCount(tier.directVideoPlayCount, 'play', 'plays')} without video transcode
									</span>
								{/if}
							</div>

							{#if tier.sizeBytes > 0}
								<span class="font-mono text-xs text-fg-muted tabular-nums">
									{formatRoiActivePercent(tier.neverPlayedPercent)} never played{#if tier.archiveSizeBytes > 0}{' '}· {formatRoiActivePercent(tier.archivePercent)} archive{/if}
								</span>
							{/if}
						</div>
					{/if}
				</div>
			{/each}
		</div>
	</div>
{/if}
