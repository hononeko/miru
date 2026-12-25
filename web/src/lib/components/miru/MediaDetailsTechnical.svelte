<script lang="ts">
	import Calendar from '@lucide/svelte/icons/calendar';
	import Clock from '@lucide/svelte/icons/clock';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import FolderOpen from '@lucide/svelte/icons/folder-open';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Music from '@lucide/svelte/icons/music';
	import Play from '@lucide/svelte/icons/play';
	import Subtitles from '@lucide/svelte/icons/subtitles';
	import type { MediaDetailsResponse } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatCalendarDate, formatClockMs, formatDurationSec } from '$lib/format/datetime';
	import { formatBandwidthKbps, formatBytes, formatStatPercent } from '$lib/format/numbers';
	import { formatResolutionLabel } from '$lib/format/streams';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';

	const SUBTITLE_PREVIEW_LIMIT = 6;

	type Props = {
		data: MediaDetailsResponse;
		itemKey: string;
		isArchived: boolean;
		isMusicMedia: boolean;
		normalizedMediaType: string;
	};

	let { data, itemKey, isArchived, isMusicMedia, normalizedMediaType }: Props = $props();

	let showAllSubtitles = $state(false);
	let lastItemKey: string | null = null;

	$effect(() => {
		if (itemKey !== lastItemKey) {
			lastItemKey = itemKey;
			showAllSubtitles = false;
		}
	});

	const releaseDateDisplay = $derived.by(() => {
		if (data.originallyAvailableAt) {
			return formatCalendarDate(data.originallyAvailableAt, preferencesStore.prefs.dateFormat);
		}
		return data.year ? String(data.year) : '—';
	});

	const technicalItems = $derived.by(() => {
		const tech = data.technical;
		if (!tech) return [];
		const resLabel = formatResolutionLabel(tech.videoResolution);
		const videoValue = [
			resLabel,
			tech.videoCodec?.toUpperCase(),
			tech.videoProfile ? `(${tech.videoProfile})` : null
		]
			.filter(Boolean)
			.join(' ');

		const items: { label: string; value: string; secondary: string | null }[] = [];
		if (!isMusicMedia || videoValue) {
			items.push({ label: 'Video', value: videoValue || '—', secondary: null });
		}
		items.push(
			{
				label: 'Audio',
				value: tech.audioCodec?.toUpperCase() || (tech.audioChannels ? `${tech.audioChannels}ch` : '—'),
				secondary: tech.audioCodec && tech.audioChannels ? `${tech.audioChannels}ch` : null
			},
			{ label: 'Container', value: tech.container?.toUpperCase() || '—', secondary: null },
			{
				label: 'Bitrate',
				value: tech.bitrateKbps ? formatBandwidthKbps(tech.bitrateKbps) : '—',
				secondary: null
			},
			{
				label: 'File Size',
				value: tech.fileSizeBytes ? formatBytes(tech.fileSizeBytes) : '—',
				secondary: null
			},
			{
				label: 'Duration',
				value: data.durationMs ? formatClockMs(data.durationMs) : '—',
				secondary: null
			}
		);
		return items;
	});

	const visibleSubtitles = $derived.by(() => {
		const list = data.technical?.subtitleLanguages ?? [];
		if (showAllSubtitles || list.length <= SUBTITLE_PREVIEW_LIMIT) return list;
		return list.slice(0, SUBTITLE_PREVIEW_LIMIT);
	});

	const hiddenSubtitleCount = $derived.by(() => {
		const total = data.technical?.subtitleLanguages?.length ?? 0;
		return showAllSubtitles ? 0 : Math.max(0, total - SUBTITLE_PREVIEW_LIMIT);
	});

	const deliveryTags = $derived.by(() => {
		const summary = data.playSummary;
		if (!summary || summary.totalPlays <= 0) return [];
		const items: {
			tone: 'direct-play' | 'direct-stream' | 'hw-transcode' | 'sw-transcode' | 'neutral';
			count: number;
			label: string;
		}[] = [
			{ tone: 'direct-play', count: summary.directPlay, label: 'Direct Play' },
			{ tone: 'direct-stream', count: summary.directStream, label: 'Direct Stream' }
		];

		const hw = summary.hwTranscode ?? 0;
		const sw = summary.swTranscode ?? 0;
		const audio = summary.audioTranscode ?? 0;
		const hasBreakdown = hw > 0 || sw > 0 || audio > 0;

		if (hasBreakdown) {
			if (audio > 0) items.push({ tone: 'direct-stream', count: audio, label: 'Audio Transcode' });
			if (hw > 0) items.push({ tone: 'hw-transcode', count: hw, label: 'HW Transcode' });
			if (sw > 0) items.push({ tone: 'sw-transcode', count: sw, label: 'SW Transcode' });
		} else if (summary.transcode > 0) {
			items.push({
				tone: isMusicMedia ? 'direct-stream' : 'neutral',
				count: summary.transcode,
				label: isMusicMedia ? 'Audio Transcode' : 'Transcode'
			});
		}

		return items.filter((item) => item.count > 0);
	});
