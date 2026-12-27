import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import type { MediaServerCapabilitiesDto } from '$api/types';
import {
	BUILTIN_SERVER_TYPES,
	FULL_CAPABILITIES,
	KNOWN_PROVIDER_TYPES,
	PROVIDER_REGISTRY,
	getProviderOnboardingMethods,
	type KnownProviderType,
	type RequiredMiruFeature,
	type ServerAuthMethod,
	type ServerProviderCategory
} from './registry';

const BACKEND_PROVIDER_FILE = path.resolve(
	__dirname,
	'../../../../miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerProvider.kt'
);

type ParsedBackendDescriptor = {
	serverType: string;
	displayName: string;
	category: ServerProviderCategory;
	requiredFeature: RequiredMiruFeature | null;
	sortOrder: number;
	authMethods: ServerAuthMethod[];
	supportsTautulliCompat: boolean;
	capabilities: MediaServerCapabilitiesDto;
};

const MEDIA_TYPE_SETS: Record<string, ReadonlyArray<string>> = {
	FULL_MEDIA_TYPES: ['movie', 'episode', 'season', 'show', 'artist', 'album', 'track', 'clip', 'live_tv'],
	VOD_MEDIA_TYPES: ['movie', 'episode', 'season', 'show', 'clip'],
	MUSIC_MEDIA_TYPES: ['artist', 'album', 'track'],
	LIVE_TV_MEDIA_TYPES: ['live_tv']
};

function extractBalancedBlock(source: string, startIndex: number): string {
	const openIdx = source.indexOf('(', startIndex);
	if (openIdx === -1) {
		throw new Error(`Expected '(' after index ${startIndex}`);
	}
	let depth = 0;
	let inString = false;
	for (let i = openIdx; i < source.length; i++) {
		const ch = source[i];
		const prev = i > 0 ? source[i - 1] : '';
		if (ch === '"' && prev !== '\\') {
			inString = !inString;
			continue;
		}
		if (inString) continue;
		if (ch === '(') depth++;
		else if (ch === ')') {
			depth--;
			if (depth === 0) {
				return source.slice(openIdx + 1, i);
			}
		}
	}
	throw new Error(`Unbalanced parentheses starting at index ${openIdx}`);
}

function parseFeature(raw: string | undefined): RequiredMiruFeature | null {
	if (!raw || raw === 'null') return null;
	if (raw === 'MiruFeature.MUSIC') return 'music';
	if (raw === 'MiruFeature.LIVE_TV') return 'liveTv';
	throw new Error(`Unknown MiruFeature token in backend catalog: ${raw}`);
}

function parseMediaTypes(expr: string | undefined): string[] {
	if (!expr) return [...MEDIA_TYPE_SETS.FULL_MEDIA_TYPES];
	const result = new Set<string>();
	const setMatches = expr.matchAll(/MediaServerCapabilities\.([A-Z_]+_MEDIA_TYPES)/g);
	for (const match of setMatches) {
		const values = MEDIA_TYPE_SETS[match[1]];
		if (!values) throw new Error(`Unknown backend media type set: ${match[1]}`);
		for (const v of values) result.add(v);
	}
	const singleMatches = expr.matchAll(/MediaType\.([A-Z_]+)/g);
	for (const match of singleMatches) {
		result.add(match[1].toLowerCase());
	}
	if (result.size === 0) {
		throw new Error(`Could not parse supportedMediaTypes expression: ${expr}`);
	}
	return [...result];
}

