import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { LibrarySectionResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import LibrariesPage from './+page.svelte';

function makeLibrary(serverId: string, sectionKey: string, title: string): LibrarySectionResponse {
	return {
		id: `${serverId}:${sectionKey}`,
		serverId,
		serverName: serverId === 'srv-plex' ? 'Home Plex' : 'Studio Jellyfin',
		serverType: serverId === 'srv-plex' ? 'plex' : 'jellyfin',
		sectionKey,
		title,
		sectionType: 'movie',
		itemCount: 42,
		childCount: 0,
		leafCount: 42,
		totalSizeBytes: 100_000_000_000,
		totalDurationMs: 300_000_000,
		lastSyncedAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_000_000
	};
}

describe('Libraries page', () => {
	beforeEach(() => {
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
	});

	it('keeps existing library cards visible without flashing the loading placeholder when switching servers, and ignores stale responses', async () => {
		const plexLib = makeLibrary('srv-plex', '1', 'Plex Movies');
		const jfLib = makeLibrary('srv-jf', '2', 'Jellyfin Anime');

		let resolvePlex!: (value: unknown) => void;
		let resolveJf!: (value: unknown) => void;

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: { serverId?: string } } }
		) => {
			if (url === '/api/v1/admin/plex/status') {
				return Promise.resolve({
					data: { configured: true, connected: true, credentialSource: 'OAUTH' },
					response: new Response(null, { status: 200 })
				});
			}
			const sid = opts?.params?.query?.serverId;
			if (sid === 'srv-plex') {
				return new Promise((resolve) => {
					resolvePlex = resolve;
				});
			}
			if (sid === 'srv-jf') {
				return new Promise((resolve) => {
					resolveJf = resolve;
				});
			}
			return Promise.resolve({
				data: { libraries: [plexLib, jfLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Plex Movies' });
		expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();

		const countLibCalls = () =>
			getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/libraries').length;

		const initialLibCalls = countLibCalls();
		await fireEvent.click(screen.getByRole('button', { name: 'All Servers' }));
		expect(countLibCalls()).toBe(initialLibCalls);

		// Switching to Plex keeps cards visible while pending (no loading flash)
		await fireEvent.click(screen.getByRole('button', { name: /Home Plex/ }));
		expect(screen.queryByText('Loading library sections…')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Plex Movies' })).toBeTruthy();

		// Rapid switch to Jellyfin drops the stale Plex response
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		expect(screen.queryByText('Loading library sections…')).toBeNull();

		resolveJf({ data: { libraries: [jfLib] }, response: new Response(null, { status: 200 }) });
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'Plex Movies' })).toBeNull();
			expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();
		});

		resolvePlex({ data: { libraries: [plexLib] }, response: new Response(null, { status: 200 }) });
		await Promise.resolve();
		expect(screen.queryByRole('heading', { name: 'Plex Movies' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();
	});
});
