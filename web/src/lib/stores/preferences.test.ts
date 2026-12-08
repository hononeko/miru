import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type { UserPreferencesResponse } from '$api/types';
import {
	DEFAULT_USER_PREFERENCES,
	normalizePreferences,
	PreferencesStore
} from './preferences.svelte';

function jsonResponse(status: number): Response {
	return new Response(null, { status });
}

function createStorageMock(): Storage {
	const map = new Map<string, string>();
	return {
		get length() {
			return map.size;
		},
		clear: () => map.clear(),
		getItem: (key: string) => map.get(key) ?? null,
		key: (index: number) => Array.from(map.keys())[index] ?? null,
		removeItem: (key: string) => {
			map.delete(key);
		},
		setItem: (key: string, value: string) => {
			map.set(key, String(value));
		}
	};
}

describe('PreferencesStore', () => {
	let storage: Storage;

	beforeEach(() => {
		storage = createStorageMock();
		vi.stubGlobal('localStorage', storage);
		Object.defineProperty(window, 'localStorage', { value: storage, configurable: true });
	});

	afterEach(() => {
		delete document.documentElement.dataset.motion;
		vi.restoreAllMocks();
	});

	it('normalizes invalid and legacy unbounded range payloads to defaults', () => {
		const normalized = normalizePreferences({
			theme: 'invalid' as never,
			timeFormat: '99h' as never,
			dateFormat: 'ymd' as never,
			defaultStatsRange: '1y' as never,
			relativeTimestamps: 'yes' as never,
			analyticsMetric: 'bandwidth' as never,
			motionPreference: 'warp' as never,
			smoothLiveProgress: 'yes' as never,
			showDashboardHighlights: 'no' as never,
			timeZone: '   '
		});
		expect(normalized).toEqual(DEFAULT_USER_PREFERENCES);
		expect(normalized.smoothLiveProgress).toBe(true);
		expect(normalized.showDashboardHighlights).toBe(true);

		const trimmedTz = normalizePreferences({
			timeZone: '  America/New_York  '
		});
		expect(trimmedTz.timeZone).toBe('America/New_York');

		const legacyAll = normalizePreferences({
			defaultStatsRange: 'all'
		});
		expect(legacyAll.defaultStatsRange).toBe('30d');
	});

	it('hydrates cached preferences from localStorage immediately and syncs theme and motion', () => {
		const cached: UserPreferencesResponse = {
			theme: 'light',
			timeFormat: '12h',
			dateFormat: 'mdy',
			defaultStatsRange: '7d',
			relativeTimestamps: false,
			analyticsMetric: 'duration',
			motionPreference: 'reduced',
			smoothLiveProgress: true,
			showDashboardHighlights: false,
			timeZone: 'Europe/Helsinki',
			updatedAtMs: 1234
		};
		localStorage.setItem('miru-user-preferences', JSON.stringify(cached));
		const themeSpy = { set: vi.fn() };

		const store = new PreferencesStore(themeSpy);
		expect(store.prefs).toEqual(cached);
		expect(themeSpy.set).toHaveBeenCalledWith('light');
		expect(document.documentElement.dataset.motion).toBe('reduced');
	});

	it('loads server preferences, updates cache, theme & motion, and saves updates via PUT', async () => {
		const themeSpy = { set: vi.fn() };
		const store = new PreferencesStore(themeSpy);
		expect(store.prefs).toEqual(DEFAULT_USER_PREFERENCES);

		const serverPrefs: UserPreferencesResponse = {
			theme: 'dark',
			timeFormat: '12h',
			dateFormat: 'dmy',
			defaultStatsRange: '90d',
			relativeTimestamps: false,
			analyticsMetric: 'duration',
			motionPreference: 'full',
			smoothLiveProgress: true,
			showDashboardHighlights: false,
			timeZone: 'America/New_York',
			updatedAtMs: 5_000
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: serverPrefs,
			response: jsonResponse(200)
		} as never);

		await store.loadForAccount('acc-1');
		expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences');
		expect(store.loadedAccountId).toBe('acc-1');
		expect(store.prefs).toEqual(serverPrefs);
		expect(themeSpy.set).toHaveBeenCalledWith('dark');
		expect(document.documentElement.dataset.motion).toBe('full');
		expect(JSON.parse(localStorage.getItem('miru-user-preferences') || '{}')).toEqual(serverPrefs);

		const savedPrefs: UserPreferencesResponse = {
			theme: 'light',
			timeFormat: '24h',
			dateFormat: 'iso',
			defaultStatsRange: '7d',
			relativeTimestamps: true,
			analyticsMetric: 'plays',
			motionPreference: 'system',
			smoothLiveProgress: false,
			showDashboardHighlights: true,
			timeZone: null,
			updatedAtMs: 9_000
		};
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValueOnce({
			data: savedPrefs,
			response: jsonResponse(200)
		} as never);

		const result = await store.save({
			theme: 'light',
			timeFormat: '24h',
			dateFormat: 'iso',
			defaultStatsRange: '7d',
			relativeTimestamps: true,
			analyticsMetric: 'plays',
			motionPreference: 'system',
			smoothLiveProgress: false,
			showDashboardHighlights: true,
			timeZone: ''
		});
		expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
			body: {
				theme: 'light',
				timeFormat: '24h',
				dateFormat: 'iso',
				defaultStatsRange: '7d',
				relativeTimestamps: true,
				analyticsMetric: 'plays',
				motionPreference: 'system',
				smoothLiveProgress: false,
				showDashboardHighlights: true,
				timeZone: ''
			}
		});
		expect(result).toEqual(savedPrefs);
		expect(store.prefs).toEqual(savedPrefs);
		expect(themeSpy.set).toHaveBeenCalledWith('light');
		expect(document.documentElement.dataset.motion).toBeUndefined();
		expect(store.saving).toBe(false);
	});

	it('manages modal open/close state and captures save errors', async () => {
		const themeSpy = { set: vi.fn() };
		const store = new PreferencesStore(themeSpy);

		store.openModal();
		expect(store.modalOpen).toBe(true);

		vi.spyOn(api, 'PUT').mockResolvedValueOnce({
			error: { title: 'Validation Error', detail: 'Invalid theme', status: 400 },
			response: jsonResponse(400)
		} as never);

		await expect(
			store.save({
				theme: 'system',
				timeFormat: '24h',
				dateFormat: 'iso',
				defaultStatsRange: '30d',
				relativeTimestamps: true,
				analyticsMetric: 'plays'
			})
		).rejects.toBeInstanceOf(MiruApiError);

		expect(store.error).toBe('Invalid theme');
		expect(store.saving).toBe(false);

		store.closeModal();
		expect(store.modalOpen).toBe(false);
		expect(store.error).toBeNull();

		store.openModal();
		store.clearLoadedAccount();
		expect(store.modalOpen).toBe(false);
		expect(store.loadedAccountId).toBeNull();
	});

	it('persists toggleTheme through the preferences API and survives reload without reverting to system', async () => {
		let resolved: 'dark' | 'light' = 'dark';
		const themeSpy = {
			get resolved() {
				return resolved;
			},
			set: vi.fn((mode: 'system' | 'dark' | 'light') => {
				if (mode === 'light' || mode === 'dark') resolved = mode;
			})
		};
		const store = new PreferencesStore(themeSpy);

		const serverState: UserPreferencesResponse = {
			...DEFAULT_USER_PREFERENCES,
			theme: 'system',
			timeFormat: '12h'
		};

		vi.spyOn(api, 'GET').mockImplementation((async () => ({
			data: { ...serverState },
			response: jsonResponse(200)
		})) as never);
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: UserPreferencesResponse }) => {
			Object.assign(serverState, init.body);
			return {
				data: { ...serverState, updatedAtMs: 10_000 },
				response: jsonResponse(200)
			};
		}) as never);

		await store.loadForAccount('acc-1');
		expect(store.prefs.theme).toBe('system');

		await store.toggleTheme();
		expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
			body: expect.objectContaining({ theme: 'light', timeFormat: '12h' })
		});
		expect(store.prefs.theme).toBe('light');
		expect(themeSpy.set).toHaveBeenLastCalledWith('light');

		// Reloading in a fresh store loads the persisted account theme instead of reverting to system
		const reloaded = new PreferencesStore(themeSpy);
		await reloaded.loadForAccount('acc-1');
		expect(reloaded.prefs.theme).toBe('light');
		expect(themeSpy.set).toHaveBeenLastCalledWith('light');
	});

	it('does not let an in-flight initial loadForAccount overwrite a user theme toggle', async () => {
		let finishGet!: (value: unknown) => void;
		vi.spyOn(api, 'GET').mockReturnValueOnce(new Promise((resolve) => (finishGet = resolve)) as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValueOnce({
			data: { ...DEFAULT_USER_PREFERENCES, theme: 'light', dateFormat: 'dmy', updatedAtMs: 20_000 },
			response: jsonResponse(200)
		} as never);

		let resolved: 'dark' | 'light' = 'dark';
		const themeSpy = {
			get resolved() {
				return resolved;
			},
			set: vi.fn((mode: 'system' | 'dark' | 'light') => {
				if (mode === 'light' || mode === 'dark') resolved = mode;
			})
		};
		const store = new PreferencesStore(themeSpy);
		const loadTask = store.loadForAccount('acc-1');
		const toggleTask = store.toggleTheme();

		expect(store.prefs.theme).toBe('light');
		expect(themeSpy.set).toHaveBeenCalledWith('light');

		finishGet({
			data: { ...DEFAULT_USER_PREFERENCES, theme: 'system', dateFormat: 'dmy' },
			response: jsonResponse(200)
		});

		await Promise.all([loadTask, toggleTask]);
		expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
			body: expect.objectContaining({ theme: 'light', dateFormat: 'dmy' })
		});
		expect(store.prefs.theme).toBe('light');
		expect(themeSpy.set).not.toHaveBeenCalledWith('system');
	});

	it('preserves saved timeZone when toggling theme via setTheme (including AUTH_MODE=none stateless responses)', async () => {
		const themeSpy = { resolved: 'dark' as const, set: vi.fn() };
		const store = new PreferencesStore(themeSpy);

		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: UserPreferencesResponse }) => ({
			data: {
				...DEFAULT_USER_PREFERENCES,
				...init.body,
				timeZone: init.body.timeZone ?? null,
				updatedAtMs: 30_000
			},
			response: jsonResponse(200)
		})) as never);

		await store.save({
			...DEFAULT_USER_PREFERENCES,
			theme: 'dark',
			timeZone: 'Europe/Berlin'
		});
		expect(store.prefs.timeZone).toBe('Europe/Berlin');

		await store.toggleTheme();
		expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
			body: expect.objectContaining({
				theme: 'light',
				timeZone: 'Europe/Berlin'
			})
		});
		expect(store.prefs.timeZone).toBe('Europe/Berlin');
	});

	it('deduplicates concurrent loadForAccount calls for the same account', async () => {
		let finishGet!: (value: unknown) => void;
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockReturnValueOnce(new Promise((resolve) => (finishGet = resolve)) as never);

		const store = new PreferencesStore({ resolved: 'dark', set: vi.fn() });
		const first = store.loadForAccount('acc-1');
		const second = store.loadForAccount('acc-1');

		expect(getSpy).toHaveBeenCalledTimes(1);

		finishGet({
			data: { ...DEFAULT_USER_PREFERENCES, timeFormat: '12h', updatedAtMs: 40_000 },
			response: jsonResponse(200)
		});

		const [res1, res2] = await Promise.all([first, second]);
		expect(res1.timeFormat).toBe('12h');
		expect(res2.timeFormat).toBe('12h');
		expect(store.loadedAccountId).toBe('acc-1');
	});

	it('resets prefs to defaults and clears localStorage on clearLoadedAccount so prior user prefs never leak to the next account', async () => {
		const themeSpy = { resolved: 'dark' as const, set: vi.fn() };
		const store = new PreferencesStore(themeSpy);

		const userAPrefs: UserPreferencesResponse = {
			theme: 'light',
			timeFormat: '12h',
			dateFormat: 'mdy',
			defaultStatsRange: '7d',
			relativeTimestamps: false,
			analyticsMetric: 'duration',
			motionPreference: 'reduced',
			smoothLiveProgress: true,
			showDashboardHighlights: false,
			timeZone: 'Asia/Tokyo',
			updatedAtMs: 50_000
		};
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: userAPrefs,
			response: jsonResponse(200)
		} as never);

		await store.loadForAccount('acc-a');
		expect(store.prefs.timeZone).toBe('Asia/Tokyo');
		expect(localStorage.getItem('miru-user-preferences')).not.toBeNull();
		expect(document.documentElement.dataset.motion).toBe('reduced');

		store.clearLoadedAccount();
		expect(store.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(store.loadedAccountId).toBeNull();
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();
		expect(themeSpy.set).toHaveBeenLastCalledWith(DEFAULT_USER_PREFERENCES.theme);
		expect(document.documentElement.dataset.motion).toBeUndefined();

		// If the next user toggles theme before loadForAccount() runs, PUT must use defaults (never User A's timeZone/formats)
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) => ({
			data: { ...DEFAULT_USER_PREFERENCES, ...init.body, timeZone: null, updatedAtMs: 60_000 },
			response: jsonResponse(200)
		})) as never);

		await store.setTheme('dark');
		expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
			body: {
				theme: 'dark',
				timeFormat: DEFAULT_USER_PREFERENCES.timeFormat,
				dateFormat: DEFAULT_USER_PREFERENCES.dateFormat,
				defaultStatsRange: DEFAULT_USER_PREFERENCES.defaultStatsRange,
				relativeTimestamps: DEFAULT_USER_PREFERENCES.relativeTimestamps,
				analyticsMetric: DEFAULT_USER_PREFERENCES.analyticsMetric,
				motionPreference: DEFAULT_USER_PREFERENCES.motionPreference,
				smoothLiveProgress: DEFAULT_USER_PREFERENCES.smoothLiveProgress,
				showDashboardHighlights: DEFAULT_USER_PREFERENCES.showDashboardHighlights
			}
		});
	});

	it('discards an in-flight setTheme response if clearLoadedAccount() runs before the PUT completes', async () => {
		let finishPut!: (value: unknown) => void;
		vi.spyOn(api, 'PUT').mockReturnValueOnce(new Promise((resolve) => (finishPut = resolve)) as never);
		const themeSpy = { resolved: 'dark' as const, set: vi.fn() };
		const store = new PreferencesStore(themeSpy);

		const pending = store.setTheme('light');
		store.clearLoadedAccount();

		finishPut({
			data: { ...DEFAULT_USER_PREFERENCES, theme: 'light', timeZone: 'Asia/Tokyo', updatedAtMs: 70_000 },
			response: jsonResponse(200)
		});
		await pending;

		expect(store.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();
	});

	it('resets prior account preferences when loadForAccount switches directly to a different accountId', async () => {
		const themeSpy = { resolved: 'dark' as const, set: vi.fn() };
		const store = new PreferencesStore(themeSpy);

		let finishUserB!: (value: unknown) => void;
		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce({
				data: { ...DEFAULT_USER_PREFERENCES, timeZone: 'America/Chicago', timeFormat: '12h', updatedAtMs: 80_000 },
				response: jsonResponse(200)
			} as never)
			.mockReturnValueOnce(new Promise((resolve) => (finishUserB = resolve)) as never);

		await store.loadForAccount('acc-a');
		expect(store.prefs.timeZone).toBe('America/Chicago');

		const loadB = store.loadForAccount('acc-b');
		// Immediately reset to defaults while acc-b is loading
		expect(store.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();

		finishUserB({
			data: { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Paris', updatedAtMs: 90_000 },
			response: jsonResponse(200)
		});
		await loadB;
		expect(store.loadedAccountId).toBe('acc-b');
		expect(store.prefs.timeZone).toBe('Europe/Paris');
	});
});
