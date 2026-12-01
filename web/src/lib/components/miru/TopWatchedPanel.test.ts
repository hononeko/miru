import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import TopWatchedPanel, { type TopWatchedItem } from './TopWatchedPanel.svelte';

const sampleItems: TopWatchedItem[] = [
	{
		ratingKey: 'rk-1',
		title: 'Severance',
		kind: 'TV Show',
		playCount: 10,
		watchDurationSec: 36_000,
		thumbUrl: '/api/v1/media/rk-1/thumb'
	},
	{
		ratingKey: 'rk-2',
		title: 'Spirited Away',
		kind: 'Movie',
		playCount: 5,
		watchDurationSec: 9_000,
		thumbUrl: null
	}
];

describe('TopWatchedPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders loading and empty states when items are empty', () => {
		const { rerender } = render(TopWatchedPanel, {
			props: {
				items: [],
				range: '30d',
				metric: 'duration',
				loading: true,
				onselect: vi.fn()
			}
		});

		expect(screen.getByRole('heading', { name: 'Top Watched (30d)' })).toBeTruthy();
		expect(screen.getByText('By watch time')).toBeTruthy();
		expect(screen.getByText('Loading stats…')).toBeTruthy();

		rerender({
			items: [],
			range: '7d',
			metric: 'plays',
			loading: false,
			onselect: vi.fn()
		});

		expect(screen.getByRole('heading', { name: 'Top Watched (7d)' })).toBeTruthy();
		expect(screen.getByText('By plays')).toBeTruthy();
		expect(screen.getByText('No plays in this range')).toBeTruthy();
	});

	it('highlights rank 01, renders clean text-first rows without posters, and sizes duration proportion bars', () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				items: sampleItems,
				range: '30d',
				metric: 'duration',
				onselect: vi.fn()
			}
		});

		const rank1 = screen.getByText('01');
		const rank2 = screen.getByText('02');
		expect(rank1.className).toContain('text-primary-text');
		expect(rank2.className).toContain('text-fg-muted');
		expect(container.querySelector('img')).toBeNull();
		expect(screen.getAllByText('Spirited Away')).toHaveLength(1);

		// Duration mode shows watch time on right and play count in meta
		expect(screen.getByText('TV Show · 10 plays')).toBeTruthy();
		expect(screen.getByText('10h 0m')).toBeTruthy();
		expect(screen.getByText('Movie · 5 plays')).toBeTruthy();
		expect(screen.getByText('2h 30m')).toBeTruthy();

		// Share bars: 36000/36000 = 100%, 9000/36000 = 25%
		const bars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(bars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.25)']);
		expect(bars[0].className).toContain('bg-cyan');
		expect(bars[0].className).not.toContain('bg-cyan/55');
		expect(bars[1].className).toContain('bg-cyan/55');
	});

	it('swaps primary metric, meta line, header subtitle, and bar proportions when metric is plays', () => {
		const { container } = render(TopWatchedPanel, {
			props: {
				items: sampleItems,
				range: '90d',
				metric: 'plays',
				onselect: vi.fn()
			}
		});

		expect(screen.getByText('By plays')).toBeTruthy();
		expect(screen.getByText('TV Show · 10h 0m')).toBeTruthy();
		expect(screen.getByText('10 plays')).toBeTruthy();
		expect(screen.getByText('Movie · 2h 30m')).toBeTruthy();
		expect(screen.getByText('5 plays')).toBeTruthy();

		const bars = Array.from(container.querySelectorAll<HTMLElement>('[data-share-bar]'));
		expect(bars.map((b) => b.style.transform)).toEqual(['scaleX(1)', 'scaleX(0.5)']);
	});

	it('calls onselect with the clicked item and exposes clear click affordances', async () => {
		const onselect = vi.fn();
		render(TopWatchedPanel, {
			props: {
				items: sampleItems,
				range: '30d',
				metric: 'duration',
				onselect
			}
		});

		const buttons = screen.getAllByRole('button');
		expect(buttons).toHaveLength(2);
		expect(buttons[0].getAttribute('title')).toBe('View details for Severance');
		expect(buttons[0].querySelector('svg')).toBeTruthy();

		await fireEvent.click(buttons[1]);
		expect(onselect).toHaveBeenCalledTimes(1);
		expect(onselect).toHaveBeenCalledWith(sampleItems[1], buttons[1]);
	});
});
