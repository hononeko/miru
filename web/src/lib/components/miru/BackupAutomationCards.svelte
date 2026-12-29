<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Clock from '@lucide/svelte/icons/clock';
	import Cloud from '@lucide/svelte/icons/cloud';
	import Copy from '@lucide/svelte/icons/copy';
	import History from '@lucide/svelte/icons/history';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import type {
		BackupOverviewResponse,
		BackupS3ConfigResponse,
		BackupS3TestResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatTimeZoneShortLabel } from '$lib/format/datetime';
	import { modalBanner } from '$lib/motion';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { cn } from '$lib/utils';
	import {
		describeBackupCron,
		formatBackupDurationMs,
		formatS3RetentionSummary,
		normalizeBackupUnitLabels,
		scheduleStatusTone
	} from './backupsHelpers';

	const DOCKER_RESTORE_SNIPPET = `docker compose stop miru
rm -f ./data/miru.db-wal ./data/miru.db-shm
gunzip -c ./data/backups/<backup-file>.db.gz > ./data/miru.db
chmod 0600 ./data/miru.db
docker compose start miru`;

	type Props = {
		schedule: BackupOverviewResponse['schedule'] | null;
		retention: BackupOverviewResponse['retention'] | null;
		s3Config: BackupS3ConfigResponse | null;
		togglingAuto: boolean;
		s3TestingQuick: boolean;
		s3QuickTestResult: BackupS3TestResponse | null;
		copiedKey: string | null;
		getBadgePulse: (key: string) => number;
		onToggleAutomatic: (nextEnabled: boolean) => void;
		onOpenPolicySheet: () => void;
		onOpenHistorySheet: () => void;
		onQuickTestS3: () => void;
		onOpenS3Sheet: () => void;
		onCopyText: (key: string, text: string) => void;
	};

	let {
		schedule,
		retention,
		s3Config,
		togglingAuto,
		s3TestingQuick,
		s3QuickTestResult,
		copiedKey,
		getBadgePulse,
		onToggleAutomatic,
		onOpenPolicySheet,
		onOpenHistorySheet,
		onQuickTestS3,
		onOpenS3Sheet,
		onCopyText
	}: Props = $props();

	let dockerRestorePreEl = $state<HTMLPreElement | null>(null);
	let dockerRestoreScrollable = $state(false);

	function formatRetentionSummary(): string {
		if (!retention) return '';
		const parts: string[] = [];
		if (retention.retentionCount > 0) parts.push(`Keep last ${retention.retentionCount}`);
		if (retention.retentionDays > 0) parts.push(`${retention.retentionDays} days`);
		if (parts.length === 0) return 'No automatic pruning · Manual backups preserved';
		return `${parts.join(' / ')} · Manual backups preserved`;
	}
</script>

<!-- Automation & Off-Site Storage (2-column split panel on desktop, stacked cleanly on mobile) -->
<section
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
	aria-label="Backup automation and off-site storage"
