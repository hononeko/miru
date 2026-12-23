import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { SystemFeatureFlagsDto } from '$api/types';
import { CapabilitiesStore, DEFAULT_SYSTEM_FEATURES } from './capabilities.svelte';

function capabilitiesResponse(features: SystemFeatureFlagsDto) {
	return { data: { features }, response: new Response(null, { status: 200 }) } as never;
}

describe('CapabilitiesStore', () => {
	let store: CapabilitiesStore;

	beforeEach(() => {
		store = new CapabilitiesStore();
	});

	afterEach(() => {
		store.reset();
		vi.restoreAllMocks();
	});

	it('starts fail-closed with all features disabled and loads enabled flags from /api/v1/system/capabilities', async () => {
		expect(store.loaded).toBe(false);
		expect(store.loading).toBe(false);
		expect(store.features).toEqual(DEFAULT_SYSTEM_FEATURES);
		expect(store.seerrIntegrationEnabled).toBe(false);
		expect(store.tautulliCompatApiEnabled).toBe(false);

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce(
			capabilitiesResponse({
				seerrIntegration: true,
				tautulliCompatApi: true,
				musicServers: true,
				liveTvServers: false
			})
		);

		await store.refresh();

		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/system/capabilities');
		expect(store.loaded).toBe(true);
		expect(store.loading).toBe(false);
		expect(store.seerrIntegrationEnabled).toBe(true);
		expect(store.tautulliCompatApiEnabled).toBe(true);

		// Subsequent refresh without force does not re-fetch
		await store.refresh();
		expect(getSpy).toHaveBeenCalledTimes(1);

		// Force refresh fetches updated flags
		getSpy.mockResolvedValueOnce(
			capabilitiesResponse({
				seerrIntegration: false,
				tautulliCompatApi: true,
				musicServers: false,
				liveTvServers: true
			})
		);
		await store.refresh(true);
		expect(getSpy).toHaveBeenCalledTimes(2);
		expect(store.seerrIntegrationEnabled).toBe(false);
		expect(store.tautulliCompatApiEnabled).toBe(true);

		// Reset restores fail-closed defaults
		store.reset();
		expect(store.loaded).toBe(false);
		expect(store.loading).toBe(false);
		expect(store.features).toEqual(DEFAULT_SYSTEM_FEATURES);
		expect(store.seerrIntegrationEnabled).toBe(false);
		expect(store.tautulliCompatApiEnabled).toBe(false);
	});

	it('deduplicates concurrent in-flight refresh calls', async () => {
		let resolveRequest!: (value: never) => void;
		const pending = new Promise<never>((resolve) => {
			resolveRequest = resolve;
		});
		const getSpy = vi.spyOn(api, 'GET').mockReturnValueOnce(pending);

		const p1 = store.refresh();
		const p2 = store.refresh();

		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(store.loading).toBe(true);

		resolveRequest(
			capabilitiesResponse({
				seerrIntegration: true,
				tautulliCompatApi: false,
				musicServers: false,
				liveTvServers: false
			})
		);
		await Promise.all([p1, p2]);

		expect(store.loading).toBe(false);
		expect(store.loaded).toBe(true);
		expect(store.seerrIntegrationEnabled).toBe(true);
	});

	it('ignores in-flight responses that finish after reset()', async () => {
		let resolveRequest!: (value: never) => void;
		const pending = new Promise<never>((resolve) => {
			resolveRequest = resolve;
		});
		vi.spyOn(api, 'GET').mockReturnValueOnce(pending);

		const request = store.refresh();
		store.reset();

		resolveRequest(
			capabilitiesResponse({
				seerrIntegration: true,
				tautulliCompatApi: true,
				musicServers: true,
				liveTvServers: true
			})
		);
		await request;

		expect(store.loaded).toBe(false);
		expect(store.features).toEqual(DEFAULT_SYSTEM_FEATURES);
	});

	it('stays fail-closed on malformed payloads and network errors', async () => {
		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce({ data: { features: { seerrIntegration: 'yes' } }, response: new Response(null, { status: 200 }) } as never)
			.mockRejectedValueOnce(new TypeError('Failed to fetch'));

		await store.refresh();
		expect(store.loaded).toBe(false);
		expect(store.features).toEqual(DEFAULT_SYSTEM_FEATURES);

		await store.refresh();
		expect(store.loaded).toBe(false);
		expect(store.loading).toBe(false);
		expect(store.features).toEqual(DEFAULT_SYSTEM_FEATURES);
	});
});
