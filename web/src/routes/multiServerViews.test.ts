import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto, UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import AdminPage from './admin/+page.svelte';
import HistoryPage from './history/+page.svelte';
import UsersPage from './users/+page.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	replaceState: vi.fn()
}));

const ADMIN_SERVERS: AdminServerStatusDto[] = [
	{
		id: 'srv-plex',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		credentialSource: 'ENV_OVERRIDE',
		machineId: 'plex-mid',
		baseUrl: 'http://plex.local:32400',
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		canDisconnect: false,
		canRemove: false
	},
	{
		id: 'srv-jf',
		name: 'Studio Jellyfin',
		serverType: 'jellyfin',
		configured: true,
		credentialSource: 'ENV_OVERRIDE',
		machineId: 'jf-mid',
		baseUrl: 'http://jellyfin.local:8096',
		reachable: true,
		websocketEnabled: true,
		websocketState: 'RECONNECTING',
		canDisconnect: false,
		canRemove: false
	}
];

const MULTI_USERS: UserSummaryDto[] = [
	{
		id: 'u-plex-alice',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		externalUserId: '10',
		username: 'alice',
		displayName: 'Alice',
		hasCustomDisplayName: false,
		isAdmin: false,
		isStreaming: false,
		activeStreamCount: 0,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 4,
		totalWatchDurationSec: 240
	},
	{
		id: 'u-jf-alice',
		serverId: 'srv-jf',
		serverName: 'Studio Jellyfin',
		serverType: 'jellyfin',
		externalUserId: 'jf-10',
		username: 'alice',
		displayName: 'Alice',
		hasCustomDisplayName: false,
		isAdmin: true,
		isStreaming: false,
		activeStreamCount: 0,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 2,
		totalWatchDurationSec: 120
	}
];

function mockAdminApi(linkedMediaUserIds: string[], users: UserSummaryDto[] = MULTI_USERS) {
	vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
		if (url === '/api/v1/admin/accounts') {
			return {
				data: {
					accounts: [
						{
							id: 'acc-2',
							username: 'alice-viewer',
							email: null,
							role: 'USER',
							roleMode: 'MANUAL',
							disabled: false,
							authProvider: 'LOCAL',
							linkedMediaUserIds,
							mediaUserLinkMode: 'MANUAL',
							emailVerified: null,
							createdAtMs: 1_700_000_000_000,
							updatedAtMs: 1_700_000_000_000
						}
					],
					emailLinkingEnabled: false
				},
				response: new Response(null, { status: 200 })
			};
		}
		if (url === '/api/v1/admin/api-keys') return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
		if (url === '/api/v1/users') return { data: { users }, response: new Response(null, { status: 200 }) };
		if (url === '/healthz') {
			return { data: { status: 'ok', service: 'miru', version: '1.2.3-test' }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/readyz') {
			return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/servers') return { data: { servers: ADMIN_SERVERS }, response: new Response(null, { status: 200 }) };
		if (url === '/api/v1/admin/plex/status') {
			return {
				data: { configured: true, credentialSource: 'ENV_OVERRIDE', encryptionKeyConfigured: true, reachable: true },
				response: new Response(null, { status: 200 })
			};
		}
		if (url === '/api/v1/admin/jellyfin/status') {
			return {
				data: { configured: true, credentialSource: 'ENV_OVERRIDE', encryptionKeyConfigured: true, reachable: true },
				response: new Response(null, { status: 200 })
			};
		}
		if (url === '/api/v1/admin/guardrails') return { data: { rules: [] }, response: new Response(null, { status: 200 }) };
		if (url === '/api/v1/admin/guardrails/audit') {
			return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/webhooks') {
			return { data: { targets: [], encryptionKeyConfigured: true }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/webhooks/deliveries') {
			return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
		}
		return { data: {}, response: new Response(null, { status: 200 }) };
	}) as never);
}

