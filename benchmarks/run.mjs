import { execFileSync } from 'node:child_process';
import { chmodSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { BENCH_DIR, DEFAULTS, parseCliArgs, printHelp } from './lib/config.mjs';
import {
	DockerTracker,
	dockerPort,
	makeThreeActiveStreams,
	postMockSessions,
	sampleContainerResources,
	sh,
	shShell,
	sleep,
	sumStackResourceMedians,
	waitForHttp200,
	waitForMockPlexClients
} from './lib/docker.mjs';
import {
	measureMiruRealtimeApi,
	measureTautulliRealtimeBackendWs,
	measureTracearrRealtimeWs
} from './lib/realtime.mjs';
import {
	buildAndInspectMiruImage,
	extractMiruStaticAssets,
	importTautulliToMiru,
	inspectMiruPgImage,
	loginAndSetupMiru,
	resolveMiruUserId,
	runMiruColdStartTrials,
	runMiruQueryBenchmarks,
	startMiruPg,
	startMiruPostgresCompanion,
	startMiruSqlite
} from './targets/miru.mjs';
import {
	initAndSeedTautulliDb,
	pullAndInspectTautulliImage,
	runTautulliColdStartTrials,
	runTautulliQueryBenchmarks,
	startTautulli
} from './targets/tautulli.mjs';
import {
	extractTracearrStaticAssets,
	importTautulliToTracearr,
	pullAndInspectTracearrImages,
	resolveTracearrAliceId,
	runTracearrColdStartTrials,
	runTracearrQueryBenchmarks,
	setupTracearrOwnerAndPlex,
	startTracearrApp,
	startTracearrCompanions
} from './targets/tracearr.mjs';
import { runFrontendBench } from './frontend-bench.mjs';
import { renderComparisonMarkdown } from './compare.mjs';

function saveCheckpoint(outPath, results) {
	writeFileSync(outPath, JSON.stringify(results, null, 2), 'utf8');
}

async function main() {
	const opts = parseCliArgs();
	if (opts.help) {
		printHelp();
		return;
	}

	const hasTarget = (t) => opts.targets.includes(t);
	const hasSuite = (s) => opts.suites.includes(s);
	const wantsMiruSqlite = hasTarget('miru-sqlite');
	const wantsMiruPg = hasTarget('miru-pg');
	const wantsMiruAny = wantsMiruSqlite || wantsMiruPg;
	const wantsTautulli = hasTarget('tautulli');
	const wantsTracearr = hasTarget('tracearr');
	// Tautulli DB is the shared 10k-play dataset source; Tracearr also imports via Tautulli HTTP API
	const needsTautulliSeed = wantsMiruAny || wantsTautulli || wantsTracearr;
	const needsTautulliLive = wantsTautulli || wantsTracearr;
	const needsRuntime =
		hasSuite('import') ||
		hasSuite('resources') ||
		hasSuite('queries') ||
		hasSuite('realtime') ||
		hasSuite('frontend') ||
		hasSuite('coldstart');

	console.log(
		`=== Miru Benchmark Suite | targets=[${opts.targets.join(', ')}] suites=[${opts.suites.join(', ')}] plays=${opts.plays} ===`
	);

	const tempWorkDir = mkdtempSync(path.join(os.tmpdir(), 'miru-bench-'));
	const miruSqliteDir = path.join(tempWorkDir, 'miru-sqlite-data');
	const miruStaticExtractDir = path.join(tempWorkDir, 'miru-static');
	const tracearrStaticExtractDir = path.join(tempWorkDir, 'tracearr-static');
	const tracearrImgCacheDir = path.join(tempWorkDir, 'tracearr-image-cache');
	const tautulliCfgDir = path.join(tempWorkDir, 'tautulli-config');
	const tlsDir = path.join(tempWorkDir, 'tls');

	execFileSync('mkdir', [
		'-p',
		miruSqliteDir,
		miruStaticExtractDir,
		tracearrStaticExtractDir,
		tracearrImgCacheDir,
		tautulliCfgDir,
		tlsDir
	]);
	chmodSync(miruSqliteDir, 0o777);
	chmodSync(tracearrImgCacheDir, 0o777);
	chmodSync(tautulliCfgDir, 0o777);
	chmodSync(tlsDir, 0o755);

	// Self-signed TLS cert for isolated mock plex.tv endpoint (used by Tracearr user sync on isolated Docker network)
	sh('openssl', [
		'req',
		'-x509',
		'-newkey',
		'rsa:2048',
		'-nodes',
		'-keyout',
		path.join(tlsDir, 'plex.key'),
		'-out',
		path.join(tlsDir, 'plex.crt'),
		'-days',
		'1',
		'-subj',
		'/CN=plex.tv',
		'-addext',
		'subjectAltName=DNS:plex.tv'
	]);
	chmodSync(path.join(tlsDir, 'plex.crt'), 0o644);
	chmodSync(path.join(tlsDir, 'plex.key'), 0o644);

	const docker = new DockerTracker(DEFAULTS.networkName);

	const results = {
		schemaVersion: 2,
		generatedAt: new Date().toISOString(),
		options: {
			targets: opts.targets,
			suites: opts.suites,
			plays: opts.plays,
			miruImage: opts.miruImage
		},
		environment: {
			hostname: os.hostname(),
			cpuModel: shShell(`lscpu | awk -F: '/Model name/ {gsub(/^ +/, "", $2); print $2; exit}'`),
			cpuCores: os.cpus().length,
			totalRamGiB: Number((os.totalmem() / 1024 ** 3).toFixed(1)),
			kernel: sh('uname', ['-r']),
			dockerVersion: sh('docker', ['--version']),
			containerLimits: DEFAULTS.appLimitsSpec,
			dataset: {
				totalPlays: opts.plays,
				users: 10,
				mediaTitles: 300,
				spanDays: 365
			}
		},
		images: {},
		importBenchmark: {},
		coldStartMs: {},
		resources: {},
		realtimeApiMs: {},
		queryLatency: {},
		frontend: {}
	};

	if (opts.resume && existsSync(opts.outPath)) {
		try {
			const prev = JSON.parse(readFileSync(opts.outPath, 'utf8'));
			for (const k of ['images', 'importBenchmark', 'resources', 'queryLatency', 'realtimeApiMs', 'frontend', 'coldStartMs']) {
				if (prev[k]) results[k] = prev[k];
			}
			console.log(`Resumed checkpoint from ${opts.outPath}`);
		} catch (err) {
			console.warn(`Could not load resume file ${opts.outPath}: ${err.message}`);
		}
	}

	try {
		// Step 1: Build / pull & inspect images
		console.log('=== Step 1: Building / pulling and inspecting images ===');
		if (wantsMiruAny) {
			results.images.miru = buildAndInspectMiruImage({
				miruImage: opts.miruImage,
				skipBuild: opts.skipBuild,
				tempWorkDir
			});
			extractMiruStaticAssets(opts.miruImage, miruStaticExtractDir);
		}
		if (wantsMiruPg) {
			results.images.miruPg = inspectMiruPgImage();
		}
		if (needsTautulliSeed) {
			results.images.tautulli = pullAndInspectTautulliImage();
		}
		if (wantsTracearr) {
			results.images.tracearr = pullAndInspectTracearrImages();
			const extractedFrom = extractTracearrStaticAssets(tracearrStaticExtractDir);
			console.log(`  [tracearr] Extracted static web bundle from ${extractedFrom ?? 'none found'}`);
		}
		saveCheckpoint(opts.outPath, results);

		if (!needsRuntime) {
			console.log('Only images suite requested; skipping container runtime suites.');
		} else {
			// Step 2: Docker network + Mock Plex
			console.log('=== Step 2: Creating benchmark network and starting Mock Plex ===');
			docker.createNetwork();
			docker.runDetached('mock-plex', [
				'--network',
				docker.networkName,
				'-p',
				'127.0.0.1:0:32400',
				'-v',
				`${BENCH_DIR}:/bench:ro`,
				'-v',
				`${tlsDir}:/bench-tls:ro`,
				'-e',
				`MOCK_PLEX_TOKEN=${DEFAULTS.plexToken}`,
				'-e',
				'MOCK_PLEX_TLS_CERT=/bench-tls/plex.crt',
				'-e',
				'MOCK_PLEX_TLS_KEY=/bench-tls/plex.key',
				DEFAULTS.images.mockPlex,
				'bun',
				'/bench/mock-plex.mjs'
			]);
			const mockHostPort = dockerPort('mock-plex', 32400);
			const mockHostUrl = `http://127.0.0.1:${mockHostPort}`;
			await waitForHttp200(`${mockHostUrl}/__bench/status`);
			const mockPlexIp = sh('docker', [
				'inspect',
				'-f',
				'{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}',
				'mock-plex'
			]);

			// Step 3: Seed shared Tautulli SQLite dataset
			let tautulliDbPath = null;
			if (needsTautulliSeed) {
				console.log(`=== Step 3: Initializing Tautulli DB and seeding ${opts.plays} plays ===`);
				tautulliDbPath = await initAndSeedTautulliDb(docker, {
					configDir: tautulliCfgDir,
					totalPlays: opts.plays
				});
			}

			// Step 4: Start companions & target containers
			console.log('=== Step 4: Starting database companions and target app containers ===');
			let miruSqlite = null;
			let miruPg = null;
			let tautulli = null;
			let tracearr = null;

			if (wantsMiruPg) {
				await startMiruPostgresCompanion(docker);
			}
			if (wantsTracearr) {
				await startTracearrCompanions(docker);
			}
			if (wantsMiruSqlite) {
				miruSqlite = await startMiruSqlite(docker, { miruImage: opts.miruImage, dataDir: miruSqliteDir });
			}
			if (wantsMiruPg) {
				miruPg = await startMiruPg(docker, { miruImage: opts.miruImage });
			}
			if (needsTautulliLive) {
				tautulli = await startTautulli(docker, { configDir: tautulliCfgDir });
			}
			if (wantsTracearr) {
				tracearr = await startTracearrApp(docker, { imageCacheDir: tracearrImgCacheDir, tlsDir, mockPlexIp });
			}

			// Auth & server wiring
			const sqliteAuth = miruSqlite ? await loginAndSetupMiru(miruSqlite.url) : null;
			const pgAuth = miruPg ? await loginAndSetupMiru(miruPg.url) : null;
			const tracearrAuth = tracearr ? await setupTracearrOwnerAndPlex(tracearr.url) : null;

			// Verify Plex real-time connections (WS for Miru/Tautulli, SSE for Tracearr)
			const expectedWs = (wantsMiruSqlite ? 1 : 0) + (wantsMiruPg ? 1 : 0) + (needsTautulliLive ? 1 : 0);
			const expectedSse = wantsTracearr ? 1 : 0;
			const mockStatus = await waitForMockPlexClients(
				mockHostUrl,
				{ minWs: expectedWs, minSse: expectedSse },
				45_000
			);
			console.log('  [mock-plex] Connected real-time clients:', JSON.stringify(mockStatus));

			// Step 5: Import shared dataset into Miru & Tracearr
			console.log(`=== Step 5: Importing ${opts.plays} plays into selected targets ===`);
			if (miruSqlite && sqliteAuth && tautulliDbPath) {
				results.importBenchmark.sqlite = await importTautulliToMiru(miruSqlite.url, sqliteAuth.apiKey, tautulliDbPath);
			}
			if (miruPg && pgAuth && tautulliDbPath) {
				results.importBenchmark.postgres = await importTautulliToMiru(miruPg.url, pgAuth.apiKey, tautulliDbPath);
			}
			if (tracearr && tracearrAuth) {
				results.importBenchmark.tracearr = await importTautulliToTracearr(tracearr.url, tracearrAuth);
			}
			saveCheckpoint(opts.outPath, results);

			const sqliteAliceId = miruSqlite ? await resolveMiruUserId(miruSqlite.url, sqliteAuth.apiKey) : null;
			const pgAliceId = miruPg ? await resolveMiruUserId(miruPg.url, pgAuth.apiKey) : null;
			const tracearrAliceId = tracearr ? await resolveTracearrAliceId(tracearr.url, tracearrAuth.cookieHeader) : null;

			// Step 6: Resource footprint (idle + 3 active streams)
			if (hasSuite('resources')) {
				console.log('=== Step 6: Measuring Resource Footprint (Idle & 3 Active Streams) ===');
				if (results.resources.idle30s && results.resources.active3Streams30s) {
					console.log('  [resources] Skipping Step 6 (loaded from checkpoint)');
				} else {
					const containersToSample = [
						...(wantsMiruSqlite ? ['miru-sqlite'] : []),
						...(wantsMiruPg ? ['miru-pg', 'miru-bench-pg'] : []),
						...(wantsTautulli ? ['tautulli-bench'] : []),
						...(wantsTracearr ? ['tracearr-bench', 'tracearr-db', 'tracearr-redis'] : [])
					];

					await sleep(5_000);
					results.resources.idle30s = await sampleContainerResources(containersToSample, 30);
					results.resources.idle30sStacks = {
						...(wantsMiruPg ? { miruPg: sumStackResourceMedians(results.resources.idle30s, ['miru-pg', 'miru-bench-pg']) } : {}),
						...(wantsTracearr
							? { tracearr: sumStackResourceMedians(results.resources.idle30s, ['tracearr-bench', 'tracearr-db', 'tracearr-redis']) }
							: {})
					};
					console.log('  [resources] Idle 30s complete');

					await postMockSessions(mockHostUrl, makeThreeActiveStreams(), {
						sessionKey: '9101',
						ratingKey: '1001',
						state: 'playing',
						viewOffset: 1_200_000
					});
					await sleep(3_000);
					results.resources.active3Streams30s = await sampleContainerResources(containersToSample, 30);
					results.resources.active3Streams30sStacks = {
						...(wantsMiruPg
							? { miruPg: sumStackResourceMedians(results.resources.active3Streams30s, ['miru-pg', 'miru-bench-pg']) }
							: {}),
						...(wantsTracearr
							? {
									tracearr: sumStackResourceMedians(results.resources.active3Streams30s, [
										'tracearr-bench',
										'tracearr-db',
										'tracearr-redis'
									])
								}
							: {})
					};
					console.log('  [resources] Active 3-stream 30s complete');

					await postMockSessions(
						mockHostUrl,
						makeThreeActiveStreams().map((s) => ({ ...s, state: 'stopped' })),
						{ sessionKey: '9101', ratingKey: '1001', state: 'stopped', viewOffset: 1_200_000 }
					);
					await sleep(1_200);
					await postMockSessions(mockHostUrl, [], null);
					await sleep(800);
					saveCheckpoint(opts.outPath, results);
				}
			}

			// Step 7: Query & API latency
			if (hasSuite('queries')) {
				console.log(`=== Step 7: Measuring Query & API Latency (${opts.plays} plays) ===`);
				const mergeScenarios = (list) => {
					for (const item of list) {
						results.queryLatency[item.name] = item;
					}
					saveCheckpoint(opts.outPath, results);
				};

				if (miruSqlite && sqliteAuth && !results.queryLatency.miru_artwork_hit_c10) {
					mergeScenarios(
						await runMiruQueryBenchmarks({
							targetKey: 'miru_sqlite',
							url: miruSqlite.url,
							apiKey: sqliteAuth.apiKey,
							aliceId: sqliteAliceId,
							totalPlays: opts.plays,
							includeArtwork: true
						})
					);
				}
				if (miruPg && pgAuth && !results.queryLatency.miru_pg_user_stats_c10) {
					mergeScenarios(
						await runMiruQueryBenchmarks({
							targetKey: 'miru_pg',
							url: miruPg.url,
							apiKey: pgAuth.apiKey,
							aliceId: pgAliceId,
							totalPlays: opts.plays,
							includeArtwork: !wantsMiruSqlite
						})
					);
				}
				if (wantsTautulli && tautulli && !results.queryLatency.tautulli_artwork_hit_c10) {
					mergeScenarios(
						await runTautulliQueryBenchmarks({
							url: tautulli.url,
							totalPlays: opts.plays
						})
					);
				}
				if (wantsTracearr && tracearr && tracearrAuth && !results.queryLatency.tracearr_artwork_hit_c10) {
					mergeScenarios(
						await runTracearrQueryBenchmarks({
							url: tracearr.url,
							cookieHeader: tracearrAuth.cookieHeader,
							serverId: tracearrAuth.serverId,
							aliceId: tracearrAliceId
						})
					);
				}
			}

			// Step 8: Real-time backend propagation
			if (hasSuite('realtime')) {
				console.log('=== Step 8: Measuring Real-Time Backend Propagation ===');
				if (miruSqlite && sqliteAuth && !results.realtimeApiMs.miruSse) {
					results.realtimeApiMs.miruSse = await measureMiruRealtimeApi(
						miruSqlite.url,
						sqliteAuth.apiKey,
						mockHostUrl,
						5
					);
					console.log('  [realtime] Miru SSE:', JSON.stringify(results.realtimeApiMs.miruSse));
					saveCheckpoint(opts.outPath, results);
				}
				if (wantsTautulli && tautulliDbPath && !results.realtimeApiMs.tautulliBackendWs) {
					results.realtimeApiMs.tautulliBackendWs = await measureTautulliRealtimeBackendWs(
						tautulliDbPath,
						mockHostUrl,
						5
					);
					console.log('  [realtime] Tautulli WS:', JSON.stringify(results.realtimeApiMs.tautulliBackendWs));
					saveCheckpoint(opts.outPath, results);
				}
				if (wantsTracearr && tracearr && tracearrAuth && !results.realtimeApiMs.tracearrWs) {
					results.realtimeApiMs.tracearrWs = await measureTracearrRealtimeWs(
						tracearr.url,
						tracearrAuth.cookieHeader,
						mockHostUrl,
						5
					);
					console.log('  [realtime] Tracearr Socket.io:', JSON.stringify(results.realtimeApiMs.tracearrWs));
					saveCheckpoint(opts.outPath, results);
				}
			}

			// Step 9: Frontend Playwright benchmarks
			if (hasSuite('frontend')) {
				console.log('=== Step 9: Running Frontend Playwright Benchmarks ===');
				const feDone =
					(!wantsMiruSqlite || Boolean(results.frontend?.miruLiveOverhead30s)) &&
					(!wantsTautulli || Boolean(results.frontend?.tautulliLiveOverhead30s)) &&
					(!wantsTracearr || Boolean(results.frontend?.tracearrLiveOverhead30s));
				if (feDone) {
					console.log('  [frontend] Skipping Step 9 (loaded from checkpoint)');
				} else {
					const feOut = await runFrontendBench({
						miruUrl: miruSqlite?.url ?? miruPg?.url ?? null,
						miruSessionCookieValue: sqliteAuth?.cookieValue ?? pgAuth?.cookieValue ?? null,
						miruStaticDir: wantsMiruAny ? miruStaticExtractDir : null,
						tautulliUrl: wantsTautulli ? tautulli?.url : null,
						tautulliCredentials: wantsTautulli ? { username: DEFAULTS.adminUser, password: DEFAULTS.adminPass } : null,
						tracearrUrl: wantsTracearr ? tracearr?.url : null,
						tracearrCookies: wantsTracearr ? tracearrAuth?.browserCookies ?? [] : [],
						tracearrStaticDir: wantsTracearr ? tracearrStaticExtractDir : null,
						mockControlUrl: mockHostUrl,
						activeStreamsPayload: makeThreeActiveStreams()
					});
					results.frontend = { ...results.frontend, ...feOut };
					saveCheckpoint(opts.outPath, results);
				}
			}

			// Step 10: Cold start latency
			if (hasSuite('coldstart')) {
				console.log('=== Step 10: Measuring Cold Start Latency (5 trials each) ===');
				if (miruSqlite) docker.stopAndRemoveContainer('miru-sqlite');
				if (miruPg) docker.stopAndRemoveContainer('miru-pg');
				if (tautulli) docker.stopAndRemoveContainer('tautulli-bench');
				if (tracearr) docker.stopAndRemoveContainer('tracearr-bench');

				if (wantsMiruAny && (!results.coldStartMs.miruSqlite10k && wantsMiruSqlite || !results.coldStartMs.miruPostgres10k && wantsMiruPg)) {
					const miruCold = await runMiruColdStartTrials(docker, {
						miruImage: opts.miruImage,
						miruSqliteDir,
						tempWorkDir,
						runSqlite: wantsMiruSqlite && !results.coldStartMs.miruSqlite10k,
						runPg: wantsMiruPg && !results.coldStartMs.miruPostgres10k,
						trials: 5
					});
					results.coldStartMs = { ...results.coldStartMs, ...miruCold };
					saveCheckpoint(opts.outPath, results);
				}

				if (wantsTautulli && !results.coldStartMs.tautulliSqlite10k) {
					results.coldStartMs.tautulliSqlite10k = await runTautulliColdStartTrials(docker, {
						configDir: tautulliCfgDir,
						trials: 5
					});
					saveCheckpoint(opts.outPath, results);
				}

				if (wantsTracearr && !results.coldStartMs.tracearrApp10k) {
					results.coldStartMs.tracearrApp10k = await runTracearrColdStartTrials(docker, {
						imageCacheDir: tracearrImgCacheDir,
						tlsDir,
						mockPlexIp,
						trials: 5
					});
					saveCheckpoint(opts.outPath, results);
				}
			}
		}

		saveCheckpoint(opts.outPath, results);
		const markdown = renderComparisonMarkdown(results);
		if (opts.markdownOut) {
			writeFileSync(opts.markdownOut, markdown, 'utf8');
			console.log(`=== Wrote Markdown report to ${opts.markdownOut} ===`);
		}
		console.log(`=== Benchmark Complete! Results written to ${opts.outPath} ===\n`);
		console.log(markdown);
	} finally {
		docker.cleanupAll();
		try {
			rmSync(tempWorkDir, { recursive: true, force: true });
		} catch {
			// Ignore
		}
	}
}

await main();
