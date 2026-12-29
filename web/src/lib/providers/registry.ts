import type { MediaServerProviderDescriptorDto } from '$api/types';
import {
	BUILTIN_SERVER_TYPES,
	DEFAULT_AVAILABLE_PROVIDERS,
	FULL_CAPABILITIES,
	KNOWN_PROVIDER_TYPES,
	PROVIDER_CORE,
	getProviderBadgeLabel,
	getProviderCapabilitiesFallback,
	getProviderCore,
	getProviderDisplayName,
	getProviderFallbackCapability,
	getProviderGlyph,
	getProviderOpenInLabel,
	hasDistinctProviderGlyph,
	isBuiltInProvider,
	isKnownProviderType,
	normalizeProviderType,
	providerSupportsTautulliCompat,
	type FallbackCapabilityKey,
	type KnownProviderType,
	type ProviderCoreMetadata,
	type ProviderGlyphName,
	type RequiredMiruFeature,
	type ServerAuthMethod,
	type ServerOnboardingMethod,
	type ServerProviderCategory,
	type ServerProviderType
} from './core';

export {
	BUILTIN_SERVER_TYPES,
	DEFAULT_AVAILABLE_PROVIDERS,
	FULL_CAPABILITIES,
	KNOWN_PROVIDER_TYPES,
	getProviderBadgeLabel,
	getProviderCapabilitiesFallback,
	getProviderDisplayName,
	getProviderFallbackCapability,
	getProviderGlyph,
	getProviderOpenInLabel,
	hasDistinctProviderGlyph,
	isBuiltInProvider,
	isKnownProviderType,
	normalizeProviderType,
	providerSupportsTautulliCompat,
	type FallbackCapabilityKey,
	type KnownProviderType,
	type ProviderCoreMetadata,
	type ProviderGlyphName,
	type RequiredMiruFeature,
	type ServerAuthMethod,
	type ServerOnboardingMethod,
	type ServerProviderCategory,
	type ServerProviderType
};

export interface ProviderPlaceholders {
	readonly name: string;
	readonly url: string;
	readonly slug: string;
	readonly externalUrl: string;
	readonly externalUrlExamples: ReadonlyArray<string>;
}

export interface ProviderAuthTip {
	readonly recommended: boolean;
	readonly text: string;
}

export interface ProviderOnboardingMetadata {
	readonly description: string;
	readonly manualDescription: string;
	readonly tokenLabel: string;
	readonly tokenPlaceholder: string;
	readonly connectLabel: string;
	readonly disconnectNote: string;
	readonly placeholders: ProviderPlaceholders;
	readonly authTips?: Readonly<Partial<Record<ServerAuthMethod, ProviderAuthTip>>>;
}

export interface ProviderMetadata extends ProviderCoreMetadata, ProviderOnboardingMetadata {}

export interface EnrichedProviderDescriptor extends MediaServerProviderDescriptorDto {
	readonly metadata: ProviderMetadata | null;
	readonly glyph: ProviderGlyphName;
	readonly badgeLabel: string;
	readonly builtIn: boolean;
	readonly requiredFeature: RequiredMiruFeature | null;
	readonly description: string;
	readonly placeholders: ProviderPlaceholders;
	readonly onboardingMethods: ReadonlyArray<ServerOnboardingMethod>;
}

export const PROVIDER_CATEGORY_ORDER: ReadonlyArray<{
	readonly category: ServerProviderCategory;
	readonly label: string;
}> = [
	{ category: 'VIDEO', label: 'Video' },
	{ category: 'MUSIC', label: 'Music' },
	{ category: 'LIVE_TV', label: 'Live TV' }
];

export const AUTH_METHOD_LABELS: Readonly<Record<ServerAuthMethod, string>> = /* @__PURE__ */ Object.freeze({
	TOKEN: 'API Key / Token',
	USERNAME_PASSWORD: 'Username & Password'
});

export const DEFAULT_PROVIDER_PLACEHOLDERS: ProviderPlaceholders = /* @__PURE__ */ Object.freeze({
	name: 'e.g. Home Media Server',
	url: 'http://192.168.1.50:8080',
	slug: 'e.g. my-server',
	externalUrl: 'https://media.example.com',
	externalUrlExamples: ['https://media.example.com']
});

