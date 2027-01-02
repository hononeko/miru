import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	MediaRequestDetailResponse,
	MediaRequestItemDto,
	MediaRequestListResponse,
	MediaRequestSyncResponse
} from '$api/types';
import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
import { queryKeys } from '$lib/query/createMiruQuery.svelte';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import RequestsPage from './+page.svelte';

vi.mock('$app/state', () => ({
	page: {
		url: new URL('http://localhost/requests'),
		state: {}
	}
}));

vi.mock('$app/navigation', () => ({
	replaceState: vi.fn(),
	pushState: vi.fn()
}));

function makeItem(overrides: Partial<MediaRequestItemDto> = {}): MediaRequestItemDto {
	return {
		id: 'silo-srv-1-req-1',
		sourceType: 'silo',
		sourceInstanceId: 'srv-1',
		sourceDisplayName: 'Home Silo',
		serverId: 'srv-1',
		externalRequestId: 'req-1',
		requestStatus: 'pending',
		queueView: 'needs_approval',
		mediaStatus: 'unknown',
		is4k: true,
		mediaType: 'movie',
		title: 'Dune: Part Two',
		year: 2024,
		seasons: [],
		seasonProgress: [],
		tmdbId: 693134,
		tvdbId: null,
		mediaEntityId: 42,
		liveServerId: 'srv-plex',
		liveRatingKey: 'rk-42',
		thumbUrl: '/api/v1/artwork/rk-42',
		mediaAvailable: false,
		requesterDisplayName: 'Alice',
		miruUserId: 'u-alice',
		miruAccountId: 'acc-alice',
		requesterMatched: true,
		sourceOrigin: 'native',
		outcomeReason: null,
		targets: [
			{
				id: 't-1',
				quality: '4K',
				isAnime: false,
				status: 'pending',
				integrationKind: 'radarr',
				instanceName: 'Radarr 4K',
				routeName: null,
				externalId: null,
				externalStatus: null,
				lastError: null,
				download: undefined
			}
		],
		download: {
			phase: 'downloading',
			downloads: 1,
			percent: 55,
			bytesLeft: 1_500_000_000,
			bytesTotal: 3_500_000_000,
			estimatedCompletionAtMs: null,
			updatedAtMs: 1_700_000_000_000
		},
		externalUrl: 'https://silo.example.com/requests/req-1',
		mirroredSources: [
			{
				sourceType: 'seerr',
				sourceInstanceId: 'seerr-1',
				displayName: 'Seerr',
				externalRequestId: '99',
				externalUrl: 'https://seerr.example.com/requests/99'
			}
		],
		availableDecisions: ['approve', 'decline', 'cancel'],
		sourceAccessMode: 'FULL',
		supportsDeclineReason: true,
		supportsCancelReason: true,
		requestedAtMs: 1_700_000_000_000,
		approvedAtMs: null,
		availableAtMs: null,
		updatedAtMs: 1_700_000_100_000,
		syncedAtMs: 1_700_000_200_000,
		...overrides
	};
}

function makeListResponse(overrides: Partial<MediaRequestListResponse> = {}): MediaRequestListResponse {
	return {
		items: [makeItem()],
		totalCount: 1,
		page: 1,
		pageSize: 25,
		counts: {
			needsApproval: 1,
			inProgress: 2,
			failed: 1,
			done: 3,
			total: 7
		},
		sources: [
			{
				sourceType: 'silo',
				sourceInstanceId: 'srv-1',
				displayName: 'Home Silo',
				serverId: 'srv-1',
				requestsEnabled: true,
				accessMode: 'FULL',
				effectiveDecisions: ['approve', 'cancel', 'decline', 'retry'],
				supportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
				supportsDeclineReason: true,
				supportsCancelReason: true,
				supportsEvents: true,
				externalUrl: 'https://silo.example.com',
				lastSyncedAtMs: 1_700_000_200_000,
				lastError: null,
				triageDisabledByAdmin: false
			}
		],
		unconfiguredSources: [{ providerType: 'seerr', displayName: 'Seerr' }],
		...overrides
	};
}

