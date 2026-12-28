import { clearRouteCache } from '$lib/routeCache';
import { settingsDirty } from '$lib/settingsDirty.svelte';
import { clearDismissedHighlightsWindowKey } from '$lib/wrappedHighlights';
import { capabilitiesStore } from './capabilities.svelte';
import { mediaDetailsModal } from './mediaDetails.svelte';
import { preferencesStore } from './preferences.svelte';
import { serversStore } from './servers.svelte';
import { streamsStore } from './streams.svelte';
import { terminationsStore } from './terminations.svelte';
import { toastsStore } from './toasts.svelte';

let authStoreResetter: (() => void) | null = null;

/**
 * Registers `authStore.reset` (called once by `auth.svelte.ts` at module init) so
 * `auth.svelte.ts -> sessionReset.ts` stays strictly acyclic.
 */
export function registerAuthStoreResetter(resetter: () => void): void {
	authStoreResetter = resetter;
}

export interface ResetSessionStoresOptions {
	/**
	 * Also resets `authStore` back to its initial unauthenticated defaults (used by Vitest global
	 * cleanup; runtime session teardown in `+layout.svelte` keeps `authStore` state intact).
	 */
	includeAuth?: boolean;
}

/**
 * Tears down all authenticated session-scoped singleton stores, query/route caches, SSE streams,
 * and client preferences in one place. Used by `AuthStore` (`login`, `setupAdmin`, `logout`),
 * `+layout.svelte` on unauthenticated/setup transitions, and `test-setup.ts` (`includeAuth: true`)
 * so runtime account switches and Vitest suites never leak singleton store state.
 */
export function resetSessionStores(options: ResetSessionStoresOptions = {}): void {
	clearRouteCache();
	capabilitiesStore.reset();
	mediaDetailsModal.reset();
	preferencesStore.clearLoadedAccount();
	clearDismissedHighlightsWindowKey();
	serversStore.reset();
	streamsStore.disconnect({ clearCursor: true });
	terminationsStore.dispose();
	toastsStore.reset();
	settingsDirty.clear();
	if (options.includeAuth) {
		authStoreResetter?.();
	}
}