/** Admin onboarding, placeholder, auth-tip, and disconnect copy per provider. */
const PROVIDER_ONBOARDING: Readonly<Record<KnownProviderType, ProviderOnboardingMetadata>> =
	/* @__PURE__ */ Object.freeze({
		plex: {
			description: 'Plex Media Server for movies, shows, and music.',
			manualDescription: 'Connect directly using your Plex server URL and X-Plex-Token',
			tokenLabel: 'Plex Token (X-Plex-Token)',
			tokenPlaceholder: 'Paste X-Plex-Token',
			connectLabel: 'Connect with Plex',
			disconnectNote:
				'Stored credentials are deleted from Miru; to revoke Plex authorization, remove Miru under Settings → Authorized Devices in Plex.',
			placeholders: {
				name: 'e.g. Living Room Plex',
				url: 'http://192.168.1.50:32400',
				slug: 'e.g. plex-4k',
				externalUrl: 'https://plex.example.com',
				externalUrlExamples: ['https://plex.example.com', 'https://app.plex.tv']
			}
		},
		jellyfin: {
			description: 'Self-hosted Jellyfin media server.',
			manualDescription: 'Connect directly using your Jellyfin server URL and an administrator API key',
			tokenLabel: 'Jellyfin API Key',
			tokenPlaceholder: 'Paste Jellyfin administrator API key',
			connectLabel: 'Connect Jellyfin',
			disconnectNote:
				'Miru will also revoke its API key on Jellyfin (or show manual cleanup instructions if unreachable).',
			placeholders: {
				name: 'e.g. Home Jellyfin',
				url: 'http://192.168.1.50:8096',
				slug: 'e.g. jellyfin-studio',
				externalUrl: 'https://jellyfin.example.com',
				externalUrlExamples: ['https://jellyfin.example.com']
			}
		},
		silo: {
			description: 'Silo media server with real-time WebSocket updates.',
			manualDescription:
				'Connect using your Silo server URL and an unscoped admin API key (full access, inline request triage, and the full issue queue with playback diagnostics, plus an auto-managed realtime WebSocket key) or a scoped admin:monitor:read key (read-only monitoring and issue counts)',
			tokenLabel: 'Silo API Key',
			tokenPlaceholder: 'Paste Silo API key (sa_…)',
			connectLabel: 'Connect Silo',
			disconnectNote:
				'Stored credentials are deleted from Miru; to revoke the API key on Silo, delete it under Admin → API Keys in Silo.',
			placeholders: {
				name: 'e.g. Home Silo',
				url: 'http://192.168.1.50:8080',
				slug: 'e.g. silo-home',
				externalUrl: 'https://silo.example.com',
				externalUrlExamples: ['https://silo.example.com']
			}
		},
		navidrome: {
			description: 'Navidrome music server with live playback tracking.',
			manualDescription: 'Connect directly using your Navidrome server URL and credentials',
			tokenLabel: 'Navidrome API Key',
			tokenPlaceholder: 'Paste Navidrome API key',
			connectLabel: 'Connect Navidrome',
			disconnectNote:
				'Stored credentials are deleted from Miru; rotate the user password or delete the API key in Navidrome settings if needed.',
			placeholders: {
				name: 'e.g. Home Navidrome',
				url: 'http://192.168.1.50:4533',
				slug: 'e.g. navidrome-home',
				externalUrl: 'https://navidrome.example.com',
				externalUrlExamples: ['https://navidrome.example.com']
			},
			authTips: {
				USERNAME_PASSWORD: {
					recommended: true,
					text: 'Native Navidrome API with real-time SSE updates and full metadata.'
				},
				TOKEN: {
					recommended: false,
					text: 'Uses a Navidrome Subsonic API key with periodic polling (no real-time SSE).'
				}
			}
		},
		opensubsonic: {
			description: 'Subsonic & OpenSubsonic-compatible music servers.',
			manualDescription: 'Connect directly using your OpenSubsonic server URL and credentials',
			tokenLabel: 'OpenSubsonic API Key',
			tokenPlaceholder: 'Paste OpenSubsonic API key',
			connectLabel: 'Connect OpenSubsonic',
			disconnectNote:
				'Stored credentials are deleted from Miru; revoke or rotate the API key or dedicated account in your music server admin panel if needed.',
			placeholders: {
				name: 'e.g. Home OpenSubsonic',
				url: 'http://192.168.1.50:4747',
				slug: 'e.g. opensubsonic-home',
				externalUrl: 'https://opensubsonic.example.com',
				externalUrlExamples: ['https://opensubsonic.example.com']
			},
			authTips: {
				TOKEN: {
					recommended: true,
					text: 'Uses OpenSubsonic API key auth without storing an account password.'
				},
				USERNAME_PASSWORD: {
					recommended: false,
					text: 'Fallback for Subsonic servers without API key support (salted MD5).'
				}
			}
		},
		dispatcharr: {
			description: 'Dispatcharr IPTV proxy, live TV, and VOD server.',
			manualDescription: 'Connect directly using your Dispatcharr server URL and credentials',
			tokenLabel: 'Dispatcharr API Key / Token',
			tokenPlaceholder: 'Paste Dispatcharr API key or token',
			connectLabel: 'Connect Dispatcharr',
			disconnectNote:
				'Stored credentials are deleted from Miru; revoke the Personal API Key or rotate the Dispatcharr account password directly in Dispatcharr if needed.',
			placeholders: {
				name: 'e.g. Home Dispatcharr',
				url: 'http://192.168.1.50:9191',
				slug: 'e.g. dispatcharr-tv',
				externalUrl: 'https://dispatcharr.example.com',
				externalUrlExamples: ['https://dispatcharr.example.com']
			},
			authTips: {
				TOKEN: {
					recommended: true,
					text: 'Uses a Dispatcharr admin Personal API Key (X-API-Key) with periodic polling (no password stored). Authenticated XC/API viewers sync into People; unauthenticated M3U clients remain anonymous.'
				},
				USERNAME_PASSWORD: {
					recommended: false,
					text: 'Signs in with a Dispatcharr admin account (JWT with automatic refresh) and enables real-time WebSocket updates (/ws/). Authenticated XC/API viewers sync into People; unauthenticated M3U clients remain anonymous.'
				}
			}
		}
	});

