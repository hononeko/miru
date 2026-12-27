#!/usr/bin/env bun
/**
 * Fail-closed read-only Demo Edge Proxy for Miru.
 *
 * Sits in front of an unmodified Miru container (which is kept internal-only):
 *  - Allows only safe HTTP methods (`GET`, `HEAD`, `OPTIONS`) upstream to Miru.
 *  - Rejects every mutating/upload request (`POST`, `PUT`, `PATCH`, `DELETE`, or custom methods)
 *    with RFC 7807 `403 Forbidden` before any request body touches Miru (with an 8 KiB engine cap).
 *  - Canonicalizes decoded path segments (collapsing `//`, `%XX`, `.`/`..`) to block backup archive
 *    downloads and OIDC/OAuth/Quick Connect flows even on safe methods.
 *  - Handles `GET`/`PUT /api/v1/auth/me/preferences` locally via a per-visitor `HttpOnly` cookie so
 *    demo visitors can test themes, palettes, timezones, and display settings with zero Miru code
 *    changes and zero upstream writes.
 *  - Streams SSE (`/api/v1/streams/events`) and precompressed static assets transparently.
 */

export const DEMO_READ_ONLY_MESSAGE =
	'Demo mode is read-only — changes are disabled on this public preview.';
export const DEMO_BACKUP_DOWNLOAD_MESSAGE =
	'Database backup downloads are disabled in demo mode.';

export const DEMO_PREFS_COOKIE = 'miru_demo_prefs';
export const MAX_PREFS_BODY_BYTES = 4096;
export const MAX_PROXY_BODY_BYTES = 8192;

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);
const ALLOWED_THEMES = new Set(['system', 'dark', 'light']);
const ALLOWED_PALETTES = new Set([
	'hononeko',
	'monochrome',
	'oled-cobalt',
	'kintsugi',
	'catppuccin',
	'nord',
	'gruvbox',
	'rose-pine'
]);
const ALLOWED_TIME_FORMATS = new Set(['24h', '12h']);
const ALLOWED_DATE_FORMATS = new Set(['iso', 'mdy', 'dmy']);
const ALLOWED_STATS_RANGES = new Set(['7d', '30d', '90d', 'all']);
const ALLOWED_ANALYTICS_METRICS = new Set(['plays', 'duration']);
const ALLOWED_MOTION_PREFERENCES = new Set(['system', 'full', 'reduced']);

const BLOCKED_SAFE_PREFIXES = [
	['api', 'v1', 'auth', 'oidc'],
	['api', 'v1', 'admin', 'plex', 'oauth'],
	['api', 'v1', 'admin', 'jellyfin', 'quick-connect'],
	['tautulli'],
	['metrics']
];
const BACKUP_PREFIX = ['api', 'v1', 'admin', 'backups'];
const PREFS_SEGMENTS = ['api', 'v1', 'auth', 'me', 'preferences'];

const HOP_BY_HOP_HEADERS = new Set([
	'connection',
	'keep-alive',
	'proxy-authenticate',
	'proxy-authorization',
	'proxy-connection',
	'te',
	'trailer',
	'trailers',
	'transfer-encoding',
	'upgrade',
	'host'
]);

export const DEFAULT_DEMO_PREFERENCES = Object.freeze({
	theme: 'system',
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
	updatedAtMs: null
});

/**
 * Splits `rawPath` on `/`, drops empty segments, percent-decodes each segment, and collapses
 * `.` / `..` segments identically to Ktor routing + RFC 3986 path normalization.
 */
export function canonicalizePathSegments(rawPath) {
	const resolved = [];
	const pathname = String(rawPath ?? '').split('?')[0].trim();
	for (const rawSegment of pathname.split('/')) {
		if (!rawSegment) continue;
		let decoded = rawSegment;
		try {
			decoded = decodeURIComponent(rawSegment);
		} catch {
			decoded = rawSegment;
		}
		if (decoded === '' || decoded === '.') continue;
		if (decoded === '..') {
			if (resolved.length > 0) resolved.pop();
			continue;
		}
		resolved.push(decoded);
	}
	return resolved;
}

