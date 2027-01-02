import crypto from 'node:crypto';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import { WebSocketServer, type WebSocket } from 'ws';
import { testSiloApiKey, testToken } from '../../src/testing/testCredentials';

export interface MockSiloProfile {
	id: string;
	name: string;
	hasPin?: boolean;
	isPrimary?: boolean;
	isChild?: boolean;
	avatarUrl?: string | null;
}

export interface MockSiloAccount {
	id: string;
	username: string;
	email?: string | null;
	role?: string;
	enabled?: boolean;
	passwordChangeRequired?: boolean;
	profiles: MockSiloProfile[];
}

export interface MockSiloOptions {
	apiKey?: string;
	serverName?: string;
	serverId?: string;
	serverVersion?: string;
	port?: number;
	capabilityState?: string;
	supportsCancel?: boolean;
	supportsOpenedSignal?: boolean;
	supportsSessionBinding?: boolean;
	accounts?: MockSiloAccount[];
	defaultLoginAccountId?: string;
}

export interface MockSiloServer {
	readonly port: number;
	readonly baseUrl: string;
	readonly apiKey: string;
	readonly serverName: string;
	readonly serverId: string;
	markDeviceLoginOpened(): void;
	approveDeviceLogin(options?: { accountId?: string }): void;
	denyDeviceLogin(): void;
	expireDeviceLogin(): void;
	getLogoutCount(): number;
	getCancelCount(): number;
	getVerifiedBindingPollCount(): number;
	getIssuedTempTokens(): string[];
	getIssuedDeviceCodes(): string[];
	getLastStartDeviceName(): string | null;
	waitForWsClient(timeoutMs?: number): Promise<void>;
	stop(): Promise<void>;
}

type DeviceLoginSessionStatus = 'pending' | 'approved' | 'denied' | 'canceled' | 'expired' | 'consumed';

interface DeviceLoginSession {
	deviceCode: string;
	userCode: string;
	deviceName: string;
	binding: string | null;
	expiresAtIso: string;
	opened: boolean;
	status: DeviceLoginSessionStatus;
	approvedAccountId: string;
}

function defaultAccounts(): MockSiloAccount[] {
	return [
		{
			id: 'silo-acct-family',
			username: 'family',
			email: 'family@example.test',
			role: 'user',
			enabled: true,
			passwordChangeRequired: false,
			profiles: [
				{ id: 'silo-prof-maya', name: 'Maya', hasPin: false, isPrimary: true, isChild: false, avatarUrl: null },
				{ id: 'silo-prof-leo', name: 'Leo', hasPin: false, isPrimary: false, isChild: false, avatarUrl: null },
				{ id: 'silo-prof-dad', name: 'Dad', hasPin: true, isPrimary: false, isChild: false, avatarUrl: null }
			]
		}
	];
}

function sendJson(res: http.ServerResponse, status: number, payload: unknown): void {
	const body = JSON.stringify(payload);
	res.writeHead(status, {
		'Content-Type': 'application/json; charset=utf-8',
		'Content-Length': Buffer.byteLength(body)
	});
	res.end(body);
}

function sendProblem(
	res: http.ServerResponse,
	status: number,
	code: string,
	title: string,
	detail: string
): void {
	const body = JSON.stringify({
		type: `urn:silo:problem:${code}`,
		code,
		title,
		detail
	});
	res.writeHead(status, {
		'Content-Type': 'application/problem+json; charset=utf-8',
		'Content-Length': Buffer.byteLength(body)
	});
	res.end(body);
}

function readBody(req: http.IncomingMessage): Promise<string> {
	return new Promise((resolve, reject) => {
		const chunks: Buffer[] = [];
		req.on('data', (c: Buffer) => chunks.push(c));
		req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
		req.on('error', reject);
	});
}

function extractBearerToken(req: http.IncomingMessage): string | null {
	const auth = String(req.headers.authorization ?? '').trim();
	if (!auth.toLowerCase().startsWith('bearer ')) return null;
	const token = auth.slice('bearer '.length).trim();
	return token.length > 0 ? token : null;
}

function computeExpectedBinding(bindingSecret: string): string | null {
	const trimmed = bindingSecret.trim();
	if (!trimmed) return null;
	const rawBytes = Buffer.from(trimmed, 'base64url');
	if (rawBytes.length === 0) return null;
	return crypto.createHash('sha256').update(rawBytes).digest('base64url').replace(/=+$/, '');
}

