import { generateMockPng } from './lib/artwork.mjs';
import { MOVIES, SHOWS, isoDaysAgo } from './lib/catalog.mjs';
import { MOCK_PLAYERS, MOCK_USERS, MOCK_USERS_BY_KEY } from './lib/users.mjs';

const DEFAULTS = {
	host: process.env.MOCK_JELLYFIN_HOST ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1',
	port: Number(process.env.MOCK_JELLYFIN_PORT ?? 8096),
	apiKey: process.env.MOCK_JELLYFIN_API_KEY ?? 'mock-jellyfin-apikey',
	serverName: process.env.MOCK_JELLYFIN_NAME ?? 'Studio Jellyfin',
	machineId: process.env.MOCK_JELLYFIN_MACHINE_ID ?? 'miru-demo-jellyfin-001',
	autoSimulate: (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false',
	version: '10.10.6-mock'
};

const MS_TO_TICKS = 10_000;

function buildJellyfinCatalog() {
	const movies = [];
	const shows = [];
	const seasons = [];
	const episodes = [];
	const byId = new Map();
	const hueById = new Map();

	const addItem = (item, hue) => {
		byId.set(item.Id, item);
		if (hue !== undefined) hueById.set(item.Id, hue);
	};

	for (const m of MOVIES) {
		if (!m.servers.includes('jellyfin')) continue;
		const item = {
			Id: m.jfId,
			Name: m.title,
			Type: 'Movie',
			ParentId: 'jf-lib-movies',
			ProductionYear: m.year,
			PremiereDate: `${m.releaseDate}T00:00:00Z`,
			DateCreated: isoDaysAgo(m.addedDaysAgo),
			RunTimeTicks: m.durationMin * 60_000 * MS_TO_TICKS,
			OfficialRating: m.rating,
			Overview: m.summary,
			Genres: m.genres,
			Studios: [{ Name: m.studio }],
			People: [
				...m.directors.map((Name) => ({ Name, Type: 'Director' })),
				...m.cast.map((Name) => ({ Name, Type: 'Actor' }))
			],
			ProviderIds: { Tmdb: m.tmdbId, Imdb: m.imdbId },
			ImageTags: { Primary: `p-${m.jfId}` },
			BackdropImageTags: [`b-${m.jfId}`],
			MediaSources: [
				{
					Id: `ms-${m.jfId}`,
					Container: m.container,
					Bitrate: m.bitrateKbps * 1000,
					Size: m.fileSizeBytes,
					MediaStreams: [
						{
							Type: 'Video',
							Index: 0,
							Codec: m.videoCodec,
							Profile: m.videoProfile,
							Width: m.width,
							Height: m.height,
							VideoRange: m.dynamicRange !== 'sdr' ? 'HDR' : 'SDR',
							VideoRangeType: m.dynamicRange === 'dv' ? 'DOVI' : m.dynamicRange === 'hdr10' ? 'HDR10' : 'SDR',
							IsDefault: true
						},
						{
							Type: 'Audio',
							Index: 1,
							Codec: m.audioCodec,
							Channels: m.audioChannels,
							Language: 'eng',
							IsDefault: true
						},
						{
							Type: 'Subtitle',
							Index: 2,
							Codec: m.subtitleCodec ?? 'srt',
							Language: 'eng',
							DisplayTitle: `English (${(m.subtitleCodec ?? 'srt').toUpperCase()})`
						}
					]
				}
			],
			_libraryId: 'jf-lib-movies',
			_libraryName: 'Movies',
			_meta: m
		};
		movies.push(item);
		addItem(item, m.hue);
	}

	for (const sh of SHOWS) {
		if (!sh.servers.includes('jellyfin')) continue;
		let recursiveCount = 0;

		for (const sn of sh.seasons) {
			for (const ep of sn.episodes) {
				recursiveCount += 1;
				const width = ep.resolution === '4k' ? 3840 : 1920;
				const height = ep.resolution === '4k' ? 2160 : 1080;
				const epItem = {
					Id: ep.jfId,
					Name: ep.title,
					Type: 'Episode',
					ParentId: sn.jfId,
					SeriesId: sh.jfId,
					SeriesName: sh.title,
					SeasonId: sn.jfId,
					SeasonName: `Season ${sn.seasonNumber}`,
					ParentIndexNumber: sn.seasonNumber,
					IndexNumber: ep.ep,
					ProductionYear: sh.year,
					PremiereDate: `${sh.firstAirDate}T00:00:00Z`,
					DateCreated: isoDaysAgo(ep.addedDaysAgo),
					RunTimeTicks: ep.durationMin * 60_000 * MS_TO_TICKS,
					OfficialRating: sh.rating,
					Overview: `${sh.title} — Season ${sn.seasonNumber}, Episode ${ep.ep}: ${ep.title}.`,
					Genres: sh.genres,
					Studios: [{ Name: sh.studio }],
					People: sh.cast.map((Name) => ({ Name, Type: 'Actor' })),
					ProviderIds: { Tvdb: `${sh.tvdbId}${sn.seasonNumber}${ep.ep}` },
					ImageTags: { Primary: `p-${ep.jfId}` },
					BackdropImageTags: [`b-${sh.jfId}`],
					MediaSources: [
						{
							Id: `ms-${ep.jfId}`,
							Container: 'mkv',
							Bitrate: ep.bitrateKbps * 1000,
							Size: ep.sizeBytes,
							MediaStreams: [
								{
									Type: 'Video',
									Index: 0,
									Codec: ep.videoCodec,
									Width: width,
									Height: height,
									VideoRange: ep.dynamicRange !== 'sdr' ? 'HDR' : 'SDR',
									IsDefault: true
								},
								{
									Type: 'Audio',
									Index: 1,
									Codec: ep.audioCodec,
									Channels: 6,
									Language: 'eng',
									IsDefault: true
								},
								...(ep.subtitleCodec
									? [
											{
												Type: 'Subtitle',
												Index: 2,
												Codec: ep.subtitleCodec,
												Language: 'eng',
												DisplayTitle: `English (${ep.subtitleCodec.toUpperCase()})`
											}
										]
									: [])
							]
						}
					],
					_libraryId: 'jf-lib-shows',
					_libraryName: 'TV Shows',
					_meta: { ...ep, show: sh, seasonNumber: sn.seasonNumber }
				};
				episodes.push(epItem);
				addItem(epItem, sh.hue);
			}

			const snItem = {
				Id: sn.jfId,
				Name: `Season ${sn.seasonNumber}`,
				Type: 'Season',
				ParentId: sh.jfId,
				SeriesId: sh.jfId,
				SeriesName: sh.title,
				IndexNumber: sn.seasonNumber,
				ProductionYear: sh.year,
				PremiereDate: `${sh.firstAirDate}T00:00:00Z`,
				DateCreated: isoDaysAgo(sn.episodes[0]?.addedDaysAgo ?? 60),
				OfficialRating: sh.rating,
				Overview: `Season ${sn.seasonNumber} of ${sh.title}.`,
				Genres: sh.genres,
				Studios: [{ Name: sh.studio }],
				ImageTags: { Primary: `p-${sn.jfId}` },
				RecursiveItemCount: sn.episodes.length,
				_libraryId: 'jf-lib-shows',
				_libraryName: 'TV Shows'
			};
			seasons.push(snItem);
			addItem(snItem, sh.hue);
		}

		const showItem = {
			Id: sh.jfId,
			Name: sh.title,
			Type: 'Series',
			ParentId: 'jf-lib-shows',
			ProductionYear: sh.year,
			PremiereDate: `${sh.firstAirDate}T00:00:00Z`,
			DateCreated: isoDaysAgo(sh.seasons[0]?.episodes[0]?.addedDaysAgo ?? 90),
			OfficialRating: sh.rating,
			Overview: sh.summary,
			Genres: sh.genres,
			Studios: [{ Name: sh.studio }],
			People: sh.cast.map((Name) => ({ Name, Type: 'Actor' })),
			ProviderIds: { Tmdb: sh.tmdbId, Tvdb: sh.tvdbId, Imdb: sh.imdbId },
			ImageTags: { Primary: `p-${sh.jfId}` },
			BackdropImageTags: [`b-${sh.jfId}`],
			ChildCount: sh.seasons.length,
			RecursiveItemCount: recursiveCount,
			_libraryId: 'jf-lib-shows',
			_libraryName: 'TV Shows'
		};
		shows.push(showItem);
		addItem(showItem, sh.hue);
	}

	return { movies, shows, seasons, episodes, byId, hueById };
}

function stripInternal(item) {
	if (!item) return item;
	const { _libraryId, _libraryName, _meta, ...clean } = item;
	return clean;
}

function toJellyfinSessionDto(s, catalog) {
	const item = catalog.byId.get(s.itemId);
	const isTranscode = s.playMethod === 'Transcode';
	const isDirectStream = s.playMethod === 'DirectStream';
	const mediaSource = item?.MediaSources?.[0];
	const videoStream = mediaSource?.MediaStreams?.find((st) => st.Type === 'Video');
	const audioStream = mediaSource?.MediaStreams?.find((st) => st.Type === 'Audio');

	return {
		Id: s.sessionId,
		UserId: s.user.jellyfinId,
		UserName: s.user.username,
		UserPrimaryImageTag: `av-${s.user.key}`,
		Client: s.player.jfClient,
		DeviceName: s.player.name,
		DeviceId: s.player.id,
		RemoteEndPoint: s.player.ip,
		PlayState: {
			PositionTicks: Math.round(s.positionMs) * MS_TO_TICKS,
			IsPaused: s.paused,
			PlayMethod: s.playMethod,
			MediaSourceId: mediaSource?.Id ?? `ms-${s.itemId}`,
			AudioStreamIndex: 1,
			...(s.subtitleStreamIndex !== null ? { SubtitleStreamIndex: s.subtitleStreamIndex } : {})
		},
		...(isTranscode || isDirectStream
			? {
					TranscodingInfo: {
						VideoCodec: s.transcodeVideoCodec ?? (isTranscode ? 'h264' : videoStream?.Codec ?? 'hevc'),
						AudioCodec: s.transcodeAudioCodec ?? 'aac',
						Container: s.transcodeContainer ?? 'ts',
						IsVideoDirect: !isTranscode,
						IsAudioDirect: s.audioDirect ?? !isTranscode,
						Bitrate: s.bitrateKbps * 1_000,
						Width: s.transcodeWidth ?? videoStream?.Width ?? 1920,
						Height: s.transcodeHeight ?? videoStream?.Height ?? 1080,
						AudioChannels: s.transcodeAudioChannels ?? 2,
						CompletionPercentage: 54.0,
						HardwareAccelerationType: s.hwAccel ?? 'none',
						TranscodeReasons: s.transcodeReasons ?? []
					}
				}
			: {}),
		NowPlayingItem: item
			? stripInternal(item)
			: {
					Id: s.itemId,
					Name: s.title,
					Type: 'Movie',
					ProductionYear: 2024,
					RunTimeTicks: s.durationMs * MS_TO_TICKS,
					ImageTags: { Primary: `p-${s.itemId}` },
					MediaSources: [
						{
							Id: `ms-${s.itemId}`,
							Container: 'mkv',
							Bitrate: s.bitrateKbps * 1000,
							MediaStreams: [
								{ Type: 'Video', Index: 0, Codec: 'hevc', Width: 1920, Height: 1080, IsDefault: true },
								{ Type: 'Audio', Index: 1, Codec: 'aac', Channels: 2, IsDefault: true }
							]
						}
					]
				}
	};
}

export function startJellyfinMock(overrides = {}) {
	const cfg = { ...DEFAULTS, ...overrides };
	const catalog = buildJellyfinCatalog();
	const jfUsers = MOCK_USERS.filter((u) => u.jellyfinId !== null);
	const jfUsersById = new Map(jfUsers.map((u) => [u.jellyfinId, u]));
	const activeSessions = new Map();
	const wsClients = new Set();
	let nextSessionNum = 200;

	function broadcastSessions() {
		const payload = JSON.stringify({
			MessageType: 'Sessions',
			Data: [...activeSessions.values()].map((s) => toJellyfinSessionDto(s, catalog))
		});
		for (const ws of wsClients) {
			try {
				ws.send(payload);
			} catch {
				wsClients.delete(ws);
			}
		}
	}

	function createSession({
		userKey = 'liam',
		itemId = 'jf-m-109',
		playerKey = 'firefoxWeb',
		playMethod = 'Transcode',
		hwAccel = 'none',
		transcodeReasons = ['SubtitleCodecNotSupported'],
		subtitleStreamIndex = 2,
		bitrateKbps = 6_200,
		positionMs = 2_640_000,
		paused = false
	} = {}) {
		const user = MOCK_USERS_BY_KEY.get(userKey) ?? jfUsers[0];
		const item = catalog.byId.get(itemId);
		if (!item) return null;
		const player = MOCK_PLAYERS[playerKey] ?? MOCK_PLAYERS.chromeWeb;
		const num = ++nextSessionNum;
		const sessionId = `jf-sess-${num}`;
		const durationMs = Math.round((item.RunTimeTicks ?? 5_400_000 * MS_TO_TICKS) / MS_TO_TICKS);
		const session = {
			sessionId,
			itemId: item.Id,
			title: item.Name,
			type: item.Type,
			durationMs,
			positionMs: Math.min(durationMs - 10_000, Math.max(0, positionMs)),
			paused,
			user,
			player,
			playMethod,
			hwAccel,
			transcodeReasons,
			subtitleStreamIndex,
			bitrateKbps
		};
		activeSessions.set(sessionId, session);
		broadcastSessions();
		return session;
	}

	function seedDefaultSessions() {
		activeSessions.clear();
		// 1. 1080p SW Transcode (ASS Subtitle burn-in) on Jellyfin Web (WAN)
		createSession({
			userKey: 'liam',
			itemId: 'jf-m-109', // Parasite
			playerKey: 'firefoxWeb',
			playMethod: 'Transcode',
			hwAccel: 'none',
			transcodeReasons: ['SubtitleCodecNotSupported'],
			subtitleStreamIndex: 2,
			bitrateKbps: 6_200,
			positionMs: 2_640_000,
			paused: false
		});
		// 2. 1080p HEVC Direct Play anime on Infuse (LAN)
		createSession({
			userKey: 'maya',
			itemId: 'jf-e-242', // Frieren S01E01
			playerKey: 'ipadPro',
			playMethod: 'DirectPlay',
			hwAccel: 'none',
			transcodeReasons: [],
			subtitleStreamIndex: null,
			bitrateKbps: 8_400,
			positionMs: 710_000,
			paused: false
		});
	}

	function isAuthorized(req, url) {
		const auth = req.headers.get('authorization') ?? '';
		const tokenMatch = auth.match(/Token="([^"]+)"/i);
		if (tokenMatch && tokenMatch[1] === cfg.apiKey) return true;
		const embyToken = req.headers.get('x-emby-token') ?? url.searchParams.get('api_key');
		return embyToken === cfg.apiKey;
	}

	function handleFetch(req, server) {
		const url = new URL(req.url);
		const { pathname } = url;

		// WebSocket upgrade at /socket
		if (pathname === '/socket') {
			if (!isAuthorized(req, url)) {
				return new Response('Forbidden', { status: 403 });
			}
			if (server.upgrade(req, { data: { kind: 'jellyfin' } })) {
				return undefined;
			}
			return new Response('WebSocket upgrade failed', { status: 400 });
		}

		// --- Simulator Control API ---
		if (pathname === '/__mock/status' && req.method === 'GET') {
			return Response.json({
				service: 'mock-jellyfin',
				url: `http://${cfg.host}:${cfg.port}`,
				serverName: cfg.serverName,
				machineId: cfg.machineId,
				autoSimulate: cfg.autoSimulate,
				wsClients: wsClients.size,
				activeSessions: [...activeSessions.values()].map((s) => ({
					sessionId: s.sessionId,
					itemId: s.itemId,
					title: s.title,
					username: s.user.username,
					playMethod: s.playMethod,
					paused: s.paused,
					positionMs: s.positionMs
				})),
				catalogCounts: {
					movies: catalog.movies.length,
					shows: catalog.shows.length,
					episodes: catalog.episodes.length
				}
			});
		}

		if (pathname === '/__mock/streams/start' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const started = createSession(body);
				if (!started) return Response.json({ error: 'Unknown itemId' }, { status: 400 });
				return Response.json({ started: { sessionId: started.sessionId, title: started.title }, activeCount: activeSessions.size });
			});
		}

		if (pathname === '/__mock/streams/stop' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const target = body.sessionId ?? body.username ?? null;
				let removed = 0;
				for (const [id, s] of [...activeSessions.entries()]) {
					if (!target || id === target || s.user.username === target) {
						activeSessions.delete(id);
						removed += 1;
					}
				}
				if (removed > 0) broadcastSessions();
				return Response.json({ removed, activeCount: activeSessions.size });
			});
		}

		if (pathname === '/__mock/streams/pause' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const target = body.sessionId ?? body.username ?? null;
				let toggled = 0;
				for (const s of activeSessions.values()) {
					if (!target || s.sessionId === target || s.user.username === target) {
						s.paused = !s.paused;
						toggled += 1;
					}
				}
				if (toggled > 0) broadcastSessions();
				return Response.json({ toggled });
			});
		}

		if (pathname === '/__mock/reset' && req.method === 'POST') {
			seedDefaultSessions();
			return Response.json({ activeCount: activeSessions.size });
		}

		// --- Public endpoints ---
		if (pathname === '/System/Info/Public') {
			return Response.json({
				Id: cfg.machineId,
				ServerName: cfg.serverName,
				Version: cfg.version,
				OperatingSystem: 'Linux'
			});
		}

		if (pathname === '/QuickConnect/Enabled') {
			return Response.json(false);
		}

		// --- Authenticated Jellyfin API ---
		if (!isAuthorized(req, url)) {
			return Response.json({ error: 'Unauthorized' }, { status: 401 });
		}

		if (pathname === '/System/Info') {
			return Response.json({
				Id: cfg.machineId,
				ServerName: cfg.serverName,
				Version: cfg.version,
				OperatingSystem: 'Linux'
			});
		}

		if (pathname === '/Sessions') {
			return Response.json([...activeSessions.values()].map((s) => toJellyfinSessionDto(s, catalog)));
		}

		if (req.method === 'POST' && /^\/Sessions\/[^/]+\/Message$/.test(pathname)) {
			return new Response(null, { status: 204 });
		}

		const stopMatch = pathname.match(/^\/Sessions\/([^/]+)\/Playing\/Stop$/);
		if (req.method === 'POST' && stopMatch) {
			const sid = decodeURIComponent(stopMatch[1]);
			setTimeout(() => {
				if (activeSessions.delete(sid)) {
					broadcastSessions();
				}
			}, 350);
			return new Response(null, { status: 204 });
		}

		if (pathname === '/Users') {
			return Response.json(
				jfUsers.map((u) => ({
					Id: u.jellyfinId,
					Name: u.username,
					PrimaryImageTag: `av-${u.key}`,
					Policy: {
						IsAdministrator: u.isAdmin,
						EnableAllFolders: u.jellyfinAllLibraries,
						EnabledFolders: u.jellyfinEnabledFolders ?? []
					}
				}))
			);
		}

		if (pathname === '/Library/VirtualFolders') {
			return Response.json([
				{ ItemId: 'jf-lib-movies', Name: 'Movies', CollectionType: 'movies' },
				{ ItemId: 'jf-lib-shows', Name: 'TV Shows', CollectionType: 'tvshows' }
			]);
		}

		// Played history export via /Users/{userId}/Items?Filters=IsPlayed
		const userItemsMatch = pathname.match(/^\/Users\/([^/]+)\/Items$/);
		if (userItemsMatch) {
			const userId = decodeURIComponent(userItemsMatch[1]);
			const filters = (url.searchParams.get('Filters') ?? '').toLowerCase();
			const parentId = url.searchParams.get('ParentId');
			const startIndex = Math.max(0, Number(url.searchParams.get('StartIndex') ?? '0'));
			const limitParam = url.searchParams.get('Limit');
			const limit = limitParam !== null ? Number(limitParam) : 100;

			if (filters.includes('isplayed')) {
				const user = jfUsersById.get(userId);
				if (!user || user.trackingIgnored) {
					return Response.json({ TotalRecordCount: 0, StartIndex: startIndex, Items: [] });
				}
				const candidateItems = [...catalog.movies.filter((m) => !m._meta?.staleNeverWatched), ...catalog.episodes]
					.filter((item) => !parentId || item._libraryId === parentId)
					.slice(0, 14)
					.map((item, idx) => ({
						...stripInternal(item),
						UserData: {
							Played: true,
							LastPlayedDate: isoDaysAgo(idx * 4 + 2),
							PlayCount: (idx % 3) + 1
						}
					}));
				const sliced = limit === 0 ? [] : candidateItems.slice(startIndex, startIndex + limit);
				return Response.json({
					TotalRecordCount: candidateItems.length,
					StartIndex: startIndex,
					Items: sliced
				});
			}
		}

		// Series Seasons / Episodes convenience endpoints
		const showSeasonsMatch = pathname.match(/^\/Shows\/([^/]+)\/Seasons$/);
		if (showSeasonsMatch) {
			const seriesId = decodeURIComponent(showSeasonsMatch[1]);
			const items = catalog.seasons.filter((s) => s.SeriesId === seriesId).map(stripInternal);
			return Response.json({ TotalRecordCount: items.length, StartIndex: 0, Items: items });
		}

		const showEpisodesMatch = pathname.match(/^\/Shows\/([^/]+)\/Episodes$/);
		if (showEpisodesMatch) {
			const seriesId = decodeURIComponent(showEpisodesMatch[1]);
			const seasonId = url.searchParams.get('SeasonId');
			const items = catalog.episodes
				.filter((e) => e.SeriesId === seriesId && (!seasonId || e.SeasonId === seasonId))
				.map(stripInternal);
			return Response.json({ TotalRecordCount: items.length, StartIndex: 0, Items: items });
		}

		if (pathname === '/Items') {
			const idsParam = url.searchParams.get('Ids');
			if (idsParam !== null) {
				const items = idsParam
					.split(',')
					.map((id) => catalog.byId.get(id.trim()))
					.filter(Boolean)
					.map(stripInternal);
				return Response.json({ TotalRecordCount: items.length, StartIndex: 0, Items: items });
			}

			const parentId = url.searchParams.get('ParentId');
			const includeTypes = (url.searchParams.get('IncludeItemTypes') ?? '').split(',').map((t) => t.trim()).filter(Boolean);
			const sortBy = (url.searchParams.get('SortBy') ?? '').toLowerCase();
			const startIndex = Math.max(0, Number(url.searchParams.get('StartIndex') ?? '0'));
			const limitParam = url.searchParams.get('Limit');
			const limit = limitParam !== null ? Number(limitParam) : 100;

			let items = [];
			if (parentId === 'jf-lib-movies') {
				items = catalog.movies;
			} else if (parentId === 'jf-lib-shows') {
				if (includeTypes.includes('Series')) items = catalog.shows;
				else if (includeTypes.includes('Season')) items = catalog.seasons;
				else items = catalog.episodes;
			} else if (parentId && catalog.byId.has(parentId)) {
				const parent = catalog.byId.get(parentId);
				if (parent.Type === 'Series') {
					items = catalog.seasons.filter((s) => s.SeriesId === parentId);
				} else if (parent.Type === 'Season') {
					items = catalog.episodes.filter((e) => e.SeasonId === parentId);
				}
			}

			const ordered = sortBy.includes('datecreated')
				? [...items].sort((a, b) => (b.DateCreated ?? '').localeCompare(a.DateCreated ?? ''))
				: items;
			const sliced = limit === 0 ? [] : ordered.slice(startIndex, startIndex + limit).map(stripInternal);
			return Response.json({
				TotalRecordCount: ordered.length,
				StartIndex: startIndex,
				Items: sliced
			});
		}

		const ancestorsMatch = pathname.match(/^\/Items\/([^/]+)\/Ancestors$/);
		if (ancestorsMatch) {
			const item = catalog.byId.get(decodeURIComponent(ancestorsMatch[1]));
			if (!item) return Response.json([]);
			return Response.json([{ Id: item._libraryId, Name: item._libraryName, Type: 'CollectionFolder' }]);
		}

		const itemImageMatch = pathname.match(/^\/Items\/([^/]+)\/Images\/([^/]+)(?:\/\d+)?$/);
		if (itemImageMatch) {
			const [, itemId, imgType] = itemImageMatch;
			const decodedId = decodeURIComponent(itemId);
			const isBackdrop = imgType.toLowerCase() === 'backdrop';
			const maxWidth = Number(url.searchParams.get('maxWidth')) || null;
			const maxHeight = Number(url.searchParams.get('maxHeight')) || null;
			const png = generateMockPng(`jellyfin:${decodedId}`, {
				style: isBackdrop ? 'backdrop' : 'poster',
				hue: catalog.hueById.get(decodedId),
				...(maxWidth ? { width: maxWidth } : {}),
				...(maxHeight ? { height: maxHeight } : {})
			});
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		const userAvatarMatch = pathname.match(/^\/Users\/([^/]+)\/Images\/Primary$/);
		if (userAvatarMatch) {
			const userId = decodeURIComponent(userAvatarMatch[1]);
			const user = jfUsersById.get(userId);
			const png = generateMockPng(`avatar:${user?.key ?? userId}`, {
				style: 'avatar',
				hue: user?.avatarHue
			});
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		return Response.json({ error: `Unhandled mock Jellyfin path: ${pathname}` }, { status: 404 });
	}

	if (cfg.autoSimulate) {
		seedDefaultSessions();
	}

	let tick = 0;
	const simTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		tick += 1;
		let changed = false;

		for (const s of activeSessions.values()) {
			if (s.paused) continue;
			s.positionMs += 1_000;
			if (s.positionMs >= s.durationMs) {
				const pool = s.type === 'Episode' ? catalog.episodes : catalog.movies.filter((m) => !m._meta?.staleNeverWatched);
				const idx = pool.findIndex((i) => i.Id === s.itemId);
				const next = pool[(idx + 1) % pool.length];
				if (next) {
					s.itemId = next.Id;
					s.title = next.Name;
					s.durationMs = Math.round((next.RunTimeTicks ?? 5_400_000 * MS_TO_TICKS) / MS_TO_TICKS);
					s.positionMs = 0;
					changed = true;
				}
			}
		}

		// Periodically pause/resume Liam's SW transcode stream to show paused state cleanly
		if (tick % 65 === 20 || tick % 65 === 30) {
			for (const s of activeSessions.values()) {
				if (s.user.key === 'liam') {
					s.paused = tick % 65 === 20;
					changed = true;
				}
			}
		}

		if (changed || tick % 12 === 0) {
			broadcastSessions();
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
				ws.send(JSON.stringify({ MessageType: 'ForceKeepAlive', Data: 30 }));
			},
			message(ws, raw) {
				const text = typeof raw === 'string' ? raw : Buffer.from(raw).toString('utf8');
				if (text.includes('SessionsStart')) {
					ws.send(
						JSON.stringify({
							MessageType: 'Sessions',
							Data: [...activeSessions.values()].map((s) => toJellyfinSessionDto(s, catalog))
						})
					);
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
	const instance = startJellyfinMock({ autoSimulate });
	const { host, port, apiKey, serverName } = instance.config;
	console.log(`[jellyfin]    http://${host}:${port}  ("${serverName}", auto=${autoSimulate})`);
	console.log(`              API Key: "${apiKey}"  |  Control API: http://${host}:${port}/__mock/status`);

	const shutdown = () => {
		instance.stop();
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
