import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { replaceState } from '$app/navigation';
import { page } from '$app/state';
import { api } from '$api/client';
import type { AccountResponse, ActiveStreamDto, UserSummaryDto } from '$api/types';
import { setPendingUsersNotice } from '$lib/accounts';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import UsersPage from './+page.svelte';

beforeAll(async () => {
	await Promise.all([
		import('$components/miru/CreateAccountSheet.svelte'),
		import('$components/miru/CreateUnclaimedProfileSheet.svelte'),
		import('$components/miru/ManageAccountSheet.svelte'),
		import('$components/miru/LinkMediaUserSheet.svelte'),
		import('$components/miru/IgnoreTrackingConfirmDialog.svelte')
	]);
});

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	replaceState: vi.fn()
}));

vi.mock('$app/state', () => ({
	page: {
		url: new URL('http://localhost/users'),
		state: {}
	}
}));

function makeUser(
	username: string,
	isAdmin: boolean,
	activeStreamCount: number,
	overrides: Partial<UserSummaryDto> = {}
): UserSummaryDto {
	return {
		id: username,
		serverId: 'srv-1',
		externalUserId: username,
		username,
		hasCustomDisplayName: false,
		isAdmin,
		isStreaming: activeStreamCount > 0,
		activeStreamCount,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 1,
		totalWatchDurationSec: 60,
		trackingIgnored: false,
		...overrides
	};
}

function makeAccount(
	id: string,
	username: string,
	role: 'ADMIN' | 'USER',
	overrides: Partial<AccountResponse> = {}
): AccountResponse {
	return {
		id,
		username,
		email: `${username}@miru.local`,
		role,
		roleMode: 'MANUAL',
		disabled: false,
		authProvider: 'LOCAL',
		linkedMediaUserIds: [],
		mediaUserLinkMode: 'MANUAL',
		emailVerified: null,
		createdAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_000_000,
		...overrides
	};
}

function makeStream(
	userId: string,
	state: 'playing' | 'paused' | 'buffering',
	sessionKey: string,
	serverId = 'srv-1'
): ActiveStreamDto {
	return {
		serverId,
		serverName: 'Home Plex',
		serverType: 'plex',
		sessionKey,
		sessionId: sessionKey,
		user: { id: userId, username: userId, displayName: userId, avatarUrl: null },
		media: {
			ratingKey: `rk-${sessionKey}`,
			mediaType: 'movie',
			title: 'Dune',
			durationMs: 7_200_000
		},
		player: { name: 'Apple TV', platform: 'tvOS', product: 'Plex', location: 'lan' },
		technical: { streamDecision: 'direct_play', hwTranscode: false, throttled: false },
		state,
		viewOffsetMs: 1_000_000,
		progressPercent: 14,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_010_000,
		pausedDurationSec: 0
	};
}

