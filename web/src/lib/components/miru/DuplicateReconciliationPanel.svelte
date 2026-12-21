<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Layers from '@lucide/svelte/icons/layers';
	import Search from '@lucide/svelte/icons/search';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Users from '@lucide/svelte/icons/users';
	import X from '@lucide/svelte/icons/x';
	import { MiruApiError } from '$api/client';
	import type {
		AdminServerStatusDto,
		ReconcileApplyJobResponse,
		ReconcileApplyProgressDto,
		ReconcileApplyReportDto,
		ReconcilePairsPageResponse,
		ReconcilePreviewProgressDto,
		ReconcilePreviewResponse
	} from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import {
		cancelOrDeleteReconcileApplyJob,
		cancelOrDeleteReconcilePreview,
		formatPlayTelemetrySummary,
		formatProvenanceLabel,
		formatReconcileMediaTitle,
		listReconcilePreviewPairs,
		pollReconcileApplyJob,
		pollReconcilePreview,
		startReconcileApplyJob,
		startReconcilePreview
	} from '$lib/duplicateReconciliation';
	import { modalBanner } from '$lib/motion';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { formatDurationSec, formatTimestamp } from '$lib/utils';
	import { preferencesStore } from '$stores/preferences.svelte';

	const AUTO_PREFERRED_SERVER = '__auto__';
	const PAIRS_PAGE_SIZE = 50;

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onReconcileCompleted?: () => void | Promise<void>;
		onNavigateToBackups?: () => void;
	}

	let { servers, onReconcileCompleted, onNavigateToBackups }: Props = $props();

	const configuredServers = $derived(servers.filter((srv) => Boolean(srv.id)));
	let includeSameServerExplicit = $state(false);
	let includeSameServer = $state(false);
	let preferredServerId = $state<string>(AUTO_PREFERRED_SERVER);
	let sinceDate = $state('');
	let untilDate = $state('');
	let toleranceSeconds = $state(300);
	let filtersOpen = $state(false);

	let scanning = $state(false);
	let activePreviewId = $state<string | null>(null);
	let previewProgress = $state.raw<ReconcilePreviewProgressDto | null>(null);
	let preview = $state.raw<ReconcilePreviewResponse | null>(null);
	let pairsPage = $state.raw<ReconcilePairsPageResponse | null>(null);
	let pairsOffset = $state(0);
	let pairsLoading = $state(false);
	let knownClusterMeta = $state.raw<Map<string, { loserCount: number; durationSec: number }>>(
		new Map()
	);
	let excludedClusterIds = $state<Set<string>>(new Set());
	let ambiguousOpen = $state(false);

	let confirmOpen = $state(false);
	let applying = $state(false);
	let activeApplyJobId = $state<string | null>(null);
	let applyProgress = $state.raw<ReconcileApplyProgressDto | null>(null);
	let applyReport = $state.raw<ReconcileApplyReportDto | null>(null);
	let errorMessage = $state<string | null>(null);

	let scanAbortController: AbortController | null = null;
	let pairsAbortController: AbortController | null = null;
	let applyAbortController: AbortController | null = null;

	// Smart single-server UX default: enable same-server overlaps automatically when <= 1 server exists
	$effect(() => {
		if (!includeSameServerExplicit) {
			includeSameServer = configuredServers.length <= 1;
		}
	});

	$effect(() => {
		if (
			preferredServerId !== AUTO_PREFERRED_SERVER &&
			!configuredServers.some((srv) => srv.id === preferredServerId)
		) {
			preferredServerId = AUTO_PREFERRED_SERVER;
		}
	});

	const preferredServerOptions = $derived.by((): SelectOption<string>[] => {
		const options: SelectOption<string>[] = [
			{ value: AUTO_PREFERRED_SERVER, label: 'Automatic (richest telemetry)' }
		];
		for (const srv of configuredServers) {
			options.push({
				value: srv.id!,
				label: `${formatDisambiguatedServerName(srv, configuredServers)}${srv.configured ? '' : ' (Offline)'}`
			});
		}
		return options;
	});

	const summary = $derived(preview?.summary ?? null);

	// Track excluded play count & watch duration using cached per-cluster metadata across visited pages
	const excludedTotals = $derived.by(() => {
		if (excludedClusterIds.size === 0) {
			return { plays: 0, durationSec: 0 };
		}
		let excludedPlays = 0;
		let excludedDurationSec = 0;
		for (const id of excludedClusterIds) {
			const meta = knownClusterMeta.get(id);
			excludedPlays += meta?.loserCount ?? 1;
			excludedDurationSec += meta?.durationSec ?? 0;
		}
		return { plays: excludedPlays, durationSec: excludedDurationSec };
	});

	const selectedClustersCount = $derived(
		summary ? Math.max(0, summary.duplicateClusterCount - excludedClusterIds.size) : 0
	);

	const selectedPlaysToRemoveCount = $derived(
		!summary || selectedClustersCount === 0
			? 0
			: Math.max(0, summary.playsToRemoveCount - excludedTotals.plays)
	);

	const selectedWatchDurationSecToRemove = $derived(
		!summary || selectedClustersCount === 0
			? 0
			: Math.max(0, summary.watchDurationSecToRemove - excludedTotals.durationSec)
	);

	const hasPrevPage = $derived(pairsOffset > 0);
	const hasNextPage = $derived(
		pairsPage !== null && pairsOffset + pairsPage.limit < pairsPage.total
	);

	const showSingleServerSuggestion = $derived(
		summary !== null &&
			!preview?.includeSameServer &&
			summary.duplicateClusterCount === 0 &&
			summary.linkedMultiServerAccountCount === 0
	);

	function parseUtcDateStart(dateValue: string): number | null {
		const trimmed = dateValue.trim();
		if (!trimmed) return null;
		const parsed = Date.parse(`${trimmed}T00:00:00.000Z`);
		return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
	}

	function parseUtcDateEnd(dateValue: string): number | null {
		const trimmed = dateValue.trim();
		if (!trimmed) return null;
		const parsed = Date.parse(`${trimmed}T23:59:59.999Z`);
		return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
	}

	function toggleClusterSelection(clusterId: string, included: boolean) {
		const next = new Set(excludedClusterIds);
		if (included) {
			next.delete(clusterId);
		} else {
			next.add(clusterId);
		}
		excludedClusterIds = next;
	}

	function clearDeadPreview(detail: string) {
		preview = null;
		pairsPage = null;
		pairsOffset = 0;
		knownClusterMeta = new Map();
		excludedClusterIds = new Set();
		errorMessage = detail;
	}

	async function loadPairsPage(previewId: string, offset: number) {
		pairsAbortController?.abort();
		const controller = new AbortController();
		pairsAbortController = controller;
		pairsLoading = true;
		try {
			const page = await listReconcilePreviewPairs(
				previewId,
				offset,
				PAIRS_PAGE_SIZE,
				controller.signal
			);
			if (!controller.signal.aborted) {
				pairsPage = page;
				pairsOffset = page.offset;
				const nextMeta = new Map(knownClusterMeta);
				for (const pair of page.items) {
					nextMeta.set(pair.clusterId, {
						loserCount: pair.losers.length,
						durationSec: pair.watchDurationSecToRemove
					});
				}
				knownClusterMeta = nextMeta;
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') return;
			if (err instanceof MiruApiError && err.status === 404) {
				clearDeadPreview('This duplicate preview has expired. Run a fresh scan to review pairs.');
				return;
			}
			errorMessage =
				err instanceof MiruApiError ? err.detail : 'Failed to load duplicate pair details.';
		} finally {
			if (pairsAbortController === controller) {
				pairsAbortController = null;
				pairsLoading = false;
			}
		}
	}

	async function runPreviewScan(overrideIncludeSameServer?: boolean) {
		if (scanning || applying) return;
		const sinceMs = parseUtcDateStart(sinceDate);
		const untilMs = parseUtcDateEnd(untilDate);
		if (sinceMs !== null && untilMs !== null && sinceMs > untilMs) {
			errorMessage = 'Start date must be on or before end date.';
			return;
		}
		if (overrideIncludeSameServer !== undefined) {
			includeSameServerExplicit = true;
			includeSameServer = overrideIncludeSameServer;
		}

		// Abort any in-flight page fetch before discarding the previous preview
		pairsAbortController?.abort();
		pairsAbortController = null;
		pairsLoading = false;

		const prevIdToClear = preview?.previewId ?? null;
		if (prevIdToClear) {
			void cancelOrDeleteReconcilePreview(prevIdToClear);
		}

		const controller = new AbortController();
		scanAbortController = controller;
		scanning = true;
		activePreviewId = null;
		preview = null;
		pairsPage = null;
		pairsOffset = 0;
		knownClusterMeta = new Map();
		excludedClusterIds = new Set();
		ambiguousOpen = false;
		applyReport = null;
		errorMessage = null;
		previewProgress = { viewersScanned: 0, viewersTotal: 0, playsScanned: 0, clustersFound: 0 };

		try {
			const parsedTol = Number(toleranceSeconds);
			const safeTol = Number.isFinite(parsedTol)
				? Math.min(3600, Math.max(1, Math.round(parsedTol)))
				: 300;
			const started = await startReconcilePreview(
				{
					includeSameServer,
					preferredServerId:
						preferredServerId !== AUTO_PREFERRED_SERVER ? preferredServerId : null,
					sinceMs,
					untilMs,
					toleranceSeconds: safeTol
				},
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelOrDeleteReconcilePreview(started.previewId);
				return;
			}
			activePreviewId = started.previewId;
			previewProgress = started.progress;

			const completed = await pollReconcilePreview({
				previewId: started.previewId,
				signal: controller.signal,
				onProgress: (latest) => {
					previewProgress = latest.progress;
				}
			});
			if (controller.signal.aborted) {
				void cancelOrDeleteReconcilePreview(completed.previewId);
				return;
			}
			preview = completed;
			if ((completed.summary?.duplicateClusterCount ?? 0) > 0) {
				await loadPairsPage(completed.previewId, 0);
				if (controller.signal.aborted) {
					preview = null;
					pairsPage = null;
					void cancelOrDeleteReconcilePreview(completed.previewId);
					return;
				}
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				errorMessage = null;
			} else if (err instanceof MiruApiError) {
				errorMessage = err.detail;
			} else {
				errorMessage = 'Duplicate scan failed unexpectedly before Miru could finish.';
			}
		} finally {
			scanAbortController = null;
			activePreviewId = null;
			scanning = false;
			previewProgress = null;
		}
	}

	async function cancelPreviewScan() {
		const id = activePreviewId ?? preview?.previewId ?? null;
		const wasScanning = scanning;
		scanAbortController?.abort();
		pairsAbortController?.abort();
		if (wasScanning) {
			preview = null;
			pairsPage = null;
		}
		if (id && wasScanning) {
			await cancelOrDeleteReconcilePreview(id);
		}
	}

	async function pollActiveApplyJob(jobId: string, controller: AbortController) {
		try {
			const completed = await pollReconcileApplyJob({
				jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					applyProgress = latest.progress;
				}
			});
			applyReport = completed.report ?? null;
			preview = null;
			pairsPage = null;
			knownClusterMeta = new Map();
			excludedClusterIds = new Set();
			await onReconcileCompleted?.();
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				// Partial chunks may have committed before cancellation; clear dead preview so user re-scans cleanly
				preview = null;
				pairsPage = null;
				knownClusterMeta = new Map();
				excludedClusterIds = new Set();
				await onReconcileCompleted?.();
			} else {
				const detail =
					err instanceof MiruApiError
						? err.detail
						: 'Duplicate removal failed unexpectedly. Run a fresh scan to verify remaining duplicates.';
				clearDeadPreview(detail);
			}
		} finally {
			applyAbortController = null;
			activeApplyJobId = null;
			applying = false;
			applyProgress = null;
		}
	}

	async function executeConfirmedApply(): Promise<string | null> {
		if (!preview || selectedClustersCount === 0) return null;
		const previewId = preview.previewId;
		const controller = new AbortController();
		applyAbortController = controller;
		applying = true;
		activeApplyJobId = null;
		errorMessage = null;
		applyProgress = {
			clustersProcessed: 0,
			clustersTotal: selectedClustersCount,
			playsRemoved: 0,
			playsSkipped: 0
		};

		try {
			const started: ReconcileApplyJobResponse = await startReconcileApplyJob(
				{
					previewId,
					excludedClusterIds: Array.from(excludedClusterIds)
				},
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelOrDeleteReconcileApplyJob(started.jobId);
				applyAbortController = null;
				applying = false;
				applyProgress = null;
				return null;
			}
			activeApplyJobId = started.jobId;
			applyProgress = started.progress;
			// Hand off polling to the background so ConfirmDialog closes and exposes inline progress + Cancel
			void pollActiveApplyJob(started.jobId, controller);
			return null;
		} catch (err) {
			applyAbortController = null;
			activeApplyJobId = null;
			applying = false;
			applyProgress = null;
			if (err instanceof Error && err.name === 'AbortError') {
				return null;
			}
			const detail =
				err instanceof MiruApiError
					? err.detail
					: 'Duplicate removal failed unexpectedly. Please try again.';
			if (
				err instanceof MiruApiError &&
				(err.status === 404 ||
					(err.status === 409 && err.detail.toLowerCase().includes('already been applied')))
			) {
				clearDeadPreview('This duplicate preview has expired or was already applied. Run a fresh scan.');
			} else {
				errorMessage = detail;
			}
			return detail;
		}
	}

	async function cancelApplyJob() {
		const jobId = activeApplyJobId;
		applyAbortController?.abort();
		if (jobId) {
			await cancelOrDeleteReconcileApplyJob(jobId);
		}
	}

	onDestroy(() => {
		scanAbortController?.abort();
		pairsAbortController?.abort();
		applyAbortController?.abort();
		const previewIdToClean = activePreviewId ?? preview?.previewId ?? null;
		if (previewIdToClean) {
			void cancelOrDeleteReconcilePreview(previewIdToClean);
		}
	});
