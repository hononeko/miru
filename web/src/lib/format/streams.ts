import type { ActiveStreamDto } from '$api/types';

function pad2(n: number): string {
	return String(n).padStart(2, '0');
}

export function streamKey(
	stream: Pick<ActiveStreamDto, 'serverId' | 'sessionKey'> & { media: { ratingKey: string } }
): string {
	return `${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`;
}

export interface DecisionMetaContext {
	videoDecision?: string | null;
	audioDecision?: string | null;
	mediaType?: string | null;
}

export type EffectiveDecisionKind =
	| 'direct_play'
	| 'direct_stream'
	| 'audio_transcode'
	| 'hw_transcode'
	| 'sw_transcode';

export interface DecisionBadgeMeta {
	label: string;
	shortLabel: string;
	tone: 'direct-play' | 'direct-stream' | 'hw-transcode' | 'sw-transcode';
	kind: EffectiveDecisionKind;
}

const DIRECT_STREAM_TRACK_DECISIONS = new Set([
	'direct_play',
	'directplay',
	'direct_stream',
	'directstream',
	'copy'
]);

export function getDecisionMeta(
	decision: string | null | undefined,
	hwTranscode = false,
	context?: DecisionMetaContext
): DecisionBadgeMeta {
	const norm = (decision ?? '').trim().toLowerCase();
	if (norm === 'direct_play' || norm === 'directplay') {
		return { label: 'Direct Play', shortLabel: 'Direct Play', tone: 'direct-play', kind: 'direct_play' };
	}
	if (norm === 'direct_stream' || norm === 'directstream' || norm === 'copy') {
		return { label: 'Direct Stream', shortLabel: 'Direct Stream', tone: 'direct-stream', kind: 'direct_stream' };
	}
	if (norm === 'audio_transcode' || norm === 'audiotranscode') {
		return { label: 'Audio Transcode', shortLabel: 'Audio Transcode', tone: 'direct-stream', kind: 'audio_transcode' };
	}

	const normVideo = (context?.videoDecision ?? '').trim().toLowerCase() || null;
	const normAudio = (context?.audioDecision ?? '').trim().toLowerCase() || null;
	const mediaType = (context?.mediaType ?? '').trim().toLowerCase() || null;
	const isTrack = mediaType === 'track';

	if (normAudio === 'transcode') {
		if (normVideo !== null && DIRECT_STREAM_TRACK_DECISIONS.has(normVideo)) {
			return {
				label: 'Direct Stream',
				shortLabel: 'Direct Stream',
				tone: 'direct-stream',
				kind: 'direct_stream'
			};
		}
		if (normVideo === null) {
			if (isTrack || mediaType === null) {
				return {
					label: 'Audio Transcode',
					shortLabel: 'Audio Transcode',
					tone: 'direct-stream',
					kind: 'audio_transcode'
				};
			}
			return {
				label: 'Direct Stream',
				shortLabel: 'Direct Stream',
				tone: 'direct-stream',
				kind: 'direct_stream'
			};
		}
	}

	if (isTrack && normVideo !== 'transcode') {
		return {
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		};
	}

	if (hwTranscode) {
		return { label: 'HW Transcode', shortLabel: 'HW Transcode', tone: 'hw-transcode', kind: 'hw_transcode' };
	}
	return { label: 'SW Transcode', shortLabel: 'SW Transcode', tone: 'sw-transcode', kind: 'sw_transcode' };
}

export type StreamSortMode = 'attention' | 'started';

type SortableStream = {
	state: string;
	startedAtMs: number;
	media: { mediaType: string };
	technical: {
		streamDecision: string;
		videoDecision?: string | null;
		audioDecision?: string | null;
		hwTranscode: boolean;
		throttled: boolean;
		transcodeSpeed?: number | null;
	};
};

/**
 * Ranks an active stream by operational urgency for live triage:
 * 0 = buffering, 1 = lagging (<1.0x) transcode, 2 = playing (including healthy transcodes), 3 = paused.
 */