describe('Users page', () => {
	beforeEach(() => {
		clearRouteCache();
		sessionStorage.clear();
		streamsStore.disconnect();
		page.url = new URL('http://localhost/users');
		vi.mocked(replaceState).mockClear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.oidcEnabled = false;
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
	});

	afterEach(() => {
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		sessionStorage.clear();
		streamsStore.disconnect();
		serversStore.reset();
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
	});

	it('shows Miru role badges (not Plex/Jellyfin isAdmin) with live SSE Playing/Paused/Buffering pills and disables pulse when stale', async () => {
		streamsStore.status = 'connected';
		streamsStore.streams = [
			makeStream('acc-live-admin', 'playing', 's-1'),
			makeStream('acc-live-admin', 'playing', 's-2'),
			makeStream('acc-live-user', 'paused', 's-3'),
			makeStream('acc-buffering', 'buffering', 's-4')
		];

		const users: UserSummaryDto[] = [
			makeUser('live-admin', false, 2, { id: 'acc-live-admin', accountId: 'acc-live-admin' }),
			makeUser('live-user', true, 1, { id: 'acc-live-user', accountId: 'acc-live-user' }),
			makeUser('buffering-user', false, 1, { id: 'acc-buffering', accountId: 'acc-buffering' }),
			makeUser('plex-only-admin', true, 0),
			makeUser('disabled-member', false, 0, { id: 'acc-disabled', accountId: 'acc-disabled' })
		];
		const accounts: AccountResponse[] = [
			makeAccount('acc-live-admin', 'live-admin', 'ADMIN', { linkedMediaUserIds: ['u-1'] }),
			makeAccount('acc-live-user', 'live-user', 'USER', { linkedMediaUserIds: ['u-2'] }),
			makeAccount('acc-buffering', 'buffering-user', 'USER', { linkedMediaUserIds: ['u-3'] }),
			makeAccount('acc-disabled', 'disabled-member', 'USER', { disabled: true, linkedMediaUserIds: ['u-4'] })
		];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts, emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'live-admin' });
		await waitFor(() => expect(screen.getByText('Disabled')).toBeTruthy());

		const badges = (username: string) => {
			const card = screen.getByRole('heading', { name: username }).closest('article')!;
			return Array.from(card.querySelectorAll('[data-badge]'), (b) => b.textContent?.trim());
		};
		const liveAdminCard = screen.getByRole('heading', { name: 'live-admin' }).closest('article')!;
		expect(liveAdminCard.className).toContain('miru-card-hover');
		// Ensure Tailwind @layer utilities `transition-[...]` does not clobber `.miru-card-hover`
		expect(liveAdminCard.className).not.toContain('transition-[');
		expect(badges('live-admin')).toEqual(['Playing · 2', 'Admin']);
		expect(badges('live-user')).toEqual(['Paused', 'User']);
		expect(badges('buffering-user')).toEqual(['Buffering', 'User']);
		// Plex/Jellyfin isAdmin=true without a linked Miru account does NOT render a Miru Admin badge
		expect(badges('plex-only-admin')).toEqual([]);
		expect(badges('disabled-member')).toEqual(['Disabled']);

		const adminCard = screen.getByRole('heading', { name: 'live-admin' }).closest('article')!;
		expect(adminCard.querySelector('[data-badge="tag"]')?.textContent?.trim()).toBe('Admin');
		const adminStatus = adminCard.querySelector('[data-badge="status"]')!;
		expect(adminStatus.textContent?.trim()).toBe('Playing · 2');
		expect(adminStatus.className).toContain('bg-success-soft');
		expect(adminStatus.querySelector('.animate-ping-ring')).toBeTruthy();

		// Paused stream never pulses green
		const pausedCard = screen.getByRole('heading', { name: 'live-user' }).closest('article')!;
		const pausedStatus = pausedCard.querySelector('[data-badge="status"]')!;
		expect(pausedStatus.className).toContain('bg-elevated');
		expect(pausedStatus.querySelector('.animate-ping-ring')).toBeNull();

		// Buffering stream uses warning tone with pulse
		const bufferingCard = screen.getByRole('heading', { name: 'buffering-user' }).closest('article')!;
		const bufferingStatus = bufferingCard.querySelector('[data-badge="status"]')!;
		expect(bufferingStatus.className).toContain('bg-warning-soft');
		expect(bufferingStatus.querySelector('.animate-ping-ring')).toBeTruthy();

		// When SSE disconnects, pulse stops and status shows Stale
		streamsStore.status = 'reconnecting';
		await waitFor(() => {
			const staleStatus = adminCard.querySelector('[data-badge="status"]')!;
			expect(staleStatus.textContent?.trim()).toBe('Playing · 2 · Stale');
			expect(staleStatus.className).toContain('bg-elevated');
			expect(staleStatus.querySelector('.animate-ping-ring')).toBeNull();
		});
	});

	it('merges linked viewers, media-only viewers, and unlinked Miru accounts with access filters and sheets', async () => {
		const linkedUser = makeUser('alice', false, 0, { id: 'acc-alice', accountId: 'acc-alice', displayName: 'Alice' });
		const mediaOnlyUser = makeUser('guest-plex', false, 0, { id: 'u-guest', displayName: 'Guest Plex' });
		const accounts: AccountResponse[] = [
			makeAccount('acc-1', 'admin', 'ADMIN'),
			makeAccount('acc-alice', 'alice', 'USER', { displayName: 'Alice', linkedMediaUserIds: ['u-alice'] })
		];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { query?: { merged?: boolean } } }) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts, emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (opts?.params?.query?.merged === false) {
				return { data: { users: [mediaOnlyUser] }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [linkedUser, mediaOnlyUser] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alice' });
		await screen.findByRole('heading', { name: 'Guest Plex' });
		await waitFor(() => expect(screen.getByTestId('account-only-card')).toBeTruthy());

		// Filter to Needs Link accounts
		const accessGroup = screen.getByRole('radiogroup', { name: 'Filter by account status' });
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: /Needs Link \(1\)/ }));
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'Alice' })).toBeNull();
			expect(screen.queryByRole('heading', { name: 'Guest Plex' })).toBeNull();
		});
		expect(screen.getByRole('heading', { name: 'admin' })).toBeTruthy();
		expect(screen.getByText(/applies across all servers/i)).toBeTruthy();

		// Clicking Manage on unlinked account opens ManageAccountSheet
		const unlinkedCard = screen.getByTestId('account-only-card');
		await fireEvent.click(within(unlinkedCard).getByRole('button', { name: /Manage/ }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · admin' })).toBeTruthy());
		expect(screen.queryByRole('button', { name: 'Close panel' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · admin' })).toBeNull());

		// Filter to No Login and open Link profile sheet
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'No Login' }));
		const guestCard = screen.getByRole('heading', { name: 'Guest Plex' }).closest('article')!;
		await fireEvent.click(within(guestCard).getByRole('button', { name: /Link profile/ }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Connect Account · Guest Plex' })).toBeTruthy());
	});

	it('hides local account creation chrome when AUTH_MODE=none while allowing persisted no-auth admin and unclaimed profile management', async () => {
		authStore.authMode = 'none';
		authStore.localEnabled = false;
		const noAuthAdmin = makeAccount('system-noauth-admin', '__miru_noauth_admin__', 'ADMIN', {
			authProvider: 'NONE',
			email: null,
			displayName: null,
			linkedMediaUserIds: []
		});
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [noAuthAdmin], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { users: [makeUser('alice', true, 0)] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });

		expect(screen.queryByRole('button', { name: 'Create Account' })).toBeNull();
		expect(screen.getByRole('radiogroup', { name: 'Filter by account status' })).toBeTruthy();
		await waitFor(() => expect(screen.getByRole('button', { name: 'Create Viewer Profile' })).toBeTruthy());
		expect(screen.getByRole('button', { name: /Link profile for alice/ })).toBeTruthy();
		expect(screen.queryByText(/__miru_noauth_admin__/)).toBeNull();
		expect(screen.getByText('No-auth admin')).toBeTruthy();

		// Opening Manage on the persisted no-auth admin hides Access & Security tab
		await fireEvent.click(screen.getByRole('button', { name: /Manage/ }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Admin Profile · Admin' })).toBeTruthy());
		expect(screen.queryByRole('tab', { name: /Access & Security/ })).toBeNull();
		expect(screen.getByRole('tab', { name: /Profile/ })).toBeTruthy();
		expect(screen.getByRole('tab', { name: /Media Links/ })).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith('/api/v1/admin/accounts', {
			signal: expect.any(AbortSignal)
		});
	});

	it('renders Unclaimed profiles with neutral Unclaimed tag, never Disabled or synthetic username, and classifies them under Media Only', async () => {
		const unclaimedAccount: AccountResponse = makeAccount('acc-unclaimed', 'unclaimed-abc123456789', 'USER', {
			authProvider: 'UNCLAIMED',
			disabled: true,
			email: null,
			displayName: 'Alex Family',
			linkedMediaUserIds: ['u-alex-plex', 'u-alex-jf']
		});
		const realAccount: AccountResponse = makeAccount('acc-real', 'sam', 'USER', {
			displayName: 'Sam',
			linkedMediaUserIds: ['u-sam']
		});
		const unclaimedViewer = makeUser('alex_plex', false, 0, {
			id: 'acc-unclaimed',
			accountId: 'acc-unclaimed',
			displayName: 'Alex Family',
			linkedProfiles: [
				{
					userId: 'u-alex-plex',
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					externalUserId: '10',
					username: 'alex_plex',
					displayName: 'Alex P',
					isAdmin: false,
					lastSeenAtMs: 1_700_000_000_000,
					trackingIgnored: false
				},
				{
					userId: 'u-alex-jf',
					serverId: 'srv-jf',
					serverName: 'Home Jellyfin',
					serverType: 'jellyfin',
					externalUserId: '20',
					username: 'alex_jf',
					displayName: 'Alex J',
					isAdmin: false,
					lastSeenAtMs: 1_700_000_000_000,
					trackingIgnored: false
				}
			]
		});
		const realViewer = makeUser('sam', false, 0, { id: 'acc-real', accountId: 'acc-real', displayName: 'Sam' });

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { query?: { merged?: boolean } } }) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [realAccount, unclaimedAccount], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (opts?.params?.query?.merged === false) {
				return { data: { users: [unclaimedViewer, realViewer] }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [unclaimedViewer, realViewer] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alex Family' });
		const alexCard = screen.getByRole('heading', { name: 'Alex Family' }).closest('article')!;

		expect(within(alexCard).getByText('Unclaimed')).toBeTruthy();
		expect(within(alexCard).queryByText('Disabled')).toBeNull();
		expect(alexCard.textContent).not.toContain('unclaimed-abc123456789');

		// Search does NOT match the internal synthetic username
		const filterInput = screen.getByRole('searchbox', { name: 'Filter users' });
		await fireEvent.input(filterInput, { target: { value: 'unclaimed-abc123456789' } });
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Alex Family' })).toBeNull());
		await fireEvent.input(filterInput, { target: { value: '' } });

		// With Login filter excludes Unclaimed profiles; No Login includes them
		const accessGroup = screen.getByRole('radiogroup', { name: 'Filter by account status' });
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'With Login' }));
		await screen.findByRole('heading', { name: 'Sam' });
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Alex Family' })).toBeNull());

		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'No Login' }));
		await screen.findByRole('heading', { name: 'Alex Family' });
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Sam' })).toBeNull());
	});

	it('focuses the user filter when `/` is pressed outside inputs and ignores `/` inside inputs', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [makeUser('alice', true, 0), makeUser('bob', false, 0)] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });

		const filterInput = screen.getByRole('searchbox', { name: 'Filter users' }) as HTMLInputElement;
		expect(filterInput.getAttribute('aria-keyshortcuts')).toBe('/');

		await fireEvent.keyDown(window, { key: '/' });
		expect(document.activeElement).toBe(filterInput);

		const externalInput = document.createElement('input');
		document.body.appendChild(externalInput);
		externalInput.focus();
		await fireEvent.keyDown(externalInput, { key: '/' });
		expect(document.activeElement).toBe(externalInput);
		externalInput.remove();
	});

	it('keeps existing user cards rendered without flashing the loading placeholder when switching servers, and ignores stale responses', async () => {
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
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		let resolvePlex!: (value: unknown) => void;
		let resolveJf!: (value: unknown) => void;
		const plexUser = { ...makeUser('plex-alice', false, 0), serverId: 'srv-plex' };
		const jfUser = { ...makeUser('jf-bob', false, 0), serverId: 'srv-jf' };

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: { serverId?: string; merged?: boolean } } }
		) => {
			if (url === '/api/v1/admin/accounts') {
				return Promise.resolve({ data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) });
			}
			const sid = opts?.params?.query?.serverId;
			if (sid === 'srv-plex') {
				return new Promise((resolve) => {
					resolvePlex = resolve;
				});
			}
			if (sid === 'srv-jf') {
				return new Promise((resolve) => {
					resolveJf = resolve;
				});
			}
			return Promise.resolve({ data: { users: [plexUser, jfUser] }, response: new Response(null, { status: 200 }) });
		}) as never);

		const mergedUserCalls = () =>
			getSpy.mock.calls.filter(
				(c) =>
					(c as unknown[])[0] === '/api/v1/users' &&
					((c as unknown[])[1] as { params?: { query?: { merged?: boolean } } } | undefined)?.params?.query?.merged !== false
			).length;

		render(UsersPage);
		await screen.findByRole('heading', { name: 'plex-alice' });

		// Clicking already-selected All Servers is a no-op
		await fireEvent.click(screen.getByRole('button', { name: 'All Servers' }));
		expect(mergedUserCalls()).toBe(1);

		// Switching to Plex keeps existing cards visible instead of flashing "Loading users…"
		await fireEvent.click(screen.getByRole('button', { name: /Home Plex/ }));
		expect(screen.queryByText('Loading users…')).toBeNull();
		expect(screen.getByRole('heading', { name: 'plex-alice' })).toBeTruthy();

		// Switching to Jellyfin before Plex finishes drops the stale Plex response
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		expect(screen.queryByText('Loading users…')).toBeNull();

		resolveJf({ data: { users: [jfUser] }, response: new Response(null, { status: 200 }) });
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'plex-alice' })).toBeNull();
			expect(screen.getByRole('heading', { name: 'jf-bob' })).toBeTruthy();
		});

		// Late stale Plex response must not overwrite Jellyfin
		resolvePlex({ data: { users: [plexUser] }, response: new Response(null, { status: 200 }) });
		await Promise.resolve();
		expect(screen.queryByRole('heading', { name: 'plex-alice' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'jf-bob' })).toBeTruthy();
	});

	it('renders cached users immediately on revisit without flashing loading state while revalidating', async () => {
		let mergedFetchCount = 0;
		let resolveRevalidate!: (value: unknown) => void;
		vi.spyOn(api, 'GET').mockImplementation(((url: string, opts?: { params?: { query?: { merged?: boolean } } }) => {
			if (url === '/api/v1/admin/accounts') {
				return Promise.resolve({ data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) });
			}
			if (opts?.params?.query?.merged === false) {
				return Promise.resolve({ data: { users: [] }, response: new Response(null, { status: 200 }) });
			}
			mergedFetchCount++;
			if (mergedFetchCount === 1) {
				return Promise.resolve({ data: { users: [makeUser('alice', true, 0)] }, response: new Response(null, { status: 200 }) });
			}
			return new Promise((resolve) => {
				resolveRevalidate = resolve;
			});
		}) as never);

		const first = render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });
		first.unmount();

		render(UsersPage);
		// Frame 0 on revisit: cached user renders immediately with zero loading placeholder
		expect(screen.getByRole('heading', { name: 'alice' })).toBeTruthy();
		expect(screen.queryByText('Loading users…')).toBeNull();

		resolveRevalidate({
			data: { users: [makeUser('alice', true, 0), makeUser('bob', false, 1)] },
			response: new Response(null, { status: 200 })
		});
		await screen.findByRole('heading', { name: 'bob' });
		expect(mergedFetchCount).toBe(2);
	});

	it('surfaces accountsMetaQuery failures with Retry and never flips linked cards to Connect while errored (F5)', async () => {
		const linkedUser = makeUser('alice', false, 0, {
			id: 'acc-alice',
			accountId: 'acc-alice',
			displayName: 'Alice'
		});
		const mediaOnlyUser = makeUser('bob', false, 0, { id: 'u-bob', displayName: 'Bob' });
		let failAccounts = true;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				if (failAccounts) {
					return {
						error: { status: 500, title: 'Internal Server Error', detail: 'Database busy' },
						response: new Response(null, { status: 500 })
					};
				}
				return {
					data: {
						accounts: [
							makeAccount('acc-alice', 'alice', 'USER', {
								displayName: 'Alice',
								linkedMediaUserIds: ['u-alice']
							})
						],
						emailLinkingEnabled: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { users: [linkedUser, mediaOnlyUser] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alice' });

		// Non-blocking warning banner with Retry; linked card NEVER falsely flips to Connect
		const alert = await screen.findByRole('alert');
		expect(alert.textContent).toContain('Database busy');
		const aliceCard = screen.getByRole('heading', { name: 'Alice' }).closest('article')!;
		expect(within(aliceCard).queryByRole('button', { name: /Link profile/ })).toBeNull();
		expect(within(aliceCard).queryByRole('button', { name: /Manage/ })).toBeNull();

		// Clicking Retry recovers and restores Manage / Link profile buttons
		failAccounts = false;
		await fireEvent.click(within(alert).getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(within(aliceCard).getByRole('button', { name: /Manage/ })).toBeTruthy();
		});
		const bobCard = screen.getByRole('heading', { name: 'Bob' }).closest('article')!;
		expect(within(bobCard).getByRole('button', { name: /Link profile/ })).toBeTruthy();
	});

	it('renders a persistent warning banner with Finish linking CTA when post-creation linking fails (F4)', async () => {
		const guestUser = makeUser('guest_plex', false, 0, {
			id: 'u-guest',
			serverName: 'Home Plex',
			serverType: 'plex',
			displayName: 'Guest Plex'
		});
		const createdAccount = makeAccount('acc-guest', 'guest_plex', 'USER', { linkedMediaUserIds: [] });

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { query?: { merged?: boolean } } }) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (opts?.params?.query?.merged === false) {
				return { data: { users: [guestUser] }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [guestUser] }, response: new Response(null, { status: 200 }) };
		}) as never);
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: createdAccount,
			response: new Response(null, { status: 201 })
		} as never);
		vi.spyOn(api, 'PUT').mockResolvedValue({
			error: { status: 500, title: 'Error', detail: 'Link conflict on server' },
			response: new Response(null, { status: 500 })
		} as never);

		render(UsersPage);
		const guestCard = (await screen.findByRole('heading', { name: 'Guest Plex' })).closest('article')!;
		await fireEvent.click(within(guestCard).getByRole('button', { name: /Link profile/ }));
		await fireEvent.click(await screen.findByRole('button', { name: 'Create Local Account' }));

		const createDialog = await screen.findByRole('dialog', { name: 'Create Local Account' });
		const pwdInput = await within(createDialog).findByLabelText('Password');
		await fireEvent.input(pwdInput, { target: { value: ['Valid', 'Pass', '1234'].join('') } });
		await fireEvent.click(within(createDialog).getByRole('button', { name: 'Create Account' }));

		const warningAlert = await screen.findByRole('alert');
		expect(warningAlert.textContent).toContain('Link conflict on server');
		expect(warningAlert.className).toContain('bg-warning-soft');

		// Finish linking opens ManageAccountSheet directly on Media Links tab
		await fireEvent.click(within(warningAlert).getByRole('button', { name: 'Finish linking' }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Manage Account · guest_plex' })).toBeTruthy()
		);
		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		expect(within(tabs).getByRole('tab', { name: /Media Links/i }).getAttribute('aria-selected')).toBe('true');
	});

	it('displays and consumes a pending deletion notice after redirecting from /users/[id] (F13)', async () => {
		setPendingUsersNotice("Deleted unclaimed profile 'Alex Family'.");
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [makeUser('alice', true, 0)] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });
		expect(screen.getByRole('status').textContent).toContain("Deleted unclaimed profile 'Alex Family'.");
	});

	it('sorts users with the Sort Select, persists filters/sort via replaceState, and restores state from URL params (F23)', async () => {
		const users: UserSummaryDto[] = [
			makeUser('zara', false, 0, {
				id: 'u-zara',
				displayName: 'Zara',
				totalPlays: 50,
				totalWatchDurationSec: 600,
				lastSeenAtMs: 1_700_000_100_000
			}),
			makeUser('alex', false, 0, {
				id: 'u-alex',
				displayName: 'Alex',
				totalPlays: 10,
				totalWatchDurationSec: 3_600,
				lastSeenAtMs: 1_700_000_900_000
			}),
			makeUser('maya', false, 0, {
				id: 'u-maya',
				displayName: 'Maya',
				totalPlays: 25,
				totalWatchDurationSec: 36_000,
				lastSeenAtMs: 1_700_000_500_000
			})
		];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Zara' });

		const cardOrder = () =>
			screen.getAllByTestId('user-card').map((c) => c.querySelector('h2')?.textContent?.trim());

		// Default: Most plays (Zara 50, Maya 25, Alex 10)
		expect(cardOrder()).toEqual(['Zara', 'Maya', 'Alex']);

		// Sort by Name -> Alex, Maya, Zara and syncs URL via replaceState
		const sortTrigger = screen.getByRole('combobox', { name: 'Sort users' });
		await fireEvent.click(sortTrigger);
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Name' }));
		await waitFor(() => expect(cardOrder()).toEqual(['Alex', 'Maya', 'Zara']));
		expect(replaceState).toHaveBeenLastCalledWith('/users?sort=name', {});

		// Sort by Watch time -> Maya (36000), Alex (3600), Zara (600)
		await fireEvent.click(sortTrigger);
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Watch time' }));
		await waitFor(() => expect(cardOrder()).toEqual(['Maya', 'Alex', 'Zara']));
		expect(replaceState).toHaveBeenLastCalledWith('/users?sort=duration', {});

		// Sort by Recently seen -> Alex (900), Maya (500), Zara (100)
		await fireEvent.click(sortTrigger);
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Recently seen' }));
		await waitFor(() => expect(cardOrder()).toEqual(['Alex', 'Maya', 'Zara']));
		expect(replaceState).toHaveBeenLastCalledWith('/users?sort=recent', {});

		// Typing filter updates URL
		const filterInput = screen.getByLabelText('Filter users');
		await fireEvent.input(filterInput, { target: { value: 'ma' } });
		await waitFor(() => expect(cardOrder()).toEqual(['Maya']));
		expect(replaceState).toHaveBeenLastCalledWith('/users?q=ma&sort=recent', {});

		// Restores filters and sort from URL query params on mount
		cleanup();
		page.url = new URL('http://localhost/users?q=alex&sort=recent');
		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alex' });
		expect((screen.getByLabelText('Filter users') as HTMLInputElement).value).toBe('alex');
		expect(cardOrder()).toEqual(['Alex']);
	});

	it('renders Retry on main usersQuery error banner, uses alt="" on card avatars, deduplicates OIDC tags, and places Auth tag in PageHeader badges (F24, F26, F27)', async () => {
		let failUsers = true;
		const ssoAccount = makeAccount('acc-sso', 'carol_sso', 'USER', {
			authProvider: 'OIDC',
			displayName: 'Carol SSO',
			linkedMediaUserIds: []
		});
		const alice = makeUser('alice', false, 0, { id: 'u-alice', displayName: 'Alice' });

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { query?: { merged?: boolean } } }) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [ssoAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (opts?.params?.query?.merged === false) {
				return { data: { users: [alice] }, response: new Response(null, { status: 200 }) };
			}
			if (failUsers) {
				return {
					error: { status: 503, title: 'Unavailable', detail: 'Backend unavailable' },
					response: new Response(null, { status: 503 })
				};
			}
			return { data: { users: [alice] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);

		const errorAlert = await screen.findByRole('alert');
		expect(errorAlert.textContent).toContain('Backend unavailable');
		failUsers = false;
		await fireEvent.click(within(errorAlert).getByRole('button', { name: 'Retry' }));

		await screen.findByRole('heading', { name: 'Alice' });
		await screen.findByRole('heading', { name: 'Carol SSO' });

		// F27: Auth tag lives inside PageHeader next to the H1, not inside actions button container
		const header = screen.getByTestId('page-header');
		const authTag = within(header).getByText('Auth: Local');
		const h1 = within(header).getByRole('heading', { name: 'Users' });
		expect(h1.parentElement?.contains(authTag)).toBe(true);

		// F26: Card avatars use decorative alt="" (no duplicate SR announcement with heading)
		const aliceCard = screen.getByRole('heading', { name: 'Alice' }).closest('article')!;
		const carolCard = screen.getByTestId('account-only-card');
		for (const img of [...aliceCard.querySelectorAll('img'), ...carolCard.querySelectorAll('img')]) {
			expect(img.getAttribute('alt')).toBe('');
		}
		// F26: OIDC account-only card shows clean 'User' + 'SSO' without duplicating 'SSO User' + 'OIDC'
		const carolBadges = Array.from(carolCard.querySelectorAll('[data-badge="tag"]'), (el) =>
			el.textContent?.trim()
		);
		expect(carolBadges).toContain('User');
		expect(carolBadges).toContain('SSO');
		expect(carolBadges).not.toContain('OIDC');
		expect(carolBadges).not.toContain('SSO User');
	});

	it('smoothly resizes the users directory container and transitions cards across filter, sort, and empty-state changes', async () => {
		const observed = new Map<Element, ResizeObserverCallback>();
		vi.stubGlobal(
			'ResizeObserver',
			class {
				private cb: ResizeObserverCallback;
				constructor(cb: ResizeObserverCallback) {
					this.cb = cb;
				}
				observe(target: Element) {
					observed.set(target, this.cb);
				}
				unobserve(target: Element) {
					observed.delete(target);
				}
				disconnect() {
					observed.clear();
				}
			}
		);

		const users: UserSummaryDto[] = [
			makeUser('zara', false, 0, { id: 'u-zara', displayName: 'Zara', totalPlays: 40 }),
			makeUser('alex', false, 0, { id: 'u-alex', displayName: 'Alex', totalPlays: 10 })
		];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Zara' });

		const directory = screen.getByTestId('users-directory');
		const roCb = observed.get(directory);
		expect(roCb).toBeDefined();

		let currentHeight = 360;
		vi.spyOn(directory, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: 960 }) as DOMRect
		);
		const animateSpy = vi.spyOn(directory, 'animate');

		// Baseline observation records initial height without animating
		roCb?.([], {} as ResizeObserver);
		expect(animateSpy).not.toHaveBeenCalled();

		// Height change from card rows collapsing triggers smoothResize Web Animation
		currentHeight = 180;
		roCb?.([], {} as ResizeObserver);
		expect(animateSpy).toHaveBeenCalledWith(
			[{ height: '360px' }, { height: '180px' }],
			expect.objectContaining({ fill: 'both' })
		);

		// Filtering to 0 matches transitions to EmptyState and clearing restores the card grid
		const filterInput = screen.getByRole('searchbox', { name: 'Filter users' });
		await fireEvent.input(filterInput, { target: { value: 'no-match' } });
		await screen.findByText(/No users match “no-match”/);
		await waitFor(() => expect(screen.queryByTestId('users-grid')).toBeNull());

		await fireEvent.click(within(directory).getByRole('button', { name: 'Clear search' }));
		await screen.findByTestId('users-grid');
		await waitFor(() => expect(screen.queryByText(/No users match/)).toBeNull());
		expect(screen.getAllByTestId('user-card')).toHaveLength(2);
	});

	it('reuses the same card DOM node in place when switching servers for a linked account whose per-server user id differs', async () => {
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
				name: 'Home Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		const adminAccount = makeAccount('acc-sergiu', 'admin', 'ADMIN', {
			displayName: 'Sergiu',
			linkedMediaUserIds: ['u-plex-sergiu', 'u-jf-vehkiya']
		});
		const mergedSergiu = makeUser('sergiu', true, 0, {
			id: 'acc-sergiu',
			accountId: 'acc-sergiu',
			displayName: 'Sergiu',
			totalPlays: 717
		});
		const jfVehkiya = makeUser('vehkiya', true, 0, {
			id: 'u-jf-vehkiya',
			accountId: 'acc-sergiu',
			serverId: 'srv-jf',
			displayName: 'vehkiya',
			totalPlays: 4
		});
		const plexOnlyOther = makeUser('diana', false, 0, {
			id: 'u-plex-diana',
			serverId: 'srv-plex',
			displayName: 'Diana',
			totalPlays: 596
		});

		vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			opts?: { params?: { query?: { serverId?: string } } }
		) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [adminAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (opts?.params?.query?.serverId === 'srv-jf') {
				return { data: { users: [jfVehkiya] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { users: [mergedSergiu, plexOnlyOther] },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(UsersPage);
		const initialCard = (await screen.findByRole('heading', { name: 'Sergiu' })).closest('article')!;
		expect(initialCard).toBeTruthy();

		// Switch to Home Jellyfin -> same accountId stays mounted on the exact same <article> node
		await fireEvent.click(screen.getByRole('button', { name: /Home Jellyfin/ }));
		const updatedHeading = await screen.findByRole('heading', { name: 'vehkiya' });
		expect(updatedHeading.closest('article')).toBe(initialCard);
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Diana' })).toBeNull());
	});

	it('corrects exiting card positions when swapping disjoint access filters (No Login -> With Login)', async () => {
		const sergiuAccount = makeAccount('acc-sergiu', 'admin', 'ADMIN', {
			displayName: 'Sergiu',
			linkedMediaUserIds: ['u-sergiu']
		});
		const sergiu = makeUser('sergiu', true, 0, {
			id: 'acc-sergiu',
			accountId: 'acc-sergiu',
			displayName: 'Sergiu',
			totalPlays: 717
		});
		const diana = makeUser('diana', false, 0, {
			id: 'u-diana',
			displayName: 'Diana',
			totalPlays: 596
		});

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [sergiuAccount], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { users: [sergiu, diana] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Sergiu' });
		await waitFor(() => expect(screen.getByRole('button', { name: /Manage Sergiu/ })).toBeTruthy());

		// Start on No Login (only Diana at slot 0,0)
		const accessGroup = screen.getByRole('radiogroup', { name: 'Filter by account status' });
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'No Login' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Sergiu' })).toBeNull());

		const grid = screen.getByTestId('users-grid');
		const dianaWrapper = screen.getByRole('heading', { name: 'Diana' }).closest('article')!.parentElement!;

		// Simulate grid-relative layout: before swap Diana is at (0, 0); once Sergiu inserts before Diana,
		// Diana shifts to (350, 0) in CSS Grid before Svelte's fix() measures it.
		vi.spyOn(grid, 'getBoundingClientRect').mockReturnValue({
			left: 100,
			top: 200,
			width: 1050,
			height: 180
		} as DOMRect);
		let dianaRectCalls = 0;
		vi.spyOn(dianaWrapper, 'getBoundingClientRect').mockImplementation(() => {
			dianaRectCalls += 1;
			// Call 1: $effect.pre snapshot (true slot 0,0 -> left=100)
			// Subsequent calls (Svelte measure/fix + userCardOut): shifted slot 1,0 -> left=450
			const left = dianaRectCalls === 1 ? 100 : 450;
			return { left, top: 200, width: 340, height: 180 } as DOMRect;
		});

		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'With Login' }));

		// userCardOut prepends a -350px X correction so Diana fades out at her true (0,0) slot
		expect(dianaWrapper.style.transform).toContain('translate(-350.00px, 0.00px)');
		await screen.findByRole('heading', { name: 'Sergiu' });
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Diana' })).toBeNull());
	});

	it('excludes non-user-identity servers (Dispatcharr) from ServerFilterBar and resets URL serverId pointing to one', async () => {
		const userCapable = {
			supportsLibraries: true,
			supportsLibraryAccess: true,
			supportsUserRoster: true,
			supportsTermination: true,
			supportsRealtime: true,
			supportsDeepLinks: true,
			supportsMediaChildren: true,
			supportsMediaDetails: true,
			supportsPlaybackProgress: true,
			supportsUserIdentity: true,
			supportsMediaRequests: false,
			supportsReportedIssues: false,
			supportedMediaTypes: ['movie' as const, 'episode' as const],
			historyExportMode: 'PER_PLAY_LOG' as const
		};
		const liveTvOnly = {
			supportsLibraries: false,
			supportsLibraryAccess: false,
			supportsUserRoster: false,
			supportsTermination: false,
			supportsRealtime: false,
			supportsDeepLinks: false,
			supportsMediaChildren: false,
			supportsMediaDetails: false,
			supportsPlaybackProgress: false,
			supportsUserIdentity: false,
			supportsMediaRequests: false,
			supportsReportedIssues: false,
			supportedMediaTypes: ['live_tv' as const],
			historyExportMode: 'NONE' as const
		};

		serversStore.applyServers([
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: userCapable
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: userCapable
			},
			{
				id: 'srv-disp',
				name: 'Dispatcharr',
				serverType: 'dispatcharr',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: liveTvOnly
			}
		]);

		const requestedServerIds: Array<string | undefined> = [];
		vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			opts?: { params?: { query?: { serverId?: string } } }
		) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: [], emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			requestedServerIds.push(opts?.params?.query?.serverId);
			return {
				data: { users: [makeUser('alice', false, 0)] },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const mutablePage = page as unknown as { url: URL };
		const origUrl = mutablePage.url;
		mutablePage.url = new URL('http://localhost/users?serverId=srv-disp');
		try {
			render(UsersPage);
			await screen.findByRole('heading', { name: 'alice' });

			const filterGroup = screen.getByRole('group', { name: 'Filter by media server' });
			expect(within(filterGroup).getByRole('button', { name: /Home Plex/ })).toBeTruthy();
			expect(within(filterGroup).getByRole('button', { name: /Studio Jellyfin/ })).toBeTruthy();
			expect(within(filterGroup).queryByRole('button', { name: /Dispatcharr/ })).toBeNull();

			await waitFor(() => {
				expect(within(filterGroup).getByRole('button', { name: /All Servers/i, pressed: true })).toBeTruthy();
				expect(requestedServerIds).toContain(undefined);
			});
		} finally {
			mutablePage.url = origUrl;
		}
	});

	it('renders Tracking off and partial X/Y Tracking off badges, filters via ?tracking=ignored, and toggles unlinked users with confirmation', async () => {
		let probeIgnored = false;
		const partialViewer = makeUser('alex_plex', false, 0, {
			id: 'acc-alex',
			accountId: 'acc-alex',
			displayName: 'Alex',
			trackingIgnored: false,
			linkedProfiles: [
				{
					userId: 'u-alex-plex',
					serverId: 'srv-1',
					serverName: 'Home Plex',
					serverType: 'plex',
					externalUserId: '10',
					username: 'alex_plex',
					displayName: 'Alex',
					isAdmin: false,
					trackingIgnored: true
				},
				{
					userId: 'u-alex-jf',
					serverId: 'srv-2',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					externalUserId: '20',
					username: 'alex_jf',
					displayName: 'Alex',
					isAdmin: false,
					trackingIgnored: false
				}
			]
		});

		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (url: string, opts?: { body?: { trackingIgnored?: boolean } }) => {
			if (url === '/api/v1/users/{id}/tracking') {
				probeIgnored = Boolean(opts?.body?.trackingIgnored);
				return {
					data: {
						userId: 'probe_bot',
						serverId: 'srv-1',
						trackingIgnored: probeIgnored,
						discardedStreamCount: probeIgnored ? 2 : 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: {
						accounts: [
							makeAccount('acc-alex', 'alex', 'USER', {
								linkedMediaUserIds: ['u-alex-plex', 'u-alex-jf']
							})
						],
						emailLinkingEnabled: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') {
				return {
					data: {
						rules: [],
						trackingIgnoredUserCount: probeIgnored ? 2 : 1
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') {
				return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			}
			const probe = makeUser('probe_bot', false, probeIgnored ? 0 : 2, {
				displayName: 'Probe Bot',
				trackingIgnored: probeIgnored
			});
			return {
				data: { users: [partialViewer, probe] },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alex' });
		const partialBadge = screen.getByText('1/2 Tracking off');
		expect(partialBadge.closest('[data-badge="status"]')).toBeTruthy();

		// Tracking off filter button includes partially ignored multi-server account Alex and hides tracked Probe Bot
		const filterBtn = screen.getByTestId('users-tracking-ignored-filter');
		expect(filterBtn.textContent).toContain('Tracking off (1)');
		await fireEvent.click(filterBtn);
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Alex' })).toBeTruthy();
			expect(screen.queryByRole('heading', { name: 'Probe Bot' })).toBeNull();
			expect(screen.getByTestId('users-tracking-ignored-banner')).toBeTruthy();
		});

		// Turn off filter via inline Show all button to see Probe Bot, then click Turn off on unlinked card
		const filterBanner = screen.getByTestId('users-tracking-ignored-banner');
		await fireEvent.click(within(filterBanner).getByRole('button', { name: 'Show all' }));
		await screen.findByRole('heading', { name: 'Probe Bot' });

		await fireEvent.click(screen.getByRole('button', { name: 'Turn off tracking for Probe Bot' }));
		await waitFor(() => {
			const dialog = screen.getByRole('dialog');
			expect(dialog.textContent).toContain('Turn off tracking for Probe Bot?');
			expect(dialog.textContent).toContain('2 active streams will be cleared');
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Turn off tracking' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'probe_bot' } },
				body: { trackingIgnored: true }
			});
			expect(screen.getByText(/2 active streams cleared/)).toBeTruthy();
		});

		// Resume applies immediately without confirmation and exposes an Undo action
		const resumeBtn = await screen.findByRole('button', { name: 'Resume tracking for Probe Bot' });
		await fireEvent.click(resumeBtn);
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'probe_bot' } },
				body: { trackingIgnored: false }
			});
			expect(screen.getByRole('button', { name: 'Turn off again' })).toBeTruthy();
		});
	});

	it('initializes ?tracking=ignored filter from URL and auto-resets when the last ignored user resumes tracking', async () => {
		page.url = new URL('http://localhost/users?tracking=ignored');
		let probeIgnored = true;

		vi.spyOn(api, 'PUT').mockImplementation((async (url: string, opts?: { body?: { trackingIgnored?: boolean } }) => {
			if (url === '/api/v1/users/{id}/tracking') {
				probeIgnored = Boolean(opts?.body?.trackingIgnored);
				return {
					data: {
						userId: 'probe_bot',
						serverId: 'srv-1',
						trackingIgnored: probeIgnored,
						discardedStreamCount: 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/streams') {
				return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					users: [
						makeUser('alice', false, 0, { displayName: 'Alice', trackingIgnored: false }),
						makeUser('probe_bot', false, 0, { displayName: 'Probe Bot', trackingIgnored: probeIgnored })
					]
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Probe Bot' });
		expect(screen.queryByRole('heading', { name: 'Alice' })).toBeNull();

		// Resume the only ignored user -> filter auto-resets with announcement so Alice reappears
		await fireEvent.click(screen.getByRole('button', { name: 'Resume tracking for Probe Bot' }));
		await screen.findByRole('heading', { name: 'Alice' });
		expect(screen.getByRole('heading', { name: 'Probe Bot' })).toBeTruthy();
		await waitFor(() => {
			expect(screen.getByText(/Showing all users\./)).toBeTruthy();
		});
	});

	it('displays Self-link locked status badge on both linked and unlinked account cards on /users', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: {
						accounts: [
							{
								id: 'acc-locked-linked',
								username: 'alice_locked',
								email: 'alice@miru.local',
								role: 'USER',
								roleMode: 'MANUAL',
								disabled: false,
								selfLinkLocked: true,
								authProvider: 'LOCAL',
								linkedMediaUserIds: ['alice'],
								mediaUserLinkMode: 'MANUAL',
								emailVerified: null,
								createdAtMs: 1_700_000_000_000,
								updatedAtMs: 1_700_000_000_000
							},
							{
								id: 'acc-locked-unlinked',
								username: 'bob_locked',
								email: 'bob@miru.local',
								role: 'USER',
								roleMode: 'MANUAL',
								disabled: false,
								selfLinkLocked: true,
								authProvider: 'LOCAL',
								linkedMediaUserIds: [],
								mediaUserLinkMode: 'MANUAL',
								emailVerified: null,
								createdAtMs: 1_700_000_010_000,
								updatedAtMs: 1_700_000_010_000
							}
						],
						emailLinkingEnabled: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') {
				return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					users: [makeUser('alice', false, 0, { displayName: 'Alice' })]
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alice' });
		const lockedBadges = screen.getAllByText('Self-link locked');
		expect(lockedBadges).toHaveLength(2);
		for (const badge of lockedBadges) {
			expect(badge.closest('[data-badge="status"]')).toBeTruthy();
		}
	});

	it('skips getBoundingClientRect layout measurements when filtering leaves all cards visible (DF-M11)', async () => {
		const alice = makeUser('alice', false, 10, { displayName: 'Alice' });
		const alicia = makeUser('alicia', false, 5, { displayName: 'Alicia' });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: [], emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/streams') {
				return { data: { streams: [], serverName: null }, response: new Response(null, { status: 200 }) };
			}
			return { data: { users: [alice, alicia] }, response: new Response(null, { status: 200 }) };
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'Alice' });
		await screen.findByRole('heading', { name: 'Alicia' });

		const grid = screen.getByTestId('users-grid');
		const gridRectSpy = vi.spyOn(grid, 'getBoundingClientRect');
		const aliceWrapper = screen.getByRole('heading', { name: 'Alice' }).closest('article')!.parentElement!;
		const aliceRectSpy = vi.spyOn(aliceWrapper, 'getBoundingClientRect');

		// Typing "ali" keeps both Alice and Alicia visible (0 exiting cards) -> zero forced layout reads
		const filterInput = screen.getByRole('searchbox', { name: 'Filter users' });
		await fireEvent.input(filterInput, { target: { value: 'ali' } });
		expect(gridRectSpy).not.toHaveBeenCalled();
		expect(aliceRectSpy).not.toHaveBeenCalled();
	});
});
