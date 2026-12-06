import zlib from 'node:zlib';

const PORT = Number(process.env.MOCK_PLEX_PORT ?? 32400);
const HOST = process.env.MOCK_PLEX_HOST ?? '0.0.0.0';
const TOKEN = process.env.MOCK_PLEX_TOKEN ?? 'bench-plex-token';
const MACHINE_ID = process.env.MOCK_PLEX_MACHINE_ID ?? 'miru-bench-pms-001';
const SERVER_NAME = process.env.MOCK_PLEX_NAME ?? 'Miru Benchmark Plex';

// --- Deterministic ~40 KB PNG poster generator (valid 300x450 RGB PNG) ---
const CRC_TABLE = (() => {
	const table = new Uint32Array(256);
	for (let n = 0; n < 256; n++) {
		let c = n;
		for (let k = 0; k < 8; k++) {
			c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
		}
		table[n] = c >>> 0;
	}
	return table;
})();

function crc32(buf) {
	let c = 0xffffffff;
	for (let i = 0; i < buf.length; i++) {
		c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
	}
	return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
	const len = Buffer.alloc(4);
	len.writeUInt32BE(data.length, 0);
	const typeBuf = Buffer.from(type, 'ascii');
	const crcInput = Buffer.concat([typeBuf, data]);
	const crcBuf = Buffer.alloc(4);
	crcBuf.writeUInt32BE(crc32(crcInput), 0);
	return Buffer.concat([len, typeBuf, data, crcBuf]);
}

function generatePosterPng(width = 300, height = 450) {
	const stride = 1 + width * 3;
	const raw = Buffer.alloc(stride * height);
	let state = 0x12345678;
	for (let y = 0; y < height; y++) {
		const rowOffset = y * stride;
		raw[rowOffset] = 0; // filter type 0
		for (let x = 0; x < width; x++) {
			// Deterministic coarse textured pattern (~50-60 KB via 16x16 block jitter & zero-noise rows)
			if ((x & 15) === 0 && (y & 15) === 0) {
				state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
			}
			const off = rowOffset + 1 + x * 3;
			raw[off] = ((x >> 2) + (state & 0x3f)) & 0xff;
			raw[off + 1] = ((y >> 2) + ((state >> 8) & 0x3f)) & 0xff;
			raw[off + 2] = (0x40 + ((state >> 16) & 0x3f)) & 0xff;
		}
	}
	const ihdr = Buffer.alloc(13);
	ihdr.writeUInt32BE(width, 0);
	ihdr.writeUInt32BE(height, 4);
	ihdr[8] = 8; // bit depth
	ihdr[9] = 2; // RGB
	ihdr[10] = 0;
	ihdr[11] = 0;
	ihdr[12] = 0;

	const idat = zlib.deflateSync(raw, { level: 6 });
	return Buffer.concat([
		Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
		pngChunk('IHDR', ihdr),
		pngChunk('IDAT', idat),
		pngChunk('IEND', Buffer.alloc(0))
	]);
}

const POSTER_PNG = generatePosterPng(300, 450);

// --- Users & 300-title deterministic catalog matching seed-tautulli-db.mjs ---
const USERS = Array.from({ length: 10 }, (_, i) => ({
	id: 1001 + i,
	name: i === 0 ? 'alice' : `viewer_${i + 1}`,
	thumb: ''
}));

const GENRES = ['Sci-Fi', 'Drama', 'Action', 'Thriller', 'Animation', 'Comedy'];
const NOW_SEC = Math.floor(Date.now() / 1000);

