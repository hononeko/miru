import { existsSync } from 'node:fs';
import path from 'node:path';
import { DEFAULTS } from '../lib/config.mjs';
import {
	dockerPort,
	inspectPublishedImage,
	sh,
	sleep,
	summarize,
	waitForHttp200
} from '../lib/docker.mjs';
import { runHttpLatencyBench } from '../lib/http-bench.mjs';

const DISTINCT_TIMEZONES = [
	'America/New_York',
	'America/Chicago',
	'America/Denver',
	'America/Los_Angeles',
	'America/Anchorage',
	'Pacific/Honolulu',
	'America/Sao_Paulo',
	'America/Argentina/Buenos_Aires',
	'Europe/London',
	'Europe/Paris',
	'Europe/Berlin',
	'Europe/Helsinki',
	'Europe/Athens',
	'Europe/Istanbul',
	'Asia/Dubai',
	'Asia/Kolkata',
	'Asia/Bangkok',
	'Asia/Singapore',
	'Asia/Tokyo',
	'Australia/Sydney',
	'Pacific/Auckland',
	'Africa/Johannesburg',
	'Africa/Cairo',
	'America/Toronto',
	'America/Mexico_City'
];

export function pullAndInspectTracearrImages() {
	const appRef = DEFAULTS.images.tracearr;
	const dbRef = DEFAULTS.images.tracearrDb;
	const redisRef = DEFAULTS.images.tracearrRedis;

	sh('docker', ['pull', appRef], { stdio: 'inherit' });
	sh('docker', ['pull', dbRef], { stdio: 'inherit' });
	sh('docker', ['pull', redisRef], { stdio: 'inherit' });

	const app = inspectPublishedImage(appRef, 'amd64');
	const db = inspectPublishedImage(dbRef, 'amd64');
	const redis = inspectPublishedImage(redisRef, 'amd64');

	let version = null;
	try {
		version = sh('docker', [
			'image',
			'inspect',
			appRef,
			'--format',
			'{{index .Config.Labels "org.opencontainers.image.version"}}'
		]);
		if (!version || version === '<no value>') {
			version = sh('docker', [
				'run',
				'--rm',
				'--entrypoint',
				'node',
				appRef,
				'-e',
				`try { console.log(require('/app/package.json').version); } catch { console.log('unknown'); }`
			]);
		}
	} catch {
		version = 'unknown';
	}

	const stackUncompressedBytes = app.uncompressedBytes + db.uncompressedBytes + redis.uncompressedBytes;
	const stackCompressedBytes =
		app.compressedBytes != null && db.compressedBytes != null && redis.compressedBytes != null
			? app.compressedBytes + db.compressedBytes + redis.compressedBytes
			: null;

	return {
		...app,
		version,
		companions: { timescale: db, redis },
		stackUncompressedBytes,
		stackUncompressedMiB: Number((stackUncompressedBytes / 1024 ** 2).toFixed(1)),
		stackCompressedBytes,
		stackCompressedMiB: stackCompressedBytes != null ? Number((stackCompressedBytes / 1024 ** 2).toFixed(1)) : null
	};
}

export function extractTracearrStaticAssets(destDir) {
	const id = sh('docker', ['create', DEFAULTS.images.tracearr]);
	try {
		// Probe common Tracearr web asset paths inside the container
		const candidates = ['/app/apps/web/dist', '/app/public', '/app/web/dist', '/app/dist/web'];
		for (const p of candidates) {
			try {
				sh('docker', ['cp', `${id}:${p}/.`, destDir]);
				if (existsSync(path.join(destDir, 'index.html'))) {
					return p;
				}
			} catch {
				// Try next candidate
			}
		}
		return null;
	} finally {
		sh('docker', ['rm', '-f', id]);
	}
}

