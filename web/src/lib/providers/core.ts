import type {
	MediaServerCapabilitiesDto,
	MediaServerProviderDescriptorDto
} from '$api/types';

export type ServerProviderType = MediaServerProviderDescriptorDto['serverType'];
export type ServerProviderCategory = MediaServerProviderDescriptorDto['category'];
export type ServerAuthMethod = MediaServerProviderDescriptorDto['authMethods'][number];
export type ServerOnboardingMethod = 'oauth' | 'quick-connect' | 'manual' | 'credentials';
export type RequiredMiruFeature = 'music' | 'liveTv';

export type KnownProviderType =
	| 'plex'
	| 'jellyfin'
	| 'silo'
	| 'navidrome'
	| 'opensubsonic'
	| 'dispatcharr';

export type ProviderGlyphName = KnownProviderType | 'generic';

export type FallbackCapabilityKey =
	| 'supportsTermination'
	| 'supportsLibraries'
	| 'supportsRealtime'
	| 'supportsMediaDetails'
	| 'supportsPlaybackProgress'
	| 'supportsUserIdentity';

export interface ProviderCoreMetadata {
	readonly serverType: KnownProviderType;
	readonly displayName: string;
	readonly badgeLabel: string;
	readonly glyph: KnownProviderType;
	readonly builtIn: boolean;
	readonly category: ServerProviderCategory;
	readonly requiredFeature: RequiredMiruFeature | null;
	readonly sortOrder: number;
	readonly authMethods: ReadonlyArray<ServerAuthMethod>;
	readonly onboardingMethods: ReadonlyArray<ServerOnboardingMethod>;
	readonly supportsTautulliCompat: boolean;
	readonly defaultCapabilities: Readonly<MediaServerCapabilitiesDto>;
}

type SupportedMediaType = MediaServerCapabilitiesDto['supportedMediaTypes'][number];

const FULL_MEDIA_TYPES: ReadonlyArray<SupportedMediaType> = [
	'movie',
	'episode',
	'season',
	'show',
	'artist',
	'album',
	'track',
	'clip',
	'live_tv'
];

const VOD_AND_LIVE_MEDIA_TYPES: ReadonlyArray<SupportedMediaType> = [
	'movie',
	'episode',
	'season',
	'show',
	'clip',
	'track',
	'live_tv'
];

const MUSIC_MEDIA_TYPES: ReadonlyArray<SupportedMediaType> = ['artist', 'album', 'track'];
const LIVE_TV_AND_VOD_MEDIA_TYPES: ReadonlyArray<SupportedMediaType> = [
	'live_tv',
	'movie',
	'episode'
];

/** Full-featured capability baseline matching backend `MediaServerCapabilities.FULL`. */
export const FULL_CAPABILITIES: Readonly<MediaServerCapabilitiesDto> = /* @__PURE__ */ Object.freeze({
	supportsLibraries: true,
	supportsLibraryAccess: true,
	supportsUserRoster: true,
	supportsTermination: true,
	supportsRealtime: true,
	supportsDeepLinks: true,
	supportsMediaChildren: true,
	supportsMediaDetails: true,
	supportsPlaybackProgress: true,
	supportsUserIdentity: true,
	supportedMediaTypes: [...FULL_MEDIA_TYPES],
	historyExportMode: 'NONE',
	supportsMediaRequests: false,
	supportsReportedIssues: false
});

/**
 * Core provider identity & capability metadata synchronized with backend
 * `MediaServerProviderCatalog` and each `*MediaServerProvider.CAPABILITIES`.
 * Kept separate from Admin onboarding copy in `registry.ts` so non-Admin routes stay lean.
 */
