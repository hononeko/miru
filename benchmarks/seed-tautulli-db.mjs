import { Database } from 'bun:sqlite';

const dbPath = process.argv[2];
const totalPlays = Number(process.argv[3] ?? 10_000);

if (!dbPath || !Number.isFinite(totalPlays) || totalPlays <= 0) {
	console.error('Usage: bun seed-tautulli-db.mjs <tautulli.db-path> [totalPlays=10000]');
	process.exit(1);
}

const db = new Database(dbPath);

// Ensure base tables exist even if invoked standalone (if Tautulli initialized the DB first, these match/no-op)
db.exec(`
CREATE TABLE IF NOT EXISTS users (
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
CREATE TABLE IF NOT EXISTS library_sections (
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
`);

// Clear any stale seed rows so seeding is idempotent
db.exec(`
DELETE FROM session_history_media_info;
DELETE FROM session_history_metadata;
DELETE FROM session_history;
DELETE FROM users WHERE user_id BETWEEN 1001 AND 1010;
DELETE FROM library_sections WHERE section_id IN (1, 2);
`);

const USERS = Array.from({ length: 10 }, (_, i) => ({
	userId: 1001 + i,
	username: i === 0 ? 'alice' : `viewer_${i + 1}`,
	friendlyName: i === 0 ? 'Alice Admin' : `Viewer ${i + 1}`,
	email: i === 0 ? 'alice@example.test' : `viewer${i + 1}@example.test`,
	isAdmin: i === 0 ? 1 : 0
}));

const PLAYERS = [
	{ name: 'Living Room Apple TV', product: 'Plex for Apple TV', platform: 'tvOS', machine: 'appletv-1', ip: '192.168.1.42', loc: 'lan' },
	{ name: 'Shield TV', product: 'Plex for Android (TV)', platform: 'Android', machine: 'shield-1', ip: '192.168.1.55', loc: 'lan' },
	{ name: 'Chrome Web', product: 'Plex Web', platform: 'Chrome', machine: 'web-1', ip: '198.51.100.24', loc: 'wan' },
	{ name: 'iPhone 16 Pro', product: 'Plex for iOS', platform: 'iOS', machine: 'ios-1', ip: '198.51.100.88', loc: 'wan' },
	{ name: 'Desktop Linux', product: 'Plex HTPC', platform: 'Linux', machine: 'linux-1', ip: '192.168.1.90', loc: 'lan' }
];

const DECISIONS = [
	{ decision: 'direct play', videoDecision: 'direct play', audioDecision: 'direct play', hw: 0, vCodec: 'hevc', aCodec: 'eac3', svCodec: 'hevc', saCodec: 'eac3', res: '4k', bw: 18_500 },
	{ decision: 'direct play', videoDecision: 'direct play', audioDecision: 'direct play', hw: 0, vCodec: 'hevc', aCodec: 'eac3', svCodec: 'hevc', saCodec: 'eac3', res: '1080', bw: 12_400 },
	{ decision: 'direct play', videoDecision: 'direct play', audioDecision: 'direct play', hw: 0, vCodec: 'h264', aCodec: 'aac', svCodec: 'h264', saCodec: 'aac', res: '1080', bw: 9_800 },
	{ decision: 'copy', videoDecision: 'copy', audioDecision: 'copy', hw: 0, vCodec: 'hevc', aCodec: 'dts', svCodec: 'hevc', saCodec: 'aac', res: '1080', bw: 12_800 },
	{ decision: 'transcode', videoDecision: 'transcode', audioDecision: 'copy', hw: 1, vCodec: 'hevc', aCodec: 'truehd', svCodec: 'h264', saCodec: 'aac', res: '4k', bw: 8_200 },
	{ decision: 'transcode', videoDecision: 'transcode', audioDecision: 'transcode', hw: 0, vCodec: 'h264', aCodec: 'dts', svCodec: 'h264', saCodec: 'aac', res: '1080', bw: 6_000 }
];

const insertUser = db.prepare(`
	INSERT OR REPLACE INTO users (user_id, username, friendly_name, title, email, thumb, is_active, is_admin, keep_history, deleted_user, is_archived)
	VALUES (?, ?, ?, ?, ?, '', 1, ?, 1, 0, 0)
`);

const insertSection = db.prepare(`
	INSERT OR REPLACE INTO library_sections (server_id, section_id, section_name, section_type, count, parent_count, child_count, is_active, keep_history, deleted_section, is_archived)
	VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, 0, 0)
`);

const insertHistory = db.prepare(`
	INSERT INTO session_history (
		id, reference_id, started, stopped, rating_key, user_id, user, ip_address, paused_counter,
		player, product, product_version, platform, platform_version, machine_id, bandwidth, location,
		parent_rating_key, grandparent_rating_key, media_type, section_id, live, transcode_decision, view_offset
	) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '1.0', ?, '1.0', ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
`);

const insertMetadata = db.prepare(`
	INSERT INTO session_history_metadata (
		id, rating_key, parent_rating_key, grandparent_rating_key,
		title, parent_title, grandparent_title, full_title,
		media_index, parent_media_index, thumb, parent_thumb, grandparent_thumb, art,
		media_type, year, duration, guid, genres, studio, live
	) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'Benchmark Studios', 0)
`);

