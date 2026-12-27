import type {
	HeatmapRange,
	StatsRange,
	TopMediaStatDto,
	TranscodeCauseCode,
	TranscodeCausesStatsResponse,
	UserSummaryDto
} from '$api/types';
import type { ClientBreakdownDrilldown } from '$components/miru/ClientsCodecsPanel.svelte';
import {
	isCauseCompatibleWithDecisions,
	VIDEO_ONLY_CAUSES,
	type PlaybackLogRangePreset,
	type SortDirection,
	type SortField
} from '$components/miru/PlaybackLogFilterBar.svelte';
import type {
	TranscodeCauseDrilldown,
	TranscodeDecisionDrilldown
} from '$components/miru/TranscodeCausesPanel.svelte';
import {
	extractHistorySearchTokens,
	type DecisionValue,
	type MediaTypeValue
} from '$lib/historySearchShorthand';
import {
	formatCalendarDate,
	formatDateTime,
	formatHourRange,
	formatTimeZoneShortLabel,
	getZonedDateTimeParts,
	type UserDateTimePrefs
} from '$lib/format/datetime';
import { formatTranscodeCauseLabel, TRANSCODE_CAUSE_LABELS } from '$lib/format/streams';

export const HISTORY_RANGE_PRESET_DAYS: Readonly<
	Record<Exclude<PlaybackLogRangePreset, 'all' | 'custom'>, number>
> = {
	'7d': 7,
	'30d': 30,
	'90d': 90,
	'365d': 365
};

/** The direction a column starts with: newest, longest or most complete first, but titles from A to Z. */
export const HISTORY_INITIAL_SORT_DIR: Readonly<Record<SortField, SortDirection>> = {
	stopped_at: 'desc',
	title: 'asc',
	watched_duration: 'desc',
	completion_percent: 'desc'
};

export const HISTORY_SEARCH_DEBOUNCE_MS = 500;
export const HISTORY_DEFAULT_HEATMAP_RANGE: HeatmapRange = '7d';
export const HISTORY_DEFAULT_PAGE_SIZE = 25;

export type HistoryViewTab = 'log' | 'analytics';
export const VALID_HISTORY_TABS = new Set<HistoryViewTab>(['log', 'analytics']);

export const VALID_HISTORY_MEDIA_TYPES = new Set<MediaTypeValue>([
	'movie',
	'episode',
	'track',
	'clip',
	'live_tv'
]);
export const VALID_HISTORY_DECISIONS = new Set<DecisionValue>([
	'direct_play',
	'direct_stream',
	'audio_transcode',
	'transcode',
	'hw_transcode',
	'sw_transcode'
]);
export const VALID_HISTORY_LOG_RANGE_PRESETS = new Set<
	Exclude<PlaybackLogRangePreset, 'all' | 'custom'>
>(['7d', '30d', '90d', '365d']);
export const VALID_HISTORY_SORT_FIELDS = new Set<SortField>([
	'stopped_at',
	'title',
	'watched_duration',
	'completion_percent'
]);
export const VALID_HISTORY_SORT_DIRS = new Set<SortDirection>(['asc', 'desc']);
export const VALID_HISTORY_OVERVIEW_RANGES = new Set<StatsRange>(['7d', '30d', '90d']);
export const VALID_HISTORY_HEATMAP_RANGES = new Set<HeatmapRange>(['7d', '30d']);
export const VALID_HISTORY_PAGE_SIZES = new Set<number>([25, 50, 100]);

export const HISTORY_MANAGED_URL_PARAMS = [
	'tab',
	'q',
	'serverId',
	'userId',
	'mediaType',
	'decision',
	'transcodeCause',
	'player',
	'platform',
	'range',
	'from',
	'to',
	'sortBy',
	'sortDir',
	'page',
	'pageSize',
	'overviewRange',
	'heatmapRange'
] as const;

export interface HistoryFilterSnapshot {
	searchInput: string;
	q: string;
	userIds: string[];
	mediaTypes: MediaTypeValue[];
	decisions: DecisionValue[];
	rangePreset: PlaybackLogRangePreset;
	fromIso: string | null;
	toIso: string | null;
	transcodeCauses: TranscodeCauseCode[];
	playerFilters: string[];
	platformFilters: string[];
	sortBy?: SortField;
	sortDir?: SortDirection;
}

export interface HistoryDrilldownUndo {
	label: string;
	previous: HistoryFilterSnapshot;
}

export interface HistorySearchContext {
	users: ReadonlyArray<Pick<UserSummaryDto, 'id' | 'username' | 'displayName'>>;
	availablePlayers: ReadonlyArray<string>;
	availablePlatforms: ReadonlyArray<string>;
	musicEnabled: boolean;
	liveTvEnabled: boolean;
}

export interface ActiveTranscodeFilter {
	transcodeCause: TranscodeCauseCode;
	player: string | null;
	platform: string | null;
	decision: DecisionValue | '';
}

export type ReadonlySearchParamsLike = Pick<
	URLSearchParams,
	'get' | 'getAll' | 'entries' | 'has' | 'toString'
>;

export type ReadonlyUrlLike = Pick<URL, 'pathname' | 'search' | 'hash'>;

export interface HistoryFilterStateOptions {
	getDefaultStatsRange: () => StatsRange;
	getPreferencesLoaded?: () => boolean;
	getIsAdmin: () => boolean;
	getDateTimePrefs: () => UserDateTimePrefs;
	canSyncUrl?: () => boolean;
	getUrl?: () => ReadonlyUrlLike;
	replaceUrl?: (targetPath: string) => void;
	onAbortJump?: () => void;
	onDrilldownApplied?: () => void;
	now?: () => number;
}

export function normalizeOverviewRange(range: StatsRange): StatsRange {
	return range === 'all' ? '30d' : range;
}

