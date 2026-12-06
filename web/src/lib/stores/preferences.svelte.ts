import { api, MiruApiError, unwrap } from '$api/client';
import type {
	AnalyticsMetricPreference,
	DateFormatPreference,
	MotionPreference,
	StatsRange,
	ThemePreference,
	TimeFormatPreference,
	UpdateUserPreferencesRequest,
	UserPreferencesResponse
} from '$api/types';
import { applyMotionPreference } from '$lib/motion';
import { themeStore, type ResolvedTheme } from './theme.svelte';

export interface ThemeSyncTarget {
	set: (mode: ThemePreference) => void;
	readonly resolved?: ResolvedTheme;
}

const STORAGE_KEY = 'miru-user-preferences';

const ALLOWED_THEMES = new Set<ThemePreference>(['system', 'dark', 'light']);
const ALLOWED_TIME_FORMATS = new Set<TimeFormatPreference>(['24h', '12h']);
const ALLOWED_DATE_FORMATS = new Set<DateFormatPreference>(['iso', 'mdy', 'dmy']);
// Legacy saved 'all' preferences normalize to '30d' in the web app; /api/v1 still accepts 'all' for compatibility.
const ALLOWED_STATS_RANGES = new Set<StatsRange>(['7d', '30d', '90d']);
const ALLOWED_ANALYTICS_METRICS = new Set<AnalyticsMetricPreference>(['plays', 'duration']);
const ALLOWED_MOTION_PREFERENCES = new Set<MotionPreference>(['system', 'full', 'reduced']);

export const DEFAULT_USER_PREFERENCES: UserPreferencesResponse = {
	theme: 'system',
	timeFormat: '24h',
	dateFormat: 'iso',
	defaultStatsRange: '30d',
	relativeTimestamps: true,
	analyticsMetric: 'plays',
	motionPreference: 'system',
	smoothLiveProgress: false,
	showDashboardHighlights: true,
	timeZone: null,
	updatedAtMs: null
};

export function normalizePreferences(raw: Partial<UserPreferencesResponse> | null | undefined): UserPreferencesResponse {
	return {
		theme: raw?.theme && ALLOWED_THEMES.has(raw.theme) ? raw.theme : DEFAULT_USER_PREFERENCES.theme,
		timeFormat:
			raw?.timeFormat && ALLOWED_TIME_FORMATS.has(raw.timeFormat)
				? raw.timeFormat
				: DEFAULT_USER_PREFERENCES.timeFormat,
		dateFormat:
			raw?.dateFormat && ALLOWED_DATE_FORMATS.has(raw.dateFormat)
				? raw.dateFormat
				: DEFAULT_USER_PREFERENCES.dateFormat,
		defaultStatsRange:
			raw?.defaultStatsRange && ALLOWED_STATS_RANGES.has(raw.defaultStatsRange)
				? raw.defaultStatsRange
				: DEFAULT_USER_PREFERENCES.defaultStatsRange,
		relativeTimestamps:
			typeof raw?.relativeTimestamps === 'boolean'
				? raw.relativeTimestamps
				: DEFAULT_USER_PREFERENCES.relativeTimestamps,
		analyticsMetric:
			raw?.analyticsMetric && ALLOWED_ANALYTICS_METRICS.has(raw.analyticsMetric)
				? raw.analyticsMetric
				: DEFAULT_USER_PREFERENCES.analyticsMetric,
		motionPreference:
			raw?.motionPreference && ALLOWED_MOTION_PREFERENCES.has(raw.motionPreference)
				? raw.motionPreference
				: DEFAULT_USER_PREFERENCES.motionPreference,
		smoothLiveProgress:
			typeof raw?.smoothLiveProgress === 'boolean'
				? raw.smoothLiveProgress
				: DEFAULT_USER_PREFERENCES.smoothLiveProgress,
		showDashboardHighlights:
			typeof raw?.showDashboardHighlights === 'boolean'
				? raw.showDashboardHighlights
				: DEFAULT_USER_PREFERENCES.showDashboardHighlights,
		timeZone:
			typeof raw?.timeZone === 'string' && raw.timeZone.trim().length > 0
				? raw.timeZone.trim()
				: null,
		updatedAtMs: typeof raw?.updatedAtMs === 'number' ? raw.updatedAtMs : null
	};
}

