/// <reference types="@sveltejs/kit" />
/// <reference no-default-lib="true"/>
/// <reference lib="esnext" />
/// <reference lib="webworker" />

import { version } from '$app/env';
import { assets, immutable } from '$app/manifest';

const sw = self as unknown as ServiceWorkerGlobalScope;
const SHELL_CACHE_PREFIX = 'miru-shell-';
const IMMUTABLE_CACHE_PREFIX = 'miru-immutable-';
const SHELL_CACHE = `${SHELL_CACHE_PREFIX}${version}`;
const IMMUTABLE_CACHE = `${IMMUTABLE_CACHE_PREFIX}${version}`;
const MAX_RETAINED_PREV_IMMUTABLE_CACHES = 2;

function normalizePath(path: string): string {
	return path.startsWith('/') ? path : `/${path}`;
}

const STATIC_ASSET_PATHS = new Set(
	assets.map((entry) => normalizePath(entry.path)).filter((path) => path !== '/index.html')
);
const IMMUTABLE_PATHS = new Set(immutable.map((entry) => normalizePath(entry.path)));

const CORE_BOOT_IMMUTABLE_PATTERNS = [
	/^\/_app\/immutable\/entry\//,
	/^\/_app\/immutable\/nodes\/[01]\./,
	/^\/_app\/immutable\/assets\/(?:0|app-core|bits-ui)\./,
	/^\/_app\/immutable\/assets\/(?!.*latin-ext).*\.woff2$/,
	/^\/_app\/immutable\/chunks\/app-core[.-]/
];

const IMMUTABLE_HTML_REF_RE = /["'](?:\.?\/)?(_app\/immutable\/[^"'\s<>?#]+)["']/g;

function isImmutablePath(pathname: string): boolean {
	return IMMUTABLE_PATHS.has(pathname) || pathname.startsWith('/_app/immutable/');
}

function isCoreBootImmutablePath(pathname: string): boolean {
	return CORE_BOOT_IMMUTABLE_PATTERNS.some((pattern) => pattern.test(pathname));
}

function extractHtmlImmutablePaths(html: string): string[] {
	const found = new Set<string>();
	IMMUTABLE_HTML_REF_RE.lastIndex = 0;
	let match: RegExpExecArray | null;
	while ((match = IMMUTABLE_HTML_REF_RE.exec(html)) !== null) {
		found.add(normalizePath(match[1]));
	}
	return Array.from(found);
}

function isHtmlCompatibleWithManifest(html: string): boolean {
	const refs = extractHtmlImmutablePaths(html);
	return refs.every((path) => IMMUTABLE_PATHS.has(path));
}

const CORE_BOOT_IMMUTABLE_PATHS = Array.from(IMMUTABLE_PATHS).filter(isCoreBootImmutablePath);
const SHELL_PRECACHE_URLS = Array.from(new Set(['/index.html', ...STATIC_ASSET_PATHS]));
const IMMUTABLE_PRECACHE_SET = new Set(CORE_BOOT_IMMUTABLE_PATHS);

async function precacheAppShell(): Promise<void> {
	const [shellCache, immutableCache] = await Promise.all([
		caches.open(SHELL_CACHE),
		caches.open(IMMUTABLE_CACHE)
	]);
	await Promise.all([
		shellCache.addAll(SHELL_PRECACHE_URLS),
		CORE_BOOT_IMMUTABLE_PATHS.length > 0
			? immutableCache.addAll(CORE_BOOT_IMMUTABLE_PATHS)
			: Promise.resolve()
	]);

	const indexRes = await shellCache.match('/index.html');
	if (!indexRes) return;

	const html = await indexRes.text();
	const extraBootUrls = extractHtmlImmutablePaths(html).filter(
		(path) => IMMUTABLE_PATHS.has(path) && !IMMUTABLE_PRECACHE_SET.has(path)
	);
	if (extraBootUrls.length > 0) {
		await immutableCache.addAll(extraBootUrls);
	}
}

function cacheFirstShell(event: FetchEvent, req: Request): Promise<Response> {
	return caches.open(SHELL_CACHE).then(async (cache) => {
		const cached = await cache.match(req);
		if (cached) return cached;
		const res = await fetch(req);
		if (res.ok) {
			event.waitUntil(cache.put(req, res.clone()).catch(() => {}));
		}
		return res;
	});
}

function cacheFirstImmutable(event: FetchEvent, req: Request): Promise<Response> {
	return caches.open(IMMUTABLE_CACHE).then(async (currentCache) => {
		const cached = await currentCache.match(req);
		if (cached) return cached;

		// Check retained prior deploy immutable caches so open older tabs never 404 on lazy chunks.
		const keys = await caches.keys();
		const priorImmutableKeys = keys
			.filter((k) => k.startsWith(IMMUTABLE_CACHE_PREFIX) && k !== IMMUTABLE_CACHE)
			.reverse();
		for (const key of priorImmutableKeys) {
			const priorCache = await caches.open(key);
			const priorHit = await priorCache.match(req);
			if (priorHit) return priorHit;
		}

		const res = await fetch(req);
		const contentType = res.headers.get('content-type') ?? '';
		if (res.ok && !contentType.toLowerCase().includes('text/html')) {
			event.waitUntil(currentCache.put(req, res.clone()).catch(() => {}));
		}
		return res;
	});
}

sw.addEventListener('install', (event) => {
	event.waitUntil(precacheAppShell().then(() => sw.skipWaiting()));
});