/** Keeps Viewing Heatmap synchronized with Activity Overview up to the heatmap's 30d window cap. */
export function defaultHeatmapRangeForOverview(range: StatsRange): HeatmapRange {
	return range === '7d' ? '7d' : '30d';
}

function makeHydrationKey(canonical: string, isAdmin: boolean): string {
	return `${canonical}|${isAdmin ? '1' : '0'}`;
}

export function canonicalizeSearchParams(params: Pick<URLSearchParams, 'entries'>): string {
	const grouped = new Map<string, string[]>();
	for (const [key, value] of params.entries()) {
		const list = grouped.get(key);
		if (list) {
			list.push(value);
		} else {
			grouped.set(key, [value]);
		}
	}
	return [...grouped.keys()]
		.sort()
		.map((key) => `${key}=${grouped.get(key)!.join('\u0000')}`)
		.join('&');
}

export function toHistoryQueryParam<T extends string>(values: ReadonlyArray<T>): T | T[] | undefined {
	if (values.length === 0) return undefined;
	return values.length === 1 ? values[0] : [...values];
}

export function mergeUniqueStrings<T extends string>(
	current: ReadonlyArray<T>,
	added: ReadonlyArray<T>,
	caseInsensitive = false
): T[] {
	const next = [...current];
	for (const item of added) {
		const trimmed = item.trim() as T;
		if (!trimmed) continue;
		const exists = caseInsensitive
			? next.some((existing) => existing.toLowerCase() === trimmed.toLowerCase())
			: next.includes(trimmed);
		if (!exists) next.push(trimmed);
	}
	return next;
}

export function normalizeDistinctStrings(
	values: ReadonlyArray<string>,
	caseInsensitive = false
): string[] {
	return mergeUniqueStrings([], values, caseInsensitive);
}

export function reconcileDecisionsForCauses(
	nextCauses: ReadonlyArray<TranscodeCauseCode>,
	currentDecisions: ReadonlyArray<DecisionValue>
): DecisionValue[] {
	if (nextCauses.length === 0 || currentDecisions.length === 0) {
		return [...currentDecisions];
	}
	const allCompatible = nextCauses.every((cause) =>
		isCauseCompatibleWithDecisions(cause, currentDecisions)
	);
	if (allCompatible) return [...currentDecisions];
	const withoutDirectPlay = currentDecisions.filter((d) => d !== 'direct_play');
	if (
		withoutDirectPlay.length > 0 &&
		nextCauses.every((cause) => isCauseCompatibleWithDecisions(cause, withoutDirectPlay))
	) {
		return withoutDirectPlay;
	}
	if (nextCauses.some((cause) => VIDEO_ONLY_CAUSES.has(cause))) {
		return mergeUniqueStrings(withoutDirectPlay, ['transcode']);
	}
	return [];
}

function sameOptionalText(a?: string | null, b?: string | null): boolean {
	const left = a?.trim().toLowerCase() || null;
	const right = b?.trim().toLowerCase() || null;
	return left === right;
}

function parseIsoParam(searchParams: ReadonlySearchParamsLike, name: string): string | null {
	const raw = searchParams.get(name)?.trim();
	return raw && !Number.isNaN(Date.parse(raw)) ? raw : null;
}

function formatWindowInstant(iso: string, prefs: UserDateTimePrefs): string {
	const ms = Date.parse(iso);
	const tzLabel = formatTimeZoneShortLabel(prefs.timeZone, ms);
	return `${formatDateTime(ms, prefs)} ${tzLabel}`;
}

/**
 * One local hour (or 90m/2h DST fall-back overlap of the same local hour) reads as a date and
 * hour slot; any other window reads as its two ends.
 */
export function formatHistoryTimeWindow(
	from: string | null,
	to: string | null,
	prefs: UserDateTimePrefs
): string {
	if (from && to) {
		const startMs = Date.parse(from);
		const endMs = Date.parse(to);
		const tz = prefs.timeZone;
		const startParts = getZonedDateTimeParts(startMs, tz);
		const endParts = getZonedDateTimeParts(endMs, tz);
		const spanMs = endMs - startMs;
		const startSubMs = ((startMs % 1000) + 1000) % 1000;
		const isSingleLocalHour =
			startParts.minute === 0 &&
			startParts.second === 0 &&
			startSubMs === 0 &&
			(spanMs === 3_600_000 - 1 || spanMs === 5_400_000 - 1 || spanMs === 7_200_000 - 1) &&
			startParts.year === endParts.year &&
			startParts.month === endParts.month &&
			startParts.day === endParts.day &&
			startParts.hour === endParts.hour &&
			endParts.minute === 59 &&
			endParts.second === 59;
		if (isSingleLocalHour) {
			const isoDate = `${startParts.year}-${String(startParts.month).padStart(2, '0')}-${String(startParts.day).padStart(2, '0')}`;
			const date = formatCalendarDate(isoDate, prefs.dateFormat);
			const hourSlot = formatHourRange(startParts.hour, startParts.hour, prefs.timeFormat);
			const tzLabel = formatTimeZoneShortLabel(tz, startMs);
			return `${date} · ${hourSlot} ${tzLabel}`;
		}
		return `${formatWindowInstant(from, prefs)} – ${formatWindowInstant(to, prefs)}`;
	}
	if (from) return `since ${formatWindowInstant(from, prefs)}`;
	return to ? `until ${formatWindowInstant(to, prefs)}` : '';
}

