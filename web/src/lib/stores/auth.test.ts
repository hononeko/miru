import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AuthProvidersResponse, PrincipalResponse } from '$api/types';
import { readRouteCache, writeRouteCache } from '$lib/routeCache';
import { settingsDirty } from '$lib/settingsDirty.svelte';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { testPassword } from '$testing/testCredentials';
import { AuthStore, authStore } from './auth.svelte';
import { capabilitiesStore } from './capabilities.svelte';
import { mediaDetailsModal } from './mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from './preferences.svelte';
import { serversStore } from './servers.svelte';
import { streamsStore } from './streams.svelte';
import { terminationsStore } from './terminations.svelte';
import { toastsStore } from './toasts.svelte';

function jsonResponse(status: number): Response {
	return new Response(null, { status });
}

describe('AuthStore provider initialization and logout', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('loads local-only provider mode with setupRequired', async () => {
		const providers: AuthProvidersResponse = {
			authMode: 'local',
			localEnabled: true,
			oidcEnabled: false,
			oidcDisplayName: 'SSO',
			oidcLoginUrl: null,
			oidcLogoutUrl: null,
			setupRequired: true
		};

		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValueOnce({
				data: providers,
				response: jsonResponse(200)
			} as never)
			.mockResolvedValueOnce({
				data: undefined,
				error: { title: 'Unauthorized', status: 401, detail: 'Not logged in' },
				response: jsonResponse(401)
			} as never);

		const store = new AuthStore();
		await store.init();

		expect(getSpy).toHaveBeenCalledTimes(2);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/providers');
		expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me');
		expect(store.authMode).toBe('local');
		expect(store.localEnabled).toBe(true);
		expect(store.oidcEnabled).toBe(false);
		expect(store.setupRequired).toBe(true);
		expect(store.authenticated).toBe(false);
		expect(store.loading).toBe(false);
	});

	it('loads OIDC-only mode and authenticates current principal', async () => {
		const providers: AuthProvidersResponse = {
			authMode: 'oidc',
			localEnabled: false,
			oidcEnabled: true,
			oidcDisplayName: 'Authentik',
			oidcLoginUrl: '/api/v1/auth/oidc/login',
			oidcLogoutUrl: '/api/v1/auth/oidc/logout',
			setupRequired: false
		};
		const principal: PrincipalResponse = {
			accountId: 'acc-oidc-1',
			username: 'sergiu',
			email: 'sergiu@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: '/api/v1/users/u-1/avatar'
		};

		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce({ data: providers, response: jsonResponse(200) } as never)
			.mockResolvedValueOnce({ data: principal, response: jsonResponse(200) } as never);

		const store = new AuthStore();
		await store.init();

		expect(store.authMode).toBe('oidc');
		expect(store.localEnabled).toBe(false);
		expect(store.oidcEnabled).toBe(true);
		expect(store.oidcDisplayName).toBe('Authentik');
		expect(store.oidcLoginUrl).toBe('/api/v1/auth/oidc/login');
		expect(store.oidcLogoutUrl).toBe('/api/v1/auth/oidc/logout');
		expect(store.authenticated).toBe(true);
		expect(store.isAdmin).toBe(true);
		expect(store.principal?.avatarUrl).toBe('/api/v1/users/u-1/avatar');
	});

	it('loads hybrid local + OIDC mode and clears session via POST logout when OIDC disabled', async () => {
		const providers: AuthProvidersResponse = {
			authMode: 'local',
			localEnabled: true,
			oidcEnabled: true,
			oidcDisplayName: 'Keycloak',
			oidcLoginUrl: '/api/v1/auth/oidc/login',
			oidcLogoutUrl: '/api/v1/auth/oidc/logout',
			setupRequired: false
		};

		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce({ data: providers, response: jsonResponse(200) } as never)
			.mockResolvedValueOnce({ error: { status: 401 }, response: jsonResponse(401) } as never);

		const store = new AuthStore();
		await store.init();

		expect(store.authMode).toBe('local');
		expect(store.localEnabled).toBe(true);
		expect(store.oidcEnabled).toBe(true);
		expect(store.oidcDisplayName).toBe('Keycloak');
		expect(store.authenticated).toBe(false);

		// Local-only logout uses POST /api/v1/auth/logout
		store.oidcEnabled = false;
		store.oidcLogoutUrl = null;
		store.principal = {
			accountId: 'acc-local',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE'
		};
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({ response: jsonResponse(204) } as never);
		await store.logout();
		expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/logout');
		expect(store.principal).toBeNull();
	});

	it('sends a single logout request while one is in progress, and can log out again afterwards', async () => {
		const store = new AuthStore();
		let answer!: (value: unknown) => void;
		const post = vi.spyOn(api, 'POST').mockReturnValueOnce(new Promise((resolve) => (answer = resolve)) as never);

		const first = store.logout();
		expect(store.loggingOut).toBe(true);
		await store.logout();
		answer({ response: jsonResponse(204) });
		await first;
		expect(post).toHaveBeenCalledTimes(1);
		expect(store.loggingOut).toBe(false);

		post.mockRejectedValueOnce(new Error('offline'));
		store.principal = {
			accountId: 'acc-keep',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE'
		};
		await expect(store.logout()).rejects.toThrow('offline');
		expect(store.loggingOut).toBe(false);
		expect(store.principal?.accountId).toBe('acc-keep');

		post.mockResolvedValueOnce({
			error: { title: 'Unavailable', detail: 'Logout failed', status: 503 },
			response: jsonResponse(503)
		} as never);
		await expect(store.logout()).rejects.toThrow('Logout failed');
		expect(store.loggingOut).toBe(false);
		expect(store.principal?.accountId).toBe('acc-keep');
	});

	it('computes isUnlinkedUser accurately for USER and ADMIN roles', () => {
		const store = new AuthStore();
		expect(store.isUnlinkedUser).toBe(false);

		store.principal = {
			accountId: 'acc-unlinked',
			username: 'bob',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE'
		};
		expect(store.isAdmin).toBe(false);
		expect(store.isUnlinkedUser).toBe(true);

		store.principal = {
			accountId: 'acc-linked',
			username: 'bob',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['mu-bob'],
			authSource: 'SESSION_COOKIE'
		};
		expect(store.isUnlinkedUser).toBe(false);

		store.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE'
		};
		expect(store.isAdmin).toBe(true);
		expect(store.isUnlinkedUser).toBe(false);
	});

	it('clears mediaDetailsModal, preferencesStore, and localStorage state on both local and OIDC logout', async () => {
		const store = new AuthStore();
		store.oidcEnabled = false;
		store.oidcLogoutUrl = null;
		store.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.ratingKey = 'rk-1';
		mediaDetailsModal.serverId = 'srv-1';
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo', theme: 'light' };
		preferencesStore.loadedAccountId = 'acc-1';
		localStorage.setItem('miru-user-preferences', JSON.stringify(preferencesStore.prefs));
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');

		vi.spyOn(api, 'POST').mockResolvedValueOnce({ response: jsonResponse(204) } as never);
		await store.logout();

		expect(store.principal).toBeNull();
		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.ratingKey).toBeNull();
		expect(mediaDetailsModal.serverId).toBeNull();
		expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(preferencesStore.loadedAccountId).toBeNull();
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();

		// Hybrid mode: LOCAL user with OIDC enabled MUST call /api/v1/auth/logout and NOT touch OIDC logout
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({ response: jsonResponse(204) } as never);
		const assignSpy = vi.fn();
		vi.stubGlobal('location', { ...window.location, assign: assignSpy });
		try {
			store.oidcEnabled = true;
			store.oidcLogoutUrl = '/api/v1/auth/oidc/logout';
			store.principal = {
				accountId: 'acc-local',
				username: 'local-admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: [],
				authSource: 'SESSION_COOKIE',
				authProvider: 'LOCAL',
				avatarUrl: null
			};

			const localRedirected = await store.logout();
			expect(localRedirected).toBe(false);
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/logout');
			expect(assignSpy).not.toHaveBeenCalled();

			// OIDC session calls POST /api/v1/auth/oidc/logout, clears state, and navigates to returned endSessionUrl
			postSpy.mockResolvedValueOnce({
				data: { endSessionUrl: 'https://idp.miru.test/end-session' },
				response: jsonResponse(200)
			} as never);
			store.principal = {
				accountId: 'acc-oidc',
				username: 'sso-user',
				email: null,
				role: 'USER',
				linkedMediaUserIds: ['mu-1'],
				authSource: 'SESSION_COOKIE',
				authProvider: 'OIDC',
				avatarUrl: null
			};
			mediaDetailsModal.isOpen = true;
			mediaDetailsModal.ratingKey = 'rk-oidc';
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/London' };
			localStorage.setItem('miru-user-preferences', JSON.stringify(preferencesStore.prefs));
			localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-12:festive');

			const oidcRedirected = await store.logout();

			expect(oidcRedirected).toBe(true);
			expect(postSpy).toHaveBeenLastCalledWith('/api/v1/auth/oidc/logout');
			expect(store.principal).toBeNull();
			expect(mediaDetailsModal.isOpen).toBe(false);
			expect(mediaDetailsModal.ratingKey).toBeNull();
			expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
			expect(localStorage.getItem('miru-user-preferences')).toBeNull();
			expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
			expect(assignSpy).toHaveBeenCalledWith('https://idp.miru.test/end-session');
		} finally {
			vi.unstubAllGlobals();
		}
	});

	it('clears all 10 session stores on direct account switch via login() and setupAdmin()', async () => {
		const principalA: PrincipalResponse = {
			accountId: 'acc-a',
			username: 'alice',
			email: 'alice@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-a'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const principalB: PrincipalResponse = {
			accountId: 'acc-b',
			username: 'bob',
			email: 'bob@miru.local',
			role: 'USER',
			linkedMediaUserIds: ['u-b'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const principalC: PrincipalResponse = {
			accountId: 'acc-c',
			username: 'carol',
			email: 'carol@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};

		function seedAllTenStores(principal: PrincipalResponse) {
			authStore.principal = principal;
			writeRouteCache('users:all', ['cached-user']);
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo', theme: 'light' };
			preferencesStore.loadedAccountId = principal.accountId;
			localStorage.setItem('miru-user-preferences', JSON.stringify(preferencesStore.prefs));
			localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-12:festive');
			streamsStore.status = 'connected';
			streamsStore.serverName = 'Home Plex';
			toastsStore.push({
				tone: 'info',
				title: 'Session toast',
				detail: 'Should not leak across accounts'
			});
			capabilitiesStore.features = {
				seerrIntegration: true,
				tautulliCompatApi: true,
				music: true,
				liveTv: true,
				notifications: true,
				mediaRequests: true,
				reportedIssues: true,
				mediaRequestTriage: true
			};
			capabilitiesStore.loaded = true;
			serversStore.applyServers([
				{
					id: 'srv-1',
					name: 'Home Plex',
					serverType: 'plex',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				}
			]);
			mediaDetailsModal.isOpen = true;
			mediaDetailsModal.ratingKey = 'rk-secret';
			mediaDetailsModal.serverId = 'srv-1';
			terminationsStore.start('srv-1:sess-1:rk-secret', 'Alice — Akira', '4K transcode');
			settingsDirty.set(['Preferences']);
		}

		function expectAllTenStoresCleared() {
			expect(readRouteCache('users:all')).toBeNull();
			expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
			expect(preferencesStore.loadedAccountId).toBeNull();
			expect(localStorage.getItem('miru-user-preferences')).toBeNull();
			expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
			expect(streamsStore.status).toBe('offline');
			expect(streamsStore.serverName).toBeNull();
			expect(toastsStore.items).toEqual([]);
			expect(capabilitiesStore.loaded).toBe(false);
			expect(capabilitiesStore.seerrIntegrationEnabled).toBe(false);
			expect(serversStore.servers).toEqual([]);
			expect(serversStore.loaded).toBe(false);
			expect(mediaDetailsModal.isOpen).toBe(false);
			expect(mediaDetailsModal.ratingKey).toBeNull();
			expect(mediaDetailsModal.serverId).toBeNull();
			expect(terminationsStore.items).toEqual([]);
			expect(terminationsStore.completedNotices).toEqual([]);
			expect(settingsDirty.sections).toEqual([]);
		}

		const postSpy = vi.spyOn(api, 'POST');
		const pwd = testPassword({ seed: 'auth-switch' });

		// 1. Direct account switch via login() (acc-a -> acc-b) clears all 10 stores
		seedAllTenStores(principalA);
		postSpy.mockResolvedValueOnce({ data: principalB, response: jsonResponse(200) } as never);
		await authStore.login('bob', pwd);
		expect(authStore.principal?.accountId).toBe('acc-b');
		expectAllTenStoresCleared();

		// 2. Direct account switch via setupAdmin() (acc-b -> acc-c) clears all 10 stores
		seedAllTenStores(principalB);
		postSpy.mockResolvedValueOnce({ data: principalC, response: jsonResponse(201) } as never);
		await authStore.setupAdmin('carol', pwd, 'carol@miru.local');
		expect(authStore.principal?.accountId).toBe('acc-c');
		expectAllTenStoresCleared();

		// 3. Same-account role downgrade (ADMIN -> USER) via login() clears all 10 stores
		seedAllTenStores(principalA);
		postSpy.mockResolvedValueOnce({
			data: { ...principalA, role: 'USER', linkedMediaUserIds: ['u-a'] },
			response: jsonResponse(200)
		} as never);
		await authStore.login('alice', pwd);
		expect(authStore.principal?.role).toBe('USER');
		expectAllTenStoresCleared();

		// 4. Same-account linkedMediaUserIds change via login() and setupAdmin() clears all 10 stores
		seedAllTenStores({ ...principalB, linkedMediaUserIds: ['u-b'] });
		postSpy.mockResolvedValueOnce({
			data: { ...principalB, linkedMediaUserIds: ['u-other'] },
			response: jsonResponse(200)
		} as never);
		await authStore.login('bob', pwd);
		expect(authStore.principal?.linkedMediaUserIds).toEqual(['u-other']);
		expectAllTenStoresCleared();

		seedAllTenStores({ ...principalC, linkedMediaUserIds: ['u-c1'] });
		postSpy.mockResolvedValueOnce({
			data: { ...principalC, linkedMediaUserIds: ['u-c1', 'u-c2'] },
			response: jsonResponse(201)
		} as never);
		await authStore.setupAdmin('carol', pwd, 'carol@miru.local');
		expect(authStore.principal?.linkedMediaUserIds).toEqual(['u-c1', 'u-c2']);
		expectAllTenStoresCleared();

		// 5. Unlinked USER switching to a different unlinked USER accountId clears all 10 stores
		const unlinkedA: PrincipalResponse = {
			...principalB,
			accountId: 'acc-unlinked-a',
			role: 'USER',
			linkedMediaUserIds: []
		};
		const unlinkedB: PrincipalResponse = {
			...unlinkedA,
			accountId: 'acc-unlinked-b'
		};
		seedAllTenStores(unlinkedA);
		postSpy.mockResolvedValueOnce({ data: unlinkedB, response: jsonResponse(200) } as never);
		await authStore.login('bob', pwd);
		expect(authStore.principal?.accountId).toBe('acc-unlinked-b');
		expectAllTenStoresCleared();

		// 6. Same-account unchanged role & linkedMediaUserIds (reordered) preserves session stores
		const multiLinked: PrincipalResponse = {
			...principalA,
			linkedMediaUserIds: ['u-2', 'u-1']
		};
		seedAllTenStores(multiLinked);
		postSpy.mockResolvedValueOnce({
			data: { ...multiLinked, linkedMediaUserIds: ['u-1', 'u-2'] },
			response: jsonResponse(200)
		} as never);
		await authStore.login('alice', pwd);
		expect(serversStore.loaded).toBe(true);
		expect(streamsStore.status).toBe('connected');
		expect(preferencesStore.loadedAccountId).toBe(multiLinked.accountId);
	});

	it('clears local auth and session stores without throwing when logout returns 401 (already expired/revoked)', async () => {
		const postSpy = vi.spyOn(api, 'POST');
		const seedSession = (provider: 'LOCAL' | 'OIDC') => {
			authStore.oidcEnabled = provider === 'OIDC';
			authStore.principal = {
				accountId: 'acc-expired',
				username: 'alice',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: ['u-1'],
				authSource: 'SESSION_COOKIE',
				authProvider: provider,
				avatarUrl: null
			};
			writeRouteCache('users:all', ['cached']);
			serversStore.applyServers([
				{
					id: 'srv-1',
					name: 'Home Plex',
					serverType: 'plex',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				}
			]);
			streamsStore.status = 'connected';
			toastsStore.push({ tone: 'info', title: 'Old toast' });
			mediaDetailsModal.isOpen = true;
			preferencesStore.loadedAccountId = 'acc-expired';
		};

		seedSession('LOCAL');
		postSpy.mockResolvedValueOnce({
			error: { title: 'Unauthorized', detail: 'Session expired', status: 401 },
			response: jsonResponse(401)
		} as never);
		await expect(authStore.logout()).resolves.toBe(false);
		expect(authStore.loggingOut).toBe(false);
		expect(authStore.principal).toBeNull();
		expect(readRouteCache('users:all')).toBeNull();
		expect(serversStore.servers).toEqual([]);
		expect(streamsStore.status).toBe('offline');
		expect(toastsStore.items).toEqual([]);
		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(preferencesStore.loadedAccountId).toBeNull();

		seedSession('OIDC');
		postSpy.mockResolvedValueOnce({
			error: { title: 'Unauthorized', detail: 'Session expired', status: 401 },
			response: jsonResponse(401)
		} as never);
		await expect(authStore.logout()).resolves.toBe(false);
		expect(authStore.loggingOut).toBe(false);
		expect(authStore.principal).toBeNull();
		expect(serversStore.servers).toEqual([]);
	});
});