</script>

<!-- Credits & Library provenance strip -->
{#if !isArchived}
	<section aria-label="Metadata and library provenance" class="rounded-xl bg-elevated p-4">
		<dl class="grid grid-cols-2 gap-x-4 gap-y-3 sm:grid-cols-4">
			{#if isMusicMedia && normalizedMediaType === 'track'}
				<div class="min-w-0">
					<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<Music class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Artist
					</dt>
					<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
						{data.grandparentTitle || '—'}
					</dd>
				</div>
				<div class="min-w-0">
					<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<Disc3 class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Album
					</dt>
					<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
						{data.parentTitle || '—'}
					</dd>
				</div>
			{:else if isMusicMedia && normalizedMediaType === 'album'}
				<div class="min-w-0">
					<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<Music class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Artist
					</dt>
					<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
						{data.grandparentTitle || data.parentTitle || '—'}
					</dd>
				</div>
			{:else if !isMusicMedia}
				<div class="min-w-0">
					<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<Film class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Director
					</dt>
					<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
						{data.directors.length > 0 ? data.directors.join(', ') : '—'}
					</dd>
				</div>
			{/if}
			{#if !(isMusicMedia && normalizedMediaType === 'track')}
				<div class="min-w-0">
					<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<Calendar class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						{normalizedMediaType === 'episode' ? 'Aired' : 'Released'}
					</dt>
					<dd class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
						{releaseDateDisplay}
					</dd>
				</div>
			{/if}
			<div class="min-w-0">
				<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
					<FolderOpen class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Library
				</dt>
				<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
					{data.librarySectionTitle || '—'}
				</dd>
			</div>
			<div class="min-w-0">
				<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
					<Clock class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Added
				</dt>
				<dd class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
					<Timestamp at={data.addedAtMs} />
				</dd>
			</div>
		</dl>
	</section>
{/if}

<!-- Technical Specs & Miru Play Summary -->
<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
	{#if data.technical}
		<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
			<div class="flex items-center gap-2">
				<HardDrive class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
				<h3 class="font-heading text-sm font-semibold text-fg-primary">
					Technical Specs
				</h3>
			</div>
			<dl class="grid grid-cols-2 gap-x-4 gap-y-2.5 text-xs">
				{#each technicalItems as spec (spec.label)}
					<div class="min-w-0">
						<dt class="text-xs font-medium text-fg-muted">
							{spec.label}
						</dt>
						<dd class="mt-0.5 break-words font-mono text-xs font-medium text-fg-primary tabular-nums">
							{#if spec.secondary}
								<span>{spec.value}</span><span
									class="mx-1 font-sans text-fg-muted"
									aria-hidden="true">·</span
								><span>{spec.secondary}</span>
							{:else}
								{spec.value}
							{/if}
						</dd>
					</div>
				{/each}
			</dl>
			{#if data.technical.subtitleLanguages.length > 0}
				<div class="border-t border-border/80 pt-3">
					<div class="flex items-center justify-between gap-2">
						<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
							<Subtitles class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Subtitles
						</span>
						{#if data.technical.subtitleLanguages.length > SUBTITLE_PREVIEW_LIMIT}
							<button
								type="button"
								onclick={() => (showAllSubtitles = !showAllSubtitles)}
								aria-expanded={showAllSubtitles}
								aria-controls="media-details-subtitle-list"
								class="inline-flex min-h-9 cursor-pointer items-center rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
							>
								{#if showAllSubtitles}
									Show less<span class="sr-only"> subtitle languages</span>
								{:else}
									+{hiddenSubtitleCount} more<span class="sr-only"> subtitle languages</span>
								{/if}
							</button>
						{/if}
					</div>
					<div id="media-details-subtitle-list" class="mt-2 flex flex-wrap gap-1.5">
						{#each visibleSubtitles as lang, idx (`${lang}-${idx}`)}
							<Tag tone="neutral">{lang}</Tag>
						{/each}
					</div>
				</div>
			{/if}
		</section>
	{/if}

	<section
		class={cn(
			'flex flex-col gap-3 rounded-xl bg-elevated p-4',
			!data.technical && 'md:col-span-2'
		)}
	>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex items-center gap-2">
				<Play class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
				<h3 class="font-heading text-sm font-semibold text-fg-primary">
					Miru Play Summary
				</h3>
			</div>
			{#if data.playSummary.averageCompletionPercent != null}
				<Tag tone="neutral">
					<span class="font-mono tabular-nums">
						{formatStatPercent(data.playSummary.averageCompletionPercent, 0)}
					</span> avg completion
				</Tag>
			{/if}
		</div>

		<dl
			class={cn(
				'grid divide-x divide-border border-y border-border/80 py-2.5',
				authStore.isAdmin ? 'grid-cols-3' : 'grid-cols-2'
			)}
		>
			<div class="pr-2.5">
				<dt class="text-xs font-medium text-fg-muted">Plays</dt>
				<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
					{data.playSummary.totalPlays}
				</dd>
			</div>
			{#if authStore.isAdmin}
				<div class="px-2.5">
					<dt class="text-xs font-medium text-fg-muted">Users</dt>
					<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{data.playSummary.uniqueUsers}
					</dd>
				</div>
			{/if}
			<div class="pl-2.5">
				<dt class="text-xs font-medium text-fg-muted">{isMusicMedia ? 'Listen Time' : 'Watch Time'}</dt>
				<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
					{formatDurationSec(data.playSummary.totalWatchDurationSec)}
				</dd>
			</div>
		</dl>

		{#if deliveryTags.length > 0}
			<div class="flex flex-wrap items-center gap-1.5 text-xs">
				{#each deliveryTags as item (`${item.tone}:${item.label}`)}
					<Tag tone={item.tone}>
						{item.count} {item.label}
					</Tag>
				{/each}
			</div>
		{/if}

		<div class="text-xs text-fg-secondary">
			{#if data.playSummary.lastWatchedAtMs}
				{isMusicMedia ? 'Last played' : 'Last watched'} <Timestamp at={data.playSummary.lastWatchedAtMs} />
				{#if authStore.isAdmin && data.playSummary.lastWatchedUsername}
					by <span class="font-semibold text-fg-primary">{data.playSummary.lastWatchedUsername}</span>
				{/if}
			{:else}
				{isMusicMedia ? 'Not played yet.' : 'Not watched yet.'}
			{/if}
		</div>

		{#if data.seriesPlaySummary && data.seriesPlaySummary.totalPlays > 0 && normalizedMediaType !== 'movie' && normalizedMediaType !== 'show'}
			<div class="border-t border-border/80 pt-2.5 text-xs text-fg-secondary">
				<span class="font-heading font-semibold text-fg-primary">Series Total:</span>
				<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.totalPlays}</span>
				{data.seriesPlaySummary.totalPlays === 1 ? 'play' : 'plays'}
				{#if authStore.isAdmin}
					<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
					<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.uniqueUsers}</span>
					{data.seriesPlaySummary.uniqueUsers === 1 ? 'user' : 'users'}
				{/if}
				<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
				<span class="font-mono font-medium text-fg-primary tabular-nums">
					{formatDurationSec(data.seriesPlaySummary.totalWatchDurationSec)}
				</span>
				watched
			</div>
		{/if}
	</section>
</div>
