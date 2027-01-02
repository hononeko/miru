import { api, MiruApiError, unwrap } from '$api/client';
import type {
	ConfirmSelfLinkResponse,
	SelfLinkCandidateDto,
	SelfLinkServerOptionDto
} from '$api/types';
import { copyTextWhenReady } from '$lib/clipboard';
import { createClipboardFeedback } from '$lib/clipboard.svelte';
import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
import { completeSelfLinkRefresh, formatCountdownMmSs } from '$lib/selfLinking';
import { safeHttpUrl } from '$lib/utils';

export type SelfLinkStep =
	| 'choose'
	| 'starting'
	| 'verifying'
	| 'confirm'
	| 'confirming'
	| 'already-linked'
	| 'linked-complete'
	| 'expired'
	| 'not-found'
	| 'conflict'
	| 'denied'
	| 'canceled'
	| 'error';

const MAX_CONSECUTIVE_POLL_RETRIES = 3;
const LOW_TIME_WARNING_MS = 60_000;
const AUTO_COPY_RESET_MS = 3_000;
const MANUAL_COPY_RESET_MS = 2_500;

export interface SelfLinkFlowCallbacks {
	isOpen: () => boolean;
	onClose: () => void;
	onFocusStep: () => void;
	onLinked?: (result: ConfirmSelfLinkResponse, serverName: string | null) => void | Promise<void>;
}

function isAbortError(err: unknown): boolean {
	return err instanceof Error && err.name === 'AbortError';
}

function cancelAttemptBestEffort(id: string | null) {
	if (!id) return;
	void api
		.DELETE('/api/v1/auth/me/media-links/attempts/{attemptId}', {
			params: { path: { attemptId: id } }
		})
		.catch(() => {
			// Best-effort cleanup on close, switch, or unmount.
		});
}

/**
 * Stateful Svelte 5 Runes controller for the self-service media server linking flow
 * (Quick Connect, Silo Device Login, Plex PIN OAuth): start/poll/confirm API lifecycle,
 * countdown timer, retry backoff, clipboard feedback, and deferred account refresh.
 */