export async function startTracearrCompanions(docker) {
	docker.runDetached('tracearr-db', [
		'--network',
		docker.networkName,
		'--shm-size=512m',
		'--ulimit',
		'nofile=65536:65536',
		'-e',
		'POSTGRES_USER=tracearr',
		'-e',
		'POSTGRES_PASSWORD=tracearr',
		'-e',
		'POSTGRES_DB=tracearr',
		DEFAULTS.images.tracearrDb,
		'postgres',
		'-c',
		'timescaledb.license=timescale',
		'-c',
		'timescaledb.max_tuples_decompressed_per_dml_transaction=100000',
		'-c',
		'max_locks_per_transaction=4096',
		'-c',
		'timescaledb.telemetry_level=off',
		'-c',
		'max_connections=150'
	]);

	docker.runDetached('tracearr-redis', [
		'--network',
		docker.networkName,
		DEFAULTS.images.tracearrRedis,
		'redis-server',
		'--appendonly',
		'yes'
	]);

	// Wait for TimescaleDB & Redis readiness
	let dbReady = false;
	for (let i = 0; i < 90; i++) {
		try {
			sh('docker', ['exec', 'tracearr-db', 'pg_isready', '-U', 'tracearr', '-d', 'tracearr']);
			dbReady = true;
			break;
		} catch {
			await sleep(500);
		}
	}
	if (!dbReady) throw new Error('Timed out waiting for tracearr-db (TimescaleDB) readiness');

	let redisReady = false;
	for (let i = 0; i < 60; i++) {
		try {
			const pong = sh('docker', ['exec', 'tracearr-redis', 'redis-cli', 'ping']);
			if (pong.includes('PONG')) {
				redisReady = true;
				break;
			}
		} catch {
			await sleep(250);
		}
	}
	if (!redisReady) throw new Error('Timed out waiting for tracearr-redis readiness');
}

export function tracearrAppArgs(docker, { imageCacheDir, tlsDir = null, mockPlexIp = null, containerName = 'tracearr-bench' }) {
	const args = [
		...DEFAULTS.appLimits,
		'--network',
		docker.networkName,
		'-p',
		'127.0.0.1:0:3000',
		'-e',
		'NODE_ENV=production',
		'-e',
		'HOST=0.0.0.0',
		'-e',
		'TZ=UTC',
		'-e',
		'DATABASE_URL=postgres://tracearr:tracearr@tracearr-db:5432/tracearr',
		'-e',
		'REDIS_URL=redis://tracearr-redis:6379',
		'-e',
		`JWT_SECRET=${DEFAULTS.tracearrJwtSecret}`,
		'-e',
		`COOKIE_SECRET=${DEFAULTS.tracearrCookieSecret}`,
		'-e',
		'CORS_ORIGIN=*',
		'-e',
		'GZIP_ENABLED=true',
		'-e',
		'LOG_LEVEL=warn'
	];
	if (mockPlexIp && tlsDir) {
		args.push(
			'--add-host',
			`plex.tv:${mockPlexIp}`,
			'-v',
			`${tlsDir}:/bench-tls:ro`,
			'-e',
			'NODE_EXTRA_CA_CERTS=/bench-tls/plex.crt'
		);
	}
	if (imageCacheDir) {
		args.push('-v', `${imageCacheDir}:/data/tracearr/image-cache`, '-e', 'IMAGE_CACHE_DIR=/data/tracearr/image-cache');
	}
	args.push(DEFAULTS.images.tracearr);
	return { containerName, args };
}

export async function startTracearrApp(docker, { imageCacheDir, tlsDir = null, mockPlexIp = null }) {
	const { containerName, args } = tracearrAppArgs(docker, { imageCacheDir, tlsDir, mockPlexIp });
	docker.runDetached(containerName, args);
	const port = dockerPort(containerName, 3000);
	const url = `http://127.0.0.1:${port}`;
	// /health returns 200 during startup maintenance; /api/v1/setup/status returns 200 only once DB/Redis & migrations are ready
	await waitForHttp200(`${url}/api/v1/setup/status`, 120_000);
	return { container: containerName, port, url };
}

function extractCookiePairs(resp) {
	const setCookies =
		typeof resp.headers.getSetCookie === 'function'
			? resp.headers.getSetCookie()
			: [resp.headers.get('set-cookie')].filter(Boolean);
	const pairs = [];
	const playwrightCookies = [];
	for (const raw of setCookies) {
		const firstPart = raw.split(';')[0];
		const eqIdx = firstPart.indexOf('=');
		if (eqIdx <= 0) continue;
		const name = firstPart.slice(0, eqIdx).trim();
		const value = firstPart.slice(eqIdx + 1).trim();
		pairs.push(`${name}=${value}`);
		playwrightCookies.push({ name, value });
	}
	return { cookieHeader: pairs.join('; '), playwrightCookies };
}

