import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import UsersPage from './+page.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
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

describe('Users page', () => {
	beforeEach(() => {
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
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
	});

	it('shows Miru role badges (not Plex/Jellyfin isAdmin) with a separate LIVE status pill while streaming', async () => {
		const users: UserSummaryDto[] = [
			makeUser('live-admin', false, 2, { id: 'acc-live-admin', accountId: 'acc-live-admin' }),
			makeUser('live-user', true, 1, { id: 'acc-live-user', accountId: 'acc-live-user' }),
			makeUser('plex-only-admin', true, 0),
			makeUser('disabled-member', false, 0, { id: 'acc-disabled', accountId: 'acc-disabled' })
		];
		const accounts: AccountResponse[] = [
			makeAccount('acc-live-admin', 'live-admin', 'ADMIN', { linkedMediaUserIds: ['u-1'] }),
			makeAccount('acc-live-user', 'live-user', 'USER', { linkedMediaUserIds: ['u-2'] }),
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
		expect(badges('live-admin')).toEqual(['Live · 2', 'Admin']);
		expect(badges('live-user')).toEqual(['Live · 1', 'User']);
		// Plex/Jellyfin isAdmin=true without a linked Miru account does NOT render a Miru Admin badge
		expect(badges('plex-only-admin')).toEqual([]);
		expect(badges('disabled-member')).toEqual(['Disabled']);

		const adminCard = screen.getByRole('heading', { name: 'live-admin' }).closest('article')!;
		expect(adminCard.querySelector('[data-badge="tag"]')?.textContent?.trim()).toBe('Admin');
		expect(adminCard.querySelector('[data-badge="status"]')?.textContent?.trim()).toBe('Live · 2');
		expect(adminCard.querySelector('[data-badge="status"]')?.className).toContain('bg-success-soft');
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

		// Filter to Unlinked accounts
		const accessGroup = screen.getByRole('radiogroup', { name: 'Filter by account status' });
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: /Unlinked \(1\)/ }));
		expect(screen.queryByRole('heading', { name: 'Alice' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Guest Plex' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'admin' })).toBeTruthy();

		// Clicking Manage on unlinked account opens ManageAccountSheet
		const unlinkedCard = screen.getByTestId('account-only-card');
		await fireEvent.click(within(unlinkedCard).getByRole('button', { name: /Manage/ }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · admin' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Close panel' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · admin' })).toBeNull());

		// Filter to Media Only and open Connect sheet
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'Media Only' }));
		const guestCard = screen.getByRole('heading', { name: 'Guest Plex' }).closest('article')!;
		await fireEvent.click(within(guestCard).getByRole('button', { name: /Connect/ }));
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
		await waitFor(() => expect(screen.getByRole('button', { name: 'Create Unclaimed Profile' })).toBeTruthy());
		expect(screen.getByRole('button', { name: /Connect account for alice/ })).toBeTruthy();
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
					lastSeenAtMs: 1_700_000_000_000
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
					lastSeenAtMs: 1_700_000_000_000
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
		expect(screen.queryByRole('heading', { name: 'Alex Family' })).toBeNull();
		await fireEvent.input(filterInput, { target: { value: '' } });

		// Accounts filter excludes Unclaimed profiles; Media Only includes them
		const accessGroup = screen.getByRole('radiogroup', { name: 'Filter by account status' });
		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'Accounts' }));
		expect(screen.getByRole('heading', { name: 'Sam' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Alex Family' })).toBeNull();

		await fireEvent.click(within(accessGroup).getByRole('radio', { name: 'Media Only' }));
		expect(screen.getByRole('heading', { name: 'Alex Family' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Sam' })).toBeNull();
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
});
