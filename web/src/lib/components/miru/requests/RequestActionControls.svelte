<script lang="ts">
	import Ban from '@lucide/svelte/icons/ban';
	import Check from '@lucide/svelte/icons/check';
	import Lock from '@lucide/svelte/icons/lock';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import X from '@lucide/svelte/icons/x';
	import type { MediaRequestItemDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import { cn } from '$lib/utils';
	import {
		hasDecision,
		readOnlyReasonForSource,
		type RequestDecisionKind
	} from './requestHelpers';

	type Props = {
		item: MediaRequestItemDto;
		busy?: boolean;
		compact?: boolean;
		onDecision: (kind: RequestDecisionKind, reason?: string) => Promise<void> | void;
		onPopoverOpenChange?: (open: boolean) => void;
		class?: string;
	};

	let {
		item,
		busy = false,
		compact = false,
		onDecision,
		onPopoverOpenChange,
		class: className = ''
	}: Props = $props();

	let declineOpen = $state(false);
	let declineReason = $state('');
	let cancelOpen = $state(false);
	let cancelReason = $state('');

	$effect(() => {
		onPopoverOpenChange?.(declineOpen || cancelOpen);
		return () => {
			onPopoverOpenChange?.(false);
		};
	});

	const canApprove = $derived(hasDecision(item, 'approve'));
	const canDecline = $derived(hasDecision(item, 'decline'));
	const canRetry = $derived(hasDecision(item, 'retry'));
	const canCancel = $derived(hasDecision(item, 'cancel'));
	const isReadOnly = $derived(item.sourceAccessMode === 'READ_ONLY');
	const isUnavailable = $derived(item.sourceAccessMode === 'UNAVAILABLE');
	const readOnlyHint = $derived(readOnlyReasonForSource(item.sourceType));
	const hasAnyAction = $derived(canApprove || canDecline || canRetry || canCancel);
	const showReadOnlyBadge = $derived(
		isReadOnly &&
			!hasAnyAction &&
			(item.queueView === 'needs_approval' ||
				item.queueView === 'in_progress' ||
				item.queueView === 'failed')
	);

	async function submitDecline() {
		const trimmed = declineReason.trim();
		declineOpen = false;
		declineReason = '';
		await onDecision('decline', trimmed || undefined);
	}

	async function submitCancel() {
		const trimmed = cancelReason.trim();
		cancelOpen = false;
		cancelReason = '';
		await onDecision('cancel', trimmed || undefined);
	}

	const btnSizeClass = $derived(compact ? 'min-h-10 sm:min-h-8' : 'min-h-11 sm:min-h-9');
</script>

{#if hasAnyAction || showReadOnlyBadge}
	<div
		class={cn('flex flex-wrap items-center gap-1.5', className)}
		data-testid="request-action-controls"
	>
		{#if canApprove}
			<Button
				variant="primary"
				size="sm"
				disabled={busy || isUnavailable}
				class={btnSizeClass}
				onclick={() => void onDecision('approve')}
			>
				<Check class="h-3.5 w-3.5" aria-hidden="true" />
				<span>Approve</span>
			</Button>
		{/if}

		{#if canRetry}
			<Button
				variant="outline"
				size="sm"
				disabled={busy || isUnavailable}
				class={btnSizeClass}
				onclick={() => void onDecision('retry')}
			>
				<RotateCw class={cn('h-3.5 w-3.5', busy && 'animate-spin motion-reduce:animate-none')} aria-hidden="true" />
				<span>Retry</span>
			</Button>
		{/if}

		{#if canDecline}
			<Popover
				bind:open={declineOpen}
				side="bottom"
				align="end"
				ariaLabel={`Decline request for ${item.title}`}
				class="w-72 p-3.5"
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={busy || isUnavailable}
						class={cn(
							'inline-flex cursor-pointer items-center justify-center gap-1.5 rounded-lg border border-danger/55 bg-danger-soft px-3 font-heading text-xs font-semibold text-danger transition-colors hover:bg-danger hover:text-danger-fg focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-50',
							btnSizeClass
						)}
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Decline</span>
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
								placeholder="Explain why this request was declined…"
								class="w-full resize-none rounded-lg border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							></textarea>
						</label>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button variant="ghost" size="sm" onclick={() => (declineOpen = false)}>
							Keep
						</Button>
						<Button type="submit" variant="destructiveSolid" size="sm" disabled={busy}>
							Decline request
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if canCancel}
			<Popover
				bind:open={cancelOpen}
				side="bottom"
				align="end"
				ariaLabel={`Cancel request for ${item.title}`}
				class="w-72 p-3.5"
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={busy || isUnavailable}
						class={cn(
							'inline-flex cursor-pointer items-center justify-center gap-1.5 rounded-lg border border-input-border bg-transparent px-3 font-heading text-xs font-semibold text-fg-secondary transition-colors hover:border-danger/50 hover:bg-danger-soft hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-50',
							btnSizeClass
						)}
					>
						<Ban class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Cancel</span>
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
							Cancels <span class="font-medium text-fg-primary">{item.title}</span> in {item.sourceDisplayName}.
						</p>
					</div>
					{#if item.supportsCancelReason}
						<label class="flex flex-col gap-1 text-xs">
							<span class="font-heading font-medium text-fg-secondary">Reason (optional)</span>
							<textarea
								rows="2"
								bind:value={cancelReason}
								maxlength="500"
								placeholder="Optional note for cancelling this request…"
								class="w-full resize-none rounded-lg border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							></textarea>
						</label>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button variant="ghost" size="sm" onclick={() => (cancelOpen = false)}>
							Keep
						</Button>
						<Button type="submit" variant="destructiveSolid" size="sm" disabled={busy}>
							Cancel request
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if showReadOnlyBadge}
			<span
				title={readOnlyHint}
				class="inline-flex items-center gap-1.5 rounded-lg border border-border bg-elevated px-2.5 py-1.5 font-heading text-xs font-medium text-fg-secondary"
			>
				<Lock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
				<span>Read-only key</span>
			</span>
		{/if}
	</div>
{/if}