export async function setupTracearrOwnerAndPlex(tracearrUrl) {
	// 1. Register first owner account via Better Auth
	const signupResp = await fetch(`${tracearrUrl}/api/v1/auth/sign-up/email`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			Origin: tracearrUrl
		},
		body: JSON.stringify({
			name: 'Admin',
			email: DEFAULTS.adminEmail,
			username: DEFAULTS.adminUser,
			password: DEFAULTS.adminPass
		})
	});
	const signupText = await signupResp.text();
	if (!signupResp.ok) {
		throw new Error(`Tracearr owner sign-up failed HTTP ${signupResp.status}: ${signupText}`);
	}
	const { cookieHeader, playwrightCookies } = extractCookiePairs(signupResp);
	if (!cookieHeader) {
		throw new Error(`Tracearr sign-up did not return session cookie (body=${signupText.slice(0, 200)})`);
	}

	const parsed = new URL(tracearrUrl);
	const browserCookies = playwrightCookies.map((c) => ({
		...c,
		domain: parsed.hostname,
		path: '/',
		httpOnly: true,
		sameSite: 'Lax'
	}));

	// 2. Generate Public API key
	const keyResp = await fetch(`${tracearrUrl}/api/v1/settings/api-key/regenerate`, {
		method: 'POST',
		headers: {
			Cookie: cookieHeader,
			Origin: tracearrUrl
		}
	});
	const keyText = await keyResp.text();
	if (!keyResp.ok) {
		throw new Error(`Tracearr API key generation failed HTTP ${keyResp.status}: ${keyText}`);
	}
	const apiKey = JSON.parse(keyText).token;

	// 3. Connect Mock Plex server
	const serverResp = await fetch(`${tracearrUrl}/api/v1/servers`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			Cookie: cookieHeader,
			Origin: tracearrUrl
		},
		body: JSON.stringify({
			name: 'Miru Benchmark Plex',
			type: 'plex',
			url: 'http://mock-plex:32400',
			token: DEFAULTS.plexToken
		})
	});
	const serverText = await serverResp.text();
	if (!serverResp.ok) {
		throw new Error(`Tracearr POST /api/v1/servers failed HTTP ${serverResp.status}: ${serverText}`);
	}
	const serverBody = JSON.parse(serverText);
	const serverId = serverBody?.id ?? serverBody?.server?.id ?? serverBody?.data?.id;
	if (!serverId) {
		throw new Error(`Could not extract serverId from Tracearr POST /api/v1/servers: ${serverText}`);
	}

	console.log(`  [tracearr] Owner created, API key minted, Plex server connected (id=${serverId})`);
	return { cookieHeader, browserCookies, apiKey, serverId };
}

export async function importTautulliToTracearr(tracearrUrl, { cookieHeader, serverId }) {
	// Configure Tautulli connection in Tracearr settings
	const patchResp = await fetch(`${tracearrUrl}/api/v1/settings`, {
		method: 'PATCH',
		headers: {
			'Content-Type': 'application/json',
			Cookie: cookieHeader,
			Origin: tracearrUrl
		},
		body: JSON.stringify({
			tautulliUrl: 'http://tautulli-bench:8181',
			tautulliApiKey: DEFAULTS.tautulliApiKey
		})
	});
	if (!patchResp.ok) {
		throw new Error(`Tracearr PATCH /api/v1/settings failed HTTP ${patchResp.status}: ${await patchResp.text()}`);
	}

	// Wait briefly for initial library sync to settle so import starts promptly
	await sleep(3_000);

	// Enqueue Tautulli import job
	const t0 = performance.now();
	const startResp = await fetch(`${tracearrUrl}/api/v1/import/tautulli`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			Cookie: cookieHeader,
			Origin: tracearrUrl
		},
		body: JSON.stringify({
			serverId,
			overwriteFriendlyNames: false,
			includeStreamDetails: false
		})
	});
	const startText = await startResp.text();
	if (!startResp.ok) {
		throw new Error(`Tracearr POST /api/v1/import/tautulli failed HTTP ${startResp.status}: ${startText}`);
	}
	const startBody = JSON.parse(startText);
	const jobId = startBody.jobId;

	// Poll import status until complete (timeout 5 min)
	const deadline = performance.now() + 300_000;
	let finalStatus = null;
	while (performance.now() < deadline) {
		const statusUrl = jobId
			? `${tracearrUrl}/api/v1/import/tautulli/${jobId}`
			: `${tracearrUrl}/api/v1/import/tautulli/active/${serverId}`;
		const resp = await fetch(statusUrl, { headers: { Cookie: cookieHeader } });
		if (resp.ok) {
			const data = await resp.json();
			const state = data.state ?? data.latest?.state;
			if (state === 'completed' || state === 'complete') {
				finalStatus = data;
				break;
			}
			if (state === 'failed') {
				throw new Error(`Tracearr Tautulli import failed: ${JSON.stringify(data)}`);
			}
		}
		await sleep(500);
	}
	if (!finalStatus) {
		throw new Error('Timed out waiting for Tracearr Tautulli import job to finish');
	}
	const elapsedMs = performance.now() - t0;
	const summary = finalStatus.result ?? finalStatus;
	console.log(`  [import] Tracearr imported in ${elapsedMs.toFixed(1)}ms:`, JSON.stringify(summary));
	if (typeof summary.imported === 'number' && summary.imported < 1000) {
		throw new Error(`Tracearr imported too few plays (${summary.imported}): ${JSON.stringify(summary)}`);
	}
	return {
		elapsedMs: Number(elapsedMs.toFixed(1)),
		summary
	};
}

