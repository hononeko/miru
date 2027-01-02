import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ActiveStreamDto } from '$api/types';
import { HEARTBEAT_INTERVAL_MS, STALL_AFTER_MS, StreamsStore } from './streams.svelte';

function makeStream(overrides: Partial<ActiveStreamDto> = {}): ActiveStreamDto {
	return {
		serverId: 'srv-1',
		sessionKey: 'sess-1',
		sessionId: 'abc',
		user: {
			id: 'u-1',
			username: 'sergiu',
			displayName: 'Sergiu',
			avatarUrl: '/api/v1/users/u-1/avatar'
		},
		media: {
			ratingKey: 'rk-1',
			mediaType: 'episode',
			title: "Trojan's Horse",
			grandparentTitle: 'Severance',
			parentIndex: 2,
			mediaIndex: 5,
			year: 2025,
			thumbUrl: '/api/v1/media/rk-1/thumb',
			librarySectionKey: '2',
			durationMs: 3_480_000
		},
		player: {
			name: 'Apple TV 4K',
			platform: 'tvOS',
			product: 'Plex for Apple TV',
			location: 'lan'
		},
		technical: {
			streamDecision: 'transcode',
			hwTranscode: true,
			videoCodec: 'hevc',
			videoResolution: '4k',
			bandwidthKbps: 24_800,
			throttled: true
		},
		state: 'playing',
		viewOffsetMs: 1_200_000,
		progressPercent: 34.5,
		startedAtMs: 1000,
		lastSeenAtMs: 2000,
		pausedDurationSec: 0,
		...overrides
	};
}

const EMPTY_SUMMARY = {
	totalStreams: 0,
	directPlay: 0,
	directStream: 0,
	transcode: 0,
	hwTranscode: 0,
	totalBandwidthKbps: 0,
	lanBandwidthKbps: 0,
	wanBandwidthKbps: 0
};

describe('StreamsStore SSE state transitions', () => {
	it('applies snapshot, started, updated, and stopped events without duplicates', () => {
		const store = new StreamsStore();

		store.applySnapshot({
			totalCount: 1,
			serverName: 'Kerrlab Plex',
			streams: [makeStream()],
			summary: { ...EMPTY_SUMMARY, totalStreams: 1, transcode: 1, hwTranscode: 1, totalBandwidthKbps: 24_800, lanBandwidthKbps: 24_800 }
		});
		expect(store.totalCount).toBe(1);
		expect(store.serverName).toBe('Kerrlab Plex');
		expect(store.totalBandwidthKbps).toBe(24_800);
		expect(store.lanBandwidthKbps).toBe(24_800);
		expect(store.wanBandwidthKbps).toBe(0);

		const second = makeStream({
			sessionKey: 'sess-2',
			media: { ...makeStream().media, ratingKey: 'rk-2', title: 'Dune' },
			player: { location: 'wan' },
			technical: { ...makeStream().technical, bandwidthKbps: 8_000 },
			startedAtMs: 3000
		});
		store.applyStarted({ timestampMs: 3000, stream: second });
		expect(store.totalCount).toBe(2);
		expect(store.streams.map((s) => s.sessionKey)).toEqual(['sess-1', 'sess-2']);
		expect(store.totalBandwidthKbps).toBe(32_800);
		expect(store.wanBandwidthKbps).toBe(8_000);

		store.applyUpdated({
			timestampMs: 4000,
			stream: { ...second, state: 'paused', progressPercent: 55, pausedDurationSec: 300, currentPausedDurationSec: 60 },
			previousState: 'playing',
			previousStreamDecision: 'transcode',
			streamDecisionChanged: false
		});
		expect(store.totalCount).toBe(2);
		expect(store.streams.map((s) => s.sessionKey)).toEqual(['sess-1', 'sess-2']);
		expect(store.streams.find((s) => s.sessionKey === 'sess-2')?.state).toBe('paused');
		expect(store.streams.find((s) => s.sessionKey === 'sess-2')?.currentPausedDurationSec).toBe(60);

		// Roaming WAN -> LAN and LAN -> WAN updates player.location in place and shifts bandwidth totals
		store.applyUpdated({
			timestampMs: 4500,
			stream: { ...second, player: { ...second.player, location: 'lan', ipAddress: '192.168.1.145' } },
			previousState: 'paused',
			previousStreamDecision: 'transcode',
			streamDecisionChanged: false
		});
		expect(store.streams.find((s) => s.sessionKey === 'sess-2')?.player.location).toBe('lan');
		expect(store.lanBandwidthKbps).toBe(32_800);
		expect(store.wanBandwidthKbps).toBe(0);

		store.applyUpdated({
			timestampMs: 4600,
			stream: { ...second, player: { ...second.player, location: 'wan', ipAddress: '185.32.2.114' } },
			previousState: 'paused',
			previousStreamDecision: 'transcode',
			streamDecisionChanged: false
		});
		expect(store.streams.find((s) => s.sessionKey === 'sess-2')?.player.location).toBe('wan');
		expect(store.lanBandwidthKbps).toBe(24_800);
		expect(store.wanBandwidthKbps).toBe(8_000);

		// Re-applying a snapshot out of order preserves oldest-first ordering matching live append order
		store.applySnapshot({
			totalCount: 2,
			serverName: 'Kerrlab Plex',
			streams: [second, makeStream()],
			summary: { ...EMPTY_SUMMARY, totalStreams: 2, transcode: 2, hwTranscode: 2, totalBandwidthKbps: 32_800, lanBandwidthKbps: 24_800, wanBandwidthKbps: 8_000 }
		});
		expect(store.streams.map((s) => s.sessionKey)).toEqual(['sess-1', 'sess-2']);

		store.applyStopped({
			timestampMs: 5000,
			serverId: 'srv-1',
			sessionKey: 'sess-1',
			ratingKey: 'rk-1',
			userId: 'u-1',
			reason: 'STOPPED',
			mergedIntoHistory: false,
			stream: makeStream()
		});
		expect(store.totalCount).toBe(1);
		expect(store.streams[0].sessionKey).toBe('sess-2');

		store.applySnapshot({ totalCount: 0, streams: [], summary: EMPTY_SUMMARY });
		expect(store.serverName).toBeNull();

		store.applySnapshot({ totalCount: 0, serverName: 'Kerrlab Plex', streams: [], summary: EMPTY_SUMMARY });
		expect(store.serverName).toBe('Kerrlab Plex');
		store.disconnect();
		expect(store.serverName).toBeNull();
	});
});

