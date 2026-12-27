import { Database } from 'bun:sqlite';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { generateMockPng } from '../mocks/lib/artwork.mjs';
import {
	DISPATCHARR_CHANNELS,
	MOVIES,
	MUSIC_ALBUMS,
	MUSIC_ARTISTS,
	SHOWS
} from '../mocks/lib/catalog.mjs';
import { MOCK_PLAYERS, MOCK_USERS, MOCK_USERS_BY_KEY } from '../mocks/lib/users.mjs';

const args = process.argv.slice(2);
function getArg(prefix, fallback = null) {
	const found = args.find((a) => a.startsWith(prefix));
	return found ? found.slice(prefix.length) : fallback;
}

const MIRU_URL = (getArg('--miru-url=', process.env.MIRU_URL ?? 'http://127.0.0.1:8080')).replace(
	/\/+$/,
	''
);
const DB_PATH = resolveDbPath(getArg('--db-path=', process.env.DEMO_DB_PATH ?? process.env.DATABASE_URL ?? ''));
const FINALIZE_DB_PATH = resolveDbPath(getArg('--finalize-db=', ''));
const FORCE = args.includes('--force');

function resolveDbPath(raw) {
	if (!raw) return null;
	if (raw.startsWith('jdbc:sqlite:')) {
		const stripped = raw.slice('jdbc:sqlite:'.length).split('?')[0];
		return stripped && stripped !== ':memory:' ? stripped : null;
	}
	return raw;
}

function sleep(ms) {
	return new Promise((resolve) => setTimeout(resolve, ms));
}

async function apiJson(pathname, { method = 'GET', body = undefined, headers = {} } = {}) {
	const url = `${MIRU_URL}${pathname}`;
	const init = {
		method,
		headers: {
			Accept: 'application/json',
			...headers
		}
	};
	if (body !== undefined) {
		if (body instanceof FormData || body instanceof Uint8Array || body instanceof ArrayBuffer) {
			init.body = body;
		} else {
			init.headers['Content-Type'] = 'application/json';
			init.body = JSON.stringify(body);
		}
	}
	const res = await fetch(url, init);
	const text = await res.text();
	let data = null;
	if (text) {
		try {
			data = JSON.parse(text);
		} catch {
			data = text;
		}
	}
	if (!res.ok) {
		throw new Error(
			`${method} ${pathname} failed (${res.status}): ${typeof data === 'string' ? data : JSON.stringify(data)}`
		);
	}
	return data;
}

async function waitForMiruReady(timeoutMs = 60_000) {
	const deadline = Date.now() + timeoutMs;
	let lastErr = null;
	while (Date.now() < deadline) {
		try {
			const res = await fetch(`${MIRU_URL}/readyz`);
			if (res.ok) {
				const body = await res.json();
				if (body.status === 'ready' || body.ready === true) {
					return body;
				}
			}
		} catch (err) {
			lastErr = err;
		}
		await sleep(500);
	}
	throw new Error(`Miru did not become ready within ${timeoutMs}ms: ${lastErr?.message ?? 'timeout'}`);
}

async function waitForMockServers(timeoutMs = 45_000) {
	const expectedTypes = ['plex', 'jellyfin', 'silo', 'navidrome', 'dispatcharr'];
	const deadline = Date.now() + timeoutMs;
	while (Date.now() < deadline) {
		try {
			const data = await apiJson('/api/v1/admin/servers');
			const servers = data?.servers ?? [];
			const byType = new Map();
			for (const s of servers) {
				const type = String(s.serverType ?? '').toLowerCase();
				if (type) byType.set(type, s);
			}
			const allPresent = expectedTypes.every((t) => byType.has(t));
			const allReachable =
				allPresent &&
				expectedTypes.every((t) => {
					const s = byType.get(t);
					return s.reachable === true || s.status === 'CONNECTED' || s.connectionState === 'CONNECTED';
				});
			if (allReachable) {
				return { servers, byType };
			}
		} catch {
			// retry
		}
		await sleep(1_000);
	}
	const fallback = await apiJson('/api/v1/admin/servers');
	const servers = fallback?.servers ?? [];
	const byType = new Map(servers.map((s) => [String(s.serverType ?? '').toLowerCase(), s]));
	console.warn(
		`[seed] Continuing with ${servers.length} servers (${[...byType.keys()].join(', ')}) after wait timeout`
	);
	return { servers, byType };
}

async function runScheduledJob(jobId) {
	try {
		const res = await apiJson(`/api/v1/admin/jobs/${encodeURIComponent(jobId)}/run`, {
			method: 'POST'
		});
		console.log(`[seed] Job ${jobId}: ${res?.lastRunSummary ?? res?.lastRunStatus ?? 'ok'}`);
		return res;
	} catch (err) {
		console.warn(`[seed] Job ${jobId} warning: ${err.message}`);
		return null;
	}
}

async function pollServerHistoryJob(serverRef, jobId, timeoutMs = 60_000) {
	const deadline = Date.now() + timeoutMs;
	while (Date.now() < deadline) {
		const job = await apiJson(
			`/api/v1/admin/imports/servers/${encodeURIComponent(serverRef)}/jobs/${encodeURIComponent(jobId)}`
		);
		if (job.status === 'COMPLETED') return job;
		if (job.status === 'FAILED') {
			throw new Error(`Server history import failed (${serverRef}): ${JSON.stringify(job.error)}`);
		}
		await sleep(400);
	}
	throw new Error(`Server history import timed out (${serverRef}/${jobId})`);
}

// --- Exact byte-compatible mirror of HistoryDimensionStore.FingerprintHasher ---
class FingerprintHasher {
	constructor() {
		this.hash = crypto.createHash('sha256');
	}
	putIntRaw(v) {
		const buf = Buffer.alloc(4);
		buf.writeInt32BE(v, 0);
		this.hash.update(buf);
	}
	putString(value) {
		const bytes = Buffer.from(String(value), 'utf8');
		this.putIntRaw(bytes.length);
		this.hash.update(bytes);
	}
	putNullableString(value) {
		if (value === null || value === undefined) {
			this.hash.update(Buffer.from([0]));
		} else {
			this.hash.update(Buffer.from([1]));
			this.putString(value);
		}
	}
	putBoolean(value) {
		this.hash.update(Buffer.from([value ? 1 : 0]));
	}
	putNullableInt(value) {
		if (value === null || value === undefined) {
			this.hash.update(Buffer.from([0]));
		} else {
			this.hash.update(Buffer.from([1]));
			this.putIntRaw(value);
		}
	}
	putLong(value) {
		const buf = Buffer.alloc(8);
		buf.writeBigInt64BE(BigInt(Math.trunc(value)), 0);
		this.hash.update(buf);
	}
	finishHex() {
		return this.hash.digest('hex');
	}
}

function deviceFingerprint({ playerName, playerProduct, playerPlatform, playerMachineId }) {
	const h = new FingerprintHasher();
	h.putNullableString(playerName ?? null);
	h.putNullableString(playerProduct ?? null);
	h.putNullableString(playerPlatform ?? null);
	h.putNullableString(playerMachineId ?? null);
	return h.finishHex();
}

function streamProfileFingerprint(p) {
	const h = new FingerprintHasher();
	h.putString(p.mediaType);
	h.putString(p.streamDecision);
	h.putNullableString(p.videoDecision ?? null);
	h.putNullableString(p.audioDecision ?? null);
	h.putBoolean(Boolean(p.hwTranscode));
	h.putNullableString(p.videoCodec ?? null);
	h.putNullableString(p.audioCodec ?? null);
	h.putNullableString(p.videoResolution ?? null);
	h.putNullableString(p.transcodeVideoCodec ?? null);
	h.putNullableString(p.transcodeAudioCodec ?? null);
	h.putNullableString(p.transcodeVideoResolution ?? null);
	h.putNullableString(p.container ?? null);
	h.putNullableString(p.transcodeContainer ?? null);
	h.putNullableString(p.subtitleDecision ?? null);
	h.putNullableString(p.subtitleCodec ?? null);
	h.putNullableInt(p.audioChannels ?? null);
	h.putNullableInt(p.transcodeAudioChannels ?? null);
	h.putBoolean(Boolean(p.hdrToneMapped));
	h.putNullableString(p.serverTranscodeReasons ?? null);
	h.putNullableString(p.primaryTranscodeCause ?? null);
	h.putNullableString(p.transcodeCauses ?? null);
	return h.finishHex();
}

function mediaDimFingerprint(m) {
	const h = new FingerprintHasher();
	h.putString(m.serverId);
	h.putString(m.ratingKey);
	h.putString(m.mediaType);
	h.putString(m.title);
	h.putNullableString(m.parentTitle ?? null);
	h.putNullableString(m.grandparentTitle ?? null);
	h.putNullableInt(m.parentIndex ?? null);
	h.putNullableInt(m.mediaIndex ?? null);
	h.putNullableInt(m.year ?? null);
	h.putNullableString(m.thumbPath ?? null);
	h.putNullableString(m.librarySectionKey ?? null);
	h.putLong(m.durationMs);
	return h.finishHex();
}

// --- Deterministic PRNG ---
function createRng(seed = 0x4d495255) {
	let state = seed >>> 0;
	return {
		nextInt(max) {
			state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
			return (state >>> 12) % max;
		},
		pick(arr) {
			return arr[this.nextInt(arr.length)];
		}
	};
}

