<script lang="ts">
	import { onDestroy } from 'svelte';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import Info from '@lucide/svelte/icons/info';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import {
		MiruApiError,
		jellystatImportTooLargeMessage,
		validateJellystatImportFile
	} from '$api/client';
	import type {
		AdminServerStatusDto,
		JellystatBackupFormat,
		JellystatImportJobResponse,
		JellystatImportProgress,
		JellystatImportReport
	} from '$api/types';
	import ImportCliCommandTip from '$components/miru/imports/ImportCliCommandTip.svelte';
	import ImportCollapsibleSection from '$components/miru/imports/ImportCollapsibleSection.svelte';
	import ImportProgressBar from '$components/miru/imports/ImportProgressBar.svelte';
	import ImportWarningsSection from '$components/miru/imports/ImportWarningsSection.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import MiddleTruncate from '$components/ui/MiddleTruncate.svelte';
	import Select from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import {
		cancelJellystatImportJob,
		deleteStagedJellystatUpload,
		pollJellystatImportJob,
		startJellystatImportJob,
		uploadJellystatInChunks,
		type JellystatUploadProgress
	} from '$lib/jellystatUpload';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery } from '$lib/query/createMiruQuery.svelte';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { fetchServerSparseNativePlayCount } from '$lib/tautulliUpload';

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onImportCompleted?: () => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	}

	let { servers, onImportCompleted, onActivityChange }: Props = $props();

	const JELLYSTAT_CLI_IMPORT_COMMAND =
		'miru import jellystat --file /path/to/jellystat-backup.jsonl --server <server-id>';

	const jobController = new AsyncImportController();

	let selectedImportFile = $state<File | null>(null);
	let dropZoneActive = $state(false);
	let selectedImportServerId = $state<string>('');
	let hasExplicitServerSelection = $state(false);
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);
	let detectedFormat = $state<JellystatBackupFormat | null>(null);
	let importReport = $state.raw<JellystatImportReport | null>(null);
	let reportOptionsSignature = $state<string | null>(null);
	let warningsOpen = $state(false);
	let cliTipsOpen = $state(false);
	let importFileInvalid = $state(false);
	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let uploadProgress = $state<JellystatUploadProgress | null>(null);
	let importJobProgress = $state<JellystatImportProgress | null>(null);

	const importSubmitting = $derived(jobController.submitting);
	const activeRunDryRun = $derived(jobController.activeRunDryRun);
	const importError = $derived(jobController.error);
	const cancelledNotice = $derived(jobController.cancelledNotice);

	const activeProgressPercent = $derived.by((): number | null => {
		if (uploadProgress) return uploadProgress.percent;
		return null;
	});

	const jellyfinImportServers = $derived(
		servers.filter((srv) => srv.serverType.toLowerCase() === 'jellyfin' && Boolean(srv.id))
	);

	function buildOptionsSignature(
		serverId: string,
		upgradeSparse: boolean,
		dedupExisting: boolean,
		fileName: string
	): string {
		return `${serverId}|${upgradeSparse}|${dedupExisting}|${fileName}`;
	}

	const currentOptionsSignature = $derived(
		buildOptionsSignature(
			selectedImportServerId,
			upgradeSparsePlays,
			deduplicateExistingPlays,
			selectedImportFile?.name ?? ''
		)
	);

	const isReportStale = $derived(
		importReport !== null &&
			importReport.dryRun &&
			reportOptionsSignature !== null &&
			reportOptionsSignature !== currentOptionsSignature
	);

	const isZeroChangeDryRun = $derived(
		importReport !== null &&
			importReport.dryRun &&
			!isReportStale &&
			importReport.historyImported === 0 &&
			(importReport.historyUpgraded ?? 0) === 0
	);

	const activeOptionsSummary = $derived.by(() => {
		const notes: string[] = [];
		if (!upgradeSparsePlays) notes.push('sparse upgrade off');
		if (!deduplicateExistingPlays) notes.push('dedup off');
		return notes.length > 0 ? ` (${notes.join(', ')})` : '';
	});

	const canRunImport = $derived(
		selectedImportFile !== null &&
			!importFileInvalid &&
			!importSubmitting &&
			(jellyfinImportServers.length <= 1 || Boolean(selectedImportServerId))
	);

	const importTargetServerOptions = $derived(
		jellyfinImportServers.map((srv) => ({
			value: srv.id!,
			label: `${formatDisambiguatedServerName(srv, jellyfinImportServers)}${srv.configured ? '' : ' (Disconnected)'}`
		}))
	);

	$effect(() => {
		onActivityChange?.(importSubmitting || stagedUploadId !== null);
	});

	$effect(() => {
		if (jellyfinImportServers.length <= 1) {
			selectedImportServerId = jellyfinImportServers[0]?.id ?? '';
			hasExplicitServerSelection = false;
			return;
		}
		if (!jellyfinImportServers.some((srv) => srv.id === selectedImportServerId)) {
			selectedImportServerId = jellyfinImportServers[0]?.id ?? '';
			hasExplicitServerSelection = false;
		}
	});

	const sparseCountQuery = createMiruQuery(() => ({
		key: selectedImportServerId ? `jellystat-sparse-count:${selectedImportServerId}` : null,
		enabled: Boolean(selectedImportServerId),
		cache: false,
		fetcher: (signal) => fetchServerSparseNativePlayCount(selectedImportServerId, signal)
	}));

	const sparseNativePlayCount = $derived(
		selectedImportServerId ? (sparseCountQuery.data?.sparseNativePlayCount ?? 0) : 0
	);

	function formatLabel(format: JellystatBackupFormat): string {
		return format === 'JSONL' ? 'JSONL' : 'Legacy JSON';
	}

	function resolveImportReportServerLabel(serverId: string): string {
		const matched = servers.find((srv) => srv.id === serverId);
		if (!matched) return serverId;
		return formatDisambiguatedServerName(matched, servers);
	}

	function userSkippedTotal(user: NonNullable<JellystatImportReport['users']>[number]): number {
		return (
			(user.playsSkippedShort ?? 0) +
			(user.playsSkippedUnsupportedMedia ?? 0) +
			user.malformedPlays
		);
	}

	function clearStagedUpload(): Promise<void> {
		const previousId = stagedUploadId;
		stagedUploadId = null;
		stagedUploadFile = null;
		detectedFormat = null;
		if (previousId) {
			return deleteStagedJellystatUpload(previousId);
		}
		return Promise.resolve();
	}

	function applySelectedFile(nextFile: File | null) {
		if (importSubmitting) return;
		if (nextFile !== stagedUploadFile) {
			void clearStagedUpload();
		}
		if (nextFile !== selectedImportFile) {
			importReport = null;
			reportOptionsSignature = null;
		}
		jobController.cancelledNotice = null;
		selectedImportFile = nextFile;
		uploadProgress = null;
		importJobProgress = null;
		const validationError = selectedImportFile ? validateJellystatImportFile(selectedImportFile) : null;
		importFileInvalid = validationError !== null;
		jobController.error = validationError;
	}

	function handleImportFileChange(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		applySelectedFile(input.files?.[0] ?? null);
	}

	function handleDropzoneDragOver(e: DragEvent) {
		if (importSubmitting) return;
		e.preventDefault();
		dropZoneActive = true;
	}

	function handleDropzoneDragLeave(e: DragEvent) {
		e.preventDefault();
		dropZoneActive = false;
	}

	function handleDropzoneDrop(e: DragEvent) {
		e.preventDefault();
		dropZoneActive = false;
		if (importSubmitting) return;
		const dropped = e.dataTransfer?.files?.[0] ?? null;
		if (dropped) {
			applySelectedFile(dropped);
		}
	}

	async function cancelJellystatImport() {
		const activeJobId = jobController.activeJobId;
		const wasDryRun = jobController.activeRunDryRun === true;
		const importedSoFar = importJobProgress?.historyImported ?? 0;
		if (activeJobId) {
			await cancelJellystatImportJob(activeJobId);
		}
		await clearStagedUpload();
		jobController.abort();
		jobController.cancelledNotice = wasDryRun
			? 'Dry-run preview cancelled.'
			: importedSoFar > 0
				? `Import cancelled after saving ${importedSoFar.toLocaleString()} play${importedSoFar === 1 ? '' : 's'}. Re-running skips already imported plays automatically.`
				: 'Upload and import cancelled.';
		if (!wasDryRun && importedSoFar > 0) {
			void sparseCountQuery.refetch();
			await onImportCompleted?.();
		}
	}

	async function ensureStagedUpload(file: File, signal: AbortSignal): Promise<string> {
		if (stagedUploadId !== null && stagedUploadFile === file) {
			return stagedUploadId;
		}
		void clearStagedUpload();
		const staged = await uploadJellystatInChunks({
			file,
			onProgress: (progress) => {
				uploadProgress = progress;
			},
			signal
		});
		stagedUploadId = staged.uploadId;
		stagedUploadFile = file;
		detectedFormat = staged.detectedFormat;
		if (
			!hasExplicitServerSelection &&
			staged.suggestedServerId &&
			jellyfinImportServers.some((srv) => srv.id === staged.suggestedServerId)
		) {
			selectedImportServerId = staged.suggestedServerId;
		}
		uploadProgress = null;
		return staged.uploadId;
	}

	async function startOrReuploadJob(
		file: File,
		dryRun: boolean,
		signal: AbortSignal
	): Promise<{ job: JellystatImportJobResponse; submittedOptionsSignature: string }> {
		const alreadyStaged = stagedUploadId !== null && stagedUploadFile === file;
		const uploadId = await ensureStagedUpload(file, signal);
		const effectiveServerId = selectedImportServerId;
		const targetServerId = jellyfinImportServers.length > 1 ? effectiveServerId || null : null;
		const submittedUpgradeSparse = upgradeSparsePlays;
		const submittedDedup = deduplicateExistingPlays;
		const submittedOptionsSignature = buildOptionsSignature(
			effectiveServerId,
			submittedUpgradeSparse,
			submittedDedup,
			file.name
		);
		try {
			const job = await startJellystatImportJob({
				uploadId,
				dryRun,
				serverId: targetServerId,
				upgradeSparsePlays: submittedUpgradeSparse,
				deduplicateExistingPlays: submittedDedup,
				signal
			});
			return { job, submittedOptionsSignature };
		} catch (err) {
			if (alreadyStaged && err instanceof MiruApiError && err.status === 404) {
				void clearStagedUpload();
				const freshId = await ensureStagedUpload(file, signal);
				const refreshedServerId = selectedImportServerId;
				const refreshedTargetServerId =
					jellyfinImportServers.length > 1 ? refreshedServerId || null : null;
				const refreshedOptionsSignature = buildOptionsSignature(
					refreshedServerId,
					submittedUpgradeSparse,
					submittedDedup,
					file.name
				);
				const job = await startJellystatImportJob({
					uploadId: freshId,
					dryRun,
					serverId: refreshedTargetServerId,
					upgradeSparsePlays: submittedUpgradeSparse,
					deduplicateExistingPlays: submittedDedup,
					signal
				});
				return { job, submittedOptionsSignature: refreshedOptionsSignature };
			}
			throw err;
		}
	}

	async function runJellystatImport(dryRun: boolean) {
		if (!selectedImportFile) return;
		const validationError = validateJellystatImportFile(selectedImportFile);
		if (validationError) {
			importFileInvalid = true;
			jobController.error = validationError;
			return;
		}
		const controller = jobController.beginRun(dryRun);
		warningsOpen = false;
		uploadProgress = null;
		importJobProgress = null;

		let stage: 'upload' | 'poll' = 'upload';
		try {
			const { job, submittedOptionsSignature } = await startOrReuploadJob(
				selectedImportFile,
				dryRun,
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelJellystatImportJob(job.jobId);
				return;
			}
			jobController.activeJobId = job.jobId;
			stage = 'poll';
			importJobProgress = job.progress;
			const completed = await pollJellystatImportJob({
				jobId: job.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					importJobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			if (completed.report) {
				detectedFormat = completed.report.detectedFormat;
			}
			reportOptionsSignature = submittedOptionsSignature;
			if (!dryRun) {
				stagedUploadId = null;
				stagedUploadFile = null;
				void sparseCountQuery.refetch();
				await onImportCompleted?.();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				jobController.error = null;
			} else if (err instanceof MiruApiError) {
				if (err.status === 404 || err.status === 413 || (stage === 'upload' && err.status === 400)) {
					void clearStagedUpload();
				}
				jobController.error =
					err.status === 413 && err.title !== 'Payload Too Large'
						? jellystatImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				jobController.error =
					stage === 'poll'
						? 'Lost connection while monitoring the Jellystat import. The import may still be finishing on the server.'
						: 'Upload failed before Miru responded. The file may exceed the upload limit, or the connection was interrupted.';
			}
		} finally {
			jobController.finishRun(controller);
			uploadProgress = null;
			importJobProgress = null;
		}
	}

	function formatUploadStatusText(progress: JellystatUploadProgress): string {
		const pct = progress.percent !== null ? ` ${progress.percent}%` : '';
		if (progress.phase === 'compressing') {
			return `Compressing backup…${pct}`;
		}
		if (progress.phase === 'finalizing') {
			return 'Verifying uploaded backup…';
		}
		const sent = `${formatBytes(progress.uploadedBytes)} sent`;
		if (progress.compressed) {
			return `Uploading compressed backup…${pct} (${sent})`;
		}
		const total = progress.totalBytes !== null ? ` / ${formatBytes(progress.totalBytes)}` : '';
		return `Uploading backup…${pct} (${formatBytes(progress.uploadedBytes)}${total})`;
	}

	function formatImportJobStatusText(progress: JellystatImportProgress): string {
		switch (progress.phase) {
			case 'OPENING':
				return 'Opening Jellystat backup…';
			case 'INDEXING_METADATA':
				return (
					`Indexing metadata… ${(progress.usersIndexed ?? 0).toLocaleString()} users` +
					` · ${(progress.metadataIndexed ?? 0).toLocaleString()} library items`
				);
			case 'IMPORTING_HISTORY': {
				const upgradedSuffix =
					(progress.historyUpgraded ?? 0) > 0
						? ` · ${(progress.historyUpgraded ?? 0).toLocaleString()} upgraded`
						: '';
				const shortSuffix =
					(progress.historySkippedShort ?? 0) > 0
						? ` · ${(progress.historySkippedShort ?? 0).toLocaleString()} short`
						: '';
				const base =
					`Importing history… ${(progress.rowsRead ?? 0).toLocaleString()} rows read` +
					` · ${(progress.historyImported ?? 0).toLocaleString()} imported` +
					upgradedSuffix +
					` · ${(progress.historySkippedDuplicate ?? 0).toLocaleString()} duplicates` +
					shortSuffix;
				return (progress.malformedRows ?? 0) > 0
					? `${base} · ${(progress.malformedRows ?? 0).toLocaleString()} malformed`
					: base;
			}
			case 'DONE':
				return 'Finalizing import report…';
		}
	}

	onDestroy(() => {
		if (!importSubmitting) {
			void clearStagedUpload();
		}
	});
</script>

<!-- Import from Jellystat -->
<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-2 border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<Upload class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Import from Jellystat
			</h2>
			{#if detectedFormat}
				<Tag tone="neutral">{formatLabel(detectedFormat)}</Tag>
			{/if}
		</div>
		<p class="text-xs text-fg-muted text-pretty">
			Upload a Jellystat backup (<span class="font-mono">.jsonl</span>, legacy <span class="font-mono">.json</span>, or <span class="font-mono">.gz</span>, up to 1 GiB) to import users and rich Jellyfin playback history including codecs, transcoding info, and clients. Safe to re-run — duplicate plays are skipped automatically.
		</p>
	</div>

	<div class="flex flex-col divide-y divide-border">
		<!-- File Dropzone -->
		<div class="px-4 py-4">
			<div
				role="region"
				aria-label="Jellystat backup file dropzone"
				ondragover={handleDropzoneDragOver}
				ondragleave={handleDropzoneDragLeave}
				ondrop={handleDropzoneDrop}
				class={dropZoneActive
					? 'flex flex-col items-start justify-between gap-3 rounded-lg border border-dashed border-accent bg-accent-soft/45 px-3.5 py-3 transition-colors sm:flex-row sm:items-center'
					: 'flex flex-col items-start justify-between gap-3 rounded-lg border border-dashed border-input-border bg-canvas/60 px-3.5 py-3 transition-colors sm:flex-row sm:items-center'}
			>
				<div class="flex min-w-0 flex-1 items-center gap-3">
					<label
						class={importSubmitting
							? 'inline-flex h-9 shrink-0 cursor-not-allowed items-center gap-2 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary opacity-50'
							: 'inline-flex h-9 shrink-0 cursor-pointer items-center gap-2 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-accent focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring'}
					>
						<Upload class="h-3.5 w-3.5 text-accent-hi" />
						<span>Choose Backup File</span>
						<input
							type="file"
							accept=".jsonl,.json,.gz"
							disabled={importSubmitting}
							onchange={handleImportFileChange}
							class="sr-only"
						/>
					</label>
					{#if selectedImportFile}
						<div class="min-w-0 flex-1">
							<p class="font-mono text-xs font-semibold text-fg-primary">
								<MiddleTruncate text={selectedImportFile.name} />
							</p>
							<p class="text-xs text-fg-muted">
								<span class="font-mono tabular-nums">{formatBytes(selectedImportFile.size)}</span>
								{#if stagedUploadId !== null && stagedUploadFile === selectedImportFile}
									· Staged on server{#if detectedFormat} ({formatLabel(detectedFormat)}){/if}
								{/if}
							</p>
						</div>
					{:else}
						<span class="text-xs text-fg-muted">
							No backup selected — click to choose or drop a <span class="font-mono">.jsonl</span>, <span class="font-mono">.json</span>, or <span class="font-mono">.gz</span> file here
						</span>
					{/if}
				</div>
			</div>
		</div>

		<!-- Target Jellyfin Server or offline-placeholder notice -->
		{#if jellyfinImportServers.length > 1}
			<div class="flex flex-col gap-1.5 bg-elevated/35 px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<label for="jellystat-target-server" class="font-heading text-xs font-semibold text-fg-primary">
						Target Jellyfin Server
					</label>
					<p class="mt-0.5 text-xs text-fg-muted">
						Auto-suggested when the backup's ServerId matches a configured Jellyfin server.
					</p>
				</div>
				<div class="w-full shrink-0 sm:w-72">
					<Select
						id="jellystat-target-server"
						options={importTargetServerOptions}
						bind:value={selectedImportServerId}
						onchange={() => {
							hasExplicitServerSelection = true;
						}}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		{:else if jellyfinImportServers.length === 0}
			<div class="flex items-start gap-2 bg-elevated/45 px-4 py-2.5 text-xs text-fg-secondary">
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					No Jellyfin server is connected yet — Miru will create an offline historical Jellyfin server record for this import, or you can connect your Jellyfin server first under <span class="font-medium text-fg-primary">Servers</span>.
				</p>
			</div>
		{/if}

		{#if sparseNativePlayCount > 0 && upgradeSparsePlays}
			<div class="flex items-start gap-2 bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
				<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
				<p class="text-pretty">
					<span class="font-mono font-semibold text-fg-primary tabular-nums">{sparseNativePlayCount.toLocaleString()}</span>
					basic server history row{sparseNativePlayCount === 1 ? '' : 's'} on this server will be upgraded in place with richer Jellystat stream &amp; player telemetry when matching plays are found.
				</p>
			</div>
		{/if}

		<!-- Collapsible Import options -->
		<ImportCollapsibleSection
			id="jellystat-import-options"
			label={`Import options${activeOptionsSummary}`}
			bind:open={optionsOpen}
		>
			<div class="flex flex-col gap-3 pt-3">
				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="jellystat-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
							Upgrade basic server history plays
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Replace matching basic Jellyfin watch rows in place with richer Jellystat stream and player telemetry.
						</p>
					</div>
					<Switch
						id="jellystat-upgrade-sparse"
						bind:checked={upgradeSparsePlays}
						disabled={importSubmitting}
					/>
				</div>

				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="jellystat-dedup-existing" class="font-heading text-xs font-semibold text-fg-primary">
							Skip plays already in Miru
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Skip plays that overlap live Miru tracking or linked cross-server watch history.
						</p>
					</div>
					<Switch
						id="jellystat-dedup-existing"
						bind:checked={deduplicateExistingPlays}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		</ImportCollapsibleSection>

		<!-- Action Bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="text-xs text-fg-muted text-pretty">
				Run a dry-run preview first to inspect counts and user mappings without writing to Miru.
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if importSubmitting}
					<Button variant="outline" size="md" onclick={cancelJellystatImport}>
						<X class="h-3.5 w-3.5" />
						Cancel
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runJellystatImport(true)}
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === true ? 'Previewing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runJellystatImport(false)}
				>
					<Upload class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === false ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	</div>

	{#if importSubmitting && (uploadProgress || importJobProgress)}
		<ImportProgressBar
			ariaLabel="Jellystat import progress"
			value={activeProgressPercent}
			ratio={activeProgressPercent !== null ? activeProgressPercent / 100 : null}
		>
			{#snippet status()}
				{#if uploadProgress}
					{formatUploadStatusText(uploadProgress)}
				{:else if importJobProgress}
					{formatImportJobStatusText(importJobProgress)}
				{/if}
			{/snippet}
			{#snippet aside()}
				{#if activeProgressPercent !== null}
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{activeProgressPercent}%
					</span>
				{/if}
			{/snippet}
		</ImportProgressBar>
	{/if}

	{#if cancelledNotice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			class="border-t border-border bg-elevated/60 px-4 py-3 text-xs text-fg-secondary"
		>
			{cancelledNotice}
		</div>
	{/if}

	{#if importError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="border-t border-border bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			{importError}
		</div>
	{/if}

	{#if importReport}
		{@const reportUsers = importReport.users ?? []}
		<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<StatusBadge tone={importReport.dryRun ? 'accent' : 'success'}>
						{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
					</StatusBadge>
					<Tag tone="neutral">{formatLabel(importReport.detectedFormat)}</Tag>
					<span class="text-xs text-fg-secondary">
						Server: {resolveImportReportServerLabel(importReport.serverId)}
					</span>
					<span class="text-xs text-fg-muted">
						Users synced: <span class="font-mono tabular-nums">{importReport.usersUpserted.toLocaleString()}</span>
					</span>
				</div>
				{#if !importReport.dryRun && (importReport.historyImported > 0 || (importReport.historyUpgraded ?? 0) > 0)}
					<a
						href={`/history?serverId=${encodeURIComponent(importReport.serverId)}`}
						class={buttonVariants({ variant: 'outline', size: 'sm' })}
					>
						View History
						<ArrowRight class="h-3.5 w-3.5" />
					</a>
				{/if}
			</div>

			{#if isReportStale}
				<div class="rounded-lg bg-warning-soft/65 px-3 py-2 text-xs text-fg-secondary">
					Options changed since this preview — run <span class="font-medium text-fg-primary">Dry Run Preview</span> again to refresh counts.
				</div>
			{:else if isZeroChangeDryRun}
				<div class="rounded-lg bg-elevated/55 px-3 py-2 text-xs text-fg-secondary">
					No new plays to import — all <span class="font-mono font-semibold text-fg-primary tabular-nums">{importReport.historyRowsRead.toLocaleString()}</span> rows are already in Miru or skipped.
				</div>
			{/if}

			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-5">
				<div>
					<p class="text-xs font-medium text-fg-muted">Users</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.usersDiscovered.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Rows Read</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.historyRowsRead.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">
						{importReport.dryRun ? 'Would Import' : 'Imported'}
					</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.historyImported.toLocaleString()}
					</p>
				</div>
				{#if (importReport.historyUpgraded ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">
							{importReport.dryRun ? 'Would Upgrade' : 'Upgraded'}
						</p>
						<p class="mt-0.5 font-mono text-base font-bold text-accent-hi tabular-nums">
							{(importReport.historyUpgraded ?? 0).toLocaleString()}
						</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Skipped Duplicates</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{importReport.historySkippedDuplicate.toLocaleString()}
					</p>
				</div>
				{#if (importReport.historySkippedSemanticDuplicate ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Matched Existing</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{(importReport.historySkippedSemanticDuplicate ?? 0).toLocaleString()}
						</p>
					</div>
				{/if}
				{#if (importReport.historySkippedShort ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Skipped Short</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{(importReport.historySkippedShort ?? 0).toLocaleString()}
						</p>
					</div>
				{/if}
				{#if (importReport.historySkippedUnsupportedMedia ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Skipped Unsupported</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{(importReport.historySkippedUnsupportedMedia ?? 0).toLocaleString()}
						</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Malformed</p>
					<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
						{importReport.malformedRows.toLocaleString()}
					</p>
				</div>
			</div>

			{#if reportUsers.length > 0}
				<div class="border-t border-border pt-3">
					<p class="mb-2 font-heading text-xs font-semibold text-fg-primary">
						Per-user breakdown
					</p>
					<div class="hidden overflow-x-auto sm:block">
						<table class="w-full text-left text-xs">
							<thead>
								<tr class="border-b border-border text-fg-muted">
									<th class="pb-2 pr-3 font-medium">User</th>
									<th class="pb-2 pr-3 text-right font-medium">
										{importReport.dryRun ? 'Would Import' : 'Imported'}
									</th>
									<th class="pb-2 pr-3 text-right font-medium">
										{importReport.dryRun ? 'Would Upgrade' : 'Upgraded'}
									</th>
									<th class="pb-2 pr-3 text-right font-medium">Already Imported</th>
									<th class="pb-2 pr-3 text-right font-medium">Matched Existing</th>
									<th class="pb-2 text-right font-medium">Skipped</th>
								</tr>
							</thead>
							<tbody class="divide-y divide-border/60">
								{#each reportUsers as user (user.userId)}
									<tr>
										<td class="py-2 pr-3 font-medium text-fg-primary">{user.username}</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-primary">
											{user.playsImported.toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-accent-hi">
											{(user.playsUpgraded ?? 0).toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-secondary">
											{user.playsSkippedExactDuplicate.toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-secondary">
											{user.playsSkippedSemanticDuplicate.toLocaleString()}
										</td>
										<td class="py-2 text-right font-mono tabular-nums text-fg-secondary">
											{userSkippedTotal(user).toLocaleString()}
										</td>
									</tr>
								{/each}
							</tbody>
						</table>
					</div>
					<div class="flex flex-col gap-2 sm:hidden">
						{#each reportUsers as user (user.userId)}
							<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 p-3 text-xs">
								<span class="font-medium text-fg-primary">{user.username}</span>
								<div class="grid grid-cols-2 gap-x-4 gap-y-1 text-fg-muted">
									<span>
										{importReport.dryRun ? 'Would import' : 'Imported'}:
										<span class="font-mono font-semibold text-fg-primary tabular-nums">
											{user.playsImported.toLocaleString()}
										</span>
									</span>
									<span>
										{importReport.dryRun ? 'Would upgrade' : 'Upgraded'}:
										<span class="font-mono text-accent-hi tabular-nums">
											{(user.playsUpgraded ?? 0).toLocaleString()}
										</span>
									</span>
									<span>
										Already imported:
										<span class="font-mono text-fg-secondary tabular-nums">
											{user.playsSkippedExactDuplicate.toLocaleString()}
										</span>
									</span>
									<span>
										Matched existing:
										<span class="font-mono text-fg-secondary tabular-nums">
											{user.playsSkippedSemanticDuplicate.toLocaleString()}
										</span>
									</span>
								</div>
							</div>
						{/each}
					</div>
				</div>
			{/if}

			<ImportWarningsSection
				id="jellystat-import-warnings-list"
				warnings={importReport.warnings}
				bind:open={warningsOpen}
			/>
		</div>
	{/if}

	<ImportCollapsibleSection
		id="jellystat-cli-tips"
		label="Large backup & CLI tips"
		bordered
		bind:open={cliTipsOpen}
	>
		<div class="flex min-w-0 flex-col gap-3 pt-3 text-xs text-fg-muted">
			<ImportCliCommandTip command={JELLYSTAT_CLI_IMPORT_COMMAND} copyLabel="Copy CLI command">
				{#snippet description()}
					Import directly on the Miru host using the CLI (supports <span class="font-mono">.jsonl</span>, legacy <span class="font-mono">.json</span>, and <span class="font-mono">.gz</span> with no browser upload limit):
				{/snippet}
			</ImportCliCommandTip>
		</div>
	</ImportCollapsibleSection>
</section>
