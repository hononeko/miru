<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import FileJson from '@lucide/svelte/icons/file-json';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import Info from '@lucide/svelte/icons/info';
	import Search from '@lucide/svelte/icons/search';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import { MiruApiError } from '$api/client';
	import type {
		AdminServerStatusDto,
		SparseNativePlayCountResponse,
		StreamystatsImportJobResponse,
		StreamystatsImportProgress,
		StreamystatsImportReport,
		StreamystatsInspectResponse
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
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import {
		cancelStreamystatsImportJob,
		deleteStagedStreamystatsUpload,
		inspectStreamystatsUpload,
		pollStreamystatsImportJob,
		startStreamystatsImportJob,
		streamystatsImportTooLargeMessage,
		uploadStreamystatsInChunks,
		validateStreamystatsImportFile,
		type StreamystatsUploadProgress
	} from '$lib/streamystatsUpload';
	import { fetchServerSparseNativePlayCount } from '$lib/tautulliUpload';

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onImportCompleted?: () => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	}

	let { servers, onImportCompleted, onActivityChange }: Props = $props();

	const jobController = new AsyncImportController();

	let selectedImportFile = $state<File | null>(null);
	let dropZoneActive = $state(false);
	let selectedImportServerId = $state<string>('');
	let includeInferred = $state(false);
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);
	let warningsOpen = $state(false);
	let cliTipsOpen = $state(false);
	let importFileInvalid = $state(false);

	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let inspectResult = $state.raw<StreamystatsInspectResponse | null>(null);
	let inspecting = $state(false);
	let cancelling = $state(false);
	let uploadProgress = $state<StreamystatsUploadProgress | null>(null);
	let importJobProgress = $state<StreamystatsImportProgress | null>(null);
	let importReport = $state.raw<StreamystatsImportReport | null>(null);
	let reportOptionsSignature = $state<string | null>(null);

	const sparseCountQuery = createMiruQuery<SparseNativePlayCountResponse>(() => {
		const targetId = selectedImportServerId;
		return {
			key: targetId ? queryKeys.adminImportServerSparseCount(targetId) : null,
			enabled: Boolean(targetId),
			keepPreviousData: false,
			clearOnError: true,
			cache: false,
			fetcher: (signal) => fetchServerSparseNativePlayCount(targetId, signal)
		};
	});

	const sparseNativePlayCount = $derived(sparseCountQuery.data?.sparseNativePlayCount ?? 0);

	const importSubmitting = $derived(jobController.submitting || inspecting || cancelling);
	const activeRunDryRun = $derived(jobController.activeRunDryRun);
	const importError = $derived(jobController.error);
	const cancelledNotice = $derived(jobController.cancelledNotice);

	const jellyfinImportServers = $derived(
		servers.filter((srv) => srv.serverType.toLowerCase() === 'jellyfin' && Boolean(srv.id))
	);

	const importTargetServerOptions = $derived(
		jellyfinImportServers.map((srv) => ({
			value: srv.id!,
			label: `${formatDisambiguatedServerName(srv, jellyfinImportServers)}${srv.configured ? '' : ' (Disconnected)'}`
		}))
	);

	const cliCommand = $derived.by(() => {
		const parts = ['miru import streamystats --file /path/to/streamystats-backup.json'];
		if (selectedImportServerId) {
			parts.push(`--server ${selectedImportServerId}`);
		}
		if (includeInferred) {
			parts.push('--include-inferred');
		}
		return parts.join(' ');
	});

	const currentOptionsSignature = $derived(
		`${selectedImportServerId}|${includeInferred}|${upgradeSparsePlays}|${deduplicateExistingPlays}|${
			selectedImportFile?.name ?? ''
		}`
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
		if (includeInferred) notes.push('include inferred');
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

	const activeProgressPercent = $derived.by((): number | null => {
		if (uploadProgress) return uploadProgress.percent;
		if (
			importJobProgress?.phase === 'IMPORTING_HISTORY' &&
			importJobProgress.totalRows != null &&
			importJobProgress.totalRows > 0
		) {
			return Math.min(
				100,
				Math.round(((importJobProgress.rowsRead ?? 0) / importJobProgress.totalRows) * 100)
			);
		}
		return null;
	});

	const matchedSuggestedServer = $derived(
		inspectResult?.suggestedMiruServerId
			? jellyfinImportServers.find((s) => s.id === inspectResult?.suggestedMiruServerId) ?? null
			: null
	);

	const activeSparseCount = $derived.by(() => {
		const fromInspect = inspectResult?.miruServers?.find(
			(s) => s.id === selectedImportServerId
		)?.sparseNativePlayCount;
		return fromInspect ?? sparseNativePlayCount;
	});

	$effect(() => {
		onActivityChange?.(importSubmitting || stagedUploadId !== null);
	});

	$effect(() => {
		if (jellyfinImportServers.length <= 1) {
			selectedImportServerId = jellyfinImportServers[0]?.id ?? '';
			return;
		}
		if (!jellyfinImportServers.some((srv) => srv.id === selectedImportServerId)) {
			selectedImportServerId =
				inspectResult?.suggestedMiruServerId &&
				jellyfinImportServers.some((s) => s.id === inspectResult?.suggestedMiruServerId)
					? inspectResult.suggestedMiruServerId
					: (jellyfinImportServers[0]?.id ?? '');
		}
	});

	function resolveServerLabel(serverId: string): string {
		const matched = servers.find((srv) => srv.id === serverId);
		return matched ? formatDisambiguatedServerName(matched, servers) : serverId;
	}

	function clearStagedUpload(targetUploadId: string | null = stagedUploadId): Promise<void> {
		if (!targetUploadId) {
			return Promise.resolve();
		}
		if (stagedUploadId === targetUploadId) {
			stagedUploadId = null;
			stagedUploadFile = null;
		}
		return deleteStagedStreamystatsUpload(targetUploadId);
	}

	function applySelectedFile(nextFile: File | null) {
		if (importSubmitting) return;
		if (nextFile !== stagedUploadFile) {
			void clearStagedUpload();
			inspectResult = null;
		}
		if (nextFile !== selectedImportFile) {
			importReport = null;
			reportOptionsSignature = null;
		}
		jobController.cancelledNotice = null;
		selectedImportFile = nextFile;
		uploadProgress = null;
		importJobProgress = null;
		const validationError = nextFile ? validateStreamystatsImportFile(nextFile) : null;
		importFileInvalid = validationError !== null;
		jobController.error = validationError;
	}

	function handleFileChange(e: Event) {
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

	async function ensureStagedUpload(file: File, signal: AbortSignal): Promise<string> {
		if (stagedUploadId !== null && stagedUploadFile === file) {
			return stagedUploadId;
		}
		await clearStagedUpload();
		const staged = await uploadStreamystatsInChunks({
			file,
			onProgress: (progress) => {
				uploadProgress = progress;
			},
			signal
		});
		stagedUploadId = staged.uploadId;
		stagedUploadFile = file;
		uploadProgress = null;
		return staged.uploadId;
	}

	async function runInspect() {
		if (!selectedImportFile || importFileInvalid || importSubmitting) return;
		const controller = jobController.beginRun(true);
		inspecting = true;
		uploadProgress = null;
		try {
			const uploadId = await ensureStagedUpload(selectedImportFile, controller.signal);
			const result = await inspectStreamystatsUpload(uploadId, controller.signal);
			inspectResult = result;
			if (
				result.suggestedMiruServerId &&
				jellyfinImportServers.some((s) => s.id === result.suggestedMiruServerId)
			) {
				selectedImportServerId = result.suggestedMiruServerId;
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				jobController.error = null;
			} else if (err instanceof MiruApiError) {
				if (err.status === 404 || err.status === 413 || err.status === 400) {
					void clearStagedUpload();
				}
				jobController.error =
					err.status === 413 && err.title !== 'Payload Too Large'
						? streamystatsImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				jobController.error = 'Failed to inspect Streamystats backup.';
			}
		} finally {
			inspecting = false;
			jobController.finishRun(controller);
			uploadProgress = null;
		}
	}

	async function startOrReuploadJob(
		file: File,
		dryRun: boolean,
		signal: AbortSignal
	): Promise<StreamystatsImportJobResponse> {
		const targetServerId = selectedImportServerId || null;
		const body = {
			dryRun,
			serverId: targetServerId,
			includeInferred,
			upgradeSparsePlays,
			deduplicateExistingPlays
		};
		const alreadyStaged = stagedUploadId !== null && stagedUploadFile === file;
		const uploadId = await ensureStagedUpload(file, signal);
		try {
			return await startStreamystatsImportJob({ uploadId, body, signal });
		} catch (err) {
			if (alreadyStaged && err instanceof MiruApiError && err.status === 404) {
				await clearStagedUpload();
				const freshId = await ensureStagedUpload(file, signal);
				return startStreamystatsImportJob({ uploadId: freshId, body, signal });
			}
			throw err;
		}
	}

	async function runImport(dryRun: boolean) {
		if (!selectedImportFile) return;
		const validationError = validateStreamystatsImportFile(selectedImportFile);
		if (validationError) {
			importFileInvalid = true;
			jobController.error = validationError;
			return;
		}

		const optionsSig = currentOptionsSignature;
		const controller = jobController.beginRun(dryRun);
		warningsOpen = false;
		uploadProgress = null;
		importJobProgress = null;

		let stage: 'upload' | 'poll' = 'upload';
		try {
			const job = await startOrReuploadJob(selectedImportFile, dryRun, controller.signal);
			if (controller.signal.aborted) {
				void cancelStreamystatsImportJob(job.jobId);
				return;
			}
			jobController.activeJobId = job.jobId;
			stage = 'poll';
			importJobProgress = job.progress;

			const completed = await pollStreamystatsImportJob({
				jobId: job.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					importJobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			reportOptionsSignature = optionsSig;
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
						? streamystatsImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				jobController.error =
					stage === 'poll'
						? 'Lost connection while monitoring the Streamystats import. It may still be finishing on the server.'
						: 'Upload failed before Miru responded. The backup may exceed the upload limit, or the connection was interrupted.';
			}
		} finally {
			jobController.finishRun(controller);
			uploadProgress = null;
			importJobProgress = null;
		}
	}

	async function cancelImport() {
		if (cancelling) return;
		const activeJobId = jobController.activeJobId;
		const uploadIdToClear = stagedUploadId;
		const wasDryRun = jobController.activeRunDryRun === true;
		const importedSoFar = importJobProgress?.historyImported ?? 0;
		cancelling = true;
		try {
			jobController.abort();
			if (activeJobId) {
				await cancelStreamystatsImportJob(activeJobId);
			}
			await clearStagedUpload(uploadIdToClear);
			jobController.cancelledNotice = wasDryRun
				? 'Streamystats preview cancelled.'
				: importedSoFar > 0
					? `Import cancelled after saving ${importedSoFar.toLocaleString()} play${importedSoFar === 1 ? '' : 's'}. Re-running skips already imported plays automatically.`
					: 'Upload and import cancelled.';
			if (!wasDryRun && importedSoFar > 0) {
				void sparseCountQuery.refetch();
				await onImportCompleted?.();
			}
		} finally {
			cancelling = false;
		}
	}

	function formatUploadStatusText(progress: StreamystatsUploadProgress): string {
		const pct = progress.percent !== null ? ` ${progress.percent}%` : '';
		if (progress.phase === 'compressing') {
			return `Compressing backup JSON…${pct}`;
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

	function formatJobStatusText(progress: StreamystatsImportProgress): string {
		switch (progress.phase) {
			case 'OPENING':
				return 'Opening Streamystats backup…';
			case 'INSPECTING':
				return 'Inspecting backup metadata…';
			case 'READING_USERS':
				return 'Reading Streamystats users…';
			case 'IMPORTING_HISTORY': {
				const totalSuffix =
					progress.totalRows != null && progress.totalRows > 0
						? ` / ${progress.totalRows.toLocaleString()}`
						: '';
				const upgradedSuffix =
					(progress.historyUpgraded ?? 0) > 0
						? ` · ${(progress.historyUpgraded ?? 0).toLocaleString()} upgraded`
						: '';
				const base =
					`Importing sessions… ${(progress.rowsRead ?? 0).toLocaleString()}${totalSuffix} read` +
					` · ${(progress.historyImported ?? 0).toLocaleString()} imported` +
					upgradedSuffix +
					` · ${(progress.historySkippedDuplicate ?? 0).toLocaleString()} duplicates`;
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

<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0">
			<div class="flex items-center gap-2">
				<FileJson class="h-4 w-4 shrink-0 text-fg-secondary" />
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					Import from Streamystats
				</h2>
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Upload a Streamystats <span class="font-mono">streamystats-backup-*.json</span> (or <span class="font-mono">.json.gz</span>) export from <span class="font-mono">/api/export/[serverId]</span>. Streamed in bounded memory — safe for 500+ MiB exports and safe to re-run.
			</p>
		</div>
	</div>

	<div class="flex flex-col divide-y divide-border">
		<!-- File dropzone -->
		<div class="px-4 py-4">
			<div
				role="region"
				aria-label="Streamystats backup file dropzone"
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
						<span>Choose .json / .gz</span>
						<input
							type="file"
							accept=".json,.gz"
							disabled={importSubmitting}
							onchange={handleFileChange}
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
									· Staged on server
								{/if}
							</p>
						</div>
					{:else}
						<span class="text-xs text-fg-muted">
							No backup selected — choose or drop <span class="font-mono">streamystats-backup.json</span> here
						</span>
					{/if}
				</div>
				{#if selectedImportFile && !importFileInvalid}
					<Button
						variant="outline"
						size="sm"
						disabled={importSubmitting}
						onclick={() => void runInspect()}
					>
						<Search class="h-3.5 w-3.5" />
						{inspecting ? 'Inspecting…' : 'Inspect Backup'}
					</Button>
				{/if}
			</div>
		</div>

		<!-- Inspection summary -->
		{#if inspectResult}
			<div class="flex flex-col gap-2.5 bg-elevated/30 px-4 py-3 text-xs">
				<div class="flex flex-wrap items-center gap-2">
					<StatusBadge tone="accent">Backup inspected</StatusBadge>
					{#if inspectResult.server.name}
						<span class="font-medium text-fg-primary">{inspectResult.server.name}</span>
					{/if}
					{#if inspectResult.server.jellyfinSystemId}
						<span class="font-mono text-fg-muted">
							System ID: {inspectResult.server.jellyfinSystemId}
						</span>
					{/if}
					{#if matchedSuggestedServer}
						<span class="text-fg-secondary">
							→ Matched <span class="font-semibold text-fg-primary">{formatDisambiguatedServerName(matchedSuggestedServer, jellyfinImportServers)}</span>
						</span>
					{/if}
				</div>

				<div class="grid grid-cols-2 gap-3 sm:grid-cols-4">
					<div>
						<p class="text-fg-muted">Sessions</p>
						<p class="mt-0.5 font-mono font-semibold text-fg-primary tabular-nums">
							{(inspectResult.totalSessionsScanned ?? 0).toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-fg-muted">Users</p>
						<p class="mt-0.5 font-mono font-semibold text-fg-primary tabular-nums">
							{(inspectResult.userCount ?? 0).toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-fg-muted">Inferred Plays</p>
						<p class="mt-0.5 font-mono font-semibold text-fg-primary tabular-nums">
							{(inspectResult.inferredPlayCount ?? 0).toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-fg-muted">Retired Merges</p>
						<p class="mt-0.5 font-mono font-semibold text-fg-primary tabular-nums">
							{(inspectResult.retiredMergedUsersCount ?? 0).toLocaleString()}
						</p>
					</div>
				</div>

				{#if (inspectResult.retiredMergedUsersCount ?? 0) > 0}
					<div class="flex items-start gap-2 rounded-lg bg-warning-soft/55 px-3 py-2 text-fg-secondary">
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
						<p class="text-pretty">
							This backup contains <span class="font-mono font-semibold text-fg-primary tabular-nums">{(inspectResult.retiredMergedUsersCount ?? 0).toLocaleString()}</span> retired merged user{(inspectResult.retiredMergedUsersCount ?? 0) === 1 ? '' : 's'}. Miru does <span class="font-semibold text-fg-primary">not</span> merge or modify Miru accounts automatically — plays use Streamystats' remapped user IDs non-destructively.
						</p>
					</div>
				{/if}
			</div>
		{/if}

		<!-- Target Jellyfin Server -->
		{#if jellyfinImportServers.length > 1}
			<div class="flex flex-col gap-1.5 bg-elevated/35 px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<label for="streamystats-target-server" class="font-heading text-xs font-semibold text-fg-primary">
						Target Jellyfin Server
					</label>
					<p class="mt-0.5 text-xs text-fg-muted">
						Auto-matched by <span class="font-mono">jellyfinSystemId</span> when possible.
					</p>
				</div>
				<div class="w-full shrink-0 sm:w-72">
					<Select
						id="streamystats-target-server"
						options={importTargetServerOptions}
						bind:value={selectedImportServerId}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		{:else if jellyfinImportServers.length === 0}
			<div class="flex items-start gap-2 bg-elevated/45 px-4 py-2.5 text-xs text-fg-secondary">
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					No Jellyfin server is connected yet — Miru will create an offline historical Jellyfin server record for this import, or connect your Jellyfin server first under <span class="font-medium text-fg-primary">Servers</span>.
				</p>
			</div>
		{/if}

		{#if activeSparseCount > 0 && upgradeSparsePlays}
			<div class="flex items-start gap-2 bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
				<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
				<p class="text-pretty">
					<span class="font-mono font-semibold text-fg-primary tabular-nums">{activeSparseCount.toLocaleString()}</span>
					basic Jellyfin history row{activeSparseCount === 1 ? '' : 's'} on this server will be upgraded in place with measured Streamystats telemetry when matching plays are found.
				</p>
			</div>
		{/if}

		<!-- Primary inferred guardrail switch (always visible, default OFF) -->
		<div class="flex items-start justify-between gap-3 px-4 py-3">
			<div class="min-w-0">
				<label for="streamystats-include-inferred" class="font-heading text-xs font-semibold text-fg-primary">
					Include inferred plays
				</label>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Off by default. Streamystats synthesizes <span class="font-mono">isInferred</span> rows from Jellyfin played flags without measured duration; if enabled, they are stored as sparse plays that never upgrade or outrank measured history.
				</p>
			</div>
			<Switch
				id="streamystats-include-inferred"
				bind:checked={includeInferred}
				disabled={importSubmitting}
			/>
		</div>

		<!-- Collapsible Import options -->
		<ImportCollapsibleSection
			id="streamystats-import-options"
			label={`Import options${activeOptionsSummary}`}
			bind:open={optionsOpen}
		>
			<div class="flex flex-col gap-3 pt-3">
				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="streamystats-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
							Upgrade basic server history plays
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Replace matching sparse <span class="font-mono">jellyfin-native:</span> rows in place with measured Streamystats session telemetry.
						</p>
					</div>
					<Switch
						id="streamystats-upgrade-sparse"
						bind:checked={upgradeSparsePlays}
						disabled={importSubmitting}
					/>
				</div>

				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="streamystats-dedup-existing" class="font-heading text-xs font-semibold text-fg-primary">
							Skip plays already in Miru
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Skip plays that overlap live Miru tracking or linked cross-server watch history.
						</p>
					</div>
					<Switch
						id="streamystats-dedup-existing"
						bind:checked={deduplicateExistingPlays}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		</ImportCollapsibleSection>

		<!-- Action bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="text-xs text-fg-muted text-pretty">
				Run a dry-run preview first to verify server matching, inferred skips, and per-user counts.
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if importSubmitting}
					<Button variant="outline" size="md" disabled={cancelling} onclick={() => void cancelImport()}>
						<X class="h-3.5 w-3.5" />
						{cancelling ? 'Cancelling…' : 'Cancel'}
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runImport(true)}
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === true && !inspecting ? 'Previewing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runImport(false)}
				>
					<Upload class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === false ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	</div>

	{#if importSubmitting && (uploadProgress || importJobProgress || inspecting)}
		<ImportProgressBar
			ariaLabel="Streamystats import progress"
			value={activeProgressPercent}
			ratio={activeProgressPercent !== null ? activeProgressPercent / 100 : null}
		>
			{#snippet status()}
				{#if uploadProgress}
					{formatUploadStatusText(uploadProgress)}
				{:else if inspecting}
					Inspecting Streamystats backup…
				{:else if importJobProgress}
					{formatJobStatusText(importJobProgress)}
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
		<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<StatusBadge tone={importReport.dryRun ? 'accent' : 'success'}>
						{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
					</StatusBadge>
					<span class="text-xs text-fg-secondary">
						Server: {resolveServerLabel(importReport.serverId)}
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

			{#if (importReport.retiredMergedUsersCount ?? 0) > 0}
				<div class="flex items-start gap-2 rounded-lg bg-warning-soft/55 px-3 py-2 text-xs text-fg-secondary">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
					<p class="text-pretty">
						Streamystats reported <span class="font-mono font-semibold text-fg-primary tabular-nums">{(importReport.retiredMergedUsersCount ?? 0).toLocaleString()}</span> retired merged user{(importReport.retiredMergedUsersCount ?? 0) === 1 ? '' : 's'}. Existing Miru accounts and logins were left untouched.
					</p>
				</div>
			{/if}

			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-5">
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
					<p class="text-xs font-medium text-fg-muted">Inferred Skipped</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{(importReport.inferredPlaysSkipped ?? 0).toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Duplicates</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{importReport.historySkippedDuplicate.toLocaleString()}
					</p>
				</div>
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
						<p class="text-xs font-medium text-fg-muted">Unsupported</p>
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

			{#if (importReport.userSummaries?.length ?? 0) > 0}
				<div class="overflow-x-auto rounded-lg border border-border">
					<table class="w-full text-left text-xs">
						<caption class="sr-only">Per-user Streamystats import summary</caption>
						<thead class="border-b border-border bg-elevated/45 text-fg-muted">
							<tr>
								<th scope="col" class="px-3 py-2 font-medium">User</th>
								<th scope="col" class="px-3 py-2 text-right font-medium">Read</th>
								<th scope="col" class="px-3 py-2 text-right font-medium">
									{importReport.dryRun ? 'Would Import' : 'Imported'}
								</th>
								<th scope="col" class="px-3 py-2 text-right font-medium">Upgraded</th>
								<th scope="col" class="px-3 py-2 text-right font-medium">Duplicates</th>
							</tr>
						</thead>
						<tbody class="divide-y divide-border">
							{#each importReport.userSummaries ?? [] as user (user.userId)}
								<tr>
									<td class="px-3 py-2 font-medium text-fg-primary">{user.username}</td>
									<td class="px-3 py-2 text-right font-mono tabular-nums text-fg-secondary">
										{(user.playsRead ?? 0).toLocaleString()}
									</td>
									<td class="px-3 py-2 text-right font-mono tabular-nums text-fg-primary">
										{(user.playsImported ?? 0).toLocaleString()}
									</td>
									<td class="px-3 py-2 text-right font-mono tabular-nums text-accent-hi">
										{(user.playsUpgraded ?? 0).toLocaleString()}
									</td>
									<td class="px-3 py-2 text-right font-mono tabular-nums text-fg-secondary">
										{((user.playsSkippedExactDuplicate ?? 0) + (user.playsSkippedSemanticDuplicate ?? 0)).toLocaleString()}
									</td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			{/if}

			<ImportWarningsSection
				id="streamystats-warnings-list"
				warnings={importReport.warnings ?? []}
				bind:open={warningsOpen}
			/>
		</div>
	{/if}

	<ImportCollapsibleSection
		id="streamystats-cli-tips"
		label="CLI import tips"
		bordered
		bind:open={cliTipsOpen}
	>
		<div class="flex min-w-0 flex-col gap-3 pt-3 text-xs text-fg-muted">
			<ImportCliCommandTip command={cliCommand} copyLabel="Copy CLI command">
				{#snippet description()}
					Or import large Streamystats exports directly on the Miru host (supports <span class="font-mono">.json</span> and <span class="font-mono">.json.gz</span>):
				{/snippet}
			</ImportCliCommandTip>
		</div>
	</ImportCollapsibleSection>
</section>