// --- Build rich multi-year Tautulli SQLite database for Plex import ---
function buildTautulliSeedDb(filePath) {
	const db = new Database(filePath);
	db.exec(`
CREATE TABLE users (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	user_id INTEGER DEFAULT NULL UNIQUE,
	username TEXT NOT NULL,
	friendly_name TEXT,
	thumb TEXT,
	custom_avatar_url TEXT,
	title TEXT,
	email TEXT,
	is_active INTEGER DEFAULT 1,
	is_admin INTEGER DEFAULT 0,
	keep_history INTEGER DEFAULT 1,
	deleted_user INTEGER DEFAULT 0,
	is_archived INTEGER DEFAULT 0
);
CREATE TABLE library_sections (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	server_id TEXT,
	section_id INTEGER,
	section_name TEXT,
	section_type TEXT,
	agent TEXT,
	thumb TEXT,
	art TEXT,
	count INTEGER,
	parent_count INTEGER,
	child_count INTEGER,
	is_active INTEGER DEFAULT 1,
	keep_history INTEGER DEFAULT 1,
	deleted_section INTEGER DEFAULT 0,
	is_archived INTEGER DEFAULT 0,
	UNIQUE(server_id, section_id)
);
CREATE TABLE session_history (
	id INTEGER PRIMARY KEY,
	reference_id INTEGER,
	started INTEGER,
	stopped INTEGER,
	rating_key INTEGER,
	user_id INTEGER,
	user TEXT,
	ip_address TEXT,
	paused_counter INTEGER DEFAULT 0,
	player TEXT,
	product TEXT,
	product_version TEXT,
	platform TEXT,
	platform_version TEXT,
	machine_id TEXT,
	bandwidth INTEGER,
	location TEXT,
	parent_rating_key INTEGER,
	grandparent_rating_key INTEGER,
	media_type TEXT,
	section_id INTEGER,
	live INTEGER DEFAULT 0,
	transcode_decision TEXT,
	view_offset INTEGER,
	watched_status REAL
);
CREATE TABLE session_history_metadata (
	id INTEGER PRIMARY KEY,
	rating_key INTEGER,
	parent_rating_key INTEGER,
	grandparent_rating_key INTEGER,
	title TEXT,
	parent_title TEXT,
	grandparent_title TEXT,
	full_title TEXT,
	media_index INTEGER,
	parent_media_index INTEGER,
	thumb TEXT,
	parent_thumb TEXT,
	grandparent_thumb TEXT,
	art TEXT,
	media_type TEXT,
	year INTEGER,
	duration INTEGER,
	guid TEXT,
	genres TEXT,
	studio TEXT,
	live INTEGER DEFAULT 0
);
CREATE TABLE session_history_media_info (
	id INTEGER PRIMARY KEY,
	rating_key INTEGER,
	video_decision TEXT,
	audio_decision TEXT,
	transcode_decision TEXT,
	duration INTEGER,
	container TEXT,
	bitrate INTEGER,
	width INTEGER,
	height INTEGER,
	video_codec TEXT,
	audio_codec TEXT,
	video_resolution TEXT,
	video_dynamic_range TEXT,
	audio_channels INTEGER,
	subtitle_codec TEXT,
	transcode_hw_decoding INTEGER,
	transcode_hw_encoding INTEGER,
	transcode_container TEXT,
	transcode_video_codec TEXT,
	transcode_audio_codec TEXT,
	stream_container TEXT,
	stream_video_decision TEXT,
	stream_audio_decision TEXT,
	stream_video_resolution TEXT,
	stream_video_codec TEXT,
	stream_audio_codec TEXT,
	stream_video_dynamic_range TEXT,
	stream_audio_channels INTEGER,
	stream_subtitle_decision TEXT,
	stream_subtitle_codec TEXT
);
`);

	const insertUser = db.prepare(`
		INSERT INTO users (user_id, username, friendly_name, title, email, thumb, is_active, is_admin)
		VALUES (?, ?, ?, ?, ?, '', 1, ?)
	`);
	const insertSection = db.prepare(`
		INSERT INTO library_sections (server_id, section_id, section_name, section_type, count, parent_count, child_count)
		VALUES ('miru-demo-plex-001', ?, ?, ?, ?, ?, ?)
	`);
	const insertHistory = db.prepare(`
		INSERT INTO session_history (
			id, reference_id, started, stopped, rating_key, user_id, user, ip_address, paused_counter,
			player, product, product_version, platform, platform_version, machine_id, bandwidth, location,
			parent_rating_key, grandparent_rating_key, media_type, section_id, live, transcode_decision,
			view_offset, watched_status
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '8.34.0', ?, '18.2', ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)
	`);
	const insertMeta = db.prepare(`
		INSERT INTO session_history_metadata (
			id, rating_key, parent_rating_key, grandparent_rating_key,
			title, parent_title, grandparent_title, full_title,
			media_index, parent_media_index, thumb, parent_thumb, grandparent_thumb, art,
			media_type, year, duration, guid, genres, studio, live
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
	`);
	const insertInfo = db.prepare(`
		INSERT INTO session_history_media_info (
			id, rating_key, video_decision, audio_decision, transcode_decision, duration,
			container, bitrate, width, height, video_codec, audio_codec, video_resolution,
			video_dynamic_range, audio_channels, subtitle_codec,
			transcode_hw_decoding, transcode_hw_encoding, transcode_container,
			transcode_video_codec, transcode_audio_codec, stream_container,
			stream_video_decision, stream_audio_decision, stream_video_resolution,
			stream_video_codec, stream_audio_codec, stream_video_dynamic_range,
			stream_audio_channels, stream_subtitle_decision, stream_subtitle_codec
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`);

	// Active Plex movies (strictly excluding staleNeverWatched remuxes!)
	const activeMovies = MOVIES.filter((m) => m.servers.includes('plex') && !m.staleNeverWatched);
	const activeEpisodes = [];
	for (const sh of SHOWS) {
		if (!sh.servers.includes('plex')) continue;
		for (const sn of sh.seasons) {
			for (const ep of sn.episodes) {
				activeEpisodes.push({ show: sh, season: sn, ep });
			}
		}
	}
	const plexTracks = [];
	const artistById = new Map(MUSIC_ARTISTS.map((a) => [a.id, a]));
	for (const alb of MUSIC_ALBUMS) {
		const artist = artistById.get(alb.artistId);
		alb.tracks.forEach((trk, idx) => {
			if (!trk.plexKey) return;
			plexTracks.push({ artist, album: alb, track: trk, index: idx + 1 });
		});
	}

	const elena = MOCK_USERS_BY_KEY.get('elena');
	const marcus = MOCK_USERS_BY_KEY.get('marcus');
	const kenji = MOCK_USERS_BY_KEY.get('kenji');
	const maya = MOCK_USERS_BY_KEY.get('maya');
	const liam = MOCK_USERS_BY_KEY.get('liam');
	const sofia = MOCK_USERS_BY_KEY.get('sofia');
	// Weighted roster (exclude guest_tv from historical tracking)
	const weightedUsers = [
		elena,
		elena,
		elena,
		elena,
		marcus,
		marcus,
		marcus,
		kenji,
		kenji,
		maya,
		maya,
		liam,
		sofia
	];

	const playerList = Object.values(MOCK_PLAYERS);
	const rng = createRng(0x20261227);
	const now = new Date();
	const nowSec = Math.floor(now.getTime() / 1000);
	const curYear = now.getUTCFullYear();
	const prevYear = curYear - 1;

	let playId = 1;

	function pickDecisionProfile(media, player, forcedMode = null) {
		const mode =
			forcedMode ??
			(() => {
				const roll = rng.nextInt(100);
				if (player.local) {
					if (roll < 74) return 'direct_play';
					if (roll < 90) return 'direct_stream';
					return 'audio_downmix';
				}
				if (roll < 28) return 'direct_play';
				if (roll < 42) return 'direct_stream';
				if (roll < 64) return 'hw_hdr_transcode';
				if (roll < 80) return 'subtitle_burn';
				if (roll < 92) return 'audio_downmix';
				return 'sw_transcode';
			})();

		const srcRes = media.resolution ?? '1080';
		const srcVCodec = media.videoCodec ?? 'hevc';
		const srcACodec = media.audioCodec ?? 'eac3';
		const srcChannels = media.audioChannels ?? 6;
		const srcHdr = media.dynamicRange && media.dynamicRange !== 'sdr' ? 'HDR10' : 'SDR';
		const srcBitrate = media.bitrateKbps ?? 14_500;
		const srcContainer = media.container ?? 'mkv';
		const subCodec = media.subtitleCodec ?? 'ass';

		switch (mode) {
			case 'direct_stream':
				return {
					transcodeDecision: 'copy',
					videoDecision: 'copy',
					audioDecision: 'copy',
					hw: 0,
					vCodec: srcVCodec,
					aCodec: srcACodec,
					svCodec: srcVCodec,
					saCodec: srcACodec,
					res: srcRes,
					sRes: srcRes,
					srcHdr,
					sHdr: srcHdr,
					srcChannels,
					sChannels: srcChannels,
					container: srcContainer,
					sContainer: 'mp4',
					tContainer: 'mp4',
					subDecision: null,
					subCodec: null,
					bw: Math.round(srcBitrate * 1.02)
				};
			case 'hw_hdr_transcode':
				return {
					transcodeDecision: 'transcode',
					videoDecision: 'transcode',
					audioDecision: 'transcode',
					hw: 1,
					vCodec: srcVCodec,
					aCodec: srcACodec,
					svCodec: 'h264',
					saCodec: 'aac',
					res: srcRes,
					sRes: '1080',
					srcHdr: 'HDR10',
					sHdr: 'SDR',
					srcChannels,
					sChannels: 2,
					container: srcContainer,
					sContainer: 'mp4',
					tContainer: 'mp4',
					subDecision: null,
					subCodec: null,
					bw: 8_400
				};
			case 'subtitle_burn':
				return {
					transcodeDecision: 'transcode',
					videoDecision: 'transcode',
					audioDecision: 'copy',
					hw: 0,
					vCodec: srcVCodec,
					aCodec: srcACodec,
					svCodec: 'h264',
					saCodec: srcACodec,
					res: srcRes,
					sRes: '1080',
					srcHdr,
					sHdr: 'SDR',
					srcChannels,
					sChannels: srcChannels,
					container: srcContainer,
					sContainer: 'mp4',
					tContainer: 'mp4',
					subDecision: 'burn',
					subCodec,
					bw: 7_800
				};
			case 'audio_downmix':
				return {
					transcodeDecision: 'transcode',
					videoDecision: 'copy',
					audioDecision: 'transcode',
					hw: 0,
					vCodec: srcVCodec,
					aCodec: 'truehd',
					svCodec: srcVCodec,
					saCodec: 'aac',
					res: srcRes,
					sRes: srcRes,
					srcHdr,
					sHdr: srcHdr,
					srcChannels: 8,
					sChannels: 2,
					container: srcContainer,
					sContainer: 'mp4',
					tContainer: 'mp4',
					subDecision: null,
					subCodec: null,
					bw: Math.max(8_000, Math.round(srcBitrate * 0.9))
				};
			case 'sw_transcode':
				return {
					transcodeDecision: 'transcode',
					videoDecision: 'transcode',
					audioDecision: 'transcode',
					hw: 0,
					vCodec: srcVCodec,
					aCodec: srcACodec,
					svCodec: 'h264',
					saCodec: 'aac',
					res: srcRes,
					sRes: '720',
					srcHdr,
					sHdr: 'SDR',
					srcChannels,
					sChannels: 2,
					container: srcContainer,
					sContainer: 'mp4',
					tContainer: 'mp4',
					subDecision: null,
					subCodec: null,
					bw: 4_200
				};
			default:
				return {
					transcodeDecision: 'direct play',
					videoDecision: 'direct play',
					audioDecision: 'direct play',
					hw: 0,
					vCodec: srcVCodec,
					aCodec: srcACodec,
					svCodec: srcVCodec,
					saCodec: srcACodec,
					res: srcRes,
					sRes: srcRes,
					srcHdr,
					sHdr: srcHdr,
					srcChannels,
					sChannels: srcChannels,
					container: srcContainer,
					sContainer: srcContainer,
					tContainer: null,
					subDecision: null,
					subCodec: null,
					bw: srcBitrate
				};
		}
	}

	function recordMoviePlay(user, movie, stoppedSec, { player = null, completionPct = 97, mode = null } = {}) {
		const id = playId++;
		const pl = player ?? rng.pick(playerList);
		const durationMs = movie.durationMin * 60_000;
		const watchedSec = Math.max(300, Math.round((durationMs / 1000) * (completionPct / 100)));
		const pausedSec = rng.nextInt(180);
		const safeStopped = Math.min(stoppedSec, nowSec - 1800);
		const startedSec = safeStopped - watchedSec - pausedSec;
		const viewOffsetMs = Math.min(durationMs, watchedSec * 1000);
		const dec = pickDecisionProfile(movie, pl, mode);
		const rk = Number(movie.plexKey);

		insertHistory.run(
			id,
			id,
			startedSec,
			safeStopped,
			rk,
			Number(user.plexId),
			user.username,
			pl.ip,
			pausedSec,
			pl.name,
			pl.product,
			pl.platform,
			pl.id,
			dec.bw,
			pl.location,
			null,
			null,
			'movie',
			1,
			dec.transcodeDecision,
			viewOffsetMs,
			completionPct >= 85 ? 1 : 0.5
		);
		insertMeta.run(
			id,
			rk,
			null,
			null,
			movie.title,
			null,
			null,
			movie.title,
			null,
			null,
			`/library/metadata/${movie.plexKey}/thumb/1`,
			null,
			null,
			`/library/metadata/${movie.plexKey}/art/1`,
			'movie',
			movie.year,
			durationMs,
			`tmdb://${movie.tmdbId}`,
			movie.genres.join('; '),
			movie.studio
		);
		insertInfo.run(
			id,
			rk,
			dec.videoDecision,
			dec.audioDecision,
			dec.transcodeDecision,
			durationMs,
			dec.container,
			movie.bitrateKbps,
			movie.width,
			movie.height,
			dec.vCodec,
			dec.aCodec,
			dec.res,
			dec.srcHdr,
			dec.srcChannels,
			dec.subCodec,
			dec.hw,
			dec.hw,
			dec.tContainer,
			dec.videoDecision === 'transcode' ? dec.svCodec : null,
			dec.audioDecision === 'transcode' ? dec.saCodec : null,
			dec.sContainer,
			dec.videoDecision,
			dec.audioDecision,
			dec.sRes,
			dec.svCodec,
			dec.saCodec,
			dec.sHdr,
			dec.sChannels,
			dec.subDecision,
			dec.subCodec
		);
	}

	function recordEpisodePlay(
		user,
		{ show, season, ep },
		stoppedSec,
		{ player = null, completionPct = 98, mode = null } = {}
	) {
		const id = playId++;
		const pl = player ?? rng.pick(playerList);
		const durationMs = ep.durationMin * 60_000;
		const watchedSec = Math.max(240, Math.round((durationMs / 1000) * (completionPct / 100)));
		const pausedSec = rng.nextInt(120);
		const safeStopped = Math.min(stoppedSec, nowSec - 1800);
		const startedSec = safeStopped - watchedSec - pausedSec;
		const viewOffsetMs = Math.min(durationMs, watchedSec * 1000);
		const dec = pickDecisionProfile(ep, pl, mode);
		const rk = Number(ep.plexKey);
		const parentRk = Number(season.plexKey);
		const gpRk = Number(show.plexKey);
		const width = ep.resolution === '4k' ? 3840 : 1920;
		const height = ep.resolution === '4k' ? 2160 : 1080;

		insertHistory.run(
			id,
			id,
			startedSec,
			safeStopped,
			rk,
			Number(user.plexId),
			user.username,
			pl.ip,
			pausedSec,
			pl.name,
			pl.product,
			pl.platform,
			pl.id,
			dec.bw,
			pl.location,
			parentRk,
			gpRk,
			'episode',
			2,
			dec.transcodeDecision,
			viewOffsetMs,
			completionPct >= 85 ? 1 : 0.5
		);
		insertMeta.run(
			id,
			rk,
			parentRk,
			gpRk,
			ep.title,
			`Season ${season.seasonNumber}`,
			show.title,
			`${show.title} - ${ep.title}`,
			ep.ep,
			season.seasonNumber,
			`/library/metadata/${ep.plexKey}/thumb/1`,
			`/library/metadata/${season.plexKey}/thumb/1`,
			`/library/metadata/${show.plexKey}/thumb/1`,
			`/library/metadata/${show.plexKey}/art/1`,
			'episode',
			show.year,
			durationMs,
			`plex://episode/${ep.plexKey}`,
			show.genres.join('; '),
			show.studio
		);
		insertInfo.run(
			id,
			rk,
			dec.videoDecision,
			dec.audioDecision,
			dec.transcodeDecision,
			durationMs,
			'mkv',
			ep.bitrateKbps,
			width,
			height,
			dec.vCodec,
			dec.aCodec,
			dec.res,
			dec.srcHdr,
			dec.srcChannels,
			dec.subCodec,
			dec.hw,
			dec.hw,
			dec.tContainer,
			dec.videoDecision === 'transcode' ? dec.svCodec : null,
			dec.audioDecision === 'transcode' ? dec.saCodec : null,
			dec.sContainer,
			dec.videoDecision,
			dec.audioDecision,
			dec.sRes,
			dec.svCodec,
			dec.saCodec,
			dec.sHdr,
			dec.sChannels,
			dec.subDecision,
			dec.subCodec
		);
	}

	function recordTrackPlay(user, entry, stoppedSec, { player = null } = {}) {
		const id = playId++;
		const pl = player ?? MOCK_PLAYERS.safariIos;
		const durationMs = entry.track.duration * 1000;
		const watchedSec = entry.track.duration;
		const safeStopped = Math.min(stoppedSec, nowSec - 1800);
		const startedSec = safeStopped - watchedSec;
		const rk = Number(entry.track.plexKey);

		insertHistory.run(
			id,
			id,
			startedSec,
			safeStopped,
			rk,
			Number(user.plexId),
			user.username,
			pl.ip,
			0,
			pl.name,
			'Plexamp',
			pl.platform,
			`${pl.id}-plexamp`,
			entry.track.bitRate,
			pl.location,
			null,
			null,
			'track',
			3,
			'direct play',
			durationMs,
			1
		);
		insertMeta.run(
			id,
			rk,
			null,
			null,
			entry.track.title,
			entry.album.name,
			entry.artist.name,
			`${entry.artist.name} - ${entry.track.title}`,
			entry.index,
			1,
			`/library/metadata/${entry.track.plexKey}/thumb/1`,
			null,
			null,
			null,
			'track',
			entry.album.year,
			durationMs,
			`mbid://${entry.album.mbzAlbumId}`,
			entry.album.genre,
			entry.artist.name
		);
		insertInfo.run(
			id,
			rk,
			null,
			'direct play',
			'direct play',
			durationMs,
			entry.track.suffix,
			entry.track.bitRate,
			null,
			null,
			null,
			entry.track.suffix,
			null,
			null,
			2,
			null,
			0,
			0,
			null,
			null,
			null,
			entry.track.suffix,
			null,
			'direct play',
			null,
			null,
			entry.track.suffix,
			null,
			2,
			null,
			null
		);
	}

	const bySlug = new Map(activeMovies.map((m) => [m.slug, m]));
	const severanceEps = activeEpisodes.filter((e) => e.show.slug === 'severance');
	const andorEps = activeEpisodes.filter((e) => e.show.slug === 'andor');

	db.transaction(() => {
		for (const u of MOCK_USERS) {
			if (!u.plexId) continue;
			insertUser.run(Number(u.plexId), u.username, u.displayName, u.displayName, u.email, u.isAdmin ? 1 : 0);
		}
		insertSection.run(1, 'Movies', 'movie', activeMovies.length, activeMovies.length, activeMovies.length);
		insertSection.run(2, 'TV Shows', 'show', SHOWS.length, SHOWS.length, activeEpisodes.length);
		insertSection.run(3, 'Plex Music', 'artist', MUSIC_ARTISTS.length, MUSIC_ALBUMS.length, plexTracks.length);

		// 1. Elena's exact 1-year anniversary plays (same calendar day in prevYear -> Timely Highlights!)
		const oneYearAgo = new Date(
			Date.UTC(prevYear, now.getUTCMonth(), now.getUTCDate(), 21, 30, 0)
		);
		const annivSec = Math.floor(oneYearAgo.getTime() / 1000);
		recordMoviePlay(elena, bySlug.get('dune-part-two'), annivSec, {
			player: MOCK_PLAYERS.appleTv4k,
			mode: 'direct_play'
		});
		recordMoviePlay(elena, bySlug.get('spirited-away'), annivSec - 11_000, {
			player: MOCK_PLAYERS.appleTv4k,
			mode: 'direct_play'
		});

		// 2. Elena's active 12-day watch streak ending yesterday (triggers Streak + Recent Activity!)
		for (let d = 1; d <= 12; d++) {
			const daySec = nowSec - d * 86_400 + (22 - now.getUTCHours()) * 3600;
			const safeDay = Math.min(daySec, nowSec - d * 43_200);
			if (d % 2 === 0) {
				const mov = activeMovies[(d * 3) % activeMovies.length];
				recordMoviePlay(elena, mov, safeDay, {
					player: d % 4 === 0 ? MOCK_PLAYERS.shieldTv : MOCK_PLAYERS.appleTv4k,
					mode: d % 4 === 0 ? 'direct_stream' : 'direct_play'
				});
			} else {
				const ep = activeEpisodes[(d * 2) % activeEpisodes.length];
				recordEpisodePlay(elena, ep, safeDay, {
					player: MOCK_PLAYERS.appleTv4k,
					mode: 'direct_play'
				});
			}
		}

		// 3. Elena's comfort rewatches + Villeneuve/Miyazaki affinity + weekend marathons in curYear
		const curYearStart = Date.UTC(curYear, 0, 2, 12, 0, 0) / 1000;
		const curYearSpan = Math.max(86_400 * 30, nowSec - curYearStart - 7200);

		const comfortMovies = [
			'spirited-away',
			'blade-runner-2049',
			'dune-part-two',
			'arrival',
			'princess-mononoke',
			'spirited-away',
			'blade-runner-2049',
			'spirited-away',
			'sicario',
			'the-boy-and-the-heron'
		];
		comfortMovies.forEach((slug, i) => {
			const mov = bySlug.get(slug);
			if (!mov) return;
			const ts = Math.floor(curYearStart + ((i + 1) / (comfortMovies.length + 1)) * curYearSpan);
			// Late night UTC (23:30) for night-owl flavor
			const nightTs = ts - (ts % 86_400) + 23 * 3600 + 1800;
			recordMoviePlay(elena, mov, Math.min(nightTs, nowSec - 3600 * (i + 2)), {
				player: MOCK_PLAYERS.appleTv4k,
				mode: i % 3 === 0 ? 'hw_hdr_transcode' : 'direct_play'
			});
		});

		// Weekend Severance marathon (4 back-to-back episodes on a Saturday)
		const marathonBase = Math.min(nowSec - 18 * 86_400, curYearStart + Math.floor(curYearSpan * 0.7));
		severanceEps.slice(0, 4).forEach((ep, idx) => {
			recordEpisodePlay(elena, ep, marathonBase + idx * 3_500, {
				player: MOCK_PLAYERS.appleTv4k,
				mode: 'direct_play'
			});
		});

		// Weekend Andor marathon (4 episodes for Marcus)
		const marcusMarathonBase = Math.min(nowSec - 25 * 86_400, curYearStart + Math.floor(curYearSpan * 0.55));
		andorEps.slice(0, 4).forEach((ep, idx) => {
			recordEpisodePlay(marcus, ep, marcusMarathonBase + idx * 3_400, {
				player: MOCK_PLAYERS.shieldTv,
				mode: idx === 2 ? 'hw_hdr_transcode' : 'direct_play'
			});
		});

		// 4. Full previous year (prevYear) rich baseline: ~210 plays across all 12 months
		const prevYearStart = Date.UTC(prevYear, 0, 1, 0, 0, 0) / 1000;
		const prevYearSpan = 364 * 86_400;
		for (let i = 0; i < 210; i++) {
			const user = weightedUsers[rng.nextInt(weightedUsers.length)];
			const baseOffset = Math.floor((i / 210) * prevYearSpan) + rng.nextInt(86_400);
			// Bias evening / late-night viewing (19:00-01:00 UTC)
			const hourBias = [19, 20, 21, 22, 23, 0, 1, 14, 16][rng.nextInt(9)];
			const ts = prevYearStart + baseOffset - (baseOffset % 86_400) + hourBias * 3600 + rng.nextInt(3000);
			const roll = rng.nextInt(100);
			if (roll < 42 || user.key === 'sofia') {
				const mov = activeMovies[rng.nextInt(activeMovies.length)];
				recordMoviePlay(user, mov, ts, {
					completionPct: rng.nextInt(10) === 0 ? 45 + rng.nextInt(35) : 90 + rng.nextInt(11)
				});
			} else if (roll < 88) {
				const ep = activeEpisodes[rng.nextInt(activeEpisodes.length)];
				recordEpisodePlay(user, ep, ts, {
					completionPct: rng.nextInt(12) === 0 ? 50 + rng.nextInt(30) : 92 + rng.nextInt(9)
				});
			} else if (plexTracks.length > 0) {
				const trk = plexTracks[rng.nextInt(plexTracks.length)];
				recordTrackPlay(user, trk, ts);
			}
		}

		// 5. Current year (curYear) rich YTD activity: ~230 plays denser in recent 90 days
		for (let i = 0; i < 230; i++) {
			const user = weightedUsers[rng.nextInt(weightedUsers.length)];
			let ts;
			if (i % 3 === 0) {
				// Dense last 30 days
				const age = 7_200 + rng.nextInt(30 * 86_400);
				ts = nowSec - age;
			} else {
				const frac = rng.nextInt(10_000) / 10_000;
				ts = Math.floor(curYearStart + frac * curYearSpan);
			}
			const hourBias = [18, 19, 20, 21, 22, 23, 0, 1, 13, 15][rng.nextInt(10)];
			ts = Math.min(nowSec - 3600, ts - (ts % 86_400) + hourBias * 3600 + rng.nextInt(3000));
			if (ts < curYearStart) ts = curYearStart + 7200;

			const roll = rng.nextInt(100);
			if (roll < 42 || user.key === 'sofia') {
				const mov = activeMovies[rng.nextInt(activeMovies.length)];
				recordMoviePlay(user, mov, ts, {
					completionPct: rng.nextInt(10) === 0 ? 40 + rng.nextInt(35) : 91 + rng.nextInt(10)
				});
			} else if (roll < 86) {
				const ep = activeEpisodes[rng.nextInt(activeEpisodes.length)];
				recordEpisodePlay(user, ep, ts, {
					completionPct: rng.nextInt(12) === 0 ? 55 + rng.nextInt(25) : 92 + rng.nextInt(9)
				});
			} else if (plexTracks.length > 0) {
				const trk = plexTracks[rng.nextInt(plexTracks.length)];
				recordTrackPlay(user, trk, ts);
			}
		}
	})();

	const count = db.query('SELECT COUNT(*) AS c FROM session_history').get().c;
	db.close();
	return count;
}