export class HistoryFilterState {
	activeTab = $state<HistoryViewTab>('log');
	pageNum = $state(1);
	pageSize = $state(HISTORY_DEFAULT_PAGE_SIZE);
	searchInput = $state('');
	q = $state('');
	selectedServerId = $state<string | null>(null);
	userIds = $state<string[]>([]);
	mediaTypes = $state<MediaTypeValue[]>([]);
	decisions = $state<DecisionValue[]>([]);
	// Plays stopped within these inclusive ISO-8601 bounds, e.g. a range preset, analytics drill-down, or heatmap hour
	rangePreset = $state<PlaybackLogRangePreset>('all');
	fromIso = $state<string | null>(null);
	toIso = $state<string | null>(null);
	transcodeCauses = $state<TranscodeCauseCode[]>([]);
	playerFilters = $state<string[]>([]);
	platformFilters = $state<string[]>([]);
	sortBy = $state<SortField>('stopped_at');
	sortDir = $state<SortDirection>('desc');
	drilldownUndo = $state<HistoryDrilldownUndo | null>(null);
	reconciliationNotice = $state<string | null>(null);

	jumpDate = $state('');
	jumpingToDate = $state(false);
	jumpStatus = $state<string | null>(null);
	jumpError = $state<string | null>(null);
	highlightedJumpDate = $state<string | null>(null);

	private readonly options: HistoryFilterStateOptions;
	private readonly normalizedDefaultRange = $derived.by(() =>
		normalizeOverviewRange(this.options.getDefaultStatsRange())
	);
	// Explicit URL `?overviewRange=...` or range changes made before async preferences resolve are
	// preserved across initial preference hydration; post-load user picks write to a writable
	// `$derived` anchored on `normalizedDefaultRange` so `'all' <-> '30d'` preserves overrides while
	// genuine preference changes reset cleanly without resurrecting stale overrides.
	private explicitOverviewRange = $state<StatsRange | null>(null);
	private postLoadOverviewRange = $derived<StatsRange>(this.normalizedDefaultRange);
	private explicitHeatmapRange = $state<HeatmapRange | null>(null);

	private debounceTimer: ReturnType<typeof setTimeout> | null = null;
	private urlHydrated = false;
	private lastHydratedKey: string | null = null;
	private lastSyncedHydrationKey: string | null = null;

	constructor(options: HistoryFilterStateOptions) {
		this.options = options;
	}

	private nowMs(): number {
		return this.options.now ? this.options.now() : Date.now();
	}

	private isPreferencesLoaded(): boolean {
		return this.options.getPreferencesLoaded ? this.options.getPreferencesLoaded() : true;
	}

	get defaultOverviewRange(): StatsRange {
		return this.normalizedDefaultRange;
	}

	readonly overviewRange = $derived<StatsRange>(
		this.explicitOverviewRange ?? this.postLoadOverviewRange
	);

	readonly defaultHeatmapRange = $derived<HeatmapRange>(
		defaultHeatmapRangeForOverview(this.overviewRange)
	);

	readonly heatmapRange = $derived<HeatmapRange>(
		this.explicitHeatmapRange ?? this.defaultHeatmapRange
	);

	get customWindowLabel(): string | null {
		return this.rangePreset === 'custom' && (this.fromIso || this.toIso)
			? formatHistoryTimeWindow(this.fromIso, this.toIso, this.options.getDateTimePrefs())
			: null;
	}

	// The text as typed, so that Reset is there before the search is applied and for blank searches too
	readonly hasActiveFilters = $derived(
		Boolean(
			this.searchInput ||
				this.q ||
				this.userIds.length > 0 ||
				this.mediaTypes.length > 0 ||
				this.decisions.length > 0 ||
				this.fromIso ||
				this.toIso ||
				this.transcodeCauses.length > 0 ||
				this.playerFilters.length > 0 ||
				this.platformFilters.length > 0
		)
	);

	readonly canClearFilters = $derived(
		this.hasActiveFilters || Boolean(this.jumpDate || this.jumpStatus)
	);

	readonly activeTranscodeFilter = $derived<ActiveTranscodeFilter | null>(
		this.transcodeCauses.length === 1
			? {
					transcodeCause: this.transcodeCauses[0],
					player: this.playerFilters.length === 1 ? this.playerFilters[0] : null,
					platform: this.platformFilters.length === 1 ? this.platformFilters[0] : null,
					decision: this.decisions.length === 1 ? this.decisions[0] : ''
				}
			: null
	);

	readonly activeDecisionFilter = $derived<'hw_transcode' | 'sw_transcode' | null>(
		this.transcodeCauses.length === 0 &&
			this.decisions.length === 1 &&
			(this.decisions[0] === 'hw_transcode' || this.decisions[0] === 'sw_transcode')
			? this.decisions[0]
			: null
	);

	private clearDebounce() {
		if (this.debounceTimer !== null) {
			clearTimeout(this.debounceTimer);
			this.debounceTimer = null;
		}
	}

	clearJumpHighlight() {
		this.highlightedJumpDate = null;
	}

	triggerJumpHighlight(isoDate: string) {
		this.highlightedJumpDate = isoDate;
	}

	dispose() {
		this.clearDebounce();
		this.clearJumpHighlight();
	}

	setTab(next: HistoryViewTab) {
		if (this.activeTab === next) return;
		this.activeTab = next;
		this.syncUrl();
	}

	setOverviewRange(next: StatsRange) {
		const normalized = normalizeOverviewRange(next);
		if (!this.isPreferencesLoaded()) {
			this.explicitOverviewRange = normalized;
		} else {
			this.explicitOverviewRange = null;
			this.postLoadOverviewRange = normalized;
		}
		// Keep Viewing Heatmap synchronized with Activity Overview (capped at 30d)
		this.explicitHeatmapRange = null;
		this.syncUrl();
	}

	setHeatmapRange(next: HeatmapRange) {
		if (this.heatmapRange === next) return;
		this.explicitHeatmapRange = next === this.defaultHeatmapRange ? null : next;
		this.syncUrl();
	}

