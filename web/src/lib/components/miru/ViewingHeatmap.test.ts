import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { HeatmapCellDto, HeatmapRange, HeatmapStatsResponse, HistoryItemDto } from '$api/types';
import { formatDurationSec } from '$lib/format/datetime';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import ViewingHeatmap from './ViewingHeatmap.svelte';

const DAY_NAMES = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const LAST_DAY_MS = Date.UTC(2026, 10, 24); // Tuesday

function buildSampleHeatmap(range: HeatmapRange): HeatmapStatsResponse {
	const dayCount = range === '7d' ? 7 : 30;
	const cells: HeatmapCellDto[] = [];
	for (let d = dayCount - 1; d >= 0; d--) {
		const day = new Date(LAST_DAY_MS - d * 86_400_000);
		const date = day.toISOString().slice(0, 10);
		const dayOfWeek = (day.getUTCDay() + 6) % 7;
		for (let hour = 0; hour < 24; hour++) {
			const isPeak = date === '2026-11-20' && hour === 21;
			cells.push({
				date,
				dayOfWeek,
				dayName: DAY_NAMES[dayOfWeek],
				hour,
				playCount: isPeak ? 8 : 0,
				watchDurationSec: isPeak ? 14_400 : 0
			});
		}
	}
	return {
		range,
		fromMs: LAST_DAY_MS - (dayCount - 1) * 86_400_000,
		timeZone: 'UTC',
		totalPlays: 8,
		totalWatchDurationSec: 14_400,
		maxCellPlays: 8,
		maxCellWatchDurationSec: 14_400,
		peakDate: '2026-11-20',
		peakDayName: 'Fri',
		peakHour: 21,
		cells
	};
}

function renderHeatmap(range: HeatmapRange, overrides: Record<string, unknown> = {}) {
	const onchangeRange = vi.fn();
	render(ViewingHeatmap, {
		props: { heatmap: buildSampleHeatmap(range), range, loading: false, onchangeRange, ...overrides }
	});
	return { onchangeRange };
}

function rowLabels(): string[] {
	return screen
		.getAllByTestId('heatmap-day')
		.map((row) => row.firstElementChild?.textContent?.replace(/\s+/g, ' ').trim() ?? '');
}