describe('/requests route', () => {
	beforeEach(() => {
		clearRouteCache();
		toastsStore.reset();
		mediaDetailsModal.reset();
		window.localStorage.removeItem('miru:requests:dismissed-unconfigured');
		window.history.replaceState({}, '', '/requests');
		authStore.loading = false;
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-admin'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		capabilitiesStore.reset();
		authStore.principal = null;
	});

	it('blocks non-admin users without calling the admin requests endpoint', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const getSpy = vi.spyOn(api, 'GET');

		render(RequestsPage);

		expect(screen.getByText('Admin access required')).toBeTruthy();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('renders deployment-disabled empty state without calling API when ENABLE_MEDIA_REQUESTS is false', () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			mediaRequestTriage: false
		};
		capabilitiesStore.loaded = true;
		const getSpy = vi.spyOn(api, 'GET');

		render(RequestsPage);

		expect(screen.getByText('Media requests are disabled')).toBeTruthy();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('renders zero-source empty state when no request sources are configured', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({
				items: [],
				totalCount: 0,
				counts: { needsApproval: 0, inProgress: 0, failed: 0, done: 0, total: 0 },
				sources: [],
				unconfiguredSources: []
			}),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByText('No active request sources')).toBeTruthy();
		});
	});

	it('renders requests queue, callouts, approval flow, sync button, and detail sheet', async () => {
		const item = makeItem();
		const listResponse = makeListResponse({
			items: [
				item,
				makeItem({
					id: 'silo-ro-1',
					sourceDisplayName: 'ReadOnly Silo',
					sourceInstanceId: 'srv-ro',
					title: 'Arrival',
					availableDecisions: [],
					sourceAccessMode: 'READ_ONLY',
					mirroredSources: [],
					download: undefined
				})
			],
			totalCount: 2,
			sources: [
				...makeListResponse().sources,
				{
					sourceType: 'silo',
					sourceInstanceId: 'srv-ro',
					displayName: 'ReadOnly Silo',
					serverId: 'srv-ro',
					requestsEnabled: true,
					accessMode: 'READ_ONLY',
					effectiveDecisions: [],
					supportedDecisions: ['approve', 'decline'],
					supportsDeclineReason: false,
					supportsCancelReason: false,
					supportsEvents: false,
					externalUrl: null,
					lastSyncedAtMs: 1_700_000_200_000,
					lastError: null,
					triageDisabledByAdmin: false
				}
			]
		});

		const detailResponse: MediaRequestDetailResponse = {
			item,
			eventsSupported: true,
			eventsError: null,
			events: [
				{
					id: 'ev-1',
					type: 'created',
					actorUserId: 'u-alice',
					actorUsername: 'Alice',
					message: 'Requested in 4K',
					createdAtMs: 1_700_000_000_000
				}
			]
		};

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: detailResponse,
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: listResponse,
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/sync') {
				const syncRes: MediaRequestSyncResponse = {
					syncedCount: 2,
					matchedMediaCount: 2,
					matchedUserCount: 2,
					prunedCount: 0,
					pagesFetched: 1,
					sourcesAttempted: 2,
					sourcesSucceeded: 2,
					sourcesFailed: 0,
					skippedReason: null,
					summary: 'Synced 2 media requests from 2 sources',
					sources: []
				};
				return {
					data: syncRes,
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { ...item, requestStatus: 'approved', queueView: 'in_progress' },
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});

		expect(screen.getByTestId('requests-readonly-callout')).toBeTruthy();
		expect(screen.getByTestId('requests-unconfigured-callout')).toBeTruthy();
		expect(screen.getByText('Mirrored in Seerr')).toBeTruthy();
		// Compact list cards no longer repeat the inaccessible Read-only key pill (callout + detail sheet cover it)
		expect(screen.queryByText('Read-only key')).toBeNull();

		// Approve stages a 3-second undo window before dispatching upstream
		vi.useFakeTimers();
		try {
			await fireEvent.click(screen.getByRole('button', { name: 'Approve' }));
			expect(screen.getByTestId('request-approve-pending')).toBeTruthy();
			expect(postSpy).not.toHaveBeenCalledWith(
				'/api/v1/admin/requests/{id}/approve',
				expect.anything()
			);

			await vi.advanceTimersByTimeAsync(3_000);
		} finally {
			vi.useRealTimers();
		}

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/requests/{id}/approve',
				expect.objectContaining({ params: { path: { id: 'silo-srv-1-req-1' } } })
			);
		});

		// Trigger manual sync
		await fireEvent.click(screen.getByRole('button', { name: 'Sync now' }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/requests/sync');
		});

		// Open detail sheet and verify timeline, safe external links, and View in Library
		await fireEvent.click(screen.getByRole('button', { name: 'Dune: Part Two' }));
		await waitFor(() => {
			expect(screen.getByTestId('request-detail-sheet-body')).toBeTruthy();
			expect(screen.getByText('Requested in 4K')).toBeTruthy();
		});

		const siloLink = screen.getByRole('link', { name: 'Open in Home Silo' });
		expect(siloLink.getAttribute('href')).toBe('https://silo.example.com/requests/req-1');
		expect(siloLink.getAttribute('rel')).toBe('noopener noreferrer');

		await fireEvent.click(screen.getByRole('button', { name: 'View in Library' }));
		expect(openModalSpy).toHaveBeenCalledWith(
			'rk-42',
			expect.objectContaining({ serverId: 'srv-plex', title: 'Dune: Part Two' })
		);
	});

	it('renders disabled-source callout and allows declining from inside RequestDetailSheet without dismissing the sheet', async () => {
		const item = makeItem({
			id: 'silo-srv-1-req-2',
			title: 'Blade Runner 2049',
			requestStatus: 'pending',
			queueView: 'needs_approval'
		});
		const declinedItem = makeItem({
			id: 'silo-srv-1-req-2',
			title: 'Blade Runner 2049',
			requestStatus: 'declined',
			queueView: 'done',
			outcomeReason: 'Already owned on disc',
			availableDecisions: []
		});
		const listResponse = makeListResponse({
			items: [item],
			totalCount: 1,
			sources: [
				{
					...makeListResponse().sources[0],
					requestsEnabled: false,
					accessMode: 'DISABLED'
				}
			]
		});
		const detailResponse: MediaRequestDetailResponse = {
			item,
			eventsSupported: false,
			eventsError: null,
			events: []
		};

		let currentItem = item;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: { ...detailResponse, item: currentItem },
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { ...listResponse, items: [currentItem] },
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async () => {
			currentItem = declinedItem;
			return {
				data: declinedItem,
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByTestId('requests-disabled-callout')).toBeTruthy();
			expect(screen.getByText('Blade Runner 2049')).toBeTruthy();
		});

		// Open detail sheet
		await fireEvent.click(screen.getByRole('button', { name: 'Blade Runner 2049' }));
		const sheetBody = await screen.findByTestId('request-detail-sheet-body');
		expect(sheetBody).toBeTruthy();

		// Open Decline confirmation popover inside the sheet, enter a reason, and submit
		const declineButtons = screen.getAllByRole('button', { name: 'Decline' });
		await fireEvent.click(declineButtons[declineButtons.length - 1]);

		const reasonBox = await screen.findByPlaceholderText(/Explain why this request was declined/i);
		await fireEvent.input(reasonBox, { target: { value: 'Already owned on disc' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Decline request' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/requests/{id}/decline',
				expect.objectContaining({
					params: { path: { id: 'silo-srv-1-req-2' } },
					body: { reason: 'Already owned on disc' }
				})
			);
		});

		// Sheet remains open and updates immediately with declined status & note
		const openSheetBody = screen.getByTestId('request-detail-sheet-body');
		expect(openSheetBody).toBeTruthy();
		expect(await within(openSheetBody).findByText('Already owned on disc')).toBeTruthy();
	});

	it('cancels staged approval when Undo is clicked within the 3-second window', async () => {
		const item = makeItem();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({ items: [item], totalCount: 1 }),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		const postSpy = vi.spyOn(api, 'POST');

		render(RequestsPage);
		await waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});

		vi.useFakeTimers();
		try {
			await fireEvent.click(screen.getByRole('button', { name: 'Approve' }));
			const undoBtn = screen.getByRole('button', { name: 'Undo' });
			await fireEvent.click(undoBtn);
			await vi.advanceTimersByTimeAsync(4_000);
		} finally {
			vi.useRealTimers();
		}

		expect(postSpy).not.toHaveBeenCalled();
		expect(screen.queryByTestId('request-approve-pending')).toBeNull();
	});

	it('preserves typed decline reason and renders inline error inside popover when decline fails', async () => {
		const item = makeItem();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({ items: [item], totalCount: 1 }),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		vi.spyOn(api, 'POST').mockRejectedValue(new Error('Upstream timeout'));

		render(RequestsPage);
		await waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Decline' }));
		const reasonBox = (await screen.findByPlaceholderText(
			/Explain why this request was declined/i
		)) as HTMLTextAreaElement;
		await fireEvent.input(reasonBox, { target: { value: 'Already grabbed the 1080p remux' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Decline request' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Try again in a moment.');
		});
		expect(reasonBox.value).toBe('Already grabbed the 1080p remux');
	});

	it('smart-lands on in_progress when needsApproval is 0 and exposes tabpanel on empty views', async () => {
		const inProgressItem = makeItem({
			id: 'silo-ip-1',
			title: 'Interstellar',
			requestStatus: 'approved',
			mediaStatus: 'processing',
			queueView: 'in_progress',
			availableDecisions: ['cancel']
		});
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (_path: string, opts?: { params?: { query?: { view?: string } } }) => {
			const requestedView = opts?.params?.query?.view;
			if (requestedView === 'in_progress') {
				return {
					data: makeListResponse({
						items: [inProgressItem],
						totalCount: 1,
						counts: { needsApproval: 0, inProgress: 1, failed: 0, done: 0, total: 1 }
					}),
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeListResponse({
					items: [],
					totalCount: 0,
					counts: { needsApproval: 0, inProgress: 1, failed: 0, done: 0, total: 1 }
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByText('Interstellar')).toBeTruthy();
		});
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/requests',
			expect.objectContaining({
				params: expect.objectContaining({
					query: expect.objectContaining({ view: 'in_progress' })
				})
			})
		);

		// Switching back to empty Pending tab still keeps a valid role="tabpanel"
		await fireEvent.click(screen.getByRole('tab', { name: /Pending/i }));
		await waitFor(() => {
			expect(screen.getByRole('tabpanel')).toBeTruthy();
			expect(screen.getByText('All caught up')).toBeTruthy();
		});
	});

	it('treats view-only Silo sources (supportedDecisions=[]) calmly without Update key in Admin warning', async () => {
		const siloItem = makeItem({
			id: 'silo-view-only-1',
			sourceType: 'silo',
			sourceInstanceId: 'srv-silo-ro',
			sourceDisplayName: 'Home Silo',
			title: 'Blade Runner 2049',
			availableDecisions: [],
			sourceAccessMode: 'READ_ONLY',
			mirroredSources: [],
			download: undefined
		});
		const detailResponse: MediaRequestDetailResponse = {
			item: siloItem,
			eventsSupported: true,
			eventsError: null,
			events: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: detailResponse,
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeListResponse({
					items: [siloItem],
					totalCount: 1,
					counts: { needsApproval: 1, inProgress: 0, failed: 0, done: 0, total: 1 },
					sources: [
						{
							sourceType: 'silo',
							sourceInstanceId: 'srv-silo-ro',
							displayName: 'Home Silo',
							serverId: 'srv-silo-ro',
							requestsEnabled: true,
							accessMode: 'READ_ONLY',
							effectiveDecisions: [],
							supportedDecisions: [],
							supportsDeclineReason: false,
							supportsCancelReason: false,
							supportsEvents: true,
							externalUrl: 'https://silo.example.com/admin/requests',
							lastSyncedAtMs: 1_700_000_200_000,
							lastError: null,
							triageDisabledByAdmin: false
						}
					]
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByText('Blade Runner 2049')).toBeTruthy();
		});
		expect(screen.queryByTestId('requests-readonly-callout')).toBeNull();

		await fireEvent.click(screen.getByText('Blade Runner 2049'));
		await waitFor(() => {
			const notice = screen.getByTestId('request-readonly-notice');
			expect(notice.textContent).toContain('view-only in Miru');
			expect(notice.textContent).not.toContain('Update key in Admin');
		});
	});

	it('links to Admin → Integrations in detail sheet when triage is disabled by admin', async () => {
		const siloItem = makeItem({
			id: 'silo-admin-disabled-1',
			sourceType: 'silo',
			sourceInstanceId: 'srv-silo-1',
			sourceDisplayName: 'Home Silo',
			title: 'Arrival',
			availableDecisions: [],
			sourceAccessMode: 'READ_ONLY',
			mirroredSources: [],
			download: undefined
		});
		const detailResponse: MediaRequestDetailResponse = {
			item: siloItem,
			eventsSupported: true,
			eventsError: null,
			events: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: detailResponse,
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeListResponse({
					items: [siloItem],
					totalCount: 1,
					counts: { needsApproval: 1, inProgress: 0, failed: 0, done: 0, total: 1 },
					sources: [
						{
							sourceType: 'silo',
							sourceInstanceId: 'srv-silo-1',
							displayName: 'Home Silo',
							serverId: 'srv-silo-1',
							requestsEnabled: true,
							accessMode: 'READ_ONLY',
							effectiveDecisions: [],
							supportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
							supportsDeclineReason: true,
							supportsCancelReason: true,
							supportsEvents: true,
							externalUrl: 'https://silo.example.com/admin/requests',
							lastSyncedAtMs: 1_700_000_200_000,
							lastError: null,
							triageDisabledByAdmin: true
						}
					]
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(screen.getByText('Arrival')).toBeTruthy();
		});

		await fireEvent.click(screen.getByText('Arrival'));
		await waitFor(() => {
			const notice = screen.getByTestId('request-readonly-notice');
			expect(notice.textContent).toContain('MEDIA_REQUESTS_ALLOW_TRIAGE=false');
			expect(notice.textContent).not.toContain('Update key in Admin');
			expect(within(notice).queryByRole('link', { name: 'Manage in Admin' })).toBeNull();
		});
	});

	it('renders a paused-source explanation inside detail sheet when sourceAccessMode is DISABLED', async () => {
		const pausedItem = makeItem({
			id: 'silo-paused-1',
			sourceType: 'silo',
			sourceInstanceId: 'srv-silo-1',
			sourceDisplayName: 'Home Silo',
			title: 'Ex Machina',
			availableDecisions: [],
			sourceAccessMode: 'DISABLED',
			mirroredSources: [],
			download: undefined
		});
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				return {
					data: { item: pausedItem, eventsSupported: true, eventsError: null, events: [] },
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeListResponse({
					items: [pausedItem],
					totalCount: 1,
					counts: { needsApproval: 1, inProgress: 0, failed: 0, done: 0, total: 1 },
					sources: [
						{
							...makeListResponse().sources[0],
							requestsEnabled: false,
							accessMode: 'DISABLED',
							effectiveDecisions: []
						}
					]
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);
		await waitFor(() => expect(screen.getByText('Ex Machina')).toBeTruthy());
		await fireEvent.click(screen.getByText('Ex Machina'));

		await waitFor(() => {
			const notice = screen.getByTestId('request-disabled-notice');
			expect(notice.textContent).toContain('Requests are paused for Home Silo');
			const link = within(notice).getByRole('link', { name: 'Manage in Admin' });
			expect(link.getAttribute('href')).toBe('/admin#integrations');
		});
	});

	it('closes detail sheet cleanly when cancelling a Seerr request so it does not refetch a deleted 404 id', async () => {
		const seerrItem = makeItem({
			id: 'seerr-cancel-1',
			sourceType: 'seerr',
			sourceInstanceId: 'int-seerr',
			sourceDisplayName: 'Seerr',
			title: 'Interstellar',
			availableDecisions: ['approve', 'decline', 'cancel'],
			sourceAccessMode: 'FULL',
			supportsDeclineReason: false,
			supportsCancelReason: false,
			mirroredSources: [],
			download: undefined
		});
		let detailFetches = 0;
		let cancelled = false;

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}') {
				detailFetches += 1;
				if (cancelled) {
					return {
						data: undefined,
						error: { title: 'Not Found', status: 404, detail: 'Media request not found' },
						response: new Response(null, { status: 404 })
					};
				}
				return {
					data: { item: seerrItem, eventsSupported: false, eventsError: null, events: [] },
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeListResponse({
					items: cancelled ? [] : [seerrItem],
					totalCount: cancelled ? 0 : 1,
					counts: { needsApproval: cancelled ? 0 : 1, inProgress: 0, failed: 0, done: 0, total: cancelled ? 0 : 1 }
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/requests/{id}/cancel') {
				cancelled = true;
				return {
					data: { ...seerrItem, requestStatus: 'cancelled', queueView: 'done', availableDecisions: [] },
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}
			return { data: undefined, error: undefined, response: new Response(null, { status: 500 }) };
		}) as never);

		render(RequestsPage);
		await waitFor(() => expect(screen.getByText('Interstellar')).toBeTruthy());

		await fireEvent.click(screen.getByText('Interstellar'));
		const detailBody = await screen.findByTestId('request-detail-sheet-body');
		expect(detailFetches).toBe(1);

		const cancelTrigger = within(detailBody).getByRole('button', { name: /^Cancel$/i });
		await fireEvent.click(cancelTrigger);
		const confirmCancel = await screen.findByRole('button', { name: /^Cancel request$/i });
		await fireEvent.click(confirmCancel);

		await waitFor(() => {
			expect(screen.queryByTestId('request-detail-sheet-body')).toBeNull();
		});
		// Must not trigger a 404 detail refetch after the Seerr row was deleted
		expect(detailFetches).toBe(1);
	});

	it('forwards ?requesterId= filter, defaults view to all, resolves chip label, and clears chip and URL state', async () => {
		const { replaceState } = await import('$app/navigation');
		const replaceSpy = vi.mocked(replaceState);
		replaceSpy.mockClear();

		window.history.replaceState({}, '', '/requests?requesterId=acc-alice&requesterName=Alice%20Hint');
		const aliceItem = makeItem({
			id: 'silo-alice-1',
			title: 'Dune: Part Two',
			requesterDisplayName: 'Alice Actual',
			miruAccountId: 'acc-alice',
			queueView: 'done',
			requestStatus: 'completed',
			mediaStatus: 'available',
			availableDecisions: []
		});
		const allItems = [
			aliceItem,
			makeItem({
				id: 'silo-bob-1',
				title: 'Arrival',
				requesterDisplayName: 'Bob',
				miruAccountId: 'acc-bob',
				queueView: 'done',
				requestStatus: 'completed',
				mediaStatus: 'available',
				availableDecisions: []
			})
		];

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			_path: string,
			opts?: { params?: { query?: { requesterId?: string; view?: string } } }
		) => {
			const reqId = opts?.params?.query?.requesterId;
			const filtered = reqId ? allItems.filter((i) => i.miruAccountId === reqId) : allItems;
			return {
				data: makeListResponse({
					items: filtered,
					totalCount: filtered.length,
					counts: { needsApproval: 0, inProgress: 0, failed: 0, done: 2, total: 2 }
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/admin/requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ view: 'all', requesterId: 'acc-alice' })
					})
				})
			);
		});

		const chip = await screen.findByTestId('requests-requester-filter-chip');
		expect(chip.textContent).toContain('Requester:');
		expect(chip.textContent).toContain('Alice Actual');
		expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		expect(screen.queryByText('Arrival')).toBeNull();

		await fireEvent.click(within(chip).getByRole('button', { name: 'Clear requester filter (Alice Actual)' }));

		await waitFor(() => {
			expect(screen.queryByTestId('requests-requester-filter-chip')).toBeNull();
			expect(screen.getByText('Arrival')).toBeTruthy();
		});
		expect(replaceSpy).toHaveBeenLastCalledWith('/requests?view=all', {});
	});

	it('falls back to ?requesterName= then requesterId when filtered items are empty, and clears on Clear filters & popstate', async () => {
		const { replaceState } = await import('$app/navigation');
		const replaceSpy = vi.mocked(replaceState);
		replaceSpy.mockClear();

		window.history.replaceState({}, '', '/requests?view=all&requesterId=ext-99&requesterName=Guest%20Viewer');
		vi.spyOn(api, 'GET').mockImplementation((async (
			_path: string,
			opts?: { params?: { query?: { requesterId?: string } } }
		) => {
			const reqId = opts?.params?.query?.requesterId;
			return {
				data: makeListResponse({
					items: reqId ? [] : [makeItem()],
					totalCount: reqId ? 0 : 1,
					counts: { needsApproval: 0, inProgress: 0, failed: 0, done: 1, total: 1 }
				}),
				error: undefined,
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(RequestsPage);

		const chip = await screen.findByTestId('requests-requester-filter-chip');
		expect(chip.textContent).toContain('Guest Viewer');
		expect(screen.getByText('No matching requests')).toBeTruthy();

		// Clear filters removes requesterId & requesterName from state and URL
		await fireEvent.click(screen.getByRole('button', { name: 'Clear filters' }));
		await waitFor(() => {
			expect(screen.queryByTestId('requests-requester-filter-chip')).toBeNull();
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});
		expect(replaceSpy).toHaveBeenLastCalledWith('/requests?view=all', {});

		// popstate restores requesterId without requesterName -> falls back to requesterId
		window.history.replaceState({}, '', '/requests?view=all&requesterId=ext-77');
		window.dispatchEvent(new PopStateEvent('popstate'));
		const restoredChip = await screen.findByTestId('requests-requester-filter-chip');
		expect(restoredChip.textContent).toContain('ext-77');
	});

	it('respects explicit ?view=all without overriding via smart landing when needsApproval is 0', async () => {
		window.history.replaceState({}, '', '/requests?view=all');
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({
				items: [makeItem({ queueView: 'done', requestStatus: 'completed', mediaStatus: 'available' })],
				totalCount: 1,
				counts: { needsApproval: 0, inProgress: 2, failed: 1, done: 1, total: 4 }
			}),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(RequestsPage);
		await waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});
		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/requests',
			expect.objectContaining({
				params: expect.objectContaining({
					query: expect.objectContaining({ view: 'all' })
				})
			})
		);
	});

	it('sanitizes control characters, collapses whitespace, and caps ?requesterName= length', async () => {
		const nastyName = `  Alice\u0000\n\t\u001b\u007f\u0085${'x'.repeat(160)}  `;
		window.history.replaceState(
			{},
			'',
			`/requests?view=all&requesterId=ext-san&requesterName=${encodeURIComponent(nastyName)}`
		);
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({
				items: [],
				totalCount: 0,
				counts: { needsApproval: 0, inProgress: 0, failed: 0, done: 0, total: 0 }
			}),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(RequestsPage);
		const chip = await screen.findByTestId('requests-requester-filter-chip');
		const clearBtn = within(chip).getByRole('button');
		const expectedLabel = `Alice ${'x'.repeat(160)}`.slice(0, 120);
		expect(clearBtn.getAttribute('aria-label')).toBe(`Clear requester filter (${expectedLabel})`);
		expect(chip.textContent).toContain(expectedLabel);
		expect(chip.textContent).not.toMatch(/[\u0000-\u001f\u007f-\u009f]/);
	});

	it('uses cached summary to smart-land in one request, syncs URL on mount, and avoids redundant detail/summary refetches on row decision (DF-M9)', async () => {
		const { replaceState } = await import('$app/navigation');
		const replaceSpy = vi.mocked(replaceState);
		replaceSpy.mockClear();

		writeRouteCache(queryKeys.adminRequestsSummary(), {
			hasSources: true,
			configuredSourceCount: 1,
			enabledSourceCount: 1,
			needsApproval: 0,
			inProgress: 1,
			failed: 0,
			done: 0,
			total: 1
		});

		const inProgressItem = makeItem({
			id: 'silo-ip-cached',
			title: 'Arrival',
			requestStatus: 'approved',
			mediaStatus: 'processing',
			queueView: 'in_progress',
			availableDecisions: ['cancel']
		});
		const cancelledItem = makeItem({
			...inProgressItem,
			requestStatus: 'cancelled',
			queueView: 'done',
			availableDecisions: []
		});

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async () => ({
			data: makeListResponse({
				items: [inProgressItem],
				totalCount: 1,
				counts: { needsApproval: 0, inProgress: 1, failed: 0, done: 0, total: 1 }
			}),
			error: undefined,
			response: new Response(null, { status: 200 })
		})) as never);
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: cancelledItem,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(RequestsPage);
		await waitFor(() => {
			expect(screen.getByText('Arrival')).toBeTruthy();
		});

		// Smart-landed directly on in_progress with zero wasted needs_approval fetch and synced URL on mount
		const listCalls = (
			getSpy.mock.calls as unknown as Array<[string, { params?: { query?: { view?: string } } }]>
		).filter(([p]) => p === '/api/v1/admin/requests');
		expect(listCalls).toHaveLength(1);
		expect(listCalls[0][1]?.params?.query?.view).toBe('in_progress');
		expect(replaceSpy).toHaveBeenCalledWith('/requests?view=in_progress', {});

		// Cancel from the row card (sheet closed) -> does not fetch detail or summary
		const rowCard = screen.getByTestId('request-row-card');
		await fireEvent.click(within(rowCard).getByRole('button', { name: /^Cancel$/i }));
		await fireEvent.click(await screen.findByRole('button', { name: /^Cancel request$/i }));

		await waitFor(() => {
			const callsAfter = (getSpy.mock.calls as unknown as Array<[string]>).filter(
				([p]) => p === '/api/v1/admin/requests'
			).length;
			expect(callsAfter).toBeGreaterThan(1);
		});
		expect(
			(getSpy.mock.calls as unknown as Array<[string]>).some(
				([p]) => p === '/api/v1/admin/requests/{id}'
			)
		).toBe(false);
		expect(
			(getSpy.mock.calls as unknown as Array<[string]>).some(
				([p]) => p === '/api/v1/admin/requests/summary'
			)
		).toBe(false);
	});

	it('preserves global summary cache on filtered lists and invalidates summary after filtered mutations', async () => {
		writeRouteCache(queryKeys.adminRequestsSummary(), {
			hasSources: true,
			configuredSourceCount: 2,
			enabledSourceCount: 1,
			needsApproval: 3,
			inProgress: 1,
			failed: 0,
			done: 2,
			total: 6
		});

		window.history.replaceState({}, '', '/requests?view=all&q=Arrival');
		const filteredItem = makeItem({
			id: 'silo-filtered-1',
			title: 'Arrival',
			requestStatus: 'approved',
			mediaStatus: 'processing',
			queueView: 'in_progress',
			availableDecisions: ['cancel']
		});
		const cancelledItem = makeItem({
			...filteredItem,
			requestStatus: 'cancelled',
			queueView: 'done',
			availableDecisions: []
		});

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeListResponse({
				items: [filteredItem],
				totalCount: 1,
				counts: { needsApproval: 0, inProgress: 1, failed: 0, done: 0, total: 1 }
			}),
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: cancelledItem,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(RequestsPage);
		await screen.findByText('Arrival');

		// Filtered list counts must NOT overwrite the cached global summary
		expect(readRouteCache(queryKeys.adminRequestsSummary())).toEqual({
			hasSources: true,
			configuredSourceCount: 2,
			enabledSourceCount: 1,
			needsApproval: 3,
			inProgress: 1,
			failed: 0,
			done: 2,
			total: 6
		});

		// Mutating while filtered invalidates admin:requests:summary so the sidebar badge refreshes
		const rowCard = screen.getByTestId('request-row-card');
		await fireEvent.click(within(rowCard).getByRole('button', { name: /^Cancel$/i }));
		await fireEvent.click(await screen.findByRole('button', { name: /^Cancel request$/i }));

		await waitFor(() => {
			expect(
				(getSpy.mock.calls as unknown as Array<[string]>).filter(
					([p]) => p === '/api/v1/admin/requests'
				).length
			).toBeGreaterThan(1);
		});
		expect(readRouteCache(queryKeys.adminRequestsSummary())).toBeNull();
	});

	it('updates open RequestDetailSheet status and refreshes its detail timeline after delayed Approve', async () => {
		vi.useFakeTimers();
		try {
			const pendingItem = makeItem({
				id: 'silo-approve-sheet',
				title: 'Blade Runner 2049',
				requestStatus: 'pending',
				mediaStatus: 'unknown',
				queueView: 'needs_approval',
				availableDecisions: ['approve', 'decline']
			});
			const approvedItem = makeItem({
				...pendingItem,
				requestStatus: 'approved',
				mediaStatus: 'processing',
				queueView: 'in_progress',
				availableDecisions: ['cancel']
			});

			let approved = false;
			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/requests/{id}') {
					const detail: MediaRequestDetailResponse = {
						item: approved ? approvedItem : pendingItem,
						eventsSupported: true,
						eventsError: null,
						events: approved
							? [
									{
										id: 'evt-approved',
										type: 'approved',
										actorUsername: 'admin',
										message: 'Approved in Miru',
										createdAtMs: 1_700_000_500_000
									}
								]
							: []
					};
					return { data: detail, error: undefined, response: new Response(null, { status: 200 }) };
				}
				return {
					data: makeListResponse({
						items: approved ? [] : [pendingItem],
						totalCount: approved ? 0 : 1,
						counts: approved
							? { needsApproval: 0, inProgress: 1, failed: 0, done: 0, total: 1 }
							: { needsApproval: 1, inProgress: 0, failed: 0, done: 0, total: 1 }
					}),
					error: undefined,
					response: new Response(null, { status: 200 })
				};
			}) as never);
			vi.spyOn(api, 'POST').mockImplementation((async () => {
				approved = true;
				return { data: approvedItem, error: undefined, response: new Response(null, { status: 200 }) };
			}) as never);

			render(RequestsPage);
			await waitFor(() => expect(screen.getByText('Blade Runner 2049')).toBeTruthy());

			// Open detail sheet
			const rowCard = screen.getByTestId('request-row-card');
			await fireEvent.click(within(rowCard).getByRole('button', { name: 'Blade Runner 2049' }));
			const dialog = await screen.findByRole('dialog');
			await waitFor(() => {
				expect(
					(getSpy.mock.calls as unknown as Array<[string]>).filter(
						([p]) => p === '/api/v1/admin/requests/{id}'
					)
				).toHaveLength(1);
			});

			// Click Approve inside the open sheet -> waits 3s undo delay, then executes and refreshes sheet + timeline
			await fireEvent.click(within(dialog).getByRole('button', { name: /^Approve$/i }));
			await vi.advanceTimersByTimeAsync(3_100);

			await waitFor(() => {
				expect(
					(getSpy.mock.calls as unknown as Array<[string]>).filter(
						([p]) => p === '/api/v1/admin/requests/{id}'
					)
				).toHaveLength(2);
			});
			await waitFor(() => {
				expect(within(dialog).getByText('Approved in Miru')).toBeTruthy();
				expect(within(dialog).queryByRole('button', { name: /^Approve$/i })).toBeNull();
			});
		} finally {
			vi.useRealTimers();
		}
	});
});
