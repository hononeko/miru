import { cleanup, render, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { consumePendingAuthRedirect, savePendingAuthRedirect } from '$lib/authRedirect';
import { authStore } from '$stores/auth.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import RootLayout from './+layout.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('Root layout auth redirect preservation', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		sessionStorage.clear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.setupRequired = false;
		authStore.principal = null;

		vi.spyOn(authStore, 'init').mockResolvedValue(undefined);
		vi.spyOn(preferencesStore, 'loadForAccount').mockResolvedValue(DEFAULT_USER_PREFERENCES);
		vi.spyOn(serversStore, 'refresh').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'startPolling').mockImplementation(() => {});
		vi.spyOn(serversStore, 'stopPolling').mockImplementation(() => {});
		vi.spyOn(streamsStore, 'connect').mockImplementation(() => {});
		vi.spyOn(streamsStore, 'disconnect').mockImplementation(() => {});
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		sessionStorage.clear();
		serversStore.reset();
		authStore.principal = null;
		authStore.loading = true;
		pageState.url = new URL('http://localhost/');
	});

	it('preserves non-root pathname + search in ?next= when redirecting unauthenticated users to /login', async () => {
		pageState.url = new URL('http://localhost/info?rating_key=42');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/login?next=%2Finfo%3Frating_key%3D42');
		});
	});

	it('redirects unauthenticated users from / to plain /login without ?next=', async () => {
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/login');
		});
	});

	it('redirects authenticated users on /login to validated ?next= or fallback /', async () => {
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
		pageState.url = new URL('http://localhost/login?next=%2Finfo%3Frating_key%3D42');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/info?rating_key=42');
		});
	});

	it('rejects external ?next= on /login and redirects authenticated users to /', async () => {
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
		pageState.url = new URL('http://localhost/login?next=%2F%2Fevil.com');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/');
		});
	});

	it('consumes pending sessionStorage redirect when authenticated user lands on / after OIDC callback', async () => {
		savePendingAuthRedirect('/info?rating_key=42');
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'OIDC',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/info?rating_key=42', { replaceState: true });
		});
		expect(consumePendingAuthRedirect()).toBeNull();
	});

	it('applies SSE server_status updates to serversStore for admins/linked users and skips unlinked users', async () => {
		let capturedHandler: ((payload: { servers: Array<Record<string, unknown>> }) => void) | null = null;
		vi.spyOn(streamsStore, 'onServerStatus').mockImplementation((listener) => {
			capturedHandler = listener as never;
			return () => {
				capturedHandler = null;
			};
		});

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
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => expect(capturedHandler).not.toBeNull());
		capturedHandler!({
			servers: [
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: false,
					websocketEnabled: true,
					websocketState: 'BACKOFF'
				}
			]
		});
		expect(serversStore.byId('srv-jf')?.reachable).toBe(false);

		// Unlinked USER should not apply server_status updates
		serversStore.reset();
		authStore.principal = {
			accountId: 'acc-2',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		capturedHandler!({
			servers: [
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				}
			]
		});
		expect(serversStore.servers).toHaveLength(0);
	});
});