export async function resolveTracearrAliceId(tracearrUrl, cookieHeader) {
	const resp = await fetch(`${tracearrUrl}/api/v1/users?page=1&pageSize=50`, {
		headers: { Cookie: cookieHeader }
	});
	if (!resp.ok) {
		throw new Error(`Tracearr GET /api/v1/users failed HTTP ${resp.status}: ${await resp.text()}`);
	}
	const body = await resp.json();
	const list = body.data ?? body.users ?? [];
	const match =
		list.find((u) => String(u.username ?? '').toLowerCase() === 'alice') ??
		list.find((u) => String(u.displayName ?? u.friendlyName ?? '').toLowerCase().includes('alice')) ??
		list[0];
	if (!match?.id) {
		throw new Error(`Could not resolve Tracearr user ID from ${JSON.stringify(list).slice(0, 300)}`);
	}
	return match.id;
}

async function resolveTracearrPage20Cursor(tracearrUrl, cookieHeader) {
	let cursor = null;
	for (let page = 1; page < 20; page++) {
		const q = cursor ? `?pageSize=50&cursor=${encodeURIComponent(cursor)}` : '?pageSize=50';
		const resp = await fetch(`${tracearrUrl}/api/v1/sessions/history${q}`, {
			headers: { Cookie: cookieHeader }
		});
		if (!resp.ok) {
			throw new Error(`Tracearr cursor walk failed at page ${page}: HTTP ${resp.status}`);
		}
		const body = await resp.json();
		if (!body.nextCursor) {
			throw new Error(`Tracearr history ran out of pages at page ${page}`);
		}
		cursor = body.nextCursor;
	}
	return cursor;
}

