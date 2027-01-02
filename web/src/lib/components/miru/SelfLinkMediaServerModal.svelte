<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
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
	import Tag from '$components/ui/Tag.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import {
		completeSelfLinkRefresh,
		formatCountdownMmSs,
		formatSelfLinkFlowLabel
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
		onlinked?: (result: ConfirmSelfLinkResponse) => void | Promise<void>;
	};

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
	let pollIntervalSeconds = $state(2);
	let nowTickMs = $state(Date.now());
	let pollOpened = $state(false);
	let statusMessage = $state<string | null>(null);

	let candidates = $state.raw<SelfLinkCandidateDto[]>([]);
	let selectedCandidateId = $state('');
	let pinProtectedProfilesExcluded = $state(false);

	let copiedKind = $state<'code' | 'url' | null>(null);
	let copyAnnouncement = $state('');
	let lastCopyAnnouncement = '';

	let wasOpen = false;
	let flowToken = 0;
	let pollTimeoutId: ReturnType<typeof setTimeout> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;
	let copyResetTimerId: ReturnType<typeof setTimeout> | null = null;

	const currentUsername = $derived(authStore.principal?.username?.trim() || 'you');
	const miruDeviceLabel = $derived(`Miru (@${currentUsername})`);
	const remainingCountdown = $derived(formatCountdownMmSs(expiresAtMs - nowTickMs));
	const busy = $derived(step === 'starting' || step === 'confirming');
	const canChooseAnotherServer = $derived(options.length > 1 && !initialServerId);

	const selectedCandidate = $derived(
		candidates.find((c) => c.mediaUserId === selectedCandidateId) ??
			(candidates.length === 1 ? candidates[0] : null)
	);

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
		if (selectedServer?.flowType === 'QUICK_CONNECT') {
			return 'Approve this one-time Quick Connect code in Jellyfin to verify your profile.';
		}
		if (selectedServer?.flowType === 'PLEX_PIN_OAUTH') {
			return 'Sign in with Plex to verify your profile once without storing your Plex token.';
		}
		return 'Verify your media server profile to link it to your Miru account.';
	});

	function stopPollTimer() {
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

	function resetFlowState() {
		code = null;
		authUrl = null;
		verificationUrl = null;
		expiresAtMs = 0;
		pollIntervalSeconds = 2;
		pollOpened = false;
		statusMessage = null;
		candidates = [];
		selectedCandidateId = '';
		pinProtectedProfilesExcluded = false;
		copiedKind = null;
		copyAnnouncement = '';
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
			if (nowTickMs >= expiresAtMs && (step === 'verifying' || step === 'confirm')) {
				stopTimers();
				if (step === 'verifying') {
					cancelActiveAttempt();
				} else {
					attemptId = null;
				}
				statusMessage = 'Verification session expired. Start again to try once more.';
				step = 'expired';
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
		cancelActiveAttempt();
		flowToken += 1;
		const token = flowToken;
		stopTimers();
		resetFlowState();
		selectedServer = server;
		step = 'starting';

		try {
			const started = unwrap(
				await api.POST('/api/v1/auth/me/media-links/start', {
					body: { serverId: server.serverId }
				})
			);
			if (!isActiveFlow(token)) {
				cancelAttemptBestEffort(started.attemptId);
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
				return;
			}

			attemptId = started.attemptId;
			code = started.code ?? null;
			authUrl = validAuthUrl;
			verificationUrl = validVerificationUrl;
			expiresAtMs = started.expiresAtMs;
			pollIntervalSeconds = Math.max(2, started.pollIntervalSeconds ?? 2);
			step = 'verifying';
			startCountdown(token);
			scheduleNextPoll(token);
		} catch (err) {
			if (!isActiveFlow(token)) return;
			statusMessage =
				err instanceof MiruApiError ? err.detail : 'Unable to start account verification.';
			step = 'error';
		}
	}

	async function pollOnce(token: number) {
		const currentAttemptId = attemptId;
		if (!isActiveFlow(token) || !currentAttemptId || step !== 'verifying') return;
		try {
			const poll = unwrap(
				await api.POST('/api/v1/auth/me/media-links/attempts/{attemptId}/poll', {
					params: { path: { attemptId: currentAttemptId } }
				})
			);
			if (!isActiveFlow(token) || step !== 'verifying') return;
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
					candidates = list;
					selectedCandidateId = poll.candidate?.mediaUserId ?? list[0]?.mediaUserId ?? '';
					pinProtectedProfilesExcluded = Boolean(poll.pinProtectedProfilesExcluded);
					statusMessage = null;
					step = 'confirm';
					break;
				}
				case 'ALREADY_LINKED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Your account is already linked to this profile.';
					step = 'already-linked';
					void completeSelfLinkRefresh();
					break;
				case 'EXPIRED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Verification session expired. Start again to try once more.';
					step = 'expired';
					break;
				case 'NOT_FOUND':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						`No matching active user was found on '${selectedServer?.serverName ?? 'this server'}'.`;
					step = 'not-found';
					break;
				case 'CONFLICT':
					stopTimers();
					attemptId = null;
					statusMessage =
						poll.message ??
						'This media profile cannot be linked automatically. Please contact an administrator for assistance.';
					step = 'conflict';
					break;
				case 'DENIED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Account linking request was denied.';
					step = 'denied';
					break;
				case 'CANCELED':
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Account linking session was canceled.';
					step = 'canceled';
					break;
				default:
					stopTimers();
					attemptId = null;
					statusMessage = poll.message ?? 'Verification failed. Please try again.';
					step = 'error';
					break;
			}
		} catch (err) {
			if (!isActiveFlow(token)) return;
			stopTimers();
			attemptId = null;
			if (err instanceof MiruApiError && err.status === 404) {
				statusMessage = 'Pairing session expired — try again.';
				step = 'expired';
			} else {
				statusMessage =
					err instanceof MiruApiError ? err.detail : 'Failed to check verification status.';
				step = 'error';
			}
		}
	}

	async function handleConfirm() {
		const currentAttemptId = attemptId;
		const chosen = selectedCandidate;
		if (!currentAttemptId || !chosen || step !== 'confirm') return;
		const token = flowToken;
		stopTimers();
		step = 'confirming';
		statusMessage = null;

		try {
			const result = unwrap(
				await api.POST('/api/v1/auth/me/media-links/attempts/{attemptId}/confirm', {
					params: { path: { attemptId: currentAttemptId } },
					body: { mediaUserId: chosen.mediaUserId }
				})
			);
			attemptId = null;
			await completeSelfLinkRefresh();
			if (!isActiveFlow(token)) return;
			await onlinked?.(result);
			open = false;
		} catch (err) {
			if (!isActiveFlow(token)) return;
			attemptId = null;
			if (err instanceof MiruApiError && err.status === 404) {
				statusMessage = 'Pairing session expired — try again.';
				step = 'expired';
			} else if (err instanceof MiruApiError && err.status === 409) {
				statusMessage = err.detail;
				step = /expired/i.test(err.detail) ? 'expired' : 'conflict';
			} else {
				statusMessage =
					err instanceof MiruApiError ? err.detail : 'Failed to confirm media account link.';
				step = 'error';
			}
		}
	}

	function backToChooser() {
		cancelActiveAttempt();
		flowToken += 1;
		stopTimers();
		resetFlowState();
		selectedServer = null;
		step = 'choose';
	}

	function announceCopy(message: string) {
		const next = message === lastCopyAnnouncement ? `${message}\u00A0` : message;
		lastCopyAnnouncement = message;
		copyAnnouncement = next;
	}

	async function handleCopy(kind: 'code' | 'url', value: string | null) {
		if (!value) return;
		const ok = await copyToClipboard(value);
		if (copyResetTimerId !== null) clearTimeout(copyResetTimerId);
		if (ok) {
			copiedKind = kind;
			announceCopy(kind === 'code' ? 'Code copied' : 'Link copied');
		} else {
			copiedKind = null;
			announceCopy('Copy failed');
		}
		copyResetTimerId = setTimeout(() => {
			copyResetTimerId = null;
			copiedKind = null;
			copyAnnouncement = '';
		}, 2500);
	}

	function handleOpenChange(next: boolean) {
		if (busy && !next) return;
		open = next;
	}

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			untrack(() => {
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
				flowToken += 1;
				stopTimers();
				cancelActiveAttempt();
			});
		}
	});

	onDestroy(() => {
		flowToken += 1;
		stopTimers();
		cancelActiveAttempt();
	});
