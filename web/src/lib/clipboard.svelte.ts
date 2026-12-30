const DEFAULT_RESET_DELAY_MS = 2_500;
const DEFAULT_ERROR_RESET_DELAY_MS = 8_000;

export interface ClipboardFeedback<K extends string = string> {
	readonly copiedKey: K | null;
	readonly announcement: string;
	readonly error: string | null;
	copy: (key: K, value: string, announcementMessage: string, failureMessage: string) => Promise<boolean>;
	clear: () => void;
	dispose: () => void;
}

/**
 * Fallback copy for non-secure LAN HTTP origins where `navigator.clipboard` is undefined.
 * Uses a temporary offscreen read-only textarea and cleans it up immediately.
 */
function copyViaLegacyExecCommand(value: string): boolean {
	if (typeof document === 'undefined' || typeof document.execCommand !== 'function') {
		return false;
	}
	const textarea = document.createElement('textarea');
	textarea.value = value;
	textarea.setAttribute('readonly', '');
	textarea.style.position = 'fixed';
	textarea.style.top = '-9999px';
	textarea.style.left = '-9999px';
	textarea.style.opacity = '0';
	const previouslyFocused =
		document.activeElement instanceof HTMLElement ? document.activeElement : null;
	document.body.appendChild(textarea);
	try {
		textarea.focus({ preventScroll: true });
		textarea.select();
		textarea.setSelectionRange(0, value.length);
		return document.execCommand('copy');
	} catch {
		return false;
	} finally {
		textarea.remove();
		if (previouslyFocused && previouslyFocused.isConnected) {
			previouslyFocused.focus({ preventScroll: true });
		}
	}
}

/**
 * Reusable Svelte 5 Runes controller for accessible copy-to-clipboard buttons.
 *
 * - Keeps live-region announcements separate from button labels.
 * - Alternates a trailing non-breaking space so screen readers (notably VoiceOver) re-announce repeated copies.
 * - Falls back to `document.execCommand('copy')` on plain-HTTP LAN origins where `navigator.clipboard` is unavailable.
 * - Guards against async race conditions and post-unmount timer leaks via a monotonic sequence counter.
 * - Auto-clears clipboard errors after [errorResetDelayMs] so stale error banners never stay stuck permanently.
 */
export function createClipboardFeedback<K extends string = string>(
	resetDelayMs: number = DEFAULT_RESET_DELAY_MS,
	errorResetDelayMs: number = DEFAULT_ERROR_RESET_DELAY_MS
): ClipboardFeedback<K> {
	let copiedKey = $state<K | null>(null);
	let announcement = $state('');
	let error = $state<string | null>(null);
	let repeatToggle = false;
	let seq = 0;
	let timer: ReturnType<typeof setTimeout> | null = null;
	let errorTimer: ReturnType<typeof setTimeout> | null = null;

	function clearTimers() {
		if (timer !== null) {
			clearTimeout(timer);
			timer = null;
		}
		if (errorTimer !== null) {
			clearTimeout(errorTimer);
			errorTimer = null;
		}
	}

	function clear() {
		seq += 1;
		clearTimers();
		copiedKey = null;
		announcement = '';
		error = null;
	}

	function dispose() {
		seq += 1;
		clearTimers();
	}

	async function copy(
		key: K,
		value: string,
		announcementMessage: string,
		failureMessage: string
	): Promise<boolean> {
		if (!value) return false;
		const callId = ++seq;
		clearTimers();
		error = null;
		try {
			if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
				await navigator.clipboard.writeText(value);
			} else if (!copyViaLegacyExecCommand(value)) {
				throw new Error('Clipboard API unavailable');
			}
			if (callId !== seq) return false;
			repeatToggle = !repeatToggle;
			copiedKey = key;
			announcement = `${announcementMessage}${repeatToggle ? '' : '\u00A0'}`;
			timer = setTimeout(() => {
				if (callId !== seq) return;
				copiedKey = null;
				announcement = '';
				timer = null;
			}, resetDelayMs);
			return true;
		} catch {
			if (callId !== seq) return false;
			copiedKey = null;
			announcement = '';
			error = failureMessage;
			if (errorResetDelayMs > 0) {
				errorTimer = setTimeout(() => {
					if (callId !== seq) return;
					error = null;
					errorTimer = null;
				}, errorResetDelayMs);
			}
			return false;
		}
	}

	return {
		get copiedKey() {
			return copiedKey;
		},
		get announcement() {
			return announcement;
		},
		get error() {
			return error;
		},
		copy,
		clear,
		dispose
	};
}
