import { describe, expect, it } from 'vitest';
import type { AccountResponse } from '$api/types';
import {
	accountLabel,
	formatAccountUpdateNotice,
	formatAuthProviderLabel,
	formatExternalUserId,
	isNoAuthAccount,
	isUnclaimedAccount,
	validateAccountEmail,
	validateAccountUsername
} from './accounts';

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

	it('formats authProvider labels and truncates long externalUserIds cleanly (F18, F26)', () => {
		expect(formatAuthProviderLabel('LOCAL')).toBe('Local');
		expect(formatAuthProviderLabel('OIDC')).toBe('SSO');
		expect(formatAuthProviderLabel('NONE')).toBe('No-auth');
		expect(formatAuthProviderLabel('UNCLAIMED')).toBe('Unclaimed');

		expect(formatExternalUserId('101')).toBe('101');
		expect(formatExternalUserId('a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6')).toBe('a1b2c3d4…');
	});

	it('validates account usernames and optional emails consistently (F22)', () => {
		expect(validateAccountUsername('')).toContain('Enter a username');
		expect(validateAccountUsername('ab')).toContain('3–64 characters');
		expect(validateAccountUsername('a'.repeat(65))).toContain('3–64 characters');
		expect(validateAccountUsername('bad name!')).toContain('may only contain');
		expect(validateAccountUsername('__miru_reserved')).toContain('reserved');
		expect(validateAccountUsername('alex_01.test-ok')).toBeNull();

		expect(validateAccountEmail('')).toBeNull();
		expect(validateAccountEmail('not-an-email')).toContain('valid email');
		expect(validateAccountEmail('alex@example.com')).toBeNull();
	});

	it('builds mutation-specific confirmation notices for security-sensitive updates (F16)', () => {
		const base: AccountResponse = {
			id: 'acc-2',
			username: 'bob',
			email: 'bob@miru.local',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};

		expect(formatAccountUpdateNotice(base, base, { passwordReset: true })).toBe(
			"Updated account 'bob': password reset and active sessions revoked."
		);
		expect(formatAccountUpdateNotice(base, { ...base, disabled: true })).toBe(
			"Updated account 'bob': account disabled and active sessions revoked."
		);
		expect(formatAccountUpdateNotice(base, { ...base, role: 'ADMIN' })).toBe(
			"Updated account 'bob': promoted to Admin."
		);
		expect(
			formatAccountUpdateNotice(base, { ...base, role: 'ADMIN', disabled: true }, { passwordReset: true })
		).toBe(
			"Updated account 'bob': promoted to Admin; account disabled, password reset, and active sessions revoked."
		);
		expect(
			formatAccountUpdateNotice({ ...base, disabled: true }, base)
		).toBe("Updated account 'bob': account re-enabled.");
		expect(
			formatAccountUpdateNotice(
				{ ...base, authProvider: 'OIDC', roleMode: 'MANUAL' },
				{ ...base, authProvider: 'OIDC', roleMode: 'AUTO' }
			)
		).toBe("Updated account 'bob': role set to follow SSO groups.");
		expect(formatAccountUpdateNotice(base, base, { linksChanged: true })).toBe(
			"Updated media links for 'bob'."
		);
	});
});
