import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { page } from '$app/state';
import { api } from '$api/client';
import type { MediaServerSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import AppShell from './AppShell.svelte';

vi.mock('$app/state', () => ({
	page: {
		url: new URL('http://localhost/')
	}
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('AppShell user avatars', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
	});

	it('renders principal avatarUrl across desktop sidebar, tablet rail, and mobile header', () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'sergiu',
			email: 'sergiu@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: '/api/v1/users/u-1/avatar'
		};

		render(AppShell);

		const imgs = Array.from(document.querySelectorAll('img'));
		expect(imgs).toHaveLength(3);
		for (const img of imgs) {
			expect(img.getAttribute('src')).toBe('/api/v1/users/u-1/avatar');
		}
		// Next to the visible name the avatar is decorative; on the tablet rail it is the only label
		expect(screen.getAllByRole('img', { name: 'sergiu' })).toHaveLength(1);
		expect(screen.getAllByRole('button', { name: /^sergiu Admin Open user preferences$/ })).toHaveLength(1);
	});

	it('labels the account with its display name, falling back to the username', () => {
		authStore.principal = {
			accountId: 'acc-3',
			username: 'elena.k',
			displayName: 'Elena K',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: '/api/v1/users/acc-3/avatar?v=7',
			hasCustomAvatar: true
		};

		render(AppShell);

		const imgs = Array.from(document.querySelectorAll('img'));
		expect(imgs).toHaveLength(3);
		expect(imgs.every((img) => img.getAttribute('src') === '/api/v1/users/acc-3/avatar?v=7')).toBe(true);
		expect(screen.getAllByRole('img', { name: 'Elena K' })).toHaveLength(1);
		expect(screen.getAllByText('Elena K').length).toBeGreaterThanOrEqual(1);
		expect(screen.queryByText('elena.k')).toBeNull();
		const titles = screen.getAllByRole('button', { name: /Open user preferences/ }).map((b) => b.getAttribute('title'));
		expect(titles.filter((t) => t === 'Elena K')).toHaveLength(2);
	});

	it('renders initial fallback across desktop sidebar, tablet rail, and mobile bottom nav when avatarUrl is null', () => {
		authStore.principal = {
			accountId: 'acc-2',
			username: 'alice',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		expect(screen.queryByRole('img')).toBeNull();
		const buttons = screen.getAllByRole('button', { name: /Open user preferences/ });
		expect(buttons).toHaveLength(3);
		for (const button of buttons) {
			expect(button.querySelector('span.rounded-full')?.textContent?.trim()).toBe('A');
		}
	});

	it('starts with a skip link to the main content', () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'alice',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		const focusable = document.querySelectorAll('a[href], button:not([disabled]), [tabindex]:not([tabindex="-1"])');
		const skip = screen.getByRole('link', { name: 'Skip to content' });
		expect(focusable[0]).toBe(skip);
		expect(skip.getAttribute('href')).toBe('#main-content');
		const main = document.getElementById('main-content');
		expect(main?.tagName).toBe('MAIN');
		expect(main?.getAttribute('tabindex')).toBe('-1');
	});

	it('hides Users and Admin navigation links for USER role while showing them for ADMIN', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);
		expect(screen.queryByRole('link', { name: 'Users' })).toBeNull();
		expect(screen.queryByRole('link', { name: 'Admin' })).toBeNull();
		expect(screen.getAllByRole('link', { name: 'Live' }).length).toBeGreaterThan(0);
		expect(screen.getAllByRole('link', { name: 'History' }).length).toBeGreaterThan(0);
		expect(screen.getAllByRole('link', { name: 'Libraries' }).length).toBeGreaterThan(0);

		cleanup();

		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			email: 'sergiu@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);
		expect(screen.getAllByRole('link', { name: 'Users' }).length).toBeGreaterThan(0);
		expect(screen.getAllByRole('link', { name: 'Admin' }).length).toBeGreaterThan(0);
	});

	it('displays server version from /healthz in the sidebar footer', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: { status: 'ok', service: 'miru', version: '1.0.0-rc1' },
			response: new Response(null, { status: 200 })
		} as never);

		authStore.principal = {
			accountId: 'acc-1',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);
		await waitFor(() => {
			expect(screen.getByText('Miru v1.0.0-rc1')).toBeTruthy();
		});
	});
});

