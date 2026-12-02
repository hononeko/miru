<script lang="ts">
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import X from '@lucide/svelte/icons/x';
	import type { PersonalHighlightsResponse, WrappedPatternDto } from '$api/types';
	import HighlightPatternCard, {
		type HighlightPatternCardMediaRef
	} from '$components/miru/HighlightPatternCard.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn } from '$lib/utils';
	import { formatPatternEyebrow, getPatternThemeAccent } from '$lib/wrappedHighlights';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';

	type Props = {
		highlights: PersonalHighlightsResponse;
		displayedPatterns: WrappedPatternDto[];
		effectiveWindowKey: string | null;
		ondismiss: () => void;
		class?: string;
	};

	let {
		highlights,
		displayedPatterns,
		effectiveWindowKey,
		ondismiss,
		class: className = ''
	}: Props = $props();

	const isYearInReviewSeason = $derived(Boolean(highlights.isYearInReviewSeason));
	const sectionTitle = $derived(
		isYearInReviewSeason
			? 'Year in Review'
			: highlights.title?.trim() || 'Your Highlights'
	);
	const ctaHref = $derived(
		isYearInReviewSeason ? `/wrapped?year=${highlights.yearInReviewYear}` : '/profile'
	);

	function openPatternMedia(
		mediaRef: HighlightPatternCardMediaRef,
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
					'inline-flex min-h-[36px] shrink-0 items-center gap-1 rounded-lg px-2.5 py-1.5 font-heading text-xs font-semibold transition-colors duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none [-webkit-tap-highlight-color:transparent]',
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
				onclick={ondismiss}
				aria-label="Dismiss highlights"
				title="Hide for this period (restore anytime in Profile)"
				class="inline-flex h-9 w-9 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
	</div>

	<div class="grid grid-cols-1 gap-3 lg:grid-cols-3">
		{#each displayedPatterns as pattern (pattern.id)}
			<HighlightPatternCard
				eyebrow={formatPatternEyebrow(pattern.eyebrow, pattern.kind)}
				headline={pattern.headline}
				subtitle={pattern.subtitle}
				metricLabel={pattern.metricLabel}
				kind={pattern.kind}
				theme={pattern.theme}
				mediaRef={pattern.mediaRef}
				surface="card"
				onselect={openPatternMedia}
			/>
		{/each}
	</div>
</section>
