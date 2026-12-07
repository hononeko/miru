import { execFileSync } from 'node:child_process';
import { chmodSync, closeSync, openSync, readFileSync, readSync, statSync } from 'node:fs';
import path from 'node:path';
import { DEFAULTS, REPO_ROOT } from '../lib/config.mjs';
import {
	dockerPort,
	getLocalOciCompressedBytes,
	getManifestCompressedBytes,
	inspectPublishedImage,
	sh,
	sleep,
	summarize,
	waitForHttp200
} from '../lib/docker.mjs';
import { runHttpLatencyBench } from '../lib/http-bench.mjs';

export function buildAndInspectMiruImage({ miruImage, skipBuild, tempWorkDir }) {
	if (!skipBuild) {
		console.log(`  [miru] Building ${miruImage} from ${REPO_ROOT}...`);
		sh('docker', ['build', '-t', miruImage, '.'], { cwd: REPO_ROOT, stdio: 'inherit' });
	} else {
		console.log(`  [miru] Skipping build; inspecting existing image ${miruImage}`);
	}

	const uncompressedBytes = Number(sh('docker', ['image', 'inspect', miruImage, '--format', '{{.Size}}']));
	const gitSha = sh('git', ['rev-parse', '--short', 'HEAD'], { cwd: REPO_ROOT });

	let localOciManifest = null;
	if (!skipBuild || miruImage === DEFAULTS.images.miruDefault) {
		try {
			localOciManifest = getLocalOciCompressedBytes(REPO_ROOT, tempWorkDir, 'amd64');
		} catch (err) {
			console.warn(`  [miru] Could not compute local OCI compressed bytes: ${err.message}`);
		}
	}

	let publishedManifest = null;
	try {
		const ref = miruImage.includes('/') ? miruImage : DEFAULTS.images.miruPublished;
		publishedManifest = getManifestCompressedBytes(ref, 'amd64');
	} catch {
		publishedManifest = null;
	}

	const compressedBytes = localOciManifest?.compressedTotalBytes ?? publishedManifest?.compressedTotalBytes ?? null;

	return {
		localTag: miruImage,
		gitSha,
		uncompressedBytes,
		uncompressedMiB: Number((uncompressedBytes / 1024 ** 2).toFixed(1)),
		compressedBytes,
		compressedMiB: compressedBytes != null ? Number((compressedBytes / 1024 ** 2).toFixed(1)) : null,
		localOciManifestAmd64: localOciManifest,
		publishedManifestAmd64: publishedManifest,
		publishedCompressedMiB: publishedManifest
			? Number((publishedManifest.compressedTotalBytes / 1024 ** 2).toFixed(1))
			: null
	};
}

export function extractMiruStaticAssets(miruImage, destDir) {
	const id = sh('docker', ['create', miruImage]);
	try {
		sh('docker', ['cp', `${id}:/opt/miru/static/.`, destDir]);
	} finally {
		sh('docker', ['rm', '-f', id]);
	}
}

export function inspectMiruPgImage() {
	sh('docker', ['pull', DEFAULTS.images.miruPg], { stdio: 'inherit' });
	return inspectPublishedImage(DEFAULTS.images.miruPg, 'amd64');
}

export function commonMiruEnvArgs() {
	return [
		'-e',
		'MEDIA_SERVER_PLEX_TYPE=plex',
		'-e',
		'MEDIA_SERVER_PLEX_URL=http://mock-plex:32400',
		'-e',
		`MEDIA_SERVER_PLEX_TOKEN=${DEFAULTS.plexToken}`,
		'-e',
		'PLEX_TV_BASE_URL=http://mock-plex:32400',
		'-e',
		'AUTH_MODE=local',
		'-e',
		`AUTH_SESSION_SECRET=${DEFAULTS.sessionSecret}`,
		'-e',
		`MIRU_ENCRYPTION_KEY=${DEFAULTS.encryptionKey}`,
		'-e',
		`MIRU_ADMIN_USERNAME=${DEFAULTS.adminUser}`,
		'-e',
		`MIRU_ADMIN_PASSWORD=${DEFAULTS.adminPass}`
	];
}

