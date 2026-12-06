<script lang="ts">
	import { evictCachedImageUrl, isCachedImageUrl, markCachedImageUrl } from '$lib/routeCache';
	import { cn, safeInitials } from '$lib/utils';

	type Props = {
		src?: string | null;
		serverId?: string | null;
		alt: string;
		fallbackLabel?: string;
		variant?: 'poster' | 'avatar';
		/** Target display width in CSS/device pixels for poster requests; quantized to 160, 320, or 960. */
		width?: number;
		/** Load immediately (e.g. inside an opening modal whose poster is likely already cached). */
		eager?: boolean;
		/** Optional browser fetch priority hint for above-the-fold artwork. */
		fetchpriority?: 'high' | 'low' | 'auto';
		class?: string;
	};

	const DEFAULT_POSTER_WIDTH = 320;

	function quantizePosterWidth(requested: number): 160 | 320 | 960 {
		if (requested <= 160) return 160;
		if (requested <= 320) return 320;
		return 960;
	}

	let {
		src = null,
		serverId = null,
		alt,
		fallbackLabel = '',
		variant = 'poster',
		width,
		eager = false,
		fetchpriority,
		class: className = ''
	}: Props = $props();

	let failedSrc = $state<string | null>(null);
	let loadedSrc = $state<string | null>(null);

	// Security guard: only allow same-origin Miru artwork/avatar proxy URLs
	const resolvedSrc = $derived.by(() => {
		if (!src || !src.startsWith('/api/v1/')) return null;
		if (!src.startsWith('/api/v1/media/')) return src;

		let url = src;
		const sid = serverId?.trim();
		if (sid && !/[?&]serverId=/.test(url)) {
			const sep = url.includes('?') ? '&' : '?';
			url = `${url}${sep}serverId=${encodeURIComponent(sid)}`;
		}
		if (variant === 'poster' && !/[?&][wh]=/.test(url)) {
			const targetWidth = quantizePosterWidth(width ?? DEFAULT_POSTER_WIDTH);
			const sep = url.includes('?') ? '&' : '?';
			url = `${url}${sep}w=${targetWidth}`;
		}
		return url;
	});

	const safeSrc = $derived.by(() => {
		if (!resolvedSrc || resolvedSrc === failedSrc) return null;
		return resolvedSrc;
	});

	const isLoaded = $derived(
		safeSrc !== null && (loadedSrc === safeSrc || isCachedImageUrl(safeSrc))
	);

	function isDegenerateImage(img: HTMLImageElement): boolean {
		// Reject 1x1 transparent placeholder responses in real browsers while keeping synthetic unit tests working
		return img.naturalWidth === 1 && img.naturalHeight === 1;
	}

	function syncCompleteAvatar(node: HTMLImageElement, target: string | null) {
		const check = (url: string | null) => {
			if (!url) return;
			if (node.complete && node.naturalWidth > 0) {
				if (isDegenerateImage(node)) {
					evictCachedImageUrl(url);
					failedSrc = url;
					if (loadedSrc === url) loadedSrc = null;
				} else {
					markCachedImageUrl(url);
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
	<span
		aria-label={safeSrc || !alt ? undefined : alt}
		class={cn(
			'relative inline-flex shrink-0 items-center justify-center overflow-hidden rounded-full border border-primary/70 bg-primary-soft font-heading font-bold text-primary-text',
			className
		)}
	>
		{#if !safeSrc || !isLoaded}
			<span aria-hidden={Boolean(safeSrc) || alt === ''}>{safeInitials(fallbackLabel || alt)}</span>
		{/if}
		{#if safeSrc}
			<img
				use:syncCompleteAvatar={safeSrc}
				src={safeSrc}
				{alt}
				loading={eager ? 'eager' : 'lazy'}
				{fetchpriority}
				decoding="async"
				onload={(e) => {
					const el = e.currentTarget as HTMLImageElement;
					if (isDegenerateImage(el)) {
						if (safeSrc) evictCachedImageUrl(safeSrc);
						if (safeSrc) failedSrc = safeSrc;
						if (loadedSrc === safeSrc) loadedSrc = null;
						return;
					}
					if (safeSrc) markCachedImageUrl(safeSrc);
					loadedSrc = safeSrc;
				}}
				onerror={() => {
					if (safeSrc) evictCachedImageUrl(safeSrc);
					if (safeSrc) failedSrc = safeSrc;
					if (loadedSrc === safeSrc) loadedSrc = null;
				}}
				class={cn(
					'absolute inset-0 h-full w-full object-cover text-transparent',
					!isCachedImageUrl(safeSrc) && 'transition-opacity duration-150',
					isLoaded ? 'bg-surface opacity-100' : 'opacity-0'
				)}
			/>
		{/if}
	</span>
{:else if safeSrc}
	<img
		src={safeSrc}
		{alt}
		loading={eager ? 'eager' : 'lazy'}
		{fetchpriority}
		decoding="async"
		onload={(e) => {
			const el = e.currentTarget as HTMLImageElement;
			if (isDegenerateImage(el)) {
				if (safeSrc) evictCachedImageUrl(safeSrc);
				if (safeSrc) failedSrc = safeSrc;
				return;
			}
			if (safeSrc) markCachedImageUrl(safeSrc);
		}}
		onerror={() => {
			if (safeSrc) evictCachedImageUrl(safeSrc);
			if (safeSrc) failedSrc = safeSrc;
		}}
		class={cn('shrink-0 rounded-lg border border-border-strong bg-elevated object-cover', className)}
	/>
{:else}
	<div
		aria-label={alt}
		class={cn(
			'relative flex shrink-0 flex-col justify-end overflow-hidden rounded-lg border border-border-strong bg-elevated p-2',
			className
		)}
	>
		<div class="pointer-events-none absolute inset-x-0 top-0 h-[42%] bg-cyan-soft/90"></div>
		<div
			class="pointer-events-none absolute left-1/2 top-[24%] h-7 w-7 -translate-x-1/2 rounded-full bg-primary/30"
		></div>
		<span class="relative line-clamp-2 font-display text-xs font-bold leading-tight text-fg-primary">
			{fallbackLabel || alt}
		</span>
	</div>
{/if}