describe('AppShell media server status', () => {
	const plex: MediaServerSummaryDto = {
		id: 'srv-plex',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED'
	};
	const jellyfin: MediaServerSummaryDto = {
		id: 'srv-jf',
		name: 'Studio Jellyfin',
		serverType: 'jellyfin',
		configured: true,
		reachable: false,
		websocketEnabled: true,
		websocketState: 'BACKOFF'
	};
	const unconfiguredPlex: MediaServerSummaryDto = {
		id: 'srv-old-plex',
		name: 'Old Plex',
		serverType: 'plex',
		configured: false,
		reachable: false,
		websocketEnabled: false,
		websocketState: 'DISCONNECTED'
	};

	const sidebarStatus = () => screen.queryByTestId('sidebar-server-status');
	const mobileTrigger = () => screen.queryByRole('button', { name: /Media server status:/ });

	beforeEach(() => {
		// The shell asks /healthz for the version on mount; answer it without a network call
		vi.spyOn(api, 'GET').mockResolvedValue({ data: undefined, response: new Response(null, { status: 503 }) } as never);
		authStore.principal = {
			accountId: 'acc-1',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		streamsStore.status = 'offline';
		streamsStore.streams = [];
		streamsStore.serverName = null;
		authStore.principal = null;
	});

	function setServers(servers: MediaServerSummaryDto[]) {
		serversStore.servers = servers;
		serversStore.loaded = true;
	}

	it('lists each configured server with its own status, separate from the live updates connection', () => {
		setServers([plex, jellyfin, unconfiguredPlex]);

		render(AppShell);

		const sidebar = sidebarStatus();
		expect(sidebar).toBeTruthy();
		const rows = Array.from(sidebar!.querySelectorAll('li'));
		expect(rows.map((row) => row.getAttribute('data-server-id'))).toEqual(['srv-plex', 'srv-jf']);
		expect(rows.map((row) => row.getAttribute('data-status'))).toEqual(['live', 'offline']);
		expect(rows[0].textContent).toContain('Home Plex');
		expect(rows[0].textContent).toContain('PLEX');
		expect(rows[0].textContent).toContain('Live');
		expect(rows[1].textContent).toContain('Studio Jellyfin');
		expect(rows[1].textContent).toContain('JELLYFIN');
		expect(rows[1].textContent).toContain('Offline');
		// Server name occupies row 1 alone while status + server type badge share row 2 so long names aren't clipped
		expect(rows[1].children[0].textContent?.trim()).toBe('Studio Jellyfin');
		expect(rows[1].children[1].textContent).toContain('Offline');
		expect(rows[1].children[1].textContent).toContain('JELLYFIN');
		expect(sidebar!.textContent).not.toContain('Old Plex');
		expect(sidebar!.textContent).toContain('Live updates');
		expect(screen.queryByText(/\d+\/\d+ Servers/)).toBeNull();
	});

	it('shows a compact per-server status in the mobile header that opens the full list', async () => {
		setServers([plex, jellyfin]);

		render(AppShell);

		const trigger = mobileTrigger();
		expect(trigger?.getAttribute('aria-label')).toBe('1/2 up. Media server status: Home Plex Live, Studio Jellyfin Offline');
		expect(trigger?.textContent).toContain('1/2 up');
		expect(screen.getAllByRole('list', { name: 'Media server status' })).toHaveLength(1);

		await fireEvent.click(trigger!);
		await waitFor(() => expect(screen.getAllByRole('list', { name: 'Media server status' })).toHaveLength(2));
	});

	it('places the live badge near the mobile logo, server status on the right, and Profile in mobile bottom navigation', async () => {
		streamsStore.status = 'connected';
		setServers([plex, jellyfin]);

		render(AppShell);

		const header = document.querySelector('header')!;
		expect(header.children).toHaveLength(2);
		const leftGroup = header.children[0] as HTMLElement;
		const rightGroup = header.children[1] as HTMLElement;

		const brandLink = leftGroup.querySelector('a[href="/"]');
		const liveBadge = leftGroup.querySelector('[data-badge="status"]');
		expect(brandLink).toBeTruthy();
		expect(brandLink?.textContent).toContain('Miru');
		expect(liveBadge).toBeTruthy();
		expect(liveBadge?.textContent?.trim()).toBe('Live');

		const trigger = mobileTrigger()!;
		expect(rightGroup.contains(trigger)).toBe(true);
		expect(leftGroup.contains(trigger)).toBe(false);
		expect(rightGroup.contains(liveBadge)).toBe(false);
		expect(header.querySelector('button[title]')).toBeNull();

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const profileButton = screen.getByRole('button', { name: /^Profile Open user preferences$/ });
		expect(mobileNav.contains(profileButton)).toBe(true);
		expect(header.contains(profileButton)).toBe(false);
		expect(profileButton.getAttribute('aria-expanded')).toBe('false');
		await fireEvent.click(profileButton);
		expect(profileButton.getAttribute('aria-expanded')).toBe('true');
		preferencesStore.closeModal();

		// In single-server mode, the live badge stays in the left group beside the logo and the right header cluster hides
		serversStore.servers = [plex];
		await tick();
		expect(leftGroup.contains(header.querySelector('[data-badge="status"]'))).toBe(true);
		expect(mobileTrigger()).toBeNull();
		expect(header.children).toHaveLength(1);
		expect(mobileNav.contains(profileButton)).toBe(true);
	});

	it('shows Unknown for every server when the last status refresh failed', () => {
		setServers([plex, jellyfin]);
		serversStore.stale = true;

		render(AppShell);

		const rows = Array.from(sidebarStatus()!.querySelectorAll('li'));
		expect(rows.map((row) => row.getAttribute('data-status'))).toEqual(['unknown', 'unknown']);
	});

	it('marks Live updates and the mobile badge Offline when all configured servers are down', async () => {
		streamsStore.status = 'connected';
		setServers([
			{ ...plex, reachable: false, websocketState: 'BACKOFF' },
			{ ...jellyfin, reachable: false, websocketState: 'BACKOFF' }
		]);

		render(AppShell);

		const sidebar = sidebarStatus()!;
		const liveRow = sidebar.querySelector('[data-testid="live-connection-status"]')!;
		const mobileBadge = document.querySelector('header [data-badge="status"]')!;
		expect(liveRow.getAttribute('data-status')).toBe('connected');
		expect(liveRow.textContent).toContain('Live updates');
		expect(liveRow.textContent).toContain('Offline');
		expect(liveRow.querySelector('.bg-danger')).toBeTruthy();
		expect(liveRow.querySelector('.bg-direct-play')).toBeNull();
		expect(mobileBadge.textContent?.trim()).toBe('Offline');
		expect(mobileBadge.className).toContain('text-danger');

		// Recovering one server restores Live updates to green Live
		serversStore.servers = [plex, { ...jellyfin, reachable: false, websocketState: 'BACKOFF' }];
		await tick();
		expect(liveRow.textContent).toContain('Live');
		expect(liveRow.textContent).not.toContain('Offline');
		expect(liveRow.querySelector('.bg-direct-play')).toBeTruthy();
		expect(mobileBadge.textContent?.trim()).toBe('Live');
	});

	it('keeps the compact single-server row and reflects the media server status when SSE is live', async () => {
		streamsStore.status = 'connected';
		setServers([plex, unconfiguredPlex]);

		render(AppShell);

		expect(sidebarStatus()).toBeNull();
		expect(mobileTrigger()).toBeNull();
		expect(screen.queryByText('Telemetry')).toBeNull();

		const row = screen.getByTestId('live-connection-status');
		const mobileBadge = document.querySelector('header [data-badge="status"]')!;
		expect(row.getAttribute('data-status')).toBe('connected');
		expect(row.getAttribute('data-server-id')).toBe('srv-plex');
		expect(row.getAttribute('data-server-status')).toBe('live');
		expect(row.textContent).toContain('Home Plex');
		expect(row.textContent).toContain('Live');
		expect(mobileBadge.textContent?.trim()).toBe('Live');

		// Media server goes offline while Miru SSE stays connected -> sidebar & mobile badge reflect Offline
		serversStore.servers = [{ ...plex, reachable: false, websocketState: 'BACKOFF' }, unconfiguredPlex];
		await tick();
		expect(row.getAttribute('data-status')).toBe('connected');
		expect(row.getAttribute('data-server-status')).toBe('offline');
		expect(row.textContent).toContain('Offline');
		expect(mobileBadge.textContent?.trim()).toBe('Offline');

		// Media server recovers HTTP while WS reconnects -> Reconnecting
		serversStore.servers = [{ ...plex, reachable: true, websocketState: 'BACKOFF' }, unconfiguredPlex];
		await tick();
		expect(row.getAttribute('data-server-status')).toBe('reconnecting');
		expect(row.textContent).toContain('Reconnecting');
		expect(mobileBadge.textContent?.trim()).toBe('Reconnecting');

		// Polling-only server -> Polling
		serversStore.servers = [{ ...plex, reachable: true, websocketEnabled: false, websocketState: 'DISCONNECTED' }];
		await tick();
		expect(row.getAttribute('data-server-status')).toBe('polling');
		expect(row.textContent).toContain('Polling');
		expect(mobileBadge.textContent?.trim()).toBe('Polling');

		// Stale refresh -> Unknown
		serversStore.stale = true;
		await tick();
		expect(row.getAttribute('data-server-status')).toBe('unknown');
		expect(row.textContent).toContain('Unknown');
		expect(mobileBadge.textContent?.trim()).toBe('Unknown');

		// Browser loses SSE to Miru -> falls back to Miru's own SSE state
		serversStore.stale = false;
		serversStore.servers = [plex];
		streamsStore.status = 'reconnecting';
		await tick();
		expect(row.getAttribute('data-status')).toBe('reconnecting');
		expect(row.textContent).toContain('Home Plex');
		expect(row.textContent).toContain('Reconnecting');
		expect(mobileBadge.textContent?.trim()).toBe('Reconnecting');
	});

	it('shows plain Live updates when zero servers are configured', () => {
		streamsStore.status = 'connected';
		setServers([unconfiguredPlex]);

		render(AppShell);

		expect(sidebarStatus()).toBeNull();
		const row = screen.getByTestId('live-connection-status');
		expect(row.getAttribute('data-server-id')).toBeNull();
		expect(row.textContent).toContain('Live updates');
		expect(row.textContent).toContain('Live');
	});

	it('switches to the per-server layout when a second server appears, and back when it goes', async () => {
		setServers([plex]);
		render(AppShell);
		expect(sidebarStatus()).toBeNull();

		serversStore.servers = [plex, jellyfin];
		await tick();
		expect(sidebarStatus()).toBeTruthy();
		expect(mobileTrigger()).toBeTruthy();

		serversStore.servers = [plex];
		await tick();
		expect(sidebarStatus()).toBeNull();
		expect(mobileTrigger()).toBeNull();
	});
});

describe('AppShell sign out', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-1',
			username: 'alice',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		cleanup();
		authStore.principal = null;
		authStore.oidcEnabled = false;
		authStore.oidcLogoutUrl = null;
	});

	const trigger = () => screen.getByRole('button', { name: 'Sign out' });
	const confirmation = () => screen.queryByRole('dialog', { name: 'Sign out of Miru?' });
	const inConfirmation = (name: string) =>
		Array.from(confirmation()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === name)!;

	async function openConfirmation() {
		await fireEvent.click(trigger());
		await waitFor(() => expect(confirmation()).toBeTruthy());
	}

	it('asks before signing out and keeps the session when cancelled', async () => {
		const logout = vi.spyOn(authStore, 'logout');
		render(AppShell);

		await openConfirmation();
		expect(trigger().getAttribute('aria-expanded')).toBe('true');
		await waitFor(() => expect(document.activeElement).toBe(inConfirmation('Cancel')));
		await fireEvent.click(inConfirmation('Cancel'));
		await waitFor(() => expect(confirmation()).toBeNull());

		await openConfirmation();
		await fireEvent.keyDown(document.activeElement!, { key: 'Escape' });
		await waitFor(() => expect(confirmation()).toBeNull());

		expect(logout).not.toHaveBeenCalled();
		expect(authStore.authenticated).toBe(true);
		expect(goto).not.toHaveBeenCalled();
	});

	it('does not leak the avatar fallback initial into the user menu accessible name when avatarUrl is null', () => {
		render(AppShell);
		expect(screen.getByRole('button', { name: /^alice User Open user preferences$/ })).toBeTruthy();
		expect(screen.getByRole('button', { name: /^Profile Open user preferences$/ })).toBeTruthy();
	});

	it('shows the Year in Review navigation link for regular viewers without internal codenames', () => {
		render(AppShell);
		const links = screen.getAllByRole('link', { name: 'Year in Review' });
		expect(links.length).toBeGreaterThanOrEqual(1);
		expect(links[0].getAttribute('href')).toBe('/wrapped');
		expect(screen.queryByText(/Wrapped/i)).toBeNull();
	});

	it('persists theme toggles from both sidebar and tablet rail through the preferences store', async () => {
		const toggleSpy = vi.spyOn(preferencesStore, 'toggleTheme').mockResolvedValue(preferencesStore.prefs);
		render(AppShell);

		const toggleButtons = screen.getAllByRole('button', { name: 'Toggle color theme' });
		expect(toggleButtons).toHaveLength(2);
		await fireEvent.click(toggleButtons[0]);
		await fireEvent.click(toggleButtons[1]);
		expect(toggleSpy).toHaveBeenCalledTimes(2);
	});

	it('signs out once and goes to the login page when confirmed', async () => {
		let answer!: (value: unknown) => void;
		const post = vi.spyOn(api, 'POST').mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
		render(AppShell);

		await openConfirmation();
		await fireEvent.click(inConfirmation('Sign Out'));
		const pending = await waitFor(() => {
			const button = inConfirmation('Signing out…');
			expect(button.disabled).toBe(true);
			return button;
		});

		// Neither another press nor dismissing it does anything while the request is in flight
		pending.disabled = false;
		await fireEvent.click(pending);
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await new Promise((resolve) => setTimeout(resolve, 50));
		expect(trigger().getAttribute('aria-expanded')).toBe('true');
		expect(confirmation()).toBeTruthy();
		expect(goto).not.toHaveBeenCalled();

		answer({ response: new Response(null, { status: 204 }) });
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/login'));
		expect(post).toHaveBeenCalledTimes(1);
		expect(post).toHaveBeenCalledWith('/api/v1/auth/logout');
		expect(authStore.authenticated).toBe(false);
		expect(confirmation()).toBeNull();
	});

	it('leaves the redirect to the identity provider to the server when confirmed', async () => {
		authStore.oidcEnabled = true;
		authStore.oidcLogoutUrl = '/api/v1/auth/oidc/logout';
		const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {});
		const post = vi.spyOn(api, 'POST');
		render(AppShell);

		await openConfirmation();
		expect(assign).not.toHaveBeenCalled();
		const confirm = inConfirmation('Sign Out');
		// Twice before the page has a chance to update
		confirm.click();
		confirm.click();
		await waitFor(() => expect(assign).toHaveBeenCalledWith('/api/v1/auth/oidc/logout'));
		expect(assign).toHaveBeenCalledTimes(1);
		expect(post).not.toHaveBeenCalled();
		expect(goto).not.toHaveBeenCalled();
	});
});

