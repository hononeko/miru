<script lang="ts">
	import { onDestroy } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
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
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import { copyToClipboard } from '$lib/clipboard';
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
	import { formatBytes } from '$lib/utils';

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onImportCompleted?: () => void | Promise<void>;
	}

	let { servers, onImportCompleted }: Props = $props();

	const TAUTULLI_SLIM_DB_COMMAND =
		`sqlite3 tautulli-slim.db "ATTACH 'tautulli.db' AS src; CREATE TABLE users AS SELECT * FROM src.users; CREATE TABLE session_history AS SELECT * FROM src.session_history; CREATE TABLE session_history_metadata AS SELECT id, rating_key, title, parent_title, grandparent_title, parent_media_index, media_index, full_title, year, thumb, duration FROM src.session_history_metadata; CREATE TABLE session_history_media_info AS SELECT * FROM src.session_history_media_info;"`;
	const TAUTULLI_CLI_IMPORT_COMMAND = 'miru import tautulli --file /path/to/tautulli.db';

	type TautulliImportMode = 'sqlite' | 'api';

	let importMode = $state<TautulliImportMode>('sqlite');
	let tautulliBaseUrl = $state('');
	let tautulliApiKey = $state('');
	let activeApiJobId = $state<string | null>(null);

	let selectedImportFile = $state<File | null>(null);
	let selectedImportServerId = $state<string>('');
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);
	let sparseNativePlayCount = $state<number>(0);
	let sparseCountRefreshNonce = $state(0);
	let importSubmitting = $state(false);
	let importError = $state<string | null>(null);
	let importReport = $state.raw<TautulliImportResponse | null>(null);
	let warningsOpen = $state(false);
	let largeDbTipsOpen = $state(false);
	let importFileInvalid = $state(false);
	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let uploadProgress = $state<TautulliUploadProgress | null>(null);
	let importJobProgress = $state<TautulliImportProgress | null>(null);
	let importAbortController: AbortController | null = null;
	let slimCmdCopied = $state(false);
	let cliCmdCopied = $state(false);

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

	const canRunApiImport = $derived(
		Boolean(tautulliBaseUrl.trim()) &&
			Boolean(tautulliApiKey.trim()) &&
			!importSubmitting &&
			(plexImportServers.length <= 1 || Boolean(selectedImportServerId))
	);

	const importTargetServerOptions = $derived(
		plexImportServers.map((srv) => ({
			value: srv.id!,
			label: `${formatDisambiguatedServerName(srv, plexImportServers)}${srv.configured ? '' : ' (Disconnected)'}`
		}))
	);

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

	function clearStagedUpload() {
		const previousId = stagedUploadId;
		stagedUploadId = null;
		stagedUploadFile = null;
		if (previousId) {
			void deleteStagedTautulliUpload(previousId);
		}
	}

	function handleImportFileChange(e: Event) {
		if (importSubmitting) return;
		const input = e.currentTarget as HTMLInputElement;
		const nextFile = input.files?.[0] ?? null;
		if (nextFile !== stagedUploadFile) {
			clearStagedUpload();
		}
		if (nextFile !== selectedImportFile) {
			importReport = null;
		}
		selectedImportFile = nextFile;
		uploadProgress = null;
		importJobProgress = null;
		const validationError = selectedImportFile ? validateTautulliImportFile(selectedImportFile) : null;
		importFileInvalid = validationError !== null;
		importError = validationError;
	}

	function switchImportMode(nextMode: TautulliImportMode) {
		if (importSubmitting || nextMode === importMode) return;
		importMode = nextMode;
		importError = null;
		importReport = null;
		warningsOpen = false;
	}

	function cancelTautulliImport() {
		const apiJobId = activeApiJobId;
		importAbortController?.abort();
		if (importMode === 'api') {
			if (apiJobId) {
				void cancelTautulliImportJob(apiJobId);
			}
			return;
		}
		clearStagedUpload();
	}

	async function runTautulliApiImport(dryRun: boolean) {
		if (!canRunApiImport) return;
		const trimmedUrl = tautulliBaseUrl.trim();
		const trimmedKey = tautulliApiKey.trim();
		const targetServerId = plexImportServers.length > 1 ? selectedImportServerId || null : null;

		const controller = new AbortController();
		importAbortController = controller;
		importSubmitting = true;
		activeApiJobId = null;
		importError = null;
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
			activeApiJobId = job.jobId;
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
			if (!dryRun) {
				sparseCountRefreshNonce += 1;
				await onImportCompleted?.();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				importError = null;
			} else if (err instanceof MiruApiError) {
				importError = err.detail;
			} else {
				importError =
					stage === 'poll'
						? 'Lost connection while monitoring the Tautulli import. The import may still be finishing on the server.'
						: 'Could not start the live Tautulli import. Verify the URL and network connectivity.';
			}
		} finally {
			importAbortController = null;
			activeApiJobId = null;
			importSubmitting = false;
			uploadProgress = null;
			importJobProgress = null;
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
			importError = validationError;
			return;
		}
		const controller = new AbortController();
		importAbortController = controller;
		importSubmitting = true;
		importError = null;
		warningsOpen = false;
		uploadProgress = null;
		importJobProgress = null;

		let stage: 'upload' | 'poll' = 'upload';
		try {
			const job = await startOrReuploadJob(selectedImportFile, dryRun, controller.signal);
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
			if (!dryRun) {
				stagedUploadId = null;
				stagedUploadFile = null;
				sparseCountRefreshNonce += 1;
				await onImportCompleted?.();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				importError = null;
			} else if (err instanceof MiruApiError) {
				if (err.status === 404 || err.status === 413 || (stage === 'upload' && err.status === 400)) {
					clearStagedUpload();
				}
				importError =
					err.status === 413 && err.title !== 'Payload Too Large'
						? tautulliImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				importError =
					stage === 'poll'
						? 'Lost connection while monitoring the Tautulli import. The import may still be finishing on the server.'
						: 'Upload failed before Miru responded. The file may exceed the upload limit, or the connection was interrupted.';
			}
		} finally {
			importAbortController = null;
			importSubmitting = false;
			uploadProgress = null;
			importJobProgress = null;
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

	async function copySlimDbCommand() {
		slimCmdCopied = await copyToClipboard(TAUTULLI_SLIM_DB_COMMAND);
	}

	async function copyCliImportCommand() {
		cliCmdCopied = await copyToClipboard(TAUTULLI_CLI_IMPORT_COMMAND);
	}

	onDestroy(() => {
		importAbortController?.abort();
		if (!importSubmitting) {
			clearStagedUpload();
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
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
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
			/>
		</div>
	</div>

	{#if plexImportServers.length > 1}
		<div class="flex flex-col gap-1.5 border-b border-border bg-elevated/35 px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
			<div class="min-w-0">
				<label for="tautulli-target-server" class="font-heading text-xs font-semibold text-fg-primary">
					Target Plex Server
				</label>
				<p class="mt-0.5 text-xs text-fg-muted">
					Choose which Plex server this Tautulli history belongs to.
				</p>
			</div>
			<div class="w-full sm:w-72 shrink-0">
				<Select
					id="tautulli-target-server"
					options={importTargetServerOptions}
					bind:value={selectedImportServerId}
					disabled={importSubmitting}
				/>
			</div>
		</div>
	{/if}

	{#if sparseNativePlayCount > 0 && upgradeSparsePlays}
		<div class="flex items-start gap-2 border-b border-border bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
			<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
			<p class="text-pretty">
				<span class="font-mono font-semibold text-fg-primary tabular-nums">{sparseNativePlayCount.toLocaleString()}</span>
				sparse native play{sparseNativePlayCount === 1 ? '' : 's'} on this server will be upgraded in place with richer Tautulli stream &amp; player telemetry when matching plays are found.
			</p>
		</div>
	{/if}

	<div class="border-b border-border px-4 py-3">
		<button
			type="button"
			aria-expanded={optionsOpen}
			aria-controls="tautulli-import-options"
			onclick={() => (optionsOpen = !optionsOpen)}
			class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			<span>Import options</span>
			<ChevronDown
				aria-hidden="true"
				class={optionsOpen
					? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
					: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
			/>
		</button>
		<div
			id="tautulli-import-options"
			class="miru-collapse"
			data-open={optionsOpen ? 'true' : 'false'}
			aria-hidden={!optionsOpen}
			inert={!optionsOpen}
		>
			<div class="miru-collapse-inner">
				<div class="flex flex-col gap-3 pt-3">
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0">
							<label for="tautulli-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
								Upgrade sparse native plays
							</label>
							<p class="mt-0.5 text-xs text-fg-muted text-pretty">
								Replace matching point-in-time Plex/Jellyfin native history rows in place with full Tautulli stream and player telemetry.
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
								Skip plays that semantically overlap live Miru tracking or linked cross-server watch history.
							</p>
						</div>
						<Switch
							id="tautulli-dedup-existing"
							bind:checked={deduplicateExistingPlays}
							disabled={importSubmitting}
						/>
					</div>
				</div>
			</div>
		</div>
	</div>

	{#if importMode === 'api'}
		<div class="flex flex-col gap-4 px-4 py-4">
			<div class="flex items-start gap-2 rounded-lg border border-border/80 bg-elevated/45 px-3 py-2.5 text-xs text-fg-secondary">
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					Tautulli's HTTP API (<span class="font-mono">get_history</span>) imports users, timestamps, durations, completion, players, and basic <span class="font-mono">transcode_decision</span>, but omits detailed codec, resolution, subtitle, and hardware-transcode metadata. Use <span class="font-semibold text-fg-primary">SQLite File</span> upload when lossless media-info history is desired.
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
						placeholder="http://tautulli:8181"
						bind:value={tautulliBaseUrl}
						disabled={importSubmitting}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50"
					/>
					<p class="text-xs text-fg-muted">
						Include any reverse-proxy subpath (e.g. <span class="font-mono">https://host/tautulli</span>).
					</p>
				</div>

				<div class="flex min-w-0 flex-col gap-1.5">
					<label for="tautulli-api-key" class="font-heading text-xs font-semibold text-fg-primary">
						Tautulli API Key
					</label>
					<input
						id="tautulli-api-key"
						type="password"
						autocomplete="off"
						placeholder="Paste your Tautulli API key"
						bind:value={tautulliApiKey}
						disabled={importSubmitting}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50"
					/>
					<p class="text-xs text-fg-muted">
						Found in Tautulli under <span class="font-medium text-fg-secondary">Settings → Web Interface → API Key</span>. Never saved by Miru.
					</p>
				</div>
			</div>

			<div class="flex flex-wrap items-center justify-end gap-2">
				{#if importSubmitting}
					<Button
						variant="outline"
						size="md"
						onclick={cancelTautulliImport}
					>
						<X class="h-3.5 w-3.5" />
						Cancel
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={!canRunApiImport}
					onclick={() => runTautulliApiImport(true)}
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting ? 'Processing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={!canRunApiImport}
					onclick={() => runTautulliApiImport(false)}
				>
					<Globe class="h-3.5 w-3.5" />
					{importSubmitting ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	{:else}
		<div class="flex flex-col gap-3 px-4 py-4 sm:flex-row sm:items-center sm:justify-between">
			<div class="flex min-w-0 flex-1 items-center gap-3">
				<label
					class={importSubmitting
						? 'inline-flex h-9 shrink-0 cursor-not-allowed items-center gap-2 rounded-lg border border-input-border bg-canvas px-3 font-heading text-xs font-semibold text-fg-primary opacity-50'
						: 'inline-flex h-9 shrink-0 cursor-pointer items-center gap-2 rounded-lg border border-input-border bg-canvas px-3 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-accent focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring'}
				>
					<Upload class="h-3.5 w-3.5 text-accent-hi" />
					<span>Choose .db File</span>
					<input
						type="file"
						accept=".db,.sqlite,.sqlite3,.gz"
						disabled={importSubmitting}
						onchange={handleImportFileChange}
						class="sr-only"
					/>
				</label>
				{#if selectedImportFile}
					<div class="min-w-0">
						<p class="truncate font-mono text-xs font-semibold text-fg-primary">
							{selectedImportFile.name}
						</p>
						<p class="font-mono text-xs text-fg-muted">
							{formatBytes(selectedImportFile.size)}
							{#if stagedUploadId !== null && stagedUploadFile === selectedImportFile}
								· Staged on server
							{/if}
						</p>
					</div>
				{:else}
					<span class="text-xs text-fg-muted">No database file selected</span>
				{/if}
			</div>

			<div class="flex flex-wrap items-center gap-2">
				{#if importSubmitting}
					<Button
						variant="outline"
						size="md"
						onclick={cancelTautulliImport}
					>
						<X class="h-3.5 w-3.5" />
						Cancel
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={
						!selectedImportFile ||
						importFileInvalid ||
						importSubmitting ||
						(plexImportServers.length > 1 && !selectedImportServerId)
					}
					onclick={() => runTautulliImport(true)}
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting ? 'Processing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={
						!selectedImportFile ||
						importFileInvalid ||
						importSubmitting ||
						(plexImportServers.length > 1 && !selectedImportServerId)
					}
					onclick={() => runTautulliImport(false)}
				>
					<Upload class="h-3.5 w-3.5" />
					{importSubmitting ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	{/if}

	{#if importSubmitting && (uploadProgress || importJobProgress)}
		<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
			<div class="flex items-center justify-between gap-2 text-xs">
				<span class="font-medium text-fg-primary">
					{#if uploadProgress}
						{formatUploadStatusText(uploadProgress)}
					{:else if importJobProgress}
						{formatImportJobStatusText(importJobProgress)}
					{/if}
				</span>
				{#if activeProgressPercent !== null}
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{activeProgressPercent}%
					</span>
				{/if}
			</div>
			<div
				role="progressbar"
				aria-label="Tautulli import progress"
				aria-valuemin={0}
				aria-valuemax={100}
				aria-valuenow={activeProgressPercent ?? undefined}
				class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
			>
				{#if activeProgressPercent !== null}
					<div
						class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
						style:transform={`scaleX(${Math.min(1, Math.max(0, activeProgressPercent / 100)).toFixed(4)})`}
					></div>
				{:else}
					<div class="h-full w-2/5 rounded-full bg-accent animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
				{/if}
			</div>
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
				<div class="flex items-center gap-2">
					<StatusBadge tone={importReport.dryRun ? 'accent' : 'success'}>
						{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
					</StatusBadge>
					<span class="font-mono text-xs text-fg-muted">
						Server: {resolveImportReportServerLabel(importReport.serverId)}
					</span>
				</div>
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					Users synced: {importReport.usersUpserted}
				</span>
			</div>

			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-5">
				<div>
					<p class="text-xs font-medium text-fg-muted">Users</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.usersDiscovered}</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Rows Read</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.historyRowsRead}</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">
						{importReport.dryRun ? 'Would Import' : 'Imported'}
					</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.historyImported}</p>
				</div>
				{#if (importReport.historyUpgraded ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">
							{importReport.dryRun ? 'Would Upgrade' : 'Upgraded'}
						</p>
						<p class="mt-0.5 font-mono text-base font-bold text-accent-hi tabular-nums">{importReport.historyUpgraded}</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Skipped Duplicates</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">{importReport.historySkippedDuplicate}</p>
				</div>
				{#if (importReport.historySkippedSemanticDuplicate ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Matched Existing</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">{importReport.historySkippedSemanticDuplicate}</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Malformed</p>
					<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
						{importReport.malformedRows}
					</p>
				</div>
			</div>

			{#if importReport.warnings.length > 0}
				<div class="border-t border-border pt-2.5">
					<button
						type="button"
						aria-expanded={warningsOpen}
						aria-controls="import-warnings-list"
						onclick={() => (warningsOpen = !warningsOpen)}
						class="flex w-full cursor-pointer items-center justify-between gap-2 py-1 text-left text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span>Warnings ({importReport.warnings.length})</span>
						<ChevronDown
							aria-hidden="true"
							class={warningsOpen
								? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
								: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
						/>
					</button>
					<div
						id="import-warnings-list"
						class="miru-collapse"
						data-open={warningsOpen ? 'true' : 'false'}
						aria-hidden={!warningsOpen}
						inert={!warningsOpen}
					>
						<div class="miru-collapse-inner">
							{#if warningsOpen}
								<ul class="flex flex-col gap-1 pt-1.5 font-mono text-xs text-fg-muted">
									{#each importReport.warnings as warning, idx (`${idx}:${warning}`)}
										<li>• {warning}</li>
									{/each}
								</ul>
							{/if}
						</div>
					</div>
				</div>
			{/if}
		</div>
	{/if}

	{#if importMode === 'sqlite'}
		<div class="border-t border-border px-4 py-3">
			<button
				type="button"
				aria-expanded={largeDbTipsOpen}
				aria-controls="import-large-db-tips"
				onclick={() => (largeDbTipsOpen = !largeDbTipsOpen)}
				class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<span>Large database tips</span>
				<ChevronDown
					aria-hidden="true"
					class={largeDbTipsOpen
						? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
						: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
				/>
			</button>
			<div
				id="import-large-db-tips"
				class="miru-collapse"
				data-open={largeDbTipsOpen ? 'true' : 'false'}
				aria-hidden={!largeDbTipsOpen}
				inert={!largeDbTipsOpen}
			>
				<div class="miru-collapse-inner">
					<div class="flex min-w-0 flex-col gap-3 pt-3 text-xs text-fg-muted">
						<div class="flex min-w-0 flex-col gap-1.5">
							<div class="flex flex-wrap items-center justify-between gap-2">
								<p class="min-w-0 text-fg-secondary text-pretty">
									Trim unused tables into a smaller <span class="font-mono">tautulli-slim.db</span> before uploading:
								</p>
								<Button variant="outline" size="sm" class="shrink-0" onclick={copySlimDbCommand}>
									{#if slimCmdCopied}
										<Check class="h-3.5 w-3.5 text-success" />
										Copied
									{:else}
										<Copy class="h-3.5 w-3.5" />
										Copy SQLite command
									{/if}
								</Button>
							</div>
							<pre class="max-w-full overflow-x-auto rounded-lg bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{TAUTULLI_SLIM_DB_COMMAND}</code></pre>
						</div>

						<div class="flex min-w-0 flex-col gap-1.5">
							<div class="flex flex-wrap items-center justify-between gap-2">
								<p class="min-w-0 text-fg-secondary text-pretty">
									Or import directly on the Miru host using the CLI (no browser upload limit):
								</p>
								<Button variant="outline" size="sm" class="shrink-0" onclick={copyCliImportCommand}>
									{#if cliCmdCopied}
										<Check class="h-3.5 w-3.5 text-success" />
										Copied
									{:else}
										<Copy class="h-3.5 w-3.5" />
										Copy CLI command
									{/if}
								</Button>
							</div>
							<pre class="max-w-full overflow-x-auto rounded-lg bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{TAUTULLI_CLI_IMPORT_COMMAND}</code></pre>
						</div>
					</div>
				</div>
			</div>
		</div>
	{/if}
</section>
