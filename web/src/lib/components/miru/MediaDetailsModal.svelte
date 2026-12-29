<script lang="ts">
	import { tick } from 'svelte';
	import Archive from '@lucide/svelte/icons/archive';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import History from '@lucide/svelte/icons/history';
	import Tv from '@lucide/svelte/icons/tv';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import MediaDetailsEmptyStates from './MediaDetailsEmptyStates.svelte';
	import MediaDetailsHero from './MediaDetailsHero.svelte';
	import MediaDetailsIssuesCard from './MediaDetailsIssuesCard.svelte';
	import MediaDetailsRecentPlays from './MediaDetailsRecentPlays.svelte';
	import MediaDetailsTechnical from './MediaDetailsTechnical.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatCount, statBarScale } from '$lib/format/numbers';
	import { formatMediaTypeLabel, isContainerMediaType, isMusicMediaType } from '$lib/mediaTypes';
	import { getProviderOpenInLabel } from '$lib/providers/core';
	import { cn, safeHttpUrl } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';

	const titleId = 'media-details-modal-title';
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let dialogEl: HTMLDivElement | null = $state(null);
	let modalBodyEl: HTMLDivElement | undefined = $state();
	let recentPlayTransitionCount = $state(0);
	let bodyScrolled = $state(false);
	let statusAnnouncement = $state('');
	let lastResetItemKey: string | null = null;
	let stopRecentPlayScrollFollow: (() => void) | null = null;

	function scrollExpandedRowIntoView(rowEl: HTMLElement | null): void {
		const body = modalBodyEl;
		if (!body || !rowEl) return;
		const bodyRect = body.getBoundingClientRect();
		const rowRect = rowEl.getBoundingClientRect();
		const bottomOverflow = rowRect.bottom - (bodyRect.bottom - 16);
		if (bottomOverflow > 0) {
			const maxScrollDelta = Math.max(0, rowRect.top - (bodyRect.top + 12));
			const delta = Math.min(bottomOverflow, maxScrollDelta);
			if (delta > 0.5) {
				body.scrollTop += delta;
			}
		}
	}

	function startRecentPlayScrollFollow(panelEl: HTMLElement): void {
		stopRecentPlayScrollFollow?.();
		stopRecentPlayScrollFollow = null;
		const body = modalBodyEl;
		const rowEl = panelEl.closest('li');
		if (!body || !rowEl || typeof requestAnimationFrame !== 'function') return;

		let rafId: number | null = null;
		let stopped = false;

		const stop = () => {
			if (stopped) return;
			stopped = true;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			body.removeEventListener('wheel', stop);
			body.removeEventListener('touchstart', stop);
			if (stopRecentPlayScrollFollow === stop) {
				stopRecentPlayScrollFollow = null;
			}
		};

		const step = () => {
			if (stopped) return;
			scrollExpandedRowIntoView(rowEl);
			rafId = requestAnimationFrame(step);
		};

		body.addEventListener('wheel', stop, { passive: true });
		body.addEventListener('touchstart', stop, { passive: true });
		stopRecentPlayScrollFollow = stop;
		rafId = requestAnimationFrame(step);
	}

	function onRecentPlayIntroStart(event: Event) {
		recentPlayTransitionCount += 1;
		const panelEl = event.currentTarget;
		if (panelEl instanceof HTMLElement) {
			startRecentPlayScrollFollow(panelEl);
		}
	}

	function onRecentPlayIntroEnd(event: Event) {
		recentPlayTransitionCount = Math.max(0, recentPlayTransitionCount - 1);
		stopRecentPlayScrollFollow?.();
		const panelEl = event.currentTarget;
		if (panelEl instanceof HTMLElement) {
			scrollExpandedRowIntoView(panelEl.closest('li'));
		}
	}

	function onRecentPlayOutroStart() {
		recentPlayTransitionCount += 1;
	}

	function onRecentPlayOutroEnd() {
		recentPlayTransitionCount = Math.max(0, recentPlayTransitionCount - 1);
	}

	const data = $derived(mediaDetailsModal.data);
	const itemKey = $derived(data ? `${data.serverId ?? ''}:${data.ratingKey}` : '');
	const normalizedMediaType = $derived(data?.mediaType?.trim().toLowerCase() ?? '');
	const isMusicMedia = $derived(isMusicMediaType(data?.mediaType));
	const isContainerMedia = $derived(isContainerMediaType(data?.mediaType));
	const isArchived = $derived(Boolean(data?.removedFromServer));
	const isErrorOnly = $derived(Boolean(mediaDetailsModal.error && !data));
	const isColdLoading = $derived(Boolean(mediaDetailsModal.loading && !data));

	$effect(() => {
		if (!mediaDetailsModal.isOpen) {
			lastResetItemKey = null;
			recentPlayTransitionCount = 0;
			bodyScrolled = false;
			statusAnnouncement = '';
			stopRecentPlayScrollFollow?.();
			return;
		}
		if (!itemKey || itemKey === lastResetItemKey) return;
		const hadPreviousItem = lastResetItemKey !== null;
		lastResetItemKey = itemKey;
		recentPlayTransitionCount = 0;
		bodyScrolled = false;
		stopRecentPlayScrollFollow?.();
		if (modalBodyEl) {
			modalBodyEl.scrollTop = 0;
		}
		if (data) {
			statusAnnouncement = `${data.title}, ${formatMediaTypeLabel(data.mediaType)}`;
			if (hadPreviousItem) {
				void tick().then(() => {
					dialogEl?.focus({ preventScroll: true });
				});
			}
		}
	});

	$effect(() => {
		if (!mediaDetailsModal.isOpen) return;
		if (mediaDetailsModal.refreshing) {
			statusAnnouncement = 'Loading media details…';
		} else if (isErrorOnly) {
			statusAnnouncement = 'Unable to load media details.';
			void tick().then(() => {
				dialogEl?.focus({ preventScroll: true });
			});
		}
	});

	function handleDialogOpenChange(next: boolean) {
		if (!next && mediaDetailsModal.isOpen) {
			mediaDetailsModal.close();
		}
	}

	function openRelatedItem(ratingKey: string) {
		const sid = data?.serverId?.trim();
		void mediaDetailsModal.open(ratingKey, sid ? { serverId: sid } : undefined);
	}

	const seasonProgressPercent = $derived.by(() => {
		const cur = data?.season?.currentEpisodeIndex;
		const total = data?.season?.episodeCount;
		if (cur == null || total == null || total <= 0) return null;
		if (cur <= 0) return 0;
		return Math.min(100, (cur / total) * 100);
	});

	const seasonSubtitle = $derived.by(() => {
		const season = data?.season;
		if (!season) return '';
		const seasonNumberLabel = season.seasonIndex != null ? `Season ${season.seasonIndex}` : null;
		const duplicatesTitle =
			seasonNumberLabel !== null &&
			season.title.trim().toLowerCase() === seasonNumberLabel.toLowerCase();
		const episodeCountLabel =
			season.episodeCount != null && seasonProgressPercent === null
				? formatCount(season.episodeCount, 'episode', 'episodes')
				: null;
		return [duplicatesTitle ? null : seasonNumberLabel, season.year, episodeCountLabel]
			.filter(Boolean)
			.join(' · ');
	});

	const historyHref = $derived.by(() => {
		if (!data) return '/history';
		const params = new URLSearchParams();
		const queryText = isMusicMedia
			? data.title
			: (data.series?.title ?? data.grandparentTitle ?? data.title);
		params.set('q', queryText);
		const sid = data.serverId?.trim();
		if (sid && (serversStore.servers.length > 1 || serversStore.isDisconnected(sid))) {
			params.set('serverId', sid);
		}
		return `/history?${params.toString()}`;
	});

	const safeExternalUrl = $derived(isArchived ? null : safeHttpUrl(data?.externalUrl));
	const safeSeerrUrl = $derived(safeHttpUrl(data?.seerr?.seerrUrl));
	const openExternalLabel = $derived(getProviderOpenInLabel(data?.serverType));
	const isSeriesHistoryQuery = $derived(
		Boolean(
			data &&
				!isMusicMedia &&
				normalizedMediaType !== 'show' &&
				(data.series?.title || data.grandparentTitle)
		)
	);
	const hasAnyRecordedPlays = $derived(
		Boolean(
			data && (data.playSummary.totalPlays > 0 || (data.seriesPlaySummary?.totalPlays ?? 0) > 0)
		)
	);
	const historyLinkLabel = $derived(
		isSeriesHistoryQuery ? 'Filter series in History' : 'Filter in History'
	);
