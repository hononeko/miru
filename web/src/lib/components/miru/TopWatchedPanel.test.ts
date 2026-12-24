import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { TopMediaStatDto } from '$api/types';
import TopWatchedPanel from './TopWatchedPanel.svelte';

const sampleShows: TopMediaStatDto[] = [
	{
		ratingKey: 'rk-s1',
		title: 'Severance',
		playCount: 10,
		watchDurationSec: 36_000,
		thumbUrl: '/api/v1/media/rk-s1/thumb'
	},
	{
		ratingKey: 'rk-s2',
		title: 'Andor',
		playCount: 5,
		watchDurationSec: 9_000,
		thumbUrl: null
	}
];

const sampleMovies: TopMediaStatDto[] = [
	{
		ratingKey: 'rk-m1',
		title: 'Spirited Away',
		playCount: 4,
		watchDurationSec: 10_000,
		thumbUrl: '/api/v1/media/rk-m1/thumb'
	},
	{
		ratingKey: 'rk-m2',
		title: 'Akira',
		playCount: 2,
		watchDurationSec: 5_000,
		thumbUrl: null
	}
];

describe('TopWatchedPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders loading and empty states when both shows and movies are empty', async () => {
		const { rerender } = render(TopWatchedPanel, {
			props: {
				shows: [],
				movies: [],
				range: '30d',
				metric: 'duration',
				loading: true,
				onselect: vi.fn()
			}
		});

		expect(screen.getByRole('heading', { name: 'Top Watched (30d)' })).toBeTruthy();
		expect(screen.getByText('By watch time')).toBeTruthy();
		expect(screen.getByText('Loading stats…')).toBeTruthy();
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');

		await rerender({
			shows: [],
			movies: [],
			range: '7d',
			metric: 'plays',
			loading: false,
			onselect: vi.fn()
		});

		expect(screen.getByRole('heading', { name: 'Top Watched (7d)' })).toBeTruthy();
		expect(screen.getByText('By plays')).toBeTruthy();
		expect(screen.getByText('No plays in this range')).toBeTruthy();

		await rerender({
			shows: [],
			movies: [],
			range: '7d',
			metric: 'plays',
			hasAnyPlays: true,
			loading: false,
			onselect: vi.fn()
		});
		expect(screen.getByText('No show or movie plays in this range')).toBeTruthy();
	});

	it('defaults to Shows when both tabs have items, switches to Movies, and scales share bars per tab', async () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				shows: sampleShows,
				movies: sampleMovies,
				range: '30d',
				metric: 'duration',
				onselect: vi.fn()
			}
		});

		const tablist = screen.getByRole('tablist', { name: 'Top watched media type' });
		const showsTab = screen.getByRole('tab', { name: 'Shows' });
		const moviesTab = screen.getByRole('tab', { name: 'Movies' });
		expect(tablist).toBeTruthy();
		expect(showsTab.getAttribute('aria-selected')).toBe('true');
		expect(moviesTab.getAttribute('aria-selected')).toBe('false');

		const showsPanel = screen.getByRole('tabpanel');
		expect(showsPanel.id).toBe('top-watched-panel-shows');
		expect(showsTab.getAttribute('aria-controls')).toBe('top-watched-panel-shows');
		expect(showsPanel.getAttribute('aria-labelledby')).toBe('top-watched-tab-shows');

		// Shows tab renders text-first rows without posters
		const rank1 = screen.getByText('01');
		const rank2 = screen.getByText('02');
		expect(rank1.className).toContain('text-primary-text');
		expect(rank2.className).toContain('text-fg-muted');
		expect(container.querySelector('img')).toBeNull();
		expect(screen.getByText('Severance')).toBeTruthy();
		expect(screen.getByText('Andor')).toBeTruthy();
		expect(screen.queryByText('Spirited Away')).toBeNull();

		// Duration mode shows watch time on right and play count in meta
		expect(screen.getByText('10 plays')).toBeTruthy();
		expect(screen.getByText('10h 0m')).toBeTruthy();
		expect(screen.getByText('5 plays')).toBeTruthy();
		expect(screen.getByText('2h 30m')).toBeTruthy();

		// Shows share bars: 36000/36000 = 100%, 9000/36000 = 25%
		const showBars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(showBars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.25)']);
		expect(showBars[0].className).toContain('bg-accent-hi');
		expect(showBars[1].className).toContain('bg-accent');
		expect(showBars[1].className).not.toContain('bg-accent/55');

		// Switch to Movies tab
		await fireEvent.click(moviesTab);
		expect(moviesTab.getAttribute('aria-selected')).toBe('true');
		expect(showsTab.getAttribute('aria-selected')).toBe('false');
		expect(screen.getByRole('tabpanel').id).toBe('top-watched-panel-movies');
		expect(screen.getByText('Spirited Away')).toBeTruthy();
		expect(screen.getByText('Akira')).toBeTruthy();
		expect(screen.queryByText('Severance')).toBeNull();

		// Movies share bars scale against top movie (10000s), NOT top show (36000s): 10000/10000 = 100%, 5000/10000 = 50%
		const movieBars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(movieBars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.5)']);
	});

	it('swaps primary metric, meta line, header subtitle, and bar proportions when metric is plays', () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				shows: sampleShows,
				movies: sampleMovies,
				range: '90d',
				metric: 'plays',
				onselect: vi.fn()
			}
		});

		expect(screen.getByText('By plays')).toBeTruthy();
		expect(screen.getByText('10h 0m')).toBeTruthy();
		expect(screen.getByText('10 plays')).toBeTruthy();
		expect(screen.getByText('2h 30m')).toBeTruthy();
		expect(screen.getByText('5 plays')).toBeTruthy();

		const bars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(bars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.5)']);
	});

	it('auto-selects Movies when only movies have plays, and lets users inspect an empty tab', async () => {
		const { rerender } = render(TopWatchedPanel, {
			props: {
				shows: [],
				movies: sampleMovies,
				range: '30d',
				metric: 'plays',
				onselect: vi.fn()
			}
		});

		expect(screen.getByRole('tab', { name: 'Movies' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByText('Spirited Away')).toBeTruthy();

		// Clicking empty Shows tab shows a tab-specific empty state without bouncing back
		await fireEvent.click(screen.getByRole('tab', { name: 'Shows' }));
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByText('No show plays in this range')).toBeTruthy();

		// When data updates so both tabs have items, user selection (Shows) is preserved
		await rerender({
			shows: sampleShows,
			movies: sampleMovies,
			range: '90d',
			metric: 'plays',
			onselect: vi.fn()
		});
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByText('Severance')).toBeTruthy();

		// Explicit user switch to Movies stays on Movies across range updates when both are non-empty
		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		expect(screen.getByRole('tab', { name: 'Movies' }).getAttribute('aria-selected')).toBe('true');
		await rerender({
			shows: sampleShows,
			movies: sampleMovies,
			range: '30d',
			metric: 'plays',
			onselect: vi.fn()
		});
		expect(screen.getByRole('tab', { name: 'Movies' }).getAttribute('aria-selected')).toBe('true');

		// When a filter update empties Movies while Shows still has items, auto-selects Shows
		await rerender({
			shows: sampleShows,
			movies: [],
			range: '7d',
			metric: 'plays',
			onselect: vi.fn()
		});
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByText('Severance')).toBeTruthy();

		// Clicking empty Movies tab displays movie-specific empty message
		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		expect(screen.getByText('No movie plays in this range')).toBeTruthy();
	});

	it('slices each tab independently to at most 5 items', async () => {
		const sixShows: TopMediaStatDto[] = Array.from({ length: 6 }, (_, i) => ({
			ratingKey: `rk-s-${i + 1}`,
			title: `Show ${i + 1}`,
			playCount: 10 - i,
			watchDurationSec: (10 - i) * 1_800,
			thumbUrl: null
		}));
		const sixMovies: TopMediaStatDto[] = Array.from({ length: 6 }, (_, i) => ({
			ratingKey: `rk-m-${i + 1}`,
			title: `Movie ${i + 1}`,
			playCount: 8 - i,
			watchDurationSec: (8 - i) * 3_600,
			thumbUrl: null
		}));

		render(TopWatchedPanel, {
			props: {
				shows: sixShows,
				movies: sixMovies,
				range: '30d',
				metric: 'plays',
				onselect: vi.fn()
			}
		});

		expect(screen.getByText('Show 1')).toBeTruthy();
		expect(screen.getByText('Show 5')).toBeTruthy();
		expect(screen.getByText('05')).toBeTruthy();
		expect(screen.queryByText('Show 6')).toBeNull();

		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		expect(screen.getByText('Movie 1')).toBeTruthy();
		expect(screen.getByText('Movie 5')).toBeTruthy();
		expect(screen.queryByText('Movie 6')).toBeNull();
	});

	it('calls onselect with the clicked item, its media kind, and anchor element', async () => {
		const onselect = vi.fn();
		render(TopWatchedPanel, {
			props: {
				shows: sampleShows,
				movies: sampleMovies,
				range: '30d',
				metric: 'duration',
				onselect
			}
		});

		const showButton = screen.getByRole('button', { name: /Severance/ });
		expect(showButton.getAttribute('title')).toBe('View details for Severance');
		expect(showButton.querySelector('svg')).toBeTruthy();

		await fireEvent.click(showButton);
		expect(onselect).toHaveBeenCalledWith({ ...sampleShows[0], kind: 'TV Show' }, showButton);

		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		const movieButton = screen.getByRole('button', { name: /Akira/ });
		await fireEvent.click(movieButton);
		expect(onselect).toHaveBeenCalledWith({ ...sampleMovies[1], kind: 'Movie' }, movieButton);
	});

	it('updates ranked cards in place without remounting or fading the panel when switching Shows and Movies', async () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				shows: sampleShows,
				movies: sampleMovies,
				range: '30d',
				metric: 'duration',
				onselect: vi.fn()
			}
		});

		const initialPanel = screen.getByRole('tabpanel');
		const initialItems = Array.from(container.querySelectorAll('ol > li'));
		const initialButtons = Array.from(container.querySelectorAll('ol > li > button'));
		const initialBars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(initialPanel.className).not.toContain('animate-panel-in');
		expect(initialItems).toHaveLength(2);

		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));

		const moviesPanel = screen.getByRole('tabpanel');
		expect(moviesPanel).toBe(initialPanel);
		expect(moviesPanel.id).toBe('top-watched-panel-movies');
		expect(moviesPanel.getAttribute('aria-labelledby')).toBe('top-watched-tab-movies');
		expect(moviesPanel.className).not.toContain('animate-panel-in');
		expect(Array.from(container.querySelectorAll('ol > li'))).toEqual(initialItems);
		expect(Array.from(container.querySelectorAll('ol > li > button'))).toEqual(initialButtons);
		expect(Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'))).toEqual(initialBars);
		expect(screen.getByText('Spirited Away')).toBeTruthy();
		expect(initialBars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.5)']);

		await fireEvent.click(screen.getByRole('tab', { name: 'Shows' }));

		expect(screen.getByRole('tabpanel')).toBe(initialPanel);
		expect(Array.from(container.querySelectorAll('ol > li'))).toEqual(initialItems);
		expect(Array.from(container.querySelectorAll('ol > li > button'))).toEqual(initialButtons);
		expect(Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'))).toEqual(initialBars);
		expect(screen.getByText('Severance')).toBeTruthy();
		expect(initialBars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.25)']);
	});

	it('reserves a 3-item minimum height on the tabpanel so switching between 1 show and 3 movies does not expand the layout', async () => {
		const threeMovies: TopMediaStatDto[] = [
			...sampleMovies,
			{
				ratingKey: 'rk-m3',
				title: 'Princess Mononoke',
				playCount: 1,
				watchDurationSec: 4_000,
				thumbUrl: null
			}
		];

		render(TopWatchedPanel, {
			props: {
				shows: [sampleShows[0]],
				movies: threeMovies,
				range: '30d',
				metric: 'plays',
				onselect: vi.fn()
			}
		});

		const showsPanel = screen.getByRole('tabpanel');
		expect(showsPanel.className).toContain('min-h-[12.625rem]');

		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		const moviesPanel = screen.getByRole('tabpanel');
		expect(moviesPanel).toBe(showsPanel);
		expect(moviesPanel.className).toContain('min-h-[12.625rem]');
	});

	it('renders ranked row skeletons with status semantics while loading', () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				shows: [],
				movies: [],
				range: '30d',
				metric: 'plays',
				loading: true,
				onselect: vi.fn()
			}
		});

		const status = screen.getByRole('status');
		expect(status.getAttribute('aria-busy')).toBe('true');
		expect(status.textContent).toContain('Loading stats…');
		expect(container.querySelectorAll('[data-skeleton]').length).toBeGreaterThan(0);
	});

	it('shows Channels tab only when channels exist, auto-selects it when VOD is empty, and emits kind Channel on select', async () => {
		const sampleChannels: TopMediaStatDto[] = [
			{
				ratingKey: 'channel:espn',
				title: 'ESPN HD',
				playCount: 14,
				watchDurationSec: 21_600,
				thumbUrl: null
			},
			{
				ratingKey: 'channel:bbc',
				title: 'BBC News',
				playCount: 4,
				watchDurationSec: 5_400,
				thumbUrl: null
			}
		];
		const onselect = vi.fn();

		const { rerender } = render(TopWatchedPanel, {
			props: {
				shows: sampleShows,
				movies: sampleMovies,
				channels: [],
				range: '30d',
				metric: 'duration',
				onselect
			}
		});
		expect(screen.queryByRole('tab', { name: 'Channels' })).toBeNull();

		// When only channels have plays, Channels tab appears and auto-selects
		await rerender({
			shows: [],
			movies: [],
			channels: sampleChannels,
			range: '30d',
			metric: 'duration',
			onselect
		});
		const channelsTab = screen.getByRole('tab', { name: 'Channels' });
		expect(channelsTab.getAttribute('aria-selected')).toBe('true');
		const espnBtn = screen.getByRole('button', { name: /ESPN HD/ });
		expect(espnBtn.getAttribute('title')).toBe('Filter playback log for ESPN HD');
		await fireEvent.click(espnBtn);
		expect(onselect).toHaveBeenCalledWith({ ...sampleChannels[0], kind: 'Channel' }, espnBtn);

		// When channels clear out, active tab falls back cleanly to Shows
		await rerender({
			shows: sampleShows,
			movies: [],
			channels: [],
			range: '30d',
			metric: 'duration',
			onselect
		});
		expect(screen.queryByRole('tab', { name: 'Channels' })).toBeNull();
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');
	});
});
