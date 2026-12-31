<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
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
		ReconcilePlayDetailDto,
		ReconcilePreviewProgressDto,
		ReconcilePreviewResponse
	} from '$api/types';
	import ImportCollapsibleSection from '$components/miru/imports/ImportCollapsibleSection.svelte';
	import ImportProgressBar from '$components/miru/imports/ImportProgressBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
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
	import {
		formatDurationSec,
		formatTimeRange,
		formatTimeRangeFull,
		formatTimestamp
	} from '$lib/format/datetime';
	import { preferencesStore } from '$stores/preferences.svelte';

	const AUTO_PREFERRED_SERVER = '__auto__';
	const PAIRS_PAGE_SIZE = 50;

	interface Props {
		servers: ReadonlyArray<AdminServerStatusDto>;
		onReconcileCompleted?: () => void | Promise<void>;
		onNavigateToBackups?: () => void;
		onActivityChange?: (active: boolean) => void;
	}

	let { servers, onReconcileCompleted, onNavigateToBackups, onActivityChange }: Props = $props();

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
	let previewOptionsSignature = $state<string | null>(null);
	let pairsPage = $state.raw<ReconcilePairsPageResponse | null>(null);
	let pairsOffset = $state(0);
	let pairsLoading = $state(false);
	let animatePairsSettle = $state(false);
	let knownClusterMeta = $state.raw<Map<string, { loserCount: number; durationSec: number }>>(
		new Map()
	);
	let excludedClusterIds = $state<Set<string>>(new Set());
	let ambiguousOpen = $state(false);

	let confirmOpen = $state(false);
	let cancellingApply = $state(false);
	const applyController = new AsyncImportController();
	let applyProgress = $state.raw<ReconcileApplyProgressDto | null>(null);
	let applyReport = $state.raw<ReconcileApplyReportDto | null>(null);
	let cancelledNotice = $state<string | null>(null);
	let errorMessage = $state<string | null>(null);

	let scanAbortController: AbortController | null = null;
	let pairsAbortController: AbortController | null = null;

	const applying = $derived(applyController.submitting);
	const destroying = $derived(applyController.destroyed);

	const currentOptionsSignature = $derived(
		`${preferredServerId}|${includeSameServer}|${sinceDate.trim()}|${untilDate.trim()}|${String(toleranceSeconds)}`
	);

	const isPreviewStale = $derived(
		preview !== null &&
			previewOptionsSignature !== null &&
			previewOptionsSignature !== currentOptionsSignature
	);

	$effect(() => {
		onActivityChange?.(scanning || applying || preview !== null);
	});

	const toleranceValidationError = $derived.by((): string | null => {
		const raw = Number(toleranceSeconds);
		if (!Number.isFinite(raw) || !Number.isInteger(raw) || raw < 1 || raw > 3600) {
			return 'Enter a whole number between 1 and 3,600 seconds.';
		}
		return null;
	});

	const dateRangeError = $derived.by((): string | null => {
		const sinceMs = parseUtcDateStart(sinceDate);
		const untilMs = parseUtcDateEnd(untilDate);
		if (sinceMs !== null && untilMs !== null && sinceMs > untilMs) {
			return 'Start date must be on or before end date.';
		}
		return null;
	});

	const applyProgressPercent = $derived.by((): number | null => {
		if (!applyProgress || applyProgress.clustersTotal <= 0) return null;
		return Math.min(
			100,
			Math.round((applyProgress.clustersProcessed / applyProgress.clustersTotal) * 100)
		);
	});

	const pageAllSelected = $derived(
		pairsPage !== null &&
			pairsPage.items.length > 0 &&
			pairsPage.items.every((pair) => !excludedClusterIds.has(pair.clusterId))
	);

	const pageNoneSelected = $derived(
		pairsPage !== null &&
			pairsPage.items.length > 0 &&
			pairsPage.items.every((pair) => excludedClusterIds.has(pair.clusterId))
	);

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

	function setAllPageClustersSelected(included: boolean) {
		if (!pairsPage || pairsPage.items.length === 0) return;
		const next = new Set(excludedClusterIds);
		for (const pair of pairsPage.items) {
			if (included) {
				next.delete(pair.clusterId);
			} else {
				next.add(pair.clusterId);
			}
		}
		excludedClusterIds = next;
	}

	function clearDeadPreview(detail: string) {
		preview = null;
		pairsPage = null;
		pairsOffset = 0;
		animatePairsSettle = false;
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
				animatePairsSettle = pairsPage !== null && page.offset !== pairsOffset;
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
		if (toleranceValidationError) {
			filtersOpen = true;
			errorMessage = toleranceValidationError;
			return;
		}
		const sinceMs = parseUtcDateStart(sinceDate);
		const untilMs = parseUtcDateEnd(untilDate);
		if (dateRangeError) {
			filtersOpen = true;
			errorMessage = dateRangeError;
			return;
		}
		if (overrideIncludeSameServer !== undefined) {
			includeSameServerExplicit = true;
			includeSameServer = overrideIncludeSameServer;
		}
		const optionsSig = `${preferredServerId}|${includeSameServer}|${sinceDate.trim()}|${untilDate.trim()}|${String(toleranceSeconds)}`;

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
		previewOptionsSignature = null;
		pairsPage = null;
		pairsOffset = 0;
		animatePairsSettle = false;
		knownClusterMeta = new Map();
		excludedClusterIds = new Set();
		ambiguousOpen = false;
		applyReport = null;
		cancelledNotice = null;
		errorMessage = null;
		previewProgress = { viewersScanned: 0, viewersTotal: 0, playsScanned: 0, clustersFound: 0 };

		try {
			const safeTol = Math.round(Number(toleranceSeconds));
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
			previewOptionsSignature = optionsSig;
			if ((completed.summary?.duplicateClusterCount ?? 0) > 0) {
				await loadPairsPage(completed.previewId, 0);
				if (controller.signal.aborted) {
					preview = null;
					previewOptionsSignature = null;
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
			cancelledNotice = 'Duplicate scan cancelled. No history rows were modified.';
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
			cancelledNotice = null;
			preview = null;
			previewOptionsSignature = null;
			pairsPage = null;
			knownClusterMeta = new Map();
			excludedClusterIds = new Set();
			await onReconcileCompleted?.();
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				const removedSoFar = applyProgress?.playsRemoved ?? 0;
				const processedSoFar = applyProgress?.clustersProcessed ?? 0;
				cancelledNotice =
					removedSoFar > 0
						? `Duplicate removal cancelled after removing ${removedSoFar.toLocaleString()} play${removedSoFar === 1 ? '' : 's'} (${processedSoFar.toLocaleString()} cluster${processedSoFar === 1 ? '' : 's'}). Run a fresh scan to review any remaining duplicates.`
						: 'Duplicate removal cancelled. Run a fresh scan to verify whether any duplicates remain.';
				// Partial chunks may have committed before cancellation; clear dead preview so user re-scans cleanly
				preview = null;
				previewOptionsSignature = null;
				pairsPage = null;
				knownClusterMeta = new Map();
				excludedClusterIds = new Set();
				if (!destroying) {
					await onReconcileCompleted?.();
				}
			} else {
				const detail =
					err instanceof MiruApiError
						? err.detail
						: 'Duplicate removal failed unexpectedly. Run a fresh scan to verify remaining duplicates.';
				clearDeadPreview(detail);
			}
		} finally {
			applyController.finishRun(controller);
			applyProgress = null;
		}
	}

	async function executeConfirmedApply(): Promise<string | null> {
		if (
			!preview ||
			selectedClustersCount === 0 ||
			scanning ||
			pairsLoading ||
			isPreviewStale ||
			((preview.summary?.duplicateClusterCount ?? 0) > 0 && pairsPage === null)
		) {
			return null;
		}
		const previewId = preview.previewId;
		const controller = applyController.beginRun(false);
		cancelledNotice = null;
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
				applyController.finishRun(controller);
				applyProgress = null;
				return null;
			}
			applyController.activeJobId = started.jobId;
			applyProgress = started.progress;
			// Hand off polling to the background so ConfirmDialog closes and exposes inline progress + Cancel
			void pollActiveApplyJob(started.jobId, controller);
			return null;
		} catch (err) {
			applyController.finishRun(controller);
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
		if (cancellingApply) return;
		const jobId = applyController.activeJobId;
		cancellingApply = true;
		try {
			if (jobId) {
				await cancelOrDeleteReconcileApplyJob(jobId);
			}
			applyController.abort();
		} finally {
			cancellingApply = false;
		}
	}

	onDestroy(() => {
		scanAbortController?.abort();
		pairsAbortController?.abort();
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
						mobileTouchTarget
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
						Match overlaps from different sources on the same server (for example, live tracking plus an import); same-source sessions and different devices are skipped.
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
		<ImportCollapsibleSection
			id="reconcile-scope-filters"
			label={`Date range & tolerance${toleranceValidationError || dateRangeError ? ' (invalid)' : sinceDate || untilDate || toleranceSeconds !== 300 ? ' (customized)' : ''}`}
			bind:open={filtersOpen}
		>
			<div class="grid grid-cols-1 gap-3 pt-3 sm:grid-cols-3">
						<div class="flex flex-col gap-1.5">
							<div class="flex min-h-11 items-center justify-between gap-2 sm:min-h-7">
								<label for="reconcile-since-date" class="font-heading text-xs font-semibold text-fg-primary">
									From date (UTC)
								</label>
								{#if sinceDate}
									<button
										type="button"
										disabled={scanning || applying}
										onclick={() => (sinceDate = '')}
										class="inline-flex min-h-11 cursor-pointer items-center rounded-md px-2 text-xs font-medium text-accent-hi transition-colors hover:bg-elevated hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:min-h-7 sm:px-1.5"
									>
										Clear
									</button>
								{/if}
							</div>
							<DatePicker
								id="reconcile-since-date"
								ariaLabel="Scan history from date"
								bind:value={sinceDate}
								disabled={scanning || applying}
								fullWidth
							/>
						</div>
						<div class="flex flex-col gap-1.5">
							<div class="flex min-h-11 items-center justify-between gap-2 sm:min-h-7">
								<label for="reconcile-until-date" class="font-heading text-xs font-semibold text-fg-primary">
									To date (UTC)
								</label>
								{#if untilDate}
									<button
										type="button"
										disabled={scanning || applying}
										onclick={() => (untilDate = '')}
										class="inline-flex min-h-11 cursor-pointer items-center rounded-md px-2 text-xs font-medium text-accent-hi transition-colors hover:bg-elevated hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:min-h-7 sm:px-1.5"
									>
										Clear
									</button>
								{/if}
							</div>
							<DatePicker
								id="reconcile-until-date"
								ariaLabel="Scan history to date"
								bind:value={untilDate}
								disabled={scanning || applying}
								fullWidth
							/>
						</div>
						<div class="flex flex-col gap-1.5">
							<div class="flex min-h-11 items-center sm:min-h-7">
								<label for="reconcile-tolerance" class="font-heading text-xs font-semibold text-fg-primary">
									Match window (seconds)
								</label>
							</div>
							<input
								id="reconcile-tolerance"
								type="number"
								min={1}
								max={3600}
								aria-invalid={toleranceValidationError ? 'true' : undefined}
								aria-describedby={filtersOpen && toleranceValidationError
									? 'reconcile-tolerance-error'
									: 'reconcile-tolerance-hint'}
								bind:value={toleranceSeconds}
								disabled={scanning || applying}
								class={toleranceValidationError
									? 'min-h-11 w-full rounded-lg border border-danger bg-canvas px-3 font-mono text-base text-fg-primary tabular-nums focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm'
									: 'min-h-11 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-base text-fg-primary tabular-nums focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm'}
							/>
							{#if filtersOpen && toleranceValidationError}
								<p id="reconcile-tolerance-error" role="alert" class="text-xs text-danger">
									{toleranceValidationError}
								</p>
							{:else}
								<p id="reconcile-tolerance-hint" class="text-xs text-fg-muted text-pretty">
									Plays by the same viewer for the same title within this window (±5 min default) are grouped as duplicates.
								</p>
							{/if}
						</div>
						{#if filtersOpen && dateRangeError}
							<p id="reconcile-date-range-error" role="alert" class="text-xs text-danger sm:col-span-3">
								{dateRangeError}
							</p>
						{/if}
					</div>
		</ImportCollapsibleSection>

		{#if !filtersOpen && (dateRangeError || toleranceValidationError)}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-2 bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				<span class="min-w-0 flex-1 break-words [overflow-wrap:anywhere]">
					{dateRangeError ?? toleranceValidationError}
				</span>
				<Button
					variant="outline"
					size="sm"
					onclick={() => (filtersOpen = true)}
					class="min-h-11 shrink-0 sm:min-h-8"
				>
					Show filters
				</Button>
			</div>
		{/if}

		<!-- Scan Action Bar -->
		<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
			<p class="text-xs text-fg-muted text-pretty">
				Read-only preview runs first — nothing is deleted until you confirm.
			</p>
			<div class="flex flex-wrap items-center gap-2">
				{#if scanning}
					<Button
						variant="outline"
						size="md"
						onclick={cancelPreviewScan}
						class="min-h-11 sm:min-h-9"
					>
						<X class="h-3.5 w-3.5" />
						Cancel Scan
					</Button>
				{/if}
				<Button
					variant="primary"
					size="md"
					disabled={scanning || applying || toleranceValidationError !== null || dateRangeError !== null}
					onclick={() => void runPreviewScan()}
					class="min-h-11 sm:min-h-9"
				>
					<Search class="h-3.5 w-3.5" />
					{scanning ? 'Scanning…' : 'Scan for Duplicates'}
				</Button>
			</div>
		</div>
	</div>

	<!-- Async Scan Progress -->
	{#if scanning && previewProgress}
		<ImportProgressBar
			ariaLabel="Duplicate scan progress"
			value={previewProgress.viewersTotal > 0 ? Math.round((previewProgress.viewersScanned / previewProgress.viewersTotal) * 100) : null}
			ratio={previewProgress.viewersTotal > 0 ? previewProgress.viewersScanned / previewProgress.viewersTotal : null}
		>
			{#snippet status()}
				Scanning viewers (<span class="font-mono tabular-nums">{previewProgress!.viewersScanned}</span> / <span class="font-mono tabular-nums">{previewProgress!.viewersTotal || '…'}</span>) ·
				<span class="font-mono tabular-nums">{previewProgress!.playsScanned.toLocaleString()}</span> plays ·
				<span class="font-mono tabular-nums">{previewProgress!.clustersFound.toLocaleString()}</span> duplicate cluster{previewProgress!.clustersFound === 1 ? '' : 's'}
			{/snippet}
		</ImportProgressBar>
	{/if}

	<!-- Async Apply Progress -->
	{#if applying && applyProgress}
		<ImportProgressBar
			ariaLabel="Duplicate removal progress"
			tone="danger"
			value={applyProgressPercent}
			ratio={applyProgressPercent !== null ? applyProgressPercent / 100 : null}
		>
			{#snippet status()}
				Removing duplicates… <span class="font-mono tabular-nums">{applyProgress!.clustersProcessed.toLocaleString()}</span> / <span class="font-mono tabular-nums">{applyProgress!.clustersTotal.toLocaleString()}</span> clusters · <span class="font-mono tabular-nums">{applyProgress!.playsRemoved.toLocaleString()}</span> removed
			{/snippet}
			{#snippet aside()}
				<div class="flex items-center gap-2">
					{#if applyProgressPercent !== null}
						<span class="font-mono text-xs text-fg-muted tabular-nums">
							{applyProgressPercent}%
						</span>
					{/if}
					<Button
						variant="outline"
						size="sm"
						disabled={cancellingApply}
						onclick={() => void cancelApplyJob()}
						class="min-h-11 sm:min-h-8"
					>
						<X class="h-3 w-3" />
						{cancellingApply ? 'Cancelling…' : 'Cancel'}
					</Button>
				</div>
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
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<StatusBadge tone="success">Reconciliation complete</StatusBadge>
					<span class="text-xs text-fg-muted">
						History, Stats, and Year in Review totals have been updated.
					</span>
				</div>
				<a href="/history" class={buttonVariants({ variant: 'outline', size: 'sm', class: 'min-h-11 sm:min-h-8' })}>
					View History
					<ArrowRight class="h-3.5 w-3.5" />
				</a>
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
					<span class="text-xs text-fg-muted">
						<span class="font-mono tabular-nums">{summary.scannedPlays.toLocaleString()}</span> plays scanned
					</span>
				</div>
				{#if summary.duplicateClusterCount > 0}
					<span class="text-xs text-fg-muted">
						Tip: take a snapshot in
						{#if onNavigateToBackups}
							<button
								type="button"
								onclick={onNavigateToBackups}
								class="cursor-pointer rounded-xs font-medium text-accent-hi underline-offset-2 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								Admin → Backups
							</button>
						{:else}
							<a
								href="/admin#backups"
								class="rounded-xs font-medium text-accent-hi underline-offset-2 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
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
						<a
							href="/users"
							class="rounded-xs font-medium text-accent-hi underline-offset-2 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>People</a>.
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
						class="min-h-11 sm:min-h-8"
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
						<span class="inline-flex max-w-full flex-wrap items-center gap-1.5 rounded-md bg-elevated/55 px-2.5 py-1 text-xs">
							<ServerBadge serverType={srv.serverType} compact />
							<span class="min-w-0 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">{srv.serverName}</span>
							<span class="text-fg-muted">
								keep <span class="font-mono tabular-nums">{srv.keepCount.toLocaleString()}</span> · remove <span class="font-mono tabular-nums">{srv.removeCount.toLocaleString()}</span>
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
						<div class="flex flex-wrap items-center gap-2">
							<h3 class="font-heading text-xs font-semibold text-fg-primary">
								Review Keep vs. Remove Pairs
							</h3>
							{#if excludedClusterIds.size > 0}
								<span class="text-xs text-fg-muted">
									(<span class="font-mono tabular-nums">{excludedClusterIds.size.toLocaleString()}</span> excluded)
								</span>
							{/if}
						</div>
						{#if pairsPage && pairsPage.items.length > 0 && !pairsLoading}
							<div class="flex flex-wrap items-center gap-2">
								<Button
									variant="outline"
									size="sm"
									disabled={applying || pageAllSelected}
									onclick={() => setAllPageClustersSelected(true)}
									class="min-h-11 sm:min-h-8"
								>
									Select all on page
								</Button>
								<Button
									variant="outline"
									size="sm"
									disabled={applying || pageNoneSelected}
									onclick={() => setAllPageClustersSelected(false)}
									class="min-h-11 sm:min-h-8"
								>
									Deselect all on page
								</Button>
							</div>
						{/if}
					</div>

					{#if pairsLoading}
						<div role="status" aria-busy="true" class="flex flex-col gap-2">
							<span class="sr-only">Loading duplicate pairs…</span>
							{#each [0, 1, 2] as idx (idx)}
								<div class="flex flex-col gap-2.5 rounded-lg bg-elevated/40 p-3">
									<div class="flex items-center justify-between gap-3">
										<Skeleton class="h-4 w-48" />
										<Skeleton tone="muted" class="h-3.5 w-16" />
									</div>
									<div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
										<Skeleton tone="muted" class="h-16 w-full rounded-md" />
										<Skeleton tone="muted" class="h-16 w-full rounded-md" />
									</div>
								</div>
							{/each}
						</div>
					{:else if pairsPage && pairsPage.items.length > 0}
						{#snippet reconcilePlayCard(play: ReconcilePlayDetailDto, role: 'keep' | 'remove', referenceDayMs: number)}
							<div
								class={role === 'keep'
									? 'flex flex-col gap-1 rounded-md bg-elevated/55 px-2.5 py-2 text-xs'
									: 'flex flex-col gap-1 rounded-md bg-danger-soft/40 px-2.5 py-2 text-xs'}
							>
								<div class="flex flex-wrap items-center gap-x-1.5 gap-y-1">
									<StatusBadge tone={role === 'keep' ? 'success' : 'danger'}>
										{role === 'keep' ? 'Keep' : 'Remove'}
									</StatusBadge>
									<ServerBadge serverType={play.serverType} compact />
									<span class="min-w-0 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">{play.serverName}</span>
									<Tag tone="neutral">{formatProvenanceLabel(play.provenanceTier)}</Tag>
									<time
										datetime={Number.isFinite(play.startedAtMs) && play.startedAtMs > 0
											? new Date(play.startedAtMs).toISOString()
											: undefined}
										title={formatTimeRangeFull(play.startedAtMs, play.stoppedAtMs, preferencesStore.prefs)}
										class="ml-auto shrink-0 font-mono text-xs text-fg-secondary tabular-nums"
									>
										{formatTimeRange(play.startedAtMs, play.stoppedAtMs, preferencesStore.prefs, referenceDayMs)}
									</time>
								</div>
								<p class="break-words text-fg-secondary text-pretty [overflow-wrap:anywhere]">
									{formatPlayTelemetrySummary(play)}
								</p>
								<p class="text-xs text-fg-muted">
									<span class="font-mono tabular-nums">{formatDurationSec(play.watchedDurationSec)}</span> · <span class="font-mono tabular-nums">{Math.round(play.completionPercent)}%</span> · Telemetry completeness: <span class="font-mono tabular-nums">{play.richnessScore}/9</span>
								</p>
							</div>
						{/snippet}

						{#key pairsPage.offset}
							<div
								class={animatePairsSettle
									? 'animate-content-settle flex flex-col divide-y divide-border rounded-lg bg-canvas/45'
									: 'flex flex-col divide-y divide-border rounded-lg bg-canvas/45'}
							>
								{#each pairsPage.items as pair (pair.clusterId)}
								{@const included = !excludedClusterIds.has(pair.clusterId)}
								<div class={included ? 'flex flex-col gap-2.5 p-3' : 'flex flex-col gap-2.5 bg-elevated/25 p-3 opacity-60'}>
									<div class="flex items-start justify-between gap-3">
										<label class="flex min-h-11 min-w-0 flex-1 cursor-pointer items-start gap-2.5 sm:min-h-0">
											<div class="pt-0.5">
												<Checkbox
													aria-label={`Remove duplicate plays for ${pair.keeper.title}`}
													checked={included}
													disabled={applying}
													onCheckedChange={(next) => toggleClusterSelection(pair.clusterId, next)}
												/>
											</div>
											<div class="min-w-0">
												<p
													title={formatReconcileMediaTitle(pair.keeper)}
													class="truncate font-heading text-xs font-semibold text-fg-primary"
												>
													{formatReconcileMediaTitle(pair.keeper)}
												</p>
												<p class="mt-0.5 break-words text-xs text-fg-muted [overflow-wrap:anywhere]">
													{pair.keeper.username} · {formatTimestamp(pair.keeper.stoppedAtMs, preferencesStore.prefs)}
												</p>
											</div>
										</label>
										<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
											-{formatDurationSec(pair.watchDurationSecToRemove)}
										</span>
									</div>

									<div class="grid grid-cols-1 gap-2 pl-0 sm:grid-cols-2 sm:pl-6.5">
										{@render reconcilePlayCard(pair.keeper, 'keep', pair.keeper.stoppedAtMs)}

										<div class="flex flex-col gap-1.5">
											{#each pair.losers as loser (loser.historyId)}
												{@render reconcilePlayCard(loser, 'remove', pair.keeper.stoppedAtMs)}
											{/each}
										</div>
									</div>
								</div>
							{/each}
							</div>
						{/key}
					{:else if pairsPage && pairsPage.items.length === 0 && pairsOffset > 0}
						<p class="py-4 text-center text-xs text-fg-muted">
							No remaining duplicate pairs on this page.
						</p>
					{/if}

					{#if pairsPage && (pairsPage.total > PAIRS_PAGE_SIZE || pairsOffset > 0)}
						<div class="flex items-center justify-between gap-2 pt-1 text-xs text-fg-muted">
							<span>
								{#if pairsPage.items.length > 0}
									Showing <span class="font-mono tabular-nums">{pairsOffset + 1}–{Math.min(pairsOffset + pairsPage.items.length, pairsPage.total)}</span> of <span class="font-mono tabular-nums">{pairsPage.total.toLocaleString()}</span>
								{:else}
									Page offset <span class="font-mono tabular-nums">{pairsOffset + 1}</span> of <span class="font-mono tabular-nums">{pairsPage.total.toLocaleString()}</span>
								{/if}
							</span>
							<div class="flex items-center gap-2">
								<Button
									variant="outline"
									size="sm"
									disabled={!hasPrevPage || pairsLoading}
									onclick={() => preview && void loadPairsPage(preview.previewId, Math.max(0, pairsOffset - PAIRS_PAGE_SIZE))}
									class="min-h-11 sm:min-h-8"
								>
									Previous
								</Button>
								<Button
									variant="outline"
									size="sm"
									disabled={!hasNextPage || pairsLoading}
									onclick={() => preview && void loadPairsPage(preview.previewId, pairsOffset + PAIRS_PAGE_SIZE)}
									class="min-h-11 sm:min-h-8"
								>
									Next
								</Button>
							</div>
						</div>
					{/if}

					<!-- Apply Bar -->
					<div class="flex flex-wrap items-center justify-between gap-3 border-t border-border pt-3">
						<p class="text-xs text-fg-muted">
							{#if isPreviewStale}
								Scan options changed — run a fresh scan before removing duplicates.
							{:else if pairsLoading}
								Loading duplicate pairs for review…
							{:else if summary.duplicateClusterCount > 0 && pairsPage === null}
								Duplicate pairs failed to load — run a fresh scan to review before removing.
							{:else}
								Uncheck any pair you want to leave untouched.
							{/if}
						</p>
						<Button
							variant="destructiveSolid"
							size="md"
							disabled={selectedClustersCount === 0 ||
								applying ||
								scanning ||
								pairsLoading ||
								isPreviewStale ||
								(summary.duplicateClusterCount > 0 && pairsPage === null)}
							onclick={() => (confirmOpen = true)}
							class="min-h-11 sm:min-h-9"
						>
							<Trash2 class="h-3.5 w-3.5" />
							Remove {selectedPlaysToRemoveCount.toLocaleString()} Duplicate Play{selectedPlaysToRemoveCount === 1 ? '' : 's'}
						</Button>
					</div>
				</div>
			{/if}

			<!-- Ambiguous Clusters Callout -->
			{#if summary.ambiguousClusterCount > 0}
				<div class="rounded-lg bg-warning-soft/55 px-3 py-2.5 text-xs">
					{#if summary.ambiguousSamples.length > 0}
						<button
							type="button"
							aria-expanded={ambiguousOpen}
							aria-controls="reconcile-ambiguous-list"
							onclick={() => (ambiguousOpen = !ambiguousOpen)}
							class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left font-semibold text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8 sm:py-0.5"
						>
							<span class="flex items-center gap-1.5">
								<AlertTriangle class="h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
								{summary.ambiguousClusterCount} ambiguous overlap group{summary.ambiguousClusterCount === 1 ? '' : 's'} skipped for safety
							</span>
							<ChevronDown
								aria-hidden="true"
								class={ambiguousOpen
									? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
									: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
							/>
						</button>
					{:else}
						<div class="flex items-center gap-1.5 py-0.5 font-semibold text-fg-primary">
							<AlertTriangle class="h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
							<span>
								{summary.ambiguousClusterCount} ambiguous overlap group{summary.ambiguousClusterCount === 1 ? '' : 's'} skipped for safety
							</span>
						</div>
					{/if}
					<p class="mt-1 text-fg-secondary text-pretty">
						Chained 3+ overlapping plays are never auto-deleted so back-to-back rewatches stay safe.
					</p>
					{#if summary.ambiguousSamples.length > 0}
						<div id="reconcile-ambiguous-list" hidden={!ambiguousOpen}>
							{#if ambiguousOpen}
								<ul class="mt-2 flex flex-col gap-2 border-t border-border/60 pt-2">
									{#each summary.ambiguousSamples as group, idx (idx)}
										{@const first = group.plays[0]}
										<li class="flex flex-col gap-1 text-fg-secondary">
											<div class="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
												<span class="min-w-0 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">{first ? formatReconcileMediaTitle(first) : 'Play group'}</span>
												<span class="text-fg-muted">
													<span class="font-mono tabular-nums">{group.plays.length}</span> overlapping plays
												</span>
											</div>
											<div class="flex flex-wrap items-center gap-1.5">
												{#each group.plays as play (play.historyId)}
													<span class="inline-flex max-w-full flex-wrap items-center gap-1.5 rounded-md bg-canvas/60 px-2 py-0.5 text-xs">
														<span class="min-w-0 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">{play.serverName}</span>
														{#if play.playerPlatform}
															<span class="text-fg-muted">· {play.playerPlatform}</span>
														{/if}
														<time
															datetime={Number.isFinite(play.startedAtMs) && play.startedAtMs > 0
																? new Date(play.startedAtMs).toISOString()
																: undefined}
															title={formatTimeRangeFull(play.startedAtMs, play.stoppedAtMs, preferencesStore.prefs)}
															class="font-mono text-fg-secondary tabular-nums"
														>
															{formatTimeRange(play.startedAtMs, play.stoppedAtMs, preferencesStore.prefs, first?.stoppedAtMs)}
														</time>
													</span>
												{/each}
											</div>
										</li>
									{/each}
								</ul>
							{/if}
						</div>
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
	description="This permanently removes the selected duplicate plays and refreshes History, Stats, and Year in Review totals. Each kept play is verified before any duplicate is deleted."
	confirmLabel={`Remove ${selectedPlaysToRemoveCount.toLocaleString()} Play${selectedPlaysToRemoveCount === 1 ? '' : 's'}`}
	busyLabel="Removing duplicates…"
	holdToConfirm={true}
	holdLabel="Hold to permanently remove"
	onconfirm={executeConfirmedApply}
/>