describe('AppShell mobile Manage sheet', () => {
	beforeEach(() => {
		vi.spyOn(api, 'GET').mockResolvedValue({ data: undefined, response: new Response(null, { status: 503 }) } as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		(page as unknown as { url: URL }).url = new URL('http://localhost/');
	});

	it('groups Users and Admin into a 5-slot mobile bottom bar Manage sheet for ADMIN while keeping desktop links direct', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		// Desktop sidebar keeps direct Users, Year in Review (before the Admin divider), and Admin links
		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		expect(within(desktopNav).getAllByRole('link').map((el) => el.textContent?.trim())).toEqual([
			'Live',
			'History',
			'Users',
			'Libraries',
			'Year in Review',
			'Admin'
		]);
		const desktopWrapped = within(desktopNav).getByRole('link', { name: 'Year in Review' });
		const desktopAdmin = within(desktopNav).getByRole('link', { name: 'Admin' });
		expect(desktopWrapped.getAttribute('href')).toBe('/wrapped');
		// Divider separates Year in Review from Admin in desktop sidebar
		expect(desktopAdmin.previousElementSibling?.tagName).toBe('DIV');
		expect(desktopWrapped.nextElementSibling).toBe(desktopAdmin.previousElementSibling);

		// Tablet rail includes Year in Review for ADMIN too
		const tabletNav = screen.getByRole('navigation', { name: 'Tablet navigation' });
		expect(within(tabletNav).getAllByRole('link').map((el) => el.textContent?.trim())).toEqual([
			'Live',
			'History',
			'Users',
			'Libraries',
			'Year in Review',
			'Admin'
		]);

		// Mobile bottom nav keeps 5 slots (Live, History, Libraries, Manage, Profile) without adding /wrapped
		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		expect(within(mobileNav).queryByRole('link', { name: 'Users' })).toBeNull();
		expect(within(mobileNav).queryByRole('link', { name: 'Admin' })).toBeNull();
		expect(within(mobileNav).queryByRole('link', { name: 'Year in Review' })).toBeNull();
		expect(within(mobileNav).getAllByRole('link').map((el) => el.textContent?.trim())).toEqual([
			'Live',
			'History',
			'Libraries'
		]);

		const manageBtn = within(mobileNav).getByRole('button', { name: 'Manage' });
		expect(manageBtn.getAttribute('aria-haspopup')).toBe('dialog');
		expect(manageBtn.getAttribute('aria-expanded')).toBe('false');
		expect(manageBtn.getAttribute('data-active')).toBe('false');

		await fireEvent.click(manageBtn);

		const dialog = await screen.findByRole('dialog');
		expect(within(dialog).getByText('Manage')).toBeTruthy();
		const manageNav = within(dialog).getByRole('navigation', { name: 'Manage navigation' });
		const usersLink = within(manageNav).getByRole('link', { name: /Users/ });
		const adminLink = within(manageNav).getByRole('link', { name: /Admin/ });
		expect(usersLink.getAttribute('href')).toBe('/users');
		expect(adminLink.getAttribute('href')).toBe('/admin');

		// Clicking a destination link closes the Manage sheet
		await fireEvent.click(usersLink);
		expect(manageBtn.getAttribute('aria-expanded')).toBe('false');
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
		});
	});

	it('marks the mobile Manage trigger and inner link active on /users and /admin routes', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		(page as unknown as { url: URL }).url = new URL('http://localhost/users/u-1');

		render(AppShell);

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const manageBtn = within(mobileNav).getByRole('button', { name: 'Manage' });
		expect(manageBtn.getAttribute('data-active')).toBe('true');

		await fireEvent.click(manageBtn);
		const dialog = await screen.findByRole('dialog');
		const manageNav = within(dialog).getByRole('navigation', { name: 'Manage navigation' });
		expect(within(manageNav).getByRole('link', { name: /Users/ }).getAttribute('aria-current')).toBe('page');
		expect(within(manageNav).getByRole('link', { name: /Admin/ }).getAttribute('aria-current')).toBeNull();
	});

	it('does not render the Manage button or sheet for regular USER accounts', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		expect(within(mobileNav).queryByRole('button', { name: 'Manage' })).toBeNull();
		expect(within(mobileNav).getAllByRole('link').map((el) => el.textContent?.trim())).toEqual([
			'Live',
			'History',
			'Libraries',
			'Year in Review'
		]);
	});
});

