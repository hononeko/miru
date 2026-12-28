import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
	CHUNK_RELOAD_COOLDOWN_MS,
	CHUNK_RELOAD_STORAGE_KEY,
	handleError,
	isChunkLoadError
} from './hooks.client';

describe('hooks.client chunk recovery', () => {
	const reloadSpy = vi.fn();

	beforeEach(() => {
		sessionStorage.clear();
		reloadSpy.mockClear();
		vi.stubGlobal('location', { ...window.location, reload: reloadSpy });
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
		sessionStorage.clear();
	});

	it('recognizes dynamic import and CSS preload failures across browsers', () => {
		expect(isChunkLoadError(new TypeError('Failed to fetch dynamically imported module: /_app/x.js'))).toBe(true);
		expect(isChunkLoadError(new Error('Importing a module script failed.'))).toBe(true);
		expect(isChunkLoadError(new Error('error loading dynamically imported module: https://x/y.js'))).toBe(true);
		expect(isChunkLoadError({ message: 'Unable to preload CSS for /_app/immutable/assets/x.css' })).toBe(true);
		expect(isChunkLoadError('Failed to fetch dynamically imported module')).toBe(true);

		expect(isChunkLoadError(new Error('Internal Server Error'))).toBe(false);
		expect(isChunkLoadError(new TypeError('Cannot read properties of undefined'))).toBe(false);
		expect(isChunkLoadError(null)).toBe(false);
		expect(isChunkLoadError({})).toBe(false);
	});

	it('reloads once on chunk error and suppresses repeat reloads during the cooldown window', () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date('2026-12-28T12:00:00Z'));

		const event = {
			params: {},
			route: { id: '/history' as const },
			url: new URL('http://localhost/history')
		};

		const first = handleError({
			kind: 'unknown',
			error: new TypeError('Failed to fetch dynamically imported module: /_app/chunk.js'),
			event
		});
		expect(reloadSpy).toHaveBeenCalledTimes(1);
		expect(sessionStorage.getItem(CHUNK_RELOAD_STORAGE_KEY)).toBe(String(Date.now()));
		expect(first).toEqual({
			message: 'Miru was updated. Reloading to load the latest version…'
		});

		// Second failure inside cooldown must NOT reload again
		vi.advanceTimersByTime(CHUNK_RELOAD_COOLDOWN_MS - 1_000);
		const second = handleError({
			kind: 'unknown',
			error: new TypeError('Failed to fetch dynamically imported module: /_app/chunk.js'),
			event
		});
		expect(reloadSpy).toHaveBeenCalledTimes(1);
		expect(second).toEqual({
			message: "Couldn't load the updated page assets. Please reload the page to finish updating."
		});

		// After cooldown expires, a later deploy chunk failure may trigger one fresh reload
		vi.advanceTimersByTime(2_000);
		handleError({
			kind: 'unknown',
			error: new TypeError('Importing a module script failed.'),
			event
		});
		expect(reloadSpy).toHaveBeenCalledTimes(2);
	});

	it('does not reload when sessionStorage throws or for non-chunk errors', () => {
		const event = {
			params: {},
			route: { id: '/history' as const },
			url: new URL('http://localhost/history')
		};

		expect(
			handleError({
				kind: 'unknown',
				error: new Error('Something unrelated broke'),
				event
			})
		).toBeUndefined();
		expect(reloadSpy).not.toHaveBeenCalled();

		vi.spyOn(window.sessionStorage, 'getItem').mockImplementation(() => {
			throw new DOMException('Blocked', 'SecurityError');
		});
		const blocked = handleError({
			kind: 'unknown',
			error: new TypeError('Failed to fetch dynamically imported module: /_app/chunk.js'),
			event
		});
		expect(reloadSpy).not.toHaveBeenCalled();
		expect(blocked).toEqual({
			message: "Couldn't load the updated page assets. Please reload the page to finish updating."
		});
	});
});
