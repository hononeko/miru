<script lang="ts">
	import Ban from '@lucide/svelte/icons/ban';
	import Check from '@lucide/svelte/icons/check';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import Lock from '@lucide/svelte/icons/lock';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Undo2 from '@lucide/svelte/icons/undo-2';
	import X from '@lucide/svelte/icons/x';
	import type { MediaRequestItemDto } from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Popover, { type PopoverAlign } from '$components/ui/Popover.svelte';
	import { cn } from '$lib/utils';
	import {
		hasDecision,
		readOnlyReasonForSource,
		sourceSettingsHref,
		type RequestDecisionKind,
		type RequestDecisionResult
	} from './requestHelpers';

	type Props = {
		item: MediaRequestItemDto;
		sourceSupportsDecisions?: boolean;
		triageDisabledByAdmin?: boolean;
		sourceKnown?: boolean;
		busyAction?: RequestDecisionKind | null;
		pendingApproval?: boolean;
		compact?: boolean;
		popoverAlign?: PopoverAlign;
		onDecision: (
			kind: RequestDecisionKind,
			reason?: string
		) => Promise<RequestDecisionResult | void> | RequestDecisionResult | void;
		onUndoApproval?: () => void;
		onPopoverOpenChange?: (open: boolean) => void;
		class?: string;
	};

	let {
		item,
		sourceSupportsDecisions = true,
		triageDisabledByAdmin = false,
		sourceKnown = true,
		busyAction = null,
		pendingApproval = false,
		compact = false,
		popoverAlign = 'end',
		onDecision,
		onUndoApproval,
		onPopoverOpenChange,
		class: className = ''
	}: Props = $props();

	let declineOpen = $state(false);
	let declineReason = $state('');
	let declineError = $state<string | null>(null);
	let declineInstantClose = $state(false);
	let cancelOpen = $state(false);
	let cancelReason = $state('');
	let cancelError = $state<string | null>(null);
	let cancelInstantClose = $state(false);

	$effect(() => {
		onPopoverOpenChange?.(declineOpen || cancelOpen);
		return () => {
			onPopoverOpenChange?.(false);
		};
	});

	const isBusy = $derived(busyAction !== null);
	const canApprove = $derived(hasDecision(item, 'approve'));
	const canDecline = $derived(hasDecision(item, 'decline'));
	const canRetry = $derived(hasDecision(item, 'retry'));
	const canCancel = $derived(hasDecision(item, 'cancel'));
	const isReadOnly = $derived(item.sourceAccessMode === 'READ_ONLY');
	const isDisabled = $derived(item.sourceAccessMode === 'DISABLED');
	const isUnavailable = $derived(item.sourceAccessMode === 'UNAVAILABLE');
	const readOnlyHint = $derived(
		readOnlyReasonForSource(item.sourceType, sourceSupportsDecisions, triageDisabledByAdmin)
	);
	const readOnlyIsKeyScopeWarning = $derived(sourceSupportsDecisions && !triageDisabledByAdmin);
	const hasAnyAction = $derived(canApprove || canDecline || canRetry || canCancel);
	const isActionableQueueView = $derived(
		item.queueView === 'needs_approval' ||
			item.queueView === 'in_progress' ||
			item.queueView === 'failed'
	);
	const showReadOnlyNotice = $derived(
		!compact && isReadOnly && sourceKnown && !hasAnyAction && isActionableQueueView
	);
	const showDisabledNotice = $derived(
		!compact && isDisabled && !hasAnyAction && isActionableQueueView
	);

	async function submitDecline() {
		if (isBusy) return;
		declineError = null;
		const trimmed = declineReason.trim();
		const res = await onDecision('decline', trimmed || undefined);
		if (res && !res.ok) {
			declineError = res.error;
			return;
		}
		declineInstantClose = true;
		declineOpen = false;
		declineReason = '';
	}

	async function submitCancel() {
		if (isBusy) return;
		cancelError = null;
		const trimmed = cancelReason.trim();
		const res = await onDecision('cancel', trimmed || undefined);
		if (res && !res.ok) {
			cancelError = res.error;
			return;
		}
		cancelInstantClose = true;
		cancelOpen = false;
		cancelReason = '';
	}

	function handleTextareaKeydown(event: KeyboardEvent, submit: () => Promise<void>) {
		if ((event.metaKey || event.ctrlKey) && event.key === 'Enter') {
			event.preventDefault();
			void submit();
		}
	}

	const btnSizeClass = $derived(compact ? 'min-h-11 sm:min-h-8' : 'min-h-11 sm:min-h-9');
