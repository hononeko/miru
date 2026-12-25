<script lang="ts">
	import type { MediaDetailsResponse } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import MediaDetailsSeerrCard from './MediaDetailsSeerrCard.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import {
		BACKDROP_SRCSET_BUCKETS,
		DEFAULT_BACKDROP_WIDTH,
		buildMediaArtworkSrcSet,
		buildProxiedImageUrl
	} from '$lib/artwork';
	import { formatClockMs } from '$lib/format/datetime';
	import { formatResolutionLabel } from '$lib/format/streams';
	import { formatMediaTypeLabel } from '$lib/mediaTypes';
	import { evictCachedImageUrl, isCachedImageUrl, markCachedImageUrl } from '$lib/routeCache';
	import { cn } from '$lib/utils';
	import { serversStore } from '$stores/servers.svelte';

	type Props = {
		data: MediaDetailsResponse;
		itemKey: string;
		titleId: string;
		isArchived: boolean;
		isMusicMedia: boolean;
		normalizedMediaType: string;
		canGoBack: boolean;
		onNavigateToUser: () => void;
	};

	let {
		data,
		itemKey,
		titleId,
		isArchived,
		isMusicMedia,
		normalizedMediaType,
		canGoBack,
		onNavigateToUser
	}: Props = $props();

	let backdropImgEl: HTMLImageElement | undefined = $state();
	let failedBackdrops = $state<string[]>([]);
	let loadedBackdropSrc = $state<string | null>(null);
	let lastItemKey: string | null = null;

	$effect(() => {
		if (itemKey !== lastItemKey) {
			lastItemKey = itemKey;
			failedBackdrops = [];
		}
	});

	const heroBackdrop = $derived.by(() => {
		if (isArchived) return null;
		return (
			[data.artUrl, data.thumbUrl, data.season?.thumbUrl, data.series?.thumbUrl].find(
				(candidate): candidate is string =>
					!!candidate && candidate.startsWith('/api/v1/') && !failedBackdrops.includes(candidate)
			) ?? null
		);
	});

	const heroBackdropSrc = $derived.by(() => {
		if (!heroBackdrop) return null;
		return buildProxiedImageUrl(heroBackdrop, {
			serverId: data.serverId,
			width: DEFAULT_BACKDROP_WIDTH,
			quantizeWidth: true
		});
	});

	const heroBackdropSrcSet = $derived.by(() => {
		if (!heroBackdrop) return undefined;
		return buildMediaArtworkSrcSet(heroBackdrop, {
			serverId: data.serverId,
			buckets: BACKDROP_SRCSET_BUCKETS
		});
	});

	const backdropCached = $derived(heroBackdropSrc !== null && isCachedImageUrl(heroBackdropSrc));
	const backdropReady = $derived(
		heroBackdropSrc !== null && (loadedBackdropSrc === heroBackdropSrc || backdropCached)
	);

	function handleBackdropLoad(img: HTMLImageElement, src: string, candidate: string) {
		if (img.naturalWidth === 1 && img.naturalHeight === 1) {
			evictCachedImageUrl(src);
			if (loadedBackdropSrc === src) loadedBackdropSrc = null;
			if (!failedBackdrops.includes(candidate)) {
				failedBackdrops = [...failedBackdrops, candidate];
			}
			return;
		}
		markCachedImageUrl(src);
		loadedBackdropSrc = src;
	}

	$effect(() => {
		const src = heroBackdropSrc;
		const candidate = heroBackdrop;
		const img = backdropImgEl;
		if (!src || !candidate || !img) return;
		if (img.complete && img.naturalWidth > 0) {
			handleBackdropLoad(img, src, candidate);
		}
	});

	const heroPosterSrc = $derived(
		data.thumbUrl ?? data.season?.thumbUrl ?? data.series?.thumbUrl ?? null
	);

	const episodeCodeParts = $derived.by(() => {
		if (normalizedMediaType === 'episode') {
			const season = data.parentIndex != null ? `S${String(data.parentIndex).padStart(2, '0')}` : null;
			const episode = data.mediaIndex != null ? `E${String(data.mediaIndex).padStart(2, '0')}` : null;
			if (!season && !episode) return null;
			return { kind: 'episode' as const, season, episode };
		}
		if (normalizedMediaType === 'season' && data.mediaIndex != null) {
			return { kind: 'season' as const, text: `Season ${data.mediaIndex}` };
		}
		if (normalizedMediaType === 'track' && data.mediaIndex != null) {
			return { kind: 'track' as const, text: `Track ${data.mediaIndex}` };
		}
		return null;
	});

	const heroSubtitle = $derived.by(() => {
		if (normalizedMediaType === 'episode') {
			return [data.series?.title ?? data.grandparentTitle, data.season?.title ?? data.parentTitle, data.year]
				.filter(Boolean)
				.join(' · ');
		}
		if (normalizedMediaType === 'season') {
			return [data.series?.title ?? data.parentTitle, data.year].filter(Boolean).join(' · ');
		}
		if (normalizedMediaType === 'track') {
			return [
				data.grandparentTitle,
				data.parentTitle,
				data.year,
				data.durationMs ? formatClockMs(data.durationMs) : null
			]
				.filter(Boolean)
				.join(' · ');
		}
		if (normalizedMediaType === 'album') {
			return [data.grandparentTitle ?? data.parentTitle, data.year, data.studio]
				.filter(Boolean)
				.join(' · ');
		}
		return [data.year, data.durationMs ? formatClockMs(data.durationMs) : null, data.studio]
			.filter(Boolean)
			.join(' · ');
	});

	const displayGenres = $derived.by(() => {
		if (isArchived) return [];
		const list = data.genres.length > 0 ? data.genres : (data.series?.genres ?? []);
		return list.slice(0, 6);
	});

	const formattedHeroResolution = $derived(formatResolutionLabel(data.technical?.videoResolution));
