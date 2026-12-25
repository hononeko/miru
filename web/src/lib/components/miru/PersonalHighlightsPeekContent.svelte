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

	const sectionTitle = $derived(highlights.title?.trim() || 'Highlights & Patterns');
	const gridClass = $derived(
		displayedPatterns.length >= 3
			? 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3'
			: displayedPatterns.length === 2
				? 'grid-cols-1 sm:grid-cols-2'
				: 'grid-cols-1'
	);

	function resolveCardEyebrow(pattern: WrappedPatternDto): string {
		const formatted = formatPatternEyebrow(pattern.eyebrow, pattern.kind);
		return formatted.trim().toLowerCase() === sectionTitle.trim().toLowerCase() ? '' : formatted;
	}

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
	<div class="flex items-center justify-between gap-2">
		<div class="flex min-w-0 items-center gap-1.5 sm:gap-2">
			{#if highlights.theme}
				<WrappedPatternIcon
					theme={highlights.theme}
					class={cn('h-3.5 w-3.5 shrink-0', getPatternThemeAccent(highlights.theme).metricClass)}
				/>
			{:else}
				<Sparkles class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
			{/if}
			<h2
				id="dashboard-highlights-heading"
				class="min-w-0 truncate font-heading text-xs font-semibold text-fg-muted"
			>
				{sectionTitle}
			</h2>
			<Tag tone="neutral" class="shrink-0">Personal</Tag>
		</div>

		<div class="ml-auto flex shrink-0 items-center gap-1 sm:gap-1.5">
			<a
				href="/profile"
				class="inline-flex min-h-11 shrink-0 items-center gap-1 rounded-lg px-2 py-1.5 font-sans text-xs font-medium text-fg-muted transition-colors duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-8 [-webkit-tap-highlight-color:transparent]"
			>
				<span><span class="sr-only sm:not-sr-only">View in{' '}</span>Profile</span>
				<span aria-hidden="true">→</span>
			</a>
			<button
				type="button"
				onclick={ondismiss}
				aria-label="Dismiss highlights"
				title="Hide for this period (restore anytime in Profile)"
				class="-mr-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:-mr-1 sm:h-8 sm:w-8 [-webkit-tap-highlight-color:transparent]"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
	</div>

	<div class={cn('grid gap-2.5', gridClass)}>
		{#each displayedPatterns as pattern (pattern.id)}
			<HighlightPatternCard
				eyebrow={resolveCardEyebrow(pattern)}
				headline={pattern.headline}
				subtitle={pattern.subtitle}
				metricLabel={pattern.metricLabel}
				kind={pattern.kind}
				theme={pattern.theme}
				mediaRef={pattern.mediaRef}
				surface="muted"
				compact
				truncateSubtitle={false}
				onselect={openPatternMedia}
			/>
		{/each}
	</div>
</section>