function buildCatalog() {
	const movies = [];
	const shows = [];
	const seasons = [];
	const episodes = [];
	const byKey = new Map();

	for (let i = 0; i < 150; i++) {
		const rk = String(1001 + i);
		const item = {
			ratingKey: rk,
			key: `/library/metadata/${rk}`,
			guid: `plex://movie/${rk}`,
			type: 'movie',
			title: `Benchmark Movie ${i + 1}`,
			year: 1995 + (i % 30),
			originallyAvailableAt: `${1995 + (i % 30)}-05-15`,
			duration: 6_600_000 + (i % 6) * 420_000,
			contentRating: 'PG-13',
			studio: 'Benchmark Pictures',
			summary: `Synthetic benchmark movie ${i + 1} used for reproducible latency testing.`,
			thumb: `/library/metadata/${rk}/thumb/1`,
			art: `/library/metadata/${rk}/art/1`,
			librarySectionID: '1',
			librarySectionTitle: 'Movies',
			addedAt: NOW_SEC - 86_400 * (1 + (i % 180)),
			Genre: [{ id: String((i % GENRES.length) + 1), tag: GENRES[i % GENRES.length] }],
			Director: [{ id: String(100 + i), tag: `Director ${(i % 25) + 1}` }],
			Media: [
				{
					id: `m-${rk}`,
					duration: 6_600_000 + (i % 6) * 420_000,
					bitrate: 18_500,
					width: i % 2 === 0 ? 3840 : 1920,
					height: i % 2 === 0 ? 2160 : 1080,
					videoResolution: i % 2 === 0 ? '4k' : '1080',
					container: 'mkv',
					videoCodec: i % 2 === 0 ? 'hevc' : 'h264',
					audioCodec: 'eac3',
					audioChannels: 6,
					selected: true,
					Part: [
						{
							id: `p-${rk}`,
							duration: 6_600_000 + (i % 6) * 420_000,
							size: 12_000_000_000 + i * 50_000_000,
							container: 'mkv',
							selected: true,
							Stream: [
								{ id: `sv-${rk}`, streamType: 1, codec: i % 2 === 0 ? 'hevc' : 'h264', width: 1920, height: 1080, selected: true },
								{ id: `sa-${rk}`, streamType: 2, codec: 'eac3', channels: 6, language: 'English', languageCode: 'eng', selected: true }
							]
						}
					]
				}
			]
		};
		movies.push(item);
		byKey.set(rk, item);
	}

	for (let s = 0; s < 15; s++) {
		const showRk = String(2001 + s);
		const seasonRk = String(3001 + s);
		const show = {
			ratingKey: showRk,
			key: `/library/metadata/${showRk}/children`,
			guid: `plex://show/${showRk}`,
			type: 'show',
			title: `Benchmark Series ${s + 1}`,
			year: 2018 + (s % 7),
			originallyAvailableAt: `${2018 + (s % 7)}-02-01`,
			contentRating: 'TV-MA',
			studio: 'Benchmark Studios',
			summary: `Synthetic benchmark series ${s + 1}.`,
			thumb: `/library/metadata/${showRk}/thumb/1`,
			art: `/library/metadata/${showRk}/art/1`,
			librarySectionID: '2',
			librarySectionTitle: 'TV Shows',
			addedAt: NOW_SEC - 86_400 * (30 + s),
			childCount: 1,
			leafCount: 10,
			Genre: [{ id: String((s % GENRES.length) + 1), tag: GENRES[s % GENRES.length] }]
		};
		const season = {
			ratingKey: seasonRk,
			key: `/library/metadata/${seasonRk}/children`,
			type: 'season',
			title: 'Season 1',
			parentTitle: show.title,
			parentRatingKey: showRk,
			parentKey: `/library/metadata/${showRk}`,
			index: 1,
			year: show.year,
			originallyAvailableAt: show.originallyAvailableAt,
			contentRating: 'TV-MA',
			studio: show.studio,
			summary: `${show.title} Season 1.`,
			thumb: `/library/metadata/${seasonRk}/thumb/1`,
			art: show.art,
			librarySectionID: '2',
			librarySectionTitle: 'TV Shows',
			addedAt: show.addedAt,
			leafCount: 10,
			Genre: show.Genre
		};
		shows.push(show);
		seasons.push(season);
		byKey.set(showRk, show);
		byKey.set(seasonRk, season);

		for (let e = 0; e < 10; e++) {
			const epIndex = s * 10 + e;
			const epRk = String(1151 + epIndex);
			const ep = {
				ratingKey: epRk,
				key: `/library/metadata/${epRk}`,
				guid: `plex://episode/${epRk}`,
				type: 'episode',
				title: `Episode ${e + 1}`,
				parentTitle: 'Season 1',
				grandparentTitle: show.title,
				parentRatingKey: seasonRk,
				grandparentRatingKey: showRk,
				parentKey: `/library/metadata/${seasonRk}`,
				grandparentKey: `/library/metadata/${showRk}`,
				parentThumb: season.thumb,
				grandparentThumb: show.thumb,
				parentIndex: 1,
				index: e + 1,
				year: show.year,
				originallyAvailableAt: show.originallyAvailableAt,
				duration: 3_120_000,
				contentRating: 'TV-MA',
				studio: show.studio,
				summary: `Synthetic benchmark episode ${e + 1} of ${show.title}.`,
				thumb: `/library/metadata/${epRk}/thumb/1`,
				art: show.art,
				librarySectionID: '2',
				librarySectionTitle: 'TV Shows',
				addedAt: NOW_SEC - 86_400 * (1 + (epIndex % 120)),
				Genre: show.Genre,
				Media: [
					{
						id: `m-${epRk}`,
						duration: 3_120_000,
						bitrate: 11_200,
						width: 1920,
						height: 1080,
						videoResolution: '1080',
						container: 'mkv',
						videoCodec: 'hevc',
						audioCodec: 'eac3',
						audioChannels: 6,
						selected: true,
						Part: [
							{
								id: `p-${epRk}`,
								duration: 3_120_000,
								size: 4_200_000_000,
								container: 'mkv',
								selected: true,
								Stream: [
									{ id: `sv-${epRk}`, streamType: 1, codec: 'hevc', width: 1920, height: 1080, selected: true },
									{ id: `sa-${epRk}`, streamType: 2, codec: 'eac3', channels: 6, language: 'English', languageCode: 'eng', selected: true }
								]
							}
						]
					}
				]
			};
			episodes.push(ep);
			byKey.set(epRk, ep);
		}
	}

	return { movies, shows, seasons, episodes, byKey };
}

