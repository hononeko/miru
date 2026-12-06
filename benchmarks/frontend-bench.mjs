import { chromium } from '../web/node_modules/playwright/index.mjs';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

function median(values) {
	if (values.length === 0) return null;
	const sorted = [...values].sort((a, b) => a - b);
	const mid = Math.floor(sorted.length / 2);
	return sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid];
}

function summarize(values) {
	if (values.length === 0) return { median: null, min: null, max: null, samples: [] };
	const sorted = [...values].sort((a, b) => a - b);
	return {
		median: Number(median(sorted).toFixed(2)),
		min: Number(sorted[0].toFixed(2)),
		max: Number(sorted[sorted.length - 1].toFixed(2)),
		samples: sorted.map((v) => Number(v.toFixed(2)))
	};
}

export function measureStaticDir(dir) {
	if (!dir || !existsSync(dir)) return null;
	const totals = {
		jsRaw: 0,
		jsGzip: 0,
		cssRaw: 0,
		cssGzip: 0,
		allRaw: 0,
		allGzip: 0,
		fileCount: 0,
		precompressedBrBytes: 0,
		precompressedGzBytes: 0,
		precompressedFileCount: 0
	};
	function walk(current) {
		for (const entry of readdirSync(current, { withFileTypes: true })) {
			const full = path.join(current, entry.name);
			if (entry.isDirectory()) {
				walk(full);
			} else if (entry.isFile()) {
				const buf = readFileSync(full);
				if (entry.name.endsWith('.br')) {
					totals.precompressedBrBytes += buf.length;
					totals.precompressedFileCount += 1;
					continue;
				}
				if (entry.name.endsWith('.gz')) {
					totals.precompressedGzBytes += buf.length;
					totals.precompressedFileCount += 1;
					continue;
				}
				const gz = zlib.gzipSync(buf, { level: 9 }).length;
				totals.fileCount += 1;
				totals.allRaw += buf.length;
				totals.allGzip += gz;
				if (entry.name.endsWith('.js') || entry.name.endsWith('.mjs')) {
					totals.jsRaw += buf.length;
					totals.jsGzip += gz;
				} else if (entry.name.endsWith('.css')) {
					totals.cssRaw += buf.length;
					totals.cssGzip += gz;
				}
			}
		}
	}
	walk(dir);
	return totals.fileCount > 0 ? totals : null;
}

