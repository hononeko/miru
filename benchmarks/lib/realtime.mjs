import { Database } from 'bun:sqlite';
import { makeOneSampleSession, postMockSessions, sleep, summarize } from './docker.mjs';

export class SseWatcher {
	constructor(url, headers) {
		this.events = [];
		this.waiters = [];
		this.controller = new AbortController();
		this.ready = this.#connect(url, headers);
	}

	async #connect(url, headers) {
		const resp = await fetch(url, {
			headers: { ...headers, Accept: 'text/event-stream' },
			signal: this.controller.signal
		});
		if (resp.status !== 200 || !resp.body) {
			throw new Error(`SSE connection failed with HTTP ${resp.status}`);
		}
		const reader = resp.body.getReader();
		const decoder = new TextDecoder();
		let buf = '';
		let snapshotResolved = false;

		return new Promise((resolveSnapshot, rejectSnapshot) => {
			const readyTimer = setTimeout(() => {
				if (!snapshotResolved) {
					rejectSnapshot(new Error('Timed out after 15000ms waiting for initial SSE snapshot'));
				}
			}, 15_000);

			(async () => {
				try {
					while (true) {
						const { value, done } = await reader.read();
						if (done) break;
						buf += decoder.decode(value, { stream: true }).replace(/\r\n/g, '\n');
						const frames = buf.split('\n\n');
						buf = frames.pop() ?? '';
						for (const frame of frames) {
							let evName = 'message';
							const dataLines = [];
							for (const line of frame.split('\n')) {
								if (line.startsWith('event:')) evName = line.slice(6).trim();
								else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim());
							}
							if (dataLines.length === 0) continue;
							const payload = JSON.parse(dataLines.join('\n'));
							const item = { event: evName, data: payload, at: performance.now() };
							if (evName === 'snapshot' && !snapshotResolved) {
								snapshotResolved = true;
								clearTimeout(readyTimer);
								resolveSnapshot();
							} else {
								this.events.push(item);
								for (let i = this.waiters.length - 1; i >= 0; i--) {
									const w = this.waiters[i];
									if (w.pred(item)) {
										this.waiters.splice(i, 1);
										w.resolve(item);
									}
								}
							}
						}
					}
				} catch (err) {
					if (!snapshotResolved && err?.name !== 'AbortError') {
						clearTimeout(readyTimer);
						rejectSnapshot(err);
					}
				}
			})();
		});
	}

	waitFor(pred, label = 'SSE event', timeoutMs = 15_000) {
		const existingIdx = this.events.findIndex(pred);
		if (existingIdx !== -1) {
			const [hit] = this.events.splice(existingIdx, 1);
			return Promise.resolve(hit);
		}
		return new Promise((resolve, reject) => {
			const timer = setTimeout(() => {
				const idx = this.waiters.findIndex((w) => w.resolve === wrappedResolve);
				if (idx !== -1) this.waiters.splice(idx, 1);
				const seen = this.events
					.map((e) => `${e.event}:${e.data?.stream?.state ?? e.data?.sessionKey ?? ''}`)
					.join(', ');
				reject(new Error(`Timed out after ${timeoutMs}ms waiting for ${label} (buffered events: [${seen}])`));
			}, timeoutMs);
			const wrappedResolve = (item) => {
				clearTimeout(timer);
				resolve(item);
			};
			this.waiters.push({ pred, resolve: wrappedResolve });
		});
	}

	clear() {
		this.events.length = 0;
	}

	close() {
		this.controller.abort();
	}
}

export async function measureMiruRealtimeApi(miruUrl, apiKey, mockUrl, trials = 5) {
	await postMockSessions(mockUrl, [], null);
	await sleep(800);

	const sse = new SseWatcher(`${miruUrl}/api/v1/streams/events`, { 'X-Api-Key': apiKey });
	await sse.ready;
	sse.clear();

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	try {
		for (let i = 0; i < trials; i++) {
			sse.clear();
			const tStart = performance.now();
			await postMockSessions(mockUrl, [makeOneSampleSession('playing')], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'playing',
				viewOffset: 1_200_000
			});
			const evStart = await sse.waitFor(
				(e) => e.event === 'session_started' && e.data?.stream?.sessionKey === '9001',
				`session_started (trial ${i + 1})`
			);
			startMs.push(evStart.at - tStart);

			await sleep(700);
			sse.clear();

			const tPause = performance.now();
			await postMockSessions(mockUrl, [makeOneSampleSession('paused')], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'paused',
				viewOffset: 1_210_000
			});
			const evPause = await sse.waitFor(
				(e) => e.event === 'session_updated' && String(e.data?.stream?.state).toLowerCase() === 'paused',
				`session_updated=paused (trial ${i + 1})`
			);
			pauseMs.push(evPause.at - tPause);

			await sleep(700);
			sse.clear();

			const tStop = performance.now();
			await postMockSessions(mockUrl, [makeOneSampleSession('stopped')], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'stopped',
				viewOffset: 1_220_000
			});
			const evStop = await sse.waitFor(
				(e) => e.event === 'session_stopped' && e.data?.sessionKey === '9001',
				`session_stopped (trial ${i + 1})`
			);
			stopMs.push(evStop.at - tStop);

			await postMockSessions(mockUrl, [], null);
			await sleep(700);
		}
	} finally {
		sse.close();
	}

	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}

