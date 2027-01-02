import http from 'node:http';
import type { AddressInfo } from 'node:net';

export interface MockSeerrRequest {
	id: number;
	/** 1=pending, 2=approved, 3=declined, 4=failed, 5=completed */
	status: number;
	type: 'movie' | 'tv';
	is4k: boolean;
	createdAt: string;
	updatedAt: string;
	seasons?: Array<{ seasonNumber: number }>;
	requestedBy: {
		id: number;
		displayName: string;
		email?: string;
		plexId?: number;
		plexUsername?: string;
	};
	media: {
		id: number;
		mediaType: 'movie' | 'tv';
		tmdbId: number;
		tvdbId?: number;
		/** 1=unknown, 2=pending, 3=processing, 4=partially_available, 5=available */
		status: number;
		status4k: number;
		ratingKey?: string;
		ratingKey4k?: string;
		mediaAddedAt?: string;
		updatedAt?: string;
	};
}

export interface MockSeerrMediaDetails {
	title?: string;
	name?: string;
	releaseDate?: string;
	firstAirDate?: string;
	posterPath?: string | null;
}

export interface MockSeerrIssueComment {
	id: number;
	message: string;
	createdAt: string;
	updatedAt?: string;
	user?: {
		id: number;
		displayName?: string;
		username?: string;
		email?: string;
		plexUsername?: string;
	};
}

export interface MockSeerrIssue {
	id: number;
	/** 1=video, 2=audio, 3=subtitle, 4=other */
	issueType: number;
	/** 1=open, 2=resolved */
	status: number;
	problemSeason: number;
	problemEpisode: number;
	createdAt: string;
	updatedAt: string;
	createdBy?: {
		id: number;
		displayName: string;
		email?: string;
		plexUsername?: string;
	};
	media: {
		id: number;
		mediaType: 'movie' | 'tv';
		tmdbId: number;
		tvdbId?: number;
		status: number;
		status4k?: number;
		ratingKey?: string;
		ratingKey4k?: string;
	};
	comments: MockSeerrIssueComment[];
}

export interface MockSeerrOptions {
	apiKey?: string;
	version?: string;
	requests?: MockSeerrRequest[];
	issues?: MockSeerrIssue[];
	mediaDetails?: Record<string, MockSeerrMediaDetails>;
}

export interface MockSeerrServer {
	readonly port: number;
	readonly baseUrl: string;
	readonly apiKey: string;
	getRequests(): MockSeerrRequest[];
	setRequests(next: MockSeerrRequest[]): void;
	getIssues(): MockSeerrIssue[];
	setIssues(next: MockSeerrIssue[]): void;
	getRecordedActions(): Array<{ method: string; path: string }>;
	stop(): Promise<void>;
}

