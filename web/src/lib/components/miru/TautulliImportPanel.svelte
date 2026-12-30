<script lang="ts">
	import { onDestroy } from 'svelte';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import Globe from '@lucide/svelte/icons/globe';
	import Info from '@lucide/svelte/icons/info';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import {
		MiruApiError,
		tautulliImportTooLargeMessage,
		validateTautulliImportFile
	} from '$api/client';
	import type {
		AdminServerStatusDto,
		TautulliImportJobResponse,
		TautulliImportProgress,
		TautulliImportResponse
	} from '$api/types';
	import ImportCliCommandTip from '$components/miru/imports/ImportCliCommandTip.svelte';
	import ImportCollapsibleSection from '$components/miru/imports/ImportCollapsibleSection.svelte';
	import ImportFileDropzone from '$components/miru/imports/ImportFileDropzone.svelte';
	import ImportProgressBar from '$components/miru/imports/ImportProgressBar.svelte';
	import ImportWarningsSection from '$components/miru/imports/ImportWarningsSection.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
	import { cn } from '$lib/utils';
	import { modalBanner } from '$lib/motion';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import {
		cancelTautulliImportJob,
		deleteStagedTautulliUpload,
		fetchServerSparseNativePlayCount,
		pollTautulliImportJob,
		startTautulliApiImportJob,
		startTautulliImportJob,
		uploadTautulliInChunks,
		type TautulliUploadProgress
	} from '$lib/tautulliUpload';
	import { formatBytes } from '$lib/format/numbers';

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onImportCompleted?: () => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	}

	let { servers, onImportCompleted, onActivityChange }: Props = $props();

	const TAUTULLI_SLIM_DB_COMMAND =
		`sqlite3 tautulli-slim.db "ATTACH 'tautulli.db' AS src; CREATE TABLE users AS SELECT * FROM src.users; CREATE TABLE session_history AS SELECT * FROM src.session_history; CREATE TABLE session_history_metadata AS SELECT id, rating_key, title, parent_title, grandparent_title, parent_media_index, media_index, full_title, year, thumb, duration FROM src.session_history_metadata; CREATE TABLE session_history_media_info AS SELECT * FROM src.session_history_media_info;"`;
	const TAUTULLI_CLI_IMPORT_COMMAND = 'miru import tautulli --file /path/to/tautulli.db';

	type TautulliImportMode = 'sqlite' | 'api';

	const jobController = new AsyncImportController();
	let importMode = $state<TautulliImportMode>('sqlite');
	let tautulliBaseUrl = $state('');
	let tautulliApiKey = $state('');
	let showApiKey = $state(false);

	let selectedImportFile = $state<File | null>(null);
	let selectedImportServerId = $state<string>('');
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);
	let sparseNativePlayCount = $state<number>(0);
	let sparseCountRefreshNonce = $state(0);
	let importReport = $state.raw<TautulliImportResponse | null>(null);
	let reportOptionsSignature = $state<string | null>(null);
	let warningsOpen = $state(false);
	let largeDbTipsOpen = $state(false);
	let importFileInvalid = $state(false);
	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let cancelling = $state(false);
	let uploadProgress = $state<TautulliUploadProgress | null>(null);
	let importJobProgress = $state<TautulliImportProgress | null>(null);

	const importSubmitting = $derived(jobController.submitting || cancelling);
	const activeRunDryRun = $derived(jobController.activeRunDryRun);
	const importError = $derived(jobController.error);
	const cancelledNotice = $derived(jobController.cancelledNotice);

	const importModeOptions = $derived<SegmentOption<TautulliImportMode>[]>([
		{ value: 'sqlite', label: 'SQLite File', disabled: importSubmitting },
		{ value: 'api', label: 'Live Tautulli API', disabled: importSubmitting }
	]);

	const activeProgressPercent = $derived.by((): number | null => {
		if (uploadProgress) return uploadProgress.percent;
		if (
			importJobProgress?.phase === 'IMPORTING_HISTORY' &&
			importJobProgress.totalRows != null &&
			importJobProgress.totalRows > 0
		) {
			return Math.min(100, Math.round((importJobProgress.rowsRead / importJobProgress.totalRows) * 100));
		}
		return null;
	});

	const plexImportServers = $derived(
		servers.filter((srv) => srv.serverType.toLowerCase() === 'plex' && Boolean(srv.id))
	);

	const currentOptionsSignature = $derived(
		`${importMode}|${selectedImportServerId}|${upgradeSparsePlays}|${deduplicateExistingPlays}|${
			importMode === 'api' ? tautulliBaseUrl.trim() : (selectedImportFile?.name ?? '')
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
		if (!upgradeSparsePlays) notes.push('sparse upgrade off');
		if (!deduplicateExistingPlays) notes.push('dedup off');
		return notes.length > 0 ? ` (${notes.join(', ')})` : '';
	});

	const canRunSqliteImport = $derived(
		selectedImportFile !== null &&
			!importFileInvalid &&
			!importSubmitting &&
			(plexImportServers.length <= 1 || Boolean(selectedImportServerId))
	);

	const canRunApiImport = $derived(
		Boolean(tautulliBaseUrl.trim()) &&
			Boolean(tautulliApiKey.trim()) &&
			!importSubmitting &&
			(plexImportServers.length <= 1 || Boolean(selectedImportServerId))
	);

	const canRunCurrentMode = $derived(importMode === 'api' ? canRunApiImport : canRunSqliteImport);

	const importTargetServerOptions = $derived(
		plexImportServers.map((srv) => ({
			value: srv.id!,
			label: `${formatDisambiguatedServerName(srv, plexImportServers)}${srv.configured ? '' : ' (Disconnected)'}`
		}))
	);

	$effect(() => {
		onActivityChange?.(importSubmitting || stagedUploadId !== null);
	});

	$effect(() => {
		if (plexImportServers.length <= 1) {
			selectedImportServerId = plexImportServers[0]?.id ?? '';
			return;
		}
		if (!plexImportServers.some((srv) => srv.id === selectedImportServerId)) {
			selectedImportServerId = plexImportServers[0]?.id ?? '';
		}
	});

	$effect(() => {
		const targetId = selectedImportServerId;
		void sparseCountRefreshNonce;
		if (!targetId) {
			sparseNativePlayCount = 0;
			return;
		}
		const controller = new AbortController();
		void fetchServerSparseNativePlayCount(targetId, controller.signal)
			.then((res) => {
				if (!controller.signal.aborted) {
					sparseNativePlayCount = res.sparseNativePlayCount;
				}
			})
			.catch(() => {
				if (!controller.signal.aborted) {
					sparseNativePlayCount = 0;
				}
			});
		return () => controller.abort();
	});

	function resolveImportReportServerLabel(serverId: string): string {
		const matched = servers.find((srv) => srv.id === serverId);
		if (!matched) return serverId;
		return formatDisambiguatedServerName(matched, servers);
	}

	function clearStagedUpload(targetUploadId: string | null = stagedUploadId): Promise<void> {
		if (!targetUploadId) {
			return Promise.resolve();
		}
		if (stagedUploadId === targetUploadId) {
			stagedUploadId = null;
			stagedUploadFile = null;
		}
		return deleteStagedTautulliUpload(targetUploadId);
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
		const validationError = selectedImportFile ? validateTautulliImportFile(selectedImportFile) : null;
		importFileInvalid = validationError !== null;
		jobController.error = validationError;
	}

	function switchImportMode(nextMode: TautulliImportMode) {
		if (importSubmitting || nextMode === importMode) return;
		if (importMode === 'api') {
			tautulliApiKey = '';
			showApiKey = false;
		} else {
			void clearStagedUpload();
		}
		importMode = nextMode;
		jobController.error = null;
		jobController.cancelledNotice = null;
		importReport = null;
		reportOptionsSignature = null;
		warningsOpen = false;
	}

	async function cancelTautulliImport() {
		if (cancelling) return;
		const activeJobId = jobController.activeJobId;
		const uploadIdToClear = stagedUploadId;
		const wasDryRun = jobController.activeRunDryRun === true;
		const importedSoFar = importJobProgress?.historyImported ?? 0;
		const modeAtCancel = importMode;
		cancelling = true;
		try {
			jobController.abort();
			if (activeJobId) {
				await cancelTautulliImportJob(activeJobId);
			}
			if (modeAtCancel === 'sqlite') {
				await clearStagedUpload(uploadIdToClear);
			}
			jobController.cancelledNotice = wasDryRun
				? 'Dry-run preview cancelled.'
				: importedSoFar > 0
					? `Import cancelled after saving ${importedSoFar.toLocaleString()} play${importedSoFar === 1 ? '' : 's'}. Re-running skips already imported plays automatically.`
					: modeAtCancel === 'api'
						? 'Import cancelled. Re-running skips any plays already saved.'
						: 'Upload and import cancelled.';
			if (!wasDryRun && importedSoFar > 0) {
				sparseCountRefreshNonce += 1;
				await onImportCompleted?.();
			}
		} finally {
			cancelling = false;
		}
	}

	async function runTautulliApiImport(dryRun: boolean) {
		if (!canRunApiImport) return;
		const trimmedUrl = tautulliBaseUrl.trim();
		const trimmedKey = tautulliApiKey.trim();
		const targetServerId = plexImportServers.length > 1 ? selectedImportServerId || null : null;
		const optionsSig = currentOptionsSignature;

		const controller = jobController.beginRun(dryRun);
		warningsOpen = false;
		uploadProgress = null;
		importJobProgress = {
			phase: 'CONNECTING',
			rowsRead: 0,
			historyImported: 0,
			historySkippedDuplicate: 0,
			malformedRows: 0
		};

		let stage: 'start' | 'poll' = 'start';
		try {
			const job = await startTautulliApiImportJob(
				{
					baseUrl: trimmedUrl,
					apiKey: trimmedKey,
					dryRun,
					serverId: targetServerId,
					upgradeSparsePlays,
					deduplicateExistingPlays
				},
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelTautulliImportJob(job.jobId);
				return;
			}
			jobController.activeJobId = job.jobId;
			stage = 'poll';
			importJobProgress = job.progress;

			const completed = await pollTautulliImportJob({
				jobId: job.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					importJobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			reportOptionsSignature = optionsSig;
			if (!dryRun) {
				sparseCountRefreshNonce += 1;
				await onImportCompleted?.();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				jobController.error = null;
			} else if (err instanceof MiruApiError) {
				jobController.error = err.detail;
			} else {
				jobController.error =
					stage === 'poll'
						? 'Lost connection while monitoring the Tautulli import. The import may still be finishing on the server.'
						: 'Could not start the live Tautulli import. Verify the URL and network connectivity.';
			}
		} finally {
			jobController.finishRun(controller);
			uploadProgress = null;
			importJobProgress = null;
		}
	}

	function handleApiFormSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (canRunApiImport) {
			void runTautulliApiImport(true);
		}
	}

	async function ensureStagedUpload(file: File, signal: AbortSignal): Promise<string> {
		if (stagedUploadId !== null && stagedUploadFile === file) {
			return stagedUploadId;
		}
		clearStagedUpload();
		const staged = await uploadTautulliInChunks({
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

	async function startOrReuploadJob(
		file: File,
		dryRun: boolean,
		signal: AbortSignal
	): Promise<TautulliImportJobResponse> {
		const targetServerId = plexImportServers.length > 1 ? selectedImportServerId || null : null;
		const alreadyStaged = stagedUploadId !== null && stagedUploadFile === file;
		const uploadId = await ensureStagedUpload(file, signal);
		try {
			return await startTautulliImportJob({
				uploadId,
				dryRun,
				serverId: targetServerId,
				upgradeSparsePlays,
				deduplicateExistingPlays,
				signal
			});
		} catch (err) {
			if (alreadyStaged && err instanceof MiruApiError && err.status === 404) {
				clearStagedUpload();
				const freshId = await ensureStagedUpload(file, signal);
				return startTautulliImportJob({
					uploadId: freshId,
					dryRun,
					serverId: targetServerId,
					upgradeSparsePlays,
					deduplicateExistingPlays,
					signal
				});
			}
			throw err;
		}
	}

	async function runTautulliImport(dryRun: boolean) {
		if (!selectedImportFile) return;
		const validationError = validateTautulliImportFile(selectedImportFile);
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
				void cancelTautulliImportJob(job.jobId);
				return;
			}
			jobController.activeJobId = job.jobId;
			stage = 'poll';
			importJobProgress = job.progress;
			const completed = await pollTautulliImportJob({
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
				sparseCountRefreshNonce += 1;
				await onImportCompleted?.();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				jobController.error = null;
			} else if (err instanceof MiruApiError) {
				if (err.status === 404 || err.status === 413 || (stage === 'upload' && err.status === 400)) {
					clearStagedUpload();
				}
				jobController.error =
					err.status === 413 && err.title !== 'Payload Too Large'
						? tautulliImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				jobController.error =
					stage === 'poll'
						? 'Lost connection while monitoring the Tautulli import. The import may still be finishing on the server.'
						: 'Upload failed before Miru responded. The file may exceed the upload limit, or the connection was interrupted.';
			}
		} finally {
			jobController.finishRun(controller);
			uploadProgress = null;
			importJobProgress = null;
		}
	}

	function runCurrentImport(dryRun: boolean) {
		if (importMode === 'api') {
			void runTautulliApiImport(dryRun);
		} else {
			void runTautulliImport(dryRun);
		}
	}

	function formatUploadStatusText(progress: TautulliUploadProgress): string {
		const pct = progress.percent !== null ? ` ${progress.percent}%` : '';
		if (progress.phase === 'compressing') {
			return `Compressing database…${pct}`;
		}
		if (progress.phase === 'finalizing') {
			return 'Verifying uploaded database…';
		}
		const sent = `${formatBytes(progress.uploadedBytes)} sent`;
		if (progress.compressed) {
			return `Uploading compressed database…${pct} (${sent})`;
		}
		const total = progress.totalBytes !== null ? ` / ${formatBytes(progress.totalBytes)}` : '';
		return `Uploading database…${pct} (${formatBytes(progress.uploadedBytes)}${total})`;
	}

	function formatImportJobStatusText(progress: TautulliImportProgress): string {
		switch (progress.phase) {
			case 'OPENING':
				return 'Opening SQLite database…';
			case 'CONNECTING':
				return 'Connecting to Tautulli…';
			case 'READING_USERS':
				return 'Reading Tautulli users…';
			case 'IMPORTING_HISTORY': {
				const upgradedSuffix =
					(progress.historyUpgraded ?? 0) > 0
						? ` · ${(progress.historyUpgraded ?? 0).toLocaleString()} upgraded`
						: '';
				const totalSuffix =
					progress.totalRows != null && progress.totalRows > 0
						? ` / ${progress.totalRows.toLocaleString()}`
						: '';
				const base =
					`Importing history… ${progress.rowsRead.toLocaleString()}${totalSuffix} rows read` +
					` · ${progress.historyImported.toLocaleString()} imported` +
					upgradedSuffix +
					` · ${progress.historySkippedDuplicate.toLocaleString()} duplicates`;
				return progress.malformedRows > 0
					? `${base} · ${progress.malformedRows.toLocaleString()} malformed`
					: base;
			}
			case 'DONE':
				return 'Finalizing import report…';
		}
	}

	onDestroy(() => {
		tautulliApiKey = '';
		showApiKey = false;
		if (!importSubmitting) {
			void clearStagedUpload();
		}
	});
</script>

<!-- Import from Tautulli -->
<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0">
			<div class="flex items-center gap-2">
				{#if importMode === 'api'}
					<Globe class="h-4 w-4 shrink-0 text-fg-secondary" />
				{:else}
					<Upload class="h-4 w-4 shrink-0 text-fg-secondary" />
				{/if}
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					Import from Tautulli
				</h2>
			</div>
			<p class="mt-0.5 max-w-2xl text-xs text-fg-muted text-pretty">
				{#if importMode === 'api'}
					Connect directly to a running Tautulli instance via its HTTP API to import users and watch history with no file upload. Safe to re-run — duplicate plays are skipped automatically.
				{:else}
					Upload a <span class="font-mono">tautulli.db</span> SQLite file (up to 1 GiB) to import users and playback history. Safe to re-run — duplicate plays are skipped automatically.
				{/if}
			</p>
		</div>
		<div class="shrink-0">
			<SegmentedControl
				options={importModeOptions}
				value={importMode}
				onchange={switchImportMode}
				label="Tautulli import source"
				surface="canvas"
				mobileTouchTarget
			/>
		</div>
	</div>

	<div class="flex flex-col divide-y divide-border">
		<!-- Primary input (file upload or live API credentials) -->
		{#if importMode === 'api'}
			<form onsubmit={handleApiFormSubmit} class="flex flex-col gap-3.5 px-4 py-4">
				<div class="flex items-start gap-2 rounded-lg bg-elevated/55 px-3 py-2.5 text-xs text-fg-secondary">
					<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<p class="max-w-2xl text-pretty">
						Tautulli’s HTTP API imports users, timestamps, durations, completion, players, and basic transcode decisions, but omits detailed codec, resolution, subtitle, and hardware-transcode metadata. Use <span class="font-semibold text-fg-primary">SQLite File</span> upload when lossless stream history is desired.
					</p>
				</div>

				<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
					<div class="flex min-w-0 flex-col gap-1.5">
						<label for="tautulli-api-url" class="font-heading text-xs font-semibold text-fg-primary">
							Tautulli Base URL
						</label>
						<input
							id="tautulli-api-url"
							type="url"
							required
							placeholder="http://tautulli:8181"
							bind:value={tautulliBaseUrl}
							disabled={importSubmitting}
							class="min-h-11 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm"
						/>
						<p class="text-xs text-fg-muted">
							Include any reverse-proxy subpath (e.g. <span class="font-mono">https://host/tautulli</span>).
						</p>
					</div>

					<div class="flex min-w-0 flex-col gap-1.5">
						<label for="tautulli-api-key" class="font-heading text-xs font-semibold text-fg-primary">
							Tautulli API Key
						</label>
						<div class="relative">
							<input
								id="tautulli-api-key"
								type={showApiKey ? 'text' : 'password'}
								required
								autocomplete="off"
								placeholder="Paste your Tautulli API key"
								bind:value={tautulliApiKey}
								oninput={() => {
									if (!tautulliApiKey) showApiKey = false;
								}}
								disabled={importSubmitting}
								class={cn(
									'min-h-11 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm',
									tautulliApiKey.length > 0 && 'pr-12 sm:pr-9'
								)}
							/>
							{#if tautulliApiKey.length > 0}
								<button
									type="button"
									aria-label={showApiKey ? 'Hide Tautulli API key' : 'Show Tautulli API key'}
									disabled={importSubmitting}
									onclick={() => (showApiKey = !showApiKey)}
									class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-50 motion-reduce:transition-none sm:right-1 sm:h-7 sm:w-7"
								>
									{#if showApiKey}
										<EyeOff class="h-3.5 w-3.5" aria-hidden="true" />
									{:else}
										<Eye class="h-3.5 w-3.5" aria-hidden="true" />
									{/if}
								</button>
							{/if}
						</div>
						<p class="text-xs text-fg-muted">
							Found in Tautulli under <span class="font-medium text-fg-secondary">Settings → Web Interface → API Key</span>. Never saved by Miru.
						</p>
					</div>
				</div>
				<button type="submit" class="sr-only" tabindex="-1">Preview Tautulli API import</button>
			</form>
		{:else}
			<ImportFileDropzone
				ariaLabel="Tautulli database file dropzone"
				accept=".db,.sqlite,.sqlite3,.gz"
				buttonLabel="Choose .db File"
				file={selectedImportFile}
				invalid={importFileInvalid}
				disabled={importSubmitting}
				onFileChange={applySelectedFile}
			>
				{#snippet emptyPrompt()}
					No database file selected — click to choose or drop <span class="font-mono">tautulli.db</span> here
				{/snippet}
				{#snippet fileMeta()}
					{#if stagedUploadId !== null && stagedUploadFile === selectedImportFile}
						· Staged on server
					{/if}
				{/snippet}
			</ImportFileDropzone>
		{/if}

		<!-- Target Plex Server or offline-placeholder notice -->
		{#if plexImportServers.length > 1}
			<div class="flex flex-col gap-1.5 bg-elevated/35 px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<label for="tautulli-target-server" class="font-heading text-xs font-semibold text-fg-primary">
						Target Plex Server
					</label>
					<p class="mt-0.5 text-xs text-fg-muted">
						Choose which Plex server this Tautulli history belongs to.
					</p>
				</div>
				<div class="w-full shrink-0 sm:w-72">
					<Select
						id="tautulli-target-server"
						options={importTargetServerOptions}
						bind:value={selectedImportServerId}
						mobileTouchTarget
						disabled={importSubmitting}
					/>
				</div>
			</div>
		{:else if plexImportServers.length === 0}
			<div class="flex items-start gap-2 bg-elevated/45 px-4 py-2.5 text-xs text-fg-secondary">
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					No Plex server is connected yet — Miru will create an offline historical Plex server record for this import, or you can connect your Plex server first under <span class="font-medium text-fg-primary">Servers</span>.
				</p>
			</div>
		{/if}

		{#if sparseNativePlayCount > 0 && upgradeSparsePlays}
			<div class="flex items-start gap-2 bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
				<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
				<p class="text-pretty">
					<span class="font-mono font-semibold text-fg-primary tabular-nums">{sparseNativePlayCount.toLocaleString()}</span>
					basic server history row{sparseNativePlayCount === 1 ? '' : 's'} on this server will be upgraded in place with richer Tautulli stream &amp; player telemetry when matching plays are found.
				</p>
			</div>
		{/if}

		<!-- Collapsible Import options (standardized below inputs) -->
		<ImportCollapsibleSection
			id="tautulli-import-options"
			label={`Import options${activeOptionsSummary}`}
			bind:open={optionsOpen}
		>
			<div class="flex flex-col gap-3 pt-3">
						<div class="flex items-start justify-between gap-3">
							<div class="min-w-0">
								<label for="tautulli-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
									Upgrade basic server history plays
								</label>
								<p class="mt-0.5 text-xs text-fg-muted text-pretty">
									Replace matching basic Plex/Jellyfin watch rows in place with richer Tautulli stream and player telemetry.
								</p>
							</div>
							<Switch
								id="tautulli-upgrade-sparse"
								bind:checked={upgradeSparsePlays}
								disabled={importSubmitting}
							/>
						</div>

						<div class="flex items-start justify-between gap-3">
							<div class="min-w-0">
								<label for="tautulli-dedup-existing" class="font-heading text-xs font-semibold text-fg-primary">
									Skip plays already in Miru
								</label>
								<p class="mt-0.5 text-xs text-fg-muted text-pretty">
									Skip plays that overlap live Miru tracking or linked cross-server watch history.
								</p>
							</div>
					<Switch
						id="tautulli-dedup-existing"
						bind:checked={deduplicateExistingPlays}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		</ImportCollapsibleSection>

		<!-- Standardized Action Bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="max-w-2xl text-xs text-fg-muted text-pretty">
				{#if importMode === 'api'}
					Press Enter in either field for a dry-run preview. Duplicate runs are idempotent.
				{:else}
					Run a dry-run preview first to check counts without writing to Miru.
				{/if}
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if importSubmitting}
					<Button
						variant="outline"
						size="md"
						disabled={cancelling}
						onclick={() => void cancelTautulliImport()}
						class="min-h-11 sm:min-h-9"
					>
						<X class="h-3.5 w-3.5" />
						{cancelling ? 'Cancelling…' : 'Cancel'}
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={!canRunCurrentMode}
					onclick={() => runCurrentImport(true)}
					class="min-h-11 sm:min-h-9"
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === true ? 'Previewing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={!canRunCurrentMode}
					onclick={() => runCurrentImport(false)}
					class="min-h-11 sm:min-h-9"
				>
					{#if importMode === 'api'}
						<Globe class="h-3.5 w-3.5" />
					{:else}
						<Upload class="h-3.5 w-3.5" />
					{/if}
					{importSubmitting && activeRunDryRun === false ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	</div>

	{#if importSubmitting && (uploadProgress || importJobProgress)}
		<ImportProgressBar
			ariaLabel="Tautulli import progress"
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
		<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<StatusBadge tone={importReport.dryRun ? 'accent' : 'success'}>
						{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
					</StatusBadge>
					<span class="min-w-0 break-words text-xs text-fg-secondary">
						Server: {resolveImportReportServerLabel(importReport.serverId)}
					</span>
					<span class="text-xs text-fg-muted">
						Users synced: <span class="font-mono tabular-nums">{importReport.usersUpserted.toLocaleString()}</span>
					</span>
				</div>
				{#if !importReport.dryRun && (importReport.historyImported > 0 || (importReport.historyUpgraded ?? 0) > 0)}
					<a
						href={`/history?serverId=${encodeURIComponent(importReport.serverId)}`}
						class={buttonVariants({ variant: 'outline', size: 'sm', class: 'min-h-11 sm:min-h-8' })}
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
				<div>
					<p class="text-xs font-medium text-fg-muted">Malformed</p>
					<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
						{importReport.malformedRows.toLocaleString()}
					</p>
				</div>
			</div>

			<ImportWarningsSection
				id="import-warnings-list"
				warnings={importReport.warnings}
				bind:open={warningsOpen}
			/>
		</div>
	{/if}

	<ImportCollapsibleSection
		id="import-large-db-tips"
		label="Large database & CLI tips"
		bordered
		bind:open={largeDbTipsOpen}
	>
		<div class="flex min-w-0 flex-col gap-3 pt-3 text-xs text-fg-muted">
			<ImportCliCommandTip command={TAUTULLI_SLIM_DB_COMMAND} copyLabel="Copy SQLite command">
				{#snippet description()}
					Trim unused tables into a smaller <span class="font-mono">tautulli-slim.db</span> before uploading:
				{/snippet}
			</ImportCliCommandTip>
			<ImportCliCommandTip command={TAUTULLI_CLI_IMPORT_COMMAND} copyLabel="Copy CLI command">
				{#snippet description()}
					Or import directly on the Miru host using the CLI (no browser upload limit):
				{/snippet}
			</ImportCliCommandTip>
		</div>
	</ImportCollapsibleSection>
</section>
