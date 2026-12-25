import { afterEach, beforeEach, describe, expect, it, vi, type Mock, type MockInstance } from 'vitest';

const mockVersion = 'test-v1';
const mockAssets = [
	{ path: 'apple-touch-icon.png' },
	{ path: 'favicon.svg' },
	{ path: 'icon-192.png' },
	{ path: 'icon-512.png' },
	{ path: 'manifest.webmanifest' },
	{ path: '/favicon.svg' }
];
const mockImmutable = [
	{ path: '_app/immutable/entry/app.abc123.js' },
	{ path: '_app/immutable/nodes/3.admin123.js' },
	{ path: '_app/immutable/chunks/webhooks.def456.js' }
];

vi.mock('$app/env', () => ({
	version: mockVersion
}));

vi.mock('$app/manifest', () => ({
	assets: mockAssets,
	immutable: mockImmutable
}));

interface MockCache {
	entries: Map<string, Response>;
	addAll: Mock<(urls: string[]) => Promise<void>>;
	match: Mock<(req: RequestInfo | URL) => Promise<Response | undefined>>;
	put: Mock<(req: RequestInfo | URL, res: Response) => Promise<void>>;
}

function createMockCacheStorage() {
	const store = new Map<string, MockCache>();

	function requestKey(input: RequestInfo | URL): string {
		if (typeof input === 'string') {
			return input.startsWith('http') ? new URL(input).pathname : input;
		}
		if (input instanceof URL) return input.pathname;
		return new URL(input.url).pathname;
	}

	function getOrCreate(name: string): MockCache {
		let cache = store.get(name);
		if (!cache) {
			const entries = new Map<string, Response>();
			cache = {
				entries,
				addAll: vi.fn(async (urls: string[]) => {
					for (const url of urls) {
						entries.set(
							requestKey(url),
							new Response(`precached:${url}`, {
								status: 200,
								headers: {
									'content-type': url.endsWith('.html') ? 'text/html' : 'application/octet-stream'
								}
							})
						);
					}
				}),
				match: vi.fn(async (req: RequestInfo | URL) => {
					const found = entries.get(requestKey(req));
					return found ? found.clone() : undefined;
				}),
				put: vi.fn(async (req: RequestInfo | URL, res: Response) => {
					entries.set(requestKey(req), res.clone());
				})
			};
			store.set(name, cache);
		}
		return cache;
	}

	const cacheStorage = {
		store,
		open: vi.fn(async (name: string) => getOrCreate(name)),
		keys: vi.fn(async () => Array.from(store.keys())),
		delete: vi.fn(async (name: string) => store.delete(name)),
		match: vi.fn(async (req: RequestInfo | URL) => {
			for (const cache of store.values()) {
				const found = await cache.match(req);
				if (found) return found;
			}
			return undefined;
		})
	};

	return cacheStorage;
}

