import type { TranscodeCauseCode, UserSummaryDto } from '$api/types';

export type MediaTypeValue = 'movie' | 'episode' | 'track' | 'clip' | 'live_tv';
export type DecisionValue =
	| 'direct_play'
	| 'direct_stream'
	| 'audio_transcode'
	| 'transcode'
	| 'hw_transcode'
	| 'sw_transcode';

export interface HistorySearchPromotion {
	userIds: string[];
	mediaTypes: MediaTypeValue[];
	decisions: DecisionValue[];
	transcodeCauses: TranscodeCauseCode[];
	players: string[];
	platforms: string[];
}

export interface SearchTokenSuggestion {
	/** Concise button label, e.g. `decision:sw`. */
	label: string;
	/** Replacement token inserted into search input, e.g. `decision:sw `. */
	token: string;
}

export interface UnrecognizedSearchToken {
	/** Raw token text typed by the user, e.g. `decision:bogus` or `user:nobody`. */
	token: string;
	/** Normalized facet key (e.g. `decision`, `type`, `cause`, `user`). */
	key: string;
	/** Unrecognized value(s) within the token. */
	values: string[];
	/** Actionable hint naming valid options for this facet. */
	hint: string;
	/** Clickable replacement token suggestions using short aliases. */
	suggestions: SearchTokenSuggestion[];
}

export interface HistorySearchParseOptions {
	mode: 'typing' | 'live' | 'commit';
	allowUserFilter: boolean;
	users: ReadonlyArray<Pick<UserSummaryDto, 'id' | 'username' | 'displayName'>>;
	availablePlayers: ReadonlyArray<string>;
	availablePlatforms: ReadonlyArray<string>;
	musicEnabled?: boolean;
	liveTvEnabled?: boolean;
}

export interface HistorySearchParseResult {
	promoted: HistorySearchPromotion;
	hasPromotion: boolean;
	/** True when a recognized closed-set facet token cannot match any known value (e.g. `user:nobody`). */
	impossibleMatch: boolean;
	/** Unrecognized closed-set facet tokens surfaced as inline diagnostic hints. */
	unrecognizedTokens: UnrecognizedSearchToken[];
	remainingText: string;
}

const MIN_PARTIAL_MATCH_LEN = 2;

function buildMediaTypeHint(musicEnabled: boolean, liveTvEnabled: boolean): string {
	const types: string[] = ['movie', 'episode'];
	if (musicEnabled) types.push('track');
	types.push('clip');
	if (liveTvEnabled) types.push('live_tv');
	const last = types.pop()!;
	return `Try ${types.join(', ')}, or ${last}`;
}

function buildMediaTypeSuggestions(
	rawKey: string,
	musicEnabled: boolean,
	liveTvEnabled: boolean
): SearchTokenSuggestion[] {
	const prefix = rawKey || 'type';
	const values: string[] = ['movie', 'episode'];
	if (musicEnabled) values.push('track');
	values.push('clip');
	if (liveTvEnabled) values.push('live_tv');
	return values.map((v) => ({ label: `${prefix}:${v}`, token: `${prefix}:${v} ` }));
}

function buildClosedSetSuggestions(
	facetKey: 'decision' | 'mediaType' | 'transcodeCause' | 'user',
	rawKey: string,
	options: {
		musicEnabled: boolean;
		liveTvEnabled: boolean;
		users: ReadonlyArray<Pick<UserSummaryDto, 'id' | 'username' | 'displayName'>>;
	}
): SearchTokenSuggestion[] {
	const prefix = rawKey || facetKey;
	if (facetKey === 'decision') {
		return ['dp', 'ds', 'hw', 'sw', 'tc', 'audio'].map((alias) => ({
			label: `${prefix}:${alias}`,
			token: `${prefix}:${alias} `
		}));
	}
	if (facetKey === 'mediaType') {
		return buildMediaTypeSuggestions(prefix, options.musicEnabled, options.liveTvEnabled);
	}
	if (facetKey === 'transcodeCause') {
		return ['burn_in', 'hdr', 'resolution', 'video', 'channels', 'audio', 'subtitle_transcode', 'remux'].map(
			(alias) => ({
				label: `${prefix}:${alias}`,
				token: `${prefix}:${alias} `
			})
		);
	}
	return options.users.slice(0, 4).map((u) => {
		const candidate = u.username.trim() || u.displayName?.trim() || u.id;
		const formatted = /\s/.test(candidate) ? `"${candidate}"` : candidate;
		return { label: `${prefix}:${formatted}`, token: `${prefix}:${formatted} ` };
	});
}

