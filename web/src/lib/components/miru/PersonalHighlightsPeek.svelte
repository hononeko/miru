<script lang="ts" module>
	let cachedContentComponent:
		| typeof import('./PersonalHighlightsPeekContent.svelte').default
		| null = null;
</script>

<script lang="ts">
	import { untrack } from 'svelte';
	import { api, unwrap } from '$api/client';
	import type { PersonalHighlightsResponse } from '$api/types';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import {
		buildPersonalHighlightsCacheKey,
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
	let ContentComponent = $state.raw(cachedContentComponent);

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
		if (!scopeKey || selectedServerId !== null || !preferencesStore.prefs.showDashboardHighlights) {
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
		preferencesStore.prefs.showDashboardHighlights &&
			selectedServerId === null &&
			resolvePersonalHighlightsScopeKey(authStore) !== null &&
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
