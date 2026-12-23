/**
 * Synthetic credential generators for Vitest and Playwright tests.
 *
 * Keeps test suites free of hardcoded secret literals while ensuring generated passwords,
 * encryption keys, session secrets, tokens, and API keys satisfy Miru's validation rules.
 */

const MIN_PASSWORD_LENGTH = 12;
const DEFAULT_PASSWORD_LENGTH = 16;
const MIN_SECRET_KEY_LENGTH = 32;
const DEFAULT_SECRET_KEY_LENGTH = 48;
const DEFAULT_TOKEN_BYTES = 18;
const DEFAULT_API_KEY_BYTES = 24;
const JELLYFIN_KEY_BYTES = 16;
const WEBHOOK_SECRET_BYTES = 24;
const S3_ACCESS_KEY_PREFIX = 'TESTKEY';
const S3_ACCESS_KEY_SUFFIX_LENGTH = 13;
const S3_SECRET_KEY_LENGTH = 40;
const JWT_JTI_BYTES = 8;
const JWT_SIGNATURE_BYTES = 32;
const WEAK_PASSWORD_SUFFIX_LENGTH = 4;
const USERNAME_SUFFIX_BYTES = 4;
const MAX_USERNAME_LENGTH = 64;

const UPPER_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ';
const LOWER_CHARS = 'abcdefghijklmnopqrstuvwxyz';
const DIGIT_CHARS = '0123456789';
const SYMBOL_CHARS = '!@#%_-+=';
const PASSWORD_POOL = UPPER_CHARS + LOWER_CHARS + DIGIT_CHARS + SYMBOL_CHARS;
const UPPER_ALNUM_CHARS = UPPER_CHARS + DIGIT_CHARS;
const URL_SAFE_CHARS = UPPER_CHARS + LOWER_CHARS + DIGIT_CHARS + '-_';
const BASE64_URL_ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';

let callCounter = 0;

function fnv1a32(input: string): number {
	let hash = 0x811c9dc5;
	for (let i = 0; i < input.length; i++) {
		hash ^= input.charCodeAt(i);
		hash = Math.imul(hash, 0x01000193);
	}
	return hash >>> 0;
}

function deterministicBytes(domain: string, count: number, seed: string): Uint8Array {
	let state = fnv1a32(`miru-test-credentials:${domain}:${seed}`) || 0x9e3779b9;
	const out = new Uint8Array(count);
	for (let i = 0; i < count; i++) {
		state = (state + 0x6d2b79f5) >>> 0;
		let t = Math.imul(state ^ (state >>> 15), 1 | state);
		t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
		out[i] = ((t ^ (t >>> 14)) >>> 0) & 0xff;
	}
	return out;
}

function randomBytes(domain: string, count: number, seed?: string): Uint8Array {
	if (seed !== undefined) {
		return deterministicBytes(domain, count, seed);
	}
	callCounter = (callCounter + 1) >>> 0;
	const bytes = new Uint8Array(count);
	const webCrypto = globalThis.crypto;
	if (webCrypto && typeof webCrypto.getRandomValues === 'function') {
		webCrypto.getRandomValues(bytes);
		// Mix callCounter into the first two bytes so mocked all-zero RNGs still vary across calls.
		if (count > 0) {
			bytes[0] = (bytes[0] ^ (callCounter & 0xff)) & 0xff;
		}
		if (count > 1) {
			bytes[1] = (bytes[1] ^ ((callCounter >>> 8) & 0xff)) & 0xff;
		}
		return bytes;
	}
	const fallbackSeed =
		webCrypto && typeof webCrypto.randomUUID === 'function'
			? `${webCrypto.randomUUID()}:${callCounter}`
			: `${Date.now()}:${Math.random()}:${callCounter}`;
	return deterministicBytes(domain, count, fallbackSeed);
}

function toBase64Url(bytes: Uint8Array): string {
	let output = '';
	for (let i = 0; i < bytes.length; i += 3) {
		const b0 = bytes[i];
		const hasB1 = i + 1 < bytes.length;
		const hasB2 = i + 2 < bytes.length;
		const b1 = hasB1 ? bytes[i + 1] : 0;
		const b2 = hasB2 ? bytes[i + 2] : 0;

		output += BASE64_URL_ALPHABET[b0 >>> 2];
		output += BASE64_URL_ALPHABET[((b0 & 0x03) << 4) | (b1 >>> 4)];
		if (hasB1) {
			output += BASE64_URL_ALPHABET[((b1 & 0x0f) << 2) | (b2 >>> 6)];
		}
		if (hasB2) {
			output += BASE64_URL_ALPHABET[b2 & 0x3f];
		}
	}
	return output;
}

