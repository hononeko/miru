import { describe, expect, it } from 'vitest';
import { detectPushDeviceKind, formatPushDeviceLabel } from './pushDeviceLabel';

describe('formatPushDeviceLabel', () => {
	it('formats common desktop and mobile browser user agents cleanly', () => {
		expect(
			formatPushDeviceLabel(
				'Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Mobile/15E148 Safari/604.1'
			)
		).toBe('Safari on iOS');

		expect(
			formatPushDeviceLabel(
				'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
			)
		).toBe('Chrome on Linux');

		expect(
			formatPushDeviceLabel(
				'Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:133.0) Gecko/20100101 Firefox/133.0'
			)
		).toBe('Firefox on macOS');

		expect(
			formatPushDeviceLabel(
				'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0'
			)
		).toBe('Edge on Windows');

		expect(
			formatPushDeviceLabel(
				'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36'
			)
		).toBe('Chrome on Android');
	});

	it('handles partial and fallback user agents', () => {
		expect(formatPushDeviceLabel('Safari')).toBe('Safari');
		expect(formatPushDeviceLabel('CustomAgent/1.0 (Linux)')).toBe('Browser on Linux');
		expect(formatPushDeviceLabel(null)).toBe('Browser device');
		expect(formatPushDeviceLabel(undefined)).toBe('Browser device');
		expect(formatPushDeviceLabel('   ')).toBe('Browser device');
		expect(formatPushDeviceLabel('SomeUnknownClient/1.0')).toBe('Browser device');
	});

	it('classifies mobile vs desktop push devices accurately for icon pairing', () => {
		expect(
			detectPushDeviceKind(
				'Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) Safari/604.1'
			)
		).toBe('mobile');
		expect(
			detectPushDeviceKind('Mozilla/5.0 (Linux; Android 14; Pixel 8) Chrome/131.0.0.0 Mobile')
		).toBe('mobile');
		expect(
			detectPushDeviceKind('Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0 Safari/537.36')
		).toBe('desktop');
		expect(
			detectPushDeviceKind('Mozilla/5.0 (Macintosh; Intel Mac OS X 10.15; rv:133.0) Firefox/133.0')
		).toBe('desktop');
		expect(
			detectPushDeviceKind('Mozilla/5.0 (Windows NT 10.0; Win64; x64) Edg/131.0.0.0')
		).toBe('desktop');
		expect(detectPushDeviceKind(null)).toBe('desktop');
	});
});
