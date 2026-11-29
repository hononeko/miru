import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import HistoryPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/history') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

const FROM = '2026-11-20T21:00:00.000Z';
const TO = '2026-11-20T21:59:59.999Z';

describe('History time window from the URL', () => {
	beforeEach(() => {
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
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		pageState.url = new URL('http://localhost/history');
	});

	function spyOnHistory() {
		return vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);
	}

	const historyQueries = (spy: ReturnType<typeof spyOnHistory>) =>
		(spy.mock.calls as unknown as Array<[string, { params: { query: Record<string, unknown> } }]>)
			.filter(([url]) => url === '/api/v1/history')
			.map(([, init]) => init.params.query);

	it('filters to the linked hour, names it in a chip, and lets the chip remove it', async () => {
		pageState.url = new URL(`http://localhost/history?${new URLSearchParams({ from: FROM, to: TO, serverId: 'srv-plex' })}`);
		const spy = spyOnHistory();
		render(HistoryPage);

		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(
				expect.objectContaining({ from: FROM, to: TO, serverId: 'srv-plex', page: 1 })
			)
		);
		const chip = await screen.findByTestId('history-time-window');
		expect(chip.textContent).toContain('21:00–21:59 UTC');

		await fireEvent.click(screen.getByRole('button', { name: 'Remove the time filter' }));
		await waitFor(() => expect(screen.queryByTestId('history-time-window')).toBeNull());
		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(expect.objectContaining({ from: undefined, to: undefined }))
		);
		// The server filter from the same link stays
		expect(historyQueries(spy).at(-1)).toEqual(expect.objectContaining({ serverId: 'srv-plex' }));
	});

	it('ignores a time bound that is not a date and shows a window that is not one hour by its ends', async () => {
		pageState.url = new URL(
			`http://localhost/history?${new URLSearchParams({ from: '2026-11-20T08:15:00.000Z', to: 'not-a-date' })}`
		);
		const spy = spyOnHistory();
		render(HistoryPage);

		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(
				expect.objectContaining({ from: '2026-11-20T08:15:00.000Z', to: undefined })
			)
		);
		expect((await screen.findByTestId('history-time-window')).textContent).toMatch(/since .*08:15 UTC/);

		// Reset clears the time window along with the other filters
		await fireEvent.click(screen.getByRole('button', { name: /Reset/ }));
		await waitFor(() => expect(screen.queryByTestId('history-time-window')).toBeNull());
	});
});

describe('History rows for users who lost access', () => {
	beforeEach(() => {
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
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
	});

	function historyItem(id: string, user: { userId: string; displayName: string; userDeactivated: boolean }) {
		return {
			id,
			serverId: 'srv-plex',
			...user,
			username: user.displayName.toLowerCase(),
			ratingKey: `rk-${id}`,
			mediaType: 'movie',
			title: `Movie ${id}`,
			durationMs: 6_000_000,
			viewOffsetMs: 6_000_000,
			watchedDurationSec: 6_000,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			hwTranscode: false,
			startedAtMs: 1_795_000_000_000,
			stoppedAtMs: 1_795_006_000_000
		};
	}

	it('keeps the history of a deactivated user and labels their name', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					items: [
						historyItem('h-1', { userId: 'u-yuki', displayName: 'Yuki', userDeactivated: false }),
						historyItem('h-2', { userId: 'u-old', displayName: 'Old Roommate', userDeactivated: true })
					],
					page: 1,
					pageSize: 25,
					totalCount: 2,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		expect((await screen.findAllByText('Old Roommate (deactivated)')).length).toBeGreaterThan(0);
		expect(screen.getAllByText('Yuki').length).toBeGreaterThan(0);
		expect(screen.queryByText('Yuki (deactivated)')).toBeNull();
	});

	it('hides the User column, mobile user label, and single-server filter for USER principals', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'alex',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-alex'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: {
				items: [historyItem('h-1', { userId: 'u-alex', displayName: 'Alex Viewer', userDeactivated: false })],
				page: 1,
				pageSize: 25,
				totalCount: 1,
				totalPages: 1
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(HistoryPage);

		expect((await screen.findAllByText('Movie h-1')).length).toBeGreaterThan(0);
		expect(screen.queryByRole('columnheader', { name: 'User' })).toBeNull();
		expect(screen.queryByText(/Alex Viewer/)).toBeNull();
		expect(screen.queryByRole('group', { name: 'Filter by media server' })).toBeNull();

		// When a viewer can access two servers, the server filter bar appears
		serversStore.servers = [
			...serversStore.servers,
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		await waitFor(() => {
			expect(screen.getByRole('group', { name: 'Filter by media server' })).toBeTruthy();
		});
		serversStore.reset();
	});

	it('labels the same play identically on desktop and phone History views without REMUX or raw decision enums', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					items: [
						{
							...historyItem('h-ds', { userId: 'u-1', displayName: 'Alice', userDeactivated: false }),
							streamDecision: 'direct_stream',
							hwTranscode: false
						},
						{
							...historyItem('h-hw', { userId: 'u-1', displayName: 'Alice', userDeactivated: false }),
							streamDecision: 'transcode',
							hwTranscode: true
						}
					],
					page: 1,
					pageSize: 25,
					totalCount: 2,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const { container } = render(HistoryPage);

		// Desktop table cell and mobile PlayRow both render "Direct Stream" and "HW Transcode"
		await waitFor(() => {
			// 1 in filter dropdown + 1 in desktop table + 1 in mobile PlayRow = 3
			expect(screen.getAllByText('Direct Stream').length).toBe(3);
			expect(screen.getAllByText('HW Transcode').length).toBe(2);
		});

		const desktopBadges = Array.from(container.querySelectorAll('table [data-badge="status"]')).map((el) =>
			el.textContent?.trim()
		);
		const mobileBadges = Array.from(container.querySelectorAll('[data-testid="play-row"] [data-badge="status"]')).map(
			(el) => el.textContent?.trim()
		);
		expect(desktopBadges).toEqual(['Direct Stream', 'HW Transcode']);
		expect(mobileBadges).toEqual(desktopBadges);
		expect(container.textContent).not.toContain('REMUX');
		expect(container.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
	});
});
