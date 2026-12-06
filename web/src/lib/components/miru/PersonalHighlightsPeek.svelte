<script lang="ts" module>
	let cachedContentComponent:
		| typeof import('./PersonalHighlightsPeekContent.svelte').default
		| null = null;
</script>

<script lang="ts">
	import { api, unwrap } from '$api/client';
	import type { PersonalHighlightsResponse } from '$api/types';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import {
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
	let ContentComponent = $state.raw(cachedContentComponent);

	const highlightsScopeKey = $derived(resolvePersonalHighlightsScopeKey(authStore));
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	let lastScopeKey: string | null | undefined = undefined;
	$effect(() => {
		const scopeKey = highlightsScopeKey;
		if (lastScopeKey !== undefined && scopeKey !== lastScopeKey) {
			dismissedWindowKey = readDismissedHighlightsWindowKey();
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

	$effect(() => {
		if (isVisible && !ContentComponent) {
			void import('./PersonalHighlightsPeekContent.svelte').then((mod) => {
				cachedContentComponent = mod.default;
				ContentComponent = mod.default;
			});
		}
	});

	function handleDismiss() {
		if (!effectiveWindowKey) return;
		dismissedWindowKey = effectiveWindowKey;
		writeDismissedHighlightsWindowKey(effectiveWindowKey);
	}
</script>

{#if isVisible && highlights && ContentComponent}
	<ContentComponent
		{highlights}
		{displayedPatterns}
		{effectiveWindowKey}
		ondismiss={handleDismiss}
		class={className}
	/>
{/if}
