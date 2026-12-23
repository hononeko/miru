import { describe, expect, it } from 'vitest';
import { MIN_PASSWORD_LENGTH, validatePassword } from '$lib/utils';
import {
	testApiKey,
	testCredentials,
	testCredentialsPair,
	testEncryptionKey,
	testJellyfinApiKey,
	testJwt,
	testPassword,
	testPlexToken,
	testS3AccessKeyId,
	testS3SecretKey,
	testSessionSecret,
	testSiloApiKey,
	testToken,
	testUsername,
	testWeakPassword,
	testWebhookSecret
} from '$testing/testCredentials';

function decodeBase64UrlUtf8(segment: string): string {
	const padded = segment.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(segment.length / 4) * 4, '=');
	return Buffer.from(padded, 'base64').toString('utf8');
}

describe('testCredentials', () => {
	it('generates unique passwords that satisfy validatePassword and supports seeding', () => {
		const generated = Array.from({ length: 25 }, () => testPassword());
		expect(new Set(generated).size).toBe(25);

		for (const pwd of generated) {
			expect(pwd.length).toBe(16);
			expect(validatePassword(pwd)).toBeNull();
			expect(/[A-Z]/.test(pwd)).toBe(true);
			expect(/[a-z]/.test(pwd)).toBe(true);
			expect(/[0-9]/.test(pwd)).toBe(true);
			expect(/[!@#%_\-+=]/.test(pwd)).toBe(true);
		}

		const minPwd = testPassword({ length: MIN_PASSWORD_LENGTH });
		expect(minPwd.length).toBe(MIN_PASSWORD_LENGTH);
		expect(validatePassword(minPwd)).toBeNull();

		const longPwd = testPassword({ length: 300, seed: 'long-pwd' });
		expect(longPwd.length).toBe(300);
		expect(validatePassword(longPwd)).toBeNull();

		expect(testPassword({ seed: 'pwd-1' })).toBe(testPassword({ seed: 'pwd-1' }));
		expect(testPassword({ seed: 'pwd-1' })).not.toBe(testPassword({ seed: 'pwd-2' }));
		expect(() => testPassword({ length: MIN_PASSWORD_LENGTH - 1 })).toThrow(RangeError);
	});

	it('generates weak passwords that fail validatePassword', () => {
		const w1 = testWeakPassword();
		const w2 = testWeakPassword();
		expect(w1).not.toBe(w2);
		expect(validatePassword(w1)).not.toBeNull();
		expect(testWeakPassword('weak-1')).toBe(testWeakPassword('weak-1'));
	});

	it('generates >= 32-character encryption keys and session secrets', () => {
		const enc1 = testEncryptionKey();
		const enc2 = testEncryptionKey();
		expect(enc1).not.toBe(enc2);
		expect(enc1.length).toBeGreaterThanOrEqual(32);
		expect(testEncryptionKey({ length: 32 }).length).toBe(32);

		const sess1 = testSessionSecret();
		const sess2 = testSessionSecret();
		expect(sess1).not.toBe(sess2);
		expect(sess1.length).toBeGreaterThanOrEqual(32);
		expect(testEncryptionKey({ seed: 'shared' })).not.toBe(testSessionSecret({ seed: 'shared' }));
		expect(testSessionSecret({ seed: 'sess-1' })).toBe(testSessionSecret({ seed: 'sess-1' }));

		expect(() => testEncryptionKey({ length: 31 })).toThrow(RangeError);
		expect(() => testSessionSecret({ length: 31 })).toThrow(RangeError);
	});

	it('generates unique tokens, API keys, provider credentials, webhook secrets, and S3 keys', () => {
		const tok1 = testToken();
		const tok2 = testToken();
		expect(tok1.startsWith('tok_')).toBe(true);
		expect(tok1).not.toBe(tok2);
		expect(testToken('custom', { seed: 't1' })).toBe(testToken(' custom ', { seed: 't1' }));
		expect(testToken('')).toMatch(/^[A-Za-z0-9_-]{24}$/);
		expect(testToken('   ')).toMatch(/^[A-Za-z0-9_-]{24}$/);
		expect(() => testToken('tok', { byteLength: 0 })).toThrow(RangeError);

		const apiKey = testApiKey();
		expect(apiKey.startsWith('miru_')).toBe(true);
		expect(apiKey).not.toBe(testApiKey());
		expect(testApiKey('')).toMatch(/^[A-Za-z0-9_-]{32}$/);
		expect(testApiKey('miru', { seed: 'a1' })).toBe(testApiKey(' miru ', { seed: 'a1' }));
		expect(() => testApiKey('miru', { byteLength: 0 })).toThrow(RangeError);

		expect(testPlexToken().startsWith('plex_')).toBe(true);
		expect(testJellyfinApiKey()).toMatch(/^[0-9a-f]{32}$/);
		expect(testSiloApiKey()).toMatch(/^sa_[A-Za-z0-9_-]+$/);

		const webhook = testWebhookSecret();
		expect(webhook.startsWith('whsec_')).toBe(true);
		expect(webhook.length).toBeGreaterThanOrEqual(32);

		const accessKey = testS3AccessKeyId();
		expect(accessKey).toMatch(/^TESTKEY[A-Z0-9]{13}$/);
		expect(accessKey.startsWith('AKIA')).toBe(false);
		expect(testS3SecretKey().length).toBe(40);
	});

	it('generates normalized usernames, credential pairs, and synthetic 3-segment JWTs', () => {
		const u1 = testUsername();
		const u2 = testUsername();
		expect(u1).not.toBe(u2);
		expect(u1).toMatch(/^[a-z0-9_]{3,64}$/);
		expect(testUsername('Admin User!', 'u1')).toMatch(/^admin_user_[0-9a-f]{8}$/);

		const pair = testCredentialsPair({ usernamePrefix: 'viewer', seed: 'pair-1' });
		expect(pair.username).toMatch(/^viewer_[0-9a-f]{8}$/);
		expect(validatePassword(pair.password)).toBeNull();
		expect(testCredentials.pair({ usernamePrefix: 'viewer', seed: 'pair-1' })).toEqual(pair);

		const jwt1 = testJwt({ subject: 'alice', issuer: 'https://idp.example.test' });
		const jwt2 = testJwt({ subject: 'alice', issuer: 'https://idp.example.test' });
		expect(jwt1).not.toBe(jwt2);

		const segments = jwt1.split('.');
		expect(segments).toHaveLength(3);
		expect(JSON.parse(decodeBase64UrlUtf8(segments[0]))).toEqual({ alg: 'HS256', typ: 'JWT' });
		expect(JSON.parse(decodeBase64UrlUtf8(segments[1]))).toEqual(
			expect.objectContaining({ iss: 'https://idp.example.test', sub: 'alice', jti: expect.stringMatching(/^[0-9a-f]{16}$/) })
		);
		expect(testJwt({ subject: 'bob', seed: 'jwt-1' })).toBe(testJwt({ subject: 'bob', seed: 'jwt-1' }));
	});
});
