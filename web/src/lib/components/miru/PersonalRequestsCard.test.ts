import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PersonalRequestFunnelResponse, PersonalWaitingRequestDto } from '$api/types';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import PersonalRequestsCard from './PersonalRequestsCard.svelte';

const NOW_MS = Date.UTC(2026, 11, 15, 18, 0, 0);
const DAY_MS = 86_400_000;

function makeWaitingItem(
	overrides: Partial<PersonalWaitingRequestDto> = {}
): PersonalWaitingRequestDto {
	return {
		requestId: 101,
		mediaType: 'movie',
		title: 'Dune: Part Two',
		year: 2024,
		is4k: true,
		serverId: 'srv-plex',
		ratingKey: 'rk-dune',
		thumbUrl: '/api/v1/media/rk-dune/thumb?serverId=srv-plex',
		requestedAtMs: NOW_MS - 20 * DAY_MS,
		availableAtMs: NOW_MS - 14 * DAY_MS,
		...overrides
	};
}

function makeFunnelData(
	overrides: Partial<PersonalRequestFunnelResponse> = {}
): PersonalRequestFunnelResponse {
	return {
		seerrConfigured: true,
		seerrEnabled: true,
		hasAnyRequests: true,
		range: 'all',
		requestedCount: 12,
		availableCount: 10,
		pendingCount: 2,
		watchedByYouCount: 4,
		completedByYouCount: 3,
		unwatchedAvailableCount: 6,
		availableRatePercent: 83.3,
		watchedByYouRatePercent: 40.0,
		completedByYouRatePercent: 30.0,
		medianTimeToFirstPlaySec: 2 * 86_400 + 4 * 3_600,
		waitingToWatchTotalCount: 6,
		waitingToWatch: [
			makeWaitingItem({ requestId: 101, title: 'Dune: Part Two', year: 2024, is4k: true }),
			makeWaitingItem({
				requestId: 102,
				mediaType: 'tv',
				title: 'Severance',
				year: 2022,
				is4k: false,
				ratingKey: 'rk-sev',
				thumbUrl: null,
				availableAtMs: NOW_MS - 5 * DAY_MS
			})
		],
		...overrides
	};
}