</script>

<Modal
	{open}
	onOpenChange={handleOpenChange}
	title={modalTitle}
	description={modalDescription}
	size="md"
	{busy}
	smoothHeight
>
	<!-- Live region outside copy buttons so screen readers announce clipboard feedback reliably -->
	<span role="status" aria-live="polite" class="sr-only">{copyAnnouncement}</span>

	{#if step === 'choose'}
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
						: 'Generating Quick Connect code…'}
				</p>
				<p class="text-xs text-fg-muted text-pretty">
					Preparing a one-time verification session for {selectedServer?.serverName ?? 'your media server'}.
				</p>
			</div>
		</div>
	{:else if step === 'verifying' && selectedServer}
		{#if selectedServer.flowType === 'QUICK_CONNECT'}
			<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
				<div class="flex items-center justify-between gap-2">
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
							Waiting for Jellyfin approval…
						</span>
					</div>
					<Tag tone="accent" mono>{remainingCountdown}</Tag>
				</div>

				<div class="flex flex-col items-center gap-2.5 rounded-lg bg-canvas px-4 py-5 text-center">
					<span class="font-heading text-xs font-semibold text-fg-muted">Quick Connect code</span>
					<p
						data-testid="self-link-qc-code"
						class="select-all font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-accent-hi sm:text-4xl"
					>
						{code}
					</p>
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 sm:min-h-8"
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
				</div>

				<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
					In Jellyfin, open your user menu → <strong class="font-semibold text-fg-primary">Quick Connect</strong> and enter this code.
				</p>

				<div class="flex items-start gap-2 rounded-lg bg-canvas/80 px-3 py-2.5 text-xs text-fg-secondary">
					<ShieldCheck aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
					<p class="text-pretty">
						Jellyfin will ask you to approve <span class="font-mono font-medium text-fg-primary">{miruDeviceLabel}</span>. Only approve if you started this request.
					</p>
				</div>
			</div>
		{:else}
			<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
				<div class="flex items-center justify-between gap-2">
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
							{pollOpened
								? 'Sign-in opened — finish approving in Plex…'
								: 'Waiting for Plex authorization…'}
						</span>
					</div>
					<Tag tone="accent" mono>{remainingCountdown}</Tag>
				</div>

				<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
					Continue to Plex in a new tab to verify your account, then return here to confirm your profile.
				</p>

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
							class="min-h-11 w-full shrink-0 sm:min-h-9 sm:w-auto"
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
				{:else if verificationUrl}
					<a
						href={verificationUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={cn(buttonVariants({ variant: 'primary', size: 'md' }), 'min-h-11 w-full sm:min-h-9')}
					>
						<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
						Open verification page
					</a>
				{/if}

				<div class="flex items-start gap-2 rounded-lg bg-canvas/80 px-3 py-2.5 text-xs text-fg-secondary">
					<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<div class="space-y-1 text-pretty">
						<p>
							Plex Managed Home users do not have a separate <code class="font-mono text-fg-primary">plex.tv</code> sign-in and require an administrator to link their profile.
						</p>
						<p class="text-fg-muted">
							Plex records this verification under <strong class="font-medium text-fg-secondary">Authorized Devices</strong>; Miru reads your Plex user ID once and discards the token immediately.
						</p>
					</div>
				</div>
			</div>
		{/if}
	{:else if step === 'confirm' && selectedServer}
		<div class="flex flex-col gap-3.5">
			<div class="flex items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					{candidates.length > 1 ? 'Select your profile to link' : 'Is this you?'}
				</span>
				<Tag tone="neutral" mono>{remainingCountdown}</Tag>
			</div>

			{#if candidates.length > 1}
				<div role="radiogroup" aria-label="Verified media server profiles" class="flex flex-col gap-2">
					{#each candidates as item (item.mediaUserId)}
						{@const checked = selectedCandidateId === item.mediaUserId}
						<label
							class={cn(
								'flex min-h-11 cursor-pointer items-center justify-between gap-3 rounded-xl px-3.5 py-2.5 transition-colors',
								checked ? 'bg-accent-soft ring-1 ring-accent' : 'bg-elevated hover:bg-subtle/65'
							)}
						>
							<span class="flex min-w-0 items-center gap-2.5">
								<input
									type="radio"
									name="self-link-candidate"
									value={item.mediaUserId}
									{checked}
									onchange={() => (selectedCandidateId = item.mediaUserId)}
									class="shrink-0 accent-accent"
								/>
								<span class="flex min-w-0 flex-col">
									<span class="truncate font-heading text-sm font-semibold text-fg-primary">
										{item.displayName || item.username}
									</span>
									{#if item.displayName && item.displayName !== item.username}
										<span class="truncate text-xs text-fg-muted">@{item.username}</span>
									{/if}
								</span>
							</span>
							<ServerBadge
								serverId={selectedServer.serverId}
								serverType={selectedServer.serverType}
								serverName={selectedServer.serverName}
								compact
							/>
						</label>
					{/each}
				</div>
			{:else if selectedCandidate}
				<div
					data-testid="self-link-confirm-card"
					class="flex flex-col gap-3 rounded-xl bg-elevated p-4"
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<ServerBadge
							serverId={selectedServer.serverId}
							serverType={selectedServer.serverType}
							serverName={selectedServer.serverName}
						/>
						<Tag tone="accent">Verified</Tag>
					</div>

					<div class="flex flex-col gap-2 rounded-lg bg-canvas px-3.5 py-3 sm:flex-row sm:items-center sm:justify-between">
						<div class="min-w-0">
							<p class="truncate font-heading text-sm font-semibold text-fg-primary">
								{selectedCandidate.displayName || selectedCandidate.username}
							</p>
							{#if selectedCandidate.displayName && selectedCandidate.displayName !== selectedCandidate.username}
								<p class="truncate text-xs text-fg-muted">@{selectedCandidate.username}</p>
							{/if}
						</div>
						<div class="flex shrink-0 items-center gap-1.5 text-xs text-fg-secondary">
							<ArrowRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
							<span>Miru</span>
							<span class="font-mono font-medium text-fg-primary">@{currentUsername}</span>
						</div>
					</div>

					<p class="text-xs text-fg-secondary text-pretty">
						Linking connects your playback history, personal highlights, and stats from {selectedServer.serverName} to your Miru account. Only an administrator can change or remove links afterward.
					</p>
				</div>
			{/if}

			{#if pinProtectedProfilesExcluded}
				<div class="flex items-start gap-2 rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary">
					<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<p class="text-pretty">
						PIN-protected profiles were excluded from automatic linking. Ask an administrator if you need to link a PIN-protected profile.
					</p>
				</div>
			{/if}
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
	{:else if step === 'already-linked'}
		<div role="status" class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
			<CheckCircle2 aria-hidden="true" class="h-6 w-6 text-success" />
			<div class="max-w-sm space-y-1">
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
					Already linked
				</p>
				<p class="text-xs text-fg-secondary text-pretty">
					{statusMessage ?? 'Your account is already linked to this media server profile.'}
				</p>
			</div>
		</div>
	{:else if step === 'expired'}
		<div role="alert" class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<AlertTriangle aria-hidden="true" class="h-6 w-6 text-warning" />
			<div class="max-w-sm space-y-1">
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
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
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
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
				<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
					{#if step === 'conflict'}
						Unable to link automatically
					{:else if step === 'denied'}
						Verification denied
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
					type="button"
					variant="primary"
					size="sm"
					class="min-h-11 sm:min-h-8"
					disabled={!selectedCandidate}
					onclick={() => void handleConfirm()}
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
					variant="ghost"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Close
				</Button>
				{#if selectedServer}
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
		{:else if step === 'conflict' || step === 'already-linked'}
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
			{#if canChooseAnotherServer && step === 'verifying'}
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