function getStorage(): Storage | null {
	if (typeof window === 'undefined') return null;
	const ls = window.localStorage;
	if (!ls || typeof ls.getItem !== 'function' || typeof ls.setItem !== 'function') return null;
	return ls;
}

function readCachedPreferences(): UserPreferencesResponse | null {
	const storage = getStorage();
	if (!storage) return null;
	try {
		const raw = storage.getItem(STORAGE_KEY);
		if (!raw) return null;
		const parsed = JSON.parse(raw) as Partial<UserPreferencesResponse>;
		return normalizePreferences(parsed);
	} catch {
		return null;
	}
}

function writeCachedPreferences(prefs: UserPreferencesResponse): void {
	const storage = getStorage();
	if (!storage) return;
	try {
		storage.setItem(STORAGE_KEY, JSON.stringify(prefs));
	} catch {
		// Ignore storage access errors in restricted webviews
	}
}

function clearCachedPreferences(): void {
	const storage = getStorage();
	if (!storage) return;
	try {
		storage.removeItem(STORAGE_KEY);
	} catch {
		// Ignore storage access errors in restricted webviews
	}
}

export class PreferencesStore {
	prefs = $state<UserPreferencesResponse>(DEFAULT_USER_PREFERENCES);
	modalOpen = $state(false);
	loading = $state(false);
	saving = $state(false);
	error = $state<string | null>(null);
	loadedAccountId = $state<string | null>(null);

	private loadPromise: Promise<UserPreferencesResponse> | null = null;
	private loadingAccountId: string | null = null;
	private themeChangeSeq = 0;

	constructor(private readonly theme: ThemeSyncTarget = themeStore) {
		const cached = readCachedPreferences();
		if (cached) {
			this.prefs = cached;
			this.theme.set(cached.theme);
			applyMotionPreference(cached.motionPreference);
		}
	}

	openModal(): void {
		this.error = null;
		this.modalOpen = true;
	}

	closeModal(): void {
		this.modalOpen = false;
		this.error = null;
	}

	clearLoadedAccount(): void {
		this.themeChangeSeq++;
		this.prefs = { ...DEFAULT_USER_PREFERENCES };
		this.loadedAccountId = null;
		this.loadingAccountId = null;
		this.loadPromise = null;
		this.loading = false;
		this.saving = false;
		this.modalOpen = false;
		this.error = null;
		clearCachedPreferences();
		this.theme.set(DEFAULT_USER_PREFERENCES.theme);
		applyMotionPreference(DEFAULT_USER_PREFERENCES.motionPreference);
	}

	async loadForAccount(accountId: string): Promise<UserPreferencesResponse> {
		if (this.loadPromise && this.loadingAccountId === accountId) {
			return this.loadPromise;
		}
		if (
			(this.loadedAccountId !== null && this.loadedAccountId !== accountId) ||
			(this.loadingAccountId !== null && this.loadingAccountId !== accountId)
		) {
			this.clearLoadedAccount();
		}
		const startSeq = this.themeChangeSeq;
		this.loadingAccountId = accountId;
		let run: Promise<UserPreferencesResponse> | null = null;
		run = (async (): Promise<UserPreferencesResponse> => {
			this.loading = true;
			this.error = null;
			try {
				const res = unwrap(await api.GET('/api/v1/auth/me/preferences'));
				if (this.loadPromise !== run) {
					return this.prefs;
				}
				const normalized = normalizePreferences(res);
				// Preserve a theme toggle made while the initial preferences load was still in flight.
				const merged =
					this.themeChangeSeq !== startSeq
						? { ...normalized, theme: this.prefs.theme }
						: normalized;
				this.prefs = merged;
				this.loadedAccountId = accountId;
				writeCachedPreferences(merged);
				applyMotionPreference(merged.motionPreference);
				if (this.themeChangeSeq === startSeq) {
					this.theme.set(merged.theme);
				}
				return merged;
			} catch (e) {
				if (this.loadPromise === run) {
					this.error = e instanceof MiruApiError ? e.detail : 'Failed to load user preferences';
				}
				return this.prefs;
			} finally {
				if (this.loadPromise === run) {
					this.loading = false;
					this.loadPromise = null;
					this.loadingAccountId = null;
				}
			}
		})();
		this.loadPromise = run;
		return run;
	}

