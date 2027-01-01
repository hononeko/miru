<script lang="ts">
	import Check from '@lucide/svelte/icons/check';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import Lock from '@lucide/svelte/icons/lock';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import X from '@lucide/svelte/icons/x';
	import type { ReportedIssueItemDto } from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Popover, { type PopoverAlign } from '$components/ui/Popover.svelte';
	import { cn } from '$lib/utils';
	import {
		hasIssueDecision,
		readOnlyIssueReason,
		sourceSettingsHref,
		type IssueDecisionKind,
		type IssueDecisionResult
	} from './issueHelpers';

	type StatusActionKind = Exclude<IssueDecisionKind, 'reply'>;

	type Props = {
		item: ReportedIssueItemDto;
		busyAction?: StatusActionKind | null;
		compact?: boolean;
		popoverAlign?: PopoverAlign;
		onDecision: (
			kind: StatusActionKind,
			note?: string
		) => Promise<IssueDecisionResult | void> | IssueDecisionResult | void;
		onPopoverOpenChange?: (open: boolean) => void;
		class?: string;
	};

	let {
		item,
		busyAction = null,
		compact = false,
		popoverAlign = 'end',
		onDecision,
		onPopoverOpenChange,
		class: className = ''
	}: Props = $props();

	let resolveOpen = $state(false);
	let resolveNote = $state('');
	let resolveError = $state<string | null>(null);
	let resolveInstantClose = $state(false);
	let dismissOpen = $state(false);
	let dismissNote = $state('');
	let dismissError = $state<string | null>(null);
	let dismissInstantClose = $state(false);

	$effect(() => {
		onPopoverOpenChange?.(resolveOpen || dismissOpen);
		return () => {
			onPopoverOpenChange?.(false);
		};
	});

	const isBusy = $derived(busyAction !== null);
	const canResolve = $derived(hasIssueDecision(item, 'resolve'));
	const canDismiss = $derived(hasIssueDecision(item, 'dismiss'));
	const canReopen = $derived(hasIssueDecision(item, 'reopen'));
	const isReadOnly = $derived(item.sourceAccessMode === 'READ_ONLY');
	const isUnavailable = $derived(item.sourceAccessMode === 'UNAVAILABLE');
	const hasAnyAction = $derived(canResolve || canDismiss || canReopen);
	const showReadOnlyNotice = $derived(
		!compact && isReadOnly && !hasAnyAction && item.status === 'open'
	);
	const btnSizeClass = $derived(compact ? 'min-h-11 sm:min-h-8' : 'min-h-11 sm:min-h-9');

	async function submitResolve() {
		if (isBusy) return;
		resolveError = null;
		const trimmed = resolveNote.trim();
		const res = await onDecision('resolve', trimmed || undefined);
		if (res && !res.ok) {
			resolveError = res.error;
			return;
		}
		resolveInstantClose = true;
		resolveOpen = false;
		resolveNote = '';
	}

	async function submitDismiss() {
		if (isBusy) return;
		dismissError = null;
		const trimmed = dismissNote.trim();
		const res = await onDecision('dismiss', trimmed || undefined);
		if (res && !res.ok) {
			dismissError = res.error;
			return;
		}
		dismissInstantClose = true;
		dismissOpen = false;
		dismissNote = '';
	}

	function handleTextareaKeydown(event: KeyboardEvent, submit: () => Promise<void>) {
		if ((event.metaKey || event.ctrlKey) && event.key === 'Enter') {
			event.preventDefault();
			void submit();
		}
	}
</script>