describe('ViewingHeatmap', () => {
	afterEach(() => {
		cleanup();
	});

	it('shows one dated row per day of the last week, newest first, and describes the clicked cell', async () => {
		const { onchangeRange } = renderHeatmap('7d');

		expect(screen.getByText('Viewing Heatmap (7d)')).toBeTruthy();
		expect(screen.getByRole('button', { name: /Peak Fri 11-20 21:00 UTC/ })).toBeTruthy();
		expect(rowLabels()).toEqual([
			'Tue 11-24',
			'Mon 11-23',
			'Sun 11-22',
			'Sat 11-21',
			'Fri 11-20',
			'Thu 11-19',
			'Wed 11-18'
		]);

		await fireEvent.click(
			screen.getByRole('button', { name: 'Fri 2026-11-20 21:00–21:59 UTC: 8 plays, 4h 0m' })
		);
		const readout = screen.getByTestId('heatmap-cell-readout');
		expect(readout.textContent).toContain('Fri 2026-11-20 · 21:00–21:59 UTC');
		expect(readout.textContent).toContain('8 plays');
		expect(readout.textContent).toContain('4h 0m');

		const ranges = screen.getByRole('radiogroup', { name: 'Heatmap time range' });
		expect(Array.from(ranges.querySelectorAll('button'), (b) => b.textContent?.trim())).toEqual(['7d', '30d']);
		await fireEvent.click(screen.getByRole('radio', { name: '30d' }));
		expect(onchangeRange).toHaveBeenCalledWith('30d');
	});

	it('shades one play visibly apart from none and keeps 24px cell targets on desktop', () => {
		const heatmap = buildSampleHeatmap('7d');
		heatmap.cells = heatmap.cells.map((cell) =>
			cell.date === '2026-11-20' && cell.hour === 20 ? { ...cell, playCount: 1, watchDurationSec: 1_800 } : cell
		);
		renderHeatmap('7d', { heatmap });

		const cellAt = (hour: number) =>
			screen.getByRole('button', { name: new RegExp(`^Fri .*${String(hour).padStart(2, '0')}:00–`) });
		// The ramp's tokens are each at least 3:1 against an empty cell in both themes (app.css)
		expect(cellAt(19).className).toContain('bg-subtle/60');
		expect(cellAt(20).className).toContain('bg-heat-1');
		expect(cellAt(21).className).toContain('bg-heat-4');
		// 24 px target height across desktop cells
		expect(cellAt(20).className).toContain('h-6');
	});

	it('applies a minimum peak ceiling so a lone single-play cell does not render as orange Peak', () => {
		const sparse = buildSampleHeatmap('7d');
		sparse.maxCellPlays = 1;
		sparse.totalPlays = 1;
		sparse.maxCellWatchDurationSec = 1_800;
		sparse.totalWatchDurationSec = 1_800;
		sparse.cells = sparse.cells.map((cell) =>
			cell.date === '2026-11-20' && cell.hour === 21
				? { ...cell, playCount: 1, watchDurationSec: 1_800 }
				: { ...cell, playCount: 0, watchDurationSec: 0 }
		);
		renderHeatmap('7d', { heatmap: sparse });

		const loneCell = screen.getByRole('button', { name: 'Fri 2026-11-20 21:00–21:59 UTC: 1 play, 30m' });
		expect(loneCell.className).toContain('bg-heat-1');
		expect(loneCell.className).not.toContain('bg-heat-4');
	});

	it('shows thirty distinct dated rows for 30d', () => {
		renderHeatmap('30d');
		const labels = rowLabels();
		expect(labels).toHaveLength(30);
		expect(new Set(labels).size).toBe(30);
		expect(labels.at(-1)).toBe('Mon 10-26');
	});

	it('is a single tab stop that arrow keys move through', async () => {
		renderHeatmap('7d');
		const cellAt = (row: number, hour: number) =>
			document.querySelector<HTMLElement>(`[data-row="${row}"][data-hour="${hour}"]`)!;
		const tabStops = () => Array.from(document.querySelectorAll('[data-row][tabindex="0"]'));

		expect(tabStops()).toEqual([cellAt(0, 0)]);

		cellAt(0, 0).focus();
		await fireEvent.keyDown(cellAt(0, 0), { key: 'ArrowRight' });
		await fireEvent.keyDown(cellAt(0, 1), { key: 'ArrowDown' });
		expect(document.activeElement).toBe(cellAt(1, 1));
		expect(tabStops()).toEqual([cellAt(1, 1)]);

		// Nothing beyond the edge to move to
		cellAt(0, 0).focus();
		await fireEvent.keyDown(cellAt(0, 0), { key: 'ArrowUp' });
		expect(document.activeElement).toBe(cellAt(0, 0));
	});

	it('names the metric that shades the cells and a missing heatmap', () => {
		renderHeatmap('7d', { metric: 'duration' });
		expect(screen.getByText(/Shaded by watch time/i)).toBeTruthy();
		cleanup();

		const readout = () => screen.getByTestId('heatmap-cell-readout').textContent?.trim();
		renderHeatmap('7d', { heatmap: null, loading: true });
		expect(screen.getByText('Loading heatmap…')).toBeTruthy();
		expect(readout()).toBe('');
		cleanup();

		// A failed request shows an alert with Retry instead of "No plays in this range"
		const onRetry = vi.fn();
		renderHeatmap('7d', {
			heatmap: null,
			error: 'Couldn’t load viewing heatmap.',
			onRetry
		});
		expect(screen.getByRole('alert').textContent).toContain('Couldn’t load viewing heatmap.');
		expect(screen.queryByText('No plays in this range')).toBeNull();
		expect(readout()).toBe('');
		fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		expect(onRetry).toHaveBeenCalledTimes(1);
		cleanup();

		renderHeatmap('7d', { heatmap: { ...buildSampleHeatmap('7d'), totalPlays: 0 } });
		expect(readout()).toBe('No plays in this range');
	});

	it('renders an inline alert with Retry on mobile viewports when heatmap loading fails', async () => {
		mockCompactViewport(true);
		const onRetry = vi.fn();
		try {
			renderHeatmap('7d', {
				heatmap: null,
				error: 'Couldn’t load viewing heatmap.',
				onRetry
			});
			expect(screen.getByTestId('viewing-heatmap-mobile')).toBeTruthy();
			expect(screen.getByRole('alert').textContent).toContain('Couldn’t load viewing heatmap.');
			expect(screen.queryByText('No plays in this range')).toBeNull();
			await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
			expect(onRetry).toHaveBeenCalledTimes(1);
		} finally {
			vi.restoreAllMocks();
		}
	});

	it('previews the hovered cell without moving the selection or the tab stop', async () => {
		renderHeatmap('7d');
		const cellAt = (row: number, hour: number) =>
			document.querySelector<HTMLElement>(`[data-row="${row}"][data-hour="${hour}"]`)!;
		const tabStops = () => Array.from(document.querySelectorAll('[data-row][tabindex="0"]'));
		const highlighted = () => Array.from(document.querySelectorAll('[data-row].ring-1, [data-row].ring-2'));
		const readout = () => screen.getByTestId('heatmap-cell-readout').textContent;
		const grid = screen.getByRole('group', { name: 'Plays by day and hour' });

		await fireEvent.mouseEnter(cellAt(4, 21));
		expect(readout()).toContain('Fri 2026-11-20 · 21:00–21:59 UTC');
		expect(highlighted()).toEqual([cellAt(4, 21)]);
		expect(tabStops()).toEqual([cellAt(0, 0)]);

		await fireEvent.mouseLeave(grid);
		expect(readout()).toContain('8 plays · 4h 0m total watch time');
		expect(highlighted()).toEqual([]);

		await fireEvent.click(cellAt(1, 5));
		await fireEvent.mouseEnter(cellAt(4, 21));
		expect(tabStops()).toEqual([cellAt(1, 5)]);
		await fireEvent.mouseLeave(grid);
		expect(readout()).toContain('Mon 2026-11-23 · 05:00–05:59 UTC');
		expect(highlighted()).toEqual([cellAt(1, 5)]);

		// Moving by keyboard wins over a mouse left resting on the grid
		await fireEvent.mouseEnter(cellAt(4, 21));
		await fireEvent.keyDown(cellAt(1, 5), { key: 'ArrowRight' });
		expect(readout()).toContain('Mon 2026-11-23 · 06:00–06:59 UTC');
	});
});