function parseCapabilities(block: string): MediaServerCapabilitiesDto {
	const base: MediaServerCapabilitiesDto = {
		...FULL_CAPABILITIES,
		supportedMediaTypes: [...FULL_CAPABILITIES.supportedMediaTypes]
	};

	const copyIdx = block.indexOf('MediaServerCapabilities.FULL.copy(');
	const ctorIdx = block.indexOf('MediaServerCapabilities(');
	const capStart = copyIdx !== -1 ? copyIdx : ctorIdx;
	if (capStart === -1) return base;

	const capBlock = extractBalancedBlock(block, capStart);
	const boolFields = [
		'supportsLibraries',
		'supportsLibraryAccess',
		'supportsUserRoster',
		'supportsTermination',
		'supportsRealtime',
		'supportsDeepLinks',
		'supportsMediaChildren',
		'supportsMediaDetails',
		'supportsPlaybackProgress',
		'supportsUserIdentity',
		'supportsMediaRequests',
		'supportsReportedIssues'
	] as const;

	for (const field of boolFields) {
		const match = capBlock.match(new RegExp(`\\b${field}\\s*=\\s*(true|false)`));
		if (match) {
			base[field] = match[1] === 'true';
		}
	}

	const historyModeMatch = capBlock.match(/\bhistoryExportMode\s*=\s*HistoryExportMode\.([A-Z_]+)/);
	if (historyModeMatch) {
		base.historyExportMode = historyModeMatch[1] as MediaServerCapabilitiesDto['historyExportMode'];
	}

	const mediaTypesMatch = capBlock.match(/\bsupportedMediaTypes\s*=\s*([^,\n]+)/);
	if (mediaTypesMatch) {
		base.supportedMediaTypes = parseMediaTypes(
			mediaTypesMatch[1]
		) as MediaServerCapabilitiesDto['supportedMediaTypes'];
	}

	return base;
}

function parseBackendCatalog(kotlinSource: string): ParsedBackendDescriptor[] {
	const catalogStart = kotlinSource.indexOf('object MediaServerProviderCatalog');
	if (catalogStart === -1) {
		throw new Error('Could not locate object MediaServerProviderCatalog');
	}
	const catalogSource = kotlinSource.slice(catalogStart);

	const constMap = new Map<string, string>();
	for (const match of catalogSource.matchAll(/const val ([A-Z_]+)\s*=\s*"([^"]+)"/g)) {
		constMap.set(match[1], match[2]);
	}

	const descriptorsListIdx = catalogSource.indexOf('val DESCRIPTORS:');
	if (descriptorsListIdx === -1) {
		throw new Error('Could not locate DESCRIPTORS list in MediaServerProviderCatalog');
	}
	const descriptorsListBlock = extractBalancedBlock(
		catalogSource,
		catalogSource.indexOf('listOf(', descriptorsListIdx)
	);
	const descriptorNames = descriptorsListBlock
		.split(',')
		.map((s) => s.trim())
		.filter(Boolean);

	return descriptorNames.map((name) => {
		const declMatch = catalogSource.match(
			new RegExp(`val ${name}:\\s*MediaServerProviderDescriptor\\s*=\\s*MediaServerProviderDescriptor\\(`)
		);
		if (!declMatch || declMatch.index === undefined) {
			throw new Error(`Could not locate descriptor declaration for ${name}`);
		}
		const block = extractBalancedBlock(catalogSource, declMatch.index + declMatch[0].length - 1);

		const serverTypeToken = block.match(/\bserverType\s*=\s*([A-Z_]+|"[^"]+")/)?.[1];
		if (!serverTypeToken) throw new Error(`Missing serverType in ${name}`);
		const serverType = serverTypeToken.startsWith('"')
			? serverTypeToken.slice(1, -1)
			: constMap.get(serverTypeToken);
		if (!serverType) throw new Error(`Unknown serverType constant ${serverTypeToken} in ${name}`);

		const displayName = block.match(/\bdisplayName\s*=\s*"([^"]+)"/)?.[1];
		if (!displayName) throw new Error(`Missing displayName in ${name}`);

		const category = block.match(/\bcategory\s*=\s*MediaServerCategory\.([A-Z_]+)/)?.[1] as
			| ServerProviderCategory
			| undefined;
		if (!category) throw new Error(`Missing category in ${name}`);

		const requiredFeatureRaw = block.match(/\brequiredFeature\s*=\s*(null|MiruFeature\.[A-Z_]+)/)?.[1];
		const requiredFeature = parseFeature(requiredFeatureRaw);

		const sortOrderRaw = block.match(/\bsortOrder\s*=\s*(\d+)/)?.[1];
		const sortOrder = sortOrderRaw ? Number.parseInt(sortOrderRaw, 10) : 100;

		const authIdx = block.indexOf('supportedAuthMethods');
		let authMethods: ServerAuthMethod[] = ['TOKEN'];
		if (authIdx !== -1) {
			const authBlock = extractBalancedBlock(block, authIdx);
			authMethods = [...authBlock.matchAll(/ServerAuthMethod\.([A-Z_]+)/g)].map(
				(m) => m[1] as ServerAuthMethod
			);
		}

		const tautulliMatch = block.match(/\bsupportsTautulliCompat\s*=\s*(true|false)/);
		const supportsTautulliCompat = tautulliMatch ? tautulliMatch[1] === 'true' : false;

		return {
			serverType,
			displayName,
			category,
			requiredFeature,
			sortOrder,
			authMethods,
			supportsTautulliCompat,
			capabilities: parseCapabilities(block)
		};
	});
}