async function measureColdLoads({ browser, name, url, cookies, waitForSelector, waitForFn, runs = 5 }) {
	const results = [];
	for (let i = 0; i < runs; i++) {
		const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
		if (cookies && cookies.length > 0) {
			await context.addCookies(cookies);
		}
		const page = await context.newPage();
		const client = await context.newCDPSession(page);
		await client.send('Network.enable');
		await client.send('Network.setCacheDisabled', { cacheDisabled: true });

		const requests = new Map();
		client.on('Network.requestWillBeSent', (e) => {
			requests.set(e.requestId, {
				url: e.request.url,
				type: e.type ?? 'Other',
				encodedBytes: 0,
				decodedBytes: 0
			});
		});
		client.on('Network.responseReceived', (e) => {
			const rec = requests.get(e.requestId);
			if (rec && e.type) rec.type = e.type;
		});
		client.on('Network.loadingFinished', (e) => {
			const rec = requests.get(e.requestId);
			if (rec) rec.encodedBytes += e.encodedDataLength ?? 0;
		});

		await page.addInitScript(() => {
			window.__benchLcp = null;
			try {
				new PerformanceObserver((list) => {
					const entries = list.getEntries();
					if (entries.length > 0) {
						window.__benchLcp = entries[entries.length - 1].startTime;
					}
				}).observe({ type: 'largest-contentful-paint', buffered: true });
			} catch {
				// Ignore unsupported observer environments
			}
		});

		await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 30_000 });
		if (waitForFn) {
			await page.waitForFunction(waitForFn, null, { timeout: 25_000 });
		} else if (waitForSelector) {
			await page.waitForSelector(waitForSelector, { timeout: 25_000 });
		}
		await page.waitForLoadState('networkidle', { timeout: 15_000 }).catch(() => {});
		await page.waitForTimeout(400);

		const metrics = await page.evaluate(() => {
			const nav = performance.getEntriesByType('navigation')[0];
			const paints = performance.getEntriesByType('paint');
			const fcp = paints.find((p) => p.name === 'first-contentful-paint')?.startTime ?? null;
			const resources = performance.getEntriesByType('resource').map((r) => ({
				name: r.name,
				initiatorType: r.initiatorType,
				transferSize: r.transferSize ?? 0,
				decodedBodySize: r.decodedBodySize ?? 0
			}));
			return {
				domContentLoadedMs: nav ? nav.domContentLoadedEventEnd : null,
				loadEventMs: nav ? nav.loadEventEnd : null,
				fcpMs: fcp,
				lcpMs: window.__benchLcp ?? fcp,
				resources
			};
		});

		let transferBytes = 0;
		let scriptTransferBytes = 0;
		let styleTransferBytes = 0;
		for (const rec of requests.values()) {
			transferBytes += rec.encodedBytes;
			if (rec.type === 'Script') scriptTransferBytes += rec.encodedBytes;
			if (rec.type === 'Stylesheet') styleTransferBytes += rec.encodedBytes;
		}
		const decodedAssetBytes = metrics.resources
			.filter((r) => r.initiatorType === 'script' || r.initiatorType === 'link' || r.initiatorType === 'css')
			.reduce((sum, r) => sum + r.decodedBodySize, 0);

		results.push({
			fcpMs: metrics.fcpMs,
			lcpMs: metrics.lcpMs,
			domContentLoadedMs: metrics.domContentLoadedMs,
			loadEventMs: metrics.loadEventMs,
			requestCount: requests.size,
			transferBytes,
			scriptTransferBytes,
			styleTransferBytes,
			decodedAssetBytes
		});
		await context.close();
	}

	return {
		name,
		fcpMs: summarize(results.map((r) => r.fcpMs).filter((v) => v != null)),
		lcpMs: summarize(results.map((r) => r.lcpMs).filter((v) => v != null)),
		domContentLoadedMs: summarize(results.map((r) => r.domContentLoadedMs).filter((v) => v != null)),
		loadEventMs: summarize(results.map((r) => r.loadEventMs).filter((v) => v != null)),
		requestCount: summarize(results.map((r) => r.requestCount)),
		transferBytes: summarize(results.map((r) => r.transferBytes)),
		scriptTransferBytes: summarize(results.map((r) => r.scriptTransferBytes)),
		styleTransferBytes: summarize(results.map((r) => r.styleTransferBytes)),
		decodedAssetBytes: summarize(results.map((r) => r.decodedAssetBytes))
	};
}

async function measureLiveOverhead({ browser, url, cookies, waitForSelector, waitForFn, durationMs = 30_000 }) {
	const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
	if (cookies && cookies.length > 0) {
		await context.addCookies(cookies);
	}
	const page = await context.newPage();
	const client = await context.newCDPSession(page);
	await client.send('Network.enable');

	await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 30_000 });
	if (waitForFn) {
		await page.waitForFunction(waitForFn, null, { timeout: 25_000 });
	} else if (waitForSelector) {
		await page.waitForSelector(waitForSelector, { timeout: 25_000 });
	}
	await page.waitForTimeout(2_000);

	// Reset counters after initial load settles
	let requests = 0;
	let httpBytesReceived = 0;
	let wsFramesReceived = 0;
	let wsBytesReceived = 0;
	let wsFramesSent = 0;
	let wsBytesSent = 0;

	client.on('Network.requestWillBeSent', () => {
		requests += 1;
	});
	client.on('Network.dataReceived', (e) => {
		httpBytesReceived += e.encodedDataLength || e.dataLength || 0;
	});
	client.on('Network.webSocketFrameReceived', (e) => {
		wsFramesReceived += 1;
		wsBytesReceived += Buffer.byteLength(String(e.response?.payloadData ?? ''), 'utf8');
	});
	client.on('Network.webSocketFrameSent', (e) => {
		wsFramesSent += 1;
		wsBytesSent += Buffer.byteLength(String(e.response?.payloadData ?? ''), 'utf8');
	});

	await page.waitForTimeout(durationMs);
	await context.close();
	return {
		durationMs,
		requests,
		bytesReceived: httpBytesReceived + wsBytesReceived,
		httpBytesReceived,
		wsFramesReceived,
		wsBytesReceived,
		wsFramesSent,
		wsBytesSent
	};
}

async function postMockSessions(mockControlUrl, sessions, notify = null) {
	const resp = await fetch(`${mockControlUrl}/__bench/sessions`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ sessions, notify })
	});
	if (!resp.ok) {
		throw new Error(`Mock Plex control POST failed: ${resp.status}`);
	}
	return await resp.json();
}

