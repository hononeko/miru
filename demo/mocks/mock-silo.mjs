import crypto from 'node:crypto';
import { generateMockPng } from './lib/artwork.mjs';
import { MOVIES, SHOWS, isoDaysAgo } from './lib/catalog.mjs';
import { MOCK_PLAYERS, MOCK_USERS, MOCK_USERS_BY_KEY } from './lib/users.mjs';

const DEFAULTS = {
	host: process.env.MOCK_SILO_HOST ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1',
	port: Number(process.env.MOCK_SILO_PORT ?? 8090),
	apiKey: process.env.MOCK_SILO_API_KEY ?? 'mock-silo-apikey',
	serverName: process.env.MOCK_SILO_NAME ?? 'Cinema Silo',
	serverId: process.env.MOCK_SILO_SERVER_ID ?? 'miru-demo-silo-001',
	autoSimulate: (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false',
	version: '2.4.0-mock'
};

const SILO_WS_PROTOCOL = 'silo.events.v2';
const SILO_TICKET_PREFIX = 'silo.ticket.';

function buildSiloCatalog() {
	const movies = [];
	const series = [];
	const episodes = [];
	const byId = new Map();
	const hueById = new Map();

	const addItem = (item, hue) => {
		byId.set(item.content_id, item);
		if (hue !== undefined) hueById.set(item.content_id, hue);
	};

	for (const m of MOVIES) {
		if (!m.servers.includes('silo')) continue;
		const item = {
			content_id: m.siloId,
			type: 'movie',
			title: m.title,
			year: m.year,
			added_at: isoDaysAgo(m.addedDaysAgo),
			release_date: m.releaseDate,
			content_rating: m.rating,
			genres: m.genres,
			studios: [m.studio],
			cast: m.cast.map((name, order) => ({ name, order })),
			crew: m.directors.map((name) => ({ name, job: 'Director' })),
			library_ids: ['silo-lib-movies'],
			poster_url: `/api/v2/item-posters/${m.siloId}?sig=mock`,
			tmdb_id: m.tmdbId,
			imdb_id: m.imdbId,
			versions: [
				{
					file_id: `file-${m.siloId}`,
					library_id: 'silo-lib-movies',
					resolution: m.resolution === '4k' ? '2160p' : '1080p',
					codec_video: m.videoCodec,
					dynamic_range: m.dynamicRange,
					codec_audio: m.audioCodec,
					audio_channels: m.audioChannels,
					container: m.container,
					bitrate_kbps: m.bitrateKbps,
					file_size: m.fileSizeBytes
				}
			],
			_durationSec: m.durationMin * 60,
			_meta: m
		};
		movies.push(item);
		addItem(item, m.hue);
	}

	for (const sh of SHOWS) {
		if (!sh.servers.includes('silo')) continue;
		const seriesItem = {
			content_id: sh.siloId,
			type: 'series',
			title: sh.title,
			year: sh.year,
			added_at: isoDaysAgo(sh.seasons[0]?.episodes[0]?.addedDaysAgo ?? 90),
			first_air_date: sh.firstAirDate,
			content_rating: sh.rating,
			genres: sh.genres,
			networks: [sh.studio],
			cast: sh.cast.map((name, order) => ({ name, order })),
			crew: [],
			library_ids: ['silo-lib-series'],
			poster_url: `/api/v2/item-posters/${sh.siloId}?sig=mock`,
			tmdb_id: sh.tmdbId,
			tvdb_id: sh.tvdbId,
			imdb_id: sh.imdbId,
			versions: []
		};
		series.push(seriesItem);
		addItem(seriesItem, sh.hue);

		for (const sn of sh.seasons) {
			for (const ep of sn.episodes) {
				const epItem = {
					content_id: ep.siloId,
					type: 'episode',
					title: ep.title,
					year: sh.year,
					added_at: isoDaysAgo(ep.addedDaysAgo),
					air_date: sh.firstAirDate,
					content_rating: sh.rating,
					genres: sh.genres,
					networks: [sh.studio],
					cast: sh.cast.map((name, order) => ({ name, order })),
					crew: [],
					library_ids: ['silo-lib-series'],
					poster_url: `/api/v2/item-posters/${ep.siloId}?sig=mock`,
					series_id: sh.siloId,
					series_title: sh.title,
					season_number: sn.seasonNumber,
					episode_number: ep.ep,
					versions: [
						{
							file_id: `file-${ep.siloId}`,
							library_id: 'silo-lib-series',
							resolution: ep.resolution === '4k' ? '2160p' : '1080p',
							codec_video: ep.videoCodec,
							dynamic_range: ep.dynamicRange,
							codec_audio: ep.audioCodec,
							audio_channels: 6,
							container: 'mkv',
							bitrate_kbps: ep.bitrateKbps,
							file_size: ep.sizeBytes
						}
					],
					_durationSec: ep.durationMin * 60,
					_meta: { ...ep, show: sh, seasonNumber: sn.seasonNumber }
				};
				episodes.push(epItem);
				addItem(epItem, sh.hue);
			}
		}
	}

	return { movies, series, episodes, all: [...movies, ...series, ...episodes], byId, hueById };
}

function stripInternal(item) {
	if (!item) return item;
	const { _durationSec, _meta, ...clean } = item;
	return clean;
}

/**
 * Generates deterministic, telemetry-rich historical Silo playback records across 2025 & 2026
 * so Miru's native Silo history importer populates cross-server history, Wrapped, and Highlights.
 */
function buildDeterministicSiloHistory(catalog, siloUsers) {
	const watchableMovies = catalog.movies.filter((m) => !m._meta?.staleNeverWatched);
	const playableItems = [...watchableMovies, ...catalog.episodes];
	const players = [
		MOCK_PLAYERS.appleTv4k,
		MOCK_PLAYERS.shieldTv,
		MOCK_PLAYERS.chromeWeb,
		MOCK_PLAYERS.safariIos,
		MOCK_PLAYERS.desktopHtpc
	];
	const scenarios = [
		{ playMethod: 'direct_play', videoDecision: 'direct_play', audioDecision: 'direct_play', hwAccel: null, toneMap: null, reasons: [] },
		{ playMethod: 'direct_play', videoDecision: 'direct_play', audioDecision: 'direct_play', hwAccel: null, toneMap: null, reasons: [] },
		{ playMethod: 'direct_stream', videoDecision: 'copy', audioDecision: 'transcode', hwAccel: null, toneMap: null, reasons: ['container_unsupported', 'audio_codec_unsupported'] },
		{ playMethod: 'transcode', videoDecision: 'transcode', audioDecision: 'transcode', hwAccel: 'vaapi', toneMap: 'bt2390', reasons: ['bandwidth_limit', 'dynamic_range_unsupported'] },
		{ playMethod: 'transcode', videoDecision: 'transcode', audioDecision: 'copy', hwAccel: 'nvenc', toneMap: null, reasons: ['video_codec_unsupported'] },
		{ playMethod: 'transcode', videoDecision: 'transcode', audioDecision: 'transcode', hwAccel: 'software', toneMap: null, reasons: ['subtitle_burn_in'] }
	];

	let rng = 0x73696c6f;
	const randInt = (max) => {
		rng = (Math.imul(rng, 1664525) + 1013904223) >>> 0;
		return (rng >>> 12) % max;
	};

	const nowMs = Date.now();
	const entries = [];
	const totalCount = 180;

	for (let i = 0; i < totalCount; i++) {
		// Weight Elena & Marcus heavier for rich Wrapped / Personal Highlights
		const userRoll = randInt(10);
		const user =
			userRoll < 4
				? siloUsers[0] // elena
				: userRoll < 7
					? siloUsers[1] // marcus
					: userRoll < 9
						? siloUsers[2] // kenji
						: siloUsers[3]; // liam

		const item = playableItems[randInt(playableItems.length)];
		const player = user.key === 'kenji' ? MOCK_PLAYERS.chromeWeb : players[randInt(players.length)];
		const scenario =
			player.location === 'wan'
				? scenarios[3 + (randInt(3))]
				: scenarios[randInt(3)];

		// Spread across 14 months with denser activity in the last 30 days
		const daysAgo = i < 42 ? randInt(30) : 30 + randInt(395);
		const hourOffset = user.key === 'elena' && randInt(3) === 0 ? 23 : 18 + randInt(6);
		const endedMs = nowMs - daysAgo * 86_400_000 - randInt(3_600_000) - ((24 - hourOffset) % 24) * 3_600_000;
		const durationSec = item._durationSec ?? 3_200;
		const completionRatio = randInt(10) < 8 ? 0.91 + randInt(9) * 0.01 : 0.42 + randInt(38) * 0.01;
		const playedSec = Math.max(300, Math.round(durationSec * Math.min(1, completionRatio)));
		const pausedSec = randInt(180);
		const startedMs = endedMs - (playedSec + pausedSec) * 1000;
		const ver = item.versions[0];
		const isTranscode = scenario.playMethod === 'transcode';
		const isDirectStream = scenario.playMethod === 'direct_stream';

		entries.push({
			session_id: `silo-hist-${String(i + 1).padStart(4, '0')}`,
			user_id: user.siloUserId,
			username: user.username,
			profile_id: user.siloProfileId,
			profile_name: user.displayName,
			media_item_id: item.content_id,
			media_file_id: ver?.file_id ?? `file-${item.content_id}`,
			media_title: item.title,
			media_type: item.type,
			play_method: scenario.playMethod,
			started_at: new Date(startedMs).toISOString(),
			ended_at: new Date(endedMs).toISOString(),
			end_position_seconds: Math.min(durationSec, playedSec),
			duration_seconds: durationSec,
			completed: completionRatio >= 0.85,
			played_seconds: playedSec,
			series_title: item.series_title ?? null,
			season_number: item.season_number ?? null,
			episode_number: item.episode_number ?? null,
			measured: true,
			start_position_seconds: 0,
			paused_seconds: pausedSec,
			client_ip: player.ip,
			device_id: player.id,
			device_platform: player.platform,
			client_name: player.siloClient,
			client_version: '2.4.0',
			video_decision: scenario.videoDecision,
			audio_decision: scenario.audioDecision,
			end_reason: completionRatio >= 0.85 ? 'completed' : 'stopped',
			subtitle: scenario.reasons.includes('subtitle_burn_in')
				? { codec: 'ass', language: 'eng', delivery: 'burn_in' }
				: null,
			route_facts_recorded: true,
			target_video_codec: isTranscode ? 'h264' : ver?.codec_video ?? 'hevc',
			target_resolution: isTranscode ? '1080p' : ver?.resolution ?? '2160p',
			target_audio_codec: isTranscode || isDirectStream ? 'aac' : ver?.codec_audio ?? 'eac3',
			target_audio_channels: isTranscode || isDirectStream ? 2 : ver?.audio_channels ?? 6,
			output_container: isTranscode ? 'mpegts' : isDirectStream ? 'mp4' : ver?.container ?? 'mkv',
			target_bitrate_kbps: isTranscode ? 8_600 : ver?.bitrate_kbps ?? 18_000,
			transcode_hw_accel: scenario.hwAccel,
			tone_map_mode: scenario.toneMap,
			adaptation_reasons: scenario.reasons,
			stream_location: player.location,
			source_video_codec: ver?.codec_video ?? 'hevc',
			source_resolution: ver?.resolution ?? '2160p',
			source_audio_codec: ver?.codec_audio ?? 'eac3',
			source_audio_channels: ver?.audio_channels ?? 6,
			source_container: ver?.container ?? 'mkv',
			source_bitrate_kbps: ver?.bitrate_kbps ?? 18_000,
			source_hdr: ver?.dynamic_range !== 'sdr',
			library_id: item.library_ids?.[0] ?? 'silo-lib-movies',
			library_name: item.type === 'movie' ? 'Movies' : 'TV Shows'
		});
	}

	entries.sort((a, b) => b.ended_at.localeCompare(a.ended_at));
	return entries;
}

function toSiloSessionDto(s, catalog) {
	const item = catalog.byId.get(s.contentId);
	const ver = item?.versions?.[0];
	const isTranscode = s.playMethod === 'transcode';
	const isDirectStream = s.playMethod === 'direct_stream';

	return {
		session_id: s.sessionId,
		user_id: s.user.siloUserId,
		username: s.user.username,
		profile_id: s.user.siloProfileId,
		profile_name: s.user.displayName,
		media_file_id: ver?.file_id ?? `file-${s.contentId}`,
		media_item_id: s.contentId,
		media_title: item?.title ?? s.contentId,
		media_type: item?.type ?? 'movie',
		series_title: item?.series_title ?? null,
		season_number: item?.season_number ?? null,
		episode_number: item?.episode_number ?? null,
		poster_url: item?.poster_url ?? `/api/v2/item-posters/${s.contentId}?sig=mock`,
		play_method: s.playMethod,
		effective_play_method: s.playMethod,
		video_decision: isTranscode ? 'transcode' : isDirectStream ? 'copy' : 'direct_play',
		audio_decision: isTranscode || isDirectStream ? 'transcode' : 'direct_play',
		transcode_audio: isTranscode || isDirectStream,
		transcode_hw_accel: s.hwAccel,
		tone_map_mode: s.toneMapMode,
		adaptation_reasons: s.adaptationReasons,
		source_video_codec: ver?.codec_video ?? 'hevc',
		target_video_codec: isTranscode ? 'h264' : ver?.codec_video ?? 'hevc',
		source_audio_codec: ver?.codec_audio ?? 'eac3',
		target_audio_codec: isTranscode || isDirectStream ? 'aac' : ver?.codec_audio ?? 'eac3',
		source_audio_channels: ver?.audio_channels ?? 6,
		target_audio_channels: isTranscode || isDirectStream ? 2 : ver?.audio_channels ?? 6,
		source_container: ver?.container ?? 'mkv',
		output_container: isTranscode ? 'mpegts' : isDirectStream ? 'mp4' : ver?.container ?? 'mkv',
		source_video_resolution: ver?.resolution ?? '2160p',
		source_video_height: ver?.resolution === '2160p' ? 2160 : 1080,
		target_resolution: isTranscode ? '1080p' : ver?.resolution ?? '2160p',
		stream_bitrate_kbps: s.bitrateKbps,
		target_bitrate_kbps: s.bitrateKbps,
		source_bitrate_kbps: ver?.bitrate_kbps ?? s.bitrateKbps,
		file_duration: s.durationSec,
		position_seconds: Number(s.positionSec.toFixed(1)),
		is_paused: s.isPaused,
		stream_location: s.player.location,
		client_name: s.player.siloClient,
		client_label: s.player.siloClient,
		client_label_full: `${s.player.siloClient} (${s.player.name})`,
		client_ip: s.player.ip,
		device_id: s.player.id,
		device_platform: s.player.platform,
		lifecycle_seq: s.seq
	};
}

export function startSiloMock(overrides = {}) {
	const cfg = { ...DEFAULTS, ...overrides };
	const catalog = buildSiloCatalog();
	const siloUsers = MOCK_USERS.filter((u) => u.siloUserId !== null);
	const siloProfilesById = new Map(siloUsers.map((u) => [u.siloProfileId, u]));
	const historyEntries = buildDeterministicSiloHistory(catalog, siloUsers);

	const startedAtIso = new Date().toISOString();
	const validTickets = new Map();
	const activeSessions = new Map();
	const wsClients = new Set();
	let nextSessionNum = 300;
	let eventCounter = 0;

	function broadcastSessionEvent(eventName, session, stateOverride = null) {
		const dto = toSiloSessionDto(session, catalog);
		const frame = JSON.stringify({
			type: 'event',
			channel: 'sessions',
			event: eventName,
			event_id: `evt-${++eventCounter}`,
			data: {
				session_id: session.sessionId,
				seq: ++session.seq,
				state: stateOverride ?? (session.isPaused ? 'paused' : 'playing'),
				session: eventName === 'session.stopped' ? null : dto,
				history:
					eventName === 'session.stopped'
						? {
								media_item_id: session.contentId,
								media_file_id: dto.media_file_id,
								position_seconds: session.positionSec
							}
						: null
			}
		});
		for (const ws of wsClients) {
			try {
				ws.send(frame);
			} catch {
				wsClients.delete(ws);
			}
		}
	}

	function createSession({
		userKey = 'elena',
		contentId = 'silo-e-213',
		playerKey = 'appleTv4k',
		playMethod = 'direct_stream',
		hwAccel = null,
		toneMapMode = null,
		adaptationReasons = ['container_unsupported', 'audio_codec_unsupported'],
		bitrateKbps = 18_600,
		positionSec = 1_420,
		isPaused = false
	} = {}) {
		const user = MOCK_USERS_BY_KEY.get(userKey) ?? siloUsers[0];
		const item = catalog.byId.get(contentId);
		if (!item) return null;
		const player = MOCK_PLAYERS[playerKey] ?? MOCK_PLAYERS.appleTv4k;
		const sessionId = `silo-sess-${++nextSessionNum}`;
		const durationSec = item._durationSec ?? 3_200;
		const session = {
			sessionId,
			contentId: item.content_id,
			user,
			player,
			playMethod,
			hwAccel,
			toneMapMode,
			adaptationReasons,
			bitrateKbps,
			durationSec,
			positionSec: Math.min(durationSec - 15, Math.max(0, positionSec)),
			isPaused,
			seq: 1
		};
		activeSessions.set(sessionId, session);
		broadcastSessionEvent('session.started', session, isPaused ? 'paused' : 'playing');
		return session;
	}

	function seedDefaultSessions() {
		activeSessions.clear();
		// 1. 4K Direct Stream (container remux + audio transcode) on Infuse Apple TV (LAN)
		createSession({
			userKey: 'elena',
			contentId: 'silo-e-213', // Andor S01E10 — One Way Out
			playerKey: 'appleTv4k',
			playMethod: 'direct_stream',
			hwAccel: null,
			toneMapMode: null,
			adaptationReasons: ['container_unsupported', 'audio_codec_unsupported'],
			bitrateKbps: 18_600,
			positionSec: 1_510,
			isPaused: false
		});
		// 2. 4K HDR -> 1080p HW Transcode (NVENC + tone map) on Silo iOS (WAN)
		createSession({
			userKey: 'marcus',
			contentId: 'silo-m-102', // Blade Runner 2049
			playerKey: 'safariIos',
			playMethod: 'transcode',
			hwAccel: 'nvenc',
			toneMapMode: 'bt2390',
			adaptationReasons: ['bandwidth_limit', 'dynamic_range_unsupported'],
			bitrateKbps: 10_200,
			positionSec: 4_120,
			isPaused: false
		});
	}

	function checkAuth(req) {
		const auth = req.headers.get('authorization') ?? '';
		return auth.trim() === `Bearer ${cfg.apiKey}`;
	}

	function handleFetch(req, server) {
		const url = new URL(req.url);
		const { pathname } = url;

		// WebSocket upgrade at /api/v2/events/ws
		if (pathname === '/api/v2/events/ws') {
			const protoHeader = req.headers.get('sec-websocket-protocol') ?? '';
			const protocols = protoHeader.split(',').map((p) => p.trim()).filter(Boolean);
			const ticketProto = protocols.find((p) => p.startsWith(SILO_TICKET_PREFIX));
			const ticket = ticketProto?.slice(SILO_TICKET_PREFIX.length);
			if (!ticket || !validTickets.has(ticket)) {
				return new Response('Unauthorized WebSocket ticket', { status: 401 });
			}
			validTickets.delete(ticket);
			const upgraded = server.upgrade(req, {
				headers: { 'Sec-WebSocket-Protocol': SILO_WS_PROTOCOL },
				data: { kind: 'silo' }
			});
			if (upgraded) return undefined;
			return new Response('WebSocket upgrade failed', { status: 400 });
		}

		// --- Simulator Control API ---
		if (pathname === '/__mock/status' && req.method === 'GET') {
			return Response.json({
				service: 'mock-silo',
				url: `http://${cfg.host}:${cfg.port}`,
				serverName: cfg.serverName,
				serverId: cfg.serverId,
				autoSimulate: cfg.autoSimulate,
				wsClients: wsClients.size,
				activeSessions: [...activeSessions.values()].map((s) => ({
					sessionId: s.sessionId,
					contentId: s.contentId,
					username: s.user.username,
					playMethod: s.playMethod,
					isPaused: s.isPaused,
					positionSec: s.positionSec
				})),
				catalogCounts: {
					movies: catalog.movies.length,
					series: catalog.series.length,
					episodes: catalog.episodes.length,
					historyEntries: historyEntries.length
				}
			});
		}

		if (pathname === '/__mock/streams/start' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const started = createSession(body);
				if (!started) return Response.json({ error: 'Unknown contentId' }, { status: 400 });
				return Response.json({ started: { sessionId: started.sessionId, contentId: started.contentId }, activeCount: activeSessions.size });
			});
		}

		if (pathname === '/__mock/streams/stop' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const target = body.sessionId ?? body.username ?? null;
				let removed = 0;
				for (const [id, s] of [...activeSessions.entries()]) {
					if (!target || id === target || s.user.username === target) {
						activeSessions.delete(id);
						broadcastSessionEvent('session.stopped', s, 'stopped');
						removed += 1;
					}
				}
				return Response.json({ removed, activeCount: activeSessions.size });
			});
		}

		if (pathname === '/__mock/streams/pause' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const target = body.sessionId ?? body.username ?? null;
				let toggled = 0;
				for (const s of activeSessions.values()) {
					if (!target || s.sessionId === target || s.user.username === target) {
						s.isPaused = !s.isPaused;
						broadcastSessionEvent(s.isPaused ? 'session.paused' : 'session.resumed', s);
						toggled += 1;
					}
				}
				return Response.json({ toggled });
			});
		}

		if (pathname === '/__mock/reset' && req.method === 'POST') {
			seedDefaultSessions();
			return Response.json({ activeCount: activeSessions.size });
		}

		// --- Signed artwork & profile avatars (no Bearer required for signed paths, or allow both) ---
		const posterMatch = pathname.match(/^\/api\/v2\/item-posters\/([^/]+)$/);
		if (posterMatch) {
			const contentId = decodeURIComponent(posterMatch[1]);
			const isBackdrop = url.searchParams.get('kind') === 'backdrop';
			const png = generateMockPng(`silo:${contentId}`, {
				style: isBackdrop ? 'backdrop' : 'poster',
				hue: catalog.hueById.get(contentId)
			});
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		const avatarMatch = pathname.match(/^\/api\/v2\/profiles\/([^/]+)\/avatar$/);
		if (avatarMatch) {
			const profileId = decodeURIComponent(avatarMatch[1]);
			const user = siloProfilesById.get(profileId);
			const png = generateMockPng(`avatar:${user?.key ?? profileId}`, {
				style: 'avatar',
				hue: user?.avatarHue
			});
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		// --- Authenticated Silo /api/v2/* ---
		if (!checkAuth(req)) {
			return Response.json({ detail: 'Invalid or missing Silo API key' }, { status: 401 });
		}

		if (pathname === '/api/v2/admin/server/status') {
			return Response.json({ started_at: startedAtIso });
		}

		if (pathname === '/api/v2/system/identity') {
			return Response.json({ server_id: cfg.serverId });
		}

		if (pathname === '/api/v2/system/info') {
			return Response.json({ server_version: cfg.version, api_major: 2 });
		}

		if (pathname === '/api/v2/theme/branding') {
			return Response.json({ server_name: cfg.serverName });
		}

		if (req.method === 'POST' && pathname === '/api/v2/events/ws-ticket') {
			const ticket = crypto.randomBytes(16).toString('hex');
			validTickets.set(ticket, Date.now() + 60_000);
			return Response.json({
				ticket,
				expires_in: 60,
				max_connection_seconds: 14_400,
				protocol: SILO_WS_PROTOCOL
			});
		}

		if (pathname === '/api/v2/admin/sessions') {
			const items = [...activeSessions.values()].map((s) => toSiloSessionDto(s, catalog));
			return Response.json({
				items,
				page: { has_more: false, next_cursor: null }
			});
		}

		const terminateMatch = pathname.match(/^\/api\/v2\/admin\/sessions\/([^/]+)\/terminate$/);
		if (req.method === 'POST' && terminateMatch) {
			const sid = decodeURIComponent(terminateMatch[1]);
			const session = activeSessions.get(sid);
			if (!session) return Response.json({ detail: 'Session not found' }, { status: 404 });
			setTimeout(() => {
				if (activeSessions.delete(sid)) {
					broadcastSessionEvent('session.stopped', session, 'stopped');
				}
			}, 300);
			return Response.json({ terminated: true, session_id: sid });
		}

		if (pathname === '/api/v2/admin/users') {
			return Response.json({
				items: siloUsers.map((u) => ({
					id: u.siloUserId,
					username: u.username,
					email: u.email,
					role: u.isAdmin ? 'admin' : 'user',
					enabled: true,
					library_ids: u.siloLibraryIds,
					effective_policy: u.siloLibraryIds ? { library_ids: u.siloLibraryIds } : null
				})),
				page: { has_more: false, next_cursor: null }
			});
		}

		const profilesMatch = pathname.match(/^\/api\/v2\/admin\/users\/([^/]+)\/profiles$/);
		if (profilesMatch) {
			const userId = decodeURIComponent(profilesMatch[1]);
			const user = siloUsers.find((u) => u.siloUserId === userId);
			if (!user) return Response.json({ detail: 'User not found' }, { status: 404 });
			return Response.json({
				items: [
					{
						id: user.siloProfileId,
						name: user.displayName,
						is_primary: true,
						avatar_url: `/api/v2/profiles/${user.siloProfileId}/avatar?sig=mock`
					}
				],
				page: { has_more: false, next_cursor: null }
			});
		}

		if (pathname === '/api/v2/libraries') {
			return Response.json({
				items: [
					{ id: 'silo-lib-movies', name: 'Movies', type: 'movies', enabled: true },
					{ id: 'silo-lib-series', name: 'TV Shows', type: 'series', enabled: true }
				],
				page: { has_more: false, next_cursor: null }
			});
		}

		if (pathname === '/api/v2/admin/insights/library') {
			return Response.json({
				libraries: [
					{ library_id: 'silo-lib-movies', name: 'Movies', titles: catalog.movies.length },
					{ library_id: 'silo-lib-series', name: 'TV Shows', titles: catalog.series.length }
				]
			});
		}

		if (pathname === '/api/v2/admin/catalog/items') {
			const contentIds = url.searchParams.getAll('content_ids').flatMap((v) => v.split(',').map((s) => s.trim())).filter(Boolean);
			if (contentIds.length > 0) {
				const found = contentIds.map((id) => catalog.byId.get(id)).filter(Boolean).map(stripInternal);
				return Response.json({
					items: found,
					page: { has_more: false, next_cursor: null }
				});
			}

			const libraryId = url.searchParams.get('library_id');
			const typeFilter = url.searchParams.get('type')?.toLowerCase();
			const limit = Math.max(1, Math.min(200, Number(url.searchParams.get('limit') ?? 100)));
			const cursorOffset = Math.max(0, Number(url.searchParams.get('cursor') ?? 0));

			let items = catalog.all;
			if (libraryId) {
				items = items.filter((i) => i.library_ids?.includes(libraryId));
			}
			if (typeFilter) {
				items = items.filter((i) => i.type === typeFilter);
			}
			const slice = items.slice(cursorOffset, cursorOffset + limit).map(stripInternal);
			const nextOffset = cursorOffset + slice.length;
			const hasMore = nextOffset < items.length;
			return Response.json({
				items: slice,
				page: { has_more: hasMore, next_cursor: hasMore ? String(nextOffset) : null }
			});
		}

		if (pathname === '/api/v2/admin/playback-history/capabilities') {
			return Response.json({
				available: true,
				watch_measurement: true,
				route_facts: true
			});
		}

		if (pathname === '/api/v2/admin/playback-history') {
			const limit = Math.max(1, Math.min(200, Number(url.searchParams.get('limit') ?? 100)));
			const offset = Math.max(0, Number(url.searchParams.get('cursor') ?? 0));
			const endedAfter = url.searchParams.get('ended_after');
			const filtered = endedAfter
				? historyEntries.filter((e) => e.ended_at > endedAfter)
				: historyEntries;
			const slice = filtered.slice(offset, offset + limit);
			const nextOffset = offset + slice.length;
			const hasMore = nextOffset < filtered.length;
			return Response.json({
				items: slice,
				page: { has_more: hasMore, next_cursor: hasMore ? String(nextOffset) : null }
			});
		}

		return Response.json({ detail: `Unhandled mock Silo path: ${pathname}` }, { status: 404 });
	}

	if (cfg.autoSimulate) {
		seedDefaultSessions();
	}

	let tick = 0;
	const simTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		tick += 1;

		for (const s of activeSessions.values()) {
			if (s.isPaused) continue;
			s.positionSec += 1;
			if (s.positionSec >= s.durationSec) {
				const item = catalog.byId.get(s.contentId);
				const pool = item?.type === 'episode' ? catalog.episodes : catalog.movies.filter((m) => !m._meta?.staleNeverWatched);
				const idx = pool.findIndex((i) => i.content_id === s.contentId);
				const next = pool[(idx + 1) % pool.length];
				if (next) {
					s.contentId = next.content_id;
					s.durationSec = next._durationSec ?? s.durationSec;
					s.positionSec = 0;
					broadcastSessionEvent('session.started', s, 'playing');
				}
			}
		}

		// Periodically toggle Marcus's WAN stream between playing & paused to exercise Silo WS lifecycle
		if (tick % 80 === 35 || tick % 80 === 45) {
			for (const s of activeSessions.values()) {
				if (s.user.key === 'marcus') {
					s.isPaused = tick % 80 === 35;
					broadcastSessionEvent(s.isPaused ? 'session.paused' : 'session.resumed', s);
				}
			}
		}
	}, 1_000);

	const server = Bun.serve({
		hostname: cfg.host,
		port: cfg.port,
		idleTimeout: 0,
		fetch: handleFetch,
		websocket: {
			open(ws) {
				wsClients.add(ws);
				ws.send(JSON.stringify({ type: 'hello', required_action: 'subscribe' }));
			},
			message(ws, raw) {
				const text = typeof raw === 'string' ? raw : Buffer.from(raw).toString('utf8');
				try {
					const parsed = JSON.parse(text);
					if (parsed.type === 'subscribe') {
						ws.send(JSON.stringify({ type: 'subscribed', channels: parsed.channels ?? ['sessions', 'catalog'] }));
						ws.send(JSON.stringify({ type: 'snapshot', channel: 'sessions' }));
					}
				} catch {
					// ignore malformed client frames
				}
			},
			close(ws) {
				wsClients.delete(ws);
			}
		}
	});

	return {
		server,
		config: cfg,
		stop() {
			clearInterval(simTimer);
			for (const ws of wsClients) {
				try {
					ws.close();
				} catch {
					// ignore
				}
			}
			wsClients.clear();
			server.stop(true);
		}
	};
}

if (import.meta.main) {
	const autoSimulate = !process.argv.includes('--no-auto') && DEFAULTS.autoSimulate;
	const instance = startSiloMock({ autoSimulate });
	const { host, port, apiKey, serverName } = instance.config;
	console.log(`[silo]        http://${host}:${port}  ("${serverName}", auto=${autoSimulate})`);
	console.log(`              API Key: "${apiKey}"  |  Control API: http://${host}:${port}/__mock/status`);

	const shutdown = () => {
		instance.stop();
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