export async function runTracearrQueryBenchmarks({ url, cookieHeader, serverId, aliceId }) {
	const authHeaders = { Cookie: cookieHeader };
	const results = [];

	const p20Cursor = await resolveTracearrPage20Cursor(url, cookieHeader);

	// 1. History pagination — page 1 (50 rows, cursor-based)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_history_c${conc}`,
				workload: 'history_p1',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/sessions/history?pageSize=50`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.data) || d.data.length !== 50) {
						throw new Error(`Unexpected Tracearr history len=${d.data?.length}`);
					}
				}
			})
		);
	}

	// 2. Deep history pagination — page 20 (cursor-based)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_history_deep_c${conc}`,
				workload: 'history_deep_p20',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({
					url: `${url}/api/v1/sessions/history?pageSize=50&cursor=${encodeURIComponent(p20Cursor)}`,
					headers: authHeaders
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.data) || d.data.length !== 50) {
						throw new Error(`Unexpected Tracearr deep history len=${d.data?.length}`);
					}
				}
			})
		);
	}

	// 3. Filtered + searched history pagination
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_history_filtered_c${conc}`,
				workload: 'history_filtered',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({
					url: `${url}/api/v1/sessions/history?mediaTypes=movie&search=Benchmark+Movie+1&pageSize=50`,
					headers: authHeaders
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.data) || d.data.length === 0) {
						throw new Error(`Unexpected Tracearr filtered history len=${d.data?.length}`);
					}
				}
			})
		);
	}

	// 4. Dashboard stats — uncached (unique timezones = Redis miss) + warm (Redis hit)
	results.push(
		await runHttpLatencyBench({
			name: 'tracearr_stats_dashboard_uncached_c1',
			workload: 'stats_dashboard_uncached',
			target: 'tracearr',
			cacheMode: 'uncached',
			concurrency: 1,
			warmup: 0,
			totalRequests: 20,
			respectRateLimit: true,
			makeRequest: (i) => ({
				url: `${url}/api/v1/stats/dashboard?timezone=${encodeURIComponent(DISTINCT_TIMEZONES[i % DISTINCT_TIMEZONES.length])}`,
				headers: authHeaders
			}),
			validate: (buf) => {
				const d = JSON.parse(buf.toString('utf8'));
				if (!d || typeof d !== 'object') throw new Error('Bad Tracearr uncached dashboard stats');
			}
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_stats_dashboard_c${conc}`,
				workload: 'stats_dashboard_warm',
				target: 'tracearr',
				cacheMode: 'warm',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/stats/dashboard?timezone=UTC`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || typeof d !== 'object') throw new Error('Bad Tracearr warm dashboard stats');
				}
			})
		);
	}

	// 5. 30d overview stats (top-content + plays over time — uncached TimescaleDB)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_stats_30d_top_content_c${conc}`,
				workload: 'stats_30d_warm',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/stats/top-content?period=month`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || !Array.isArray(d.movies)) {
						throw new Error(`Bad Tracearr 30d top-content: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_stats_30d_plays_c${conc}`,
				workload: 'stats_30d_plays',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/stats/plays?period=month&timezone=UTC`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || !Array.isArray(d.data)) {
						throw new Error(`Bad Tracearr 30d plays: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
	}

	// 6. All-time overview stats (top-content + plays over time — uncached TimescaleDB)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_stats_all_top_content_c${conc}`,
				workload: 'stats_all_warm',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/stats/top-content?period=all`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || !Array.isArray(d.movies) || d.movies.length === 0) {
						throw new Error(`Bad Tracearr all top-content: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_stats_all_plays_c${conc}`,
				workload: 'stats_all_plays',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({ url: `${url}/api/v1/stats/plays?period=all&timezone=UTC`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || !Array.isArray(d.data) || d.data.length === 0) {
						throw new Error(`Bad Tracearr all plays: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
	}

	// 7. User stats (comprehensive single endpoint)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_user_stats_c${conc}`,
				workload: 'user_stats_warm',
				target: 'tracearr',
				cacheMode: 'uncached',
				concurrency: conc,
				respectRateLimit: true,
				makeRequest: () => ({
					url: `${url}/api/v1/users/${aliceId}/stats?period=all`,
					headers: authHeaders
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || typeof d !== 'object') {
						throw new Error(`Bad Tracearr user stats: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
	}

	// 8. Artwork proxy (sharp resize + disk cache: miss & hit)
	const validateImg = (buf, headers) => {
		const ct = String(headers?.['content-type'] ?? '');
		if (ct.includes('svg')) {
			throw new Error(`Tracearr returned fallback SVG instead of proxied poster (ct=${ct}, len=${buf.length})`);
		}
		if (buf.length < 1_000) throw new Error(`Tracearr artwork too small: ${buf.length} bytes (ct=${ct})`);
	};
	results.push(
		await runHttpLatencyBench({
			name: 'tracearr_artwork_miss_c1',
			workload: 'artwork_miss',
			target: 'tracearr',
			cacheMode: 'miss',
			concurrency: 1,
			warmup: 0,
			totalRequests: 20,
			respectRateLimit: true,
			makeRequest: (i) => ({
				url: `${url}/api/v1/images/proxy?server=${encodeURIComponent(serverId)}&url=${encodeURIComponent(`/library/metadata/${1020 + i}/thumb/1`)}&width=300&height=450`,
				headers: {}
			}),
			validate: validateImg
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tracearr_artwork_hit_c${conc}`,
				workload: 'artwork_hit',
				target: 'tracearr',
				cacheMode: 'hit',
				concurrency: conc,
				warmup: 5,
				totalRequests: 200,
				respectRateLimit: true,
				makeRequest: () => ({
					url: `${url}/api/v1/images/proxy?server=${encodeURIComponent(serverId)}&url=${encodeURIComponent('/library/metadata/1020/thumb/1')}&width=300&height=450`,
					headers: {}
				}),
				validate: validateImg
			})
		);
	}

	return results;
}

export async function runTracearrColdStartTrials(docker, { imageCacheDir, tlsDir = null, mockPlexIp = null, trials = 5 }) {
	const durations = [];
	for (let i = 0; i < trials; i++) {
		const { containerName, args } = tracearrAppArgs(docker, {
			imageCacheDir,
			tlsDir,
			mockPlexIp,
			containerName: `tracearr-10k-cold-${i}`
		});
		const t0 = performance.now();
		docker.runDetached(containerName, args);
		const port = dockerPort(containerName, 3000);
		await waitForHttp200(`http://127.0.0.1:${port}/api/v1/setup/status`, 120_000);
		durations.push(performance.now() - t0);
		docker.stopAndRemoveContainer(containerName);
	}
	const summary = summarize(durations);
	console.log(`  [coldStart] tracearr-app-10k: median=${summary.median}ms (min=${summary.min}ms max=${summary.max}ms)`);
	return summary;
}
