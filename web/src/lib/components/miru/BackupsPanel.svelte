<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Copy from '@lucide/svelte/icons/copy';
	import Database from '@lucide/svelte/icons/database';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Info from '@lucide/svelte/icons/info';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		BackupOverviewResponse,
		BackupRecordDto,
		BackupS3ConfigResponse,
		BackupS3TestResponse,
		BackupVerificationResponse
	} from '$api/types';
	import BackupAutomationCards from '$components/miru/BackupAutomationCards.svelte';
	import BackupCreateModal from '$components/miru/BackupCreateModal.svelte';
	import BackupDeleteScopeModal from '$components/miru/BackupDeleteScopeModal.svelte';
	import BackupInventoryList from '$components/miru/BackupInventoryList.svelte';
	import BackupPolicySheet from '$components/miru/BackupPolicySheet.svelte';
	import BackupRunHistorySheet from '$components/miru/BackupRunHistorySheet.svelte';
	import BackupS3ConfigSheet from '$components/miru/BackupS3ConfigSheet.svelte';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { formatBytes } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';

	const badgePulses = createBadgePulseTracker();
	const DISK_HEADROOM_BYTES = 32 * 1024 * 1024;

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

	let actionError = $state<string | null>(null);
	let notice = $state<string | null>(null);
	let createModalOpen = $state(false);
	let creating = $state(false);
	let verifyingIds = $state<Record<string, boolean>>({});
	let lastVerification = $state<BackupVerificationResponse | null>(null);
	let copiedKey = $state<string | null>(null);
	let copiedTimer: ReturnType<typeof setTimeout> | null = null;

	let togglingAuto = $state(false);
	let policySheetOpen = $state(false);
	let historySheetOpen = $state(false);

	let s3SheetOpen = $state(false);
	let s3TestingQuick = $state(false);
	let s3QuickTestResult = $state<BackupS3TestResponse | null>(null);
	let uploadingS3Ids = $state<Record<string, boolean>>({});
	let deleteScopeTarget = $state<BackupRecordDto | null>(null);
	let pgDumpPreEl = $state<HTMLPreElement | null>(null);
	let pgDumpScrollable = $state(false);
	let cnpgPreEl = $state<HTMLPreElement | null>(null);
	let cnpgScrollable = $state(false);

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

	onDestroy(() => {
		if (copiedTimer) {
			clearTimeout(copiedTimer);
			copiedTimer = null;
		}
	});

	const overview = $derived(backupsQuery.data);
	const s3Config = $derived(s3ConfigQuery.data ?? null);
	const loading = $derived(backupsQuery.loading);
	const refreshing = $derived(backupsQuery.refreshing);
	const error = $derived(actionError ?? backupsQuery.error);
	const backups = $derived(overview?.backups ?? []);
	const latestBackup = $derived(backups[0] ?? null);
	const schedule = $derived(overview?.schedule ?? null);
	const retention = $derived(overview?.retention ?? null);
	const isBusy = $derived(
		creating || overview?.backupInProgress === true || schedule?.isRunning === true
	);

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

	async function handleBackupCreated(created: BackupRecordDto) {
		actionError = null;
		notice = `Created and verified backup ${created.filename} (${formatBytes(created.compressedSizeBytes)}).`;
		badgePulses.trigger(`backup:${created.id}`);
		await invalidateMiruQueries(queryKeys.adminBackups());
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
				badgePulses.trigger(`backup:${backup.id}`);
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
				err instanceof MiruApiError ? err.detail : `Failed to verify ${backup.filename}.`;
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
				? err.detail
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
			actionError = err instanceof MiruApiError ? err.detail : 'S3 connection test failed.';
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
					? err.detail
					: `Failed to upload ${backup.filename} to S3.`;
		} finally {
			const next = { ...uploadingS3Ids };
			delete next[backup.id];
			uploadingS3Ids = next;
		}
	}

	async function handleToggleAutomatic(nextEnabled: boolean) {
		if (!schedule || togglingAuto) return;
		togglingAuto = true;
		actionError = null;
		try {
			const updated = await api
				.PATCH('/api/v1/admin/backups/policy', {
					body: { enabled: nextEnabled }
				})
				.then(unwrap);
			backupsQuery.setData(() => updated);
			if (nextEnabled) {
				badgePulses.trigger('backup-schedule');
			}
			notice = `Automatic database backups ${nextEnabled ? 'enabled' : 'disabled'}.`;
			void invalidateMiruQueries(queryKeys.adminJobs());
		} catch (err) {
			actionError =
				err instanceof MiruApiError
					? err.detail
					: 'Failed to update automatic backup schedule.';
		} finally {
			togglingAuto = false;
		}
	}
