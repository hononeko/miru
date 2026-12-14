<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Cloud from '@lucide/svelte/icons/cloud';
	import CloudUpload from '@lucide/svelte/icons/cloud-upload';
	import Copy from '@lucide/svelte/icons/copy';
	import Database from '@lucide/svelte/icons/database';
	import Download from '@lucide/svelte/icons/download';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import History from '@lucide/svelte/icons/history';
	import Info from '@lucide/svelte/icons/info';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Lock from '@lucide/svelte/icons/lock';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { Switch } from 'bits-ui';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		BackupOverviewResponse,
		BackupRecordDto,
		BackupS3ConfigResponse,
		BackupS3TestResponse,
		BackupVerificationResponse,
		ScheduledJobRunDto
	} from '$api/types';
	import BackupS3ConfigSheet from '$components/miru/BackupS3ConfigSheet.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import type { BadgeTone } from '$components/ui/badgeTones';
	import { copyToClipboard } from '$lib/clipboard';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn, formatBytes } from '$lib/utils';

	const DISK_HEADROOM_BYTES = 32 * 1024 * 1024;
	const MAX_NOTE_LENGTH = 200;
	const DATABASE_BACKUP_JOB_ID = 'database_backup';

	const SCHEDULE_PRESETS = [
		{ id: 'daily-03', label: 'Daily at 03:00 UTC', cron: '0 3 * * *' },
		{ id: 'every-12h', label: 'Every 12 hours', cron: '0 */12 * * *' },
		{ id: 'weekly-sun', label: 'Weekly on Sunday at 03:00 UTC', cron: '0 3 * * 0' }
	] as const;

	const PG_DUMP_SNIPPET = `pg_dump --format=custom --no-owner --file=miru-$(date -u +%Y%m%dT%H%M%SZ).dump "$DATABASE_URL"`;
	const CNPG_SNIPPET = `apiVersion: postgresql.cnpg.io/v1
kind: ScheduledBackup
metadata:
  name: miru-postgres-daily
spec:
  schedule: "0 0 3 * * *"
  backupOwnerReference: self
  cluster:
    name: miru-postgres`;
	const DOCKER_RESTORE_SNIPPET = `docker compose stop miru
rm -f ./data/miru.db-wal ./data/miru.db-shm
gunzip -c ./data/backups/<backup-file>.db.gz > ./data/miru.db
chmod 0600 ./data/miru.db
docker compose start miru`;

	let actionError = $state<string | null>(null);
	let notice = $state<string | null>(null);
	let createModalOpen = $state(false);
	let createNoteInput = $state('');
	let creating = $state(false);
	let createError = $state<string | null>(null);
	let verifyingIds = $state<Record<string, boolean>>({});
	let lastVerification = $state<BackupVerificationResponse | null>(null);
	let copiedKey = $state<string | null>(null);
	let copiedTimer: ReturnType<typeof setTimeout> | null = null;

	// Automatic backups schedule & retention state
	let togglingAuto = $state(false);
	let policySheetOpen = $state(false);
	let policyCronInput = $state('0 3 * * *');
	let policyRunOnStartup = $state(false);
	let policyRetentionCountInput = $state('7');
	let policyRetentionDaysInput = $state('30');
	let policyCountResetPending = $state(false);
	let policyDaysResetPending = $state(false);
	let policySaving = $state(false);
	let policyError = $state<string | null>(null);

	// Run history sheet state
	let historySheetOpen = $state(false);

	// Off-site S3 target state
	let s3SheetOpen = $state(false);
	let s3TestingQuick = $state(false);
	let s3QuickTestResult = $state<BackupS3TestResponse | null>(null);
	let uploadingS3Ids = $state<Record<string, boolean>>({});
	let deleteScopeTarget = $state<BackupRecordDto | null>(null);
	let deleteScopeChoice = $state<'all' | 'local' | 's3'>('all');
	let deleteScopeBusy = $state(false);
	let deleteScopeError = $state<string | null>(null);

	const backupsQuery = createMiruQuery<BackupOverviewResponse>(() => ({
		key: queryKeys.adminBackups(),
		fallbackError: 'Failed to load database backups.',
		fetcher: (signal) => api.GET('/api/v1/admin/backups', { signal }).then(unwrap)
	}));

	const s3ConfigQuery = createMiruQuery<BackupS3ConfigResponse>(() => ({
		key: queryKeys.adminBackupsS3(),
		fallbackError: 'Failed to load S3 backup target settings.',
		fetcher: (signal) => api.GET('/api/v1/admin/backups/s3', { signal }).then(unwrap)
	}));

	const historyQuery = createMiruQuery<ScheduledJobRunDto[]>(() => ({
		key: historySheetOpen ? queryKeys.adminJobRuns(DATABASE_BACKUP_JOB_ID) : null,
		enabled: historySheetOpen,
		cache: false,
		keepPreviousData: false,
		fallbackError: 'Failed to load backup run history.',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/jobs/{id}/runs', {
					params: { path: { id: DATABASE_BACKUP_JOB_ID }, query: { limit: 30 } },
					signal
				})
				.then(unwrap)
				.then((res) => res.runs)
	}));

	const overview = $derived(backupsQuery.data);
	const s3Config = $derived(s3ConfigQuery.data ?? null);
	const loading = $derived(backupsQuery.loading);
	const refreshing = $derived(backupsQuery.refreshing);
	const error = $derived(actionError ?? backupsQuery.error);
	const backups = $derived(overview?.backups ?? []);
	const latestBackup = $derived(backups[0] ?? null);
	const schedule = $derived(overview?.schedule ?? null);
	const retention = $derived(overview?.retention ?? null);
	const isBusy = $derived(creating || overview?.backupInProgress === true || schedule?.isRunning === true);
	const historyRuns = $derived(historyQuery.data ?? []);
	const historyLoading = $derived(historyQuery.loading);
	const historyError = $derived(historyQuery.error);

	const lowDiskSpace = $derived.by(() => {
		if (!overview?.supported || overview.usableSpaceBytes == null) return false;
		const dbBytes = overview.databaseSizeBytes ?? 0;
		const required = Math.ceil(dbBytes * 1.5) + DISK_HEADROOM_BYTES;
		return overview.usableSpaceBytes < required;
	});

	async function copyText(key: string, text: string) {
		const ok = await copyToClipboard(text);
		if (!ok) return;
		copiedKey = key;
		if (copiedTimer) clearTimeout(copiedTimer);
		copiedTimer = setTimeout(() => {
			if (copiedKey === key) copiedKey = null;
		}, 2000);
	}

	function openCreateModal() {
		createError = null;
		createNoteInput = '';
		createModalOpen = true;
	}

	async function handleCreateBackup(e: SubmitEvent) {
		e.preventDefault();
		if (creating) return;
		const trimmed = createNoteInput.trim();
		if (trimmed.length > MAX_NOTE_LENGTH) {
			createError = `Note must be ${MAX_NOTE_LENGTH} characters or fewer.`;
			return;
		}
		creating = true;
		createError = null;
		actionError = null;
		notice = null;
		try {
			const created = await api
				.POST('/api/v1/admin/backups', {
					body: trimmed.length > 0 ? { note: trimmed } : {}
				})
				.then(unwrap);
			createModalOpen = false;
			createNoteInput = '';
			notice = `Created and verified backup ${created.filename} (${formatBytes(created.compressedSizeBytes)}).`;
			await invalidateMiruQueries(queryKeys.adminBackups());
		} catch (err) {
			createError =
				err instanceof MiruApiError ? err.message : 'Failed to create database backup.';
		} finally {
			creating = false;
		}
	}

	async function handleVerifyBackup(backup: BackupRecordDto) {
		if (verifyingIds[backup.id]) return;
		verifyingIds = { ...verifyingIds, [backup.id]: true };
		actionError = null;
		notice = null;
		try {
			const result = await api
				.POST('/api/v1/admin/backups/{id}/verify', {
					params: { path: { id: backup.id } }
				})
				.then(unwrap);
			lastVerification = result;
			if (result.valid) {
				notice = `Verified ${result.filename}: SHA-256 and SQLite integrity check passed (${result.durationMs}ms).`;
			} else {
				actionError = `Verification failed for ${result.filename}: ${
					result.checksumMatched === false
						? 'SHA-256 checksum mismatch'
						: result.quickCheckMessage
				}.`;
			}
			await invalidateMiruQueries(queryKeys.adminBackups());
		} catch (err) {
			actionError =
				err instanceof MiruApiError ? err.message : `Failed to verify ${backup.filename}.`;
		} finally {
			const next = { ...verifyingIds };
			delete next[backup.id];
			verifyingIds = next;
		}
	}

	async function handleDeleteBackup(
		backup: BackupRecordDto,
		location: 'local' | 's3' | 'all' = 'all'
	): Promise<string | null> {
		actionError = null;
		notice = null;
		try {
			await api
				.DELETE('/api/v1/admin/backups/{id}', {
					params: {
						path: { id: backup.id },
						query: location === 'all' ? undefined : { location }
					}
				})
				.then(unwrap);
			if (lastVerification?.id === backup.id) {
				lastVerification = null;
			}
			const scopeText =
				location === 'local' ? ' from local disk' : location === 's3' ? ' from S3' : '';
			notice = `Deleted backup ${backup.filename}${scopeText}.`;
			await invalidateMiruQueries(queryKeys.adminBackups());
			return null;
		} catch (err) {
			return err instanceof MiruApiError
				? err.message
				: `Failed to delete ${backup.filename}.`;
		}
	}

	async function handleQuickTestS3() {
		if (s3TestingQuick) return;
		s3TestingQuick = true;
		s3QuickTestResult = null;
		actionError = null;
		try {
			s3QuickTestResult = await api
				.POST('/api/v1/admin/backups/s3/test', { body: {} })
				.then(unwrap);
		} catch (err) {
			actionError = err instanceof MiruApiError ? err.message : 'S3 connection test failed.';
		} finally {
			s3TestingQuick = false;
		}
	}

	async function handleUploadBackupToS3(backup: BackupRecordDto) {
		if (uploadingS3Ids[backup.id]) return;
		uploadingS3Ids = { ...uploadingS3Ids, [backup.id]: true };
		actionError = null;
		notice = null;
		try {
			const uploaded = await api
				.POST('/api/v1/admin/backups/{id}/upload-s3', {
					params: { path: { id: backup.id } }
				})
				.then(unwrap);
			notice = `Uploaded ${uploaded.filename} to S3${uploaded.encrypted ? ' (encrypted)' : ''}.`;
			await invalidateMiruQueries(queryKeys.adminBackups());
		} catch (err) {
			actionError =
				err instanceof MiruApiError
					? err.message
					: `Failed to upload ${backup.filename} to S3.`;
		} finally {
			const next = { ...uploadingS3Ids };
			delete next[backup.id];
			uploadingS3Ids = next;
		}
	}

	function openDeleteScopeModal(backup: BackupRecordDto) {
		deleteScopeTarget = backup;
		deleteScopeChoice = 'all';
		deleteScopeError = null;
	}

	async function handleConfirmScopedDelete(e: SubmitEvent) {
		e.preventDefault();
		if (!deleteScopeTarget || deleteScopeBusy) return;
		deleteScopeBusy = true;
		deleteScopeError = null;
		const err = await handleDeleteBackup(deleteScopeTarget, deleteScopeChoice);
		deleteScopeBusy = false;
		if (err) {
			deleteScopeError = err;
		} else {
			deleteScopeTarget = null;
		}
	}

	function locationLabel(location: BackupRecordDto['location']): string {
		if (location === 'both') return 'Local + S3';
		if (location === 's3') return 'S3';
		return 'Local';
	}

	function locationTone(location: BackupRecordDto['location']): BadgeTone {
		if (location === 'both') return 'success';
		if (location === 's3') return 'primary';
		return 'neutral';
	}

	function formatS3RetentionSummary(cfg: BackupS3ConfigResponse): string {
		const parts: string[] = [];
		if (cfg.retentionCount != null) {
			parts.push(cfg.retentionCount === 0 ? 'No count cap' : `Keep last ${cfg.retentionCount}`);
		}
		if (cfg.retentionDays != null) {
			parts.push(cfg.retentionDays === 0 ? 'No age cap' : `${cfg.retentionDays} days`);
		}
		return parts.length > 0 ? parts.join(' / ') : 'Inherits local retention policy';
	}

	function downloadHref(backup: BackupRecordDto): string {
		const query = backup.location === 's3' ? '?location=s3' : '';
		return `/api/v1/admin/backups/${encodeURIComponent(backup.id)}/download${query}`;
	}

	function shortSha(sha: string | null | undefined): string {
		if (!sha) return '—';
		return sha.length > 12 ? `${sha.slice(0, 12)}…` : sha;
	}

	function describeBackupCron(cron: string): string {
		const preset = SCHEDULE_PRESETS.find((p) => p.cron === cron.trim());
		if (preset) return preset.label;
		const parts = cron.trim().split(/\s+/);
		if (parts.length !== 5) return `${cron} (UTC)`;
		const [min, hour, dom, month, dow] = parts;
		if (dom === '*' && month === '*' && dow === '*' && /^\d+$/.test(min) && /^\d+$/.test(hour)) {
			return `Daily at ${String(Number(hour)).padStart(2, '0')}:${String(Number(min)).padStart(2, '0')} UTC`;
		}
		if (dom === '*' && month === '*' && dow === '*' && /^\d+$/.test(min) && hour.startsWith('*/')) {
			const step = Number(hour.slice(2));
			if (Number.isInteger(step) && step > 0) return `Every ${step} hours (UTC)`;
		}
		return `Cron ${cron} (UTC)`;
	}

	function formatRetentionSummary(): string {
		if (!retention) return '';
		const parts: string[] = [];
		if (retention.retentionCount > 0) parts.push(`Keep last ${retention.retentionCount}`);
		if (retention.retentionDays > 0) parts.push(`${retention.retentionDays} days`);
		if (parts.length === 0) return 'No automatic pruning · Manual backups preserved';
		return `${parts.join(' / ')} · Manual backups preserved`;
	}

	function scheduleStatusTone(status: string | null | undefined): BadgeTone {
		switch (status) {
			case 'SUCCEEDED':
				return 'success';
			case 'FAILED':
				return 'danger';
			case 'RUNNING':
				return 'primary';
			case 'CANCELLED':
				return 'warning';
			default:
				return 'neutral';
		}
	}

	function formatDurationMs(ms: number | null | undefined): string {
		if (ms == null || ms < 0) return '—';
		if (ms < 1000) return `${Math.round(ms)}ms`;
		const sec = ms / 1000;
		return sec < 60 ? `${sec.toFixed(1)}s` : `${Math.floor(sec / 60)}m ${Math.round(sec % 60)}s`;
	}

	async function handleToggleAutomatic(nextEnabled: boolean) {
		if (!schedule || togglingAuto) return;
		togglingAuto = true;
		actionError = null;
		notice = null;
		try {
			const updated = await api
				.PATCH('/api/v1/admin/backups/policy', {
					body: { enabled: nextEnabled }
				})
				.then(unwrap);
			backupsQuery.setData(() => updated);
			notice = `Automatic database backups ${nextEnabled ? 'enabled' : 'disabled'}.`;
			void invalidateMiruQueries(queryKeys.adminJobs());
		} catch (err) {
			actionError =
				err instanceof MiruApiError
					? err.message
					: 'Failed to update automatic backup schedule.';
		} finally {
			togglingAuto = false;
		}
	}

	function openPolicySheet() {
		if (!schedule || !retention) return;
		policyCronInput = schedule.cronExpression;
		policyRunOnStartup = schedule.runOnStartup;
		policyRetentionCountInput = String(retention.retentionCount);
		policyRetentionDaysInput = String(retention.retentionDays);
		policyCountResetPending = false;
		policyDaysResetPending = false;
		policyError = null;
		policySheetOpen = true;
	}

	async function handleSavePolicy(e: SubmitEvent) {
		e.preventDefault();
		if (!schedule || !retention || policySaving) return;

		const trimmedCron = policyCronInput.trim();
		if (!trimmedCron) {
			policyError = 'Enter a 5-field UTC cron expression.';
			return;
		}
		const parsedCount = Number.parseInt(String(policyRetentionCountInput ?? '').trim(), 10);
		const parsedDays = Number.parseInt(String(policyRetentionDaysInput ?? '').trim(), 10);
		if (!Number.isInteger(parsedCount) || parsedCount < 0 || parsedCount > 365) {
			policyError = 'Keep last N scheduled backups must be between 0 and 365.';
			return;
		}
		if (!Number.isInteger(parsedDays) || parsedDays < 0 || parsedDays > 3650) {
			policyError = 'Delete after N days must be between 0 and 3650.';
			return;
		}
		const effectiveCount = policyCountResetPending ? retention.defaultRetentionCount : parsedCount;
		const effectiveDays = policyDaysResetPending ? retention.defaultRetentionDays : parsedDays;
		if (schedule.enabled && effectiveCount === 0 && effectiveDays === 0) {
			policyError =
				'At least one retention limit (count or days) must be 1 or greater when automatic backups are enabled.';
			return;
		}

		policySaving = true;
		policyError = null;
		actionError = null;
		notice = null;
		try {
			const updated = await api
				.PATCH('/api/v1/admin/backups/policy', {
					body: {
						cronExpression: trimmedCron === schedule.defaultCronExpression ? '' : trimmedCron,
						runOnStartup: policyRunOnStartup,
						retentionCount: policyCountResetPending ? null : parsedCount,
						retentionDays: policyDaysResetPending ? null : parsedDays
					}
				})
				.then(unwrap);
			backupsQuery.setData(() => updated);
			policySheetOpen = false;
			notice = 'Updated automatic backup schedule and retention policy.';
			void invalidateMiruQueries(queryKeys.adminJobs());
		} catch (err) {
			policyError =
				err instanceof MiruApiError ? err.message : 'Failed to save backup policy.';
		} finally {
			policySaving = false;
		}
	}