function encodeUtf8Base64Url(text: string): string {
	const bytes = new TextEncoder().encode(text);
	return toBase64Url(bytes);
}

function toHex(bytes: Uint8Array): string {
	let hex = '';
	for (const byte of bytes) {
		hex += byte.toString(16).padStart(2, '0');
	}
	return hex;
}

function sanitizePrefix(prefix: string): string {
	return prefix.trim().replace(/[^A-Za-z0-9-]/g, '');
}

function stringFromAlphabet(domain: string, alphabet: string, length: number, seed?: string): string {
	const bytes = randomBytes(domain, length, seed);
	let result = '';
	for (let i = 0; i < length; i++) {
		result += alphabet[bytes[i] % alphabet.length];
	}
	return result;
}

export interface TokenOptions {
	byteLength?: number;
	seed?: string;
}

export interface SecretKeyOptions {
	length?: number;
	seed?: string;
}

export interface JwtOptions {
	subject?: string;
	issuer?: string;
	seed?: string;
}

export interface CredentialsPairOptions {
	usernamePrefix?: string;
	passwordLength?: number;
	seed?: string;
}

export function testToken(prefix = 'tok', options: TokenOptions = {}): string {
	const byteLength = options.byteLength ?? DEFAULT_TOKEN_BYTES;
	if (!Number.isInteger(byteLength) || byteLength <= 0) {
		throw new RangeError('byteLength must be a positive integer');
	}
	const cleanPrefix = sanitizePrefix(prefix);
	const encoded = toBase64Url(randomBytes(`token:${cleanPrefix}:${byteLength}`, byteLength, options.seed));
	return cleanPrefix ? `${cleanPrefix}_${encoded}` : encoded;
}

export function testApiKey(prefix = 'miru', options: TokenOptions = {}): string {
	const byteLength = options.byteLength ?? DEFAULT_API_KEY_BYTES;
	if (!Number.isInteger(byteLength) || byteLength <= 0) {
		throw new RangeError('byteLength must be a positive integer');
	}
	const cleanPrefix = sanitizePrefix(prefix);
	const encoded = toBase64Url(randomBytes(`apiKey:${cleanPrefix}:${byteLength}`, byteLength, options.seed));
	return cleanPrefix ? `${cleanPrefix}_${encoded}` : encoded;
}

export function testPlexToken(seed?: string): string {
	return testToken('plex', { byteLength: DEFAULT_TOKEN_BYTES, seed });
}

export function testJellyfinApiKey(seed?: string): string {
	return toHex(randomBytes('jellyfinApiKey', JELLYFIN_KEY_BYTES, seed));
}

export function testSiloApiKey(seed?: string): string {
	return testApiKey('sa', { byteLength: DEFAULT_API_KEY_BYTES, seed });
}

export function testPassword(options: SecretKeyOptions = {}): string {
	const length = options.length ?? DEFAULT_PASSWORD_LENGTH;
	if (!Number.isInteger(length) || length < MIN_PASSWORD_LENGTH) {
		throw new RangeError(`length must be at least ${MIN_PASSWORD_LENGTH}`);
	}
	const bytes = randomBytes(`password:${length}`, length + length * 4, options.seed);
	const chars: string[] = [
		UPPER_CHARS[bytes[0] % UPPER_CHARS.length],
		LOWER_CHARS[bytes[1] % LOWER_CHARS.length],
		DIGIT_CHARS[bytes[2] % DIGIT_CHARS.length],
		SYMBOL_CHARS[bytes[3] % SYMBOL_CHARS.length]
	];
	for (let i = 4; i < length; i++) {
		chars.push(PASSWORD_POOL[bytes[i] % PASSWORD_POOL.length]);
	}
	for (let i = length - 1; i >= 1; i--) {
		const offset = length + i * 4;
		const rand =
			((bytes[offset] << 24) |
				(bytes[offset + 1] << 16) |
				(bytes[offset + 2] << 8) |
				bytes[offset + 3]) >>>
			0;
		const swapIndex = rand % (i + 1);
		const tmp = chars[i];
		chars[i] = chars[swapIndex];
		chars[swapIndex] = tmp;
	}
	return chars.join('');
}

