import { describe, expect, it } from 'vitest';
import {
	buildSourceFilterKey,
	formatDownloadSummary,
	formatEventTypeLabel,
	formatRequestStatus,
	formatSeasonSummary,
	formatSourceActionLabel,
	formatSourceTypeLabel,
	hasDecision,
	isRequestSort,
	isRequestViewFilter,
	readOnlyReasonForSource,
	requesterProfileHref,
	safeRequestExternalUrl,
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
			pulse: true
		});
		expect(formatRequestStatus('completed', 'available')).toEqual({
			label: 'Available',
			tone: 'success',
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
			formatDownloadSummary({
				phase: 'downloading',
				downloads: 2,
				percent: 64.6,
				bytesLeft: 1_500_000_000,
				bytesTotal: 4_000_000_000
			})
		).toContain('Downloading · 65%');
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
		expect(readOnlyReasonForSource('silo')).toContain('unscoped admin API key');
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
