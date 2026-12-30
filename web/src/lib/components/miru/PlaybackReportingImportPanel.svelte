<script lang="ts">
	import { onDestroy } from 'svelte';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import Info from '@lucide/svelte/icons/info';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import { MiruApiError } from '$api/client';
	import type {
		AdminServerStatusDto,
		PlaybackReportingFormat,
		PlaybackReportingImportJobResponse,
		PlaybackReportingImportProgress,
		PlaybackReportingImportReport
	} from '$api/types';
	import ImportCliCommandTip from '$components/miru/imports/ImportCliCommandTip.svelte';
	import ImportCollapsibleSection from '$components/miru/imports/ImportCollapsibleSection.svelte';
	import ImportFileDropzone from '$components/miru/imports/ImportFileDropzone.svelte';
	import ImportProgressBar from '$components/miru/imports/ImportProgressBar.svelte';
	import ImportWarningsSection from '$components/miru/imports/ImportWarningsSection.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Select from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import {
		cancelPlaybackReportingImportJob,
		deleteStagedPlaybackReportingUpload,
		pollPlaybackReportingImportJob,
		startPlaybackReportingImportJob,
		uploadPlaybackReportingInChunks,
		validatePlaybackReportingFile
	} from '$lib/playbackReportingUpload';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import {
		fetchServerSparseNativePlayCount,
		type TautulliUploadProgress
	} from '$lib/tautulliUpload';
	import { cn } from '$lib/utils';

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onImportCompleted?: () => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	}

	let { servers, onImportCompleted, onActivityChange }: Props = $props();

	const CLI_IMPORT_COMMAND =
		'miru import playback-reporting --file /path/to/playback_reporting.db --server <id> --timezone UTC';
	const COMMON_TIMEZONES = [
		'UTC',
		'America/New_York',
		'America/Chicago',
		'America/Denver',
		'America/Los_Angeles',
		'America/Toronto',
		'Europe/London',
		'Europe/Berlin',
		'Europe/Paris',
		'Europe/Amsterdam',
		'Asia/Tokyo',
		'Asia/Singapore',
		'Australia/Sydney'
	];

	const jobController = new AsyncImportController();
	let selectedFile = $state<File | null>(null);
	let selectedServerId = $state('');
	let sourceTimezone = $state('UTC');
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);
	let warningsOpen = $state(false);
	let tipsOpen = $state(false);
	let fileInvalid = $state(false);
	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let detectedFormat = $state<PlaybackReportingFormat | null>(null);
	let cancelling = $state(false);
	let uploadProgress = $state<TautulliUploadProgress | null>(null);
	let jobProgress = $state<PlaybackReportingImportProgress | null>(null);
	let importReport = $state.raw<PlaybackReportingImportReport | null>(null);
	let reportOptionsSignature = $state<string | null>(null);

	const importSubmitting = $derived(jobController.submitting || cancelling);
	const activeRunDryRun = $derived(jobController.activeRunDryRun);
	const importError = $derived(jobController.error);
	const cancelledNotice = $derived(jobController.cancelledNotice);

	const timezoneValidationError = $derived.by((): string | null => {
		const trimmed = sourceTimezone.trim();
		if (!trimmed) return null;
		try {
			new Intl.DateTimeFormat(undefined, { timeZone: trimmed });
			return null;
		} catch {
			return `“${trimmed}” is not a valid IANA timezone (e.g. UTC or America/New_York).`;
		}
	});

	const jellyfinServers = $derived(
		servers.filter((srv) => srv.serverType.toLowerCase() === 'jellyfin' && Boolean(srv.id))
	);

	const targetServerOptions = $derived(
		jellyfinServers.map((srv) => ({
			value: srv.id!,
			label: `${formatDisambiguatedServerName(srv, jellyfinServers)}${srv.configured ? '' : ' (Disconnected)'}`
		}))
	);

	const currentOptionsSignature = $derived(
		`${selectedServerId}|${sourceTimezone.trim() || 'UTC'}|${upgradeSparsePlays}|${deduplicateExistingPlays}|${selectedFile?.name ?? ''}`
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

	const canRunImport = $derived(
		selectedFile !== null &&
			!fileInvalid &&
			timezoneValidationError === null &&
			!importSubmitting &&
			(jellyfinServers.length <= 1 || Boolean(selectedServerId))
	);

	const timezoneOptions = $derived.by(() => {
		const browserTz =
			typeof Intl !== 'undefined' ? Intl.DateTimeFormat().resolvedOptions().timeZone : null;
		const seen = new Set<string>();
		const out: string[] = [];
		for (const tz of [browserTz, ...COMMON_TIMEZONES]) {
			if (tz && !seen.has(tz)) {
				seen.add(tz);
				out.push(tz);
			}
		}
		return out;
	});

	const activeOptionsSummary = $derived.by(() => {
		const notes: string[] = [];
		if (!upgradeSparsePlays) notes.push('sparse upgrade off');
		if (!deduplicateExistingPlays) notes.push('dedup off');
		return notes.length > 0 ? ` (${notes.join(', ')})` : '';
	});

	const sparseCountQuery = createMiruQuery(() => ({
		key: selectedServerId ? queryKeys.adminImportSparseCount(selectedServerId) : null,
		enabled: Boolean(selectedServerId),
		cache: false,
		keepPreviousData: false,
		clearOnError: true,
		fetcher: (signal) => fetchServerSparseNativePlayCount(selectedServerId, signal)
	}));

	const sparseNativePlayCount = $derived(sparseCountQuery.data?.sparseNativePlayCount ?? 0);

	$effect(() => {
		onActivityChange?.(importSubmitting || stagedUploadId !== null);
	});

	$effect(() => {
		if (jellyfinServers.length <= 1) {
			selectedServerId = jellyfinServers[0]?.id ?? '';
			return;
		}
		if (!jellyfinServers.some((srv) => srv.id === selectedServerId)) {
			selectedServerId = jellyfinServers[0]?.id ?? '';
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
			detectedFormat = null;
		}
		return deleteStagedPlaybackReportingUpload(targetUploadId);
	}

	function applySelectedFile(nextFile: File | null) {
		if (importSubmitting) return;
		if (nextFile !== stagedUploadFile) {
			void clearStagedUpload();
		}
		if (nextFile !== selectedFile) {
			importReport = null;
			reportOptionsSignature = null;
		}
		jobController.cancelledNotice = null;
		selectedFile = nextFile;
		uploadProgress = null;
		jobProgress = null;
		const validationError = selectedFile ? validatePlaybackReportingFile(selectedFile) : null;
		fileInvalid = validationError !== null;
		jobController.error = validationError;
	}

	async function cancelImport() {
		if (cancelling) return;
		const activeJobId = jobController.activeJobId;
		const uploadIdToClear = stagedUploadId;
		const wasDryRun = jobController.activeRunDryRun === true;
		const importedSoFar = jobProgress?.historyImported ?? 0;
		cancelling = true;
		try {
			jobController.abort();
			if (activeJobId) {
				await cancelPlaybackReportingImportJob(activeJobId);
			}
			await clearStagedUpload(uploadIdToClear);
			jobController.cancelledNotice = wasDryRun
				? 'Dry-run preview cancelled.'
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

	async function ensureStagedUpload(file: File, signal: AbortSignal): Promise<string> {
		if (stagedUploadId !== null && stagedUploadFile === file) {
			return stagedUploadId;
		}
		void clearStagedUpload();
		const staged = await uploadPlaybackReportingInChunks({
			file,
			onProgress: (progress) => {
				uploadProgress = progress;
			},
			signal
		});
		stagedUploadId = staged.uploadId;
		stagedUploadFile = file;
		detectedFormat = staged.format;
		uploadProgress = null;
		return staged.uploadId;
	}

	async function startOrReuploadJob(
		file: File,
		dryRun: boolean,
		signal: AbortSignal
	): Promise<PlaybackReportingImportJobResponse> {
		const targetServerId = jellyfinServers.length > 1 ? selectedServerId || null : null;
		const tz = sourceTimezone.trim() || 'UTC';
		const alreadyStaged = stagedUploadId !== null && stagedUploadFile === file;
		const uploadId = await ensureStagedUpload(file, signal);
		try {
			return await startPlaybackReportingImportJob({
				uploadId,
				dryRun,
				serverId: targetServerId,
				sourceTimezone: tz,
				upgradeSparsePlays,
				deduplicateExistingPlays,
				signal
			});
		} catch (err) {
			if (alreadyStaged && err instanceof MiruApiError && err.status === 404) {
				void clearStagedUpload();
				const freshId = await ensureStagedUpload(file, signal);
				return startPlaybackReportingImportJob({
					uploadId: freshId,
					dryRun,
					serverId: targetServerId,
					sourceTimezone: tz,
					upgradeSparsePlays,
					deduplicateExistingPlays,
					signal
				});
			}
			throw err;
		}
	}

	async function runImport(dryRun: boolean) {
		if (!selectedFile || timezoneValidationError) return;
		const validationError = validatePlaybackReportingFile(selectedFile);
		if (validationError) {
			fileInvalid = true;
			jobController.error = validationError;
			return;
		}
		const optionsSig = currentOptionsSignature;
		const controller = jobController.beginRun(dryRun);
		warningsOpen = false;
		uploadProgress = null;
		jobProgress = null;

		let stage: 'upload' | 'poll' = 'upload';
		try {
			const job = await startOrReuploadJob(selectedFile, dryRun, controller.signal);
			if (controller.signal.aborted) {
				void cancelPlaybackReportingImportJob(job.jobId);
				return;
			}
			jobController.activeJobId = job.jobId;
			stage = 'poll';
			jobProgress = job.progress;
			const completed = await pollPlaybackReportingImportJob({
				jobId: job.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					jobProgress = latest.progress;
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
				jobController.error = err.detail;
			} else {
				jobController.error =
					stage === 'poll'
						? 'Lost connection while monitoring the Playback Reporting import. The import may still be finishing on the server.'
						: 'Upload failed before Miru responded. Check file size and network connectivity.';
			}
		} finally {
			jobController.finishRun(controller);
			uploadProgress = null;
			jobProgress = null;
		}
	}

	function formatUploadStatus(progress: TautulliUploadProgress): string {
		const pct = progress.percent !== null ? ` ${progress.percent}%` : '';
		if (progress.phase === 'compressing') return `Compressing file…${pct}`;
		if (progress.phase === 'finalizing') return 'Verifying format and decompressing…';
		const sent = `${formatBytes(progress.uploadedBytes)} sent`;
		if (progress.compressed) return `Uploading compressed file…${pct} (${sent})`;
		const total = progress.totalBytes !== null ? ` / ${formatBytes(progress.totalBytes)}` : '';
		return `Uploading file…${pct} (${formatBytes(progress.uploadedBytes)}${total})`;
	}

	function formatJobStatus(progress: PlaybackReportingImportProgress): string {
		switch (progress.phase) {
			case 'OPENING':
				return 'Opening Playback Reporting file…';
			case 'READING_USERS':
				return 'Matching Jellyfin users…';
			case 'IMPORTING_HISTORY': {
				const upgradedSuffix =
					(progress.historyUpgraded ?? 0) > 0
						? ` · ${(progress.historyUpgraded ?? 0).toLocaleString()} upgraded`
						: '';
				const base =
					`Importing history… ${(progress.rowsRead ?? 0).toLocaleString()} rows read` +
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
	<div class="flex flex-col gap-2 border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<Upload class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Import from Jellyfin Playback Reporting Plugin
			</h2>
		</div>
		<p class="max-w-2xl text-xs text-fg-muted text-pretty">
			Upload a <span class="font-mono">playback_reporting.db</span> SQLite database or headerless
			<span class="font-mono">PlaybackReportingBackup-*.tsv</span> backup (optionally
			<span class="font-mono">.gz</span> compressed, up to 1 GiB). Safe to re-run — duplicate plays
			are skipped automatically.
		</p>
	</div>

	<div class="flex flex-col divide-y divide-border">
		<!-- File dropzone -->
		<ImportFileDropzone
			ariaLabel="Playback Reporting file dropzone"
			accept=".db,.sqlite,.sqlite3,.tsv,.gz"
			buttonLabel="Choose .db or .tsv File"
			file={selectedFile}
			invalid={fileInvalid}
			disabled={importSubmitting}
			onFileChange={applySelectedFile}
		>
			{#snippet emptyPrompt()}
				No file selected — choose or drop <span class="font-mono">playback_reporting.db</span> or
				<span class="font-mono">PlaybackReportingBackup-*.tsv</span>
			{/snippet}
			{#snippet fileMeta()}
				{#if detectedFormat}
					· Detected {detectedFormat}
				{/if}
				{#if stagedUploadId !== null && stagedUploadFile === selectedFile}
					· Staged on server
				{/if}
			{/snippet}
		</ImportFileDropzone>

		<!-- Source timezone -->
		<div class="flex flex-col gap-2 px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0">
				<label for="playback-reporting-timezone" class="font-heading text-xs font-semibold text-fg-primary">
					Jellyfin Server Timezone
				</label>
				<p id="playback-reporting-timezone-hint" class="mt-0.5 max-w-2xl text-xs text-fg-muted text-pretty">
					Playback Reporting stores <span class="font-mono">DateCreated</span> as local start time with no offset. Specify the IANA timezone your Jellyfin server used.
				</p>
			</div>
			<div class="flex w-full shrink-0 flex-col gap-1 sm:w-64">
				<input
					id="playback-reporting-timezone"
					type="text"
					list="playback-reporting-tz-list"
					bind:value={sourceTimezone}
					disabled={importSubmitting}
					placeholder="UTC"
					aria-invalid={timezoneValidationError ? 'true' : undefined}
					aria-describedby={timezoneValidationError
						? 'playback-reporting-timezone-error'
						: 'playback-reporting-timezone-hint'}
					class={cn(
						'min-h-11 w-full rounded-lg border bg-canvas px-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm',
						timezoneValidationError ? 'border-danger' : 'border-input-border'
					)}
				/>
				{#if timezoneValidationError}
					<p id="playback-reporting-timezone-error" role="alert" class="text-xs text-danger text-pretty">
						{timezoneValidationError}
					</p>
				{/if}
				<datalist id="playback-reporting-tz-list">
					{#each timezoneOptions as tz (tz)}
						<option value={tz}></option>
					{/each}
				</datalist>
			</div>
		</div>

		<!-- Target Jellyfin Server -->
		{#if jellyfinServers.length > 1}
			<div class="flex flex-col gap-1.5 bg-elevated/35 px-4 py-3 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<label for="playback-reporting-target-server" class="font-heading text-xs font-semibold text-fg-primary">
						Target Jellyfin Server
					</label>
					<p class="mt-0.5 text-xs text-fg-muted">
						Choose which Jellyfin server this history belongs to for user &amp; metadata matching.
					</p>
				</div>
				<div class="w-full shrink-0 sm:w-72">
					<Select
						id="playback-reporting-target-server"
						options={targetServerOptions}
						bind:value={selectedServerId}
						mobileTouchTarget
						disabled={importSubmitting}
					/>
				</div>
			</div>
		{:else if jellyfinServers.length === 0}
			<div class="flex items-start gap-2 bg-elevated/45 px-4 py-2.5 text-xs text-fg-secondary">
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					No Jellyfin server is connected yet — Miru will create an offline historical Jellyfin server record for this import, or connect your Jellyfin server first under <span class="font-medium text-fg-primary">Servers</span> to enrich media &amp; resolve real usernames.
				</p>
			</div>
		{/if}

		{#if sparseNativePlayCount > 0 && upgradeSparsePlays}
			<div class="flex items-start gap-2 bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
				<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
				<p class="text-pretty">
					<span class="font-mono font-semibold text-fg-primary tabular-nums">{sparseNativePlayCount.toLocaleString()}</span>
					basic server history row{sparseNativePlayCount === 1 ? '' : 's'} on this server will be upgraded in place with Playback Reporting duration &amp; stream details when matches are found.
				</p>
			</div>
		{/if}

		<ImportCollapsibleSection
			id="playback-reporting-import-options"
			label={`Import options${activeOptionsSummary}`}
			bind:open={optionsOpen}
		>
			<div class="flex flex-col gap-3 pt-3">
				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="playback-reporting-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
							Upgrade basic server history plays
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Replace matching basic Jellyfin watch rows in place with richer Playback Reporting telemetry.
						</p>
					</div>
					<Switch
						id="playback-reporting-upgrade-sparse"
						bind:checked={upgradeSparsePlays}
						disabled={importSubmitting}
					/>
				</div>

				<div class="flex items-start justify-between gap-3">
					<div class="min-w-0">
						<label for="playback-reporting-dedup-existing" class="font-heading text-xs font-semibold text-fg-primary">
							Skip plays already in Miru
						</label>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Skip plays that overlap live Miru tracking or linked cross-server watch history.
						</p>
					</div>
					<Switch
						id="playback-reporting-dedup-existing"
						bind:checked={deduplicateExistingPlays}
						disabled={importSubmitting}
					/>
				</div>
			</div>
		</ImportCollapsibleSection>

		<!-- Action bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="max-w-2xl text-xs text-fg-muted text-pretty">
				Run a dry-run preview first to verify timezone alignment, matched users, and sparse-play upgrades.
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if importSubmitting}
					<Button
						variant="outline"
						size="md"
						disabled={cancelling}
						onclick={() => void cancelImport()}
						class="min-h-11 sm:min-h-9"
					>
						<X class="h-3.5 w-3.5" />
						{cancelling ? 'Cancelling…' : 'Cancel'}
					</Button>
				{/if}
				<Button
					variant="outline"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runImport(true)}
					class="min-h-11 sm:min-h-9"
				>
					<FileSpreadsheet class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === true ? 'Previewing…' : 'Dry Run Preview'}
				</Button>
				<Button
					variant="primary"
					size="md"
					disabled={!canRunImport}
					onclick={() => void runImport(false)}
					class="min-h-11 sm:min-h-9"
				>
					<Upload class="h-3.5 w-3.5" />
					{importSubmitting && activeRunDryRun === false ? 'Importing…' : 'Run Import'}
				</Button>
			</div>
		</div>
	</div>

	{#if importSubmitting && (uploadProgress || jobProgress)}
		<ImportProgressBar
			ariaLabel="Playback Reporting import progress"
			value={uploadProgress?.percent ?? null}
			ratio={uploadProgress?.percent != null ? uploadProgress.percent / 100 : null}
		>
			{#snippet status()}
				{#if uploadProgress}
					{formatUploadStatus(uploadProgress)}
				{:else if jobProgress}
					{formatJobStatus(jobProgress)}
				{/if}
			{/snippet}
			{#snippet aside()}
				{#if uploadProgress?.percent != null}
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{uploadProgress.percent}%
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
					<Tag tone="neutral">{importReport.format}</Tag>
					<span class="min-w-0 break-words text-xs text-fg-secondary">
						Server: {resolveServerLabel(importReport.serverId)}
					</span>
					<span class="font-mono text-xs text-fg-muted">
						TZ: {importReport.sourceTimezone}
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
						<p class="text-xs font-medium text-fg-muted">Unsupported Media</p>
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

			{#if importReport.userSummaries && importReport.userSummaries.length > 0}
				<div class="border-t border-border pt-3">
					<p class="mb-2 font-heading text-xs font-semibold text-fg-primary">
						Per-user breakdown
					</p>
					<div class="hidden max-h-80 overflow-auto overscroll-contain sm:block">
						<table class="w-full text-left text-xs">
							<caption class="sr-only">Per-user Playback Reporting import breakdown</caption>
							<thead>
								<tr class="border-b border-border text-fg-muted">
									<th scope="col" class="pb-2 pr-3 font-medium">User</th>
									<th scope="col" class="pb-2 pr-3 font-medium">Source</th>
									<th scope="col" class="pb-2 pr-3 text-right font-medium">Read</th>
									<th scope="col" class="pb-2 pr-3 text-right font-medium">{importReport.dryRun ? 'Would Import' : 'Imported'}</th>
									<th scope="col" class="pb-2 pr-3 text-right font-medium">{importReport.dryRun ? 'Would Upgrade' : 'Upgraded'}</th>
									<th scope="col" class="pb-2 text-right font-medium">Skipped</th>
								</tr>
							</thead>
							<tbody class="divide-y divide-border/60">
								{#each importReport.userSummaries as user (user.userId)}
									{@const userSkipped =
										(user.playsSkippedExactDuplicate ?? 0) +
										(user.playsSkippedSemanticDuplicate ?? 0) +
										(user.playsSkippedShort ?? 0) +
										(user.playsSkippedUnsupportedMedia ?? 0)}
									<tr>
										<td class={cn(
											'py-2 pr-3 break-words text-fg-primary [overflow-wrap:anywhere]',
											user.resolvedFromServer ? 'font-medium' : 'font-mono'
										)}>
											{user.username}
										</td>
										<td class="py-2 pr-3">
											<StatusBadge tone={user.resolvedFromServer ? 'success' : 'warning'}>
												{user.resolvedFromServer ? 'Matched' : 'Legacy ID'}
											</StatusBadge>
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-secondary">
											{(user.playsRead ?? 0).toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-primary">
											{(user.playsImported ?? 0).toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-accent-hi">
											{(user.playsUpgraded ?? 0).toLocaleString()}
										</td>
										<td class="py-2 text-right font-mono tabular-nums text-fg-secondary">
											{userSkipped.toLocaleString()}
										</td>
									</tr>
								{/each}
							</tbody>
						</table>
					</div>

					<div class="flex max-h-96 flex-col gap-2 overflow-y-auto overscroll-contain sm:hidden">
						{#each importReport.userSummaries as user (user.userId)}
							{@const userSkipped =
								(user.playsSkippedExactDuplicate ?? 0) +
								(user.playsSkippedSemanticDuplicate ?? 0) +
								(user.playsSkippedShort ?? 0) +
								(user.playsSkippedUnsupportedMedia ?? 0)}
							<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 p-3 text-xs">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<span class={cn(
										'min-w-0 break-words text-fg-primary [overflow-wrap:anywhere]',
										user.resolvedFromServer ? 'font-medium' : 'font-mono'
									)}>
										{user.username}
									</span>
									<StatusBadge tone={user.resolvedFromServer ? 'success' : 'warning'}>
										{user.resolvedFromServer ? 'Matched' : 'Legacy ID'}
									</StatusBadge>
								</div>
								<div class="grid grid-cols-2 gap-x-4 gap-y-1 text-fg-muted">
									<span>
										Read:
										<span class="font-mono text-fg-secondary tabular-nums">
											{(user.playsRead ?? 0).toLocaleString()}
										</span>
									</span>
									<span>
										{importReport.dryRun ? 'Would import' : 'Imported'}:
										<span class="font-mono font-semibold text-fg-primary tabular-nums">
											{(user.playsImported ?? 0).toLocaleString()}
										</span>
									</span>
									<span>
										{importReport.dryRun ? 'Would upgrade' : 'Upgraded'}:
										<span class="font-mono text-accent-hi tabular-nums">
											{(user.playsUpgraded ?? 0).toLocaleString()}
										</span>
									</span>
									<span>
										Skipped:
										<span class="font-mono text-fg-secondary tabular-nums">
											{userSkipped.toLocaleString()}
										</span>
									</span>
								</div>
							</div>
						{/each}
					</div>
				</div>
			{/if}

			<ImportWarningsSection
				id="playback-reporting-warnings-list"
				warnings={importReport.warnings}
				bind:open={warningsOpen}
			/>
		</div>
	{/if}

	<ImportCollapsibleSection
		id="playback-reporting-cli-tips"
		label="CLI import command"
		bordered
		bind:open={tipsOpen}
	>
		<div class="flex min-w-0 flex-col gap-3 pt-3 text-xs text-fg-muted">
			<ImportCliCommandTip command={CLI_IMPORT_COMMAND} copyLabel="Copy CLI command">
				{#snippet description()}
					Import directly on the Miru host (supports <span class="font-mono">.db</span>, <span class="font-mono">.tsv</span>, and <span class="font-mono">.gz</span> with no browser upload limit):
				{/snippet}
			</ImportCliCommandTip>
		</div>
	</ImportCollapsibleSection>
</section>
