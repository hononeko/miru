<script lang="ts">
	import Film from '@lucide/svelte/icons/film';
	import Tv from '@lucide/svelte/icons/tv';
	import Layers from '@lucide/svelte/icons/layers';
	import Clock from '@lucide/svelte/icons/clock';
	import Calendar from '@lucide/svelte/icons/calendar';
	import FolderOpen from '@lucide/svelte/icons/folder-open';
	import Play from '@lucide/svelte/icons/play';
	import Users from '@lucide/svelte/icons/users';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Subtitles from '@lucide/svelte/icons/subtitles';
	import History from '@lucide/svelte/icons/history';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import AlertCircle from '@lucide/svelte/icons/alert-circle';
	import Archive from '@lucide/svelte/icons/archive';
	import X from '@lucide/svelte/icons/x';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { modalDialog } from '$lib/actions/modalDialog';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { evictCachedImageUrl, isCachedImageUrl, markCachedImageUrl } from '$lib/routeCache';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBandwidthKbps,
		formatBytes,
		formatClockMs,
		formatCount,
		formatDurationSec,
		formatStatPercent,
		safeHttpUrl
	} from '$lib/utils';

	const titleId = 'media-details-modal-title';

	let dialogEl: HTMLDialogElement | undefined = $state();
	let modalBodyEl: HTMLDivElement | undefined = $state();
	let backdropImgEl: HTMLImageElement | undefined = $state();
	// Backdrop candidates that failed to load, so the hero falls back to the next one.
	let failedBackdrops = $state<string[]>([]);
	let loadedBackdropSrc = $state<string | null>(null);
	let lastResetItemKey: string | null = null;

	const data = $derived(mediaDetailsModal.data);
	const isArchived = $derived(Boolean(data?.removedFromServer));

	$effect(() => {
		const el = dialogEl;
		if (!el) return;
		if (mediaDetailsModal.isOpen && !el.open) {
			el.showModal();
			el.focus({ preventScroll: true });
		} else if (!mediaDetailsModal.isOpen && el.open) {
			el.close();
		}
	});

	$effect(() => {
		if (!mediaDetailsModal.isOpen) {
			lastResetItemKey = null;
			return;
		}
		const itemKey = data ? `${data.serverId ?? ''}:${data.ratingKey}` : null;
		if (!itemKey || itemKey === lastResetItemKey) return;
		lastResetItemKey = itemKey;
		failedBackdrops = [];
		if (modalBodyEl) {
			modalBodyEl.scrollTop = 0;
		}
	});

	function handleNativeClose() {
		if (mediaDetailsModal.isOpen) {
			mediaDetailsModal.close();
		}
	}

	function formatMediaTypeLabel(rawType: string): string {
		const normalized = rawType.trim().toLowerCase();
		if (normalized === 'live_tv') return 'Live TV';
		if (normalized === 'show') return 'Show';
		if (normalized === 'season') return 'Season';
		if (normalized === 'episode') return 'Episode';
		if (normalized === 'movie') return 'Movie';
		if (normalized === 'track') return 'Track';
		return normalized
			.split('_')
			.filter(Boolean)
			.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
			.join(' ');
	}

	// First backdrop that has not failed: the item's art, then its poster, then the season/series poster.
	const heroBackdrop = $derived.by(() => {
		if (!data || isArchived) return null;
		return (
			[data.artUrl, data.thumbUrl, data.season?.thumbUrl, data.series?.thumbUrl].find(
				(candidate): candidate is string =>
					!!candidate && candidate.startsWith('/api/v1/') && !failedBackdrops.includes(candidate)
			) ?? null
		);
	});

	const heroBackdropSrc = $derived.by(() => {
		if (!heroBackdrop) return null;
		const sid = data?.serverId?.trim();
		const params = new URLSearchParams();
		if (sid && !heroBackdrop.includes('serverId=')) {
			params.set('serverId', sid);
		}
		if (!heroBackdrop.includes('w=')) {
			params.set('w', '960');
		}
		const qs = params.toString();
		if (!qs) return heroBackdrop;
		return heroBackdrop.includes('?') ? `${heroBackdrop}&${qs}` : `${heroBackdrop}?${qs}`;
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

	const heroPosterSrc = $derived.by(() => {
		if (!data) return null;
		return data.thumbUrl ?? data.season?.thumbUrl ?? data.series?.thumbUrl ?? null;
	});

	const episodeCode = $derived.by(() => {
		if (!data) return null;
		if (data.mediaType === 'episode') {
			const s = data.parentIndex != null ? `S${String(data.parentIndex).padStart(2, '0')}` : '';
			const e = data.mediaIndex != null ? `E${String(data.mediaIndex).padStart(2, '0')}` : '';
			const code = [s, e].filter(Boolean).join(' · ');
			return code ? { text: code, mono: true } : null;
		}
		if (data.mediaType === 'season' && data.mediaIndex != null) {
			return { text: `Season ${data.mediaIndex}`, mono: false };
		}
		return null;
	});

	const heroSubtitle = $derived.by(() => {
		if (!data) return '';
		if (data.mediaType === 'episode') {
			return [data.series?.title ?? data.grandparentTitle, data.season?.title ?? data.parentTitle, data.year]
				.filter(Boolean)
				.join(' · ');
		}
		if (data.mediaType === 'season') {
			return [data.series?.title ?? data.parentTitle, data.year].filter(Boolean).join(' · ');
		}
		return [data.year, data.durationMs ? formatClockMs(data.durationMs) : null, data.studio]
			.filter(Boolean)
			.join(' · ');
	});

	const seasonProgressPercent = $derived.by(() => {
		const cur = data?.season?.currentEpisodeIndex;
		const total = data?.season?.episodeCount;
		if (cur == null || total == null || total <= 0) return null;
		return Math.min(100, Math.max(4, (cur / total) * 100));
	});

	const historyHref = $derived.by(() => {
		if (!data) return '/history';
		const params = new URLSearchParams();
		params.set('q', data.series?.title ?? data.grandparentTitle ?? data.title);
		const sid = data.serverId?.trim();
		if (sid && (serversStore.servers.length > 1 || serversStore.isDisconnected(sid))) {
			params.set('serverId', sid);
		}
		return `/history?${params.toString()}`;
	});

	const safeExternalUrl = $derived(isArchived ? null : safeHttpUrl(data?.externalUrl));

	const openExternalLabel = $derived.by(() => {
		const type = data?.serverType?.trim().toLowerCase();
		if (type === 'plex') return 'Open in Plex';
		if (type === 'jellyfin') return 'Open in Jellyfin';
		return 'Open on server';
	});

	const technicalItems = $derived.by(() => {
		const tech = data?.technical;
		if (!tech) return [];
		const videoValue = [
			tech.videoResolution?.toUpperCase(),
			tech.videoCodec?.toUpperCase(),
			tech.videoProfile ? `(${tech.videoProfile})` : null
		]
			.filter(Boolean)
			.join(' ');
		const audioValue = [
			tech.audioCodec?.toUpperCase(),
			tech.audioChannels ? `${tech.audioChannels}ch` : null
		]
			.filter(Boolean)
			.join(' · ');

		return [
			{ label: 'Video', value: videoValue || '—' },
			{ label: 'Audio', value: audioValue || '—' },
			{ label: 'Container', value: tech.container?.toUpperCase() || '—' },
			{ label: 'Bitrate', value: tech.bitrateKbps ? formatBandwidthKbps(tech.bitrateKbps) : '—' },
			{ label: 'File Size', value: tech.fileSizeBytes ? formatBytes(tech.fileSizeBytes) : '—' },
			{ label: 'Duration', value: data?.durationMs ? formatClockMs(data.durationMs) : '—' }
		];
	});

	const modalHeading = $derived.by(() => {
		if (data) return data.title;
		if (mediaDetailsModal.loading) return 'Loading media details';
		return 'Media Details';
	});
</script>

<dialog
	bind:this={dialogEl}
	tabindex="-1"
	aria-labelledby={titleId}
	onclose={handleNativeClose}
	use:modalDialog
	use:sheetDrag={{ onDismiss: () => mediaDetailsModal.close() }}
	class={cn(
		'media-details-dialog fixed inset-x-0 bottom-0 top-auto z-50 m-0 max-h-[90dvh] w-full max-w-none overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-2xl focus:outline-none md:inset-0 md:m-auto md:max-h-[88dvh] md:w-[calc(100%-2rem)] md:max-w-3xl md:rounded-2xl md:border',
		mediaDetailsModal.loading && !data && 'h-[90dvh] md:h-auto md:min-h-[34rem]'
	)}
>
	{#if mediaDetailsModal.isOpen}
	{#if mediaDetailsModal.loading && !data}
		<div class="flex min-h-0 flex-auto flex-col overflow-hidden" aria-busy="true">
			<!-- Skeleton hero matching the loaded sheet proportions so height never jumps when data arrives -->
			<div class="relative border-b border-border bg-elevated">
				<div
					data-sheet-drag-handle
					class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-border-strong"></div>
				</div>
				<button
					type="button"
					onclick={() => mediaDetailsModal.close()}
					aria-label="Close media details"
					class="absolute top-3.5 right-3.5 z-20 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-lg border border-border/70 bg-surface/85 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100"
				>
					<X class="h-4 w-4" aria-hidden="true" />
				</button>
				<h2 id={titleId} class="sr-only">{modalHeading}</h2>
				<div class="relative flex flex-col gap-4 p-5 pt-7 sm:flex-row sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
					<div class="h-32 w-[86px] shrink-0 animate-pulse rounded-lg bg-subtle sm:h-40 sm:w-[108px]"></div>
					<div class="flex min-w-0 flex-1 flex-col gap-2.5 pr-8">
						<div class="flex flex-wrap gap-1.5">
							<div class="h-5 w-16 animate-pulse rounded-md bg-subtle"></div>
							<div class="h-5 w-24 animate-pulse rounded-md bg-subtle"></div>
							<div class="h-5 w-14 animate-pulse rounded-md bg-subtle"></div>
						</div>
						<div class="h-7 w-2/3 max-w-xs animate-pulse rounded-lg bg-subtle"></div>
						<div class="h-4 w-1/2 max-w-[14rem] animate-pulse rounded-md bg-subtle/80"></div>
						<div class="flex gap-1.5 pt-0.5">
							<div class="h-5 w-16 animate-pulse rounded-md bg-subtle/75"></div>
							<div class="h-5 w-14 animate-pulse rounded-md bg-subtle/75"></div>
							<div class="h-5 w-16 animate-pulse rounded-md bg-subtle/75"></div>
						</div>
					</div>
				</div>
			</div>

			<div class="flex min-h-0 flex-1 flex-col gap-4 overflow-hidden p-5 sm:p-6">
				<div class="flex flex-col gap-2">
					<div class="h-3.5 w-16 animate-pulse rounded bg-subtle"></div>
					<div class="h-3.5 w-full animate-pulse rounded bg-subtle/80"></div>
					<div class="h-3.5 w-5/6 animate-pulse rounded bg-subtle/80"></div>
				</div>
				<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
					<div class="h-36 animate-pulse rounded-xl bg-elevated"></div>
					<div class="h-36 animate-pulse rounded-xl bg-elevated"></div>
				</div>
				<p class="sr-only" role="status">Loading media details…</p>
			</div>

			<footer class="flex shrink-0 items-center justify-end border-t border-border bg-surface px-5 py-3.5 safe-pb">
				<Button variant="secondary" size="md" onclick={() => mediaDetailsModal.close()}>Close</Button>
			</footer>
		</div>
	{:else if mediaDetailsModal.error && !data}
		<div class="relative flex items-center justify-between gap-3 border-b border-border px-5 pt-7 pb-4 md:pt-4">
			<div
				data-sheet-drag-handle
				class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			<h2 id={titleId} class="font-display text-lg font-bold text-fg-primary">
				{modalHeading}
			</h2>
			<button
				type="button"
				onclick={() => mediaDetailsModal.close()}
				aria-label="Close media details"
				class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
		<div class="flex flex-1 flex-col items-center justify-center gap-3 px-6 py-14 text-center">
			<div class="flex h-11 w-11 items-center justify-center rounded-full bg-danger-soft text-danger">
				<AlertCircle class="h-5 w-5" />
			</div>
			<div class="max-w-md">
				<p class="font-heading text-sm font-semibold text-fg-primary">Unable to load media details</p>
				<p class="mt-1 text-xs text-fg-secondary">{mediaDetailsModal.error}</p>
			</div>
			<div class="flex items-center gap-2">
				{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorRetryable}
					<Button
						variant="secondary"
						size="sm"
						onclick={() => {
							if (mediaDetailsModal.ratingKey) {
								const sid = mediaDetailsModal.serverId?.trim();
								void mediaDetailsModal.open(
									mediaDetailsModal.ratingKey,
									sid ? { serverId: sid } : undefined
								);
							}
						}}
					>
						Retry
					</Button>
				{/if}
				<Button variant={mediaDetailsModal.errorRetryable ? 'ghost' : 'secondary'} size="sm" onclick={() => mediaDetailsModal.close()}>Close</Button>
			</div>
		</div>
	{:else if data}
		<!-- Scrollable body: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
		auto-height dialog and collapses the modal -->
		<div
			bind:this={modalBodyEl}
			data-modal-body
			class={cn(
				'min-h-0 flex-auto overflow-y-auto overscroll-contain transition-opacity duration-150 motion-reduce:transition-none',
				mediaDetailsModal.refreshing && 'opacity-65'
			)}
		>
			<!-- Hero Banner -->
			<div class="relative overflow-hidden border-b border-border bg-elevated">
				<!-- Mobile drag indicator sits inside the hero so art reaches the top edge without floating over scrolled content -->
				<div
					data-sheet-drag-handle
					class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-border-strong"></div>
				</div>
				<button
					type="button"
					onclick={() => mediaDetailsModal.close()}
					aria-label="Close media details"
					class="absolute top-3.5 right-3.5 z-20 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-lg border border-border/70 bg-surface/85 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100"
				>
					<X class="h-4 w-4" aria-hidden="true" />
				</button>
				{#if heroBackdropSrc && heroBackdrop}
					{@const currentBackdrop = heroBackdrop}
					{@const currentSrc = heroBackdropSrc}
					<img
						bind:this={backdropImgEl}
						src={currentSrc}
						alt=""
						aria-hidden="true"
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
							backdropReady ? 'opacity-25' : 'opacity-0'
						)}
					/>
				{/if}
				<div
					class="pointer-events-none absolute inset-0 bg-gradient-to-t from-surface via-surface/80 to-surface/40"
				></div>

				<div class="relative flex flex-col gap-4 p-5 pt-7 sm:flex-row sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
					{#if !isArchived}
						<ProxiedImage
							src={heroPosterSrc}
							serverId={data.serverId}
							alt={data.title}
							fallbackLabel={data.title}
							variant="poster"
							eager
							class="h-32 w-[86px] shrink-0 sm:h-40 sm:w-[108px]"
						/>
					{/if}

					<div class="flex min-w-0 flex-1 flex-col gap-2 pr-8">
						<div class="flex flex-wrap items-center gap-1.5">
							<Tag tone="neutral">{formatMediaTypeLabel(data.mediaType)}</Tag>
							{#if isArchived}
								<Tag tone="neutral">Removed from server</Tag>
							{/if}
							{#if serversStore.hasMultipleServers || serversStore.isDisconnected(data.serverId)}
								<ServerBadge
									serverId={data.serverId}
									serverType={data.serverType}
									serverName={data.serverName}
								/>
							{/if}
							{#if episodeCode}
								<Tag tone="neutral" mono={episodeCode.mono}>{episodeCode.text}</Tag>
							{/if}
							{#if isArchived && data.librarySectionTitle}
								<Tag tone="neutral">{data.librarySectionTitle}</Tag>
							{/if}
							{#if data.contentRating ?? data.series?.contentRating}
								<Tag tone="neutral">{data.contentRating ?? data.series?.contentRating}</Tag>
							{/if}
							{#if data.technical?.videoResolution}
								<Tag tone="neutral" mono>{data.technical.videoResolution.toUpperCase()}</Tag>
							{/if}
						</div>

						<h2 id={titleId} class="font-display text-2xl font-bold leading-tight text-fg-primary sm:text-3xl">
							{data.title}
						</h2>

						{#if heroSubtitle}
							<p class="text-xs font-medium text-fg-secondary sm:text-sm">{heroSubtitle}</p>
						{/if}

						{#if data.genres.length > 0 || (data.series?.genres?.length ?? 0) > 0}
							{@const displayGenres = data.genres.length > 0 ? data.genres : (data.series?.genres ?? [])}
							<div class="flex flex-wrap gap-1.5 pt-0.5">
								{#each displayGenres.slice(0, 6) as genre (genre)}
									<Tag tone="neutral">{genre}</Tag>
								{/each}
							</div>
						{/if}
					</div>
				</div>
			</div>

			<!-- Main Details Content -->
			<div class="flex flex-col gap-4 p-5 sm:p-6">
				{#if isArchived}
					<div
						role="status"
						data-testid="media-details-archived-banner"
						class="flex items-start gap-3 rounded-xl bg-elevated px-4 py-3 text-xs text-fg-secondary"
					>
						<Archive class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
						<div class="min-w-0">
							<p class="font-heading font-semibold text-fg-primary">Removed from server</p>
							<p class="mt-0.5 leading-relaxed">
								{data.serverName
									? `This item is no longer in ${data.serverName}'s library, so live metadata and artwork aren't available. Miru's recorded watch history is shown below.`
									: "This item is no longer on the media server, so live metadata and artwork aren't available. Miru's recorded watch history is shown below."}
							</p>
						</div>
					</div>
				{:else}
					<!-- Synopsis -->
					<section class="flex flex-col gap-1.5">
						<h3 class="font-heading text-xs font-semibold text-fg-muted">
							Synopsis
						</h3>
						<p class="text-xs leading-relaxed text-fg-secondary sm:text-sm">
							{data.summary || 'No synopsis available for this item.'}
						</p>
					</section>
				{/if}

				<!-- Dedicated Series Overview + Season Details Cards -->
				{#if !isArchived && (data.series || data.season)}
					<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
						{#if data.series}
							<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
								<div class="flex items-start justify-between gap-2">
									<div class="flex items-center gap-2">
										<Tv class="h-4 w-4 text-fg-secondary" />
										<h3 class="font-heading text-xs font-semibold text-fg-primary">
											Series Overview
										</h3>
									</div>
									{#if data.series.ratingKey && data.series.ratingKey !== data.ratingKey}
										<button
											type="button"
											onclick={() => {
												if (data.series?.ratingKey) {
													const sid = data.serverId?.trim();
													void mediaDetailsModal.open(
														data.series.ratingKey,
														sid ? { serverId: sid } : undefined
													);
												}
											}}
											class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-semibold text-cyan-hi hover:underline"
										>
											View Series →
										</button>
									{/if}
								</div>

								<div>
									<p class="font-heading text-sm font-bold text-fg-primary">{data.series.title}</p>
									{#if data.series.year || data.series.studio || data.series.contentRating}
										<p class="mt-0.5 text-xs text-fg-secondary">
											{[data.series.year, data.series.studio, data.series.contentRating]
												.filter(Boolean)
												.join(' · ')}
										</p>
									{/if}
								</div>

								<div class="grid grid-cols-2 gap-2">
									<div class="rounded-lg bg-surface px-3 py-2">
										<span class="block text-xs font-medium text-fg-muted">
											Seasons
										</span>
										<span class="font-mono text-base font-bold text-fg-primary tabular-nums">
											{data.series.seasonCount != null ? data.series.seasonCount : '—'}
										</span>
									</div>
									<div class="rounded-lg bg-surface px-3 py-2">
										<span class="block text-xs font-medium text-fg-muted">
											Total Episodes
										</span>
										<span class="font-mono text-base font-bold text-fg-primary tabular-nums">
											{data.series.episodeCount != null ? data.series.episodeCount : '—'}
										</span>
									</div>
								</div>

								{#if data.series.summary}
									<p class="line-clamp-4 text-xs leading-relaxed text-fg-secondary">
										{data.series.summary}
									</p>
								{/if}
							</section>
						{/if}

						{#if data.season}
							<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
								<div class="flex items-start justify-between gap-2">
									<div class="flex items-center gap-2">
										<Layers class="h-4 w-4 text-fg-secondary" />
										<h3 class="font-heading text-xs font-semibold text-fg-primary">
											Season Details
										</h3>
									</div>
									{#if data.season.currentEpisodeIndex != null && data.season.episodeCount != null}
										<Tag tone="neutral">
											Episode {data.season.currentEpisodeIndex} of {data.season.episodeCount}
										</Tag>
									{:else if data.season.currentEpisodeIndex != null}
										<Tag tone="neutral">Episode {data.season.currentEpisodeIndex}</Tag>
									{:else if data.season.episodeCount != null}
										<Tag tone="neutral">{formatCount(data.season.episodeCount, 'episode', 'episodes')}</Tag>
									{/if}
								</div>

								<div class="flex items-center justify-between gap-2">
									<div>
										<p class="font-heading text-sm font-bold text-fg-primary">{data.season.title}</p>
										<p class="mt-0.5 text-xs text-fg-secondary">
											{[
												data.season.seasonIndex != null ? `Season ${data.season.seasonIndex}` : null,
												data.season.year,
												data.season.episodeCount != null
													? formatCount(data.season.episodeCount, 'episode', 'episodes')
													: null
											]
												.filter(Boolean)
												.join(' · ')}
										</p>
									</div>
									{#if data.season.ratingKey && data.season.ratingKey !== data.ratingKey}
										<button
											type="button"
											onclick={() => {
												if (data.season?.ratingKey) {
													const sid = data.serverId?.trim();
													void mediaDetailsModal.open(
														data.season.ratingKey,
														sid ? { serverId: sid } : undefined
													);
												}
											}}
											class="inline-flex min-h-6 shrink-0 cursor-pointer items-center font-heading text-xs font-semibold text-cyan-hi hover:underline"
										>
											View Season →
										</button>
									{/if}
								</div>

								{#if seasonProgressPercent !== null}
									<div class="flex flex-col gap-1">
										<div class="flex items-center justify-between text-xs text-fg-muted">
											<span>Season position</span>
											<span class="font-mono tabular-nums">
												{data.season.currentEpisodeIndex}/{data.season.episodeCount}
											</span>
										</div>
										<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
											<div
												class="h-full rounded-full bg-cyan transition-[width] duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
												style:width={`${seasonProgressPercent}%`}
											></div>
										</div>
									</div>
								{/if}

								{#if data.season.summary}
									<p class="line-clamp-4 text-xs leading-relaxed text-fg-secondary">
										{data.season.summary}
									</p>
								{/if}
							</section>
						{/if}
					</div>
				{:else if !isArchived}
					<!-- Credits & Library strip for standalone movies / items -->
					<section class="grid grid-cols-2 gap-3 rounded-xl bg-elevated p-4 sm:grid-cols-4">
						<div>
							<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
								<Film class="h-3 w-3" /> Director
							</span>
							<p class="mt-1 text-xs font-medium text-fg-primary">
								{data.directors.length > 0 ? data.directors.join(', ') : '—'}
							</p>
						</div>
						<div>
							<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
								<Calendar class="h-3 w-3" /> Released
							</span>
							<p class="mt-1 font-mono text-xs font-medium text-fg-primary">
								{data.originallyAvailableAt || (data.year ? String(data.year) : '—')}
							</p>
						</div>
						<div>
							<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
								<FolderOpen class="h-3 w-3" /> Library
							</span>
							<p class="mt-1 text-xs font-medium text-fg-primary">
								{data.librarySectionTitle || '—'}
							</p>
						</div>
						<div>
							<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
								<Clock class="h-3 w-3" /> Added
							</span>
							<p class="mt-1 font-mono text-xs font-medium text-fg-primary">
								<Timestamp at={data.addedAtMs} />
							</p>
						</div>
					</section>
				{/if}

				<!-- Technical Specs & Miru Play Summary -->
				<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
					{#if data.technical}
						<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
							<div class="flex items-center gap-2">
								<HardDrive class="h-4 w-4 text-fg-secondary" />
								<h3 class="font-heading text-xs font-semibold text-fg-primary">
									Technical Specs
								</h3>
							</div>
							<dl class="grid grid-cols-2 gap-x-3 gap-y-2 text-xs">
								{#each technicalItems as spec (spec.label)}
									<div>
										<dt class="text-xs font-medium text-fg-muted">
											{spec.label}
										</dt>
										<dd class="mt-0.5 font-mono text-xs font-medium text-fg-primary tabular-nums">
											{spec.value}
										</dd>
									</div>
								{/each}
							</dl>
							{#if data.technical.subtitleLanguages.length > 0}
								<div class="border-t border-border pt-2.5">
									<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
										<Subtitles class="h-3 w-3" /> Subtitles
									</span>
									<div class="mt-1.5 flex flex-wrap gap-1">
										{#each data.technical.subtitleLanguages as lang, idx (`${lang}-${idx}`)}
											<Tag tone="neutral">{lang}</Tag>
										{/each}
									</div>
								</div>
							{/if}
						</section>
					{/if}

					<section
						class={data.technical
							? 'flex flex-col gap-3 rounded-xl bg-elevated p-4'
							: 'flex flex-col gap-3 rounded-xl bg-elevated p-4 md:col-span-2'}
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex items-center gap-2">
								<Play class="h-4 w-4 text-fg-secondary" />
								<h3 class="font-heading text-xs font-semibold text-fg-primary">
									Miru Play Summary
								</h3>
							</div>
							{#if data.playSummary.averageCompletionPercent != null}
								<Tag>
									{formatStatPercent(data.playSummary.averageCompletionPercent, 0)} avg completion
								</Tag>
							{/if}
						</div>

						<div class="grid grid-cols-3 gap-2">
							<div class="rounded-lg bg-surface px-2.5 py-2">
								<span class="block text-xs font-medium text-fg-muted">
									Plays
								</span>
								<span class="font-mono text-sm font-bold text-fg-primary tabular-nums">
									{data.playSummary.totalPlays}
								</span>
							</div>
							<div class="rounded-lg bg-surface px-2.5 py-2">
								<span class="flex items-center gap-1 text-xs font-medium text-fg-muted">
									<Users class="h-3 w-3" /> Users
								</span>
								<span class="font-mono text-sm font-bold text-fg-primary tabular-nums">
									{data.playSummary.uniqueUsers}
								</span>
							</div>
							<div class="rounded-lg bg-surface px-2.5 py-2">
								<span class="block text-xs font-medium text-fg-muted">
									Watch Time
								</span>
								<span class="font-mono text-sm font-bold text-fg-primary tabular-nums">
									{formatDurationSec(data.playSummary.totalWatchDurationSec)}
								</span>
							</div>
						</div>

						<div class="flex flex-wrap items-center gap-1.5 text-xs">
							<Tag tone="direct-play">{data.playSummary.directPlay} Direct Play</Tag>
							<Tag tone="direct-stream">{data.playSummary.directStream} Direct Stream</Tag>
							<Tag tone="hw-transcode">{data.playSummary.transcode} Transcode</Tag>
						</div>

						<div class="text-xs text-fg-secondary">
							{#if data.playSummary.lastWatchedAtMs}
								Last watched <Timestamp at={data.playSummary.lastWatchedAtMs} />
								{#if data.playSummary.lastWatchedUsername}
									by <span class="font-semibold text-fg-primary">{data.playSummary.lastWatchedUsername}</span>
								{/if}
							{:else}
								Not watched yet.
							{/if}
						</div>

						{#if data.seriesPlaySummary && data.seriesPlaySummary.totalPlays > 0 && data.mediaType !== 'movie' && data.mediaType !== 'show'}
							<div class="border-t border-border pt-2.5 text-xs text-fg-secondary">
								<span class="font-heading font-semibold text-fg-primary">Series Total:</span>
								{formatCount(data.seriesPlaySummary.totalPlays, 'play', 'plays')} · {formatCount(data.seriesPlaySummary.uniqueUsers, 'user', 'users')} ·
								{formatDurationSec(data.seriesPlaySummary.totalWatchDurationSec)} watched
							</div>
						{/if}
					</section>
				</div>
			</div>
		</div>

		<!-- Footer -->
		<footer class="flex shrink-0 flex-wrap items-center justify-between gap-2.5 border-t border-border bg-surface px-5 py-3.5 safe-pb">
			<div class="flex flex-wrap items-center gap-2">
				<a
					href={historyHref}
					onclick={() => mediaDetailsModal.close()}
					class={buttonVariants({ variant: 'secondary', size: 'md' })}
				>
					<History class="h-3.5 w-3.5 text-cyan-hi" aria-hidden="true" />
					Filter in History
				</a>
				{#if safeExternalUrl}
					<a
						href={safeExternalUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={buttonVariants({ variant: 'secondary', size: 'md' })}
					>
						<ExternalLink class="h-3.5 w-3.5 text-cyan-hi" aria-hidden="true" />
						{openExternalLabel}
					</a>
				{/if}
			</div>
			<Button variant="secondary" size="md" onclick={() => mediaDetailsModal.close()}>
				Close
			</Button>
		</footer>
	{/if}
	{/if}
</dialog>

<style>
	.media-details-dialog:modal {
		overscroll-behavior: contain;
	}

	.media-details-dialog::backdrop {
		background: rgb(0 0 0 / 0.6);
		backdrop-filter: blur(2px);
		overflow: hidden;
		overscroll-behavior: contain;
	}

	.media-details-dialog[open] {
		display: flex;
		flex-direction: column;
		animation: miru-sheet-up 230ms var(--ease-out-quart) backwards;
	}

	.media-details-dialog[open]::backdrop {
		animation: miru-fade-in 180ms var(--ease-out-quart) backwards;
	}

	@media (min-width: 768px) {
		.media-details-dialog[open] {
			animation: miru-dialog-in 210ms var(--ease-out-quart) backwards;
		}
	}

	:global(:root[data-motion='reduced']) .media-details-dialog[open],
	:global(:root[data-motion='reduced']) .media-details-dialog[open]::backdrop {
		animation: none;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .media-details-dialog[open],
		:global(:root:not([data-motion='full'])) .media-details-dialog[open]::backdrop {
			animation: none;
		}
	}
</style>