const CLOSED_SET_HINTS: Readonly<Record<'decision' | 'transcodeCause' | 'user', string>> = {
	decision:
		'Try dp (direct_play), ds (direct_stream), hw (hw_transcode), sw (sw_transcode), tc (transcode), or audio (audio_transcode)',
	transcodeCause:
		'Try burn_in, hdr, resolution, video, channels, audio, subtitle_transcode, remux, or other',
	user: 'No matching user found — try a username or display name'
};

const DECISION_ALIASES: Readonly<Record<string, DecisionValue>> = {
	direct_play: 'direct_play',
	directplay: 'direct_play',
	direct: 'direct_play',
	dp: 'direct_play',
	direct_stream: 'direct_stream',
	directstream: 'direct_stream',
	remux: 'direct_stream',
	ds: 'direct_stream',
	hw_transcode: 'hw_transcode',
	hwtranscode: 'hw_transcode',
	hw: 'hw_transcode',
	hardware: 'hw_transcode',
	sw_transcode: 'sw_transcode',
	swtranscode: 'sw_transcode',
	sw: 'sw_transcode',
	software: 'sw_transcode',
	transcode: 'transcode',
	video_transcode: 'transcode',
	tc: 'transcode',
	audio_transcode: 'audio_transcode',
	audiotranscode: 'audio_transcode',
	audio: 'audio_transcode'
};

const DECISION_CANDIDATES: ReadonlyArray<{ value: DecisionValue; terms: ReadonlyArray<string> }> = [
	{ value: 'direct_play', terms: ['direct_play', 'direct play'] },
	{ value: 'direct_stream', terms: ['direct_stream', 'direct stream'] },
	{ value: 'hw_transcode', terms: ['hw_transcode', 'hw transcode', 'hardware transcode'] },
	{ value: 'sw_transcode', terms: ['sw_transcode', 'sw transcode', 'software transcode'] },
	{ value: 'transcode', terms: ['transcode'] },
	{ value: 'audio_transcode', terms: ['audio_transcode', 'audio transcode'] }
];

const MEDIA_TYPE_ALIASES: Readonly<Record<string, MediaTypeValue>> = {
	movie: 'movie',
	movies: 'movie',
	episode: 'episode',
	episodes: 'episode',
	tv: 'episode',
	show: 'episode',
	shows: 'episode',
	track: 'track',
	tracks: 'track',
	music: 'track',
	clip: 'clip',
	clips: 'clip',
	live_tv: 'live_tv',
	livetv: 'live_tv',
	live: 'live_tv'
};

const MEDIA_TYPE_CANDIDATES: ReadonlyArray<{ value: MediaTypeValue; terms: ReadonlyArray<string> }> =
	[
		{ value: 'movie', terms: ['movie', 'movies'] },
		{ value: 'episode', terms: ['episode', 'episodes', 'show', 'shows'] },
		{ value: 'track', terms: ['track', 'tracks', 'music'] },
		{ value: 'clip', terms: ['clip', 'clips'] },
		{ value: 'live_tv', terms: ['live_tv', 'live tv'] }
	];

const CAUSE_ALIASES: Readonly<Record<string, TranscodeCauseCode>> = {
	subtitle_burn_in: 'subtitle_burn_in',
	burn_in: 'subtitle_burn_in',
	burnin: 'subtitle_burn_in',
	subtitles: 'subtitle_burn_in',
	hdr_tone_mapping: 'hdr_tone_mapping',
	hdr: 'hdr_tone_mapping',
	tone_mapping: 'hdr_tone_mapping',
	resolution_or_bitrate: 'resolution_or_bitrate',
	resolution: 'resolution_or_bitrate',
	bitrate: 'resolution_or_bitrate',
	video_codec: 'video_codec',
	video: 'video_codec',
	audio_channels: 'audio_channels',
	channels: 'audio_channels',
	audio_codec: 'audio_codec',
	audio: 'audio_codec',
	subtitle_transcode: 'subtitle_transcode',
	container_remux: 'container_remux',
	remux: 'container_remux',
	container: 'container_remux',
	other: 'other'
};