describe('cross-stack MediaServerProviderCatalog parity', () => {
	it('keeps frontend PROVIDER_REGISTRY in 1:1 sync with backend MediaServerProviderCatalog', () => {
		const kotlinSource = fs.readFileSync(BACKEND_PROVIDER_FILE, 'utf8');
		const backendDescriptors = parseBackendCatalog(kotlinSource);

		expect(backendDescriptors.length).toBeGreaterThanOrEqual(6);

		// 1. Exact ordered provider IDs and built-in set
		expect([...KNOWN_PROVIDER_TYPES]).toEqual(backendDescriptors.map((d) => d.serverType));
		expect([...BUILTIN_SERVER_TYPES]).toEqual(
			backendDescriptors.filter((d) => d.requiredFeature === null).map((d) => d.serverType)
		);

		// 2. Per-provider metadata, authMethods, capabilities, and onboarding consistency
		for (const backend of backendDescriptors) {
			const frontend = PROVIDER_REGISTRY[backend.serverType as KnownProviderType];
			expect(frontend, `Missing frontend registry entry for ${backend.serverType}`).toBeDefined();

			expect(frontend.serverType).toBe(backend.serverType);
			expect(frontend.displayName).toBe(backend.displayName);
			expect(frontend.category).toBe(backend.category);
			expect(frontend.requiredFeature).toBe(backend.requiredFeature);
			expect(frontend.builtIn).toBe(backend.requiredFeature === null);
			expect(frontend.sortOrder).toBe(backend.sortOrder);
			expect([...frontend.authMethods]).toEqual(backend.authMethods);
			expect(frontend.supportsTautulliCompat).toBe(backend.supportsTautulliCompat);

			// Capabilities parity (including sorted media types and historyExportMode)
			const { supportedMediaTypes: frontMediaTypes, ...frontFlags } = frontend.defaultCapabilities;
			const { supportedMediaTypes: backMediaTypes, ...backFlags } = backend.capabilities;
			expect(frontFlags).toEqual(backFlags);
			expect([...frontMediaTypes].sort()).toEqual([...backMediaTypes].sort());

			// Onboarding metadata parity with declared authMethods
			const onboarding = getProviderOnboardingMethods(backend.serverType);
			expect(onboarding.length).toBeGreaterThan(0);
			const expectedDirectMethod =
				backend.authMethods[0] === 'USERNAME_PASSWORD' ? 'credentials' : 'manual';
			expect(onboarding).toContain(expectedDirectMethod);
			if (backend.authMethods.length > 1) {
				for (const method of backend.authMethods) {
					expect(
						frontend.authTips?.[method]?.text?.trim().length ?? 0,
						`Missing authTip for ${backend.serverType}:${method}`
					).toBeGreaterThan(0);
				}
			}
		}
	});
});
