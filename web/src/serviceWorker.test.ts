import { afterEach, beforeEach, describe, expect, it, vi, type Mock, type MockInstance } from 'vitest';

let mockVersion = 'test-v1';
const mockAssets = [
	{ path: 'apple-touch-icon.png' },
	{ path: 'badge-96.png' },
	{ path: 'favicon.svg' },
	{ path: 'icon-192.png' },
	{ path: 'icon-512.png' },
	{ path: 'manifest.webmanifest' },
	{ path: '/favicon.svg' }
];
let mockImmutable = [
	{ path: '_app/immutable/entry/start.start1.js' },
	{ path: '_app/immutable/entry/app.app1.js' },
	{ path: '_app/immutable/entry/payload.pay1.js' },
	{ path: '_app/immutable/nodes/0.root0.js' },
	{ path: '_app/immutable/nodes/1.err1.js' },
	{ path: '_app/immutable/nodes/3.admin123.js' },
	{ path: '_app/immutable/assets/0.root0.css' },
	{ path: '_app/immutable/assets/app-core.core1.css' },
	{ path: '_app/immutable/assets/bits-ui.bits1.css' },
	{ path: '_app/immutable/assets/inter-latin-wght-normal.font1.woff2' },
	{ path: '_app/immutable/assets/inter-latin-ext-wght-normal.font2.woff2' },
	{ path: '_app/immutable/assets/MediaDetailsModal.modal1.css' },
	{ path: '_app/immutable/assets/2.dashboard.css' },
	{ path: '_app/immutable/chunks/svelte-rt.boot1.js' },
	{ path: '_app/immutable/chunks/layout-dep.boot2.js' },
	{ path: '_app/immutable/chunks/webhooks.def456.js' }
];
let mockIndexHtml = `<!doctype html>
<html>
<head>
	<link href="/_app/immutable/entry/start.start1.js" rel="modulepreload">
	<link href="/_app/immutable/chunks/svelte-rt.boot1.js" rel="modulepreload">
	<link href="/_app/immutable/entry/app.app1.js" rel="modulepreload">
	<link href="/_app/immutable/nodes/0.root0.js" rel="modulepreload">
	<link href="/_app/immutable/chunks/layout-dep.boot2.js" rel="modulepreload">
	<link href="/_app/immutable/assets/0.root0.css" rel="stylesheet">
	<link href="/_app/immutable/assets/MediaDetailsModal.modal1.css" rel="stylesheet">
</head>
<body><script>import("/_app/immutable/entry/start.start1.js");</script></body>
</html>`;

vi.mock('$app/env', () => ({
	get version() {
		return mockVersion;
	}
}));

vi.mock('$app/manifest', () => ({
	assets: mockAssets,
	get immutable() {
		return mockImmutable;
	}
}));

interface MockCache {
	entries: Map<string, Response>;
	addAll: Mock<(urls: string[]) => Promise<void>>;
	match: Mock<(req: RequestInfo | URL) => Promise<Response | undefined>>;
	put: Mock<(req: RequestInfo | URL, res: Response) => Promise<void>>;
}