vi.mock('$app/env', () => ({ browser: true }));

/** Stands in for the browser's EventSource so a test can deliver events, or stop delivering them */
class FakeEventSource {
	static instances: FakeEventSource[] = [];
	readonly listeners = new Map<string, Array<(ev: MessageEvent) => void>>();
	onerror: (() => void) | null = null;
	closed = false;

	constructor(readonly url: string) {
		FakeEventSource.instances.push(this);
	}

	addEventListener(type: string, listener: (ev: MessageEvent) => void): void {
		this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener]);
	}

	emit(type: string, data: unknown = {}): void {
		for (const listener of this.listeners.get(type) ?? []) {
			listener({ data: JSON.stringify(data) } as MessageEvent);
		}
	}

	close(): void {
		this.closed = true;
	}

	static latest(): FakeEventSource {
		return FakeEventSource.instances[FakeEventSource.instances.length - 1];
	}
}

describe('StreamsStore live connection watchdog', () => {
	const snapshot = { totalCount: 1, streams: [makeStream()] };

	beforeEach(() => {
		vi.useFakeTimers();
		FakeEventSource.instances = [];
		vi.stubGlobal('EventSource', FakeEventSource);
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.unstubAllGlobals();
	});

	it('counts as live only once the snapshot arrives, not when the connection opens', () => {
		const store = new StreamsStore();
		store.connect();
		const es = FakeEventSource.latest();

		es.emit('open');
		expect(store.status).toBe('connecting');
		expect(store.isLive).toBe(false);

		es.emit('snapshot', snapshot);
		expect(store.status).toBe('connected');
		expect(store.isLive).toBe(true);
		expect(store.lastEventAtMs).toBe(Date.now());
		store.disconnect();
	});

	it('stays live while heartbeats arrive, even with nothing else to report', () => {
		const store = new StreamsStore();
		store.connect();
		FakeEventSource.latest().emit('snapshot', snapshot);

		for (let i = 0; i < 6; i++) {
			vi.advanceTimersByTime(HEARTBEAT_INTERVAL_MS);
			FakeEventSource.latest().emit('heartbeat', { serverTimeMs: Date.now() });
		}

		expect(store.status).toBe('connected');
		expect(FakeEventSource.instances).toHaveLength(1);
		expect(FakeEventSource.latest().closed).toBe(false);
		store.disconnect();
	});

	it('stops claiming to be live and reconnects when events stop arriving on an open connection', () => {
		const store = new StreamsStore();
		store.connect();
		const stalled = FakeEventSource.latest();
		stalled.emit('snapshot', snapshot);
		const lastEventAtMs = store.lastEventAtMs;

		vi.advanceTimersByTime(STALL_AFTER_MS - 1_000);
		expect(store.status).toBe('connected');

		vi.advanceTimersByTime(2_000);
		expect(store.status).toBe('reconnecting');
		expect(store.isLive).toBe(false);
		expect(stalled.closed).toBe(true);
		// The last known streams stay on screen, and so does when they were last heard of
		expect(store.totalCount).toBe(1);
		expect(store.lastEventAtMs).toBe(lastEventAtMs);

		// After the backoff a new connection replaces the stalled one, and its snapshot makes the page live again
		vi.advanceTimersByTime(1_000);
		const fresh = FakeEventSource.latest();
		expect(fresh).not.toBe(stalled);
		fresh.emit('snapshot', snapshot);
		expect(store.status).toBe('connected');
		store.disconnect();
	});

	it('gives up on a connection that opens but never sends its snapshot', () => {
		const store = new StreamsStore();
		store.connect();
		const silent = FakeEventSource.latest();
		silent.emit('open');

		vi.advanceTimersByTime(STALL_AFTER_MS + 1_000);

		expect(silent.closed).toBe(true);
		expect(store.status).toBe('reconnecting');
		store.disconnect();
	});

	it('clears streams and lastEventAtMs on disconnect so re-login never leaks prior session state', () => {
		const store = new StreamsStore();
		store.connect();
		FakeEventSource.latest().emit('snapshot', snapshot);
		expect(store.totalCount).toBe(1);
		expect(store.lastEventAtMs).not.toBeNull();

		store.disconnect();
		expect(store.status).toBe('offline');
		expect(store.streams).toEqual([]);
		expect(store.lastEventAtMs).toBeNull();
		expect(store.lastUpdatedAtMs).toBeNull();
	});

	it('ignores stale socket errors/events and prevents duplicate reconnect timers', () => {
		const store = new StreamsStore();
		store.connect();
		const first = FakeEventSource.latest();
		first.emit('snapshot', snapshot);

		// Stall closes `first` and schedules a reconnect
		vi.advanceTimersByTime(STALL_AFTER_MS + 1_000);
		expect(first.closed).toBe(true);
		// Late onerror from the closed first socket must not schedule a duplicate reconnect
		first.onerror?.();
		first.emit('snapshot', snapshot);
		expect(store.status).toBe('reconnecting');

		// Advancing past backoff opens exactly one replacement socket
		vi.advanceTimersByTime(2_000);
		expect(FakeEventSource.instances).toHaveLength(2);
		store.disconnect();
	});

	it('heartbeats before the initial snapshot do not mask a wedged connection', () => {
		const store = new StreamsStore();
		store.connect();
		const wedged = FakeEventSource.latest();
		wedged.emit('open');

		// Even if heartbeats keep arriving, no valid snapshot arrived so the stall timer must fire
		vi.advanceTimersByTime(HEARTBEAT_INTERVAL_MS);
		wedged.emit('heartbeat', { serverTimeMs: Date.now() });
		vi.advanceTimersByTime(STALL_AFTER_MS);

		expect(wedged.closed).toBe(true);
		expect(store.status).toBe('reconnecting');
		store.disconnect();
	});

	it('stops watching once disconnected', () => {
		const store = new StreamsStore();
		store.connect();
		FakeEventSource.latest().emit('snapshot', snapshot);
		store.disconnect();

		vi.advanceTimersByTime(STALL_AFTER_MS * 3);

		expect(store.status).toBe('offline');
		expect(FakeEventSource.instances).toHaveLength(1);
	});

	it('dispatches server_status SSE events to listeners, updates lastEventAtMs, ignores malformed frames, and unsubscribes', () => {
		const store = new StreamsStore();
		const received: unknown[] = [];
		const unsub = store.onServerStatus((payload) => received.push(payload));

		store.connect();
		const es = FakeEventSource.latest();
		es.emit('snapshot', snapshot);

		vi.advanceTimersByTime(5_000);
		const expectedTime = Date.now();
		const serversPayload = {
			servers: [
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: false,
					websocketEnabled: true,
					websocketState: 'BACKOFF'
				}
			]
		};
		es.emit('server_status', serversPayload);
		expect(received).toEqual([serversPayload]);
		expect(store.lastEventAtMs).toBe(expectedTime);

		// Malformed or non-array payloads are ignored cleanly
		for (const listener of es.listeners.get('server_status') ?? []) {
			listener({ data: 'not-json' } as MessageEvent);
			listener({ data: JSON.stringify({ wrong: true }) } as MessageEvent);
		}
		expect(received).toHaveLength(1);

		unsub();
		es.emit('server_status', serversPayload);
		expect(received).toHaveLength(1);
		store.disconnect();
	});

	it('patches sessionId in place when session_updated populates or rotates it', () => {
		const store = new StreamsStore();
		store.connect();
		const es = FakeEventSource.latest();
		const baseStream = snapshot.streams[0];
		es.emit('snapshot', { streams: [{ ...baseStream, sessionId: undefined }], totalCount: 1 });
		expect(store.streams[0]?.sessionId).toBeUndefined();

		es.emit('session_updated', {
			stream: { ...baseStream, sessionId: 'sess-live-1', viewOffsetMs: 25_000 }
		});
		expect(store.streams[0]?.sessionId).toBe('sess-live-1');

		es.emit('session_updated', {
			stream: { ...baseStream, sessionId: 'sess-live-2', viewOffsetMs: 35_000 }
		});
		expect(store.streams[0]?.sessionId).toBe('sess-live-2');
		store.disconnect();
	});

	it('reconnectNow cancels pending backoff and immediately opens a fresh connection from reconnecting or offline', () => {
		const store = new StreamsStore();
		store.connect();
		const first = FakeEventSource.latest();
		first.emit('snapshot', snapshot);

		// Simulate connection drop -> enters reconnecting backoff
		first.onerror?.();
		expect(store.status).toBe('reconnecting');
		expect(FakeEventSource.instances).toHaveLength(1);

		// Manual reconnect opens a fresh socket immediately without waiting for backoff
		store.reconnectNow();
		expect(store.status).toBe('connecting');
		expect(FakeEventSource.instances).toHaveLength(2);
		const second = FakeEventSource.latest();
		second.emit('snapshot', snapshot);
		expect(store.status).toBe('connected');

		// Manual reconnect also works when disconnected/offline
		store.disconnect();
		expect(store.status).toBe('offline');
		store.reconnectNow();
		expect(store.status).toBe('connecting');
		expect(FakeEventSource.instances).toHaveLength(3);
		store.disconnect();
	});

	it('patches snapshot streams in place without replacing array or firing onStreamsChange when keys are unchanged', () => {
		const onStreamsChange = vi.fn();
		const store = new StreamsStore({ onStreamsChange });
		const first = makeStream({ sessionKey: 's1', viewOffsetMs: 1000 });
		first.technical.bandwidthKbps = 12_000;

		store.applySnapshot({
			totalCount: 1,
			serverName: 'Main',
			streams: [first],
			summary: { ...EMPTY_SUMMARY, totalStreams: 1, totalBandwidthKbps: 12_000, lanBandwidthKbps: 12_000 }
		});
		const arrayRef = store.streams;
		const itemRef = store.streams[0];
		expect(onStreamsChange).toHaveBeenCalledTimes(1);
		expect(store.totalBandwidthKbps).toBe(12_000);

		const updated = makeStream({ sessionKey: 's1', viewOffsetMs: 5000 });
		updated.technical.bandwidthKbps = 18_500;
		store.applySnapshot({
			totalCount: 1,
			serverName: 'Main',
			streams: [updated],
			summary: { ...EMPTY_SUMMARY, totalStreams: 1, totalBandwidthKbps: 18_500, lanBandwidthKbps: 18_500 }
		});

		expect(store.streams).toBe(arrayRef);
		expect(store.streams[0]).toBe(itemRef);
		expect(store.streams[0].viewOffsetMs).toBe(5000);
		expect(store.totalBandwidthKbps).toBe(18_500);
		expect(onStreamsChange).toHaveBeenCalledTimes(1);
		expect(store.visibleBandwidthTotals.total).toBe(18_500);

		const second = makeStream({ sessionKey: 's2', viewOffsetMs: 2000 });
		store.applySnapshot({
			totalCount: 2,
			serverName: 'Main',
			streams: [updated, second],
			summary: { ...EMPTY_SUMMARY, totalStreams: 2 }
		});
		expect(store.streams).not.toBe(arrayRef);
		expect(store.streams[0]).toBe(itemRef);
		expect(onStreamsChange).toHaveBeenCalledTimes(2);
	});

	it('invokes onStreamsChange on initial empty snapshot after disconnect, then skips steady-state identical empty snapshots', () => {
		const onStreamsChange = vi.fn();
		const store = new StreamsStore({ onStreamsChange });

		store.applySnapshot({
			totalCount: 1,
			serverName: 'Main',
			streams: [makeStream({ sessionKey: 's1' })],
			summary: { ...EMPTY_SUMMARY, totalStreams: 1 }
		});
		expect(onStreamsChange).toHaveBeenCalledTimes(1);

		store.disconnect();
		expect(store.streams).toEqual([]);
		expect(store.lastUpdatedAtMs).toBeNull();
		expect(onStreamsChange).toHaveBeenCalledTimes(1);

		// First snapshot after reconnect is empty (0 === 0), yet must still notify to sync pending terminations
		store.applySnapshot({
			totalCount: 0,
			serverName: 'Main',
			streams: [],
			summary: EMPTY_SUMMARY
		});
		expect(onStreamsChange).toHaveBeenCalledTimes(2);
		expect(onStreamsChange).toHaveBeenLastCalledWith([]);

		// Subsequent steady-state empty snapshot with unchanged keys/order skips onStreamsChange
		store.applySnapshot({
			totalCount: 0,
			serverName: 'Main',
			streams: [],
			summary: EMPTY_SUMMARY
		});
		expect(onStreamsChange).toHaveBeenCalledTimes(2);
	});

	it('clears stale streams and reconnects EventSource when bindAccount scopeKey changes for the same account', () => {
		const store = new StreamsStore();
		store.bindAccount('acc-1', 'acc-1\u0001ADMIN\u0001');
		store.connect();
		const first = FakeEventSource.latest();
		first.emit('snapshot', snapshot);
		expect(store.streams).toHaveLength(1);
		expect(store.serverName).toBeNull();
		store.serverName = 'Main Plex';

		// Unchanged account + scopeKey is a no-op
		store.bindAccount('acc-1', 'acc-1\u0001ADMIN\u0001');
		expect(FakeEventSource.instances).toHaveLength(1);
		expect(store.streams).toHaveLength(1);
		expect(store.serverName).toBe('Main Plex');

		// Same accountId, downgraded role/link scopeKey clears stale streams and opens a fresh EventSource
		store.bindAccount('acc-1', 'acc-1\u0001USER\u0001u-1');
		expect(first.closed).toBe(true);
		expect(FakeEventSource.instances).toHaveLength(2);
		expect(store.streams).toEqual([]);
		expect(store.lastEventAtMs).toBeNull();
		expect(store.lastUpdatedAtMs).toBeNull();
		expect(store.serverName).toBeNull();
		expect(store.status).toBe('connecting');

		store.disconnect({ clearCursor: true });
	});

	it('updates lastStoppedAtMs on applyStopped and snapshot drops, not on applyStarted or applyUpdated', () => {
		const store = new StreamsStore();
		expect(store.lastStoppedAtMs).toBeNull();

		const s1 = makeStream({ sessionKey: 's1' });
		const s2 = makeStream({ sessionKey: 's2' });

		vi.setSystemTime(10_000);
		store.applySnapshot({ totalCount: 1, streams: [s1], summary: { ...EMPTY_SUMMARY, totalStreams: 1 } });
		expect(store.lastStoppedAtMs).toBeNull();

		vi.setSystemTime(12_000);
		store.applyStarted({ timestampMs: 12_000, stream: s2 });
		expect(store.lastStoppedAtMs).toBeNull();

		vi.setSystemTime(15_000);
		store.applyUpdated({
			timestampMs: 15_000,
			stream: { ...s2, state: 'paused' },
			previousState: 'playing',
			previousStreamDecision: 'transcode',
			streamDecisionChanged: false
		});
		expect(store.lastStoppedAtMs).toBeNull();

		vi.setSystemTime(20_000);
		store.applyStopped({
			timestampMs: 20_000,
			serverId: 'srv-1',
			sessionKey: 's1',
			ratingKey: 'rk-1',
			userId: 'u-1',
			reason: 'STOPPED',
			mergedIntoHistory: false,
			stream: s1
		});
		expect(store.lastStoppedAtMs).toBe(20_000);

		// Snapshot dropping s2 advances lastStoppedAtMs
		vi.setSystemTime(30_000);
		store.applySnapshot({ totalCount: 0, streams: [], summary: EMPTY_SUMMARY });
		expect(store.lastStoppedAtMs).toBe(30_000);

		store.disconnect();
		expect(store.lastStoppedAtMs).toBeNull();
	});
});