function defaultSeedRequests(): {
	requests: MockSeerrRequest[];
	mediaDetails: Record<string, MockSeerrMediaDetails>;
} {
	const now = Date.now();
	const dayMs = 86_400_000;
	const iso = (ms: number) => new Date(ms).toISOString();

	return {
		requests: [
			{
				id: 1001,
				status: 1, // pending
				type: 'movie',
				is4k: true,
				createdAt: iso(now - 2 * 3_600_000),
				updatedAt: iso(now - 2 * 3_600_000),
				requestedBy: {
					id: 10,
					displayName: 'alice',
					email: 'alice@example.test',
					plexUsername: 'alice'
				},
				media: {
					id: 5001,
					mediaType: 'movie',
					tmdbId: 693134,
					status: 2,
					status4k: 2,
					updatedAt: iso(now - 2 * 3_600_000)
				}
			},
			{
				id: 1002,
				status: 1, // pending
				type: 'movie',
				is4k: false,
				createdAt: iso(now - 4 * 3_600_000),
				updatedAt: iso(now - 4 * 3_600_000),
				requestedBy: {
					id: 11,
					displayName: 'bob',
					email: 'bob@example.test',
					plexUsername: 'bob'
				},
				media: {
					id: 5002,
					mediaType: 'movie',
					tmdbId: 666277,
					status: 2,
					status4k: 1,
					updatedAt: iso(now - 4 * 3_600_000)
				}
			},
			{
				id: 1003,
				status: 1, // pending (cancelled from detail sheet in E2E)
				type: 'movie',
				is4k: false,
				createdAt: iso(now - 6 * 3_600_000),
				updatedAt: iso(now - 6 * 3_600_000),
				requestedBy: {
					id: 12,
					displayName: 'carol',
					email: 'carol@example.test',
					plexUsername: 'carol'
				},
				media: {
					id: 5003,
					mediaType: 'movie',
					tmdbId: 329865,
					status: 2,
					status4k: 1,
					updatedAt: iso(now - 6 * 3_600_000)
				}
			},
			{
				id: 1004,
				status: 4, // failed
				type: 'tv',
				is4k: false,
				createdAt: iso(now - 12 * 3_600_000),
				updatedAt: iso(now - 10 * 3_600_000),
				seasons: [{ seasonNumber: 1 }, { seasonNumber: 2 }],
				requestedBy: {
					id: 10,
					displayName: 'alice',
					email: 'alice@example.test',
					plexUsername: 'alice'
				},
				media: {
					id: 5004,
					mediaType: 'tv',
					tmdbId: 83867,
					status: 3,
					status4k: 1,
					updatedAt: iso(now - 10 * 3_600_000)
				}
			},
			{
				id: 1005,
				status: 2, // approved + media available -> normalized to COMPLETED / DONE
				type: 'movie',
				is4k: false,
				createdAt: iso(now - 90 * dayMs),
				updatedAt: iso(now - 85 * dayMs),
				requestedBy: {
					id: 11,
					displayName: 'bob',
					email: 'bob@example.test',
					plexUsername: 'bob'
				},
				media: {
					id: 5005,
					mediaType: 'movie',
					tmdbId: 149,
					status: 5, // available
					status4k: 1,
					ratingKey: '102', // Akira in mock-plex.ts
					mediaAddedAt: iso(now - 85 * dayMs),
					updatedAt: iso(now - 85 * dayMs)
				}
			}
		],
		mediaDetails: {
			'movie:693134': {
				title: 'Dune: Part Two',
				releaseDate: '2024-02-27',
				posterPath: null
			},
			'movie:666277': {
				title: 'Past Lives',
				releaseDate: '2023-06-02',
				posterPath: null
			},
			'movie:329865': {
				title: 'Arrival',
				releaseDate: '2016-11-10',
				posterPath: null
			},
			'tv:83867': {
				name: 'Andor',
				firstAirDate: '2022-09-21',
				posterPath: null
			},
			'movie:149': {
				title: 'Akira',
				releaseDate: '1988-07-16',
				posterPath: null
			}
		}
	};
}

function defaultSeedIssues(): MockSeerrIssue[] {
	const now = Date.now();
	const iso = (ms: number) => new Date(ms).toISOString();

	return [
		{
			id: 2001,
			issueType: 3, // subtitle
			status: 1, // open
			problemSeason: 0,
			problemEpisode: 0,
			createdAt: iso(now - 3 * 3_600_000),
			updatedAt: iso(now - 2 * 3_600_000),
			createdBy: {
				id: 11,
				displayName: 'bob',
				email: 'bob@example.test',
				plexUsername: 'bob'
			},
			media: {
				id: 5005,
				mediaType: 'movie',
				tmdbId: 149,
				status: 5,
				status4k: 1,
				ratingKey: '102' // Akira in mock-plex.ts
			},
			comments: [
				{
					id: 9001,
					message: 'English subtitles drift out of sync after the highway chase.',
					createdAt: iso(now - 3 * 3_600_000),
					user: { id: 11, displayName: 'bob' }
				},
				{
					id: 9002,
					message: 'Checking the SRT timing against the Blu-ray track.',
					createdAt: iso(now - 2 * 3_600_000),
					user: { id: 1, displayName: 'Admin' }
				}
			]
		},
		{
			id: 2002,
			issueType: 2, // audio
			status: 1, // open
			problemSeason: 0,
			problemEpisode: 0,
			createdAt: iso(now - 5 * 3_600_000),
			updatedAt: iso(now - 5 * 3_600_000),
			createdBy: {
				id: 10,
				displayName: 'alice',
				email: 'alice@example.test',
				plexUsername: 'alice'
			},
			media: {
				id: 5001,
				mediaType: 'movie',
				tmdbId: 693134,
				status: 2,
				status4k: 2
			},
			comments: [
				{
					id: 9003,
					message: 'Center channel dialogue sounds muffled during quiet scenes.',
					createdAt: iso(now - 5 * 3_600_000),
					user: { id: 10, displayName: 'alice' }
				}
			]
		},
		{
			id: 2003,
			issueType: 1, // video
			status: 2, // resolved
			problemSeason: 0,
			problemEpisode: 0,
			createdAt: iso(now - 48 * 3_600_000),
			updatedAt: iso(now - 24 * 3_600_000),
			createdBy: {
				id: 10,
				displayName: 'alice',
				email: 'alice@example.test',
				plexUsername: 'alice'
			},
			media: {
				id: 5003,
				mediaType: 'movie',
				tmdbId: 329865,
				status: 5,
				status4k: 1,
				ratingKey: '101' // Spirited Away in mock-plex.ts
			},
			comments: [
				{
					id: 9004,
					message: 'Video stuttered during the opening flashback.',
					createdAt: iso(now - 48 * 3_600_000),
					user: { id: 10, displayName: 'alice' }
				},
				{
					id: 9005,
					message: 'Replaced with a clean remux.',
					createdAt: iso(now - 24 * 3_600_000),
					user: { id: 1, displayName: 'Admin' }
				}
			]
		}
	];
}

