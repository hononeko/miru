import { describe, expect, it } from 'vitest';
import type { ReportedIssueItemDto, ReportedIssueListResponse } from '$api/types';
import {
	applyReportedIssueMutationToList,
	buildIssueSourceFilterKey,
	formatAdaptationReason,
	formatIssueActivityKind,
	formatIssueAuthorRole,
	formatIssueCategoryLabel,
	formatIssueEpisodeLabel,
	formatIssueMediaTypeLabel,
	formatIssuePlayMethod,
	formatIssueSourceActionLabel,
	formatIssueStatus,
	formatIssueSubtitleSummary,
	formatIssueVersionSummary,
	hasIssueDecision,
	isIssueCategoryFilter,
	isIssueSort,
	isIssueStatusFilter,
	issueReporterHref,
	latestIssueSyncTimestampMs,
	parseIssueSourceFilterKey,
	safeIssueExternalUrl,
	sourceSettingsHref,
	type IssueListMutationFilters
} from './issueHelpers';

describe('issueHelpers', () => {
	it('validates status, category, and sort query params', () => {
		expect(isIssueStatusFilter('open')).toBe(true);
		expect(isIssueStatusFilter('resolved')).toBe(true);
		expect(isIssueStatusFilter('dismissed')).toBe(true);
		expect(isIssueStatusFilter('all')).toBe(true);
		expect(isIssueStatusFilter('pending')).toBe(false);

		expect(isIssueCategoryFilter('subtitles')).toBe(true);
		expect(isIssueCategoryFilter('version')).toBe(true);
		expect(isIssueCategoryFilter('audio')).toBe(true);
		expect(isIssueCategoryFilter('bogus')).toBe(false);

		expect(isIssueSort('reported_desc')).toBe(true);
		expect(isIssueSort('updated_desc')).toBe(true);
		expect(isIssueSort('title_asc')).toBe(false);
	});

	it('formats issue statuses, categories, media types, and episode labels', () => {
		expect(formatIssueStatus('open')).toEqual({ label: 'Open', tone: 'warning' });
		expect(formatIssueStatus('resolved')).toEqual({ label: 'Resolved', tone: 'success' });
		expect(formatIssueStatus('dismissed')).toEqual({ label: 'Dismissed', tone: 'neutral' });

		expect(formatIssueCategoryLabel('subtitles')).toBe('Subtitles');
		expect(formatIssueMediaTypeLabel('episode')).toBe('Episode');
		expect(
			formatIssueEpisodeLabel({ seasonNumber: 1, episodeNumber: 2, episodeTitle: 'Half Measure' })
		).toBe('S01E02 · Half Measure');
		expect(
			formatIssueEpisodeLabel({ seasonNumber: 0, episodeNumber: 1, episodeTitle: 'Pilot Special' })
		).toBe('S00E01 · Pilot Special');
		expect(
			formatIssueEpisodeLabel({ seasonNumber: 2, episodeNumber: null, episodeTitle: null })
		).toBe('Season 2');
		expect(
			formatIssueEpisodeLabel({ seasonNumber: null, episodeNumber: null, episodeTitle: null })
		).toBeNull();
	});

	it('formats activity kinds, roles, play methods, versions, subtitles, and adaptation reasons', () => {
		expect(formatIssueActivityKind('comment')).toBe('Comment');
		expect(formatIssueActivityKind('status_changed')).toBe('Status changed');
		expect(formatIssueAuthorRole('admin')).toBe('Admin');
		expect(formatIssuePlayMethod('direct_play')).toBe('Direct Play');
		expect(formatAdaptationReason('subtitle_burn_in')).toBe('Subtitle burn in');

		expect(
			formatIssueVersionSummary({
				label: 'Remux',
				edition: 'Extended',
				resolution: '4k',
				videoCodec: 'hevc',
				hdr: true
			})
		).toBe('Remux · Extended · 4K · HEVC · HDR');

		expect(
			formatIssueSubtitleSummary({
				language: 'English',
				codec: 'srt',
				source: 'External',
				delivery: 'Direct',
				forced: true,
				hearingImpaired: false
			})
		).toBe('English · SRT · External · Direct · Forced');
	});

	it('validates external URLs and builds reporter/source links safely', () => {
		expect(safeIssueExternalUrl('https://seerr.example.test/issues/77')).toBe(
			'https://seerr.example.test/issues/77'
		);
		expect(safeIssueExternalUrl('javascript:alert(1)')).toBeNull();
		expect(safeIssueExternalUrl('data:text/html,hi')).toBeNull();

		expect(
			issueReporterHref({
				reporterMatched: true,
				miruAccountId: 'acc-1',
				miruUserId: 'u-1'
			})
		).toBe('/users/acc-1');
		expect(
			issueReporterHref({
				reporterMatched: false,
				miruAccountId: 'acc-1',
				miruUserId: 'u-1'
			})
		).toBeNull();

		expect(formatIssueSourceActionLabel('seerr', 'Seerr')).toBe('Open in Seerr');
		expect(formatIssueSourceActionLabel('silo', 'Home Silo')).toBe('Open in Home Silo');
		expect(sourceSettingsHref({ sourceType: 'seerr' })).toBe('/admin?section=integrations');
		expect(sourceSettingsHref({ sourceType: 'silo' })).toBe('/admin#servers');
	});

	it('round-trips source filter keys and picks latest sync timestamp', () => {
		const siloKey = buildIssueSourceFilterKey('silo', 'srv-1');
		expect(siloKey).toBe('silo:srv-1');
		expect(parseIssueSourceFilterKey(siloKey)).toEqual({ source: 'silo', serverId: 'srv-1' });
		expect(parseIssueSourceFilterKey('seerr')).toEqual({ source: 'seerr', serverId: null });
		expect(parseIssueSourceFilterKey('all')).toEqual({ source: null, serverId: null });

		expect(
			latestIssueSyncTimestampMs([
				{ lastSyncedAtMs: 1_000 },
				{ lastSyncedAtMs: 5_000 },
				{ lastSyncedAtMs: null }
			])
		).toBe(5_000);
	});

	it('checks allowed issue decisions', () => {
		expect(hasIssueDecision({ allowedDecisions: ['resolve', 'reply'] }, 'resolve')).toBe(true);
		expect(hasIssueDecision({ allowedDecisions: ['resolve', 'reply'] }, 'reopen')).toBe(false);
		expect(hasIssueDecision(null, 'resolve')).toBe(false);
	});

	describe('applyReportedIssueMutationToList', () => {
		function makeItem(overrides: Partial<ReportedIssueItemDto> = {}): ReportedIssueItemDto {
			return {
				id: 'iss-1',
				sourceType: 'silo',
				sourceInstanceId: 'silo:srv-1',
				sourceDisplayName: 'Home Silo',
				serverId: 'srv-1',
				externalIssueId: '42',
				status: 'open',
				category: 'video',
				mediaType: 'episode',
				title: 'Doctor Who (2005)',
				reporterDisplayName: 'Sergiu',
				reporterMatched: true,
				reportCount: 1,
				mediaAvailable: true,
				mirroredSources: [],
				sourceAccessMode: 'FULL',
				allowedDecisions: ['resolve', 'dismiss', 'reply'],
				trackerManaged: true,
				supportsInternalNotes: true,
				reportedAtMs: 2_000,
				updatedAtMs: 2_000,
				resolvedAtMs: null,
				syncedAtMs: 2_000,
				...overrides
			};
		}

		function makeList(
			items: ReportedIssueItemDto[],
			overrides: Partial<ReportedIssueListResponse> = {}
		): ReportedIssueListResponse {
			return {
				items,
				totalCount: items.length,
				page: 1,
				pageSize: 25,
				counts: {
					openCount: items.filter((item) => item.status === 'open').length,
					resolvedCount: items.filter((item) => item.status === 'resolved').length,
					dismissedCount: items.filter((item) => item.status === 'dismissed').length,
					totalCount: items.length
				},
				sources: [],
				unconfiguredSources: [],
				...overrides
			};
		}

		const openFilters: IssueListMutationFilters = {
			status: 'open',
			source: '',
			serverId: '',
			category: 'all',
			q: '',
			sort: 'reported_desc',
			page: 1,
			pageSize: 25
		};

		it('removes a resolved issue from the Open tab and re-inserts it in sort order on reopen', () => {
			const newer = makeItem({ id: 'iss-new', title: 'Newer', reportedAtMs: 3_000 });
			const older = makeItem({ id: 'iss-old', title: 'Older', reportedAtMs: 1_000 });
			const initial = makeList([newer, older], {
				counts: { openCount: 2, resolvedCount: 10, dismissedCount: 0, totalCount: 12 }
			});

			const resolved = makeItem({
				...newer,
				status: 'resolved',
				allowedDecisions: ['reopen', 'reply'],
				updatedAtMs: 4_000,
				resolvedAtMs: 4_000
			});
			const afterResolve = applyReportedIssueMutationToList(
				initial,
				resolved,
				'open',
				openFilters
			);

			expect(afterResolve.items.map((item) => item.id)).toEqual(['iss-old']);
			expect(afterResolve.totalCount).toBe(1);
			expect(afterResolve.counts).toEqual({
				openCount: 1,
				resolvedCount: 11,
				dismissedCount: 0,
				totalCount: 12
			});

			// Re-applying the same resolve is idempotent (no double-decrement)
			expect(
				applyReportedIssueMutationToList(afterResolve, resolved, 'open', openFilters)
			).toBe(afterResolve);

			const reopened = makeItem({
				...newer,
				status: 'open',
				allowedDecisions: ['resolve', 'dismiss', 'reply'],
				updatedAtMs: 5_000,
				resolvedAtMs: null
			});
			const afterReopen = applyReportedIssueMutationToList(
				afterResolve,
				reopened,
				'resolved',
				openFilters
			);

			expect(afterReopen.items.map((item) => item.id)).toEqual(['iss-new', 'iss-old']);
			expect(afterReopen.totalCount).toBe(2);
			expect(afterReopen.counts).toEqual({
				openCount: 2,
				resolvedCount: 10,
				dismissedCount: 0,
				totalCount: 12
			});
		});

		it('updates items in place on the All tab and respects updated_desc ordering', () => {
			const a = makeItem({ id: 'iss-a', updatedAtMs: 2_000 });
			const b = makeItem({ id: 'iss-b', updatedAtMs: 3_000 });
			const initial = makeList([b, a], {
				counts: { openCount: 2, resolvedCount: 0, dismissedCount: 0, totalCount: 2 }
			});

			const updatedA = makeItem({
				...a,
				status: 'resolved',
				updatedAtMs: 5_000,
				allowedDecisions: ['reopen', 'reply']
			});
			const next = applyReportedIssueMutationToList(initial, updatedA, 'open', {
				...openFilters,
				status: 'all',
				sort: 'updated_desc'
			});

			expect(next.items.map((item) => item.id)).toEqual(['iss-a', 'iss-b']);
			expect(next.items[0].status).toBe('resolved');
			expect(next.counts).toEqual({
				openCount: 1,
				resolvedCount: 1,
				dismissedCount: 0,
				totalCount: 2
			});
		});

		it('skips client-side re-insertion when a search query or mismatched filter is active', () => {
			const remaining = makeItem({ id: 'iss-2', category: 'audio' });
			const initial = makeList([remaining], {
				counts: { openCount: 1, resolvedCount: 1, dismissedCount: 0, totalCount: 2 }
			});
			const reopenedVideo = makeItem({ id: 'iss-1', category: 'video', status: 'open' });

			expect(
				applyReportedIssueMutationToList(initial, reopenedVideo, 'resolved', {
					...openFilters,
					category: 'audio'
				})
			).toBe(initial);

			expect(
				applyReportedIssueMutationToList(initial, reopenedVideo, 'resolved', {
					...openFilters,
					q: 'doctor'
				})
			).toBe(initial);
		});
	});
});
