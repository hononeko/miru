import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	ReportedIssueDetailResponse,
	ReportedIssueItemDto,
	ReportedIssueListResponse,
	ReportedIssueSourceInfoDto
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import IssuesPage from './+page.svelte';

const reactivePageState = await vi.hoisted(async () => {
	const { SvelteURL } = await import('svelte/reactivity');
	return {
		url: new SvelteURL('http://localhost/issues'),
		state: {}
	};
});

vi.mock('$app/state', () => ({
	page: reactivePageState
}));

vi.mock('$app/navigation', () => ({
	replaceState: vi.fn(),
	pushState: vi.fn()
}));

function makeSource(overrides: Partial<ReportedIssueSourceInfoDto> = {}): ReportedIssueSourceInfoDto {
	return {
		sourceType: 'silo',
		sourceInstanceId: 'silo:srv-1',
		displayName: 'Home Silo',
		serverId: 'srv-1',
		reportingEnabled: true,
		accessMode: 'FULL',
		effectiveDecisions: [],
		openCount: 1,
		resolvedCount: 0,
		dismissedCount: 0,
		externalUrl: 'https://silo.example.test/admin/issues',
		lastSyncedAtMs: 1_700_000_200_000,
		lastError: null,
		...overrides
	};
}

function makeItem(overrides: Partial<ReportedIssueItemDto> = {}): ReportedIssueItemDto {
	return {
		id: 'iss-1',
		sourceType: 'silo',
		sourceInstanceId: 'silo:srv-1',
		sourceDisplayName: 'Home Silo',
		serverId: 'srv-1',
		externalIssueId: '42',
		status: 'open',
		category: 'subtitles',
		mediaType: 'episode',
		title: 'Severance',
		episodeTitle: 'Half Loop',
		year: 2022,
		seasonNumber: 1,
		episodeNumber: 2,
		tmdbId: 95396,
		tvdbId: 371980,
		imdbId: null,
		mediaEntityId: 99,
		liveServerId: 'srv-1',
		liveRatingKey: 'rk-ep-2',
		thumbUrl: null,
		mediaAvailable: true,
		reporterDisplayName: 'Alice',
		miruUserId: 'u-alice',
		miruAccountId: 'acc-alice',
		reporterMatched: true,
		reportCount: 2,
		summaryText: 'Subtitles drift out of sync at 12:30.',
		resolutionNote: null,
		externalUrl: 'https://silo.example.test/admin/issues/42',
		mirroredSources: [],
		sourceAccessMode: 'FULL',
		allowedDecisions: [],
		trackerManaged: false,
		supportsInternalNotes: false,
		reportedAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_100_000,
		resolvedAtMs: null,
		syncedAtMs: 1_700_000_200_000,
		...overrides
	};
}

