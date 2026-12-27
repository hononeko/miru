import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { TranscodeCausesStatsResponse } from '$api/types';
import TranscodeCausesPanel from './TranscodeCausesPanel.svelte';

function makeStats(overrides: Partial<TranscodeCausesStatsResponse> = {}): TranscodeCausesStatsResponse {
	return {
		range: '30d',
		fromMs: 1_700_000_000_000,
		scope: 'video_transcode',
		totalPlays: 20,
		analyzedPlays: 10,
		analyzedWatchDurationSec: 18_000,
		videoTranscodePlays: 10,
		hwTranscodePlays: 4,
		swTranscodePlays: 6,
		lightweightConversionPlays: 4,
		takeaways: [
			{
				text: '60% of video transcodes were Subtitle Burn-in (PGS) on Plex for Roku.',
				cause: 'subtitle_burn_in',
				player: 'Plex for Roku',
				platform: 'Roku'
			}
		],
		causes: [
			{
				cause: 'subtitle_burn_in',
				label: 'Subtitle Burn-in',
				playCount: 6,
				watchDurationSec: 12_000,
				percent: 60.0,
				hwCount: 1,
				swCount: 5,
				topDetails: [{ label: 'PGS', playCount: 6, watchDurationSec: 12_000 }],
				topPlayers: ['Plex for Roku']
			},
			{
				cause: 'video_codec',
				label: 'Incompatible Video Codec',
				playCount: 4,
				watchDurationSec: 6_000,
				percent: 40.0,
				hwCount: 3,
				swCount: 1,
				topDetails: [{ label: 'HEVC → H.264', playCount: 4, watchDurationSec: 6_000 }],
				topPlayers: ['Plex Web']
			}
		],
		clientCauses: [
			{
				player: 'Plex for Roku',
				platform: 'Roku',
				cause: 'subtitle_burn_in',
				causeLabel: 'Subtitle Burn-in',
				playCount: 6,
				watchDurationSec: 12_000,
				percent: 60.0,
				topDetail: 'PGS'
			}
		],
		affectedFormats: [
			{
				kind: 'subtitle',
				format: 'PGS',
				playCount: 6,
				watchDurationSec: 12_000,
				percent: 60.0
			},
			{
				kind: 'video_codec',
				format: 'HEVC',
				playCount: 4,
				watchDurationSec: 6_000,
				percent: 40.0
			}
		],
		...overrides
	};
}