// --- Direct SQLite augmentation for tables without HTTP seed endpoints ---
function augmentMiruSqlite({ dbPath, serversByType, webhookTargets }) {
	const db = new Database(dbPath);
	db.exec('PRAGMA busy_timeout = 10000;');
	db.exec('PRAGMA foreign_keys = ON;');

	const nowMs = Date.now();
	const now = new Date(nowMs);
	const curYear = now.getUTCFullYear();
	const prevYear = curYear - 1;
	const rng = createRng(0x6d697275);

	// Helper: upsert device dim
	const selectDevice = db.prepare('SELECT id FROM history_device_dim WHERE fingerprint = ?');
	const insertDevice = db.prepare(`
		INSERT OR IGNORE INTO history_device_dim (
			fingerprint, player_name, player_product, player_platform, normalized_platform, player_machine_id
		) VALUES (?, ?, ?, ?, ?, ?)
	`);
	function ensureDeviceDim({ playerName, playerProduct, playerPlatform, normalizedPlatform, playerMachineId }) {
		const fp = deviceFingerprint({ playerName, playerProduct, playerPlatform, playerMachineId });
		let row = selectDevice.get(fp);
		if (!row) {
			insertDevice.run(
				fp,
				playerName ?? null,
				playerProduct ?? null,
				playerPlatform ?? null,
				normalizedPlatform,
				playerMachineId ?? null
			);
			row = selectDevice.get(fp);
		}
		return row.id;
	}

	// Helper: upsert stream profile dim
	const selectProfile = db.prepare('SELECT id FROM history_stream_profile_dim WHERE fingerprint = ?');
	const insertProfile = db.prepare(`
		INSERT OR IGNORE INTO history_stream_profile_dim (
			fingerprint, media_type, stream_decision, video_decision, audio_decision, hw_transcode,
			video_codec, audio_codec, video_resolution, transcode_video_codec, transcode_audio_codec,
			transcode_video_resolution, container, transcode_container, subtitle_decision, subtitle_codec,
			audio_channels, transcode_audio_channels, hdr_tone_mapped, server_transcode_reasons,
			primary_transcode_cause, transcode_causes
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`);
	function ensureProfileDim(p) {
		const fp = streamProfileFingerprint(p);
		let row = selectProfile.get(fp);
		if (!row) {
			insertProfile.run(
				fp,
				p.mediaType,
				p.streamDecision,
				p.videoDecision ?? null,
				p.audioDecision ?? null,
				p.hwTranscode ? 1 : 0,
				p.videoCodec ?? null,
				p.audioCodec ?? null,
				p.videoResolution ?? null,
				p.transcodeVideoCodec ?? null,
				p.transcodeAudioCodec ?? null,
				p.transcodeVideoResolution ?? null,
				p.container ?? null,
				p.transcodeContainer ?? null,
				p.subtitleDecision ?? null,
				p.subtitleCodec ?? null,
				p.audioChannels ?? null,
				p.transcodeAudioChannels ?? null,
				p.hdrToneMapped ? 1 : 0,
				p.serverTranscodeReasons ?? null,
				p.primaryTranscodeCause ?? null,
				p.transcodeCauses ?? null
			);
			row = selectProfile.get(fp);
		}
		return row.id;
	}

	// Helper: upsert media dim (linking media_entity_id from media_entity_keys when synced)
	const selectMediaDim = db.prepare('SELECT id FROM history_media_dim WHERE fingerprint = ?');
	const selectEntityKey = db.prepare(
		'SELECT entity_id FROM media_entity_keys WHERE server_id = ? AND rating_key = ?'
	);
	const insertMediaDim = db.prepare(`
		INSERT OR IGNORE INTO history_media_dim (
			server_id, fingerprint, rating_key, media_type, title, parent_title, grandparent_title,
			parent_index, media_index, year, thumb_path, library_section_key, duration_ms, media_entity_id
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`);
	function ensureMediaDim(m) {
		const fp = mediaDimFingerprint(m);
		let row = selectMediaDim.get(fp);
		if (!row) {
			const entity = selectEntityKey.get(m.serverId, m.ratingKey);
			insertMediaDim.run(
				m.serverId,
				fp,
				m.ratingKey,
				m.mediaType,
				m.title,
				m.parentTitle ?? null,
				m.grandparentTitle ?? null,
				m.parentIndex ?? null,
				m.mediaIndex ?? null,
				m.year ?? null,
				m.thumbPath ?? null,
				m.librarySectionKey ?? null,
				m.durationMs,
				entity?.entity_id ?? null
			);
			row = selectMediaDim.get(fp);
		}
		return row.id;
	}

	const insertPlay = db.prepare(`
		INSERT OR IGNORE INTO playback_history (
			id, server_id, user_id, external_import_key, live_session_key, rating_key,
			view_offset_ms, watched_duration_sec, paused_duration_sec, completion_percent,
			is_watched, bandwidth_kbps, ip_address, location,
			device_dim_id, stream_profile_dim_id, media_dim_id, started_at_ms, stopped_at_ms
		) VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
	`);

	let navidromeInserted = 0;
	let dispatcharrInserted = 0;
	let snapshotsInserted = 0;
	let auditInserted = 0;
	let deliveriesInserted = 0;

	db.transaction(() => {
		// 1. Seed Navidrome historical track plays (~140 plays across prevYear + curYear)
		const ndServer = serversByType.get('navidrome');
		if (ndServer) {
			const ndUsers = db
				.query('SELECT id, username FROM users WHERE server_id = ?')
				.all(ndServer.id);
			const ndUserByName = new Map(ndUsers.map((u) => [u.username.toLowerCase(), u]));
			const weightedNdUsers = [
				ndUserByName.get('elena'),
				ndUserByName.get('elena'),
				ndUserByName.get('elena'),
				ndUserByName.get('kenji'),
				ndUserByName.get('kenji'),
				ndUserByName.get('maya'),
				ndUserByName.get('maya'),
				ndUserByName.get('marcus'),
				ndUserByName.get('sofia')
			].filter(Boolean);

			const artistById = new Map(MUSIC_ARTISTS.map((a) => [a.id, a]));
			const allTracks = [];
			for (const alb of MUSIC_ALBUMS) {
				const artist = artistById.get(alb.artistId);
				alb.tracks.forEach((trk, idx) => {
					allTracks.push({ artist, album: alb, track: trk, index: idx + 1 });
				});
			}

			const devSymfonium = ensureDeviceDim({
				playerName: 'Symfonium',
				playerProduct: 'Symfonium',
				playerPlatform: 'Android',
				normalizedPlatform: 'Android',
				playerMachineId: 'symfonium-pixel'
			});
			const devNavWeb = ensureDeviceDim({
				playerName: 'Navidrome Web',
				playerProduct: 'Navidrome Web',
				playerPlatform: 'Chrome',
				normalizedPlatform: 'Chrome',
				playerMachineId: 'navidrome-web-mac'
			});
			const devFeishin = ensureDeviceDim({
				playerName: 'Feishin',
				playerProduct: 'Feishin',
				playerPlatform: 'macOS',
				normalizedPlatform: 'macOS',
				playerMachineId: 'feishin-desktop'
			});

			const profFlacDirect = ensureProfileDim({
				mediaType: 'track',
				streamDecision: 'direct_play',
				audioDecision: 'direct_play',
				hwTranscode: false,
				audioCodec: 'flac',
				container: 'flac',
				audioChannels: 2
			});
			const profMp3Direct = ensureProfileDim({
				mediaType: 'track',
				streamDecision: 'direct_play',
				audioDecision: 'direct_play',
				hwTranscode: false,
				audioCodec: 'mp3',
				container: 'mp3',
				audioChannels: 2
			});
			const profOpusTranscode = ensureProfileDim({
				mediaType: 'track',
				streamDecision: 'transcode',
				audioDecision: 'transcode',
				hwTranscode: false,
				audioCodec: 'flac',
				transcodeAudioCodec: 'opus',
				container: 'flac',
				transcodeContainer: 'ogg',
				audioChannels: 2,
				transcodeAudioChannels: 2,
				primaryTranscodeCause: 'AUDIO_CODEC',
				transcodeCauses: 'AUDIO_CODEC'
			});

			if (weightedNdUsers.length > 0 && allTracks.length > 0) {
				const curYearStartMs = Date.UTC(curYear, 0, 1, 8, 0, 0);
				const prevYearStartMs = Date.UTC(prevYear, 0, 1, 8, 0, 0);
				const curSpanMs = Math.max(86_400_000 * 14, nowMs - curYearStartMs - 7_200_000);

				for (let i = 0; i < 140; i++) {
					const u = weightedNdUsers[rng.nextInt(weightedNdUsers.length)];
					const entry = allTracks[rng.nextInt(allTracks.length)];
					const isCurrentYear = i >= 50;
					const stoppedAtMs = isCurrentYear
						? i % 3 === 0
							? nowMs - (7_200_000 + rng.nextInt(30 * 86_400_000))
							: curYearStartMs + Math.floor(((i - 50) / 90) * curSpanMs)
						: prevYearStartMs + Math.floor((i / 50) * 360 * 86_400_000);
					const durationMs = entry.track.duration * 1000;
					const startedAtMs = stoppedAtMs - durationMs;
					const isTranscode = u.username.toLowerCase() === 'kenji' && i % 2 === 0;
					const devId = isTranscode
						? devNavWeb
						: i % 3 === 0
							? devFeishin
							: devSymfonium;
					const profId = isTranscode
						? profOpusTranscode
						: entry.track.suffix === 'flac'
							? profFlacDirect
							: profMp3Direct;
					const mediaDimId = ensureMediaDim({
						serverId: ndServer.id,
						ratingKey: entry.track.id,
						mediaType: 'track',
						title: entry.track.title,
						parentTitle: entry.album.name,
						grandparentTitle: entry.artist.name,
						parentIndex: 1,
						mediaIndex: entry.index,
						year: entry.album.year,
						thumbPath: `/rest/getCoverArt?id=al-${entry.album.id}`,
						librarySectionKey: '1',
						durationMs
					});

					const res = insertPlay.run(
						`demo-nd-play-${String(i + 1).padStart(4, '0')}`,
						ndServer.id,
						u.id,
						`demo:navidrome:${i + 1}`,
						entry.track.id,
						durationMs,
						entry.track.duration,
						0,
						100.0,
						1,
						isTranscode ? 192 : entry.track.bitRate,
						isTranscode ? '198.51.100.44' : '192.168.1.42',
						isTranscode ? 'wan' : 'lan',
						devId,
						profId,
						mediaDimId,
						startedAtMs,
						stoppedAtMs
					);
					if (res.changes > 0) navidromeInserted += 1;
				}
			}
		}

		// 2. Seed Dispatcharr historical Live TV channel plays (~85 plays)
		const dispServer = serversByType.get('dispatcharr');
		if (dispServer) {
			let dispUsers = db
				.query('SELECT id, external_user_id, username FROM users WHERE server_id = ?')
				.all(dispServer.id);
			if (dispUsers.length === 0) {
				// Ensure a synthetic anonymous Dispatcharr client viewer exists if live poll hasn't committed yet
				db.prepare(`
					INSERT OR IGNORE INTO users (
						id, server_id, external_user_id, username, display_name, is_admin, created_at_ms, updated_at_ms
					) VALUES (?, ?, ?, ?, ?, 0, ?, ?)
				`).run(
					`demo-disp-user-tivimate`,
					dispServer.id,
					'client:tivimate',
					'TiviMate',
					'TiviMate',
					nowMs,
					nowMs
				);
				dispUsers = db
					.query('SELECT id, external_user_id, username FROM users WHERE server_id = ?')
					.all(dispServer.id);
			}

			const devTivi = ensureDeviceDim({
				playerName: 'TiviMate (192.168.1.42)',
				playerProduct: 'TiviMate',
				playerPlatform: 'Android TV',
				normalizedPlatform: 'Android TV',
				playerMachineId: 'disp-tivimate-lr'
			});
			const devVlc = ensureDeviceDim({
				playerName: 'VLC (203.0.113.19)',
				playerProduct: 'VLC',
				playerPlatform: 'Linux',
				normalizedPlatform: 'Linux',
				playerMachineId: 'disp-vlc-remote'
			});
			const devInfuse = ensureDeviceDim({
				playerName: 'Infuse (192.168.1.88)',
				playerProduct: 'Infuse',
				playerPlatform: 'tvOS',
				normalizedPlatform: 'tvOS',
				playerMachineId: 'disp-infuse-atv'
			});

			const profLiveDirect = ensureProfileDim({
				mediaType: 'live_tv',
				streamDecision: 'direct_stream',
				videoDecision: 'copy',
				audioDecision: 'copy',
				hwTranscode: false,
				videoCodec: 'h264',
				audioCodec: 'aac',
				videoResolution: '1080',
				container: 'mpegts',
				audioChannels: 6
			});
			const profLive4k = ensureProfileDim({
				mediaType: 'live_tv',
				streamDecision: 'direct_stream',
				videoDecision: 'copy',
				audioDecision: 'copy',
				hwTranscode: false,
				videoCodec: 'hevc',
				audioCodec: 'eac3',
				videoResolution: '4k',
				container: 'mpegts',
				audioChannels: 6
			});
			const profLiveTranscode = ensureProfileDim({
				mediaType: 'live_tv',
				streamDecision: 'transcode',
				videoDecision: 'transcode',
				audioDecision: 'transcode',
				hwTranscode: true,
				videoCodec: 'h264',
				audioCodec: 'aac',
				videoResolution: '1080',
				transcodeVideoCodec: 'h264',
				transcodeAudioCodec: 'aac',
				transcodeVideoResolution: '720',
				container: 'mpegts',
				transcodeContainer: 'hls',
				audioChannels: 6,
				transcodeAudioChannels: 2,
				primaryTranscodeCause: 'RESOLUTION',
				transcodeCauses: 'RESOLUTION'
			});

			const curYearStartMs = Date.UTC(curYear, 0, 1, 8, 0, 0);
			const prevYearStartMs = Date.UTC(prevYear, 0, 1, 8, 0, 0);
			const curSpanMs = Math.max(86_400_000 * 14, nowMs - curYearStartMs - 7_200_000);

			for (let i = 0; i < 85; i++) {
				const ch = DISPATCHARR_CHANNELS[rng.nextInt(DISPATCHARR_CHANNELS.length)];
				const u = dispUsers[i % dispUsers.length];
				const isCurrentYear = i >= 25;
				const stoppedAtMs = isCurrentYear
					? i % 2 === 0
						? nowMs - (7_200_000 + rng.nextInt(30 * 86_400_000))
						: curYearStartMs + Math.floor(((i - 25) / 60) * curSpanMs)
					: prevYearStartMs + Math.floor((i / 25) * 355 * 86_400_000);
				const watchedSec = 900 + rng.nextInt(3_900);
				const startedAtMs = stoppedAtMs - watchedSec * 1000;
				const slot =
					ch.epgSlots.length > 0 ? ch.epgSlots[rng.nextInt(ch.epgSlots.length)] : null;
				const isWan = i % 4 === 1;
				const is4k = ch.resolution === '3840x2160';
				const devId = isWan ? devVlc : is4k ? devInfuse : devTivi;
				const profId = isWan ? profLiveTranscode : is4k ? profLive4k : profLiveDirect;
				const mediaDimId = ensureMediaDim({
					serverId: dispServer.id,
					ratingKey: `channel:${ch.uuid}`,
					mediaType: 'live_tv',
					title: slot?.title ?? ch.name,
					parentTitle: slot?.sub_title ?? null,
					grandparentTitle: ch.name,
					parentIndex: null,
					mediaIndex: null,
					year: null,
					thumbPath: `/api/channels/logos/${ch.logo_id}/cache`,
					librarySectionKey: null,
					durationMs: 1_800_000
				});

				const res = insertPlay.run(
					`demo-disp-play-${String(i + 1).padStart(4, '0')}`,
					dispServer.id,
					u.id,
					`demo:dispatcharr:${i + 1}`,
					`channel:${ch.uuid}`,
					watchedSec * 1000,
					watchedSec,
					0,
					100.0,
					1,
					Math.round(ch.avg_bitrate_kbps),
					isWan ? '203.0.113.19' : '192.168.1.42',
					isWan ? 'wan' : 'lan',
					devId,
					profId,
					mediaDimId,
					startedAtMs,
					stoppedAtMs
				);
				if (res.changes > 0) dispatcharrInserted += 1;
			}
		}

		// 3. Seed 12 monthly library_snapshots per library section for Library Growth charts
		const sections = db
			.query(
				'SELECT server_id, section_key, item_count, child_count, leaf_count, total_size_bytes, total_duration_ms FROM library_sections'
			)
			.all();
		const insertSnap = db.prepare(`
			INSERT OR IGNORE INTO library_snapshots (
				id, server_id, section_key, captured_at_ms,
				item_count, child_count, leaf_count, total_size_bytes, total_duration_ms, aggregates_json
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
		`);
		for (const sec of sections) {
			for (let m = 11; m >= 1; m--) {
				const capturedAtMs = nowMs - m * 30 * 86_400_000;
				const factor = 0.64 + ((12 - m) / 12) * 0.34;
				const snapId = `demo-snap-${sec.server_id}-${sec.section_key}-m${String(m).padStart(2, '0')}`;
				const res = insertSnap.run(
					snapId,
					sec.server_id,
					sec.section_key,
					capturedAtMs,
					Math.max(1, Math.round(sec.item_count * factor)),
					Math.max(0, Math.round(sec.child_count * factor)),
					Math.max(0, Math.round(sec.leaf_count * factor)),
					Math.round(sec.total_size_bytes * factor),
					Math.round(sec.total_duration_ms * factor)
				);
				if (res.changes > 0) snapshotsInserted += 1;
			}
		}

		// 4. Seed realistic stream_termination_audit history (Guardrails + Manual admin stops)
		const plexId = serversByType.get('plex')?.id ?? null;
		const jfId = serversByType.get('jellyfin')?.id ?? null;
		const siloId = serversByType.get('silo')?.id ?? null;
		const auditEntries = [
			{
				id: 'demo-audit-01',
				hoursAgo: 3,
				serverId: plexId,
				sessionId: 'sess-demo-hist-01',
				sessionKey: '101',
				source: 'GUARDRAIL',
				action: 'WARNED',
				ruleType: 'TRANSCODE_4K',
				actorName: 'Guardrail Engine',
				targetUsername: 'marcus',
				mediaRatingKey: '101',
				mediaTitle: 'Dune: Part Two',
				streamDecision: 'transcode',
				videoResolution: '4k',
				reason: '4K HDR streams should be Direct Played to avoid server transcode load.'
			},
			{
				id: 'demo-audit-02',
				hoursAgo: 14,
				serverId: plexId,
				sessionId: 'sess-demo-hist-02',
				sessionKey: '112',
				source: 'GUARDRAIL',
				action: 'TERMINATED',
				ruleType: 'CONCURRENT_STREAMS',
				actorName: 'Guardrail Engine',
				targetUsername: 'liam',
				mediaRatingKey: '112',
				mediaTitle: 'Oppenheimer',
				streamDecision: 'transcode',
				videoResolution: '4k',
				reason: 'Maximum 3 simultaneous streams allowed per user.'
			},
			{
				id: 'demo-audit-03',
				hoursAgo: 29,
				serverId: jfId,
				sessionId: 'sess-demo-hist-03',
				sessionKey: 'jf-sess-hist-03',
				source: 'GUARDRAIL',
				action: 'WARNED',
				ruleType: 'PAUSED_TIMEOUT',
				actorName: 'Guardrail Engine',
				targetUsername: 'maya',
				mediaRatingKey: 'jf-m-109',
				mediaTitle: 'Parasite',
				streamDecision: 'transcode',
				videoResolution: '1080',
				reason: 'Your stream has been paused for over 30 minutes and may be stopped to free up slots.'
			},
			{
				id: 'demo-audit-04',
				hoursAgo: 52,
				serverId: siloId,
				sessionId: 'sess-demo-hist-04',
				sessionKey: 'silo-sess-hist-04',
				source: 'MANUAL',
				action: 'TERMINATED',
				ruleType: null,
				actorAccountId: 'system-noauth-admin',
				actorName: 'Elena Vance',
				targetUsername: 'kenji',
				mediaRatingKey: 'silo-m-111',
				mediaTitle: 'Interstellar',
				streamDecision: 'transcode',
				videoResolution: '4k',
				reason: 'Scheduled NAS firmware maintenance window — back online in 10 minutes.'
			},
			{
				id: 'demo-audit-05',
				hoursAgo: 96,
				serverId: plexId,
				sessionId: 'sess-demo-hist-05',
				sessionKey: '102',
				source: 'GUARDRAIL',
				action: 'WARNED',
				ruleType: 'TRANSCODE_4K',
				actorName: 'Guardrail Engine',
				targetUsername: 'sofia',
				mediaRatingKey: '102',
				mediaTitle: 'Blade Runner 2049',
				streamDecision: 'transcode',
				videoResolution: '4k',
				reason: '4K HDR streams should be Direct Played to avoid server transcode load.'
			},
			{
				id: 'demo-audit-06',
				hoursAgo: 148,
				serverId: jfId,
				sessionId: 'sess-demo-hist-06',
				sessionKey: 'jf-sess-hist-06',
				source: 'GUARDRAIL',
				action: 'TERMINATED',
				ruleType: 'CONCURRENT_STREAMS',
				actorName: 'Guardrail Engine',
				targetUsername: 'marcus',
				mediaRatingKey: 'jf-e-207',
				mediaTitle: 'Severance — Hello, Ms. Cobel',
				streamDecision: 'direct_play',
				videoResolution: '4k',
				reason: 'Maximum 3 simultaneous streams allowed per user.'
			},
			{
				id: 'demo-audit-07',
				hoursAgo: 220,
				serverId: plexId,
				sessionId: 'sess-demo-hist-07',
				sessionKey: '117',
				source: 'MANUAL',
				action: 'TERMINATED',
				ruleType: null,
				actorAccountId: 'system-noauth-admin',
				actorName: 'Elena Vance',
				targetUsername: 'liam',
				mediaRatingKey: '117',
				mediaTitle: 'Everything Everywhere All at Once',
				streamDecision: 'transcode',
				videoResolution: '4k',
				reason: 'Stopped remote 4K SW transcode during ISP upload cap.'
			}
		];

		const insertAudit = db.prepare(`
			INSERT OR IGNORE INTO stream_termination_audit (
				id, created_at_ms, server_id, session_id, session_key, source, action, rule_type,
				actor_account_id, actor_name, target_user_id, target_username,
				media_rating_key, media_title, stream_decision, video_resolution, reason, error_detail, idempotency_key
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, NULL, ?)
		`);
		for (const a of auditEntries) {
			const res = insertAudit.run(
				a.id,
				nowMs - a.hoursAgo * 3_600_000,
				a.serverId,
				a.sessionId,
				a.sessionKey,
				a.source,
				a.action,
				a.ruleType,
				a.actorAccountId ?? null,
				a.actorName,
				a.targetUsername,
				a.mediaRatingKey,
				a.mediaTitle,
				a.streamDecision,
				a.videoResolution,
				a.reason,
				`demo-idem-${a.id}`
			);
			if (res.changes > 0) auditInserted += 1;
		}

		// 5. Enable webhook targets & seed realistic webhook_deliveries history
		if (webhookTargets.length > 0) {
			const discord = webhookTargets.find((t) => t.name.includes('Discord')) ?? webhookTargets[0];
			const ha = webhookTargets.find((t) => t.name.includes('Home Assistant')) ?? webhookTargets[0];
			const ops = webhookTargets.find((t) => t.name.includes('Operations')) ?? webhookTargets[0];

			const deliveries = [
				{ id: 'demo-whd-01', target: discord, minsAgo: 12, event: 'transcode.started', status: 'DELIVERED', http: 204, ms: 64 },
				{ id: 'demo-whd-02', target: ha, minsAgo: 18, event: 'playback.started', status: 'DELIVERED', http: 200, ms: 38 },
				{ id: 'demo-whd-03', target: ha, minsAgo: 42, event: 'playback.paused', status: 'DELIVERED', http: 200, ms: 41 },
				{ id: 'demo-whd-04', target: discord, minsAgo: 95, event: 'guardrail.warned', status: 'DELIVERED', http: 204, ms: 79 },
				{ id: 'demo-whd-05', target: ha, minsAgo: 140, event: 'playback.resumed', status: 'DELIVERED', http: 200, ms: 35 },
				{ id: 'demo-whd-06', target: ops, minsAgo: 260, event: 'library.sync_completed', status: 'DELIVERED', http: 200, ms: 112 },
				{ id: 'demo-whd-07', target: discord, minsAgo: 380, event: 'stream.buffering_spike', status: 'DELIVERED', http: 204, ms: 88 },
				{ id: 'demo-whd-08', target: ha, minsAgo: 510, event: 'playback.stopped', status: 'DELIVERED', http: 200, ms: 42 },
				{ id: 'demo-whd-09', target: ops, minsAgo: 720, event: 'library.item_added', status: 'DELIVERED', http: 200, ms: 96 },
				{ id: 'demo-whd-10', target: discord, minsAgo: 860, event: 'stream.terminated', status: 'DELIVERED', http: 204, ms: 71 },
				{
					id: 'demo-whd-11',
					target: ops,
					minsAgo: 1440,
					event: 'bandwidth.threshold',
					status: 'FAILED',
					http: 503,
					ms: 3_012,
					attempts: 3,
					err: 'Upstream endpoint returned HTTP 503 Service Unavailable'
				},
				{ id: 'demo-whd-12', target: ops, minsAgo: 2160, event: 'library.stale_media_detected', status: 'DELIVERED', http: 200, ms: 144 },
				{ id: 'demo-whd-13', target: discord, minsAgo: 3100, event: 'server.recovered', status: 'DELIVERED', http: 204, ms: 67 },
				{ id: 'demo-whd-14', target: ha, minsAgo: 4200, event: 'playback.started', status: 'DELIVERED', http: 200, ms: 39 }
			];

			const insertDeliv = db.prepare(`
				INSERT OR IGNORE INTO webhook_deliveries (
					id, target_id, target_name, event_id, event_type, status,
					attempt_count, http_status, duration_ms, error_message, created_at_ms, completed_at_ms
				) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			`);
			for (const d of deliveries) {
				const createdMs = nowMs - d.minsAgo * 60_000;
				const res = insertDeliv.run(
					d.id,
					d.target.id,
					d.target.name,
					`evt-${d.id}`,
					d.event,
					d.status,
					d.attempts ?? 1,
					d.http,
					d.ms,
					d.err ?? null,
					createdMs,
					createdMs + d.ms
				);
				if (res.changes > 0) deliveriesInserted += 1;
			}

			// Keep webhook targets disabled in the seeded demo DB so an unmodified Miru instance
			// never fires outbound HTTP requests while still displaying targets + delivery history.
			const disableTarget = db.prepare('UPDATE webhook_targets SET enabled = 0 WHERE id = ?');
			for (const t of webhookTargets) {
				disableTarget.run(t.id);
			}
		}

		// 6. Force stats_rollup_maintenance to rebuild all 9 rollup tables from complete playback_history
		if (navidromeInserted > 0 || dispatcharrInserted > 0 || FORCE) {
			db.exec('UPDATE stats_rollup_state SET rollup_version = 0 WHERE id = 1;');
		}
	})();

	db.close();
	return {
		navidromeInserted,
		dispatcharrInserted,
		snapshotsInserted,
		auditInserted,
		deliveriesInserted
	};
}

