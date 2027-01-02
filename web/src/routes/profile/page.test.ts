import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type {
	AccountResponse,
	PersonalHighlightsResponse,
	PersonalRequestFunnelResponse,
	PrincipalResponse,
	UserDetailResponse,
	UserSummaryDto,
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

function makeUserDetailResponse(
	overrides: Partial<UserDetailResponse> = {}
): UserDetailResponse {
	return {
		user: {
			id: 'u-plex',
			serverId: 'srv-plex',
			externalUserId: 'ext-elena',
			username: 'elena',
			displayName: 'Elena P',
			hasCustomDisplayName: false,
			avatarUrl: '/api/v1/users/u-plex/avatar',
			isAdmin: false,
			isStreaming: false,
			activeStreamCount: 0,
			totalPlays: 0,
			totalWatchDurationSec: 0,
			trackingIgnored: false
		},
		activeStreams: [],
		totalPlays: 0,
		totalWatchDurationSec: 0,
		recentPlays: [],
		topClients: [],
		topPlatforms: [],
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
		},
		libraryBreakdown: [],
		...overrides
	};
}

function mockProfileGet(options: {
	highlights?: PersonalHighlightsResponse;
	userDetail?: UserDetailResponse;
	requests?: PersonalRequestFunnelResponse;
} = {}) {
	return vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
		if (path === '/api/v1/stats/highlights/current') {
			return ok(options.highlights ?? makeHighlightsResponse());
		}
		if (path === '/api/v1/users/{id}') {
			return ok(options.userDetail ?? makeUserDetailResponse());
		}
		if (path === '/api/v1/stats/request-funnel/me') {
			return ok(options.requests ?? makePersonalRequestsResponse());
		}
		if (path === '/api/v1/auth/me/media-links/options') {
			return ok({ selfLinkLocked: false, servers: [] });
		}
		return ok(makeHighlightsResponse());
	}) as never);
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
		subtitle: 'Highlights from across your watch history.',
		metricLabel: '9 plays',
		surpriseScore: 70,
		mediaRef: null
	},
	{
		id: 'pat-fourth-visible',
		kind: 'movie_marathon',
		family: 'habits',
		theme: 'winter',
		headline: 'Fourth Highlight Card',
		subtitle: 'Profile displays every returned pattern without a 3-card cap.',
		metricLabel: '3 films in 24h',
		surpriseScore: 65,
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
		mockProfileGet();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		authStore.principal = { ...linkedUserPrincipal };
		capabilitiesStore.reset();
		serversStore.reset();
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
		serversStore.reset();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	it('renders the identity header with linked server chips, 44px separated mobile quick actions, and seasonal Explore hub cards', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 15)); // Dec 15 (in Wrapped season)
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
		expect(settingsLink.className).toContain('min-h-11');

		// F5: Mobile quick actions meet 44px target height, separate Settings+Theme left from labeled Sign out right
		const themeBtn = within(header).getByRole('button', { name: /^(Dark|Light) theme$/i });
		expect(themeBtn.className).toContain('min-h-11');
		expect(themeBtn.className).toContain('min-w-11');
		expect(themeBtn.textContent?.trim()).toMatch(/^(Dark|Light)/);
		const signOutBtn = within(header).getByRole('button', { name: 'Sign out' });
		expect(signOutBtn.className).toContain('min-h-11');
		expect(signOutBtn.className).toContain('px-3');
		expect(signOutBtn.textContent?.trim()).toBe('Sign out');
		const actionsBar = signOutBtn.parentElement;
		expect(actionsBar?.className).toContain('w-full');
		expect(actionsBar?.className).toContain('justify-between');

		await fireEvent.click(themeBtn);
		expect(toggleSpy).toHaveBeenCalledTimes(1);
		await fireEvent.click(signOutBtn);
		expect(await screen.findByRole('dialog', { name: 'Sign out of Miru?' })).toBeTruthy();

		// Forms belong to /settings, not /profile
		expect(screen.queryByRole('heading', { name: 'Display & Analytics' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Identity & Account' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Security & Session' })).toBeNull();

		// During Wrapped season (Dec 1 – Jan 7), Explore hub links to both Year in Review and Playback History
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

	it('gates the Year in Review Explore card off-season with a quiet non-interactive seasonal note', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 6, 15)); // July 15 (off-season)
		mockProfileGet();

		render(ProfilePage);

		const explore = await screen.findByRole('region', { name: 'Explore your activity' });
		expect(within(explore).queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(within(explore).getByText('Year in Review')).toBeTruthy();
		expect(within(explore).getByText('Year in Review returns December 1')).toBeTruthy();
		expect(within(explore).getByRole('link', { name: /Playback History/ }).getAttribute('href')).toBe('/history');
	});

	it('renders tailored empty states (including 0-server admin onboarding) and honest error recovery', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 15)); // Dec 15
		const getSpy = mockProfileGet();

		// 1. Linked user with empty highlights and 0 plays -> calm ready empty state + Explore hub links
		render(ProfilePage);
		const readyEmpty = await screen.findByRole('region', { name: 'Your personal hub is ready' });
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', expect.anything());
		expect(getSpy).toHaveBeenCalledWith('/api/v1/users/{id}', {
			params: { path: { id: 'acc-elena' } },
			signal: expect.any(AbortSignal)
		});
		expect(screen.queryByRole('alert')).toBeNull();
		expect(within(readyEmpty).queryByRole('link', { name: /Settings/ })).toBeNull();
		const explore = screen.getByRole('region', { name: 'Explore your activity' });
		expect(within(explore).getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');
		expect(within(explore).getByRole('link', { name: /Playback History/ }).getAttribute('href')).toBe('/history');

		// 2. Unlinked regular USER -> calm unlinked empty state with @username handoff and viewer-neutral copy
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		authStore.principal = { ...linkedUserPrincipal, role: 'USER', linkedMediaUserIds: [], linkedMediaUsers: [] };
		render(ProfilePage);
		expect(
			(getSpy.mock.calls as unknown[][]).filter(
				(call) => call[0] !== '/api/v1/auth/me/media-links/options'
			)
		).toHaveLength(0);
		const unlinkedUserEmpty = await screen.findByRole('region', { name: 'Account not linked yet' });
		await waitFor(() => {
			expect(unlinkedUserEmpty.textContent).toContain('@elena');
		});
		expect(unlinkedUserEmpty.textContent).toContain('media server profile');
		expect(unlinkedUserEmpty.textContent).not.toContain('Plex, Jellyfin, or Silo');
		expect(within(unlinkedUserEmpty).queryByRole('link', { name: /Settings/ })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Explore your activity' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Manage media links' })).toBeNull();

		// 3. Unlinked AUTH_MODE=none persisted admin with servers -> onboarding CTA with Manage media links, no duplicate Admin tag, no redundant Account Settings link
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
		expect(header.querySelectorAll('[data-badge="tag"]')).toHaveLength(0);
		expect(header.textContent).toContain('No-auth admin');
		expect(header.textContent).not.toContain('__miru_noauth_admin__');

		const adminEmpty = screen.getByRole('region', { name: 'Link your media server profile' });
		expect(adminEmpty.textContent).toContain('media server profile');
		expect(adminEmpty.textContent).not.toContain('Plex, Jellyfin, or Silo');
		expect(adminEmpty.textContent).toContain('Year in Review (Dec–Jan)');
		expect(within(adminEmpty).getByRole('button', { name: 'Manage media links' })).toBeTruthy();
		expect(within(adminEmpty).queryByRole('link', { name: 'Account Settings' })).toBeNull();

		// 3-custom. No-auth admin WITH custom display name keeps the Admin tag
		cleanup();
		clearRouteCache();
		authStore.principal = {
			...authStore.principal,
			displayName: 'Home Owner',
			hasCustomDisplayName: true
		};
		render(ProfilePage);
		const customNoAuthHeader = screen.getByTestId('page-header');
		expect(within(customNoAuthHeader).getByRole('heading', { level: 1, name: 'Home Owner' })).toBeTruthy();
		expect(
			Array.from(customNoAuthHeader.querySelectorAll('[data-badge="tag"]'), (t) => t.textContent?.trim())
		).toEqual(['Admin']);
		authStore.principal = {
			...authStore.principal,
			displayName: null,
			hasCustomDisplayName: false
		};

		// 3a. Fresh 0-server admin (serversStore.loaded && configuredServers.length === 0) sees Connect a media server first
		cleanup();
		clearRouteCache();
		serversStore.servers = [];
		serversStore.loaded = true;
		render(ProfilePage);
		const noServerCard = screen.getByRole('region', { name: 'Connect a media server first' });
		expect(noServerCard.textContent).toContain('Year in Review (Dec–Jan)');
		expect(within(noServerCard).getByRole('link', { name: 'Connect Media Server' }).getAttribute('href')).toBe(
			'/admin#servers'
		);
		expect(within(noServerCard).queryByRole('button', { name: 'Manage media links' })).toBeNull();

		// 3b. AUTH_MODE=none backed by a local admin record shows "Auth disabled" instead of "Local"
		cleanup();
		clearRouteCache();
		serversStore.reset();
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
		let highlightsAttempt = 0;
		getSpy.mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				highlightsAttempt += 1;
				if (highlightsAttempt === 1) throw new Error('network offline');
				return ok(makeHighlightsResponse({ patterns: samplePatterns }));
			}
			return ok(makeUserDetailResponse());
		}) as never);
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

	it('renders calendar-gated Timely Personal Highlights with all returned patterns and routeCache reuse', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 9, 20)); // Oct 20 (Spooky Season)
		const browserTz = Intl.DateTimeFormat().resolvedOptions().timeZone;
		let highlightsCalls = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				highlightsCalls += 1;
				if (highlightsCalls === 1) {
					return ok(
						makeHighlightsResponse({
							window: 'halloween',
							title: 'Spooky Season',
							theme: 'halloween',
							isYearInReviewSeason: false,
							yearInReviewYear: 2025,
							patterns: samplePatterns
						})
					);
				}
				return ok(
					makeHighlightsResponse({
						window: 'evergreen',
						title: 'Highlights & Patterns',
						theme: null,
						isYearInReviewSeason: false,
						yearInReviewYear: 2025,
						patterns: [samplePatterns[1]]
					})
				);
			}
			return ok(makeUserDetailResponse());
		}) as never);

		// 1. Default Auto timezone sends browser timezone to /api/v1/stats/highlights/current
		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Spooky Season/ });
		expect(region.getAttribute('data-highlights-window')).toBe('halloween');
		expect(region.textContent).toContain('Seasonal watch patterns for October');
		expect(highlightsCalls).toBe(1);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', {
			params: {
				query: {
					...(browserTz ? { tz: browserTz } : {})
				}
			},
			signal: expect.any(AbortSignal)
		});

		// F6: Renders ALL 4 returned patterns (no 3-card cap) with no Year in Review link inside Highlights
		expect(within(region).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(region).getByText('4 holiday films')).toBeTruthy();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
		expect(within(region).getByText('1:15 AM avg')).toBeTruthy();
		expect(within(region).getByText('Third Highlight Card')).toBeTruthy();
		expect(within(region).getByText('Fourth Highlight Card')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="festive"]')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="halloween"]')).toBeTruthy();
		expect(within(region).queryByRole('link', { name: /Year in Review/ })).toBeNull();

		// 2. Revisiting /profile reuses routeCache instantly with zero extra API requests
		const totalCallsAfterFirstVisit = getSpy.mock.calls.length;
		cleanup();
		render(ProfilePage);
		const cachedRegion = screen.getByRole('region', { name: /Spooky Season/ });
		expect(within(cachedRegion).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(cachedRegion).getByText('Fourth Highlight Card')).toBeTruthy();
		expect(getSpy.mock.calls.length).toBe(totalCallsAfterFirstVisit);

		// 3. Explicit timezone preference overrides browser timezone and renders evergreen Highlights & Patterns title
		cleanup();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		render(ProfilePage);
		const evergreenRegion = await screen.findByRole('region', { name: /Highlights & Patterns/ });
		expect(evergreenRegion.getAttribute('data-highlights-window')).toBe('evergreen');
		expect(evergreenRegion.textContent).toContain('Highlights from your watch history');
		expect(highlightsCalls).toBe(2);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', {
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
			const pill = within(highlightsRegion).getByRole('status');
			expect(pill.textContent).toContain('Shown on Live Activity');
			expect(pill.className).toContain('h-8');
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
					supportsMediaDetails: true,
					supportsPlaybackProgress: true,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'show'],
					historyExportMode: 'PER_PLAY_LOG'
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

	it('isolates Highlights and Your Requests errors per section and reserves the combined hub alert for dual failure', async () => {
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

		// 1. Partial failure: Highlights succeeds, Requests fails -> Highlights stays visible + independent Requests alert & retry
		let requestsFail = true;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: samplePatterns.slice(0, 2) }));
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				if (requestsFail) {
					throw new MiruApiError(503, { detail: 'Seerr unreachable' });
				}
				return ok(makePersonalRequestsResponse());
			}
			return ok(makeUserDetailResponse());
		}) as never);

		render(ProfilePage);
		expect(await screen.findByRole('region', { name: /Highlights & Patterns/ })).toBeTruthy();
		const reqErrorAlert = await screen.findByRole('alert');
		expect(reqErrorAlert.textContent).toContain("Couldn't load your requests");
		expect(reqErrorAlert.textContent).toContain('Seerr unreachable');
		expect(reqErrorAlert.textContent).not.toContain("Couldn't load your personal highlights");

		requestsFail = false;
		await fireEvent.click(within(reqErrorAlert).getByRole('button', { name: 'Retry' }));
		expect(await screen.findByRole('region', { name: 'Your Requests' })).toBeTruthy();

		// 2. Partial failure: Highlights fails, Requests succeeds -> Requests stays visible + independent Highlights alert & retry
		cleanup();
		clearRouteCache();
		let highlightsFail = true;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				if (highlightsFail) {
					throw new MiruApiError(503, { detail: 'Highlights timeout' });
				}
				return ok(makeHighlightsResponse({ patterns: samplePatterns.slice(0, 2) }));
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				return ok(makePersonalRequestsResponse());
			}
			return ok(makeUserDetailResponse());
		}) as never);

		render(ProfilePage);
		expect(await screen.findByRole('region', { name: 'Your Requests' })).toBeTruthy();
		const hlErrorAlert = await screen.findByRole('alert');
		expect(hlErrorAlert.textContent).toContain("Couldn't load your personal highlights");
		expect(hlErrorAlert.textContent).toContain('Highlights timeout');

		highlightsFail = false;
		await fireEvent.click(within(hlErrorAlert).getByRole('button', { name: 'Retry' }));
		expect(await screen.findByRole('region', { name: /Highlights & Patterns/ })).toBeTruthy();

		// 3. Seerr-only failure when Highlights has 0 patterns -> never mislabeled as Highlights error
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: [] }));
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				throw new Error('Seerr timeout');
			}
			return ok(makeUserDetailResponse());
		}) as never);

		render(ProfilePage);
		const seerrOnlyAlert = await screen.findByRole('alert');
		expect(seerrOnlyAlert.textContent).toContain("Couldn't load your requests");
		expect(seerrOnlyAlert.textContent).not.toContain("Couldn't load your personal highlights");
		expect(screen.queryByRole('region', { name: 'Your personal hub is ready' })).toBeNull();

		// 4. Dual failure (both Highlights and Requests fail) -> single combined hub alert whose Retry refetches both
		cleanup();
		clearRouteCache();
		let bothFail = true;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				if (bothFail) {
					throw new MiruApiError(503, { detail: 'Highlights down' });
				}
				return ok(makeHighlightsResponse({ patterns: samplePatterns.slice(0, 1) }));
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				if (bothFail) {
					throw new MiruApiError(503, { detail: 'Seerr down' });
				}
				return ok(makePersonalRequestsResponse());
			}
			return ok(makeUserDetailResponse());
		}) as never);

		render(ProfilePage);
		const alerts = await screen.findAllByRole('alert');
		expect(alerts).toHaveLength(1);
		expect(alerts[0].textContent).toContain("Couldn't load your personal hub");
		expect(alerts[0].textContent).toContain('Highlights down');
		expect(alerts[0].textContent).toContain('Seerr down');

		bothFail = false;
		await fireEvent.click(within(alerts[0]).getByRole('button', { name: 'Retry' }));
		expect(await screen.findByRole('region', { name: /Highlights & Patterns/ })).toBeTruthy();
		expect(await screen.findByRole('region', { name: 'Your Requests' })).toBeTruthy();
	});

	it('renders a compact personal watch-pulse summary for linked accounts and opens MediaDetailsModal on Last watched click', async () => {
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
		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		mockProfileGet({
			highlights: makeHighlightsResponse({ patterns: samplePatterns }),
			userDetail: makeUserDetailResponse({
				totalPlays: 142,
				totalWatchDurationSec: 36_000,
				recentPlays: [
					{
						id: 'play-1',
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						ratingKey: 'rk-dune',
						mediaType: 'movie',
						title: 'Dune: Part Two',
						year: 2024,
						thumbUrl: '/api/v1/media/rk-dune/thumb?serverId=srv-plex',
						durationMs: 9_960_000,
						viewOffsetMs: 9_960_000,
						watchedDurationSec: 9_960,
						pausedDurationSec: 0,
						completionPercent: 100,
						isWatched: true,
						streamDecision: 'direct_play',
						hwTranscode: false,
						startedAtMs: Date.now() - 3_600_000,
						stoppedAtMs: Date.now() - 1_800_000,
						mediaAvailable: true
					}
				]
			})
		});

		render(ProfilePage);

		const pulse = await screen.findByRole('region', { name: 'Your watch pulse' });
		expect(pulse.textContent).toContain('All-time plays');
		expect(pulse.textContent).toContain('142');
		expect(pulse.textContent).toContain('Watch time');
		expect(pulse.textContent).toContain('10h');
		expect(pulse.textContent).toContain('PLEX');

		const lastWatchedBtn = within(pulse).getByRole('button', { name: /Dune: Part Two/ });
		await fireEvent.click(lastWatchedBtn);
		expect(openModalSpy).toHaveBeenCalledWith('rk-dune', {
			serverId: 'srv-plex',
			mediaAvailable: true,
			title: 'Dune: Part Two',
			serverName: 'Home Plex',
			anchorEl: lastWatchedBtn
		});
	});

	it('keeps Manage Media Links loading until both API data and ManageAccountSheet load, and surfaces load errors', async () => {
		authStore.principal = {
			...linkedUserPrincipal,
			accountId: 'acc-admin',
			username: 'admin',
			displayName: 'Alex Admin',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			linkedMediaUsers: []
		};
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
			}
		];
		serversStore.loaded = true;

		let resolveAccounts!: (value: unknown) => void;
		const accountsPromise = new Promise((resolve) => {
			resolveAccounts = resolve;
		});
		const selfAccount: AccountResponse = {
			id: 'acc-admin',
			username: 'admin',
			displayName: 'Alex Admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: Date.now(),
			updatedAtMs: Date.now()
		};
		const syncedUsers: UserSummaryDto[] = [
			{
				id: 'u-plex',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				externalUserId: 'ext-1',
				username: 'alex',
				displayName: 'Alex',
				hasCustomDisplayName: false,
				isAdmin: true,
				isStreaming: false,
				activeStreamCount: 0,
				totalPlays: 5,
				totalWatchDurationSec: 3_600,
				trackingIgnored: false
			}
		];

		// 1. Failure surfaces error banner and clears Loading… state
		vi.spyOn(api, 'GET').mockRejectedValueOnce(new Error('accounts load failed'));
		render(ProfilePage);

		const manageBtn = screen.getByRole('button', { name: 'Manage media links' });
		await fireEvent.click(manageBtn);
		const errBanner = await screen.findByRole('alert');
		expect(errBanner.textContent).toContain('Failed to load media server users');
		expect((manageBtn as HTMLButtonElement).disabled).toBe(false);

		// 2. Success awaits Promise.all (API + lazy sheet import) before clearing Loading… and opening linksOnly sheet
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/accounts') {
				return accountsPromise;
			}
			if (path === '/api/v1/users') {
				return ok({ users: syncedUsers });
			}
			return ok(makeHighlightsResponse());
		}) as never);

		await fireEvent.click(manageBtn);
		expect((manageBtn as HTMLButtonElement).disabled).toBe(true);
		expect(manageBtn.textContent).toContain('Loading…');

		resolveAccounts(ok({ accounts: [selfAccount], emailLinkingEnabled: false }));

		const dialog = await screen.findByRole('dialog');
		expect(within(dialog).getByRole('heading', { name: 'Manage Media Links' })).toBeTruthy();
		expect(within(dialog).queryByRole('tablist')).toBeNull();
		await waitFor(() => {
			expect((manageBtn as HTMLButtonElement).disabled).toBe(false);
		});

		// 3. F8: Saving links shows polite status banner, calls refreshPrincipal once (from sheet only), and closes without waiting on query invalidation
		const refreshSpy = vi.spyOn(authStore, 'refreshPrincipal').mockResolvedValue(null);
		vi.spyOn(api, 'PUT').mockResolvedValue(
			ok({ ...selfAccount, linkedMediaUserIds: ['u-plex'], updatedAtMs: Date.now() })
		);
		const userCard = within(dialog)
			.getAllByRole('button')
			.find((b) => b.hasAttribute('aria-pressed')) as HTMLButtonElement;
		await fireEvent.click(userCard);
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Save media links' }));

		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
		});
		expect(refreshSpy).toHaveBeenCalledTimes(1);
		const confirmation = screen.getByRole('status');
		expect(confirmation.textContent).toContain('Linked 1 media server profile.');
		await fireEvent.click(within(confirmation).getByRole('button', { name: 'Dismiss confirmation' }));
		expect(screen.queryByRole('status')).toBeNull();
	});

	it('gates hub empty state on capabilitiesStore readiness and renders independent Highlights and Requests skeletons (F7)', async () => {
		capabilitiesStore.loading = true;
		capabilitiesStore.loaded = false;

		let resolveRequests!: (value: unknown) => void;
		const requestsPromise = new Promise((resolve) => {
			resolveRequests = resolve;
		});

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: [] }));
			}
			if (path === '/api/v1/users/{id}') {
				return ok(makeUserDetailResponse());
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				return requestsPromise;
			}
			return ok(makeHighlightsResponse());
		}) as never);

		render(ProfilePage);

		// While capabilitiesStore is still loading, empty highlights must NOT flicker "Your personal hub is ready"
		await waitFor(() => {
			expect(screen.queryByRole('region', { name: 'Loading profile highlights' })).toBeNull();
		});
		expect(screen.queryByRole('region', { name: 'Your personal hub is ready' })).toBeNull();

		// When capabilities resolves with Seerr enabled, independent Requests skeleton renders while waiting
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
		capabilitiesStore.loading = false;

		const requestsSkeleton = await screen.findByRole('region', { name: 'Loading your requests' });
		expect(requestsSkeleton.getAttribute('aria-busy')).toBe('true');
		expect(screen.queryByRole('region', { name: 'Your personal hub is ready' })).toBeNull();

		resolveRequests(ok(makePersonalRequestsResponse()));
		expect(await screen.findByRole('region', { name: 'Your Requests' })).toBeTruthy();
		expect(screen.queryByRole('region', { name: 'Loading your requests' })).toBeNull();
	});

	it('expands Waiting to watch via limit=100 when clicking Show all and collapses back with Show fewer (F10)', async () => {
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

		const sixItems = Array.from({ length: 6 }, (_, i) => ({
			requestId: 500 + i,
			mediaType: 'movie' as const,
			title: `Waiting Movie ${i + 1}`,
			year: 2024,
			is4k: false,
			serverId: 'srv-plex',
			ratingKey: `rk-m-${i + 1}`,
			thumbUrl: null,
			requestedAtMs: Date.now() - (30 - i) * 86_400_000,
			availableAtMs: Date.now() - (20 - i) * 86_400_000
		}));

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			opts?: { params?: { query?: { range?: string; limit?: number } } }
		) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: [] }));
			}
			if (path === '/api/v1/users/{id}') {
				return ok(makeUserDetailResponse());
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				const limit = opts?.params?.query?.limit ?? 5;
				return ok(
					makePersonalRequestsResponse({
						waitingToWatchTotalCount: 6,
						waitingToWatch: sixItems.slice(0, limit)
					})
				);
			}
			return ok(makeHighlightsResponse());
		}) as never);

		render(ProfilePage);

		const requestsRegion = await screen.findByRole('region', { name: 'Your Requests' });
		expect(within(requestsRegion).queryByText('Waiting Movie 6')).toBeNull();

		await fireEvent.click(within(requestsRegion).getByRole('button', { name: 'Show all (6)' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/request-funnel/me',
				expect.objectContaining({ params: { query: { range: 'all', limit: 100 } } })
			);
		});
		expect(await within(requestsRegion).findByText('Waiting Movie 6')).toBeTruthy();

		await fireEvent.click(within(requestsRegion).getByRole('button', { name: 'Show fewer' }));
		await waitFor(() => {
			expect(within(requestsRegion).queryByText('Waiting Movie 6')).toBeNull();
		});
	});

	it('loads Your Requests and shows source badge when Silo supportsMediaRequests even if Seerr feature flag is disabled', async () => {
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
		serversStore.servers = [
			{
				id: 'srv-silo',
				slug: 'home-silo',
				name: 'Home Silo',
				serverType: 'silo',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: {
					supportsLibraries: false,
					supportsLibraryAccess: false,
					supportsUserRoster: true,
					supportsTermination: false,
					supportsRealtime: false,
					supportsDeepLinks: true,
					supportsMediaChildren: false,
					supportsMediaDetails: false,
					supportsPlaybackProgress: false,
					supportsUserIdentity: true,
					supportsMediaRequests: true,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'show'],
					historyExportMode: 'NONE'
				}
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/stats/highlights/current') {
				return ok(makeHighlightsResponse({ patterns: [] }));
			}
			if (path === '/api/v1/users/{id}') {
				return ok(makeUserDetailResponse());
			}
			if (path === '/api/v1/stats/request-funnel/me') {
				return ok(
					makePersonalRequestsResponse({
						waitingToWatchTotalCount: 1,
						waitingToWatch: [
							{
								requestId: 777,
								id: 'silo-srv-silo-req-777',
								sourceType: 'silo',
								sourceName: 'Home Silo',
								mediaType: 'movie',
								title: 'Past Lives',
								year: 2023,
								is4k: false,
								serverId: 'srv-plex',
								ratingKey: 'rk-777',
								thumbUrl: null,
								requestedAtMs: Date.now() - 86_400_000 * 5,
								availableAtMs: Date.now() - 86_400_000 * 2
							}
						]
					})
				);
			}
			return ok(makeHighlightsResponse());
		}) as never);

		render(ProfilePage);

		const requestsRegion = await screen.findByRole('region', { name: 'Your Requests' });
		expect(within(requestsRegion).getByText('Past Lives')).toBeTruthy();
		expect(within(requestsRegion).getByText('Home Silo')).toBeTruthy();
	});

	it('offers primary Link a media server CTA on /profile for unlinked viewers when opt-in servers exist', async () => {
		authStore.principal = {
			...linkedUserPrincipal,
			role: 'USER',
			linkedMediaUserIds: [],
			linkedMediaUsers: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/auth/me/media-links/options') {
				return ok({
					selfLinkLocked: false,
					servers: [
						{
							serverId: 'srv-plex',
							serverSlug: 'home-plex',
							serverName: 'Home Plex',
							serverType: 'plex',
							flowType: 'PLEX_PIN_OAUTH'
						}
					]
				});
			}
			return ok(makeHighlightsResponse());
		}) as never);
		vi.spyOn(api, 'POST').mockResolvedValue(
			ok({
				attemptId: 'att-profile-1',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				flowType: 'PLEX_PIN_OAUTH',
				authUrl: 'https://app.plex.tv/auth#?code=PROFILEPIN',
				expiresAtMs: Date.now() + 180_000,
				pollIntervalSeconds: 2
			})
		);
		vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));

		render(ProfilePage);

		const cta = await screen.findByRole('button', { name: 'Link a media server' });
		expect(screen.getByText(/Plex Managed Home profiles/i)).toBeTruthy();
		await fireEvent.click(cta);
		expect(await screen.findByRole('link', { name: 'Sign in with Plex' })).toBeTruthy();
	});

	it('offers Link another server CTA in /profile header details for linked viewers with unlinked opt-in servers', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/auth/me/media-links/options') {
				return ok({
					selfLinkLocked: false,
					servers: [
						{
							serverId: 'srv-jf-2',
							serverSlug: 'anime-jf',
							serverName: 'Anime Jellyfin',
							serverType: 'jellyfin',
							flowType: 'QUICK_CONNECT'
						}
					]
				});
			}
			if (path === '/api/v1/users/{id}') {
				return ok(makeUserDetailResponse());
			}
			return ok(makeHighlightsResponse());
		}) as never);
		vi.spyOn(api, 'POST').mockResolvedValue(
			ok({
				attemptId: 'att-profile-more',
				serverId: 'srv-jf-2',
				serverName: 'Anime Jellyfin',
				serverType: 'jellyfin',
				flowType: 'QUICK_CONNECT',
				code: '334455',
				expiresAtMs: Date.now() + 180_000,
				pollIntervalSeconds: 2
			})
		);
		vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));

		render(ProfilePage);

		const linkMoreBtn = await screen.findByRole('button', { name: 'Link another server' });
		await fireEvent.click(linkMoreBtn);
		expect(await screen.findByTestId('self-link-qc-code')).toBeTruthy();
	});

	it('waits for in-flight initial preferences load before fetching highlights (DF-M7)', async () => {
		preferencesStore.loadedAccountId = null;
		preferencesStore.loading = true;
		preferencesStore.loadFailed = false;

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/users/{id}') {
				return ok(makeUserDetailResponse());
			}
			return ok(makeHighlightsResponse({ patterns: samplePatterns.slice(0, 1) }));
		}) as never);

		render(ProfilePage);
		await new Promise((r) => setTimeout(r, 15));
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/stats/highlights/current', expect.anything());

		// Preferences finish loading with user's configured timezone -> fetches exactly once with that tz
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		preferencesStore.loadedAccountId = linkedUserPrincipal.accountId;
		preferencesStore.loading = false;

		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/highlights/current',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ tz: 'Asia/Tokyo' })
					})
				})
			);
		});
		const highlightCalls = (getSpy.mock.calls as unknown as Array<[string]>).filter(
			([p]) => p === '/api/v1/stats/highlights/current'
		);
		expect(highlightCalls).toHaveLength(1);
	});
});