/**
 * Canonical combined frontend metadata registry synchronized with backend `MediaServerProviderCatalog`
 * and each `*MediaServerProvider.CAPABILITIES` definition.
 */
export const PROVIDER_REGISTRY: Readonly<Record<KnownProviderType, ProviderMetadata>> =
	/* @__PURE__ */ Object.freeze({
		plex: { ...PROVIDER_CORE.plex, ...PROVIDER_ONBOARDING.plex },
		jellyfin: { ...PROVIDER_CORE.jellyfin, ...PROVIDER_ONBOARDING.jellyfin },
		silo: { ...PROVIDER_CORE.silo, ...PROVIDER_ONBOARDING.silo },
		navidrome: { ...PROVIDER_CORE.navidrome, ...PROVIDER_ONBOARDING.navidrome },
		opensubsonic: { ...PROVIDER_CORE.opensubsonic, ...PROVIDER_ONBOARDING.opensubsonic },
		dispatcharr: { ...PROVIDER_CORE.dispatcharr, ...PROVIDER_ONBOARDING.dispatcharr }
	});

function getProviderOnboarding(
	serverType: string | null | undefined
): ProviderOnboardingMetadata | null {
	const normalized = normalizeProviderType(serverType);
	if (!isKnownProviderType(normalized)) return null;
	return PROVIDER_ONBOARDING[normalized];
}

export function getProviderMetadata(serverType: string | null | undefined): ProviderMetadata | null {
	const normalized = normalizeProviderType(serverType);
	if (!isKnownProviderType(normalized)) return null;
	return PROVIDER_REGISTRY[normalized];
}

export function getProviderPlaceholders(serverType: string | null | undefined): ProviderPlaceholders {
	return getProviderOnboarding(serverType)?.placeholders ?? DEFAULT_PROVIDER_PLACEHOLDERS;
}

export function getProviderDescription(
	serverType: string | null | undefined,
	displayNameOverride?: string
): string {
	const meta = getProviderOnboarding(serverType);
	if (meta) return meta.description;
	const label = displayNameOverride?.trim() || getProviderDisplayName(serverType);
	return `${label} media server.`;
}

export function getProviderManualDescription(
	serverType: string | null | undefined,
	authMethod: ServerAuthMethod,
	descriptor?: Pick<MediaServerProviderDescriptorDto, 'serverType' | 'displayName' | 'authMethods'>
): string {
	const label = descriptor?.displayName?.trim() || getProviderDisplayName(serverType);
	if ((descriptor?.authMethods.length ?? 0) > 1) {
		return `Connect directly using your ${label} server URL and credentials`;
	}
	if (authMethod === 'USERNAME_PASSWORD') {
		return `Connect directly using your ${label} server URL, username, and password`;
	}
	const meta = getProviderOnboarding(serverType);
	if (meta) return meta.manualDescription;
	return `Connect directly using your ${label} server URL and API key or token`;
}