function makeDetail(item: ReportedIssueItemDto): ReportedIssueDetailResponse {
	return {
		item,
		version: {
			fileId: 'file-1',
			label: 'Remux',
			edition: 'Original',
			resolution: '4k',
			videoCodec: 'hevc',
			hdr: true
		},
		reports: [
			{
				id: 'rep-1',
				reporterDisplayName: 'Alice',
				externalUserId: 'ext-alice',
				description: 'Subtitles drift out of sync at 12:30.',
				positionMs: 750_000,
				playbackContext: {
					playbackSessionId: 'sess-123',
					ended: true,
					playMethod: 'transcode',
					clientName: 'Silo Web',
					clientVersion: '1.8.0',
					devicePlatform: 'Chrome',
					adaptationReasons: ['subtitle_burn_in'],
					targetResolution: '1080p',
					targetVideoCodec: 'h264',
					targetAudioCodec: 'aac',
					targetBitrateKbps: 12_000,
					outputContainer: 'mp4',
					outputProtocol: 'hls',
					hardwareAccel: 'vaapi',
					videoDecision: 'transcode',
					audioDecision: 'copy',
					subtitle: {
						trackId: 'sub-1',
						language: 'English',
						codec: 'pgs',
						source: 'Embedded',
						delivery: 'Burn-in',
						forced: false,
						hearingImpaired: false
					}
				},
				clientObservations: {
					decodeEngine: 'hardware',
					droppedFrames: 14,
					subtitleDelayMs: 1200
				},
				createdAtMs: 1_700_000_000_000
			}
		],
		activity: [
			{
				id: 'act-1',
				kind: 'comment',
				audience: 'internal',
				authorRole: 'admin',
				authorName: 'Admin',
				body: 'Investigating PGS subtitle offset.',
				createdAtMs: 1_700_000_050_000
			}
		],
		files: [
			{
				fileId: 'file-1',
				filePath: '/media/tv/Severance/Season 01/Severance.S01E02.2160p.REMUX.mkv',
				libraryName: 'TV Shows',
				label: '4K Remux',
				resolution: '4k',
				hdr: true,
				videoCodec: 'hevc',
				audioCodec: 'eac3',
				container: 'mkv',
				fileSizeBytes: 8_589_934_592,
				present: true
			}
		],
		folderPaths: ['/media/tv/Severance/Season 01'],
		externalLinks: [
			{
				sourceType: 'silo',
				sourceInstanceId: 'silo:srv-1',
				displayName: 'Home Silo',
				externalIssueId: '42',
				externalUrl: 'https://silo.example.test/admin/issues/42'
			},
			{
				sourceType: 'seerr',
				sourceInstanceId: 'seerr',
				displayName: 'Seerr',
				externalIssueId: '77',
				externalUrl: 'javascript:alert(1)'
			}
		],
		recentPlays: [
			{
				id: 'play-1',
				serverId: 'srv-1',
				userId: 'u-alice',
				username: 'alice',
				displayName: 'Alice',
				userDeactivated: false,
				ratingKey: 'rk-ep-2',
				mediaType: 'episode',
				title: 'Half Loop',
				parentIndex: 1,
				mediaIndex: 2,
				durationMs: 3_000_000,
				viewOffsetMs: 900_000,
				watchedDurationSec: 900,
				pausedDurationSec: 0,
				completionPercent: 30,
				isWatched: false,
				startedAtMs: 1_699_999_000_000,
				stoppedAtMs: 1_699_999_900_000,
				streamTech: {
					streamDecision: 'transcode',
					videoDecision: 'transcode',
					audioDecision: 'copy',
					hwTranscode: true,
					videoCodec: 'hevc',
					audioCodec: 'eac3',
					videoResolution: '4k',
					transcodeVideoCodec: 'h264',
					transcodeAudioCodec: null,
					container: 'mkv',
					transcodeContainer: 'mp4',
					subtitleDecision: 'burn'
				},
				player: {
					playerName: 'Chrome',
					playerPlatform: 'Web',
					playerProduct: 'Silo Web',
					playerMachineId: 'm-1',
					ipAddress: '192.168.1.25',
					location: 'lan'
				},
				matchedBySessionId: true
			}
		]
	};
}

