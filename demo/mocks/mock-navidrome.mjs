import crypto from 'node:crypto';
import { generateMockPng } from './lib/artwork.mjs';
import { MUSIC_ALBUMS, MUSIC_ARTISTS, isoDaysAgo } from './lib/catalog.mjs';
import { MOCK_USERS } from './lib/users.mjs';

const DEFAULTS = {
	host: process.env.MOCK_NAVIDROME_HOST ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1',
	port: Number(process.env.MOCK_NAVIDROME_PORT ?? 4533),
	username: process.env.MOCK_NAVIDROME_USERNAME ?? 'elena',
	password: process.env.MOCK_NAVIDROME_PASSWORD ?? 'mock-dev-password',
	apiKey: process.env.MOCK_NAVIDROME_API_KEY ?? 'mock-navidrome-apikey',
	autoSimulate: (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false',
	serverVersion: '0.55.2-mock'
};

function buildUsers(adminUsername) {
	return MOCK_USERS.filter((u) => u.navidromeId != null).map((u, idx) => ({
		id: u.navidromeId,
		userName: idx === 0 ? adminUsername : u.username,
		name: u.displayName,
		email: u.email,
		isAdmin: u.isAdmin,
		libraries: [{ id: 1, name: 'Music' }]
	}));
}

function buildCatalog() {
	const artistsById = new Map();
	const albumsById = new Map();
	const songsById = new Map();
	const hueByCoverId = new Map();
	const albums = [];
	const songs = [];

	for (const a of MUSIC_ARTISTS) {
		const genres = a.genres.map((name, idx) => ({
			id: `g-${a.id}-${idx + 1}`,
			name
		}));
		artistsById.set(a.id, {
			id: a.id,
			name: a.name,
			genres,
			mbzArtistId: a.mbzArtistId,
			albumCount: 0,
			songCount: 0,
			size: 0,
			_hue: a.hue
		});
		hueByCoverId.set(`ar-${a.id}`, a.hue);
	}

	for (const alb of MUSIC_ALBUMS) {
		const artist = artistsById.get(alb.artistId);
		if (!artist) continue;
		const createdAt = isoDaysAgo(alb.addedDaysAgo ?? 60);
		let albumSize = 0;
		let albumDuration = 0;
		const albumSongs = [];

		alb.tracks.forEach((trk, idx) => {
			const size = Math.round((trk.bitRate * 1000 * trk.duration) / 8);
			albumSize += size;
			albumDuration += trk.duration;
			const song = {
				id: trk.id,
				title: trk.title,
				album: alb.name,
				albumId: alb.id,
				artist: artist.name,
				artistId: artist.id,
				albumArtist: artist.name,
				albumArtistId: artist.id,
				trackNumber: idx + 1,
				discNumber: 1,
				year: alb.year,
				size,
				suffix: trk.suffix,
				contentType: trk.suffix === 'flac' ? 'audio/flac' : 'audio/mpeg',
				duration: trk.duration,
				bitRate: trk.bitRate,
				channels: 2,
				genre: alb.genre,
				genres: [{ id: `g-${alb.genre.toLowerCase().replace(/\s+/g, '-')}`, name: alb.genre }],
				createdAt,
				mbzRecordingId: `rec-${trk.id}-0000-4000-8000-000000000001`,
				mbzAlbumId: alb.mbzAlbumId,
				mbzArtistId: artist.mbzArtistId,
				coverArt: `al-${alb.id}`,
				libraryId: 1
			};
			songs.push(song);
			songsById.set(song.id, song);
			albumSongs.push(song);
		});

		const albumHue = (artist._hue + (alb.year % 5) * 14) % 360;
		hueByCoverId.set(`al-${alb.id}`, albumHue);
		hueByCoverId.set(alb.id, albumHue);

		const albumDto = {
			id: alb.id,
			name: alb.name,
			artist: artist.name,
			artistId: artist.id,
			albumArtist: artist.name,
			albumArtistId: artist.id,
			songCount: albumSongs.length,
			duration: albumDuration,
			size: albumSize,
			minYear: alb.year,
			maxYear: alb.year,
			genre: alb.genre,
			genres: [{ id: `g-${alb.genre.toLowerCase().replace(/\s+/g, '-')}`, name: alb.genre }],
			createdAt,
			mbzAlbumId: alb.mbzAlbumId,
			coverArtId: `al-${alb.id}`,
			libraryId: 1,
			songs: albumSongs
		};
		albums.push(albumDto);
		albumsById.set(albumDto.id, albumDto);
		artist.albumCount += 1;
		artist.songCount += albumSongs.length;
		artist.size += albumSize;
	}

	const artists = [...artistsById.values()].map(({ _hue, ...dto }) => dto);
	return {
		artists,
		artistsById: new Map(artists.map((a) => [a.id, a])),
		albums,
		albumsById,
		songs,
		songsById,
		hueByCoverId
	};
}

function md5Hex(value) {
	return crypto.createHash('md5').update(value).digest('hex');
}

function subsonicOk(extra = {}, version = DEFAULTS.serverVersion) {
	return Response.json({
		'subsonic-response': {
			status: 'ok',
			version: '1.16.1',
			type: 'navidrome',
			serverVersion: version,
			openSubsonic: true,
			...extra
		}
	});
}

function subsonicError(code, message, status = 200) {
	return Response.json(
		{
			'subsonic-response': {
				status: 'failed',
				version: '1.16.1',
				type: 'navidrome',
				openSubsonic: true,
				error: { code, message }
			}
		},
		{ status }
	);
}

function toSubsonicSong(song) {
	return {
		id: song.id,
		parent: song.albumId,
		title: song.title,
		album: song.album,
		albumId: song.albumId,
		artist: song.artist,
		artistId: song.artistId,
		track: song.trackNumber,
		discNumber: song.discNumber,
		year: song.year,
		genre: song.genre,
		genres: [{ name: song.genre }],
		coverArt: song.coverArt,
		size: song.size,
		contentType: song.contentType,
		suffix: song.suffix,
		duration: song.duration,
		bitRate: song.bitRate,
		channelCount: song.channels,
		created: song.createdAt,
		musicBrainzId: song.mbzRecordingId
	};
}

function toSubsonicAlbum(album) {
	return {
		id: album.id,
		name: album.name,
		title: album.name,
		artist: album.artist,
		artistId: album.artistId,
		coverArt: album.coverArtId,
		songCount: album.songCount,
		duration: Math.round(album.duration),
		created: album.createdAt,
		year: album.maxYear,
		genre: album.genre,
		genres: [{ name: album.genre }],
		musicBrainzId: album.mbzAlbumId
	};
}

function toSubsonicArtist(artist) {
	return {
		id: artist.id,
		name: artist.name,
		coverArt: `ar-${artist.id}`,
		albumCount: artist.albumCount,
		musicBrainzId: artist.mbzArtistId
	};
}

function paginateArray(items, url, sortFieldMap = {}) {
	const sortField = url.searchParams.get('_sort');
	const order = (url.searchParams.get('_order') ?? 'ASC').toUpperCase();
	const list = [...items];
	if (sortField) {
		const key = sortFieldMap[sortField] ?? sortField;
		list.sort((a, b) => {
			const av = a[key] ?? '';
			const bv = b[key] ?? '';
			const cmp =
				typeof av === 'number' && typeof bv === 'number'
					? av - bv
					: String(av).localeCompare(String(bv));
			return order === 'DESC' ? -cmp : cmp;
		});
	}
	const start = Math.max(0, Number(url.searchParams.get('_start') ?? 0));
	const endParam = url.searchParams.get('_end');
	const end = endParam !== null ? Math.max(start, Number(endParam)) : list.length;
	return {
		total: list.length,
		slice: list.slice(start, end)
	};
}

export function startNavidromeMock(overrides = {}) {
	const cfg = { ...DEFAULTS, ...overrides };
	const users = buildUsers(cfg.username);
	const catalog = buildCatalog();
	const validJwts = new Set();
	const subsonicSalt = 'mirumocksalt';
	const subsonicToken = md5Hex(`${cfg.password}${subsonicSalt}`);
	const sseClients = new Set();
	const encoder = new TextEncoder();

	// Active simulated music streams keyed by `${username}:${playerId}`
	const activeStreams = new Map();

	function sendSseFrame(controller, event, payload) {
		const chunk = `event: ${event}\ndata: ${JSON.stringify(payload)}\n\n`;
		controller.enqueue(encoder.encode(chunk));
	}

	function broadcastNowPlayingCount() {
		const payload = { count: activeStreams.size };
		for (const client of [...sseClients]) {
			try {
				sendSseFrame(client, 'nowPlayingCount', payload);
			} catch {
				sseClients.delete(client);
			}
		}
	}

	function startStream({
		username = cfg.username,
		playerId = 'symfonium-pixel',
		playerName = 'Symfonium',
		songId = null,
		transcode = false,
		positionMs = 0,
		state = 'playing'
	} = {}) {
		const song = songId
			? catalog.songsById.get(songId)
			: catalog.songs[Math.floor(Math.random() * catalog.songs.length)];
		if (!song) return null;
		const key = `${username}:${playerId}`;
		const stream = {
			key,
			username,
			playerId,
			playerName,
			songId: song.id,
			transcode: Boolean(transcode),
			state,
			positionMs: Math.max(0, Math.min(positionMs, song.duration * 1000)),
			updatedAtMs: Date.now()
		};
		activeStreams.set(key, stream);
		broadcastNowPlayingCount();
		return stream;
	}

	function stopStream(keyOrUsername) {
		let removed = 0;
		for (const [k, s] of [...activeStreams.entries()]) {
			if (
				!keyOrUsername ||
				k === keyOrUsername ||
				s.username === keyOrUsername ||
				s.playerId === keyOrUsername
			) {
				activeStreams.delete(k);
				removed += 1;
			}
		}
		if (removed > 0) broadcastNowPlayingCount();
		return removed;
	}

	function togglePause(keyOrUsername) {
		let toggled = 0;
		for (const [k, s] of activeStreams.entries()) {
			if (
				!keyOrUsername ||
				k === keyOrUsername ||
				s.username === keyOrUsername ||
				s.playerId === keyOrUsername
			) {
				s.state = s.state === 'paused' ? 'playing' : 'paused';
				s.updatedAtMs = Date.now();
				toggled += 1;
			}
		}
		if (toggled > 0) broadcastNowPlayingCount();
		return toggled;
	}

	function seedDefaultStreams() {
		activeStreams.clear();
		// Elena: FLAC Lossless Direct Play on Symfonium
		startStream({
			username: cfg.username,
			playerId: 'symfonium-pixel',
			playerName: 'Symfonium',
			songId: 'trk-1',
			transcode: false,
			positionMs: 28_000
		});
		// Kenji: Opus 192 kbps Transcode on Navidrome Web
		startStream({
			username: 'kenji',
			playerId: 'navidrome-web-mac',
			playerName: 'Navidrome Web',
			songId: 'trk-15',
			transcode: true,
			positionMs: 54_000
		});
	}

	function toNowPlayingEntries() {
		const now = Date.now();
		const entries = [];
		for (const stream of activeStreams.values()) {
			const song = catalog.songsById.get(stream.songId);
			if (!song) continue;
			const minutesAgo = Math.max(0, Math.floor((now - stream.updatedAtMs) / 60_000));
			entries.push({
				...toSubsonicSong(song),
				username: stream.username,
				minutesAgo,
				playerId: stream.playerId,
				playerName: stream.playerName,
				positionMs: Math.round(stream.positionMs),
				state: stream.state,
				...(stream.transcode
					? {
							transcodedSuffix: 'opus',
							transcodedContentType: 'audio/ogg',
							bitRate: 192
						}
					: {})
			});
		}
		return entries;
	}

	function checkNativeAuth(req) {
		const header = req.headers.get('x-nd-authorization') ?? req.headers.get('authorization') ?? '';
		const match = header.match(/^Bearer\s+(.+)$/i);
		if (!match) return false;
		return validJwts.has(match[1].trim());
	}

	function checkSubsonicAuth(url) {
		const apiKey = url.searchParams.get('apiKey');
		if (apiKey) {
			return apiKey === cfg.apiKey;
		}
		const u = url.searchParams.get('u');
		const t = url.searchParams.get('t');
		const s = url.searchParams.get('s');
		const p = url.searchParams.get('p');
		if (!u || (u !== cfg.username && u !== 'admin')) return false;
		if (t && s) {
			const expected = md5Hex(`${cfg.password}${s}`);
			return (
				t.toLowerCase() === expected.toLowerCase() || (s === subsonicSalt && t === subsonicToken)
			);
		}
		if (p) {
			if (p.startsWith('enc:')) {
				const decoded = Buffer.from(p.slice(4), 'hex').toString('utf8');
				return decoded === cfg.password;
			}
			return p === cfg.password;
		}
		return false;
	}

	function handleSubsonic(action, url) {
		if (!checkSubsonicAuth(url)) {
			return subsonicError(40, 'Wrong username or password');
		}
		switch (action) {
			case 'ping':
				return subsonicOk({}, cfg.serverVersion);
			case 'getOpenSubsonicExtensions':
				return subsonicOk(
					{
						openSubsonicExtensions: [
							{ name: 'apiKeyAuthentication', versions: [1] },
							{ name: 'playbackReport', versions: [1] },
							{ name: 'transcodeOffset', versions: [1] }
						]
					},
					cfg.serverVersion
				);
			case 'tokenInfo':
				return subsonicOk({ tokenInfo: { username: cfg.username } }, cfg.serverVersion);
			case 'getMusicFolders':
				return subsonicOk(
					{ musicFolders: { musicFolder: [{ id: '1', name: 'Hi-Res Music' }] } },
					cfg.serverVersion
				);
			case 'getUsers':
				return subsonicOk(
					{
						users: {
							user: users.map((u) => ({
								username: u.userName,
								email: u.email,
								adminRole: u.isAdmin,
								folder: ['1']
							}))
						}
					},
					cfg.serverVersion
				);
			case 'getUser': {
				const target = url.searchParams.get('username') ?? cfg.username;
				const found = users.find((u) => u.userName === target) ?? users[0];
				return subsonicOk(
					{
						user: {
							username: found.userName,
							email: found.email,
							adminRole: found.isAdmin,
							folder: ['1']
						}
					},
					cfg.serverVersion
				);
			}
			case 'getArtists': {
				const byLetter = new Map();
				for (const artist of catalog.artists) {
					const letter = artist.name[0].toUpperCase();
					if (!byLetter.has(letter)) byLetter.set(letter, []);
					byLetter.get(letter).push(toSubsonicArtist(artist));
				}
				return subsonicOk(
					{
						artists: {
							index: [...byLetter.entries()]
								.sort(([a], [b]) => a.localeCompare(b))
								.map(([name, artist]) => ({ name, artist }))
						}
					},
					cfg.serverVersion
				);
			}
			case 'getArtist': {
				const id = url.searchParams.get('id') ?? '';
				const artist = catalog.artistsById.get(id);
				if (!artist) return subsonicError(70, `Artist not found: ${id}`);
				const artistAlbums = catalog.albums.filter((a) => a.artistId === id).map(toSubsonicAlbum);
				return subsonicOk(
					{
						artist: {
							...toSubsonicArtist(artist),
							album: artistAlbums
						}
					},
					cfg.serverVersion
				);
			}
			case 'getAlbumList2': {
				const type = url.searchParams.get('type') ?? 'alphabeticalByName';
				const offset = Math.max(0, Number(url.searchParams.get('offset') ?? 0));
				const size = Math.max(1, Number(url.searchParams.get('size') ?? 50));
				const sorted = [...catalog.albums];
				if (type === 'newest') {
					sorted.sort((a, b) => b.createdAt.localeCompare(a.createdAt));
				} else {
					sorted.sort((a, b) => a.name.localeCompare(b.name));
				}
				return subsonicOk(
					{
						albumList2: {
							album: sorted.slice(offset, offset + size).map(toSubsonicAlbum)
						}
					},
					cfg.serverVersion
				);
			}
			case 'getAlbum': {
				const id = url.searchParams.get('id') ?? '';
				const album = catalog.albumsById.get(id);
				if (!album) return subsonicError(70, `Album not found: ${id}`);
				return subsonicOk(
					{
						album: {
							...toSubsonicAlbum(album),
							song: album.songs.map(toSubsonicSong)
						}
					},
					cfg.serverVersion
				);
			}
			case 'getSong': {
				const id = url.searchParams.get('id') ?? '';
				const song = catalog.songsById.get(id);
				if (!song) return subsonicError(70, `Song not found: ${id}`);
				return subsonicOk({ song: toSubsonicSong(song) }, cfg.serverVersion);
			}
			case 'getNowPlaying':
				return subsonicOk({ nowPlaying: { entry: toNowPlayingEntries() } }, cfg.serverVersion);
			case 'getCoverArt': {
				const id = url.searchParams.get('id') ?? 'default';
				const hue = catalog.hueByCoverId.get(id);
				const png = generateMockPng(`navidrome:${id}`, {
					width: 300,
					height: 300,
					style: 'album',
					hue
				});
				return new Response(png, {
					status: 200,
					headers: {
						'Content-Type': 'image/png',
						'Content-Length': String(png.length)
					}
				});
			}
			default:
				return subsonicError(0, `Unsupported mock Subsonic endpoint: ${action}`);
		}
	}

	async function handleFetch(req) {
		const url = new URL(req.url);
		const { pathname } = url;

		// --- Simulator Control API ---
		if (pathname === '/__mock/status' && req.method === 'GET') {
			return Response.json({
				service: 'mock-navidrome',
				url: `http://${cfg.host}:${cfg.port}`,
				autoSimulate: cfg.autoSimulate,
				sseClients: sseClients.size,
				activeStreams: [...activeStreams.values()].map((s) => {
					const song = catalog.songsById.get(s.songId);
					return {
						...s,
						title: song?.title,
						artist: song?.artist,
						album: song?.album,
						durationMs: song ? song.duration * 1000 : 0
					};
				}),
				catalog: {
					users: users.map((u) => u.userName),
					artists: catalog.artists.length,
					albums: catalog.albums.length,
					songs: catalog.songs.length
				}
			});
		}

		if (pathname === '/__mock/streams/start' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const started = startStream(body);
			if (!started) return Response.json({ error: 'Unknown songId' }, { status: 400 });
			return Response.json({ started, activeCount: activeStreams.size });
		}

		if (pathname === '/__mock/streams/stop' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const removed = stopStream(body.key ?? body.username ?? body.playerId ?? null);
			return Response.json({ removed, activeCount: activeStreams.size });
		}

		if (pathname === '/__mock/streams/pause' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const toggled = togglePause(body.key ?? body.username ?? body.playerId ?? null);
			return Response.json({ toggled, activeCount: activeStreams.size });
		}

		if (pathname === '/__mock/reset' && req.method === 'POST') {
			seedDefaultStreams();
			return Response.json({ activeCount: activeStreams.size });
		}

		// --- Navidrome Native Login ---
		if (pathname === '/auth/login' && req.method === 'POST') {
			const body = await req.json().catch(() => ({}));
			const validUser = body.username === cfg.username || body.username === 'admin';
			if (!validUser || body.password !== cfg.password) {
				return Response.json({ error: 'Invalid username or password' }, { status: 401 });
			}
			const jwt = `mock-nd-jwt-${crypto.randomBytes(12).toString('hex')}`;
			validJwts.add(jwt);
			const admin = users[0];
			return Response.json({
				id: admin.id,
				username: admin.userName,
				name: admin.name,
				isAdmin: true,
				token: jwt,
				subsonicSalt,
				subsonicToken
			});
		}

		// --- Subsonic / OpenSubsonic REST API ---
		const restMatch = pathname.match(/^\/rest\/([A-Za-z0-9]+)(?:\.view)?$/);
		if (restMatch) {
			return handleSubsonic(restMatch[1], url);
		}

		// --- Navidrome Native /api/* (JWT required) ---
		if (pathname.startsWith('/api/')) {
			if (!checkNativeAuth(req)) {
				return Response.json({ error: 'Unauthorized' }, { status: 401 });
			}

			if (pathname.startsWith('/api/keepalive/')) {
				return Response.json({ response: 'ok', id: 'keepalive' });
			}

			if (pathname === '/api/events') {
				let streamController = null;
				const body = new ReadableStream({
					start(controller) {
						streamController = controller;
						sseClients.add(controller);
						sendSseFrame(controller, 'serverStart', {
							startTime: new Date().toISOString(),
							version: cfg.serverVersion
						});
						sendSseFrame(controller, 'nowPlayingCount', { count: activeStreams.size });
					},
					cancel() {
						if (streamController) sseClients.delete(streamController);
					}
				});
				return new Response(body, {
					status: 200,
					headers: {
						'Content-Type': 'text/event-stream',
						'Cache-Control': 'no-cache',
						Connection: 'keep-alive'
					}
				});
			}

			if (pathname === '/api/user') {
				const { total, slice } = paginateArray(users, url);
				return Response.json(slice, { headers: { 'X-Total-Count': String(total) } });
			}

			if (pathname === '/api/artist') {
				const { total, slice } = paginateArray(catalog.artists, url);
				return Response.json(slice, { headers: { 'X-Total-Count': String(total) } });
			}
			const artistDetail = pathname.match(/^\/api\/artist\/([^/]+)$/);
			if (artistDetail) {
				const found = catalog.artistsById.get(decodeURIComponent(artistDetail[1]));
				return found ? Response.json(found) : Response.json({ error: 'Not found' }, { status: 404 });
			}

			if (pathname === '/api/album') {
				const artistFilter = url.searchParams.get('artist_id');
				const filtered = artistFilter
					? catalog.albums.filter((a) => a.artistId === artistFilter)
					: catalog.albums;
				const cleaned = filtered.map(({ songs: _songs, ...dto }) => dto);
				const { total, slice } = paginateArray(cleaned, url);
				return Response.json(slice, { headers: { 'X-Total-Count': String(total) } });
			}
			const albumDetail = pathname.match(/^\/api\/album\/([^/]+)$/);
			if (albumDetail) {
				const found = catalog.albumsById.get(decodeURIComponent(albumDetail[1]));
				if (!found) return Response.json({ error: 'Not found' }, { status: 404 });
				const { songs: _songs, ...dto } = found;
				return Response.json(dto);
			}

			if (pathname === '/api/song') {
				const albumFilter = url.searchParams.get('album_id');
				const artistFilter = url.searchParams.get('artists_id') ?? url.searchParams.get('artist_id');
				let filtered = catalog.songs;
				if (albumFilter) filtered = filtered.filter((s) => s.albumId === albumFilter);
				if (artistFilter) filtered = filtered.filter((s) => s.artistId === artistFilter);
				const { total, slice } = paginateArray(filtered, url);
				return Response.json(slice, { headers: { 'X-Total-Count': String(total) } });
			}
			const songDetail = pathname.match(/^\/api\/song\/([^/]+)$/);
			if (songDetail) {
				const found = catalog.songsById.get(decodeURIComponent(songDetail[1]));
				return found ? Response.json(found) : Response.json({ error: 'Not found' }, { status: 404 });
			}
		}

		return Response.json({ error: `Unhandled mock Navidrome path: ${pathname}` }, { status: 404 });
	}

	if (cfg.autoSimulate) {
		seedDefaultStreams();
	}

	let tickCount = 0;
	const simTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		tickCount += 1;
		let changed = false;

		for (const stream of activeStreams.values()) {
			if (stream.state !== 'playing') continue;
			const song = catalog.songsById.get(stream.songId);
			if (!song) continue;
			stream.positionMs += 1000;
			stream.updatedAtMs = Date.now();
			// When a track finishes, advance to the next catalog track so Miru finalizes the play
			if (stream.positionMs >= song.duration * 1000) {
				const curIdx = catalog.songs.findIndex((s) => s.id === song.id);
				const nextSong = catalog.songs[(curIdx + 1) % catalog.songs.length];
				stream.songId = nextSong.id;
				stream.positionMs = 0;
				changed = true;
			}
		}

		// Periodically toggle a 3rd listener (maya on Feishin / marcus on Tempo) every 90s
		if (tickCount % 90 === 45) {
			const mayaKey = 'maya:feishin-desktop';
			if (activeStreams.has(mayaKey)) {
				activeStreams.delete(mayaKey);
			} else {
				const song = catalog.songs[Math.floor(tickCount / 45) % catalog.songs.length];
				activeStreams.set(mayaKey, {
					key: mayaKey,
					username: 'maya',
					playerId: 'feishin-desktop',
					playerName: 'Feishin',
					songId: song.id,
					transcode: false,
					state: 'playing',
					positionMs: 6_000,
					updatedAtMs: Date.now()
				});
			}
			changed = true;
		}

		if (changed) broadcastNowPlayingCount();
	}, 1_000);

	// Keep SSE connections alive well within Miru's read timeout
	const sseHeartbeat = setInterval(() => {
		for (const client of [...sseClients]) {
			try {
				client.enqueue(encoder.encode(': keepalive\n\n'));
			} catch {
				sseClients.delete(client);
			}
		}
	}, 15_000);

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
			clearInterval(sseHeartbeat);
			for (const client of sseClients) {
				try {
					client.close();
				} catch {
					// ignore
				}
			}
			sseClients.clear();
			server.stop(true);
		}
	};
}

if (import.meta.main) {
	const autoSimulate = !process.argv.includes('--no-auto') && DEFAULTS.autoSimulate;
	const instance = startNavidromeMock({ autoSimulate });
	const { host, port, username, password, apiKey } = instance.config;
	console.log(`[navidrome] Listening on http://${host}:${port}`);
	console.log(
		`[navidrome] Native login: username=${username} password=${password}  |  OpenSubsonic apiKey=${apiKey}`
	);
	console.log(`[navidrome] Control API:  GET http://${host}:${port}/__mock/status`);

	const shutdown = () => {
		instance.stop();
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
