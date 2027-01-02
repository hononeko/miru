<script lang="ts">
	import { onDestroy, tick, untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Clock from '@lucide/svelte/icons/clock';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Info from '@lucide/svelte/icons/info';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ConfirmSelfLinkResponse,
		SelfLinkCandidateDto,
		SelfLinkServerOptionDto
	} from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyTextWhenReady, copyToClipboard } from '$lib/clipboard';
	import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import {
		completeSelfLinkRefresh,
		formatCodeForScreenReader,
		formatCountdownMmSs,
		formatSelfLinkFlowLabel,
		formatSiloDeviceCode,
		splitSiloDeviceCodeHalves
	} from '$lib/selfLinking';
	import { cn, safeHttpUrl } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type SelfLinkStep =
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

	type Props = {
		open: boolean;
		options: ReadonlyArray<SelfLinkServerOptionDto>;
		initialServerId?: string | null;
		onlinked?: (
			result: ConfirmSelfLinkResponse,
			serverName: string | null
		) => void | Promise<void>;
	};

	const MAX_CONSECUTIVE_POLL_RETRIES = 3;
	const LOW_TIME_WARNING_MS = 60_000;

	let {
		open = $bindable(false),
		options,
		initialServerId = null,
		onlinked
	}: Props = $props();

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

	let copiedKind = $state<'code' | 'url' | null>(null);
	let copyFailedKind = $state<'code' | 'url' | null>(null);
	let liveAnnouncement = $state('');
	let dialogContentEl = $state<HTMLDivElement | null>(null);
	let stepFocusEl = $state<HTMLElement | null>(null);

	let wasOpen = false;
	let flowToken = 0;
	let lastAnnouncement = '';
	let lowTimeAnnounced = false;
	let consecutivePollErrors = 0;
	let pollInFlight = false;
	let pendingRefreshOnClose = false;
	let startAbortController: AbortController | null = null;
	let pollAbortController: AbortController | null = null;
	let pollTimeoutId: ReturnType<typeof setTimeout> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;
	let copyResetTimerId: ReturnType<typeof setTimeout> | null = null;

	const currentUsername = $derived(authStore.principal?.username?.trim() || 'you');
	const miruDeviceLabel = $derived(`Miru (@${currentUsername})`);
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
	const canChooseAnotherServer = $derived(options.length > 1 && !initialServerId);

	const selectedCandidate = $derived(
		candidates.find((c) => c.mediaUserId === selectedCandidateId) ??
			(candidates.length === 1 ? candidates[0] : null)
	);

	const stepIndicators = $derived.by(() =>
		canChooseAnotherServer
			? ([
					{ step: 1, label: 'Server' },
					{ step: 2, label: 'Verify' },
					{ step: 3, label: 'Confirm' }
				] as const)
			: ([
					{ step: 1, label: 'Verify' },
					{ step: 2, label: 'Confirm' }
				] as const)
	);

	const showStepHeader = $derived(
		step === 'choose' ||
			step === 'starting' ||
			step === 'verifying' ||
			step === 'confirm' ||
			step === 'confirming' ||
			step === 'linked-complete' ||
			step === 'already-linked'
	);

	const activeStepNumber = $derived.by(() => {
		const offset = canChooseAnotherServer ? 1 : 0;
		if (step === 'choose') return 1;
		if (step === 'starting' || step === 'verifying') return 1 + offset;
		if (step === 'linked-complete' || step === 'already-linked') return stepIndicators.length + 1;
		return 2 + offset;
	});

	const modalTitle = $derived.by(() => {
		if (step === 'choose') return 'Link a Media Server';
		if (step === 'confirm' || step === 'confirming') return 'Confirm Your Profile';
		if (selectedServer) return `Link ${selectedServer.serverName}`;
		return 'Link a Media Server';
	});

	const modalDescription = $derived.by(() => {
		if (step === 'choose') {
			return 'Choose a media server to verify and link your profile without sharing passwords.';
		}
		if (step === 'confirm' || step === 'confirming') {
			return 'Verify that the media server profile below belongs to you before linking it to your Miru account.';
		}
		if (step === 'linked-complete' || step === 'already-linked') {
			return 'Your media server profile is linked to your Miru account.';
		}
		if (
			step === 'expired' ||
			step === 'not-found' ||
			step === 'conflict' ||
			step === 'denied' ||
			step === 'canceled' ||
			step === 'error'
		) {
			return 'Review the verification status below to retry or close.';
		}
		if (selectedServer?.flowType === 'QUICK_CONNECT') {
			return 'Approve this one-time Quick Connect code in Jellyfin to verify your profile.';
		}
		if (selectedServer?.flowType === 'SILO_DEVICE_LOGIN') {
			return 'Approve this one-time device code in Silo to verify your profile without sharing your password.';
		}
		if (selectedServer?.flowType === 'PLEX_PIN_OAUTH') {
			return 'Sign in with Plex to verify your profile once without storing your Plex token.';
		}
		return 'Verify your media server profile to link it to your Miru account.';
	});

	function isAbortError(err: unknown): boolean {
		return err instanceof Error && err.name === 'AbortError';
	}

	function announce(message: string) {
		const next = message === lastAnnouncement ? `${message}\u00A0` : message;
		lastAnnouncement = message;
		liveAnnouncement = next;
	}

	async function focusStepContainer() {
		await tick();
		(stepFocusEl ?? dialogContentEl)?.focus({ preventScroll: true });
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
		if (copyResetTimerId !== null) {
			clearTimeout(copyResetTimerId);
			copyResetTimerId = null;
		}
	}

	function isActiveFlow(token: number): boolean {
		return token === flowToken && open;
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
		copiedKind = null;
		copyFailedKind = null;
		lowTimeAnnounced = false;
		consecutivePollErrors = 0;
		pollInFlight = false;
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
				void focusStepContainer();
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
				void focusStepContainer();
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
				void focusStepContainer();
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
			void focusStepContainer();

			if (autoCopyPromise && trimmedCode) {
				void autoCopyPromise.then((ok) => {
					if (ok && isActiveFlow(token) && code === trimmedCode) {
						copiedKind = 'code';
						copyFailedKind = null;
						announce('Code copied');
						if (copyResetTimerId !== null) clearTimeout(copyResetTimerId);
						copyResetTimerId = setTimeout(() => {
							copyResetTimerId = null;
							if (copiedKind === 'code') copiedKind = null;
						}, 3000);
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
			void focusStepContainer();
		}
	}

	async function pollOnce(token: number) {
		const currentAttemptId = attemptId;
		if (!isActiveFlow(token) || !currentAttemptId || step !== 'verifying' || pollInFlight) return;
		pollInFlight = true;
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
			if (token === flowToken) {
				pollInFlight = false;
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
						void focusStepContainer();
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
					void focusStepContainer();
					break;
				}
				case 'LINKED':
					stopTimers();
					attemptId = null;
					pendingRefreshOnClose = true;
					statusMessage = poll.message ?? 'Your media server profile is linked.';
					step = 'linked-complete';
					void focusStepContainer();
					break;
				case 'ALREADY_LINKED':
					stopTimers();
					attemptId = null;
					pendingRefreshOnClose = true;
					statusMessage = poll.message ?? 'Your account is already linked to this profile.';
					step = 'already-linked';
					void focusStepContainer();
					break;
				case 'EXPIRED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Verification session expired. Start again to try once more.';
					allowRetry = true;
					step = 'expired';
					void focusStepContainer();
					break;
				case 'NOT_FOUND':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						`No matching active user was found on “${selectedServer?.serverName ?? 'this server'}”.`;
					allowRetry = true;
					step = 'not-found';
					void focusStepContainer();
					break;
				case 'CONFLICT':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						'This media profile cannot be linked automatically. Please contact an administrator for assistance.';
					allowRetry = false;
					step = 'conflict';
					void focusStepContainer();
					break;
				case 'DENIED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Account linking request was denied.';
					allowRetry = true;
					step = 'denied';
					void focusStepContainer();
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
					void focusStepContainer();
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
					void focusStepContainer();
					break;
				}
			}
		} catch (err) {
			if (pollAbortController === controller) {
				pollAbortController = null;
			}
			if (token === flowToken) {
				pollInFlight = false;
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
				void focusStepContainer();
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
			void focusStepContainer();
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
			void focusStepContainer();
			return;
		}

		// Commit succeeded: isolate post-commit callbacks and refresh from turning a committed link into an error.
		attemptId = null;
		pendingRefreshOnClose = false;
		try {
			await onlinked?.(result, committedServerName);
		} catch {
			// Callback failure must never mask a committed link.
		}
		if (isActiveFlow(token)) {
			open = false;
		}
		await completeSelfLinkRefresh().catch(() => {});
	}

	function handleConfirmSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (step === 'confirm') {
			void handleConfirm();
		}
	}

	function backToChooser() {
		abortPendingStart();
		cancelActiveAttempt();
		flowToken += 1;
		stopTimers();
		resetFlowState();
		selectedServer = null;
		step = 'choose';
		void focusStepContainer();
	}

	async function handleCopy(kind: 'code' | 'url', value: string | null) {
		if (!value) return;
		const ok = await copyToClipboard(value);
		if (copyResetTimerId !== null) clearTimeout(copyResetTimerId);
		if (ok) {
			copiedKind = kind;
			copyFailedKind = null;
			announce(kind === 'code' ? 'Code copied' : 'Link copied');
			copyResetTimerId = setTimeout(() => {
				copyResetTimerId = null;
				copiedKind = null;
			}, 2500);
		} else {
			copiedKind = null;
			copyFailedKind = kind;
			announce('Copy failed');
		}
	}

	function handleManualCodeCopy(e: ClipboardEvent) {
		if (!code || !e.clipboardData) return;
		e.preventDefault();
		e.clipboardData.setData('text/plain', code);
	}

	function handleOpenChange(next: boolean) {
		if (busy && !next) return;
		open = next;
	}

	$effect(() => {
		if (!open || step !== 'verifying' || typeof document === 'undefined') return;
		const token = flowToken;
		const onVisibilityChange = () => {
			if (document.visibilityState === 'visible' && isActiveFlow(token) && step === 'verifying') {
				nowTickMs = Date.now();
				stopPollTimer();
				void pollOnce(token);
			}
		};
		document.addEventListener('visibilitychange', onVisibilityChange);
		return () => {
			document.removeEventListener('visibilitychange', onVisibilityChange);
		};
	});

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			untrack(() => {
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
			});
		} else if (!open && wasOpen) {
			wasOpen = false;
			untrack(() => {
				abortPendingStart();
				flowToken += 1;
				stopTimers();
				cancelActiveAttempt();
				flushDeferredRefresh();
			});
		}
	});

	onDestroy(() => {
		abortPendingStart();
		flowToken += 1;
		stopTimers();
		cancelActiveAttempt();
		flushDeferredRefresh();
	});