export async function startMiruPostgresCompanion(docker) {
	docker.runDetached('miru-bench-pg', [
		'--network',
		docker.networkName,
		'--shm-size=512m',
		'-e',
		'POSTGRES_DB=miru',
		'-e',
		'POSTGRES_USER=miru',
		'-e',
		'POSTGRES_PASSWORD=benchpgpass',
		DEFAULTS.images.miruPg
	]);
	for (let i = 0; i < 60; i++) {
		try {
			sh('docker', ['exec', 'miru-bench-pg', 'pg_isready', '-U', 'miru', '-d', 'miru']);
			return;
		} catch {
			await sleep(500);
		}
	}
	throw new Error('Timed out waiting for miru-bench-pg readiness');
}

export async function startMiruSqlite(docker, { miruImage, dataDir }) {
	docker.runDetached('miru-sqlite', [
		...DEFAULTS.appLimits,
		'--network',
		docker.networkName,
		'-p',
		'127.0.0.1:0:8080',
		'-v',
		`${dataDir}:/data`,
		'-e',
		'DB_ENGINE=sqlite',
		...commonMiruEnvArgs(),
		miruImage
	]);
	const port = dockerPort('miru-sqlite', 8080);
	const url = `http://127.0.0.1:${port}`;
	await waitForHttp200(`${url}/readyz`);
	return { container: 'miru-sqlite', port, url };
}

export async function startMiruPg(docker, { miruImage }) {
	docker.runDetached('miru-pg', [
		...DEFAULTS.appLimits,
		'--network',
		docker.networkName,
		'-p',
		'127.0.0.1:0:8080',
		'-e',
		'DB_ENGINE=postgres',
		'-e',
		'DATABASE_URL=jdbc:postgresql://miru-bench-pg:5432/miru',
		'-e',
		'DATABASE_USER=miru',
		'-e',
		'DATABASE_PASSWORD=benchpgpass',
		...commonMiruEnvArgs(),
		miruImage
	]);
	const port = dockerPort('miru-pg', 8080);
	const url = `http://127.0.0.1:${port}`;
	await waitForHttp200(`${url}/readyz`);
	return { container: 'miru-pg', port, url };
}

export async function loginAndSetupMiru(miruUrl) {
	const loginResp = await fetch(`${miruUrl}/api/v1/auth/login`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ username: DEFAULTS.adminUser, password: DEFAULTS.adminPass })
	});
	if (loginResp.status !== 200) {
		throw new Error(`Miru login failed: HTTP ${loginResp.status} ${await loginResp.text()}`);
	}
	const setCookie = loginResp.headers.get('set-cookie') ?? '';
	const m = setCookie.match(/miru_session=([^;]+)/);
	if (!m) {
		throw new Error(`Miru login did not return miru_session cookie: ${setCookie}`);
	}
	const cookieValue = m[1];

	const keyResp = await fetch(`${miruUrl}/api/v1/admin/api-keys`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			Cookie: `miru_session=${cookieValue}`
		},
		body: JSON.stringify({ name: 'bench-key', role: 'ADMIN' })
	});
	if (keyResp.status !== 201) {
		throw new Error(`Miru create API key failed: HTTP ${keyResp.status} ${await keyResp.text()}`);
	}
	const keyBody = await keyResp.json();
	return { cookieValue, apiKey: keyBody.rawKey };
}

const CHUNKED_IMPORT_THRESHOLD_BYTES = 200 * 1024 * 1024; // Switch to chunked API before legacy 256 MiB multipart cap