// --- Finalize seeded SQLite into a quiet, compact, WAL-free golden seed file ---
function finalizeReadOnlySqlite(dbPath) {
	if (!dbPath || !fs.existsSync(dbPath)) {
		throw new Error(`Cannot finalize missing SQLite database: ${dbPath}`);
	}
	const db = new Database(dbPath);
	db.exec('PRAGMA busy_timeout = 10000;');
	// Keep seeded webhooks, guardrails, and scheduled jobs paused so unmodified Miru makes zero
	// outbound calls or background DB mutations while displaying the full seeded admin history.
	db.exec('UPDATE webhook_targets SET enabled = 0;');
	db.exec("UPDATE guardrail_rules SET mode = 'DISABLED';");
	db.exec('UPDATE scheduled_jobs SET enabled = 0, run_on_startup = 0;');
	db.exec('PRAGMA wal_checkpoint(TRUNCATE);');
	db.exec('PRAGMA journal_mode = DELETE;');
	db.exec('PRAGMA optimize;');
	db.exec('VACUUM;');
	const integrity = db.query('PRAGMA quick_check;').get();
	db.close();
	for (const suffix of ['-wal', '-shm', '-journal']) {
		try {
			fs.unlinkSync(`${dbPath}${suffix}`);
		} catch {
			// ignore if absent
		}
	}
	try {
		fs.rmSync(path.join(path.dirname(dbPath), '.miru-import-tmp'), { recursive: true, force: true });
	} catch {
		// ignore if absent
	}
	console.log(`[seed] Finalized immutable SQLite database at ${dbPath} (quick_check=${JSON.stringify(integrity)})`);
}

