import http from 'node:http';
import zlib from 'node:zlib';
import { sleep, summarize } from './docker.mjs';

function decompressBody(rawBuf, encoding) {
	if (!encoding || encoding === 'identity') return rawBuf;
	const enc = encoding.toLowerCase().trim();
	if (enc === 'gzip' || enc === 'x-gzip') return zlib.gunzipSync(rawBuf);
	if (enc === 'br') return zlib.brotliDecompressSync(rawBuf);
	if (enc === 'deflate') return zlib.inflateSync(rawBuf);
	return rawBuf;
}

function httpGetMeasured(urlStr, headers, agent) {
	return new Promise((resolve, reject) => {
		const parsed = new URL(urlStr);
		const req = http.request(
			{
				protocol: parsed.protocol,
				hostname: parsed.hostname,
				port: parsed.port,
				path: `${parsed.pathname}${parsed.search}`,
				method: 'GET',
				agent,
				headers: {
					'Accept-Encoding': 'gzip, deflate, br',
					...headers
				}
			},
			(res) => {
				const chunks = [];
				let wireBytes = 0;
				res.on('data', (chunk) => {
					wireBytes += chunk.length;
					chunks.push(chunk);
				});
				res.on('end', () => {
					try {
						const rawBuf = Buffer.concat(chunks);
						const encoding = String(res.headers['content-encoding'] ?? 'identity');
						const decodedBuf = decompressBody(rawBuf, encoding);
						resolve({
							status: res.statusCode ?? 0,
							headers: res.headers,
							wireBytes,
							decodedBytes: decodedBuf.length,
							encoding,
							decodedBuf
						});
					} catch (err) {
						reject(err);
					}
				});
			}
		);
		req.on('error', reject);
		req.end();
	});
}

async function waitIfRateLimited(headers, neededRequests) {
	const remRaw = headers?.['x-ratelimit-remaining'];
	const resetRaw = headers?.['x-ratelimit-reset'];
	if (remRaw == null) return;
	const remaining = Number(remRaw);
	if (Number.isFinite(remaining) && remaining < neededRequests + 15) {
		const resetSec = Number(resetRaw);
		const waitMs =
			Number.isFinite(resetSec) && resetSec > 0 && resetSec <= 120
				? (resetSec + 1) * 1000
				: 62_000;
		console.log(
			`  [rate-limit] Only ${remaining} requests left in window (need ${neededRequests}); waiting ${(waitMs / 1000).toFixed(1)}s for reset...`
		);
		await sleep(waitMs);
	}
}

export async function runHttpLatencyBench({
	name,
	workload = null,
	target = null,
	cacheMode = 'warm',
	makeRequest,
	totalRequests = 200,
	warmup = 20,
	concurrency = 1,
	beforeEach = null,
	respectRateLimit = false,
	validate
}) {
	const agent = new http.Agent({ keepAlive: true, maxSockets: Math.max(4, concurrency * 2) });

	try {
		// Pre-flight rate limit check if requested (e.g. Tracearr's 1000 req/min limiter)
		if (respectRateLimit) {
			const probe = makeRequest(0);
			const probeResp = await httpGetMeasured(probe.url, probe.headers ?? {}, agent);
			if (probeResp.status === 429) {
				const retryAfter = Number(probeResp.headers['retry-after'] ?? probeResp.headers['x-ratelimit-reset'] ?? 60);
				const waitMs = (Number.isFinite(retryAfter) && retryAfter > 0 ? retryAfter + 1 : 62) * 1000;
				console.log(`  [rate-limit] ${name} pre-flight hit 429; waiting ${(waitMs / 1000).toFixed(1)}s...`);
				await sleep(waitMs);
			} else {
				await waitIfRateLimited(probeResp.headers, warmup + totalRequests);
			}
		}

		// Warmup
		for (let i = 0; i < warmup; i++) {
			if (beforeEach) await beforeEach(i, true);
			const { url, headers } = makeRequest(i);
			const resp = await httpGetMeasured(url, headers ?? {}, agent);
			if (resp.status !== 200) {
				throw new Error(
					`${name} warmup #${i} failed: HTTP ${resp.status} -> ${resp.decodedBuf.toString('utf8').slice(0, 300)}`
				);
			}
			if (i === 0 && validate) {
				validate(resp.decodedBuf, resp.headers);
			}
		}

		const latenciesMs = [];
		let totalWireBytes = 0;
		let totalDecodedBytes = 0;
		let lastEncoding = 'identity';
		let nextIdx = 0;
		const benchStart = performance.now();

		async function worker() {
			while (true) {
				const idx = nextIdx++;
				if (idx >= totalRequests) break;
				if (beforeEach) await beforeEach(idx, false);
				const { url, headers } = makeRequest(idx);
				const t0 = performance.now();
				const resp = await httpGetMeasured(url, headers ?? {}, agent);
				const dt = performance.now() - t0;
				if (resp.status !== 200) {
					throw new Error(
						`${name} request #${idx} failed: HTTP ${resp.status} -> ${resp.decodedBuf.toString('utf8').slice(0, 300)}`
					);
				}
				if (idx === totalRequests - 1 && validate) {
					validate(resp.decodedBuf, resp.headers);
				}
				latenciesMs.push(dt);
				totalWireBytes += resp.wireBytes;
				totalDecodedBytes += resp.decodedBytes;
				lastEncoding = resp.encoding;
			}
		}

		await Promise.all(Array.from({ length: concurrency }, () => worker()));
		const totalElapsedSec = (performance.now() - benchStart) / 1000;
		// When beforeEach runs between requests (uncached sequential trials), compute RPS from measured latency sum
		const effectiveSec = beforeEach ? latenciesMs.reduce((a, b) => a + b, 0) / 1000 : totalElapsedSec;

		const result = {
			name,
			workload,
			target,
			cacheMode,
			concurrency,
			requests: totalRequests,
			rps: Number((totalRequests / Math.max(effectiveSec, 0.0001)).toFixed(1)),
			avgWireBytes: Math.round(totalWireBytes / totalRequests),
			avgDecodedBytes: Math.round(totalDecodedBytes / totalRequests),
			contentEncoding: lastEncoding,
			latencyMs: summarize(latenciesMs)
		};
		console.log(
			`  [bench] ${name} (${cacheMode}): p50=${result.latencyMs.p50}ms p95=${result.latencyMs.p95}ms p99=${result.latencyMs.p99}ms | ${result.rps} req/s | ${result.avgWireBytes}B wire (${result.contentEncoding})`
		);
		return result;
	} finally {
		agent.destroy();
	}
}
