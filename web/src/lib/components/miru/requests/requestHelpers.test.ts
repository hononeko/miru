import { describe, expect, it } from 'vitest';
import {
	buildSourceFilterKey,
	formatDownloadMetrics,
	formatDownloadSummary,
	formatEventTypeLabel,
	formatRequestStatus,
	formatSeasonSummary,
	formatSourceActionLabel,
	formatSourceTypeLabel,
	formatTargetStatus,
	formatTimelineActor,
	hasDecision,
	isRequestSort,
	isRequestViewFilter,
	latestSyncTimestampMs,
	readOnlyReasonForSource,
	requesterProfileHref,
	safeRequestExternalUrl,
	selectSmartLandingView,
	sourceSettingsHref,
	unconfiguredSourceHref
} from './requestHelpers';

describe('requestHelpers', () => {
	it('maps request and media statuses to clear labels and tones', () => {
		expect(formatRequestStatus('pending', 'unknown')).toEqual({
			label: 'Pending Approval',
			tone: 'warning',
			pulse: false
		});
		expect(formatRequestStatus('failed', 'processing')).toEqual({
			label: 'Failed',
			tone: 'danger',
			pulse: false
		});
		expect(formatRequestStatus('approved', 'downloading')).toEqual({
			label: 'Downloading',
			tone: 'accent',
			pulse: false
		});
		expect(formatRequestStatus('downloading', 'processing')).toEqual({
			label: 'Downloading',
			tone: 'accent',
			pulse: false
		});
		expect(formatRequestStatus('queued', 'pending')).toEqual({
			label: 'Queued',
			tone: 'accent',
			pulse: false
		});
		expect(formatRequestStatus('approved', 'processing')).toEqual({
			label: 'Processing',
			tone: 'accent',
			pulse: false
		});
		expect(formatRequestStatus('completed', 'available')).toEqual({
			label: 'Available',
			tone: 'success',
			pulse: false
		});
		expect(formatRequestStatus('completed', 'partially_available')).toEqual({
			label: 'Partially Available',
			tone: 'accent',
			pulse: false
		});
		expect(formatRequestStatus('declined', 'unknown').label).toBe('Declined');
		expect(formatRequestStatus('cancelled', 'unknown').label).toBe('Cancelled');
		expect(formatRequestStatus('approved', 'partially_available').label).toBe('Partially Available');
	});

	it('compresses contiguous season numbers cleanly', () => {
		expect(formatSeasonSummary([])).toBeNull();
		expect(formatSeasonSummary([1])).toBe('Season 1');
		expect(formatSeasonSummary([3, 1, 2, 5, 6, 7])).toBe('Seasons 1–3, 5–7');
		expect(formatSeasonSummary([2, 2, 4])).toBe('Seasons 2, 4');
	});

	it('formats download progress summary and ignores missing download payloads', () => {
		expect(formatDownloadSummary(null)).toBeNull();
		expect(
			formatDownloadMetrics({
				phase: 'downloading',
				downloads: 2,
				percent: 64.6,
				bytesLeft: 1_500_000_000,
				bytesTotal: 4_000_000_000
			})
		).toMatch(/^65% · /);
		expect(
			formatDownloadSummary({
				phase: 'downloading',
				downloads: 2,
				percent: 64.6,
				bytesLeft: 1_500_000_000,
				bytesTotal: 4_000_000_000
			})
		).toContain('Downloading · 65%');
	});

	it('selects smart landing view and formats target/timeline labels cleanly', () => {
		expect(
			selectSmartLandingView({ needsApproval: 2, failed: 1, inProgress: 3, total: 6 })
		).toBe('needs_approval');
		expect(
			selectSmartLandingView({ needsApproval: 0, failed: 1, inProgress: 3, total: 4 })
		).toBe('failed');
		expect(
			selectSmartLandingView({ needsApproval: 0, failed: 0, inProgress: 3, total: 3 })
		).toBe('in_progress');
		expect(
			selectSmartLandingView({ needsApproval: 0, failed: 0, inProgress: 0, total: 2 })
		).toBe('all');
		expect(
			selectSmartLandingView({ needsApproval: 0, failed: 0, inProgress: 0, total: 0 })
		).toBe('needs_approval');

		expect(latestSyncTimestampMs([{ lastSyncedAtMs: 100 }, { lastSyncedAtMs: 500 }, { lastSyncedAtMs: null }])).toBe(500);
		expect(latestSyncTimestampMs([{ lastSyncedAtMs: null }])).toBeNull();

		expect(formatTargetStatus('completed')).toEqual({ label: 'Completed', tone: 'success' });
		expect(formatTargetStatus('downloading')).toEqual({ label: 'Downloading', tone: 'accent' });
		expect(formatTargetStatus('failed')).toEqual({ label: 'Failed', tone: 'danger' });

		expect(formatEventTypeLabel('created')).toBe('Requested');
		expect(formatEventTypeLabel('status_queued')).toBe('Queued for download');
		expect(formatEventTypeLabel('status_downloading')).toBe('Download started');
		expect(formatTimelineActor('dianalnn', 'created', 'Alice')).toBe('Alice (dianalnn)');
		expect(formatTimelineActor('alice', 'created', 'Alice')).toBe('alice');
		expect(formatTimelineActor('vehkiya', 'status_approved', 'Alice')).toBe('vehkiya');
	});

	it('rejects unsafe external URLs and allows valid http/https links', () => {
		expect(safeRequestExternalUrl('https://silo.example.com/requests/1')).toBe(
			'https://silo.example.com/requests/1'
		);
		expect(safeRequestExternalUrl('javascript:alert(1)')).toBeNull();
		expect(safeRequestExternalUrl('data:text/html,boom')).toBeNull();
		expect(safeRequestExternalUrl('   ')).toBeNull();
	});

	it('resolves source labels, deep-link labels, and Admin anchors', () => {
		expect(formatSourceTypeLabel('silo')).toBe('Silo');
		expect(formatSourceTypeLabel('seerr')).toBe('Seerr');
		expect(formatSourceActionLabel('silo', 'My Silo')).toBe('Open in My Silo');
		expect(formatSourceActionLabel('seerr', 'Seerr')).toBe('Open in Seerr');
		expect(sourceSettingsHref({ sourceType: 'seerr' })).toBe('/admin#integrations');
		expect(sourceSettingsHref({ sourceType: 'silo' })).toBe('/admin#servers');
		expect(unconfiguredSourceHref('seerr')).toBe('/admin#integrations');
		expect(unconfiguredSourceHref('silo')).toBe('/admin#servers');
		expect(buildSourceFilterKey('silo', 'srv-1')).toBe('silo:srv-1');
		expect(readOnlyReasonForSource('silo', false)).toContain('view-only in Miru');
		expect(readOnlyReasonForSource('silo', false)).not.toContain('unscoped');
		expect(readOnlyReasonForSource('silo', true)).toContain('Admin → Servers');
		expect(readOnlyReasonForSource('silo', true)).toContain('unscoped admin API key');
		expect(readOnlyReasonForSource('silo', true, true)).toContain('MEDIA_REQUESTS_ALLOW_TRIAGE=false');
		expect(readOnlyReasonForSource('seerr', false)).toContain('view-only in Miru');
		expect(formatEventTypeLabel('status_changed')).toBe('Status changed');
	});

	it('resolves requester profile links and decision checks safely', () => {
		expect(
			requesterProfileHref({
				requesterMatched: true,
				miruAccountId: 'acc-1',
				miruUserId: 'u-1'
			})
		).toBe('/users/acc-1');
		expect(
			requesterProfileHref({
				requesterMatched: false,
				miruAccountId: 'acc-1',
				miruUserId: 'u-1'
			})
		).toBeNull();
		expect(hasDecision({ availableDecisions: ['approve', 'decline'] }, 'approve')).toBe(true);
		expect(hasDecision({ availableDecisions: ['approve', 'decline'] }, 'retry')).toBe(false);
		expect(isRequestViewFilter('needs_approval')).toBe(true);
		expect(isRequestViewFilter('bogus')).toBe(false);
		expect(isRequestSort('updated_desc')).toBe(true);
		expect(isRequestSort('bogus')).toBe(false);
	});
});
