import { execFileSync, execSync } from 'node:child_process';
import { existsSync, readFileSync, rmSync } from 'node:fs';
import path from 'node:path';

export function sh(cmd, args, opts = {}) {
	const out = execFileSync(cmd, args, {
		encoding: 'utf8',
		stdio: ['ignore', 'pipe', 'pipe'],
		...opts
	});
	return (out ?? '').trim();
}

export function shShell(cmdLine) {
	return execSync(cmdLine, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

export function sleep(ms) {
	return new Promise((resolve) => setTimeout(resolve, ms));
}

export function summarize(values) {
	if (!values || values.length === 0) return null;
	const sorted = [...values].sort((a, b) => a - b);
	const pct = (p) => {
		const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
		return Number(sorted[idx].toFixed(2));
	};
	const mid = Math.floor(sorted.length / 2);
	const med = sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid];
	const sum = sorted.reduce((a, b) => a + b, 0);
	return {
		count: sorted.length,
		min: Number(sorted[0].toFixed(2)),
		median: Number(med.toFixed(2)),
		mean: Number((sum / sorted.length).toFixed(2)),
		p50: pct(50),
		p95: pct(95),
		p99: pct(99),
		max: Number(sorted[sorted.length - 1].toFixed(2))
	};
}

export class DockerTracker {
	constructor(networkName) {
		this.networkName = networkName;
		this.containers = new Set();
		this.volumes = new Set();
		this.networkCreated = false;
	}

	createNetwork() {
		try {
			sh('docker', ['network', 'rm', this.networkName]);
		} catch {
			// Ignore if not present
		}
		sh('docker', ['network', 'create', this.networkName]);
		this.networkCreated = true;
	}

	runDetached(name, args) {
		try {
			sh('docker', ['rm', '-f', name]);
		} catch {
			// Ignore
		}
		this.containers.add(name);
		sh('docker', ['run', '-d', '--name', name, ...args]);
		return name;
	}

	removeContainer(name) {
		this.containers.delete(name);
		try {
			sh('docker', ['rm', '-f', name]);
		} catch {
			// Ignore missing container
		}
	}

	stopAndRemoveContainer(name) {
		try {
			sh('docker', ['stop', '-t', '10', name]);
		} catch {
			// Ignore stop failure
		}
		this.removeContainer(name);
	}

	cleanupAll() {
		for (const name of [...this.containers]) {
			this.removeContainer(name);
		}
		for (const vol of [...this.volumes]) {
			try {
				sh('docker', ['volume', 'rm', vol]);
			} catch {
				// Ignore
			}
		}
		if (this.networkCreated) {
			try {
				sh('docker', ['network', 'rm', this.networkName]);
			} catch {
				// Ignore
			}
		}
	}
}

export function dockerPort(containerName, containerPort) {
	const out = sh('docker', ['port', containerName, String(containerPort)]);
	const firstLine = out.split('\n')[0].trim();
	const port = Number(firstLine.split(':').pop());
	if (!Number.isFinite(port) || port <= 0) {
		throw new Error(`Could not resolve docker port for ${containerName}:${containerPort} -> ${out}`);
	}
	return port;
}

export async function waitForHttp200(url, timeoutMs = 45_000, headers = {}) {
	const start = performance.now();
	while (performance.now() - start < timeoutMs) {
		try {
			const resp = await fetch(url, { headers, signal: AbortSignal.timeout(2_500) });
			if (resp.status === 200) {
				return { elapsedMs: performance.now() - start, text: await resp.text() };
			}
		} catch {
			// Still starting
		}
		await sleep(50);
	}
	throw new Error(`Timed out after ${timeoutMs}ms waiting for HTTP 200 on ${url}`);
}

export async function waitForMockPlexClients(mockUrl, { minWs = 0, minSse = 0 } = {}, timeoutMs = 30_000) {
	const start = performance.now();
	while (performance.now() - start < timeoutMs) {
		try {
			const resp = await fetch(`${mockUrl}/__bench/status`);
			if (resp.ok) {
				const data = await resp.json();
				if ((data.wsClients ?? 0) >= minWs && (data.sseClients ?? 0) >= minSse) {
					return data;
				}
			}
		} catch {
			// Retry
		}
		await sleep(200);
	}
	throw new Error(`Timed out waiting for Mock Plex clients (minWs=${minWs}, minSse=${minSse})`);
}

export async function postMockSessions(mockUrl, sessions, notify = null) {
	const resp = await fetch(`${mockUrl}/__bench/sessions`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ sessions, notify })
	});
	if (!resp.ok) {
		throw new Error(`Mock Plex control POST failed: ${resp.status}`);
	}
	return await resp.json();
}