function segmentsEqual(a, b) {
	if (a.length !== b.length) return false;
	for (let i = 0; i < a.length; i++) {
		if (a[i] !== b[i]) return false;
	}
	return true;
}

function segmentsStartWith(segments, prefix) {
	if (segments.length < prefix.length) return false;
	for (let i = 0; i < prefix.length; i++) {
		if (segments[i] !== prefix[i]) return false;
	}
	return true;
}

function isBackupDownload(segments) {
	return (
		segments.length === 6 &&
		segmentsStartWith(segments, BACKUP_PREFIX) &&
		segments[5] === 'download'
	);
}

export function problemResponse(status, title, detail, extraHeaders = {}) {
	const body = JSON.stringify({
		type: 'about:blank',
		title,
		status,
		detail
	});
	return new Response(body, {
		status,
		headers: {
			'Content-Type': 'application/problem+json',
			'Cache-Control': 'no-store',
			'X-Content-Type-Options': 'nosniff',
			...extraHeaders
		}
	});
}

function isValidTimeZone(tz) {
	if (typeof tz !== 'string') return false;
	const trimmed = tz.trim();
	if (!trimmed || trimmed.length > 64) return false;
	try {
		Intl.DateTimeFormat(undefined, { timeZone: trimmed });
		return true;
	} catch {
		return false;
	}
}

export function normalizeDemoPreferences(raw, base = DEFAULT_DEMO_PREFERENCES) {
	const input = raw && typeof raw === 'object' ? raw : {};
	let timeZone = base.timeZone;
	if ('timeZone' in input) {
		if (input.timeZone === null || (typeof input.timeZone === 'string' && input.timeZone.trim() === '')) {
			timeZone = null;
		} else if (isValidTimeZone(input.timeZone)) {
			timeZone = input.timeZone.trim();
		}
	}
	return {
		theme: ALLOWED_THEMES.has(input.theme) ? input.theme : base.theme,
		palette: ALLOWED_PALETTES.has(input.palette) ? input.palette : base.palette,
		timeFormat: ALLOWED_TIME_FORMATS.has(input.timeFormat) ? input.timeFormat : base.timeFormat,
		dateFormat: ALLOWED_DATE_FORMATS.has(input.dateFormat) ? input.dateFormat : base.dateFormat,
		defaultStatsRange: ALLOWED_STATS_RANGES.has(input.defaultStatsRange)
			? input.defaultStatsRange
			: base.defaultStatsRange,
		relativeTimestamps:
			typeof input.relativeTimestamps === 'boolean'
				? input.relativeTimestamps
				: base.relativeTimestamps,
		analyticsMetric: ALLOWED_ANALYTICS_METRICS.has(input.analyticsMetric)
			? input.analyticsMetric
			: base.analyticsMetric,
		motionPreference: ALLOWED_MOTION_PREFERENCES.has(input.motionPreference)
			? input.motionPreference
			: base.motionPreference,
		smoothLiveProgress:
			typeof input.smoothLiveProgress === 'boolean'
				? input.smoothLiveProgress
				: base.smoothLiveProgress,
		showDashboardHighlights:
			typeof input.showDashboardHighlights === 'boolean'
				? input.showDashboardHighlights
				: base.showDashboardHighlights,
		timeZone,
		updatedAtMs: typeof input.updatedAtMs === 'number' ? input.updatedAtMs : base.updatedAtMs
	};
}

function readPreferencesCookie(cookieHeader) {
	if (!cookieHeader) return null;
	for (const part of cookieHeader.split(';')) {
		const idx = part.indexOf('=');
		if (idx <= 0) continue;
		const name = part.slice(0, idx).trim();
		if (name !== DEMO_PREFS_COOKIE) continue;
		const value = part.slice(idx + 1).trim();
		if (!value || value.length > MAX_PREFS_BODY_BYTES) return null;
		try {
			const json = Buffer.from(value, 'base64url').toString('utf8');
			const parsed = JSON.parse(json);
			return normalizeDemoPreferences(parsed);
		} catch {
			return null;
		}
	}
	return null;
}

