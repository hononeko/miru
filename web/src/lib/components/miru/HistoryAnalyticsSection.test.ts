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

	it('defers analytics fetches while preferences are actively loading and fetches once with the hydrated range', async () => {
		const getSpy = vi.mocked(api.GET);
		getSpy.mockClear();
		preferencesStore.loading = true;

		render(HistoryAnalyticsSection, {
			props: { selectedServerId: null }
		});

		await Promise.resolve();
		expect(getSpy).not.toHaveBeenCalled();

		// Preferences finish loading with 7d defaultStatsRange
		preferencesStore.prefs = { ...preferencesStore.prefs, defaultStatsRange: '7d' };
		preferencesStore.loadedAccountId = 'acc-1';
		preferencesStore.loading = false;

		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/overview', {
				params: { query: expect.objectContaining({ range: '7d' }) },
				signal: expect.any(AbortSignal)
			});
		});
		const overviewCalls = (
			getSpy.mock.calls as unknown as Array<[string, { params?: { query?: { range?: string } } }]>
		).filter(([url]) => url === '/api/v1/stats/overview');
		expect(overviewCalls).toHaveLength(1);
		expect(overviewCalls[0]?.[1]?.params?.query?.range).toBe('7d');
	});

	it('labels Direct Play watch-time basis and pairs play counts with time shares when analyticsMetric is duration', async () => {
		preferencesStore.prefs = { ...preferencesStore.prefs, analyticsMetric: 'duration' };
		preferencesStore.loadedAccountId = 'acc-1';
		vi.mocked(api.GET).mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return ok({
					range: '30d',
					fromMs: 1_700_000_000_000,
					timeZone: 'UTC',
					totalPlays: 4,
					totalWatchDurationSec: 186_980,
					activeUsers: 1,
					playsPerDay: [],
					topMovies: [],
					topShows: [],
					decisionBreakdown: {
						directPlay: 3,
						directStream: 0,
						transcode: 1,
						hwTranscode: 1,
						audioTranscode: 0,
						total: 4,
						directPlayPercent: 99.8,
						directStreamPercent: 0,
						transcodePercent: 0.2,
						hwTranscodePercent: 0.2
					}
				});
			}
			if (url === '/api/v1/stats/clients') {
				return ok({ range: '30d', fromMs: 0, totalPlays: 4, totalWatchDurationSec: 186_980, transcodeOrRemuxPlays: 1, players: [], platforms: [], videoCodecs: [], audioCodecs: [], transcodeReasons: [] });
			}
			if (url === '/api/v1/stats/transcode-causes') {
				return ok({ range: '30d', scope: 'video_transcode', totalPlays: 4, analyzedPlays: 1, videoTranscodePlays: 1, hwTranscodePlays: 1, swTranscodePlays: 0, causes: [] });
			}
			return ok({ range: '30d', cells: [] });
		}) as never);

		render(HistoryAnalyticsSection, {
			props: { selectedServerId: null }
		});

		const summary = await screen.findByTestId('decision-breakdown-summary');
		expect(screen.getByText(/Direct Play \(30d/)).toBeTruthy();
		expect(screen.getByText('by watch time')).toBeTruthy();
		expect(summary.textContent).toContain('3 Direct Play (99.8% of time)');
		expect(summary.textContent).toContain('1 HW Transcode (<1% of time)');
	});

	it('auto-selects All Conversions with a 0 video transcodes pill when videoTranscodePlays is 0 and lightweight conversions exist (F23)', async () => {
		preferencesStore.loadedAccountId = 'acc-1';
		vi.mocked(api.GET).mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			if (url === '/api/v1/stats/transcode-causes') {
				const scope = init?.params?.query?.scope ?? 'video_transcode';
				if (scope === 'video_transcode') {
					return ok({
						range: '30d',
						scope: 'video_transcode',
						totalPlays: 20,
						analyzedPlays: 0,
						analyzedWatchDurationSec: 0,
						videoTranscodePlays: 0,
						hwTranscodePlays: 0,
						swTranscodePlays: 0,
						lightweightConversionPlays: 12,
						takeaways: [],
						causes: [],
						clientCauses: [],
						affectedFormats: []
					});
				}
				return ok({
					range: '30d',
					scope: 'all_conversions',
					totalPlays: 20,
					analyzedPlays: 12,
					analyzedWatchDurationSec: 9_000,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					lightweightConversionPlays: 12,
					takeaways: [],
					causes: [
						{
							cause: 'audio_codec',
							label: 'Audio Codec Transcode',
							playCount: 12,
							watchDurationSec: 9_000,
							percent: 100,
							hwCount: 0,
							swCount: 0,
							topDetails: [],
							topPlayers: ['Infuse']
						}
					],
					clientCauses: [],
					affectedFormats: []
				});
			}
			return ok({ range: '30d', totalPlays: 20, cells: [], players: [], platforms: [], videoCodecs: [], audioCodecs: [] });
		}) as never);

		render(HistoryAnalyticsSection, { props: { selectedServerId: null } });

		const list = await screen.findByTestId('transcode-causes-list');
		expect(list.textContent).toContain('Audio Codec Transcode');
		const pill = screen.getByTestId('zero-video-transcodes-pill');
		expect(pill.textContent).toContain('0 video transcodes');
		expect(screen.getByRole('radio', { name: /All Conversions/ }).getAttribute('aria-checked')).toBe('true');
	});
});
