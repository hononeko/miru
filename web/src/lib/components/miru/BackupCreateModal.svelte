<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Database from '@lucide/svelte/icons/database';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { BackupRecordDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';

	const MAX_NOTE_LENGTH = 200;

	type Props = {
		open: boolean;
		creating: boolean;
		onOpenChange: (open: boolean) => void;
		onCreated: (created: BackupRecordDto) => Promise<void>;
	};

	let {
		open = $bindable(false),
		creating = $bindable(false),
		onOpenChange,
		onCreated
	}: Props = $props();

	let noteInput = $state('');
	let error = $state<string | null>(null);
	let wasOpen = false;

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			noteInput = '';
			error = null;
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
		}
	});

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (creating) return;
		const trimmed = noteInput.trim();
		if (trimmed.length > MAX_NOTE_LENGTH) {
			error = `Note must be ${MAX_NOTE_LENGTH} characters or fewer.`;
			return;
		}
		creating = true;
		error = null;
		try {
			const created = await api
				.POST('/api/v1/admin/backups', {
					body: trimmed.length > 0 ? { note: trimmed } : {}
				})
				.then(unwrap);
			noteInput = '';
			onOpenChange(false);
			await onCreated(created);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to create database backup.';
		} finally {
			creating = false;
		}
	}
</script>

<Modal
	{open}
	onOpenChange={(next) => {
		if (!creating) {
			onOpenChange(next);
			if (!next) error = null;
		}
	}}
	title="Create Database Backup"
	description="Creates a consistent SQLite backup, runs an integrity check, and saves a compressed .db.gz archive."
	size="sm"
	busy={creating}
	onsubmit={handleSubmit}
	autoFocusSelector="#backup-note-input"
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

	<div class="flex flex-col gap-3">
		<label class="flex flex-col gap-1.5 text-xs">
			<span class="font-heading font-semibold text-fg-primary">Optional note</span>
			<input
				id="backup-note-input"
				type="text"
				bind:value={noteInput}
				maxlength={MAX_NOTE_LENGTH}
				placeholder="e.g. Pre-upgrade snapshot"
				disabled={creating}
				class="h-9 rounded-lg border border-input-border bg-canvas px-3 text-sm text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
			/>
			<span class="text-xs text-fg-muted">
				<span class="font-mono tabular-nums">{noteInput.trim().length}/{MAX_NOTE_LENGTH}</span>
				characters · stored in the archive’s <code class="font-mono">.meta.json</code> sidecar.
			</span>
		</label>
	</div>

	{#snippet footer()}
		<div class="flex items-center justify-end gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={creating}
				onclick={() => onOpenChange(false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={creating}>
				{#if creating}
					<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
					<span>Creating backup…</span>
				{:else}
					<Database class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Create Backup</span>
				{/if}
			</Button>
		</div>
	{/snippet}
</Modal>