{#if hasAnyAction || showReadOnlyNotice}
	<div
		class={cn('flex flex-wrap items-center gap-2 sm:gap-1.5', className)}
		data-testid="issue-action-controls"
	>
		{#if canResolve}
			<Popover
				bind:open={resolveOpen}
				onOpenChange={(next) => {
					if (next) resolveInstantClose = false;
					resolveOpen = next;
					if (!next) resolveError = null;
				}}
				side="bottom"
				align={popoverAlign}
				ariaLabel={`Resolve issue for ${item.title}`}
				class={cn('w-76 rounded-2xl p-3', resolveInstantClose && 'data-[state=closed]:animate-none!')}
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={isBusy || isUnavailable}
						class={cn(buttonVariants({ variant: 'primary', size: 'sm' }), 'gap-1.5', btnSizeClass)}
					>
						{#if busyAction === 'resolve'}
							<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Resolving…</span>
						{:else}
							<Check class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Resolve</span>
						{/if}
					</button>
				{/snippet}
				<form
					class="flex flex-col gap-3"
					onsubmit={(e) => {
						e.preventDefault();
						void submitResolve();
					}}
				>
					<div class="flex flex-col gap-1">
						<p class="font-heading text-xs font-semibold text-fg-primary">Resolve issue</p>
						<p class="text-xs text-fg-secondary text-pretty">
							Marks <span class="font-medium text-fg-primary">{item.title}</span> resolved in {item.sourceDisplayName}.
						</p>
					</div>
					<label class="flex flex-col gap-1 text-xs">
						<span class="font-heading font-medium text-fg-secondary">Resolution note (optional)</span>
						<textarea
							rows="2"
							bind:value={resolveNote}
							maxlength="2000"
							disabled={isBusy}
							onkeydown={(e) => handleTextareaKeydown(e, submitResolve)}
							placeholder="Describe what was fixed for the reporter…"
							class="w-full resize-none rounded-md border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-60"
						></textarea>
					</label>
					{#if resolveError}
						<p role="alert" class="rounded-md border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
							{resolveError}
						</p>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button
							variant="ghost"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
							onclick={() => {
								resolveOpen = false;
							}}
						>
							Cancel
						</Button>
						<Button
							type="submit"
							variant="primary"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
						>
							{#if busyAction === 'resolve'}
								<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Resolving…</span>
							{:else}
								<Check class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Confirm resolve</span>
							{/if}
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if canDismiss}
			<Popover
				bind:open={dismissOpen}
				onOpenChange={(next) => {
					if (next) dismissInstantClose = false;
					dismissOpen = next;
					if (!next) dismissError = null;
				}}
				side="bottom"
				align={popoverAlign}
				ariaLabel={`Dismiss issue for ${item.title}`}
				class={cn('w-76 rounded-2xl p-3', dismissInstantClose && 'data-[state=closed]:animate-none!')}
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						disabled={isBusy || isUnavailable}
						class={cn(buttonVariants({ variant: 'outline', size: 'sm' }), 'gap-1.5 bg-surface', btnSizeClass)}
					>
						{#if busyAction === 'dismiss'}
							<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Dismissing…</span>
						{:else}
							<X class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Dismiss</span>
						{/if}
					</button>
				{/snippet}
				<form
					class="flex flex-col gap-3"
					onsubmit={(e) => {
						e.preventDefault();
						void submitDismiss();
					}}
				>
					<div class="flex flex-col gap-1">
						<p class="font-heading text-xs font-semibold text-fg-primary">Dismiss issue</p>
						<p class="text-xs text-fg-secondary text-pretty">
							Dismisses <span class="font-medium text-fg-primary">{item.title}</span> in {item.sourceDisplayName}.
						</p>
					</div>
					<label class="flex flex-col gap-1 text-xs">
						<span class="font-heading font-medium text-fg-secondary">Note (optional)</span>
						<textarea
							rows="2"
							bind:value={dismissNote}
							maxlength="2000"
							disabled={isBusy}
							onkeydown={(e) => handleTextareaKeydown(e, submitDismiss)}
							placeholder="Explain why this report was dismissed…"
							class="w-full resize-none rounded-md border border-input-border bg-canvas px-2.5 py-2 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-60"
						></textarea>
					</label>
					{#if dismissError}
						<p role="alert" class="rounded-md border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
							{dismissError}
						</p>
					{/if}
					<div class="flex items-center justify-end gap-2">
						<Button
							variant="ghost"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
							onclick={() => {
								dismissOpen = false;
							}}
						>
							Cancel
						</Button>
						<Button
							type="submit"
							variant="destructive"
							size="sm"
							class="min-h-11 sm:min-h-8"
							disabled={isBusy}
						>
							{#if busyAction === 'dismiss'}
								<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Dismissing…</span>
							{:else}
								<X class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Confirm dismiss</span>
							{/if}
						</Button>
					</div>
				</form>
			</Popover>
		{/if}

		{#if canReopen}
			<Button
				variant="outline"
				size="sm"
				disabled={isBusy || isUnavailable}
				class={cn('bg-surface', btnSizeClass)}
				onclick={() => void onDecision('reopen')}
			>
				{#if busyAction === 'reopen'}
					<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
					<span>Reopening…</span>
				{:else}
					<RotateCcw class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Reopen</span>
				{/if}
			</Button>
		{/if}

		{#if showReadOnlyNotice}
			<div
				data-testid="issue-readonly-notice"
				class="flex items-center gap-1.5 rounded-lg border border-warning/40 bg-warning-soft/55 px-2.5 py-1.5 text-xs text-fg-secondary"
			>
				<Lock class="h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
				<span>
					{readOnlyIssueReason(item.sourceType)}
					<a
						href={sourceSettingsHref(item)}
						class="ml-1 font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Configure
					</a>
				</span>
			</div>
		{/if}
	</div>
{/if}
