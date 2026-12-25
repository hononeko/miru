<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { BackupOverviewResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { SCHEDULE_PRESETS } from './backupsHelpers';

	type Props = {
		open: boolean;
		schedule: BackupOverviewResponse['schedule'] | null;
		retention: BackupOverviewResponse['retention'] | null;
		onOpenChange: (open: boolean) => void;
		onSaved: (updated: BackupOverviewResponse) => void;
	};

	let { open = $bindable(false), schedule, retention, onOpenChange, onSaved }: Props = $props();

	let cronInput = $state('0 3 * * *');
	let runOnStartup = $state(false);
	let retentionCountInput = $state('7');
	let retentionDaysInput = $state('30');
	let countResetPending = $state(false);
	let daysResetPending = $state(false);
	let saving = $state(false);
	let error = $state<string | null>(null);
	let wasOpen = false;

	$effect(() => {
		if (open && !wasOpen && schedule && retention) {
			wasOpen = true;
			cronInput = schedule.cronExpression;
			runOnStartup = schedule.runOnStartup;
			retentionCountInput = String(retention.retentionCount);
			retentionDaysInput = String(retention.retentionDays);
			countResetPending = false;
			daysResetPending = false;
			error = null;
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
		}
	});

	async function handleSave(e: SubmitEvent) {
		e.preventDefault();
		if (!schedule || !retention || saving) return;

		const trimmedCron = cronInput.trim();
		if (!trimmedCron) {
			error = 'Enter a 5-field UTC cron expression.';
			return;
		}
		const parsedCount = Number.parseInt(String(retentionCountInput ?? '').trim(), 10);
		const parsedDays = Number.parseInt(String(retentionDaysInput ?? '').trim(), 10);
		if (!Number.isInteger(parsedCount) || parsedCount < 0 || parsedCount > 365) {
			error = 'Keep last N scheduled backups must be between 0 and 365.';
			return;
		}
		if (!Number.isInteger(parsedDays) || parsedDays < 0 || parsedDays > 3650) {
			error = 'Delete after N days must be between 0 and 3650.';
			return;
		}
		const effectiveCount = countResetPending ? retention.defaultRetentionCount : parsedCount;
		const effectiveDays = daysResetPending ? retention.defaultRetentionDays : parsedDays;
		if (schedule.enabled && effectiveCount === 0 && effectiveDays === 0) {
			error =
				'At least one retention limit (count or days) must be 1 or greater when automatic backups are enabled.';
			return;
		}

		saving = true;
		error = null;
		try {
			const updated = await api
				.PATCH('/api/v1/admin/backups/policy', {
					body: {
						cronExpression: trimmedCron === schedule.defaultCronExpression ? '' : trimmedCron,
						runOnStartup,
						retentionCount: countResetPending ? null : parsedCount,
						retentionDays: daysResetPending ? null : parsedDays
					}
				})
				.then(unwrap);
			onSaved(updated);
			onOpenChange(false);
			void invalidateMiruQueries(queryKeys.adminJobs());
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to save backup policy.';
		} finally {
			saving = false;
		}
	}
</script>

<Sheet
	{open}
	onOpenChange={(next) => {
		if (!saving) {
			onOpenChange(next);
			if (!next) error = null;
		}
	}}
	showCloseButton={false}
	title="Automatic Backup Policy"
	description="Configure UTC schedule and automatic retention pruning for scheduled SQLite backups."
>
	{#if schedule && retention}
		<form class="flex flex-col gap-4" onsubmit={handleSave}>
			{#if error}
				<div
					role="alert"
					class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span>{error}</span>
				</div>
			{/if}

			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Schedule presets (UTC)</span>
				<div class="flex flex-wrap gap-1.5">
					{#each SCHEDULE_PRESETS as preset (preset.id)}
						<button
							type="button"
							onclick={() => (cronInput = preset.cron)}
							class={cn(
								'cursor-pointer rounded-md border px-2.5 py-1.5 text-xs transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
								cronInput.trim() === preset.cron
									? 'border-accent bg-accent-soft font-semibold text-accent-hi'
									: 'border-border bg-elevated/50 text-fg-secondary hover:border-border-strong hover:text-fg-primary'
							)}
						>
							{preset.label}
						</button>
					{/each}
				</div>
			</div>

			<div class="flex flex-col gap-1.5">
				<div class="flex items-center justify-between gap-2">
					<label for="backup-cron-input" class="font-heading text-xs font-semibold text-fg-primary">
						Cron expression (5-field UTC)
					</label>
					{#if cronInput.trim() !== schedule.defaultCronExpression}
						<button
							type="button"
							class="inline-flex cursor-pointer items-center gap-1 text-xs text-primary-text hover:underline"
							onclick={() => (cronInput = schedule.defaultCronExpression)}
						>
							<RotateCcw class="h-3 w-3" aria-hidden="true" />
							<span>Default (<code class="font-mono">{schedule.defaultCronExpression}</code>)</span>
						</button>
					{/if}
				</div>
				<input
					id="backup-cron-input"
					type="text"
					bind:value={cronInput}
					disabled={saving}
					placeholder="0 3 * * *"
					class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-sm text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
				/>
			</div>

			<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3 py-2.5">
				<div class="min-w-0">
					<div class="font-heading text-xs font-semibold text-fg-primary">Run on startup</div>
					<div class="text-xs text-fg-muted">
						Also trigger a scheduled backup shortly after Miru starts.
					</div>
				</div>
				<Switch
					checked={runOnStartup}
					disabled={saving}
					onCheckedChange={(v) => (runOnStartup = v)}
					aria-label="Run backup on startup"
				/>
			</div>

			<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
				<div class="flex min-w-0 flex-col gap-1.5">
					<div class="flex items-center justify-between gap-1">
						<label for="backup-retention-count" class="font-heading text-xs font-semibold text-fg-primary">
							Keep last N scheduled
						</label>
						<button
							type="button"
							class="cursor-pointer text-xs text-primary-text hover:underline"
							onclick={() => {
								retentionCountInput = String(retention.defaultRetentionCount);
								countResetPending = true;
							}}
						>
							Default ({retention.defaultRetentionCount})
						</button>
					</div>
					<input
						id="backup-retention-count"
						type="number"
						min={0}
						max={365}
						bind:value={retentionCountInput}
						oninput={() => (countResetPending = false)}
						disabled={saving}
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-sm text-fg-primary tabular-nums focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
					/>
					<span class="text-xs text-fg-muted">0 = no count cap</span>
				</div>

				<div class="flex min-w-0 flex-col gap-1.5">
					<div class="flex items-center justify-between gap-1">
						<label for="backup-retention-days" class="font-heading text-xs font-semibold text-fg-primary">
							Delete after N days
						</label>
						<button
							type="button"
							class="cursor-pointer text-xs text-primary-text hover:underline"
							onclick={() => {
								retentionDaysInput = String(retention.defaultRetentionDays);
								daysResetPending = true;
							}}
						>
							Default ({retention.defaultRetentionDays})
						</button>
					</div>
					<input
						id="backup-retention-days"
						type="number"
						min={0}
						max={3650}
						bind:value={retentionDaysInput}
						oninput={() => (daysResetPending = false)}
						disabled={saving}
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-sm text-fg-primary tabular-nums focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
					/>
					<span class="text-xs text-fg-muted">0 = no age cap</span>
				</div>
			</div>

			<p class="text-xs leading-relaxed text-fg-muted">
				Pruning runs only after a verified scheduled backup succeeds, always keeps at least the
				newest scheduled backup, and never deletes manual backups.
			</p>

			<div class="flex items-center justify-end gap-2 border-t border-border pt-3">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={saving}
					onclick={() => onOpenChange(false)}
				>
					Cancel
				</Button>
				<Button type="submit" variant="primary" size="sm" disabled={saving}>
					{#if saving}
						<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
						<span>Saving…</span>
					{:else}
						<span>Save Policy</span>
					{/if}
				</Button>
			</div>
		</form>
	{/if}
</Sheet>
