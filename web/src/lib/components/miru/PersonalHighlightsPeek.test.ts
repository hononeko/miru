import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { PersonalHighlightsResponse, PrincipalResponse, WrappedPatternDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import {
	buildPersonalHighlightsCacheKey,
	HIGHLIGHTS_DISMISSED_STORAGE_KEY
} from '$lib/wrappedHighlights';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import PersonalHighlightsPeek from './PersonalHighlightsPeek.svelte';

const linkedPrincipal: PrincipalResponse = {
	accountId: 'acc-viewer',
	username: 'alice',
	displayName: 'Alice',
	email: 'alice@example.com',
	role: 'USER',
	authProvider: 'LOCAL',
	authSource: 'SESSION_COOKIE',
	linkedMediaUserIds: ['u-alice'],
	avatarUrl: null,
	hasCustomAvatar: false,
	hasCustomDisplayName: false
};

const samplePatterns: WrappedPatternDto[] = [
	{
		id: 'seasonal:halloween_ritual',
		kind: 'timely_halloween_ritual',
		family: 'seasonal',
		theme: 'halloween',
		eyebrow: 'October Ritual',
		surpriseScore: 0.94,
		headline: 'Spooky Rewatch: The Thing',
		subtitle: 'Returned to John Carpenter’s classic in late October',
		metricLabel: '3rd October',
		mediaRef: {
			serverId: 'srv-plex',
			ratingKey: 'rk-thing',
			mediaType: 'movie',
			title: 'The Thing',
			year: 1982,
			thumbUrl: '/api/v1/media/rk-thing/thumb',
			thumbPath: '/library/metadata/rk-thing/thumb/1',
			mediaAvailable: true
		}
	},
	{
		id: 'habits:all_time_milestone',
		kind: 'all_time_milestone',
		family: 'habits',
		theme: null,
		eyebrow: 'Milestone',
		surpriseScore: 0.88,
		headline: '500 Plays Reached',
		subtitle: 'Crossed 500 completed plays across your servers',
		metricLabel: '500 plays',
		mediaRef: null
	},
	{
		id: 'telemetry:cinema_4k_ratio',
		kind: 'cinema_4k_ratio',
		family: 'telemetry',
		theme: null,
		eyebrow: null,
		surpriseScore: 0.81,
		headline: '4K Cinema Habit',
		subtitle: 'Most recent movie nights streamed in 4K HDR',
		metricLabel: '78% 4K',
		mediaRef: null
	},
	{
		id: 'habits:fourth_trimmed',
		kind: 'night_owl',
		family: 'habits',
		theme: null,
		eyebrow: 'Night Owl',
		surpriseScore: 0.72,
		headline: 'Fourth Card Trimmed',
		subtitle: 'Should not appear because peek caps at 3 cards',
		metricLabel: '2:15 AM',
		mediaRef: null
	}
];

function makeHighlights(
	overrides: Partial<PersonalHighlightsResponse> = {}
): PersonalHighlightsResponse {
	return {
		window: 'halloween',
		windowKey: '2026-10:halloween',
		title: 'Spooky Season',
		theme: 'halloween',
		isYearInReviewSeason: false,
		yearInReviewYear: 2025,
		patterns: samplePatterns,
		computedAtMs: Date.now(),
		...overrides
	};
}

function ok<T>(data: T) {
	return { data, response: new Response(null, { status: 200 }) } as never;
}

describe('PersonalHighlightsPeek', () => {
	beforeEach(() => {
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = { ...linkedPrincipal };
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			showDashboardHighlights: true,
			timeZone: 'America/New_York'
		};
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		authStore.principal = null;
	});

	it('renders up to 3 cards with mini-poster, per-kind icon fallback, uppercase heading eyebrows, and opens MediaDetailsModal on click', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(makeHighlights()));
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'byId').mockReturnValue({
			id: 'srv-plex',
			name: 'Home Plex'
		} as never);

		render(PersonalHighlightsPeek, { selectedServerId: null });

		const region = await screen.findByRole('region', { name: 'Spooky Season' });
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', {
			params: { query: { tz: 'America/New_York' } },
			signal: expect.any(AbortSignal)
		});
		expect(within(region).getByRole('link', { name: /View in Profile/ }).getAttribute('href')).toBe(
			'/profile'
		);

		// Caps at 3 cards
		expect(within(region).getByText('Spooky Rewatch: The Thing')).toBeTruthy();
		expect(within(region).getByText('500 Plays Reached')).toBeTruthy();
		expect(within(region).getByText('4K Cinema Habit')).toBeTruthy();
		expect(within(region).queryByText('Fourth Card Trimmed')).toBeNull();

		// Eyebrows (explicit + fallback from kind)
		expect(within(region).getByText('October Ritual')).toBeTruthy();
		expect(within(region).getByText('Milestone')).toBeTruthy();
		expect(within(region).getByText('4K Cinema')).toBeTruthy();

		// Mini-poster rendered for mediaRef with thumbUrl/thumbPath
		const posterImg = region.querySelector('img[src="/api/v1/media/rk-thing/thumb?serverId=srv-plex&w=160"]');
		expect(posterImg).toBeTruthy();

		// Per-kind icons rendered for non-poster cards
		expect(region.querySelector('[data-pattern-icon="trophy"]')).toBeTruthy();
		expect(region.querySelector('[data-pattern-icon="tv"]')).toBeTruthy();

		// Clicking mediaRef card opens MediaDetailsModal
		const clickable = within(region).getByRole('button', { name: /Spooky Rewatch: The Thing/ });
		await fireEvent.click(clickable);
		expect(openSpy).toHaveBeenCalledWith('rk-thing', {
			serverId: 'srv-plex',
			mediaAvailable: true,
			title: 'The Thing',
			serverName: 'Home Plex',
			anchorEl: clickable
		});
	});

	it('hides cleanly when single-server filtered, unlinked, AUTH_MODE=none, empty, or fetch fails', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(ok(makeHighlights()));

		// Single-server filter hides without fetching
		const { unmount } = render(PersonalHighlightsPeek, { selectedServerId: 'srv-plex' });
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();
		unmount();

		// Unlinked user hides without fetching
		authStore.principal = { ...linkedPrincipal, linkedMediaUserIds: [] };
		render(PersonalHighlightsPeek, { selectedServerId: null });
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();
		cleanup();

		// AUTH_MODE=none: unlinked no-auth admin hides without fetching, while linked no-auth admin fetches normally
		authStore.authMode = 'none';
		authStore.principal = {
			...linkedPrincipal,
			accountId: 'system-noauth-admin',
			username: '__miru_noauth_admin__',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		render(PersonalHighlightsPeek, { selectedServerId: null });
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();
		cleanup();

		authStore.principal = {
			...authStore.principal,
			linkedMediaUserIds: ['u-plex-1']
		};
		getSpy.mockResolvedValueOnce(ok(makeHighlights()));
		render(PersonalHighlightsPeek, { selectedServerId: null });
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(1));
		expect(await screen.findByTestId('personal-highlights-peek')).toBeTruthy();
		cleanup();
		clearRouteCache();
		getSpy.mockClear();

		// Empty patterns hides cleanly
		authStore.authMode = 'local';
		getSpy.mockResolvedValueOnce(ok(makeHighlights({ patterns: [] })));
		render(PersonalHighlightsPeek, { selectedServerId: null });
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(1));
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		cleanup();

		// Fetch failure hides quietly with zero alert banners
		clearRouteCache();
		getSpy.mockRejectedValueOnce(new Error('offline'));
		render(PersonalHighlightsPeek, { selectedServerId: null });
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(2));
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(screen.queryByRole('alert')).toBeNull();
	});

	it('persists per-window dismiss in localStorage and reappears when a new windowKey arrives', async () => {
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValueOnce(
				ok(makeHighlights({ window: 'evergreen', windowKey: '2026-04:evergreen', title: 'Highlights & Patterns', theme: null }))
			);

		render(PersonalHighlightsPeek, { selectedServerId: null });
		const region = await screen.findByRole('region', { name: 'Highlights & Patterns' });

		const dismissBtn = within(region).getByRole('button', { name: 'Dismiss highlights' });
		expect(dismissBtn.getAttribute('title')).toBe('Hide for this period (restore anytime in Profile)');
		expect(dismissBtn.className).toContain('h-11');
		expect(dismissBtn.className).toContain('w-11');
		expect(dismissBtn.className).toContain('sm:h-8');
		expect(dismissBtn.className).toContain('sm:w-8');
		await fireEvent.click(dismissBtn);
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBe('2026-04:evergreen');
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();

		// Inline undo strip restores highlights and clears localStorage (with 44px mobile touch targets)
		const undoStrip = screen.getByTestId('personal-highlights-undo');
		expect(undoStrip.textContent).toContain('Restore anytime in');
		const undoBtn = within(undoStrip).getByRole('button', { name: 'Undo' });
		expect(undoBtn.className).toContain('min-h-11');
		expect(undoBtn.className).toContain('sm:min-h-8');
		const closeUndoBtn = within(undoStrip).getByRole('button', { name: 'Close undo notice' });
		expect(closeUndoBtn.className).toContain('h-11');
		expect(closeUndoBtn.className).toContain('w-11');
		expect(closeUndoBtn.className).toContain('sm:h-8');
		expect(closeUndoBtn.className).toContain('sm:w-8');
		await fireEvent.click(undoBtn);
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
		const restored = await screen.findByRole('region', { name: 'Highlights & Patterns' });
		expect(within(restored).getByText('Personal')).toBeTruthy();

		// Dismiss again and verify remount stays dismissed without undo bar
		await fireEvent.click(within(restored).getByRole('button', { name: 'Dismiss highlights' }));
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBe('2026-04:evergreen');
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();

		// Re-mounting during the same window stays dismissed (reuses routeCache)
		cleanup();
		render(PersonalHighlightsPeek, { selectedServerId: null });
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(screen.queryByTestId('personal-highlights-undo')).toBeNull();

		// When a new windowKey arrives, the peek automatically reappears
		cleanup();
		clearRouteCache();
		getSpy.mockResolvedValueOnce(
			ok(makeHighlights({ window: 'halloween', windowKey: '2026-10:halloween', title: 'Spooky Season' }))
		);
		render(PersonalHighlightsPeek, { selectedServerId: null });
		expect(await screen.findByRole('region', { name: 'Spooky Season' })).toBeTruthy();
	});

	it('keeps seasonal highlights title and Profile link even during Dec 1 – Jan 7 (separate from Year in Review) and shares routeCache key with /profile', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makeHighlights({
					window: 'festive',
					windowKey: '2026:festive',
					title: 'Festive Season',
					theme: 'festive',
					isYearInReviewSeason: true,
					yearInReviewYear: 2026
				})
			)
		);

		render(PersonalHighlightsPeek, { selectedServerId: null });

		const region = await screen.findByRole('region', { name: 'Festive Season' });
		expect(within(region).queryByText('Year in Review')).toBeNull();
		expect(within(region).queryByText('2026')).toBeNull();
		const cta = within(region).getByRole('link', { name: /View in Profile/ });
		expect(cta.getAttribute('href')).toBe('/profile');

		// Verify exact shared routeCache key format
		expect(buildPersonalHighlightsCacheKey('acc-viewer', 'America/New_York')).toBe(
			'highlights:current:acc-viewer:America/New_York'
		);
	});

	it('suppresses card eyebrows that duplicate the section title', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makeHighlights({
					window: 'festive',
					windowKey: '2026:festive',
					title: 'Festive Season',
					theme: 'festive',
					patterns: [
						{
							...samplePatterns[0],
							eyebrow: 'Festive Season',
							headline: 'Holiday Classic'
						},
						samplePatterns[1]
					]
				})
			)
		);

		render(PersonalHighlightsPeek, { selectedServerId: null });

		const region = await screen.findByRole('region', { name: 'Festive Season' });
		expect(within(region).getAllByText('Festive Season')).toHaveLength(1);
		expect(within(region).getByText('Milestone')).toBeTruthy();
	});

	it('stays hidden when showDashboardHighlights preference is false even if not per-window dismissed, and reappears when re-enabled', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(ok(makeHighlights()));
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			showDashboardHighlights: false
		};

		render(PersonalHighlightsPeek, { selectedServerId: null });
		expect(screen.queryByTestId('personal-highlights-peek')).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();

		preferencesStore.prefs = {
			...preferencesStore.prefs,
			showDashboardHighlights: true
		};
		expect(await screen.findByRole('region', { name: 'Spooky Season' })).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(1);
	});
});