describe('Issues page', () => {
	beforeEach(() => {
		reactivePageState.url.href = 'http://localhost/issues';
		window.history.replaceState({}, '', '/issues');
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
			accountId: 'admin-1',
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
		window.history.replaceState({}, '', '/issues');
		capabilitiesStore.reset();
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('fails closed with Admin access required for non-admin USER accounts', () => {
		authStore.principal = {
			...authStore.principal!,
			role: 'USER'
		};
		const getSpy = vi.spyOn(api, 'GET');

		render(IssuesPage);

		expect(screen.getByText('Admin access required')).toBeTruthy();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('registers inlineScope issues:queue, renders COUNTS_ONLY & unconfigured callouts, and triggers Sync now', async () => {
		const list: ReportedIssueListResponse = {
			items: [],
			totalCount: 0,
			page: 1,
			pageSize: 25,
			counts: { openCount: 3, resolvedCount: 1, dismissedCount: 0, totalCount: 4 },
			sources: [
				makeSource({
					accessMode: 'COUNTS_ONLY',
					externalUrl: 'https://silo.example.test/admin/issues',
					openCount: 3,
					resolvedCount: 1
				})
			],
			unconfiguredSources: [{ providerType: 'seerr', displayName: 'Seerr' }]
		};
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: list,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				syncedCount: 0,
				detailsFetched: 0,
				matchedMediaCount: 0,
				matchedUserCount: 0,
				prunedCount: 0,
				pagesFetched: 0,
				sourcesAttempted: 1,
				sourcesSucceeded: 1,
				sourcesFailed: 0,
				summary: 'Synced 1 source'
			},
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		const { unmount } = render(IssuesPage);
		expect(toastsStore.isInlineScopeActive('issues:queue')).toBe(true);

		const countsOnly = await screen.findByTestId('issues-counts-only-callout');
		expect(countsOnly.textContent).toContain('admin:monitor:read');
		const openInSilo = within(countsOnly).getByRole('link', { name: /Open in Home Silo/i });
		expect(openInSilo.getAttribute('href')).toBe('https://silo.example.test/admin/issues');
		expect(openInSilo.getAttribute('rel')).toBe('noopener noreferrer');

		const unconfigured = screen.getByTestId('issues-unconfigured-callout');
		expect(unconfigured.textContent).toContain('Seerr');
		expect(within(unconfigured).getByRole('link', { name: /Configure in Admin/i }).getAttribute('href')).toBe(
			'/admin?section=integrations'
		);

		await fireEvent.click(screen.getByRole('button', { name: /Sync now/i }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/issues/sync');
		});

		unmount();
		expect(toastsStore.isInlineScopeActive('issues:queue')).toBe(false);
	});

	it('syncs same-route ?issue= navigation and renders diagnostics, correlated plays, and safe external links', async () => {
		const item = makeItem();
		const detail = makeDetail(item);
		const list: ReportedIssueListResponse = {
			items: [item],
			totalCount: 1,
			page: 1,
			pageSize: 25,
			counts: { openCount: 1, resolvedCount: 0, dismissedCount: 0, totalCount: 1 },
			sources: [makeSource()],
			unconfiguredSources: []
		};
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/issues/{id}') {
				return { data: detail, error: undefined, response: new Response(null, { status: 200 }) };
			}
			return { data: list, error: undefined, response: new Response(null, { status: 200 }) };
		}) as never);

		render(IssuesPage);
		await waitFor(() => expect(screen.getByText('Severance')).toBeTruthy());
		expect(screen.queryByRole('dialog')).toBeNull();

		// Same-route SvelteKit navigation to ?issue=iss-1 opens IssueDetailSheet
		reactivePageState.url.href = 'http://localhost/issues?issue=iss-1';

		const dialog = await screen.findByRole('dialog');
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/issues/{id}',
			expect.objectContaining({ params: { path: { id: 'iss-1' } } })
		);

		const diagnostics = await within(dialog).findByTestId('issue-diagnostics-section');
		expect(diagnostics.textContent).toContain('Remux · Original · 4K · HEVC · HDR');
		expect(diagnostics.textContent).toContain('Silo Web v1.8.0 · Chrome');
		expect(diagnostics.textContent).toContain('Dropped frames');
		expect(diagnostics.textContent).toContain('14');
		expect(diagnostics.textContent).toContain('/media/tv/Severance/Season 01');

		const plays = within(dialog).getByTestId('issue-correlated-plays-section');
		expect(plays.textContent).toContain('HW Transcode');
		expect(plays.textContent).toContain('Matched session');
		expect(plays.textContent).toContain('HEVC → H264');
		const playHistoryLink = within(plays).getByRole('link', { name: /^History$/i });
		expect(playHistoryLink.getAttribute('href')).toBe('/history?q=Half+Loop&userId=u-alice&serverId=srv-1');

		const activity = within(dialog).getByTestId('issue-activity-section');
		expect(activity.textContent).toContain('Internal');
		expect(activity.textContent).toContain('Investigating PGS subtitle offset.');

		// Safe external link is rendered; javascript: URL is stripped
		const siloLink = within(dialog).getByRole('link', { name: /Open in Home Silo/i });
		expect(siloLink.getAttribute('href')).toBe('https://silo.example.test/admin/issues/42');
		expect(siloLink.getAttribute('rel')).toBe('noopener noreferrer');
		expect(within(dialog).queryByRole('link', { name: /Open in Seerr/i })).toBeNull();
	});

	it('renders mirrored issues with colliding report/activity IDs and duplicate diagnostic strings without crashing', async () => {
		const item = makeItem({
			id: 'iss-mirrored',
			mirroredSources: [
				{
					sourceType: 'seerr',
					sourceInstanceId: 'seerr',
					displayName: 'Seerr',
					externalIssueId: '1',
					externalUrl: 'https://seerr.example.test/issues/1'
				}
			]
		});
		const detail: ReportedIssueDetailResponse = {
			...makeDetail(item),
			reports: [
				{
					id: '1',
					reporterDisplayName: 'Alice',
					description: 'Silo report with id 1',
					playbackContext: {
						playMethod: 'transcode',
						adaptationReasons: ['subtitle_burn_in', 'subtitle_burn_in']
					},
					createdAtMs: 1_700_000_000_000
				},
				{
					id: '1',
					reporterDisplayName: 'Alice (Seerr)',
					description: 'Seerr report sharing id 1',
					playbackContext: {
						playMethod: 'direct_play',
						adaptationReasons: []
					},
					createdAtMs: 1_700_000_000_000
				}
			],
			activity: [
				{
					id: '1',
					kind: 'comment',
					authorName: 'Alice',
					body: 'Silo comment with id 1',
					createdAtMs: 1_700_000_010_000
				},
				{
					id: '1',
					kind: 'comment',
					authorName: 'Admin',
					body: 'Seerr comment sharing id 1',
					createdAtMs: 1_700_000_010_000
				}
			],
			files: [
				{
					fileId: '',
					filePath: '/media/tv/Show/ep.mkv',
					hdr: false,
					present: true
				},
				{
					fileId: '',
					filePath: '/media/tv/Show/ep.mkv',
					hdr: false,
					present: false
				}
			],
			folderPaths: ['/media/tv/Show', '/media/tv/Show']
		};
		const list: ReportedIssueListResponse = {
			items: [item],
			totalCount: 1,
			page: 1,
			pageSize: 25,
			counts: { openCount: 1, resolvedCount: 0, dismissedCount: 0, totalCount: 1 },
			sources: [
				makeSource({
					reportingEnabled: false,
					accessMode: 'DISABLED'
				})
			],
			unconfiguredSources: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/issues/{id}') {
				return { data: detail, error: undefined, response: new Response(null, { status: 200 }) };
			}
			return { data: list, error: undefined, response: new Response(null, { status: 200 }) };
		}) as never);

		reactivePageState.url.href = 'http://localhost/issues?issue=iss-mirrored';
		window.history.replaceState({}, '', '/issues?issue=iss-mirrored');

		render(IssuesPage);

		const disabled = await screen.findByTestId('issues-disabled-callout');
		expect(disabled.textContent).toContain('Issue reporting is paused or disabled on Home Silo.');
		expect(disabled.textContent).not.toContain('Showing cached issues.');
		expect(within(disabled).getByRole('link', { name: 'Manage in Admin' }).getAttribute('href')).toBe(
			'/admin#servers'
		);

		const dialog = await screen.findByRole('dialog');
		const reports = await within(dialog).findByTestId('issue-reports-section');
		expect(reports.textContent).toContain('Silo report with id 1');
		expect(reports.textContent).toContain('Seerr report sharing id 1');

		const activity = within(dialog).getByTestId('issue-activity-section');
		expect(activity.textContent).toContain('Silo comment with id 1');
		expect(activity.textContent).toContain('Seerr comment sharing id 1');

		const diagnostics = within(dialog).getByTestId('issue-diagnostics-section');
		expect(diagnostics.textContent).toContain('/media/tv/Show');
		expect(diagnostics.textContent).toContain('Missing');
	});

	it('updates query params on status tab change and debounced search', async () => {
		const item = makeItem();
		const list: ReportedIssueListResponse = {
			items: [item],
			totalCount: 1,
			page: 1,
			pageSize: 25,
			counts: { openCount: 1, resolvedCount: 2, dismissedCount: 0, totalCount: 3 },
			sources: [makeSource()],
			unconfiguredSources: []
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: list,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(IssuesPage);
		await screen.findByText('Severance');

		await fireEvent.click(screen.getByRole('tab', { name: /Resolved/i }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/admin/issues',
				expect.objectContaining({
					params: { query: expect.objectContaining({ status: 'resolved' }) }
				})
			);
		});

		const searchBox = screen.getByRole('searchbox', {
			name: 'Search issues by title, reporter, or summary'
		});
		await fireEvent.input(searchBox, { target: { value: 'drift' } });
		await waitFor(
			() => {
				expect(getSpy).toHaveBeenCalledWith(
					'/api/v1/admin/issues',
					expect.objectContaining({
						params: { query: expect.objectContaining({ q: 'drift', status: 'resolved' }) }
					})
				);
			},
			{ timeout: 1_500 }
		);
	});

	it('resolves open tracker-managed row issues in one click', async () => {
		const item = makeItem({
			trackerManaged: true,
			supportsInternalNotes: true,
			allowedDecisions: ['resolve', 'dismiss', 'reply']
		});
		const list: ReportedIssueListResponse = {
			items: [item],
			totalCount: 1,
			page: 1,
			pageSize: 25,
			counts: { openCount: 1, resolvedCount: 0, dismissedCount: 0, totalCount: 1 },
			sources: [makeSource()],
			unconfiguredSources: []
		};
		const resolvedDetail = makeDetail(
			makeItem({
				status: 'resolved',
				trackerManaged: true,
				supportsInternalNotes: true,
				allowedDecisions: ['reopen', 'reply']
			})
		);

		vi.spyOn(api, 'GET').mockResolvedValue({
			data: list,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: resolvedDetail,
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(IssuesPage);

		const resolveBtn = await screen.findByRole('button', { name: /Resolve/i });
		await fireEvent.click(resolveBtn);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/issues/{id}/resolve',
				expect.objectContaining({
					params: { path: { id: item.id } }
				})
			);
		});
		const toast = toastsStore.items.find((t) => t.dedupeKey === `admin:issues:decision:${item.id}`);
		expect(toast?.title).toContain(item.title);
		expect(toast?.action?.label).toBe('Reopen');
	});
});