</script>

{#if pendingApproval}
	<div
		class={cn('flex flex-wrap items-center gap-2 sm:gap-1.5', className)}
		data-testid="request-approve-pending"
		role="status"
	>
		<span class="inline-flex items-center gap-1.5 rounded-lg border border-accent/40 bg-accent-soft/60 px-2.5 py-1.5 font-heading text-xs font-semibold text-accent-hi">
			<Check class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
			<span>Approving…</span>
		</span>
		<Button
			variant="outline"
			size="sm"
			class={btnSizeClass}
			onclick={() => onUndoApproval?.()}
		>
			<Undo2 class="h-3.5 w-3.5" aria-hidden="true" />
			<span>Undo</span>
		</Button>
	</div>
{:else if hasAnyAction || showReadOnlyNotice || showDisabledNotice}
	<div
		class={cn('flex flex-wrap items-center gap-2 sm:gap-1.5', className)}
		data-testid="request-action-controls"
	>
		{#if canApprove}
			<Button
				variant="primary"
				size="sm"
				disabled={isBusy || isUnavailable}
				class={btnSizeClass}
				onclick={() => void onDecision('approve')}
			>
				{#if busyAction === 'approve'}
					<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
					<span>Approving…</span>
				{:else}
					<Check class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Approve</span>
				{/if}
			</Button>
		{/if}

		{#if canRetry}
			<Button
				variant="outline"
				size="sm"
				disabled={isBusy || isUnavailable}
				class={btnSizeClass}
				onclick={() => void onDecision('retry')}
			>
				<RotateCw
					class={cn('h-3.5 w-3.5', busyAction === 'retry' && 'animate-spin motion-reduce:animate-none')}
					aria-hidden="true"
				/>
				<span>{busyAction === 'retry' ? 'Retrying…' : 'Retry'}</span>
			</Button>
		{/if}

		{#if canDecline}
			<Popover
				bind:open={declineOpen}
				onOpenChange={(next) => {
					if (next) declineInstantClose = false;
					declineOpen = next;
					if (!next) declineError = null;
				}}
				side="bottom"
				align={popoverAlign}
				ariaLabel={`Decline request for ${item.title}`}
				class={cn('w-72 rounded-2xl p-3', declineInstantClose && 'data-[state=closed]:animate-none!')}
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={isBusy || isUnavailable}
						class={cn(buttonVariants({ variant: 'destructive', size: 'sm' }), 'gap-1.5', btnSizeClass)}
					>
						{#if busyAction === 'decline'}
							<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Declining…</span>
						{:else}
							<X class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Decline</span>
						{/if}
					</button>
				{/snippet}
				<form
					class="flex flex-col gap-3"
					onsubmit={(e) => {
						e.preventDefault();
						void submitDecline();
					}}
				>
					<div class="flex flex-col gap-1">
						<p class="font-heading text-xs font-semibold text-fg-primary">
							Decline request?
						</p>
						<p class="text-xs text-fg-secondary text-pretty">
							Declines <span class="font-medium text-fg-primary">{item.title}</span> in {item.sourceDisplayName}.
						</p>
					</div>
					{#if item.supportsDeclineReason}
						<label class="flex flex-col gap-1 text-xs">
							<span class="font-heading font-medium text-fg-secondary">Reason (optional)</span>
							<textarea
								rows="2"
								bind:value={declineReason}
								maxlength="500"
								disabled={isBusy}
								onkeydown={(e) => handleTextareaKeydown(e, submitDecline)}
								placeholder="Explain why this request was declined…"
								class="w-full resize-none rounded-md border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-60"
							></textarea>
						</label>
					{/if}
					{#if declineError}
						<p role="alert" class="rounded-md border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
							{declineError}
						</p>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button
							variant="ghost"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
							onclick={() => (declineOpen = false)}
						>
							Keep
						</Button>
						<Button
							type="submit"
							variant="destructiveSolid"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
						>
							{busyAction === 'decline' ? 'Declining…' : 'Decline request'}
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if canCancel}
			<Popover
				bind:open={cancelOpen}
				onOpenChange={(next) => {
					if (next) cancelInstantClose = false;
					cancelOpen = next;
					if (!next) cancelError = null;
				}}
				side="bottom"
				align={popoverAlign}
				ariaLabel={`Cancel request for ${item.title}`}
				class={cn('w-72 rounded-2xl p-3', cancelInstantClose && 'data-[state=closed]:animate-none!')}
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={isBusy || isUnavailable}
						class={cn(
							buttonVariants({ variant: 'outline', size: 'sm' }),
							'gap-1.5 text-fg-secondary hover:border-danger/50 hover:bg-danger-soft hover:text-danger',
							btnSizeClass
						)}
					>
						{#if busyAction === 'cancel'}
							<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Cancelling…</span>
						{:else}
							<Ban class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Cancel</span>
						{/if}
					</button>
				{/snippet}
				<form
					class="flex flex-col gap-3"
					onsubmit={(e) => {
						e.preventDefault();
						void submitCancel();
					}}
				>
					<div class="flex flex-col gap-1">
						<p class="font-heading text-xs font-semibold text-fg-primary">
							Cancel request?
						</p>
						<p class="text-xs text-fg-secondary text-pretty">
							{#if item.sourceType.toLowerCase() === 'seerr'}
								Permanently removes <span class="font-medium text-fg-primary">{item.title}</span> from {item.sourceDisplayName}.
							{:else}
								Cancels <span class="font-medium text-fg-primary">{item.title}</span> in {item.sourceDisplayName}.
							{/if}
						</p>
					</div>
					{#if item.supportsCancelReason}
						<label class="flex flex-col gap-1 text-xs">
							<span class="font-heading font-medium text-fg-secondary">Reason (optional)</span>
							<textarea
								rows="2"
								bind:value={cancelReason}
								maxlength="500"
								disabled={isBusy}
								onkeydown={(e) => handleTextareaKeydown(e, submitCancel)}
								placeholder="Optional note for cancelling this request…"
								class="w-full resize-none rounded-md border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-60"
							></textarea>
						</label>
					{/if}
					{#if cancelError}
						<p role="alert" class="rounded-md border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
							{cancelError}
						</p>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button
							variant="ghost"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
							onclick={() => (cancelOpen = false)}
						>
							Keep
						</Button>
						<Button
							type="submit"
							variant="destructiveSolid"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
						>
							{busyAction === 'cancel' ? 'Cancelling…' : 'Cancel request'}
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if showDisabledNotice}
			<div
				data-testid="request-disabled-notice"
				class="flex w-full flex-col gap-1.5 rounded-lg border border-border bg-surface/80 p-2.5 text-xs text-fg-secondary"
			>
				<div class="flex items-start gap-2">
					<Lock class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					<p class="text-pretty">
						Media requests are paused or disabled for {item.sourceDisplayName}. Re-enable syncing in Admin → Integrations to manage requests.
					</p>
				</div>
				<a
					href="/admin#integrations"
					class="inline-flex min-h-11 items-center self-start font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
				>
					Manage in Admin
				</a>
			</div>
		{/if}

		{#if showReadOnlyNotice}
			<div
				data-testid="request-readonly-notice"
				class={cn(
					'flex w-full flex-col gap-1.5 rounded-lg border p-2.5 text-xs text-fg-secondary',
					readOnlyIsKeyScopeWarning
						? 'border-warning/35 bg-warning-soft/45'
						: 'border-border bg-surface/80'
				)}
			>
				<div class="flex items-start gap-2">
					<Lock
						class={cn(
							'mt-0.5 h-3.5 w-3.5 shrink-0',
							readOnlyIsKeyScopeWarning ? 'text-warning' : 'text-fg-muted'
						)}
						aria-hidden="true"
					/>
					<p class="text-pretty">{readOnlyHint}</p>
				</div>
				{#if triageDisabledByAdmin}
					<a
						href="/admin#integrations"
						class="inline-flex min-h-11 items-center self-start font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
					>
						Manage in Admin
					</a>
				{:else if sourceSupportsDecisions}
					<a
						href={sourceSettingsHref(item)}
						class="inline-flex min-h-11 items-center self-start font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
					>
						Update key in Admin
					</a>
				{/if}
			</div>
		{/if}
	</div>
{/if}