const CAUSE_CANDIDATES: ReadonlyArray<{
	value: TranscodeCauseCode;
	terms: ReadonlyArray<string>;
}> = [
	{ value: 'subtitle_burn_in', terms: ['subtitle_burn_in', 'subtitle burn-in'] },
	{ value: 'hdr_tone_mapping', terms: ['hdr_tone_mapping', 'hdr tone mapping'] },
	{ value: 'resolution_or_bitrate', terms: ['resolution_or_bitrate', 'resolution or bitrate'] },
	{ value: 'video_codec', terms: ['video_codec', 'incompatible video codec'] },
	{ value: 'audio_channels', terms: ['audio_channels', 'audio channel layout'] },
	{ value: 'audio_codec', terms: ['audio_codec', 'audio codec transcode'] },
	{ value: 'subtitle_transcode', terms: ['subtitle_transcode', 'subtitle transcode'] },
	{ value: 'container_remux', terms: ['container_remux', 'container remux'] },
	{ value: 'other', terms: ['other'] }
];

type FacetAliasKey = 'decision' | 'mediaType' | 'transcodeCause' | 'player' | 'platform' | 'user';

const KEY_ALIASES: Readonly<Record<string, FacetAliasKey>> = {
	decision: 'decision',
	is: 'decision',
	type: 'mediaType',
	media: 'mediaType',
	cause: 'transcodeCause',
	player: 'player',
	platform: 'platform',
	user: 'user'
};

interface RawTokenSpan {
	start: number;
	end: number;
	text: string;
	followedByWhitespace: boolean;
	hasUnclosedQuote: boolean;
}

function scanTokenSpans(input: string): RawTokenSpan[] {
	const spans: RawTokenSpan[] = [];
	const len = input.length;
	let i = 0;

	while (i < len) {
		while (i < len && /\s/.test(input[i])) i++;
		if (i >= len) break;

		const start = i;
		let inQuote = false;
		while (i < len) {
			const ch = input[i];
			if (ch === '"') {
				inQuote = !inQuote;
				i++;
				continue;
			}
			if (!inQuote && /\s/.test(ch)) {
				break;
			}
			i++;
		}

		spans.push({
			start,
			end: i,
			text: input.slice(start, i),
			followedByWhitespace: i < len && /\s/.test(input[i]),
			hasUnclosedQuote: inQuote
		});
	}

	return spans;
}

/**
 * Splits a comma-separated value expression respecting double-quoted segments.
 * Returns null if any segment is empty or has an unclosed quote.
 */
function splitValueList(rawValues: string): string[] | null {
	if (!rawValues) return null;
	const parts: string[] = [];
	let current = '';
	let inQuote = false;
	let sawQuote = false;

	for (let i = 0; i < rawValues.length; i++) {
		const ch = rawValues[i];
		if (ch === '"') {
			inQuote = !inQuote;
			sawQuote = true;
			continue;
		}
		if (ch === ',' && !inQuote) {
			const trimmed = current.trim();
			if (!trimmed) return null;
			parts.push(trimmed);
			current = '';
			sawQuote = false;
			continue;
		}
		current += ch;
	}

	if (inQuote) return null;
	const finalTrimmed = current.trim();
	if (!finalTrimmed && !sawQuote) return null;
	if (!finalTrimmed) return null;
	parts.push(finalTrimmed);
	return parts;
}

function normalizeLookupKey(raw: string): string {
	return raw.trim().toLowerCase().replace(/[\s-]+/g, '_');
}

function normalizeSearchPhrase(raw: string): string {
	return raw.trim().toLowerCase().replace(/[\s_-]+/g, ' ');
}

function termWords(term: string): string[] {
	return normalizeSearchPhrase(term).split(' ').filter(Boolean);
}

type MatchOutcome<T> =
	| { status: 'matched'; value: T }
	| { status: 'ambiguous' }
	| { status: 'too_short' }
	| { status: 'none' };

