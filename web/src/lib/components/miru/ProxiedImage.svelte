<script lang="ts">
	import Film from '@lucide/svelte/icons/film';
	import Music from '@lucide/svelte/icons/music';
	import Radio from '@lucide/svelte/icons/radio';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import {
		ARTWORK_WIDTH_BUCKETS,
		BACKDROP_SRCSET_BUCKETS,
		DEFAULT_BACKDROP_WIDTH,
		DEFAULT_POSTER_WIDTH,
		POSTER_SRCSET_BUCKETS,
		buildMediaArtworkSrcSet,
		buildProxiedImageUrl,
		resolveIntrinsicDimensions,
		type ArtworkAspect
	} from '$lib/artwork';
	import { evictCachedImageUrl, isCachedImageUrl, markCachedImageUrl } from '$lib/routeCache';
	import { cn, safeInitials } from '$lib/utils';

	type Props = {
		src?: string | null;
		serverId?: string | null;
		alt: string;
		fallbackLabel?: string;
		variant?: 'poster' | 'avatar';
		/** Target display width in CSS pixels; quantized to canonical server buckets for poster requests and emitted as intrinsic HTML width. */
		width?: number;
		/** Optional intrinsic HTML height in CSS pixels; derived from `aspect` when omitted. */
		height?: number;
		/** Intrinsic box aspect ratio preset (`poster` = 2:3, `square` = 1:1, `backdrop` = 16:9). */
		aspect?: ArtworkAspect;
		/** Semantic placeholder/fallback icon kind when artwork is loading or missing; defaults to `'music'` for square and `'video'` otherwise. */
		placeholderKind?: 'video' | 'music' | 'live_tv';
		/** Optional responsive HTML `sizes` attribute paired with canonical bucket `srcset` for media posters. */
		sizes?: string;
		/** Load immediately (e.g. inside an opening modal or active stream card); defaults `fetchpriority` to `'high'`. */
		eager?: boolean;
		/** Optional browser fetch priority hint for above-the-fold artwork; defaults to `'high'` when `eager` is true. */
		fetchpriority?: 'high' | 'low' | 'auto';
		class?: string;
	};

	let {
		src = null,
		serverId = null,
		alt,
		fallbackLabel = '',
		variant = 'poster',
		width,
		height,
		aspect,
		placeholderKind,
		sizes,
		eager = false,
		fetchpriority,
		class: className = ''
	}: Props = $props();

	let failedSrc = $state<string | null>(null);
	let loadedSrc = $state<string | null>(null);
	let skipFadeSrc = $state<string | null>(null);

	// Security guard: only allow same-origin Miru artwork/avatar proxy URLs
	const resolvedSrc = $derived(
		buildProxiedImageUrl(src, {
			serverId,
			width,
			quantizeWidth: variant === 'poster'
		})
	);

	const safeSrc = $derived.by(() => {
		if (!resolvedSrc || resolvedSrc === failedSrc) return null;
		return resolvedSrc;
	});

	const srcsetBuckets = $derived.by(() => {
		if (aspect === 'backdrop') return BACKDROP_SRCSET_BUCKETS;
		if (width !== undefined && width > 640) return ARTWORK_WIDTH_BUCKETS;
		return POSTER_SRCSET_BUCKETS;
	});

	const resolvedSrcSet = $derived.by(() => {
		if (variant !== 'poster' || !safeSrc) return undefined;
		return buildMediaArtworkSrcSet(src, { serverId, buckets: srcsetBuckets });
	});

	const resolvedSizes = $derived.by(() => {
		if (!resolvedSrcSet) return undefined;
		const explicit = sizes?.trim();
		if (explicit) return explicit;
		const fallbackWidth =
			width !== undefined && Number.isFinite(width) && width > 0
				? Math.round(width)
				: aspect === 'backdrop'
					? DEFAULT_BACKDROP_WIDTH
					: DEFAULT_POSTER_WIDTH;
		return `${fallbackWidth}px`;
	});

	const intrinsic = $derived(resolveIntrinsicDimensions({ variant, aspect, width, height }));
	const resolvedFetchPriority = $derived(fetchpriority ?? (eager ? 'high' : undefined));

	const isCompactPoster = $derived(intrinsic.width < 72);
	const resolvedPlaceholderKind = $derived<'video' | 'music' | 'live_tv'>(
		placeholderKind ?? (aspect === 'square' ? 'music' : 'video')
	);
	const posterPlaceholderIconClass = $derived(
		intrinsic.width >= 120
			? 'h-7 w-7'
			: intrinsic.width >= 68
				? 'h-5 w-5'
				: intrinsic.width >= 44
					? 'h-4 w-4'
					: 'h-3.5 w-3.5'
	);
	const compactFallbackIconClass = $derived(intrinsic.width >= 48 ? 'h-4.5 w-4.5' : 'h-3.5 w-3.5');

	const initiallyCached = $derived(safeSrc !== null && isCachedImageUrl(safeSrc));
	const shouldTransitionOpacity = $derived(
		safeSrc !== null && !initiallyCached && skipFadeSrc !== safeSrc
	);
	const isLoaded = $derived(
		safeSrc !== null && (loadedSrc === safeSrc || initiallyCached)
	);

	function extractSafeApiPath(raw: string | undefined): string | null {
		if (!raw) return null;
		if (raw.startsWith('/api/v1/')) return raw;
		try {
			const parsed = new URL(raw);
			const pathWithQuery = `${parsed.pathname}${parsed.search}`;
			return pathWithQuery.startsWith('/api/v1/') ? pathWithQuery : null;
		} catch {
			return null;
		}
	}

	function markImageLoaded(primaryUrl: string, img?: HTMLImageElement) {
		markCachedImageUrl(primaryUrl);
		const currentPath = extractSafeApiPath(img?.currentSrc);
		if (currentPath && currentPath !== primaryUrl) {
			markCachedImageUrl(currentPath);
		}
	}

	function evictImageLoaded(primaryUrl: string, img?: HTMLImageElement) {
		evictCachedImageUrl(primaryUrl);
		const currentPath = extractSafeApiPath(img?.currentSrc);
		if (currentPath && currentPath !== primaryUrl) {
			evictCachedImageUrl(currentPath);
		}
	}

	function isDegenerateImage(img: HTMLImageElement): boolean {
		// Reject 1x1 transparent placeholder responses in real browsers while keeping synthetic unit tests working
		return img.naturalWidth === 1 && img.naturalHeight === 1;
	}

	function handleImageLoad(img: HTMLImageElement) {
		if (!safeSrc) return;
		if (isDegenerateImage(img)) {
			evictImageLoaded(safeSrc, img);
			failedSrc = safeSrc;
			if (loadedSrc === safeSrc) loadedSrc = null;
			return;
		}
		markImageLoaded(safeSrc, img);
		loadedSrc = safeSrc;
	}

	function handleImageError(img: HTMLImageElement) {
		if (!safeSrc) return;
		evictImageLoaded(safeSrc, img);
		failedSrc = safeSrc;
		if (loadedSrc === safeSrc) loadedSrc = null;
	}

	function syncCompleteImage(node: HTMLImageElement, target: string | null) {
		const check = (url: string | null) => {
			if (!url) return;
			if (node.complete && node.naturalWidth > 0) {
				if (isDegenerateImage(node)) {
					evictImageLoaded(url, node);
					failedSrc = url;
					if (loadedSrc === url) loadedSrc = null;
				} else {
					markImageLoaded(url, node);
					skipFadeSrc = url;
					loadedSrc = url;
				}
			}
		};
		check(target);
		return {
			update(next: string | null) {
				check(next);
			}
		};
	}
