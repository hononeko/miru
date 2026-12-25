<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import CloudUpload from '@lucide/svelte/icons/cloud-upload';
	import Copy from '@lucide/svelte/icons/copy';
	import Database from '@lucide/svelte/icons/database';
	import Download from '@lucide/svelte/icons/download';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Lock from '@lucide/svelte/icons/lock';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import type { BackupRecordDto } from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import MiddleTruncate from '$components/ui/MiddleTruncate.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { cn } from '$lib/utils';
	import { locationLabel, locationTone } from './backupsHelpers';

	type Props = {
		backups: ReadonlyArray<BackupRecordDto>;
		s3Enabled: boolean;
		refreshing: boolean;
		isBusy: boolean;
		verifyingIds: Readonly<Record<string, boolean>>;
		uploadingS3Ids: Readonly<Record<string, boolean>>;
		copiedKey: string | null;
		getBadgePulse: (key: string) => number;
		onCopyText: (key: string, text: string) => void;
		onOpenCreate: () => void;
		onUploadS3: (backup: BackupRecordDto) => void;
		onVerify: (backup: BackupRecordDto) => void;
		onOpenDeleteScope: (backup: BackupRecordDto) => void;
		onDeleteBackup: (backup: BackupRecordDto, location: 'local' | 's3' | 'all') => Promise<string | null>;
	};

	let {
		backups,
		s3Enabled,
		refreshing,
		isBusy,
		verifyingIds,
		uploadingS3Ids,
		copiedKey,
		getBadgePulse,
		onCopyText,
		onOpenCreate,
		onUploadS3,
		onVerify,
		onOpenDeleteScope,
		onDeleteBackup
	}: Props = $props();

	function downloadHref(backup: BackupRecordDto): string {
		const query = backup.location === 's3' ? '?location=s3' : '';
		return `/api/v1/admin/backups/${encodeURIComponent(backup.id)}/download${query}`;
	}

	function shortSha(sha: string | null | undefined): string {
		if (!sha) return '—';
		return sha.length > 12 ? `${sha.slice(0, 12)}…` : sha;
	}
</script>

