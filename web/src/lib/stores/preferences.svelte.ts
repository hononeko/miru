import { api, MiruApiError, unwrap } from '$api/client';
import type {
	AnalyticsMetricPreference,
	DateFormatPreference,
	MotionPreference,
	PalettePreference,
	StatsRange,
	ThemePreference,
	TimeFormatPreference,
	UpdateUserPreferencesRequest,
	UserPreferencesResponse
} from '$api/types';
import { applyMotionPreference } from '$lib/motion';
import { DEFAULT_PALETTE, normalizePaletteId } from '$lib/theme/palettes';
import { themeStore, type ResolvedTheme } from './theme.svelte';
import { toastsStore } from './toasts.svelte';

export interface ThemeSyncTarget {
	set: (mode: ThemePreference) => void;
	setPalette?: (palette: PalettePreference) => void;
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
	palette: DEFAULT_PALETTE,
	timeFormat: '24h',
	dateFormat: 'iso',
	defaultStatsRange: '30d',
	relativeTimestamps: true,
	analyticsMetric: 'plays',
	motionPreference: 'system',
	smoothLiveProgress: true,
	showDashboardHighlights: true,
	timeZone: null,
	updatedAtMs: null
};

export function normalizePreferences(raw: Partial<UserPreferencesResponse> | null | undefined): UserPreferencesResponse {
	return {
		theme: raw?.theme && ALLOWED_THEMES.has(raw.theme) ? raw.theme : DEFAULT_USER_PREFERENCES.theme,
		palette: normalizePaletteId(raw?.palette),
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

export type ImmediatePreferenceKey =
	| 'theme'
	| 'palette'
	| 'timeFormat'
	| 'dateFormat'
	| 'defaultStatsRange'
	| 'relativeTimestamps'
	| 'analyticsMetric'
	| 'motionPreference'
	| 'smoothLiveProgress'
	| 'showDashboardHighlights'
	| 'timeZone';

export type ImmediatePreferencesPatch = Partial<Pick<UserPreferencesResponse, ImmediatePreferenceKey>>;

export class PreferencesStore {
	prefs = $state<UserPreferencesResponse>(DEFAULT_USER_PREFERENCES);
	loading = $state(false);
	saving = $state(false);
	error = $state<string | null>(null);
	loadFailed = $state(false);
	loadedAccountId = $state<string | null>(null);

	get loaded(): boolean {
		return this.loadedAccountId !== null;
	}

	/** True while the initial per-account preferences fetch is in flight before any response or failure. */
	get awaitingInitialLoad(): boolean {
		return this.loading && !this.loaded && !this.loadFailed;
	}

	private loadPromise: Promise<UserPreferencesResponse> | null = null;
	private loadingAccountId: string | null = null;
	private writeQueue: Promise<unknown> = Promise.resolve();
	private changeSeq = 0;
	private pendingImmediatePatch: ImmediatePreferencesPatch = {};
	private pendingRollback: ImmediatePreferencesPatch = {};
	private keyChangeSeq: Partial<Record<ImmediatePreferenceKey, number>> = {};

	constructor(private readonly theme: ThemeSyncTarget = themeStore) {
		const cached = readCachedPreferences();
		if (cached) {
			this.prefs = cached;
			this.theme.set(cached.theme);
			this.theme.setPalette?.(cached.palette);
			applyMotionPreference(cached.motionPreference);
		}
	}

	/**
	 * Clears account-scoped cached preferences on sign-out or account switch while intentionally
	 * preserving device-local visual mode/palette (`miru-theme`, `miru-palette`) so `/login` and
	 * `/setup` keep the last-used appearance with zero flash until another account signs in.
	 */
	clearLoadedAccount(): void {
		this.changeSeq++;
		this.prefs = { ...DEFAULT_USER_PREFERENCES };
		this.loadedAccountId = null;
		this.loadingAccountId = null;
		this.loadPromise = null;
		this.writeQueue = Promise.resolve();
		this.pendingImmediatePatch = {};
		this.pendingRollback = {};
		this.keyChangeSeq = {};
		this.loading = false;
		this.saving = false;
		this.error = null;
		this.loadFailed = false;
		clearCachedPreferences();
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
		const startSeq = this.changeSeq;
		this.loadingAccountId = accountId;
		let run: Promise<UserPreferencesResponse> | null = null;
		run = (async (): Promise<UserPreferencesResponse> => {
			this.loading = true;
			this.error = null;
			this.loadFailed = false;
			try {
				const res = unwrap(await api.GET('/api/v1/auth/me/preferences'));
				if (this.loadPromise !== run) {
					return this.prefs;
				}
				const normalized = normalizePreferences(res);
				// Preserve immediate updates made while the initial load was still in flight.
				const merged =
					this.changeSeq !== startSeq
						? {
								...normalized,
								...this.pendingImmediatePatch
							}
						: normalized;
				this.prefs = merged;
				this.loadedAccountId = accountId;
				this.loadFailed = false;
				writeCachedPreferences(merged);
				if (this.changeSeq === startSeq) {
					this.theme.set(merged.theme);
					this.theme.setPalette?.(merged.palette);
					applyMotionPreference(merged.motionPreference);
				} else {
					if (this.pendingImmediatePatch.theme === undefined) {
						this.theme.set(merged.theme);
					}
					if (this.pendingImmediatePatch.palette === undefined) {
						this.theme.setPalette?.(merged.palette);
					}
					if (this.pendingImmediatePatch.motionPreference === undefined) {
						applyMotionPreference(merged.motionPreference);
					}
				}
				return merged;
			} catch (e) {
				if (this.loadPromise === run) {
					this.loadFailed = true;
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

	private enqueueWrite<T>(task: () => Promise<T>): Promise<T> {
		const next = this.writeQueue.then(task, task);
		this.writeQueue = next.catch(() => undefined);
		return next;
	}

	/**
	 * Optimistically applies any preference patch and persists it immediately.
	 * Mutations are serialized in order; on error, only the unsaved patched keys roll back before rethrowing.
	 * Refuses to write when initial account preferences failed to load so defaults cannot overwrite saved server values.
	 */
	updateImmediate(
		patch: ImmediatePreferencesPatch,
		options?: { inlineScope?: string | null }
	): Promise<UserPreferencesResponse> {
		const inlineScope =
			options?.inlineScope === undefined ? 'settings:preferences' : options.inlineScope;
		if (this.loadFailed && this.loadedAccountId === null) {
			return Promise.reject(
				new Error(this.error ?? 'Preferences failed to load. Retry before saving.')
			);
		}
		const seq = ++this.changeSeq;
		const normalizedPatch: ImmediatePreferencesPatch = { ...patch };
		if ('palette' in patch && patch.palette !== undefined) {
			normalizedPatch.palette = normalizePaletteId(patch.palette);
		}
		if ('timeZone' in patch) {
			normalizedPatch.timeZone =
				typeof patch.timeZone === 'string' && patch.timeZone.trim().length > 0
					? patch.timeZone.trim()
					: null;
		}

		for (const key of Object.keys(normalizedPatch) as ImmediatePreferenceKey[]) {
			if (normalizedPatch[key] === undefined) continue;
			if (!(key in this.pendingRollback)) {
				(this.pendingRollback as Record<ImmediatePreferenceKey, unknown>)[key] = this.prefs[key];
			}
			(this.pendingImmediatePatch as Record<ImmediatePreferenceKey, unknown>)[key] =
				normalizedPatch[key];
			this.keyChangeSeq[key] = seq;
		}

		const optimistic: UserPreferencesResponse = {
			...this.prefs,
			...normalizedPatch
		};
		this.prefs = optimistic;
		writeCachedPreferences(optimistic);
		if (normalizedPatch.theme !== undefined) {
			this.theme.set(optimistic.theme);
		}
		if (normalizedPatch.palette !== undefined) {
			this.theme.setPalette?.(optimistic.palette);
		}
		if (normalizedPatch.motionPreference !== undefined) {
			applyMotionPreference(optimistic.motionPreference);
		}

		return this.enqueueWrite(async () => {
			if (this.loadPromise) {
				await this.loadPromise.catch(() => undefined);
			}
			if (seq !== this.changeSeq) {
				return this.prefs;
			}
			if (this.loadFailed && this.loadedAccountId === null) {
				const rollbackPatch = { ...this.pendingRollback };
				this.pendingRollback = {};
				this.pendingImmediatePatch = {};
				this.keyChangeSeq = {};
				const rolledBack: UserPreferencesResponse = {
					...this.prefs,
					...rollbackPatch
				};
				this.prefs = rolledBack;
				writeCachedPreferences(rolledBack);
				if (rollbackPatch.theme !== undefined) {
					this.theme.set(rolledBack.theme);
				}
				if (rollbackPatch.palette !== undefined) {
					this.theme.setPalette?.(rolledBack.palette);
				}
				if (rollbackPatch.motionPreference !== undefined) {
					applyMotionPreference(rolledBack.motionPreference);
				}
				throw new Error(this.error ?? 'Preferences failed to load. Retry before saving.');
			}

			this.error = null;
			try {
				const shouldSendEmptyTimeZone =
					this.prefs.timeZone === null && 'timeZone' in this.pendingImmediatePatch;
				const body: UpdateUserPreferencesRequest = {
					theme: this.prefs.theme,
					palette: this.prefs.palette,
					timeFormat: this.prefs.timeFormat,
					dateFormat: this.prefs.dateFormat,
					defaultStatsRange: this.prefs.defaultStatsRange,
					relativeTimestamps: this.prefs.relativeTimestamps,
					analyticsMetric: this.prefs.analyticsMetric,
					motionPreference: this.prefs.motionPreference,
					smoothLiveProgress: this.prefs.smoothLiveProgress,
					showDashboardHighlights: this.prefs.showDashboardHighlights,
					...(this.prefs.timeZone !== null
						? { timeZone: this.prefs.timeZone }
						: shouldSendEmptyTimeZone
							? { timeZone: '' }
							: {})
				};
				const res = unwrap(
					await api.PUT('/api/v1/auth/me/preferences', {
						body
					})
				);
				const normalized = normalizePreferences(res);
				for (const key of Object.keys(this.pendingRollback) as ImmediatePreferenceKey[]) {
					if ((this.keyChangeSeq[key] ?? 0) <= seq) {
						delete this.pendingRollback[key];
						delete this.pendingImmediatePatch[key];
						delete this.keyChangeSeq[key];
					}
				}
				if (seq === this.changeSeq) {
					this.prefs = normalized;
					writeCachedPreferences(normalized);
					this.theme.set(normalized.theme);
					this.theme.setPalette?.(normalized.palette);
					applyMotionPreference(normalized.motionPreference);
				}
				return normalized;
			} catch (e) {
				if (seq === this.changeSeq) {
					const rollbackPatch = { ...this.pendingRollback };
					this.pendingRollback = {};
					this.pendingImmediatePatch = {};
					this.keyChangeSeq = {};
					const rolledBack: UserPreferencesResponse = {
						...this.prefs,
						...rollbackPatch
					};
					this.prefs = rolledBack;
					writeCachedPreferences(rolledBack);
					if (rollbackPatch.theme !== undefined) {
						this.theme.set(rolledBack.theme);
					}
					if (rollbackPatch.palette !== undefined) {
						this.theme.setPalette?.(rolledBack.palette);
					}
					if (rollbackPatch.motionPreference !== undefined) {
						applyMotionPreference(rolledBack.motionPreference);
					}
					this.error = e instanceof MiruApiError ? e.detail : 'Failed to save user preferences';
					toastsStore.push({
						tone: 'error',
						title: 'Couldn’t save preferences',
						detail: this.error,
						dedupeKey: 'settings:preferences:save-error',
						inlineScope,
						action: { label: 'Open settings', href: '/settings#preferences' },
						notifyInBackground: false
					});
				}
				throw e;
			}
		});
	}

	async setTheme(nextTheme: ThemePreference): Promise<UserPreferencesResponse> {
		try {
			// Invoked from global chrome (sidebar/mobile sheet), so never suppress error toasts
			// when the user happens to be viewing `/settings#preferences`.
			return await this.updateImmediate({ theme: nextTheme }, { inlineScope: null });
		} catch {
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

	save(input: UpdateUserPreferencesRequest): Promise<UserPreferencesResponse> {
		if (this.loadFailed && this.loadedAccountId === null) {
			return Promise.reject(
				new Error(this.error ?? 'Preferences failed to load. Retry before saving.')
			);
		}
		const seq = ++this.changeSeq;
		return this.enqueueWrite(async () => {
			if (this.loadPromise) {
				await this.loadPromise.catch(() => undefined);
			}
			if (this.loadFailed && this.loadedAccountId === null) {
				throw new Error(this.error ?? 'Preferences failed to load. Retry before saving.');
			}
			this.saving = true;
			this.error = null;
			try {
				const body: UpdateUserPreferencesRequest = {
					theme: input.theme,
					...(input.palette !== undefined ? { palette: input.palette } : {}),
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
				if (seq === this.changeSeq) {
					this.prefs = normalized;
					writeCachedPreferences(normalized);
					this.theme.set(normalized.theme);
					this.theme.setPalette?.(normalized.palette);
					applyMotionPreference(normalized.motionPreference);
				}
				return normalized;
			} catch (e) {
				if (seq === this.changeSeq) {
					this.error = e instanceof MiruApiError ? e.detail : 'Failed to save user preferences';
					toastsStore.push({
						tone: 'error',
						title: 'Couldn’t save preferences',
						detail: this.error,
						dedupeKey: 'settings:preferences:save-error',
						inlineScope: 'settings:preferences',
						action: { label: 'Open settings', href: '/settings#preferences' },
						notifyInBackground: false
					});
				}
				throw e;
			} finally {
				if (seq === this.changeSeq) {
					this.saving = false;
				}
			}
		});
	}
}

export const preferencesStore = new PreferencesStore();