export function streamAttentionRank(stream: SortableStream): number {
	const state = (stream.state || 'playing').toLowerCase();
	if (state === 'buffering') return 0;
	if (state === 'paused') return 3;
	if (!stream.technical.throttled && stream.technical.transcodeSpeed != null && stream.technical.transcodeSpeed < 1) {
		return 1;
	}
	return 2;
}

/** Sorts active streams either by triage urgency (`attention`) or start time (`started`), preserving chronological or resumed tie-break order. */
export function sortActiveStreams<T extends SortableStream>(
	streams: ReadonlyArray<T>,
	mode: StreamSortMode = 'attention',
	tieBreakOrder?: ReadonlyMap<string, number>,
	keyOf?: (stream: T) => string
): T[] {
	if (mode === 'started') {
		return [...streams].sort((a, b) => a.startedAtMs - b.startedAtMs);
	}
	return [...streams].sort((a, b) => {
		const diff = streamAttentionRank(a) - streamAttentionRank(b);
		if (diff !== 0) return diff;
		const aOrder = (tieBreakOrder && keyOf ? tieBreakOrder.get(keyOf(a)) : undefined) ?? a.startedAtMs;
		const bOrder = (tieBreakOrder && keyOf ? tieBreakOrder.get(keyOf(b)) : undefined) ?? b.startedAtMs;
		return aOrder !== bOrder ? aOrder - bOrder : a.startedAtMs - b.startedAtMs;
	});
}

/**
 * Formats a stream or track delivery decision using Miru's unified vocabulary without leaking raw enum values.
 * When `hwTranscode` is omitted or null, `transcode` renders as "Transcode".
 */
export function formatStreamDecision(
	decision: string | null | undefined,
	hwTranscode?: boolean | null
): string | null {
	const norm = (decision ?? '').trim().toLowerCase();
	if (!norm) return null;
	if (norm === 'direct_play' || norm === 'directplay') return 'Direct Play';
	if (norm === 'direct_stream' || norm === 'directstream' || norm === 'copy') return 'Direct Stream';
	if (norm === 'transcode') {
		if (hwTranscode === true) return 'HW Transcode';
		if (hwTranscode === false) return 'SW Transcode';
		return 'Transcode';
	}
	if (norm === 'burn') return 'Burn-in';
	if (norm === 'ignore' || norm === 'none') return 'None';
	return norm
		.split(/[\s_-]+/)
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
		.join(' ');
}