describe('TranscodeCausesPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders takeaways, ranked causes, client x cause attribution, and drills down on click', async () => {
		const onInspectCause = vi.fn();
		const onchangeScope = vi.fn();

		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats(),
				scope: 'video_transcode',
				metric: 'plays',
				onchangeScope,
				onInspectCause
			}
		});

		expect(screen.getByText('Transcode Root Causes')).toBeTruthy();
		expect(screen.getByText(/60% of video transcodes were Subtitle Burn-in/)).toBeTruthy();
		expect(screen.getByTestId('transcode-hw-sw-summary').textContent?.replace(/\s+/g, ' ').trim()).toBe(
			'HW 4 / SW 6 (40% HW)'
		);

		// Clicking takeaway drills down with cause + player + platform + scope + range + fromMs
		await fireEvent.click(within(screen.getByTestId('transcode-takeaways')).getByRole('button'));
		expect(onInspectCause).toHaveBeenCalledWith({
			transcodeCause: 'subtitle_burn_in',
			player: 'Plex for Roku',
			platform: 'Roku',
			scope: 'video_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});

		// Clicking a primary cause row drills down by cause + scope + range + fromMs
		const codecBtn = screen.getByTestId('transcode-causes-list').querySelector('[data-cause-row="video_codec"]')!;
		await fireEvent.click(codecBtn);
		expect(onInspectCause).toHaveBeenCalledWith({
			transcodeCause: 'video_codec',
			scope: 'video_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});

		// Clicking a client x cause row drills down with player & platform + scope + range + fromMs
		await fireEvent.click(within(screen.getByTestId('transcode-client-causes')).getByRole('button'));
		expect(onInspectCause).toHaveBeenLastCalledWith({
			transcodeCause: 'subtitle_burn_in',
			player: 'Plex for Roku',
			platform: 'Roku',
			scope: 'video_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});

		// Offending formats render
		expect(within(screen.getByTestId('transcode-affected-formats')).getByText('PGS')).toBeTruthy();
		expect(within(screen.getByTestId('transcode-affected-formats')).getByText('HEVC')).toBeTruthy();

		// Scope toggle calls onchangeScope
		await fireEvent.click(screen.getByRole('radio', { name: /All Conversions/ }));
		expect(onchangeScope).toHaveBeenCalledWith('all_conversions');
	});

	it('shows 100% Direct Play empty state when there are no conversions', () => {
		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats({
					analyzedPlays: 0,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					lightweightConversionPlays: 0,
					takeaways: [],
					causes: [],
					clientCauses: [],
					affectedFormats: []
				}),
				scope: 'video_transcode',
				onchangeScope: vi.fn()
			}
		});

		expect(screen.getByText('100% Direct Play')).toBeTruthy();
	});

	it('offers to inspect All Conversions when video transcodes are 0 but lightweight conversions exist', async () => {
		const onchangeScope = vi.fn();
		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats({
					analyzedPlays: 0,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					lightweightConversionPlays: 5,
					takeaways: [],
					causes: [],
					clientCauses: [],
					affectedFormats: []
				}),
				scope: 'video_transcode',
				onchangeScope
			}
		});

		expect(screen.getByText('Zero video transcodes')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'View All Conversions' }));
		expect(onchangeScope).toHaveBeenCalledWith('all_conversions');
	});

	it('deduplicates identical player/platform labels and highlights active drill-down rows', async () => {
		const onInspectCause = vi.fn();
		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats({
					clientCauses: [
						{
							player: 'Jellyfin Web',
							platform: 'Jellyfin Web',
							cause: 'video_codec',
							causeLabel: 'Incompatible Video Codec',
							playCount: 4,
							watchDurationSec: 6_000,
							percent: 40.0,
							topDetail: 'HEVC → H.264'
						}
					]
				}),
				scope: 'video_transcode',
				activeFilter: {
					transcodeCause: 'video_codec',
					player: 'Jellyfin Web',
					platform: null,
					decision: 'transcode'
				},
				onchangeScope: vi.fn(),
				onInspectCause
			}
		});

		const clientBtn = within(screen.getByTestId('transcode-client-causes')).getByRole('button');
		expect(clientBtn.getAttribute('aria-current')).toBe('true');

		await fireEvent.click(clientBtn);
		expect(onInspectCause).toHaveBeenCalledWith({
			transcodeCause: 'video_codec',
			player: 'Jellyfin Web',
			scope: 'video_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});
	});

	it('renders cause skeletons with status semantics while loading', () => {
		const { container } = render(TranscodeCausesPanel, {
			props: {
				stats: null,
				scope: 'video_transcode',
				loading: true,
				onchangeScope: vi.fn()
			}
		});

		const status = screen.getByRole('status');
		expect(status.getAttribute('aria-busy')).toBe('true');
		expect(status.textContent).toContain('Loading transcode root causes…');
		expect(container.querySelectorAll('[data-skeleton]').length).toBeGreaterThan(0);
	});

	it('makes HW and SW transcode counts clickable drill-downs and highlights the active decision', async () => {
		const onInspectDecision = vi.fn();
		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats(),
				scope: 'video_transcode',
				activeDecisionFilter: 'sw_transcode',
				onchangeScope: vi.fn(),
				onInspectDecision
			}
		});

		const hwBtn = screen.getByTestId('filter-hw-transcode');
		const swBtn = screen.getByTestId('filter-sw-transcode');
		expect(hwBtn.getAttribute('aria-pressed')).toBe('false');
		expect(swBtn.getAttribute('aria-pressed')).toBe('true');

		await fireEvent.click(hwBtn);
		expect(onInspectDecision).toHaveBeenCalledWith({
			decision: 'hw_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});

		await fireEvent.click(swBtn);
		expect(onInspectDecision).toHaveBeenLastCalledWith({
			decision: 'sw_transcode',
			range: '30d',
			fromMs: 1_700_000_000_000
		});
	});

	it('hides duplicate SegmentedBar legend, distinguishes read-only format chips, and renders mobile per-cause HW/SW metadata (F11, F23)', () => {
		const { container } = render(TranscodeCausesPanel, {
			props: {
				stats: makeStats(),
				scope: 'video_transcode',
				onchangeScope: vi.fn(),
				onInspectCause: vi.fn()
			}
		});

		// SegmentedBar legend buttons are hidden so Primary Causes acts as the single legend
		expect(container.querySelectorAll('[data-segment-legend]')).toHaveLength(0);
		expect(container.querySelectorAll('[data-segment-bar]').length).toBeGreaterThan(0);

		// Mobile per-cause HW / SW badge sits on the secondary metadata line
		const mobileHwSw = screen.getByTestId('cause-mobile-hw-sw-subtitle_burn_in');
		expect(mobileHwSw.textContent).toContain('HW 1 · SW 5');
		expect(mobileHwSw.className).toContain('sm:hidden');

		// Read-only format chips carry dashed non-interactive styling
		const formats = screen.getByTestId('transcode-affected-formats');
		expect(formats.querySelector('.border-dashed')).toBeTruthy();
	});

	it('reuses ranked cause bar elements in place when causes reorder across range or scope changes', async () => {
		const base = makeStats();
		const { rerender } = render(TranscodeCausesPanel, {
			props: {
				stats: base,
				scope: 'video_transcode',
				onchangeScope: vi.fn(),
				onInspectCause: vi.fn()
			}
		});

		const list = screen.getByTestId('transcode-causes-list');
		const initialBars = Array.from(list.querySelectorAll<HTMLElement>('.origin-left'));
		expect(initialBars.length).toBeGreaterThanOrEqual(2);

		await rerender({
			stats: {
				...base,
				causes: [...base.causes].reverse().map((c, idx) => ({
					...c,
					percent: idx === 0 ? 80 : 20
				}))
			},
			scope: 'all_conversions',
			onchangeScope: vi.fn(),
			onInspectCause: vi.fn()
		});

		const updatedBars = Array.from(screen.getByTestId('transcode-causes-list').querySelectorAll<HTMLElement>('.origin-left'));
		expect(updatedBars).toEqual(initialBars);
		expect(updatedBars[0].style.transform).toBe('scaleX(0.8)');
	});

	it('interprets counts and empty state from stats.scope while a scope switch is still in flight', () => {
		render(TranscodeCausesPanel, {
			props: {
				stats: makeStats({
					scope: 'video_transcode',
					totalPlays: 349,
					analyzedPlays: 0,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					lightweightConversionPlays: 34,
					takeaways: [],
					causes: [],
					clientCauses: [],
					affectedFormats: []
				}),
				scope: 'all_conversions',
				refreshing: true,
				onchangeScope: vi.fn()
			}
		});

		expect(screen.queryByText('100% Direct Play')).toBeNull();
		expect(screen.getByText('Zero video transcodes')).toBeTruthy();
		expect(screen.getByRole('radio', { name: /All Conversions/ }).getAttribute('aria-checked')).toBe('true');
	});
});