</script>

{#snippet stepHeader()}
	<ol aria-label="Account linking steps" class="flex items-center gap-1.5 sm:gap-2">
		{#each stepIndicators as item, idx (item.step)}
			{@const active = activeStepNumber === item.step}
			{@const completed = activeStepNumber > item.step}
			<li
				aria-current={active ? 'step' : undefined}
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 py-1 font-heading text-xs font-semibold',
					active
						? 'bg-elevated text-fg-primary ring-1 ring-border-strong'
						: completed
							? 'text-fg-primary'
							: 'text-fg-muted'
				)}
			>
				<span
					class={cn(
						'inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full font-mono text-xs tabular-nums transition-colors duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						active
							? 'bg-primary text-primary-fg'
							: completed
								? 'bg-success-soft text-success'
								: 'bg-elevated text-fg-muted'
					)}
				>
					{#if completed}
						<Check aria-hidden="true" class="h-3 w-3" />
					{:else}
						{item.step}
					{/if}
				</span>
				<span>{item.label}</span>
			</li>
			{#if idx < stepIndicators.length - 1}
				<li
					aria-hidden="true"
					class="relative h-0.5 flex-1 overflow-hidden rounded-full bg-border"
				>
					<span
						data-step-connector={item.step}
						data-completed={completed ? 'true' : 'false'}
						class={cn(
							'block h-full w-full origin-left rounded-full bg-success/75 transition-transform duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							completed ? 'scale-x-100' : 'scale-x-0'
						)}
					></span>
				</li>
			{/if}
		{/each}
	</ol>
{/snippet}

<Modal
	{open}
	onOpenChange={handleOpenChange}
	onBeforeClose={(reason) =>
		!(reason === 'outside' && (step === 'verifying' || step === 'confirm'))
	}
	bind:contentRef={dialogContentEl}
	title={modalTitle}
	description={modalDescription}
	size="md"
	{busy}
	draggable={step !== 'verifying' && step !== 'confirm' && !busy}
	onsubmit={step === 'confirm' ? handleConfirmSubmit : undefined}
	headerExtra={showStepHeader ? stepHeader : undefined}
	smoothHeight
>
	<!-- Persistent live region outside interactive controls so announcements remain reliable -->
	<span role="status" aria-live="polite" class="sr-only">{liveAnnouncement}</span>

	{#if step === 'choose'}
		{#if options.length === 0}
			<div class="flex flex-col items-center gap-2.5 rounded-xl bg-elevated px-5 py-6 text-center">
				<Info aria-hidden="true" class="h-5 w-5 text-fg-muted" />
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
					No media servers available
				</p>
				<p class="max-w-sm text-xs text-fg-secondary text-pretty">
					No media servers are currently available for self-service linking. Ask an administrator if you need help linking a profile.
				</p>
			</div>
		{:else}
			<div class="flex flex-col gap-2.5">
				<p class="text-xs text-fg-secondary text-pretty">
					Select a server below to verify your profile. Miru never asks for or stores your media server password.
				</p>
				<ul aria-label="Media servers available for self-service linking" class="flex flex-col gap-2">
					{#each options as srv (srv.serverId)}
						<li>
							<button
								type="button"
								onclick={() => void startFlow(srv)}
								class="group flex min-h-12 w-full cursor-pointer items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-3 text-left transition-colors duration-150 hover:bg-subtle/65 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
							>
								<span class="flex min-w-0 flex-1 flex-col gap-1">
									<span class="flex flex-wrap items-center gap-2">
										<ServerBadge
											serverId={srv.serverId}
											serverType={srv.serverType}
											serverName={srv.serverName}
										/>
									</span>
									<span class="text-xs text-fg-muted">
										Verify with {formatSelfLinkFlowLabel(srv.flowType)}
									</span>
								</span>
								<ChevronRight
									aria-hidden="true"
									class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none"
								/>
							</button>
						</li>
					{/each}
				</ul>
			</div>
		{/if}
	{:else if step === 'starting'}
		<div role="status" aria-live="polite" class="flex flex-col items-center justify-center gap-3 py-10 text-center">
			<Loader2
				aria-hidden="true"
				class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none"
			/>
			<div class="space-y-1">
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
					{selectedServer?.flowType === 'PLEX_PIN_OAUTH'
						? 'Creating Plex sign-in link…'
						: selectedServer?.flowType === 'SILO_DEVICE_LOGIN'
							? 'Generating Silo device code…'
							: 'Generating Quick Connect code…'}
				</p>
				<p class="text-xs text-fg-muted text-pretty">
					Preparing a one-time verification session for {selectedServer?.serverName ?? 'your media server'}.
				</p>
			</div>
		</div>
	{:else if step === 'verifying' && selectedServer}
		{#if selectedServer.flowType === 'QUICK_CONNECT'}
			<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
				<div class="flex items-center justify-between gap-2 px-0.5">
					<div class="flex min-w-0 flex-col gap-1">
						<ServerBadge
							serverId={selectedServer.serverId}
							serverType={selectedServer.serverType}
							serverName={selectedServer.serverName}
						/>
						<span role="status" aria-live="polite" class="inline-flex items-center gap-1.5 text-xs text-fg-secondary">
							<Loader2
								aria-hidden="true"
								class="h-3 w-3 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none"
							/>
							{pollRetrying ? 'Connection interrupted — retrying…' : 'Waiting for Jellyfin approval…'}
						</span>
					</div>
					{#if showCountdown}
						<Tag
							tone={isLowTime ? 'warning' : 'accent'}
							mono
							aria-label={`Verification expires in ${remainingCountdown}`}
						>
							{#if isLowTime}
								<AlertTriangle aria-hidden="true" class="h-3 w-3" />
							{:else}
								<Clock aria-hidden="true" class="h-3 w-3" />
							{/if}
							{remainingCountdown}
						</Tag>
					{/if}
				</div>

				<div class="flex flex-col items-center gap-2.5 rounded-md bg-canvas px-4 py-5 text-center">
					<span
						tabindex="-1"
						bind:this={stepFocusEl}
						class="rounded-sm font-heading text-xs font-semibold text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Quick Connect code
					</span>
					<p
						data-testid="self-link-qc-code"
						aria-label={`Quick Connect code: ${formatCodeForScreenReader(code, 'QUICK_CONNECT')}`}
						oncopy={handleManualCodeCopy}
						class="max-w-full select-all break-words pl-[0.28em] font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-accent-hi sm:text-4xl"
					>
						{code}
					</p>
					<Button
						type="button"
						variant={verificationUrl ? 'outline' : 'primary'}
						size="sm"
						class="min-h-11 min-w-[7.5rem] sm:min-h-8"
						onclick={() => void handleCopy('code', code)}
					>
						<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
							<span
								class="miru-icon-swap-layer"
								data-active={copiedKind === 'code' ? 'true' : 'false'}
							>
								<Check class="h-3.5 w-3.5 text-success" />
							</span>
							<span
								class="miru-icon-swap-layer"
								data-active={copiedKind !== 'code' ? 'true' : 'false'}
							>
								<Copy class="h-3.5 w-3.5" />
							</span>
						</span>
						<span class={copiedKind === 'code' ? 'text-success' : ''}>
							{copiedKind === 'code' ? 'Code copied' : 'Copy code'}
						</span>
					</Button>
					{#if copyFailedKind === 'code'}
						<p class="text-xs text-fg-secondary text-pretty">
							Clipboard access isn’t available here — select and copy the code above.
						</p>
					{/if}
				</div>

				{#if verificationUrl}
					<a
						href={verificationUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={cn(buttonVariants({ variant: 'primary', size: 'md' }), 'min-h-11 w-full sm:min-h-9')}
					>
						<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
						Open Jellyfin Quick Connect
					</a>
				{/if}

				<p class="px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty">
					In Jellyfin, open your user menu → <strong class="font-semibold text-fg-primary">Quick Connect</strong> and enter this code, then return here to confirm your profile.
				</p>

				<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2.5 text-xs text-fg-secondary">
					<ShieldCheck aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
					<p class="text-pretty">
						Jellyfin will ask you to approve <strong class="font-semibold text-fg-primary">{miruDeviceLabel}</strong>. Only approve if you started this request.
					</p>
				</div>
			</div>
		{:else if selectedServer.flowType === 'SILO_DEVICE_LOGIN'}
			{@const siloCodeHalves = splitSiloDeviceCodeHalves(code)}
			<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
				<div class="flex items-center justify-between gap-2 px-0.5">
					<div class="flex min-w-0 flex-col gap-1">
						<ServerBadge
							serverId={selectedServer.serverId}
							serverType={selectedServer.serverType}
							serverName={selectedServer.serverName}
						/>
						<span role="status" aria-live="polite" class="inline-flex items-center gap-1.5 text-xs text-fg-secondary">
							{#if pollOpened && !pollRetrying}
								<CheckCircle2 aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-success" />
							{:else}
								<Loader2
									aria-hidden="true"
									class="h-3 w-3 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none"
								/>
							{/if}
							{pollRetrying
								? 'Connection interrupted — retrying…'
								: pollOpened
									? 'Approval page opened — finish approving in Silo…'
									: 'Waiting for Silo approval…'}
						</span>
					</div>
					{#if showCountdown}
						<Tag
							tone={isLowTime ? 'warning' : 'accent'}
							mono
							aria-label={`Verification expires in ${remainingCountdown}`}
						>
							{#if isLowTime}
								<AlertTriangle aria-hidden="true" class="h-3 w-3" />
							{:else}
								<Clock aria-hidden="true" class="h-3 w-3" />
							{/if}
							{remainingCountdown}
						</Tag>
					{/if}
				</div>

				<div class="flex flex-col items-center gap-2.5 rounded-md bg-canvas px-4 py-5 text-center">
					<span
						tabindex="-1"
						bind:this={stepFocusEl}
						class="rounded-sm font-heading text-xs font-semibold text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Device login code
					</span>
					<p
						data-testid="self-link-silo-code"
						aria-label={`Device login code: ${formatCodeForScreenReader(code, 'SILO_DEVICE_LOGIN')}`}
						oncopy={handleManualCodeCopy}
						class="max-w-full select-all break-words pl-[0.18em] font-mono text-3xl font-bold tracking-[0.18em] tabular-nums text-accent-hi sm:text-4xl"
					>
						{#if siloCodeHalves}
							<span class="inline-flex items-center justify-center gap-3">
								<span>{siloCodeHalves[0]}</span>
								<span>{siloCodeHalves[1]}</span>
							</span>
						{:else}
							{formatSiloDeviceCode(code)}
						{/if}
					</p>
					<Button
						type="button"
						variant={verificationUrl ? 'outline' : 'primary'}
						size="sm"
						class="min-h-11 min-w-[7.5rem] sm:min-h-8"
						onclick={() => void handleCopy('code', code)}
					>
						<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
							<span
								class="miru-icon-swap-layer"
								data-active={copiedKind === 'code' ? 'true' : 'false'}
							>
								<Check class="h-3.5 w-3.5 text-success" />
							</span>
							<span
								class="miru-icon-swap-layer"
								data-active={copiedKind !== 'code' ? 'true' : 'false'}
							>
								<Copy class="h-3.5 w-3.5" />
							</span>
						</span>
						<span class={copiedKind === 'code' ? 'text-success' : ''}>
							{copiedKind === 'code' ? 'Code copied' : 'Copy code'}
						</span>
					</Button>
					{#if copyFailedKind === 'code'}
						<p class="text-xs text-fg-secondary text-pretty">
							Clipboard access isn’t available here — select and copy the code above.
						</p>
					{/if}
				</div>

				{#if verificationUrl}
					<div class="flex flex-col gap-1.5">
						<div class="flex flex-col gap-2 sm:flex-row">
							<a
								href={verificationUrl}
								target="_blank"
								rel="noopener noreferrer"
								class={cn(
									buttonVariants({ variant: 'primary', size: 'md' }),
									'min-h-11 w-full sm:min-h-9 sm:w-auto sm:flex-1'
								)}
							>
								<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
								Open Silo approval page<span class="sr-only"> (opens in a new tab)</span>
							</a>
							<Button
								type="button"
								variant="outline"
								size="md"
								class="min-h-11 min-w-[9.5rem] w-full shrink-0 sm:min-h-9 sm:w-auto"
								onclick={() => void handleCopy('url', verificationUrl)}
							>
								<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
									<span
										class="miru-icon-swap-layer"
										data-active={copiedKind === 'url' ? 'true' : 'false'}
									>
										<Check class="h-3.5 w-3.5 text-success" />
									</span>
									<span
										class="miru-icon-swap-layer"
										data-active={copiedKind !== 'url' ? 'true' : 'false'}
									>
										<Copy class="h-3.5 w-3.5" />
									</span>
								</span>
								<span class={copiedKind === 'url' ? 'text-success' : ''}>
									{copiedKind === 'url' ? 'Link copied' : 'Copy approval link'}
								</span>
							</Button>
						</div>
						{#if verificationOrigin}
							<p
								data-testid="self-link-silo-origin"
								class="truncate px-0.5 font-mono text-xs text-fg-muted"
								title={verificationOrigin}
							>
								{verificationOrigin}
							</p>
						{/if}
					</div>

					{#if copyFailedKind === 'url'}
						<div class="flex flex-col gap-1.5 rounded-md bg-canvas px-3 py-2.5 text-xs">
							<p class="text-fg-secondary text-pretty">
								Clipboard access isn’t available here — select and copy below:
							</p>
							<p
								data-testid="self-link-silo-url-fallback"
								class="select-all break-all font-mono text-xs text-fg-primary"
							>
								{verificationUrl}
							</p>
						</div>
					{/if}
				{/if}

				<p class="px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty">
					{#if verificationUrl}
						Open the Silo approval page above and approve this code (paste it if it isn’t pre-filled), then return here to confirm your profile.
					{:else}
						In Silo, open <code class="font-mono text-fg-primary">/activate</code> (or your device activation page) and enter this code to approve, then return here to confirm your profile. An administrator can set External URL for a one-tap link.
					{/if}
				</p>

				<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2.5 text-xs text-fg-secondary">
					<ShieldCheck aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
					<p class="text-pretty">
						Silo will ask you to approve <strong class="font-semibold text-fg-primary">{miruDeviceLabel}</strong>. Only approve if you started this request.
					</p>
				</div>
			</div>
		{:else}
			<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
				<div class="flex items-center justify-between gap-2 px-0.5">
					<div class="flex min-w-0 flex-col gap-1">
						<ServerBadge
							serverId={selectedServer.serverId}
							serverType={selectedServer.serverType}
							serverName={selectedServer.serverName}
						/>
						<span role="status" aria-live="polite" class="inline-flex items-center gap-1.5 text-xs text-fg-secondary">
							<Loader2
								aria-hidden="true"
								class="h-3 w-3 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none"
							/>
							{pollRetrying
								? 'Connection interrupted — retrying…'
								: pollOpened
									? 'Sign-in opened — finish approving in Plex…'
									: 'Waiting for Plex authorization…'}
						</span>
					</div>
					{#if showCountdown}
						<Tag
							tone={isLowTime ? 'warning' : 'accent'}
							mono
							aria-label={`Verification expires in ${remainingCountdown}`}
						>
							{#if isLowTime}
								<AlertTriangle aria-hidden="true" class="h-3 w-3" />
							{:else}
								<Clock aria-hidden="true" class="h-3 w-3" />
							{/if}
							{remainingCountdown}
						</Tag>
					{/if}
				</div>

				<p
					tabindex="-1"
					bind:this={stepFocusEl}
					class="rounded-sm px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Continue to Plex in a new tab to verify your account, then return here to confirm your profile.
				</p>

				<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2 text-xs text-fg-secondary">
					<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<p class="text-pretty">
						Plex Managed Home users don’t have a separate <code class="font-mono text-fg-primary">plex.tv</code> sign-in and require an administrator to link their profile.
					</p>
				</div>

				{#if authUrl}
					<div class="flex flex-col gap-2 sm:flex-row">
						<a
							href={authUrl}
							target="_blank"
							rel="noopener noreferrer"
							class={cn(
								buttonVariants({ variant: 'primary', size: 'md' }),
								'min-h-11 w-full sm:min-h-9 sm:w-auto sm:flex-1'
							)}
						>
							<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
							Sign in with Plex
						</a>
						<Button
							type="button"
							variant="outline"
							size="md"
							class="min-h-11 min-w-[9.5rem] w-full shrink-0 sm:min-h-9 sm:w-auto"
							onclick={() => void handleCopy('url', authUrl)}
						>
							<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
								<span
									class="miru-icon-swap-layer"
									data-active={copiedKind === 'url' ? 'true' : 'false'}
								>
									<Check class="h-3.5 w-3.5 text-success" />
								</span>
								<span
									class="miru-icon-swap-layer"
									data-active={copiedKind !== 'url' ? 'true' : 'false'}
								>
									<Copy class="h-3.5 w-3.5" />
								</span>
							</span>
							<span class={copiedKind === 'url' ? 'text-success' : ''}>
								{copiedKind === 'url' ? 'Link copied' : 'Copy sign-in link'}
							</span>
						</Button>
					</div>

					{#if copyFailedKind === 'url'}
						<div class="flex flex-col gap-1.5 rounded-md bg-canvas px-3 py-2.5 text-xs">
							<p class="text-fg-secondary text-pretty">
								Clipboard access isn’t available here — select and copy below:
							</p>
							<p
								data-testid="self-link-plex-url-fallback"
								class="select-all break-all font-mono text-xs text-fg-primary"
							>
								{authUrl}
							</p>
						</div>
					{/if}
				{/if}

				<p class="px-0.5 text-xs text-fg-muted text-pretty">
					Plex records this verification under <strong class="font-medium text-fg-secondary">Authorized Devices</strong>; Miru reads your Plex user ID once and discards the token immediately.
				</p>
			</div>
		{/if}
	{:else if step === 'confirm' && selectedServer}
		<div class="flex flex-col gap-3">
			{#if confirmError}
				<div role="alert" class="rounded-lg border border-danger/45 bg-danger-soft px-3.5 py-2.5 text-xs text-danger text-pretty">
					{confirmError}
				</div>
			{/if}

			<div
				data-testid="self-link-confirm-card"
				class="flex flex-col gap-3 rounded-2xl bg-elevated p-3"
			>
				<div class="flex flex-wrap items-center justify-between gap-2 px-0.5">
					<div class="flex flex-wrap items-center gap-2">
						<ServerBadge
							serverId={selectedServer.serverId}
							serverType={selectedServer.serverType}
							serverName={selectedServer.serverName}
						/>
						<StatusBadge tone="success">Verified</StatusBadge>
					</div>
					{#if showCountdown}
						<Tag
							tone={isLowTime ? 'warning' : 'accent'}
							mono
							aria-label={`Verification expires in ${remainingCountdown}`}
						>
							{#if isLowTime}
								<AlertTriangle aria-hidden="true" class="h-3 w-3" />
							{:else}
								<Clock aria-hidden="true" class="h-3 w-3" />
							{/if}
							{remainingCountdown}
						</Tag>
					{/if}
				</div>

				{#if candidates.length > 1}
					<fieldset class="flex flex-col gap-1.5">
						<legend
							tabindex="-1"
							bind:this={stepFocusEl}
							class="mb-1.5 rounded-sm px-0.5 font-heading text-xs font-semibold text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							Select your profile to link
						</legend>
						{#each candidates as item (item.mediaUserId)}
							{@const checked = selectedCandidateId === item.mediaUserId}
							{@const profileTitle = item.displayName || item.username}
							<label
								class={cn(
									'flex min-h-11 cursor-pointer items-center justify-between gap-3 rounded-md px-3 py-2.5 transition-colors has-[:focus-visible]:outline-2 has-[:focus-visible]:outline-offset-2 has-[:focus-visible]:outline-focus-ring',
									checked ? 'bg-accent-soft ring-1 ring-switch-on' : 'bg-canvas hover:bg-subtle/50'
								)}
							>
								<span class="flex min-w-0 items-center gap-2.5">
									<input
										type="radio"
										name="self-link-candidate"
										value={item.mediaUserId}
										{checked}
										onchange={() => (selectedCandidateId = item.mediaUserId)}
										class="shrink-0 accent-switch-on"
									/>
									<span class="flex min-w-0 flex-col">
										<span
											title={profileTitle}
											class="truncate font-heading text-sm font-semibold text-fg-primary"
										>
											{profileTitle}
										</span>
										{#if item.displayName && item.displayName !== item.username}
											<span
												title={`@${item.username}`}
												class="truncate text-xs text-fg-muted"
											>
												@{item.username}
											</span>
										{/if}
									</span>
								</span>
							</label>
						{/each}
					</fieldset>
					<div class="flex items-center gap-1.5 px-0.5 text-xs text-fg-secondary">
						<ArrowRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
						<span>Linking to Miru</span>
						<span class="font-medium text-fg-primary">@{currentUsername}</span>
					</div>
				{:else if selectedCandidate}
					{@const singleTitle = selectedCandidate.displayName || selectedCandidate.username}
					<div class="flex flex-col gap-2 rounded-md bg-canvas px-3.5 py-3 sm:flex-row sm:items-center sm:justify-between">
						<div class="min-w-0">
							<p
								tabindex="-1"
								bind:this={stepFocusEl}
								title={singleTitle}
								class="truncate rounded-sm font-heading text-sm font-semibold text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								{singleTitle}
							</p>
							{#if selectedCandidate.displayName && selectedCandidate.displayName !== selectedCandidate.username}
								<p
									title={`@${selectedCandidate.username}`}
									class="truncate text-xs text-fg-muted"
								>
									@{selectedCandidate.username}
								</p>
							{/if}
						</div>
						<div class="flex shrink-0 items-center gap-1.5 text-xs text-fg-secondary">
							<ArrowRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
							<span>Miru</span>
							<span class="font-medium text-fg-primary">@{currentUsername}</span>
						</div>
					</div>
				{/if}

				{#if pinProtectedProfilesExcluded}
					<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2 text-xs text-fg-secondary">
						<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
						<p class="text-pretty">
							PIN-protected profiles were excluded from automatic linking. Ask an administrator if you need to link a PIN-protected profile.
						</p>
					</div>
				{/if}

				<p class="px-0.5 text-xs text-fg-secondary text-pretty">
					Linking connects your playback history, personal highlights, and stats from {selectedServer.serverName} to your Miru account. Only an administrator can change or remove links afterward.
				</p>
			</div>
		</div>
	{:else if step === 'confirming'}
		<div role="status" aria-live="polite" class="flex flex-col items-center justify-center gap-3 py-10 text-center">
			<Loader2
				aria-hidden="true"
				class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none"
			/>
			<p class="font-heading text-sm font-semibold text-fg-primary">
				Linking your profile…
			</p>
		</div>
	{:else if step === 'already-linked' || step === 'linked-complete'}
		<div role="status" class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
			<CheckCircle2 aria-hidden="true" class="h-6 w-6 text-success" />
			<div class="max-w-sm space-y-1">
				<p
					tabindex="-1"
					bind:this={stepFocusEl}
					class="rounded-sm font-heading text-sm font-semibold text-fg-primary text-balance focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					{step === 'linked-complete' ? 'Account linked' : 'Already linked'}
				</p>
				<p class="text-xs text-fg-secondary text-pretty">
					{statusMessage ?? 'Your account is linked to this media server profile.'}
				</p>
			</div>
		</div>
	{:else if step === 'expired'}
		<div role="alert" class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<AlertTriangle aria-hidden="true" class="h-6 w-6 text-warning" />
			<div class="max-w-sm space-y-1">
				<p
					tabindex="-1"
					bind:this={stepFocusEl}
					class="rounded-sm font-heading text-sm font-semibold text-fg-primary text-balance focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Verification expired
				</p>
				<p class="text-xs text-fg-secondary text-pretty">
					{statusMessage ?? 'Verification session expired. Start again to try once more.'}
				</p>
			</div>
		</div>
	{:else if step === 'not-found'}
		<div role="alert" class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<AlertTriangle aria-hidden="true" class="h-6 w-6 text-warning" />
			<div class="max-w-sm space-y-1">
				<p
					tabindex="-1"
					bind:this={stepFocusEl}
					class="rounded-sm font-heading text-sm font-semibold text-fg-primary text-balance focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					No matching user found
				</p>
				<p class="text-xs text-fg-secondary text-pretty">
					{statusMessage ??
						`No matching active user was found on ${selectedServer?.serverName ?? 'this server'}. Make sure you verified with an account that has access to this server, or contact an administrator.`}
				</p>
			</div>
		</div>
	{:else if step === 'conflict' || step === 'denied' || step === 'canceled' || step === 'error'}
		<div
			role="alert"
			class={cn(
				'flex flex-col items-center gap-3 rounded-xl px-5 py-6 text-center',
				step === 'error' ? 'bg-danger-soft' : 'bg-elevated'
			)}
		>
			<AlertTriangle
				aria-hidden="true"
				class={cn('h-6 w-6', step === 'error' ? 'text-danger' : 'text-warning')}
			/>
			<div class="max-w-sm space-y-1">
				<p
					tabindex="-1"
					bind:this={stepFocusEl}
					class="rounded-sm font-heading text-sm font-semibold text-fg-primary text-balance focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					{#if step === 'conflict'}
						Unable to link automatically
					{:else if step === 'denied'}
						{allowRetry ? 'Approval denied' : 'Verification unavailable'}
					{:else if step === 'canceled'}
						Verification canceled
					{:else}
						Verification failed
					{/if}
				</p>
				<p class={cn('text-xs text-pretty', step === 'error' ? 'text-danger' : 'text-fg-secondary')}>
					{statusMessage ?? 'Something went wrong while verifying your media account.'}
				</p>
			</div>
		</div>
	{/if}

	{#snippet footer()}
		{#if step === 'choose'}
			<div class="ml-auto flex items-center gap-2">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Cancel
				</Button>
			</div>
		{:else if step === 'confirm'}
			{#if canChooseAnotherServer}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={backToChooser}
				>
					Choose another server
				</Button>
			{/if}
			<div class="ml-auto flex flex-wrap items-center justify-end gap-2">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Cancel
				</Button>
				<Button
					type="submit"
					variant="primary"
					size="sm"
					class="min-h-11 sm:min-h-8"
					disabled={!selectedCandidate}
				>
					Confirm link
				</Button>
			</div>
		{:else if step === 'expired' || step === 'not-found' || step === 'denied' || step === 'canceled' || step === 'error'}
			{#if canChooseAnotherServer}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={backToChooser}
				>
					Choose another server
				</Button>
			{/if}
			<div class="ml-auto flex items-center gap-2">
				<Button
					type="button"
					variant={allowRetry && selectedServer ? 'ghost' : 'secondary'}
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Close
				</Button>
				{#if allowRetry && selectedServer}
					<Button
						type="button"
						variant="primary"
						size="sm"
						class="min-h-11 sm:min-h-8"
						onclick={() => {
							if (selectedServer) void startFlow(selectedServer);
						}}
					>
						Try again
					</Button>
				{/if}
			</div>
		{:else if step === 'conflict' || step === 'already-linked' || step === 'linked-complete'}
			{#if canChooseAnotherServer && step === 'conflict'}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={backToChooser}
				>
					Choose another server
				</Button>
			{/if}
			<div class="ml-auto flex items-center gap-2">
				<Button
					type="button"
					variant="secondary"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Close
				</Button>
			</div>
		{:else}
			{#if canChooseAnotherServer && (step === 'verifying' || step === 'starting')}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={backToChooser}
				>
					Choose another server
				</Button>
			{/if}
			<div class="ml-auto flex items-center gap-2">
				{#if step === 'verifying' && (selectedServer?.flowType === 'QUICK_CONNECT' || selectedServer?.flowType === 'SILO_DEVICE_LOGIN')}
					<Button
						type="button"
						variant="ghost"
						size="sm"
						class="min-h-11 sm:min-h-8"
						onclick={() => {
							if (selectedServer) void startFlow(selectedServer);
						}}
					>
						New code
					</Button>
				{/if}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					disabled={busy}
					onclick={() => (open = false)}
				>
					Cancel
				</Button>
			</div>
		{/if}
	{/snippet}
</Modal>