function makeSampleSession(state = 'playing') {
	return {
		sessionKey: '9001',
		sessionId: 'bench-sess-9001',
		ratingKey: '1001',
		type: 'movie',
		title: 'Benchmark Movie 1',
		year: 1995,
		durationMs: 6_600_000,
		viewOffsetMs: 1_200_000,
		state,
		user: { id: '1001', title: 'Alice Admin' },
		player: {
			machineIdentifier: 'appletv-1',
			product: 'Plex for Apple TV',
			platform: 'tvOS',
			device: 'Apple TV 4K',
			title: 'Living Room Apple TV',
			address: '192.168.1.42',
			local: true
		},
		bandwidthKbps: 18_500,
		location: 'lan',
		decision: 'direct_play',
		videoResolution: '4k',
		videoCodec: 'hevc',
		audioCodec: 'eac3'
	};
}

async function measureMiruDomPropagation({ browser, miruUrl, miruCookie, mockControlUrl, trials = 5 }) {
	const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
	await context.addCookies([miruCookie]);
	const page = await context.newPage();

	await postMockSessions(mockControlUrl, [], null);
	await page.goto(miruUrl, { waitUntil: 'domcontentloaded', timeout: 30_000 });
	await page.waitForFunction(
		() => /sse connected/i.test(document.body.innerText) || Boolean(document.querySelector('[data-status="connected"]')),
		null,
		{ timeout: 20_000 }
	);
	await page.waitForTimeout(600);

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	for (let i = 0; i < trials; i++) {
		const tStart = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('playing')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'playing',
			viewOffset: 1_200_000
		});
		await page.waitForFunction(() => document.body.innerText.includes('Active Streams (1)'), null, { timeout: 15_000 });
		startMs.push(performance.now() - tStart);

		await page.waitForTimeout(700);

		const tPause = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('paused')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'paused',
			viewOffset: 1_210_000
		});
		await page.waitForFunction(
			() => {
				const text = document.body.innerText;
				return text.includes('0 playing') && text.includes('1 paused');
			},
			null,
			{ timeout: 15_000 }
		);
		pauseMs.push(performance.now() - tPause);

		await page.waitForTimeout(700);

		const tStop = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('stopped')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'stopped',
			viewOffset: 1_220_000
		});
		await page.waitForFunction(() => document.body.innerText.includes('Active Streams (0)'), null, { timeout: 15_000 });
		stopMs.push(performance.now() - tStop);

		await postMockSessions(mockControlUrl, [], null);
		await page.waitForTimeout(700);
	}

	await context.close();
	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}

async function measureTautulliDomPropagation({ browser, tautulliUrl, tautulliCookies, mockControlUrl, trials = 5 }) {
	const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
	if (tautulliCookies && tautulliCookies.length > 0) {
		await context.addCookies(tautulliCookies);
	}
	const page = await context.newPage();

	await postMockSessions(mockControlUrl, [], null);
	await page.goto(tautulliUrl, { waitUntil: 'domcontentloaded', timeout: 30_000 });
	await page.waitForSelector('#dashboard-no-activity', { timeout: 25_000 });
	await page.waitForTimeout(500);

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	for (let i = 0; i < trials; i++) {
		const tStart = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('playing')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'playing',
			viewOffset: 1_200_000
		});
		await page.waitForFunction(
			() => {
				const el = document.querySelector('#currentActivity');
				return el && !el.querySelector('#dashboard-no-activity') && el.innerText.includes('Benchmark Movie 1');
			},
			null,
			{ timeout: 25_000 }
		);
		startMs.push(performance.now() - tStart);

		await page.waitForTimeout(500);

		const tPause = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('paused')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'paused',
			viewOffset: 1_210_000
		});
		await page.waitForFunction(() => Boolean(document.querySelector('#currentActivity .fa-pause')), null, {
			timeout: 25_000
		});
		pauseMs.push(performance.now() - tPause);

		await page.waitForTimeout(500);

		const tStop = performance.now();
		await postMockSessions(mockControlUrl, [], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'stopped',
			viewOffset: 1_220_000
		});
		await page.waitForFunction(() => Boolean(document.querySelector('#currentActivity #dashboard-no-activity')), null, {
			timeout: 25_000
		});
		stopMs.push(performance.now() - tStop);

		await page.waitForTimeout(500);
	}

	await context.close();
	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}

