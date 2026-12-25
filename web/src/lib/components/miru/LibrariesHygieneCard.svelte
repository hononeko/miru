<script lang="ts">
	import Archive from '@lucide/svelte/icons/archive';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Clock from '@lucide/svelte/icons/clock';
	import type { LibraryHygieneSummaryResponse } from '$api/types';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { formatCatalogDuration } from '$lib/format/datetime';
	import { formatBytes, formatCount } from '$lib/format/numbers';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		hygiene: LibraryHygieneSummaryResponse | null;
		loadingHygiene: boolean;
		topHygieneTarget: { href: string; title: string } | null;
		totalBytes: number;
		totalDurationSec: number;
		visibleLibraryCount: number;
	};

	let {
		hygiene,
		loadingHygiene,
		topHygieneTarget,
		totalBytes,
		totalDurationSec,
		visibleLibraryCount
	}: Props = $props();

	function splitFormattedUnit(formatted: string): { value: string; unit: string } {
		const idx = formatted.indexOf(' ');
		if (idx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
	}

	const hygieneParts = $derived(splitFormattedUnit(formatBytes(hygiene?.totalReclaimableBytes ?? 0)));
</script>

{#if authStore.isAdmin}
	<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
		<div class="flex items-center justify-between gap-2">
			<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
				<Archive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
				Storage Hygiene
			</span>
			<span class="font-mono text-xs text-fg-muted tabular-nums">Unwatched ≥ 180d</span>
		</div>

		{#if loadingHygiene && !hygiene}
			<Skeleton class="h-7 w-28" />
			<Skeleton tone="muted" class="mt-auto h-3.5 w-36" />
		{:else if hygiene && hygiene.totalStaleCount > 0}
			<p class="font-mono leading-none tabular-nums">
				<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
					{hygieneParts.value}
				</span>{#if hygieneParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
					{hygieneParts.unit}
				</span>{/if}
			</p>
			<div class="mt-auto flex items-center justify-between gap-2 pt-0.5 text-xs">
				<span class="text-fg-muted">
					{formatCount(hygiene.totalStaleCount, 'stale item', 'stale items')}
				</span>
				{#if topHygieneTarget}
					<a
						href={topHygieneTarget.href}
						title={`Inspect stale media in ${topHygieneTarget.title}`}
						class="inline-flex min-h-6 shrink-0 items-center gap-0.5 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Inspect<ChevronRight class="h-3.5 w-3.5" aria-hidden="true" />
					</a>
				{/if}
			</div>
		{:else}
			<p class="font-heading text-lg font-semibold leading-tight text-success">
				All clear
			</p>
			<p class="mt-auto pt-0.5 text-xs text-fg-muted">
				{totalBytes > 0
					? 'No unwatched media past 180 days'
					: 'Run a deep sync to analyze stale media'}
			</p>
		{/if}
	</div>
{:else}
	<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
		<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
			<Clock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
			Total Runtime
		</span>
		<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
			{formatCatalogDuration(totalDurationSec)}
		</p>
		<p class="mt-auto pt-0.5 text-xs text-fg-muted">
			Across {formatCount(visibleLibraryCount, 'shared section', 'shared sections')}
		</p>
	</div>
{/if}
