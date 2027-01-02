<script lang="ts">
	import { onDestroy, tick, untrack } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import type { ConfirmSelfLinkResponse, SelfLinkServerOptionDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import SelfLinkConfirmStep from './selfLink/SelfLinkConfirmStep.svelte';
	import { createSelfLinkFlowController } from './selfLink/selfLinkFlow.svelte';
	import SelfLinkStatusStep from './selfLink/SelfLinkStatusStep.svelte';
	import SelfLinkVerifyStep from './selfLink/SelfLinkVerifyStep.svelte';

	type Props = {
		open: boolean;
		options: ReadonlyArray<SelfLinkServerOptionDto>;
		initialServerId?: string | null;
		onlinked?: (
			result: ConfirmSelfLinkResponse,
			serverName: string | null
		) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		options,
		initialServerId = null,
		onlinked
	}: Props = $props();

	let dialogContentEl = $state<HTMLDivElement | null>(null);
	let stepFocusEl = $state<HTMLElement | null>(null);
	let wasOpen = false;

	async function focusStepContainer() {
		await tick();
		if (!open) return;
		const target = stepFocusEl?.isConnected
			? stepFocusEl
			: dialogContentEl?.isConnected
				? dialogContentEl
				: null;
		target?.focus({ preventScroll: true });
	}

	const flow = createSelfLinkFlowController({
		isOpen: () => open,
		onClose: () => {
			open = false;
		},
		onFocusStep: () => {
			void focusStepContainer();
		},
		onLinked: (result, serverName) => onlinked?.(result, serverName)
	});

	const currentUsername = $derived(authStore.principal?.username?.trim() || 'you');
	const miruDeviceLabel = $derived(`Miru (@${currentUsername})`);
	const canChooseAnotherServer = $derived(options.length > 1 && !initialServerId);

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
		flow.step === 'choose' ||
			flow.step === 'starting' ||
			flow.step === 'verifying' ||
			flow.step === 'confirm' ||
			flow.step === 'confirming' ||
			flow.step === 'linked-complete' ||
			flow.step === 'already-linked'
	);

	const activeStepNumber = $derived.by(() => {
		const offset = canChooseAnotherServer ? 1 : 0;
		if (flow.step === 'choose') return 1;
		if (flow.step === 'starting' || flow.step === 'verifying') return 1 + offset;
		if (flow.step === 'linked-complete' || flow.step === 'already-linked') {
			return stepIndicators.length + 1;
		}
		return 2 + offset;
	});

	const modalTitle = $derived.by(() => {
		if (flow.step === 'choose') return 'Link a Media Server';
		if (flow.step === 'confirm' || flow.step === 'confirming') return 'Confirm Your Profile';
		if (flow.selectedServer) return `Link ${flow.selectedServer.serverName}`;
		return 'Link a Media Server';
	});

	const modalDescription = $derived.by(() => {
		if (flow.step === 'choose') {
			return 'Choose a media server to verify and link your profile without sharing passwords.';
		}
		if (flow.step === 'confirm' || flow.step === 'confirming') {
			return 'Verify that the media server profile below belongs to you before linking it to your Miru account.';
		}
		if (flow.step === 'linked-complete' || flow.step === 'already-linked') {
			return 'Your media server profile is linked to your Miru account.';
		}
		if (
			flow.step === 'expired' ||
			flow.step === 'not-found' ||
			flow.step === 'conflict' ||
			flow.step === 'denied' ||
			flow.step === 'canceled' ||
			flow.step === 'error'
		) {
			return 'Review the verification status below to retry or close.';
		}
		if (flow.selectedServer?.flowType === 'QUICK_CONNECT') {
			return 'Approve this one-time Quick Connect code in Jellyfin to verify your profile.';
		}
		if (flow.selectedServer?.flowType === 'SILO_DEVICE_LOGIN') {
			return 'Approve this one-time device code in Silo to verify your profile without sharing your password.';
		}
		if (flow.selectedServer?.flowType === 'PLEX_PIN_OAUTH') {
			return 'Sign in with Plex to verify your profile once without storing your Plex token.';
		}
		return 'Verify your media server profile to link it to your Miru account.';
	});

	function handleConfirmSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (flow.step === 'confirm') {
			void flow.handleConfirm();
		}
	}

	function handleOpenChange(next: boolean) {
		if (flow.busy && !next) return;
		open = next;
	}

	function handleDocumentVisibilityChange() {
		if (
			open &&
			flow.step === 'verifying' &&
			typeof document !== 'undefined' &&
			document.visibilityState === 'visible'
		) {
			flow.handleVisibilityVisible();
		}
	}

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			untrack(() => {
				flow.handleOpen(options, initialServerId);
			});
		} else if (!open && wasOpen) {
			wasOpen = false;
			untrack(() => {
				flow.handleClose();
			});
		}
	});

	onDestroy(() => {
		flow.handleClose();
	});
</script>

<svelte:document onvisibilitychange={handleDocumentVisibilityChange} />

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

