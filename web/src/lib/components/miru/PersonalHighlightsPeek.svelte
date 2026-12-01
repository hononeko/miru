<script lang="ts">
	import { untrack } from 'svelte';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import X from '@lucide/svelte/icons/x';
	import { api, unwrap } from '$api/client';
	import type { PersonalHighlightsResponse, WrappedPatternDto } from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { cn } from '$lib/utils';
	import {
		buildPersonalHighlightsCacheKey,
		formatPatternEyebrow,
		getPatternThemeAccent,
		readDismissedHighlightsWindowKey,
		resolveEffectiveTimeZone,
		resolvePatternPosterSrc,
		resolvePersonalHighlightsScopeKey,
		writeDismissedHighlightsWindowKey
	} from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';

	type Props = {
		selectedServerId?: string | null;
		class?: string;
	};

	let { selectedServerId = null, class: className = '' }: Props = $props();

	const startHighlightsRequest = latestRequest();

	function readInitialHighlights(): PersonalHighlightsResponse | null {
		const scopeKey = resolvePersonalHighlightsScopeKey(authStore);
		if (!scopeKey) return null;
		const tz = resolveEffectiveTimeZone(preferencesStore.prefs.timeZone);
		return readRouteCache<PersonalHighlightsResponse>(
			buildPersonalHighlightsCacheKey(scopeKey, tz)
		);
	}

	let highlights = $state<PersonalHighlightsResponse | null>(readInitialHighlights());
	let dismissedWindowKey = $state<string | null>(readDismissedHighlightsWindowKey());

	async function loadPersonalHighlights(cacheKey: string, tz: string | null) {
		const isLatest = startHighlightsRequest();
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/highlights/current', {
					params: {
						query: {
							...(tz ? { tz } : {})
						}
					}
				})
			);
			if (isLatest()) {
				writeRouteCache(cacheKey, res);
				highlights = res;
			}
		} catch {
			// Quiet on Live Activity: never render an error banner.
			if (isLatest()) {
				highlights = null;
			}
		}
	}

	$effect(() => {
		if (authStore.loading) return;
		const scopeKey = resolvePersonalHighlightsScopeKey(authStore);
		if (!scopeKey || selectedServerId !== null) {
			if (!scopeKey) highlights = null;
			return;
		}
		const tz = resolveEffectiveTimeZone(preferencesStore.prefs.timeZone);
		const cacheKey = buildPersonalHighlightsCacheKey(scopeKey, tz);
		const cached = readRouteCache<PersonalHighlightsResponse>(cacheKey);
		if (cached) {
			highlights = cached;
			return;
		}
		untrack(() => {
			void loadPersonalHighlights(cacheKey, tz);
		});
	});

	const displayedPatterns = $derived((highlights?.patterns ?? []).slice(0, 3));
	const effectiveWindowKey = $derived(
		highlights ? highlights.windowKey?.trim() || highlights.window : null
	);
	const isDismissed = $derived(
		effectiveWindowKey !== null && dismissedWindowKey === effectiveWindowKey
	);
	const isVisible = $derived(
		selectedServerId === null &&
			resolvePersonalHighlightsScopeKey(authStore) !== null &&
			highlights !== null &&
			displayedPatterns.length > 0 &&
			!isDismissed
	);

	const isYearInReviewSeason = $derived(Boolean(highlights?.isYearInReviewSeason));
	const sectionTitle = $derived(
		isYearInReviewSeason
			? 'Year in Review'
			: highlights?.title?.trim() || 'Your Highlights'
	);
	const ctaHref = $derived(
		isYearInReviewSeason && highlights
			? `/wrapped?year=${highlights.yearInReviewYear}`
			: '/profile'
	);

	function handleDismiss() {
		if (!effectiveWindowKey) return;
		dismissedWindowKey = effectiveWindowKey;
		writeDismissedHighlightsWindowKey(effectiveWindowKey);
	}

	function openPatternMedia(
		mediaRef: NonNullable<WrappedPatternDto['mediaRef']>,
		anchorEl?: HTMLElement | null
	) {
		const sid = mediaRef.serverId?.trim() || null;
		void mediaDetailsModal.open(mediaRef.ratingKey, {
			...(mediaRef.mediaType === 'show' ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: mediaRef.mediaAvailable,
			title: mediaRef.title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}
</script>

{#if isVisible && highlights}
	<section
		aria-labelledby="dashboard-highlights-heading"
		data-testid="personal-highlights-peek"
		data-highlights-window={highlights.window}
		data-window-key={effectiveWindowKey}
		class={cn('flex flex-col gap-3', className)}
	>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex min-w-0 items-center gap-2">
				{#if isYearInReviewSeason}
					<Sparkles class="h-4 w-4 shrink-0 text-primary-text" aria-hidden="true" />
				{:else if highlights.theme}
					<WrappedPatternIcon
						theme={highlights.theme}
						class={cn('h-4 w-4 shrink-0', getPatternThemeAccent(highlights.theme).metricClass)}
					/>
				{/if}
				<h2
					id="dashboard-highlights-heading"
					class="flex flex-wrap items-center gap-2 font-heading text-base font-semibold text-fg-primary"
				>
					<span>{sectionTitle}</span>
					{#if isYearInReviewSeason}
						<Tag tone="primary" mono>{highlights.yearInReviewYear}</Tag>
					{/if}
				</h2>
			</div>

			<div class="flex shrink-0 items-center gap-1.5">
				<a
					href={ctaHref}
					class={cn(
						'inline-flex min-h-7 shrink-0 items-center gap-1 rounded-lg px-2 py-1 font-heading text-xs font-semibold transition-colors duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none [-webkit-tap-highlight-color:transparent]',
						isYearInReviewSeason
							? 'text-primary-text hover:bg-primary-soft'
							: 'text-fg-secondary hover:bg-elevated hover:text-fg-primary'
					)}
				>
					<span>{isYearInReviewSeason ? 'Open Year in Review' : 'View in Profile'}</span>
					<span aria-hidden="true">→</span>
				</a>
				<button
					type="button"
					onclick={handleDismiss}
					aria-label="Dismiss highlights"
					class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors duration-150 hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		</div>

		<div class="grid grid-cols-1 gap-3 lg:grid-cols-3">
			{#each displayedPatterns as pattern (pattern.id)}
				{@const accent = getPatternThemeAccent(pattern.theme)}
				{@const eyebrow = formatPatternEyebrow(pattern.eyebrow, pattern.kind)}
				{@const posterSrc = resolvePatternPosterSrc(pattern.mediaRef)}
				{#if pattern.mediaRef}
					<button
						type="button"
						data-pattern-theme={pattern.theme ?? 'neutral'}
						onclick={(e) => openPatternMedia(pattern.mediaRef!, e.currentTarget)}
						class={cn(
							'group flex min-w-0 w-full cursor-pointer items-start gap-3 rounded-xl border bg-elevated p-3.5 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							accent.borderClass
						)}
					>
						{#if posterSrc}
							<ProxiedImage
								src={posterSrc}
								serverId={pattern.mediaRef.serverId}
								alt=""
								fallbackLabel={pattern.mediaRef.title}
								class="h-[54px] w-9 shrink-0 rounded-md overflow-hidden"
							/>
						{:else}
							<span
								class={cn(
									'flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border border-border/60 bg-surface',
									pattern.theme ? accent.iconWrapClass : 'text-fg-secondary'
								)}
							>
								<WrappedPatternIcon kind={pattern.kind} theme={pattern.theme} class="h-4 w-4" />
							</span>
						{/if}
						<div class="flex min-w-0 flex-1 flex-col gap-1">
							<div class="flex items-center justify-between gap-2">
								<span class="truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
									{eyebrow}
								</span>
								<ChevronRight
									aria-hidden="true"
									class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
								/>
							</div>
							<p class="font-heading text-sm font-semibold leading-snug text-fg-primary group-hover:text-cyan-hi">
								{pattern.headline}
							</p>
							<p class="text-xs leading-relaxed text-fg-secondary">
								{pattern.subtitle}
							</p>
							<span class={cn('mt-0.5 font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
								{pattern.metricLabel}
							</span>
						</div>
					</button>
				{:else}
					<div
						data-pattern-theme={pattern.theme ?? 'neutral'}
						class={cn(
							'flex min-w-0 items-start gap-3 rounded-xl border bg-elevated p-3.5',
							accent.borderClass
						)}
					>
						<span
							class={cn(
								'flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border border-border/60 bg-surface',
								pattern.theme ? accent.iconWrapClass : 'text-fg-secondary'
							)}
						>
							<WrappedPatternIcon kind={pattern.kind} theme={pattern.theme} class="h-4 w-4" />
						</span>
						<div class="flex min-w-0 flex-1 flex-col gap-1">
							<span class="truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
								{eyebrow}
							</span>
							<p class="font-heading text-sm font-semibold leading-snug text-fg-primary">
								{pattern.headline}
							</p>
							<p class="text-xs leading-relaxed text-fg-secondary">
								{pattern.subtitle}
							</p>
							<span class={cn('mt-0.5 font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
								{pattern.metricLabel}
							</span>
						</div>
					</div>
				{/if}
			{/each}
		</div>
	</section>
{/if}
