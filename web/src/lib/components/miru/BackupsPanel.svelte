<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Copy from '@lucide/svelte/icons/copy';
	import Database from '@lucide/svelte/icons/database';
	import Download from '@lucide/svelte/icons/download';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Info from '@lucide/svelte/icons/info';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		BackupOverviewResponse,
		BackupRecordDto,
		BackupVerificationResponse
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn, formatBytes } from '$lib/utils';

	const DISK_HEADROOM_BYTES = 32 * 1024 * 1024;
	const MAX_NOTE_LENGTH = 200;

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

	const backupsQuery = createMiruQuery<BackupOverviewResponse>(() => ({
		key: queryKeys.adminBackups(),
		fallbackError: 'Failed to load database backups.',
		fetcher: (signal) => api.GET('/api/v1/admin/backups', { signal }).then(unwrap)
	}));

	const overview = $derived(backupsQuery.data);
	const loading = $derived(backupsQuery.loading);
	const refreshing = $derived(backupsQuery.refreshing);
	const error = $derived(actionError ?? backupsQuery.error);
	const backups = $derived(overview?.backups ?? []);
	const latestBackup = $derived(backups[0] ?? null);
	const isBusy = $derived(creating || overview?.backupInProgress === true);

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

	async function handleDeleteBackup(backup: BackupRecordDto): Promise<string | null> {
		actionError = null;
		notice = null;
		try {
			await api
				.DELETE('/api/v1/admin/backups/{id}', {
					params: { path: { id: backup.id } }
				})
				.then(unwrap);
			if (lastVerification?.id === backup.id) {
				lastVerification = null;
			}
			notice = `Deleted backup ${backup.filename}.`;
			await invalidateMiruQueries(queryKeys.adminBackups());
			return null;
		} catch (err) {
			return err instanceof MiruApiError
				? err.message
				: `Failed to delete ${backup.filename}.`;
		}
	}

	function downloadHref(backup: BackupRecordDto): string {
		return `/api/v1/admin/backups/${encodeURIComponent(backup.id)}/download`;
	}

	function shortSha(sha: string | null | undefined): string {
		if (!sha) return '—';
		return sha.length > 12 ? `${sha.slice(0, 12)}…` : sha;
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
									</div>
									<div class="mt-0.5 font-mono text-[11px] text-fg-tertiary">
										{backup.filename}
									</div>
									{#if backup.note}
										<div class="mt-1 text-xs text-fg-secondary">{backup.note}</div>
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
										<ConfirmDestructiveButton
											id={`delete-backup-${backup.id}`}
											title="Delete backup?"
											description={`Permanently delete ${backup.filename} and its metadata from disk. This cannot be undone.`}
											confirmLabel="Delete backup"
											busyLabel="Deleting…"
											triggerLabel={`Delete ${backup.filename}`}
											onconfirm={() => handleDeleteBackup(backup)}
										>
											<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
										</ConfirmDestructiveButton>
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
								</div>
								<div class="mt-0.5 break-all font-mono text-[11px] text-fg-tertiary">
									{backup.filename}
								</div>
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
							<ConfirmDestructiveButton
								id={`delete-backup-mobile-${backup.id}`}
								title="Delete backup?"
								description={`Permanently delete ${backup.filename} and its metadata from disk. This cannot be undone.`}
								confirmLabel="Delete backup"
								busyLabel="Deleting…"
								triggerLabel={`Delete ${backup.filename}`}
								onconfirm={() => handleDeleteBackup(backup)}
							>
								<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
							</ConfirmDestructiveButton>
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