export function getManifestCompressedBytes(imageRef, arch = 'amd64') {
	const raw = sh('docker', ['manifest', 'inspect', '--verbose', imageRef]);
	const parsed = JSON.parse(raw);
	const list = Array.isArray(parsed) ? parsed : [parsed];
	const entry = list.find((item) => item?.Descriptor?.platform?.architecture === arch) ?? list[0];
	const layers = entry?.OCIManifest?.layers ?? entry?.SchemaV2Manifest?.layers ?? [];
	const configSize = entry?.OCIManifest?.config?.size ?? 0;
	const layersBytes = layers.reduce((acc, l) => acc + (l.size ?? 0), 0);
	return {
		digest: entry?.Descriptor?.digest ?? null,
		architecture: entry?.Descriptor?.platform?.architecture ?? arch,
		compressedLayersBytes: layersBytes,
		compressedTotalBytes: layersBytes + configSize
	};
}

export function getLocalOciCompressedBytes(repoRoot, tempDir, arch = 'amd64') {
	const ociTar = path.join(tempDir, 'miru-bench-oci.tar');
	try {
		sh('docker', ['buildx', 'build', '--output', `type=oci,dest=${ociTar}`, '.'], {
			cwd: repoRoot,
			stdio: 'ignore'
		});
		const indexJson = JSON.parse(sh('tar', ['-xf', ociTar, 'index.json', '-O']));
		let manifestDigest = indexJson?.manifests?.[0]?.digest?.split(':')[1];
		if (!manifestDigest) {
			throw new Error('Missing manifest digest in OCI index.json');
		}
		let manifest = JSON.parse(sh('tar', ['-xf', ociTar, `blobs/sha256/${manifestDigest}`, '-O']));
		if (Array.isArray(manifest.manifests)) {
			const match = manifest.manifests.find((m) => m?.platform?.architecture === arch) ?? manifest.manifests[0];
			manifestDigest = match?.digest?.split(':')[1];
			manifest = JSON.parse(sh('tar', ['-xf', ociTar, `blobs/sha256/${manifestDigest}`, '-O']));
		}
		const layers = manifest?.layers ?? [];
		const configSize = manifest?.config?.size ?? 0;
		const layersBytes = layers.reduce((acc, l) => acc + (l.size ?? 0), 0);
		return {
			digest: `sha256:${manifestDigest}`,
			architecture: arch,
			compressedLayersBytes: layersBytes,
			compressedTotalBytes: layersBytes + configSize
		};
	} finally {
		rmSync(ociTar, { force: true });
	}
}

export function inspectPublishedImage(imageRef, arch = 'amd64') {
	const uncompressedBytes = Number(sh('docker', ['image', 'inspect', imageRef, '--format', '{{.Size}}']));
	let manifest = null;
	try {
		manifest = getManifestCompressedBytes(imageRef, arch);
	} catch {
		manifest = null;
	}
	return {
		image: imageRef,
		uncompressedBytes,
		uncompressedMiB: Number((uncompressedBytes / 1024 ** 2).toFixed(1)),
		compressedBytes: manifest?.compressedTotalBytes ?? null,
		compressedMiB: manifest ? Number((manifest.compressedTotalBytes / 1024 ** 2).toFixed(1)) : null,
		manifestAmd64: manifest
	};
}

function parseDockerMemBytes(rawMem) {
	const used = rawMem.split('/')[0].trim();
	const m = used.match(/^([\d.]+)\s*(B|KiB|MiB|GiB|kB|MB|GB)$/i);
	if (!m) return null;
	const val = Number(m[1]);
	const unit = m[2].toLowerCase();
	if (unit === 'b') return val;
	if (unit === 'kib') return val * 1024;
	if (unit === 'mib') return val * 1024 * 1024;
	if (unit === 'gib') return val * 1024 * 1024 * 1024;
	if (unit === 'kb') return val * 1000;
	if (unit === 'mb') return val * 1000 * 1000;
	if (unit === 'gb') return val * 1000 * 1000 * 1000;
	return null;
}

function readContainerRssBytes(containerName) {
	try {
		const id = sh('docker', ['inspect', '-f', '{{.Id}}', containerName]);
		const pidRaw = sh('docker', ['inspect', '-f', '{{.State.Pid}}', containerName]);
		const cgroupStatPath = `/sys/fs/cgroup/system.slice/docker-${id}.scope/memory.stat`;
		if (existsSync(cgroupStatPath)) {
			const statText = readFileSync(cgroupStatPath, 'utf8');
			const anonMatch = statText.match(/^anon\s+(\d+)/m);
			const fileMatch = statText.match(/^file\s+(\d+)/m);
			const memCur = Number(readFileSync(`/sys/fs/cgroup/system.slice/docker-${id}.scope/memory.current`, 'utf8').trim());
			if (anonMatch && fileMatch) {
				return {
					anonBytes: Number(anonMatch[1]),
					fileCacheBytes: Number(fileMatch[1]),
					cgroupCurrentBytes: memCur
				};
			}
		}
		if (pidRaw && Number(pidRaw) > 0) {
			const statusText = readFileSync(`/proc/${pidRaw}/status`, 'utf8');
			const vmRssMatch = statusText.match(/^VmRSS:\s+(\d+)\s+kB/m);
			if (vmRssMatch) {
				return { vmRssBytes: Number(vmRssMatch[1]) * 1024 };
			}
		}
	} catch {
		// Fall back to docker stats
	}
	return null;
}