	async setTheme(nextTheme: ThemePreference): Promise<UserPreferencesResponse> {
		const seq = ++this.themeChangeSeq;
		const optimistic: UserPreferencesResponse = {
			...this.prefs,
			theme: nextTheme
		};
		this.prefs = optimistic;
		writeCachedPreferences(optimistic);
		this.theme.set(nextTheme);

		if (this.loadPromise) {
			await this.loadPromise.catch(() => undefined);
		}
		if (seq !== this.themeChangeSeq) {
			return this.prefs;
		}

		this.error = null;
		try {
			const body: UpdateUserPreferencesRequest = {
				theme: nextTheme,
				timeFormat: this.prefs.timeFormat,
				dateFormat: this.prefs.dateFormat,
				defaultStatsRange: this.prefs.defaultStatsRange,
				relativeTimestamps: this.prefs.relativeTimestamps,
				analyticsMetric: this.prefs.analyticsMetric,
				motionPreference: this.prefs.motionPreference,
				smoothLiveProgress: this.prefs.smoothLiveProgress,
				showDashboardHighlights: this.prefs.showDashboardHighlights,
				...(this.prefs.timeZone !== null ? { timeZone: this.prefs.timeZone } : {})
			};
			const res = unwrap(
				await api.PUT('/api/v1/auth/me/preferences', {
					body
				})
			);
			const normalized = normalizePreferences(res);
			if (seq === this.themeChangeSeq) {
				this.prefs = normalized;
				writeCachedPreferences(normalized);
				this.theme.set(normalized.theme);
				applyMotionPreference(normalized.motionPreference);
			}
			return normalized;
		} catch (e) {
			if (seq === this.themeChangeSeq) {
				this.error = e instanceof MiruApiError ? e.detail : 'Failed to save user preferences';
			}
			return this.prefs;
		}
	}

	toggleTheme(): Promise<UserPreferencesResponse> {
		const currentIsDark =
			this.theme.resolved !== undefined
				? this.theme.resolved === 'dark'
				: this.prefs.theme === 'dark';
		return this.setTheme(currentIsDark ? 'light' : 'dark');
	}

	async save(input: UpdateUserPreferencesRequest): Promise<UserPreferencesResponse> {
		const seq = ++this.themeChangeSeq;
		this.saving = true;
		this.error = null;
		try {
			const body: UpdateUserPreferencesRequest = {
				theme: input.theme,
				timeFormat: input.timeFormat,
				dateFormat: input.dateFormat,
				defaultStatsRange: input.defaultStatsRange,
				relativeTimestamps: input.relativeTimestamps,
				analyticsMetric: input.analyticsMetric,
				motionPreference: input.motionPreference,
				smoothLiveProgress: input.smoothLiveProgress,
				...(input.showDashboardHighlights !== undefined
					? { showDashboardHighlights: input.showDashboardHighlights }
					: {}),
				...(input.timeZone !== undefined && input.timeZone !== null
					? { timeZone: input.timeZone }
					: {})
			};
			const res = unwrap(
				await api.PUT('/api/v1/auth/me/preferences', {
					body
				})
			);
			const normalized = normalizePreferences(res);
			if (seq === this.themeChangeSeq) {
				this.prefs = normalized;
				writeCachedPreferences(normalized);
				this.theme.set(normalized.theme);
				applyMotionPreference(normalized.motionPreference);
			}
			return normalized;
		} catch (e) {
			if (seq === this.themeChangeSeq) {
				this.error = e instanceof MiruApiError ? e.detail : 'Failed to save user preferences';
			}
			throw e;
		} finally {
			if (seq === this.themeChangeSeq) {
				this.saving = false;
			}
		}
	}
}

export const preferencesStore = new PreferencesStore();
