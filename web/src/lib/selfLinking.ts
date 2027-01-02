import type { MediaUserLinkSource, PrincipalResponse, SelfLinkFlowType } from '$api/types';
import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';

export type SelfLinkAuthSlice = {
	readonly loading: boolean;
	readonly authenticated: boolean;
	readonly authMode: 'local' | 'oidc' | 'none';
	readonly principal: PrincipalResponse | null;
};

/** Returns true when the current interactive browser session may query and run self-service media account linking. */
export function canUseSelfServiceLinking(auth: SelfLinkAuthSlice): boolean {
	return (
		!auth.loading &&
		auth.authenticated &&
		auth.authMode !== 'none' &&
		auth.principal?.authSource === 'SESSION_COOKIE'
	);
}

/** Human-readable provenance label for a media-server account link. */
export function formatLinkSourceLabel(
	source: MediaUserLinkSource | null | undefined
): string | null {
	switch (source) {
		case 'AUTO_EMAIL':
			return 'Linked by email';
		case 'SELF_VERIFIED':
			return 'Self-linked';
		case 'ADMIN_MANUAL':
			return 'Admin-linked';
		default:
			return null;
	}
}

/** Subtle Tag tone matching link provenance without reusing stream-decision colors. */
export function linkSourceTagTone(
	source: MediaUserLinkSource | null | undefined
): 'accent' | 'neutral' {
	return source === 'SELF_VERIFIED' ? 'accent' : 'neutral';
}

/** Friendly verification flow label for server choosers and rows. */
export function formatSelfLinkFlowLabel(flowType: SelfLinkFlowType): string {
	switch (flowType) {
		case 'QUICK_CONNECT':
			return 'Quick Connect';
		case 'PLEX_PIN_OAUTH':
			return 'Plex Sign-In';
	}
}

/** Formats a remaining millisecond duration as `MM:SS` for verification countdown badges. */
export function formatCountdownMmSs(remainingMs: number): string {
	const remainingSec = Math.max(0, Math.floor(remainingMs / 1000));
	const mins = Math.floor(remainingSec / 60);
	const secs = remainingSec % 60;
	return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
}

/**
 * Refreshes principal, route cache, servers, and scoped queries after a viewer completes
 * self-service linking so SSE and all routes transition cleanly from unlinked -> linked
 * without requiring a page reload.
 */
export async function completeSelfLinkRefresh(): Promise<void> {
	await authStore.refreshPrincipal();
	clearRouteCache();
	await serversStore.refresh(true).catch(() => {});
	await invalidateMiruQueries(
		queryKeys.selfLinkOptions(),
		'users:',
		'user:',
		'history:',
		'libraries:',
		'live:recent:',
		'wrapped:',
		'highlights:',
		'stats:request-funnel-me:'
	);
}