describe('PersonalRequestsCard', () => {
	beforeEach(() => {
		vi.useFakeTimers();
		vi.setSystemTime(NOW_MS);
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		serversStore.reset();
	});

	afterEach(() => {
		cleanup();
		vi.useRealTimers();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		serversStore.reset();
	});

	it('renders 4 KPI tiles, waiting-to-watch preview with overflow notice, and handles range and item clicks', async () => {
		const onRangeChange = vi.fn();
		const onSelectItem = vi.fn();

		render(PersonalRequestsCard, {
			props: {
				data: makeFunnelData(),
				range: 'all',
				onRangeChange,
				onSelectItem
			}
		});

		const region = screen.getByRole('region', { name: 'Your Requests' });
		const heading = within(region).getByRole('heading', { level: 2, name: 'Your Requests' });
		expect(heading.className).toContain('text-base');
		expect(region.textContent).toContain('Track your requested movies and shows');
		expect(region.textContent).not.toContain('Seerr');

		expect(within(region).getByText('Requested')).toBeTruthy();
		expect(within(region).getByText('12')).toBeTruthy();
		expect(region.textContent).toContain('2 pending');

		expect(within(region).getByText('Available')).toBeTruthy();
		expect(within(region).getByText('10')).toBeTruthy();
		expect(region.textContent).toContain('83.3% of requested');

		expect(within(region).getByText('Watched by you')).toBeTruthy();
		expect(within(region).getByText('4')).toBeTruthy();
		expect(region.textContent).toContain('40% of available');
		expect(region.textContent).toContain('3 completed');

		expect(within(region).getByText('Median wait')).toBeTruthy();
		expect(within(region).getByText('2d 4h')).toBeTruthy();

		expect(within(region).getByText('Waiting to watch')).toBeTruthy();
		expect(within(region).getByText('Showing 2 most recent')).toBeTruthy();
		expect(within(region).getByText('4K')).toBeTruthy();
		expect(within(region).getByText('Available 14d ago')).toBeTruthy();
		expect(within(region).getByText('Available 5d ago')).toBeTruthy();

		await fireEvent.click(within(region).getByRole('radio', { name: '90d' }));
		expect(onRangeChange).toHaveBeenCalledWith('90d');

		const tvButton = within(region).getByRole('button', { name: /Severance/ });
		await fireEvent.click(tvButton);
		expect(onSelectItem).toHaveBeenCalledWith(
			expect.objectContaining({ requestId: 102, ratingKey: 'rk-sev', mediaType: 'tv' }),
			tvButton
		);
	});

	it('renders an inline empty state on a narrowed range with 0 requests and offers Show all time', async () => {
		const onRangeChange = vi.fn();
		const onSelectItem = vi.fn();

		render(PersonalRequestsCard, {
			props: {
				data: makeFunnelData({
					range: '90d',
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
				}),
				range: '90d',
				onRangeChange,
				onSelectItem
			}
		});

		const region = screen.getByRole('region', { name: 'Your Requests' });
		expect(within(region).getByText('No requests in the last 90 days.')).toBeTruthy();
		expect(within(region).queryByText('Waiting to watch')).toBeNull();

		await fireEvent.click(within(region).getByRole('button', { name: 'Show all time' }));
		expect(onRangeChange).toHaveBeenCalledWith('all');
	});

	it('renders em-dash median wait when null and displays inline retry banner on error', async () => {
		const onRetry = vi.fn();

		render(PersonalRequestsCard, {
			props: {
				data: makeFunnelData({
					watchedByYouCount: 0,
					completedByYouCount: 0,
					watchedByYouRatePercent: 0,
					completedByYouRatePercent: 0,
					medianTimeToFirstPlaySec: null,
					waitingToWatchTotalCount: 0,
					waitingToWatch: []
				}),
				range: 'all',
				error: "Couldn't load your requests.",
				onRangeChange: vi.fn(),
				onSelectItem: vi.fn(),
				onRetry
			}
		});

		const region = screen.getByRole('region', { name: 'Your Requests' });
		expect(within(region).getByText('—')).toBeTruthy();
		expect(region.textContent).toContain('6 waiting');
		expect(within(region).getByRole('alert').textContent).toContain("Couldn't load your requests.");

		await fireEvent.click(within(region).getByRole('button', { name: 'Retry' }));
		expect(onRetry).toHaveBeenCalledOnce();
	});

	it('keeps "0 completed" consistent when watchedByYouCount > 0 and renders multi-server compact ServerBadge chips', () => {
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

		render(PersonalRequestsCard, {
			props: {
				data: makeFunnelData({
					watchedByYouCount: 2,
					completedByYouCount: 0,
					unwatchedAvailableCount: 8,
					watchedByYouRatePercent: 20,
					waitingToWatch: [
						makeWaitingItem({ requestId: 101, serverId: 'srv-plex', title: 'Dune: Part Two' }),
						makeWaitingItem({ requestId: 102, serverId: 'srv-jelly', title: 'Severance', mediaType: 'tv' })
					]
				}),
				range: 'all',
				onRangeChange: vi.fn(),
				onSelectItem: vi.fn()
			}
		});

		const region = screen.getByRole('region', { name: 'Your Requests' });
		expect(region.textContent).toContain('20% of available');
		expect(region.textContent).toContain('0 completed');
		expect(region.textContent).not.toContain('8 waiting');
		expect(within(region).getByRole('button', { name: /Dune: Part Two/ }).textContent).toContain('PLEX');
		expect(within(region).getByRole('button', { name: /Severance/ }).textContent).toContain('JELLYFIN');
	});

	it('renders Show all / Show fewer toggle when waitingToWatchTotalCount > 5 and announces refreshing state', async () => {
		const onToggleExpanded = vi.fn();

		const { rerender } = render(PersonalRequestsCard, {
			props: {
				data: makeFunnelData({ waitingToWatchTotalCount: 8 }),
				range: 'all',
				expanded: false,
				refreshing: false,
				onRangeChange: vi.fn(),
				onToggleExpanded,
				onSelectItem: vi.fn()
			}
		});

		const region = screen.getByRole('region', { name: 'Your Requests' });
		const showAllBtn = within(region).getByRole('button', { name: 'Show all (8)' });
		expect(showAllBtn.getAttribute('aria-expanded')).toBe('false');
		await fireEvent.click(showAllBtn);
		expect(onToggleExpanded).toHaveBeenCalledTimes(1);

		await rerender({
			data: makeFunnelData({ waitingToWatchTotalCount: 8 }),
			range: '90d',
			expanded: true,
			refreshing: true,
			onRangeChange: vi.fn(),
			onToggleExpanded,
			onSelectItem: vi.fn()
		});

		const showFewerBtn = within(region).getByRole('button', { name: 'Show fewer' });
		expect(showFewerBtn.getAttribute('aria-expanded')).toBe('true');
		expect((showFewerBtn as HTMLButtonElement).disabled).toBe(true);
		expect(region.querySelector('[aria-busy="true"]')).not.toBeNull();
		const status = within(region).getByRole('status');
		expect(status.getAttribute('aria-live')).toBe('polite');
		expect(status.textContent?.trim()).toBe('Updating requests…');
	});
});