function createMockCacheStorage(getIndexHtml: () => string) {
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
						const key = requestKey(url);
						const body = key === '/index.html' ? getIndexHtml() : `precached:${url}`;
						entries.set(
							key,
							new Response(body, {
								status: 200,
								headers: {
									'content-type': key.endsWith('.html')
										? 'text/html'
										: key.endsWith('.css')
											? 'text/css'
											: key.endsWith('.js')
												? 'application/javascript'
												: 'application/octet-stream'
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

	async function runLifecycle(type: 'install' | 'activate') {
		const ev = createExtendableEvent();
		for (const handler of listeners.get(type) ?? []) {
			handler(ev);
		}
		await ev.flush();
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

	async function loadServiceWorker() {
		vi.resetModules();
		listeners.clear();
		await import('./service-worker');
	}

	beforeEach(async () => {
		mockVersion = 'test-v1';
		mockImmutable = [
			{ path: '_app/immutable/entry/start.start1.js' },
			{ path: '_app/immutable/entry/app.app1.js' },
			{ path: '_app/immutable/entry/payload.pay1.js' },
			{ path: '_app/immutable/nodes/0.root0.js' },
			{ path: '_app/immutable/nodes/1.err1.js' },
			{ path: '_app/immutable/nodes/3.admin123.js' },
			{ path: '_app/immutable/assets/0.root0.css' },
			{ path: '_app/immutable/assets/app-core.core1.css' },
			{ path: '_app/immutable/assets/bits-ui.bits1.css' },
			{ path: '_app/immutable/assets/inter-latin-wght-normal.font1.woff2' },
			{ path: '_app/immutable/assets/inter-latin-ext-wght-normal.font2.woff2' },
			{ path: '_app/immutable/assets/MediaDetailsModal.modal1.css' },
			{ path: '_app/immutable/assets/2.dashboard.css' },
			{ path: '_app/immutable/chunks/svelte-rt.boot1.js' },
			{ path: '_app/immutable/chunks/layout-dep.boot2.js' },
			{ path: '_app/immutable/chunks/webhooks.def456.js' }
		];
		mockIndexHtml = `<!doctype html>
<html>
<head>
	<link href="/_app/immutable/entry/start.start1.js" rel="modulepreload">
	<link href="/_app/immutable/chunks/svelte-rt.boot1.js" rel="modulepreload">
	<link href="/_app/immutable/entry/app.app1.js" rel="modulepreload">
	<link href="/_app/immutable/nodes/0.root0.js" rel="modulepreload">
	<link href="/_app/immutable/chunks/layout-dep.boot2.js" rel="modulepreload">
	<link href="/_app/immutable/assets/0.root0.css" rel="stylesheet">
	<link href="/_app/immutable/assets/MediaDetailsModal.modal1.css" rel="stylesheet">
</head>
<body><script>import("/_app/immutable/entry/start.start1.js");</script></body>
</html>`;

		skipWaiting.mockClear();
		clientsClaim.mockClear();
		mockCaches = createMockCacheStorage(() => mockIndexHtml);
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

		await loadServiceWorker();
	});

	afterEach(() => {
		addEventListenerSpy.mockRestore();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
	});

	it('precaches /index.html, static assets, .woff2 fonts, and core + index-linked boot chunks while leaving lazy route chunks runtime-cached', async () => {
		await runLifecycle('install');

		const shellCache = mockCaches.store.get(`miru-shell-${mockVersion}`);
		const immutableCache = mockCaches.store.get(`miru-immutable-${mockVersion}`);
		expect(shellCache).toBeDefined();
		expect(immutableCache).toBeDefined();
		const shellPaths = Array.from(shellCache!.entries.keys());
		const immutablePaths = Array.from(immutableCache!.entries.keys());

		// Shell HTML + static assets
		expect(shellPaths).toContain('/index.html');
		expect(shellPaths).toContain('/apple-touch-icon.png');
		expect(shellPaths).toContain('/badge-96.png');
		expect(shellPaths).toContain('/favicon.svg');
		expect(shellPaths).toContain('/icon-192.png');
		expect(shellPaths).toContain('/icon-512.png');
		expect(shellPaths).toContain('/manifest.webmanifest');

		// Core boot immutable assets (entry/*, root layout 0, error boundary 1, root CSS, .woff2 fonts)
		expect(immutablePaths).toContain('/_app/immutable/entry/start.start1.js');
		expect(immutablePaths).toContain('/_app/immutable/entry/app.app1.js');
		expect(immutablePaths).toContain('/_app/immutable/entry/payload.pay1.js');
		expect(immutablePaths).toContain('/_app/immutable/nodes/0.root0.js');
		expect(immutablePaths).toContain('/_app/immutable/nodes/1.err1.js');
		expect(immutablePaths).toContain('/_app/immutable/assets/0.root0.css');
		expect(immutablePaths).toContain('/_app/immutable/assets/app-core.core1.css');
		expect(immutablePaths).toContain('/_app/immutable/assets/bits-ui.bits1.css');
		expect(immutablePaths).toContain('/_app/immutable/assets/inter-latin-wght-normal.font1.woff2');
		expect(immutablePaths).not.toContain('/_app/immutable/assets/inter-latin-ext-wght-normal.font2.woff2');

		// Opaque-hashed chunks & stylesheets modulepreloaded by /index.html
		expect(immutablePaths).toContain('/_app/immutable/chunks/svelte-rt.boot1.js');
		expect(immutablePaths).toContain('/_app/immutable/chunks/layout-dep.boot2.js');
		expect(immutablePaths).toContain('/_app/immutable/assets/MediaDetailsModal.modal1.css');

		// Heavy lazy route/admin/chart chunks remain runtime-cached to preserve code-splitting
		expect(immutablePaths).not.toContain('/_app/immutable/nodes/3.admin123.js');
		expect(immutablePaths).not.toContain('/_app/immutable/chunks/webhooks.def456.js');
		expect(immutablePaths).not.toContain('/_app/immutable/assets/2.dashboard.css');

		expect(skipWaiting).toHaveBeenCalledTimes(1);
	});

	it('serves /index.html and every boot JS/CSS asset offline immediately after first-visit install', async () => {
		const origin = self.location.origin;
		await runLifecycle('install');
		await runLifecycle('activate');

		// Simulate going offline right after first visit with zero prior runtime fetches
		fetchSpy.mockRejectedValue(new TypeError('Network offline'));

		const nav = dispatchFetch(makeRequest(`${origin}/history`, { mode: 'navigate' }));
		const navRes = await nav.response();
		expect(navRes?.status).toBe(200);
		expect(await navRes?.text()).toContain('/_app/immutable/entry/start.start1.js');

		for (const bootPath of [
			'/_app/immutable/entry/start.start1.js',
			'/_app/immutable/entry/app.app1.js',
			'/_app/immutable/nodes/0.root0.js',
			'/_app/immutable/nodes/1.err1.js',
			'/_app/immutable/chunks/svelte-rt.boot1.js',
			'/_app/immutable/chunks/layout-dep.boot2.js',
			'/_app/immutable/assets/0.root0.css',
			'/_app/immutable/assets/MediaDetailsModal.modal1.css'
		]) {
			const res = await dispatchFetch(makeRequest(`${origin}${bootPath}`)).response();
			expect(res?.status).toBe(200);
			expect(await res?.text()).toBe(`precached:${bootPath}`);
		}

		// Navigation attempted network-first once, while every boot asset hit cache directly
		expect(fetchSpy).toHaveBeenCalledTimes(1);
	});

	it('retains prior immutable chunk caches across deploys so open older tabs do not 404, while bounding retained generations', async () => {
		const origin = self.location.origin;

		// Install and activate v1, then runtime-cache a v1 lazy chunk
		await runLifecycle('install');
		await runLifecycle('activate');
		expect(mockCaches.store.has('miru-shell-test-v1')).toBe(true);
		expect(mockCaches.store.has('miru-immutable-test-v1')).toBe(true);

		const v1LazyUrl = `${origin}/_app/immutable/chunks/webhooks.def456.js`;
		fetchSpy.mockResolvedValueOnce(
			new Response('export const v1Lazy = true;', {
				status: 200,
				headers: { 'content-type': 'application/javascript' }
			})
		);
		const v1LazyRes = await dispatchFetch(makeRequest(v1LazyUrl)).response();
		expect(v1LazyRes?.status).toBe(200);
		expect(fetchSpy).toHaveBeenCalledTimes(1);

		// Simulate deploying v2 with new hashed boot chunks
		mockVersion = 'test-v2';
		mockImmutable = [
			{ path: '_app/immutable/entry/start.start2.js' },
			{ path: '_app/immutable/entry/app.app2.js' },
			{ path: '_app/immutable/nodes/0.root2.js' },
			{ path: '_app/immutable/nodes/1.err2.js' },
			{ path: '_app/immutable/assets/0.root2.css' },
			{ path: '_app/immutable/chunks/svelte-rt.boot2v2.js' },
			{ path: '_app/immutable/nodes/3.adminv2.js' }
		];
		mockIndexHtml = `<!doctype html>
<html>
<head>
	<link href="/_app/immutable/entry/start.start2.js" rel="modulepreload">
	<link href="/_app/immutable/chunks/svelte-rt.boot2v2.js" rel="modulepreload">
	<link href="/_app/immutable/entry/app.app2.js" rel="modulepreload">
	<link href="/_app/immutable/nodes/0.root2.js" rel="modulepreload">
	<link href="/_app/immutable/assets/0.root2.css" rel="stylesheet">
</head>
<body><script>import("/_app/immutable/entry/start.start2.js");</script></body>
</html>`;

		await loadServiceWorker();
		await runLifecycle('install');

		// During install, v1 caches are untouched while v2 boot shell is fully precached
		expect(mockCaches.store.has('miru-shell-test-v1')).toBe(true);
		expect(mockCaches.store.has('miru-shell-test-v2')).toBe(true);
		expect(mockCaches.store.has('miru-immutable-test-v2')).toBe(true);

		// Activate purges old shell HTML cache while retaining v1 immutable chunks for open tabs
		await runLifecycle('activate');
		expect(mockCaches.delete).toHaveBeenCalledWith('miru-shell-test-v1');
		expect(mockCaches.store.has('miru-shell-test-v1')).toBe(false);
		expect(mockCaches.store.has('miru-immutable-test-v1')).toBe(true);
		expect(clientsClaim).toHaveBeenCalledTimes(2);

		// Immediately going offline after v2 activation serves v2 HTML and every v2 boot asset from cache
		fetchSpy.mockRejectedValue(new TypeError('Network offline'));
		const navRes = await dispatchFetch(makeRequest(`${origin}/`, { mode: 'navigate' })).response();
		expect(navRes?.status).toBe(200);
		expect(await navRes?.text()).toContain('start.start2.js');

		for (const v2Boot of [
			'/_app/immutable/entry/start.start2.js',
			'/_app/immutable/entry/app.app2.js',
			'/_app/immutable/nodes/0.root2.js',
			'/_app/immutable/nodes/1.err2.js',
			'/_app/immutable/chunks/svelte-rt.boot2v2.js',
			'/_app/immutable/assets/0.root2.css'
		]) {
			const res = await dispatchFetch(makeRequest(`${origin}${v2Boot}`)).response();
			expect(res?.status).toBe(200);
			expect(await res?.text()).toBe(`precached:${v2Boot}`);
		}
		expect(
			mockCaches.store.get('miru-immutable-test-v2')?.entries.has('/_app/immutable/nodes/3.adminv2.js')
		).toBe(false);

		// An open v1 tab opening its lazy chunk still gets 200 from retained miru-immutable-test-v1
		const survivingLazy = await dispatchFetch(makeRequest(v1LazyUrl)).response();
		expect(survivingLazy?.status).toBe(200);
		expect(await survivingLazy?.text()).toBe('export const v1Lazy = true;');
		expect(fetchSpy).toHaveBeenCalledTimes(2);

		// Deploy v3 and v4: only current (v4) + 2 newest prior immutable caches (v2, v3) are kept; v1 is pruned
		for (const nextVer of ['test-v3', 'test-v4']) {
			mockVersion = nextVer;
			await loadServiceWorker();
			await runLifecycle('install');
			await runLifecycle('activate');
		}
		expect(mockCaches.store.has('miru-immutable-test-v1')).toBe(false);
		expect(mockCaches.store.has('miru-immutable-test-v2')).toBe(true);
		expect(mockCaches.store.has('miru-immutable-test-v3')).toBe(true);
		expect(mockCaches.store.has('miru-immutable-test-v4')).toBe(true);
	});

	it('purges stale shell caches in activate and claims clients', async () => {
		await mockCaches.open('miru-shell-old-v0');
		await mockCaches.open(`miru-shell-${mockVersion}`);
		await mockCaches.open(`miru-immutable-${mockVersion}`);

		await runLifecycle('activate');

		expect(mockCaches.delete).toHaveBeenCalledWith('miru-shell-old-v0');
		expect(mockCaches.delete).not.toHaveBeenCalledWith(`miru-shell-${mockVersion}`);
		expect(mockCaches.delete).not.toHaveBeenCalledWith(`miru-immutable-${mockVersion}`);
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
		const immutableCache = mockCaches.store.get(`miru-immutable-${mockVersion}`);
		expect(immutableCache?.entries.has('/_app/immutable/chunks/stale.000000.js')).toBe(false);

		// 4. SPA fallback text/html 200 (case-insensitive Content-Type) for a missing immutable chunk is never cached
		const htmlFallbackUrl = `${origin}/_app/immutable/chunks/spa-fallback.000000.js`;
		fetchSpy.mockResolvedValueOnce(
			new Response('<!doctype html><title>Miru</title>', {
				status: 200,
				headers: { 'content-type': 'text/html; charset=utf-8' }
			})
		);
		const fourth = await dispatchFetch(makeRequest(htmlFallbackUrl)).response();
		expect(fourth?.status).toBe(200);
		expect(immutableCache?.entries.has('/_app/immutable/chunks/spa-fallback.000000.js')).toBe(false);

		const upperHtmlFallbackUrl = `${origin}/_app/immutable/chunks/spa-fallback-upper.000000.js`;
		fetchSpy.mockResolvedValueOnce(
			new Response('<!doctype html><title>Miru</title>', {
				status: 200,
				headers: { 'content-type': 'TEXT/HTML; charset=utf-8' }
			})
		);
		const fifth = await dispatchFetch(makeRequest(upperHtmlFallbackUrl)).response();
		expect(fifth?.status).toBe(200);
		expect(immutableCache?.entries.has('/_app/immutable/chunks/spa-fallback-upper.000000.js')).toBe(false);

		// 5. latin-ext font subset is cached on demand via the immutable fetch handler
		const latinExtUrl = `${origin}/_app/immutable/assets/inter-latin-ext-wght-normal.font2.woff2`;
		fetchSpy.mockResolvedValueOnce(
			new Response('woff2-bytes', {
				status: 200,
				headers: { 'content-type': 'font/woff2' }
			})
		);
		const fontRes = await dispatchFetch(makeRequest(latinExtUrl)).response();
		expect(fontRes?.status).toBe(200);
		expect(immutableCache?.entries.has('/_app/immutable/assets/inter-latin-ext-wght-normal.font2.woff2')).toBe(true);
	});

	it('uses network-first for navigations, updates cached /index.html only for manifest-compatible HTML, and falls back offline', async () => {
		const origin = self.location.origin;
		await runLifecycle('install');

		// Offline navigation immediately falls back to precached /index.html
		fetchSpy.mockRejectedValueOnce(new TypeError('Failed to fetch'));
		const offline1 = dispatchFetch(makeRequest(`${origin}/libraries`, { mode: 'navigate' }));
		expect(offline1.intercepted).toBe(true);
		const offlineRes1 = await offline1.response();
		expect(offlineRes1?.status).toBe(200);
		expect(await offlineRes1?.text()).toContain('start.start1.js');

		// Online navigation returning a newer deploy's HTML (referencing unknown v2 chunks) does NOT poison v1 cache
		fetchSpy.mockResolvedValueOnce(
			new Response(
				'<!doctype html><link href="/_app/immutable/entry/start.future999.js" rel="modulepreload">',
				{
					status: 200,
					headers: { 'content-type': 'text/html; charset=utf-8' }
				}
			)
		);
		const newerDeploy = dispatchFetch(makeRequest(`${origin}/admin`, { mode: 'navigate' }));
		const newerDeployRes = await newerDeploy.response();
		expect(newerDeployRes?.status).toBe(200);
		expect(await newerDeployRes?.text()).toContain('start.future999.js');

		// Cached /index.html in v1 remains intact so offline boot still matches v1 cached chunks
		fetchSpy.mockRejectedValueOnce(new TypeError('Network offline'));
		const afterMismatched = await dispatchFetch(
			makeRequest(`${origin}/history`, { mode: 'navigate' })
		).response();
		expect(afterMismatched?.status).toBe(200);
		expect(await afterMismatched?.text()).toContain('start.start1.js');

		// Online navigation with manifest-compatible HTML updates cached /index.html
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

		// If cache is empty and offline, returns 503 Offline without a redundant global caches.match lookup
		mockCaches.store.clear();
		mockCaches.match.mockClear();
		fetchSpy.mockRejectedValueOnce(new TypeError('Network offline'));
		const emptyOffline = dispatchFetch(makeRequest(`${origin}/`, { mode: 'navigate' }));
		const emptyOfflineRes = await emptyOffline.response();
		expect(emptyOfflineRes?.status).toBe(503);
		expect(await emptyOfflineRes?.text()).toBe('Offline');
		expect(mockCaches.match).not.toHaveBeenCalled();
	});

	it('displays Web Push notifications with the full-color icon and monochrome status-bar badge', async () => {
		const showNotification = vi.fn(async () => {});
		Object.defineProperty(self, 'clients', {
			value: {
				claim: clientsClaim,
				matchAll: vi.fn(async () => [])
			},
			configurable: true
		});
		Object.defineProperty(self, 'registration', {
			value: { showNotification },
			configurable: true
		});

		const ev = createExtendableEvent();
		const pushEvent = {
			...ev,
			data: {
				json: () => ({
					id: 'notif-42',
					title: 'Import complete',
					detail: '42 plays imported',
					actionHref: '/admin?section=import'
				})
			}
		};
		for (const handler of listeners.get('push') ?? []) {
			handler(pushEvent);
		}
		await ev.flush();

		expect(showNotification).toHaveBeenCalledTimes(1);
		expect(showNotification).toHaveBeenCalledWith('Import complete', {
			body: '42 plays imported',
			icon: '/icon-192.png',
			badge: '/badge-96.png',
			tag: 'notif-42',
			silent: false,
			data: { href: '/admin?section=import' }
		});
	});

	it('displays forceVisible test pushes even when a same-origin Miru tab is visible', async () => {
		const showNotification = vi.fn(async () => {});
		const getNotifications = vi.fn(async () => []);
		Object.defineProperty(self, 'clients', {
			value: {
				claim: clientsClaim,
				matchAll: vi.fn(async () => [{ url: `${self.location.origin}/settings`, visibilityState: 'visible' }])
			},
			configurable: true
		});
		Object.defineProperty(self, 'registration', {
			value: { showNotification, getNotifications },
			configurable: true
		});

		const ev = createExtendableEvent();
		const pushEvent = {
			...ev,
			data: {
				json: () => ({
					id: 'miru-test-1',
					title: 'Miru Web Push active',
					detail: 'Background notifications will arrive here even when Miru is closed.',
					actionHref: '/settings#preferences',
					forceVisible: true
				})
			}
		};
		for (const handler of listeners.get('push') ?? []) {
			handler(pushEvent);
		}
		await ev.flush();

		expect(showNotification).toHaveBeenCalledTimes(1);
		expect(showNotification).toHaveBeenCalledWith('Miru Web Push active', {
			body: 'Background notifications will arrive here even when Miru is closed.',
			icon: '/icon-192.png',
			badge: '/badge-96.png',
			tag: 'miru-test-1',
			silent: false,
			data: { href: '/settings#preferences' }
		});
		expect(getNotifications).not.toHaveBeenCalled();
	});
});
