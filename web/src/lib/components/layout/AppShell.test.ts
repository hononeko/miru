import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { page } from '$app/state';
import { api } from '$api/client';
import type { MediaServerSummaryDto } from '$api/types';
import { settingsDirty } from '$lib/settingsDirty.svelte';
import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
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
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;
	});

	it('renders principal avatarUrl across the unified sidebar and mobile bottom nav', () => {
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
		expect(imgs).toHaveLength(2);
		for (const img of imgs) {
			expect(img.getAttribute('src')).toBe('/api/v1/users/u-1/avatar');
		}
		const profileLinks = screen.getAllByRole('link', { name: /^sergiu Admin Profile$/ });
		expect(profileLinks).toHaveLength(1);
		expect(profileLinks[0].getAttribute('href')).toBe('/profile');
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
		expect(imgs).toHaveLength(2);
		expect(imgs.every((img) => img.getAttribute('src') === '/api/v1/users/acc-3/avatar?v=7')).toBe(true);
		expect(screen.getAllByText('Elena K').length).toBeGreaterThanOrEqual(1);
		expect(screen.queryByText('elena.k')).toBeNull();
		const mobileProfile = screen.getByTestId('mobile-profile-link');
		expect(mobileProfile.getAttribute('title')).toBe('Elena K');
		expect(mobileProfile.getAttribute('href')).toBe('/profile');
	});

	it('renders initial fallback across the unified sidebar and mobile bottom nav when avatarUrl is null', () => {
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
		const links = screen.getAllByRole('link', { name: /Profile$/ });
		expect(links).toHaveLength(2);
		for (const link of links) {
			expect(link.getAttribute('href')).toBe('/profile');
			expect(link.querySelector('span.rounded-full')?.textContent?.trim()).toBe('A');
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
		expect(rows[0].textContent).toContain('(Plex)');
		expect(rows[0].textContent).toContain('Live');
		expect(rows[0].querySelector('[data-server-glyph="plex"]')).toBeTruthy();
		expect(rows[1].textContent).toContain('Studio Jellyfin');
		expect(rows[1].textContent).toContain('(Jellyfin)');
		expect(rows[1].textContent).toContain('Offline');
		expect(rows[1].querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		// Single-line layout: identity (glyph + name) on left, status (dot + label) right-aligned on same row
		expect(rows[1].children[0].textContent).toContain('Studio Jellyfin');
		expect(rows[1].children[1].textContent).toContain('Offline');
		expect(rows[1].getAttribute('title')).toContain('Studio Jellyfin (Jellyfin)');
		expect(within(sidebar!).getByTestId('sidebar-server-summary').textContent?.trim()).toBe('1/2 up');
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
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date(2026, 6, 15)); // Off-season: right header group holds only server status popover
			streamsStore.status = 'connected';
			setServers([plex, { ...jellyfin, reachable: true, websocketState: 'CONNECTED' }]);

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

			// Partial outage flips the mobile top-bar badge to warning Degraded without pulse
			serversStore.servers = [plex, jellyfin];
			await tick();
			expect(liveBadge?.textContent?.trim()).toBe('Degraded');
			expect(liveBadge?.className).toContain('text-warning');
			expect(liveBadge?.querySelector('.animate-ping-ring')).toBeNull();

			const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
			const profileLink = within(mobileNav).getByRole('link', { name: 'Profile' });
			expect(profileLink.getAttribute('href')).toBe('/profile');
			expect(mobileNav.contains(profileLink)).toBe(true);
			expect(header.contains(profileLink)).toBe(false);

			// In single-server mode off-season, the live badge stays in the left group beside the logo and the right header cluster hides
			serversStore.servers = [plex];
			await tick();
			expect(leftGroup.contains(header.querySelector('[data-badge="status"]'))).toBe(true);
			expect(mobileTrigger()).toBeNull();
			expect(header.children).toHaveLength(1);
			expect(mobileNav.contains(profileLink)).toBe(true);
		} finally {
			vi.useRealTimers();
		}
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
		expect(liveRow.querySelector('.bg-success')).toBeNull();
		expect(mobileBadge.textContent?.trim()).toBe('Offline');
		expect(mobileBadge.className).toContain('text-danger');

		// Recovering one of two servers shifts Live updates and mobile badge to warning Degraded (no pulse)
		serversStore.servers = [plex, { ...jellyfin, reachable: false, websocketState: 'BACKOFF' }];
		await tick();
		expect(liveRow.textContent).toContain('Degraded');
		expect(liveRow.textContent).not.toContain('Offline');
		expect(liveRow.querySelector('.bg-warning')).toBeTruthy();
		expect(mobileBadge.textContent?.trim()).toBe('Degraded');
		expect(mobileBadge.className).toContain('text-warning');
		expect(mobileBadge.querySelector('.animate-ping-ring')).toBeNull();

		// Recovering all servers restores Live updates and mobile badge to green Live
		serversStore.servers = [plex, { ...jellyfin, reachable: true, websocketState: 'CONNECTED' }];
		await tick();
		expect(liveRow.textContent).toContain('Live');
		expect(liveRow.textContent).not.toContain('Degraded');
		expect(liveRow.querySelector('.bg-success')).toBeTruthy();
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

	it('shows neutral non-pulsing No servers status when zero servers are configured', () => {
		streamsStore.status = 'connected';
		setServers([unconfiguredPlex]);

		render(AppShell);

		expect(sidebarStatus()).toBeNull();
		const row = screen.getByTestId('live-connection-status');
		const mobileBadge = document.querySelector('header [data-badge="status"]')!;
		expect(row.getAttribute('data-server-id')).toBeNull();
		expect(row.textContent).toContain('No servers');
		expect(row.querySelector('.bg-success')).toBeNull();
		expect(mobileBadge.textContent?.trim()).toBe('No servers');
		expect(mobileBadge.querySelector('.animate-ping-ring')).toBeNull();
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

	it('declutters the mobile top bar while keeping the seasonal Year in Review pill visible on Live Activity', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			vi.setSystemTime(new Date(2026, 11, 15)); // In seasonal window
			streamsStore.status = 'connected';
			streamsStore.streams = [
				{ sessionKey: 's1' },
				{ sessionKey: 's2' },
				{ sessionKey: 's3' }
			] as never;
			setServers([plex, { ...jellyfin, reachable: true, websocketState: 'CONNECTED' }]);

			render(AppShell);

			// Mobile top-bar Live pill drops "· 3" count
			const mobileBadge = document.querySelector('header [data-badge="status"]')!;
			expect(mobileBadge.textContent?.trim()).toBe('Live');
			expect(mobileBadge.textContent).not.toContain('· 3');

			// ServerStatusPopover collapses per-server dots into 1 aggregate dot below sm:
			const trigger = mobileTrigger()!;
			const aggregateDot = within(trigger).getByTestId('server-status-aggregate-dot');
			expect(aggregateDot.className).toContain('sm:hidden');
			const individualDots = within(trigger).getAllByTestId('server-status-individual-dot');
			expect(individualDots).toHaveLength(2);
			for (const dot of individualDots) {
				expect(dot.className).toContain('hidden');
				expect(dot.className).toContain('sm:inline-block');
			}

			// Mobile operational header stays focused on live status + server status (no seasonal pill)
			expect(document.querySelector('header')?.className).toContain('px-4');
			expect(document.querySelector('header')?.className).not.toContain('px-3');
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();

			// Partial outage still keeps the mobile header clean
			serversStore.servers = [plex, jellyfin];
			await tick();
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();

			// Single-server healthy also omits "· 3" and omits the seasonal header pill
			serversStore.servers = [plex];
			await tick();
			expect(document.querySelector('header [data-badge="status"]')?.textContent?.trim()).toBe('Live');
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();
		} finally {
			vi.useRealTimers();
		}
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

	const trigger = () => within(screen.getByRole('complementary')).getByRole('button', { name: 'Sign out' });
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

	it('does not leak the avatar fallback initial into the user profile link accessible name when avatarUrl is null', () => {
		render(AppShell);
		expect(screen.getByRole('link', { name: /^alice User Profile$/ })).toBeTruthy();
		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		expect(within(mobileNav).getByRole('link', { name: /^Profile$/ })).toBeTruthy();
	});

	it('shows the Year in Review button in desktop sidebar during Dec 1–Jan 7 while keeping the mobile operational header uncluttered', () => {
		vi.useFakeTimers();
		try {
			// In-season (Dec 15, 2026) -> visible in desktop sidebar with year pill & sparkle; omitted from mobile header
			vi.setSystemTime(new Date(2026, 11, 15));
			render(AppShell);
			const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
			const wrappedLink = within(desktopNav).getByRole('link', { name: /Year in Review/ });
			expect(wrappedLink.getAttribute('href')).toBe('/wrapped');
			expect(within(wrappedLink).getByTestId('seasonal-wrapped-year').textContent?.trim()).toBe('2026');
			expect(wrappedLink.querySelector('.miru-seasonal-sparkle')).toBeTruthy();
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();
			expect(screen.queryByText(/Wrapped/i)).toBeNull();

			// Early January (Jan 5, 2027) -> still in season on desktop and spotlights just-completed 2026
			cleanup();
			vi.setSystemTime(new Date(2027, 0, 5));
			render(AppShell);
			const janNav = screen.getByRole('navigation', { name: 'Primary navigation' });
			const janLink = within(janNav).getByRole('link', { name: /Year in Review/ });
			expect(within(janLink).getByTestId('seasonal-wrapped-year').textContent?.trim()).toBe('2026');
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();

			// Off-season (Jul 15, 2026) -> omitted from both desktop sidebar and mobile header
			cleanup();
			vi.setSystemTime(new Date(2026, 6, 15));
			render(AppShell);
			const offSeasonNav = screen.getByRole('navigation', { name: 'Primary navigation' });
			expect(within(offSeasonNav).queryByRole('link', { name: /Year in Review/ })).toBeNull();
			expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();
		} finally {
			vi.useRealTimers();
		}
	});

	it('persists theme toggles from both expanded and collapsed sidebar states through the preferences store', async () => {
		const toggleSpy = vi.spyOn(preferencesStore, 'toggleTheme').mockResolvedValue(preferencesStore.prefs);
		render(AppShell);

		const expandedToggle = screen.getByRole('button', { name: 'Toggle color theme' });
		await fireEvent.click(expandedToggle);
		expect(toggleSpy).toHaveBeenCalledTimes(1);

		await fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }));
		const collapsedToggle = screen.getByRole('button', { name: 'Toggle color theme' });
		await fireEvent.click(collapsedToggle);
		expect(toggleSpy).toHaveBeenCalledTimes(2);
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;
	});

	it('signs out once and goes to the login page when confirmed', async () => {
		let answer!: (value: unknown) => void;
		const post = vi.spyOn(api, 'POST').mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
		render(AppShell);

		await openConfirmation();
		await fireEvent.click(inConfirmation('Sign out'));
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

	it('POSTs OIDC logout and navigates to the returned endSessionUrl when an OIDC user signs out', async () => {
		authStore.oidcEnabled = true;
		authStore.oidcLogoutUrl = '/api/v1/auth/oidc/logout';
		authStore.principal = {
			...authStore.principal!,
			authProvider: 'OIDC'
		};
		const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {});
		const post = vi.spyOn(api, 'POST').mockResolvedValue({
			data: { endSessionUrl: 'https://idp.miru.test/end-session' },
			response: new Response(null, { status: 200 })
		} as never);
		render(AppShell);

		await openConfirmation();
		expect(assign).not.toHaveBeenCalled();
		const confirm = inConfirmation('Sign out');
		// Twice before the page has a chance to update
		confirm.click();
		confirm.click();
		await waitFor(() => expect(assign).toHaveBeenCalledWith('https://idp.miru.test/end-session'));
		expect(assign).toHaveBeenCalledTimes(1);
		expect(post).toHaveBeenCalledTimes(1);
		expect(post).toHaveBeenCalledWith('/api/v1/auth/oidc/logout');
		expect(goto).not.toHaveBeenCalled();
	});

	it('uses local POST logout and navigates to /login in hybrid mode when signed in as a LOCAL account', async () => {
		authStore.oidcEnabled = true;
		authStore.oidcLogoutUrl = '/api/v1/auth/oidc/logout';
		authStore.principal = {
			...authStore.principal!,
			authProvider: 'LOCAL'
		};
		const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {});
		const post = vi.spyOn(api, 'POST').mockResolvedValue({
			response: new Response(null, { status: 204 })
		} as never);
		render(AppShell);

		await openConfirmation();
		await fireEvent.click(inConfirmation('Sign out'));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/login'));
		expect(post).toHaveBeenCalledTimes(1);
		expect(post).toHaveBeenCalledWith('/api/v1/auth/logout');
		expect(assign).not.toHaveBeenCalled();
	});

	it('warns in sidebar Sign Out popover when Settings has unsaved changes', async () => {
		settingsDirty.set(['Account (display name)']);
		try {
			render(AppShell);
			await openConfirmation();
			const dialog = confirmation();
			expect(dialog?.textContent).toContain('Your unsaved changes in Account (display name) will be lost.');
		} finally {
			settingsDirty.clear();
		}
	});
});