function buildPreferencesCookieHeader(prefs, isSecure) {
	const encoded = Buffer.from(JSON.stringify(prefs), 'utf8').toString('base64url');
	const parts = [
		`${DEMO_PREFS_COOKIE}=${encoded}`,
		'Path=/',
		'SameSite=Lax',
		'HttpOnly',
		'Max-Age=2592000'
	];
	if (isSecure) parts.push('Secure');
	return parts.join('; ');
}

async function readBoundedText(req, maxBytes) {
	const declared = req.headers.get('content-length');
	if (declared !== null) {
		const parsed = Number(declared);
		if (Number.isFinite(parsed) && parsed > maxBytes) {
			return { tooLarge: true, text: '' };
		}
	}
	if (!req.body) return { tooLarge: false, text: '' };
	const reader = req.body.getReader();
	const chunks = [];
	let total = 0;
	try {
		while (true) {
			const { done, value } = await reader.read();
			if (done) break;
			if (!value) continue;
			total += value.byteLength;
			if (total > maxBytes) {
				await reader.cancel().catch(() => {});
				return { tooLarge: true, text: '' };
			}
			chunks.push(value);
		}
	} finally {
		reader.releaseLock();
	}
	return { tooLarge: false, text: Buffer.concat(chunks).toString('utf8') };
}

function isSecureRequest(req, url) {
	const xfProto = req.headers.get('x-forwarded-proto');
	if (xfProto) {
		const last = xfProto.split(',').pop()?.trim().toLowerCase();
		if (last === 'https') return true;
	}
	return url.protocol === 'https:';
}

async function handleLocalPreferencesPut(req, url) {
	const { tooLarge, text } = await readBoundedText(req, MAX_PREFS_BODY_BYTES);
	if (tooLarge) {
		return problemResponse(
			413,
			'Payload Too Large',
			`Preferences payload exceeds ${MAX_PREFS_BODY_BYTES} bytes.`
		);
	}
	let body;
	try {
		body = text.trim() ? JSON.parse(text) : {};
	} catch {
		return problemResponse(400, 'Bad Request', 'Request body must be valid JSON.');
	}
	if (!body || typeof body !== 'object' || Array.isArray(body)) {
		return problemResponse(400, 'Bad Request', 'Preferences payload must be a JSON object.');
	}
	const existing = readPreferencesCookie(req.headers.get('cookie')) ?? DEFAULT_DEMO_PREFERENCES;
	const saved = normalizeDemoPreferences({ ...body, updatedAtMs: Date.now() }, existing);
	const setCookie = buildPreferencesCookieHeader(saved, isSecureRequest(req, url));
	return new Response(JSON.stringify(saved), {
		status: 200,
		headers: {
			'Content-Type': 'application/json',
			'Cache-Control': 'no-store',
			'X-Content-Type-Options': 'nosniff',
			'Set-Cookie': setCookie
		}
	});
}

function buildUpstreamHeaders(req, url) {
	const headers = new Headers();
	for (const [key, value] of req.headers.entries()) {
		const lower = key.toLowerCase();
		if (HOP_BY_HOP_HEADERS.has(lower)) continue;
		// Strip proxy-only demo preferences cookie and caller credentials so upstream never sees them
		if (lower === 'cookie' || lower === 'authorization' || lower === 'x-api-key') continue;
		headers.set(key, value);
	}
	const originalHost = req.headers.get('host');
	if (originalHost) headers.set('x-forwarded-host', originalHost);
	const existingProto = req.headers.get('x-forwarded-proto');
	headers.set('x-forwarded-proto', existingProto ?? url.protocol.replace(/:$/, ''));
	return headers;
}

function buildDownstreamHeaders(upstreamHeaders) {
	const headers = new Headers();
	for (const [key, value] of upstreamHeaders.entries()) {
		const lower = key.toLowerCase();
		if (HOP_BY_HOP_HEADERS.has(lower)) continue;
		headers.append(key, value);
	}
	return headers;
}

/**
 * Evaluates whether an incoming request is blocked by the read-only demo policy.
 * Returns `{ action: 'allow' | 'local-prefs-put' | 'local-prefs-get' | 'block', ... }`.
 */