async function measureTracearrDomPropagation({ browser, tracearrUrl, tracearrCookies, mockControlUrl, trials = 5 }) {
	const context = await browser.newContext({ viewport: { width: 1440, height: 900 } });
	if (tracearrCookies && tracearrCookies.length > 0) {
		await context.addCookies(tracearrCookies);
	}
	const page = await context.newPage();

	await postMockSessions(mockControlUrl, [], null);
	await page.goto(tracearrUrl, { waitUntil: 'domcontentloaded', timeout: 30_000 });
	await page.waitForFunction(() => /now playing|no active streams/i.test(document.body.innerText), null, {
		timeout: 25_000
	});
	await page.waitForTimeout(1_000);

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	for (let i = 0; i < trials; i++) {
		const tStart = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('playing')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'playing',
			viewOffset: 1_200_000
		});
		await page.waitForFunction(() => document.body.innerText.includes('Benchmark Movie 1'), null, {
			timeout: 20_000
		});
		startMs.push(performance.now() - tStart);

		await page.waitForTimeout(700);

		const tPause = performance.now();
		await postMockSessions(mockControlUrl, [makeSampleSession('paused')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'paused',
			viewOffset: 1_210_000
		});
		await page.waitForFunction(
			() =>
				/\bpaused\b/i.test(document.body.innerText) ||
				Boolean(document.querySelector('[aria-label*="pause" i], [title*="pause" i], .lucide-pause')),
			null,
			{ timeout: 20_000 }
		);
		pauseMs.push(performance.now() - tPause);

		await page.waitForTimeout(700);

		const tStop = performance.now();
		await postMockSessions(mockControlUrl, [], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'stopped',
			viewOffset: 1_220_000
		});
		await page.waitForFunction(() => !document.body.innerText.includes('Benchmark Movie 1'), null, {
			timeout: 20_000
		});
		stopMs.push(performance.now() - tStop);

		await page.waitForTimeout(700);
	}

	await context.close();
	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}

async function loginTautulliBrowser(browser, tautulliUrl, credentials) {
	const loginContext = await browser.newContext({ viewport: { width: 1440, height: 900 } });
	const page = await loginContext.newPage();
	await page.goto(`${tautulliUrl}/auth/login`, { waitUntil: 'domcontentloaded', timeout: 25_000 });
	await page.fill('#username', credentials.username);
	await page.fill('#password', credentials.password);
	await page.click('#sign-in');
	await page.waitForSelector('#currentActivity', { timeout: 20_000 });
	const cookies = await loginContext.cookies();
	await loginContext.close();
	return cookies;
}