</script>

<div class="relative overflow-hidden border-b border-border bg-elevated">
	{#if heroBackdropSrc && heroBackdrop}
		{@const currentBackdrop = heroBackdrop}
		{@const currentSrc = heroBackdropSrc}
		<img
			bind:this={backdropImgEl}
			src={currentSrc}
			srcset={heroBackdropSrcSet}
			sizes={heroBackdropSrcSet ? '(min-width: 672px) 672px, 100vw' : undefined}
			alt=""
			aria-hidden="true"
			width={960}
			height={540}
			loading="eager"
			fetchpriority="high"
			decoding="async"
			onload={(e) => handleBackdropLoad(e.currentTarget as HTMLImageElement, currentSrc, currentBackdrop)}
			onerror={() => {
				evictCachedImageUrl(currentSrc);
				if (loadedBackdropSrc === currentSrc) loadedBackdropSrc = null;
				if (!failedBackdrops.includes(currentBackdrop)) {
					failedBackdrops = [...failedBackdrops, currentBackdrop];
				}
			}}
			class={cn(
				'pointer-events-none absolute inset-0 h-full w-full transform-gpu object-cover blur-[1px]',
				!backdropCached && 'transition-opacity duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				backdropReady ? 'opacity-15' : 'opacity-0'
			)}
		/>
	{/if}
	<div
		class="pointer-events-none absolute inset-0 bg-gradient-to-t from-surface via-surface/92 to-surface/75"
	></div>

	<div
		class={cn(
			'relative flex flex-row items-start gap-3.5 p-4 sm:items-end sm:gap-5 sm:p-6',
			canGoBack ? 'pt-14 sm:pt-12' : 'pt-7 sm:pt-7 md:pt-6'
		)}
	>
		{#if !isArchived}
			<ProxiedImage
				src={heroPosterSrc}
				serverId={data.serverId}
				alt={data.title}
				fallbackLabel={data.title}
				variant="poster"
				width={isMusicMedia ? 136 : 102}
				height={isMusicMedia ? 136 : 152}
				aspect={isMusicMedia ? 'square' : 'poster'}
				sizes={isMusicMedia ? '(min-width: 640px) 136px, 96px' : '(min-width: 640px) 102px, 76px'}
				eager
				fetchpriority="high"
				class={cn(
					'shrink-0',
					isMusicMedia
						? 'h-[96px] w-[96px] sm:h-[136px] sm:w-[136px]'
						: 'h-[114px] w-[76px] sm:h-[152px] sm:w-[102px]'
				)}
			/>
		{/if}

		<div class="flex min-w-0 flex-1 flex-col gap-1.5">
			<h2
				id={titleId}
				class="font-display text-xl font-bold leading-tight tracking-wide text-balance wrap-anywhere text-fg-primary sm:text-[1.75rem]"
			>
				{data.title}
			</h2>

			{#if heroSubtitle}
				<p class="text-xs font-medium wrap-anywhere text-fg-secondary sm:text-sm">{heroSubtitle}</p>
			{/if}

			<div class="flex flex-wrap items-center gap-1.5 pt-1">
				<Tag tone="neutral">{formatMediaTypeLabel(data.mediaType)}</Tag>
				{#if episodeCodeParts}
					{#if episodeCodeParts.kind === 'episode'}
						<Tag tone="neutral" mono>
							{#if episodeCodeParts.season && episodeCodeParts.episode}
								<span>{episodeCodeParts.season}</span><span
									class="font-sans text-fg-muted"
									aria-hidden="true">·</span
								><span>{episodeCodeParts.episode}</span>
							{:else}
								{episodeCodeParts.season ?? episodeCodeParts.episode}
							{/if}
						</Tag>
					{:else}
						<Tag tone="neutral">{episodeCodeParts.text}</Tag>
					{/if}
				{/if}
				{#if serversStore.hasMultipleServers || serversStore.isDisconnected(data.serverId)}
					<ServerBadge
						serverId={data.serverId}
						serverType={data.serverType}
						serverName={data.serverName}
					/>
				{/if}
				{#if isArchived && data.librarySectionTitle}
					<Tag tone="neutral">{data.librarySectionTitle}</Tag>
				{/if}
				{#if data.contentRating ?? data.series?.contentRating}
					<Tag tone="neutral">{data.contentRating ?? data.series?.contentRating}</Tag>
				{/if}
				{#if formattedHeroResolution}
					<Tag tone="neutral" mono>{formattedHeroResolution}</Tag>
				{:else if isMusicMedia && data.technical?.audioCodec}
					<Tag tone="neutral" mono>{data.technical.audioCodec.toUpperCase()}</Tag>
				{/if}
			</div>

			{#if displayGenres.length > 0}
				<p class="pt-0.5 text-xs text-fg-muted">
					{displayGenres.join(' · ')}
				</p>
			{/if}

			<MediaDetailsSeerrCard
				requests={data.seerr?.requests ?? []}
				{itemKey}
				{onNavigateToUser}
			/>
		</div>
	</div>
</div>
