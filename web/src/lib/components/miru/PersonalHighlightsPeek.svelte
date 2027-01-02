<script lang="ts" module>
	const loadContentComponent = () => import('./PersonalHighlightsPeekContent.svelte');
</script>

<script lang="ts">
	import X from '@lucide/svelte/icons/x';
	import { api, unwrap } from '$api/client';
	import type { PersonalHighlightsResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import {
		clearDismissedHighlightsWindowKey,
		readDismissedHighlightsWindowKey,
		resolveEffectiveTimeZone,
		resolvePersonalHighlightsScopeKey,
		writeDismissedHighlightsWindowKey
	} from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';

	type Props = {
		selectedServerId?: string | null;
		class?: string;
	};

	let { selectedServerId = null, class: className = '' }: Props = $props();

	let dismissedWindowKey = $state<string | null>(readDismissedHighlightsWindowKey());
	let dismissedJustNow = $state(false);
	const contentLoader = createLazyComponent(loadContentComponent);

	const highlightsScopeKey = $derived(resolvePersonalHighlightsScopeKey(authStore));
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	let lastScopeKey: string | null | undefined = undefined;
	$effect(() => {
		const scopeKey = highlightsScopeKey;
		if (lastScopeKey !== undefined && scopeKey !== lastScopeKey) {
			dismissedWindowKey = readDismissedHighlightsWindowKey();
			dismissedJustNow = false;
		}
		lastScopeKey = scopeKey;
	});

	const highlightsQuery = createMiruQuery<PersonalHighlightsResponse>(() => {
		const scopeKey = highlightsScopeKey;
		const tz = effectiveTimeZone;
		return {
			key: scopeKey ? queryKeys.personalHighlights(scopeKey, tz) : null,
			enabled:
				!authStore.loading &&
				!preferencesStore.awaitingInitialLoad &&
				scopeKey !== null &&
				selectedServerId === null &&
				preferencesStore.prefs.showDashboardHighlights,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			clearOnError: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/highlights/current', {
						params: {
							query: {
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const highlights = $derived(highlightsQuery.data);
	const displayedPatterns = $derived((highlights?.patterns ?? []).slice(0, 3));
	const effectiveWindowKey = $derived(
		highlights ? highlights.windowKey?.trim() || highlights.window : null
	);
	const isDismissed = $derived(
		effectiveWindowKey !== null && dismissedWindowKey === effectiveWindowKey
	);
	const isVisible = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			selectedServerId === null &&
			highlightsScopeKey !== null &&
			highlights !== null &&
			displayedPatterns.length > 0 &&
			!isDismissed
	);
	const showUndoStrip = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			selectedServerId === null &&
			highlightsScopeKey !== null &&
			highlights !== null &&
			isDismissed &&
			dismissedJustNow
	);
	const sectionTitle = $derived(highlights?.title?.trim() || 'Highlights & Patterns');

	$effect(() => {
		if (isVisible) {
			void contentLoader.load();
		}
	});

	function handleDismiss() {
		if (!effectiveWindowKey) return;
		dismissedWindowKey = effectiveWindowKey;
		dismissedJustNow = true;
		writeDismissedHighlightsWindowKey(effectiveWindowKey);
	}

	function handleUndoDismiss() {
		dismissedWindowKey = null;
		dismissedJustNow = false;
		clearDismissedHighlightsWindowKey();
	}
</script>

{#if isVisible && highlights && contentLoader.Component}
	{@const Content = contentLoader.Component}
	<Content
		{highlights}
		{displayedPatterns}
		{effectiveWindowKey}
		ondismiss={handleDismiss}
		class={className}
	/>
{:else if isVisible && contentLoader.error}
	<div class={className}>
		<LazyLoadFallback
			variant="inline"
			label={sectionTitle}
			error={contentLoader.error}
			onretry={() => void contentLoader.retry()}
		/>
	</div>
{:else if showUndoStrip}
	<div class={className}>
		<div
			role="status"
			data-testid="personal-highlights-undo"
			class="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-border bg-surface/70 px-3.5 py-2.5 text-xs"
		>
			<p class="text-pretty text-fg-secondary">
				<span class="font-heading font-semibold text-fg-primary">{sectionTitle}</span> hidden for this
				period. Restore anytime in
				<a href="/profile" class="font-heading font-semibold text-accent-hi hover:underline">Profile</a>.
			</p>
			<div class="flex shrink-0 items-center gap-1.5">
				<Button variant="outline" size="sm" onclick={handleUndoDismiss} class="min-h-11 sm:min-h-8">
					Undo
				</Button>
				<button
					type="button"
					onclick={() => (dismissedJustNow = false)}
					aria-label="Close undo notice"
					class="-mr-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-mr-1 sm:h-8 sm:w-8"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		</div>
	</div>
{/if}