</script>

<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<Layers class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Duplicate History Reconciliation
			</h2>
		</div>
		<p class="mt-0.5 text-xs text-fg-muted text-pretty">
			Scan watch history for overlapping duplicate plays across servers or imports, review every Keep vs. Remove pair, and permanently remove selected duplicates while keeping all analytics rollups in sync.
		</p>
	</div>

	<!-- Scan Configuration -->
	<div class="flex flex-col divide-y divide-border">
		<div class="flex flex-col gap-3 px-4 py-4">
			<div class="flex flex-col gap-1.5 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<label for="reconcile-preferred-server" class="font-heading text-xs font-semibold text-fg-primary">
						Preferred Server
					</label>
					<p class="mt-0.5 text-xs text-fg-muted text-pretty">
						Breaks ties between rich plays. Full stream telemetry always wins over sparse native imports.
					</p>
				</div>
				<div class="w-full shrink-0 sm:w-72">
					<Select
						id="reconcile-preferred-server"
						options={preferredServerOptions}
						bind:value={preferredServerId}
						disabled={scanning || applying}
					/>
				</div>
			</div>

			<div class="flex items-start justify-between gap-3 pt-1">
				<div class="min-w-0">
					<label for="reconcile-include-same-server" class="font-heading text-xs font-semibold text-fg-primary">
						Include same-server overlaps
					</label>
					<p class="mt-0.5 text-xs text-fg-muted text-pretty">
						Detect duplicate plays recorded twice on the same server (for example, live tracking plus an external import).
					</p>
				</div>
				<Switch
					id="reconcile-include-same-server"
					checked={includeSameServer}
					disabled={scanning || applying}
					onCheckedChange={(next) => {
						includeSameServerExplicit = true;
						includeSameServer = next;
					}}
				/>
			</div>
		</div>

		<!-- Collapsible Scope & Filters -->
		<div class="px-4 py-3">
			<button
				type="button"
				aria-expanded={filtersOpen}
				aria-controls="reconcile-scope-filters"
				onclick={() => (filtersOpen = !filtersOpen)}
				class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<span>
					Date range &amp; tolerance{sinceDate || untilDate || toleranceSeconds !== 300 ? ' (customized)' : ''}
				</span>
				<ChevronDown
					aria-hidden="true"
					class={filtersOpen
						? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
						: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
				/>
			</button>
			<div
				id="reconcile-scope-filters"
				class="miru-collapse"
				data-open={filtersOpen ? 'true' : 'false'}
				aria-hidden={!filtersOpen}
				inert={!filtersOpen}
			>
				<div class="miru-collapse-inner">
					<div class="grid grid-cols-1 gap-3 pt-3 sm:grid-cols-3">
						<div class="flex flex-col gap-1.5">
							<label for="reconcile-since-date" class="font-heading text-xs font-semibold text-fg-primary">
								From date (UTC)
							</label>
							<DatePicker
								id="reconcile-since-date"
								ariaLabel="Scan history from date"
								bind:value={sinceDate}
								disabled={scanning || applying}
							/>
						</div>
						<div class="flex flex-col gap-1.5">
							<label for="reconcile-until-date" class="font-heading text-xs font-semibold text-fg-primary">
								To date (UTC)
							</label>
							<DatePicker
								id="reconcile-until-date"
								ariaLabel="Scan history to date"
								bind:value={untilDate}
								disabled={scanning || applying}
							/>
						</div>
						<div class="flex flex-col gap-1.5">
							<label for="reconcile-tolerance" class="font-heading text-xs font-semibold text-fg-primary">
								Match window (seconds)
							</label>
							<input
								id="reconcile-tolerance"
								type="number"
								min={1}
								max={3600}
								bind:value={toleranceSeconds}
								disabled={scanning || applying}
								class="h-9 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary tabular-nums focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50"
							/>
						</div>
					</div>
				</div>
			</div>
		</div>

		<!-- Scan Action Bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="text-xs text-fg-muted text-pretty">
				Read-only preview runs first — nothing is deleted until you confirm.
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if scanning}
					<Button variant="outline" size="md" onclick={cancelPreviewScan}>
						<X class="h-3.5 w-3.5" />
						Cancel Scan
					</Button>
				{/if}
				<Button
					variant="primary"
					size="md"
					disabled={scanning || applying}
					onclick={() => void runPreviewScan()}
				>
					<Search class="h-3.5 w-3.5" />
					{scanning ? 'Scanning…' : 'Scan for Duplicates'}
				</Button>
			</div>
		</div>
	</div>

	<!-- Async Scan Progress -->
	{#if scanning && previewProgress}
		<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
			<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
				<span class="font-medium text-fg-primary">
					Scanning viewers ({previewProgress.viewersScanned} / {previewProgress.viewersTotal || '…'}) ·
					{previewProgress.playsScanned.toLocaleString()} plays ·
					{previewProgress.clustersFound.toLocaleString()} duplicate cluster{previewProgress.clustersFound === 1 ? '' : 's'}
				</span>
			</div>
			<div
				role="progressbar"
				aria-label="Duplicate scan progress"
				aria-valuemin={0}
				aria-valuemax={100}
				aria-valuenow={previewProgress.viewersTotal > 0 ? Math.round((previewProgress.viewersScanned / previewProgress.viewersTotal) * 100) : undefined}
				class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
			>
				{#if previewProgress.viewersTotal > 0}
					<div
						class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
						style:transform={`scaleX(${Math.min(1, previewProgress.viewersScanned / previewProgress.viewersTotal).toFixed(4)})`}
					></div>
				{:else}
					<div class="h-full w-2/5 rounded-full bg-accent animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
				{/if}
			</div>
		</div>
	{/if}

	<!-- Async Apply Progress -->
	{#if applying && applyProgress}
		<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
			<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
				<span class="font-medium text-fg-primary">
					Removing duplicates… {applyProgress.clustersProcessed.toLocaleString()} / {applyProgress.clustersTotal.toLocaleString()} clusters · {applyProgress.playsRemoved.toLocaleString()} removed
				</span>
				<Button variant="outline" size="sm" onclick={cancelApplyJob}>
					<X class="h-3 w-3" />
					Cancel
				</Button>
			</div>
			<div
				role="progressbar"
				aria-label="Duplicate removal progress"
				aria-valuemin={0}
				aria-valuemax={100}
				class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
			>
				<div class="h-full w-2/5 rounded-full bg-danger animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
			</div>
		</div>
	{/if}

	<!-- Error Banner -->
	{#if errorMessage}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="border-t border-border bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			{errorMessage}
		</div>
	{/if}

	<!-- Completed Apply Report -->
	{#if applyReport}
		<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
			<div class="flex flex-wrap items-center gap-2">
				<StatusBadge tone="success">Reconciliation complete</StatusBadge>
				<span class="text-xs text-fg-muted">
					All analytics rollups and caches have been updated.
				</span>
			</div>
			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-4">
				<div>
					<p class="text-xs font-medium text-fg-muted">Plays Removed</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{applyReport.playsRemoved.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Clusters Applied</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{applyReport.clustersApplied.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Excluded</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{applyReport.clustersExcluded.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Watch Time Reclaimed</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{formatDurationSec(applyReport.watchDurationSecRemoved)}
					</p>
				</div>
			</div>
		</div>
	{/if}

	<!-- Completed Preview Results -->
	{#if preview && summary}
		<div class="flex flex-col gap-4 border-t border-border px-4 py-4">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex items-center gap-2">
					<StatusBadge tone={summary.duplicateClusterCount > 0 ? 'warning' : 'success'}>
						{summary.duplicateClusterCount > 0 ? 'Preview ready' : 'No duplicates found'}
					</StatusBadge>
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{summary.scannedPlays.toLocaleString()} plays scanned
					</span>
				</div>
				{#if summary.duplicateClusterCount > 0}
					<span class="text-xs text-fg-muted">
						Tip: take a snapshot in
						{#if onNavigateToBackups}
							<button
								type="button"
								onclick={onNavigateToBackups}
								class="cursor-pointer font-medium text-accent-hi underline-offset-2 hover:underline"
							>
								Admin → Backups
							</button>
						{:else}
							<a href="/admin#backups" class="font-medium text-accent-hi underline-offset-2 hover:underline">
								Admin → Backups
							</a>
						{/if}
						before removing rows.
					</span>
				{/if}
			</div>

			{#if summary.unlinkedMultiServerUserCount > 0}
				<div class="flex items-start gap-2 rounded-lg bg-elevated/60 px-3 py-2.5 text-xs text-fg-secondary">
					<Users class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<p class="text-pretty">
						<span class="font-mono font-semibold text-fg-primary tabular-nums">{summary.unlinkedMultiServerUserCount}</span>
						user{summary.unlinkedMultiServerUserCount === 1 ? ' is' : 's are'} not linked across servers yet. Cross-server matching only groups profiles linked to the same person in
						<a href="/users" class="font-medium text-accent-hi underline-offset-2 hover:underline">People</a>.
					</p>
				</div>
			{/if}

			{#if showSingleServerSuggestion}
				<div class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-accent-soft/45 px-3 py-2.5 text-xs text-fg-secondary">
					<p class="text-pretty">
						No multi-server accounts are linked yet, so cross-server scan checked 0 cross-server pairs. Enable same-server overlaps to check duplicates within a server.
					</p>
					<Button
						variant="outline"
						size="sm"
						onclick={() => void runPreviewScan(true)}
					>
						Scan Same-Server Overlaps
					</Button>
				</div>
			{/if}

			<!-- KPI Strip -->
			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-5">
				<div>
					<p class="text-xs font-medium text-fg-muted">Plays Scanned</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{summary.scannedPlays.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Duplicate Clusters</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{summary.duplicateClusterCount.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Selected to Remove</p>
					<p class="mt-0.5 font-mono text-base font-bold text-danger tabular-nums">
						{selectedPlaysToRemoveCount.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Duplicate Watch Time</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{formatDurationSec(selectedWatchDurationSecToRemove)}
					</p>
				</div>
				{#if summary.ambiguousClusterCount > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Ambiguous (Skipped)</p>
						<p class="mt-0.5 font-mono text-base font-bold text-warning tabular-nums">
							{summary.ambiguousClusterCount.toLocaleString()}
						</p>
					</div>
				{/if}
			</div>

			<!-- Server Breakdown -->
			{#if summary.serverBreakdown.length > 0}
				<div class="flex flex-wrap items-center gap-2 border-t border-border pt-3">
					<span class="text-xs font-medium text-fg-muted">Affected servers:</span>
					{#each summary.serverBreakdown as srv (srv.serverId)}
						<span class="inline-flex items-center gap-1.5 rounded-md border border-border bg-elevated/45 px-2 py-1 text-xs">
							<ServerBadge serverType={srv.serverType} compact />
							<span class="font-medium text-fg-primary">{srv.serverName}</span>
							<span class="font-mono text-fg-muted tabular-nums">
								keep {srv.keepCount} · remove {srv.removeCount}
							</span>
						</span>
					{/each}
				</div>
			{/if}

			<!-- Matched Pairs Review List -->
			{#if summary.duplicateClusterCount === 0}
				<div class="flex items-center gap-2 rounded-lg bg-elevated/40 px-3 py-4 text-xs text-fg-secondary">
					<CheckCircle2 class="h-4 w-4 shrink-0 text-success" />
					<span>Your watch history has no overlapping duplicate clusters under these scan settings.</span>
				</div>
			{:else}
				<div class="flex flex-col gap-2 border-t border-border pt-3">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Review Keep vs. Remove Pairs
						</h3>
						{#if excludedClusterIds.size > 0}
							<span class="text-xs text-fg-muted">
								{excludedClusterIds.size} cluster{excludedClusterIds.size === 1 ? '' : 's'} excluded from removal
							</span>
						{/if}
					</div>

					{#if pairsLoading}
						<p class="py-4 text-center text-xs text-fg-muted">Loading duplicate pairs…</p>
					{:else if pairsPage && pairsPage.items.length > 0}
						<div class="flex flex-col divide-y divide-border rounded-lg border border-border">
							{#each pairsPage.items as pair (pair.clusterId)}
								{@const included = !excludedClusterIds.has(pair.clusterId)}
								<div class={included ? 'flex flex-col gap-2.5 p-3' : 'flex flex-col gap-2.5 bg-elevated/25 p-3 opacity-60'}>
									<div class="flex items-start justify-between gap-3">
										<label class="flex min-w-0 flex-1 cursor-pointer items-start gap-2.5">
											<Checkbox
												aria-label={`Remove duplicate plays for ${pair.keeper.title}`}
												checked={included}
												disabled={applying}
												onCheckedChange={(next) => toggleClusterSelection(pair.clusterId, next)}
											/>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary">
													{formatReconcileMediaTitle(pair.keeper)}
												</p>
												<p class="mt-0.5 text-xs text-fg-muted">
													{pair.keeper.username} · {formatTimestamp(pair.keeper.stoppedAtMs, preferencesStore.prefs)}
												</p>
											</div>
										</label>
										<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
											-{formatDurationSec(pair.watchDurationSecToRemove)}
										</span>
									</div>

									<div class="grid grid-cols-1 gap-2 pl-6 sm:grid-cols-2">
										<!-- Keep Card -->
										<div class="flex flex-col gap-1 rounded-md border border-border bg-elevated/40 px-2.5 py-2 text-xs">
											<div class="flex flex-wrap items-center gap-1.5">
												<StatusBadge tone="success">Keep</StatusBadge>
												<ServerBadge serverType={pair.keeper.serverType} compact />
												<span class="font-medium text-fg-primary">{pair.keeper.serverName}</span>
												<Tag tone="neutral">{formatProvenanceLabel(pair.keeper.provenanceTier)}</Tag>
											</div>
											<p class="text-fg-secondary text-pretty">
												{formatPlayTelemetrySummary(pair.keeper)}
											</p>
											<p class="font-mono text-[11px] text-fg-muted tabular-nums">
												{formatDurationSec(pair.keeper.watchedDurationSec)} · {Math.round(pair.keeper.completionPercent)}% · score {pair.keeper.richnessScore}/9
											</p>
										</div>

										<!-- Remove Card(s) -->
										<div class="flex flex-col gap-1.5">
											{#each pair.losers as loser (loser.historyId)}
												<div class="flex flex-col gap-1 rounded-md border border-border bg-danger-soft/35 px-2.5 py-2 text-xs">
													<div class="flex flex-wrap items-center gap-1.5">
														<StatusBadge tone="danger">Remove</StatusBadge>
														<ServerBadge serverType={loser.serverType} compact />
														<span class="font-medium text-fg-primary">{loser.serverName}</span>
														<Tag tone="neutral">{formatProvenanceLabel(loser.provenanceTier)}</Tag>
													</div>
													<p class="text-fg-secondary text-pretty">
														{formatPlayTelemetrySummary(loser)}
													</p>
													<p class="font-mono text-[11px] text-fg-muted tabular-nums">
														{formatDurationSec(loser.watchedDurationSec)} · {Math.round(loser.completionPercent)}% · score {loser.richnessScore}/9
													</p>
												</div>
											{/each}
										</div>
									</div>
								</div>
							{/each}
						</div>
					{:else if pairsPage && pairsPage.items.length === 0 && pairsOffset > 0}
						<p class="py-4 text-center text-xs text-fg-muted">
							No remaining duplicate pairs on this page.
						</p>
					{/if}

					{#if pairsPage && (pairsPage.total > PAIRS_PAGE_SIZE || pairsOffset > 0)}
						<div class="flex items-center justify-between gap-2 pt-1 text-xs text-fg-muted">
							<span class="font-mono tabular-nums">
								{#if pairsPage.items.length > 0}
									Showing {pairsOffset + 1}–{Math.min(pairsOffset + pairsPage.items.length, pairsPage.total)} of {pairsPage.total.toLocaleString()}
								{:else}
									Page offset {pairsOffset + 1} of {pairsPage.total.toLocaleString()}
								{/if}
							</span>
							<div class="flex items-center gap-2">
								<Button
									variant="outline"
									size="sm"
									disabled={!hasPrevPage || pairsLoading}
									onclick={() => preview && void loadPairsPage(preview.previewId, Math.max(0, pairsOffset - PAIRS_PAGE_SIZE))}
								>
									Previous
								</Button>
								<Button
									variant="outline"
									size="sm"
									disabled={!hasNextPage || pairsLoading}
									onclick={() => preview && void loadPairsPage(preview.previewId, pairsOffset + PAIRS_PAGE_SIZE)}
								>
									Next
								</Button>
							</div>
						</div>
					{/if}

					<!-- Apply Bar -->
					<div class="flex flex-wrap items-center justify-between gap-3 border-t border-border pt-3">
						<p class="text-xs text-fg-muted">
							Uncheck any pair you want to leave untouched.
						</p>
						<Button
							variant="destructiveSolid"
							size="md"
							disabled={selectedClustersCount === 0 || applying}
							onclick={() => (confirmOpen = true)}
						>
							<Trash2 class="h-3.5 w-3.5" />
							Remove {selectedPlaysToRemoveCount.toLocaleString()} Duplicate Play{selectedPlaysToRemoveCount === 1 ? '' : 's'}
						</Button>
					</div>
				</div>
			{/if}

			<!-- Ambiguous Clusters Callout -->
			{#if summary.ambiguousClusterCount > 0}
				<div class="rounded-lg border border-border bg-warning-soft/45 px-3 py-2.5 text-xs">
					<button
						type="button"
						aria-expanded={ambiguousOpen}
						aria-controls="reconcile-ambiguous-list"
						onclick={() => (ambiguousOpen = !ambiguousOpen)}
						class="flex w-full cursor-pointer items-center justify-between gap-2 text-left font-semibold text-fg-primary"
					>
						<span class="flex items-center gap-1.5">
							<AlertTriangle class="h-3.5 w-3.5 shrink-0 text-warning" />
							{summary.ambiguousClusterCount} ambiguous overlap group{summary.ambiguousClusterCount === 1 ? '' : 's'} skipped for safety
						</span>
						<ChevronDown
							aria-hidden="true"
							class={ambiguousOpen
								? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200'
								: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200'}
						/>
					</button>
					<p class="mt-1 text-fg-secondary text-pretty">
						Chained 3+ overlapping plays are never auto-deleted so back-to-back rewatches stay safe.
					</p>
					{#if ambiguousOpen && summary.ambiguousSamples.length > 0}
						<ul id="reconcile-ambiguous-list" class="mt-2 flex flex-col gap-1.5 border-t border-border/60 pt-2">
							{#each summary.ambiguousSamples as group, idx (idx)}
								{@const first = group.plays[0]}
								<li class="text-fg-secondary">
									<span class="font-medium text-fg-primary">{first ? formatReconcileMediaTitle(first) : 'Play group'}</span>
									({group.plays.length} overlapping plays across {group.plays.map((p) => p.serverName).join(', ')})
								</li>
							{/each}
						</ul>
					{/if}
				</div>
			{/if}
		</div>
	{/if}
</section>

<ConfirmDialog
	open={confirmOpen}
	onOpenChange={(next) => (confirmOpen = next)}
	id="reconcile-apply"
	title="Permanently remove duplicate plays?"
	target={`${selectedPlaysToRemoveCount.toLocaleString()} duplicate play${selectedPlaysToRemoveCount === 1 ? '' : 's'}`}
	targetMeta={`${selectedClustersCount.toLocaleString()} cluster${selectedClustersCount === 1 ? '' : 's'}${excludedClusterIds.size > 0 ? ` · ${excludedClusterIds.size} excluded` : ''}`}
	description="This permanently deletes the selected duplicate rows and updates all 9 analytics rollup tables. Each surviving keeper is re-verified inside the write transaction before any duplicate is removed."
	confirmLabel={`Remove ${selectedPlaysToRemoveCount.toLocaleString()} Play${selectedPlaysToRemoveCount === 1 ? '' : 's'}`}
	busyLabel="Removing duplicates…"
	holdToConfirm={true}
	holdLabel="Hold to permanently remove"
	onconfirm={executeConfirmedApply}
/>
