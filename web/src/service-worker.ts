/// <reference types="@sveltejs/kit" />
/// <reference no-default-lib="true"/>
/// <reference lib="esnext" />
/// <reference lib="webworker" />

import { version } from '$app/env';
import { assets, immutable } from '$app/manifest';

const sw = self as unknown as ServiceWorkerGlobalScope;
const CACHE = `miru-shell-${version}`;

function normalizePath(path: string): string {
	return path.startsWith('/') ? path : `/${path}`;
}

const STATIC_ASSET_PATHS = new Set(
	assets.map((entry) => normalizePath(entry.path)).filter((path) => path !== '/index.html')
);
const IMMUTABLE_PATHS = new Set(immutable.map((entry) => normalizePath(entry.path)));
const PRECACHE_URLS = Array.from(new Set(['/index.html', ...STATIC_ASSET_PATHS]));

function isImmutablePath(pathname: string): boolean {
	return IMMUTABLE_PATHS.has(pathname) || pathname.startsWith('/_app/immutable/');
}

sw.addEventListener('install', (event) => {
	event.waitUntil(
		caches
			.open(CACHE)
			.then((cache) => cache.addAll(PRECACHE_URLS))
			.then(() => sw.skipWaiting())
	);
});

sw.addEventListener('activate', (event) => {
	event.waitUntil(
		caches
			.keys()
			.then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
			.then(() => sw.clients.claim())
	);
});

sw.addEventListener('fetch', (event) => {
	const req = event.request;
	if (req.method !== 'GET') return;

	const url = new URL(req.url);
	if (url.origin !== sw.location.origin) return;

	// Never intercept API calls, Tautulli compat routes, SSE streams, proxied artwork, or health probes
	if (
		url.pathname.startsWith('/api/') ||
		url.pathname.startsWith('/tautulli/') ||
		url.pathname === '/healthz' ||
		url.pathname === '/readyz'
	) {
		return;
	}

	// Cache-first with runtime populate for immutable hashed chunks (preserves route code-splitting)
	if (isImmutablePath(url.pathname)) {
		event.respondWith(
			caches.open(CACHE).then(async (cache) => {
				const cached = await cache.match(req);
				if (cached) return cached;
				const res = await fetch(req);
				if (res.ok) {
					event.waitUntil(cache.put(req, res.clone()).catch(() => {}));
				}
				return res;
			})
		);
		return;
	}

	// Cache-first for precached static shell assets (icons, manifest)
	if (STATIC_ASSET_PATHS.has(url.pathname) && req.mode !== 'navigate') {
		event.respondWith(
			caches.open(CACHE).then(async (cache) => {
				const cached = await cache.match(req);
				if (cached) return cached;
				const res = await fetch(req);
				if (res.ok) {
					event.waitUntil(cache.put(req, res.clone()).catch(() => {}));
				}
				return res;
			})
		);
		return;
	}

	// Network-first with offline /index.html shell fallback for navigations
	if (req.mode === 'navigate') {
		event.respondWith(
			fetch(req)
				.then((res) => {
					const contentType = res.headers.get('content-type') ?? '';
					if (res.ok && !res.redirected && contentType.includes('text/html')) {
						const clone = res.clone();
						event.waitUntil(
							caches
								.open(CACHE)
								.then((cache) => cache.put('/index.html', clone))
								.catch(() => {})
						);
					}
					return res;
				})
				.catch(async () => {
					const cache = await caches.open(CACHE);
					const fallback = (await cache.match('/index.html')) ?? (await caches.match('/index.html'));
					return fallback ?? new Response('Offline', { status: 503 });
				})
		);
	}
});