sw.addEventListener('activate', (event) => {
	event.waitUntil(
		caches
			.keys()
			.then((keys) => {
				const prevImmutableKeys = keys.filter(
					(k) => k.startsWith(IMMUTABLE_CACHE_PREFIX) && k !== IMMUTABLE_CACHE
				);
				const keepKeys = new Set<string>([
					SHELL_CACHE,
					IMMUTABLE_CACHE,
					...prevImmutableKeys.slice(-MAX_RETAINED_PREV_IMMUTABLE_CACHES)
				]);
				return Promise.all(keys.filter((k) => !keepKeys.has(k)).map((k) => caches.delete(k)));
			})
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

	// Cache-first with runtime populate for immutable hashed chunks (preserves lazy route code-splitting
	// and falls back to retained prior deploy immutable caches for already-open tabs)
	if (isImmutablePath(url.pathname)) {
		event.respondWith(cacheFirstImmutable(event, req));
		return;
	}

	// Cache-first for precached static shell assets (icons, manifest)
	if (STATIC_ASSET_PATHS.has(url.pathname) && req.mode !== 'navigate') {
		event.respondWith(cacheFirstShell(event, req));
		return;
	}

	// Network-first with offline /index.html shell fallback for navigations
	if (req.mode === 'navigate') {
		event.respondWith(
			fetch(req)
				.then((res) => {
					const contentType = res.headers.get('content-type') ?? '';
					if (res.ok && !res.redirected && contentType.includes('text/html')) {
						const cloneForCheck = res.clone();
						const cloneForCache = res.clone();
						event.waitUntil(
							cloneForCheck
								.text()
								.then(async (html) => {
									if (!isHtmlCompatibleWithManifest(html)) return;
									const cache = await caches.open(SHELL_CACHE);
									await cache.put('/index.html', cloneForCache);
								})
								.catch(() => {})
						);
					}
					return res;
				})
				.catch(async () => {
					const cache = await caches.open(SHELL_CACHE);
					const fallback = await cache.match('/index.html');
					return fallback ?? new Response('Offline', { status: 503 });
				})
		);
	}
});

function sanitizeNotificationHref(raw: unknown): string | null {
	if (typeof raw !== 'string') return null;
	if (
		!raw.startsWith('/') ||
		raw.startsWith('//') ||
		raw.startsWith('/\\') ||
		/[\s\u0000-\u001f\u007f\\]/.test(raw)
	) {
		return null;
	}
	return raw;
}

function isSameOriginClient(client: Client): boolean {
	try {
		return new URL(client.url).origin === sw.location.origin;
	} catch {
		return false;
	}
}

function requiresShowNotificationOnVisibleTab(): boolean {
	const ua = typeof navigator !== 'undefined' ? navigator.userAgent : '';
	if (/iPhone|iPad|iPod/i.test(ua)) return true;
	const isChromium = /\b(?:Chrome|Chromium|Edg|OPR)\//.test(ua);
	return !isChromium;
}

sw.addEventListener('push', (event) => {
	let payload: {
		id?: unknown;
		title?: unknown;
		detail?: unknown;
		actionHref?: unknown;
		forceVisible?: unknown;
	} | null = null;
	try {
		payload = event.data ? (event.data.json() as typeof payload) : null;
	} catch {
		const text = event.data?.text()?.trim();
		if (text) {
			payload = { title: text };
		}
	}

	const title =
		typeof payload?.title === 'string' && payload.title.trim()
			? payload.title.trim()
			: 'Miru notification';
	const detail = typeof payload?.detail === 'string' && payload.detail.trim() ? payload.detail.trim() : undefined;
	const tag = typeof payload?.id === 'string' && payload.id.trim() ? payload.id.trim() : 'miru-push';
	const href = sanitizeNotificationHref(payload?.actionHref);
	const forceVisible = payload?.forceVisible === true;

	event.waitUntil(
		sw.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(async (clients) => {
			// Skip OS banner on Chromium when a visible Miru tab is handling in-app feedback,
			// unless the push explicitly asks to stay visible (e.g. Settings end-to-end test push).
			// On WebKit/Safari/iOS and Firefox, `userVisibleOnly: true` requires calling
			// `showNotification()` on every push to avoid permanent subscription revocation;
			// close it immediately afterward so visible tabs don't accumulate stale banners.
			const hasVisibleTab = clients.some(
				(client) => isSameOriginClient(client) && client.visibilityState === 'visible'
			);
			const suppressVisibleBanner = hasVisibleTab && !forceVisible;
			if (suppressVisibleBanner && !requiresShowNotificationOnVisibleTab()) return;

			await sw.registration.showNotification(title, {
				body: detail,
				icon: '/icon-192.png',
				badge: '/badge-96.png',
				tag,
				silent: suppressVisibleBanner,
				data: href ? { href } : undefined
			});

			if (suppressVisibleBanner && typeof sw.registration.getNotifications === 'function') {
				const open = await sw.registration.getNotifications({ tag }).catch(() => []);
				for (const item of open) {
					item.close();
				}
			}
		})
	);
});

sw.addEventListener('notificationclick', (event) => {
	event.notification.close();
	const href = sanitizeNotificationHref((event.notification.data as { href?: unknown } | undefined)?.href);

	event.waitUntil(
		sw.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(async (clients) => {
			for (const client of clients) {
				if (!isSameOriginClient(client)) continue;
				if ('focus' in client) {
					try {
						await client.focus();
					} catch {
						continue;
					}
				}
				if (href) {
					client.postMessage({ type: 'miru:navigate', href });
				}
				return;
			}
			if (sw.clients.openWindow) {
				await sw.clients.openWindow(href ?? '/');
			}
		})
	);
});