export async function startMockSiloServer(options: MockSiloOptions = {}): Promise<MockSiloServer> {
	const apiKey = options.apiKey ?? testSiloApiKey('e2e-silo-server');
	const serverName = options.serverName ?? 'Household Silo';
	const serverId = options.serverId ?? 'e2e-silo-server-001';
	const serverVersion = options.serverVersion ?? '2.4.0';
	const capabilityState = options.capabilityState ?? 'available';
	const supportsCancel = options.supportsCancel ?? true;
	const supportsOpenedSignal = options.supportsOpenedSignal ?? true;
	const supportsSessionBinding = options.supportsSessionBinding ?? true;
	const accounts = options.accounts ?? defaultAccounts();
	const defaultLoginAccountId = options.defaultLoginAccountId ?? accounts[0]?.id ?? 'silo-acct-family';
	const startedAtIso = new Date().toISOString();

	let port = 0;
	let baseUrl = '';
	let stopped = false;
	let deviceCounter = 0;
	let tempTokenCounter = 0;
	let wsTicketCounter = 0;
	let logoutCount = 0;
	let cancelCount = 0;
	let verifiedBindingPollCount = 0;
	let lastStartDeviceName: string | null = null;

	const deviceSessions = new Map<string, DeviceLoginSession>();
	const activeTempSessions = new Map<string, { accountId: string }>();
	const issuedTempTokens: string[] = [];
	const issuedDeviceCodes: string[] = [];
	const validWsTickets = new Set<string>();
	const wsClients = new Set<WebSocket>();
	const wsWaiters: Array<() => void> = [];

	const findAccount = (accountId: string): MockSiloAccount | undefined =>
		accounts.find((acct) => acct.id === accountId);

	const isAdminAuthorized = (req: http.IncomingMessage): boolean => extractBearerToken(req) === apiKey;

	const resolveTempSession = (req: http.IncomingMessage): { token: string; account: MockSiloAccount } | null => {
		const token = extractBearerToken(req);
		if (!token) return null;
		const session = activeTempSessions.get(token);
		if (!session) return null;
		const account = findAccount(session.accountId);
		if (!account) return null;
		return { token, account };
	};

	const handleHttpRequest = async (req: http.IncomingMessage, res: http.ServerResponse, preReadBody?: string) => {
		const url = new URL(req.url ?? '/', `http://127.0.0.1:${port}`);
		const pathname = url.pathname;
		const method = req.method ?? 'GET';

		// Unauthenticated Device Login endpoints
		if (method === 'GET' && pathname === '/api/v2/auth/device/capability') {
			sendJson(res, 200, {
				state: capabilityState,
				cancel: supportsCancel,
				opened_signal: supportsOpenedSignal,
				session_binding: supportsSessionBinding
			});
			return;
		}

		if (method === 'POST' && pathname === '/api/v2/auth/device/start') {
			const raw = preReadBody ?? (await readBody(req));
			let parsed: {
				device_name?: unknown;
				device_platform?: unknown;
				client_purpose?: unknown;
				temporary?: unknown;
				binding?: unknown;
			};
			try {
				parsed = JSON.parse(raw) as typeof parsed;
			} catch {
				sendProblem(res, 400, 'invalid_json', 'Bad Request', 'Request body must be valid JSON');
				return;
			}

			if (parsed.client_purpose !== 'device_login') {
				sendProblem(
					res,
					422,
					'validation_failed',
					'Unprocessable Entity',
					"client_purpose must equal 'device_login'"
				);
				return;
			}
			if (parsed.temporary !== false) {
				sendProblem(res, 422, 'validation_failed', 'Unprocessable Entity', 'temporary must equal false');
				return;
			}
			const deviceName = typeof parsed.device_name === 'string' ? parsed.device_name.trim() : '';
			if (!deviceName) {
				sendProblem(res, 422, 'validation_failed', 'Unprocessable Entity', 'device_name is required');
				return;
			}
			const binding =
				typeof parsed.binding === 'string' && parsed.binding.trim().length > 0
					? parsed.binding.trim()
					: null;
			if (supportsSessionBinding && binding === null) {
				sendProblem(res, 422, 'validation_failed', 'Unprocessable Entity', 'binding is required');
				return;
			}

			deviceCounter += 1;
			const deviceCode = testToken('silo-dc', { byteLength: 24 });
			const userCode = deviceCounter === 1 ? '48217730' : String(48217729 + deviceCounter);
			const expiresAtIso = new Date(Date.now() + 180_000).toISOString();

			lastStartDeviceName = deviceName;
			issuedDeviceCodes.push(deviceCode);
			deviceSessions.set(deviceCode, {
				deviceCode,
				userCode,
				deviceName,
				binding,
				expiresAtIso,
				opened: false,
				status: 'pending',
				approvedAccountId: defaultLoginAccountId
			});

			sendJson(res, 201, {
				device_code: deviceCode,
				user_code: userCode,
				verification_uri: `${baseUrl}/activate`,
				verification_uri_complete: `${baseUrl}/activate?code=${userCode}`,
				expires_at: expiresAtIso,
				interval: 2
			});
			return;
		}

		if (method === 'POST' && pathname === '/api/v2/auth/device/poll') {
			const raw = preReadBody ?? (await readBody(req));
			let parsed: { device_code?: unknown; binding_secret?: unknown };
			try {
				parsed = JSON.parse(raw) as typeof parsed;
			} catch {
				sendProblem(res, 400, 'invalid_json', 'Bad Request', 'Request body must be valid JSON');
				return;
			}
			const deviceCode = typeof parsed.device_code === 'string' ? parsed.device_code.trim() : '';
			const session = deviceSessions.get(deviceCode);
			if (!session) {
				sendProblem(res, 404, 'not_found', 'Not Found', 'Unknown device login session');
				return;
			}

			if (session.binding !== null) {
				const bindingSecret = typeof parsed.binding_secret === 'string' ? parsed.binding_secret : '';
				const computed = computeExpectedBinding(bindingSecret);
				if (computed === null || computed !== session.binding) {
					sendProblem(
						res,
						403,
						'device_binding_mismatch',
						'Forbidden',
						'Device login binding_secret did not match the session binding'
					);
					return;
				}
				verifiedBindingPollCount += 1;
			}

			if (session.status === 'pending') {
				sendJson(res, 200, {
					status: 'pending',
					opened: session.opened,
					poll_after: 2,
					expires_at: session.expiresAtIso
				});
				return;
			}

			if (session.status === 'approved') {
				const account = findAccount(session.approvedAccountId) ?? accounts[0];
				tempTokenCounter += 1;
				const accessToken = testToken(`silo-tmp-${tempTokenCounter}`, { byteLength: 24 });
				issuedTempTokens.push(accessToken);
				activeTempSessions.set(accessToken, { accountId: account.id });
				session.status = 'consumed';
				sendJson(res, 200, {
					status: 'approved',
					tokens: {
						access_token: accessToken,
						user: {
							id: account.id,
							username: account.username,
							email: account.email ?? null,
							role: account.role ?? 'user',
							password_change_required: Boolean(account.passwordChangeRequired)
						}
					}
				});
				return;
			}

			sendJson(res, 200, { status: session.status });
			return;
		}

		if (method === 'POST' && pathname === '/api/v2/auth/device/cancel') {
			const raw = preReadBody ?? (await readBody(req));
			let parsed: { device_code?: unknown };
			try {
				parsed = JSON.parse(raw) as typeof parsed;
			} catch {
				parsed = {};
			}
			const deviceCode = typeof parsed.device_code === 'string' ? parsed.device_code.trim() : '';
			const session = deviceSessions.get(deviceCode);
			if (session && session.status === 'pending') {
				session.status = 'canceled';
				cancelCount += 1;
			}
			res.writeHead(204);
			res.end();
			return;
		}

		// Ephemeral device-login user session endpoints
		if (method === 'GET' && pathname === '/api/v2/account/me') {
			const temp = resolveTempSession(req);
			if (!temp) {
				sendProblem(res, 401, 'unauthorized', 'Unauthorized', 'Invalid or expired Silo session token');
				return;
			}
			sendJson(res, 200, {
				id: temp.account.id,
				username: temp.account.username,
				email: temp.account.email ?? null,
				role: temp.account.role ?? 'user',
				password_change_required: Boolean(temp.account.passwordChangeRequired)
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/profiles') {
			const temp = resolveTempSession(req);
			if (!temp) {
				sendProblem(res, 401, 'unauthorized', 'Unauthorized', 'Invalid or expired Silo session token');
				return;
			}
			sendJson(res, 200, {
				items: temp.account.profiles.map((p) => ({
					id: p.id,
					name: p.name,
					has_pin: Boolean(p.hasPin),
					is_primary: Boolean(p.isPrimary),
					is_child: Boolean(p.isChild),
					avatar_url: p.avatarUrl ?? null
				}))
			});
			return;
		}

		if (method === 'POST' && pathname === '/api/v2/auth/logout') {
			const temp = resolveTempSession(req);
			if (!temp) {
				sendProblem(res, 401, 'unauthorized', 'Unauthorized', 'Invalid or expired Silo session token');
				return;
			}
			activeTempSessions.delete(temp.token);
			logoutCount += 1;
			res.writeHead(204);
			res.end();
			return;
		}

		// Admin / adapter endpoints (validated with Authorization: Bearer <apiKey>)
		if (!isAdminAuthorized(req)) {
			sendProblem(res, 401, 'unauthorized', 'Unauthorized', 'Invalid Silo API key');
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/server/status') {
			sendJson(res, 200, { started_at: startedAtIso });
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/system/identity') {
			sendJson(res, 200, { server_id: serverId });
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/system/info') {
			sendJson(res, 200, { server_version: serverVersion, api_major: 2 });
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/theme/branding') {
			sendJson(res, 200, { server_name: serverName });
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/sessions') {
			sendJson(res, 200, {
				items: [],
				page: { has_more: false, next_cursor: null }
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/libraries') {
			sendJson(res, 200, {
				items: [{ id: 'silo-lib-movies', name: 'Silo Movies', type: 'movies', enabled: true }],
				page: { has_more: false, next_cursor: null }
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/catalog/items') {
			sendJson(res, 200, {
				items: [],
				page: { has_more: false, next_cursor: null }
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/users') {
			sendJson(res, 200, {
				items: accounts.map((acct) => ({
					id: acct.id,
					username: acct.username,
					email: acct.email ?? null,
					role: acct.role ?? 'user',
					enabled: acct.enabled ?? true,
					library_ids: ['silo-lib-movies']
				})),
				page: { has_more: false, next_cursor: null }
			});
			return;
		}

		const userProfilesMatch = pathname.match(/^\/api\/v2\/admin\/users\/([^/]+)\/profiles$/);
		if (method === 'GET' && userProfilesMatch) {
			if (url.searchParams.has('limit')) {
				sendProblem(res, 422, 'validation_failed', 'Unprocessable Entity', 'Unknown query parameter: limit');
				return;
			}
			const accountId = decodeURIComponent(userProfilesMatch[1]);
			const account = findAccount(accountId);
			if (!account) {
				sendProblem(res, 404, 'not_found', 'Not Found', `Unknown Silo user ${accountId}`);
				return;
			}
			sendJson(res, 200, {
				items: account.profiles.map((p) => ({
					id: p.id,
					name: p.name,
					has_pin: Boolean(p.hasPin),
					is_primary: Boolean(p.isPrimary),
					avatar_url: p.avatarUrl ?? null
				})),
				page: { has_more: false, next_cursor: null }
			});
			return;
		}

		if (method === 'POST' && pathname === '/api/v2/events/ws-ticket') {
			wsTicketCounter += 1;
			const ticket = testToken(`silo-ws-${wsTicketCounter}`, { byteLength: 16 });
			validWsTickets.add(ticket);
			sendJson(res, 200, {
				ticket,
				expires_in: 60,
				max_connection_seconds: 14_400,
				protocol: 'silo.events.v2'
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/requests/counts') {
			sendJson(res, 200, {
				requests_enabled: false,
				needs_approval: 0,
				in_progress: 0,
				failed: 0,
				done: 0
			});
			return;
		}

		if (method === 'GET' && pathname === '/api/v2/admin/issues/counts') {
			sendJson(res, 200, {
				enabled: false,
				open: 0,
				resolved: 0,
				dismissed: 0
			});
			return;
		}

		sendProblem(res, 404, 'not_found', 'Not Found', `Unhandled mock Silo path: ${method} ${pathname}`);
	};

	const server = http.createServer((req, res) => {
		void handleHttpRequest(req, res);
	});

	const wss = new WebSocketServer({
		noServer: true,
		handleProtocols: (protocols) => (protocols.has('silo.events.v2') ? 'silo.events.v2' : false)
	});

	server.on('upgrade', (req, socket, head) => {
		const upgradeHeader = String(req.headers.upgrade ?? '').toLowerCase();
		if (upgradeHeader !== 'websocket') {
			const contentLength = Number(req.headers['content-length'] ?? '0');
			const readUpgradeBody = async (): Promise<string> => {
				let buf: Buffer = Buffer.from(head);
				if (contentLength > 0 && buf.length < contentLength) {
					buf = await new Promise<Buffer>((resolve) => {
						const chunks: Buffer[] = [buf];
						let received = buf.length;
						const finish = () => {
							socket.off('data', onData);
							resolve(Buffer.concat(chunks).subarray(0, contentLength));
						};
						const onData = (chunk: Buffer) => {
							chunks.push(chunk);
							received += chunk.length;
							if (received >= contentLength) finish();
						};
						socket.on('data', onData);
						socket.once('end', finish);
					});
				}
				return buf.toString('utf8');
			};
			void readUpgradeBody().then((bodyText) => {
				const res = new http.ServerResponse(req);
				res.assignSocket(socket as unknown as import('node:net').Socket);
				res.setHeader('Connection', 'close');
				res.on('finish', () => {
					res.detachSocket(socket as unknown as import('node:net').Socket);
					socket.end();
				});
				return handleHttpRequest(req, res, bodyText);
			});
			return;
		}

		const url = new URL(req.url ?? '/', `http://127.0.0.1:${port}`);
		if (url.pathname !== '/api/v2/events/ws') {
			socket.write('HTTP/1.1 404 Not Found\r\n\r\n');
			socket.destroy();
			return;
		}

		const rawProtocolHeader = req.headers['sec-websocket-protocol'];
		const protocols = (Array.isArray(rawProtocolHeader) ? rawProtocolHeader.join(',') : (rawProtocolHeader ?? ''))
			.split(',')
			.map((p) => p.trim())
			.filter(Boolean);
		const ticketProto = protocols.find((p) => p.startsWith('silo.ticket.'));
		const ticket = ticketProto ? ticketProto.slice('silo.ticket.'.length) : '';
		if (!ticket || !validWsTickets.delete(ticket)) {
			socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
			socket.destroy();
			return;
		}

		wss.handleUpgrade(req, socket, head, (ws) => {
			wsClients.add(ws);
			ws.on('message', (data) => {
				try {
					const msg = JSON.parse(data.toString('utf8')) as { type?: string; channels?: string[] };
					if (msg.type === 'subscribe') {
						ws.send(JSON.stringify({ type: 'subscribed', channels: msg.channels ?? ['sessions', 'catalog'] }));
					}
				} catch {
					// Ignore non-JSON frames
				}
			});
			ws.on('close', () => {
				wsClients.delete(ws);
			});
			ws.send(JSON.stringify({ type: 'hello', required_action: 'subscribe' }));
			while (wsWaiters.length > 0) {
				wsWaiters.shift()?.();
			}
		});
	});

	await new Promise<void>((resolve, reject) => {
		server.once('error', reject);
		server.listen(options.port ?? 0, '127.0.0.1', () => {
			const addr = server.address() as AddressInfo;
			port = addr.port;
			baseUrl = `http://127.0.0.1:${port}`;
			resolve();
		});
	});

	return {
		get port() {
			return port;
		},
		get baseUrl() {
			return baseUrl;
		},
		apiKey,
		serverName,
		serverId,
		markDeviceLoginOpened() {
			for (const session of deviceSessions.values()) {
				if (session.status === 'pending') {
					session.opened = true;
				}
			}
		},
		approveDeviceLogin(opts = {}) {
			for (const session of deviceSessions.values()) {
				if (session.status === 'pending') {
					session.status = 'approved';
					if (opts.accountId) {
						session.approvedAccountId = opts.accountId;
					}
				}
			}
		},
		denyDeviceLogin() {
			for (const session of deviceSessions.values()) {
				if (session.status === 'pending') {
					session.status = 'denied';
				}
			}
		},
		expireDeviceLogin() {
			for (const session of deviceSessions.values()) {
				if (session.status === 'pending') {
					session.status = 'expired';
				}
			}
		},
		getLogoutCount() {
			return logoutCount;
		},
		getCancelCount() {
			return cancelCount;
		},
		getVerifiedBindingPollCount() {
			return verifiedBindingPollCount;
		},
		getIssuedTempTokens() {
			return [...issuedTempTokens];
		},
		getIssuedDeviceCodes() {
			return [...issuedDeviceCodes];
		},
		getLastStartDeviceName() {
			return lastStartDeviceName;
		},
		waitForWsClient(timeoutMs = 15_000): Promise<void> {
			if (wsClients.size > 0) return Promise.resolve();
			return new Promise<void>((resolve, reject) => {
				const timer = setTimeout(() => {
					reject(new Error(`Timed out after ${timeoutMs}ms waiting for Silo WebSocket client`));
				}, timeoutMs);
				wsWaiters.push(() => {
					clearTimeout(timer);
					resolve();
				});
			});
		},
		async stop() {
			if (stopped) return;
			stopped = true;
			for (const client of wsClients) {
				client.terminate();
			}
			wsClients.clear();
			await new Promise<void>((resolve) => wss.close(() => resolve()));
			server.closeAllConnections();
			await new Promise<void>((resolve) => server.close(() => resolve()));
		}
	};
}