{#snippet chooseAnotherServerButton()}
	<Button
		type="button"
		variant="ghost"
		size="sm"
		class="min-h-11 sm:min-h-8"
		onclick={flow.backToChooser}
	>
		Choose another server
	</Button>
{/snippet}

<Modal
	{open}
	onOpenChange={handleOpenChange}
	onBeforeClose={(reason) =>
		!(reason === 'outside' && (flow.step === 'verifying' || flow.step === 'confirm'))
	}
	bind:contentRef={dialogContentEl}
	title={modalTitle}
	description={modalDescription}
	size="md"
	busy={flow.busy}
	draggable={flow.step !== 'verifying' && flow.step !== 'confirm' && !flow.busy}
	onsubmit={flow.step === 'confirm' ? handleConfirmSubmit : undefined}
	headerExtra={showStepHeader ? stepHeader : undefined}
	smoothHeight
>
	<!-- Persistent live region outside interactive controls so announcements remain reliable -->
	<span role="status" aria-live="polite" class="sr-only">{flow.liveAnnouncement}</span>

	{#if flow.step === 'verifying' && flow.selectedServer}
		<SelfLinkVerifyStep
			server={flow.selectedServer}
			code={flow.code}
			authUrl={flow.authUrl}
			verificationUrl={flow.verificationUrl}
			verificationOrigin={flow.verificationOrigin}
			{miruDeviceLabel}
			pollOpened={flow.pollOpened}
			pollRetrying={flow.pollRetrying}
			showCountdown={flow.showCountdown}
			isLowTime={flow.isLowTime}
			remainingCountdown={flow.remainingCountdown}
			copiedKind={flow.copiedKind}
			copyFailedKind={flow.copyFailedKind}
			onCopy={(kind, val) => void flow.handleCopy(kind, val)}
			onManualCodeCopy={flow.handleManualCodeCopy}
			bind:stepFocusEl
		/>
	{:else if flow.step === 'confirm' && flow.selectedServer}
		<SelfLinkConfirmStep
			server={flow.selectedServer}
			candidates={flow.candidates}
			bind:selectedCandidateId={flow.selectedCandidateId}
			selectedCandidate={flow.selectedCandidate}
			{currentUsername}
			pinProtectedProfilesExcluded={flow.pinProtectedProfilesExcluded}
			confirmError={flow.confirmError}
			showCountdown={flow.showCountdown}
			isLowTime={flow.isLowTime}
			remainingCountdown={flow.remainingCountdown}
			bind:stepFocusEl
		/>
	{:else if flow.step !== 'verifying' && flow.step !== 'confirm'}
		<SelfLinkStatusStep
			step={flow.step}
			{options}
			selectedServer={flow.selectedServer}
			statusMessage={flow.statusMessage}
			allowRetry={flow.allowRetry}
			onSelectServer={(srv) => void flow.startFlow(srv)}
			bind:stepFocusEl
		/>
	{/if}

	{#snippet footer()}
		{#if flow.step === 'choose'}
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
		{:else if flow.step === 'confirm'}
			{#if canChooseAnotherServer}
				{@render chooseAnotherServerButton()}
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
					disabled={!flow.selectedCandidate}
				>
					Confirm link
				</Button>
			</div>
		{:else if flow.step === 'expired' || flow.step === 'not-found' || flow.step === 'denied' || flow.step === 'canceled' || flow.step === 'error'}
			{#if canChooseAnotherServer}
				{@render chooseAnotherServerButton()}
			{/if}
			<div class="ml-auto flex items-center gap-2">
				<Button
					type="button"
					variant={flow.allowRetry && flow.selectedServer ? 'ghost' : 'secondary'}
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => (open = false)}
				>
					Close
				</Button>
				{#if flow.allowRetry && flow.selectedServer}
					<Button
						type="button"
						variant="primary"
						size="sm"
						class="min-h-11 sm:min-h-8"
						onclick={() => {
							if (flow.selectedServer) void flow.startFlow(flow.selectedServer);
						}}
					>
						Try again
					</Button>
				{/if}
			</div>
		{:else if flow.step === 'conflict' || flow.step === 'already-linked' || flow.step === 'linked-complete'}
			{#if canChooseAnotherServer && flow.step === 'conflict'}
				{@render chooseAnotherServerButton()}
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
			{#if canChooseAnotherServer && (flow.step === 'verifying' || flow.step === 'starting')}
				{@render chooseAnotherServerButton()}
			{/if}
			<div class="ml-auto flex items-center gap-2">
				{#if flow.step === 'verifying' && (flow.selectedServer?.flowType === 'QUICK_CONNECT' || flow.selectedServer?.flowType === 'SILO_DEVICE_LOGIN')}
					<Button
						type="button"
						variant="ghost"
						size="sm"
						class="min-h-11 sm:min-h-8"
						onclick={() => {
							if (flow.selectedServer) void flow.startFlow(flow.selectedServer);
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
					disabled={flow.busy}
					onclick={() => (open = false)}
				>
					Cancel
				</Button>
			</div>
		{/if}
	{/snippet}
</Modal>