</script>

<Sheet
	bare
	open={mediaDetailsModal.isOpen}
	onOpenChange={handleDialogOpenChange}
	draggable
	onSwipeDismiss={() => mediaDetailsModal.close()}
	bind:contentRef={dialogEl}
	tabindex={-1}
	ariaLabelledby={titleId}
	onOpenAutoFocus={(e) => {
		e.preventDefault();
		dialogEl?.focus({ preventScroll: true });
	}}
	onCloseAutoFocus={(e) => {
		e.preventDefault();
	}}
	contentClass={cn(
		'media-details-dialog pointer-events-auto fixed inset-x-0 bottom-0 top-auto z-50 m-0 flex max-h-[90dvh] w-full max-w-none flex-col overflow-hidden overscroll-contain rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:w-[calc(100%-2rem)] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-dialog-in md:data-[state=closed]:animate-fade-out',
		isErrorOnly ? 'md:max-w-lg' : 'md:max-w-3xl',
		isColdLoading && 'h-[90dvh] md:h-fit md:min-h-[28rem]'
	)}
>
	<div
		use:smoothResize={{ duration: 240, enabled: !isMobile.current && recentPlayTransitionCount === 0 }}
		class="relative flex min-h-0 flex-auto flex-col overflow-hidden"
	>
		<div class="sr-only" role="status" aria-live="polite" aria-atomic="true">
			{statusAnnouncement}
		</div>

		{#if isColdLoading}
			<MediaDetailsEmptyStates mode="loading" {titleId} />
		{:else if isErrorOnly}
			<MediaDetailsEmptyStates mode="error" {titleId} />
		{:else if data}
			<div
				data-testid="media-details-top-bar"
				class={cn(
					'pointer-events-none absolute inset-x-0 top-0 z-20 flex flex-col transition-[background-color,border-color] duration-150 motion-reduce:transition-none',
					(bodyScrolled || mediaDetailsModal.refreshing) &&
						'pointer-events-auto border-b border-border bg-surface/95 backdrop-blur-md'
				)}
			>
				{#if mediaDetailsModal.refreshing}
					<div
						class="pointer-events-none h-0.5 w-full overflow-hidden bg-subtle/60"
						aria-hidden="true"
					>
						<div class="h-full w-2/5 rounded-full bg-primary animate-indeterminate motion-reduce:hidden"></div>
					</div>
				{/if}
				<div
					data-sheet-drag-handle
					class="pointer-events-auto flex cursor-grab touch-none justify-center pt-2 pb-1 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-input-border"></div>
				</div>
				{#if mediaDetailsModal.canGoBack || bodyScrolled || mediaDetailsModal.refreshing}
					<div class="flex items-center justify-between gap-2 px-2.5 pb-1.5 md:pt-2.5 md:pb-2">
						<div class="flex min-w-0 items-center gap-2">
							{#if mediaDetailsModal.canGoBack}
								<button
									type="button"
									data-testid="media-details-back"
									onclick={() => void mediaDetailsModal.back()}
									title={mediaDetailsModal.previousItem ? `Back to ${mediaDetailsModal.previousItem.title}` : 'Back'}
									class="pointer-events-auto inline-flex h-10 shrink-0 cursor-pointer items-center gap-1 rounded-md border border-border/80 bg-surface/90 px-2.5 font-heading text-xs font-semibold text-fg-primary backdrop-blur-sm transition-colors hover:bg-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-8"
								>
									<ArrowLeft class="h-3.5 w-3.5" aria-hidden="true" />
									<span>Back</span>
									{#if mediaDetailsModal.previousItem}
										<span class="sr-only"> to {mediaDetailsModal.previousItem.title}</span>
									{/if}
								</button>
							{/if}
							{#if bodyScrolled}
								<span
									data-testid="media-details-sticky-title"
									class="truncate font-heading text-sm font-semibold text-fg-primary"
								>
									{data.title}
								</span>
							{/if}
						</div>
						{#if mediaDetailsModal.refreshing}
							<div class="flex shrink-0 items-center gap-2">
								<span
									role="status"
									data-testid="media-details-refreshing-badge"
									class="pointer-events-auto inline-flex items-center rounded-md border border-border-strong bg-surface px-2 py-1 font-heading text-xs font-semibold text-fg-primary"
								>
									Loading…
								</span>
							</div>
						{/if}
					</div>
				{/if}
			</div>

			<!-- Scrollable body: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
			auto-height dialog and collapses the modal -->
			<div
				bind:this={modalBodyEl}
				data-modal-body
				aria-busy={mediaDetailsModal.refreshing || undefined}
				inert={mediaDetailsModal.refreshing || undefined}
				onscroll={(e) => {
					bodyScrolled = (e.currentTarget as HTMLDivElement).scrollTop > 48;
				}}
				class="media-details-body min-h-0 flex-auto overflow-y-auto overscroll-contain"
			>
				<MediaDetailsHero
					{data}
					{itemKey}
					{titleId}
					{isArchived}
					{isMusicMedia}
					{normalizedMediaType}
					canGoBack={mediaDetailsModal.canGoBack}
					onNavigateToUser={() => mediaDetailsModal.close({ restoreFocus: false })}
				/>

				<div class="flex flex-col gap-4 p-4 sm:gap-5 sm:p-6">
					<MediaDetailsIssuesCard
						reportedIssues={data.reportedIssues}
						onNavigateToIssue={() => mediaDetailsModal.close({ restoreFocus: false })}
					/>

					{#if isArchived}
						<div
							role="status"
							data-testid="media-details-archived-banner"
							class="flex items-start gap-3 rounded-xl border border-border bg-elevated px-4 py-3 text-xs text-fg-secondary"
						>
							<Archive class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
							<div class="min-w-0 max-w-[68ch]">
								<p class="font-heading font-semibold text-fg-primary">Removed from server</p>
								<p class="mt-0.5 leading-relaxed">
									{data.serverName
										? `This item is no longer in ${data.serverName}'s library, so live metadata and artwork aren't available. Miru's recorded ${isMusicMedia ? 'playback' : 'watch'} history is shown below.`
										: `This item is no longer on the media server, so live metadata and artwork aren't available. Miru's recorded ${isMusicMedia ? 'playback' : 'watch'} history is shown below.`}
								</p>
							</div>
						</div>
					{:else if data.summary || !isMusicMedia}
						<section class="flex flex-col gap-1.5">
							<h3 class="font-heading text-sm font-semibold text-fg-primary">
								Synopsis
							</h3>
							<p
								class={cn(
									'max-w-[68ch] text-sm leading-relaxed text-pretty',
									data.summary ? 'text-fg-secondary' : 'text-fg-muted italic'
								)}
							>
								{data.summary || 'No synopsis available for this item.'}
							</p>
						</section>
					{/if}

					{#if !isArchived && (data.series || data.season)}
						<section
							data-testid="media-details-series-context"
							aria-label="Series and season context"
							class="flex flex-col gap-2.5 rounded-xl bg-elevated px-4 py-3"
						>
							<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
								<div class="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-xs">
									<Tv class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
									{#if data.series}
										<span class="font-heading text-sm font-semibold wrap-anywhere text-fg-primary">
											{data.series.title}
										</span>
										{#if data.series.seasonCount != null || data.series.episodeCount != null}
											<span class="font-mono text-fg-muted tabular-nums">
												{[
													data.series.seasonCount != null
														? formatCount(data.series.seasonCount, 'season', 'seasons')
														: null,
													data.series.episodeCount != null
														? formatCount(data.series.episodeCount, 'episode', 'episodes')
														: null
												]
													.filter(Boolean)
													.join(' · ')}
											</span>
										{/if}
									{/if}
									{#if data.series && data.season}
										<span class="text-fg-muted" aria-hidden="true">·</span>
									{/if}
									{#if data.season}
										<span class="font-heading font-semibold wrap-anywhere text-fg-primary">
											{data.season.title}
										</span>
										{#if seasonSubtitle}
											<span class="text-fg-muted">{seasonSubtitle}</span>
										{/if}
										{#if data.season.currentEpisodeIndex != null && data.season.episodeCount != null}
											<span class="text-fg-secondary">
												Episode <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.currentEpisodeIndex}</span> of <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.episodeCount}</span> in season
											</span>
										{:else if data.season.currentEpisodeIndex != null}
											<span class="text-fg-secondary">
												Episode <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.currentEpisodeIndex}</span>
											</span>
										{/if}
									{/if}
								</div>

								<div class="flex shrink-0 flex-wrap items-center gap-3">
									{#if data.series?.ratingKey && data.series.ratingKey !== data.ratingKey}
										<button
											type="button"
											onclick={() => data.series?.ratingKey && openRelatedItem(data.series.ratingKey)}
											class="inline-flex min-h-9 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
										>
											View Series
											<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
										</button>
									{/if}
									{#if data.season?.ratingKey && data.season.ratingKey !== data.ratingKey}
										<button
											type="button"
											onclick={() => data.season?.ratingKey && openRelatedItem(data.season.ratingKey)}
											class="inline-flex min-h-9 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
										>
											View Season
											<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
										</button>
									{/if}
								</div>
							</div>

							{#if seasonProgressPercent !== null}
								<div aria-hidden="true" class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
									<div
										class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
										style:transform={statBarScale(seasonProgressPercent)}
									></div>
								</div>
							{/if}
						</section>
					{/if}

					<MediaDetailsTechnical
						{data}
						{itemKey}
						{isArchived}
						{isMusicMedia}
						{normalizedMediaType}
					/>

					<MediaDetailsRecentPlays
						{data}
						{itemKey}
						{isContainerMedia}
						onOpenChild={openRelatedItem}
						onNavigateToUser={() => mediaDetailsModal.close({ restoreFocus: false })}
						onIntroStart={onRecentPlayIntroStart}
						onIntroEnd={onRecentPlayIntroEnd}
						onOutroStart={onRecentPlayOutroStart}
						onOutroEnd={onRecentPlayOutroEnd}
					/>
				</div>
			</div>

			<footer
				inert={mediaDetailsModal.refreshing || undefined}
				class="flex shrink-0 flex-wrap items-center gap-2 border-t border-border bg-surface px-4 py-3 safe-pb sm:px-5 sm:py-3.5"
			>
				{#if safeExternalUrl}
					<a
						href={safeExternalUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={cn(
							buttonVariants({ variant: 'secondary', size: 'sm' }),
							'h-11 px-3 sm:h-9 sm:px-3.5'
						)}
					>
						<ExternalLink class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
						{openExternalLabel}<span class="sr-only"> (opens in a new tab)</span>
					</a>
				{/if}
				{#if hasAnyRecordedPlays}
					<a
						href={historyHref}
						data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
						onclick={() => mediaDetailsModal.close({ restoreFocus: false })}
						class={cn(
							buttonVariants({ variant: safeExternalUrl ? 'outline' : 'secondary', size: 'sm' }),
							'h-11 px-3 sm:h-9 sm:px-3.5'
						)}
					>
						<History class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
						{historyLinkLabel}
					</a>
				{/if}
				{#if safeSeerrUrl}
					<a
						href={safeSeerrUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={cn(
							buttonVariants({ variant: 'ghost', size: 'sm' }),
							'h-11 px-3 sm:h-9 sm:px-3.5'
						)}
					>
						<ExternalLink class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
						Open in Seerr<span class="sr-only"> (opens in a new tab)</span>
					</a>
				{/if}
				<Button
					variant="ghost"
					size="sm"
					class="ml-auto h-11 px-3 sm:h-9 sm:px-3.5"
					onclick={() => mediaDetailsModal.close()}
				>
					Close
				</Button>
			</footer>
		{/if}
	</div>
</Sheet>

<style>
	.media-details-body {
		scrollbar-width: thin;
		scrollbar-color: var(--ring-muted) transparent;
	}
</style>