describe('service-worker', () => {
	const listeners = new Map<string, Array<(event: unknown) => void>>();
	const skipWaiting = vi.fn(async () => {});
	const clientsClaim = vi.fn(async () => {});
	let mockCaches: ReturnType<typeof createMockCacheStorage>;
	let fetchSpy: Mock<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>;
	let addEventListenerSpy: MockInstance;

	function createExtendableEvent() {
		const pending: Promise<unknown>[] = [];
		return {
			waitUntil: vi.fn((promise: Promise<unknown>) => {
				pending.push(promise);
			}),
			async flush() {
				await Promise.all(pending);
			}
		};
	}

	function dispatchFetch(request: Request) {
		let responsePromise: Promise<Response> | null = null;
		const waitUntilPromises: Promise<unknown>[] = [];
		const event = {
			request,
			respondWith: vi.fn((res: Response | Promise<Response>) => {
				responsePromise = Promise.resolve(res);
			}),
			waitUntil: vi.fn((promise: Promise<unknown>) => {
				waitUntilPromises.push(promise);
			})
		};
		for (const handler of listeners.get('fetch') ?? []) {
			handler(event);
		}
		return {
			intercepted: responsePromise !== null,
			async response() {
				const res = responsePromise ? await responsePromise : null;
				await Promise.all(waitUntilPromises);
				return res;
			}
		};
	}

	function makeRequest(url: string, init: { method?: string; mode?: RequestMode } = {}): Request {
		const req = new Request(url, { method: init.method ?? 'GET' });
		if (init.mode) {
			Object.defineProperty(req, 'mode', { value: init.mode, configurable: true });
		}
		return req;
	}

	beforeEach(async () => {
		vi.resetModules();
		listeners.clear();
		skipWaiting.mockClear();
		clientsClaim.mockClear();
		mockCaches = createMockCacheStorage();
		fetchSpy = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>();

		vi.stubGlobal('caches', mockCaches);
		vi.stubGlobal('fetch', fetchSpy);
		Object.defineProperty(self, 'skipWaiting', { value: skipWaiting, configurable: true });
		Object.defineProperty(self, 'clients', {
			value: { claim: clientsClaim },
			configurable: true
		});

		addEventListenerSpy = vi
			.spyOn(self, 'addEventListener')
			.mockImplementation((type: string, listener: EventListenerOrEventListenerObject) => {
				if (typeof listener !== 'function') return;
				const list = listeners.get(type) ?? [];
				list.push(listener as (event: unknown) => void);
				listeners.set(type, list);
			});

		await import('./service-worker');
	});

	afterEach(() => {
		addEventListenerSpy.mockRestore();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
	});

	it('precaches /index.html and deduplicated static assets in install without downloading immutable chunks', async () => {
		const installEvent = createExtendableEvent();
		for (const handler of listeners.get('install') ?? []) {
			handler(installEvent);
		}
		await installEvent.flush();

		const cache = mockCaches.store.get(`miru-shell-${mockVersion}`);
		expect(cache).toBeDefined();
		expect(cache!.addAll).toHaveBeenCalledTimes(1);
		const precached = cache!.addAll.mock.calls[0][0] as string[];
		expect(precached).toEqual([
			'/index.html',
			'/apple-touch-icon.png',
			'/favicon.svg',
			'/icon-192.png',
			'/icon-512.png',
			'/manifest.webmanifest'
		]);
		expect(precached.some((url) => url.includes('/_app/immutable/'))).toBe(false);
		expect(skipWaiting).toHaveBeenCalledTimes(1);
	});

	it('purges stale caches in activate and claims clients', async () => {
		await mockCaches.open('miru-shell-old-v0');
		await mockCaches.open(`miru-shell-${mockVersion}`);

		const activateEvent = createExtendableEvent();
		for (const handler of listeners.get('activate') ?? []) {
			handler(activateEvent);
		}
		await activateEvent.flush();

		expect(mockCaches.delete).toHaveBeenCalledWith('miru-shell-old-v0');
		expect(mockCaches.delete).not.toHaveBeenCalledWith(`miru-shell-${mockVersion}`);
		expect(clientsClaim).toHaveBeenCalledTimes(1);
	});

	it('bypasses non-GET, cross-origin, API, Tautulli, and health probe requests', () => {
		const origin = self.location.origin;
		expect(dispatchFetch(makeRequest(`${origin}/api/v1/streams`, { method: 'POST' })).intercepted).toBe(false);
		expect(dispatchFetch(makeRequest('https://external.example.com/chunk.js')).intercepted).toBe(false);
		expect(dispatchFetch(makeRequest(`${origin}/api/v1/history`)).intercepted).toBe(false);
		expect(dispatchFetch(makeRequest(`${origin}/tautulli/home/api/v2`)).intercepted).toBe(false);
		expect(dispatchFetch(makeRequest(`${origin}/healthz`)).intercepted).toBe(false);
		expect(dispatchFetch(makeRequest(`${origin}/readyz`)).intercepted).toBe(false);
	});

	it('serves immutable chunks cache-first with runtime populate on ok responses and never caches 404s', async () => {
		const origin = self.location.origin;
		const chunkUrl = `${origin}/_app/immutable/chunks/webhooks.def456.js`;

		// 1. Cache miss -> fetches from network and caches res.clone()
		fetchSpy.mockResolvedValueOnce(
			new Response('export const ok = 1;', {
				status: 200,
				headers: { 'content-type': 'application/javascript' }
			})
		);
		const first = dispatchFetch(makeRequest(chunkUrl));
		expect(first.intercepted).toBe(true);
		const firstRes = await first.response();
		expect(firstRes?.status).toBe(200);
		expect(await firstRes?.text()).toBe('export const ok = 1;');
		expect(fetchSpy).toHaveBeenCalledTimes(1);

		// 2. Subsequent request -> served from cache with zero network calls
		const second = dispatchFetch(makeRequest(chunkUrl));
		const secondRes = await second.response();
		expect(secondRes?.status).toBe(200);
		expect(await secondRes?.text()).toBe('export const ok = 1;');
		expect(fetchSpy).toHaveBeenCalledTimes(1);

		// 3. Stale chunk 404 after upgrade -> returned without caching
		const missingChunkUrl = `${origin}/_app/immutable/chunks/stale.000000.js`;
		fetchSpy.mockResolvedValueOnce(new Response('Not found', { status: 404 }));
		const third = dispatchFetch(makeRequest(missingChunkUrl));
		const thirdRes = await third.response();
		expect(thirdRes?.status).toBe(404);
		const cache = mockCaches.store.get(`miru-shell-${mockVersion}`);
		expect(cache?.entries.has('/_app/immutable/chunks/stale.000000.js')).toBe(false);
	});

	it('uses network-first for navigations, updates cached /index.html on ok HTML, and falls back to /index.html offline', async () => {
		const origin = self.location.origin;

		// Install precaches /index.html
		const installEvent = createExtendableEvent();
		for (const handler of listeners.get('install') ?? []) {
			handler(installEvent);
		}
		await installEvent.flush();

		// Offline navigation immediately falls back to precached /index.html
		fetchSpy.mockRejectedValueOnce(new TypeError('Failed to fetch'));
		const offline1 = dispatchFetch(makeRequest(`${origin}/libraries`, { mode: 'navigate' }));
		expect(offline1.intercepted).toBe(true);
		const offlineRes1 = await offline1.response();
		expect(offlineRes1?.status).toBe(200);
		expect(await offlineRes1?.text()).toBe('precached:/index.html');

		// Online navigation returns fresh HTML and updates cached /index.html
		fetchSpy.mockResolvedValueOnce(
			new Response('<!doctype html><title>Miru Fresh</title>', {
				status: 200,
				headers: { 'content-type': 'text/html; charset=utf-8' }
			})
		);
		const online = dispatchFetch(makeRequest(`${origin}/admin`, { mode: 'navigate' }));
		const onlineRes = await online.response();
		expect(onlineRes?.status).toBe(200);
		expect(await onlineRes?.text()).toBe('<!doctype html><title>Miru Fresh</title>');

		// Subsequent offline navigation serves the updated /index.html
		fetchSpy.mockRejectedValueOnce(new TypeError('Network offline'));
		const offline2 = dispatchFetch(makeRequest(`${origin}/history`, { mode: 'navigate' }));
		const offlineRes2 = await offline2.response();
		expect(offlineRes2?.status).toBe(200);
		expect(await offlineRes2?.text()).toBe('<!doctype html><title>Miru Fresh</title>');

		// If cache is empty and offline, returns 503 Offline
		mockCaches.store.clear();
		fetchSpy.mockRejectedValueOnce(new TypeError('Network offline'));
		const emptyOffline = dispatchFetch(makeRequest(`${origin}/`, { mode: 'navigate' }));
		const emptyOfflineRes = await emptyOffline.response();
		expect(emptyOfflineRes?.status).toBe(503);
		expect(await emptyOfflineRes?.text()).toBe('Offline');
	});
});
