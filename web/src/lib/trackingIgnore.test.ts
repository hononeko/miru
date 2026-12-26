import { describe, expect, it } from 'vitest';
import type { GuardrailRuleDto } from '$api/types';
import {
	buildIgnoreTrackingDescription,
	formatGuardrailsExemptNotice,
	formatTrackingToggleNotice,
	getActiveGuardrailLabels,
	getTrackingIgnoreSummary,
	isAnonymousExternalUserId,
	sortByServerOrder
} from './trackingIgnore';

function makeRule(
	ruleType: GuardrailRuleDto['ruleType'],
	mode: GuardrailRuleDto['mode']
): GuardrailRuleDto {
	return {
		ruleType,
		mode,
		threshold: ruleType === 'TRANSCODE_4K' ? null : 2,
		thresholdUnit: ruleType === 'TRANSCODE_4K' ? null : 'streams',
		message: 'msg',
		defaultMessage: 'msg',
		isOverridden: false,
		updatedAtMs: null,
		updatedBy: null
	};
}

describe('trackingIgnore helpers', () => {
	it('summarizes empty, tracked, partial, and fully ignored profile lists', () => {
		expect(getTrackingIgnoreSummary([])).toEqual({
			ignoredCount: 0,
			totalCount: 0,
			allIgnored: false,
			anyIgnored: false,
			badgeLabel: null
		});
		expect(getTrackingIgnoreSummary([{ trackingIgnored: false }])).toEqual({
			ignoredCount: 0,
			totalCount: 1,
			allIgnored: false,
			anyIgnored: false,
			badgeLabel: null
		});
		expect(getTrackingIgnoreSummary([{ trackingIgnored: true }])).toEqual({
			ignoredCount: 1,
			totalCount: 1,
			allIgnored: true,
			anyIgnored: true,
			badgeLabel: 'Tracking off'
		});
		expect(
			getTrackingIgnoreSummary([{ trackingIgnored: true }, { trackingIgnored: false }])
		).toEqual({
			ignoredCount: 1,
			totalCount: 2,
			allIgnored: false,
			anyIgnored: true,
			badgeLabel: '1/2 Tracking off'
		});
		expect(
			getTrackingIgnoreSummary([{ trackingIgnored: true }, { trackingIgnored: true }])
		).toEqual({
			ignoredCount: 2,
			totalCount: 2,
			allIgnored: true,
			anyIgnored: true,
			badgeLabel: 'Tracking off'
		});
	});

	it('extracts active guardrail rule labels only for WARN and ENFORCE modes', () => {
		expect(getActiveGuardrailLabels(null)).toEqual([]);
		expect(getActiveGuardrailLabels([])).toEqual([]);
		expect(
			getActiveGuardrailLabels([
				makeRule('TRANSCODE_4K', 'DISABLED'),
				makeRule('PAUSED_TIMEOUT', 'WARN'),
				makeRule('CONCURRENT_STREAMS', 'ENFORCE')
			])
		).toEqual(['Paused Stream Timeout (Dry-run warn)', 'Per-User Concurrent Stream Cap (Enforce)']);
	});

	it('builds confirmation descriptions with active stream and guardrail callouts', () => {
		const base = buildIgnoreTrackingDescription({});
		expect(base).toContain('Live Activity, playback history, stats, webhooks, and all stream guardrails will be bypassed');
		expect(base).toContain('Existing history is kept');
		expect(base).not.toContain('active stream');
		expect(base).not.toContain('Active guardrails');

		const rich = buildIgnoreTrackingDescription({
			activeStreamCount: 2,
			activeGuardrailLabels: ['4K Video Transcode (Enforce)']
		});
		expect(rich).toContain('2 active streams will be cleared from Live Activity immediately without saving to history.');
		expect(rich).toContain('Active guardrails that will be bypassed: 4K Video Transcode (Enforce).');
	});

	it('formats toggle notices and guardrails exemption banner copy cleanly', () => {
		expect(
			formatTrackingToggleNotice({
				label: 'probe_bot',
				serverName: 'Dispatcharr',
				trackingIgnored: true,
				discardedStreamCount: 3
			})
		).toBe('Turned off live tracking for probe_bot on Dispatcharr (3 active streams cleared).');

		expect(
			formatTrackingToggleNotice({
				label: 'probe_bot',
				serverName: null,
				trackingIgnored: true,
				discardedStreamCount: 0
			})
		).toBe('Turned off live tracking for probe_bot.');

		expect(
			formatTrackingToggleNotice({
				label: 'probe_bot',
				serverName: 'Home Plex',
				trackingIgnored: false
			})
		).toBe('Resumed live tracking for probe_bot on Home Plex.');

		expect(formatGuardrailsExemptNotice(1)).toBe(
			'1 server profile has tracking off and is exempt from stream guardrails.'
		);
		expect(formatGuardrailsExemptNotice(4)).toBe(
			'4 server profiles have tracking off and are exempt from stream guardrails.'
		);
	});

	it('sorts server profiles deterministically by server registry order then name and username', () => {
		const profiles = [
			{ serverId: 'srv-c', serverName: 'Zeta', username: 'b' },
			{ serverId: 'srv-b', serverName: 'Studio Jellyfin', username: 'alex_jf' },
			{ serverId: 'srv-a', serverName: 'Home Plex', username: 'alex_plex' }
		];
		expect(sortByServerOrder(profiles, ['srv-a', 'srv-b']).map((p) => p.serverId)).toEqual([
			'srv-a',
			'srv-b',
			'srv-c'
		]);
	});

	it('identifies anonymous client external user IDs', () => {
		expect(isAnonymousExternalUserId('client:apple_tv')).toBe(true);
		expect(isAnonymousExternalUserId('client:unknown')).toBe(true);
		expect(isAnonymousExternalUserId('12345')).toBe(false);
		expect(isAnonymousExternalUserId('')).toBe(false);
		expect(isAnonymousExternalUserId(null)).toBe(false);
		expect(isAnonymousExternalUserId(undefined)).toBe(false);
	});
});