/**
 * Resolves a candidate using tiered unambiguous matching:
 * 1. Exact case-insensitive match (on raw or normalized phrase)
 * 2. Unique full-string prefix match (min 2 chars)
 * 3. Unique word-start prefix match (min 2 chars)
 * 4. Unique substring match (min 2 chars)
 *
 * Any tier with >1 distinct candidates returns `ambiguous` instead of guessing.
 */
function resolveUnambiguousCandidate<T>(
	raw: string,
	candidates: ReadonlyArray<{ value: T; terms: ReadonlyArray<string> }>
): MatchOutcome<T> {
	const trimmed = raw.trim();
	if (!trimmed) return { status: 'too_short' };

	const rawLower = trimmed.toLowerCase();
	const phrase = normalizeSearchPhrase(trimmed);
	const key = normalizeLookupKey(trimmed);

	const runTier = (predicate: (term: string) => boolean): MatchOutcome<T> => {
		const matched = new Set<T>();
		for (const candidate of candidates) {
			if (candidate.terms.some(predicate)) {
				matched.add(candidate.value);
				if (matched.size > 1) return { status: 'ambiguous' };
			}
		}
		if (matched.size === 1) {
			return { status: 'matched', value: matched.values().next().value as T };
		}
		return { status: 'none' };
	};

	const exact = runTier((term) => {
		const tLower = term.trim().toLowerCase();
		return tLower === rawLower || normalizeSearchPhrase(term) === phrase || normalizeLookupKey(term) === key;
	});
	if (exact.status !== 'none') return exact;

	if (phrase.length < MIN_PARTIAL_MATCH_LEN) {
		return { status: 'too_short' };
	}

	const fullPrefix = runTier(
		(term) =>
			term.trim().toLowerCase().startsWith(rawLower) ||
			normalizeSearchPhrase(term).startsWith(phrase) ||
			normalizeLookupKey(term).startsWith(key)
	);
	if (fullPrefix.status !== 'none') return fullPrefix;

	const wordPrefix = runTier((term) =>
		termWords(term).some((word) => word.startsWith(phrase) || word.startsWith(rawLower))
	);
	if (wordPrefix.status !== 'none') return wordPrefix;

	return runTier(
		(term) =>
			term.trim().toLowerCase().includes(rawLower) ||
			normalizeSearchPhrase(term).includes(phrase) ||
			normalizeLookupKey(term).includes(key)
	);
}

function resolveEnumOutcome<T extends string>(
	raw: string,
	aliases: Readonly<Record<string, T>>,
	candidates: ReadonlyArray<{ value: T; terms: ReadonlyArray<string> }>
): MatchOutcome<T> {
	const exactAlias = aliases[normalizeLookupKey(raw)];
	if (exactAlias) return { status: 'matched', value: exactAlias };
	return resolveUnambiguousCandidate(raw, candidates);
}

function resolveCanonicalTextOutcome(
	raw: string,
	knownValues: ReadonlyArray<string>
): MatchOutcome<string> {
	const trimmed = raw.trim();
	if (!trimmed) return { status: 'too_short' };

	const seen = new Set<string>();
	const candidates: Array<{ value: string; terms: string[] }> = [];
	for (const candidate of knownValues) {
		const normalized = candidate.trim();
		if (!normalized) continue;
		const dedupeKey = normalized.toLowerCase();
		if (seen.has(dedupeKey)) continue;
		seen.add(dedupeKey);
		candidates.push({ value: normalized, terms: [normalized] });
	}

	if (candidates.length === 0) {
		return trimmed.length >= MIN_PARTIAL_MATCH_LEN
			? { status: 'matched', value: trimmed }
			: { status: 'too_short' };
	}
	const outcome = resolveUnambiguousCandidate(trimmed, candidates);
	if (outcome.status === 'matched' || outcome.status === 'ambiguous' || outcome.status === 'too_short') {
		return outcome;
	}
	return trimmed.length >= MIN_PARTIAL_MATCH_LEN
		? { status: 'matched', value: trimmed }
		: { status: 'too_short' };
}