</script>

<div class="flex min-w-0 flex-col gap-5">
	<!-- Primary Database Backups Panel -->
	<section
		class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
		aria-labelledby="backups-heading"
	>
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0">
				<div class="flex flex-wrap items-center gap-2">
					<Database aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-secondary" />
					<h2 id="backups-heading" class="font-heading text-sm font-semibold text-fg-primary">
						Database Backups
					</h2>
					{#if overview?.supported}
						<Tag tone="neutral" mono>
							{backups.length} {backups.length === 1 ? 'archive' : 'archives'}
						</Tag>
					{/if}
				</div>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Take consistent, verified hot snapshots of Miru’s SQLite database and download archives
					for off-site disaster recovery.
				</p>
			</div>
			<div class="flex shrink-0 flex-wrap items-center gap-2">
				<Button
					variant="outline"
					size="sm"
					onclick={() => {
						actionError = null;
						void backupsQuery.refetch();
					}}
					disabled={loading || refreshing}
					aria-label="Refresh backups"
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', refreshing && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					<span>Refresh</span>
				</Button>
				{#if overview?.supported}
					<Button variant="primary" size="sm" onclick={() => (createModalOpen = true)} disabled={isBusy}>
						{#if isBusy}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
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
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				class="flex items-start gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
				<span class="min-w-0 break-words">{error}</span>
			</div>
		{/if}

		{#if notice}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="status"
				class="flex items-start gap-2.5 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
			>
				<CheckCircle2 class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
				<span class="min-w-0 break-words">{notice}</span>
			</div>
		{/if}

		{#if overview?.s3DegradedReason}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				class="flex flex-col gap-2.5 border-b border-border bg-warning-soft px-4 py-3 text-xs text-warning sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2.5">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0" aria-hidden="true" />
					<div class="min-w-0">
						<div class="font-heading font-semibold">S3 backup inventory temporarily unreachable</div>
						<p class="mt-0.5 break-words">
							Showing local backups only: {overview.s3DegradedReason}
						</p>
					</div>
				</div>
				<Button
					variant="outline"
					size="sm"
					class="self-start shrink-0 sm:self-center"
					onclick={() => backupsQuery.refetch()}
					disabled={refreshing}
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', refreshing && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					<span>Retry</span>
				</Button>
			</div>
		{/if}

		{#if loading && !overview}
			<div role="status" aria-busy="true">
				<span class="sr-only">Loading database backups…</span>
				<div class="grid grid-cols-2 divide-x divide-y divide-border border-b border-border sm:divide-y-0 lg:grid-cols-4">
					{#each [1, 2, 3, 4] as item (item)}
						<div class="p-4">
							<Skeleton class="h-3.5 w-24" />
							<Skeleton class="mt-2 h-6 w-20" />
						</div>
					{/each}
				</div>
				<div class="space-y-3 p-4">
					<Skeleton class="h-10 w-full" />
					<Skeleton class="h-10 w-full" />
				</div>
			</div>
		{:else if overview && !overview.supported}
			<div class="p-4 sm:p-5">
				<div class="flex items-start gap-3">
					<div
						class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary sm:h-9 sm:w-9"
					>
						<Info class="h-4 w-4 sm:h-4.5 sm:w-4.5" aria-hidden="true" />
					</div>
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-2">
							<h3 class="font-heading text-sm font-semibold text-fg-primary">
								Built-in Backups Unavailable ({overview.dialect.toUpperCase()})
							</h3>
							<Tag tone="neutral">{overview.dialect}</Tag>
						</div>
						<p class="mt-1.5 text-xs leading-relaxed text-fg-secondary text-pretty">
							{overview.unsupportedReason ??
								'Built-in hot backups are only supported for file-backed SQLite databases.'}
						</p>
					</div>
				</div>

				{#if overview.dialect === 'postgres'}
					<div class="mt-4 grid grid-cols-1 gap-3 lg:grid-cols-2">
						<div class="min-w-0 max-w-full rounded-lg bg-elevated/60 p-3.5">
							<div class="flex items-start justify-between gap-2 sm:items-center">
								<span class="min-w-0 font-heading text-xs font-semibold text-fg-primary">
									Logical backup with pg_dump
								</span>
								<Button
									variant="ghost"
									size="sm"
									class="shrink-0"
									onclick={() => copyText('pg-dump', PG_DUMP_SNIPPET)}
									aria-label="Copy pg_dump command"
								>
									<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
										<span class="miru-icon-swap-layer" data-active={copiedKey === 'pg-dump' ? 'true' : 'false'}>
											<Check class="h-3.5 w-3.5 text-success" />
										</span>
										<span class="miru-icon-swap-layer" data-active={copiedKey !== 'pg-dump' ? 'true' : 'false'}>
											<Copy class="h-3.5 w-3.5" />
										</span>
									</span>
									<span>{copiedKey === 'pg-dump' ? 'Copied' : 'Copy'}</span>
								</Button>
							</div>
							<div class="relative mt-2 max-w-full">
								<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
								<pre
									bind:this={pgDumpPreEl}
									tabindex="0"
									class={cn(
										'miru-overlay-scroll max-w-full overflow-x-auto rounded-md bg-canvas p-2.5 font-mono text-xs leading-relaxed text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										pgDumpScrollable && 'pb-4'
									)}
								><code>{PG_DUMP_SNIPPET}</code></pre>
								<OverlayScrollbar
									target={pgDumpPreEl}
									orientation="horizontal"
									alwaysVisible
									onScrollableChange={(next) => (pgDumpScrollable = next)}
								/>
							</div>
						</div>

						<div class="min-w-0 max-w-full rounded-lg bg-elevated/60 p-3.5">
							<div class="flex items-start justify-between gap-2 sm:items-center">
								<span class="min-w-0 font-heading text-xs font-semibold text-fg-primary">
									Kubernetes (CloudNativePG ScheduledBackup)
								</span>
								<Button
									variant="ghost"
									size="sm"
									class="shrink-0"
									onclick={() => copyText('cnpg', CNPG_SNIPPET)}
									aria-label="Copy CloudNativePG manifest"
								>
									<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
										<span class="miru-icon-swap-layer" data-active={copiedKey === 'cnpg' ? 'true' : 'false'}>
											<Check class="h-3.5 w-3.5 text-success" />
										</span>
										<span class="miru-icon-swap-layer" data-active={copiedKey !== 'cnpg' ? 'true' : 'false'}>
											<Copy class="h-3.5 w-3.5" />
										</span>
									</span>
									<span>{copiedKey === 'cnpg' ? 'Copied' : 'Copy'}</span>
								</Button>
							</div>
							<div class="relative mt-2 max-w-full">
								<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
								<pre
									bind:this={cnpgPreEl}
									tabindex="0"
									class={cn(
										'miru-overlay-scroll max-w-full overflow-x-auto rounded-md bg-canvas p-2.5 font-mono text-xs leading-relaxed text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										cnpgScrollable && 'pb-4'
									)}
								><code>{CNPG_SNIPPET}</code></pre>
								<OverlayScrollbar
									target={cnpgPreEl}
									orientation="horizontal"
									alwaysVisible
									onScrollableChange={(next) => (cnpgScrollable = next)}
								/>
							</div>
						</div>
					</div>
				{/if}
			</div>
		{:else if overview}
			<!-- Storage & health telemetry strip -->
			<dl class="grid grid-cols-2 gap-px border-b border-border bg-border lg:grid-cols-4">
				<div class="min-w-0 bg-surface px-3.5 py-3 sm:px-4 sm:py-3.5">
					<dt class="flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-muted">
						<Database class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span>Database Size</span>
					</dt>
					<dd class="mt-1 font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
						{overview.databaseSizeBytes != null ? formatBytes(overview.databaseSizeBytes) : '—'}
					</dd>
					<p class="mt-0.5 text-xs text-fg-muted">SQLite WAL + main</p>
				</div>

				<div class="min-w-0 bg-surface px-3.5 py-3 sm:px-4 sm:py-3.5">
					<dt class="flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-muted">
						<HardDrive class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span>Stored Backups</span>
					</dt>
					<dd class="mt-1 flex flex-wrap items-baseline gap-x-1.5 font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
						<span>{backups.length}</span>
						<span class="text-xs font-medium text-fg-secondary">
							({formatBytes(overview.totalBackupBytes)})
						</span>
					</dd>
					<p class="mt-0.5 truncate font-mono text-xs text-fg-muted" title={overview.backupDir ?? ''}>
						{overview.backupDir ?? '—'}
					</p>
				</div>

				<div class={cn('min-w-0 bg-surface px-3.5 py-3 sm:px-4 sm:py-3.5', lowDiskSpace && 'bg-warning-soft/70')}>
					<dt class="flex flex-wrap items-center justify-between gap-1 font-heading text-xs font-semibold text-fg-muted">
						<span>Free Disk Space</span>
						{#if lowDiskSpace}
							<StatusBadge tone="warning">Low space</StatusBadge>
						{/if}
					</dt>
					<dd class="mt-1 font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
						{overview.usableSpaceBytes != null ? formatBytes(overview.usableSpaceBytes) : '—'}
					</dd>
					<p class={cn('mt-0.5 text-xs', lowDiskSpace ? 'text-warning' : 'text-fg-muted')}>
						{lowDiskSpace
							? 'Below 1.5× DB + 32 MB headroom'
							: 'On backup volume'}
					</p>
				</div>

				<div class="min-w-0 bg-surface px-3.5 py-3 sm:px-4 sm:py-3.5">
					<dt class="flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-muted">
						<ShieldCheck class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span>Latest Backup</span>
					</dt>
					<dd class="mt-1 text-sm font-semibold text-fg-primary sm:mt-1.5">
						{#if latestBackup}
							<Timestamp at={latestBackup.createdAtMs} />
						{:else}
							<span>None yet</span>
						{/if}
					</dd>
					<p class="mt-0.5 text-xs text-fg-muted">
						{#if latestBackup}
							{latestBackup.verified ? 'Integrity verified' : 'Unverified archive'}
						{:else}
							No snapshot yet
						{/if}
					</p>
				</div>
			</dl>

			<BackupInventoryList
				{backups}
				s3Enabled={overview.s3Enabled}
				{refreshing}
				{isBusy}
				{verifyingIds}
				{uploadingS3Ids}
				{copiedKey}
				getBadgePulse={(key) => badgePulses.get(key)}
				onCopyText={copyText}
				onOpenCreate={() => (createModalOpen = true)}
				onUploadS3={handleUploadBackupToS3}
				onVerify={handleVerifyBackup}
				onOpenDeleteScope={(backup) => (deleteScopeTarget = backup)}
				onDeleteBackup={handleDeleteBackup}
			/>
		{/if}
	</section>

	{#if overview?.supported}
		<BackupAutomationCards
			{schedule}
			{retention}
			{s3Config}
			{togglingAuto}
			{s3TestingQuick}
			{s3QuickTestResult}
			{copiedKey}
			getBadgePulse={(key) => badgePulses.get(key)}
			onToggleAutomatic={handleToggleAutomatic}
			onOpenPolicySheet={() => (policySheetOpen = true)}
			onOpenHistorySheet={() => (historySheetOpen = true)}
			onQuickTestS3={handleQuickTestS3}
			onOpenS3Sheet={() => (s3SheetOpen = true)}
			onCopyText={copyText}
		/>
	{/if}
</div>

<BackupCreateModal
	bind:open={createModalOpen}
	bind:creating
	onOpenChange={(next) => (createModalOpen = next)}
	onCreated={handleBackupCreated}
/>

<BackupPolicySheet
	bind:open={policySheetOpen}
	{schedule}
	{retention}
	onOpenChange={(next) => (policySheetOpen = next)}
	onSaved={(updated) => {
		backupsQuery.setData(() => updated);
		actionError = null;
		notice = 'Updated automatic backup schedule and retention policy.';
	}}
/>

<BackupRunHistorySheet
	bind:open={historySheetOpen}
	onOpenChange={(next) => (historySheetOpen = next)}
/>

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
		if (saved.enabled) {
			badgePulses.trigger('backup-s3');
		}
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

<BackupDeleteScopeModal
	target={deleteScopeTarget}
	onClose={() => (deleteScopeTarget = null)}
	onDelete={handleDeleteBackup}
/>