describe('AppShell mobile Manage sheet', () => {
	beforeEach(() => {
		vi.spyOn(api, 'GET').mockResolvedValue({ data: undefined, response: new Response(null, { status: 503 }) } as never);
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		(page as unknown as { url: URL }).url = new URL('http://localhost/');
	});

	it('groups Users and Admin into a 5-slot mobile bottom bar Manage sheet for ADMIN while keeping desktop links direct', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		vi.setSystemTime(new Date(2026, 11, 15));
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		// Desktop sidebar keeps direct Users, seasonal Year in Review (before the Admin divider), and Admin links
		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		expect(within(desktopNav).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/',
			'/history',
			'/users',
			'/libraries',
			'/wrapped',
			'/admin'
		]);
		const desktopWrapped = within(desktopNav).getByRole('link', { name: /Year in Review/ });
		const desktopAdmin = within(desktopNav).getByRole('link', { name: 'Admin' });
		expect(desktopWrapped.getAttribute('href')).toBe('/wrapped');
		expect(desktopWrapped.className).toContain('text-primary-text');
		expect(desktopWrapped.className).not.toContain('miru-seasonal-shimmer');
		expect(desktopWrapped.querySelector('.miru-seasonal-text-glint')?.textContent?.trim()).toBe('Year in Review');
		const desktopWrappedPill = within(desktopWrapped).getByTestId('seasonal-wrapped-year');
		expect(desktopWrappedPill.textContent?.trim()).toBe('2026');
		expect(desktopWrappedPill.className).toContain('bg-primary-soft');
		expect(desktopWrappedPill.className).toContain('text-primary-text');
		expect(desktopWrappedPill.className).toContain('miru-seasonal-shimmer');
		expect(desktopWrapped.querySelector('.miru-seasonal-sparkle')?.getAttribute('class')).toContain('text-primary-text');
		// Divider separates Year in Review from Admin in desktop sidebar
		expect(desktopAdmin.previousElementSibling?.tagName).toBe('DIV');
		expect(desktopWrapped.nextElementSibling).toBe(desktopAdmin.previousElementSibling);

		// Collapsed icon rail highlights inactive Year in Review with Tabby Ink chip + shimmer
		await fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }));
		const collapsedNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const collapsedWrapped = within(collapsedNav).getByRole('link', { name: 'Year in Review (2026)' });
		expect(collapsedWrapped.getAttribute('title')).toBe('Year in Review (2026)');
		expect(collapsedWrapped.className).toContain('miru-seasonal-shimmer');
		expect(collapsedWrapped.className).toContain('bg-primary-soft/45');
		expect(collapsedWrapped.className).toContain('border-primary/35');
		expect(collapsedWrapped.className).toContain('text-primary-text');
		expect(collapsedWrapped.querySelector('.miru-seasonal-sparkle')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Expand sidebar' }));
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;

		// Off-season: ADMIN sidebar omits Year in Review cleanly
		cleanup();
		vi.setSystemTime(new Date(2026, 6, 15));
		render(AppShell);
		const offSeasonNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		expect(within(offSeasonNav).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/',
			'/history',
			'/users',
			'/libraries',
			'/admin'
		]);

		// Mobile bottom nav keeps 5 slots (Live, History, Libraries, Manage, Profile) without /wrapped
		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		expect(within(mobileNav).queryByRole('link', { name: 'Users' })).toBeNull();
		expect(within(mobileNav).queryByRole('link', { name: 'Admin' })).toBeNull();
		expect(within(mobileNav).queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(within(mobileNav).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/',
			'/history',
			'/libraries',
			'/profile'
		]);
		expect(within(mobileNav).getByRole('link', { name: 'Profile' }).getAttribute('href')).toBe('/profile');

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

	it('renders direct Admin section shortcuts in the Manage hub sheet, highlights the active section, and closes on tap', async () => {
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		(page as unknown as { url: URL }).url = new URL('http://localhost/admin#webhooks');

		render(AppShell);

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const manageBtn = within(mobileNav).getByRole('button', { name: 'Manage' });
		await fireEvent.click(manageBtn);

		const dialog = await screen.findByRole('dialog');
		const shortcuts = within(dialog).getByTestId('manage-sheet-admin-shortcuts');
		expect(within(shortcuts).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/admin#servers',
			'/admin#api-keys',
			'/admin#guardrails',
			'/admin#notifications',
			'/admin#webhooks',
			'/admin#tasks',
			'/admin#backups',
			'/admin#import'
		]);

		const webhooksLink = within(shortcuts).getByRole('link', { name: 'Webhooks' });
		const serversLink = within(shortcuts).getByRole('link', { name: 'Servers' });
		expect(webhooksLink.getAttribute('aria-current')).toBe('location');
		expect(serversLink.getAttribute('aria-current')).toBeNull();

		await fireEvent.click(serversLink);
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
		});
	});

	it('includes Integrations and Backups in the Manage hub sheet shortcuts when Seerr integration is enabled', async () => {
		window.history.replaceState(null, '', '/');
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		(page as unknown as { url: URL }).url = new URL('http://localhost/admin#integrations');

		render(AppShell);

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		await fireEvent.click(within(mobileNav).getByRole('button', { name: 'Manage' }));

		const dialog = await screen.findByRole('dialog');
		const shortcuts = within(dialog).getByTestId('manage-sheet-admin-shortcuts');
		expect(within(shortcuts).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/admin#servers',
			'/admin#api-keys',
			'/admin#guardrails',
			'/admin#notifications',
			'/admin#webhooks',
			'/admin#integrations',
			'/admin#tasks',
			'/admin#backups',
			'/admin#import'
		]);
		expect(within(shortcuts).getByRole('link', { name: 'Integrations' }).getAttribute('aria-current')).toBe(
			'location'
		);
		expect(within(shortcuts).getByRole('link', { name: 'Backups' }).getAttribute('aria-current')).toBeNull();
	});

	it('keeps the mobile Profile fallback avatar neutral while inactive and switches to active styling on /profile', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		(page as unknown as { url: URL }).url = new URL('http://localhost/');

		render(AppShell);
		const inactiveAvatar = screen
			.getByTestId('mobile-profile-link')
			.querySelector('span.rounded-full span.rounded-full')!;
		expect(inactiveAvatar.className).toContain('bg-elevated');
		expect(inactiveAvatar.className).not.toContain('bg-primary-soft');

		cleanup();
		(page as unknown as { url: URL }).url = new URL('http://localhost/profile');
		render(AppShell);
		const activeAvatar = screen
			.getByTestId('mobile-profile-link')
			.querySelector('span.rounded-full span.rounded-full')!;
		expect(activeAvatar.className).toContain('bg-primary-soft');
	});

	it('gives regular USER accounts a 4-tab mobile bottom bar (excluding Year in Review) while keeping seasonal Year in Review in desktop nav', () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 10));
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(AppShell);

		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		expect(within(desktopNav).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/',
			'/history',
			'/libraries',
			'/wrapped'
		]);

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		expect(within(mobileNav).queryByRole('button', { name: 'Manage' })).toBeNull();
		expect(within(mobileNav).queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(within(mobileNav).getAllByRole('link').map((el) => el.getAttribute('href'))).toEqual([
			'/',
			'/history',
			'/libraries',
			'/profile'
		]);
		expect(within(mobileNav).getByRole('link', { name: 'Profile' }).getAttribute('href')).toBe('/profile');
	});

	it('marks Profile active on /profile across sidebar and mobile nav, and keeps mobile Profile active on /wrapped without a header pill', () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 10));
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			role: 'USER',
			linkedMediaUserIds: ['u-2'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		(page as unknown as { url: URL }).url = new URL('http://localhost/profile');

		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		const sidebarProfile = within(sidebar).getByRole('link', { name: /^viewer User Profile$/ });
		expect(sidebarProfile.getAttribute('href')).toBe('/profile');
		expect(sidebarProfile.getAttribute('aria-current')).toBe('page');
		expect(sidebarProfile.className).toContain('bg-primary-soft');

		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const mobileProfile = within(mobileNav).getByRole('link', { name: 'Profile' });
		expect(mobileProfile.getAttribute('aria-current')).toBe('page');
		expect(mobileProfile.getAttribute('data-active')).toBe('true');

		cleanup();
		(page as unknown as { url: URL }).url = new URL('http://localhost/wrapped');
		render(AppShell);

		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const activeWrappedLink = within(desktopNav).getByRole('link', { name: /Year in Review/ });
		expect(activeWrappedLink.getAttribute('aria-current')).toBe('page');
		expect(activeWrappedLink.className).toContain('bg-primary-soft');
		expect(activeWrappedLink.className).toContain('text-primary-text');
		expect(activeWrappedLink.className).not.toContain('miru-seasonal-shimmer');
		expect(activeWrappedLink.querySelector('.miru-seasonal-text-glint')).toBeNull();
		expect(activeWrappedLink.querySelector('.miru-seasonal-sparkle')?.getAttribute('class')).toContain('text-primary-text');
		expect(within(activeWrappedLink).getByTestId('seasonal-wrapped-year').className).toContain('bg-surface');
		expect(within(activeWrappedLink).getByTestId('seasonal-wrapped-year').className).toContain('text-primary-text');
		expect(within(activeWrappedLink).getByTestId('seasonal-wrapped-year').className).not.toContain('miru-seasonal-shimmer');
		const sidebarProfileOnWrapped = within(screen.getByTestId('app-sidebar')).getByRole('link', {
			name: /^viewer User Profile$/
		});
		expect(sidebarProfileOnWrapped.getAttribute('aria-current')).toBeNull();

		expect(screen.queryByTestId('mobile-header-wrapped-link')).toBeNull();

		const mobileProfileOnWrapped = within(screen.getByRole('navigation', { name: 'Mobile navigation' })).getByRole(
			'link',
			{ name: 'Profile' }
		);
		expect(mobileProfileOnWrapped.getAttribute('aria-current')).toBe('true');
		expect(mobileProfileOnWrapped.getAttribute('data-active')).toBe('true');
	});
});

