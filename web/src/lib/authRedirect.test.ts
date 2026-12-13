import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
	clearPendingAuthRedirect,
	consumePendingAuthRedirect,
	savePendingAuthRedirect,
	validateAuthRedirect
} from './authRedirect';

describe('validateAuthRedirect', () => {
	it('accepts valid same-origin relative paths and preserves query and hash', () => {
		expect(validateAuthRedirect('/')).toBe('/');
		expect(validateAuthRedirect('/history')).toBe('/history');
		expect(validateAuthRedirect('/info?rating_key=42')).toBe('/info?rating_key=42');
		expect(validateAuthRedirect('/history?from=2026-11-20T21%3A00%3A00.000Z&serverId=srv-plex#row')).toBe(
			'/history?from=2026-11-20T21%3A00%3A00.000Z&serverId=srv-plex#row'
		);
	});

	it('rejects null, empty, external, protocol-relative, backslash, and control-character paths', () => {
		expect(validateAuthRedirect(null)).toBeNull();
		expect(validateAuthRedirect(undefined)).toBeNull();
		expect(validateAuthRedirect('')).toBeNull();
		expect(validateAuthRedirect('history')).toBeNull();
		expect(validateAuthRedirect('//evil.com')).toBeNull();
		expect(validateAuthRedirect('///evil.com')).toBeNull();
		expect(validateAuthRedirect('/\\evil.com')).toBeNull();
		expect(validateAuthRedirect('https://evil.com/info?rating_key=42')).toBeNull();
		expect(validateAuthRedirect('http://localhost/info')).toBeNull();
		expect(validateAuthRedirect('javascript:alert(1)')).toBeNull();
		expect(validateAuthRedirect('/info\n?rating_key=42')).toBeNull();
		expect(validateAuthRedirect('/info\r\n')).toBeNull();
		expect(validateAuthRedirect('/info\x00')).toBeNull();
		expect(validateAuthRedirect('/\t/evil.com')).toBeNull();
	});

	it('rejects /login, /setup, /api, and /tautulli targets', () => {
		expect(validateAuthRedirect('/login')).toBeNull();
		expect(validateAuthRedirect('/login/')).toBeNull();
		expect(validateAuthRedirect('/login?error=forbidden')).toBeNull();
		expect(validateAuthRedirect('/setup')).toBeNull();
		expect(validateAuthRedirect('/setup/')).toBeNull();
		expect(validateAuthRedirect('/setup?step=1')).toBeNull();
		expect(validateAuthRedirect('/api')).toBeNull();
		expect(validateAuthRedirect('/api/v1/auth/oidc/logout')).toBeNull();
		expect(validateAuthRedirect('/tautulli')).toBeNull();
		expect(validateAuthRedirect('/tautulli/plex/api/v2')).toBeNull();
	});
});

describe('pending auth redirect storage', () => {
	beforeEach(() => {
		sessionStorage.clear();
	});

	afterEach(() => {
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
		sessionStorage.clear();
	});

	it('saves and consumes a valid non-root redirect path once', () => {
		savePendingAuthRedirect('/info?rating_key=42');
		expect(consumePendingAuthRedirect()).toBe('/info?rating_key=42');
		expect(consumePendingAuthRedirect()).toBeNull();
	});

	it('refuses to store invalid, external, auth-page, or root paths and clears stale values', () => {
		savePendingAuthRedirect('/history');
		savePendingAuthRedirect('//evil.com');
		expect(consumePendingAuthRedirect()).toBeNull();

		savePendingAuthRedirect('/history');
		savePendingAuthRedirect('/');
		expect(consumePendingAuthRedirect()).toBeNull();

		savePendingAuthRedirect('/login?next=/history');
		expect(consumePendingAuthRedirect()).toBeNull();
	});

	it('re-validates raw sessionStorage values on consume', () => {
		sessionStorage.setItem('miru.auth.pendingRedirect', 'https://evil.com');
		expect(consumePendingAuthRedirect()).toBeNull();
		expect(sessionStorage.getItem('miru.auth.pendingRedirect')).toBeNull();
	});

	it('clears pending redirect explicitly', () => {
		savePendingAuthRedirect('/info?rating_key=99');
		clearPendingAuthRedirect();
		expect(consumePendingAuthRedirect()).toBeNull();
	});

	it('catches sessionStorage read/write errors safely', () => {
		const blockedStorage = {
			getItem: () => {
				throw new DOMException('Blocked', 'SecurityError');
			},
			setItem: () => {
				throw new DOMException('Blocked', 'SecurityError');
			},
			removeItem: () => {
				throw new DOMException('Blocked', 'SecurityError');
			}
		};
		vi.stubGlobal('sessionStorage', blockedStorage);

		expect(() => savePendingAuthRedirect('/info?rating_key=42')).not.toThrow();
		expect(consumePendingAuthRedirect()).toBeNull();
		expect(() => clearPendingAuthRedirect()).not.toThrow();
	});
});