export const PROVIDER_CORE: Readonly<Record<KnownProviderType, ProviderCoreMetadata>> =
	/* @__PURE__ */ Object.freeze({
		plex: {
			serverType: 'plex',
			displayName: 'Plex',
			badgeLabel: 'PLEX',
			glyph: 'plex',
			builtIn: true,
			category: 'VIDEO',
			requiredFeature: null,
			sortOrder: 0,
			authMethods: ['TOKEN'],
			onboardingMethods: ['oauth', 'manual'],
			supportsTautulliCompat: true,
			defaultCapabilities: {
				...FULL_CAPABILITIES,
				supportedMediaTypes: [...FULL_MEDIA_TYPES],
				historyExportMode: 'PER_PLAY_LOG'
			}
		},
		jellyfin: {
			serverType: 'jellyfin',
			displayName: 'Jellyfin',
			badgeLabel: 'JELLYFIN',
			glyph: 'jellyfin',
			builtIn: true,
			category: 'VIDEO',
			requiredFeature: null,
			sortOrder: 1,
			authMethods: ['TOKEN'],
			onboardingMethods: ['quick-connect', 'manual'],
			supportsTautulliCompat: false,
			defaultCapabilities: {
				...FULL_CAPABILITIES,
				supportedMediaTypes: [...FULL_MEDIA_TYPES],
				historyExportMode: 'LAST_PLAYED_ONLY'
			}
		},
		silo: {
			serverType: 'silo',
			displayName: 'Silo',
			badgeLabel: 'SILO',
			glyph: 'silo',
			builtIn: true,
			category: 'VIDEO',
			requiredFeature: null,
			sortOrder: 2,
			authMethods: ['TOKEN'],
			onboardingMethods: ['manual'],
			supportsTautulliCompat: false,
			defaultCapabilities: {
				...FULL_CAPABILITIES,
				supportsMediaChildren: false,
				supportedMediaTypes: [...VOD_AND_LIVE_MEDIA_TYPES],
				historyExportMode: 'PER_PLAY_LOG',
				supportsMediaRequests: true,
				supportsReportedIssues: true
			}
		},
		navidrome: {
			serverType: 'navidrome',
			displayName: 'Navidrome',
			badgeLabel: 'NAVIDROME',
			glyph: 'navidrome',
			builtIn: false,
			category: 'MUSIC',
			requiredFeature: 'music',
			sortOrder: 10,
			authMethods: ['USERNAME_PASSWORD', 'TOKEN'],
			onboardingMethods: ['credentials'],
			supportsTautulliCompat: false,
			defaultCapabilities: {
				supportsLibraries: true,
				supportsLibraryAccess: true,
				supportsUserRoster: true,
				supportsTermination: false,
				supportsRealtime: true,
				supportsDeepLinks: true,
				supportsMediaChildren: true,
				supportsMediaDetails: true,
				supportsPlaybackProgress: false,
				supportsUserIdentity: true,
				supportedMediaTypes: [...MUSIC_MEDIA_TYPES],
				historyExportMode: 'NONE',
				supportsMediaRequests: false,
				supportsReportedIssues: false
			}
		},
		opensubsonic: {
			serverType: 'opensubsonic',
			displayName: 'OpenSubsonic',
			badgeLabel: 'OPENSUBSONIC',
			glyph: 'opensubsonic',
			builtIn: false,
			category: 'MUSIC',
			requiredFeature: 'music',
			sortOrder: 11,
			authMethods: ['TOKEN', 'USERNAME_PASSWORD'],
			onboardingMethods: ['manual'],
			supportsTautulliCompat: false,
			defaultCapabilities: {
				supportsLibraries: true,
				supportsLibraryAccess: true,
				supportsUserRoster: true,
				supportsTermination: false,
				supportsRealtime: false,
				supportsDeepLinks: false,
				supportsMediaChildren: true,
				supportsMediaDetails: true,
				supportsPlaybackProgress: false,
				supportsUserIdentity: true,
				supportedMediaTypes: [...MUSIC_MEDIA_TYPES],
				historyExportMode: 'NONE',
				supportsMediaRequests: false,
				supportsReportedIssues: false
			}
		},
		dispatcharr: {
			serverType: 'dispatcharr',
			displayName: 'Dispatcharr',
			badgeLabel: 'DISPATCHARR',
			glyph: 'dispatcharr',
			builtIn: false,
			category: 'LIVE_TV',
			requiredFeature: 'liveTv',
			sortOrder: 20,
			authMethods: ['TOKEN', 'USERNAME_PASSWORD'],
			onboardingMethods: ['manual'],
			supportsTautulliCompat: false,
			defaultCapabilities: {
				supportsLibraries: false,
				supportsLibraryAccess: false,
				supportsUserRoster: true,
				supportsTermination: true,
				supportsRealtime: true,
				supportsDeepLinks: false,
				supportsMediaChildren: false,
				supportsMediaDetails: false,
				supportsPlaybackProgress: false,
				supportsUserIdentity: true,
				supportedMediaTypes: [...LIVE_TV_AND_VOD_MEDIA_TYPES],
				historyExportMode: 'NONE',
				supportsMediaRequests: false,
				supportsReportedIssues: false
			}
		}
	});

export const KNOWN_PROVIDER_TYPES: ReadonlyArray<KnownProviderType> = /* @__PURE__ */ Object.freeze(
	(Object.values(PROVIDER_CORE) as ProviderCoreMetadata[])
		.sort((a, b) => a.sortOrder - b.sortOrder)
		.map((entry) => entry.serverType)
);