function resolveUserOutcome(
	raw: string,
	users: ReadonlyArray<Pick<UserSummaryDto, 'id' | 'username' | 'displayName'>>
): MatchOutcome<string> {
	const trimmed = raw.trim();
	if (!trimmed) return { status: 'too_short' };
	const byId = users.find((u) => u.id === trimmed);
	if (byId) return { status: 'matched', value: byId.id };

	const candidates = users.map((u) => ({
		value: u.id,
		terms: [u.username, ...(u.displayName ? [u.displayName] : [])]
	}));
	return resolveUnambiguousCandidate(trimmed, candidates);
}

function isPendingOutcome<T>(outcome: MatchOutcome<T>): boolean {
	return outcome.status === 'ambiguous' || outcome.status === 'too_short';
}

function addUnique<T extends string>(target: T[], value: T, caseInsensitive = false) {
	if (caseInsensitive) {
		const lower = value.toLowerCase();
		if (target.some((item) => item.toLowerCase() === lower)) return;
	} else if (target.includes(value)) {
		return;
	}
	target.push(value);
}

/**
 * Parses recognized `key:value` shorthand tokens from the Playback History search input and promotes
 * them into structured filter facets. Unrecognized keys (e.g. movie titles containing colons like
 * `Star Wars: Episode IV` or `2001: A Space Odyssey`) and unresolved/ambiguous tokens are left
 * untouched.
 */