export function classifyDemoRequest(method, rawPathname) {
	const upperMethod = String(method ?? 'GET').toUpperCase();
	const segments = canonicalizePathSegments(rawPathname);

	if (upperMethod === 'PUT' && rawPathname.trim() === '/api/v1/auth/me/preferences') {
		return { action: 'local-prefs-put', segments };
	}

	if (!SAFE_METHODS.has(upperMethod)) {
		return {
			action: 'block',
			status: 403,
			title: 'Forbidden',
			detail: DEMO_READ_ONLY_MESSAGE,
			segments
		};
	}

	if (isBackupDownload(segments)) {
		return {
			action: 'block',
			status: 403,
			title: 'Forbidden',
			detail: DEMO_BACKUP_DOWNLOAD_MESSAGE,
			segments
		};
	}

	if (BLOCKED_SAFE_PREFIXES.some((prefix) => segmentsStartWith(segments, prefix))) {
		return {
			action: 'block',
			status: 403,
			title: 'Forbidden',
			detail: DEMO_READ_ONLY_MESSAGE,
			segments
		};
	}

	if (upperMethod === 'GET' && segmentsEqual(segments, PREFS_SEGMENTS)) {
		return { action: 'local-prefs-get', segments };
	}

	return { action: 'allow', segments };
}

export function createDemoProxyHandler({ upstreamUrl, fetchImpl = fetch }) {
	const normalizedUpstream = upstreamUrl.replace(/\/+$/, '');

	return async function handleRequest(req) {
		const url = new URL(req.url);
		if (url.pathname === '/proxy-healthz' && (req.method === 'GET' || req.method === 'HEAD')) {
			return new Response(JSON.stringify({ status: 'ok' }), {
				status: 200,
				headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }
			});
		}

		const decision = classifyDemoRequest(req.method, url.pathname);
		if (decision.action === 'block') {
			return problemResponse(decision.status, decision.title, decision.detail);
		}
		if (decision.action === 'local-prefs-put') {
			return handleLocalPreferencesPut(req, url);
		}
		if (decision.action === 'local-prefs-get') {
			const cookiePrefs = readPreferencesCookie(req.headers.get('cookie'));
			if (cookiePrefs) {
				return new Response(JSON.stringify(cookiePrefs), {
					status: 200,
					headers: {
						'Content-Type': 'application/json',
						'Cache-Control': 'no-store',
						'X-Content-Type-Options': 'nosniff'
					}
				});
			}
		}

		// Forward canonical path so double-slash / dot-segment quirks never reach upstream
		const canonicalPath =
			decision.segments.length === 0
				? '/'
				: '/' + decision.segments.map((s) => encodeURIComponent(s)).join('/');
		const targetUrl = `${normalizedUpstream}${canonicalPath}${url.search}`;

		try {
			const upstreamRes = await fetchImpl(targetUrl, {
				method: req.method,
				headers: buildUpstreamHeaders(req, url),
				redirect: 'manual',
				decompress: false,
				signal: req.signal
			});

			const headers = buildDownstreamHeaders(upstreamRes.headers);
			return new Response(req.method === 'HEAD' ? null : upstreamRes.body, {
				status: upstreamRes.status,
				statusText: upstreamRes.statusText,
				headers
			});
		} catch (err) {
			if (req.signal?.aborted) {
				return new Response(null, { status: 499 });
			}
			return problemResponse(
				502,
				'Bad Gateway',
				`Demo upstream Miru service is unavailable: ${err?.message ?? 'connection failed'}`
			);
		}
	};
}

export function startDemoProxy({
	host = process.env.DEMO_PROXY_BIND_HOST ?? '0.0.0.0',
	port = Number(process.env.DEMO_PROXY_PORT ?? 8080),
	upstreamUrl = process.env.DEMO_UPSTREAM_URL ?? 'http://miru:8080'
} = {}) {
	const handler = createDemoProxyHandler({ upstreamUrl });
	const server = Bun.serve({
		hostname: host,
		port,
		idleTimeout: 0,
		maxRequestBodySize: MAX_PROXY_BODY_BYTES,
		fetch: handler
	});
	console.log(
		`[demo-proxy] Read-only demo proxy listening on http://${host}:${server.port} -> ${upstreamUrl}`
	);
	return server;
}

if (import.meta.main) {
	const server = startDemoProxy();
	const shutdown = () => {
		server.stop(true);
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