function historyItem(id: string, overrides: Partial<HistoryItemDto>): HistoryItemDto {
	return {
		id,
		serverId: 'srv-plex',
		userId: `u-${id}`,
		ratingKey: `rk-${id}`,
		mediaType: 'movie',
		title: `Title ${id}`,
		durationMs: 3_600_000,
		viewOffsetMs: 1_800_000,
		watchedDurationSec: 1_800,
		pausedDurationSec: 0,
		completionPercent: 50,
		isWatched: false,
		streamDecision: 'direct_play',
		hwTranscode: false,
		startedAtMs: Date.UTC(2026, 10, 20, 20, 30),
		stoppedAtMs: Date.UTC(2026, 10, 20, 21, 10),
		...overrides
	} as HistoryItemDto;
}

const historyPage = (items: HistoryItemDto[], totalCount: number) =>
	({
		data: { items, page: 1, pageSize: 5, totalCount, totalPages: Math.ceil(totalCount / 5) },
		response: new Response(null, { status: 200 })
	}) as never;

const peakCell = () => screen.getByRole('button', { name: /21:00–21:59 UTC: 8 plays/ });
const emptyCell = () => screen.getAllByRole('button', { name: /00:00–00:59 UTC: 0 plays/ })[0];
const popover = () => screen.queryByTestId('heatmap-cell-popover');