export async function startMockSeerrServer(options: MockSeerrOptions = {}): Promise<MockSeerrServer> {
	const apiKey = options.apiKey ?? 'e2e-seerr-api-key-0123456789abcdef';
	const version = options.version ?? '3.3.0';
	const seeded = defaultSeedRequests();
	let requests: MockSeerrRequest[] = (options.requests ?? seeded.requests).map((r) => structuredClone(r));
	let issues: MockSeerrIssue[] = (options.issues ?? defaultSeedIssues()).map((i) => structuredClone(i));
	const mediaDetails: Record<string, MockSeerrMediaDetails> = {
		...seeded.mediaDetails,
		...(options.mediaDetails ?? {})
	};
	const recordedActions: Array<{ method: string; path: string }> = [];
	let webhookSettings = {
		enabled: false,
		embedPoster: false,
		types: 0,
		options: {
			webhookUrl: '',
			authHeader: '',
			jsonPayload: '{}',
			customHeaders: [] as Array<{ key: string; value: string }>,
			supportVariables: false
		}
	};

	const sendJson = (res: http.ServerResponse, status: number, body: unknown) => {
		const payload = JSON.stringify(body);
		res.writeHead(status, {
			'Content-Type': 'application/json',
			'Content-Length': Buffer.byteLength(payload)
		});
		res.end(payload);
	};

	const readJsonBody = (req: http.IncomingMessage): Promise<Record<string, unknown>> =>
		new Promise((resolve) => {
			const chunks: Buffer[] = [];
			req.on('data', (chunk) => chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)));
			req.on('end', () => {
				try {
					const raw = Buffer.concat(chunks).toString('utf8');
					resolve(raw ? (JSON.parse(raw) as Record<string, unknown>) : {});
				} catch {
					resolve({});
				}
			});
		});

	const server = http.createServer((req, res) => {
		const url = new URL(req.url ?? '/', 'http://127.0.0.1');
		const method = req.method ?? 'GET';
		const pathname = url.pathname;

		if (
			method === 'POST' &&
			(pathname === '/api/v1/settings/notifications/webhook' ||
				pathname === '/api/v1/settings/notifications/webhook/test')
		) {
			const providedKey = req.headers['x-api-key'];
			if (providedKey !== apiKey) {
				req.resume();
				sendJson(res, 401, { message: 'Unauthorized' });
				return;
			}
			void readJsonBody(req).then((body) => {
				recordedActions.push({ method, path: pathname });
				const opts = (body.options as Record<string, unknown> | undefined) ?? {};
				if (pathname === '/api/v1/settings/notifications/webhook') {
					const rawPayload = typeof opts.jsonPayload === 'string' ? opts.jsonPayload : '{}';
					try {
						JSON.parse(rawPayload);
					} catch {
						sendJson(res, 400, { message: 'Invalid JSON payload' });
						return;
					}
					webhookSettings = {
						enabled: Boolean(body.enabled),
						embedPoster: Boolean(body.embedPoster),
						types: typeof body.types === 'number' ? body.types : 0,
						options: {
							webhookUrl: typeof opts.webhookUrl === 'string' ? opts.webhookUrl : '',
							authHeader: typeof opts.authHeader === 'string' ? opts.authHeader : '',
							jsonPayload: rawPayload,
							customHeaders: Array.isArray(opts.customHeaders)
								? (opts.customHeaders as Array<{ key: string; value: string }>)
								: [],
							supportVariables: Boolean(opts.supportVariables)
						}
					};
					sendJson(res, 200, {
						...webhookSettings,
						options: {
							...webhookSettings.options,
							jsonPayload: Buffer.from(
								JSON.stringify(webhookSettings.options.jsonPayload),
								'utf8'
							).toString('base64')
						}
					});
					return;
				}
				const targetUrl =
					typeof opts.webhookUrl === 'string'
						? opts.webhookUrl
						: webhookSettings.options.webhookUrl;
				const targetAuth =
					typeof opts.authHeader === 'string'
						? opts.authHeader
						: webhookSettings.options.authHeader;
				if (targetUrl.startsWith('http://127.0.0.1:')) {
					void fetch(targetUrl, {
						method: 'POST',
						headers: {
							'Content-Type': 'application/json',
							...(targetAuth ? { Authorization: targetAuth } : {})
						},
						body: JSON.stringify({
							notification_type: 'TEST_NOTIFICATION',
							event: 'Test Notification',
							subject: 'Test Notification'
						})
					})
						.then((deliverRes) => {
							if (deliverRes.ok) {
								res.writeHead(204);
								res.end();
							} else {
								sendJson(res, 500, {
									message: `Failed to send webhook notification (HTTP ${deliverRes.status}).`
								});
							}
						})
						.catch((err) => {
							sendJson(res, 500, { message: String(err) });
						});
					return;
				}
				res.writeHead(204);
				res.end();
			});
			return;
		}

		// Drain any request body before replying
		req.resume();

		if (method === 'GET' && pathname === '/api/v1/status') {
			sendJson(res, 200, { version });
			return;
		}

		const providedKey = req.headers['x-api-key'];
		if (providedKey !== apiKey) {
			sendJson(res, 401, { message: 'Unauthorized' });
			return;
		}

		if (method === 'GET' && pathname === '/api/v1/settings/notifications/webhook') {
			sendJson(res, 200, webhookSettings);
			return;
		}

		if (method === 'GET' && pathname === '/api/v1/request/count') {
			const pending = requests.filter((r) => r.status === 1).length;
			const approved = requests.filter((r) => r.status === 2).length;
			const declined = requests.filter((r) => r.status === 3).length;
			const processing = requests.filter((r) => r.status === 2 && r.media.status !== 5).length;
			const available = requests.filter((r) => r.media.status === 5).length;
			sendJson(res, 200, {
				total: requests.length,
				movie: requests.filter((r) => r.type === 'movie').length,
				tv: requests.filter((r) => r.type === 'tv').length,
				pending,
				approved,
				declined,
				processing,
				available,
				completed: requests.filter((r) => r.status === 5).length
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v1/request') {
			const take = Math.max(1, Number(url.searchParams.get('take') ?? '50'));
			const skip = Math.max(0, Number(url.searchParams.get('skip') ?? '0'));
			const slice = requests.slice(skip, skip + take);
			const totalPages = Math.max(1, Math.ceil(requests.length / take));
			const currentPage = Math.floor(skip / take) + 1;
			sendJson(res, 200, {
				pageInfo: {
					pages: totalPages,
					pageSize: take,
					results: requests.length,
					page: currentPage
				},
				results: slice
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v1/issue/count') {
			sendJson(res, 200, {
				total: issues.length,
				video: issues.filter((i) => i.issueType === 1).length,
				audio: issues.filter((i) => i.issueType === 2).length,
				subtitle: issues.filter((i) => i.issueType === 3).length,
				others: issues.filter((i) => i.issueType >= 4 || i.issueType <= 0).length,
				open: issues.filter((i) => i.status !== 2).length,
				closed: issues.filter((i) => i.status === 2).length
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v1/issue') {
			const take = Math.max(1, Number(url.searchParams.get('take') ?? '50'));
			const skip = Math.max(0, Number(url.searchParams.get('skip') ?? '0'));
			const filter = url.searchParams.get('filter') ?? 'all';
			const filtered =
				filter === 'open'
					? issues.filter((i) => i.status !== 2)
					: filter === 'resolved' || filter === 'closed'
						? issues.filter((i) => i.status === 2)
						: issues;
			const slice = filtered.slice(skip, skip + take);
			const totalPages = Math.max(1, Math.ceil(filtered.length / take));
			const currentPage = Math.floor(skip / take) + 1;
			sendJson(res, 200, {
				pageInfo: {
					pages: totalPages,
					pageSize: take,
					results: filtered.length,
					page: currentPage
				},
				results: slice
			});
			return;
		}

		const issueDetailMatch = /^\/api\/v1\/issue\/(\d+)$/.exec(pathname);
		if (method === 'GET' && issueDetailMatch) {
			const issueId = Number(issueDetailMatch[1]);
			const target = issues.find((i) => i.id === issueId);
			if (!target) {
				sendJson(res, 404, { message: 'Issue not found' });
				return;
			}
			sendJson(res, 200, target);
			return;
		}

		const detailsMatch = /^\/api\/v1\/(movie|tv)\/(\d+)$/.exec(pathname);
		if (method === 'GET' && detailsMatch) {
			const key = `${detailsMatch[1]}:${detailsMatch[2]}`;
			const info = mediaDetails[key];
			if (!info) {
				sendJson(res, 404, { message: 'Not Found' });
				return;
			}
			sendJson(res, 200, info);
			return;
		}

		const actionMatch = /^\/api\/v1\/request\/(\d+)\/(approve|decline|retry)$/.exec(pathname);
		if (method === 'POST' && actionMatch) {
			const reqId = Number(actionMatch[1]);
			const action = actionMatch[2];
			const target = requests.find((r) => r.id === reqId);
			if (!target) {
				sendJson(res, 404, { message: 'Request not found' });
				return;
			}
			recordedActions.push({ method, path: pathname });
			target.updatedAt = new Date().toISOString();
			if (action === 'approve' || action === 'retry') {
				target.status = 2;
				if (target.is4k) target.media.status4k = 3;
				else target.media.status = 3;
			} else if (action === 'decline') {
				target.status = 3;
			}
			sendJson(res, 200, target);
			return;
		}

		const deleteMatch = /^\/api\/v1\/request\/(\d+)$/.exec(pathname);
		if (method === 'DELETE' && deleteMatch) {
			const reqId = Number(deleteMatch[1]);
			const idx = requests.findIndex((r) => r.id === reqId);
			if (idx < 0) {
				sendJson(res, 404, { message: 'Request not found' });
				return;
			}
			recordedActions.push({ method, path: pathname });
			requests.splice(idx, 1);
			res.writeHead(204);
			res.end();
			return;
		}

		sendJson(res, 404, { message: `Unhandled mock Seerr route: ${method} ${pathname}` });
	});

	await new Promise<void>((resolve, reject) => {
		server.once('error', reject);
		server.listen(0, '127.0.0.1', () => resolve());
	});

	const addr = server.address() as AddressInfo;
	const port = addr.port;
	const baseUrl = `http://127.0.0.1:${port}`;

	return {
		port,
		baseUrl,
		apiKey,
		getRequests: () => requests.map((r) => structuredClone(r)),
		setRequests: (next) => {
			requests = next.map((r) => structuredClone(r));
		},
		getIssues: () => issues.map((i) => structuredClone(i)),
		setIssues: (next) => {
			issues = next.map((i) => structuredClone(i));
		},
		getRecordedActions: () => [...recordedActions],
		stop: async () => {
			await new Promise<void>((resolve) => server.close(() => resolve()));
		}
	};
}