	setServerId(serverId: string | null) {
		this.selectedServerId = serverId;
		this.userIds = [];
		this.jumpStatus = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	clearServerScope() {
		this.setServerId(null);
	}

	setUsers(next: ReadonlyArray<string>) {
		this.userIds = [...next];
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setMediaTypes(next: ReadonlyArray<MediaTypeValue>) {
		this.mediaTypes = [...next];
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setDecisions(next: ReadonlyArray<DecisionValue>) {
		this.decisions = [...next];
		this.transcodeCauses = this.transcodeCauses.filter((cause) =>
			isCauseCompatibleWithDecisions(cause, next)
		);
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setTranscodeCauses(next: ReadonlyArray<TranscodeCauseCode>) {
		const prevDecisions = [...this.decisions];
		const nextDecisions = next.length > 0 ? reconcileDecisionsForCauses(next, prevDecisions) : prevDecisions;
		const decisionsChanged =
			nextDecisions.length !== prevDecisions.length ||
			nextDecisions.some((dec, idx) => dec !== prevDecisions[idx]);

		if (decisionsChanged) {
			const hadDirectPlay = prevDecisions.includes('direct_play') && !nextDecisions.includes('direct_play');
			this.drilldownUndo = {
				label: 'Transcode Cause',
				previous: this.captureFilterSnapshot()
			};
			this.reconciliationNotice = hadDirectPlay
				? 'Cleared incompatible Direct Play filter for the selected transcode cause.'
				: 'Updated stream decision filter to match the selected transcode cause.';
		} else {
			this.drilldownUndo = null;
			this.reconciliationNotice = null;
		}

		this.transcodeCauses = [...next];
		this.decisions = nextDecisions;
		this.jumpStatus = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	dismissReconciliationNotice() {
		this.reconciliationNotice = null;
	}

	setPlayers(next: ReadonlyArray<string>) {
		this.playerFilters = normalizeDistinctStrings(next, true);
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setPlatforms(next: ReadonlyArray<string>) {
		this.platformFilters = normalizeDistinctStrings(next, true);
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setRangePreset(preset: Exclude<PlaybackLogRangePreset, 'custom'>) {
		this.options.onAbortJump?.();
		this.jumpingToDate = false;
		this.clearJumpHighlight();
		this.jumpDate = '';
		this.jumpStatus = null;
		this.jumpError = null;
		this.drilldownUndo = null;
		this.rangePreset = preset;
		if (preset === 'all') {
			this.fromIso = null;
			this.toIso = null;
		} else {
			const days = HISTORY_RANGE_PRESET_DAYS[preset];
			this.fromIso = new Date(this.nowMs() - days * 86_400_000).toISOString();
			this.toIso = null;
		}
		this.pageNum = 1;
		this.syncUrl();
	}

	applyCustomRange(window: { from: string | null; to: string | null }) {
		this.options.onAbortJump?.();
		this.jumpingToDate = false;
		this.clearJumpHighlight();
		this.jumpDate = '';
		this.jumpStatus = null;
		this.jumpError = null;
		this.drilldownUndo = null;
		this.rangePreset = 'custom';
		this.fromIso = window.from;
		this.toIso = window.to;
		this.pageNum = 1;
		this.syncUrl();
	}

	clearTimeWindow() {
		this.rangePreset = 'all';
		this.fromIso = null;
		this.toIso = null;
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	private applySearchShorthand(
		raw: string,
		mode: 'typing' | 'commit',
		ctx: HistorySearchContext
	): boolean {
		const parsed = extractHistorySearchTokens(raw, {
			mode,
			allowUserFilter: this.options.getIsAdmin(),
			users: ctx.users,
			availablePlayers: ctx.availablePlayers,
			availablePlatforms: ctx.availablePlatforms,
			musicEnabled: ctx.musicEnabled,
			liveTvEnabled: ctx.liveTvEnabled
		});
		if (!parsed.hasPromotion) return false;

		this.clearDebounce();
		const { promoted } = parsed;
		if (promoted.userIds.length > 0) {
			this.userIds = mergeUniqueStrings(this.userIds, promoted.userIds);
		}
		if (promoted.mediaTypes.length > 0) {
			this.mediaTypes = mergeUniqueStrings(this.mediaTypes, promoted.mediaTypes);
		}
		let nextDecisions = this.decisions;
		if (promoted.decisions.length > 0) {
			nextDecisions = mergeUniqueStrings(this.decisions, promoted.decisions);
		}
		let nextCauses = this.transcodeCauses;
		if (promoted.transcodeCauses.length > 0) {
			nextCauses = mergeUniqueStrings(this.transcodeCauses, promoted.transcodeCauses);
			nextDecisions = reconcileDecisionsForCauses(nextCauses, nextDecisions);
		} else if (promoted.decisions.length > 0) {
			nextCauses = nextCauses.filter((cause) =>
				isCauseCompatibleWithDecisions(cause, nextDecisions)
			);
		}
		this.decisions = nextDecisions;
		this.transcodeCauses = nextCauses;
		if (promoted.players.length > 0) {
			this.playerFilters = mergeUniqueStrings(this.playerFilters, promoted.players, true);
		}
		if (promoted.platforms.length > 0) {
			this.platformFilters = mergeUniqueStrings(this.platformFilters, promoted.platforms, true);
		}
		this.searchInput = parsed.remainingText;
		this.q = parsed.remainingText.trim();
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
		return true;
	}

	onSearchInput(val: string, ctx: HistorySearchContext) {
		if (this.applySearchShorthand(val, 'typing', ctx)) return;
		this.searchInput = val;
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.clearJumpHighlight();
		this.clearDebounce();
		this.debounceTimer = setTimeout(() => {
			this.debounceTimer = null;
			this.q = val.trim();
			this.pageNum = 1;
			this.syncUrl();
		}, HISTORY_SEARCH_DEBOUNCE_MS);
	}

	onSearchCommit(ctx: HistorySearchContext) {
		this.clearDebounce();
		if (this.applySearchShorthand(this.searchInput, 'commit', ctx)) return;
		this.q = this.searchInput.trim();
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	clearSearch() {
		this.clearDebounce();
		this.searchInput = '';
		this.q = '';
		this.jumpStatus = null;
		this.drilldownUndo = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	sortByField(field: SortField) {
		if (this.sortBy === field) {
			this.sortDir = this.sortDir === 'desc' ? 'asc' : 'desc';
		} else {
			this.sortBy = field;
			this.sortDir = HISTORY_INITIAL_SORT_DIR[field];
		}
		this.jumpStatus = null;
		this.clearJumpHighlight();
		this.pageNum = 1;
		this.syncUrl();
	}

	setPage(target: number) {
		const next = Math.max(1, Math.floor(target));
		this.pageNum = next;
		this.jumpStatus = null;
		this.clearJumpHighlight();
		this.syncUrl();
	}

	clampPage(totalPages: number) {
		if (totalPages > 0 && this.pageNum > totalPages) {
			this.pageNum = totalPages;
			this.syncUrl();
		}
	}

	setPageSize(size: number): boolean {
		if (!VALID_HISTORY_PAGE_SIZES.has(size) || size === this.pageSize) return false;
		this.pageSize = size;
		this.pageNum = 1;
		this.jumpStatus = null;
		this.clearJumpHighlight();
		this.syncUrl();
		return true;
	}

	captureFilterSnapshot(): HistoryFilterSnapshot {
		return {
			searchInput: this.searchInput,
			q: this.q,
			userIds: [...this.userIds],
			mediaTypes: [...this.mediaTypes],
			decisions: [...this.decisions],
			rangePreset: this.rangePreset,
			fromIso: this.fromIso,
			toIso: this.toIso,
			transcodeCauses: [...this.transcodeCauses],
			playerFilters: [...this.playerFilters],
			platformFilters: [...this.platformFilters],
			sortBy: this.sortBy,
			sortDir: this.sortDir
		};
	}

	restoreFilterSnapshot(snapshot: HistoryFilterSnapshot) {
		this.clearDebounce();
		this.options.onAbortJump?.();
		this.jumpingToDate = false;
		this.clearJumpHighlight();
		this.searchInput = snapshot.searchInput;
		this.q = snapshot.q;
		this.userIds = [...snapshot.userIds];
		this.mediaTypes = [...snapshot.mediaTypes];
		this.decisions = [...snapshot.decisions];
		this.rangePreset = snapshot.rangePreset;
		this.fromIso = snapshot.fromIso;
		this.toIso = snapshot.toIso;
		this.transcodeCauses = [...snapshot.transcodeCauses];
		this.playerFilters = [...snapshot.playerFilters];
		this.platformFilters = [...snapshot.platformFilters];
		if (snapshot.sortBy) this.sortBy = snapshot.sortBy;
		if (snapshot.sortDir) this.sortDir = snapshot.sortDir;
		this.jumpDate = '';
		this.jumpStatus = null;
		this.jumpError = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
	}

	private recordDrilldownUndo(label: string) {
		if (this.hasActiveFilters) {
			this.drilldownUndo = { label, previous: this.captureFilterSnapshot() };
		} else {
			this.drilldownUndo = null;
		}
	}

	undoDrilldown() {
		if (!this.drilldownUndo) return;
		this.restoreFilterSnapshot(this.drilldownUndo.previous);
	}

	dismissDrilldownUndo() {
		this.drilldownUndo = null;
	}

	clearFilters() {
		this.clearDebounce();
		this.options.onAbortJump?.();
		this.jumpingToDate = false;
		this.clearJumpHighlight();
		this.searchInput = '';
		this.q = '';
		this.userIds = [];
		this.mediaTypes = [];
		this.decisions = [];
		this.rangePreset = 'all';
		this.fromIso = null;
		this.toIso = null;
		this.transcodeCauses = [];
		this.playerFilters = [];
		this.platformFilters = [];
		this.jumpDate = '';
		this.jumpStatus = null;
		this.jumpError = null;
		this.drilldownUndo = null;
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
	}

	private applyDrilldownRange(
		range?: TranscodeCausesStatsResponse['range'] | null,
		fromMs?: number | null
	) {
		this.fromIso = fromMs != null ? new Date(fromMs).toISOString() : null;
		this.toIso = null;
		if (fromMs != null && range && range !== 'all' && range !== '1d') {
			this.rangePreset = range;
		} else if (fromMs != null) {
			this.rangePreset = 'custom';
		} else {
			this.rangePreset = 'all';
		}
	}

	private resetBeforeDrilldown() {
		this.clearDebounce();
		this.options.onAbortJump?.();
		this.jumpingToDate = false;
		this.clearJumpHighlight();
		this.searchInput = '';
		this.q = '';
		this.userIds = [];
		this.mediaTypes = [];
		this.jumpDate = '';
		this.jumpStatus = null;
		this.jumpError = null;
	}

	applyTranscodeCauseDrilldown(target: TranscodeCauseDrilldown) {
		const nextPlayer = target.player?.trim() || null;
		const rawPlatform = target.platform?.trim() || null;
		const nextPlatform =
			rawPlatform && (!nextPlayer || rawPlatform.toLowerCase() !== nextPlayer.toLowerCase())
				? rawPlatform
				: null;
		const expectedDecision = target.scope === 'video_transcode' ? 'transcode' : '';
		const active = this.activeTranscodeFilter;
		const isAlreadyActive =
			active !== null &&
			active.transcodeCause === target.transcodeCause &&
			sameOptionalText(active.player, nextPlayer) &&
			sameOptionalText(active.platform, nextPlatform) &&
			(target.scope === 'video_transcode'
				? active.decision === expectedDecision
				: active.decision !== 'direct_play');

		if (isAlreadyActive) {
			this.transcodeCauses = [];
			this.decisions = [];
			this.playerFilters = [];
			this.platformFilters = [];
			this.rangePreset = 'all';
			this.fromIso = null;
			this.toIso = null;
			this.drilldownUndo = null;
			this.jumpStatus = null;
			this.clearJumpHighlight();
			this.pageNum = 1;
			this.syncUrl();
			return;
		}

		const labelParts = [formatTranscodeCauseLabel(target.transcodeCause)];
		if (nextPlayer) labelParts.push(nextPlayer);
		this.recordDrilldownUndo(labelParts.join(' · '));

		this.resetBeforeDrilldown();
		this.decisions = target.scope === 'video_transcode' ? ['transcode'] : [];
		this.transcodeCauses = [target.transcodeCause];
		this.playerFilters = nextPlayer ? [nextPlayer] : [];
		this.platformFilters = nextPlatform ? [nextPlatform] : [];
		this.applyDrilldownRange(target.range, target.fromMs);
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyTranscodeDecisionDrilldown(target: TranscodeDecisionDrilldown) {
		if (this.activeDecisionFilter === target.decision) {
			this.decisions = [];
			this.rangePreset = 'all';
			this.fromIso = null;
			this.toIso = null;
			this.drilldownUndo = null;
			this.reconciliationNotice = null;
			this.jumpStatus = null;
			this.clearJumpHighlight();
			this.pageNum = 1;
			this.syncUrl();
			return;
		}

		this.recordDrilldownUndo(
			target.decision === 'hw_transcode' ? 'HW Transcode' : 'SW Transcode'
		);

		this.resetBeforeDrilldown();
		this.decisions = [target.decision];
		this.transcodeCauses = [];
		this.playerFilters = [];
		this.platformFilters = [];
		this.applyDrilldownRange(target.range, target.fromMs);
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyPlayerDrilldown(target: ClientBreakdownDrilldown) {
		const name = target.name.trim();
		if (!name) return;
		this.recordDrilldownUndo(`Player: ${name}`);

		this.resetBeforeDrilldown();
		this.decisions = [];
		this.transcodeCauses = [];
		this.playerFilters = [name];
		this.platformFilters = [];
		this.applyDrilldownRange(target.range, target.fromMs);
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyPlatformDrilldown(target: ClientBreakdownDrilldown) {
		const name = target.name.trim();
		if (!name) return;
		this.recordDrilldownUndo(`Platform: ${name}`);

		this.resetBeforeDrilldown();
		this.decisions = [];
		this.transcodeCauses = [];
		this.playerFilters = [];
		this.platformFilters = [name];
		this.applyDrilldownRange(target.range, target.fromMs);
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyWindowDrilldown(window: { from: string; to: string }, fallbackLabel: string) {
		const label =
			formatHistoryTimeWindow(window.from, window.to, this.options.getDateTimePrefs()) ||
			fallbackLabel;
		this.recordDrilldownUndo(label);

		this.resetBeforeDrilldown();
		this.decisions = [];
		this.transcodeCauses = [];
		this.playerFilters = [];
		this.platformFilters = [];
		this.rangePreset = 'custom';
		this.fromIso = window.from;
		this.toIso = window.to;
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyChannelDrilldown(channel: TopMediaStatDto, range: StatsRange) {
		const channelTitle = channel.title.trim();
		if (!channelTitle) return;
		this.recordDrilldownUndo(`Channel: ${channelTitle}`);

		this.resetBeforeDrilldown();
		this.searchInput = channelTitle;
		this.q = channelTitle;
		this.mediaTypes = ['live_tv'];
		this.decisions = [];
		this.transcodeCauses = [];
		this.playerFilters = [];
		this.platformFilters = [];
		if (range !== 'all' && range in HISTORY_RANGE_PRESET_DAYS) {
			const preset = range as Exclude<PlaybackLogRangePreset, 'all' | 'custom'>;
			this.rangePreset = preset;
			this.fromIso = new Date(
				this.nowMs() - HISTORY_RANGE_PRESET_DAYS[preset] * 86_400_000
			).toISOString();
			this.toIso = null;
		} else {
			this.rangePreset = 'all';
			this.fromIso = null;
			this.toIso = null;
		}
		this.activeTab = 'log';
		this.reconciliationNotice = null;
		this.pageNum = 1;
		this.syncUrl();
		this.options.onDrilldownApplied?.();
	}

	applyDateJumpResult(result: {
		targetSortDir: SortDirection;
		targetPage: number;
		status: string;
		highlightIsoDate: string | null;
		undoLabel?: string | null;
	}) {
		const hadTimeWindow = Boolean(this.fromIso || this.toIso);
		const hadCustomSort = this.sortBy !== 'stopped_at';
		if (result.undoLabel && (hadTimeWindow || hadCustomSort)) {
			this.drilldownUndo = {
				label: result.undoLabel,
				previous: this.captureFilterSnapshot()
			};
		}
		this.rangePreset = 'all';
		this.fromIso = null;
		this.toIso = null;
		this.sortBy = 'stopped_at';
		this.sortDir = result.targetSortDir;
		this.pageNum = result.targetPage;
		if (result.highlightIsoDate) {
			this.triggerJumpHighlight(result.highlightIsoDate);
		} else {
			this.clearJumpHighlight();
		}
		this.jumpStatus = result.status;
		this.reconciliationNotice = null;
		this.syncUrl();
	}

	buildManagedSearchParams(baseSearch: string, isAdmin: boolean): URLSearchParams {
		const nextParams = new URLSearchParams(baseSearch);
		for (const key of HISTORY_MANAGED_URL_PARAMS) {
			nextParams.delete(key);
		}
		if (this.activeTab === 'analytics') {
			nextParams.set('tab', 'analytics');
		}
		if (this.q) nextParams.set('q', this.q);
		if (this.selectedServerId) nextParams.set('serverId', this.selectedServerId);
		if (isAdmin) {
			for (const id of this.userIds) nextParams.append('userId', id);
		}
		for (const type of this.mediaTypes) nextParams.append('mediaType', type);
		for (const dec of this.decisions) nextParams.append('decision', dec);
		for (const cause of this.transcodeCauses) nextParams.append('transcodeCause', cause);
		for (const player of this.playerFilters) nextParams.append('player', player);
		for (const platform of this.platformFilters) nextParams.append('platform', platform);
		if (this.rangePreset !== 'all' && this.rangePreset !== 'custom') {
			nextParams.set('range', this.rangePreset);
		} else if (this.rangePreset === 'custom') {
			if (this.fromIso) nextParams.set('from', this.fromIso);
			if (this.toIso) nextParams.set('to', this.toIso);
		}
		if (this.sortBy !== 'stopped_at') {
			nextParams.set('sortBy', this.sortBy);
			nextParams.set('sortDir', this.sortDir);
		} else if (this.sortDir !== 'desc') {
			nextParams.set('sortDir', this.sortDir);
		}
		if (this.pageNum > 1) {
			nextParams.set('page', String(this.pageNum));
		}
		if (this.pageSize !== HISTORY_DEFAULT_PAGE_SIZE) {
			nextParams.set('pageSize', String(this.pageSize));
		}
		if (this.overviewRange !== this.defaultOverviewRange) {
			nextParams.set('overviewRange', this.overviewRange);
		}
		if (this.heatmapRange !== this.defaultHeatmapRange) {
			nextParams.set('heatmapRange', this.heatmapRange);
		}
		return nextParams;
	}

	/**
	 * Explicit unidirectional URL writer invoked directly by user-driven state mutations
	 * instead of a reactive bidirectional `$effect` loop.
	 */
	syncUrl() {
		if (!this.urlHydrated) return;
		if (this.options.canSyncUrl && !this.options.canSyncUrl()) return;
		if (!this.options.getUrl || !this.options.replaceUrl) return;
		const currentUrl = this.options.getUrl();
		const isAdmin = this.options.getIsAdmin();
		const nextParams = this.buildManagedSearchParams(currentUrl.search, isAdmin);
		const nextCanonical = canonicalizeSearchParams(nextParams);
		const nextKey = makeHydrationKey(nextCanonical, isAdmin);
		if (nextKey === this.lastSyncedHydrationKey) return;
		this.lastSyncedHydrationKey = nextKey;
		const qs = nextParams.toString();
		const targetPath = `${currentUrl.pathname}${qs ? `?${qs}` : ''}${currentUrl.hash}`;
		this.options.replaceUrl(targetPath);
	}

	/**
	 * Records an out-of-band URL mutation (e.g. stripping `?media=`) so the incoming navigation
	 * observer does not needlessly re-hydrate.
	 */
	recordExternalUrlSync(searchParams: ReadonlySearchParamsLike) {
		const key = makeHydrationKey(
			canonicalizeSearchParams(searchParams),
			this.options.getIsAdmin()
		);
		this.lastSyncedHydrationKey = key;
		this.lastHydratedKey = key;
	}

	/**
	 * Hydrates state from an incoming URL (initial load or SvelteKit navigation).
	 * No-ops when the incoming query string and admin scope match the last URL this controller wrote.
	 */
	hydrateFromUrl(searchParams: ReadonlySearchParamsLike, isAdmin: boolean): { jumpToLog: boolean } {
		const incomingCanonical = canonicalizeSearchParams(searchParams);
		const hydrationKey = makeHydrationKey(incomingCanonical, isAdmin);

		if (
			this.urlHydrated &&
			(hydrationKey === this.lastHydratedKey || hydrationKey === this.lastSyncedHydrationKey)
		) {
			this.lastHydratedKey = hydrationKey;
			return { jumpToLog: false };
		}

		this.clearDebounce();
		const isSubsequentNavigation = this.urlHydrated;
		this.urlHydrated = true;
		this.lastHydratedKey = hydrationKey;
		this.lastSyncedHydrationKey = hydrationKey;

		let jumpToLog = false;

		const paramFrom = parseIsoParam(searchParams, 'from');
		const paramTo = parseIsoParam(searchParams, 'to');
		const rawRange = searchParams.get('range')?.trim().toLowerCase() ?? '';
		const paramRange = VALID_HISTORY_LOG_RANGE_PRESETS.has(
			rawRange as Exclude<PlaybackLogRangePreset, 'all' | 'custom'>
		)
			? (rawRange as Exclude<PlaybackLogRangePreset, 'all' | 'custom'>)
			: null;
		if (paramFrom || paramTo) {
			this.rangePreset = 'custom';
			this.fromIso = paramFrom;
			this.toIso = paramTo;
			jumpToLog = true;
		} else if (paramRange) {
			this.rangePreset = paramRange;
			this.fromIso = new Date(
				this.nowMs() - HISTORY_RANGE_PRESET_DAYS[paramRange] * 86_400_000
			).toISOString();
			this.toIso = null;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.rangePreset = 'all';
			this.fromIso = null;
			this.toIso = null;
		}

		const paramQ = searchParams.get('q')?.trim() ?? '';
		if (paramQ) {
			this.searchInput = paramQ;
			this.q = paramQ;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.searchInput = '';
			this.q = '';
		}

		const paramUserIds = normalizeDistinctStrings(searchParams.getAll('userId'));
		if (paramUserIds.length > 0 && isAdmin) {
			this.userIds = paramUserIds;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.userIds = [];
		}

		const paramMediaTypes = normalizeDistinctStrings(
			searchParams.getAll('mediaType').map((v) => v.trim().toLowerCase())
		).filter((v): v is MediaTypeValue => VALID_HISTORY_MEDIA_TYPES.has(v as MediaTypeValue));
		if (paramMediaTypes.length > 0) {
			this.mediaTypes = paramMediaTypes;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.mediaTypes = [];
		}

		const paramDecisions = normalizeDistinctStrings(
			searchParams.getAll('decision').map((v) => v.trim().toLowerCase())
		).filter((v): v is DecisionValue => VALID_HISTORY_DECISIONS.has(v as DecisionValue));
		let nextDecisions: DecisionValue[] = isSubsequentNavigation ? [] : this.decisions;
		if (paramDecisions.length > 0) {
			nextDecisions = paramDecisions;
			jumpToLog = true;
		}

		const paramCauses = normalizeDistinctStrings(
			searchParams.getAll('transcodeCause').map((v) => v.trim().toLowerCase())
		).filter((v): v is TranscodeCauseCode => v in TRANSCODE_CAUSE_LABELS);
		if (paramCauses.length > 0) {
			this.transcodeCauses = paramCauses;
			nextDecisions = reconcileDecisionsForCauses(paramCauses, nextDecisions);
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.transcodeCauses = [];
		} else if (paramDecisions.length > 0) {
			this.transcodeCauses = this.transcodeCauses.filter((cause) =>
				isCauseCompatibleWithDecisions(cause, nextDecisions)
			);
		}
		this.decisions = nextDecisions;

		const paramServerId = searchParams.get('serverId')?.trim() || null;
		if (paramServerId) {
			this.selectedServerId = paramServerId;
		} else if (isSubsequentNavigation) {
			this.selectedServerId = null;
		}

		const paramPlayers = normalizeDistinctStrings(searchParams.getAll('player'), true);
		if (paramPlayers.length > 0) {
			this.playerFilters = paramPlayers;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.playerFilters = [];
		}

		const paramPlatforms = normalizeDistinctStrings(searchParams.getAll('platform'), true);
		if (paramPlatforms.length > 0) {
			this.platformFilters = paramPlatforms;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			this.platformFilters = [];
		}

		const rawSortBy = searchParams.get('sortBy')?.trim().toLowerCase() ?? '';
		const parsedSortBy = VALID_HISTORY_SORT_FIELDS.has(rawSortBy as SortField)
			? (rawSortBy as SortField)
			: null;
		const rawSortDir = searchParams.get('sortDir')?.trim().toLowerCase() ?? '';
		const parsedSortDir = VALID_HISTORY_SORT_DIRS.has(rawSortDir as SortDirection)
			? (rawSortDir as SortDirection)
			: null;
		if (parsedSortBy) {
			this.sortBy = parsedSortBy;
			this.sortDir = parsedSortDir ?? HISTORY_INITIAL_SORT_DIR[parsedSortBy];
		} else if (parsedSortDir) {
			this.sortBy = 'stopped_at';
			this.sortDir = parsedSortDir;
		} else if (isSubsequentNavigation) {
			this.sortBy = 'stopped_at';
			this.sortDir = 'desc';
		}

		const rawPage = searchParams.get('page')?.trim() ?? '';
		const parsedPage = /^\d+$/.test(rawPage) ? Number.parseInt(rawPage, 10) : NaN;
		this.pageNum = Number.isFinite(parsedPage) && parsedPage >= 1 ? parsedPage : 1;

		const rawPageSize = searchParams.get('pageSize')?.trim() ?? '';
		const parsedPageSize = /^\d+$/.test(rawPageSize) ? Number.parseInt(rawPageSize, 10) : NaN;
		if (VALID_HISTORY_PAGE_SIZES.has(parsedPageSize)) {
			this.pageSize = parsedPageSize;
		} else if (isSubsequentNavigation) {
			this.pageSize = HISTORY_DEFAULT_PAGE_SIZE;
		}

		const rawOverviewRange = searchParams.get('overviewRange')?.trim().toLowerCase() ?? '';
		if (VALID_HISTORY_OVERVIEW_RANGES.has(rawOverviewRange as StatsRange)) {
			this.explicitOverviewRange = normalizeOverviewRange(rawOverviewRange as StatsRange);
		} else if (isSubsequentNavigation) {
			this.explicitOverviewRange = null;
			this.postLoadOverviewRange = this.normalizedDefaultRange;
		}

		const rawHeatmapRange = searchParams.get('heatmapRange')?.trim().toLowerCase() ?? '';
		if (VALID_HISTORY_HEATMAP_RANGES.has(rawHeatmapRange as HeatmapRange)) {
			this.explicitHeatmapRange = rawHeatmapRange as HeatmapRange;
		} else if (isSubsequentNavigation) {
			this.explicitHeatmapRange = null;
		}

		const rawTab = searchParams.get('tab')?.trim().toLowerCase() ?? '';
		if (VALID_HISTORY_TABS.has(rawTab as HistoryViewTab)) {
			this.activeTab = rawTab as HistoryViewTab;
		} else if (jumpToLog) {
			this.activeTab = 'log';
		} else if (
			VALID_HISTORY_OVERVIEW_RANGES.has(rawOverviewRange as StatsRange) ||
			VALID_HISTORY_HEATMAP_RANGES.has(rawHeatmapRange as HeatmapRange)
		) {
			this.activeTab = 'analytics';
		} else if (isSubsequentNavigation) {
			this.activeTab = 'log';
		}

		return { jumpToLog };
	}
}