async function importTautulliToMiruChunked(miruUrl, apiKey, dbPath, fileSize) {
	const t0 = performance.now();
	const createResp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli/uploads`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			'X-Api-Key': apiKey
		},
		body: JSON.stringify({
			fileName: 'tautulli.db',
			contentEncoding: 'identity',
			totalSizeBytes: fileSize
		})
	});
	const createText = await createResp.text();
	if (createResp.status !== 201) {
		throw new Error(`Miru create staged upload failed HTTP ${createResp.status}: ${createText}`);
	}
	const { uploadId, maxChunkBytes } = JSON.parse(createText);
	const chunkSize = Math.min(Number(maxChunkBytes) || 8 * 1024 * 1024, 8 * 1024 * 1024);

	console.log(
		`  [import] Miru (${miruUrl}) staging ${(fileSize / 1024 ** 2).toFixed(1)} MiB via chunked upload (${uploadId})...`
	);

	const fd = openSync(dbPath, 'r');
	try {
		const buf = Buffer.allocUnsafe(chunkSize);
		let offset = 0;
		let chunkIndex = 0;
		while (offset < fileSize) {
			const toRead = Math.min(chunkSize, fileSize - offset);
			const bytesRead = readSync(fd, buf, 0, toRead, offset);
			if (bytesRead <= 0) break;
			const payload = buf.subarray(0, bytesRead);
			const chunkResp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli/uploads/${uploadId}/chunks/${chunkIndex}`, {
				method: 'PUT',
				headers: {
					'Content-Type': 'application/octet-stream',
					'X-Api-Key': apiKey
				},
				body: payload
			});
			if (!chunkResp.ok) {
				throw new Error(
					`Miru upload chunk #${chunkIndex} failed HTTP ${chunkResp.status}: ${await chunkResp.text()}`
				);
			}
			offset += bytesRead;
			chunkIndex += 1;
		}
	} finally {
		closeSync(fd);
	}

	const finResp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli/uploads/${uploadId}/finalize`, {
		method: 'POST',
		headers: { 'X-Api-Key': apiKey }
	});
	const finText = await finResp.text();
	if (!finResp.ok) {
		throw new Error(`Miru finalize upload failed HTTP ${finResp.status}: ${finText}`);
	}
	const uploadMs = performance.now() - t0;

	const tImport0 = performance.now();
	const runResp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli/uploads/${uploadId}/run`, {
		method: 'POST',
		headers: {
			'Content-Type': 'application/json',
			'X-Api-Key': apiKey
		},
		body: JSON.stringify({ dryRun: false })
	});
	const runText = await runResp.text();
	if (runResp.status !== 202) {
		throw new Error(`Miru start import job failed HTTP ${runResp.status}: ${runText}`);
	}
	const { jobId } = JSON.parse(runText);
	console.log(
		`  [import] Miru (${miruUrl}) staged in ${(uploadMs / 1000).toFixed(2)}s; polling job ${jobId}...`
	);

	const deadline = performance.now() + 60 * 60 * 1000; // 60 min ceiling for huge datasets
	let lastLogAt = performance.now();
	let finalJob = null;
	while (performance.now() < deadline) {
		const jobResp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli/jobs/${jobId}`, {
			headers: { 'X-Api-Key': apiKey }
		});
		if (!jobResp.ok) {
			throw new Error(`Miru poll import job failed HTTP ${jobResp.status}: ${await jobResp.text()}`);
		}
		const job = await jobResp.json();
		if (job.status === 'COMPLETED') {
			finalJob = job;
			break;
		}
		if (job.status === 'FAILED') {
			throw new Error(`Miru async import job ${jobId} failed: ${JSON.stringify(job.error ?? job)}`);
		}
		const now = performance.now();
		if (now - lastLogAt >= 10_000) {
			const p = job.progress ?? {};
			console.log(
				`  [import] Miru (${miruUrl}) progress: phase=${p.phase} read=${p.rowsRead ?? 0} imported=${p.historyImported ?? 0} (${((now - tImport0) / 1000).toFixed(1)}s)`
			);
			lastLogAt = now;
		}
		await sleep(500);
	}
	if (!finalJob) {
		throw new Error(`Timed out waiting for Miru import job ${jobId}`);
	}

	const importMs = performance.now() - tImport0;
	const elapsedMs = performance.now() - t0;
	const body = finalJob.report;
	console.log(
		`  [import] Miru (${miruUrl}) imported via chunked job in ${elapsedMs.toFixed(1)}ms (upload=${uploadMs.toFixed(1)}ms, import=${importMs.toFixed(1)}ms):`,
		JSON.stringify(body)
	);
	return {
		elapsedMs: Number(elapsedMs.toFixed(1)),
		uploadMs: Number(uploadMs.toFixed(1)),
		importMs: Number(importMs.toFixed(1)),
		summary: body
	};
}

export async function importTautulliToMiru(miruUrl, apiKey, dbPath) {
	const fileSize = statSync(dbPath).size;
	if (fileSize > CHUNKED_IMPORT_THRESHOLD_BYTES) {
		return importTautulliToMiruChunked(miruUrl, apiKey, dbPath, fileSize);
	}
	const fileBytes = readFileSync(dbPath);
	const form = new FormData();
	form.append('file', new Blob([fileBytes], { type: 'application/octet-stream' }), 'tautulli.db');
	const t0 = performance.now();
	const resp = await fetch(`${miruUrl}/api/v1/admin/imports/tautulli`, {
		method: 'POST',
		headers: { 'X-Api-Key': apiKey },
		body: form
	});
	const elapsedMs = performance.now() - t0;
	const text = await resp.text();
	if (resp.status !== 200) {
		throw new Error(`Tautulli import into Miru failed HTTP ${resp.status}: ${text}`);
	}
	const body = JSON.parse(text);
	console.log(`  [import] Miru (${miruUrl}) imported in ${elapsedMs.toFixed(1)}ms:`, JSON.stringify(body));
	return { elapsedMs: Number(elapsedMs.toFixed(1)), summary: body };
}

export async function resolveMiruUserId(miruUrl, apiKey, externalUserId = '1001') {
	const resp = await fetch(`${miruUrl}/api/v1/users`, { headers: { 'X-Api-Key': apiKey } });
	if (!resp.ok) throw new Error(`GET /api/v1/users failed: ${resp.status}`);
	const body = await resp.json();
	const match = (body.users ?? []).find(
		(u) => String(u.externalUserId) === externalUserId || u.username === 'alice'
	);
	if (!match) throw new Error(`Could not resolve user '${externalUserId}' from ${JSON.stringify(body.users)}`);
	return match.id;
}

async function invalidateMiruStatsCache(miruUrl, apiKey, userId) {
	const resp = await fetch(`${miruUrl}/api/v1/users/${userId}`, {
		method: 'PATCH',
		headers: {
			'Content-Type': 'application/json',
			'X-Api-Key': apiKey
		},
		body: JSON.stringify({ displayName: 'Alice Admin' })
	});
	if (!resp.ok) {
		throw new Error(`Miru cache invalidation PATCH /api/v1/users/${userId} failed: HTTP ${resp.status}`);
	}
}

export async function runMiruQueryBenchmarks({
	targetKey, // 'miru_sqlite' | 'miru_pg'
	url,
	apiKey,
	aliceId,
	totalPlays,
	includeArtwork = false
}) {
	const authHeaders = { 'X-Api-Key': apiKey };
	const results = [];

	// 1. History pagination — page 1 (50 rows)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_history_c${conc}`,
				workload: 'history_p1',
				target: targetKey,
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({ url: `${url}/api/v1/history?page=1&pageSize=50`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.items) || d.items.length !== 50 || Number(d.totalCount ?? d.total) < totalPlays) {
						throw new Error(`Unexpected Miru history payload keys=${Object.keys(d)} len=${d.items?.length}`);
					}
				}
			})
		);
	}

	// 2. Deep history pagination — page 20 (offset 950, 50 rows)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_history_deep_c${conc}`,
				workload: 'history_deep_p20',
				target: targetKey,
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({ url: `${url}/api/v1/history?page=20&pageSize=50`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.items) || d.items.length !== 50) {
						throw new Error(`Unexpected Miru deep history payload len=${d.items?.length}`);
					}
				}
			})
		);
	}

	// 3. Filtered + searched history pagination (movies matching "Benchmark Movie 1")
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_history_filtered_c${conc}`,
				workload: 'history_filtered',
				target: targetKey,
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v1/history?mediaType=movie&q=Benchmark+Movie+1&page=1&pageSize=50`,
					headers: authHeaders
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!Array.isArray(d.items) || d.items.length === 0) {
						throw new Error(`Unexpected Miru filtered history len=${d.items?.length}`);
					}
				}
			})
		);
	}

	// 4. 30d overview stats — uncached (20 cache-invalidated DB computations) + warm cached (c=1, c=10)
	results.push(
		await runHttpLatencyBench({
			name: `${targetKey}_stats_30d_uncached_c1`,
			workload: 'stats_30d_uncached',
			target: targetKey,
			cacheMode: 'uncached',
			concurrency: 1,
			warmup: 3,
			totalRequests: 20,
			beforeEach: () => invalidateMiruStatsCache(url, apiKey, aliceId),
			makeRequest: () => ({ url: `${url}/api/v1/stats/overview?range=30d`, headers: authHeaders }),
			validate: (buf) => {
				const d = JSON.parse(buf.toString('utf8'));
				if (!d || typeof d.totalPlays !== 'number' || d.totalPlays <= 0) {
					throw new Error(`Unexpected Miru uncached 30d stats: ${buf.toString('utf8').slice(0, 200)}`);
				}
			}
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_stats_30d_c${conc}`,
				workload: 'stats_30d_warm',
				target: targetKey,
				cacheMode: 'warm',
				concurrency: conc,
				makeRequest: () => ({ url: `${url}/api/v1/stats/overview?range=30d`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || typeof d.totalPlays !== 'number' || d.totalPlays <= 0) {
						throw new Error(`Unexpected Miru 30d stats: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
	}

	// 5. All-time overview stats — uncached (20 cache-invalidated DB computations) + warm cached (c=1, c=10)
	results.push(
		await runHttpLatencyBench({
			name: `${targetKey}_stats_all_uncached_c1`,
			workload: 'stats_all_uncached',
			target: targetKey,
			cacheMode: 'uncached',
			concurrency: 1,
			warmup: 3,
			totalRequests: 20,
			beforeEach: () => invalidateMiruStatsCache(url, apiKey, aliceId),
			makeRequest: () => ({ url: `${url}/api/v1/stats/overview?range=all`, headers: authHeaders }),
			validate: (buf) => {
				const d = JSON.parse(buf.toString('utf8'));
				if (!d || Number(d.totalPlays) < totalPlays) {
					throw new Error(`Miru uncached all stats=${d?.totalPlays}`);
				}
			}
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_stats_all_c${conc}`,
				workload: 'stats_all_warm',
				target: targetKey,
				cacheMode: 'warm',
				concurrency: conc,
				makeRequest: () => ({ url: `${url}/api/v1/stats/overview?range=all`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || Number(d.totalPlays) < totalPlays) throw new Error(`Miru all stats=${d?.totalPlays}`);
				}
			})
		);
	}

	// 6. User stats — uncached (20 cache-invalidated DB computations) + warm cached (c=1, c=10)
	results.push(
		await runHttpLatencyBench({
			name: `${targetKey}_user_stats_uncached_c1`,
			workload: 'user_stats_uncached',
			target: targetKey,
			cacheMode: 'uncached',
			concurrency: 1,
			warmup: 3,
			totalRequests: 20,
			beforeEach: () => invalidateMiruStatsCache(url, apiKey, aliceId),
			makeRequest: () => ({ url: `${url}/api/v1/users/${aliceId}/stats?range=all`, headers: authHeaders }),
			validate: (buf) => {
				const d = JSON.parse(buf.toString('utf8'));
				if (!d || !d.totalPlays) throw new Error('Bad Miru uncached user stats');
			}
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `${targetKey}_user_stats_c${conc}`,
				workload: 'user_stats_warm',
				target: targetKey,
				cacheMode: 'warm',
				concurrency: conc,
				makeRequest: () => ({ url: `${url}/api/v1/users/${aliceId}/stats?range=all`, headers: authHeaders }),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (!d || !d.totalPlays) throw new Error('Bad Miru user stats');
				}
			})
		);
	}

	// 7. Artwork proxy (cache miss & cache hit)
	if (includeArtwork) {
		const validatePng = (buf) => {
			if (buf.length < 1_000) throw new Error(`Artwork too small: ${buf.length} bytes`);
		};
		results.push(
			await runHttpLatencyBench({
				name: 'miru_artwork_miss_c1',
				workload: 'artwork_miss',
				target: 'miru_sqlite',
				cacheMode: 'miss',
				concurrency: 1,
				warmup: 0,
				totalRequests: 20,
				makeRequest: (i) => ({
					url: `${url}/api/v1/media/${1020 + i}/thumb?w=300&h=450`,
					headers: authHeaders
				}),
				validate: validatePng
			})
		);
		for (const conc of [1, 10]) {
			results.push(
				await runHttpLatencyBench({
					name: `miru_artwork_hit_c${conc}`,
					workload: 'artwork_hit',
					target: 'miru_sqlite',
					cacheMode: 'hit',
					concurrency: conc,
					warmup: 5,
					totalRequests: 200,
					makeRequest: () => ({
						url: `${url}/api/v1/media/1020/thumb?w=300&h=450`,
						headers: authHeaders
					}),
					validate: validatePng
				})
			);
		}
	}

	return results;
}

export async function runMiruColdStartTrials(docker, { miruImage, miruSqliteDir, tempWorkDir, runSqlite, runPg, trials = 5 }) {
	const out = {};
	const measure = async (label, runFn) => {
		const durations = [];
		for (let i = 0; i < trials; i++) {
			const name = `${label}-cold-${i}`;
			const t0 = performance.now();
			runFn(name, i);
			const port = dockerPort(name, 8080);
			await waitForHttp200(`http://127.0.0.1:${port}/readyz`, 60_000);
			durations.push(performance.now() - t0);
			docker.stopAndRemoveContainer(name);
		}
		const summary = summarize(durations);
		console.log(`  [coldStart] ${label}: median=${summary.median}ms (min=${summary.min}ms max=${summary.max}ms)`);
		return summary;
	};

	if (runSqlite) {
		out.miruSqliteEmpty = await measure('miru-empty', (name, i) => {
			const trialDir = path.join(tempWorkDir, `empty-${i}`);
			execFileSync('mkdir', ['-p', trialDir]);
			chmodSync(trialDir, 0o777);
			docker.runDetached(name, [
				...DEFAULTS.appLimits,
				'--network',
				docker.networkName,
				'-p',
				'127.0.0.1:0:8080',
				'-v',
				`${trialDir}:/data`,
				'-e',
				'DB_ENGINE=sqlite',
				...commonMiruEnvArgs(),
				miruImage
			]);
		});

		out.miruSqlite10k = await measure('miru-sqlite10k', (name) => {
			docker.runDetached(name, [
				...DEFAULTS.appLimits,
				'--network',
				docker.networkName,
				'-p',
				'127.0.0.1:0:8080',
				'-v',
				`${miruSqliteDir}:/data`,
				'-e',
				'DB_ENGINE=sqlite',
				...commonMiruEnvArgs(),
				miruImage
			]);
		});
	}

	if (runPg) {
		out.miruPostgres10k = await measure('miru-pg10k', (name) => {
			docker.runDetached(name, [
				...DEFAULTS.appLimits,
				'--network',
				docker.networkName,
				'-p',
				'127.0.0.1:0:8080',
				'-e',
				'DB_ENGINE=postgres',
				'-e',
				'DATABASE_URL=jdbc:postgresql://miru-bench-pg:5432/miru',
				'-e',
				'DATABASE_USER=miru',
				'-e',
				'DATABASE_PASSWORD=benchpgpass',
				...commonMiruEnvArgs(),
				miruImage
			]);
		});
	}

	return out;
}
