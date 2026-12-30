import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { readRouteCache, writeRouteCache } from '$lib/routeCache';
import { settingsDirty } from '$lib/settingsDirty.svelte';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore } from './auth.svelte';
import { capabilitiesStore } from './capabilities.svelte';
import { mediaDetailsModal } from './mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from './preferences.svelte';
import { serversStore } from './servers.svelte';
import { resetSessionStores } from './sessionReset';
import { streamsStore } from './streams.svelte';
import { terminationsStore } from './terminations.svelte';

describe('resetSessionStores', () => {
	function seedAuthenticatedSession() {
		authStore.loading = false;
		authStore.authMode = 'oidc';
		authStore.oidcEnabled = true;
		authStore.setupRequired = true;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'sergiu',
			email: 'sergiu@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		writeRouteCache('test:key', { ok: true });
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
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.ratingKey = 'rk-1';
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		preferencesStore.loadedAccountId = 'acc-1';
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-12:festive');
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
		streamsStore.serverName = 'Home Plex';
		terminationsStore.start('srv-1:sess-1:rk-1', 'Alice — Akira', '4K transcode');
		settingsDirty.set(['Preferences']);
	}

	it('resets all session-scoped stores and caches while preserving authStore when includeAuth is omitted', () => {
		seedAuthenticatedSession();
		expect(readRouteCache('test:key')).toEqual({ ok: true });

		resetSessionStores();

		expect(readRouteCache('test:key')).toBeNull();
		expect(capabilitiesStore.loaded).toBe(false);
		expect(capabilitiesStore.seerrIntegrationEnabled).toBe(false);
		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.ratingKey).toBeNull();
		expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(preferencesStore.loadedAccountId).toBeNull();
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
		expect(serversStore.servers).toEqual([]);
		expect(serversStore.loaded).toBe(false);
		expect(streamsStore.status).toBe('offline');
		expect(streamsStore.serverName).toBeNull();
		expect(terminationsStore.items).toEqual([]);
		expect(terminationsStore.completedNotices).toEqual([]);
		expect(settingsDirty.sections).toEqual([]);
		// Runtime session teardown preserves authStore flags/principal as directed by caller
		expect(authStore.principal?.accountId).toBe('acc-1');
	});

	it('also resets authStore defaults when includeAuth is true', () => {
		seedAuthenticatedSession();

		resetSessionStores({ includeAuth: true });

		expect(authStore.principal).toBeNull();
		expect(authStore.loading).toBe(true);
		expect(authStore.authMode).toBe('local');
		expect(authStore.oidcEnabled).toBe(false);
		expect(authStore.setupRequired).toBe(false);
	});

	it('keeps routeCache and sessionReset free of static auth.svelte imports to prevent bundler TDZ cycles', () => {
		const routeCacheSrc = readFileSync(path.resolve(__dirname, '../routeCache.ts'), 'utf8');
		const sessionResetSrc = readFileSync(path.resolve(__dirname, './sessionReset.ts'), 'utf8');

		expect(routeCacheSrc).not.toMatch(/from\s+['"][^'"]*stores\//);
		expect(sessionResetSrc).not.toMatch(/from\s+['"][^'"]*auth\.svelte['"]/);
	});
});
