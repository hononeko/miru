import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import UnlinkedUserEmptyState from './UnlinkedUserEmptyState.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

const unlinkedPrincipal: PrincipalResponse = {
	accountId: 'acc-elena',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: [],
	linkedMediaUsers: [],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	avatarUrl: null
};

describe('UnlinkedUserEmptyState', () => {
	beforeEach(() => {
		clearRouteCache();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = { ...unlinkedPrincipal };
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	it('preserves admin-contact copy when no self-linking servers are available or account is locked', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok({ selfLinkLocked: false, servers: [] }));

		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		await waitFor(() => {
			expect(
				screen.getByText(
					/Ask your server administrator to link your media server profile to @elena so your watch history can appear here\./
				)
			).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();
		expect(screen.getByRole('link', { name: 'Go to Profile' })).toBeTruthy();

		// Locked account also stays on admin-contact copy
		cleanup();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok({ selfLinkLocked: true, servers: [] }));
		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });
		await waitFor(() => {
			expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();
		});
	});

	it('shows primary Link a media server CTA when eligible servers exist and opens SelfLinkMediaServerModal', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok({
				selfLinkLocked: false,
				servers: [
					{
						serverId: 'srv-jf',
						serverSlug: 'jellyfin',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						flowType: 'QUICK_CONNECT'
					}
				]
			})
		);
		vi.spyOn(api, 'POST').mockResolvedValue(
			ok({
				attemptId: 'att-empty-1',
				serverId: 'srv-jf',
				serverName: 'Studio Jellyfin',
				serverType: 'jellyfin',
				flowType: 'QUICK_CONNECT',
				code: '551122',
				expiresAtMs: Date.now() + 180_000,
				pollIntervalSeconds: 2
			})
		);
		vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));

		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		const cta = await screen.findByRole('button', { name: 'Link a media server' });
		expect(screen.getByText(/Plex Managed Home profiles/i)).toBeTruthy();

		await fireEvent.click(cta);
		expect(await screen.findByTestId('self-link-qc-code')).toBeTruthy();
	});

	it('does not query options when authenticated with an API key', () => {
		authStore.principal = { ...unlinkedPrincipal, authSource: 'API_KEY' };
		const getSpy = vi.spyOn(api, 'GET');

		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		expect(getSpy).not.toHaveBeenCalled();
		expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();
	});
});