describe('ViewingHeatmap cell popover', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('lists the plays that stopped in a clicked cell, linking to all of them in History', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(
			historyPage(
				[
					historyItem('ep', {
						mediaType: 'episode',
						title: 'Woe’s Hollow',
						grandparentTitle: 'Severance',
						parentIndex: 2,
						mediaIndex: 4,
						displayName: 'Elena',
						username: 'elena',
						watchedDurationSec: 2_880
					}),
					historyItem('film', { title: 'Dune: Part Two', year: 2024, username: 'omar', watchedDurationSec: 3_960 })
				],
				8
			)
		);
		renderHeatmap('7d', { serverId: 'srv-plex' });

		await fireEvent.click(peakCell());

		const from = '2026-11-20T21:00:00.000Z';
		const to = '2026-11-20T21:59:59.999Z';
		expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
			params: { query: { from, to, serverId: 'srv-plex', page: 1, pageSize: 5 } },
			signal: expect.any(AbortSignal)
		});
		const content = await screen.findByTestId('heatmap-cell-popover');
		expect(peakCell().getAttribute('aria-expanded')).toBe('true');
		await waitFor(() => expect(within(content).getByText('Severance')).toBeTruthy());
		expect(within(content).getByText('S02 · E04 — Woe’s Hollow')).toBeTruthy();
		expect(within(content).getByText('Elena')).toBeTruthy();
		expect(within(content).getByText(formatDurationSec(2_880))).toBeTruthy();
		// Without a display name the viewer's username shows
		expect(within(content).getByText('omar')).toBeTruthy();
		expect(within(content).getByText('+6 more')).toBeTruthy();
		expect(within(content).getByText(/8 plays/)).toBeTruthy();

		const link = within(content).getByRole('link', { name: /View all in History/ });
		expect(link.getAttribute('href')).toBe(`/history?${new URLSearchParams({ from, to, serverId: 'srv-plex' })}`);
		expect(link.getAttribute('target')).toBeNull();

		// Clicking the open cell again closes it
		await fireEvent.click(peakCell());
		await waitFor(() => expect(popover()).toBeNull());
		expect(peakCell().getAttribute('aria-expanded')).toBe('false');

		// Clicking the Peak shortcut chip opens the peak cell's popover directly
		await fireEvent.click(screen.getByRole('button', { name: /Peak Fri 11-20 21:00 UTC/ }));
		expect(await screen.findByTestId('heatmap-cell-popover')).toBeTruthy();
		expect(peakCell().getAttribute('aria-expanded')).toBe('true');
	});

	it('shows an empty hour without a request and reports a failed load', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			error: { title: 'Server Error', status: 500 },
			response: new Response(null, { status: 500 })
		} as never);
		renderHeatmap('7d');

		await fireEvent.click(emptyCell());
		const content = await screen.findByTestId('heatmap-cell-popover');
		expect(within(content).getByText('No plays recorded in this hour.')).toBeTruthy();
		expect(within(content).queryByRole('link')).toBeNull();
		expect(getSpy).not.toHaveBeenCalled();

		await fireEvent.click(peakCell());
		await waitFor(() =>
			expect(within(screen.getByTestId('heatmap-cell-popover')).getByRole('alert').textContent).toContain(
				'Couldn’t load plays for this hour.'
			)
		);
		// No server filter on the dashboard means none on the request
		expect(getSpy.mock.calls[0][1]).toEqual({
			params: { query: expect.objectContaining({ serverId: undefined }) },
			signal: expect.any(AbortSignal)
		});
	});

	it('closes on Escape and gives the focus back to the cell', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(historyPage([historyItem('film', {})], 8));
		renderHeatmap('7d');

		const cell = peakCell();
		cell.focus();
		await fireEvent.click(cell);
		await screen.findByTestId('heatmap-cell-popover');

		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => expect(popover()).toBeNull());
		expect(document.activeElement).toBe(cell);
	});

	it('ignores the slower answer for a cell that is no longer open', async () => {
		let answerFirst: (value: unknown) => void = () => {};
		vi.spyOn(api, 'GET').mockImplementationOnce(
			(() => new Promise((resolve) => (answerFirst = resolve))) as never
		);
		renderHeatmap('7d');

		await fireEvent.click(peakCell());
		await fireEvent.click(emptyCell());
		answerFirst(historyPage([historyItem('late', { title: 'Late answer' })], 8));

		const content = await screen.findByTestId('heatmap-cell-popover');
		await waitFor(() => expect(within(content).getByText('No plays recorded in this hour.')).toBeTruthy());
		expect(within(content).queryByText('Late answer')).toBeNull();
	});
});