describe('AppShell admin update indicator', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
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

		expect(getSpy).toHaveBeenCalledWith('/api/v1/admin/system/update', {
			signal: expect.any(AbortSignal)
		});

		// Desktop sidebar (expanded): soft tinted Update pill on Admin link with version tooltip
		const desktopNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const desktopAdmin = within(desktopNav).getByRole('link', { name: /^Admin Update$/ });
		expect(desktopAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		const desktopBadge = within(desktopAdmin).getByTestId('admin-update-badge');
		expect(desktopBadge.textContent?.trim()).toBe('Update');
		expect(desktopBadge.className).toContain('bg-primary-soft');
		expect(desktopBadge.className).toContain('text-primary-text');

		// Collapsed icon rail: update dot + accessible label + version tooltip on Admin link
		await fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }));
		const collapsedNav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const collapsedAdmin = within(collapsedNav).getByRole('link', { name: /^Admin — Update available: v1\.7\.0$/ });
		expect(collapsedAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(collapsedAdmin).getByTestId('sidebar-admin-update-dot')).toBeTruthy();

		// Expand back for clean state
		await fireEvent.click(screen.getByRole('button', { name: 'Expand sidebar' }));
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;

		// Mobile bottom bar: omits unlabeled dot on Manage trigger, surfacing explicit Update badge + labeled theme toggle inside Manage sheet
		const toggleThemeSpy = vi.spyOn(preferencesStore, 'toggleTheme').mockResolvedValue(preferencesStore.prefs);
		const mobileNav = screen.getByRole('navigation', { name: 'Mobile navigation' });
		const manageBtn = within(mobileNav).getByRole('button', { name: /^Manage Update available: v1\.7\.0$/ });
		expect(manageBtn.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(within(manageBtn).queryByTestId('mobile-manage-update-dot')).toBeNull();

		await fireEvent.click(manageBtn);
		const dialog = await screen.findByRole('dialog');
		const manageNav = within(dialog).getByRole('navigation', { name: 'Manage navigation' });
		const manageAdmin = within(manageNav).getByRole('link', { name: /Admin.*Update/ });
		expect(manageAdmin.getAttribute('title')).toBe('Update available: v1.7.0');
		expect(manageAdmin.textContent).toContain('Miru v1.7.0 available');
		const manageBadge = within(manageAdmin).getByTestId('manage-sheet-admin-update-badge');
		expect(manageBadge.textContent?.trim()).toBe('Update');
		expect(manageBadge.className).toContain('bg-primary-soft');
		const manageUsers = within(manageNav).getByRole('link', { name: /Users/ });
		expect(within(manageUsers).queryByTestId('manage-sheet-admin-update-badge')).toBeNull();
		const themeToggle = within(dialog).getByTestId('manage-sheet-theme-toggle');
		expect(themeToggle.className).toContain('min-h-11');
		await fireEvent.click(themeToggle);
		expect(toggleThemeSpy).toHaveBeenCalledOnce();
		const footer = within(dialog).getByTestId('manage-sheet-footer');
		expect(footer.textContent).toContain('v1.7.0 available');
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
		expect(screen.queryByTestId('sidebar-admin-update-dot')).toBeNull();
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

		expect(
			(getSpy.mock.calls as unknown[][]).filter(([path]) => path === '/api/v1/admin/system/update')
		).toHaveLength(0);
		expect(screen.queryByTestId('admin-update-badge')).toBeNull();
	});

	it('refreshes the admin update badge when queryKeys.adminSystemUpdate() is invalidated', async () => {
		let updateAvailable = false;
		vi.spyOn(api, 'GET').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/system/update') {
				return Promise.resolve({
					data: {
						currentVersion: '1.6.0',
						updateAvailable,
						latestRelease: updateAvailable
							? {
									version: '1.8.0',
									tagName: 'v1.8.0',
									name: 'Miru v1.8.0',
									body: '',
									htmlUrl: 'https://github.com/hononeko/miru/releases/tag/v1.8.0',
									publishedAtMs: 1_700_000_000_000
								}
							: null,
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
		await tick();
		expect(screen.queryByTestId('admin-update-badge')).toBeNull();

		updateAvailable = true;
		await invalidateMiruQueries(queryKeys.adminSystemUpdate());

		await waitFor(() => {
			expect(screen.getByTestId('admin-update-badge')).toBeTruthy();
		});
	});
});

describe('AppShell collapsible sidebar (desktop & tablet)', () => {
	function createViewportController(initialWidth: number) {
		let currentWidth = initialWidth;
		const listsByQuery = new Map<string, { target: EventTarget; mql: MediaQueryList }>();

		const evaluate = (query: string): boolean => {
			const minMatch = query.match(/\(min-width:\s*(\d+)px\)/);
			const maxMatch = query.match(/\(max-width:\s*(\d+)px\)/);
			if (minMatch && currentWidth < Number(minMatch[1])) return false;
			if (maxMatch && currentWidth > Number(maxMatch[1])) return false;
			return Boolean(minMatch || maxMatch);
		};

		vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => {
			let entry = listsByQuery.get(query);
			if (!entry) {
				const target = new EventTarget();
				const mql = {
					media: query,
					get matches() {
						return evaluate(query);
					},
					onchange: null,
					addEventListener: target.addEventListener.bind(target),
					removeEventListener: target.removeEventListener.bind(target),
					addListener: (listener: EventListenerOrEventListenerObject) => target.addEventListener('change', listener),
					removeListener: (listener: EventListenerOrEventListenerObject) =>
						target.removeEventListener('change', listener),
					dispatchEvent: target.dispatchEvent.bind(target)
				} as unknown as MediaQueryList;
				entry = { target, mql };
				listsByQuery.set(query, entry);
			}
			return entry.mql;
		});

		return {
			async setWidth(nextWidth: number) {
				currentWidth = nextWidth;
				for (const [query, { target }] of listsByQuery) {
					const event = Object.assign(new Event('change'), {
						matches: evaluate(query),
						media: query
					});
					target.dispatchEvent(event);
				}
				await tick();
			}
		};
	}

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
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED'
	};

	beforeEach(() => {
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;
		vi.spyOn(api, 'GET').mockResolvedValue({ data: undefined, response: new Response(null, { status: 503 }) } as never);
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			displayName: 'Sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		window.localStorage.removeItem('miru-sidebar-collapsed');
		delete document.documentElement.dataset.sidebarCollapsed;
		document.body.removeAttribute('data-scroll-locked');
		serversStore.reset();
		streamsStore.status = 'offline';
		streamsStore.streams = [];
		streamsStore.serverName = null;
		authStore.principal = null;
		(page as unknown as { url: URL }).url = new URL('http://localhost/');
	});

	it('collapses and expands in-place on desktop, persisting to localStorage and keeping focus on the toggle', async () => {
		createViewportController(1280);
		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		expect(sidebar.getAttribute('data-overlay')).toBe('false');
		expect(sidebar.className).toContain('w-60');

		const collapseBtn = screen.getByRole('button', { name: 'Collapse sidebar' });
		expect(collapseBtn.getAttribute('aria-expanded')).toBe('true');
		expect(collapseBtn.getAttribute('title')).toBe('Collapse sidebar (Ctrl+B)');

		await fireEvent.click(collapseBtn);
		expect(sidebar.getAttribute('data-collapsed')).toBe('true');
		expect(sidebar.className).toContain('w-[68px]');
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('true');
		expect(document.documentElement.dataset.sidebarCollapsed).toBe('true');

		const expandBtn = screen.getByRole('button', { name: 'Expand sidebar' });
		expect(expandBtn.getAttribute('aria-expanded')).toBe('false');
		expect(expandBtn.getAttribute('title')).toBe('Expand sidebar (Ctrl+B)');
		expect(document.activeElement).toBe(expandBtn);

		await fireEvent.click(expandBtn);
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		expect(sidebar.className).toContain('w-60');
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('false');
		expect(document.documentElement.dataset.sidebarCollapsed).toBeUndefined();
		expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Collapse sidebar' }));
	});

	it('keeps header toggle and nav links mounted across collapse/expand so icons animate smoothly in place', async () => {
		createViewportController(1280);
		render(AppShell);

		const toggleBtn = screen.getByTestId('sidebar-toggle');
		const spacer = screen.getByTestId('sidebar-toggle-spacer');
		const footer = screen.getByTestId('sidebar-footer');
		const nav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const liveLink = within(nav).getByRole('link', { name: 'Live' });

		expect(spacer.className).toContain('grid-rows-[0fr]');
		expect(spacer.className).toContain('motion-reduce:transition-none');
		expect(toggleBtn.className).toContain('translate-y-0');

		await fireEvent.click(toggleBtn);
		expect(screen.getByTestId('sidebar-toggle')).toBe(toggleBtn);
		expect(screen.getByTestId('sidebar-footer')).toBe(footer);
		expect(screen.getByRole('navigation', { name: 'Primary navigation' })).toBe(nav);
		expect(within(nav).getByRole('link', { name: 'Live' })).toBe(liveLink);
		expect(spacer.className).toContain('grid-rows-[1fr]');
		expect(toggleBtn.className).toContain('translate-y-[42px]');

		await fireEvent.click(toggleBtn);
		expect(screen.getByTestId('sidebar-toggle')).toBe(toggleBtn);
		expect(screen.getByTestId('sidebar-footer')).toBe(footer);
		expect(within(nav).getByRole('link', { name: 'Live' })).toBe(liveLink);
		expect(spacer.className).toContain('grid-rows-[0fr]');
		expect(toggleBtn.className).toContain('translate-y-0');
	});

	it('initializes desktop sidebar collapsed synchronously when persisted in localStorage', () => {
		createViewportController(1280);
		window.localStorage.setItem('miru-sidebar-collapsed', 'true');

		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		expect(sidebar.getAttribute('data-collapsed')).toBe('true');
		expect(sidebar.className).toContain('w-[68px]');
		expect(screen.getByRole('button', { name: 'Expand sidebar' })).toBeTruthy();
	});

	it('toggles desktop sidebar with Ctrl+B / Cmd+B and ignores editable controls and open dialogs', async () => {
		createViewportController(1280);
		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');

		// Ctrl+B collapses
		await fireEvent.keyDown(window, { key: 'b', ctrlKey: true });
		expect(sidebar.getAttribute('data-collapsed')).toBe('true');
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('true');

		// Cmd+B (Meta+B) expands
		await fireEvent.keyDown(window, { key: 'B', metaKey: true });
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('false');

		// Modifier combinations (Ctrl+Shift+B, Ctrl+Alt+B) are ignored
		await fireEvent.keyDown(window, { key: 'b', ctrlKey: true, shiftKey: true });
		await fireEvent.keyDown(window, { key: 'b', ctrlKey: true, altKey: true });
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');

		// Editable elements guard: input, textarea, select, contenteditable
		const input = document.createElement('input');
		const textarea = document.createElement('textarea');
		const select = document.createElement('select');
		const editable = document.createElement('div');
		editable.setAttribute('contenteditable', 'true');
		document.body.append(input, textarea, select, editable);

		try {
			for (const el of [input, textarea, select, editable]) {
				el.focus();
				await fireEvent.keyDown(el, { key: 'b', ctrlKey: true });
				expect(sidebar.getAttribute('data-collapsed')).toBe('false');
			}
		} finally {
			input.remove();
			textarea.remove();
			select.remove();
			editable.remove();
		}

		// Open dialog guard
		const dialog = document.createElement('dialog');
		dialog.setAttribute('open', '');
		document.body.append(dialog);
		try {
			await fireEvent.keyDown(window, { key: 'b', ctrlKey: true });
			expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		} finally {
			dialog.remove();
		}
	});

	it('renders collapsed icon-rail navigation with live stream badge, divider before Admin, and accessible tooltips', async () => {
		createViewportController(1280);
		window.localStorage.setItem('miru-sidebar-collapsed', 'true');
		streamsStore.status = 'connected';
		streamsStore.streams = [
			{ sessionKey: 's1' } as never,
			{ sessionKey: 's2' } as never
		];

		render(AppShell);

		const nav = screen.getByRole('navigation', { name: 'Primary navigation' });
		const liveLink = within(nav).getByRole('link', { name: 'Live 2' });
		expect(liveLink.getAttribute('aria-current')).toBe('page');
		expect(liveLink.getAttribute('title')).toBe('Live (2)');
		expect(liveLink.className).toContain('bg-primary-soft');
		expect(liveLink.className).toContain('text-primary-text');
		expect(within(liveLink).getByTestId('collapsed-live-badge').textContent?.trim()).toBe('2');

		const historyLink = within(nav).getByRole('link', { name: 'History' });
		expect(historyLink.getAttribute('title')).toBe('History');
		expect(historyLink.getAttribute('aria-current')).toBeNull();

		const adminLink = within(nav).getByRole('link', { name: 'Admin' });
		expect(adminLink.previousElementSibling?.tagName).toBe('DIV');
	});

	it('renders compact server status button with right-anchored popover and Danger Wash when degraded', async () => {
		createViewportController(1280);
		window.localStorage.setItem('miru-sidebar-collapsed', 'true');
		streamsStore.status = 'connected';
		serversStore.servers = [plex, jellyfin];
		serversStore.loaded = true;

		render(AppShell);

		const trigger = screen.getByTestId('collapsed-server-status-trigger');
		expect(trigger.getAttribute('data-degraded')).toBe('false');
		expect(trigger.textContent?.trim()).toBe('2/2');
		expect(trigger.getAttribute('aria-label')).toContain('2/2 servers up');

		// Open popover and verify ServerStatusList + Live updates
		await fireEvent.click(trigger);
		const popover = await screen.findByTestId('collapsed-server-status-popover');
		expect(within(popover).getByText('Home Plex')).toBeTruthy();
		expect(within(popover).getByText('Studio Jellyfin')).toBeTruthy();
		expect(within(popover).getByText('Live updates')).toBeTruthy();

		// Degrade one server -> trigger shifts to Danger Wash with rose indicator
		serversStore.servers = [plex, { ...jellyfin, reachable: false, websocketState: 'BACKOFF' }];
		await tick();
		expect(trigger.getAttribute('data-degraded')).toBe('true');
		expect(trigger.className).toContain('bg-danger-soft');
		expect(trigger.className).toContain('text-danger');
		expect(trigger.querySelector('.bg-danger')).toBeTruthy();
		expect(trigger.textContent?.trim()).toBe('1/2');

		// Single-server mode offline -> still shifts to Danger Wash and displays single-server details inside popover
		serversStore.servers = [{ ...plex, reachable: false, websocketState: 'BACKOFF' }];
		await tick();
		expect(trigger.getAttribute('data-degraded')).toBe('true');
		expect(trigger.textContent?.trim()).toBe('');
		expect(trigger.getAttribute('aria-label')).toContain('Home Plex: Offline');
		expect(within(popover).getByText('Home Plex')).toBeTruthy();
		expect(within(popover).getByText('Offline')).toBeTruthy();
	});

	it('defaults tablet (768-1023px) to collapsed rail and opens a left overlay drawer without overwriting desktop preference', async () => {
		const viewport = createViewportController(800);
		window.localStorage.setItem('miru-sidebar-collapsed', 'false');

		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		expect(sidebar.getAttribute('data-collapsed')).toBe('true');
		expect(sidebar.getAttribute('data-overlay')).toBe('false');
		expect(screen.queryByTestId('sidebar-backdrop')).toBeNull();

		// Expand opens overlay drawer, locks scroll, focuses collapse button, and leaves desktop localStorage untouched
		const expandBtn = screen.getByRole('button', { name: 'Expand sidebar' });
		await fireEvent.click(expandBtn);
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		expect(sidebar.getAttribute('data-overlay')).toBe('true');
		expect(sidebar.className).toContain('fixed');
		expect(sidebar.className).toContain('w-60');
		expect(screen.getByTestId('sidebar-backdrop')).toBeTruthy();
		expect(document.body.hasAttribute('data-scroll-locked')).toBe(true);
		expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Collapse sidebar' }));
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('false');

		// Dismiss via Escape restores focus to expand toggle and unlocks scroll
		await fireEvent.keyDown(window, { key: 'Escape' });
		expect(sidebar.getAttribute('data-collapsed')).toBe('true');
		expect(sidebar.getAttribute('data-overlay')).toBe('false');
		expect(screen.queryByTestId('sidebar-backdrop')).toBeNull();
		expect(document.body.hasAttribute('data-scroll-locked')).toBe(false);
		expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Expand sidebar' }));

		// Re-open via Ctrl+B and dismiss via backdrop click
		await fireEvent.keyDown(window, { key: 'b', ctrlKey: true });
		expect(sidebar.getAttribute('data-overlay')).toBe('true');
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('false');
		await fireEvent.click(screen.getByTestId('sidebar-backdrop'));
		expect(sidebar.getAttribute('data-overlay')).toBe('false');

		// Re-open and dismiss via collapse button (restores focus to expand toggle)
		await fireEvent.click(screen.getByRole('button', { name: 'Expand sidebar' }));
		expect(sidebar.getAttribute('data-overlay')).toBe('true');
		await fireEvent.click(screen.getByRole('button', { name: 'Collapse sidebar' }));
		expect(sidebar.getAttribute('data-overlay')).toBe('false');
		expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Expand sidebar' }));

		// Re-open and dismiss by clicking a navigation link
		await fireEvent.click(screen.getByRole('button', { name: 'Expand sidebar' }));
		expect(sidebar.getAttribute('data-overlay')).toBe('true');
		await fireEvent.click(within(screen.getByRole('navigation', { name: 'Primary navigation' })).getByRole('link', { name: 'History' }));
		expect(sidebar.getAttribute('data-overlay')).toBe('false');

		// Re-open and resize across >= 1024px -> closes overlay and restores desktop expanded preference
		await fireEvent.click(screen.getByRole('button', { name: 'Expand sidebar' }));
		expect(sidebar.getAttribute('data-overlay')).toBe('true');
		await viewport.setWidth(1280);
		expect(sidebar.getAttribute('data-overlay')).toBe('false');
		expect(sidebar.getAttribute('data-collapsed')).toBe('false');
		expect(document.body.hasAttribute('data-scroll-locked')).toBe(false);

		// On mobile (< 768px), Ctrl+B is ignored and does not mutate desktop preference
		await viewport.setWidth(390);
		await fireEvent.keyDown(window, { key: 'b', ctrlKey: true });
		expect(window.localStorage.getItem('miru-sidebar-collapsed')).toBe('false');
	});

	it('links sidebar footer Settings to /settings, collapsed avatar to /profile, and highlights active states across desktop and mobile', async () => {
		createViewportController(1280);
		render(AppShell);

		const sidebar = screen.getByTestId('app-sidebar');
		const settingsLink = within(sidebar).getByRole('link', { name: 'Settings' });
		expect(settingsLink.getAttribute('href')).toBe('/settings');
		expect(settingsLink.getAttribute('title')).toBe('Settings');
		expect(settingsLink.textContent?.trim()).toBe('Settings');
		expect(settingsLink.getAttribute('aria-current')).toBeNull();
		expect(within(sidebar).queryByRole('button', { name: /Quick preferences/i })).toBeNull();

		// Active styling on /settings in expanded sidebar and mobile bottom-nav Profile slot
		cleanup();
		(page as unknown as { url: URL }).url = new URL('http://localhost/settings');
		render(AppShell);

		const activeSidebar = screen.getByTestId('app-sidebar');
		const activeSettingsLink = within(activeSidebar).getByRole('link', { name: 'Settings' });
		expect(activeSettingsLink.getAttribute('aria-current')).toBe('page');
		expect(activeSettingsLink.className).toContain('bg-primary-soft');
		expect(activeSettingsLink.className).toContain('text-primary-text');

		const mobileProfileOnSettings = screen.getByTestId('mobile-profile-link');
		expect(mobileProfileOnSettings.getAttribute('aria-current')).toBe('true');
		expect(mobileProfileOnSettings.getAttribute('data-active')).toBe('true');

		// Collapsed icon rail exposes Settings link directly above Theme toggle, Profile avatar, and Sign Out popover
		cleanup();
		window.localStorage.setItem('miru-sidebar-collapsed', 'true');
		(page as unknown as { url: URL }).url = new URL('http://localhost/profile');
		render(AppShell);

		const collapsedSidebar = screen.getByTestId('app-sidebar');
		const collapsedSettingsLink = within(collapsedSidebar).getByRole('link', { name: 'Settings' });
		const collapsedThemeToggle = within(collapsedSidebar).getByRole('button', { name: 'Toggle color theme' });
		expect(collapsedSettingsLink.getAttribute('href')).toBe('/settings');
		expect(collapsedSettingsLink.getAttribute('title')).toBe('Settings');
		expect(collapsedSettingsLink.nextElementSibling).toBe(collapsedThemeToggle);
		expect(collapsedSettingsLink.getAttribute('aria-current')).toBeNull();

		const avatarLink = within(collapsedSidebar).getByRole('link', { name: 'Profile' });
		expect(avatarLink.getAttribute('href')).toBe('/profile');
		expect(avatarLink.getAttribute('title')).toBe('Sergiu — Profile');
		expect(avatarLink.getAttribute('aria-current')).toBe('page');
		expect(avatarLink.className).toContain('ring-primary');

		const collapsedSignOutBtn = within(collapsedSidebar).getByRole('button', { name: 'Sign out' });
		await fireEvent.click(collapsedSignOutBtn);
		expect(await screen.findByRole('dialog', { name: 'Sign out of Miru?' })).toBeTruthy();

		// Collapsed icon rail highlights Settings link when on /settings
		cleanup();
		window.localStorage.setItem('miru-sidebar-collapsed', 'true');
		(page as unknown as { url: URL }).url = new URL('http://localhost/settings');
		render(AppShell);

		const collapsedOnSettings = screen.getByTestId('app-sidebar');
		const collapsedActiveSettings = within(collapsedOnSettings).getByRole('link', { name: 'Settings' });
		expect(collapsedActiveSettings.getAttribute('aria-current')).toBe('page');
		expect(collapsedActiveSettings.className).toContain('bg-primary-soft');
		expect(collapsedActiveSettings.className).toContain('text-primary-text');
	});

	it('computes the Live sidebar badge from capability-filtered streams only', async () => {
		createViewportController(1280);
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		capabilitiesStore.reset();
		streamsStore.status = 'connected';
		streamsStore.streams = [
			{ sessionId: 'v-1', media: { mediaType: 'movie' } },
			{ sessionId: 'm-1', media: { mediaType: 'track' } },
			{ sessionId: 'tv-1', media: { mediaType: 'live_tv' } }
		] as never;

		render(AppShell);
		const sidebar = screen.getByTestId('app-sidebar');
		const liveLink = within(sidebar).getByRole('link', { name: /Live/ });
		expect(liveLink.textContent).toContain('1');
		expect(liveLink.textContent).not.toContain('3');

		// When only disabled track + live_tv streams remain, badge is hidden
		streamsStore.streams = [
			{ sessionId: 'm-1', media: { mediaType: 'track' } },
			{ sessionId: 'tv-1', media: { mediaType: 'live_tv' } }
		] as never;
		await tick();
		expect(within(sidebar).getByRole('link', { name: 'Live' }).textContent?.trim()).toBe('Live');

		// Enabling capabilities includes them in the badge count
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: true,
			liveTv: true,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		await tick();
		expect(within(sidebar).getByRole('link', { name: /Live/ }).textContent).toContain('2');

		capabilitiesStore.reset();
		streamsStore.streams = [];
		streamsStore.status = 'offline';
	});

	it('opens the Keyboard Shortcuts modal via ? key, sidebar button, and ignores ? inside text inputs', async () => {
		render(AppShell);

		// ? inside an input must not open the dialog
		const input = document.createElement('input');
		document.body.appendChild(input);
		input.focus();
		await fireEvent.keyDown(input, { key: '?' });
		expect(screen.queryByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeNull();
		input.remove();

		// Pressing ? globally opens the Keyboard Shortcuts dialog
		await fireEvent.keyDown(window, { key: '?' });
		const dialog = await screen.findByRole('dialog', { name: 'Keyboard Shortcuts' });
		expect(within(dialog).getByTestId('keyboard-shortcuts-list').textContent).toContain('Collapse or expand sidebar');

		// Pressing ? again toggles it closed
		await fireEvent.keyDown(window, { key: '?' });
		await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeNull());

		// Clicking the sidebar Keyboard shortcuts button opens it as well
		const sidebar = screen.getByTestId('app-sidebar');
		await fireEvent.click(within(sidebar).getByRole('button', { name: 'Keyboard shortcuts' }));
		const reopened = await screen.findByRole('dialog', { name: 'Keyboard Shortcuts' });
		expect(reopened).toBeTruthy();
		expect(within(reopened).getByTestId('keyboard-shortcuts-list').textContent).toContain('Ctrl');
		expect(within(reopened).getByTestId('keyboard-shortcuts-list').textContent).not.toContain('on macOS');
	});

	it('displays Command (⌘) hotkey hints instead of Ctrl on macOS platforms', async () => {
		const platformSpy = vi.spyOn(navigator, 'platform', 'get').mockReturnValue('MacIntel');
		try {
			render(AppShell);

			const toggle = screen.getByTestId('sidebar-toggle');
			expect(toggle.getAttribute('title')).toBe('Collapse sidebar (⌘B)');

			await fireEvent.keyDown(window, { key: '?' });
			const dialog = await screen.findByRole('dialog', { name: 'Keyboard Shortcuts' });
			const listText = within(dialog).getByTestId('keyboard-shortcuts-list').textContent ?? '';
			expect(listText).toContain('⌘');
			expect(listText).not.toContain('Ctrl');
		} finally {
			platformSpy.mockRestore();
		}
	});

	it('shows the Requests navigation link with pending badge for admins when request sources exist', async () => {
		clearRouteCache();
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/requests/summary') {
				return Promise.resolve({
					data: {
						hasSources: true,
						configuredSourceCount: 1,
						enabledSourceCount: 1,
						needsApproval: 4,
						inProgress: 2,
						failed: 0,
						done: 1,
						total: 7
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 200 }) });
		}) as never);

		render(AppShell);
		const sidebar = screen.getByTestId('app-sidebar');
		const requestsLink = await within(sidebar).findByRole('link', { name: /Requests/ });
		expect(requestsLink.getAttribute('href')).toBe('/requests');
		expect(requestsLink.textContent).toContain('4');

		// Non-admin users never see the Requests navigation link
		authStore.principal = {
			...authStore.principal,
			role: 'USER'
		};
		await waitFor(() => {
			expect(within(sidebar).queryByRole('link', { name: /Requests/ })).toBeNull();
		});
	});

	it('shows the Issues navigation link with open count badge strictly for admins when issue sources exist', async () => {
		clearRouteCache();
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/issues/summary') {
				return Promise.resolve({
					data: {
						hasSources: true,
						configuredSourceCount: 1,
						enabledSourceCount: 1,
						openCount: 3,
						resolvedCount: 1,
						dismissedCount: 0,
						totalCount: 4
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 200 }) });
		}) as never);

		render(AppShell);
		const sidebar = screen.getByTestId('app-sidebar');
		const issuesLink = await within(sidebar).findByRole('link', { name: /Issues/ });
		expect(issuesLink.getAttribute('href')).toBe('/issues');
		expect(issuesLink.textContent).toContain('3');

		// Non-admin users never see the Issues link and do not query summary
		getSpy.mockClear();
		authStore.principal = {
			...authStore.principal,
			role: 'USER'
		};
		await waitFor(() => {
			expect(within(sidebar).queryByRole('link', { name: /Issues/ })).toBeNull();
		});
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/admin/issues/summary', expect.anything());
	});

	it('hides the Issues navigation link for admins when hasSources is false', async () => {
		clearRouteCache();
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/issues/summary') {
				return Promise.resolve({
					data: {
						hasSources: false,
						configuredSourceCount: 0,
						enabledSourceCount: 0,
						openCount: 0,
						resolvedCount: 0,
						dismissedCount: 0,
						totalCount: 0
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 200 }) });
		}) as never);

		render(AppShell);
		const sidebar = screen.getByTestId('app-sidebar');
		await waitFor(() => {
			expect(within(sidebar).queryByRole('link', { name: /Issues/ })).toBeNull();
		});
	});
});