/** Always-enabled built-in provider identifiers matching `MediaServerProviderCatalog.BUILT_IN_SERVER_TYPES`. */
export const BUILTIN_SERVER_TYPES: ReadonlySet<string> = /* @__PURE__ */ new Set(
	KNOWN_PROVIDER_TYPES.filter((type) => PROVIDER_CORE[type].builtIn)
);

/** Default built-in provider descriptors used before `/api/v1/admin/servers` resolves. */
export const DEFAULT_AVAILABLE_PROVIDERS: ReadonlyArray<MediaServerProviderDescriptorDto> =
	/* @__PURE__ */ Object.freeze(
		KNOWN_PROVIDER_TYPES.filter((type) => PROVIDER_CORE[type].builtIn).map((type) => {
			const meta = PROVIDER_CORE[type];
			return {
				serverType: meta.serverType,
				displayName: meta.displayName,
				category: meta.category,
				sortOrder: meta.sortOrder,
				authMethods: [...meta.authMethods],
				capabilities: {
					...meta.defaultCapabilities,
					supportedMediaTypes: [...meta.defaultCapabilities.supportedMediaTypes]
				}
			};
		})
	);

export function normalizeProviderType(serverType: string | null | undefined): string {
	return (serverType ?? '').trim().toLowerCase();
}

export function isKnownProviderType(
	serverType: string | null | undefined
): serverType is KnownProviderType {
	const normalized = normalizeProviderType(serverType);
	return Object.prototype.hasOwnProperty.call(PROVIDER_CORE, normalized);
}

export function isBuiltInProvider(serverType: string | null | undefined): boolean {
	return BUILTIN_SERVER_TYPES.has(normalizeProviderType(serverType));
}

export function getProviderCore(
	serverType: string | null | undefined
): ProviderCoreMetadata | null {
	const normalized = normalizeProviderType(serverType);
	if (!isKnownProviderType(normalized)) return null;
	return PROVIDER_CORE[normalized];
}

export function providerSupportsTautulliCompat(serverType: string | null | undefined): boolean {
	return getProviderCore(serverType)?.supportsTautulliCompat ?? false;
}

/**
 * Resolves a human-readable provider display name, preferring authoritative backend descriptors
 * when supplied, then the canonical frontend registry, and finally preserving unknown raw strings.
 */
export function getProviderDisplayName(
	serverType: string | null | undefined,
	descriptors?: ReadonlyArray<Pick<MediaServerProviderDescriptorDto, 'serverType' | 'displayName'>>
): string {
	const normalized = normalizeProviderType(serverType);
	if (!normalized) return 'Media Server';
	const descriptor = descriptors?.find((p) => normalizeProviderType(p.serverType) === normalized);
	if (descriptor?.displayName?.trim()) return descriptor.displayName.trim();
	const meta = getProviderCore(normalized);
	if (meta) return meta.displayName;
	return (serverType ?? '').trim();
}

export function getProviderBadgeLabel(serverType: string | null | undefined): string {
	const normalized = normalizeProviderType(serverType);
	if (!normalized) return 'MEDIA';
	return getProviderCore(normalized)?.badgeLabel ?? normalized.toUpperCase();
}

export function getProviderGlyph(serverType: string | null | undefined): ProviderGlyphName {
	return getProviderCore(serverType)?.glyph ?? 'generic';
}

export function hasDistinctProviderGlyph(serverType: string | null | undefined): boolean {
	return getProviderGlyph(serverType) !== 'generic';
}

/**
 * Returns fallback capability flags when a stream or history row renders before `/api/v1/servers`
 * resolves its authoritative server capabilities.
 */
export function getProviderFallbackCapability(
	serverType: string | null | undefined,
	key: FallbackCapabilityKey
): boolean {
	const meta = getProviderCore(serverType);
	if (!meta) return true;
	return meta.defaultCapabilities[key];
}

export function getProviderCapabilitiesFallback(
	serverType: string | null | undefined
): MediaServerCapabilitiesDto {
	const caps = getProviderCore(serverType)?.defaultCapabilities ?? FULL_CAPABILITIES;
	return {
		...caps,
		supportedMediaTypes: [...caps.supportedMediaTypes]
	};
}

export function getProviderOpenInLabel(
	serverType: string | null | undefined,
	descriptors?: ReadonlyArray<Pick<MediaServerProviderDescriptorDto, 'serverType' | 'displayName'>>
): string {
	const normalized = normalizeProviderType(serverType);
	if (!normalized) return 'Open on server';
	const descriptor = descriptors?.find((p) => normalizeProviderType(p.serverType) === normalized);
	if (descriptor?.displayName?.trim()) return `Open in ${descriptor.displayName.trim()}`;
	const meta = getProviderCore(normalized);
	if (meta) return `Open in ${meta.displayName}`;
	return 'Open on server';
}