export function getProviderTokenFieldCopy(
	serverType: string | null | undefined,
	descriptors?: ReadonlyArray<Pick<MediaServerProviderDescriptorDto, 'serverType' | 'displayName'>>
): { label: string; placeholder: string } {
	const meta = getProviderOnboarding(serverType);
	if (meta) {
		return {
			label: meta.tokenLabel,
			placeholder: meta.tokenPlaceholder
		};
	}
	const label = getProviderDisplayName(serverType, descriptors);
	return {
		label: `${label} API Key / Token`,
		placeholder: `Paste ${label} API key or token`
	};
}

export function getProviderAuthTip(
	serverType: string | null | undefined,
	authMethod: ServerAuthMethod,
	supportedMethodCount: number
): ProviderAuthTip | null {
	if (supportedMethodCount <= 1) return null;
	return getProviderOnboarding(serverType)?.authTips?.[authMethod] ?? null;
}

function isInteractiveOnboardingMethod(method: ServerOnboardingMethod): boolean {
	return method === 'oauth' || method === 'quick-connect';
}

export function getProviderOnboardingMethods(
	serverType: string | null | undefined,
	descriptor?: Pick<MediaServerProviderDescriptorDto, 'authMethods'>
): ReadonlyArray<ServerOnboardingMethod> {
	const meta = getProviderCore(serverType);
	const descriptorAuth = descriptor?.authMethods[0];
	if (meta && (!descriptorAuth || meta.onboardingMethods.some(isInteractiveOnboardingMethod))) {
		return meta.onboardingMethods;
	}
	const defaultAuth = descriptorAuth ?? meta?.authMethods[0] ?? 'TOKEN';
	return [defaultAuth === 'USERNAME_PASSWORD' ? 'credentials' : 'manual'];
}

export function getProviderConnectLabel(
	serverType: string | null | undefined,
	configured: boolean,
	descriptors?: ReadonlyArray<Pick<MediaServerProviderDescriptorDto, 'serverType' | 'displayName'>>
): string {
	const onboarding = getProviderOnboarding(serverType);
	const displayName = getProviderDisplayName(serverType, descriptors);
	if (configured) return `Reconnect ${displayName}`;
	return onboarding?.connectLabel ?? `Connect ${displayName}`;
}

export function getProviderDisconnectNote(serverType: string | null | undefined): string {
	return getProviderOnboarding(serverType)?.disconnectNote ?? 'Stored credentials are deleted from Miru.';
}

/**
 * Enriches a backend `MediaServerProviderDescriptorDto` with frontend presentation metadata
 * while preserving the backend's authoritative `displayName`, `category`, `sortOrder`, `authMethods`,
 * and `capabilities`.
 */
export function enrichProviderDescriptor(
	descriptor: MediaServerProviderDescriptorDto
): EnrichedProviderDescriptor {
	const normalized = normalizeProviderType(descriptor.serverType);
	const core = getProviderCore(normalized);
	const onboarding = getProviderOnboarding(normalized);
	const metadata = getProviderMetadata(normalized);
	return {
		...descriptor,
		serverType: core?.serverType ?? descriptor.serverType,
		metadata,
		glyph: core?.glyph ?? 'generic',
		badgeLabel: core?.badgeLabel ?? (normalized ? normalized.toUpperCase() : 'MEDIA'),
		builtIn: core?.builtIn ?? false,
		requiredFeature: core?.requiredFeature ?? null,
		description: getProviderDescription(normalized, descriptor.displayName),
		placeholders: onboarding?.placeholders ?? DEFAULT_PROVIDER_PLACEHOLDERS,
		onboardingMethods: getProviderOnboardingMethods(normalized, descriptor)
	};
}

/**
 * Resolves backend-reported provider descriptors (falling back to built-in defaults when empty)
 * and enriches each descriptor with canonical frontend presentation metadata.
 */
export function resolveAvailableProviders(
	descriptors?: ReadonlyArray<MediaServerProviderDescriptorDto> | null
): ReadonlyArray<EnrichedProviderDescriptor> {
	const source = descriptors && descriptors.length > 0 ? descriptors : DEFAULT_AVAILABLE_PROVIDERS;
	return source.map(enrichProviderDescriptor);
}
