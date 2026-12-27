import type { ActiveStreamDto } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { prefersReducedMotion } from '$lib/motion';
import { createSmoothProgress } from '$lib/smoothProgress.svelte';
import {
	formatLivePlayerLabel,
	formatMediaTitle,
	formatStreamDecision,
	getDecisionMeta
} from '$lib/format/streams';

export type UseStreamCardStateOptions = {
	getStream: () => ActiveStreamDto;
	getStale: () => boolean;
	/** Omit video decision when rendering dedicated audio-only music cards. */
	audioOnly?: boolean;
	onDetailsTransition?: () => ((active: boolean) => void) | undefined;
};

/**
 * Shared Svelte 5 reactive state for live stream cards (`StreamCard` and `MusicStreamCard`):
 * playback status, server capability flags, smooth progress interpolation, codec/container chains,
 * viewer/player diagnostics, details drawer transition lifecycle, and media details modal launch.
 */
export function useStreamCardState(options: UseStreamCardStateOptions) {
	let detailsOpen = $state(false);
	let detailsTransitionActive = false;
	let progressFillEl = $state<HTMLDivElement | undefined>(undefined);

	function setDetailsTransition(active: boolean) {
		if (detailsTransitionActive === active) return;
		detailsTransitionActive = active;
		options.onDetailsTransition?.()?.(active);
	}

	function toggleDetails() {
		if (!prefersReducedMotion()) {
			setDetailsTransition(true);
		}
		detailsOpen = !detailsOpen;
	}

	$effect(() => {
		return () => {
			if (detailsTransitionActive) {
				detailsTransitionActive = false;
				options.onDetailsTransition?.()?.(false);
			}
		};
	});

	const stream = $derived(options.getStream());
	const stale = $derived(options.getStale());

	const titles = $derived(formatMediaTitle(stream.media));
	const decision = $derived(
		getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode, {
			videoDecision: options.audioOnly ? null : stream.technical.videoDecision,
			audioDecision: stream.technical.audioDecision,
			mediaType: stream.media.mediaType
		})
	);

	const stateLower = $derived((stream.state || 'playing').toLowerCase());
	const isPaused = $derived(stateLower === 'paused');
	const isBuffering = $derived(stateLower === 'buffering');
	const isLive = $derived(!isPaused && !isBuffering && !stale);

	const canTerminate = $derived(serversStore.supportsTermination(stream.serverId, stream.serverType));
	const canOpenMediaDetails = $derived(
		serversStore.supportsMediaDetails(stream.serverId, stream.serverType)
	);
	const hasPlaybackProgress = $derived(
		serversStore.supportsPlaybackProgress(stream.serverId, stream.serverType)
	);
	const hasUserIdentity = $derived(
		!stream.user.anonymous && serversStore.supportsUserIdentity(stream.serverId, stream.serverType)
	);

	const durationMs = $derived(stream.media.durationMs ?? 0);
	const serverOffsetMs = $derived(stream.viewOffsetMs ?? 0);
	const progressPct = $derived(Math.min(100, Math.max(0, stream.progressPercent ?? 0)));
	const showProgressBar = $derived(hasPlaybackProgress && durationMs > 0);

	const smoothProgressActive = $derived.by(() => {
		// Read motionPreference reactively so switching Reduced <-> Full toggles interpolation immediately.
		void preferencesStore.prefs.motionPreference;
		return (
			hasPlaybackProgress &&
			preferencesStore.prefs.smoothLiveProgress &&
			!isPaused &&
			!isBuffering &&
			!stale &&
			durationMs > 0 &&
			!prefersReducedMotion()
		);
	});

	const smoothProgress = createSmoothProgress({
		getActive: () => smoothProgressActive,
		getServerOffsetMs: () => serverOffsetMs,
		getDurationMs: () => durationMs,
		getProgressPct: () => progressPct,
		getElement: () => progressFillEl
	});

	const displayedOffsetMs = $derived(smoothProgress.offsetMs);
	const displayedProgressPct = $derived(smoothProgress.progressPct);

	const audioChain = $derived.by(() => {
		const src = stream.technical.audioCodec?.toUpperCase() ?? '';
		const dst = stream.technical.transcodeAudioCodec?.toUpperCase() ?? '';
		if (dst && dst !== 'COPY' && dst !== src) return `${src || 'Audio'} → ${dst}`;
		return src || null;
	});

	const containerChain = $derived.by(() => {
		const src = stream.technical.container?.trim().toUpperCase() ?? '';
		const dst = stream.technical.transcodeContainer?.trim().toUpperCase() ?? '';
		if (src && dst && src !== dst) return `${src} → ${dst}`;
		return null;
	});

	const pausedDurationLabel = $derived.by(() => {
		const sec = stream.currentPausedDurationSec ?? stream.pausedDurationSec ?? 0;
		if (!isPaused || stale || sec < 60) return null;
		const totalMin = Math.floor(sec / 60);
		if (totalMin < 60) return `${totalMin}m`;
		const hours = Math.floor(totalMin / 60);
		const mins = totalMin % 60;
		return mins > 0 ? `${hours}h ${mins}m` : `${hours}h`;
	});

	const audioDecisionLabel = $derived(formatStreamDecision(stream.technical.audioDecision));
	const displayUser = $derived(stream.user.displayName || stream.user.username || 'Unknown');
	const playerLabel = $derived(formatLivePlayerLabel(stream.player));
	const clientSummary = $derived(
		[stream.player.product, stream.player.platform].filter(Boolean).join(' · ')
	);
	const showDiagnosticsClient = $derived.by(() => {
		if (!clientSummary) return false;
		if (!playerLabel) return true;
		const normClient = clientSummary.trim().toLowerCase();
		const normPlayer = playerLabel.trim().toLowerCase();
		return normClient !== normPlayer && !normPlayer.includes(normClient);
	});
	const showDiagnosticsAudio = $derived(
		Boolean(audioDecisionLabel) &&
			(decision.kind !== 'direct_play' ||
				(stream.technical.audioDecision ?? '').trim().toLowerCase() !== 'direct_play')
	);
	const locationUpper = $derived((stream.player.location ?? 'lan').toUpperCase());

	function openMedia() {
		if (!canOpenMediaDetails) return;
		const sid = stream.serverId?.trim();
		void mediaDetailsModal.open(stream.media.ratingKey, sid ? { serverId: sid } : undefined);
	}

	return {
		get detailsOpen() {
			return detailsOpen;
		},
		get progressFillEl() {
			return progressFillEl;
		},
		set progressFillEl(el: HTMLDivElement | undefined) {
			progressFillEl = el;
		},
		get titles() {
			return titles;
		},
		get decision() {
			return decision;
		},
		get isPaused() {
			return isPaused;
		},
		get isBuffering() {
			return isBuffering;
		},
		get isLive() {
			return isLive;
		},
		get canTerminate() {
			return canTerminate;
		},
		get canOpenMediaDetails() {
			return canOpenMediaDetails;
		},
		get hasPlaybackProgress() {
			return hasPlaybackProgress;
		},
		get hasUserIdentity() {
			return hasUserIdentity;
		},
		get durationMs() {
			return durationMs;
		},
		get showProgressBar() {
			return showProgressBar;
		},
		get smoothProgressActive() {
			return smoothProgressActive;
		},
		get displayedOffsetMs() {
			return displayedOffsetMs;
		},
		get displayedProgressPct() {
			return displayedProgressPct;
		},
		get audioChain() {
			return audioChain;
		},
		get containerChain() {
			return containerChain;
		},
		get pausedDurationLabel() {
			return pausedDurationLabel;
		},
		get audioDecisionLabel() {
			return audioDecisionLabel;
		},
		get displayUser() {
			return displayUser;
		},
		get playerLabel() {
			return playerLabel;
		},
		get clientSummary() {
			return clientSummary;
		},
		get showDiagnosticsClient() {
			return showDiagnosticsClient;
		},
		get showDiagnosticsAudio() {
			return showDiagnosticsAudio;
		},
		get locationUpper() {
			return locationUpper;
		},
		toggleDetails,
		setDetailsTransition,
		openMedia
	};
}