export function testWeakPassword(seed?: string): string {
	return `weak${stringFromAlphabet('weakPassword', LOWER_CHARS, WEAK_PASSWORD_SUFFIX_LENGTH, seed)}`;
}

export function testUsername(prefix = 'user', seed?: string): string {
	const cleanPrefix =
		prefix
			.trim()
			.toLowerCase()
			.replace(/[^a-z0-9_]/g, '_')
			.replace(/^_+|_+$/g, '') || 'user';
	const suffix = toHex(randomBytes(`username:${cleanPrefix}`, USERNAME_SUFFIX_BYTES, seed));
	const maxPrefixLen = Math.max(1, MAX_USERNAME_LENGTH - suffix.length - 1);
	return `${cleanPrefix.slice(0, maxPrefixLen)}_${suffix}`;
}

export function testEncryptionKey(options: SecretKeyOptions = {}): string {
	const length = options.length ?? DEFAULT_SECRET_KEY_LENGTH;
	if (!Number.isInteger(length) || length < MIN_SECRET_KEY_LENGTH) {
		throw new RangeError(`length must be at least ${MIN_SECRET_KEY_LENGTH}`);
	}
	return stringFromAlphabet(`encryptionKey:${length}`, URL_SAFE_CHARS, length, options.seed);
}

export function testSessionSecret(options: SecretKeyOptions = {}): string {
	const length = options.length ?? DEFAULT_SECRET_KEY_LENGTH;
	if (!Number.isInteger(length) || length < MIN_SECRET_KEY_LENGTH) {
		throw new RangeError(`length must be at least ${MIN_SECRET_KEY_LENGTH}`);
	}
	return stringFromAlphabet(`sessionSecret:${length}`, URL_SAFE_CHARS, length, options.seed);
}

export function testWebhookSecret(seed?: string): string {
	const encoded = toBase64Url(randomBytes('webhookSecret', WEBHOOK_SECRET_BYTES, seed));
	return `whsec_${encoded}`;
}

export function testS3AccessKeyId(seed?: string): string {
	return `${S3_ACCESS_KEY_PREFIX}${stringFromAlphabet('s3AccessKeyId', UPPER_ALNUM_CHARS, S3_ACCESS_KEY_SUFFIX_LENGTH, seed)}`;
}

export function testS3SecretKey(seed?: string): string {
	return stringFromAlphabet('s3SecretKey', URL_SAFE_CHARS, S3_SECRET_KEY_LENGTH, seed);
}

export function testJwt(options: JwtOptions = {}): string {
	const subject = options.subject ?? 'test-user';
	const issuer = options.issuer ?? 'https://issuer.test';
	const jti = toHex(randomBytes(`jwt:jti:${issuer}:${subject}`, JWT_JTI_BYTES, options.seed));
	const header = encodeUtf8Base64Url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
	const payload = encodeUtf8Base64Url(JSON.stringify({ iss: issuer, sub: subject, jti }));
	const signature = toBase64Url(randomBytes(`jwt:sig:${issuer}:${subject}`, JWT_SIGNATURE_BYTES, options.seed));
	return `${header}.${payload}.${signature}`;
}

export function testCredentialsPair(options: CredentialsPairOptions = {}): {
	username: string;
	password: string;
} {
	return {
		username: testUsername(options.usernamePrefix ?? 'user', options.seed),
		password: testPassword({ length: options.passwordLength, seed: options.seed })
	};
}

export const testCredentials = {
	token: testToken,
	apiKey: testApiKey,
	plexToken: testPlexToken,
	jellyfinApiKey: testJellyfinApiKey,
	siloApiKey: testSiloApiKey,
	password: testPassword,
	weakPassword: testWeakPassword,
	username: testUsername,
	encryptionKey: testEncryptionKey,
	sessionSecret: testSessionSecret,
	webhookSecret: testWebhookSecret,
	s3AccessKeyId: testS3AccessKeyId,
	s3SecretKey: testS3SecretKey,
	jwt: testJwt,
	pair: testCredentialsPair
} as const;