const CATALOG = buildCatalog();
const SECTIONS = [
	{ key: '1', title: 'Movies', type: 'movie', uuid: 'bench-sec-movies', count: CATALOG.movies.length },
	{ key: '2', title: 'TV Shows', type: 'show', uuid: 'bench-sec-shows', count: CATALOG.shows.length }
];

let activeSessions = [];
const wsClients = new Set();
const sseClients = new Set();
const textEncoder = new TextEncoder();
let requestCounts = { json: 0, xml: 0, artwork: 0, wsBroadcasts: 0, sseBroadcasts: 0 };

function escXml(val) {
	return String(val ?? '')
		.replace(/&/g, '&amp;')
		.replace(/</g, '&lt;')
		.replace(/>/g, '&gt;')
		.replace(/"/g, '&quot;')
		.replace(/'/g, '&apos;');
}

function xmlAttrs(obj) {
	return Object.entries(obj)
		.filter(([, v]) => v !== undefined && v !== null)
		.map(([k, v]) => `${k}="${escXml(v)}"`)
		.join(' ');
}

function sessionToJsonMetadata(s) {
	const partDecision =
		s.decision === 'direct_play'
			? 'directplay'
			: s.decision === 'direct_stream'
				? 'copy'
				: 'transcode';

	const base = {
		ratingKey: s.ratingKey,
		key: `/library/metadata/${s.ratingKey}`,
		guid: `plex://${s.type}/${s.ratingKey}`,
		sessionKey: s.sessionKey,
		type: s.type,
		title: s.title,
		parentTitle: s.parentTitle,
		grandparentTitle: s.grandparentTitle,
		parentIndex: s.parentIndex,
		index: s.index,
		year: s.year,
		duration: s.durationMs,
		viewOffset: s.viewOffsetMs,
		thumb: `/library/metadata/${s.ratingKey}/thumb/1`,
		librarySectionID: s.type === 'movie' ? '1' : '2',
		librarySectionTitle: s.type === 'movie' ? 'Movies' : 'TV Shows',
		User: { id: s.user.id, title: s.user.title, thumb: '' },
		Player: {
			machineIdentifier: s.player.machineIdentifier,
			product: s.player.product,
			platform: s.player.platform,
			device: s.player.device,
			title: s.player.title,
			address: s.player.address,
			local: s.player.local,
			state: s.state
		},
		Session: {
			id: s.sessionId,
			bandwidth: s.bandwidthKbps,
			location: s.location
		},
		Media: [
			{
				id: `media-${s.ratingKey}`,
				duration: s.durationMs,
				bitrate: s.bandwidthKbps,
				videoResolution: s.videoResolution ?? '1080',
				container: 'mkv',
				videoCodec: s.videoCodec ?? 'hevc',
				audioCodec: s.audioCodec ?? 'eac3',
				selected: true,
				Part: [
					{
						id: `part-${s.ratingKey}`,
						duration: s.durationMs,
						container: 'mkv',
						decision: partDecision,
						selected: true,
						Stream: [
							{
								id: `v-${s.ratingKey}`,
								streamType: 1,
								codec: s.videoCodec ?? 'hevc',
								decision: s.decision === 'transcode' ? 'transcode' : partDecision,
								selected: true
							},
							{
								id: `a-${s.ratingKey}`,
								streamType: 2,
								codec: s.audioCodec ?? 'eac3',
								decision: s.decision === 'direct_play' ? 'directplay' : 'copy',
								selected: true
							}
						]
					}
				]
			}
		]
	};

	if (s.decision === 'transcode') {
		base.TranscodeSession = {
			key: `/transcode/sessions/${s.sessionId}`,
			videoDecision: 'transcode',
			audioDecision: 'copy',
			container: 'mpegts',
			videoCodec: 'h264',
			audioCodec: 'aac',
			transcodeHwRequested: Boolean(s.hwTranscode),
			transcodeHwFullPipeline: Boolean(s.hwTranscode),
			transcodeHwDecoding: s.hwTranscode ? 'vaapi' : undefined,
			transcodeHwEncoding: s.hwTranscode ? 'vaapi' : undefined,
			progress: 35.0,
			speed: 2.8
		};
	}

	return base;
}

function sessionToXmlElement(s) {
	const partDecision =
		s.decision === 'direct_play'
			? 'directplay'
			: s.decision === 'direct_stream'
				? 'copy'
				: 'transcode';
	const tag = 'Video';
	const attrs = xmlAttrs({
		ratingKey: s.ratingKey,
		key: `/library/metadata/${s.ratingKey}`,
		sessionKey: s.sessionKey,
		type: s.type,
		title: s.title,
		parentTitle: s.parentTitle,
		grandparentTitle: s.grandparentTitle,
		parentIndex: s.parentIndex,
		index: s.index,
		year: s.year,
		duration: s.durationMs,
		viewOffset: s.viewOffsetMs,
		thumb: `/library/metadata/${s.ratingKey}/thumb/1`,
		librarySectionID: s.type === 'movie' ? '1' : '2',
		librarySectionTitle: s.type === 'movie' ? 'Movies' : 'TV Shows'
	});
	const videoDecision = s.decision === 'transcode' ? 'transcode' : partDecision;
	const audioDecision = s.decision === 'direct_play' ? 'directplay' : 'copy';
	const transcodeXml =
		s.decision === 'transcode'
			? `<TranscodeSession ${xmlAttrs({
					key: `/transcode/sessions/${s.sessionId}`,
					videoDecision: 'transcode',
					audioDecision: 'copy',
					container: 'mpegts',
					videoCodec: 'h264',
					audioCodec: 'aac',
					transcodeHwRequested: s.hwTranscode ? 1 : 0,
					transcodeHwFullPipeline: s.hwTranscode ? 1 : 0,
					transcodeHwDecoding: s.hwTranscode ? 'vaapi' : undefined,
					transcodeHwEncoding: s.hwTranscode ? 'vaapi' : undefined,
					progress: '35.0',
					speed: '2.8'
				})}/>`
			: '';

	return `<${tag} ${attrs}>
		<User ${xmlAttrs({ id: s.user.id, title: s.user.title, thumb: '' })}/>
		<Player ${xmlAttrs({
			machineIdentifier: s.player.machineIdentifier,
			product: s.player.product,
			platform: s.player.platform,
			device: s.player.device,
			title: s.player.title,
			address: s.player.address,
			local: s.player.local ? 1 : 0,
			state: s.state
		})}/>
		<Session ${xmlAttrs({ id: s.sessionId, bandwidth: s.bandwidthKbps, location: s.location })}/>
		<Media ${xmlAttrs({
			id: `media-${s.ratingKey}`,
			duration: s.durationMs,
			bitrate: s.bandwidthKbps,
			width: 1920,
			height: 1080,
			videoResolution: s.videoResolution ?? '1080',
			container: 'mkv',
			videoCodec: s.videoCodec ?? 'hevc',
			audioCodec: s.audioCodec ?? 'eac3',
			audioChannels: 6,
			selected: 1
		})}>
			<Part ${xmlAttrs({
				id: `part-${s.ratingKey}`,
				duration: s.durationMs,
				container: 'mkv',
				decision: partDecision,
				selected: 1
			})}>
				<Stream ${xmlAttrs({
					id: `v-${s.ratingKey}`,
					streamType: 1,
					codec: s.videoCodec ?? 'hevc',
					decision: videoDecision,
					width: 1920,
					height: 1080,
					selected: 1
				})}/>
				<Stream ${xmlAttrs({
					id: `a-${s.ratingKey}`,
					streamType: 2,
					codec: s.audioCodec ?? 'eac3',
					decision: audioDecision,
					channels: 6,
					language: 'English',
					languageCode: 'eng',
					selected: 1
				})}/>
			</Part>
		</Media>
		${transcodeXml}
	</${tag}>`;
}

function itemToXmlElement(item) {
	const tag = item.type === 'show' || item.type === 'season' ? 'Directory' : 'Video';
	const attrs = xmlAttrs({
		ratingKey: item.ratingKey,
		key: item.key,
		type: item.type,
		title: item.title,
		parentTitle: item.parentTitle,
		grandparentTitle: item.grandparentTitle,
		parentRatingKey: item.parentRatingKey,
		grandparentRatingKey: item.grandparentRatingKey,
		parentIndex: item.parentIndex,
		index: item.index,
		year: item.year,
		originallyAvailableAt: item.originallyAvailableAt,
		duration: item.duration,
		contentRating: item.contentRating,
		studio: item.studio,
		summary: item.summary,
		thumb: item.thumb,
		art: item.art,
		librarySectionID: item.librarySectionID,
		librarySectionTitle: item.librarySectionTitle,
		addedAt: item.addedAt,
		childCount: item.childCount,
		leafCount: item.leafCount
	});
	const genres = (item.Genre ?? []).map((g) => `<Genre ${xmlAttrs(g)}/>`).join('');
	const media = (item.Media ?? [])
		.map((m) => {
			const mAttrs = xmlAttrs({
				id: m.id,
				duration: m.duration,
				bitrate: m.bitrate,
				width: m.width,
				height: m.height,
				videoResolution: m.videoResolution,
				container: m.container,
				videoCodec: m.videoCodec,
				audioCodec: m.audioCodec,
				audioChannels: m.audioChannels,
				selected: 1
			});
			const parts = (m.Part ?? [])
				.map((p) => {
					const pAttrs = xmlAttrs({ id: p.id, duration: p.duration, size: p.size, container: p.container, selected: 1 });
					const streams = (p.Stream ?? []).map((st) => `<Stream ${xmlAttrs(st)}/>`).join('');
					return `<Part ${pAttrs}>${streams}</Part>`;
				})
				.join('');
			return `<Media ${mAttrs}>${parts}</Media>`;
		})
		.join('');
	return `<${tag} ${attrs}>${genres}${media}</${tag}>`;
}

function wantsJson(req) {
	const accept = req.headers.get('accept') ?? '';
	return accept.toLowerCase().includes('application/json');
}

function jsonResp(body, status = 200) {
	requestCounts.json += 1;
	return new Response(JSON.stringify(body), {
		status,
		headers: { 'Content-Type': 'application/json' }
	});
}

function xmlResp(xmlBody, status = 200) {
	requestCounts.xml += 1;
	const full = `<?xml version="1.0" encoding="UTF-8"?>\n${xmlBody}`;
	return new Response(full, {
		status,
		headers: { 'Content-Type': 'text/xml; charset=utf-8' }
	});
}

function sendSseFrame(client, eventName, payloadObj) {
	const chunk = `event: ${eventName}\ndata: ${JSON.stringify(payloadObj)}\n\n`;
	client.enqueue(textEncoder.encode(chunk));
}

function broadcastPlaying(notification) {
	const enriched = {
		guid: '',
		...notification,
		key: notification.key ?? `/library/metadata/${notification.ratingKey}`
	};
	const frame = JSON.stringify({
		NotificationContainer: {
			type: 'playing',
			size: 1,
			PlaySessionStateNotification: [enriched]
		}
	});
	requestCounts.wsBroadcasts += 1;
	for (const ws of wsClients) {
		try {
			ws.send(frame);
		} catch {
			wsClients.delete(ws);
		}
	}
	if (sseClients.size > 0) {
		requestCounts.sseBroadcasts += 1;
		for (const client of [...sseClients]) {
			try {
				sendSseFrame(client, 'playing', { PlaySessionStateNotification: enriched });
			} catch {
				sseClients.delete(client);
			}
		}
	}
}

async function handleFetch(req, serverInstance) {
		const url = new URL(req.url);
		const pathname = url.pathname;
		const method = req.method;

		// WebSocket upgrade for Plex notifications (Miru, Tautulli)
		if (pathname === '/:/websockets/notifications') {
			const reqToken = req.headers.get('x-plex-token') ?? url.searchParams.get('X-Plex-Token');
			if (reqToken !== TOKEN) {
				return new Response('Unauthorized', { status: 401 });
			}
			const upgraded = serverInstance.upgrade(req);
			if (upgraded) return undefined;
			return new Response('WebSocket upgrade failed', { status: 400 });
		}

		// Server-Sent Events stream for Plex notifications (Tracearr)
		if (pathname === '/:/eventsource/notifications') {
			const reqToken = req.headers.get('x-plex-token') ?? url.searchParams.get('X-Plex-Token');
			if (reqToken !== TOKEN) {
				return new Response('Unauthorized', { status: 401 });
			}
			let streamController = null;
			const stream = new ReadableStream({
				start(controller) {
					streamController = controller;
					sseClients.add(controller);
					// Emit an immediate ping so EventSource clients observe open + healthy stream
					sendSseFrame(controller, 'ping', {});
					req.signal?.addEventListener('abort', () => {
						sseClients.delete(controller);
						try {
							controller.close();
						} catch {
							// Already closed
						}
					});
				},
				cancel() {
					if (streamController) {
						sseClients.delete(streamController);
					}
				}
			});
			return new Response(stream, {
				status: 200,
				headers: {
					'Content-Type': 'text/event-stream; charset=utf-8',
					'Cache-Control': 'no-cache',
					Connection: 'keep-alive'
				}
			});
		}

		// Benchmark control plane
		if (pathname === '/__bench/status') {
			return Response.json({
				wsClients: wsClients.size,
				sseClients: sseClients.size,
				activeSessions: activeSessions.length,
				requestCounts,
				posterBytes: POSTER_PNG.length
			});
		}

		if (pathname === '/__bench/sessions' && method === 'POST') {
			const payload = await req.json();
			activeSessions = Array.isArray(payload.sessions) ? payload.sessions : [];
			const sentAtMs = Date.now();
			if (payload.notify) {
				broadcastPlaying(payload.notify);
			}
			return Response.json({
				ok: true,
				activeSessions: activeSessions.length,
				wsClients: wsClients.size,
				sseClients: sseClients.size,
				sentAtMs
			});
		}

		if (pathname === '/identity') {
			if (wantsJson(req)) {
				return jsonResp({
					MediaContainer: {
						size: 0,
						claimed: true,
						machineIdentifier: MACHINE_ID,
						version: '1.41.0.8994'
					}
				});
			}
			return xmlResp(
				`<MediaContainer ${xmlAttrs({ size: 0, claimed: 1, machineIdentifier: MACHINE_ID, version: '1.41.0.8994' })}/>`
			);
		}

		// Auth check for Plex API endpoints
		const reqToken = req.headers.get('x-plex-token') ?? url.searchParams.get('X-Plex-Token');
		if (reqToken !== TOKEN) {
			return Response.json({ error: 'Unauthorized mock Plex token' }, { status: 401 });
		}

		if (pathname === '/api/v2/user') {
			return jsonResp({
				id: 1001,
				uuid: 'uuid-alice-1001',
				username: 'alice',
				title: 'Alice Admin',
				email: 'alice@example.test',
				thumb: ''
			});
		}

		if (pathname === '/api/v2/friends') {
			return jsonResp(
				USERS.slice(1).map((u) => ({
					id: u.id,
					uuid: `uuid-${u.name}-${u.id}`,
					username: u.name,
					title: `Viewer ${u.id - 1000}`,
					email: `${u.name}@example.test`,
					thumb: ''
				}))
			);
		}

		if (pathname === '/api/users') {
			const usersXml = USERS.slice(1)
				.map((u) =>
					`<User ${xmlAttrs({
						id: u.id,
						uuid: `uuid-${u.name}-${u.id}`,
						username: u.name,
						title: `Viewer ${u.id - 1000}`,
						email: `${u.name}@example.test`,
						thumb: ''
					})}/>`
				)
				.join('');
			return xmlResp(`<MediaContainer friendlyName="myPlex" size="${USERS.length - 1}">${usersXml}</MediaContainer>`);
		}

		if (pathname === `/api/servers/${MACHINE_ID}/shared_servers`) {
			const sharedXml = USERS.slice(1)
				.map((u) => `<SharedServer ${xmlAttrs({ userID: u.id, allLibraries: 1, shared: 1, accessToken: TOKEN })}></SharedServer>`)
				.join('');
			return xmlResp(`<MediaContainer size="${USERS.length - 1}">${sharedXml}</MediaContainer>`);
		}

		if (pathname === '/') {
			if (wantsJson(req)) {
				return jsonResp({
					MediaContainer: {
						machineIdentifier: MACHINE_ID,
						friendlyName: SERVER_NAME,
						version: '1.41.0.8994',
						platform: 'Linux',
						claimed: true
					}
				});
			}
			return xmlResp(
				`<MediaContainer ${xmlAttrs({
					machineIdentifier: MACHINE_ID,
					friendlyName: SERVER_NAME,
					version: '1.41.0.8994',
					platform: 'Linux',
					claimed: 1
				})}/>`
			);
		}

		if (pathname === '/:/prefs') {
			if (wantsJson(req)) {
				return jsonResp({
					MediaContainer: {
						size: 1,
						Setting: [{ id: 'FriendlyName', label: 'Friendly name', value: SERVER_NAME, type: 'text' }]
					}
				});
			}
			return xmlResp(
				`<MediaContainer size="1"><Setting id="FriendlyName" label="Friendly name" value="${escXml(SERVER_NAME)}" type="text"/></MediaContainer>`
			);
		}

		if (pathname === '/status/sessions') {
			if (wantsJson(req)) {
				const metadata = activeSessions.map(sessionToJsonMetadata);
				return jsonResp({ MediaContainer: { size: metadata.length, Metadata: metadata } });
			}
			const children = activeSessions.map(sessionToXmlElement).join('');
			return xmlResp(`<MediaContainer size="${activeSessions.length}">${children}</MediaContainer>`);
		}

		if (pathname === '/accounts') {
			if (wantsJson(req)) {
				return jsonResp({ MediaContainer: { size: USERS.length, Account: USERS } });
			}
			const xmlAccounts = USERS.map((u) => `<Account ${xmlAttrs(u)}/>`).join('');
			return xmlResp(`<MediaContainer size="${USERS.length}">${xmlAccounts}</MediaContainer>`);
		}

		if (pathname === '/library/sections') {
			if (wantsJson(req)) {
				return jsonResp({ MediaContainer: { size: SECTIONS.length, Directory: SECTIONS } });
			}
			const dirs = SECTIONS.map((s) => `<Directory ${xmlAttrs(s)}/>`).join('');
			return xmlResp(`<MediaContainer size="${SECTIONS.length}">${dirs}</MediaContainer>`);
		}

		const sectionMatch = pathname.match(/^\/library\/sections\/([^/]+)\/(all|recentlyAdded|allLeaves)$/);
		if (sectionMatch) {
			const sectionKey = sectionMatch[1];
			const action = sectionMatch[2];
			const start = Number(url.searchParams.get('X-Plex-Container-Start') ?? '0');
			const sizeParam = url.searchParams.get('X-Plex-Container-Size');
			const size = sizeParam !== null ? Number(sizeParam) : 200;
			const typeCode = url.searchParams.get('type');

			let items = [];
			if (sectionKey === '1') {
				items = CATALOG.movies;
			} else if (sectionKey === '2') {
				if (action === 'allLeaves') items = CATALOG.episodes;
				else if (typeCode === '2') items = CATALOG.shows;
				else if (typeCode === '3') items = CATALOG.seasons;
				else items = CATALOG.episodes;
			} else {
				return Response.json({ error: 'Unknown section' }, { status: 404 });
			}

			const sliced = size === 0 ? [] : items.slice(start, start + size);
			if (wantsJson(req)) {
				return jsonResp({
					MediaContainer: {
						size: sliced.length,
						totalSize: items.length,
						offset: start,
						Metadata: sliced
					}
				});
			}
			const xmlItems = sliced.map(itemToXmlElement).join('');
			return xmlResp(
				`<MediaContainer size="${sliced.length}" totalSize="${items.length}" offset="${start}">${xmlItems}</MediaContainer>`
			);
		}

		const metadataMatch = pathname.match(/^\/library\/metadata\/([^/]+)$/);
		if (metadataMatch) {
			const keys = metadataMatch[1].split(',').map((k) => k.trim());
			const found = keys.map((k) => CATALOG.byKey.get(k)).filter(Boolean);
			if (found.length === 0) {
				return Response.json({ error: 'Media item not found' }, { status: 404 });
			}
			if (wantsJson(req)) {
				return jsonResp({ MediaContainer: { size: found.length, Metadata: found } });
			}
			return xmlResp(`<MediaContainer size="${found.length}">${found.map(itemToXmlElement).join('')}</MediaContainer>`);
		}

		const childrenMatch = pathname.match(/^\/library\/metadata\/([^/]+)\/children$/);
		if (childrenMatch) {
			const rk = childrenMatch[1];
			const item = CATALOG.byKey.get(rk);
			if (!item) return Response.json({ error: 'Not found' }, { status: 404 });
			const kids =
				item.type === 'show'
					? CATALOG.seasons.filter((s) => s.parentRatingKey === rk)
					: CATALOG.episodes.filter((e) => e.parentRatingKey === rk);
			if (wantsJson(req)) {
				return jsonResp({ MediaContainer: { size: kids.length, Metadata: kids } });
			}
			return xmlResp(`<MediaContainer size="${kids.length}">${kids.map(itemToXmlElement).join('')}</MediaContainer>`);
		}

		if (
			pathname === '/photo/:/transcode' ||
			/^\/library\/metadata\/[^/]+\/(thumb|art)(\/[^/]+)?$/.test(pathname)
		) {
			requestCounts.artwork += 1;
			return new Response(POSTER_PNG, {
				status: 200,
				headers: {
					'Content-Type': 'image/png',
					'Content-Length': String(POSTER_PNG.length)
				}
			});
		}

		return Response.json({ error: `Unhandled mock Plex path: ${pathname}` }, { status: 404 });
}

const server = Bun.serve({
	hostname: HOST,
	port: PORT,
	idleTimeout: 0,
	fetch: handleFetch,
	websocket: {
		open(ws) {
			wsClients.add(ws);
		},
		message() {
			// Tautulli / Miru only listen; ignore ping frames handled at protocol level
		},
		close(ws) {
			wsClients.delete(ws);
		}
	}
});

const TLS_CERT_PATH = process.env.MOCK_PLEX_TLS_CERT;
const TLS_KEY_PATH = process.env.MOCK_PLEX_TLS_KEY;
const TLS_PORT = Number(process.env.MOCK_PLEX_TLS_PORT ?? 443);
if (TLS_CERT_PATH && TLS_KEY_PATH) {
	Bun.serve({
		hostname: HOST,
		port: TLS_PORT,
		idleTimeout: 0,
		tls: {
			cert: Bun.file(TLS_CERT_PATH),
			key: Bun.file(TLS_KEY_PATH)
		},
		fetch: handleFetch
	});
	console.log(`Mock Plex TLS (plex.tv) listening on https://${HOST}:${TLS_PORT}`);
}

// Send WebSocket & SSE keepalive pings every 5s so Tautulli's 15s WS read timeout and Tracearr's SSE heartbeat stay alive
setInterval(() => {
	for (const ws of wsClients) {
		try {
			ws.ping();
		} catch {
			wsClients.delete(ws);
		}
	}
	for (const client of [...sseClients]) {
		try {
			sendSseFrame(client, 'ping', {});
		} catch {
			sseClients.delete(client);
		}
	}
}, 5_000);

console.log(`Mock Plex listening on http://${server.hostname}:${server.port} (poster=${POSTER_PNG.length}B)`);
