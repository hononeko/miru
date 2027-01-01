import { describe, expect, it } from 'vitest';
import {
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
	readOnlyIssueReason,
	safeIssueExternalUrl,
	sourceSettingsHref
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

	it('checks allowed issue decisions and read-only reasons', () => {
		expect(hasIssueDecision({ allowedDecisions: ['resolve', 'reply'] }, 'resolve')).toBe(true);
		expect(hasIssueDecision({ allowedDecisions: ['resolve', 'reply'] }, 'reopen')).toBe(false);
		expect(hasIssueDecision(null, 'resolve')).toBe(false);
		expect(readOnlyIssueReason('silo')).toContain('unscoped admin API key');
		expect(readOnlyIssueReason('seerr')).toContain('not available');
	});
});