const insertMediaInfo = db.prepare(`
	INSERT INTO session_history_media_info (
		id, rating_key, video_decision, audio_decision, transcode_decision, duration,
		container, bitrate, width, height, video_codec, audio_codec, video_resolution,
		transcode_hw_decoding, transcode_hw_encoding,
		stream_container, stream_video_decision, stream_audio_decision,
		stream_video_resolution, stream_video_codec, stream_audio_codec
	) VALUES (?, ?, ?, ?, ?, ?, 'mkv', ?, 1920, 1080, ?, ?, ?, ?, ?, 'mkv', ?, ?, ?, ?, ?)
`);

const nowSec = Math.floor(Date.now() / 1000);
const YEAR_SEC = 365 * 86_400;

// Deterministic LCG PRNG (use upper bits to avoid low-bit parity lockstep)
let rng = 0x5f3759df;
function randInt(max) {
	rng = (Math.imul(rng, 1664525) + 1013904223) >>> 0;
	return (rng >>> 12) % max;
}

const seedAll = db.transaction(() => {
	for (const u of USERS) {
		insertUser.run(u.userId, u.username, u.friendlyName, u.friendlyName, u.email, u.isAdmin);
	}
	insertSection.run('miru-bench-pms-001', 1, 'Movies', 'movie', 150, 150, 150);
	insertSection.run('miru-bench-pms-001', 2, 'TV Shows', 'show', 15, 15, 150);

	for (let id = 1; id <= totalPlays; id++) {
		const user = USERS[randInt(USERS.length)];
		const player = PLAYERS[randInt(PLAYERS.length)];
		const dec = DECISIONS[randInt(DECISIONS.length)];
		const isEpisode = randInt(10) >= 4; // 60% episodes, 40% movies

		// Spread evenly across 365d, with denser weighting in last 30d
		const ageSec = id % 4 === 0 ? randInt(30 * 86_400) : randInt(YEAR_SEC);
		const stopped = nowSec - ageSec;

		let rk, parentRk, grandparentRk, sectionId, mediaType, title, parentTitle, grandparentTitle, fullTitle;
		let mediaIndex, parentIndex, year, durationMs, thumb, parentThumb, grandparentThumb, art;

		if (isEpisode) {
			const epIdx = randInt(150);
			const showIdx = Math.floor(epIdx / 10);
			const epNum = (epIdx % 10) + 1;
			rk = 1151 + epIdx;
			parentRk = 3001 + showIdx;
			grandparentRk = 2001 + showIdx;
			sectionId = 2;
			mediaType = 'episode';
			title = `Episode ${epNum}`;
			parentTitle = 'Season 1';
			grandparentTitle = `Benchmark Series ${showIdx + 1}`;
			fullTitle = `${grandparentTitle} - ${title}`;
			mediaIndex = epNum;
			parentIndex = 1;
			year = 2018 + (showIdx % 7);
			durationMs = 3_120_000;
			thumb = `/library/metadata/${rk}/thumb/1`;
			parentThumb = `/library/metadata/${parentRk}/thumb/1`;
			grandparentThumb = `/library/metadata/${grandparentRk}/thumb/1`;
			art = `/library/metadata/${grandparentRk}/art/1`;
		} else {
			const movIdx = randInt(150);
			rk = 1001 + movIdx;
			parentRk = null;
			grandparentRk = null;
			sectionId = 1;
			mediaType = 'movie';
			title = `Benchmark Movie ${movIdx + 1}`;
			parentTitle = null;
			grandparentTitle = null;
			fullTitle = title;
			mediaIndex = null;
			parentIndex = null;
			year = 1995 + (movIdx % 30);
			durationMs = 6_600_000 + (movIdx % 6) * 420_000;
			thumb = `/library/metadata/${rk}/thumb/1`;
			parentThumb = null;
			grandparentThumb = null;
			art = `/library/metadata/${rk}/art/1`;
		}

		const completionPct = 20 + randInt(81);
		const watchedSec = Math.max(300, Math.floor((durationMs / 1000) * (completionPct / 100)));
		const pausedSec = randInt(90);
		const started = stopped - watchedSec - pausedSec;
		const viewOffsetMs = Math.min(durationMs, watchedSec * 1000);

		insertHistory.run(
			id,
			id,
			started,
			stopped,
			rk,
			user.userId,
			user.username,
			player.ip,
			pausedSec,
			player.name,
			player.product,
			player.platform,
			player.machine,
			dec.bw,
			player.loc,
			parentRk,
			grandparentRk,
			mediaType,
			sectionId,
			dec.decision,
			viewOffsetMs
		);

		insertMetadata.run(
			id,
			rk,
			parentRk,
			grandparentRk,
			title,
			parentTitle,
			grandparentTitle,
			fullTitle,
			mediaIndex,
			parentIndex,
			thumb,
			parentThumb,
			grandparentThumb,
			art,
			mediaType,
			year,
			durationMs,
			`plex://${mediaType}/${rk}`,
			'Sci-Fi; Drama'
		);

		insertMediaInfo.run(
			id,
			rk,
			dec.videoDecision,
			dec.audioDecision,
			dec.decision,
			durationMs,
			dec.bw,
			dec.vCodec,
			dec.aCodec,
			dec.res,
			dec.hw,
			dec.hw,
			dec.videoDecision,
			dec.audioDecision,
			dec.res,
			dec.svCodec,
			dec.saCodec
		);
	}
});

seedAll();
db.exec('ANALYZE;');
const count = db.query('SELECT COUNT(*) AS c FROM session_history').get();
const integrity = db.query('PRAGMA integrity_check;').get();
console.log(`Seeded ${count.c} plays into ${dbPath} (integrity_check=${JSON.stringify(integrity)})`);
db.close();
