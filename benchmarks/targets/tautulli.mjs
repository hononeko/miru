import { readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { BENCH_DIR, DEFAULTS } from '../lib/config.mjs';
import {
	dockerPort,
	inspectPublishedImage,
	sh,
	summarize,
	waitForHttp200
} from '../lib/docker.mjs';
import { runHttpLatencyBench } from '../lib/http-bench.mjs';

export function pullAndInspectTautulliImage() {
	const imageRef = DEFAULTS.images.tautulli;
	sh('docker', ['pull', imageRef], { stdio: 'inherit' });
	const info = inspectPublishedImage(imageRef, 'amd64');
	const versionRaw = sh('docker', [
		'run',
		'--rm',
		'--entrypoint',
		'sh',
		imageRef,
		'-c',
		'grep PLEXPY_RELEASE_VERSION /app/plexpy/version.py'
	]);
	return {
		...info,
		version: versionRaw
	};
}

function computeTautulliPasswordHash(password) {
	return sh('docker', [
		'run',
		'--rm',
		'--entrypoint',
		'python3',
		'-e',
		'PYTHONPATH=/app/lib',
		DEFAULTS.images.tautulli,
		'-c',
		`import sys; from hashing_passwords import make_hash; print(make_hash(sys.argv[1]))`,
		password
	]);
}

function patchTautulliIni(iniPath) {
	let content = readFileSync(iniPath, 'utf8');
	const hashedPassword = computeTautulliPasswordHash(DEFAULTS.adminPass);
	const overrides = {
		first_run_complete: '1',
		api_enabled: '1',
		api_key: DEFAULTS.tautulliApiKey,
		http_username: DEFAULTS.adminUser,
		http_password: hashedPassword,
		http_hash_password: '1',
		http_hashed_password: '1',
		http_plex_admin: '0',
		allow_tautulli_login: '1',
		http_basic_auth: '0',
		allow_public_no_password: '1',
		jwt_secret: '0123456789abcdef0123456789abcdef',
		pms_ip: 'mock-plex',
		pms_port: '32400',
		pms_token: DEFAULTS.plexToken,
		pms_identifier: 'miru-bench-pms-001',
		pms_name: 'Miru Benchmark Plex',
		pms_url: 'http://mock-plex:32400',
		pms_url_manual: '1',
		pms_is_remote: '0',
		pms_ssl: '0',
		check_github: '0',
		check_github_on_startup: '0',
		check_github_interval: '0'
	};
	for (const [k, v] of Object.entries(overrides)) {
		const re = new RegExp(`^${k}\\s*=.*$`, 'm');
		if (re.test(content)) {
			content = content.replace(re, `${k} = ${v}`);
		} else {
			content += `\n${k} = ${v}\n`;
		}
	}
	writeFileSync(iniPath, content, 'utf8');
}

export async function initAndSeedTautulliDb(docker, { configDir, totalPlays }) {
	docker.runDetached('tautulli-init', [
		'--network',
		docker.networkName,
		'-p',
		'127.0.0.1:0:8181',
		'-v',
		`${configDir}:/config`,
		DEFAULTS.images.tautulli
	]);
	const initPort = dockerPort('tautulli-init', 8181);
	await waitForHttp200(`http://127.0.0.1:${initPort}/status`);
	docker.stopAndRemoveContainer('tautulli-init');

	patchTautulliIni(path.join(configDir, 'config.ini'));
	const dbPath = path.join(configDir, 'tautulli.db');
	sh('bun', [path.join(BENCH_DIR, 'seed-tautulli-db.mjs'), dbPath, String(totalPlays)], {
		stdio: 'inherit'
	});
	return dbPath;
}

export async function startTautulli(docker, { configDir }) {
	docker.runDetached('tautulli-bench', [
		...DEFAULTS.appLimits,
		'--network',
		docker.networkName,
		'-p',
		'127.0.0.1:0:8181',
		'-v',
		`${configDir}:/config`,
		DEFAULTS.images.tautulli
	]);
	const port = dockerPort('tautulli-bench', 8181);
	const url = `http://127.0.0.1:${port}`;
	await waitForHttp200(`${url}/status`);
	return { container: 'tautulli-bench', port, url };
}

export async function runTautulliQueryBenchmarks({ url, totalPlays }) {
	const apiKey = DEFAULTS.tautulliApiKey;
	const results = [];

	// 1. History pagination — page 1 (50 rows)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_history_c${conc}`,
				workload: 'history_p1',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_history&length=50&start=0`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					const rows = d?.response?.data?.data;
					const total = Number(d?.response?.data?.recordsTotal);
					if (!Array.isArray(rows) || rows.length !== 50 || total < totalPlays) {
						throw new Error(`Unexpected Tautulli history: rows=${rows?.length} total=${total}`);
					}
				}
			})
		);
	}

	// 2. Deep history pagination — page 20 (offset 950, 50 rows)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_history_deep_c${conc}`,
				workload: 'history_deep_p20',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_history&length=50&start=950`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					const rows = d?.response?.data?.data;
					if (!Array.isArray(rows) || rows.length !== 50) {
						throw new Error(`Unexpected Tautulli deep history: rows=${rows?.length}`);
					}
				}
			})
		);
	}

	// 3. Filtered + searched history pagination
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_history_filtered_c${conc}`,
				workload: 'history_filtered',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_history&media_type=movie&search=Benchmark+Movie+1&length=50&start=0`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					const rows = d?.response?.data?.data;
					if (!Array.isArray(rows) || rows.length === 0) {
						throw new Error(`Unexpected Tautulli filtered history: rows=${rows?.length}`);
					}
				}
			})
		);
	}

	// 4. 30d overview stats (get_home_stats time_range=30, inherently uncached in Tautulli)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_home_stats_30d_c${conc}`,
				workload: 'stats_30d_warm',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_home_stats&time_range=30`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (d?.response?.result !== 'success' || !Array.isArray(d?.response?.data) || d.response.data.length === 0) {
						throw new Error(`Unexpected Tautulli home stats: ${buf.toString('utf8').slice(0, 200)}`);
					}
				}
			})
		);
	}

	// 5. All-time overview stats (get_home_stats time_range=3650)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_home_stats_all_c${conc}`,
				workload: 'stats_all_warm',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_home_stats&time_range=3650`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (d?.response?.result !== 'success' || !Array.isArray(d?.response?.data)) {
						throw new Error('Bad Tautulli all stats');
					}
				}
			})
		);
	}

	// 6. User stats (watch time + player stats split endpoints)
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_user_watch_stats_c${conc}`,
				workload: 'user_stats_warm',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_user_watch_time_stats&user_id=1001`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (d?.response?.result !== 'success' || !Array.isArray(d?.response?.data) || d.response.data.length === 0) {
						throw new Error('Bad Tautulli user watch stats');
					}
				}
			})
		);
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_user_player_stats_c${conc}`,
				workload: 'user_stats_player',
				target: 'tautulli',
				cacheMode: 'uncached',
				concurrency: conc,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=get_user_player_stats&user_id=1001`,
					headers: {}
				}),
				validate: (buf) => {
					const d = JSON.parse(buf.toString('utf8'));
					if (d?.response?.result !== 'success' || !Array.isArray(d?.response?.data) || d.response.data.length === 0) {
						throw new Error('Bad Tautulli user player stats');
					}
				}
			})
		);
	}

	// 7. Artwork proxy (cache miss & hit)
	const validatePng = (buf) => {
		if (buf.length < 1_000) throw new Error(`Artwork too small: ${buf.length} bytes`);
	};
	results.push(
		await runHttpLatencyBench({
			name: 'tautulli_artwork_miss_c1',
			workload: 'artwork_miss',
			target: 'tautulli',
			cacheMode: 'miss',
			concurrency: 1,
			warmup: 0,
			totalRequests: 20,
			makeRequest: (i) => ({
				url: `${url}/api/v2?apikey=${apiKey}&cmd=pms_image_proxy&img=/library/metadata/${1020 + i}/thumb&width=300&height=450`,
				headers: {}
			}),
			validate: validatePng
		})
	);
	for (const conc of [1, 10]) {
		results.push(
			await runHttpLatencyBench({
				name: `tautulli_artwork_hit_c${conc}`,
				workload: 'artwork_hit',
				target: 'tautulli',
				cacheMode: 'hit',
				concurrency: conc,
				warmup: 5,
				totalRequests: 200,
				makeRequest: () => ({
					url: `${url}/api/v2?apikey=${apiKey}&cmd=pms_image_proxy&img=/library/metadata/1020/thumb&width=300&height=450`,
					headers: {}
				}),
				validate: validatePng
			})
		);
	}

	return results;
}

export async function runTautulliColdStartTrials(docker, { configDir, trials = 5 }) {
	const durations = [];
	for (let i = 0; i < trials; i++) {
		const name = `tautulli-sqlite10k-cold-${i}`;
		const t0 = performance.now();
		docker.runDetached(name, [
			...DEFAULTS.appLimits,
			'--network',
			docker.networkName,
			'-p',
			'127.0.0.1:0:8181',
			'-v',
			`${configDir}:/config`,
			DEFAULTS.images.tautulli
		]);
		const port = dockerPort(name, 8181);
		await waitForHttp200(`http://127.0.0.1:${port}/status`, 60_000);
		durations.push(performance.now() - t0);
		docker.stopAndRemoveContainer(name);
	}
	const summary = summarize(durations);
	console.log(`  [coldStart] tautulli-sqlite10k: median=${summary.median}ms (min=${summary.min}ms max=${summary.max}ms)`);
	return summary;
}
