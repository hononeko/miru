import crypto from 'node:crypto';
import { generateMockPng } from './lib/artwork.mjs';
import { DISPATCHARR_CHANNELS } from './lib/catalog.mjs';

const DEFAULTS = {
	host: process.env.MOCK_DISPATCHARR_HOST ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1',
	port: Number(process.env.MOCK_DISPATCHARR_PORT ?? 9191),
	username: process.env.MOCK_DISPATCHARR_USERNAME ?? 'admin',
	password: process.env.MOCK_DISPATCHARR_PASSWORD ?? 'mock-dev-password',
	apiKey: process.env.MOCK_DISPATCHARR_API_KEY ?? 'mock-dispatcharr-apikey',
	autoSimulate: (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false',
	version: '0.14.2-mock'
};

const CHANNELS = DISPATCHARR_CHANNELS;
const CHANNELS_BY_UUID = new Map(CHANNELS.map((c) => [c.uuid, c]));
const LOGOS_BY_ID = new Map(CHANNELS.map((c) => [String(c.logo_id), c]));

const CLIENT_PROFILES = [
	{
		clientId: 'cli-tivimate-lr',
		userAgent: 'TiviMate/4.7.0 (Android TV)',
		ipAddress: '192.168.1.42',
		outputFormat: 'ts',
		outputProfileId: null
	},
	{
		clientId: 'cli-vlc-remote',
		userAgent: 'VLC/3.0.20 LibVLC/3.0.20',
		ipAddress: '203.0.113.19',
		outputFormat: 'hls',
		outputProfileId: 7
	},
	{
		clientId: 'cli-infuse-atv',
		userAgent: 'Infuse/8.0 (Apple TV)',
		ipAddress: '192.168.1.88',
		outputFormat: 'ts',
		outputProfileId: null
	},
	{
		clientId: 'cli-kodi-office',
		userAgent: 'Kodi/21.1 (X11; Linux x86_64)',
		ipAddress: '192.168.1.114',
		outputFormat: 'ts',
		outputProfileId: null
	}
];

function currentProgramFor(channel, nowMs) {
	if (!channel.epgSlots || channel.epgSlots.length === 0) return null;
	const slotDurationMs = 30 * 60 * 1000;
	const slotIndex = Math.floor(nowMs / slotDurationMs);
	const startMs = slotIndex * slotDurationMs;
	const endMs = startMs + slotDurationMs;
	const slot = channel.epgSlots[slotIndex % channel.epgSlots.length];
	return {
		id: channel.id * 1000 + (slotIndex % 999),
		channel_uuid: channel.uuid,
		tvg_id: channel.tvg_id,
		title: slot.title,
		sub_title: slot.sub_title,
		start_time: new Date(startMs).toISOString(),
		end_time: new Date(endMs).toISOString()
	};
}

export function startDispatcharrMock(overrides = {}) {
	const cfg = { ...DEFAULTS, ...overrides };
	const validAccessTokens = new Set();
	const validRefreshTokens = new Set();

	const activeClients = new Map();
	const channelStartedAtSec = new Map();
	const channelStates = new Map();
	let bufferClearTimer = null;

	function setChannelState(channelUuid, state) {
		if (!CHANNELS_BY_UUID.has(channelUuid)) return false;
		if (!state || state === 'active') {
			channelStates.delete(channelUuid);
		} else {
			channelStates.set(channelUuid, String(state).trim().toLowerCase());
		}
		return true;
	}

	function triggerPeriodicBuffer(durationMs = 7_000) {
		const targetUuid = [...activeClients.values()].some((c) => c.channelUuid === 'ch-espn-hd')
			? 'ch-espn-hd'
			: [...activeClients.values()][0]?.channelUuid;
		if (!targetUuid) return;
		channelStates.set(targetUuid, 'buffering');
		if (bufferClearTimer) clearTimeout(bufferClearTimer);
		bufferClearTimer = setTimeout(() => {
			if (channelStates.get(targetUuid) === 'buffering') {
				channelStates.delete(targetUuid);
			}
			bufferClearTimer = null;
		}, durationMs);
	}

	function touchChannelStart(channelUuid) {
		if (!channelStartedAtSec.has(channelUuid)) {
			channelStartedAtSec.set(channelUuid, Date.now() / 1000);
		}
	}

	function pruneEmptyChannelStarts() {
		const inUse = new Set([...activeClients.values()].map((c) => c.channelUuid));
		for (const uuid of [...channelStartedAtSec.keys()]) {
			if (!inUse.has(uuid)) channelStartedAtSec.delete(uuid);
		}
	}

	function startClient({
		clientId = `cli-${crypto.randomBytes(3).toString('hex')}`,
		channelUuid = CHANNELS[0].uuid,
		userAgent = 'TiviMate/4.7.0 (Android TV)',
		ipAddress = '192.168.1.42',
		outputFormat = 'ts',
		outputProfileId = null
	} = {}) {
		if (!CHANNELS_BY_UUID.has(channelUuid)) return null;
		const entry = {
			clientId,
			channelUuid,
			userAgent,
			ipAddress,
			outputFormat,
			outputProfileId,
			connectedAtSec: Date.now() / 1000
		};
		activeClients.set(clientId, entry);
		touchChannelStart(channelUuid);
		return entry;
	}

	function stopClient(clientId) {
		let removed = 0;
		for (const id of [...activeClients.keys()]) {
			if (!clientId || id === clientId) {
				activeClients.delete(id);
				removed += 1;
			}
		}
		pruneEmptyChannelStarts();
		return removed;
	}

	function zapClient(clientId, nextChannelUuid = null) {
		const target = clientId ? activeClients.get(clientId) : [...activeClients.values()][0];
		if (!target) return null;
		const curIdx = CHANNELS.findIndex((c) => c.uuid === target.channelUuid);
		const chosen =
			nextChannelUuid && CHANNELS_BY_UUID.has(nextChannelUuid)
				? nextChannelUuid
				: CHANNELS[(curIdx + 1) % CHANNELS.length].uuid;
		target.channelUuid = chosen;
		target.connectedAtSec = Date.now() / 1000;
		touchChannelStart(chosen);
		pruneEmptyChannelStarts();
		return target;
	}

	function seedDefaultClients() {
		activeClients.clear();
		channelStartedAtSec.clear();
		channelStates.clear();
		// Multi-client shared channel (LAN Direct Stream + WAN Transcode) plus a 4K channel
		startClient({ ...CLIENT_PROFILES[0], channelUuid: 'ch-espn-hd' });
		startClient({ ...CLIENT_PROFILES[1], channelUuid: 'ch-espn-hd' });
		startClient({ ...CLIENT_PROFILES[2], channelUuid: 'ch-nhk-world' });
	}

	function buildProxyStatusPayload() {
		const nowSec = Date.now() / 1000;
		const byChannel = new Map();
		for (const client of activeClients.values()) {
			if (!byChannel.has(client.channelUuid)) byChannel.set(client.channelUuid, []);
			byChannel.get(client.channelUuid).push(client);
		}
		const channels = [];
		for (const [uuid, clients] of byChannel.entries()) {
			const meta = CHANNELS_BY_UUID.get(uuid);
			if (!meta) continue;
			const startedAt = channelStartedAtSec.get(uuid) ?? nowSec;
			const anyTranscoding = clients.some((c) => c.outputProfileId != null);
			channels.push({
				channel_id: meta.uuid,
				channel_name: meta.name,
				logo_id: meta.logo_id,
				state: channelStates.get(meta.uuid) ?? 'active',
				stream_profile: meta.stream_profile,
				stream_id: meta.id,
				stream_name: meta.name,
				uptime: Math.max(0, Number((nowSec - startedAt).toFixed(1))),
				started_at: startedAt,
				avg_bitrate_kbps: meta.avg_bitrate_kbps,
				video_codec: meta.video_codec,
				resolution: meta.resolution,
				source_fps: meta.source_fps,
				ffmpeg_speed: anyTranscoding ? 1.02 : null,
				audio_codec: meta.audio_codec,
				audio_channels: meta.audio_channels,
				stream_type: meta.stream_type,
				client_count: clients.length,
				clients: clients.map((c) => ({
					client_id: c.clientId,
					user_agent: c.userAgent,
					ip_address: c.ipAddress,
					connected_at: c.connectedAtSec,
					output_format: c.outputFormat,
					output_profile_id: c.outputProfileId
				}))
			});
		}
		return {
			count: channels.length,
			channels
		};
	}

	function checkAuth(req) {
		const apiKey = req.headers.get('x-api-key');
		if (apiKey && apiKey === cfg.apiKey) return true;
		const auth = req.headers.get('authorization') ?? '';
		const match = auth.match(/^Bearer\s+(.+)$/i);
		if (match && validAccessTokens.has(match[1].trim())) return true;
		return false;
	}

	async function handleFetch(req) {
		const url = new URL(req.url);
		const { pathname } = url;

		// --- Simulator Control API ---
		if (pathname === '/__mock/status' && req.method === 'GET') {
			return Response.json({
				service: 'mock-dispatcharr',
				url: `http://${cfg.host}:${cfg.port}`,
				autoSimulate: cfg.autoSimulate,
				activeClients: [...activeClients.values()],
				channels: CHANNELS.map((c) => ({
					uuid: c.uuid,
					name: c.name,
					channelNumber: c.channel_number,
					logoId: c.logo_id,
					state: channelStates.get(c.uuid) ?? 'active',
					currentProgram: currentProgramFor(c, Date.now())?.title ?? null
				}))
			});
		}

		if (pathname === '/__mock/clients/start' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const started = startClient(body);
			if (!started) return Response.json({ error: 'Unknown channelUuid' }, { status: 400 });
			return Response.json({ started, activeCount: activeClients.size });
		}

		if (pathname === '/__mock/clients/stop' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const removed = stopClient(body.clientId ?? null);
			return Response.json({ removed, activeCount: activeClients.size });
		}

		if (pathname === '/__mock/clients/zap' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const zapped = zapClient(body.clientId ?? null, body.channelUuid ?? null);
			if (!zapped) return Response.json({ error: 'No active client found to zap' }, { status: 404 });
			return Response.json({ zapped });
		}

		if (pathname === '/__mock/channels/state' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const channelUuid = body.channelUuid ?? 'ch-espn-hd';
			if (!setChannelState(channelUuid, body.state ?? 'active')) {
				return Response.json({ error: 'Unknown channelUuid' }, { status: 400 });
			}
			return Response.json({ channelUuid, state: channelStates.get(channelUuid) ?? 'active' });
		}

		if (pathname === '/__mock/reset' && req.method === 'POST') {
			seedDefaultClients();
			return Response.json({ activeCount: activeClients.size });
		}

		// --- Public Version Endpoint ---
		if (pathname === '/api/core/version/' || pathname === '/api/core/version') {
			return Response.json({
				version: cfg.version,
				timestamp: new Date().toISOString()
			});
		}

		// --- JWT Auth Endpoints ---
		if (
			(pathname === '/api/accounts/token/' || pathname === '/api/accounts/token') &&
			req.method === 'POST'
		) {
			const body = await req.json().catch(() => ({}));
			if (body.username !== cfg.username || body.password !== cfg.password) {
				return Response.json(
					{ detail: 'No active account found with the given credentials' },
					{ status: 401 }
				);
			}
			const access = `mock-disp-access-${crypto.randomBytes(12).toString('hex')}`;
			const refresh = `mock-disp-refresh-${crypto.randomBytes(12).toString('hex')}`;
			validAccessTokens.add(access);
			validRefreshTokens.add(refresh);
			return Response.json({ access, refresh });
		}

		if (
			(pathname === '/api/accounts/token/refresh/' ||
				pathname === '/api/accounts/token/refresh') &&
			req.method === 'POST'
		) {
			const body = await req.json().catch(() => ({}));
			if (!body.refresh || !validRefreshTokens.has(body.refresh)) {
				return Response.json({ detail: 'Token is invalid or expired' }, { status: 401 });
			}
			const access = `mock-disp-access-${crypto.randomBytes(12).toString('hex')}`;
			validAccessTokens.add(access);
			return Response.json({ access, refresh: body.refresh });
		}

		// --- Authenticated Endpoints ---
		if (!checkAuth(req)) {
			return Response.json(
				{ detail: 'Authentication credentials were not provided.' },
				{ status: 401 }
			);
		}

		if (pathname === '/proxy/ts/status' || pathname === '/proxy/ts/status/') {
			return Response.json(buildProxyStatusPayload());
		}

		if (pathname === '/api/channels/channels/' || pathname === '/api/channels/channels') {
			const results = CHANNELS.map((c) => ({
				id: c.id,
				uuid: c.uuid,
				name: c.name,
				effective_name: c.name,
				channel_number: c.channel_number,
				effective_channel_number: c.channel_number,
				logo_id: c.logo_id,
				effective_logo_id: c.logo_id,
				tvg_id: c.tvg_id,
				effective_tvg_id: c.tvg_id
			}));
			return Response.json({ count: results.length, results });
		}

		if (
			(pathname === '/api/epg/current-programs/' || pathname === '/api/epg/current-programs') &&
			req.method === 'POST'
		) {
			const body = await req.json().catch(() => ({}));
			const requested = Array.isArray(body.channel_uuids)
				? body.channel_uuids
				: CHANNELS.map((c) => c.uuid);
			const nowMs = Date.now();
			const programs = requested
				.map((uuid) => CHANNELS_BY_UUID.get(uuid))
				.filter(Boolean)
				.map((ch) => currentProgramFor(ch, nowMs))
				.filter(Boolean);
			return Response.json(programs);
		}

		const logoMatch = pathname.match(/^\/api\/channels\/logos\/(\d+)\/cache\/?$/);
		if (logoMatch) {
			const logoId = logoMatch[1];
			const ch = LOGOS_BY_ID.get(logoId);
			if (!ch) return Response.json({ detail: 'Not found.' }, { status: 404 });
			const png = generateMockPng(`dispatcharr:${ch.uuid}`, {
				width: 320,
				height: 180,
				style: 'channel',
				hue: ch.hue
			});
			return new Response(png, {
				status: 200,
				headers: {
					'Content-Type': 'image/png',
					'Content-Length': String(png.length)
				}
			});
		}

		return Response.json({ error: `Unhandled mock Dispatcharr path: ${pathname}` }, { status: 404 });
	}

	if (cfg.autoSimulate) {
		seedDefaultClients();
	}

	// Periodically zap/toggle a viewer every 75s (> Miru's default 30s minPlayDurationSeconds)
	let simStep = 0;
	const simTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		simStep += 1;
		if (simStep % 2 === 1) {
			const kodi = CLIENT_PROFILES[3];
			if (activeClients.has(kodi.clientId)) {
				stopClient(kodi.clientId);
			} else {
				const ch = CHANNELS[(simStep + 1) % CHANNELS.length];
				startClient({ ...kodi, channelUuid: ch.uuid });
			}
		} else {
			zapClient(CLIENT_PROFILES[2].clientId);
		}
	}, 75_000);

	// Buffer ESPN HD for 7s every 35s so Miru's live buffering state is observable
	const bufferTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		triggerPeriodicBuffer(7_000);
	}, 35_000);
	if (cfg.autoSimulate) {
		triggerPeriodicBuffer(7_000);
	}

	const server = Bun.serve({
		hostname: cfg.host,
		port: cfg.port,
		idleTimeout: 0,
		fetch: handleFetch
	});

	return {
		server,
		config: cfg,
		stop() {
			clearInterval(simTimer);
			clearInterval(bufferTimer);
			if (bufferClearTimer) clearTimeout(bufferClearTimer);
			server.stop(true);
		}
	};
}

if (import.meta.main) {
	const autoSimulate = !process.argv.includes('--no-auto') && DEFAULTS.autoSimulate;
	const instance = startDispatcharrMock({ autoSimulate });
	const { host, port, username, password, apiKey } = instance.config;
	console.log(`[dispatcharr] Listening on http://${host}:${port}`);
	console.log(
		`[dispatcharr] API Key: ${apiKey}  |  JWT login: username=${username} password=${password}`
	);
	console.log(`[dispatcharr] Control API: GET http://${host}:${port}/__mock/status`);

	const shutdown = () => {
		instance.stop();
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
