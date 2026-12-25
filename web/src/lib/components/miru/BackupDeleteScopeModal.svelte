<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import type { BackupRecordDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import HoldToConfirmButton, { type HoldConfirmStatus } from '$components/ui/HoldToConfirmButton.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { prefersReducedMotion, watchReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		target: BackupRecordDto | null;
		onClose: () => void;
		onDelete: (backup: BackupRecordDto, scope: 'all' | 'local' | 's3') => Promise<string | null>;
	};

	let { target, onClose, onDelete }: Props = $props();

	let scope = $state<'all' | 'local' | 's3'>('all');
	let busy = $state(false);
	let error = $state<string | null>(null);
	let holdStatus = $state<HoldConfirmStatus>('idle');
	let reducedMotion = $state(prefersReducedMotion());
	let lastTargetId: string | null = null;

	$effect(() => {
		return watchReducedMotion((next) => {
			reducedMotion = next;
		});
	});

	$effect(() => {
		const id = target?.id ?? null;
		if (id !== lastTargetId) {
			lastTargetId = id;
			scope = 'all';
			error = null;
			holdStatus = 'idle';
		}
	});

	const hintText = $derived.by(() => {
		switch (holdStatus) {
			case 'armed':
				return 'Click again to confirm';
			case 'released':
				return 'Hold until full, or click twice';
			case 'holding':
				return 'Keep holding…';
			case 'busy':
				return 'Deleting…';
			default:
				return 'Hold 1s or click twice';
		}
	});

	async function executeDelete() {
		if (!target || busy) return;
		busy = true;
		error = null;
		try {
			const err = await onDelete(target, scope);
			if (err) {
				error = err;
			} else {
				onClose();
			}
		} catch (err) {
			error = err instanceof Error && err.message ? err.message : 'Failed to delete backup.';
		} finally {
			busy = false;
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		await executeDelete();
	}
</script>

<Modal
	open={target !== null}
	onOpenChange={(next) => {
		if (!next && !busy) {
			error = null;
			holdStatus = 'idle';
			onClose();
		}
	}}
	title="Delete Mirrored Backup"
	description="Choose which copies to remove. This action cannot be undone."
	size="sm"
	{busy}
	onsubmit={reducedMotion ? handleSubmit : undefined}
>
	{#snippet banner()}
		{#if error}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{error}</span>
			</div>
		{/if}
	{/snippet}

	{#if target}
		<div class="mb-3 rounded-md border border-border bg-elevated px-2.5 py-1.5">
			<p class="font-mono text-xs text-fg-primary break-all">{target.filename}</p>
			<p class="mt-0.5 font-mono text-xs text-fg-muted">
				Local + S3 · {formatBytes(target.compressedSizeBytes)}
			</p>
		</div>
	{/if}

	<fieldset class="flex flex-col gap-2 text-xs">
		<legend class="sr-only">Deletion scope</legend>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5 transition-colors motion-reduce:transition-none',
				scope === 'all'
					? 'border-danger bg-danger-soft'
					: 'border-border bg-elevated/40 hover:border-border-strong'
			)}
		>
			<input type="radio" name="delete-scope" value="all" bind:group={scope} class="mt-0.5" />
			<span>
				<span class="block font-heading font-semibold text-fg-primary">Delete from both Local and S3</span>
				<span class="text-xs text-fg-muted">Removes local disk copy and off-site S3 archive.</span>
			</span>
		</label>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5 transition-colors motion-reduce:transition-none',
				scope === 'local'
					? 'border-accent bg-accent-soft'
					: 'border-border bg-elevated/40 hover:border-border-strong'
			)}
		>
			<input type="radio" name="delete-scope" value="local" bind:group={scope} class="mt-0.5" />
			<span>
				<span class="block font-heading font-semibold text-fg-primary">Delete Local copy only</span>
				<span class="text-xs text-fg-muted">Frees local disk space while preserving the S3 archive.</span>
			</span>
		</label>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5 transition-colors motion-reduce:transition-none',
				scope === 's3'
					? 'border-accent bg-accent-soft'
					: 'border-border bg-elevated/40 hover:border-border-strong'
			)}
		>
			<input type="radio" name="delete-scope" value="s3" bind:group={scope} class="mt-0.5" />
			<span>
				<span class="block font-heading font-semibold text-fg-primary">Delete S3 copy only</span>
				<span class="text-xs text-fg-muted">Removes remote object while preserving the local disk archive.</span>
			</span>
		</label>
	</fieldset>

	{#snippet footer()}
		{#if reducedMotion}
			<div class="flex items-center justify-end gap-2">
				<Button
					type="button"
					data-confirm-cancel="true"
					variant="ghost"
					size="sm"
					disabled={busy}
					onclick={onClose}
				>
					Cancel
				</Button>
				<Button type="submit" variant="destructive" size="sm" disabled={busy}>
					{#if busy}
						<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
						<span>Deleting…</span>
					{:else}
						<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Delete</span>
					{/if}
				</Button>
			</div>
		{:else}
			<div class="flex flex-col gap-2">
				<HoldToConfirmButton
					label={scope === 'all'
						? 'Hold to delete both copies'
						: scope === 'local'
							? 'Hold to delete local copy'
							: 'Hold to delete S3 copy'}
					busyLabel="Deleting…"
					{busy}
					describedBy="delete-scope-hold-hint"
					onstatuschange={(next) => {
						holdStatus = next;
					}}
					onconfirm={() => void executeDelete()}
				/>
				<div class="flex items-center justify-between gap-2">
					<p
						id="delete-scope-hold-hint"
						role="status"
						aria-live="polite"
						class={holdStatus === 'armed' || holdStatus === 'released'
							? 'min-w-0 text-xs font-medium text-pretty text-danger'
							: 'min-w-0 text-xs text-pretty text-fg-muted'}
					>
						{hintText}
					</p>
					<Button
						type="button"
						data-confirm-cancel="true"
						variant="ghost"
						size="sm"
						class="min-h-10 shrink-0 md:min-h-8"
						disabled={busy}
						onclick={onClose}
					>
						Cancel
					</Button>
				</div>
			</div>
		{/if}
	{/snippet}
</Modal>