describe('AppShell admin update indicator', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
	});

	it('shows an Update badge/dot on Admin navigation items across desktop, tablet, and mobile Manage when an update is available', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/system/update') {
				return Promise.resolve({
					data: {
						currentVersion: '1.6.0',
						updateAvailable: true,
						latestRelease: {
							version: '1.7.0',
							tagName: 'v1.7.0',
							name: 'Miru v1.7.0',
							body: '',
							htmlUrl: 'https://github.com/hononeko/miru/releases/tag/v1.7.0',
							publishedAtMs: 1_700_000_000_000
						},
						checkedAtMs: 1_700_000_000_000
					},
					response: new Response(null, { status: 200 })
				} as never);
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 503 }) } as never);
		});

		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		await waitFor(() => {
			expect(screen.getByTestId('admin-update-badge')).toBeTruthy();
		});

		expect(getSpy).toHaveBeenCalledWith('/api/v1/admin/system/update');

		// Desktop sidebar: Update pill on Admin link with version tooltip
		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const desktopAdmin = within(desktopNav).getByRole('link', { name: /^Admin Update$/ });
		expect(desktopAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(desktopAdmin).getByTestId('admin-update-badge').textContent?.trim()).toBe('Update');

		// Tablet rail: update dot + sr-only label on Admin link
		const tabletNav = screen.getByRole('navigation', { name: 'Tablet navigation' });
		const tabletAdmin = within(tabletNav).getByRole('link', { name: /^Admin Update available: v1\.7\.0$/ });
		expect(tabletAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(tabletAdmin).getByTestId('tablet-admin-update-dot')).toBeTruthy();

		// Mobile bottom bar: update dot on Manage trigger + Update pill on Admin row inside Manage sheet
		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const manageBtn = within(mobileNav).getByRole('button', { name: /^Manage Update available: v1\.7\.0$/ });
		expect(manageBtn.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(manageBtn).getByTestId('mobile-manage-update-dot')).toBeTruthy();

		await fireEvent.click(manageBtn);
		const dialog = await screen.findByRole('dialog');
		const manageNav = within(dialog).getByRole('navigation', { name: 'Manage navigation' });
		const manageAdmin = within(manageNav).getByRole('link', { name: /Admin.*Update/ });
		expect(manageAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(manageAdmin).getByTestId('manage-sheet-admin-update-badge').textContent?.trim()).toBe('Update');
		const manageUsers = within(manageNav).getByRole('link', { name: /Users/ });
		expect(within(manageUsers).queryByTestId('manage-sheet-admin-update-badge')).toBeNull();
	});

	it('hides the update indicator when Miru is already up to date', async () => {
		vi.spyOn(api, 'GET').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/system/update') {
				return Promise.resolve({
					data: {
						currentVersion: '1.7.0',
						updateAvailable: false,
						latestRelease: null,
						checkedAtMs: 1_700_000_000_000
					},
					response: new Response(null, { status: 200 })
				} as never);
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 503 }) } as never);
		});

		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);
		await tick();

		expect(screen.queryByTestId('admin-update-badge')).toBeNull();
		expect(screen.queryByTestId('tablet-admin-update-dot')).toBeNull();
		expect(screen.queryByTestId('mobile-manage-update-dot')).toBeNull();
	});

	it('does not query the admin update endpoint for non-admin users', async () => {
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValue({ data: undefined, response: new Response(null, { status: 503 }) } as never);

		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);
		await tick();

		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/admin/system/update');
		expect(screen.queryByTestId('admin-update-badge')).toBeNull();
	});
});
