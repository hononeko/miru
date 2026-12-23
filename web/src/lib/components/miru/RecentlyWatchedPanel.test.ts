import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { HistoryItemDto } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import RecentlyWatchedPanel from './RecentlyWatchedPanel.svelte';

function makePlay(id: string, title: string): HistoryItemDto {
	return {
		id,
		serverId: 'srv-1',
		serverName: 'Home Plex',
		serverType: 'plex',
		userId: 'u-1',
		username: 'alice',
		displayName: 'Alice',
		userDeactivated: false,
		ratingKey: `rk-${id}`,
		mediaType: 'movie',
		title,
		thumbUrl: `/api/v1/media/rk-${id}/thumb`,
		durationMs: 7_200_000,
		viewOffsetMs: 7_200_000,
		watchedDurationSec: 5_400,
		pausedDurationSec: 0,
		completionPercent: 100,
		isWatched: true,
		streamDecision: 'direct_play',
		hwTranscode: false,
		startedAtMs: 1_700_000_000_000,
		stoppedAtMs: 1_700_005_400_000
	};
}

describe('RecentlyWatchedPanel', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders loading, empty, and error states cleanly with retry recovery', async () => {
		const onRetry = vi.fn();
		const { rerender } = render(RecentlyWatchedPanel, {
			props: { items: [], loading: true, analyticsHref: '/history' }
		});
		expect(screen.getByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		expect(screen.getByText('Loading recent plays…')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe('/history');

		rerender({ items: [], loading: false, analyticsHref: '/history' });
		expect(screen.getByText('No plays recorded yet')).toBeTruthy();

		rerender({
			items: [],
			loading: false,
			error: 'Database unavailable',
			onRetry,
			analyticsHref: '/history?serverId=srv-jf'
		});
		expect(screen.getByRole('alert').textContent).toContain('Database unavailable');
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		expect(onRetry).toHaveBeenCalledTimes(1);
		expect(screen.getByRole('link', { name: 'Analytics & History →' }).getAttribute('href')).toBe(
			'/history?serverId=srv-jf'
		);
	});

	it('renders accessible article PlayRow poster cards with concise media and play-detail triggers and hides viewer names when showUser is false', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onOpenPlay = vi.fn();
		const items = [makePlay('h-1', 'Spirited Away'), makePlay('h-2', 'Akira')];
		const { container, rerender } = render(RecentlyWatchedPanel, {
			props: {
				items,
				showUser: true,
				onOpenPlay,
				analyticsHref: '/history'
			}
		});

		expect(screen.getByText('Spirited Away')).toBeTruthy();
		expect(screen.getByText('Akira')).toBeTruthy();
		expect(container.querySelector('.xl\\:grid-cols-2')).toBeTruthy();
		const firstRow = screen.getAllByTestId('play-row')[0];
		expect(firstRow.tagName).toBe('DIV');
		expect(firstRow.className).toContain('border-border');
		expect(firstRow.className).toContain('bg-surface');
		expect(container.querySelector('img[src="/api/v1/media/rk-h-1/thumb?serverId=srv-1&w=160"]')).toBeTruthy();
		expect(screen.getAllByText(/Alice/).length).toBe(2);

		await fireEvent.click(screen.getByRole('button', { name: 'Spirited Away' }));
		expect(openSpy).toHaveBeenCalledWith(
			'rk-h-1',
			expect.objectContaining({ serverId: 'srv-1' })
		);

		await fireEvent.click(screen.getByRole('button', { name: 'Details for Spirited Away' }));
		expect(onOpenPlay).toHaveBeenCalledWith(items[0]);

		rerender({
			items: [{ ...makePlay('h-1', 'Spirited Away'), thumbUrl: null }],
			showUser: false,
			onOpenPlay,
			analyticsHref: '/history'
		});
		expect(screen.queryByText(/Alice/)).toBeNull();
		expect(container.querySelector('img')).toBeNull();
		vi.restoreAllMocks();
	});

	it('marks only newly arrived plays with the sweepIn handoff accent class', () => {
		const { container } = render(RecentlyWatchedPanel, {
			props: {
				items: [makePlay('h-new', 'Dune: Part Two'), makePlay('h-old', 'Akira')],
				arrivedIds: new Set(['h-new']),
				analyticsHref: '/history'
			}
		});

		const arrivedWrappers = container.querySelectorAll('[data-arrived="true"]');
		expect(arrivedWrappers).toHaveLength(1);
		const rows = screen.getAllByTestId('play-row');
		expect(rows[0].className).toContain('miru-recent-arrived');
		expect(rows[1].className).not.toContain('miru-recent-arrived');
	});

	it('omits music tracks and keeps the Recently Watched heading', () => {
		render(RecentlyWatchedPanel, {
			props: {
				items: [
					{ ...makePlay('h-trk', 'Feather'), mediaType: 'track', grandparentTitle: 'Nujabes' },
					makePlay('h-mov', 'Spirited Away')
				],
				analyticsHref: '/history'
			}
		});

		expect(screen.getByRole('heading', { name: 'Recently Watched' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Recently Played' })).toBeNull();
		expect(screen.getByText('Spirited Away')).toBeTruthy();
		expect(screen.queryByText('Feather')).toBeNull();
	});
});