describe('Multi-server Admin & Users views', () => {
	beforeEach(() => {
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.servers = ADMIN_SERVERS.map((s) => ({
			id: s.id!,
			name: s.name,
			serverType: s.serverType,
			configured: s.configured,
			reachable: s.reachable,
			websocketEnabled: s.websocketEnabled,
			websocketState: s.websocketState
		}));
		serversStore.loaded = true;
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	it('renders per-server readiness cards in Admin and unambiguous server badges in Users Manage Account sheet', async () => {
		mockAdminApi(['u-jf-alice']);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Home Plex')).toBeTruthy();
			expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
			expect(screen.getByText('WS connected')).toBeTruthy();
			expect(screen.getByText('WS reconnecting')).toBeTruthy();
		});
		expect(document.querySelector('[data-server-glyph="plex"]')).toBeTruthy();
		expect(document.querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();

		cleanup();
		mockAdminApi(['u-jf-alice']);
		render(UsersPage);
		await waitFor(() => expect(screen.getByTestId('account-only-card')).toBeTruthy());
		await fireEvent.click(within(screen.getByTestId('account-only-card')).getByRole('button', { name: /Manage/ }));
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Manage Account · alice-viewer' })).toBeTruthy();
		});
		const manageTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(manageTabs).getByRole('tab', { name: /Media Links/i }));
		expect(screen.getAllByText('PLEX · Home Plex').length).toBeGreaterThanOrEqual(1);
		expect(screen.getAllByText('JELLYFIN · Studio Jellyfin').length).toBeGreaterThanOrEqual(1);
	});

	it('links an account to one user per server inside ManageAccountSheet, replacing the earlier pick and flagging links made before the rule', async () => {
		const bob: UserSummaryDto = { ...MULTI_USERS[0], id: 'u-plex-bob', externalUserId: '11', username: 'bob', displayName: 'Bob' };
		mockAdminApi(['u-plex-alice', 'u-plex-bob'], [...MULTI_USERS, bob]);
		const put = vi.spyOn(api, 'PUT').mockResolvedValue({ data: { id: 'acc-2', username: 'alice-viewer', linkedMediaUserIds: ['u-plex-bob', 'u-jf-alice'] }, response: new Response(null, { status: 200 }) } as never);

		render(UsersPage);
		await waitFor(() => expect(screen.getByTestId('account-only-card')).toBeTruthy());
		await fireEvent.click(within(screen.getByTestId('account-only-card')).getByRole('button', { name: /Manage/ }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · alice-viewer' })).toBeTruthy());

		const card = (externalId: string) =>
			screen
				.getAllByRole('button')
				.find((b) => b.hasAttribute('aria-pressed') && b.textContent?.includes(`#${externalId}`)) as HTMLButtonElement;
		const save = () => screen.getByRole('button', { name: 'Save Account Changes' }) as HTMLButtonElement;

		// Linked to two Plex users from before the rule: auto-opens Media Links tab, flagged, and saving is blocked until one is dropped
		expect(screen.getByRole('alert').textContent).toContain('Alice and Bob');
		expect(save().disabled).toBe(true);
		await fireEvent.click(card('11'));
		await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
		expect(save().disabled).toBe(false);

		// Picking another Plex user replaces Alice; a user on Jellyfin is added alongside
		await fireEvent.click(card('11'));
		expect(card('10').getAttribute('aria-pressed')).toBe('false');
		expect(card('11').getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(card('jf-10'));
		expect(card('11').getAttribute('aria-pressed')).toBe('true');
		expect(card('jf-10').getAttribute('aria-pressed')).toBe('true');

		await fireEvent.click(save());
		await waitFor(() => expect(put).toHaveBeenCalledTimes(1));
		expect(put).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-users', {
			params: { path: { id: 'acc-2' } },
			body: { linkedMediaUserIds: ['u-plex-bob', 'u-jf-alice'] }
		});
	});

	it('filters Users directory by server via ServerFilterBar', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_url: string, opts?: { params?: { query?: { serverId?: string } } }) => {
			const sid = opts?.params?.query?.serverId;
			const filtered = sid ? MULTI_USERS.filter((u) => u.serverId === sid) : MULTI_USERS;
			return { data: { users: filtered }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await waitFor(() => {
			expect(screen.getByText('PLEX · Home Plex')).toBeTruthy();
			expect(screen.getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/users', {
				params: { query: { serverId: 'srv-jf' } },
				signal: expect.any(AbortSignal)
			});
			expect(screen.queryByText('PLEX · Home Plex')).toBeNull();
			expect(screen.getByText('JELLYFIN · Studio Jellyfin')).toBeTruthy();
		});
	});

	it('renders unified Miru user card with all linked ServerBadges including Disconnected and requests unmerged users in Admin', async () => {
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISABLED'
			}
		];

		const mergedElena: UserSummaryDto = {
			id: 'acc-elena',
			accountId: 'acc-elena',
			serverId: 'srv-plex',
			serverName: 'Home Plex',
			serverType: 'plex',
			externalUserId: '10',
			username: 'elena',
			displayName: 'Elena',
			hasCustomDisplayName: false,
			isAdmin: false,
			isStreaming: true,
			activeStreamCount: 1,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 12,
			totalWatchDurationSec: 3_600,
			linkedProfiles: [
				{
					userId: 'u-plex-elena',
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					externalUserId: '10',
					username: 'elena',
					displayName: 'Elena',
					isAdmin: false,
					lastSeenAtMs: 1_700_000_000_000
				},
				{
					userId: 'u-jf-elena',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					externalUserId: 'jf-10',
					username: 'elena_jf',
					displayName: 'Elena',
					isAdmin: false,
					lastSeenAtMs: 1_700_000_000_000
				}
			]
		};

		vi.spyOn(api, 'GET').mockImplementation((async () => ({
			data: { users: [mergedElena] },
			response: new Response(null, { status: 200 })
		})) as never);

		render(UsersPage);
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Elena' })).toBeTruthy();
			expect(screen.getByText('PLEX · Home Plex')).toBeTruthy();
			expect(screen.getByText('JELLYFIN · Studio Jellyfin · Disconnected')).toBeTruthy();
			expect(screen.getByText('Live · 1')).toBeTruthy();
		});
		expect(screen.getByRole('link', { name: /Elena/ }).getAttribute('href')).toBe('/users/acc-elena');

		cleanup();
		mockAdminApi(['u-plex-alice']);
		const usersGetSpy = vi.spyOn(api, 'GET');
		render(UsersPage);
		await waitFor(() => {
			expect(usersGetSpy).toHaveBeenCalledWith('/api/v1/users', {
				params: { query: { merged: false } },
				signal: expect.any(AbortSignal)
			});
		});

		cleanup();
		vi.restoreAllMocks();
		const historyGetSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						totalPlays: 0,
						totalWatchDurationSec: 0,
						activeUsers: 0,
						playsPerDay: [],
						topMovies: [],
						topShows: [],
						decisionBreakdown: {
							directPlay: 0,
							directStream: 0,
							transcode: 0,
							hwTranscode: 0,
							total: 0,
							directPlayPercent: 0,
							directStreamPercent: 0,
							transcodePercent: 0,
							hwTranscodePercent: 0
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						totalPlays: 0,
						totalWatchDurationSec: 0,
						transcodeOrRemuxPlays: 0,
						players: [],
						platforms: [],
						videoCodecs: [],
						audioCodecs: [],
						transcodeReasons: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/heatmap') {
				return {
					data: {
						range: '7d',
						fromMs: 1_700_000_000_000,
						totalPlays: 0,
						totalWatchDurationSec: 0,
						maxCellPlays: 0,
						maxCellWatchDurationSec: 0,
						peakDayName: null,
						peakHour: null,
						cells: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [mergedElena] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);
		render(HistoryPage);
		const userSelect = (await screen.findByLabelText('Filter by user')) as HTMLSelectElement;
		await waitFor(() => {
			expect(Array.from(userSelect.options).map((o) => o.value)).toEqual(['', 'acc-elena']);
		});
		const elenaOpt = Array.from(userSelect.options).find((o) => o.value === 'acc-elena');
		if (elenaOpt) elenaOpt.selected = true;
		userSelect.value = 'acc-elena';
		await fireEvent.change(userSelect, { target: { value: 'acc-elena' } });
		await waitFor(() => {
			expect(historyGetSpy).toHaveBeenCalledWith('/api/v1/history', {
				params: {
					query: expect.objectContaining({ userId: 'acc-elena' })
				},
				signal: expect.any(AbortSignal)
			});
		});
	});
});