export async function runFrontendBench({
	miruUrl = null,
	miruSessionCookieValue = null,
	miruStaticDir = null,
	tautulliUrl = null,
	tautulliCredentials = null,
	tautulliCookies = [],
	tracearrUrl = null,
	tracearrCookies = [],
	tracearrStaticDir = null,
	mockControlUrl,
	activeStreamsPayload
}) {
	const out = {};

	if (miruStaticDir) {
		out.miruStaticBundle = measureStaticDir(miruStaticDir);
	}
	if (tracearrStaticDir) {
		out.tracearrStaticBundle = measureStaticDir(tracearrStaticDir);
	}

	let miruCookie = null;
	if (miruUrl && miruSessionCookieValue) {
		const parsedMiru = new URL(miruUrl);
		miruCookie = {
			name: 'miru_session',
			value: miruSessionCookieValue,
			domain: parsedMiru.hostname,
			path: '/',
			httpOnly: true,
			sameSite: 'Lax'
		};
	}

	const browser = await chromium.launch({ headless: true });
	try {
		await postMockSessions(mockControlUrl, [], null);

		const effectiveTautulliCookies =
			tautulliUrl
				? tautulliCookies && tautulliCookies.length > 0
					? tautulliCookies
					: tautulliCredentials
						? await loginTautulliBrowser(browser, tautulliUrl, tautulliCredentials)
						: []
				: [];

		// 1. Cold loads
		if (miruUrl && miruCookie) {
			out.miruColdLoad = await measureColdLoads({
				browser,
				name: 'miru',
				url: miruUrl,
				cookies: [miruCookie],
				waitForSelector: 'text=Live Activity',
				runs: 5
			});
			console.log(
				`  [frontend] Miru cold load: LCP=${out.miruColdLoad.lcpMs.median}ms transfer=${out.miruColdLoad.transferBytes.median}B (${out.miruColdLoad.requestCount.median} reqs)`
			);
		}

		if (tautulliUrl) {
			out.tautulliColdLoad = await measureColdLoads({
				browser,
				name: 'tautulli',
				url: tautulliUrl,
				cookies: effectiveTautulliCookies,
				waitForSelector: '#currentActivity',
				runs: 5
			});
			console.log(
				`  [frontend] Tautulli cold load: LCP=${out.tautulliColdLoad.lcpMs.median}ms transfer=${out.tautulliColdLoad.transferBytes.median}B (${out.tautulliColdLoad.requestCount.median} reqs)`
			);
		}

		if (tracearrUrl) {
			out.tracearrColdLoad = await measureColdLoads({
				browser,
				name: 'tracearr',
				url: tracearrUrl,
				cookies: tracearrCookies,
				waitForFn: () => /now playing|no active streams/i.test(document.body.innerText),
				runs: 5
			});
			console.log(
				`  [frontend] Tracearr cold load: LCP=${out.tracearrColdLoad.lcpMs.median}ms transfer=${out.tracearrColdLoad.transferBytes.median}B (${out.tracearrColdLoad.requestCount.median} reqs)`
			);
		}

		// 2. DOM propagation latency
		if (miruUrl && miruCookie) {
			out.miruDomLatency = await measureMiruDomPropagation({
				browser,
				miruUrl,
				miruCookie,
				mockControlUrl,
				trials: 5
			});
			console.log(
				`  [frontend] Miru DOM propagation: start=${out.miruDomLatency.startMs.median}ms pause=${out.miruDomLatency.pauseMs.median}ms stop=${out.miruDomLatency.stopMs.median}ms`
			);
		}

		if (tautulliUrl) {
			out.tautulliDomLatency = await measureTautulliDomPropagation({
				browser,
				tautulliUrl,
				tautulliCookies: effectiveTautulliCookies,
				mockControlUrl,
				trials: 5
			});
			console.log(
				`  [frontend] Tautulli DOM propagation: start=${out.tautulliDomLatency.startMs.median}ms pause=${out.tautulliDomLatency.pauseMs.median}ms stop=${out.tautulliDomLatency.stopMs.median}ms`
			);
		}

		if (tracearrUrl) {
			out.tracearrDomLatency = await measureTracearrDomPropagation({
				browser,
				tracearrUrl,
				tracearrCookies,
				mockControlUrl,
				trials: 5
			});
			console.log(
				`  [frontend] Tracearr DOM propagation: start=${out.tracearrDomLatency.startMs.median}ms pause=${out.tracearrDomLatency.pauseMs.median}ms stop=${out.tracearrDomLatency.stopMs.median}ms`
			);
		}

		// 3. 30s live overhead with 3 concurrent streams
		await postMockSessions(mockControlUrl, activeStreamsPayload, {
			sessionKey: '9101',
			ratingKey: '1001',
			state: 'playing',
			viewOffset: 1_200_000
		});
		await new Promise((r) => setTimeout(r, 1_500));

		if (miruUrl && miruCookie) {
			out.miruLiveOverhead30s = await measureLiveOverhead({
				browser,
				url: miruUrl,
				cookies: [miruCookie],
				waitForSelector: 'text=Active Streams (3)',
				durationMs: 30_000
			});
			console.log(
				`  [frontend] Miru 30s live overhead: ${out.miruLiveOverhead30s.requests} reqs / ${out.miruLiveOverhead30s.bytesReceived}B`
			);
		}

		if (tautulliUrl) {
			out.tautulliLiveOverhead30s = await measureLiveOverhead({
				browser,
				url: tautulliUrl,
				cookies: effectiveTautulliCookies,
				waitForSelector: '#currentActivity .dashboard-activity-metadata-title',
				durationMs: 30_000
			});
			console.log(
				`  [frontend] Tautulli 30s live overhead: ${out.tautulliLiveOverhead30s.requests} reqs / ${out.tautulliLiveOverhead30s.bytesReceived}B`
			);
		}

		if (tracearrUrl) {
			out.tracearrLiveOverhead30s = await measureLiveOverhead({
				browser,
				url: tracearrUrl,
				cookies: tracearrCookies,
				waitForFn: () => document.body.innerText.includes('Benchmark Movie 1'),
				durationMs: 30_000
			});
			console.log(
				`  [frontend] Tracearr 30s live overhead: ${out.tracearrLiveOverhead30s.requests} HTTP reqs + ${out.tracearrLiveOverhead30s.wsFramesReceived} WS frames / ${out.tracearrLiveOverhead30s.bytesReceived}B`
			);
		}

		await postMockSessions(
			mockControlUrl,
			activeStreamsPayload.map((s) => ({ ...s, state: 'stopped' })),
			{ sessionKey: '9101', ratingKey: '1001', state: 'stopped', viewOffset: 1_200_000 }
		);
		await new Promise((r) => setTimeout(r, 1_200));
		await postMockSessions(mockControlUrl, [], null);

		return out;
	} finally {
		await browser.close();
	}
}
