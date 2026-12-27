import { readdirSync, readFileSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import type { MediaServerProviderDescriptorDto } from '$api/types';
import {
	AUTH_METHOD_LABELS,
	BUILTIN_SERVER_TYPES,
	DEFAULT_AVAILABLE_PROVIDERS,
	KNOWN_PROVIDER_TYPES,
	PROVIDER_REGISTRY,
	enrichProviderDescriptor,
	getProviderAuthTip,
	getProviderBadgeLabel,
	getProviderCapabilitiesFallback,
	getProviderConnectLabel,
	getProviderDescription,
	getProviderDisconnectNote,
	getProviderDisplayName,
	getProviderFallbackCapability,
	getProviderGlyph,
	getProviderManualDescription,
	getProviderMetadata,
	getProviderOnboardingMethods,
	getProviderOpenInLabel,
	getProviderPlaceholders,
	getProviderTokenFieldCopy,
	hasDistinctProviderGlyph,
	isBuiltInProvider,
	isKnownProviderType,
	providerSupportsTautulliCompat,
	resolveAvailableProviders
} from './registry';

describe('frontend provider registry', () => {
	it('synchronizes known and built-in providers with backend MediaServerProviderCatalog', () => {
		expect(KNOWN_PROVIDER_TYPES).toEqual([
			'plex',
			'jellyfin',
			'silo',
			'navidrome',
			'opensubsonic',
			'dispatcharr'
		]);
		expect([...BUILTIN_SERVER_TYPES]).toEqual(['plex', 'jellyfin', 'silo']);
		expect(DEFAULT_AVAILABLE_PROVIDERS.map((p) => p.serverType)).toEqual(['plex', 'jellyfin', 'silo']);

		expect(isKnownProviderType('plex')).toBe(true);
		expect(isKnownProviderType('  Dispatcharr ')).toBe(true);
		expect(isKnownProviderType('nodecasttv')).toBe(false);
		expect(isKnownProviderType('unknown')).toBe(false);

		expect(isBuiltInProvider('plex')).toBe(true);
		expect(isBuiltInProvider('jellyfin')).toBe(true);
		expect(isBuiltInProvider('silo')).toBe(true);
		expect(isBuiltInProvider('navidrome')).toBe(false);
		expect(isBuiltInProvider('opensubsonic')).toBe(false);
		expect(isBuiltInProvider('dispatcharr')).toBe(false);
	});

	it('resolves display names, badge labels, glyphs, connect labels, and open-in labels', () => {
		expect(getProviderDisplayName('plex')).toBe('Plex');
		expect(getProviderDisplayName('opensubsonic')).toBe('OpenSubsonic');
		expect(getProviderDisplayName('dispatcharr')).toBe('Dispatcharr');
		expect(getProviderDisplayName('emby')).toBe('emby');
		expect(getProviderDisplayName(null)).toBe('Media Server');

		const customDescriptor: MediaServerProviderDescriptorDto = {
			serverType: 'opensubsonic',
			displayName: 'Gonic (OpenSubsonic)',
			category: 'MUSIC',
			sortOrder: 11,
			authMethods: ['TOKEN'],
			capabilities: getProviderCapabilitiesFallback('opensubsonic')
		};
		expect(getProviderDisplayName('opensubsonic', [customDescriptor])).toBe('Gonic (OpenSubsonic)');

		expect(getProviderBadgeLabel('plex')).toBe('PLEX');
		expect(getProviderBadgeLabel('jellyfin')).toBe('JELLYFIN');
		expect(getProviderBadgeLabel('custom')).toBe('CUSTOM');
		expect(getProviderBadgeLabel('')).toBe('MEDIA');

		expect(getProviderGlyph('silo')).toBe('silo');
		expect(getProviderGlyph('nodecasttv')).toBe('generic');
		expect(hasDistinctProviderGlyph('navidrome')).toBe(true);
		expect(hasDistinctProviderGlyph('nodecasttv')).toBe(false);
		expect(hasDistinctProviderGlyph(null)).toBe(false);

		expect(getProviderConnectLabel('plex', false)).toBe('Connect with Plex');
		expect(getProviderConnectLabel('plex', true)).toBe('Reconnect Plex');
		expect(getProviderConnectLabel('jellyfin', false)).toBe('Connect Jellyfin');
		expect(getProviderConnectLabel('dispatcharr', true)).toBe('Reconnect Dispatcharr');

		expect(getProviderOpenInLabel('plex')).toBe('Open in Plex');
		expect(getProviderOpenInLabel('navidrome')).toBe('Open in Navidrome');
		expect(getProviderOpenInLabel('unknown')).toBe('Open on server');
		expect(getProviderOpenInLabel(null)).toBe('Open on server');
	});

	it('provides accurate capability fallbacks synchronized with backend providers', () => {
		expect(getProviderFallbackCapability('plex', 'supportsTermination')).toBe(true);
		expect(getProviderFallbackCapability('navidrome', 'supportsTermination')).toBe(false);
		expect(getProviderFallbackCapability('navidrome', 'supportsPlaybackProgress')).toBe(false);
		expect(getProviderFallbackCapability('navidrome', 'supportsRealtime')).toBe(true);
		expect(getProviderFallbackCapability('opensubsonic', 'supportsRealtime')).toBe(false);
		expect(getProviderFallbackCapability('opensubsonic', 'supportsLibraries')).toBe(true);
		expect(getProviderFallbackCapability('dispatcharr', 'supportsLibraries')).toBe(false);
		expect(getProviderFallbackCapability('dispatcharr', 'supportsMediaDetails')).toBe(false);
		expect(getProviderFallbackCapability('dispatcharr', 'supportsUserIdentity')).toBe(true);
		expect(getProviderFallbackCapability('dispatcharr', 'supportsTermination')).toBe(true);
		expect(PROVIDER_REGISTRY.dispatcharr.defaultCapabilities.supportsUserRoster).toBe(true);
		// Unknown/missing types default permissively until `/api/v1/servers` resolves
		expect(getProviderFallbackCapability(null, 'supportsTermination')).toBe(true);
		expect(getProviderFallbackCapability('custom', 'supportsMediaDetails')).toBe(true);

		expect(PROVIDER_REGISTRY.silo.defaultCapabilities.supportsMediaChildren).toBe(false);
		expect(PROVIDER_REGISTRY.silo.defaultCapabilities.historyExportMode).toBe('PER_PLAY_LOG');
		expect(PROVIDER_REGISTRY.jellyfin.defaultCapabilities.historyExportMode).toBe('LAST_PLAYED_ONLY');
	});

	it('enriches backend descriptors while keeping backend fields authoritative', () => {
		const backendDesc: MediaServerProviderDescriptorDto = {
			serverType: 'navidrome',
			displayName: 'Navidrome Music',
			category: 'MUSIC',
			sortOrder: 99,
			authMethods: ['TOKEN'],
			capabilities: getProviderCapabilitiesFallback('navidrome')
		};

		const enriched = enrichProviderDescriptor(backendDesc);
		expect(enriched.displayName).toBe('Navidrome Music');
		expect(enriched.sortOrder).toBe(99);
		expect(enriched.glyph).toBe('navidrome');
		expect(enriched.requiredFeature).toBe('music');
		expect(enriched.builtIn).toBe(false);
		expect(enriched.onboardingMethods).toEqual(['manual']);
		expect(enriched.placeholders.url).toContain(':4533');

		const defaults = resolveAvailableProviders([]);
		expect(defaults.map((p) => p.serverType)).toEqual(['plex', 'jellyfin', 'silo']);
	});

	it('exposes auth labels, tips, onboarding methods, placeholders, token labels, and disconnect notes', () => {
		expect(AUTH_METHOD_LABELS.TOKEN).toBe('API Key / Token');
		expect(AUTH_METHOD_LABELS.USERNAME_PASSWORD).toBe('Username & Password');

		expect(getProviderOnboardingMethods('plex')).toEqual(['oauth', 'manual']);
		expect(getProviderOnboardingMethods('jellyfin')).toEqual(['quick-connect', 'manual']);
		expect(getProviderOnboardingMethods('navidrome')).toEqual(['credentials']);
		expect(getProviderOnboardingMethods('silo')).toEqual(['manual']);
		expect(getProviderOnboardingMethods('opensubsonic')).toEqual(['manual']);
		expect(getProviderOnboardingMethods('dispatcharr')).toEqual(['manual']);
		expect(getProviderOnboardingMethods('custom', { authMethods: ['USERNAME_PASSWORD'] })).toEqual([
			'credentials'
		]);

		expect(providerSupportsTautulliCompat('plex')).toBe(true);
		expect(providerSupportsTautulliCompat('jellyfin')).toBe(false);
		expect(providerSupportsTautulliCompat('silo')).toBe(false);
		expect(providerSupportsTautulliCompat('unknown')).toBe(false);

		expect(getProviderAuthTip('navidrome', 'USERNAME_PASSWORD', 2)?.recommended).toBe(true);
		expect(getProviderAuthTip('navidrome', 'TOKEN', 2)?.recommended).toBe(false);
		expect(getProviderAuthTip('navidrome', 'TOKEN', 1)).toBeNull();
		expect(getProviderAuthTip('dispatcharr', 'TOKEN', 2)?.recommended).toBe(true);

		expect(getProviderPlaceholders('plex').externalUrlExamples).toEqual([
			'https://plex.example.com',
			'https://app.plex.tv'
		]);
		expect(getProviderPlaceholders('unknown').name).toBe('e.g. Home Media Server');

		expect(getProviderTokenFieldCopy('plex')).toEqual({
			label: 'Plex Token (X-Plex-Token)',
			placeholder: 'Paste X-Plex-Token'
		});
		expect(getProviderTokenFieldCopy('silo').placeholder).toContain('sa_');

		expect(getProviderManualDescription('plex', 'TOKEN')).toContain('X-Plex-Token');
		expect(
			getProviderManualDescription('navidrome', 'USERNAME_PASSWORD', {
				serverType: 'navidrome',
				displayName: 'Navidrome',
				authMethods: ['USERNAME_PASSWORD', 'TOKEN']
			})
		).toBe('Connect directly using your Navidrome server URL and credentials');

		expect(getProviderDescription('dispatcharr')).toContain('IPTV');
		expect(getProviderDescription('custom', 'CustomSrv')).toBe('CustomSrv media server.');
		expect(getProviderDisconnectNote('jellyfin')).toContain('revoke its API key');
		expect(getProviderDisconnectNote('unknown')).toBe('Stored credentials are deleted from Miru.');
		expect(getProviderMetadata('unknown')).toBeNull();
	});

	it('restricts $lib/providers/registry imports to Admin and AddServer onboarding modules', () => {
		const srcRoot = resolve(import.meta.dirname, '../../..', 'src');
		const allowedPrefixes = [
			'lib/components/miru/admin/',
			'lib/components/miru/add-server/',
			'routes/admin/'
		];
		const allowedFiles = new Set([
			'lib/providers/registry.ts',
			'lib/components/miru/AddServerModal.svelte'
		]);
		const offenders: string[] = [];
		const walk = (dir: string) => {
			for (const entry of readdirSync(dir, { withFileTypes: true })) {
				const full = join(dir, entry.name);
				if (entry.isDirectory()) {
					walk(full);
				} else if (
					(entry.name.endsWith('.ts') || entry.name.endsWith('.svelte')) &&
					!entry.name.endsWith('.test.ts') &&
					!entry.name.endsWith('.spec.ts')
				) {
					const rel = relative(srcRoot, full).replace(/\\/g, '/');
					if (allowedFiles.has(rel) || allowedPrefixes.some((p) => rel.startsWith(p))) continue;
					const content = readFileSync(full, 'utf8');
					const registryImportRe =
						/(?:from|import\s*\()\s*['"](?:\$lib\/providers\/registry|\.\.?\/(?:providers\/)?registry)(?:\.ts)?['"]/;
					if (registryImportRe.test(content)) {
						offenders.push(rel);
					}
				}
			}
		};
		walk(srcRoot);
		expect(offenders).toEqual([]);
	});
});
