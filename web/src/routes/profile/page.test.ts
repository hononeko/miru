import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	PersonalHighlightsResponse,
	PersonalRequestFunnelResponse,
	PrincipalResponse,
	WrappedPatternDto
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { themeStore } from '$stores/theme.svelte';
import ProfilePage from './+page.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

function makeHighlightsResponse(
	overrides: Partial<PersonalHighlightsResponse> = {}
): PersonalHighlightsResponse {
	return {
		window: 'evergreen',
		title: 'Highlights & Patterns',
		theme: null,
		isYearInReviewSeason: false,
		yearInReviewYear: 2025,
		patterns: [],
		computedAtMs: Date.now(),
		...overrides
	};
}

function makePersonalRequestsResponse(
	overrides: Partial<PersonalRequestFunnelResponse> = {}
): PersonalRequestFunnelResponse {
	return {
		seerrConfigured: true,
		seerrEnabled: true,
		hasAnyRequests: true,
		range: 'all',
		requestedCount: 6,
		availableCount: 5,
		pendingCount: 1,
		watchedByYouCount: 3,
		completedByYouCount: 2,
		unwatchedAvailableCount: 2,
		availableRatePercent: 83.3,
		watchedByYouRatePercent: 60.0,
		completedByYouRatePercent: 40.0,
		medianTimeToFirstPlaySec: 3_600,
		waitingToWatchTotalCount: 2,
		waitingToWatch: [
			{
				requestId: 501,
				mediaType: 'tv',
				title: 'Andor',
				year: 2022,
				is4k: false,
				serverId: 'srv-plex',
				ratingKey: 'rk-andor',
				thumbUrl: '/api/v1/media/rk-andor/thumb?serverId=srv-plex',
				requestedAtMs: Date.now() - 25 * 86_400_000,
				availableAtMs: Date.now() - 20 * 86_400_000
			}
		],
		...overrides
	};
}

const samplePatterns: WrappedPatternDto[] = [
	{
		id: 'pat-festive',
		kind: 'holiday_ritual',
		family: 'seasonal',
		theme: 'festive',
		headline: 'Festive Rewatch Ritual',
		subtitle: 'You revisited holiday favorites across December evenings.',
		metricLabel: '4 holiday films',
		surpriseScore: 94,
		mediaRef: {
			serverId: 'srv-plex',
			ratingKey: 'rk-diehard',
			mediaType: 'movie',
			title: 'Die Hard',
			year: 1988,
			mediaAvailable: true
		}
	},
	{
		id: 'pat-night-owl',
		kind: 'night_owl',
		family: 'habits',
		theme: 'halloween',
		headline: 'Late-Night Thriller Streak',
		subtitle: 'Most October sessions wrapped up after midnight.',
		metricLabel: '1:15 AM avg',
		surpriseScore: 88,
		mediaRef: null
	},
	{
		id: 'pat-third-visible',
		kind: 'favorite_decade',
		family: 'library_era',
		theme: 'spring',
		headline: 'Third Highlight Card',
		subtitle: 'Up to 3 highlights appear on Profile.',
		metricLabel: '9 plays',
		surpriseScore: 70,
		mediaRef: null
	}
];

const linkedUserPrincipal: PrincipalResponse = {
	accountId: 'acc-elena',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: ['u-plex', 'u-jelly'],
	linkedMediaUsers: [
		{ id: 'u-plex', serverId: 'srv-plex', username: 'elena', displayName: 'Elena P' },
		{ id: 'u-jelly', serverId: 'srv-jelly', username: 'elena_jf', displayName: null }
	],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: 'Elena P',
	hasCustomDisplayName: false,
	avatarUrl: '/api/v1/users/u-plex/avatar',
	hasCustomAvatar: false
};

