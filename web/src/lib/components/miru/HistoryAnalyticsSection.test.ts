import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import HistoryAnalyticsSection from './HistoryAnalyticsSection.svelte';

const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) }) as never;

describe('HistoryAnalyticsSection uncontrolled range cold-load protection', () => {
	beforeEach(() => {
		clearRouteCache();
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
		preferencesStore.clearLoadedAccount();

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return ok({
					range: '30d',
					metric: 'plays',
					totalPlays: 10,
					totalWatchDurationSec: 3600,
					uniqueUsers: 2,
					uniqueMedia: 5,
					directPlayPercent: 80,
					transcodePercent: 20,
					daily: []
				});
			}
			if (url === '/api/v1/stats/clients') {
				return ok({
					range: '30d',
					metric: 'plays',
					totalPlays: 10,
					players: [],
					platforms: [],
					videoCodecs: [],
					audioCodecs: [],
					resolutions: []
				});
			}
			if (url === '/api/v1/stats/top-watched') {
				return ok({ range: '30d', metric: 'plays', items: [] });
			}
			if (url === '/api/v1/stats/transcode-causes') {
				return ok({
					range: '30d',
					scope: 'video_transcode',
					totalPlays: 10,
					analyzedPlays: 0,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					causes: []
				});
			}
			if (url === '/api/v1/stats/heatmap') {
				return ok({ range: '7d', cells: [] });
			}
			return ok({});
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('preserves a user range selection made before async preferences finish loading', async () => {
		expect(preferencesStore.loaded).toBe(false);

		render(HistoryAnalyticsSection, {
			props: { selectedServerId: null }
		});

		const tab90d = screen.getByRole('radio', { name: '90d' });
		await fireEvent.click(tab90d);
		expect(tab90d.getAttribute('aria-checked')).toBe('true');

		// Async preferences resolve with saved defaultStatsRange = '7d'
		preferencesStore.prefs = { ...preferencesStore.prefs, defaultStatsRange: '7d' };
		preferencesStore.loadedAccountId = 'acc-1';

		await waitFor(() => {
			expect(screen.getByRole('radio', { name: '90d' }).getAttribute('aria-checked')).toBe('true');
		});
	});
});
