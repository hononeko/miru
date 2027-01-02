import { api } from '$api/client';
import type { SystemFeatureFlagsDto } from '$api/types';

export const DEFAULT_SYSTEM_FEATURES: Readonly<SystemFeatureFlagsDto> = Object.freeze({
	seerrIntegration: false,
	tautulliCompatApi: false,
	music: false,
	liveTv: false,
	notifications: false,
	mediaRequests: false,
	reportedIssues: false,
	mediaRequestTriage: false
});

function isSystemFeatureFlags(value: unknown): value is SystemFeatureFlagsDto {
	if (!value || typeof value !== 'object') return false;
	const candidate = value as Record<string, unknown>;
	return (
		typeof candidate.seerrIntegration === 'boolean' &&
		typeof candidate.tautulliCompatApi === 'boolean' &&
		(candidate.music === undefined || typeof candidate.music === 'boolean') &&
		(candidate.liveTv === undefined || typeof candidate.liveTv === 'boolean') &&
		(candidate.notifications === undefined || typeof candidate.notifications === 'boolean') &&
		(candidate.mediaRequests === undefined || typeof candidate.mediaRequests === 'boolean') &&
		(candidate.reportedIssues === undefined || typeof candidate.reportedIssues === 'boolean') &&
		(candidate.mediaRequestTriage === undefined || typeof candidate.mediaRequestTriage === 'boolean')
	);
}

function normalizeFeatures(value: SystemFeatureFlagsDto): SystemFeatureFlagsDto {
	const mediaRequests = value.mediaRequests ?? true;
	return {
		seerrIntegration: Boolean(value.seerrIntegration),
		tautulliCompatApi: Boolean(value.tautulliCompatApi),
		music: Boolean(value.music),
		liveTv: Boolean(value.liveTv),
		notifications: value.notifications ?? true,
		mediaRequests,
		reportedIssues: value.reportedIssues ?? true,
		mediaRequestTriage: mediaRequests && (value.mediaRequestTriage ?? true)
	};
}

function sameFeatures(a: SystemFeatureFlagsDto, b: SystemFeatureFlagsDto): boolean {
	return (
		a.seerrIntegration === b.seerrIntegration &&
		a.tautulliCompatApi === b.tautulliCompatApi &&
		a.music === b.music &&
		a.liveTv === b.liveTv &&
		a.notifications === b.notifications &&
		a.mediaRequests === b.mediaRequests &&
		a.reportedIssues === b.reportedIssues &&
		a.mediaRequestTriage === b.mediaRequestTriage
	);
}

export class CapabilitiesStore {
	features = $state.raw<SystemFeatureFlagsDto>({ ...DEFAULT_SYSTEM_FEATURES });
	loading = $state(false);
	loaded = $state(false);

	readonly seerrIntegrationEnabled = $derived(this.features.seerrIntegration);
	readonly tautulliCompatApiEnabled = $derived(this.features.tautulliCompatApi);
	readonly musicEnabled = $derived(this.features.music);
	readonly liveTvEnabled = $derived(this.features.liveTv);
	readonly notificationsEnabled = $derived(this.features.notifications);
	readonly mediaRequestsEnabled = $derived(this.features.mediaRequests);
	readonly reportedIssuesEnabled = $derived(this.features.reportedIssues);
	readonly mediaRequestTriageEnabled = $derived(this.features.mediaRequestTriage);

	/** True while the initial capabilities fetch is in flight before feature flags resolve. */
	get awaitingInitialLoad(): boolean {
		return this.loading && !this.loaded;
	}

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