{#if backups.length === 0}
	<div class="p-4">
		<EmptyState
			compact
			icon={Database}
			title="No database backups yet"
			description="Create your first SQLite backup. Miru runs an integrity check and computes a SHA-256 checksum before saving each archive."
			action={{ label: 'Create Backup', onclick: onOpenCreate, disabled: isBusy }}
		/>
	</div>
{:else}
	<!-- Desktop table -->
	<div class="hidden overflow-x-auto md:block">
		<table class="w-full border-collapse text-left text-xs">
			<thead>
				<tr class="border-b border-border bg-elevated/35 font-heading text-xs font-semibold text-fg-muted">
					<th class="px-3 py-2.5 lg:px-3.5">Backup</th>
					<th class="px-3 py-2.5 lg:px-3.5">Size</th>
					<th class="px-3 py-2.5 lg:px-3.5">Version</th>
					<th class="px-3 py-2.5 lg:px-3.5">Integrity</th>
					<th class="px-3 py-2.5 lg:px-3.5">SHA-256</th>
					<th class="px-3 py-2.5 text-right lg:px-3.5">Actions</th>
				</tr>
			</thead>
			<tbody class={cn('divide-y divide-border transition-opacity duration-150', refreshing && 'opacity-65')}>
				{#each backups as backup (backup.id)}
					<tr class="transition-colors hover:bg-elevated/40 motion-reduce:transition-none">
						<td class="px-3 py-3 align-top lg:px-3.5">
							<div class="flex flex-wrap items-center gap-1.5">
								<span class="font-medium text-fg-primary">
									<Timestamp at={backup.createdAtMs} />
								</span>
								<Tag tone={locationTone(backup.location)}>
									{locationLabel(backup.location)}
								</Tag>
								<Tag tone={backup.trigger === 'scheduled' ? 'primary' : 'neutral'}>
									{backup.trigger === 'scheduled' ? 'Scheduled' : 'Manual'}
								</Tag>
								{#if backup.encrypted}
									<Tag tone="primary">
										<Lock class="mr-0.5 inline h-3 w-3" aria-hidden="true" />
										Encrypted
									</Tag>
								{/if}
							</div>
							<div class="mt-1 max-w-[17rem] font-mono text-xs text-fg-muted xl:max-w-[22rem]">
								<MiddleTruncate text={backup.filename} />
							</div>
							{#if backup.note}
								<div class="mt-1 text-xs text-fg-secondary">{backup.note}</div>
							{/if}
							{#if backup.s3Error}
								<div class="mt-1 flex items-center gap-1 text-xs text-warning">
									<AlertTriangle class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
									<span>S3 upload failed: {backup.s3Error}</span>
								</div>
							{/if}
						</td>
						<td class="whitespace-nowrap px-3 py-3 align-top font-mono tabular-nums text-fg-primary lg:px-3.5">
							<div class="font-medium">{formatBytes(backup.compressedSizeBytes)}</div>
							{#if backup.uncompressedSizeBytes != null}
								<div class="mt-0.5 text-xs text-fg-muted">
									{formatBytes(backup.uncompressedSizeBytes)} raw
								</div>
							{/if}
						</td>
						<td class="whitespace-nowrap px-3 py-3 align-top font-mono text-xs text-fg-secondary tabular-nums lg:px-3.5">
							<div>{backup.schemaVersion ? `Schema v${backup.schemaVersion}` : '—'}</div>
							{#if backup.appVersion}
								<div class="mt-0.5 text-fg-muted">Miru {backup.appVersion}</div>
							{/if}
						</td>
						<td class="whitespace-nowrap px-3 py-3 align-top lg:px-3.5">
							<StatusBadge
								tone={backup.verified ? 'success' : 'warning'}
								confirmPulse={getBadgePulse(`backup:${backup.id}`)}
							>
								{backup.verified ? 'Verified' : 'Unverified'}
							</StatusBadge>
							{#if backup.verifiedAtMs}
								<div class="mt-1 text-xs text-fg-muted">
									<Timestamp at={backup.verifiedAtMs} />
								</div>
							{/if}
						</td>
						<td class="whitespace-nowrap px-3 py-3 align-top lg:px-3.5">
							{#if backup.sha256}
								<div class="flex items-center gap-1">
									<code class="font-mono text-xs text-fg-secondary tabular-nums" title={backup.sha256}>
										{shortSha(backup.sha256)}
									</code>
									<button
										type="button"
										class="inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none"
										onclick={() => onCopyText(`sha-${backup.id}`, backup.sha256!)}
										aria-label={`Copy SHA-256 for ${backup.filename}`}
									>
										<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
											<span class="miru-icon-swap-layer" data-active={copiedKey === `sha-${backup.id}` ? 'true' : 'false'}>
												<Check class="h-3.5 w-3.5 text-success" />
											</span>
											<span class="miru-icon-swap-layer" data-active={copiedKey !== `sha-${backup.id}` ? 'true' : 'false'}>
												<Copy class="h-3.5 w-3.5" />
											</span>
										</span>
									</button>
								</div>
							{:else}
								<span class="text-fg-muted">—</span>
							{/if}
						</td>
						<td class="px-3 py-3 align-top lg:px-3.5">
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
								{#if s3Enabled && backup.location === 'local'}
									<Button
										variant="outline"
										size="sm"
										onclick={() => onUploadS3(backup)}
										disabled={uploadingS3Ids[backup.id] === true || isBusy}
										aria-label={`Upload ${backup.filename} to S3`}
									>
										{#if uploadingS3Ids[backup.id]}
											<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
											<span>Uploading…</span>
										{:else}
											<CloudUpload class="h-3.5 w-3.5" aria-hidden="true" />
											<span>Upload to S3</span>
										{/if}
									</Button>
								{/if}
								{#if backup.location !== 's3'}
									<Button
										variant="outline"
										size="sm"
										onclick={() => onVerify(backup)}
										disabled={verifyingIds[backup.id] === true}
										aria-label={`Verify ${backup.filename}`}
									>
										{#if verifyingIds[backup.id]}
											<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
											<span>Verifying…</span>
										{:else}
											<ShieldCheck class="h-3.5 w-3.5" aria-hidden="true" />
											<span>Verify</span>
										{/if}
									</Button>
								{/if}
								{#if backup.location === 'both'}
									<Button
										variant="outline"
										size="sm"
										class="min-h-11 min-w-11 text-fg-secondary hover:border-danger/45 hover:bg-danger-soft hover:text-danger focus-visible:border-danger/45 focus-visible:bg-danger-soft focus-visible:text-danger md:min-h-0 md:min-w-0"
										onclick={() => onOpenDeleteScope(backup)}
										aria-label={`Delete ${backup.filename}`}
									>
										<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
									</Button>
								{:else}
									<ConfirmDestructiveButton
										id={`delete-backup-${backup.id}`}
										title="Delete backup?"
										target={backup.filename}
										targetMeta={`${locationLabel(backup.location)} · ${formatBytes(backup.compressedSizeBytes)}`}
										description={`Permanently delete from ${backup.location === 's3' ? 'S3' : 'disk'}. This cannot be undone.`}
										confirmLabel="Delete backup"
										busyLabel="Deleting…"
										triggerLabel={`Delete ${backup.filename}`}
										quiet
										holdToConfirm
										onconfirm={() =>
											onDeleteBackup(backup, backup.location === 's3' ? 's3' : 'local')}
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

	<!-- Mobile list rows (flat hairline separation, no nested cards) -->
	<ul class="divide-y divide-border md:hidden" aria-label="Database backups list">
		{#each backups as backup (backup.id)}
			<li class="px-4 py-3.5">
				<div class="flex flex-wrap items-start justify-between gap-2">
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-1.5">
							<span class="text-sm font-medium text-fg-primary">
								<Timestamp at={backup.createdAtMs} />
							</span>
							<Tag tone={locationTone(backup.location)}>
								{locationLabel(backup.location)}
							</Tag>
							<Tag tone={backup.trigger === 'scheduled' ? 'primary' : 'neutral'}>
								{backup.trigger === 'scheduled' ? 'Scheduled' : 'Manual'}
							</Tag>
							{#if backup.encrypted}
								<Tag tone="primary">Encrypted</Tag>
							{/if}
						</div>
					</div>
					<StatusBadge
						tone={backup.verified ? 'success' : 'warning'}
						confirmPulse={getBadgePulse(`backup:${backup.id}`)}
					>
						{backup.verified ? 'Verified' : 'Unverified'}
					</StatusBadge>
				</div>
				<div class="mt-1.5 font-mono text-xs text-fg-muted">
					<MiddleTruncate text={backup.filename} />
				</div>

				{#if backup.note}
					<p class="mt-2 break-words text-xs text-fg-secondary">{backup.note}</p>
				{/if}
				{#if backup.s3Error}
					<p class="mt-1.5 flex items-start gap-1 text-xs text-warning">
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span class="min-w-0 break-words">S3 upload failed: {backup.s3Error}</span>
					</p>
				{/if}

				<dl class="mt-3 grid grid-cols-2 gap-3 rounded-lg bg-elevated/60 px-3 py-2 text-xs">
					<div class="min-w-0">
						<dt class="font-heading font-semibold text-fg-muted">Size</dt>
						<dd class="mt-0.5 font-mono text-fg-primary tabular-nums">
							{formatBytes(backup.compressedSizeBytes)}
							{#if backup.uncompressedSizeBytes != null}
								<span class="text-fg-muted">
									({formatBytes(backup.uncompressedSizeBytes)} raw)
								</span>
							{/if}
						</dd>
					</div>
					<div class="min-w-0">
						<dt class="font-heading font-semibold text-fg-muted">Version</dt>
						<dd class="mt-0.5 font-mono text-fg-secondary tabular-nums">
							{backup.schemaVersion ? `Schema v${backup.schemaVersion}` : '—'}
							{#if backup.appVersion}
								· {backup.appVersion}
							{/if}
						</dd>
					</div>
				</dl>

				{#if backup.sha256}
					<div class="mt-2 flex items-center justify-between gap-2 rounded-lg bg-elevated/60 px-3 py-1.5">
						<code class="min-w-0 truncate font-mono text-xs text-fg-secondary tabular-nums">
							SHA-256: {shortSha(backup.sha256)}
						</code>
						<Button
							variant="ghost"
							size="sm"
							class="shrink-0"
							onclick={() => onCopyText(`sha-m-${backup.id}`, backup.sha256!)}
							aria-label={`Copy SHA-256 for ${backup.filename}`}
						>
							<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
								<span class="miru-icon-swap-layer" data-active={copiedKey === `sha-m-${backup.id}` ? 'true' : 'false'}>
									<Check class="h-3.5 w-3.5 text-success" />
								</span>
								<span class="miru-icon-swap-layer" data-active={copiedKey !== `sha-m-${backup.id}` ? 'true' : 'false'}>
									<Copy class="h-3.5 w-3.5" />
								</span>
							</span>
						</Button>
					</div>
				{/if}

				<div class="mt-3 flex flex-wrap items-center gap-2">
					<a
						href={downloadHref(backup)}
						download={backup.filename}
						class={buttonVariants({ variant: 'secondary', size: 'sm', class: 'min-h-11 flex-1' })}
					>
						<Download class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Download</span>
					</a>
					{#if s3Enabled && backup.location === 'local'}
						<Button
							variant="outline"
							size="sm"
							class="min-h-11 flex-1"
							onclick={() => onUploadS3(backup)}
							disabled={uploadingS3Ids[backup.id] === true || isBusy}
						>
							{#if uploadingS3Ids[backup.id]}
								<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Uploading…</span>
							{:else}
								<CloudUpload class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Upload to S3</span>
							{/if}
						</Button>
					{/if}
					{#if backup.location !== 's3'}
						<Button
							variant="outline"
							size="sm"
							class="min-h-11 flex-1"
							onclick={() => onVerify(backup)}
							disabled={verifyingIds[backup.id] === true}
						>
							{#if verifyingIds[backup.id]}
								<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Verifying…</span>
							{:else}
								<ShieldCheck class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Verify</span>
							{/if}
						</Button>
					{/if}
					{#if backup.location === 'both'}
						<Button
							variant="outline"
							size="sm"
							class="min-h-11 min-w-11 text-fg-secondary hover:border-danger/45 hover:bg-danger-soft hover:text-danger focus-visible:border-danger/45 focus-visible:bg-danger-soft focus-visible:text-danger md:min-h-0 md:min-w-0"
							onclick={() => onOpenDeleteScope(backup)}
							aria-label={`Delete ${backup.filename}`}
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
						</Button>
					{:else}
						<ConfirmDestructiveButton
							id={`delete-backup-mobile-${backup.id}`}
							title="Delete backup?"
							target={backup.filename}
							targetMeta={`${locationLabel(backup.location)} · ${formatBytes(backup.compressedSizeBytes)}`}
							description={`Permanently delete from ${backup.location === 's3' ? 'S3' : 'disk'}. This cannot be undone.`}
							confirmLabel="Delete backup"
							busyLabel="Deleting…"
							triggerLabel={`Delete ${backup.filename}`}
							quiet
							holdToConfirm
							onconfirm={() =>
								onDeleteBackup(backup, backup.location === 's3' ? 's3' : 'local')}
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
						</ConfirmDestructiveButton>
					{/if}
				</div>
			</li>
		{/each}
	</ul>
{/if}