async function main() {
	if (FINALIZE_DB_PATH) {
		finalizeReadOnlySqlite(FINALIZE_DB_PATH);
		return;
	}
	console.log(`[seed] Connecting to Miru at ${MIRU_URL}`);
	await waitForMiruReady();
	const { servers, byType: serversByType } = await waitForMockServers();
	console.log(
		`[seed] Connected servers (${servers.length}): ${servers.map((s) => `${s.name} [${s.serverType}]`).join(', ')}`
	);

	// 1. Deep library sync, user sync, library access sync, metadata enrich
	console.log('[seed] Running deep library sync & user sync...');
	await apiJson('/api/v1/libraries/sync?deep=true', { method: 'POST' });
	await runScheduledJob('user_sync');
	await runScheduledJob('library_access_sync');
	await runScheduledJob('library_metadata_enrich');

	// 2. Link media users to Elena Vance (Admin) & create unclaimed cross-server profiles
	const usersRes = await apiJson('/api/v1/users?merged=false&includeStats=false');
	const allMediaUsers = usersRes?.users ?? [];
	const mediaUserIdsByUsername = new Map();
	for (const u of allMediaUsers) {
		const key = String(u.username ?? '').toLowerCase();
		if (!key) continue;
		if (!mediaUserIdsByUsername.has(key)) mediaUserIdsByUsername.set(key, []);
		mediaUserIdsByUsername.get(key).push(u.id);
	}

	// Admin profile (system-noauth-admin) -> Elena Vance
	console.log('[seed] Configuring Elena Vance (Admin) & cross-server personas...');
	await apiJson('/api/v1/auth/me/profile', {
		method: 'PATCH',
		body: { displayName: 'Elena Vance' }
	});
	const elenaAvatar = generateMockPng('avatar:elena', {
		width: 256,
		height: 256,
		style: 'avatar',
		hue: 24
	});
	await apiJson('/api/v1/auth/me/avatar', {
		method: 'PUT',
		body: elenaAvatar,
		headers: { 'Content-Type': 'image/png' }
	});

	const elenaMediaIds = mediaUserIdsByUsername.get('elena') ?? [];
	if (elenaMediaIds.length > 0) {
		await apiJson('/api/v1/admin/accounts/system-noauth-admin/media-users', {
			method: 'PUT',
			body: { linkedMediaUserIds: elenaMediaIds }
		});
	}

	// Unclaimed cross-server profiles for Marcus, Kenji, Maya, Liam, Sofia
	const existingAccountsRes = await apiJson('/api/v1/admin/accounts');
	const existingByDisplay = new Map(
		(existingAccountsRes?.accounts ?? [])
			.filter((a) => a.displayName)
			.map((a) => [a.displayName.toLowerCase(), a])
	);

	for (const persona of MOCK_USERS) {
		if (persona.key === 'elena' || persona.key === 'guest_tv') continue;
		const ids = mediaUserIdsByUsername.get(persona.username.toLowerCase()) ?? [];
		if (ids.length === 0) continue;

		let account = existingByDisplay.get(persona.displayName.toLowerCase());
		if (!account) {
			account = await apiJson('/api/v1/admin/accounts/unclaimed', {
				method: 'POST',
				body: {
					displayName: persona.displayName,
					linkedMediaUserIds: ids
				}
			});
		} else {
			account = await apiJson(`/api/v1/admin/accounts/${encodeURIComponent(account.id)}/media-users`, {
				method: 'PUT',
				body: { linkedMediaUserIds: ids }
			});
		}
		if (account?.id) {
			const avatarPng = generateMockPng(`avatar:${persona.key}`, {
				width: 256,
				height: 256,
				style: 'avatar',
				hue: persona.avatarHue
			});
			await apiJson(`/api/v1/admin/accounts/${encodeURIComponent(account.id)}/avatar`, {
				method: 'PUT',
				body: avatarPng,
				headers: { 'Content-Type': 'image/png' }
			});
		}
	}

	// Mark guest_tv as trackingIgnored
	for (const guestId of mediaUserIdsByUsername.get('guest_tv') ?? []) {
		await apiJson(`/api/v1/users/${encodeURIComponent(guestId)}/tracking`, {
			method: 'PUT',
			body: { trackingIgnored: true }
		});
	}

	// 3. Create Cross-Server Library Bundles
	console.log('[seed] Creating Cross-Server Library Bundles...');
	const libsRes = await apiJson('/api/v1/libraries');
	const libraries = libsRes?.libraries ?? [];
	const existingBundlesRes = await apiJson('/api/v1/admin/library-bundles');
	const existingBundleNames = new Set(
		(existingBundlesRes?.bundles ?? []).map((b) => b.name.toLowerCase())
	);

	const movieSections = libraries
		.filter((l) => String(l.sectionType).toLowerCase() === 'movie')
		.map((l) => ({ serverId: l.serverId, sectionKey: l.sectionKey }));
	if (movieSections.length >= 2 && !existingBundleNames.has('shared movies')) {
		await apiJson('/api/v1/admin/library-bundles', {
			method: 'POST',
			body: { name: 'Shared Movies', members: movieSections }
		});
	}

	const showSections = libraries
		.filter((l) => String(l.sectionType).toLowerCase() === 'show')
		.map((l) => ({ serverId: l.serverId, sectionKey: l.sectionKey }));
	if (showSections.length >= 2 && !existingBundleNames.has('shared tv shows')) {
		await apiJson('/api/v1/admin/library-bundles', {
			method: 'POST',
			body: { name: 'Shared TV Shows', members: showSections }
		});
	}

	// 4. Configure Stream Guardrails
	console.log('[seed] Configuring Stream Guardrails...');
	await apiJson('/api/v1/admin/guardrails/TRANSCODE_4K', {
		method: 'PUT',
		body: {
			mode: 'WARN',
			message: '4K HDR streams should be Direct Played to avoid server transcode load.'
		}
	});
	await apiJson('/api/v1/admin/guardrails/PAUSED_TIMEOUT', {
		method: 'PUT',
		body: {
			mode: 'WARN',
			threshold: 30,
			message: 'Your stream has been paused for over 30 minutes and may be stopped to free up slots.'
		}
	});
	await apiJson('/api/v1/admin/guardrails/CONCURRENT_STREAMS', {
		method: 'PUT',
		body: {
			mode: 'ENFORCE',
			threshold: 3,
			message: 'Maximum 3 simultaneous streams allowed per user.'
		}
	});

	// 5. Configure Outbound Webhooks (created disabled while seeding so zero outbound HTTP fires;
	// enabled in SQLite right before DEMO_MODE=true startup where WebhookDispatcher is disabled)
	console.log('[seed] Configuring Outbound Webhooks...');
	const existingWebhooksRes = await apiJson('/api/v1/admin/webhooks');
	const existingTargets = existingWebhooksRes?.targets ?? [];
	const byWebhookName = new Map(existingTargets.map((t) => [t.name, t]));
	const plexId = serversByType.get('plex')?.id;
	const siloId = serversByType.get('silo')?.id;

	const desiredWebhooks = [
		{
			name: 'Discord — #homelab-alerts',
			url: 'https://discord.example.com/api/webhooks/1340098123456/demo-miru-alerts',
			enabled: false,
			subscribedEvents: [
				'transcode.started',
				'stream.terminated',
				'guardrail.warned',
				'stream.buffering_spike',
				'server.unreachable',
				'server.recovered'
			],
			cooldownSeconds: 120,
			transcode4kOnly: true,
			serverScope: 'ALL'
		},
		{
			name: 'Home Assistant — Living Room',
			url: 'https://homeassistant.example.com/api/webhook/miru-cinema-lights',
			enabled: false,
			subscribedEvents: [
				'playback.started',
				'playback.paused',
				'playback.resumed',
				'playback.stopped'
			],
			cooldownSeconds: 15,
			serverScope: plexId && siloId ? 'SELECTED' : 'ALL',
			serverIds: plexId && siloId ? [plexId, siloId] : []
		},
		{
			name: 'Operations — Weekly Hygiene',
			url: 'https://hooks.example.com/miru/library-hygiene',
			enabled: false,
			subscribedEvents: [
				'library.stale_media_detected',
				'library.sync_completed',
				'library.item_added',
				'bandwidth.threshold'
			],
			cooldownSeconds: 300,
			bandwidthThresholdMbps: 45,
			bandwidthWanOnly: true,
			staleMediaUnwatchedDays: 180,
			serverScope: 'ALL'
		}
	];

	const webhookTargets = [];
	for (const spec of desiredWebhooks) {
		if (byWebhookName.has(spec.name)) {
			webhookTargets.push(byWebhookName.get(spec.name));
		} else {
			const created = await apiJson('/api/v1/admin/webhooks', {
				method: 'POST',
				body: spec
			});
			webhookTargets.push(created);
		}
	}

	// 6. Import Plex multi-year history via Tautulli SQLite upload
	const plexServer = serversByType.get('plex');
	if (plexServer) {
		console.log('[seed] Generating & importing Plex 2-year history (Tautulli SQLite)...');
		const tmpTautulliPath = path.join(os.tmpdir(), `miru-demo-tautulli-${Date.now()}.db`);
		try {
			const generatedCount = buildTautulliSeedDb(tmpTautulliPath);
			const fileBytes = fs.readFileSync(tmpTautulliPath);
			const form = new FormData();
			form.append(
				'file',
				new Blob([fileBytes], { type: 'application/x-sqlite3' }),
				'tautulli-demo.db'
			);
			const importRes = await apiJson(
				`/api/v1/admin/imports/tautulli?serverId=${encodeURIComponent(plexServer.id)}&upgradeSparsePlays=true&deduplicateExistingPlays=true`,
				{
					method: 'POST',
					body: form
				}
			);
			console.log(
				`[seed] Plex Tautulli import: generated=${generatedCount}, imported=${importRes.historyImported ?? importRes.playsImported ?? '?'}, skippedDup=${importRes.historySkippedDuplicate ?? 0}`
			);
		} finally {
			try {
				fs.unlinkSync(tmpTautulliPath);
			} catch {
				// ignore
			}
		}
	}

	// 7. Import Cinema Silo native full-telemetry history
	const siloServer = serversByType.get('silo');
	if (siloServer) {
		console.log('[seed] Importing Cinema Silo native full-telemetry history...');
		const started = await apiJson(
			`/api/v1/admin/imports/servers/${encodeURIComponent(siloServer.id)}/jobs`,
			{
				method: 'POST',
				body: { dryRun: false, deduplicateCrossServer: true, minPlayDurationSeconds: 60 }
			}
		);
		const finished = await pollServerHistoryJob(siloServer.id, started.jobId);
		console.log(
			`[seed] Silo native import: read=${finished.report?.playsRead ?? '?'}, imported=${finished.report?.playsImported ?? '?'}`
		);
	}

	// 8. Import Studio Jellyfin native played history
	const jfServer = serversByType.get('jellyfin');
	if (jfServer) {
		console.log('[seed] Importing Studio Jellyfin native history...');
		const started = await apiJson(
			`/api/v1/admin/imports/servers/${encodeURIComponent(jfServer.id)}/jobs`,
			{
				method: 'POST',
				body: { dryRun: false, deduplicateCrossServer: true, minPlayDurationSeconds: 60 }
			}
		);
		const finished = await pollServerHistoryJob(jfServer.id, started.jobId);
		console.log(
			`[seed] Jellyfin native import: read=${finished.report?.playsRead ?? '?'}, imported=${finished.report?.playsImported ?? '?'}`
		);
	}

	// 9. SQLite augmentation (Navidrome tracks, Dispatcharr Live TV, library snapshots, audit log, webhook deliveries)
	if (DB_PATH && fs.existsSync(DB_PATH)) {
		console.log(`[seed] Augmenting SQLite database at ${DB_PATH}...`);
		const aug = augmentMiruSqlite({ dbPath: DB_PATH, serversByType, webhookTargets });
		console.log(
			`[seed] SQLite augmented: navidromePlays=+${aug.navidromeInserted}, dispatcharrPlays=+${aug.dispatcharrInserted}, snapshots=+${aug.snapshotsInserted}, audit=+${aug.auditInserted}, webhookDeliveries=+${aug.deliveriesInserted}`
		);
	} else {
		console.warn(
			`[seed] --db-path not provided or missing (${DB_PATH ?? 'none'}); skipping direct SQLite augmentation.`
		);
	}

	// 10. Rebuild rollups and precompute Wrapped + Timely Personal Highlights
	console.log('[seed] Rebuilding stats rollups & precomputing Wrapped / Personal Highlights...');
	await runScheduledJob('stats_rollup_maintenance');
	await runScheduledJob('wrapped_patterns_refresh');
	await runScheduledJob('personal_highlights_refresh');

	// Final verification summary
	const [overview, streams, history, finalLibs] = await Promise.all([
		apiJson('/api/v1/stats/overview?range=all'),
		apiJson('/api/v1/streams'),
		apiJson('/api/v1/history?limit=1'),
		apiJson('/api/v1/libraries')
	]);
	console.log('');
	console.log('=== Miru Demo Seed Complete ===');
	console.log(`  Active streams:   ${streams?.streams?.length ?? 0}`);
	console.log(`  Total plays:      ${history?.totalCount ?? overview?.totalPlays ?? '?'}`);
	console.log(`  Libraries:        ${finalLibs?.libraries?.length ?? 0} sections, ${finalLibs?.bundles?.length ?? 0} bundles`);
	console.log(`  Connected servers:${servers.length}`);
}

main().catch((err) => {
	console.error('[seed] ERROR:', err);
	process.exit(1);
});