>
	<div class="grid grid-cols-1 divide-y divide-border lg:grid-cols-2 lg:divide-x lg:divide-y-0">
		<!-- Automatic Backups -->
		{#if schedule && retention}
			<div class="flex min-w-0 flex-col justify-between gap-4 p-4">
				<div class="space-y-2.5">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<CalendarClock class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
							<h3 class="font-heading text-sm font-semibold text-fg-primary">Automatic Backups</h3>
							{#if schedule.isRunning}
								<StatusBadge tone="primary" pulse>Running</StatusBadge>
							{:else if schedule.enabled}
								<StatusBadge tone="success" confirmPulse={getBadgePulse('backup-schedule')}>
									Scheduled
								</StatusBadge>
							{:else}
								<StatusBadge tone="neutral">Disabled</StatusBadge>
							{/if}
							{#if schedule.lastStatus && !schedule.isRunning}
								<StatusBadge tone={scheduleStatusTone(schedule.lastStatus)}>
									Last: {schedule.lastStatus.toLowerCase()}
								</StatusBadge>
							{/if}
						</div>

						<label class="inline-flex cursor-pointer items-center gap-2 font-heading text-xs font-semibold text-fg-secondary">
							<Switch
								checked={schedule.enabled}
								disabled={togglingAuto}
								onCheckedChange={onToggleAutomatic}
								aria-label="Enable automatic backups"
							/>
							<span>{schedule.enabled ? 'Enabled' : 'Disabled'}</span>
						</label>
					</div>

					<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
						{describeBackupCron(schedule.cronExpression)} · {formatRetentionSummary()}
					</p>

					<dl class="grid grid-cols-1 gap-2 rounded-lg bg-elevated/60 px-3 py-2 text-xs sm:grid-cols-2">
						<div>
							<dt class="font-heading font-semibold text-fg-muted">Next run</dt>
							<dd class="mt-0.5 flex flex-wrap items-center gap-1 text-fg-primary">
								{#if schedule.enabled && schedule.nextRunAtMs}
									<Clock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
									<Timestamp at={schedule.nextRunAtMs} absolute class="text-xs text-fg-primary" />
									<span class="font-mono text-xs text-fg-muted">
										{formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, schedule.nextRunAtMs)}
									</span>
								{:else}
									<span class="text-fg-muted">Paused</span>
								{/if}
							</dd>
						</div>
						<div>
							<dt class="font-heading font-semibold text-fg-muted">Last run</dt>
							<dd class="mt-0.5 text-fg-primary">
								{#if schedule.lastRunAtMs}
									<Timestamp at={schedule.lastRunAtMs} />
									{#if schedule.lastDurationMs != null}
										<span class="font-mono text-xs text-fg-secondary tabular-nums">
											· {formatBackupDurationMs(schedule.lastDurationMs)}
										</span>
									{/if}
								{:else}
									<span class="text-fg-muted">Never run</span>
								{/if}
							</dd>
						</div>
					</dl>

					{#if schedule.lastSummary}
						<p class="text-xs text-fg-secondary break-words">{normalizeBackupUnitLabels(schedule.lastSummary)}</p>
					{:else if schedule.lastError}
						<p class="text-xs text-danger break-words">{schedule.lastError}</p>
					{/if}
				</div>

				<div class="flex flex-wrap items-center gap-2 border-t border-border/70 pt-3">
					<Button variant="outline" size="sm" onclick={onOpenPolicySheet}>
						<SlidersHorizontal class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Configure</span>
					</Button>
					<Button variant="outline" size="sm" onclick={onOpenHistorySheet}>
						<History class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Run History</span>
					</Button>
				</div>
			</div>
		{/if}

		<!-- Off-Site S3 Storage -->
		<div class="flex min-w-0 flex-col justify-between gap-4 p-4">
			<div class="space-y-2.5">
				<div class="flex flex-wrap items-center gap-2">
					<Cloud class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
					<h3 class="font-heading text-sm font-semibold text-fg-primary">Off-Site S3 Storage</h3>
					{#if s3Config?.enabled}
						<StatusBadge tone="success" confirmPulse={getBadgePulse('backup-s3')}>
							Enabled
						</StatusBadge>
					{:else if s3Config?.configured}
						<StatusBadge tone="neutral">Disabled</StatusBadge>
					{:else}
						<StatusBadge tone="neutral">Not configured</StatusBadge>
					{/if}
					{#if s3Config?.envManaged}
						<Tag tone="primary">Env-managed</Tag>
					{/if}
					{#if s3Config?.configured}
						<Tag tone="neutral">
							{s3Config.storageMode === 'upload_only' ? 'Upload only' : 'Mirror'}
						</Tag>
						{#if s3Config.clientEncryption}
							<Tag tone="primary">Encrypted</Tag>
						{/if}
					{/if}
				</div>

				{#if s3Config?.configured}
					<dl class="grid grid-cols-1 gap-2 rounded-lg bg-elevated/60 px-3 py-2 text-xs sm:grid-cols-2">
						<div class="min-w-0 sm:col-span-2">
							<dt class="font-heading font-semibold text-fg-muted">Destination</dt>
							<dd class="mt-0.5 truncate font-mono text-xs text-fg-primary" title={`s3://${s3Config.bucket}/${s3Config.prefix}`}>
								s3://{s3Config.bucket}/{s3Config.prefix}
								<span class="font-sans text-fg-muted">({s3Config.region})</span>
							</dd>
						</div>
						<div>
							<dt class="font-heading font-semibold text-fg-muted">S3 retention</dt>
							<dd class="mt-0.5 text-fg-secondary">{formatS3RetentionSummary(s3Config)}</dd>
						</div>
						{#if s3Config.accessKeyIdPreview}
							<div>
								<dt class="font-heading font-semibold text-fg-muted">Access key</dt>
								<dd class="mt-0.5 font-mono text-fg-secondary">{s3Config.accessKeyIdPreview}</dd>
							</div>
						{/if}
					</dl>
				{:else}
					<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
						Mirror verified SQLite backups off-site with optional streaming AES-256-GCM encryption.
					</p>
					<dl class="grid grid-cols-1 gap-2 rounded-lg bg-elevated/60 px-3 py-2 text-xs sm:grid-cols-2">
						<div>
							<dt class="font-heading font-semibold text-fg-muted">Compatible targets</dt>
							<dd class="mt-0.5 text-fg-primary">AWS S3, R2, B2, MinIO, Garage</dd>
						</div>
						<div>
							<dt class="font-heading font-semibold text-fg-muted">Client encryption</dt>
							<dd class="mt-0.5 text-fg-primary">
								{#if s3Config?.encryptionKeyConfigured}
									Ready (<code class="font-mono">MIRUENC1</code>)
								{:else}
									Requires <code class="font-mono">MIRU_ENCRYPTION_KEY</code>
								{/if}
							</dd>
						</div>
					</dl>
				{/if}

				{#if s3QuickTestResult}
					<div
						transition:modalBanner={{ duration: 220 }}
						role="status"
						class={cn(
							'flex items-start gap-2 rounded-lg px-3 py-2 text-xs',
							s3QuickTestResult.ok
								? 'bg-success-soft text-success'
								: 'bg-danger-soft text-danger'
						)}
					>
						{#if s3QuickTestResult.ok}
							<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						{:else}
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						{/if}
						<div class="min-w-0">
							<div class="break-words font-medium">
								{s3QuickTestResult.message}
								<span class="font-mono tabular-nums">({s3QuickTestResult.latencyMs}ms)</span>
							</div>
							{#if s3QuickTestResult.hint}
								<p class="mt-0.5 break-words text-xs">{s3QuickTestResult.hint}</p>
							{/if}
						</div>
					</div>
				{/if}
			</div>

			<div class="flex flex-wrap items-center gap-2 border-t border-border/70 pt-3">
				{#if s3Config?.configured}
					<Button
						variant="outline"
						size="sm"
						onclick={onQuickTestS3}
						disabled={s3TestingQuick}
					>
						{#if s3TestingQuick}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Testing…</span>
						{:else}
							<PlugZap class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Test Connection</span>
						{/if}
					</Button>
				{/if}
				<Button variant="outline" size="sm" onclick={onOpenS3Sheet}>
					<SlidersHorizontal class="h-3.5 w-3.5" aria-hidden="true" />
					<span>{s3Config?.envManaged ? 'View S3' : 'Configure S3'}</span>
				</Button>
			</div>
		</div>
	</div>
</section>

<!-- Security & offline restore guidance -->
<section
	class="overflow-hidden rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
	aria-label="Backup security and offline restore guidance"
>
	<div class="flex items-start gap-3">
		<KeyRound class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
		<div class="min-w-0 flex-1 text-xs leading-relaxed text-fg-secondary">
			<p class="font-heading font-semibold text-fg-primary">
				Store archives privately &amp; back up <code class="font-mono font-medium">MIRU_ENCRYPTION_KEY</code> separately
			</p>
			<p class="mt-1 text-pretty">
				Backups include AES-256-GCM encrypted media server tokens and webhook secrets.
				Restoring on a new host requires the same <code class="font-mono">MIRU_ENCRYPTION_KEY</code>.
				Always restore offline while Miru is stopped and delete stale
				<code class="font-mono">-wal</code>/<code class="font-mono">-shm</code> files first.
			</p>
		</div>
	</div>
	<details class="group mt-2.5 text-xs leading-relaxed text-fg-secondary sm:pl-7">
		<summary
			class="inline-flex cursor-pointer list-none items-center gap-1 font-heading font-semibold text-primary-text hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			<ChevronRight
				class="h-3.5 w-3.5 shrink-0 transition-transform group-open:rotate-90 motion-reduce:transition-none"
				aria-hidden="true"
			/>
			<span>Offline restore commands (Docker Compose)</span>
		</summary>
		<div class="mt-2.5 min-w-0 max-w-full rounded-lg bg-elevated/60 p-3">
			<div class="flex items-start justify-between gap-2 sm:items-center">
				<span class="min-w-0 font-heading text-xs font-semibold text-fg-secondary">
					Stop Miru, clear WAL/SHM sidecars, gunzip over miru.db, restart
				</span>
				<Button
					variant="ghost"
					size="sm"
					class="shrink-0"
					onclick={() => onCopyText('docker-restore', DOCKER_RESTORE_SNIPPET)}
					aria-label="Copy offline restore commands"
				>
					<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
						<span class="miru-icon-swap-layer" data-active={copiedKey === 'docker-restore' ? 'true' : 'false'}>
							<Check class="h-3.5 w-3.5 text-success" />
						</span>
						<span class="miru-icon-swap-layer" data-active={copiedKey !== 'docker-restore' ? 'true' : 'false'}>
							<Copy class="h-3.5 w-3.5" />
						</span>
					</span>
					<span>{copiedKey === 'docker-restore' ? 'Copied' : 'Copy'}</span>
				</Button>
			</div>
			<div class="relative mt-2 max-w-full">
				<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
				<pre
					bind:this={dockerRestorePreEl}
					tabindex="0"
					class={cn(
						'miru-overlay-scroll max-w-full overflow-x-auto rounded-md bg-canvas p-2.5 font-mono text-xs leading-relaxed text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						dockerRestoreScrollable && 'pb-4'
					)}
				><code>{DOCKER_RESTORE_SNIPPET}</code></pre>
				<OverlayScrollbar
					target={dockerRestorePreEl}
					orientation="horizontal"
					alwaysVisible
					onScrollableChange={(next) => (dockerRestoreScrollable = next)}
				/>
			</div>
		</div>
	</details>
</section>
