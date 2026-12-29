import { cleanup, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { MediaRequestItemDto, MediaRequestListResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import RequestsPage from './+page.svelte';

const reactivePageState = await vi.hoisted(async () => {
	const { SvelteURL } = await import('svelte/reactivity');
	return {
		url: new SvelteURL('http://localhost/requests'),
		state: {}
	};
});

vi.mock('$app/state', () => ({
	page: reactivePageState
}));

vi.mock('$app/navigation', () => ({
	replaceState: vi.fn(),
	pushState: vi.fn()
}));

function makeItem(id: string, title: string): MediaRequestItemDto {
	return {
		id,
		sourceType: 'seerr',
		sourceInstanceId: 'int-seerr',
		sourceDisplayName: 'Main Seerr',
		serverId: null,
		externalRequestId: '101',
		requestStatus: 'pending',
		queueView: 'needs_approval',
		mediaStatus: 'pending',
		is4k: false,
		mediaType: 'movie',
		title,
		year: 2024,
		seasons: [],
		seasonProgress: [],
		tmdbId: 693134,
		tvdbId: null,
		mediaEntityId: null,
		liveServerId: null,
		liveRatingKey: null,
		thumbUrl: null,
		mediaAvailable: false,
		requesterDisplayName: 'Alice',
		miruUserId: null,
		miruAccountId: null,
		requesterMatched: false,
		sourceOrigin: 'direct',
		outcomeReason: null,
		targets: [],
		download: undefined,
		requestedAtMs: 1_700_000_000_000,
		approvedAtMs: null,
		availableAtMs: null,
		updatedAtMs: 1_700_000_000_000,
		syncedAtMs: 1_700_000_000_000,
		availableDecisions: ['approve', 'decline'],
		sourceAccessMode: 'FULL',
		supportsDeclineReason: false,
		supportsCancelReason: false,
		mirroredSources: [],
		externalUrl: null
	};
}

describe('Requests page client-side ?request= deep-link navigation', () => {
	beforeEach(() => {
		reactivePageState.url.href = 'http://localhost/requests';
		authStore.loading = false;
		authStore.principal = {
			accountId: 'admin-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('opens RequestDetailSheet when SvelteKit client navigation updates ?request= while already on /requests', async () => {
		const target = makeItem('req-toast-1', 'Dune: Part Two');
		const list: MediaRequestListResponse = {
			items: [target],
			totalCount: 1,
			page: 1,
			pageSize: 25,
			counts: { needsApproval: 1, inProgress: 0, failed: 0, done: 0, total: 1 },
			sources: [
				{
					sourceType: 'seerr',
					sourceInstanceId: 'int-seerr',
					serverId: null,
					displayName: 'Main Seerr',
					requestsEnabled: true,
					accessMode: 'FULL',
					supportedDecisions: ['approve', 'decline'],
					effectiveDecisions: ['approve', 'decline'],
					supportsDeclineReason: false,
					supportsCancelReason: false,
					supportsEvents: false,
					externalUrl: null,
					triageDisabledByAdmin: false,
					lastSyncedAtMs: 1_700_000_000_000,
					lastError: null
				}
			],
			unconfiguredSources: []
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: { item: target, eventsSupported: false, eventsError: null, events: [] },
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return { data: list, error: undefined, response: new Response(null, { status: 200 }) };
		}) as never);

		render(RequestsPage);
		await waitFor(() => expect(screen.getByText('Dune: Part Two')).toBeTruthy());
		expect(screen.queryByRole('dialog')).toBeNull();

		// Simulate clicking a toast/push link to /requests?request=req-toast-1 without a popstate event.
		reactivePageState.url.href = 'http://localhost/requests?request=req-toast-1';

		await waitFor(() => {
			expect(screen.getByRole('dialog')).toBeTruthy();
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/admin/requests/{id}',
				expect.objectContaining({
					params: { path: { id: 'req-toast-1' } }
				})
			);
		});
	});
});
