import { afterAll, beforeAll, describe, expect, it } from 'bun:test';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { patchIndexHtml, patchStaticBundle } from '../overlay/patch-index.mjs';
import {
	canonicalizePathSegments,
	classifyDemoRequest,
	createDemoProxyHandler,
	DEMO_BACKUP_DOWNLOAD_MESSAGE,
	DEMO_PREFS_COOKIE,
	DEMO_READ_ONLY_MESSAGE,
	MAX_PROXY_BODY_BYTES
} from './server.mjs';

describe('demo read-only edge proxy', () => {
	let upstream;
	let proxy;
	const upstreamRequests = [];

	beforeAll(() => {
		upstream = Bun.serve({
			hostname: '127.0.0.1',
			port: 0,
			idleTimeout: 0,
			fetch(req) {
				const url = new URL(req.url);
				upstreamRequests.push({
					method: req.method,
					path: url.pathname,
					search: url.search,
					auth: req.headers.get('authorization'),
					apiKey: req.headers.get('x-api-key'),
					cookie: req.headers.get('cookie')
				});

				if (url.pathname === '/api/v1/streams/events') {
					const stream = new ReadableStream({
						start(controller) {
							controller.enqueue(new TextEncoder().encode('event: snapshot\ndata: {"streams":[]}\n\n'));
							controller.enqueue(new TextEncoder().encode('event: heartbeat\ndata: {}\n\n'));
							controller.close();
						}
					});
					return new Response(stream, {
						status: 200,
						headers: { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' }
					});
				}

				if (url.pathname === '/api/v1/auth/me/preferences') {
					return Response.json({
						theme: 'dark',
						palette: 'hononeko',
						timeFormat: '24h',
						dateFormat: 'iso',
						defaultStatsRange: '30d',
						relativeTimestamps: true,
						analyticsMetric: 'plays',
						motionPreference: 'system',
						smoothLiveProgress: true,
						showDashboardHighlights: true,
						timeZone: null,
						updatedAtMs: 1000
					});
				}

				return Response.json({ ok: true, method: req.method, path: url.pathname });
			}
		});

		const handler = createDemoProxyHandler({
			upstreamUrl: `http://127.0.0.1:${upstream.port}`
		});
		proxy = Bun.serve({
			hostname: '127.0.0.1',
			port: 0,
			idleTimeout: 0,
			maxRequestBodySize: MAX_PROXY_BODY_BYTES,
			fetch: handler
		});
	});

	afterAll(() => {
		proxy?.stop(true);
		upstream?.stop(true);
	});

	it('canonicalizes double slashes, dot segments, and percent-encoded segments', () => {
		expect(canonicalizePathSegments('//api/v1/admin/backups/snap-1/%64ownload')).toEqual([
			'api',
			'v1',
			'admin',
			'backups',
			'snap-1',
			'download'
		]);
		expect(canonicalizePathSegments('/api/v1/admin/backups/x/../snap-1//download/')).toEqual([
			'api',
			'v1',
			'admin',
			'backups',
			'snap-1',
			'download'
		]);
		expect(canonicalizePathSegments('/%61pi/v1/auth/oidc/login')).toEqual([
			'api',
			'v1',
			'auth',
			'oidc',
			'login'
		]);
	});

	it('blocks all mutating and file upload endpoints including URL bypass variants without touching upstream', async () => {
		const beforeCount = upstreamRequests.length;
		const base = `http://127.0.0.1:${proxy.port}`;

		const attacks = [
			{ method: 'POST', path: '/api/v1/admin/imports/tautulli', body: 'SQLite format 3\0evil' },
			{ method: 'POST', path: '//api/v1/admin/imports/tautulli', body: 'SQLite format 3\0evil' },
			{ method: 'POST', path: '/%61pi/v1/admin/imports/tautulli', body: 'SQLite format 3\0evil' },
			{ method: 'POST', path: '/api/v1/admin/imports/tautulli/uploads', body: '{"fileName":"x.db"}' },
			{ method: 'PUT', path: '//api/v1/admin/imports/tautulli/uploads/u1/chunks/0', body: 'chunk' },
			{ method: 'POST', path: '/api/v1/admin/imports/tautulli/api/jobs', body: '{}' },
			{ method: 'POST', path: '/api/v1/admin/imports/tracearr/inspect', body: '{}' },
			{ method: 'PUT', path: '/api/v1/auth/me/avatar', body: 'PNG' },
			{ method: 'PUT', path: '//api/v1/auth/me/avatar', body: 'PNG' },
			{ method: 'PUT', path: '/api/v1/admin/accounts/acc-1/avatar', body: 'PNG' },
			{ method: 'POST', path: '/api/v1/streams/sess-1/terminate' },
			{ method: 'PATCH', path: '/api/v1/admin/jobs/user_sync', body: '{}' },
			{ method: 'DELETE', path: '/api/v1/admin/webhooks/wh-1' },
			{ method: 'POST', path: '/tautulli/plex/api/v2' },
			{ method: 'POST', path: '/non-api-path' },
			{ method: 'PUT', path: '/api//v1/auth/me/preferences', body: '{"theme":"light"}' },
			{ method: 'PUT', path: '/%61pi/v1/auth/me/preferences', body: '{"theme":"light"}' },
			{ method: 'PROPFIND', path: '/api/v1/streams' }
		];

		expect(classifyDemoRequest('PUT', '//api/v1/auth/me/preferences').action).toBe('block');
		expect(classifyDemoRequest('POST', '//api/v1/admin/imports/tautulli').action).toBe('block');

		for (const attack of attacks) {
			const res = await fetch(`${base}${attack.path}`, {
				method: attack.method,
				body: attack.body
			});
			expect(res.status).toBe(403);
			expect(res.headers.get('content-type')).toContain('application/problem+json');
			const payload = await res.json();
			expect(payload.detail).toBe(DEMO_READ_ONLY_MESSAGE);
		}

		expect(upstreamRequests.length).toBe(beforeCount);
	});

	it('blocks backup downloads and OIDC/OAuth/QuickConnect GET paths including bypass variants', async () => {
		const beforeCount = upstreamRequests.length;
		const base = `http://127.0.0.1:${proxy.port}`;

		const backupPaths = [
			'/api/v1/admin/backups/snap-1/download',
			'//api/v1/admin/backups/snap-1/download',
			'/api/v1/admin/backups/snap-1//download/',
			'/api/v1/admin/backups/snap-1/%64ownload',
			'/api/v1/admin/backups/a/../snap-1/download'
		];
		for (const p of backupPaths) {
			const res = await fetch(`${base}${p}`);
			expect(res.status).toBe(403);
			expect((await res.json()).detail).toBe(DEMO_BACKUP_DOWNLOAD_MESSAGE);
		}

		const blockedSafePaths = [
			'/api/v1/auth/oidc/login',
			'//api/v1/auth/oidc/callback',
			'/%61pi/v1/admin/plex/oauth/poll/123',
			'/api/v1/admin/jellyfin/quick-connect//abc',
			'/metrics',
			'//metrics',
			'/tautulli/plex/api/v2'
		];
		for (const p of blockedSafePaths) {
			const res = await fetch(`${base}${p}`);
			expect(res.status).toBe(403);
			expect((await res.json()).detail).toBe(DEMO_READ_ONLY_MESSAGE);
		}

		expect(upstreamRequests.length).toBe(beforeCount);
	});

	it('rejects oversized 64 KiB upload payloads before any bytes reach upstream', async () => {
		const beforeCount = upstreamRequests.length;
		const base = `http://127.0.0.1:${proxy.port}`;
		const largePayload = new Uint8Array(64 * 1024).fill(0x41);

		for (const [method, p] of [
			['POST', '/api/v1/admin/imports/tautulli'],
			['PUT', '/api/v1/admin/imports/tautulli/uploads/u1/chunks/0'],
			['PUT', '/api/v1/auth/me/avatar']
		]) {
			const res = await fetch(`${base}${p}`, {
				method,
				headers: { 'Content-Type': 'application/octet-stream' },
				body: largePayload
			});
			expect([403, 413]).toContain(res.status);
		}

		expect(upstreamRequests.length).toBe(beforeCount);
	});

	it('strips Cookie, Authorization, and X-Api-Key headers before forwarding GET requests upstream', async () => {
		const base = `http://127.0.0.1:${proxy.port}`;
		const res = await fetch(`${base}/api/v1/streams`, {
			headers: {
				Cookie: 'miru_session=fake; miru_demo_prefs=abc',
				Authorization: 'Bearer fake-token',
				'X-Api-Key': 'fake-key'
			}
		});
		expect(res.status).toBe(200);
		const last = upstreamRequests[upstreamRequests.length - 1];
		expect(last.auth).toBeNull();
		expect(last.apiKey).toBeNull();
		expect(last.cookie).toBeNull();
	});

	it('serves per-visitor cookie-backed preferences on PUT/GET without forwarding PUT upstream', async () => {
		const base = `http://127.0.0.1:${proxy.port}`;

		// Without cookie, GET proxies upstream seeded defaults
		const initialRes = await fetch(`${base}/api/v1/auth/me/preferences`);
		expect(initialRes.status).toBe(200);
		expect((await initialRes.json()).theme).toBe('dark');

		const countBeforePut = upstreamRequests.length;
		const putRes = await fetch(`${base}/api/v1/auth/me/preferences`, {
			method: 'PUT',
			headers: { 'Content-Type': 'application/json' },
			body: JSON.stringify({
				theme: 'light',
				palette: 'catppuccin',
				timeFormat: '12h',
				timeZone: 'Asia/Tokyo',
				motionPreference: 'reduced'
			})
		});
		expect(putRes.status).toBe(200);
		const saved = await putRes.json();
		expect(saved.theme).toBe('light');
		expect(saved.palette).toBe('catppuccin');
		expect(saved.timeFormat).toBe('12h');
		expect(saved.timeZone).toBe('Asia/Tokyo');
		expect(saved.motionPreference).toBe('reduced');

		const setCookie = putRes.headers.get('set-cookie');
		expect(setCookie).toContain(`${DEMO_PREFS_COOKIE}=`);
		const cookiePair = setCookie.split(';')[0];

		// Subsequent GET with the cookie returns visitor's overrides without hitting upstream
		const getWithCookie = await fetch(`${base}/api/v1/auth/me/preferences`, {
			headers: { Cookie: cookiePair }
		});
		expect(getWithCookie.status).toBe(200);
		const reloaded = await getWithCookie.json();
		expect(reloaded.palette).toBe('catppuccin');
		expect(reloaded.timeZone).toBe('Asia/Tokyo');

		// Oversized preferences payload rejected with 413
		const tooLarge = await fetch(`${base}/api/v1/auth/me/preferences`, {
			method: 'PUT',
			headers: { 'Content-Type': 'application/json' },
			body: JSON.stringify({ theme: 'dark', pad: 'x'.repeat(5000) })
		});
		expect(tooLarge.status).toBe(413);

		// Upstream NEVER saw any PUT or cookie-backed GET
		expect(upstreamRequests.length).toBe(countBeforePut);
	});

	it('streams SSE events and proxies safe GET/HEAD reads + /proxy-healthz', async () => {
		const base = `http://127.0.0.1:${proxy.port}`;

		const health = await fetch(`${base}/proxy-healthz`);
		expect(health.status).toBe(200);

		const streams = await fetch(`${base}/api/v1/streams?foo=bar`);
		expect(streams.status).toBe(200);
		expect((await streams.json()).path).toBe('/api/v1/streams');

		const sse = await fetch(`${base}/api/v1/streams/events`);
		expect(sse.status).toBe(200);
		expect(sse.headers.get('content-type')).toContain('text/event-stream');
		const sseText = await sse.text();
		expect(sseText).toContain('event: snapshot');
		expect(sseText).toContain('event: heartbeat');
	});
});

describe('demo static overlay patcher', () => {
	it('injects external css/js without altering inline script blocks and writes .gz and .br', () => {
		const inlineScript = '<script>window.__miruInline = "untouched";</script>';
		const sampleHtml = `<!doctype html><html><head>${inlineScript}</head><body><div id="app"></div></body></html>`;

		const patched = patchIndexHtml(sampleHtml);
		expect(patched).toContain(inlineScript);
		expect(patched).toContain('<link rel="stylesheet" href="/demo-overlay.css" />');
		expect(patched).toContain('<script src="/demo-overlay.js" defer></script>');
		// Idempotent on second pass
		expect(patchIndexHtml(patched)).toBe(patched);

		const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-overlay-test-'));
		try {
			const inputHtml = path.join(tmpDir, 'index.html');
			const outDir = path.join(tmpDir, 'out');
			fs.writeFileSync(inputHtml, sampleHtml, 'utf8');

			const overlayDir = path.resolve(import.meta.dir, '../overlay');
			const result = patchStaticBundle({ inputHtmlPath: inputHtml, overlayDir, outputDir: outDir });
			expect(result.files).toHaveLength(9);

			const gzDecompressed = zlib.gunzipSync(fs.readFileSync(path.join(outDir, 'index.html.gz'))).toString('utf8');
			const brDecompressed = zlib
				.brotliDecompressSync(fs.readFileSync(path.join(outDir, 'index.html.br')))
				.toString('utf8');
			expect(gzDecompressed).toBe(patched);
			expect(brDecompressed).toBe(patched);
		} finally {
			fs.rmSync(tmpDir, { recursive: true, force: true });
		}
	});
});
