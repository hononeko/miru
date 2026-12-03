import { describe, expect, it } from 'vitest';
import { accountLabel, isNoAuthAccount, isUnclaimedAccount } from './accounts';

describe('accounts helpers', () => {
	it('identifies no-auth and unclaimed accounts case-insensitively and handles missing authProvider', () => {
		expect(isNoAuthAccount({ authProvider: 'NONE' })).toBe(true);
		expect(isNoAuthAccount({ authProvider: 'none' })).toBe(true);
		expect(isNoAuthAccount({ authProvider: 'LOCAL' })).toBe(false);
		expect(isNoAuthAccount({ authProvider: undefined })).toBe(false);
		expect(isNoAuthAccount(null)).toBe(false);

		expect(isUnclaimedAccount({ authProvider: 'UNCLAIMED' })).toBe(true);
		expect(isUnclaimedAccount({ authProvider: 'NONE' })).toBe(false);
		expect(isUnclaimedAccount(undefined)).toBe(false);
	});

	it('never leaks the reserved no-auth username in accountLabel', () => {
		expect(
			accountLabel({
				authProvider: 'NONE',
				username: '__miru_noauth_admin__',
				displayName: null
			})
		).toBe('Admin');
		expect(
			accountLabel({
				authProvider: 'NONE',
				username: '__miru_noauth_admin__',
				displayName: '  Home Owner  '
			})
		).toBe('Home Owner');
		expect(
			accountLabel({
				authProvider: 'LOCAL',
				username: 'alice',
				displayName: null
			})
		).toBe('alice');
		expect(
			accountLabel({
				authProvider: 'UNCLAIMED',
				username: 'unclaimed-123',
				displayName: null
			})
		).toBe('Unclaimed profile');
	});
});
