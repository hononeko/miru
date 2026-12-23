import { api } from '$api/client';
import type { SystemFeatureFlagsDto } from '$api/types';

export const DEFAULT_SYSTEM_FEATURES: Readonly<SystemFeatureFlagsDto> = Object.freeze({
	seerrIntegration: false,
	tautulliCompatApi: false,
	musicServers: false,
	liveTvServers: false
});

function isSystemFeatureFlags(value: unknown): value is SystemFeatureFlagsDto {
	if (!value || typeof value !== 'object') return false;
	const candidate = value as Record<string, unknown>;
	return (
		typeof candidate.seerrIntegration === 'boolean' &&
		typeof candidate.tautulliCompatApi === 'boolean' &&
		(candidate.musicServers === undefined || typeof candidate.musicServers === 'boolean') &&
		(candidate.liveTvServers === undefined || typeof candidate.liveTvServers === 'boolean')
	);
}

function normalizeFeatures(value: SystemFeatureFlagsDto): SystemFeatureFlagsDto {
	return {
		seerrIntegration: Boolean(value.seerrIntegration),
		tautulliCompatApi: Boolean(value.tautulliCompatApi),
		musicServers: Boolean(value.musicServers),
		liveTvServers: Boolean(value.liveTvServers)
	};
}

function sameFeatures(a: SystemFeatureFlagsDto, b: SystemFeatureFlagsDto): boolean {
	return (
		a.seerrIntegration === b.seerrIntegration &&
		a.tautulliCompatApi === b.tautulliCompatApi &&
		a.musicServers === b.musicServers &&
		a.liveTvServers === b.liveTvServers
	);
}

export class CapabilitiesStore {
	features = $state.raw<SystemFeatureFlagsDto>({ ...DEFAULT_SYSTEM_FEATURES });
	loading = $state(false);
	loaded = $state(false);

	readonly seerrIntegrationEnabled = $derived(this.features.seerrIntegration);
	readonly tautulliCompatApiEnabled = $derived(this.features.tautulliCompatApi);
	readonly musicServersEnabled = $derived(this.features.musicServers);
	readonly liveTvServersEnabled = $derived(this.features.liveTvServers);

	private inflight: Promise<void> | null = null;
	/** Bumped by reset() so an in-flight request finishing after logout/reset is ignored. */
	private generation = 0;

	async refresh(force = false): Promise<void> {
		if (!force && this.loaded) return;
		if (this.inflight) return this.inflight;

		const generation = this.generation;
		this.loading = true;
		this.inflight = (async () => {
			try {
				const res = await api.GET('/api/v1/system/capabilities');
				if (generation !== this.generation) return;
				const nextFeatures = res.data?.features;
				if (isSystemFeatureFlags(nextFeatures)) {
					const normalized = normalizeFeatures(nextFeatures);
					if (!sameFeatures(this.features, normalized)) {
						this.features = normalized;
					}
					this.loaded = true;
				}
			} catch {
				// Best-effort fail-closed fetch: optional features remain disabled when unreachable.
			} finally {
				if (generation === this.generation) {
					this.loading = false;
					this.inflight = null;
				}
			}
		})();

		return this.inflight;
	}

	reset(): void {
		this.generation += 1;
		this.inflight = null;
		if (!sameFeatures(this.features, DEFAULT_SYSTEM_FEATURES)) {
			this.features = { ...DEFAULT_SYSTEM_FEATURES };
		}
		this.loaded = false;
		this.loading = false;
	}
}

export const capabilitiesStore = new CapabilitiesStore();