describe('Profile Personal Hub (/profile)', () => {
	beforeEach(() => {
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		vi.spyOn(api, 'GET').mockResolvedValue(ok(makeHighlightsResponse()));
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		authStore.principal = { ...linkedUserPrincipal };
		capabilitiesStore.reset();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		cleanup();
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		capabilitiesStore.reset();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	it('renders the identity header with linked server chips, quick actions, and Explore hub cards without settings forms', async () => {
		serversStore.servers = [
			{
				id: 'srv-plex',
				slug: 'home-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jelly',
				slug: 'studio-jellyfin',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		const toggleSpy = vi.spyOn(preferencesStore, 'toggleTheme').mockResolvedValue(preferencesStore.prefs);

		render(ProfilePage);

		const header = screen.getByTestId('page-header');
		expect(within(header).getByRole('heading', { level: 1, name: 'Elena P' })).toBeTruthy();
		expect(header.textContent).toContain('@elena · Local · 2 linked profiles');

		// Linked media server chips show server names & profile names in PageHeader details
		const linkedList = within(header).getByRole('list', { name: 'Linked media server profiles' });
		expect(linkedList.textContent).toContain('PLEX · Home Plex');
		expect(linkedList.textContent).toContain('Elena P');
		expect(linkedList.textContent).toContain('JELLYFIN · Studio Jellyfin');
		expect(linkedList.textContent).toContain('elena_jf');

		const settingsLink = within(header).getByRole('link', { name: 'Settings' });
		expect(settingsLink.getAttribute('href')).toBe('/settings');

		// Mobile quick actions (theme toggle + sign-out popover) live in PageHeader actions
		await fireEvent.click(within(header).getByRole('button', { name: 'Toggle color theme' }));
		expect(toggleSpy).toHaveBeenCalledTimes(1);
		await fireEvent.click(within(header).getByRole('button', { name: 'Sign out' }));
		expect(await screen.findByRole('dialog', { name: 'Sign out of Miru?' })).toBeTruthy();

		// Forms belong to /settings, not /profile
		expect(screen.queryByRole('heading', { name: 'Display & Analytics' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Identity & Account' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Security & Session' })).toBeNull();

		// Year-round Explore your activity hub links to Year in Review and Playback History
		const explore = await screen.findByRole('region', { name: 'Explore your activity' });
		expect(within(explore).getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');
		expect(within(explore).getByRole('link', { name: /Playback History/ }).getAttribute('href')).toBe('/history');

		// ADMIN renders an Admin tag in the identity header
		cleanup();
		serversStore.reset();
		authStore.principal = {
			...linkedUserPrincipal,
			username: 'admin',
			displayName: 'Alex Admin',
			role: 'ADMIN',
			authProvider: 'OIDC',
			linkedMediaUserIds: ['u-plex'],
			linkedMediaUsers: []
		};
		render(ProfilePage);
		const adminHeader = screen.getByTestId('page-header');
		expect(within(adminHeader).getByRole('heading', { level: 1, name: 'Alex Admin' })).toBeTruthy();
		expect(Array.from(adminHeader.querySelectorAll('[data-badge="tag"]'), (t) => t.textContent?.trim())).toEqual([
			'Admin'
		]);
		expect(adminHeader.textContent).toContain('@admin · SSO · 1 linked profile');
	});

	it('renders tailored empty states and honest error recovery for linked/unlinked users and AUTH_MODE=none', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(ok(makeHighlightsResponse()));

		// 1. Linked user with empty highlights -> calm ready empty state + Explore hub links (no duplicate Settings button)
		render(ProfilePage);
		const readyEmpty = await screen.findByRole('region', { name: 'Your personal hub is ready' });
		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(screen.queryByRole('alert')).toBeNull();
		expect(within(readyEmpty).queryByRole('link', { name: /Settings/ })).toBeNull();
		const explore = screen.getByRole('region', { name: 'Explore your activity' });
		expect(within(explore).getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');
		expect(within(explore).getByRole('link', { name: /Playback History/ }).getAttribute('href')).toBe('/history');

		// 2. Unlinked regular USER -> calm unlinked empty state without firing highlights requests or showing Explore hub
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		authStore.principal = { ...linkedUserPrincipal, role: 'USER', linkedMediaUserIds: [], linkedMediaUsers: [] };
		render(ProfilePage);
		expect(getSpy).not.toHaveBeenCalled();
		const unlinkedUserEmpty = screen.getByRole('region', { name: 'Account not linked yet' });
		expect(within(unlinkedUserEmpty).queryByRole('link', { name: /Settings/ })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Explore your activity' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Manage Media Links' })).toBeNull();

		// 3. Unlinked AUTH_MODE=none persisted admin -> onboarding CTA with Manage Media Links & Account Settings
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		authStore.authMode = 'none';
		authStore.localEnabled = false;
		authStore.principal = {
			...linkedUserPrincipal,
			accountId: 'system-noauth-admin',
			username: '__miru_noauth_admin__',
			displayName: null,
			hasCustomDisplayName: false,
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		render(ProfilePage);
		expect(getSpy).not.toHaveBeenCalled();
		const header = screen.getByTestId('page-header');
		expect(within(header).getByRole('heading', { level: 1, name: 'Admin' })).toBeTruthy();
		expect(header.textContent).toContain('No-auth admin');
		expect(header.textContent).not.toContain('__miru_noauth_admin__');

		const adminEmpty = screen.getByRole('region', { name: 'Link your media server profile' });
		expect(within(adminEmpty).getByRole('button', { name: 'Manage Media Links' })).toBeTruthy();
		expect(within(adminEmpty).getByRole('link', { name: 'Account Settings' }).getAttribute('href')).toBe(
			'/settings#account'
		);

		// 3b. AUTH_MODE=none backed by a local admin record shows "Auth disabled" instead of "Local"
		cleanup();
		clearRouteCache();
		authStore.principal = {
			...linkedUserPrincipal,
			username: 'admin',
			displayName: 'Admin',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authProvider: 'LOCAL'
		};
		render(ProfilePage);
		expect(screen.getByTestId('page-header').textContent).toContain('@admin · Auth disabled');
		expect(screen.getByTestId('page-header').textContent).not.toContain('Local');

		// 4. Fetch failure -> honest error alert with Retry button that recovers on retry
		cleanup();
		clearRouteCache();
		authStore.authMode = 'local';
		authStore.principal = { ...linkedUserPrincipal };
		getSpy
			.mockRejectedValueOnce(new Error('network offline'))
			.mockResolvedValueOnce(ok(makeHighlightsResponse({ patterns: samplePatterns })));
		render(ProfilePage);
		const errorAlert = await screen.findByRole('alert');
		expect(errorAlert.textContent).toContain("Couldn't load your personal highlights");
		expect(screen.queryByRole('region', { name: 'Your personal hub is ready' })).toBeNull();

		await fireEvent.click(within(errorAlert).getByRole('button', { name: 'Retry' }));
		expect(await screen.findByRole('region', { name: /Highlights & Patterns/ })).toBeTruthy();
	});

	it('shows a loading skeleton while hub highlights are fetching', () => {
		vi.spyOn(api, 'GET').mockReturnValue(new Promise(() => {}) as never);
		render(ProfilePage);
		const loadingRegion = screen.getByRole('region', { name: 'Loading profile highlights' });
		expect(loadingRegion.getAttribute('aria-busy')).toBe('true');
		expect(screen.queryByRole('region', { name: 'Your personal hub is ready' })).toBeNull();
	});

	it('renders calendar-gated Timely Personal Highlights with seasonal or evergreen title, up to 3 patterns, and routeCache reuse', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 9, 20)); // Oct 20 (Spooky Season)
		const browserTz = Intl.DateTimeFormat().resolvedOptions().timeZone;
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'halloween',
					title: 'Spooky Season',
					theme: 'halloween',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);

		// 1. Default Auto timezone sends browser timezone to /api/v1/stats/highlights/current
		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Spooky Season/ });
		expect(region.getAttribute('data-highlights-window')).toBe('halloween');
		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', {
			params: {
				query: {
					...(browserTz ? { tz: browserTz } : {})
				}
			},
			signal: expect.any(AbortSignal)
		});

		// Renders up to 3 patterns with no Year in Review link
		expect(within(region).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(region).getByText('4 holiday films')).toBeTruthy();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
		expect(within(region).getByText('1:15 AM avg')).toBeTruthy();
		expect(within(region).getByText('Third Highlight Card')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="festive"]')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="halloween"]')).toBeTruthy();
		expect(within(region).queryByRole('link', { name: /Year in Review/ })).toBeNull();

		// 2. Revisiting /profile reuses routeCache instantly with zero extra API requests
		cleanup();
		render(ProfilePage);
		const cachedRegion = screen.getByRole('region', { name: /Spooky Season/ });
		expect(within(cachedRegion).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(1);

		// 3. Explicit timezone preference overrides browser timezone and renders evergreen Highlights & Patterns title
		cleanup();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		getSpy.mockResolvedValueOnce(
			ok(
				makeHighlightsResponse({
					window: 'evergreen',
					title: 'Highlights & Patterns',
					theme: null,
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: [samplePatterns[1]]
				})
			)
		);
		render(ProfilePage);
		const evergreenRegion = await screen.findByRole('region', { name: /Highlights & Patterns/ });
		expect(evergreenRegion.getAttribute('data-highlights-window')).toBe('evergreen');
		expect(getSpy).toHaveBeenCalledTimes(2);
		expect(getSpy).toHaveBeenLastCalledWith('/api/v1/stats/highlights/current', {
			params: {
				query: {
					tz: 'Asia/Tokyo'
				}
			},
			signal: expect.any(AbortSignal)
		});
		expect(within(evergreenRegion).queryByRole('link', { name: /Year in Review/ })).toBeNull();
	});

	it('keeps seasonal Festive Season title and up to 3 patterns during Dec 1–Jan 7 without switching to Year in Review', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 15));
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'festive',
					title: 'Festive Season',
					theme: 'festive',
					isYearInReviewSeason: true,
					yearInReviewYear: 2026,
					patterns: samplePatterns
				})
			)
		);

		render(ProfilePage);

		const region = await screen.findByRole('region', { name: 'Festive Season' });
		expect(within(region).queryByText('Year in Review')).toBeNull();
		expect(within(region).queryByText('2026')).toBeNull();
		expect(within(region).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
		expect(within(region).getByText('Third Highlight Card')).toBeTruthy();
		expect(within(region).queryByRole('link', { name: /Year in Review/ })).toBeNull();
	});

	it('opens MediaDetailsModal when clicking a surfaced pattern with mediaRef and leaves non-media patterns static', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'autumn',
					title: 'Autumn Return',
					theme: 'autumn',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'byId').mockReturnValue({
			id: 'srv-plex',
			name: 'Home Plex'
		} as never);

		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Autumn Return/ });
		const clickablePattern = within(region).getByRole('button', { name: /Festive Rewatch Ritual/ });
		await fireEvent.click(clickablePattern);

		expect(openSpy).toHaveBeenCalledWith('rk-diehard', {
			serverId: 'srv-plex',
			mediaAvailable: true,
			title: 'Die Hard',
			serverName: 'Home Plex',
			anchorEl: clickablePattern
		});

		expect(within(region).queryByRole('button', { name: /Late-Night Thriller Streak/ })).toBeNull();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
	});

	it('renders per-window Show on Live Activity restore button when dismissed and hides it when showDashboardHighlights is off', async () => {
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'halloween',
					windowKey: '2026-10:halloween',
					title: 'Spooky Season',
					theme: 'halloween',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);

		render(ProfilePage);

		const highlightsRegion = await screen.findByRole('region', { name: /Spooky Season/ });
		const restoreBtn = within(highlightsRegion).getByRole('button', { name: 'Show on Live Activity' });
		await fireEvent.click(restoreBtn);

		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
		await waitFor(() => {
			expect(within(highlightsRegion).queryByRole('button', { name: 'Show on Live Activity' })).toBeNull();
			expect(within(highlightsRegion).getByRole('status').textContent).toContain('Shown on Live Activity');
		});

		// When showDashboardHighlights preference is false, restore button stays hidden even if dismissed key exists
		cleanup();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, showDashboardHighlights: false };
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		render(ProfilePage);
		const regionWhileOff = await screen.findByRole('region', { name: /Spooky Season/ });
		expect(within(regionWhileOff).queryByRole('button', { name: 'Show on Live Activity' })).toBeNull();
	});

	it('renders Your Requests card below Highlights when Seerr is enabled, keeps mounted on empty 90d range, and opens MediaDetailsModal', async () => {
		capabilitiesStore.features = { seerrIntegration: true, tautulliCompatApi: false };
		capabilitiesStore.loaded = true;
		serversStore.servers = [
			{
				id: 'srv-plex',
				slug: 'home-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: true,
					supportsUserRoster: true,
					supportsTermination: true,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportedMediaTypes: ['movie', 'show']
				}
			}
		];

		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			opts?: { params?: { query?: { range?: string } } }
		) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: samplePatterns }));
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				const range = opts?.params?.query?.range ?? 'all';
				if (range === '90d') {
					return ok(
						makePersonalRequestsResponse({
							range: '90d',
							hasAnyRequests: true,
							requestedCount: 0,
							availableCount: 0,
							pendingCount: 0,
							watchedByYouCount: 0,
							completedByYouCount: 0,
							unwatchedAvailableCount: 0,
							availableRatePercent: null,
							watchedByYouRatePercent: null,
							completedByYouRatePercent: null,
							medianTimeToFirstPlaySec: null,
							waitingToWatchTotalCount: 0,
							waitingToWatch: []
						})
					);
				}
				return ok(makePersonalRequestsResponse());
			}
			return ok(makeHighlightsResponse());
		}) as never);

		render(ProfilePage);

		const highlightsRegion = await screen.findByRole('region', { name: /Highlights & Patterns/ });
		const requestsRegion = await screen.findByRole('region', { name: 'Your Requests' });

		expect(
			highlightsRegion.compareDocumentPosition(requestsRegion) & Node.DOCUMENT_POSITION_FOLLOWING
		).toBeTruthy();

		// Clicking a waiting TV show opens MediaDetailsModal with preferSeries: true
		const andorBtn = within(requestsRegion).getByRole('button', { name: /Andor/ });
		await fireEvent.click(andorBtn);
		expect(openModalSpy).toHaveBeenCalledWith(
			'rk-andor',
			expect.objectContaining({
				preferSeries: true,
				serverId: 'srv-plex',
				mediaAvailable: true,
				title: 'Andor',
				serverName: 'Home Plex',
				anchorEl: andorBtn
			})
		);

		// Switching to 90d with 0 requests keeps card mounted and shows quiet empty message
		await fireEvent.click(within(requestsRegion).getByRole('radio', { name: '90d' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/request-funnel/me',
				expect.objectContaining({ params: { query: { range: '90d' } } })
			);
		});
		expect(await within(requestsRegion).findByText('No requests in the last 90 days.')).toBeTruthy();
	});

	it('hides Your Requests card when Seerr feature is disabled, unconfigured, unlinked, or user has 0 all-time requests', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/request-funnel/me') {
				return ok(makePersonalRequestsResponse({ hasAnyRequests: false, requestedCount: 0, waitingToWatch: [] }));
			}
			return ok(makeHighlightsResponse());
		}) as never);

		// 1) Feature flag disabled -> never calls /api/v1/stats/request-funnel/me
		capabilitiesStore.features = { seerrIntegration: false, tautulliCompatApi: false };
		render(ProfilePage);
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', expect.anything());
		});
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/request-funnel/me', expect.anything());
		expect(screen.queryByRole('region', { name: 'Your Requests' })).toBeNull();

		// 2) Feature flag enabled but 0 all-time requests -> card collapses completely
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		capabilitiesStore.features = { seerrIntegration: true, tautulliCompatApi: false };
		render(ProfilePage);
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/request-funnel/me', expect.anything());
		});
		expect(screen.queryByRole('region', { name: 'Your Requests' })).toBeNull();

		// 3) Unlinked user -> never calls /api/v1/stats/request-funnel/me
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		authStore.principal = { ...linkedUserPrincipal, linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/request-funnel/me', expect.anything());
		expect(screen.queryByRole('region', { name: 'Your Requests' })).toBeNull();
	});
});