async function pollTautulliSessionTableUntil(tautulliDbPath, predicate, timeoutMs = 15_000) {
	const deadline = performance.now() + timeoutMs;
	while (performance.now() < deadline) {
		try {
			const db = new Database(tautulliDbPath, { readonly: true });
			try {
				const rows = db.query('SELECT session_key, state FROM sessions WHERE session_key = 9001').all();
				if (predicate(rows)) {
					return performance.now();
				}
			} finally {
				db.close();
			}
		} catch {
			// Ignore transient SQLITE_BUSY while Tautulli writes WAL
		}
		await sleep(15);
	}
	throw new Error('Timed out polling Tautulli sessions SQLite table');
}

export async function measureTautulliRealtimeBackendWs(tautulliDbPath, mockUrl, trials = 5) {
	await postMockSessions(mockUrl, [], null);
	await sleep(600);

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	for (let i = 0; i < trials; i++) {
		const tStart = performance.now();
		await postMockSessions(mockUrl, [makeOneSampleSession('playing')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'playing',
			viewOffset: 1_200_000
		});
		const atStart = await pollTautulliSessionTableUntil(tautulliDbPath, (rows) =>
			rows.some((r) => String(r.state).toLowerCase() === 'playing')
		);
		startMs.push(atStart - tStart);

		await sleep(500);

		const tPause = performance.now();
		await postMockSessions(mockUrl, [makeOneSampleSession('paused')], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'paused',
			viewOffset: 1_210_000
		});
		const atPause = await pollTautulliSessionTableUntil(tautulliDbPath, (rows) =>
			rows.some((r) => String(r.state).toLowerCase() === 'paused')
		);
		pauseMs.push(atPause - tPause);

		await sleep(500);

		const tStop = performance.now();
		await postMockSessions(mockUrl, [], {
			sessionKey: '9001',
			ratingKey: '1001',
			state: 'stopped',
			viewOffset: 1_220_000
		});
		const atStop = await pollTautulliSessionTableUntil(tautulliDbPath, (rows) => rows.length === 0);
		stopMs.push(atStop - tStop);

		await sleep(500);
	}

	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}

/**
 * Minimal Engine.IO v4 / Socket.io v4 client over native WebSocket for Tracearr `/socket.io`.
 */
export class TracearrSocketIoWatcher {
	constructor(baseUrl, cookieHeader) {
		this.events = [];
		this.waiters = [];
		this.ws = null;
		this.ready = this.#connect(baseUrl, cookieHeader);
	}