function mockCompactViewport(matches: boolean) {
	vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
		matches: matches && query.includes('1023px'),
		media: query,
		onchange: null,
		addEventListener: vi.fn(),
		removeEventListener: vi.fn(),
		addListener: vi.fn(),
		removeListener: vi.fn(),
		dispatchEvent: vi.fn()
	}) as unknown as MediaQueryList);
}

describe('ViewingHeatmap mobile / compact view', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('renders 6 four-hour blocks fitting full width and opens a bottom sheet with 4 selectable UTC hours', async () => {
		mockCompactViewport(true);
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(
			historyPage(
				[
					historyItem('ep', {
						mediaType: 'episode',
						title: 'Woe’s Hollow',
						grandparentTitle: 'Severance',
						parentIndex: 2,
						mediaIndex: 4,
						displayName: 'Elena',
						username: 'elena',
						watchedDurationSec: 2_880
					})
				],
				8
			)
		);

		renderHeatmap('7d', { serverId: 'srv-plex' });

		expect(screen.getByTestId('viewing-heatmap-mobile')).toBeTruthy();
		expect(screen.getByRole('group', { name: 'Plays by day and 4-hour block' })).toBeTruthy();

		// Friday 20:00-23:59 block contains the peak 21:00 hour (8 plays)
		const eveningBlock = screen.getByRole('button', {
			name: /Fri 2026-11-20 20:00–23:59 UTC: 8 plays/
		});
		expect(eveningBlock.className).toContain('bg-heat-4');
		expect(eveningBlock.className).toContain('h-9');

		await fireEvent.click(eveningBlock);

		const sheet = await screen.findByTestId('heatmap-mobile-sheet');
		const hourRadios = within(sheet).getAllByRole('radio');
		expect(hourRadios).toHaveLength(4);
		// Auto-selects the busiest hour (21:00) inside the 4-hour block
		expect(within(sheet).getByRole('radio', { name: /21:00/ }).getAttribute('aria-checked')).toBe('true');

		await waitFor(() => expect(within(sheet).getByText('Severance')).toBeTruthy());
		expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
			params: {
				query: {
					from: '2026-11-20T21:00:00.000Z',
					to: '2026-11-20T21:59:59.999Z',
					serverId: 'srv-plex',
					page: 1,
					pageSize: 5
				}
			},
			signal: expect.any(AbortSignal)
		});

		// Switching to an empty hour in the same block shows empty copy without fetching
		await fireEvent.click(within(sheet).getByRole('radio', { name: /20:00/ }));
		expect(within(sheet).getByText('No plays recorded in this hour.')).toBeTruthy();
	});

	it('paginates 30d into 7-day weeks on compact viewports without rendering a 30-row wall', async () => {
		mockCompactViewport(true);
		renderHeatmap('30d');

		expect(screen.getAllByTestId('heatmap-day')).toHaveLength(7);
		expect(screen.getByTestId('heatmap-mobile-window').textContent?.trim()).toBe('11-18 – 11-24');

		const prevBtn = screen.getByRole('button', { name: 'Previous 7 days' });
		const nextBtn = screen.getByRole('button', { name: 'Next 7 days' }) as HTMLButtonElement;
		expect(nextBtn.disabled).toBe(true);

		await fireEvent.click(prevBtn);
		expect(screen.getByTestId('heatmap-mobile-window').textContent?.trim()).toBe('11-11 – 11-17');
		expect(nextBtn.disabled).toBe(false);
	});

	it('renders timezone-adjusted heatmap peak, labels, and exact UTC click-through bounds', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Berlin', timeFormat: '24h' };
		const peakFromMs = Date.UTC(2026, 10, 20, 23, 0, 0, 0); // 2026-11-21 00:00 CET (GMT+1)
		const peakToMs = Date.UTC(2026, 10, 20, 23, 59, 59, 999);
		const cells: HeatmapCellDto[] = Array.from({ length: 24 }, (_, hour) => ({
			date: '2026-11-21',
			dayOfWeek: 5,
			dayName: 'Sat',
			hour,
			playCount: hour === 0 ? 5 : 0,
			watchDurationSec: hour === 0 ? 7_200 : 0,
			fromMs: peakFromMs + hour * 3_600_000,
			toMs: peakToMs + hour * 3_600_000
		}));
		const berlinHeatmap: HeatmapStatsResponse = {
			range: '7d',
			fromMs: peakFromMs,
			timeZone: 'Europe/Berlin',
			totalPlays: 5,
			totalWatchDurationSec: 7_200,
			maxCellPlays: 5,
			maxCellWatchDurationSec: 7_200,
			peakDate: '2026-11-21',
			peakDayName: 'Sat',
			peakHour: 0,
			cells
		};
		const onInspectHour = vi.fn();
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { items: [], page: 1, pageSize: 5, totalCount: 0, totalPages: 0 },
			response: new Response(null, { status: 200 })
		} as never);

		render(ViewingHeatmap, {
			props: {
				heatmap: berlinHeatmap,
				range: '7d',
				metric: 'plays',
				onchangeRange: vi.fn(),
				onInspectHour
			}
		});

		const peakBtn = screen.getByRole('button', { name: /Peak Sat 11-21 00:00 (CET|GMT\+1)/ });
		expect(peakBtn).toBeTruthy();

		await fireEvent.click(peakBtn);
		await waitFor(() =>
			expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
				params: {
					query: expect.objectContaining({
						from: '2026-11-20T23:00:00.000Z',
						to: '2026-11-20T23:59:59.999Z'
					})
				},
				signal: expect.any(AbortSignal)
			})
		);

		const filterLink = await screen.findByRole('link', { name: 'Filter in Playback Log' });
		await fireEvent.click(filterLink);
		expect(onInspectHour).toHaveBeenCalledWith({
			from: '2026-11-20T23:00:00.000Z',
			to: '2026-11-20T23:59:59.999Z'
		});
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
	});

	it('anchors the grid timezone label to the newest day across a DST fall-back and handles midnight DST gap cells on mobile', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Berlin', timeFormat: '24h' };
		try {
			// 30d window crossing Europe/Berlin Oct 25 fall-back: Oct 12 is CEST (+02), Nov 10 is CET (+01)
			const oct12Start = Date.UTC(2026, 9, 11, 22, 0, 0); // 2026-10-12 00:00 CEST
			const nov10Start = Date.UTC(2026, 10, 9, 23, 0, 0); // 2026-11-10 00:00 CET
			const dstCells: HeatmapCellDto[] = [
				...Array.from({ length: 24 }, (_, hour) => ({
					date: '2026-10-12',
					dayOfWeek: 0,
					dayName: 'Mon',
					hour,
					playCount: hour === 20 ? 2 : 0,
					watchDurationSec: hour === 20 ? 3_600 : 0,
					fromMs: oct12Start + hour * 3_600_000,
					toMs: oct12Start + (hour + 1) * 3_600_000 - 1
				})),
				...Array.from({ length: 24 }, (_, hour) => ({
					date: '2026-11-10',
					dayOfWeek: 1,
					dayName: 'Tue',
					hour,
					playCount: hour === 21 ? 4 : 0,
					watchDurationSec: hour === 21 ? 7_200 : 0,
					fromMs: nov10Start + hour * 3_600_000,
					toMs: nov10Start + (hour + 1) * 3_600_000 - 1
				}))
			];
			const dstHeatmap: HeatmapStatsResponse = {
				range: '30d',
				fromMs: oct12Start,
				timeZone: 'Europe/Berlin',
				totalPlays: 6,
				totalWatchDurationSec: 10_800,
				maxCellPlays: 4,
				maxCellWatchDurationSec: 7_200,
				peakDate: '2026-11-10',
				peakDayName: 'Tue',
				peakHour: 21,
				cells: dstCells
			};

			render(ViewingHeatmap, {
				props: {
					heatmap: dstHeatmap,
					range: '30d',
					metric: 'plays',
					onchangeRange: vi.fn()
				}
			});

			// Subtitle uses newest day's standard time label (CET / GMT+1), NOT stale 30-day-old CEST / GMT+2
			expect(screen.getByText(/^(CET|GMT\+1) · Shaded by play count$/)).toBeTruthy();
			// October cell still keeps its own CEST / GMT+2 label
			expect(
				screen.getByRole('button', { name: /Mon 2026-10-12 20:00–20:59 (CEST|GMT\+2): 2 plays/ })
			).toBeTruthy();

			// Mobile view with a midnight DST spring-forward gap cell (America/Havana 2024-03-10 hour 0 has null bounds)
			cleanup();
			mockCompactViewport(true);
			const havanaDayStart = Date.UTC(2024, 2, 10, 5, 0, 0); // 2024-03-10 01:00 CDT (-04)
			const havanaCells: HeatmapCellDto[] = Array.from({ length: 24 }, (_, hour) => ({
				date: '2024-03-10',
				dayOfWeek: 6,
				dayName: 'Sun',
				hour,
				playCount: hour === 1 ? 3 : 0,
				watchDurationSec: hour === 1 ? 5_400 : 0,
				fromMs: hour === 0 ? null : havanaDayStart + (hour - 1) * 3_600_000,
				toMs: hour === 0 ? null : havanaDayStart + hour * 3_600_000 - 1
			}));
			const havanaHeatmap: HeatmapStatsResponse = {
				range: '7d',
				fromMs: Date.UTC(2024, 2, 4, 5, 0, 0), // Earlier day in CST (-05)
				timeZone: 'America/Havana',
				totalPlays: 3,
				totalWatchDurationSec: 5_400,
				maxCellPlays: 3,
				maxCellWatchDurationSec: 5_400,
				peakDate: '2024-03-10',
				peakDayName: 'Sun',
				peakHour: 1,
				cells: havanaCells
			};
			vi.spyOn(api, 'GET').mockResolvedValue({
				data: { items: [], page: 1, pageSize: 5, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			} as never);

			render(ViewingHeatmap, {
				props: {
					heatmap: havanaHeatmap,
					range: '7d',
					metric: 'plays',
					onchangeRange: vi.fn()
				}
			});

			// Block 00:00–03:59 picks the valid hour 1 cell (CDT / GMT-4), NOT stale CST / GMT-5 from fromMs
			const blockBtn = screen.getByRole('button', {
				name: /Sun 2024-03-10 00:00–03:59 (CDT|GMT-4): 3 plays/
			});
			await fireEvent.click(blockBtn);
			expect(
				await screen.findByText(/Sun 2024-03-10 · 00:00–03:59 (CDT|GMT-4)/)
			).toBeTruthy();
		} finally {
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		}
	});

	it('marks the single peak cell with an inner dot, shows numeric legend thresholds, notes 4h peak shading on mobile, and hides usernames when showUser is false (F19, F20)', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			historyPage(
				[
					historyItem('ep', {
						title: 'Dune',
						displayName: 'Maya',
						username: 'maya'
					})
				],
				1
			)
		);

		// Desktop: single peak marker, numeric legend thresholds, and hidden username when showUser=false
		renderHeatmap('7d', { showUser: false, rangeNote: 'Max 30d window' });
		expect(screen.getAllByTestId('heatmap-peak-marker')).toHaveLength(1);
		const legend = screen.getByTestId('heatmap-legend');
		expect(legend.textContent).toContain('0');
		expect(legend.textContent).toContain('Peak (8 plays)');
		expect(screen.getByText(/Max 30d window/)).toBeTruthy();

		await fireEvent.click(peakCell());
		const content = await screen.findByTestId('heatmap-cell-popover');
		await waitFor(() => expect(within(content).getByText('Dune')).toBeTruthy());
		expect(within(content).queryByText('Maya')).toBeNull();

		// Mobile: 4h blocks peak-hour subtitle note and peak marker
		cleanup();
		mockCompactViewport(true);
		renderHeatmap('7d', { showUser: false });
		expect(screen.getByText(/4h blocks · shaded by peak hour/)).toBeTruthy();
		expect(screen.getAllByTestId('heatmap-peak-marker')).toHaveLength(1);
		expect(screen.getByTestId('heatmap-legend').textContent).toContain('Peak (8)');
	});
});
