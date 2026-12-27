import { generateMockPng } from './lib/artwork.mjs';
import {
	MOVIES,
	MUSIC_ALBUMS,
	MUSIC_ARTISTS,
	SHOWS,
	epochSecondsDaysAgo
} from './lib/catalog.mjs';
import { MOCK_PLAYERS, MOCK_USERS, MOCK_USERS_BY_KEY } from './lib/users.mjs';

const DEFAULTS = {
	host: process.env.MOCK_PLEX_HOST ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1',
	port: Number(process.env.MOCK_PLEX_PORT ?? 32400),
	token: process.env.MOCK_PLEX_TOKEN ?? 'mock-plex-token',
	serverName: process.env.MOCK_PLEX_NAME ?? 'Home Plex',
	machineId: process.env.MOCK_PLEX_MACHINE_ID ?? 'miru-demo-plex-001',
	autoSimulate: (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false',
	version: '1.41.4.9463-mock'
};

function buildPlexCatalog() {
	const movies = [];
	const shows = [];
	const seasons = [];
	const episodes = [];
	const artists = [];
	const albums = [];
	const tracks = [];
	const byKey = new Map();
	const childrenByKey = new Map();
	const hueByKey = new Map();

	const addItem = (item, hue) => {
		byKey.set(item.ratingKey, item);
		if (hue !== undefined) hueByKey.set(item.ratingKey, hue);
	};

	for (const m of MOVIES) {
		if (!m.servers.includes('plex')) continue;
		const durationMs = m.durationMin * 60_000;
		const streams = [
			{
				id: `s-${m.plexKey}-v`,
				streamType: 1,
				codec: m.videoCodec,
				profile: m.videoProfile,
				width: m.width,
				height: m.height,
				colorRange: m.dynamicRange !== 'sdr' ? 'tv' : undefined,
				colorTrc: m.dynamicRange === 'dv' || m.dynamicRange === 'hdr10' ? 'smpte2084' : undefined,
				DOVIPresent: m.dynamicRange === 'dv' ? true : undefined,
				displayTitle: `${m.resolution.toUpperCase()} (${m.videoCodec.toUpperCase()}${m.dynamicRange !== 'sdr' ? ` ${m.dynamicRange.toUpperCase()}` : ''})`,
				selected: true
			},
			{
				id: `s-${m.plexKey}-a`,
				streamType: 2,
				codec: m.audioCodec,
				channels: m.audioChannels,
				language: 'English',
				languageCode: 'eng',
				selected: true
			},
			{
				id: `s-${m.plexKey}-s`,
				streamType: 3,
				codec: m.subtitleCodec ?? 'srt',
				language: 'English',
				languageCode: 'eng',
				displayTitle: `English (${(m.subtitleCodec ?? 'srt').toUpperCase()})`
			}
		];
		const item = {
			ratingKey: m.plexKey,
			key: `/library/metadata/${m.plexKey}`,
			guid: `plex://movie/${m.slug}`,
			Guid: [
				{ id: `tmdb://${m.tmdbId}` },
				{ id: `imdb://${m.imdbId}` }
			],
			type: 'movie',
			title: m.title,
			year: m.year,
			originallyAvailableAt: m.releaseDate,
			duration: durationMs,
			contentRating: m.rating,
			studio: m.studio,
			summary: m.summary,
			thumb: `/library/metadata/${m.plexKey}/thumb`,
			art: `/library/metadata/${m.plexKey}/art`,
			librarySectionID: '1',
			librarySectionTitle: 'Movies',
			addedAt: epochSecondsDaysAgo(m.addedDaysAgo),
			Genre: m.genres.map((tag, i) => ({ id: String(i + 1), tag })),
			Director: m.directors.map((tag, i) => ({ id: String(100 + i), tag })),
			Role: m.cast.map((tag, i) => ({ id: String(200 + i), tag })),
			Media: [
				{
					id: `m-${m.plexKey}`,
					duration: durationMs,
					bitrate: m.bitrateKbps,
					width: m.width,
					height: m.height,
					videoResolution: m.resolution,
					videoProfile: m.videoProfile,
					container: m.container,
					videoCodec: m.videoCodec,
					audioCodec: m.audioCodec,
					audioChannels: m.audioChannels,
					selected: true,
					Part: [
						{
							id: `p-${m.plexKey}`,
							duration: durationMs,
							size: m.fileSizeBytes,
							container: m.container,
							selected: true,
							Stream: streams
						}
					]
				}
			],
			_meta: m
		};
		movies.push(item);
		addItem(item, m.hue);
	}

	for (const sh of SHOWS) {
		if (!sh.servers.includes('plex')) continue;
		const showSeasons = [];
		let totalLeafCount = 0;

		for (const sn of sh.seasons) {
			const seasonEpisodes = [];
			for (const ep of sn.episodes) {
				totalLeafCount += 1;
				const durationMs = ep.durationMin * 60_000;
				const width = ep.resolution === '4k' ? 3840 : 1920;
				const height = ep.resolution === '4k' ? 2160 : 1080;
				const epItem = {
					ratingKey: ep.plexKey,
					key: `/library/metadata/${ep.plexKey}`,
					guid: `plex://episode/${sh.slug}-s${sn.seasonNumber}e${ep.ep}`,
					grandparentGuid: `tmdb://${sh.tmdbId}`,
					Guid: [{ id: `tmdb://${sh.tmdbId}-s${sn.seasonNumber}e${ep.ep}` }],
					type: 'episode',
					title: ep.title,
					parentTitle: `Season ${sn.seasonNumber}`,
					grandparentTitle: sh.title,
					parentRatingKey: sn.plexKey,
					grandparentRatingKey: sh.plexKey,
					parentIndex: sn.seasonNumber,
					index: ep.ep,
					year: sh.year,
					originallyAvailableAt: sh.firstAirDate,
					duration: durationMs,
					contentRating: sh.rating,
					studio: sh.studio,
					summary: `${sh.title} — Season ${sn.seasonNumber}, Episode ${ep.ep}: ${ep.title}.`,
					thumb: `/library/metadata/${ep.plexKey}/thumb`,
					parentThumb: `/library/metadata/${sn.plexKey}/thumb`,
					grandparentThumb: `/library/metadata/${sh.plexKey}/thumb`,
					art: `/library/metadata/${sh.plexKey}/art`,
					librarySectionID: '2',
					librarySectionTitle: 'TV Shows',
					addedAt: epochSecondsDaysAgo(ep.addedDaysAgo),
					Genre: sh.genres.map((tag, i) => ({ id: String(i + 1), tag })),
					Role: sh.cast.map((tag, i) => ({ id: String(200 + i), tag })),
					Media: [
						{
							id: `m-${ep.plexKey}`,
							duration: durationMs,
							bitrate: ep.bitrateKbps,
							width,
							height,
							videoResolution: ep.resolution,
							videoProfile: 'main 10',
							container: 'mkv',
							videoCodec: ep.videoCodec,
							audioCodec: ep.audioCodec,
							audioChannels: 6,
							selected: true,
							Part: [
								{
									id: `p-${ep.plexKey}`,
									duration: durationMs,
									size: ep.sizeBytes,
									container: 'mkv',
									selected: true,
									Stream: [
										{
											id: `s-${ep.plexKey}-v`,
											streamType: 1,
											codec: ep.videoCodec,
											width,
											height,
											colorTrc: ep.dynamicRange !== 'sdr' ? 'smpte2084' : undefined,
											DOVIPresent: ep.dynamicRange === 'dv' ? true : undefined,
											selected: true
										},
										{
											id: `s-${ep.plexKey}-a`,
											streamType: 2,
											codec: ep.audioCodec,
											channels: 6,
											language: 'English',
											languageCode: 'eng',
											selected: true
										},
										...(ep.subtitleCodec
											? [
													{
														id: `s-${ep.plexKey}-s`,
														streamType: 3,
														codec: ep.subtitleCodec,
														language: 'English',
														languageCode: 'eng',
														displayTitle: `English (${ep.subtitleCodec.toUpperCase()})`
													}
												]
											: [])
									]
								}
							]
						}
					],
					_meta: { ...ep, show: sh, seasonNumber: sn.seasonNumber }
				};
				episodes.push(epItem);
				seasonEpisodes.push(epItem);
				addItem(epItem, sh.hue);
			}

			const snItem = {
				ratingKey: sn.plexKey,
				key: `/library/metadata/${sn.plexKey}/children`,
				type: 'season',
				title: `Season ${sn.seasonNumber}`,
				parentTitle: sh.title,
				parentRatingKey: sh.plexKey,
				index: sn.seasonNumber,
				year: sh.year,
				originallyAvailableAt: sh.firstAirDate,
				contentRating: sh.rating,
				studio: sh.studio,
				summary: `${sh.title} — Season ${sn.seasonNumber}.`,
				thumb: `/library/metadata/${sn.plexKey}/thumb`,
				art: `/library/metadata/${sh.plexKey}/art`,
				librarySectionID: '2',
				librarySectionTitle: 'TV Shows',
				addedAt: epochSecondsDaysAgo(sn.episodes[0]?.addedDaysAgo ?? 60),
				leafCount: seasonEpisodes.length,
				Genre: sh.genres.map((tag, i) => ({ id: String(i + 1), tag }))
			};
			seasons.push(snItem);
			showSeasons.push(snItem);
			addItem(snItem, sh.hue);
			childrenByKey.set(sn.plexKey, seasonEpisodes);
		}

		const showItem = {
			ratingKey: sh.plexKey,
			key: `/library/metadata/${sh.plexKey}/children`,
			guid: `plex://show/${sh.slug}`,
			Guid: [
				{ id: `tmdb://${sh.tmdbId}` },
				{ id: `tvdb://${sh.tvdbId}` },
				{ id: `imdb://${sh.imdbId}` }
			],
			type: 'show',
			title: sh.title,
			year: sh.year,
			originallyAvailableAt: sh.firstAirDate,
			contentRating: sh.rating,
			studio: sh.studio,
			summary: sh.summary,
			thumb: `/library/metadata/${sh.plexKey}/thumb`,
			art: `/library/metadata/${sh.plexKey}/art`,
			librarySectionID: '2',
			librarySectionTitle: 'TV Shows',
			addedAt: epochSecondsDaysAgo(sh.seasons[0]?.episodes[0]?.addedDaysAgo ?? 90),
			childCount: showSeasons.length,
			leafCount: totalLeafCount,
			Genre: sh.genres.map((tag, i) => ({ id: String(i + 1), tag })),
			Role: sh.cast.map((tag, i) => ({ id: String(200 + i), tag }))
		};
		shows.push(showItem);
		addItem(showItem, sh.hue);
		childrenByKey.set(sh.plexKey, showSeasons);
	}

	// Plex Music library (subset of shared artists/albums with plexKey tracks for Plexamp playback)
	const artistById = new Map(MUSIC_ARTISTS.map((a) => [a.id, a]));
	const plexAlbumsByArtist = new Map();
	for (const alb of MUSIC_ALBUMS) {
		const plexTracks = alb.tracks.filter((t) => t.plexKey);
		if (plexTracks.length === 0) continue;
		const artist = artistById.get(alb.artistId);
		const artistRk = `380${artist.id.replace('art-', '')}`;
		const albumRk = `390${alb.id.replace('alb-', '')}`;

		const trackItems = [];
		plexTracks.forEach((t, idx) => {
			const durationMs = t.duration * 1000;
			const size = Math.round((t.bitRate * 1000 * t.duration) / 8);
			const trItem = {
				ratingKey: t.plexKey,
				key: `/library/metadata/${t.plexKey}`,
				guid: `mbid://recording/${t.id}`,
				Guid: [{ id: `mbid://${t.id}-0000-4000-8000-000000000001` }],
				type: 'track',
				title: t.title,
				parentTitle: alb.name,
				grandparentTitle: artist.name,
				parentRatingKey: albumRk,
				grandparentRatingKey: artistRk,
				parentIndex: 1,
				index: idx + 1,
				year: alb.year,
				duration: durationMs,
				thumb: `/library/metadata/${t.plexKey}/thumb`,
				parentThumb: `/library/metadata/${albumRk}/thumb`,
				grandparentThumb: `/library/metadata/${artistRk}/thumb`,
				art: `/library/metadata/${albumRk}/art`,
				librarySectionID: '3',
				librarySectionTitle: 'Music',
				addedAt: epochSecondsDaysAgo(alb.addedDaysAgo),
				Genre: [{ id: '1', tag: alb.genre }],
				Media: [
					{
						id: `m-${t.plexKey}`,
						duration: durationMs,
						bitrate: t.bitRate,
						container: t.suffix,
						audioCodec: t.suffix,
						audioChannels: 2,
						selected: true,
						Part: [
							{
								id: `p-${t.plexKey}`,
								duration: durationMs,
								size,
								container: t.suffix,
								selected: true,
								Stream: [
									{
										id: `s-${t.plexKey}-a`,
										streamType: 2,
										codec: t.suffix,
										channels: 2,
										selected: true
									}
								]
							}
						]
					}
				],
				_isMusic: true
			};
			tracks.push(trItem);
			trackItems.push(trItem);
			addItem(trItem, artist.hue);
		});

		const albumItem = {
			ratingKey: albumRk,
			key: `/library/metadata/${albumRk}/children`,
			guid: `mbid://${alb.mbzAlbumId}`,
			Guid: [{ id: `mbid://${alb.mbzAlbumId}` }],
			type: 'album',
			title: alb.name,
			parentTitle: artist.name,
			parentRatingKey: artistRk,
			year: alb.year,
			thumb: `/library/metadata/${albumRk}/thumb`,
			art: `/library/metadata/${albumRk}/art`,
			librarySectionID: '3',
			librarySectionTitle: 'Music',
			addedAt: epochSecondsDaysAgo(alb.addedDaysAgo),
			leafCount: trackItems.length,
			Genre: [{ id: '1', tag: alb.genre }],
			_isMusic: true
		};
		albums.push(albumItem);
		addItem(albumItem, artist.hue);
		childrenByKey.set(albumRk, trackItems);

		if (!plexAlbumsByArtist.has(artist.id)) {
			plexAlbumsByArtist.set(artist.id, { artist, artistRk, albums: [] });
		}
		plexAlbumsByArtist.get(artist.id).albums.push(albumItem);
	}

	for (const { artist, artistRk, albums: artistAlbums } of plexAlbumsByArtist.values()) {
		const artistItem = {
			ratingKey: artistRk,
			key: `/library/metadata/${artistRk}/children`,
			guid: `mbid://${artist.mbzArtistId}`,
			Guid: [{ id: `mbid://${artist.mbzArtistId}` }],
			type: 'artist',
			title: artist.name,
			thumb: `/library/metadata/${artistRk}/thumb`,
			art: `/library/metadata/${artistRk}/art`,
			librarySectionID: '3',
			librarySectionTitle: 'Music',
			addedAt: epochSecondsDaysAgo(100),
			childCount: artistAlbums.length,
			Genre: artist.genres.map((tag, i) => ({ id: String(i + 1), tag })),
			_isMusic: true
		};
		artists.push(artistItem);
		addItem(artistItem, artist.hue);
		childrenByKey.set(artistRk, artistAlbums);
	}

	return {
		movies,
		shows,
		seasons,
		episodes,
		artists,
		albums,
		tracks,
		byKey,
		childrenByKey,
		hueByKey
	};
}

function stripInternal(item) {
	if (!item) return item;
	const { _meta, _isMusic, ...clean } = item;
	return clean;
}

function toPlexSessionMetadata(s, catalog) {
	const item = catalog.byKey.get(s.ratingKey);
	const isTrack = s.type === 'track';
	const partDecision =
		s.decision === 'direct_play'
			? 'directplay'
			: s.decision === 'direct_stream'
				? 'copy'
				: 'transcode';

	const streams = isTrack
		? [
				{
					id: `a-${s.ratingKey}`,
					streamType: 2,
					codec: s.audioCodec ?? 'flac',
					channels: 2,
					decision: s.decision === 'transcode' ? 'transcode' : partDecision,
					selected: true
				}
			]
		: [
				{
					id: `v-${s.ratingKey}`,
					streamType: 1,
					codec: s.videoCodec ?? 'hevc',
					width: s.videoResolution === '4k' ? 3840 : 1920,
					height: s.videoResolution === '4k' ? 2160 : 1080,
					colorTrc: s.hdrToneMapped ? 'smpte2084' : undefined,
					DOVIPresent: s.hdrToneMapped ? true : undefined,
					decision: s.videoDecision ?? (s.decision === 'transcode' ? 'transcode' : partDecision),
					selected: true
				},
				{
					id: `a-${s.ratingKey}`,
					streamType: 2,
					codec: s.audioCodec ?? 'eac3',
					channels: s.audioChannels ?? 6,
					decision: s.audioDecision ?? (s.decision === 'direct_play' ? 'directplay' : 'copy'),
					selected: true
				},
				...(s.subtitleBurnIn
					? [
							{
								id: `s-${s.ratingKey}`,
								streamType: 3,
								codec: s.subtitleCodec ?? 'pgs',
								burn: true,
								decision: 'burn',
								selected: true
							}
						]
					: [])
			];

	const mediaEntry = isTrack
		? {
				id: `media-${s.ratingKey}`,
				duration: s.durationMs,
				bitrate: s.bandwidthKbps,
				container: s.container ?? 'flac',
				audioCodec: s.audioCodec ?? 'flac',
				audioChannels: 2,
				selected: true,
				Part: [
					{
						id: `part-${s.ratingKey}`,
						duration: s.durationMs,
						container: s.container ?? 'flac',
						decision: partDecision,
						selected: true,
						Stream: streams
					}
				]
			}
		: {
				id: `media-${s.ratingKey}`,
				duration: s.durationMs,
				bitrate: s.bandwidthKbps,
				videoResolution: s.videoResolution ?? '4k',
				container: s.container ?? 'mkv',
				videoCodec: s.videoCodec ?? 'hevc',
				audioCodec: s.audioCodec ?? 'eac3',
				audioChannels: s.audioChannels ?? 6,
				selected: true,
				Part: [
					{
						id: `part-${s.ratingKey}`,
						duration: s.durationMs,
						container: s.container ?? 'mkv',
						decision: partDecision,
						selected: true,
						Stream: streams
					}
				]
			};

	const base = {
		ratingKey: s.ratingKey,
		sessionKey: s.sessionKey,
		type: s.type,
		title: s.title,
		parentTitle: s.parentTitle,
		grandparentTitle: s.grandparentTitle,
		parentIndex: s.parentIndex,
		index: s.index,
		year: s.year,
		duration: s.durationMs,
		viewOffset: Math.round(s.viewOffsetMs),
		thumb: `/library/metadata/${s.ratingKey}/thumb`,
		parentThumb: item?.parentThumb,
		grandparentThumb: item?.grandparentThumb,
		librarySectionID: s.type === 'movie' ? '1' : s.type === 'track' ? '3' : '2',
		Guid: item?.Guid,
		grandparentGuid: item?.grandparentGuid,
		User: {
			id: s.user.id,
			title: s.user.username,
			thumb: ''
		},
		Player: {
			machineIdentifier: s.player.id,
			product: s.player.product,
			platform: s.player.platform,
			device: s.player.device,
			title: s.player.name,
			address: s.player.ip,
			local: s.player.local,
			state: s.state
		},
		Session: {
			id: s.sessionId,
			bandwidth: s.bandwidthKbps,
			location: s.player.location
		},
		Media: [mediaEntry]
	};

	if (s.decision === 'transcode' || s.decision === 'direct_stream') {
		base.TranscodeSession = isTrack
			? {
					audioDecision: s.decision === 'transcode' ? 'transcode' : 'copy',
					container: s.transcodeContainer ?? 'ogg',
					audioCodec: s.transcodeAudioCodec ?? 'opus',
					transcodeHwRequested: false,
					transcodeHwFullPipeline: false,
					progress: 100.0,
					speed: 14.0
				}
			: {
					videoDecision: s.videoDecision ?? (s.decision === 'transcode' ? 'transcode' : 'copy'),
					audioDecision: s.audioDecision ?? 'copy',
					subtitleDecision: s.subtitleBurnIn ? 'burn' : undefined,
					container: s.transcodeContainer ?? 'mpegts',
					videoCodec: s.transcodeVideoCodec ?? (s.decision === 'transcode' ? 'h264' : s.videoCodec ?? 'hevc'),
					audioCodec: s.transcodeAudioCodec ?? 'aac',
					audioChannels: s.transcodeAudioChannels ?? 2,
					width: s.transcodeResolution === '1080' ? 1920 : s.videoResolution === '4k' ? 3840 : 1920,
					height: s.transcodeResolution === '1080' ? 1080 : s.videoResolution === '4k' ? 2160 : 1080,
					transcodeHwRequested: Boolean(s.hwTranscode),
					transcodeHwFullPipeline: Boolean(s.hwTranscode),
					transcodeHwDecoding: s.hwTranscode ? 'vaapi' : undefined,
					transcodeHwEncoding: s.hwTranscode ? 'vaapi' : undefined,
					progress: 42.5,
					speed: s.hwTranscode ? 4.2 : 1.4
				};
	}

	return base;
}

export function startPlexMock(overrides = {}) {
	const cfg = { ...DEFAULTS, ...overrides };
	const catalog = buildPlexCatalog();
	const plexUsers = MOCK_USERS.filter((u) => u.plexId !== null);
	const sections = [
		{ key: '1', title: 'Movies', type: 'movie', uuid: 'plex-sec-movies', count: catalog.movies.length },
		{ key: '2', title: 'TV Shows', type: 'show', uuid: 'plex-sec-shows', count: catalog.shows.length },
		{ key: '3', title: 'Music', type: 'artist', uuid: 'plex-sec-music', count: catalog.artists.length }
	];

	const activeSessions = new Map();
	const wsClients = new Set();
	let nextSessionNum = 100;

	function broadcastPlaying(session, stateOverride = null) {
		const frame = JSON.stringify({
			NotificationContainer: {
				type: 'playing',
				size: 1,
				PlaySessionStateNotification: [
					{
						sessionKey: session.sessionKey,
						ratingKey: session.ratingKey,
						state: stateOverride ?? session.state,
						viewOffset: Math.round(session.viewOffsetMs)
					}
				]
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
		userKey = 'marcus',
		ratingKey = '101',
		playerKey = 'appleTv4k',
		decision = 'direct_play',
		hwTranscode = false,
		hdrToneMapped = false,
		subtitleBurnIn = false,
		transcodeResolution = null,
		bandwidthKbps = null,
		viewOffsetMs = 1_240_000,
		state = 'playing'
	} = {}) {
		const user = MOCK_USERS_BY_KEY.get(userKey) ?? plexUsers[0];
		const item = catalog.byKey.get(String(ratingKey));
		if (!item) return null;
		const player = MOCK_PLAYERS[playerKey] ?? MOCK_PLAYERS.appleTv4k;
		const num = ++nextSessionNum;
		const sessionKey = String(num);
		const sessionId = `plex-sess-${num}`;
		const media = item.Media?.[0];
		const durationMs = item.duration ?? 5_400_000;
		const session = {
			sessionKey,
			sessionId,
			ratingKey: item.ratingKey,
			type: item.type,
			title: item.title,
			parentTitle: item.parentTitle,
			grandparentTitle: item.grandparentTitle,
			parentIndex: item.parentIndex,
			index: item.index,
			year: item.year,
			durationMs,
			viewOffsetMs: Math.min(durationMs - 10_000, Math.max(0, viewOffsetMs)),
			state,
			user: { id: user.plexId, username: user.username, key: user.key },
			player,
			decision,
			videoDecision: decision === 'transcode' ? 'transcode' : decision === 'direct_stream' ? 'copy' : 'directplay',
			audioDecision: decision === 'direct_play' ? 'directplay' : 'copy',
			hwTranscode,
			hdrToneMapped,
			subtitleBurnIn,
			subtitleCodec: item._meta?.subtitleCodec,
			videoResolution: media?.videoResolution ?? '4k',
			transcodeResolution,
			videoCodec: media?.videoCodec ?? 'hevc',
			audioCodec: media?.audioCodec ?? 'eac3',
			audioChannels: media?.audioChannels ?? 6,
			container: media?.container ?? 'mkv',
			bandwidthKbps: bandwidthKbps ?? (decision === 'transcode' ? 8_400 : media?.bitrate ?? 18_500)
		};
		activeSessions.set(sessionId, session);
		broadcastPlaying(session);
		return session;
	}

	function seedDefaultSessions() {
		activeSessions.clear();
		// 1. 4K HDR Direct Play on Apple TV 4K (LAN)
		createSession({
			userKey: 'marcus',
			ratingKey: '101', // Dune: Part Two
			playerKey: 'appleTv4k',
			decision: 'direct_play',
			viewOffsetMs: 3_420_000,
			bandwidthKbps: 34_200
		});
		// 2. 4K -> 1080p HW Transcode (VAAPI + HDR tone mapping) on Chrome Web (WAN)
		createSession({
			userKey: 'kenji',
			ratingKey: '207', // Severance S02E01
			playerKey: 'chromeWeb',
			decision: 'transcode',
			hwTranscode: true,
			hdrToneMapped: true,
			transcodeResolution: '1080',
			viewOffsetMs: 1_180_000,
			bandwidthKbps: 8_400
		});
		// 3. Music FLAC Direct Play on Plexamp (LAN)
		createSession({
			userKey: 'maya',
			ratingKey: '308', // Tycho — A Walk
			playerKey: 'ipadPro',
			decision: 'direct_play',
			viewOffsetMs: 68_000,
			bandwidthKbps: 1_020
		});
	}

	function checkToken(req, url) {
		const tok = req.headers.get('x-plex-token') ?? url.searchParams.get('X-Plex-Token');
		return tok === cfg.token;
	}

	function resolveArtworkPng(key, styleOverride = null, width = null, height = null) {
		const item = catalog.byKey.get(key);
		const isMusic = Boolean(item?._isMusic);
		const style = styleOverride ?? (isMusic ? 'album' : 'poster');
		const hue = catalog.hueByKey.get(key);
		return generateMockPng(`plex:${key}:${item?.title ?? key}`, {
			style,
			hue,
			...(width ? { width } : {}),
			...(height ? { height } : {})
		});
	}

	function handleFetch(req, server) {
		const url = new URL(req.url);
		const { pathname } = url;

		// WebSocket upgrade for /:/websockets/notifications
		if (pathname === '/:/websockets/notifications') {
			if (!checkToken(req, url)) {
				return new Response('Unauthorized', { status: 401 });
			}
			if (server.upgrade(req, { data: { kind: 'plex' } })) {
				return undefined;
			}
			return new Response('WebSocket upgrade failed', { status: 400 });
		}

		// --- Simulator Control API ---
		if (pathname === '/__mock/status' && req.method === 'GET') {
			return Response.json({
				service: 'mock-plex',
				url: `http://${cfg.host}:${cfg.port}`,
				serverName: cfg.serverName,
				machineId: cfg.machineId,
				autoSimulate: cfg.autoSimulate,
				wsClients: wsClients.size,
				activeSessions: [...activeSessions.values()],
				catalogCounts: {
					movies: catalog.movies.length,
					shows: catalog.shows.length,
					episodes: catalog.episodes.length,
					tracks: catalog.tracks.length
				}
			});
		}

		if (pathname === '/__mock/streams/start' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const started = createSession(body);
				if (!started) return Response.json({ error: 'Unknown ratingKey' }, { status: 400 });
				return Response.json({ started, activeCount: activeSessions.size });
			});
		}

		if (pathname === '/__mock/streams/stop' && req.method === 'POST') {
			return req.json().catch(() => ({})).then((body) => {
				const target = body.sessionId ?? body.username ?? null;
				let removed = 0;
				for (const [id, s] of [...activeSessions.entries()]) {
					if (!target || id === target || s.sessionKey === target || s.user.username === target) {
						activeSessions.delete(id);
						broadcastPlaying(s, 'stopped');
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
					if (!target || s.sessionId === target || s.sessionKey === target || s.user.username === target) {
						s.state = s.state === 'paused' ? 'playing' : 'paused';
						broadcastPlaying(s);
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

		// --- Authenticated Plex API ---
		if (!checkToken(req, url)) {
			return Response.json({ error: 'Unauthorized mock Plex token' }, { status: 401 });
		}

		if (pathname === '/') {
			return Response.json({
				MediaContainer: {
					machineIdentifier: cfg.machineId,
					friendlyName: cfg.serverName,
					version: cfg.version,
					platform: 'Linux',
					claimed: true
				}
			});
		}

		if (pathname === '/status/sessions') {
			const list = [...activeSessions.values()].map((s) => toPlexSessionMetadata(s, catalog));
			return Response.json({
				MediaContainer: {
					size: list.length,
					Metadata: list
				}
			});
		}

		if (req.method === 'POST' && pathname === '/status/sessions/terminate') {
			const sessionId = url.searchParams.get('sessionId') ?? '';
			const target = activeSessions.get(sessionId);
			if (!target) {
				return new Response('Not Found', { status: 404 });
			}
			setTimeout(() => {
				if (activeSessions.delete(sessionId)) {
					broadcastPlaying(target, 'stopped');
				}
			}, 400);
			return new Response(null, { status: 200 });
		}

		if (pathname === '/status/sessions/history/all') {
			const start = Number(url.searchParams.get('X-Plex-Container-Start') ?? '0');
			const sizeParam = url.searchParams.get('X-Plex-Container-Size');
			const size = sizeParam !== null ? Number(sizeParam) : 100;
			const nowSec = Math.floor(Date.now() / 1000);
			const entries = catalog.movies.slice(0, 12).map((m, idx) => ({
				historyKey: `/status/sessions/history/all?key=${idx + 1}`,
				ratingKey: m.ratingKey,
				key: `/library/metadata/${m.ratingKey}`,
				type: 'movie',
				title: m.title,
				year: m.year,
				viewedAt: nowSec - (idx + 1) * 86_400,
				accountID: Number(plexUsers[idx % plexUsers.length].plexId),
				deviceID: MOCK_PLAYERS.appleTv4k.id,
				librarySectionID: '1'
			}));
			const sliced = size === 0 ? [] : entries.slice(start, start + size);
			return Response.json({
				MediaContainer: {
					size: sliced.length,
					totalSize: entries.length,
					offset: start,
					Metadata: sliced
				}
			});
		}

		if (pathname === '/devices') {
			return Response.json({
				MediaContainer: {
					size: Object.keys(MOCK_PLAYERS).length,
					Device: Object.values(MOCK_PLAYERS).map((p) => ({
						id: p.id,
						name: p.name,
						product: p.product,
						platform: p.platform,
						clientIdentifier: p.id
					}))
				}
			});
		}

		if (pathname === '/accounts') {
			return Response.json({
				MediaContainer: {
					size: plexUsers.length,
					Account: plexUsers.map((u) => ({
						id: Number(u.plexId),
						name: u.username,
						thumb: ''
					}))
				}
			});
		}

		if (pathname === '/library/sections') {
			return Response.json({
				MediaContainer: {
					size: sections.length,
					Directory: sections
				}
			});
		}

		const sectionAllMatch = pathname.match(/^\/library\/sections\/([^/]+)\/all$/);
		if (sectionAllMatch) {
			const sectionKey = sectionAllMatch[1];
			const start = Math.max(0, Number(url.searchParams.get('X-Plex-Container-Start') ?? '0'));
			const sizeParam = url.searchParams.get('X-Plex-Container-Size');
			const size = sizeParam !== null ? Number(sizeParam) : 200;
			const typeCode = url.searchParams.get('type');
			const sort = url.searchParams.get('sort') ?? '';

			let items = [];
			if (sectionKey === '1') {
				items = catalog.movies;
			} else if (sectionKey === '2') {
				if (typeCode === '2') items = catalog.shows;
				else if (typeCode === '3') items = catalog.seasons;
				else items = catalog.episodes;
			} else if (sectionKey === '3') {
				if (typeCode === '8') items = catalog.artists;
				else if (typeCode === '9') items = catalog.albums;
				else items = catalog.tracks;
			} else {
				return Response.json({ error: 'Unknown section' }, { status: 404 });
			}

			const ordered = sort.includes('addedAt:desc')
				? [...items].sort((a, b) => (b.addedAt ?? 0) - (a.addedAt ?? 0))
				: items;
			const sliced = size === 0 ? [] : ordered.slice(start, start + size).map(stripInternal);
			return Response.json({
				MediaContainer: {
					size: sliced.length,
					totalSize: ordered.length,
					offset: start,
					Metadata: sliced
				}
			});
		}

		const childrenMatch = pathname.match(/^\/library\/metadata\/([^/]+)\/children$/);
		if (childrenMatch) {
			const key = childrenMatch[1];
			const children = (catalog.childrenByKey.get(key) ?? []).map(stripInternal);
			return Response.json({
				MediaContainer: {
					size: children.length,
					Metadata: children
				}
			});
		}

		const artMatch = pathname.match(/^\/library\/metadata\/([^/]+)\/(thumb|art)$/);
		if (artMatch) {
			const [, key, kind] = artMatch;
			const png = resolveArtworkPng(key, kind === 'art' ? 'backdrop' : null);
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		const metadataMatch = pathname.match(/^\/library\/metadata\/([^/]+)$/);
		if (metadataMatch) {
			const item = catalog.byKey.get(metadataMatch[1]);
			if (!item) return Response.json({ error: 'Not found' }, { status: 404 });
			return Response.json({
				MediaContainer: {
					size: 1,
					Metadata: [stripInternal(item)]
				}
			});
		}

		if (pathname === '/photo/:/transcode') {
			const sourceUrl = url.searchParams.get('url') ?? '';
			const width = Number(url.searchParams.get('width')) || null;
			const height = Number(url.searchParams.get('height')) || null;
			const match = sourceUrl.match(/\/library\/metadata\/([^/]+)\/(thumb|art)/);
			const key = match?.[1] ?? '101';
			const kind = match?.[2] ?? 'thumb';
			const png = resolveArtworkPng(key, kind === 'art' ? 'backdrop' : null, width, height);
			return new Response(png, {
				status: 200,
				headers: { 'Content-Type': 'image/png', 'Content-Length': String(png.length) }
			});
		}

		return Response.json({ error: `Unhandled mock Plex path: ${pathname}` }, { status: 404 });
	}

	if (cfg.autoSimulate) {
		seedDefaultSessions();
	}

	let tick = 0;
	const simTimer = setInterval(() => {
		if (!cfg.autoSimulate) return;
		tick += 1;

		for (const s of [...activeSessions.values()]) {
			if (s.state !== 'playing') continue;
			s.viewOffsetMs += 1_000;
			if (s.viewOffsetMs >= s.durationMs) {
				// Roll over cleanly to another item in the same category
				const pool =
					s.type === 'track'
						? catalog.tracks
						: s.type === 'episode'
							? catalog.episodes
							: catalog.movies.filter((m) => !m._meta?.staleNeverWatched);
				const idx = pool.findIndex((i) => i.ratingKey === s.ratingKey);
				const next = pool[(idx + 1) % pool.length];
				if (next) {
					s.ratingKey = next.ratingKey;
					s.title = next.title;
					s.parentTitle = next.parentTitle;
					s.grandparentTitle = next.grandparentTitle;
					s.parentIndex = next.parentIndex;
					s.index = next.index;
					s.year = next.year;
					s.durationMs = next.duration ?? s.durationMs;
					s.viewOffsetMs = 0;
					broadcastPlaying(s);
				}
			} else if (tick % 10 === 0) {
				broadcastPlaying(s);
			}
		}

		// Periodically pause/resume kenji's WAN transcode briefly so state badges animate
		if (tick % 50 === 25 || tick % 50 === 33) {
			for (const s of activeSessions.values()) {
				if (s.user.key === 'kenji') {
					s.state = tick % 50 === 25 ? 'paused' : 'playing';
					broadcastPlaying(s);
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
			},
			message() {
				// Plex notification WS is server-push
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
	const instance = startPlexMock({ autoSimulate });
	const { host, port, token, serverName } = instance.config;
	console.log(`[plex]        http://${host}:${port}  ("${serverName}", auto=${autoSimulate})`);
	console.log(`              Token: "${token}"  |  Control API: http://${host}:${port}/__mock/status`);

	const shutdown = () => {
		instance.stop();
		process.exit(0);
	};
	process.on('SIGINT', shutdown);
	process.on('SIGTERM', shutdown);
}
