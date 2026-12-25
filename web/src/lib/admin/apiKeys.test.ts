import { describe, expect, it } from 'vitest';
import {
	API_KEY_EXPIRY_PRESETS,
	formatApiKeyExpiry,
	getApiKeyStatus,
	resolveApiKeyExpiresAtMs
} from './apiKeys';

describe('API key expiry presets, status, and formatting', () => {
	it('computes API key expiration presets, status badges, and countdown labels', () => {
		const now = new Date(2026, 10, 22, 12, 0, 0).getTime();
		const dayMs = 86_400_000;

		expect(API_KEY_EXPIRY_PRESETS.map((p) => p.value)).toEqual([
			'never',
			'7d',
			'30d',
			'90d',
			'365d',
			'custom'
		]);

		expect(resolveApiKeyExpiresAtMs('never', '', now)).toBeNull();
		expect(resolveApiKeyExpiresAtMs('7d', '', now)).toBe(now + 7 * dayMs);
		expect(resolveApiKeyExpiresAtMs('30d', '', now)).toBe(now + 30 * dayMs);
		expect(resolveApiKeyExpiresAtMs('90d', '', now)).toBe(now + 90 * dayMs);
		expect(resolveApiKeyExpiresAtMs('365d', '', now)).toBe(now + 365 * dayMs);

		const customFuture = resolveApiKeyExpiresAtMs('custom', '2026-12-31', now);
		expect(customFuture).toBe(new Date(2026, 11, 31, 23, 59, 59, 999).getTime());
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', '2026-11-20', now))).toBe(true);
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', 'not-a-date', now))).toBe(true);
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', '2026-02-30', now))).toBe(true);

		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: null }, now)).toBe('ACTIVE');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now + 60_000 }, now)).toBe('ACTIVE');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now }, now)).toBe('EXPIRED');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now - 10_000 }, now)).toBe('EXPIRED');
		expect(getApiKeyStatus({ revokedAtMs: now - 5_000, expiresAtMs: now - 10_000 }, now)).toBe('REVOKED');

		expect(formatApiKeyExpiry(null, now)).toBe('Never expires');
		expect(formatApiKeyExpiry(now + 30 * dayMs - 50, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-12-22 (in 30d)'
		);
		expect(formatApiKeyExpiry(now + 3 * 3_600_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in 3h)'
		);
		expect(formatApiKeyExpiry(now + 20 * 60_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in 20m)'
		);
		expect(formatApiKeyExpiry(now + 15_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in <1m)'
		);
		expect(formatApiKeyExpiry(now - 2 * dayMs, now, { dateFormat: 'iso', relativeTimestamps: true })).toBe(
			'Expired 2d ago'
		);
		expect(formatApiKeyExpiry(now - 2 * dayMs, now, { dateFormat: 'iso', relativeTimestamps: false })).toBe(
			'Expired 2026-11-20'
		);
	});

	it('respects explicit profile timezones for custom expiry bounds and display dates', () => {
		const ts = Date.UTC(2026, 10, 20, 23, 30, 0);
		expect(formatApiKeyExpiry(ts, ts - 7_200_000, { dateFormat: 'iso', timeZone: 'Europe/Berlin' })).toBe(
			'Expires 2026-11-21 (in 2h)'
		);
		const customKeyExpiry = resolveApiKeyExpiresAtMs(
			'custom',
			'2026-11-21',
			Date.UTC(2026, 10, 20, 12, 0, 0),
			'Europe/Berlin'
		);
		expect(customKeyExpiry).toBe(Date.UTC(2026, 10, 21, 22, 59, 59, 999));
	});
});