export function extractHistorySearchTokens(
	input: string,
	options: HistorySearchParseOptions
): HistorySearchParseResult {
	const promoted: HistorySearchPromotion = {
		userIds: [],
		mediaTypes: [],
		decisions: [],
		transcodeCauses: [],
		players: [],
		platforms: []
	};

	if (!input.includes(':')) {
		return {
			promoted,
			hasPromotion: false,
			impossibleMatch: false,
			unrecognizedTokens: [],
			remainingText: input
		};
	}

	const spans = scanTokenSpans(input);
	const promotedSpanIndices = new Set<number>();
	const ignoredPendingSpanIndices = new Set<number>();
	const unrecognizedTokens: UnrecognizedSearchToken[] = [];
	let impossibleMatch = false;

	const musicEnabled = options.musicEnabled ?? true;
	const liveTvEnabled = options.liveTvEnabled ?? true;
	const closedSetHints: Readonly<Record<'decision' | 'mediaType' | 'transcodeCause' | 'user', string>> = {
		...CLOSED_SET_HINTS,
		mediaType: buildMediaTypeHint(musicEnabled, liveTvEnabled)
	};

	const resolveTokenValues = <T extends string>(
		values: string[],
		resolver: (v: string) => MatchOutcome<T>,
		target: T[],
		idx: number,
		isPendingRecognizedTrailing: boolean,
		closedSet: boolean,
		facetKey: FacetAliasKey,
		rawKey: string,
		tokenText: string,
		caseInsensitive = false
	) => {
		const outcomes = values.map(resolver);
		if (outcomes.every((o): o is { status: 'matched'; value: T } => o.status === 'matched')) {
			for (const o of outcomes) addUnique(target, o.value, caseInsensitive);
			promotedSpanIndices.add(idx);
			return;
		}
		const hasPending = outcomes.some(isPendingOutcome);
		const unmatchedValues = values.filter((_, i) => outcomes[i].status === 'none');
		const hasUnrecognizedClosedValue = closedSet && !hasPending && unmatchedValues.length > 0;
		if (hasUnrecognizedClosedValue && facetKey in closedSetHints) {
			const closedKey = facetKey as keyof typeof closedSetHints;
			unrecognizedTokens.push({
				token: tokenText,
				key: rawKey,
				values: unmatchedValues,
				hint: closedSetHints[closedKey],
				suggestions: buildClosedSetSuggestions(closedKey, rawKey, {
					musicEnabled,
					liveTvEnabled,
					users: options.users
				})
			});
		}
		if (options.mode === 'live' && hasUnrecognizedClosedValue) {
			impossibleMatch = true;
			ignoredPendingSpanIndices.add(idx);
			return;
		}
		if (isPendingRecognizedTrailing && hasPending) {
			ignoredPendingSpanIndices.add(idx);
		}
	};

	for (let idx = 0; idx < spans.length; idx++) {
		const span = spans[idx];
		const isTrailingSpan = idx === spans.length - 1;
		const colonIdx = span.text.indexOf(':');
		const rawKey = colonIdx > 0 ? span.text.slice(0, colonIdx).toLowerCase() : '';
		const facet = !span.text.startsWith('"') && rawKey ? KEY_ALIASES[rawKey] : undefined;
		const isPendingRecognizedTrailing =
			options.mode === 'live' &&
			isTrailingSpan &&
			Boolean(facet) &&
			(facet !== 'user' || options.allowUserFilter);

		if (span.hasUnclosedQuote) {
			if (isPendingRecognizedTrailing) ignoredPendingSpanIndices.add(idx);
			continue;
		}
		if (options.mode === 'typing' && !span.followedByWhitespace) continue;
		if (span.text.startsWith('"')) continue;

		if (colonIdx <= 0 || colonIdx === span.text.length - 1) {
			if (isPendingRecognizedTrailing) ignoredPendingSpanIndices.add(idx);
			continue;
		}

		if (!facet) continue;

		const rawValueExpr = span.text.slice(colonIdx + 1);
		const values = splitValueList(rawValueExpr);
		if (!values || values.length === 0) {
			if (isPendingRecognizedTrailing) ignoredPendingSpanIndices.add(idx);
			continue;
		}

		if (facet === 'decision') {
			resolveTokenValues(
				values,
				(v) => resolveEnumOutcome(v, DECISION_ALIASES, DECISION_CANDIDATES),
				promoted.decisions,
				idx,
				isPendingRecognizedTrailing,
				true,
				facet,
				rawKey,
				span.text
			);
		} else if (facet === 'mediaType') {
			resolveTokenValues(
				values,
				(v) => resolveEnumOutcome(v, MEDIA_TYPE_ALIASES, MEDIA_TYPE_CANDIDATES),
				promoted.mediaTypes,
				idx,
				isPendingRecognizedTrailing,
				true,
				facet,
				rawKey,
				span.text
			);
		} else if (facet === 'transcodeCause') {
			resolveTokenValues(
				values,
				(v) => resolveEnumOutcome(v, CAUSE_ALIASES, CAUSE_CANDIDATES),
				promoted.transcodeCauses,
				idx,
				isPendingRecognizedTrailing,
				true,
				facet,
				rawKey,
				span.text
			);
		} else if (facet === 'player') {
			resolveTokenValues(
				values,
				(v) => resolveCanonicalTextOutcome(v, options.availablePlayers),
				promoted.players,
				idx,
				isPendingRecognizedTrailing,
				false,
				facet,
				rawKey,
				span.text,
				true
			);
		} else if (facet === 'platform') {
			resolveTokenValues(
				values,
				(v) => resolveCanonicalTextOutcome(v, options.availablePlatforms),
				promoted.platforms,
				idx,
				isPendingRecognizedTrailing,
				false,
				facet,
				rawKey,
				span.text,
				true
			);
		} else if (facet === 'user') {
			if (!options.allowUserFilter) continue;
			resolveTokenValues(
				values,
				(v) => resolveUserOutcome(v, options.users),
				promoted.userIds,
				idx,
				isPendingRecognizedTrailing,
				options.users.length > 0,
				facet,
				rawKey,
				span.text
			);
		}
	}

	if (promotedSpanIndices.size === 0 && ignoredPendingSpanIndices.size === 0) {
		return {
			promoted,
			hasPromotion: false,
			impossibleMatch,
			unrecognizedTokens,
			remainingText: input
		};
	}

	const keptTokens = spans
		.filter((_, idx) => !promotedSpanIndices.has(idx) && !ignoredPendingSpanIndices.has(idx))
		.map((span) => span.text);
	const hadTrailingSpace = /\s$/.test(input);
	let remainingText = keptTokens.join(' ');
	if (options.mode === 'typing' && hadTrailingSpace && remainingText.length > 0) {
		remainingText += ' ';
	}

	return {
		promoted,
		hasPromotion: promotedSpanIndices.size > 0,
		impossibleMatch,
		unrecognizedTokens,
		remainingText
	};
}