</script>

{#if variant === 'avatar'}
	{@const initials = safeInitials(fallbackLabel || alt)}
	{@const isCompactMultiInitial = intrinsic.width <= 24 && initials.length > 1}
	<span
		aria-label={safeSrc || !alt ? undefined : alt}
		class={cn(
			'relative inline-flex shrink-0 items-center justify-center overflow-hidden rounded-full border border-primary/70 bg-primary-soft font-heading font-bold leading-none text-primary-text',
			className
		)}
	>
		{#if !safeSrc || !isLoaded}
			<span
				aria-hidden={Boolean(safeSrc) || alt === ''}
				class={cn('leading-none', isCompactMultiInitial && 'scale-[0.84] tracking-tight')}
			>{initials}</span>
		{/if}
		{#if safeSrc}
			<img
				use:syncCompleteImage={safeSrc}
				src={safeSrc}
				{alt}
				width={intrinsic.width}
				height={intrinsic.height}
				loading={eager ? 'eager' : 'lazy'}
				fetchpriority={resolvedFetchPriority}
				decoding="async"
				onload={(e) => handleImageLoad(e.currentTarget as HTMLImageElement)}
				onerror={(e) => handleImageError(e.currentTarget as HTMLImageElement)}
				class={cn(
					'absolute inset-0 h-full w-full object-cover text-transparent',
					shouldTransitionOpacity && 'transition-opacity duration-150 motion-reduce:transition-none',
					isLoaded ? 'bg-surface opacity-100' : 'opacity-0'
				)}
			/>
		{/if}
	</span>
{:else if safeSrc}
	<span
		class={cn(
			'relative flex shrink-0 items-center justify-center overflow-hidden rounded-lg border border-border-strong bg-elevated',
			className
		)}
	>
		{#if !isLoaded}
			<Skeleton
				inline
				rounded="none"
				data-poster-placeholder=""
				data-placeholder-kind={resolvedPlaceholderKind}
				class="pointer-events-none absolute inset-0 flex h-full w-full items-center justify-center"
			>
				{#if resolvedPlaceholderKind === 'live_tv'}
					<Radio class={cn('text-fg-muted/50', posterPlaceholderIconClass)} aria-hidden="true" />
				{:else if resolvedPlaceholderKind === 'music'}
					<Music class={cn('text-fg-muted/50', posterPlaceholderIconClass)} aria-hidden="true" />
				{:else}
					<Film class={cn('text-fg-muted/50', posterPlaceholderIconClass)} aria-hidden="true" />
				{/if}
			</Skeleton>
		{/if}
		<img
			use:syncCompleteImage={safeSrc}
			src={safeSrc}
			srcset={resolvedSrcSet}
			sizes={resolvedSizes}
			{alt}
			width={intrinsic.width}
			height={intrinsic.height}
			loading={eager ? 'eager' : 'lazy'}
			fetchpriority={resolvedFetchPriority}
			decoding="async"
			onload={(e) => handleImageLoad(e.currentTarget as HTMLImageElement)}
			onerror={(e) => handleImageError(e.currentTarget as HTMLImageElement)}
			class={cn(
				'h-full w-full object-cover text-transparent',
				shouldTransitionOpacity && 'transition-opacity duration-150 motion-reduce:transition-none',
				isLoaded ? 'opacity-100' : 'opacity-0'
			)}
		/>
	</span>
{:else if isCompactPoster}
	<span
		data-compact-poster-fallback=""
		data-placeholder-kind={resolvedPlaceholderKind}
		aria-label={alt || undefined}
		class={cn(
			'relative flex shrink-0 items-center justify-center overflow-hidden rounded-lg border border-border-strong bg-elevated',
			className
		)}
	>
		{#if resolvedPlaceholderKind === 'live_tv'}
			<Radio class={cn('text-fg-muted', compactFallbackIconClass)} aria-hidden="true" />
		{:else if resolvedPlaceholderKind === 'music'}
			<Music class={cn('text-fg-muted', compactFallbackIconClass)} aria-hidden="true" />
		{:else}
			<Film class={cn('text-fg-muted', compactFallbackIconClass)} aria-hidden="true" />
		{/if}
	</span>
{:else}
	<span
		aria-label={alt || undefined}
		class={cn(
			'relative flex shrink-0 flex-col justify-end overflow-hidden rounded-lg border border-border-strong bg-elevated p-2',
			className
		)}
	>
		<span aria-hidden="true" class="pointer-events-none absolute inset-x-0 top-0 h-[40%] bg-accent-soft/90"></span>
		<span
			aria-hidden="true"
			class="pointer-events-none absolute left-1/2 top-[15%] h-6 w-6 -translate-x-1/2 rounded-full bg-primary/30"
		></span>
		<span class="relative line-clamp-2 break-words font-display text-xs font-bold leading-tight text-fg-primary">
			{fallbackLabel || alt}
		</span>
	</span>
{/if}