	#connect(baseUrl, cookieHeader) {
		const wsUrl = baseUrl.replace(/^http/, 'ws') + '/socket.io/?EIO=4&transport=websocket';
		return new Promise((resolve, reject) => {
			let settled = false;
			const timer = setTimeout(() => {
				if (!settled) {
					settled = true;
					reject(new Error('Timed out connecting to Tracearr Socket.io WebSocket'));
				}
			}, 15_000);

			const ws = new WebSocket(wsUrl, {
				headers: cookieHeader ? { Cookie: cookieHeader } : {}
			});
			this.ws = ws;

			ws.addEventListener('message', (ev) => {
				const msg = String(ev.data ?? '');
				// Engine.IO open packet: "0{...}" -> send Socket.io namespace connect "40"
				if (msg.startsWith('0')) {
					ws.send('40');
					return;
				}
				// Engine.IO ping "2" -> pong "3"
				if (msg === '2') {
					ws.send('3');
					return;
				}
				// Socket.io connect ack: "40{...}"
				if (msg.startsWith('40')) {
					if (!settled) {
						settled = true;
						clearTimeout(timer);
						resolve();
					}
					return;
				}
				// Socket.io connect_error: "44{...}"
				if (msg.startsWith('44')) {
					if (!settled) {
						settled = true;
						clearTimeout(timer);
						reject(new Error(`Tracearr Socket.io rejected connection: ${msg}`));
					}
					return;
				}
				// Socket.io event packet: "42[\"eventName\", payload]"
				if (msg.startsWith('42')) {
					try {
						const parsed = JSON.parse(msg.slice(2));
						if (Array.isArray(parsed) && typeof parsed[0] === 'string') {
							const item = { event: parsed[0], data: parsed[1], at: performance.now() };
							this.events.push(item);
							for (let i = this.waiters.length - 1; i >= 0; i--) {
								const w = this.waiters[i];
								if (w.pred(item)) {
									this.waiters.splice(i, 1);
									w.resolve(item);
								}
							}
						}
					} catch {
						// Ignore non-JSON Socket.io frames
					}
				}
			});

			ws.addEventListener('error', (err) => {
				if (!settled) {
					settled = true;
					clearTimeout(timer);
					reject(new Error(`Tracearr Socket.io WebSocket error: ${err?.message ?? err}`));
				}
			});
		});
	}

	waitFor(pred, label = 'Socket.io event', timeoutMs = 15_000) {
		const existingIdx = this.events.findIndex(pred);
		if (existingIdx !== -1) {
			const [hit] = this.events.splice(existingIdx, 1);
			return Promise.resolve(hit);
		}
		return new Promise((resolve, reject) => {
			const timer = setTimeout(() => {
				const idx = this.waiters.findIndex((w) => w.resolve === wrappedResolve);
				if (idx !== -1) this.waiters.splice(idx, 1);
				const seen = this.events
					.map((e) => `${e.event}:${typeof e.data === 'object' ? (e.data?.state ?? e.data?.id ?? '') : e.data}`)
					.join(', ');
				reject(new Error(`Timed out after ${timeoutMs}ms waiting for ${label} (buffered: [${seen}])`));
			}, timeoutMs);
			const wrappedResolve = (item) => {
				clearTimeout(timer);
				resolve(item);
			};
			this.waiters.push({ pred, resolve: wrappedResolve });
		});
	}

	clear() {
		this.events.length = 0;
	}

	close() {
		try {
			this.ws?.close();
		} catch {
			// Ignore
		}
	}
}

export async function measureTracearrRealtimeWs(tracearrUrl, cookieHeader, mockUrl, trials = 5) {
	await postMockSessions(mockUrl, [], null);
	await sleep(800);

	const sock = new TracearrSocketIoWatcher(tracearrUrl, cookieHeader);
	await sock.ready;
	sock.clear();

	const startMs = [];
	const pauseMs = [];
	const stopMs = [];

	try {
		for (let i = 0; i < trials; i++) {
			sock.clear();
			const tStart = performance.now();
			await postMockSessions(mockUrl, [makeOneSampleSession('playing')], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'playing',
				viewOffset: 1_200_000
			});
			const evStart = await sock.waitFor(
				(e) =>
					(e.event === 'session:started' || e.event === 'session:updated') &&
					String(e.data?.state ?? '').toLowerCase() === 'playing',
				`Tracearr session:started (trial ${i + 1})`
			);
			startMs.push(evStart.at - tStart);

			await sleep(700);
			sock.clear();

			const tPause = performance.now();
			await postMockSessions(mockUrl, [makeOneSampleSession('paused')], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'paused',
				viewOffset: 1_210_000
			});
			const evPause = await sock.waitFor(
				(e) => e.event === 'session:updated' && String(e.data?.state ?? '').toLowerCase() === 'paused',
				`Tracearr session:updated=paused (trial ${i + 1})`
			);
			pauseMs.push(evPause.at - tPause);

			await sleep(700);
			sock.clear();

			const tStop = performance.now();
			await postMockSessions(mockUrl, [], {
				sessionKey: '9001',
				ratingKey: '1001',
				state: 'stopped',
				viewOffset: 1_220_000
			});
			const evStop = await sock.waitFor(
				(e) => e.event === 'session:stopped',
				`Tracearr session:stopped (trial ${i + 1})`
			);
			stopMs.push(evStop.at - tStop);

			await sleep(700);
		}
	} finally {
		sock.close();
	}

	return {
		startMs: summarize(startMs),
		pauseMs: summarize(pauseMs),
		stopMs: summarize(stopMs)
	};
}