export function createSelfLinkFlowController(callbacks: SelfLinkFlowCallbacks) {
	let step = $state<SelfLinkStep>('choose');
	let selectedServer = $state.raw<SelfLinkServerOptionDto | null>(null);
	let attemptId = $state<string | null>(null);
	let code = $state<string | null>(null);
	let authUrl = $state<string | null>(null);
	let verificationUrl = $state<string | null>(null);
	let expiresAtMs = $state(0);
	let startedAtLocalMs = $state(0);
	let pollIntervalSeconds = $state(2);
	let nowTickMs = $state(Date.now());
	let pollOpened = $state(false);
	let pollRetrying = $state(false);
	let statusMessage = $state<string | null>(null);
	let confirmError = $state<string | null>(null);
	let allowRetry = $state(true);

	let candidates = $state.raw<SelfLinkCandidateDto[]>([]);
	let selectedCandidateId = $state('');
	let pinProtectedProfilesExcluded = $state(false);
	let liveAnnouncement = $state('');

	const clipboard = createClipboardFeedback<'code' | 'url'>(MANUAL_COPY_RESET_MS, 0);

	let flowToken = 0;
	let lastAnnouncement = '';
	let lowTimeAnnounced = false;
	let manualCopyStarted = false;
	let consecutivePollErrors = 0;
	let pendingRefreshOnClose = false;
	let startAbortController: AbortController | null = null;
	let pollAbortController: AbortController | null = null;
	let pollTimeoutId: ReturnType<typeof setTimeout> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;

	const showCountdown = $derived(expiresAtMs > startedAtLocalMs);
	const remainingMs = $derived(Math.max(0, expiresAtMs - nowTickMs));
	const remainingCountdown = $derived(formatCountdownMmSs(remainingMs));
	const isLowTime = $derived(
		showCountdown && remainingMs > 0 && remainingMs < LOW_TIME_WARNING_MS
	);
	const verificationOrigin = $derived.by(() => {
		if (!verificationUrl) return null;
		try {
			return new URL(verificationUrl).origin;
		} catch {
			return null;
		}
	});
	const busy = $derived(step === 'confirming');
	const selectedCandidate = $derived(
		candidates.find((c) => c.mediaUserId === selectedCandidateId) ??
			(candidates.length === 1 ? candidates[0] : null)
	);

	function announce(message: string) {
		const next = message === lastAnnouncement ? `${message}\u00A0` : message;
		lastAnnouncement = message;
		liveAnnouncement = next;
	}

	function abortPendingStart() {
		if (startAbortController !== null) {
			startAbortController.abort();
			startAbortController = null;
		}
	}

	function abortPendingPoll() {
		if (pollAbortController !== null) {
			pollAbortController.abort();
			pollAbortController = null;
		}
	}

	function stopPollTimer() {
		abortPendingPoll();
		if (pollTimeoutId !== null) {
			clearTimeout(pollTimeoutId);
			pollTimeoutId = null;
		}
	}

	function stopTimers() {
		stopPollTimer();
		if (countdownTimerId !== null) {
			clearInterval(countdownTimerId);
			countdownTimerId = null;
		}
		clipboard.dispose();
	}

	function isActiveFlow(token: number): boolean {
		return token === flowToken && callbacks.isOpen();
	}

	function cancelActiveAttempt() {
		const id = attemptId;
		attemptId = null;
		cancelAttemptBestEffort(id);
	}

	function flushDeferredRefresh() {
		if (!pendingRefreshOnClose) return;
		pendingRefreshOnClose = false;
		void completeSelfLinkRefresh().catch(() => {});
	}

	function resetFlowState() {
		abortPendingPoll();
		code = null;
		authUrl = null;
		verificationUrl = null;
		expiresAtMs = 0;
		startedAtLocalMs = 0;
		pollIntervalSeconds = 2;
		pollOpened = false;
		pollRetrying = false;
		statusMessage = null;
		confirmError = null;
		allowRetry = true;
		candidates = [];
		selectedCandidateId = '';
		pinProtectedProfilesExcluded = false;
		clipboard.clear();
		liveAnnouncement = '';
		lastAnnouncement = '';
		lowTimeAnnounced = false;
		manualCopyStarted = false;
		consecutivePollErrors = 0;
		pendingRefreshOnClose = false;
	}

	function startCountdown(token: number) {
		if (countdownTimerId !== null) clearInterval(countdownTimerId);
		nowTickMs = Date.now();
		countdownTimerId = setInterval(() => {
			if (!isActiveFlow(token)) {
				stopTimers();
				return;
			}
			nowTickMs = Date.now();
			const msLeft = expiresAtMs - nowTickMs;
			if (
				!lowTimeAnnounced &&
				expiresAtMs > startedAtLocalMs &&
				msLeft > 0 &&
				msLeft < LOW_TIME_WARNING_MS
			) {
				lowTimeAnnounced = true;
				announce('Less than one minute remaining to complete verification.');
			}
			// Guard against local clock skew ahead of the server: only auto-expire locally when
			// expiresAtMs was in the future relative to the local clock when the session started.
			if (
				expiresAtMs > startedAtLocalMs &&
				nowTickMs >= expiresAtMs &&
				(step === 'verifying' || step === 'confirm')
			) {
				stopTimers();
				if (step === 'verifying') {
					cancelActiveAttempt();
				} else {
					attemptId = null;
				}
				statusMessage = 'Verification session expired. Start again to try once more.';
				allowRetry = true;
				step = 'expired';
				callbacks.onFocusStep();
			}
		}, 1000);
	}

	function scheduleNextPoll(token: number) {
		stopPollTimer();
		if (!isActiveFlow(token) || step !== 'verifying' || !attemptId) return;
		const delayMs = Math.max(2, pollIntervalSeconds) * 1000;
		pollTimeoutId = setTimeout(() => {
			pollTimeoutId = null;
			void pollOnce(token);
		}, delayMs);
	}

	async function startFlow(server: SelfLinkServerOptionDto) {
		abortPendingStart();
		cancelActiveAttempt();
		flowToken += 1;
		const token = flowToken;
		stopTimers();
		resetFlowState();
		selectedServer = server;
		step = 'starting';

		const controller = new AbortController();
		startAbortController = controller;

		let codeDeferred: {
			promise: Promise<string>;
			resolve: (value: string) => void;
			reject: (reason: unknown) => void;
		} | null = null;
		let autoCopyPromise: Promise<boolean> | null = null;
		if (server.flowType === 'QUICK_CONNECT' || server.flowType === 'SILO_DEVICE_LOGIN') {
			let resolve!: (value: string) => void;
			let reject!: (reason: unknown) => void;
			const promise = new Promise<string>((res, rej) => {
				resolve = res;
				reject = rej;
			});
			codeDeferred = { promise, resolve, reject };
			autoCopyPromise = copyTextWhenReady(promise);
		}

		try {
			const started = unwrap(
				await api.POST('/api/v1/auth/me/media-links/start', {
					body: { serverId: server.serverId },
					signal: controller.signal
				})
			);
			if (startAbortController === controller) {
				startAbortController = null;
			}
			if (!isActiveFlow(token)) {
				codeDeferred?.reject(new Error('Flow canceled'));
				cancelAttemptBestEffort(started.attemptId);
				return;
			}

			const trimmedCode = started.code?.trim() || null;
			if (
				(started.flowType === 'QUICK_CONNECT' || started.flowType === 'SILO_DEVICE_LOGIN') &&
				!trimmedCode
			) {
				codeDeferred?.reject(new Error('Missing code'));
				cancelAttemptBestEffort(started.attemptId);
				statusMessage =
					started.flowType === 'SILO_DEVICE_LOGIN'
						? 'Silo did not return a device login code. Please try again.'
						: 'Jellyfin did not return a Quick Connect code. Please try again.';
				step = 'error';
				callbacks.onFocusStep();
				return;
			}

			const validAuthUrl = started.authUrl ? safeHttpUrl(started.authUrl) : null;
			const validVerificationUrl = started.verificationUrl
				? safeHttpUrl(started.verificationUrl)
				: null;
			if (started.flowType === 'PLEX_PIN_OAUTH' && !validAuthUrl) {
				cancelAttemptBestEffort(started.attemptId);
				statusMessage = 'Plex returned an invalid authorization URL. Please try again.';
				step = 'error';
				callbacks.onFocusStep();
				return;
			}

			if (trimmedCode) {
				codeDeferred?.resolve(trimmedCode);
			}
			attemptId = started.attemptId;
			code = trimmedCode;
			authUrl = validAuthUrl;
			verificationUrl = validVerificationUrl;
			startedAtLocalMs = Date.now();
			expiresAtMs = started.expiresAtMs;
			pollIntervalSeconds = Math.max(2, started.pollIntervalSeconds ?? 2);
			step = 'verifying';
			startCountdown(token);
			scheduleNextPoll(token);
			callbacks.onFocusStep();

			if (autoCopyPromise && trimmedCode) {
				void autoCopyPromise.then((ok) => {
					if (ok && isActiveFlow(token) && !manualCopyStarted && code === trimmedCode) {
						clipboard.markCopied('code', 'Code copied', AUTO_COPY_RESET_MS);
						announce('Code copied');
					}
				});
			}
		} catch (err) {
			if (startAbortController === controller) {
				startAbortController = null;
			}
			codeDeferred?.reject(err);
			if (!isActiveFlow(token) || isAbortError(err)) return;

			if (err instanceof MiruApiError && err.status === 403) {
				statusMessage = err.detail;
				allowRetry = false;
				step = 'denied';
				void invalidateMiruQueries(queryKeys.selfLinkOptions());
			} else if (err instanceof MiruApiError && err.status === 409) {
				statusMessage = err.detail;
				allowRetry = false;
				step = 'conflict';
				void invalidateMiruQueries(queryKeys.selfLinkOptions());
			} else {
				statusMessage =
					err instanceof MiruApiError ? err.detail : 'Unable to start account verification.';
				allowRetry = true;
				step = 'error';
			}
			callbacks.onFocusStep();
		}
	}

	async function pollOnce(token: number) {
		const currentAttemptId = attemptId;
		if (
			!isActiveFlow(token) ||
			!currentAttemptId ||
			step !== 'verifying' ||
			pollAbortController !== null
		) {
			return;
		}
		const controller = new AbortController();
		pollAbortController = controller;
		try {
			const poll = unwrap(
				await api.POST('/api/v1/auth/me/media-links/attempts/{attemptId}/poll', {
					params: { path: { attemptId: currentAttemptId } },
					signal: controller.signal
				})
			);
			if (pollAbortController === controller) {
				pollAbortController = null;
			}
			if (!isActiveFlow(token) || step !== 'verifying') return;
			consecutivePollErrors = 0;
			pollRetrying = false;
			expiresAtMs = poll.expiresAtMs;
			if (poll.pollIntervalSeconds != null) {
				pollIntervalSeconds = Math.max(2, poll.pollIntervalSeconds);
			}

			switch (poll.status) {
				case 'PENDING':
					pollOpened = false;
					scheduleNextPoll(token);
					break;
				case 'OPENED':
					pollOpened = true;
					scheduleNextPoll(token);
					break;
				case 'CONFIRM_REQUIRED': {
					stopPollTimer();
					const list =
						poll.candidates && poll.candidates.length > 0
							? poll.candidates
							: poll.candidate
								? [poll.candidate]
								: [];
					if (list.length === 0) {
						stopTimers();
						attemptId = null;
						statusMessage =
							`No matching active user was found on “${selectedServer?.serverName ?? 'this server'}”.`;
						step = 'not-found';
						callbacks.onFocusStep();
						break;
					}
					candidates = list;
					selectedCandidateId =
						list.length === 1 ? (poll.candidate?.mediaUserId ?? list[0]?.mediaUserId ?? '') : '';
					pinProtectedProfilesExcluded = Boolean(poll.pinProtectedProfilesExcluded);
					statusMessage = null;
					confirmError = null;
					step = 'confirm';
					announce('Verification complete. Confirm your profile to finish linking.');
					callbacks.onFocusStep();
					break;
				}
				case 'LINKED':
					stopTimers();
					attemptId = null;
					pendingRefreshOnClose = true;
					statusMessage = poll.message ?? 'Your media server profile is linked.';
					step = 'linked-complete';
					callbacks.onFocusStep();
					break;
				case 'ALREADY_LINKED':
					stopTimers();
					attemptId = null;
					pendingRefreshOnClose = true;
					statusMessage = poll.message ?? 'Your account is already linked to this profile.';
					step = 'already-linked';
					callbacks.onFocusStep();
					break;
				case 'EXPIRED':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ?? 'Verification session expired. Start again to try once more.';
					allowRetry = true;
					step = 'expired';
					callbacks.onFocusStep();
					break;
				case 'NOT_FOUND':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						`No matching active user was found on “${selectedServer?.serverName ?? 'this server'}”.`;
					allowRetry = true;
					step = 'not-found';
					callbacks.onFocusStep();
					break;
				case 'CONFLICT':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						'This media profile cannot be linked automatically. Please contact an administrator for assistance.';
					allowRetry = false;
					step = 'conflict';
					callbacks.onFocusStep();
					break;
				case 'DENIED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Account linking request was denied.';
					allowRetry = true;
					step = 'denied';
					callbacks.onFocusStep();
					break;
				case 'CANCELED': {
					stopTimers();
					attemptId = null;
					const disabledMidFlow = /no longer enabled/i.test(poll.message ?? '');
					statusMessage = poll.message ?? 'Verification session was canceled.';
					allowRetry = !disabledMidFlow;
					if (disabledMidFlow) {
						void invalidateMiruQueries(queryKeys.selfLinkOptions());
					}
					step = 'canceled';
					callbacks.onFocusStep();
					break;
				}
				default: {
					stopTimers();
					attemptId = null;
					const policyBlocked =
						Boolean(poll.pinProtectedProfilesExcluded) ||
						/PIN-protected|no longer active/i.test(poll.message ?? '');
					statusMessage = poll.message ?? 'Verification failed. Please try again.';
					if (policyBlocked) {
						allowRetry = false;
						step = 'conflict';
					} else {
						allowRetry = true;
						step = 'error';
					}
					callbacks.onFocusStep();
					break;
				}
			}
		} catch (err) {
			if (pollAbortController === controller) {
				pollAbortController = null;
			}
			if (!isActiveFlow(token) || isAbortError(err)) return;

			const isUpstreamAuth502 =
				err instanceof MiruApiError &&
				err.status === 502 &&
				(Boolean(err.type?.endsWith('/upstream-auth')) ||
					/session binding did not match/i.test(err.detail));
			const isTransient =
				!(err instanceof MiruApiError) || (err.status >= 500 && !isUpstreamAuth502);
			if (isTransient) {
				consecutivePollErrors += 1;
				if (consecutivePollErrors <= MAX_CONSECUTIVE_POLL_RETRIES) {
					pollRetrying = true;
					scheduleNextPoll(token);
					return;
				}
				stopTimers();
				cancelActiveAttempt();
				pollRetrying = false;
				statusMessage =
					err instanceof MiruApiError
						? err.detail
						: 'Connection interrupted while checking verification status. Please try again.';
				allowRetry = true;
				step = 'error';
				callbacks.onFocusStep();
				return;
			}

			stopTimers();
			attemptId = null;
			pollRetrying = false;
			if (err.status === 404) {
				statusMessage = 'Verification session expired — try again.';
				allowRetry = true;
				step = 'expired';
			} else if (err.status === 401 || err.status === 403) {
				statusMessage = err.detail;
				allowRetry = false;
				step = 'denied';
				void invalidateMiruQueries(queryKeys.selfLinkOptions());
			} else if (err.status === 409) {
				statusMessage = err.detail;
				allowRetry = false;
				step = 'conflict';
				void invalidateMiruQueries(queryKeys.selfLinkOptions());
			} else {
				statusMessage = err.detail;
				allowRetry = true;
				step = 'error';
			}
			callbacks.onFocusStep();
		}
	}

	async function handleConfirm() {
		const currentAttemptId = attemptId;
		const chosen = selectedCandidate;
		if (!currentAttemptId || !chosen || step !== 'confirm') return;
		const token = flowToken;
		const committedServerName = selectedServer?.serverName ?? null;
		stopTimers();
		step = 'confirming';
		statusMessage = null;
		confirmError = null;

		let result: ConfirmSelfLinkResponse;
		try {
			result = unwrap(
				await api.POST('/api/v1/auth/me/media-links/attempts/{attemptId}/confirm', {
					params: { path: { attemptId: currentAttemptId } },
					body: { mediaUserId: chosen.mediaUserId }
				})
			);
		} catch (err) {
			if (!isActiveFlow(token)) return;
			const isTransient = !(err instanceof MiruApiError) || err.status >= 500;
			if (isTransient) {
				// Preserve the verified attempt so the viewer can retry confirmation cleanly.
				confirmError =
					err instanceof MiruApiError
						? err.detail
						: 'Connection interrupted — please try confirming again.';
				step = 'confirm';
				startCountdown(token);
				return;
			}
			attemptId = null;
			if (err.status === 404) {
				statusMessage = 'Verification session expired — try again.';
				allowRetry = true;
				step = 'expired';
			} else if (err.status === 409) {
				statusMessage = err.detail;
				if (/expired/i.test(err.detail)) {
					allowRetry = true;
					step = 'expired';
				} else {
					allowRetry = false;
					step = 'conflict';
					void invalidateMiruQueries(queryKeys.selfLinkOptions());
				}
			} else if (err.status === 401 || err.status === 403) {
				statusMessage = err.detail;
				allowRetry = false;
				step = 'denied';
				void invalidateMiruQueries(queryKeys.selfLinkOptions());
			} else {
				statusMessage = err.detail;
				allowRetry = true;
				step = 'error';
			}
			callbacks.onFocusStep();
			return;
		}

		// Commit succeeded: isolate post-commit callbacks and refresh from turning a committed link into an error.
		attemptId = null;
		pendingRefreshOnClose = false;
		try {
			await callbacks.onLinked?.(result, committedServerName);
		} catch {
			// Callback failure must never mask a committed link.
		}
		if (isActiveFlow(token)) {
			callbacks.onClose();
		}
		await completeSelfLinkRefresh().catch(() => {});
	}

	function backToChooser() {
		abortPendingStart();
		cancelActiveAttempt();
		flowToken += 1;
		stopTimers();
		resetFlowState();
		selectedServer = null;
		step = 'choose';
		callbacks.onFocusStep();
	}

	async function handleCopy(kind: 'code' | 'url', value: string | null) {
		if (!value) return;
		const token = flowToken;
		manualCopyStarted = true;
		const successLabel = kind === 'code' ? 'Code copied' : 'Link copied';
		const ok = await clipboard.copy(kind, value, successLabel, 'Copy failed');
		if (!isActiveFlow(token)) return;
		if (ok) {
			announce(successLabel);
		} else if (clipboard.failedKey === kind) {
			announce('Copy failed');
		}
	}

	function handleManualCodeCopy(e: ClipboardEvent) {
		if (!code || !e.clipboardData) return;
		e.preventDefault();
		e.clipboardData.setData('text/plain', code);
	}

	function handleVisibilityVisible() {
		const token = flowToken;
		if (!isActiveFlow(token) || step !== 'verifying') return;
		nowTickMs = Date.now();
		stopPollTimer();
		void pollOnce(token);
	}

	function handleOpen(
		options: ReadonlyArray<SelfLinkServerOptionDto>,
		initialServerId: string | null
	) {
		abortPendingStart();
		flowToken += 1;
		stopTimers();
		resetFlowState();
		const preselected = initialServerId
			? options.find((opt) => opt.serverId === initialServerId) ?? null
			: null;
		if (preselected) {
			void startFlow(preselected);
		} else if (options.length === 1) {
			void startFlow(options[0]);
		} else {
			selectedServer = null;
			step = 'choose';
		}
	}

	function handleClose() {
		abortPendingStart();
		flowToken += 1;
		stopTimers();
		cancelActiveAttempt();
		flushDeferredRefresh();
	}

	return {
		get step() {
			return step;
		},
		get selectedServer() {
			return selectedServer;
		},
		get code() {
			return code;
		},
		get authUrl() {
			return authUrl;
		},
		get verificationUrl() {
			return verificationUrl;
		},
		get verificationOrigin() {
			return verificationOrigin;
		},
		get showCountdown() {
			return showCountdown;
		},
		get remainingCountdown() {
			return remainingCountdown;
		},
		get isLowTime() {
			return isLowTime;
		},
		get pollOpened() {
			return pollOpened;
		},
		get pollRetrying() {
			return pollRetrying;
		},
		get statusMessage() {
			return statusMessage;
		},
		get confirmError() {
			return confirmError;
		},
		get allowRetry() {
			return allowRetry;
		},
		get candidates() {
			return candidates;
		},
		get selectedCandidateId() {
			return selectedCandidateId;
		},
		set selectedCandidateId(next: string) {
			selectedCandidateId = next;
		},
		get selectedCandidate() {
			return selectedCandidate;
		},
		get pinProtectedProfilesExcluded() {
			return pinProtectedProfilesExcluded;
		},
		get copiedKind() {
			return clipboard.copiedKey;
		},
		get copyFailedKind() {
			return clipboard.failedKey;
		},
		get liveAnnouncement() {
			return liveAnnouncement;
		},
		get busy() {
			return busy;
		},
		startFlow,
		handleConfirm,
		backToChooser,
		handleCopy,
		handleManualCodeCopy,
		handleVisibilityVisible,
		handleOpen,
		handleClose
	};
}
