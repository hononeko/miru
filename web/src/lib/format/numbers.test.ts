import { describe, expect, it } from 'vitest';
import {
	formatBandwidthKbps,
	formatBytes,
	formatCount,
	formatStatPercent,
	pluralize,
	statBarScale,
	statBarWidth
} from './numbers';

describe('number, byte, bandwidth, and count formatters', () => {
	it('formats byte sizes and bandwidth cleanly', () => {
		expect(formatBytes(0)).toBe('0 B');
		expect(formatBytes(null)).toBe('0 B');
		expect(formatBytes(1_073_741_824)).toBe('1.0 GB');
		expect(formatBytes(18.4 * 1024 ** 4)).toBe('18.4 TB');
		expect(formatBandwidthKbps(0)).toBe('0 Mbps');
		expect(formatBandwidthKbps(850)).toBe('850 kbps');
		expect(formatBandwidthKbps(24_800)).toBe('24.8 Mbps');
	});

	it('pluralises counts using Intl.PluralRules', () => {
		expect(pluralize(1, 'active user', 'active users', 'en-US')).toBe('active user');
		expect(pluralize(0, 'active user', 'active users', 'en-US')).toBe('active users');
		expect(pluralize(2, 'active user', 'active users', 'en-US')).toBe('active users');
		expect(formatCount(1, 'play', 'plays', 'en-US')).toBe('1 play');
		expect(formatCount(1250, 'play', 'plays', 'en-US')).toBe('1,250 plays');
	});

	it('formats statistic percentages and bar widths/scales', () => {
		expect(formatStatPercent(0.1)).toBe('<1%');
		expect(formatStatPercent(0.99)).toBe('<1%');
		expect(formatStatPercent(1)).toBe('1.0%');
		expect(formatStatPercent(4.25)).toBe('4.3%');
		expect(formatStatPercent(0.6, 0)).toBe('<1%');
		expect(formatStatPercent(37.5, 0)).toBe('38%');
		expect(formatStatPercent(0)).toBe('0.0%');
		expect(formatStatPercent(null)).toBe('0.0%');
		expect(formatStatPercent(Number.NaN)).toBe('0.0%');

		expect(statBarWidth(4.3)).toBe('4.3%');
		expect(statBarWidth(0.1)).toBe('0.1%');
		expect(statBarWidth(120)).toBe('100%');
		expect(statBarWidth(-5)).toBe('0%');
		expect(statBarWidth(undefined)).toBe('0%');

		expect(statBarScale(0)).toBe('scaleX(0)');
		expect(statBarScale(0.1)).toBe('scaleX(0.012)');
		expect(statBarScale(50)).toBe('scaleX(0.5)');
		expect(statBarScale(150)).toBe('scaleX(1)');
	});
});
