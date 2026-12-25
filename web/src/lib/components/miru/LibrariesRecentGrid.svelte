<script lang="ts">
	import type { RecentMediaItemResponse } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatCount } from '$lib/format/numbers';
	import { formatResolutionLabel } from '$lib/format/streams';
	import { isMusicMediaType } from '$lib/mediaTypes';
	import { groupRecentMediaItems } from '$lib/recentMedia';
	import { cn } from '$lib/utils';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';

	const RECENT_COLLAPSED_COUNT = 6;

	type Props = {
		items: ReadonlyArray<RecentMediaItemResponse>;
		selectedServerName: string | null;
		isUnifiedBundled: boolean;
		visibleBundleCount: number;
		visibleLibraryCount: number;
		distinctServerCount: number;
		showAllRecent: boolean;
	};

	let {
		items,
		selectedServerName,
		isUnifiedBundled,
		visibleBundleCount,
		visibleLibraryCount,
		distinctServerCount,
		showAllRecent = $bindable(false)
	}: Props = $props();

	const recentDisplayCards = $derived(
		groupRecentMediaItems([...items], { dedupeAcrossServers: isUnifiedBundled })
	);
	const visibleRecentCards = $derived(
		showAllRecent ? recentDisplayCards : recentDisplayCards.slice(0, RECENT_COLLAPSED_COUNT)
	);
</script>

{#if recentDisplayCards.length > 0}
	<section
		use:smoothResize
		aria-label="Recently added across libraries"
		class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
	>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex items-baseline gap-2">
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					Recently Added
				</h2>
				<span class="text-xs text-fg-muted">
					{selectedServerName
						? selectedServerName
						: isUnifiedBundled
							? `Across ${formatCount(visibleBundleCount, 'bundle', 'bundles')}${visibleLibraryCount > 0 ? ` & ${formatCount(visibleLibraryCount, 'library', 'libraries')}` : ''}`
							: `Across ${formatCount(visibleLibraryCount, 'library', 'libraries')}`}
				</span>
			</div>
			{#if recentDisplayCards.length > RECENT_COLLAPSED_COUNT}
				<button
					type="button"
					onclick={() => (showAllRecent = !showAllRecent)}
					class="-my-2.5 inline-flex min-h-11 cursor-pointer items-center py-2 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-6 sm:py-0"
				>
					{showAllRecent ? 'Show less' : `Show all (${recentDisplayCards.length})`}
				</button>
			{/if}
		</div>

		<div class="grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6">
			{#each visibleRecentCards as card (card.key)}
				{@const item = card.item}
				{@const isMultiEpisodeGroup = Boolean(card.seriesTitle) && card.episodeCount > 1}
				{@const displayTitle = isMultiEpisodeGroup ? card.seriesTitle! : item.title}
				{@const isMusicItem = isMusicMediaType(item.mediaType)}
				{@const resolutionLabel = formatResolutionLabel(item.videoResolution)}
				<button
					type="button"
					onclick={() => {
						const sid = item.serverId ?? undefined;
						void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
					}}
					class="group flex cursor-pointer flex-col gap-1.5 text-left"
				>
					<ProxiedImage
						src={item.thumbUrl}
						serverId={item.serverId}
						alt=""
						fallbackLabel={displayTitle}
						variant="poster"
						width={320}
						aspect={isMusicItem ? 'square' : 'poster'}
						sizes="(min-width: 1024px) 180px, (min-width: 768px) 24vw, (min-width: 640px) 32vw, 48vw"
						class={cn(
							'w-full transition-transform group-hover:scale-[1.02] motion-reduce:transition-none motion-reduce:group-hover:scale-100',
							isMusicItem ? 'aspect-square' : 'aspect-[2/3]'
						)}
					/>
					<div class="flex w-full items-center justify-between gap-1">
						<p
							title={displayTitle}
							class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-accent-hi group-hover:underline"
						>
							{displayTitle}
						</p>
						{#if resolutionLabel}
							<Tag tone="neutral" mono class="px-1.5 py-0.5">
								{resolutionLabel}
							</Tag>
						{:else if isMusicItem && item.audioCodec}
							<Tag tone="neutral" mono class="px-1.5 py-0.5">
								{item.audioCodec.toUpperCase()}
							</Tag>
						{/if}
					</div>
					{#if isMultiEpisodeGroup}
						<p class="truncate text-xs text-fg-muted">
							{formatCount(card.episodeCount, 'new episode', 'new episodes')} · <Timestamp at={card.latestAddedAtMs} />
						</p>
					{:else if card.seriesTitle}
						<p class="truncate text-xs text-fg-muted">
							{card.seriesTitle} · <Timestamp at={card.latestAddedAtMs} />
						</p>
					{:else if isMusicItem && item.grandparentTitle}
						<p class="truncate text-xs text-fg-muted">
							{item.grandparentTitle} · <Timestamp at={item.addedAtMs} />
						</p>
					{:else}
						<p class="truncate text-xs text-fg-muted">
							{#if item.sectionTitle}{item.sectionTitle}{' · '}{/if}<Timestamp at={item.addedAtMs} />
						</p>
					{/if}
					{#if (isMultiEpisodeGroup || card.seriesTitle || (isMusicItem && item.grandparentTitle)) && item.sectionTitle}
						<p class="truncate text-xs text-fg-muted">
							{item.sectionTitle}{#if distinctServerCount > 1 && item.serverName}{' '}· {item.serverName}{/if}
						</p>
					{:else if distinctServerCount > 1 && item.serverName}
						<p class="truncate text-xs text-fg-muted">
							{item.serverName}
						</p>
					{/if}
				</button>
			{/each}
		</div>
	</section>
{/if}
