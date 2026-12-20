import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ClientStatsResponse } from '$api/types';
import ClientsCodecsPanel from './ClientsCodecsPanel.svelte';

describe('ClientsCodecsPanel', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('renders player, platform, and codec breakdowns without the legacy transcode reasons card', () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 8,
			players: [{ name: 'Plex for Apple TV', playCount: 12, watchDurationSec: 36_000, percent: 60.0 }],
			platforms: [{ name: 'tvOS', playCount: 12, watchDurationSec: 36_000, percent: 60.0 }],
			videoCodecs: [{ name: 'HEVC', playCount: 15, watchDurationSec: 45_000, percent: 75.0 }],
			audioCodecs: [{ name: 'EAC3', playCount: 14, watchDurationSec: 42_000, percent: 70.0 }],
			transcodeReasons: [
				{ name: 'Video Transcode', playCount: 5, watchDurationSec: 12_000, percent: 62.5 },
				{ name: 'Container Remux', playCount: 3, watchDurationSec: 6_000, percent: 37.5 }
			]
		};

		render(ClientsCodecsPanel, {
			props: {
				clientStats,
				loading: false
			}
		});

		expect(screen.getByText('Top Players & Apps')).toBeTruthy();
		expect(screen.getByText('Plex for Apple TV')).toBeTruthy();
		expect(screen.getByText('tvOS')).toBeTruthy();
		expect(within(screen.getByRole('group', { name: 'Video' })).getByText('HEVC 75%')).toBeTruthy();
		expect(within(screen.getByRole('group', { name: 'Audio' })).getByText('EAC3 70%')).toBeTruthy();
		expect(screen.queryByText('Transcode & Direct Stream Reasons')).toBeNull();
		expect(screen.getAllByText('12 · 60.0%').length).toBeGreaterThan(0);
	});

	it('draws each codec list as one stacked bar of its top four codecs and opens popovers with bundled Other items', async () => {
		const codec = (name: string, percent: number, playCount = 1) => ({
			name,
			playCount,
			watchDurationSec: playCount * 60,
			percent
		});
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 100,
			totalWatchDurationSec: 6_000,
			transcodeOrRemuxPlays: 0,
			players: [],
			platforms: [],
			videoCodecs: [codec('HEVC', 50), codec('H264', 30), codec('AV1', 15), codec('VP9', 4.6), codec('VC1', 0.4)],
			audioCodecs: [
				codec('EAC3', 40),
				codec('AAC', 30),
				codec('TRUEHD', 12),
				codec('DTS', 10),
				codec('FLAC', 5, 5),
				codec('OPUS', 3, 3)
			],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		const drawn = (name: string) => {
			const group = screen.getByRole('group', { name });
			const bar = Array.from(group.querySelectorAll<HTMLElement>('[data-segment-bar]'));
			return {
				widths: bar.map((segment) => segment.style.width),
				colors: bar.map((segment) => /bg-\S+/.exec(segment.className)?.[0]),
				legend: Array.from(group.querySelectorAll('[data-segment-legend]'), (item) => item.textContent?.trim())
			};
		};

		// A single remaining codec keeps its name
		const video = drawn('Video');
		expect(video.legend).toEqual(['HEVC 50%', 'H264 30%', 'AV1 15%', 'VP9 5%', 'VC1 <1%']);
		expect(video.widths).toEqual(['50%', '30%', '15%', '4.6%', '0.4%']);
		expect(video.colors).toEqual(['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4', 'bg-fg-muted']);

		const audio = drawn('Audio');
		expect(audio.legend).toEqual(['EAC3 40%', 'AAC 30%', 'TRUEHD 12%', 'DTS 10%', 'Other 8%']);
		expect(audio.widths).toEqual(['40%', '30%', '12%', '10%', '8%']);

		// Tapping "Other" opens a popover detailing the bundled codecs instead of a hover-only title tooltip
		const audioGroup = screen.getByRole('group', { name: 'Audio' });
		await fireEvent.click(within(audioGroup).getByRole('button', { name: 'Other 8%' }));
		const popover = await screen.findByTestId('segmented-bar-popover');
		expect(popover.textContent).toContain('8 plays · 8m');
		expect(popover.textContent).toContain('FLAC');
		expect(popover.textContent).toContain('OPUS');

		// The count readout reports every codec seen with inline units (F21).
		expect(screen.getByText('11 codecs')).toBeTruthy();
	});

	it('hides an empty codec list and keeps the other', () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 1,
			totalWatchDurationSec: 60,
			transcodeOrRemuxPlays: 0,
			players: [],
			platforms: [],
			videoCodecs: [],
			audioCodecs: [{ name: 'AAC', playCount: 1, watchDurationSec: 60, percent: 100 }],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		expect(screen.queryByRole('group', { name: 'Video' })).toBeNull();
		expect(within(screen.getByRole('group', { name: 'Audio' })).getByText('AAC 100%')).toBeTruthy();
		const codecsPanel = screen.getByRole('heading', { name: 'Video & Audio Codecs' }).closest('section, article, div.rounded-xl');
		expect(codecsPanel?.textContent).not.toContain('No plays in this range');
	});

	it('sizes bars in proportion to each share, labels shares under 1% as "<1%", and opens a row detail popover', async () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 1000,
			totalWatchDurationSec: 60_000,
			transcodeOrRemuxPlays: 0,
			players: [
				{ name: 'Plex Web', playCount: 43, watchDurationSec: 600, percent: 4.3 },
				{ name: 'Plexamp', playCount: 1, watchDurationSec: 10, percent: 0.1 }
			],
			platforms: [],
			videoCodecs: [],
			audioCodecs: [],
			transcodeReasons: []
		};

		const { container } = render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		expect(screen.getByText('43 · 4.3%')).toBeTruthy();
		expect(screen.getByText('1 · <1%')).toBeTruthy();
		const transforms = [...container.querySelectorAll<HTMLElement>('[data-breakdown-bar]')].map(
			(bar) => bar.style.transform
		);
		expect(transforms).toEqual(['scaleX(0.043)', 'scaleX(0.012)']);

		await fireEvent.click(screen.getByRole('button', { name: /Plex Web/ }));
		const popover = await screen.findByTestId('breakdown-row-popover');
		expect(popover.textContent).toContain('43');
		expect(popover.textContent).toContain('10m');
		expect(popover.textContent).toContain('4.3%');
	});

	it('formats item values as playback duration when metric is duration', () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 8,
			players: [{ name: 'Plex for Apple TV', playCount: 12, watchDurationSec: 36_000, percent: 66.7 }],
			platforms: [],
			videoCodecs: [],
			audioCodecs: [],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, {
			props: {
				clientStats,
				metric: 'duration',
				loading: false
			}
		});

		expect(screen.getByText('10h 0m · 66.7%')).toBeTruthy();
	});

	it('collapses into a single tabbed breakdown card on mobile viewports', async () => {
		vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
			matches: query.includes('767px'),
			media: query,
			onchange: null,
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			addListener: vi.fn(),
			removeListener: vi.fn(),
			dispatchEvent: vi.fn()
		}) as unknown as MediaQueryList);

		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 5,
			players: [{ name: 'Infuse', playCount: 12, watchDurationSec: 36_000, percent: 60.0 }],
			platforms: [{ name: 'tvOS', playCount: 12, watchDurationSec: 36_000, percent: 60.0 }],
			videoCodecs: [{ name: 'HEVC', playCount: 15, watchDurationSec: 45_000, percent: 75.0 }],
			audioCodecs: [],
			transcodeReasons: [{ name: 'Video Transcode', playCount: 5, watchDurationSec: 12_000, percent: 100 }]
		};

		render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		expect(screen.getByTestId('clients-codecs-mobile')).toBeTruthy();
		const initialPanel = screen.getByRole('tabpanel');
		const initialBars = [...initialPanel.querySelectorAll<HTMLElement>('[data-breakdown-bar]')];
		expect(initialPanel.className).not.toContain('animate-panel-in');
		expect(screen.getByRole('heading', { name: 'Top Players & Apps' })).toBeTruthy();
		expect(screen.getByText('Infuse')).toBeTruthy();
		expect(screen.queryByText('tvOS')).toBeNull();

		await fireEvent.click(screen.getByRole('tab', { name: 'Platforms' }));
		const platformsPanel = screen.getByRole('tabpanel');
		expect(platformsPanel).toBe(initialPanel);
		expect(platformsPanel.className).not.toContain('animate-panel-in');
		expect([...platformsPanel.querySelectorAll<HTMLElement>('[data-breakdown-bar]')]).toEqual(initialBars);
		expect(screen.getByRole('heading', { name: 'Platforms & OS' })).toBeTruthy();
		expect(screen.getByText('tvOS')).toBeTruthy();

		await fireEvent.click(screen.getByRole('tab', { name: 'Codecs' }));
		expect(screen.getByRole('heading', { name: 'Video & Audio Codecs' })).toBeTruthy();
		expect(screen.getByText('HEVC 75%')).toBeTruthy();
		expect(screen.queryByRole('tab', { name: 'Reasons' })).toBeNull();
	});

	it('opens, toggles, and closes breakdown row popovers on wide rows clicked with pointer coordinates', async () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 0,
			players: [
				{ name: 'Plex for Apple TV', playCount: 15, watchDurationSec: 40_000, percent: 75.0 },
				{ name: 'Infuse', playCount: 5, watchDurationSec: 14_000, percent: 25.0 }
			],
			platforms: [],
			videoCodecs: [],
			audioCodecs: [],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		const appleTvRow = screen.getByRole('button', { name: /Plex for Apple TV/ });
		const infuseRow = screen.getByRole('button', { name: /Infuse/ });

		vi.spyOn(appleTvRow, 'getBoundingClientRect').mockReturnValue(
			new DOMRect(20, 100, 320, 36)
		);
		vi.spyOn(infuseRow, 'getBoundingClientRect').mockReturnValue(
			new DOMRect(20, 140, 320, 36)
		);

		await fireEvent.click(appleTvRow, { clientX: 260, clientY: 118 });
		const popover = await screen.findByTestId('breakdown-row-popover');
		expect(popover.textContent).toContain('Plex for Apple TV');
		expect(appleTvRow.getAttribute('aria-expanded')).toBe('true');

		// Clicking the same wide row again toggles the popover closed
		await fireEvent.click(appleTvRow, { clientX: 120, clientY: 118 });
		await waitFor(() => expect(screen.queryByTestId('breakdown-row-popover')).toBeNull());
		expect(appleTvRow.getAttribute('aria-expanded')).toBe('false');

		// Clicking a second row opens its popover cleanly
		await fireEvent.click(infuseRow, { clientX: 180, clientY: 158 });
		const switchedPopover = await screen.findByTestId('breakdown-row-popover');
		expect(switchedPopover.textContent).toContain('Infuse');
		expect(infuseRow.getAttribute('aria-expanded')).toBe('true');
	});

	it('renders breakdown skeletons with status semantics while loading', () => {
		const { container } = render(ClientsCodecsPanel, {
			props: {
				clientStats: null,
				loading: true
			}
		});

		const statuses = screen.getAllByRole('status');
		expect(statuses.length).toBeGreaterThan(0);
		expect(statuses[0].getAttribute('aria-busy')).toBe('true');
		expect(statuses[0].textContent).toContain('Loading breakdown…');
		expect(container.querySelectorAll('[data-skeleton]').length).toBeGreaterThan(0);
		expect(screen.queryByText('0')).toBeNull();
	});

	it('uses WCAG-compliant full-opacity bar tokens instead of translucent bg-accent/55', () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 0,
			players: [
				{ name: 'Infuse', playCount: 14, watchDurationSec: 40_000, percent: 70 },
				{ name: 'Plex Web', playCount: 6, watchDurationSec: 14_000, percent: 30 }
			],
			platforms: [],
			videoCodecs: [],
			audioCodecs: [],
			transcodeReasons: []
		};

		const { container } = render(ClientsCodecsPanel, { props: { clientStats, loading: false } });
		const bars = Array.from(container.querySelectorAll<HTMLElement>('[data-breakdown-bar]'));
		expect(bars[0].className).toContain('bg-accent-hi');
		expect(bars[1].className).toContain('bg-accent');
		expect(bars[1].className).not.toContain('bg-accent/55');
	});

	it('renders an inline alert with Retry when client stats fail to load', async () => {
		const onRetry = vi.fn();
		render(ClientsCodecsPanel, {
			props: {
				clientStats: null,
				loading: false,
				error: 'Couldn’t load client and codec stats.',
				onRetry
			}
		});

		const alert = screen.getByRole('alert');
		expect(alert.textContent).toContain('Couldn’t load client and codec stats.');
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		expect(onRetry).toHaveBeenCalledTimes(1);
	});

	it('sets descriptive aria-labels and restores focus on Escape for both row and segmented-bar popovers', async () => {
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 20,
			totalWatchDurationSec: 54_000,
			transcodeOrRemuxPlays: 0,
			players: [{ name: 'Infuse', playCount: 20, watchDurationSec: 54_000, percent: 100 }],
			platforms: [],
			videoCodecs: [{ name: 'HEVC', playCount: 20, watchDurationSec: 54_000, percent: 100 }],
			audioCodecs: [],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, { props: { clientStats, loading: false } });

		// 1. Row breakdown popover
		const rowBtn = screen.getByRole('button', { name: /Infuse/ });
		rowBtn.focus();
		await fireEvent.click(rowBtn);
		const rowPopoverContent = (await screen.findByTestId('breakdown-row-popover')).closest('[aria-label]');
		expect(rowPopoverContent?.getAttribute('aria-label')).toBe('Infuse playback breakdown');
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByTestId('breakdown-row-popover')).toBeNull());
		expect(document.activeElement).toBe(rowBtn);

		// 2. SegmentedBar popover
		const codecBtn = screen.getByRole('button', { name: 'HEVC 100%' });
		codecBtn.focus();
		await fireEvent.click(codecBtn);
		const segPopoverContent = (await screen.findByTestId('segmented-bar-popover')).closest('[aria-label]');
		expect(segPopoverContent?.getAttribute('aria-label')).toBe('HEVC share details');
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByTestId('segmented-bar-popover')).toBeNull());
		expect(document.activeElement).toBe(codecBtn);
	});

	it('renders inline count units in headers and offers Filter in Playback Log drill-downs in player/platform popovers (F13, F21)', async () => {
		const onInspectPlayer = vi.fn();
		const onInspectPlatform = vi.fn();
		const clientStats: ClientStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			totalPlays: 40,
			totalWatchDurationSec: 90_000,
			transcodeOrRemuxPlays: 0,
			players: [
				{ name: 'Infuse', playCount: 20, watchDurationSec: 50_000, percent: 50 },
				{ name: 'Plex Web', playCount: 20, watchDurationSec: 40_000, percent: 50 }
			],
			platforms: [{ name: 'tvOS', playCount: 40, watchDurationSec: 90_000, percent: 100 }],
			videoCodecs: [{ name: 'HEVC', playCount: 40, watchDurationSec: 90_000, percent: 100 }],
			audioCodecs: [],
			transcodeReasons: []
		};

		render(ClientsCodecsPanel, {
			props: { clientStats, loading: false, onInspectPlayer, onInspectPlatform }
		});

		expect(screen.getByText('2 players')).toBeTruthy();
		expect(screen.getByText('1 platform')).toBeTruthy();
		expect(screen.getByText('1 codec')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Infuse/ }));
		const playerPopover = await screen.findByTestId('breakdown-row-popover');
		await fireEvent.click(within(playerPopover).getByRole('button', { name: /Filter in Playback Log/ }));
		expect(onInspectPlayer).toHaveBeenCalledWith({
			name: 'Infuse',
			range: '30d',
			fromMs: 1_700_000_000_000
		});

		await fireEvent.click(screen.getByRole('button', { name: /tvOS/ }));
		const platformPopover = await screen.findByTestId('breakdown-row-popover');
		await fireEvent.click(within(platformPopover).getByRole('button', { name: /Filter in Playback Log/ }));
		expect(onInspectPlatform).toHaveBeenCalledWith({
			name: 'tvOS',
			range: '30d',
			fromMs: 1_700_000_000_000
		});
	});
});