/** Formats a codec or container flow such as `HEVC → H264`, or returns the source codec when unchanged. */
export function formatCodecFlow(
	source: string | null | undefined,
	target: string | null | undefined
): string | null {
	const src = source?.trim().toUpperCase() || null;
	const dst = target?.trim().toUpperCase() || null;
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Human-readable labels for canonical transcode root-cause codes. */
export const TRANSCODE_CAUSE_LABELS: Record<string, string> = {
	subtitle_burn_in: 'Subtitle Burn-in',
	hdr_tone_mapping: 'HDR Tone-Mapping',
	resolution_or_bitrate: 'Resolution / Bitrate Cap',
	video_codec: 'Incompatible Video Codec',
	audio_channels: 'Audio Channel Downmix',
	audio_codec: 'Audio Codec Transcode',
	subtitle_transcode: 'Subtitle Conversion',
	container_remux: 'Container Remux',
	other: 'Other / Unspecified'
};

export function formatTranscodeCauseLabel(code: string | null | undefined): string {
	const key = code?.trim().toLowerCase();
	if (!key) return '';
	return TRANSCODE_CAUSE_LABELS[key] ?? key.replace(/_/g, ' ');
}

export function formatAudioChannels(channels: number | null | undefined): string | null {
	if (channels == null || channels <= 0) return null;
	if (channels === 1) return '1.0';
	if (channels === 2) return '2.0';
	if (channels === 6) return '5.1';
	if (channels === 8) return '7.1';
	return `${channels}ch`;
}

export function formatResolutionLabel(raw: string | null | undefined): string | null {
	const cleaned = raw?.trim().toLowerCase();
	if (!cleaned) return null;
	if (cleaned === '8k' || cleaned === '4320p' || cleaned === '4320') return '8K';
	if (cleaned === '4k' || cleaned === '2160p' || cleaned === '2160' || cleaned === 'uhd') return '4K';
	if (cleaned === 'sd') return 'SD';
	const numeric = Number.parseInt(cleaned.replace(/[pi]$/, ''), 10);
	if (Number.isFinite(numeric) && numeric > 0 && /^\d+[pi]?$/.test(cleaned)) {
		return `${numeric}P`;
	}
	return raw!.trim().toUpperCase();
}

export function formatResolutionFlow(
	source: string | null | undefined,
	target: string | null | undefined
): string | null {
	const src = formatResolutionLabel(source);
	const dst = formatResolutionLabel(target);
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Formats a live player name + platform without duplicating identical or already-contained platform names (e.g. `Chrome · Chrome` -> `Chrome`). */
export function formatLivePlayerLabel(player: {
	name?: string | null;
	product?: string | null;
	platform?: string | null;
}): string {
	const name = (player.name || player.product || '').trim();
	const platform = (player.platform || '').trim();
	if (!name) return platform;
	if (!platform) return name;
	if (
		name.toLowerCase() === platform.toLowerCase() ||
		name.toLowerCase().includes(platform.toLowerCase())
	) {
		return name;
	}
	return `${name} · ${platform}`;
}

/**
 * Removes a redundant leading viewer label from a formatted player string (for example when
 * anonymous IPTV servers derive both the synthetic viewer name and player label from the client
 * app: `"TiviMate"` + `"TiviMate (192.168.1.42) · Android TV"` -> `"192.168.1.42 · Android TV"`).
 */
export function formatViewerPlayerSuffix(
	displayUser: string | null | undefined,
	playerLabel: string | null | undefined
): string | null {
	const raw = playerLabel?.trim();
	if (!raw) return null;
	const normUser = displayUser?.trim().toLowerCase();
	if (!normUser) return raw;
	const normPlayer = raw.toLowerCase();
	if (normPlayer === normUser) return null;

	const dotPrefix = `${normUser} · `;
	if (normPlayer.startsWith(dotPrefix)) {
		const stripped = raw.slice(dotPrefix.length).trim();
		return stripped.length > 0 ? stripped : null;
	}

	const parenPrefix = `${normUser} (`;
	if (normPlayer.startsWith(parenPrefix)) {
		const rest = raw.slice(normUser.length).trim();
		const closeIdx = rest.indexOf(')');
		if (rest.startsWith('(') && closeIdx > 1) {
			const inner = rest.slice(1, closeIdx).trim();
			const after = rest.slice(closeIdx + 1).trim();
			const cleanedAfter = after.replace(/^·\s*/, '').trim();
			const parts = [inner, cleanedAfter].filter(Boolean);
			return parts.length > 0 ? parts.join(' · ') : null;
		}
	}

	return raw;
}

export function formatAudioChannelFlow(
	source: number | null | undefined,
	target: number | null | undefined
): string | null {
	const src = formatAudioChannels(source);
	const dst = formatAudioChannels(target);
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Formats a subtitle delivery decision (and optional codec, e.g. `Burn-in (PGS)`) for technical play detail views. */
export function formatSubtitleDecision(
	decision: string | null | undefined,
	codec?: string | null | undefined
): string | null {
	const raw = decision?.trim().toLowerCase();
	const codecLabel = codec?.trim().toUpperCase() || null;
	if (!raw || raw === 'none' || raw === 'ignore') return codecLabel;
	let decisionLabel: string;
	if (raw === 'burn') decisionLabel = 'Burn-in';
	else if (raw === 'transcode') decisionLabel = 'Transcode';
	else if (raw === 'copy') decisionLabel = 'Copy';
	else decisionLabel = raw.charAt(0).toUpperCase() + raw.slice(1);
	return codecLabel ? `${decisionLabel} (${codecLabel})` : decisionLabel;
}

export interface StreamTechSummaryInput {
	videoResolution?: string | null;
	transcodeVideoResolution?: string | null;
	videoCodec?: string | null;
	transcodeVideoCodec?: string | null;
	videoDecision?: string | null;
	audioCodec?: string | null;
	transcodeAudioCodec?: string | null;
	audioChannels?: number | null;
	transcodeAudioChannels?: number | null;
	audioDecision?: string | null;
}

/** Builds a compact video stream summary (e.g. `4K → 1080p · HEVC → H264 · Transcode`). */
export function formatVideoStreamSummary(streamTech: StreamTechSummaryInput): string {
	return (
		[
			formatResolutionFlow(streamTech.videoResolution, streamTech.transcodeVideoResolution),
			formatCodecFlow(streamTech.videoCodec, streamTech.transcodeVideoCodec),
			formatStreamDecision(streamTech.videoDecision)
		]
			.filter(Boolean)
			.join(' · ') || '—'
	);
}

/** Builds a compact audio stream summary (e.g. `TRUEHD → AAC · 7.1 → 2.0 · Transcode`). */
export function formatAudioStreamSummary(streamTech: StreamTechSummaryInput): string {
	return (
		[
			formatCodecFlow(streamTech.audioCodec, streamTech.transcodeAudioCodec),
			formatAudioChannelFlow(streamTech.audioChannels, streamTech.transcodeAudioChannels),
			formatStreamDecision(streamTech.audioDecision)
		]
			.filter(Boolean)
			.join(' · ') || '—'
	);
}

/** Builds a compact player platform / app string (e.g. `Apple TV · Plex for Apple TV`). */
export function formatPlayerPlatformApp(player: {
	playerPlatform?: string | null;
	playerProduct?: string | null;
}): string {
	return [player.playerPlatform, player.playerProduct].filter(Boolean).join(' · ') || '—';
}

/** Builds a compact player network string (e.g. `LAN · 192.168.1.50`). */
export function formatPlayerNetwork(player: {
	location?: string | null;
	ipAddress?: string | null;
}): string {
	return [player.location?.toUpperCase(), player.ipAddress].filter(Boolean).join(' · ') || '—';
}

export interface ActiveStreamHeaderBadge {
	label: string;
	tone: 'success' | 'warning' | 'neutral' | 'accent';
	pulse: boolean;
	stale?: boolean;
}

/** Formats the user profile header stream status pill (state-aware, never bare "WATCHING <title>"). */
export function formatActiveStreamBadge(
	stream: Pick<ActiveStreamDto, 'state' | 'serverName' | 'media'>,
	includeServer = false,
	options: { live?: boolean } = {}
): ActiveStreamHeaderBadge {
	const live = options.live ?? true;
	const stateNorm = (stream.state ?? '').trim().toLowerCase();
	let stateLabel: string;
	let tone: ActiveStreamHeaderBadge['tone'];
	let pulse: boolean;
	if (stateNorm === 'paused') {
		stateLabel = 'Paused';
		tone = 'neutral';
		pulse = false;
	} else if (stateNorm === 'buffering') {
		stateLabel = 'Buffering';
		tone = 'warning';
		pulse = true;
	} else {
		stateLabel = 'Playing';
		tone = 'success';
		pulse = true;
	}

	const { media } = stream;
	const mediaType = media.mediaType.trim().toLowerCase();
	if (mediaType === 'live_tv' && stateNorm !== 'paused' && stateNorm !== 'buffering') {
		stateLabel = 'Live';
		tone = 'accent';
		pulse = true;
	}
	let mediaLabel = media.title;
	if (mediaType === 'episode' && media.grandparentTitle) {
		const s = media.parentIndex != null ? `S${pad2(media.parentIndex)}` : '';
		const e = media.mediaIndex != null ? `E${pad2(media.mediaIndex)}` : '';
		const code = `${s}${e}`;
		mediaLabel = code ? `${media.grandparentTitle} ${code}` : `${media.grandparentTitle} · ${media.title}`;
	} else if (mediaType === 'track') {
		const trackPrefix = media.grandparentTitle?.trim() || media.parentTitle?.trim() || null;
		mediaLabel = trackPrefix ? `${trackPrefix} · ${media.title}` : media.title;
	} else if (mediaType === 'live_tv') {
		const channel = media.grandparentTitle?.trim() || null;
		const program = media.title.trim();
		if (channel && program && channel.toLowerCase() !== program.toLowerCase()) {
			mediaLabel = `${channel} · ${program}`;
		} else {
			mediaLabel = channel || program || 'Live TV';
		}
	}

	const parts = [stateLabel, mediaLabel];
	if (includeServer && stream.serverName?.trim()) {
		parts.push(stream.serverName.trim());
	}
	if (!live) {
		parts.push('Stale');
		return { label: parts.join(' · '), tone: 'neutral', pulse: false, stale: true };
	}
	return { label: parts.join(' · '), tone, pulse };
}

/** Summarizes a user's active streams into a card-level status badge respecting SSE liveness and server staleness. */
export function summarizeUserStreamsBadge(
	streams: ReadonlyArray<Pick<ActiveStreamDto, 'state' | 'serverId'>>,
	options: {
		live: boolean;
		staleServerIds?: ReadonlySet<string>;
		allServersStale?: boolean;
		fallbackCount?: number;
	}
): ActiveStreamHeaderBadge | null {
	if (streams.length > 0) {
		const hasFreshStream =
			options.live &&
			!options.allServersStale &&
			streams.some((s) => !options.staleServerIds?.has(s.serverId));
		const hasBuffering = streams.some((s) => (s.state ?? '').trim().toLowerCase() === 'buffering');
		const hasPlaying = streams.some((s) => {
			const norm = (s.state ?? '').trim().toLowerCase();
			return norm !== 'paused' && norm !== 'buffering';
		});
		const stateLabel = hasBuffering ? 'Buffering' : hasPlaying ? 'Playing' : 'Paused';
		const baseLabel = streams.length > 1 ? `${stateLabel} · ${streams.length}` : stateLabel;
		if (!hasFreshStream) {
			return { label: `${baseLabel} · Stale`, tone: 'neutral', pulse: false, stale: true };
		}
		if (hasBuffering) {
			return { label: baseLabel, tone: 'warning', pulse: true, stale: false };
		}
		if (hasPlaying) {
			return { label: baseLabel, tone: 'success', pulse: true, stale: false };
		}
		return { label: baseLabel, tone: 'neutral', pulse: false, stale: false };
	}

	if (!options.live && (options.fallbackCount ?? 0) > 0) {
		const count = options.fallbackCount!;
		return {
			label: count > 1 ? `Active · ${count} · Stale` : 'Active · Stale',
			tone: 'neutral',
			pulse: false,
			stale: true
		};
	}

	return null;
}

export function isLiveTvMedia(mediaType: string | null | undefined): boolean {
	return (mediaType ?? '').trim().toLowerCase() === 'live_tv';
}

export function isTrackMedia(mediaType: string | null | undefined): boolean {
	return (mediaType ?? '').trim().toLowerCase() === 'track';
}

export function filterStreamsByCapabilities<T extends { media?: { mediaType?: string | null } | null }>(
	streams: ReadonlyArray<T>,
	options: { musicEnabled: boolean; liveTvEnabled: boolean }
): T[] {
	if (options.liveTvEnabled && options.musicEnabled) {
		return streams as T[];
	}
	return streams.filter(
		(s) =>
			(options.liveTvEnabled || !isLiveTvMedia(s.media?.mediaType)) &&
			(options.musicEnabled || !isTrackMedia(s.media?.mediaType))
	);
}

/** Live TV plays have no bounded historical completion percentage (broadcast clock time is not completion). */
export function hasHistoricalCompletion(mediaType: string | null | undefined): boolean {
	return !isLiveTvMedia(mediaType);
}

function escapeRegExp(value: string): string {
	return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/**
 * Strips redundant leading series name and/or `SxxExx` / `Sxx · Exx` prefixes embedded in
 * upstream episode titles (e.g. `"Futurama - S01E03 - I, Roommate"` -> `"I, Roommate"`,
 * `"Futurama - S01E03"` -> `""`) so `formatMediaTitle` doesn't duplicate show/episode codes.
 */
function cleanEpisodeTitle(
	rawTitle: string,
	showTitle: string,
	season?: number | null,
	episode?: number | null
): string {
	let cleaned = rawTitle.trim();
	if (!cleaned) return '';

	const showTrimmed = showTitle.trim();
	const sepPattern = '(?:\\s*[-–—:|·]\\s*|\\s+)';
	const codePattern =
		season != null && episode != null
			? `(?:S0?${season}\\s*[·.\\- ]?\\s*E0?${episode}|0?${season}x0?${episode})`
			: '(?:S\\d{1,3}\\s*[·.\\- ]?\\s*E\\d{1,3}|\\d{1,3}x\\d{1,3})';

	if (showTrimmed) {
		const showAndCodeRe = new RegExp(
			`^${escapeRegExp(showTrimmed)}${sepPattern}(?=${codePattern}(?:\\b|$))`,
			'i'
		);
		if (showAndCodeRe.test(cleaned)) {
			cleaned = cleaned.replace(showAndCodeRe, '').trim();
		} else {
			const showDashRe = new RegExp(`^${escapeRegExp(showTrimmed)}\\s*[-–—:|·]\\s+`, 'i');
			if (showDashRe.test(cleaned)) {
				const candidate = cleaned.replace(showDashRe, '').trim();
				if (candidate) cleaned = candidate;
			}
		}
	}

	const leadingCodeRe = new RegExp(`^${codePattern}(?:\\s*[-–—:|·]\\s*|\\s+|$)`, 'i');
	if (leadingCodeRe.test(cleaned)) {
		cleaned = cleaned.replace(leadingCodeRe, '').trim();
	}

	return cleaned;
}

export function formatMediaTitle(media: {
	mediaType: string;
	title: string;
	parentTitle?: string | null;
	grandparentTitle?: string | null;
	parentIndex?: number | null;
	mediaIndex?: number | null;
	year?: number | null;
}): { primary: string; secondary: string } {
	const mediaType = media.mediaType.trim().toLowerCase();
	if (mediaType === 'episode' && media.grandparentTitle) {
		const s = media.parentIndex != null ? `S${String(media.parentIndex).padStart(2, '0')}` : '';
		const e = media.mediaIndex != null ? `E${String(media.mediaIndex).padStart(2, '0')}` : '';
		const code = [s, e].filter(Boolean).join(' · ');
		const cleanedEpisodeTitle = code
			? cleanEpisodeTitle(media.title, media.grandparentTitle, media.parentIndex, media.mediaIndex)
			: media.title.trim();
		const secondary = code
			? cleanedEpisodeTitle
				? `${code} — ${cleanedEpisodeTitle}`
				: code
			: cleanedEpisodeTitle || media.title;
		return {
			primary: media.grandparentTitle,
			secondary
		};
	}
	if (mediaType === 'track') {
		const trackMeta = [media.grandparentTitle?.trim(), media.parentTitle?.trim()].filter(Boolean).join(' · ');
		if (trackMeta) {
			return {
				primary: media.title,
				secondary: trackMeta
			};
		}
	}
	if (mediaType === 'live_tv') {
		const channel = media.grandparentTitle?.trim() || null;
		const program = media.title.trim();
		if (channel && program && channel.toLowerCase() !== program.toLowerCase()) {
			return {
				primary: channel,
				secondary: program
			};
		}
		return {
			primary: channel || program || 'Live TV',
			secondary: 'Live TV'
		};
	}
	const typeLabel = mediaType.replace('_', ' ');
	return {
		primary: media.title,
		secondary: [media.year, typeLabel.charAt(0).toUpperCase() + typeLabel.slice(1)].filter(Boolean).join(' · ')
	};
}

/**
 * Name shown for a media user in history and stats. A user who no longer has access to their server keeps their history
 * but has no user page, so they are labelled "(deactivated)" and callers render no link.
 */
export function mediaUserLabel(name: string, deactivated: boolean | null | undefined): string {
	return deactivated ? `${name} (deactivated)` : name;
}
