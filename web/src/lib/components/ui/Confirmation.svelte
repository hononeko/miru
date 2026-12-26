<script lang="ts">
	import type { Snippet } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import { prefersReducedMotion, watchReducedMotion } from '$lib/motion';
	import Button from './Button.svelte';
	import HoldToConfirmButton, { type HoldConfirmStatus } from './HoldToConfirmButton.svelte';

	type Props = {
		titleId: string;
		title: string;
		/** Visual tone for the primary confirmation CTA (`destructive` red vs calm `warning` primary) */
		tone?: 'destructive' | 'warning';
		/** Render the title as a semantic 14px heading (recommended inside modal dialogs) */
		heading?: boolean;
		/** Optional machine identifier (e.g. backup filename or API key prefix) rendered in monospace for quick verification */
		target?: string | null;
		/** Optional concise metadata rendered beside/below the monospace target pill */
		targetMeta?: string | null;
		/** Optional custom target header slot (replaces default monospace `target` pill) */
		targetContent?: Snippet;
		description?: string;
		descriptionTone?: 'default' | 'warning';
		/** Optional structured body slot (replaces flat `description` paragraph) */
		details?: Snippet;
		confirmLabel: string;
		busyLabel: string;
		busy: boolean;
		/** Why confirming it did not work */
		error?: string | null;
		/** Require holding a full-width destructive button (with click-twice fallback and reduced-motion classic popover fallback) */
		holdToConfirm?: boolean;
		/** Optional custom label for the hold button (defaults to "Hold to <confirmLabel>") */
		holdLabel?: string;
		/** Custom hold duration in ms */
		holdDurationMs?: number;
		oncancel: () => void;
		onconfirm: () => void;
	};

	let {
		titleId,
		title,
		tone = 'destructive',
		heading = false,
		target = null,
		targetMeta = null,
		targetContent,
		description,
		descriptionTone = 'default',
		details,
		confirmLabel,
		busyLabel,
		busy,
		error = null,
		holdToConfirm = false,
		holdLabel,
		holdDurationMs,
		oncancel,
		onconfirm
	}: Props = $props();

	let reducedMotion = $state(prefersReducedMotion());
	let holdStatus = $state<HoldConfirmStatus>('idle');

	$effect(() => {
		return watchReducedMotion((next) => {
			reducedMotion = next;
		});
	});

	// Reduced motion defaults to the classic Cancel / Confirm popover without hold animation.
	const useHoldToConfirm = $derived(holdToConfirm && !reducedMotion);

	const resolvedHoldLabel = $derived.by(() => {
		if (holdLabel) return holdLabel;
		const trimmed = confirmLabel.trim();
		if (!trimmed) return 'Hold to confirm';
		if (/^hold to\b/i.test(trimmed)) return trimmed;
		const firstWord = trimmed.split(/\s+/)[0] ?? '';
		const lowered = /^[A-Z]{2,}$/.test(firstWord)
			? trimmed
			: `${trimmed.charAt(0).toLowerCase()}${trimmed.slice(1)}`;
		return `Hold to ${lowered}`;
	});

	const holdHintId = $derived(`${titleId}-hold-hint`);

	const holdHintText = $derived.by(() => {
		switch (holdStatus) {
			case 'armed':
				return 'Click again to confirm';
			case 'released':
				return 'Hold until full, or click twice';
			case 'holding':
				return 'Keep holding…';
			case 'busy':
				return busyLabel;
			default:
				return 'Hold 1s or click twice';
		}
	});
	const confirmVariant = $derived(tone === 'warning' ? 'primary' : 'destructive');
	const useStackedLayout = $derived(Boolean(heading || targetContent || details));
</script>

{#snippet messageBlock()}
	<div class="min-w-0">
		{#if heading}
			<h2
				id={titleId}
				class="font-heading text-sm font-semibold text-fg-primary [overflow-wrap:anywhere]"
			>
				{title}
			</h2>
		{:else}
			<p
				id={titleId}
				class="font-heading text-xs font-semibold text-fg-primary [overflow-wrap:anywhere]"
			>
				{title}
			</p>
		{/if}
		{#if targetContent}
			{@render targetContent()}
		{:else if target}
			<div class="mt-1.5 rounded-md border border-border bg-elevated px-2 py-1">
				<p class="font-mono text-xs text-fg-primary break-all">{target}</p>
				{#if targetMeta}
					<p class="mt-0.5 font-mono text-xs text-fg-muted">{targetMeta}</p>
				{/if}
			</div>
		{/if}
		{#if details}
			<div id={`${titleId}-description`} class="mt-3">
				{@render details()}
			</div>
		{:else if description}
			{#if descriptionTone === 'warning'}
				<p
					id={`${titleId}-description`}
					class="mt-1.5 inline-flex items-start gap-1.5 text-xs font-medium text-pretty text-warning"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span>{description}</span>
				</p>
			{:else}
				<p id={`${titleId}-description`} class="mt-1.5 text-xs text-pretty text-fg-secondary">
					{description}
				</p>
			{/if}
		{/if}
		{#if error}
			<p role="alert" class="mt-2 text-xs text-danger">{error}</p>
		{/if}
	</div>
{/snippet}

{#if useHoldToConfirm}
	<div class="flex flex-col gap-3">
		{@render messageBlock()}
		<HoldToConfirmButton
			label={resolvedHoldLabel}
			{busyLabel}
			{busy}
			durationMs={holdDurationMs}
			describedBy={holdHintId}
			onstatuschange={(next) => {
				holdStatus = next;
			}}
			{onconfirm}
		/>
		<div class="flex items-center justify-between gap-2">
			<p
				id={holdHintId}
				role="status"
				aria-live="polite"
				class={holdStatus === 'armed' || holdStatus === 'released'
					? 'min-w-0 text-xs font-medium text-pretty text-danger'
					: 'min-w-0 text-xs text-pretty text-fg-muted'}
			>
				{holdHintText}
			</p>
			<Button
				data-confirm-cancel="true"
				variant="ghost"
				size="sm"
				class="min-h-10 shrink-0 md:min-h-8"
				disabled={busy}
				onclick={oncancel}
			>
				Cancel
			</Button>
		</div>
	</div>
{:else if useStackedLayout}
	<div class="flex flex-col gap-4">
		{@render messageBlock()}
		<div class="flex items-center justify-end gap-2">
			<Button
				data-confirm-cancel="true"
				variant="ghost"
				size="sm"
				class="min-h-10 md:min-h-8"
				disabled={busy}
				onclick={oncancel}
			>
				Cancel
			</Button>
			<Button
				variant={confirmVariant}
				size="sm"
				class="min-h-10 md:min-h-8"
				disabled={busy}
				onclick={onconfirm}
			>
				{busy ? busyLabel : confirmLabel}
			</Button>
		</div>
	</div>
{:else}
	<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2.5">
		{@render messageBlock()}
		<div class="ml-auto flex items-center gap-2">
			<Button
				data-confirm-cancel="true"
				variant="ghost"
				size="sm"
				class="min-h-10 md:min-h-8"
				disabled={busy}
				onclick={oncancel}
			>
				Cancel
			</Button>
			<Button
				variant={confirmVariant}
				size="sm"
				class="min-h-10 md:min-h-8"
				disabled={busy}
				onclick={onconfirm}
			>
				{busy ? busyLabel : confirmLabel}
			</Button>
		</div>
	</div>
{/if}