</script>

<section class="flex flex-col gap-5" aria-labelledby="backups-heading">
	<div class="flex flex-wrap items-start justify-between gap-3">
		<div class="min-w-0">
			<h2 id="backups-heading" class="text-base font-semibold text-fg-primary">
				Database Backups
			</h2>
			<p class="mt-0.5 text-xs text-fg-secondary">
				Take consistent, verified hot snapshots of Miru’s SQLite database and download archives
				for off-site disaster recovery.
			</p>
		</div>
		<div class="flex shrink-0 items-center gap-2">
			<Button
				variant="secondary"
				size="sm"
				onclick={() => backupsQuery.refetch()}
				disabled={loading || refreshing}
				aria-label="Refresh backups"
			>
				<RefreshCw class={cn('h-3.5 w-3.5', refreshing && 'animate-spin')} aria-hidden="true" />
				<span>Refresh</span>
			</Button>
			{#if overview?.supported}
				<Button variant="primary" size="sm" onclick={openCreateModal} disabled={isBusy}>
					{#if isBusy}
						<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
						<span>Backup in progress…</span>
					{:else}
						<Plus class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Create Backup</span>
					{/if}
				</Button>
			{/if}
		</div>
	</div>

	{#if error}
		<div
			role="alert"
			class="flex items-start gap-2.5 rounded-xl border border-danger/40 bg-danger/10 px-4 py-3 text-xs text-danger"
		>
			<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
			<span class="min-w-0 break-words">{error}</span>
		</div>
	{/if}

	{#if notice}
		<div
			role="status"
			class="flex items-start gap-2.5 rounded-xl border border-success/40 bg-success/10 px-4 py-3 text-xs text-success"
		>
			<CheckCircle2 class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
			<span class="min-w-0 break-words">{notice}</span>
		</div>
	{/if}

	{#if loading && !overview}
		<div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
			{#each [1, 2, 3, 4] as item (item)}
				<div class="rounded-xl border border-border bg-surface p-4">
					<Skeleton class="h-3 w-20" />
					<Skeleton class="mt-2 h-6 w-24" />
				</div>
			{/each}
		</div>
		<div class="rounded-xl border border-border bg-surface p-4">
			<Skeleton class="h-4 w-48" />
			<Skeleton class="mt-3 h-10 w-full" />
			<Skeleton class="mt-2 h-10 w-full" />
		</div>
	{:else if overview && !overview.supported}
		<div class="rounded-xl border border-border bg-surface p-5">
			<div class="flex items-start gap-3">
				<div
					class="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-border bg-surface-elevated text-fg-secondary"
				>
					<Info class="h-4.5 w-4.5" aria-hidden="true" />
				</div>
				<div class="min-w-0 flex-1">
					<div class="flex flex-wrap items-center gap-2">
						<h3 class="text-sm font-semibold text-fg-primary">
							Built-in Backups Unavailable ({overview.dialect.toUpperCase()})
						</h3>
						<Tag tone="neutral">{overview.dialect}</Tag>
					</div>
					<p class="mt-1.5 text-xs leading-relaxed text-fg-secondary">
						{overview.unsupportedReason ??
							'Built-in hot backups are only supported for file-backed SQLite databases.'}
					</p>

					{#if overview.dialect === 'postgres'}
						<div class="mt-4 grid gap-3 lg:grid-cols-2">
							<div class="rounded-lg border border-border bg-canvas/60 p-3.5">
								<div class="flex items-center justify-between gap-2">
									<span class="text-xs font-medium text-fg-primary">
										Logical backup with pg_dump
									</span>
									<Button
										variant="ghost"
										size="sm"
										onclick={() => copyText('pg-dump', PG_DUMP_SNIPPET)}
										aria-label="Copy pg_dump command"
									>
										{#if copiedKey === 'pg-dump'}
											<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
											<span>Copied</span>
										{:else}
											<Copy class="h-3.5 w-3.5" aria-hidden="true" />
											<span>Copy</span>
										{/if}
									</Button>
								</div>
								<pre
									class="mt-2 overflow-x-auto rounded-md bg-surface-elevated/70 p-2.5 font-mono text-[11px] leading-relaxed text-fg-primary"
								><code>{PG_DUMP_SNIPPET}</code></pre>
							</div>

							<div class="rounded-lg border border-border bg-canvas/60 p-3.5">
								<div class="flex items-center justify-between gap-2">
									<span class="text-xs font-medium text-fg-primary">
										Kubernetes (CloudNativePG ScheduledBackup)
									</span>
									<Button
										variant="ghost"
										size="sm"
										onclick={() => copyText('cnpg', CNPG_SNIPPET)}
										aria-label="Copy CloudNativePG manifest"
									>
										{#if copiedKey === 'cnpg'}
											<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
											<span>Copied</span>
										{:else}
											<Copy class="h-3.5 w-3.5" aria-hidden="true" />
											<span>Copy</span>
										{/if}
									</Button>
								</div>
								<pre
									class="mt-2 overflow-x-auto rounded-md bg-surface-elevated/70 p-2.5 font-mono text-[11px] leading-relaxed text-fg-primary"
								><code>{CNPG_SNIPPET}</code></pre>
							</div>
						</div>
					{/if}
				</div>
			</div>
		</div>
	{:else if overview}
		<!-- Automatic Backups schedule & retention card -->
		{#if schedule && retention}
			<div class="rounded-xl border border-border bg-surface p-4">
				<div class="flex flex-wrap items-start justify-between gap-3">
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-2">
							<CalendarClock class="h-4 w-4 text-accent" aria-hidden="true" />
							<h3 class="text-sm font-semibold text-fg-primary">Automatic Backups</h3>
							{#if schedule.isRunning}
								<StatusBadge tone="primary" pulse>Running</StatusBadge>
							{:else if schedule.enabled}
								<StatusBadge tone="success">Scheduled</StatusBadge>
							{:else}
								<StatusBadge tone="neutral">Disabled</StatusBadge>
							{/if}
							{#if schedule.lastStatus && !schedule.isRunning}
								<StatusBadge tone={scheduleStatusTone(schedule.lastStatus)}>
									Last: {schedule.lastStatus.toLowerCase()}
								</StatusBadge>
							{/if}
						</div>
						<p class="mt-1.5 text-xs text-fg-secondary">
							{describeBackupCron(schedule.cronExpression)} · {formatRetentionSummary()}
						</p>
						<div class="mt-1.5 flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px] text-fg-tertiary">
							{#if schedule.enabled && schedule.nextRunAtMs}
								<span>
									Next run: <Timestamp at={schedule.nextRunAtMs} />
								</span>
							{/if}
							{#if schedule.lastRunAtMs}
								<span>
									Last run: <Timestamp at={schedule.lastRunAtMs} />
									{#if schedule.lastDurationMs != null}
										({formatDurationMs(schedule.lastDurationMs)})
									{/if}
								</span>
							{/if}
							{#if schedule.lastSummary}
								<span class="truncate text-fg-secondary">{schedule.lastSummary}</span>
							{:else if schedule.lastError}
								<span class="truncate text-danger">{schedule.lastError}</span>
							{/if}
						</div>
					</div>
					<div class="flex shrink-0 flex-wrap items-center gap-2">
						<label class="inline-flex cursor-pointer items-center gap-2 text-xs text-fg-secondary">
							<span class="sr-only">Enable automatic backups</span>
							<Switch.Root
								checked={schedule.enabled}
								disabled={togglingAuto}
								onCheckedChange={handleToggleAutomatic}
								aria-label="Enable automatic backups"
								class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-elevated transition-colors data-[state=checked]:border-accent data-[state=checked]:bg-accent disabled:cursor-not-allowed disabled:opacity-50"
							>
								<Switch.Thumb
									class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-fg-primary shadow-sm transition-transform data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-canvas"
								/>
							</Switch.Root>
						</label>
						<Button variant="secondary" size="sm" onclick={openPolicySheet}>
							<SlidersHorizontal class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Configure</span>
						</Button>
						<Button variant="secondary" size="sm" onclick={() => (historySheetOpen = true)}>
							<History class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Run History</span>
						</Button>
					</div>
				</div>
			</div>
		{/if}

		<!-- Off-Site S3 Backup Target card -->
		<div class="rounded-xl border border-border bg-surface p-4">
			<div class="flex flex-wrap items-start justify-between gap-3">
				<div class="min-w-0 flex-1">
					<div class="flex flex-wrap items-center gap-2">
						<Cloud class="h-4 w-4 text-accent" aria-hidden="true" />
						<h3 class="text-sm font-semibold text-fg-primary">Off-Site S3 Storage</h3>
						{#if s3Config?.enabled}
							<StatusBadge tone="success">Enabled</StatusBadge>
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
						<p class="mt-1.5 font-mono text-xs text-fg-secondary">
							s3://{s3Config.bucket}/{s3Config.prefix}
							<span class="font-sans text-fg-tertiary">({s3Config.region})</span>
						</p>
						<div class="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-fg-tertiary">
							<span>{formatS3RetentionSummary(s3Config)}</span>
							{#if s3Config.accessKeyIdPreview}
								<span class="font-mono">Key: {s3Config.accessKeyIdPreview}</span>
							{/if}
						</div>
					{:else}
						<p class="mt-1.5 text-xs text-fg-secondary">
							Mirror verified SQLite backups to AWS S3, Cloudflare R2, Backblaze B2, MinIO, or
							Garage with optional streaming AES-256-GCM encryption.
						</p>
					{/if}
					{#if s3QuickTestResult}
						<div
							role="status"
							class={cn(
								'mt-2.5 flex items-start gap-2 rounded-lg border px-3 py-2 text-xs',
								s3QuickTestResult.ok
									? 'border-success/40 bg-success/10 text-success'
									: 'border-danger/40 bg-danger/10 text-danger'
							)}
						>
							{#if s3QuickTestResult.ok}
								<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							{:else}
								<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							{/if}
							<div class="min-w-0">
								<div class="font-medium">
									{s3QuickTestResult.message} ({s3QuickTestResult.latencyMs}ms)
								</div>
								{#if s3QuickTestResult.hint}
									<p class="mt-0.5 text-[11px] opacity-90">{s3QuickTestResult.hint}</p>
								{/if}
							</div>
						</div>
					{/if}
				</div>
				<div class="flex shrink-0 flex-wrap items-center gap-2">
					{#if s3Config?.configured}
						<Button
							variant="secondary"
							size="sm"
							onclick={handleQuickTestS3}
							disabled={s3TestingQuick}
						>
							{#if s3TestingQuick}
								<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
								<span>Testing…</span>
							{:else}
								<PlugZap class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Test Connection</span>
							{/if}
						</Button>
					{/if}
					<Button variant="secondary" size="sm" onclick={() => (s3SheetOpen = true)}>
						<SlidersHorizontal class="h-3.5 w-3.5" aria-hidden="true" />
						<span>{s3Config?.envManaged ? 'View S3' : 'Configure S3'}</span>
					</Button>
				</div>
			</div>
		</div>

		{#if overview.s3DegradedReason}
			<div
				role="alert"
				class="flex flex-wrap items-start justify-between gap-3 rounded-xl border border-warning/40 bg-warning/10 px-4 py-3 text-xs text-warning"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2.5">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
					<div class="min-w-0">
						<div class="font-medium">S3 backup inventory temporarily unreachable</div>
						<p class="mt-0.5 break-words opacity-90">
							Showing local backups only: {overview.s3DegradedReason}
						</p>
					</div>
				</div>
				<Button
					variant="secondary"
					size="sm"
					onclick={() => backupsQuery.refetch()}
					disabled={refreshing}
				>
					<RefreshCw class={cn('h-3.5 w-3.5', refreshing && 'animate-spin')} aria-hidden="true" />
					<span>Retry</span>
				</Button>
			</div>
		{/if}

		<!-- Storage & health summary bar -->
		<div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
			<div class="rounded-xl border border-border bg-surface p-4">
				<div class="flex items-center gap-1.5 text-xs text-fg-secondary">
					<Database class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Database Size</span>
				</div>
				<div class="mt-1.5 font-mono text-lg font-semibold text-fg-primary tabular-nums">
					{overview.databaseSizeBytes != null ? formatBytes(overview.databaseSizeBytes) : '—'}
				</div>
				<div class="mt-1 text-[11px] text-fg-tertiary">SQLite WAL + main file</div>
			</div>

			<div class="rounded-xl border border-border bg-surface p-4">
				<div class="flex items-center gap-1.5 text-xs text-fg-secondary">
					<HardDrive class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Stored Backups</span>
				</div>
				<div class="mt-1.5 font-mono text-lg font-semibold text-fg-primary tabular-nums">
					{backups.length}
					<span class="text-xs font-normal text-fg-secondary">
						({formatBytes(overview.totalBackupBytes)})
					</span>
				</div>
				<div class="mt-1 truncate font-mono text-[11px] text-fg-tertiary" title={overview.backupDir ?? ''}>
					{overview.backupDir ?? '—'}
				</div>
			</div>

			<div
				class={cn(
					'rounded-xl border p-4',
					lowDiskSpace
						? 'border-warning/50 bg-warning/10'
						: 'border-border bg-surface'
				)}
			>
				<div class="flex items-center justify-between gap-1.5 text-xs text-fg-secondary">
					<span>Free Disk Space</span>
					{#if lowDiskSpace}
						<StatusBadge tone="warning">Low space</StatusBadge>
					{/if}
				</div>
				<div class="mt-1.5 font-mono text-lg font-semibold text-fg-primary tabular-nums">
					{overview.usableSpaceBytes != null ? formatBytes(overview.usableSpaceBytes) : '—'}
				</div>
				<div class="mt-1 text-[11px] text-fg-tertiary">
					{lowDiskSpace
						? 'Below 1.5× DB + 32 MiB safety headroom'
						: 'On backup volume'}
				</div>
			</div>

			<div class="rounded-xl border border-border bg-surface p-4">
				<div class="flex items-center gap-1.5 text-xs text-fg-secondary">
					<ShieldCheck class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Latest Backup</span>
				</div>
				<div class="mt-1.5 text-sm font-semibold text-fg-primary">
					{#if latestBackup}
						<Timestamp at={latestBackup.createdAtMs} />
					{:else}
						<span>None yet</span>
					{/if}
				</div>
				<div class="mt-1 text-[11px] text-fg-tertiary">
					{#if latestBackup}
						{latestBackup.verified ? 'Integrity verified' : 'Unverified archive'}
					{:else}
						Create a manual snapshot anytime
					{/if}
				</div>
			</div>
		</div>

		<!-- Security & offline restore guidance -->
		<div class="rounded-xl border border-border bg-surface p-4">
			<div class="flex items-start gap-3">
				<KeyRound class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<div class="min-w-0 flex-1 text-xs leading-relaxed text-fg-secondary">
					<p class="font-medium text-fg-primary">
						Store archives privately & back up <code class="font-mono">MIRU_ENCRYPTION_KEY</code> separately
					</p>
					<p class="mt-1">
						Backups include AES-256-GCM encrypted media server tokens and webhook secrets.
						Restoring on a new host requires the same <code class="font-mono">MIRU_ENCRYPTION_KEY</code>.
						Always restore offline while Miru is stopped and delete stale
						<code class="font-mono">-wal</code>/<code class="font-mono">-shm</code> files first.
					</p>
					<details class="mt-2.5">
						<summary
							class="cursor-pointer select-none font-medium text-fg-primary hover:underline"
						>
							Offline restore commands (Docker Compose)
						</summary>
						<div class="mt-2 rounded-lg border border-border bg-canvas/60 p-3">
							<div class="flex items-center justify-between gap-2">
								<span class="text-[11px] font-medium text-fg-secondary">
									Stop Miru, clear WAL/SHM sidecars, gunzip over miru.db, restart
								</span>
								<Button
									variant="ghost"
									size="sm"
									onclick={() => copyText('docker-restore', DOCKER_RESTORE_SNIPPET)}
									aria-label="Copy offline restore commands"
								>
									{#if copiedKey === 'docker-restore'}
										<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
										<span>Copied</span>
									{:else}
										<Copy class="h-3.5 w-3.5" aria-hidden="true" />
										<span>Copy</span>
									{/if}
								</Button>
							</div>
							<pre
								class="mt-2 overflow-x-auto rounded-md bg-surface-elevated/70 p-2.5 font-mono text-[11px] leading-relaxed text-fg-primary"
							><code>{DOCKER_RESTORE_SNIPPET}</code></pre>
						</div>
					</details>
				</div>
			</div>
		</div>

		<!-- Backups inventory -->
		{#if backups.length === 0}
			<EmptyState
				icon={Database}
				title="No database backups yet"
				description="Create your first hot SQLite snapshot. Miru verifies every backup with PRAGMA quick_check and computes SHA-256 checksums before saving."
				action={{ label: 'Create Backup', onclick: openCreateModal, disabled: isBusy }}
			/>
		{:else}
			<!-- Desktop table -->
			<div class="hidden overflow-x-auto rounded-xl border border-border bg-surface md:block">
				<table class="w-full border-collapse text-left text-xs">
					<thead>
						<tr class="border-b border-border text-[11px] font-medium uppercase tracking-wider text-fg-tertiary">
							<th class="px-4 py-3">Backup</th>
							<th class="px-4 py-3">Size</th>
							<th class="px-4 py-3">Version</th>
							<th class="px-4 py-3">Integrity</th>
							<th class="px-4 py-3">SHA-256</th>
							<th class="px-4 py-3 text-right">Actions</th>
						</tr>
					</thead>
					<tbody class="divide-y divide-border">
						{#each backups as backup (backup.id)}
							<tr class="transition-colors hover:bg-surface-elevated/40">
								<td class="px-4 py-3 align-top">
									<div class="flex flex-wrap items-center gap-2">
										<span class="font-medium text-fg-primary">
											<Timestamp at={backup.createdAtMs} />
										</span>
										<Tag tone={backup.trigger === 'scheduled' ? 'primary' : 'neutral'}>
											{backup.trigger === 'scheduled' ? 'Scheduled' : 'Manual'}
										</Tag>
										<Tag tone={locationTone(backup.location)}>
											{locationLabel(backup.location)}
										</Tag>
										{#if backup.encrypted}
											<Tag tone="primary">
												<Lock class="mr-0.5 inline h-3 w-3" aria-hidden="true" />
												Encrypted
											</Tag>
										{/if}
									</div>
									<div class="mt-0.5 font-mono text-[11px] text-fg-tertiary">
										{backup.filename}
									</div>
									{#if backup.note}
										<div class="mt-1 text-xs text-fg-secondary">{backup.note}</div>
									{/if}
									{#if backup.s3Error}
										<div class="mt-1 text-[11px] text-warning">
											S3 upload failed: {backup.s3Error}
										</div>
									{/if}
								</td>
								<td class="px-4 py-3 align-top font-mono tabular-nums text-fg-primary">
									<div>{formatBytes(backup.compressedSizeBytes)}</div>
									{#if backup.uncompressedSizeBytes != null}
										<div class="mt-0.5 text-[11px] text-fg-tertiary">
											{formatBytes(backup.uncompressedSizeBytes)} raw
										</div>
									{/if}
								</td>
								<td class="px-4 py-3 align-top font-mono text-[11px] text-fg-secondary">
									<div>{backup.schemaVersion ? `Schema v${backup.schemaVersion}` : '—'}</div>
									{#if backup.appVersion}
										<div class="mt-0.5 text-fg-tertiary">Miru {backup.appVersion}</div>
									{/if}
								</td>
								<td class="px-4 py-3 align-top">
									<StatusBadge tone={backup.verified ? 'success' : 'warning'}>
										{backup.verified ? 'Verified' : 'Unverified'}
									</StatusBadge>
									{#if backup.verifiedAtMs}
										<div class="mt-1 text-[11px] text-fg-tertiary">
											<Timestamp at={backup.verifiedAtMs} />
										</div>
									{/if}
								</td>
								<td class="px-4 py-3 align-top">
									{#if backup.sha256}
										<div class="flex items-center gap-1.5">
											<code class="font-mono text-[11px] text-fg-secondary" title={backup.sha256}>
												{shortSha(backup.sha256)}
											</code>
											<button
												type="button"
												class="rounded p-1 text-fg-tertiary transition-colors hover:bg-surface-elevated hover:text-fg-primary"
												onclick={() => copyText(`sha-${backup.id}`, backup.sha256!)}
												aria-label={`Copy SHA-256 for ${backup.filename}`}
											>
												{#if copiedKey === `sha-${backup.id}`}
													<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
												{:else}
													<Copy class="h-3.5 w-3.5" aria-hidden="true" />
												{/if}
											</button>
										</div>
									{:else}
										<span class="text-fg-tertiary">—</span>
									{/if}
								</td>
								<td class="px-4 py-3 align-top">
									<div class="flex items-center justify-end gap-1.5">
										<a
											href={downloadHref(backup)}
											download={backup.filename}
											class={buttonVariants({ variant: 'secondary', size: 'sm' })}
											aria-label={`Download ${backup.filename}`}
										>
											<Download class="h-3.5 w-3.5" aria-hidden="true" />
											<span>Download</span>
										</a>
										{#if overview.s3Enabled && backup.location === 'local'}
											<Button
												variant="secondary"
												size="sm"
												onclick={() => handleUploadBackupToS3(backup)}
												disabled={uploadingS3Ids[backup.id] === true || isBusy}
												aria-label={`Upload ${backup.filename} to S3`}
											>
												{#if uploadingS3Ids[backup.id]}
													<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
													<span>Uploading…</span>
												{:else}
													<CloudUpload class="h-3.5 w-3.5" aria-hidden="true" />
													<span>Upload to S3</span>
												{/if}
											</Button>
										{/if}
										{#if backup.location !== 's3'}
											<Button
												variant="secondary"
												size="sm"
												onclick={() => handleVerifyBackup(backup)}
												disabled={verifyingIds[backup.id] === true}
												aria-label={`Verify ${backup.filename}`}
											>
												{#if verifyingIds[backup.id]}
													<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
													<span>Verifying…</span>
												{:else}
													<ShieldCheck class="h-3.5 w-3.5" aria-hidden="true" />
													<span>Verify</span>
												{/if}
											</Button>
										{/if}
										{#if backup.location === 'both'}
											<Button
												variant="ghost"
												size="sm"
												onclick={() => openDeleteScopeModal(backup)}
												aria-label={`Delete ${backup.filename}`}
											>
												<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
											</Button>
										{:else}
											<ConfirmDestructiveButton
												id={`delete-backup-${backup.id}`}
												title="Delete backup?"
												description={`Permanently delete ${backup.filename} from ${backup.location === 's3' ? 'S3' : 'disk'}. This cannot be undone.`}
												confirmLabel="Delete backup"
												busyLabel="Deleting…"
												triggerLabel={`Delete ${backup.filename}`}
												onconfirm={() =>
													handleDeleteBackup(backup, backup.location === 's3' ? 's3' : 'local')}
											>
												<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
											</ConfirmDestructiveButton>
										{/if}
									</div>
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			</div>

			<!-- Mobile cards -->
			<div class="flex flex-col gap-3 md:hidden">
				{#each backups as backup (backup.id)}
					<div class="rounded-xl border border-border bg-surface p-4">
						<div class="flex flex-wrap items-start justify-between gap-2">
							<div class="min-w-0">
								<div class="flex flex-wrap items-center gap-2">
									<span class="text-sm font-medium text-fg-primary">
										<Timestamp at={backup.createdAtMs} />
									</span>
									<Tag tone={backup.trigger === 'scheduled' ? 'primary' : 'neutral'}>
										{backup.trigger === 'scheduled' ? 'Scheduled' : 'Manual'}
									</Tag>
									<Tag tone={locationTone(backup.location)}>
										{locationLabel(backup.location)}
									</Tag>
									{#if backup.encrypted}
										<Tag tone="primary">Encrypted</Tag>
									{/if}
								</div>
								<div class="mt-0.5 break-all font-mono text-[11px] text-fg-tertiary">
									{backup.filename}
								</div>
								{#if backup.s3Error}
									<div class="mt-1 text-[11px] text-warning">
										S3 upload failed: {backup.s3Error}
									</div>
								{/if}
							</div>
							<StatusBadge tone={backup.verified ? 'success' : 'warning'}>
								{backup.verified ? 'Verified' : 'Unverified'}
							</StatusBadge>
						</div>

						{#if backup.note}
							<p class="mt-2 text-xs text-fg-secondary">{backup.note}</p>
						{/if}

						<div class="mt-3 grid grid-cols-2 gap-2 text-xs">
							<div>
								<span class="text-[11px] text-fg-tertiary">Size</span>
								<div class="font-mono text-fg-primary tabular-nums">
									{formatBytes(backup.compressedSizeBytes)}
									{#if backup.uncompressedSizeBytes != null}
										<span class="text-fg-tertiary">
											({formatBytes(backup.uncompressedSizeBytes)} raw)
										</span>
									{/if}
								</div>
							</div>
							<div>
								<span class="text-[11px] text-fg-tertiary">Version</span>
								<div class="font-mono text-fg-secondary">
									{backup.schemaVersion ? `Schema v${backup.schemaVersion}` : '—'}
									{#if backup.appVersion}
										· {backup.appVersion}
									{/if}
								</div>
							</div>
						</div>

						{#if backup.sha256}
							<div class="mt-2.5 flex items-center justify-between gap-2 rounded-lg bg-canvas/60 px-2.5 py-1.5">
								<code class="truncate font-mono text-[11px] text-fg-secondary">
									SHA-256: {shortSha(backup.sha256)}
								</code>
								<Button
									variant="ghost"
									size="sm"
									onclick={() => copyText(`sha-m-${backup.id}`, backup.sha256!)}
									aria-label={`Copy SHA-256 for ${backup.filename}`}
								>
									{#if copiedKey === `sha-m-${backup.id}`}
										<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
									{:else}
										<Copy class="h-3.5 w-3.5" aria-hidden="true" />
									{/if}
								</Button>
							</div>
						{/if}

						<div class="mt-3 flex flex-wrap items-center gap-2 border-t border-border pt-3">
							<a
								href={downloadHref(backup)}
								download={backup.filename}
								class={buttonVariants({ variant: 'secondary', size: 'sm', class: 'flex-1' })}
							>
								<Download class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Download</span>
							</a>
							{#if overview.s3Enabled && backup.location === 'local'}
								<Button
									variant="secondary"
									size="sm"
									class="flex-1"
									onclick={() => handleUploadBackupToS3(backup)}
									disabled={uploadingS3Ids[backup.id] === true || isBusy}
								>
									{#if uploadingS3Ids[backup.id]}
										<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
										<span>Uploading…</span>
									{:else}
										<CloudUpload class="h-3.5 w-3.5" aria-hidden="true" />
										<span>Upload to S3</span>
									{/if}
								</Button>
							{/if}
							{#if backup.location !== 's3'}
								<Button
									variant="secondary"
									size="sm"
									class="flex-1"
									onclick={() => handleVerifyBackup(backup)}
									disabled={verifyingIds[backup.id] === true}
								>
									{#if verifyingIds[backup.id]}
										<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
										<span>Verifying…</span>
									{:else}
										<ShieldCheck class="h-3.5 w-3.5" aria-hidden="true" />
										<span>Verify</span>
									{/if}
								</Button>
							{/if}
							{#if backup.location === 'both'}
								<Button
									variant="ghost"
									size="sm"
									onclick={() => openDeleteScopeModal(backup)}
									aria-label={`Delete ${backup.filename}`}
								>
									<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
								</Button>
							{:else}
								<ConfirmDestructiveButton
									id={`delete-backup-mobile-${backup.id}`}
									title="Delete backup?"
									description={`Permanently delete ${backup.filename} from ${backup.location === 's3' ? 'S3' : 'disk'}. This cannot be undone.`}
									confirmLabel="Delete backup"
									busyLabel="Deleting…"
									triggerLabel={`Delete ${backup.filename}`}
									onconfirm={() =>
										handleDeleteBackup(backup, backup.location === 's3' ? 's3' : 'local')}
								>
									<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
								</ConfirmDestructiveButton>
							{/if}
						</div>
					</div>
				{/each}
			</div>
		{/if}
	{/if}
</section>

<!-- Create Backup Modal -->
<Modal
	bind:open={createModalOpen}
	onOpenChange={(next) => {
		if (!creating) {
			createModalOpen = next;
			if (!next) createError = null;
		}
	}}
	title="Create Database Backup"
	description="Takes a consistent SQLite snapshot via VACUUM INTO, runs PRAGMA quick_check, and saves a compressed .db.gz archive."
	size="sm"
	busy={creating}
	onsubmit={handleCreateBackup}
	autoFocusSelector="#backup-note-input"
>
	{#snippet banner()}
		{#if createError}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg border border-danger/40 bg-danger/10 px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{createError}</span>
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-3">
		<label class="flex flex-col gap-1.5 text-xs">
			<span class="font-medium text-fg-primary">Optional note</span>
			<input
				id="backup-note-input"
				type="text"
				bind:value={createNoteInput}
				maxlength={MAX_NOTE_LENGTH}
				placeholder="e.g. Pre-upgrade snapshot"
				disabled={creating}
				class="h-9 rounded-lg border border-border-strong bg-canvas px-3 text-sm text-fg-primary placeholder:text-fg-tertiary focus:border-accent focus:outline-none"
			/>
			<span class="text-[11px] text-fg-tertiary">
				{createNoteInput.trim().length}/{MAX_NOTE_LENGTH} characters · stored in the archive’s
				<code class="font-mono">.meta.json</code> sidecar.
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
				onclick={() => (createModalOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={creating}>
				{#if creating}
					<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
					<span>Creating backup…</span>
				{:else}
					<Database class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Create Backup</span>
				{/if}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Automatic Backup Schedule & Retention Policy Sheet -->
<Sheet
	bind:open={policySheetOpen}
	onOpenChange={(next) => {
		if (!policySaving) {
			policySheetOpen = next;
			if (!next) policyError = null;
		}
	}}
	title="Automatic Backup Policy"
	description="Configure UTC schedule and automatic retention pruning for scheduled SQLite backups."
>
	{#if schedule && retention}
		<form class="flex flex-col gap-4" onsubmit={handleSavePolicy}>
			{#if policyError}
				<div
					role="alert"
					class="flex items-start gap-2 rounded-lg border border-danger/40 bg-danger/10 px-3 py-2 text-xs text-danger"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span>{policyError}</span>
				</div>
			{/if}

			<div class="flex flex-col gap-2">
				<span class="text-xs font-medium text-fg-primary">Schedule presets (UTC)</span>
				<div class="flex flex-wrap gap-1.5">
					{#each SCHEDULE_PRESETS as preset (preset.id)}
						<button
							type="button"
							onclick={() => (policyCronInput = preset.cron)}
							class={cn(
								'cursor-pointer rounded-lg border px-2.5 py-1.5 text-xs transition-colors',
								policyCronInput.trim() === preset.cron
									? 'border-accent bg-accent/15 font-medium text-fg-primary'
									: 'border-border bg-canvas text-fg-secondary hover:border-border-strong hover:text-fg-primary'
							)}
						>
							{preset.label}
						</button>
					{/each}
				</div>
			</div>

			<div class="flex flex-col gap-1.5">
				<div class="flex items-center justify-between gap-2">
					<label for="backup-cron-input" class="text-xs font-medium text-fg-primary">
						Cron expression (5-field UTC)
					</label>
					{#if policyCronInput.trim() !== schedule.defaultCronExpression}
						<button
							type="button"
							class="inline-flex cursor-pointer items-center gap-1 text-[11px] text-fg-secondary hover:text-fg-primary"
							onclick={() => (policyCronInput = schedule.defaultCronExpression)}
						>
							<RotateCcw class="h-3 w-3" aria-hidden="true" />
							<span>Default ({schedule.defaultCronExpression})</span>
						</button>
					{/if}
				</div>
				<input
					id="backup-cron-input"
					type="text"
					bind:value={policyCronInput}
					disabled={policySaving}
					placeholder="0 3 * * *"
					class="h-9 rounded-lg border border-border-strong bg-canvas px-3 font-mono text-sm text-fg-primary focus:border-accent focus:outline-none"
				/>
			</div>

			<div class="flex items-center justify-between gap-3 rounded-lg border border-border bg-canvas/50 px-3 py-2.5">
				<div class="min-w-0">
					<div class="text-xs font-medium text-fg-primary">Run on startup</div>
					<div class="text-[11px] text-fg-tertiary">
						Also trigger a scheduled backup shortly after Miru starts.
					</div>
				</div>
				<Switch.Root
					checked={policyRunOnStartup}
					disabled={policySaving}
					onCheckedChange={(v) => (policyRunOnStartup = v)}
					aria-label="Run backup on startup"
					class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-elevated transition-colors data-[state=checked]:border-accent data-[state=checked]:bg-accent disabled:cursor-not-allowed disabled:opacity-50"
				>
					<Switch.Thumb
						class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-fg-primary shadow-sm transition-transform data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-canvas"
					/>
				</Switch.Root>
			</div>

			<div class="grid gap-3 sm:grid-cols-2">
				<div class="flex flex-col gap-1.5">
					<div class="flex items-center justify-between gap-1">
						<label for="backup-retention-count" class="text-xs font-medium text-fg-primary">
							Keep last N scheduled
						</label>
						<button
							type="button"
							class="cursor-pointer text-[11px] text-fg-tertiary hover:text-fg-primary"
							onclick={() => {
								policyRetentionCountInput = String(retention.defaultRetentionCount);
								policyCountResetPending = true;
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
						bind:value={policyRetentionCountInput}
						oninput={() => (policyCountResetPending = false)}
						disabled={policySaving}
						class="h-9 rounded-lg border border-border-strong bg-canvas px-3 font-mono text-sm text-fg-primary focus:border-accent focus:outline-none"
					/>
					<span class="text-[11px] text-fg-tertiary">0 = no count cap</span>
				</div>

				<div class="flex flex-col gap-1.5">
					<div class="flex items-center justify-between gap-1">
						<label for="backup-retention-days" class="text-xs font-medium text-fg-primary">
							Delete after N days
						</label>
						<button
							type="button"
							class="cursor-pointer text-[11px] text-fg-tertiary hover:text-fg-primary"
							onclick={() => {
								policyRetentionDaysInput = String(retention.defaultRetentionDays);
								policyDaysResetPending = true;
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
						bind:value={policyRetentionDaysInput}
						oninput={() => (policyDaysResetPending = false)}
						disabled={policySaving}
						class="h-9 rounded-lg border border-border-strong bg-canvas px-3 font-mono text-sm text-fg-primary focus:border-accent focus:outline-none"
					/>
					<span class="text-[11px] text-fg-tertiary">0 = no age cap</span>
				</div>
			</div>

			<p class="text-[11px] leading-relaxed text-fg-tertiary">
				Pruning runs only after a verified scheduled backup succeeds, always keeps at least the
				newest scheduled backup, and never deletes manual backups.
			</p>

			<div class="flex items-center justify-end gap-2 border-t border-border pt-3">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={policySaving}
					onclick={() => (policySheetOpen = false)}
				>
					Cancel
				</Button>
				<Button type="submit" variant="primary" size="sm" disabled={policySaving}>
					{#if policySaving}
						<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
						<span>Saving…</span>
					{:else}
						<span>Save Policy</span>
					{/if}
				</Button>
			</div>
		</form>
	{/if}
</Sheet>

<!-- Scheduled Backup Run History Sheet -->
<Sheet
	bind:open={historySheetOpen}
	onOpenChange={(next) => (historySheetOpen = next)}
	title="Automatic Backup Run History"
	description="Recent scheduled and manual executions recorded for database_backup."
>
	<div class="flex flex-col gap-3">
		<div class="flex items-center justify-between gap-2 text-xs">
			<span class="text-fg-secondary">Managed via Scheduled Tasks</span>
			<a href="/admin#tasks" class="font-medium text-accent hover:underline">
				Open Admin → Tasks
			</a>
		</div>

		{#if historyError}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg border border-danger/40 bg-danger/10 px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{historyError}</span>
			</div>
		{:else if historyLoading}
			<div class="flex flex-col gap-2">
				{#each [1, 2, 3] as row (row)}
					<Skeleton class="h-14 w-full rounded-lg" />
				{/each}
			</div>
		{:else if historyRuns.length === 0}
			<EmptyState
				compact
				title="No automatic backup runs yet"
				description="Runs will appear here after the next scheduled backup executes."
			/>
		{:else}
			<div class="flex flex-col gap-2">
				{#each historyRuns as run (run.id)}
					<div class="rounded-lg border border-border bg-canvas/50 p-3 text-xs">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex items-center gap-2">
								<StatusBadge tone={scheduleStatusTone(run.status)}>
									{run.status.toLowerCase()}
								</StatusBadge>
								<Tag tone="neutral">{run.triggerType.toLowerCase()}</Tag>
							</div>
							<span class="font-mono text-[11px] text-fg-tertiary">
								{formatDurationMs(run.durationMs)}
							</span>
						</div>
						<div class="mt-1.5 text-[11px] text-fg-tertiary">
							<Timestamp at={run.startedAtMs} />
						</div>
						{#if run.summary}
							<p class="mt-1 text-fg-primary">{run.summary}</p>
						{/if}
						{#if run.errorDetail}
							<p class="mt-1 text-danger">{run.errorDetail}</p>
						{/if}
					</div>
				{/each}
			</div>
		{/if}
	</div>
</Sheet>

<!-- Off-Site S3 Target Configuration Sheet -->
<BackupS3ConfigSheet
	bind:open={s3SheetOpen}
	config={s3Config}
	onOpenChange={(next) => (s3SheetOpen = next)}
	onSaved={async (saved) => {
		s3ConfigQuery.setData(() => saved);
		s3QuickTestResult = null;
		notice = saved.enabled
			? `Saved off-site S3 target s3://${saved.bucket}/${saved.prefix}.`
			: 'Saved off-site S3 target (currently disabled).';
		await invalidateMiruQueries(queryKeys.adminBackups());
	}}
	onDeleted={async () => {
		s3QuickTestResult = null;
		notice = 'Removed off-site S3 backup target.';
		await Promise.all([
			invalidateMiruQueries(queryKeys.adminBackupsS3()),
			invalidateMiruQueries(queryKeys.adminBackups())
		]);
	}}
/>

<!-- Location-aware Delete Modal for mirrored (Local + S3) backups -->
<Modal
	open={deleteScopeTarget !== null}
	onOpenChange={(next) => {
		if (!next && !deleteScopeBusy) {
			deleteScopeTarget = null;
			deleteScopeError = null;
		}
	}}
	title="Delete Mirrored Backup"
	description={deleteScopeTarget
		? `Choose where to delete ${deleteScopeTarget.filename}. This action cannot be undone.`
		: ''}
	size="sm"
	busy={deleteScopeBusy}
	onsubmit={handleConfirmScopedDelete}
>
	{#snippet banner()}
		{#if deleteScopeError}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg border border-danger/40 bg-danger/10 px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{deleteScopeError}</span>
			</div>
		{/if}
	{/snippet}

	<fieldset class="flex flex-col gap-2 text-xs">
		<legend class="sr-only">Deletion scope</legend>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5',
				deleteScopeChoice === 'all' ? 'border-danger bg-danger/10' : 'border-border bg-canvas'
			)}
		>
			<input type="radio" name="delete-scope" value="all" bind:group={deleteScopeChoice} class="mt-0.5" />
			<span>
				<span class="block font-medium text-fg-primary">Delete from both Local and S3</span>
				<span class="text-[11px] text-fg-tertiary">Removes local disk copy and off-site S3 archive.</span>
			</span>
		</label>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5',
				deleteScopeChoice === 'local' ? 'border-accent bg-accent/10' : 'border-border bg-canvas'
			)}
		>
			<input type="radio" name="delete-scope" value="local" bind:group={deleteScopeChoice} class="mt-0.5" />
			<span>
				<span class="block font-medium text-fg-primary">Delete Local copy only</span>
				<span class="text-[11px] text-fg-tertiary">Frees local disk space while preserving the S3 archive.</span>
			</span>
		</label>
		<label
			class={cn(
				'flex cursor-pointer items-start gap-2.5 rounded-lg border p-2.5',
				deleteScopeChoice === 's3' ? 'border-accent bg-accent/10' : 'border-border bg-canvas'
			)}
		>
			<input type="radio" name="delete-scope" value="s3" bind:group={deleteScopeChoice} class="mt-0.5" />
			<span>
				<span class="block font-medium text-fg-primary">Delete S3 copy only</span>
				<span class="text-[11px] text-fg-tertiary">Removes remote object while preserving the local disk archive.</span>
			</span>
		</label>
	</fieldset>

	{#snippet footer()}
		<div class="flex items-center justify-end gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={deleteScopeBusy}
				onclick={() => (deleteScopeTarget = null)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="destructive" size="sm" disabled={deleteScopeBusy}>
				{#if deleteScopeBusy}
					<Loader2 class="h-3.5 w-3.5 animate-spin" aria-hidden="true" />
					<span>Deleting…</span>
				{:else}
					<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Delete</span>
				{/if}
			</Button>
		</div>
	{/snippet}
</Modal>