export async function sampleContainerResources(containerNames, seconds = 30) {
	if (!containerNames || containerNames.length === 0) return {};
	const samples = Object.fromEntries(containerNames.map((n) => [n, { memBytes: [], anonBytes: [], cpuPct: [] }]));
	for (let i = 0; i < seconds; i++) {
		const out = sh('docker', ['stats', '--no-stream', '--format', '{{json .}}', ...containerNames]);
		for (const line of out.split('\n').filter(Boolean)) {
			const parsed = JSON.parse(line);
			const target = samples[parsed.Name];
			if (!target) continue;
			const mem = parseDockerMemBytes(parsed.MemUsage);
			const cpu = Number(String(parsed.CPUPerc).replace('%', '').trim());
			if (mem !== null) target.memBytes.push(mem);
			if (Number.isFinite(cpu)) target.cpuPct.push(cpu);
			const kernelMem = readContainerRssBytes(parsed.Name);
			if (kernelMem?.anonBytes != null) {
				target.anonBytes.push(kernelMem.anonBytes);
			}
		}
		if (i + 1 < seconds) await sleep(1_000);
	}
	const result = {};
	for (const name of containerNames) {
		result[name] = {
			workingSetMib: summarize(samples[name].memBytes.map((b) => b / (1024 * 1024))),
			anonRssMib: summarize(samples[name].anonBytes.map((b) => b / (1024 * 1024))),
			cpuPct: summarize(samples[name].cpuPct)
		};
	}
	return result;
}

export function sumStackResourceMedians(resourceMap, containerNames) {
	const present = containerNames.filter((n) => resourceMap?.[n]);
	if (present.length === 0) return null;
	const sumField = (field, stat = 'median') => {
		let total = 0;
		let any = false;
		for (const n of present) {
			const val = resourceMap[n]?.[field]?.[stat];
			if (typeof val === 'number' && Number.isFinite(val)) {
				total += val;
				any = true;
			}
		}
		return any ? Number(total.toFixed(2)) : null;
	};
	return {
		containers: present,
		workingSetMibMedian: sumField('workingSetMib', 'median'),
		anonRssMibMedian: sumField('anonRssMib', 'median'),
		cpuPctMedian: sumField('cpuPct', 'median'),
		cpuPctMean: sumField('cpuPct', 'mean')
	};
}

export function makeThreeActiveStreams() {
	return [
		{
			sessionKey: '9101',
			sessionId: 'bench-s1',
			ratingKey: '1001',
			type: 'movie',
			title: 'Benchmark Movie 1',
			year: 1995,
			durationMs: 6_600_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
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
		},
		{
			sessionKey: '9102',
			sessionId: 'bench-s2',
			ratingKey: '1151',
			type: 'episode',
			title: 'Episode 1',
			parentTitle: 'Season 1',
			grandparentTitle: 'Benchmark Series 1',
			parentIndex: 1,
			index: 1,
			year: 2018,
			durationMs: 3_120_000,
			viewOffsetMs: 900_000,
			state: 'playing',
			user: { id: '1002', title: 'Viewer 2' },
			player: {
				machineIdentifier: 'shield-1',
				product: 'Plex for Android (TV)',
				platform: 'Android',
				device: 'Shield TV',
				title: 'Shield TV',
				address: '192.168.1.55',
				local: true
			},
			bandwidthKbps: 11_200,
			location: 'lan',
			decision: 'direct_stream',
			videoResolution: '1080',
			videoCodec: 'hevc',
			audioCodec: 'eac3'
		},
		{
			sessionKey: '9103',
			sessionId: 'bench-s3',
			ratingKey: '1002',
			type: 'movie',
			title: 'Benchmark Movie 2',
			year: 1996,
			durationMs: 7_020_000,
			viewOffsetMs: 2_400_000,
			state: 'playing',
			user: { id: '1003', title: 'Viewer 3' },
			player: {
				machineIdentifier: 'web-1',
				product: 'Plex Web',
				platform: 'Chrome',
				device: 'Chrome',
				title: 'Chrome Web',
				address: '198.51.100.24',
				local: false
			},
			bandwidthKbps: 8_200,
			location: 'wan',
			decision: 'transcode',
			hwTranscode: true,
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'truehd'
		}
	];
}

export function makeOneSampleSession(state = 'playing') {
	return {
		...makeThreeActiveStreams()[0],
		sessionKey: '9001',
		sessionId: 'bench-rt-9001',
		state
	};
}
