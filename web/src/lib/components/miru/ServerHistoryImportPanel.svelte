<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import Download from '@lucide/svelte/icons/download';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import History from '@lucide/svelte/icons/history';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import X from '@lucide/svelte/icons/x';
	import type {
		AdminServerStatusDto,
		ServerHistoryImportProgress,
		ServerHistoryImportReport,
		ServerHistoryPreflightResponse
	} from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery } from '$lib/query/createMiruQuery.svelte';
	import {
		cancelServerHistoryImportJob,
		formatServerHistoryError,
		inspectServerHistoryPreflight,
		isHistoryExportEligible,
		pollServerHistoryImportJob,
		serverHistoryRef,
		startServerHistoryImportJob,
		triggerServerDeepLibrarySync
	} from '$lib/serverHistoryImport';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';

	type Props = {
		servers: ReadonlyArray<AdminServerStatusDto>;
		initialServerRef?: string | null;
		onServerRefChange?: (serverRef: string) => void;
		onSwitchSource?: (source: 'tautulli' | 'tracearr') => void;
		onImportCompleted?: (report?: ServerHistoryImportReport) => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	};

	let {
		servers,
		initialServerRef = null,
		onServerRefChange,
		onSwitchSource,
		onImportCompleted,
		onActivityChange
	}: Props = $props();

	const MAX_VISIBLE_UNLINKED_USERS = 5;

	const eligibleServers = $derived(servers.filter(isHistoryExportEligible));

	let selectedServerRef = $state('');
	let lastAppliedInitialRef = $state<string | null>(null);

	// Initialize or reconcile selected server from eligible list and external URL/handoff prop.
	$effect(() => {
		const list = eligibleServers;
		if (submitting || deepSyncing) {
			return;
		}
		if (list.length === 0) {
			if (selectedServerRef) {
				selectedServerRef = '';
				resetServerScopedState();
			}
			return;
		}
		const requested = initialServerRef?.trim() || null;
		if (requested && requested !== lastAppliedInitialRef) {
			const matched = list.find((s) => s.slug === requested || s.id === requested);
			if (matched) {
				const nextRef = serverHistoryRef(matched);
				lastAppliedInitialRef = requested;
				if (nextRef !== selectedServerRef) {
					selectedServerRef = nextRef;
					resetServerScopedState();
				}
				return;
			}
		}
		if (selectedServerRef && list.some((s) => serverHistoryRef(s) === selectedServerRef)) {
			return;
		}
		const matched = requested
			? list.find((s) => s.slug === requested || s.id === requested)
			: undefined;
		if (requested && matched) {
			lastAppliedInitialRef = requested;
		}
		const nextRef = serverHistoryRef(matched ?? list[0]);
		const changed = selectedServerRef !== '' && nextRef !== selectedServerRef;
		selectedServerRef = nextRef;
		if (changed) {
			resetServerScopedState();
		}
	});

	const selectedServer = $derived(
		eligibleServers.find((srv) => serverHistoryRef(srv) === selectedServerRef) ?? null
	);

	const serverOptions = $derived.by((): SelectOption<string>[] =>
		eligibleServers.map((srv) => ({
			value: serverHistoryRef(srv),
			label: formatDisambiguatedServerName(srv, eligibleServers)
		}))
	);

	const preflightQuery = createMiruQuery<ServerHistoryPreflightResponse>(() => ({
		key: selectedServerRef ? `admin:server-history-preflight:${selectedServerRef}` : null,
		enabled: Boolean(selectedServerRef),
		cache: false,
		keepPreviousData: false,
		clearOnError: true,
		fetcher: (signal) => inspectServerHistoryPreflight(selectedServerRef, signal)
	}));

	const preflight = $derived(preflightQuery.data);
	const preflightError = $derived(
		preflightQuery.errorObject
			? formatServerHistoryError(preflightQuery.errorObject, selectedServer?.name, {
					serverType: selectedServer?.serverType,
					isPreflight: true
				})
			: null
	);

	let deepSyncing = $state(false);
	let deepSyncError = $state<string | null>(null);
	let showAllUnlinked = $state(false);

	let optionsOpen = $state(false);
	let sinceDate = $state('');
	let deduplicateCrossServer = $state(true);
	let skipShortPlays = $state(true);
	let filterByUsers = $state(false);
	let selectedUserIds = $state<Record<string, boolean>>({});

	$effect(() => {
		onActivityChange?.(submitting || deepSyncing);
	});

	function setAllUsersSelected(selected: boolean) {
		const users = preflight?.users ?? [];
		const next: Record<string, boolean> = {};
		for (const u of users) {
			next[u.userId] = selected;
		}
		selectedUserIds = next;
	}

	let submitting = $state(false);
	let activeJobId = $state<string | null>(null);
	let activeJobDryRun = $state(false);
	let jobProgress = $state.raw<ServerHistoryImportProgress | null>(null);
	let importError = $state<string | null>(null);
	let cancelledNotice = $state<string | null>(null);
	let importReport = $state.raw<ServerHistoryImportReport | null>(null);
	let reportOptionsSignature = $state<string | null>(null);
	let warningsOpen = $state(false);
	let cliTipsOpen = $state(false);
	let cliCmdCopied = $state(false);

	let activeAbortController: AbortController | null = null;
	let deepSyncAbortController: AbortController | null = null;
	let cliCopyTimer: ReturnType<typeof setTimeout> | null = null;

	onDestroy(() => {
		activeAbortController?.abort();
		deepSyncAbortController?.abort();
		if (cliCopyTimer) {
			clearTimeout(cliCopyTimer);
			cliCopyTimer = null;
		}
	});

	const defaultMinPlayDurationSeconds = $derived(preflight?.defaultMinPlayDurationSeconds ?? 120);
	const supportsMinDurationFilter = $derived(
		preflight?.serverType.toLowerCase() === 'silo' && defaultMinPlayDurationSeconds > 0
	);

	const selectedUserIdList = $derived.by((): string[] | null => {
		if (!filterByUsers || !preflight) return null;
		const ids = preflight.users
			.filter((u) => Boolean(selectedUserIds[u.userId]))
			.map((u) => u.userId);
		return ids;
	});

	const currentOptionsSignature = $derived(
		JSON.stringify({
			serverRef: selectedServerRef,
			sinceDate: sinceDate.trim(),
			deduplicateCrossServer,
			skipShortPlays: supportsMinDurationFilter ? skipShortPlays : true,
			users: selectedUserIdList
		})
	);

	const hasNoUsersSelected = $derived(
		filterByUsers && (selectedUserIdList === null || selectedUserIdList.length === 0)
	);

	const isZeroChangeDryRun = $derived(
		importReport !== null &&
			importReport.dryRun &&
			importReport.playsImported === 0 &&
			reportOptionsSignature === currentOptionsSignature
	);

	const canRunDryRun = $derived(
		Boolean(preflight) && !preflightQuery.fetching && !submitting && !deepSyncing && !hasNoUsersSelected
	);

	const canRunCommit = $derived(canRunDryRun && !isZeroChangeDryRun);

	const cliCommand = $derived.by(() => {
		const ref = preflight?.serverSlug || selectedServer?.slug || selectedServer?.id || '<server-slug>';
		const parts = [`miru import server --server ${ref}`];
		if (sinceDate.trim()) {
			parts.push(`--since ${sinceDate.trim()}T00:00:00Z`);
		}
		if (filterByUsers && preflight && selectedUserIdList && selectedUserIdList.length > 0) {
			const selectedSet = new Set(selectedUserIdList);
			for (const u of preflight.users) {
				if (selectedSet.has(u.userId)) {
					parts.push(`--user ${u.externalUserId}`);
				}
			}
		}
		if (!deduplicateCrossServer) {
			parts.push('--no-cross-server-dedup');
		}
		if (supportsMinDurationFilter && !skipShortPlays) {
			parts.push('--min-duration 0');
		}
		return parts.join(' ');
	});

	const visibleUnlinkedUsers = $derived.by(() => {
		const list = preflight?.unlinkedUsers ?? [];
		return showAllUnlinked ? list : list.slice(0, MAX_VISIBLE_UNLINKED_USERS);
	});

	const hiddenUnlinkedCount = $derived(
		Math.max(0, (preflight?.unlinkedUsers?.length ?? 0) - visibleUnlinkedUsers.length)
	);

	const activeOptionsSummary = $derived.by(() => {
		const tags: string[] = [];
		if (sinceDate.trim()) tags.push(`since ${sinceDate.trim()}`);
		if (filterByUsers && selectedUserIdList) {
			tags.push(`${selectedUserIdList.length} user${selectedUserIdList.length === 1 ? '' : 's'}`);
		}
		if (!deduplicateCrossServer) tags.push('dedup off');
		if (supportsMinDurationFilter && !skipShortPlays) tags.push('short plays included');
		return tags.length > 0 ? ` (${tags.join(', ')})` : '';
	});

	const determinatePercent = $derived.by(() => {
		const total = jobProgress?.totalEstimated;
		if (!jobProgress || total === null || total === undefined || total <= 0) return null;
		const pct = Math.round((jobProgress.playsRead / total) * 100);
		return Math.max(2, Math.min(100, pct));
	});

	function resetServerScopedState() {
		deepSyncAbortController?.abort();
		deepSyncAbortController = null;
		deepSyncing = false;
		importReport = null;
		reportOptionsSignature = null;
		importError = null;
		cancelledNotice = null;
		deepSyncError = null;
		showAllUnlinked = false;
		skipShortPlays = true;
		filterByUsers = false;
		selectedUserIds = {};
	}

	function handleServerChange(nextRef: string) {
		if (submitting || nextRef === selectedServerRef) return;
		selectedServerRef = nextRef;
		resetServerScopedState();
		onServerRefChange?.(nextRef);
	}

	function parseSinceMs(dateValue: string): number | null {
		const trimmed = dateValue.trim();
		if (!trimmed) return null;
		const parsed = Date.parse(`${trimmed}T00:00:00.000Z`);
		return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
	}

	function progressPhaseLabel(progress: ServerHistoryImportProgress): string {
		switch (progress.phase) {
			case 'PREFLIGHT':
				return 'Checking server readiness…';
			case 'HYDRATING_MEDIA':
				return 'Hydrating cached library metadata…';
			case 'BUILDING_DEDUP_INDEX':
				return 'Building cross-server deduplication index…';
			case 'IMPORTING_HISTORY':
				return 'Importing history';
			case 'DONE':
				return 'Finalizing import…';
		}
	}

	async function handleRunDeepSync() {
		const currentPreflight = preflight;
		if (!currentPreflight || preflightQuery.fetching || deepSyncing || submitting) return;
		const controller = new AbortController();
		deepSyncAbortController = controller;
		deepSyncing = true;
		deepSyncError = null;
		try {
			await triggerServerDeepLibrarySync(currentPreflight.serverId, controller.signal);
			if (!controller.signal.aborted) {
				await preflightQuery.refetch();
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') return;
			deepSyncError = formatServerHistoryError(err, currentPreflight.serverName, {
				serverType: currentPreflight.serverType
			});
		} finally {
			if (deepSyncAbortController === controller) {
				deepSyncAbortController = null;
				deepSyncing = false;
			}
		}
	}

	function toggleFilterByUsers(next: boolean) {
		filterByUsers = next;
		if (next && preflight && Object.keys(selectedUserIds).length === 0) {
			const allSelected: Record<string, boolean> = {};
			for (const u of preflight.users) {
				allSelected[u.userId] = true;
			}
			selectedUserIds = allSelected;
		}
	}

	async function runImport(dryRun: boolean) {
		const currentPreflight = preflight;
		if (!currentPreflight) return;
		if (dryRun ? !canRunDryRun : !canRunCommit) return;

		const ref = selectedServerRef;
		const signature = currentOptionsSignature;
		const controller = new AbortController();
		activeAbortController = controller;
		submitting = true;
		activeJobId = null;
		activeJobDryRun = dryRun;
		importError = null;
		cancelledNotice = null;
		warningsOpen = false;
		jobProgress = {
			phase: 'PREFLIGHT',
			pagesFetched: 0,
			totalEstimated: null,
			playsRead: 0,
			playsImported: 0,
			playsSkippedExactDuplicate: 0,
			playsSkippedSemanticDuplicate: 0,
			playsSkippedMissingTimestamp: 0,
			playsSkippedExcludedLibrary: 0,
			playsSkippedActiveSession: 0,
			playsSkippedUnsupportedMedia: 0,
			playsSkippedShort: 0,
			malformedPlays: 0,
			rateLimitWaitMs: 0
		};

		try {
			const started = await startServerHistoryImportJob(
				ref,
				{
					dryRun,
					sinceMs: parseSinceMs(sinceDate),
					userIds: selectedUserIdList,
					deduplicateCrossServer,
					...(supportsMinDurationFilter && !skipShortPlays ? { minPlayDurationSeconds: 0 } : {})
				},
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelServerHistoryImportJob(ref, started.jobId);
				const abortErr = new Error('The operation was aborted.');
				abortErr.name = 'AbortError';
				throw abortErr;
			}
			activeJobId = started.jobId;
			jobProgress = started.progress;

			const completed = await pollServerHistoryImportJob({
				serverRef: ref,
				jobId: started.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					jobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			reportOptionsSignature = signature;
			if (!dryRun && completed.report && completed.report.playsImported > 0) {
				await onImportCompleted?.(completed.report);
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				const committed = jobProgress?.playsImported ?? 0;
				cancelledNotice = activeJobDryRun
					? 'Dry-run preview cancelled. No rows were written.'
					: committed > 0
						? `Import cancelled after committing ${committed.toLocaleString()} play${committed === 1 ? '' : 's'}. Safe to re-run — committed plays will be skipped automatically.`
						: 'Import cancelled before any plays were committed. Safe to re-run anytime.';
				if (!activeJobDryRun && committed > 0) {
					await onImportCompleted?.();
				}
			} else {
				importError = formatServerHistoryError(err, currentPreflight.serverName, {
					serverType: currentPreflight.serverType
				});
			}
		} finally {
			activeAbortController = null;
			activeJobId = null;
			submitting = false;
			jobProgress = null;
		}
	}

	async function handleCancelImport() {
		const jobId = activeJobId;
		const ref = selectedServerRef;
		if (jobId && ref) {
			await cancelServerHistoryImportJob(ref, jobId);
		}
		activeAbortController?.abort();
	}

	async function handleCopyCliCommand() {
		if (await copyToClipboard(cliCommand)) {
			cliCmdCopied = true;
			if (cliCopyTimer) clearTimeout(cliCopyTimer);
			cliCopyTimer = setTimeout(() => {
				cliCmdCopied = false;
				cliCopyTimer = null;
			}, 2000);
		}
	}

	function userSkippedTotal(user: ServerHistoryImportReport['users'][number]): number {
		return (
			user.playsSkippedMissingTimestamp +
			user.playsSkippedExcludedLibrary +
			user.playsSkippedShort +
			user.malformedPlays
		);
	}
</script>

<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<History class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Import from Media Server
			</h2>
		</div>
		<p class="mt-0.5 text-xs text-fg-muted text-pretty">
			Backfill watch history directly from a connected Plex, Silo, or Jellyfin server. Duplicate plays already in Miru are skipped automatically.
		</p>
	</div>

	{#if eligibleServers.length === 0}
		<div class="px-4 py-6">
			<EmptyState
				compact
				icon={Server}
				title="No connected server supports history import"
				description="Connect a Plex, Silo, or Jellyfin server under Admin → Servers to backfill past plays directly."
				action={{ label: 'Manage Servers', href: '/admin?section=servers', variant: 'outline' }}
			/>
		</div>
	{:else}
		<div class="flex flex-col divide-y divide-border">
			<!-- Server selector & contextual ordering tip -->
			<div class="flex flex-col gap-2.5 px-4 py-4">
				<div class="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex min-w-0 flex-1 flex-col gap-2 sm:flex-row sm:items-center sm:gap-3">
						<div class="flex items-center justify-between gap-2 sm:contents">
							<label
								for="server-history-select"
								class="shrink-0 font-heading text-xs font-semibold text-fg-primary"
							>
								Media Server
							</label>
							<Button
								variant="outline"
								size="sm"
								disabled={preflightQuery.fetching || submitting || deepSyncing}
								onclick={() => void preflightQuery.refetch()}
								class="sm:hidden"
							>
								<RefreshCw class={preflightQuery.fetching ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'} />
								Refresh Check
							</Button>
						</div>
						<div class="flex min-w-0 flex-1 items-center gap-2 sm:max-w-sm">
							<div class="min-w-0 flex-1">
								<Select
									id="server-history-select"
									options={serverOptions}
									value={selectedServerRef}
									onchange={handleServerChange}
									disabled={submitting || deepSyncing}
									size="md"
									placeholder="Select a media server…"
								/>
							</div>
							{#if selectedServer}
								<ServerBadge serverType={selectedServer.serverType} compact class="shrink-0" />
							{/if}
						</div>
					</div>
					<Button
						variant="outline"
						size="sm"
						disabled={preflightQuery.fetching || submitting || deepSyncing}
						onclick={() => void preflightQuery.refetch()}
						class="hidden shrink-0 sm:inline-flex"
					>
						<RefreshCw class={preflightQuery.fetching ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'} />
						Refresh Check
					</Button>
				</div>

				{#if selectedServer?.serverType.toLowerCase() === 'plex'}
					<p class="text-xs text-fg-muted text-pretty">
						Already use {#if onSwitchSource}<button
								type="button"
								onclick={() => onSwitchSource('tautulli')}
								class="cursor-pointer rounded-xs font-medium text-accent-hi underline decoration-border-strong underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>Tautulli</button> or <button
								type="button"
								onclick={() => onSwitchSource('tracearr')}
								class="cursor-pointer rounded-xs font-medium text-accent-hi underline decoration-border-strong underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>Tracearr</button>{:else}Tautulli or Tracearr{/if}? Import their history first for full codec and transcode details.
					</p>
				{:else if selectedServer?.serverType.toLowerCase() === 'jellyfin'}
					<p class="text-xs text-fg-muted text-pretty">
						Already use {#if onSwitchSource}<button
								type="button"
								onclick={() => onSwitchSource('tracearr')}
								class="cursor-pointer rounded-xs font-medium text-accent-hi underline decoration-border-strong underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>Tracearr</button>{:else}Tracearr{/if}? Import its history first for full codec and transcode details.
					</p>
				{:else if preflight?.multiServerContext}
					<p class="text-xs text-fg-muted text-pretty">
						Migrating servers? Import your older server first, then link matching users in <a
							href="/users"
							class="rounded-xs font-medium text-accent-hi underline decoration-border-strong underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>Users</a>.
					</p>
				{/if}
			</div>

			<!-- Pre-flight readiness strip -->
			<div class="flex flex-col gap-2 px-4 py-4">
				<div class="flex items-center justify-between gap-2">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">
						Pre-flight Readiness
					</h3>
					{#if preflight}
						{@const activeUserCount = preflight.users?.length ?? 0}
						<span class="text-xs text-fg-muted">
							<span class="font-mono font-medium text-fg-secondary tabular-nums">{activeUserCount.toLocaleString()}</span>
							active {activeUserCount === 1 ? 'user' : 'users'}
						</span>
					{/if}
				</div>

				{#if preflightQuery.loading}
					<div role="status" aria-busy="true" class="flex flex-col gap-2">
						<span class="sr-only">Checking server readiness…</span>
						<div class="flex items-center gap-3 rounded-lg bg-elevated/55 px-3 py-3">
							<Skeleton rounded="md" class="h-5 w-24 shrink-0" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
						</div>
						<div class="flex items-center gap-3 rounded-lg bg-elevated/55 px-3 py-3">
							<Skeleton rounded="md" class="h-5 w-28 shrink-0" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-sm" />
						</div>
					</div>
				{:else if preflightError}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="alert"
						class="flex flex-col gap-2.5 rounded-lg bg-danger-soft px-3.5 py-3 text-xs text-danger sm:flex-row sm:items-center sm:justify-between"
					>
						<div class="flex min-w-0 items-start gap-2">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" />
							<p class="text-pretty">{preflightError}</p>
						</div>
						<Button
							variant="outline"
							size="sm"
							onclick={() => void preflightQuery.refetch()}
							class="shrink-0 self-start sm:self-auto"
						>
							Retry
						</Button>
					</div>
				{:else if preflight}
					<!-- 1. Fidelity tier row -->
					<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 px-3 py-2.5 sm:flex-row sm:items-center sm:gap-3">
						<div class="shrink-0 sm:w-36">
							{#if preflight.historyExportMode === 'LAST_PLAYED_ONLY'}
								<StatusBadge tone="warning">Latest play only</StatusBadge>
							{:else}
								<Tag tone="accent">Per-play log</Tag>
							{/if}
						</div>
						<p class="min-w-0 text-xs text-fg-secondary text-pretty">
							{preflight.fidelityNotice}
						</p>
					</div>

					<!-- 2. Library sync readiness row -->
					{#if preflight.deepSynced}
						<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 px-3 py-2.5 text-xs sm:flex-row sm:items-center sm:gap-3">
							<div class="shrink-0 sm:w-36">
								<StatusBadge tone="success">Libraries synced</StatusBadge>
							</div>
							<span class="min-w-0 text-fg-secondary text-pretty">
								<span class="font-mono font-semibold text-fg-primary tabular-nums">
									{preflight.cachedItemCount.toLocaleString()}
								</span>
								cached item{preflight.cachedItemCount === 1 ? '' : 's'} ready for cross-server title matching and missing durations.
							</span>
						</div>
					{:else}
						<div class="flex flex-col gap-2.5 rounded-lg bg-warning-soft/75 px-3 py-2.5 sm:flex-row sm:items-center sm:justify-between">
							<div class="flex min-w-0 flex-wrap items-center gap-2 text-xs">
								<StatusBadge tone="warning">Libraries not synced yet</StatusBadge>
								<span class="text-fg-secondary text-pretty">
									Cross-server matching and Plex durations work best after external IDs sync.
								</span>
							</div>
							<Button
								variant="outline"
								size="sm"
								disabled={deepSyncing || submitting || preflightQuery.fetching}
								onclick={handleRunDeepSync}
								class="shrink-0 self-start sm:self-auto"
							>
								<RefreshCw class={deepSyncing ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'} />
								{deepSyncing ? 'Syncing…' : 'Run Deep Sync'}
							</Button>
						</div>
						{#if deepSyncError}
							<div role="alert" class="rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger">
								{deepSyncError}
							</div>
						{/if}
					{/if}

					<!-- 3. Multi-server user-linking row (hidden on single-server installs) -->
					{#if preflight.multiServerContext && (preflight.unlinkedUsers?.length ?? 0) > 0}
						{@const unlinkedCount = preflight.unlinkedUsers?.length ?? 0}
						<div class="flex flex-col gap-2.5 rounded-lg bg-warning-soft/75 px-3 py-2.5 sm:flex-row sm:items-start sm:justify-between">
							<div class="flex min-w-0 flex-col gap-1 text-xs">
								<div class="flex flex-wrap items-center gap-2">
									<StatusBadge tone="warning">
										{unlinkedCount} user{unlinkedCount === 1 ? '' : 's'} not linked across servers
									</StatusBadge>
									<span class="font-medium text-fg-primary">
										{visibleUnlinkedUsers.map((u) => u.username).join(', ')}
									</span>
									{#if hiddenUnlinkedCount > 0}
										<button
											type="button"
											onclick={() => (showAllUnlinked = true)}
											class="cursor-pointer rounded-xs font-medium text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											+<span class="font-mono tabular-nums">{hiddenUnlinkedCount}</span> more
										</button>
									{/if}
								</div>
								<p class="text-fg-secondary text-pretty">
									{#if preflight.serverType.toLowerCase() === 'silo'}
										Silo sub-profiles don’t carry an email address for automatic linking — link matching profiles before importing to avoid duplicates.
									{:else}
										Link matching server users in Users before importing so cross-server deduplication matches across servers.
									{/if}
								</p>
							</div>
							<a
								href="/users"
								class={buttonVariants({ variant: 'outline', size: 'sm', class: 'shrink-0 self-start sm:self-auto' })}
							>
								Open Users
								<ArrowRight class="h-3.5 w-3.5" />
							</a>
						</div>
					{/if}
				{/if}
			</div>

			<!-- Collapsible import options -->
			<div class="px-4 py-3">
				<button
					type="button"
					aria-expanded={optionsOpen}
					aria-controls="server-history-import-options"
					onclick={() => (optionsOpen = !optionsOpen)}
					class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8 sm:py-0.5"
				>
					<span>Import options{activeOptionsSummary}</span>
					<ChevronDown
						aria-hidden="true"
						class={optionsOpen
							? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
							: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
					/>
				</button>
				<div
					id="server-history-import-options"
					class="miru-collapse"
					data-open={optionsOpen ? 'true' : 'false'}
					aria-hidden={!optionsOpen}
					inert={!optionsOpen}
				>
					<div class="miru-collapse-inner">
						<div class="flex flex-col gap-4 pt-3">
							<!-- Date filter -->
							<div class="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
								<div class="min-w-0">
									<label for="server-history-since-date" class="font-heading text-xs font-semibold text-fg-primary">
										Only import plays on or after (UTC)
									</label>
									<p class="mt-0.5 text-xs text-fg-muted">
										Optional. Leave blank to import all available history.
									</p>
								</div>
								<div class="flex shrink-0 items-center gap-2">
									<DatePicker
										id="server-history-since-date"
										ariaLabel="Only import plays on or after"
										bind:value={sinceDate}
										disabled={submitting}
									/>
									{#if sinceDate}
										<Button variant="outline" size="sm" disabled={submitting} onclick={() => (sinceDate = '')}>
											Clear
										</Button>
									{/if}
								</div>
							</div>

							<!-- Cross-server dedup switch -->
							<div class="flex items-start justify-between gap-3 border-t border-border/70 pt-3">
								<div class="min-w-0">
									<label for="server-history-cross-dedup" class="font-heading text-xs font-semibold text-fg-primary">
										Cross-server &amp; live deduplication
									</label>
									<p class="mt-0.5 text-xs text-fg-muted text-pretty">
										Skip plays matching an existing Miru play for the same linked user and title within 5 minutes.
									</p>
								</div>
								<Switch
									id="server-history-cross-dedup"
									bind:checked={deduplicateCrossServer}
									disabled={submitting}
									aria-label="Cross-server and live deduplication"
								/>
							</div>

							<!-- Minimum play duration filter (measured-duration servers like Silo) -->
							{#if supportsMinDurationFilter}
								<div class="flex items-start justify-between gap-3 border-t border-border/70 pt-3">
									<div class="min-w-0">
										<label for="server-history-skip-short" class="font-heading text-xs font-semibold text-fg-primary">
											Skip plays under {defaultMinPlayDurationSeconds}s
										</label>
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Matches Miru’s live minimum play duration so brief peeks and 0-second starts aren’t imported.
										</p>
									</div>
									<Switch
										id="server-history-skip-short"
										bind:checked={skipShortPlays}
										disabled={submitting}
										aria-label={`Skip plays under ${defaultMinPlayDurationSeconds}s`}
									/>
								</div>
							{/if}

							<!-- Optional user filter -->
							{#if preflight && (preflight.users?.length ?? 0) > 0}
								<div class="flex flex-col gap-2 border-t border-border/70 pt-3">
									<div class="flex items-start justify-between gap-3">
										<div class="min-w-0">
											<label for="server-history-filter-users" class="font-heading text-xs font-semibold text-fg-primary">
												Limit to specific users
											</label>
											<p class="mt-0.5 text-xs text-fg-muted">
												Defaults to all users on this server.
											</p>
										</div>
										<Switch
											id="server-history-filter-users"
											checked={filterByUsers}
											onCheckedChange={toggleFilterByUsers}
											disabled={submitting}
											aria-label="Limit to specific users"
										/>
									</div>

									{#if filterByUsers}
										<div class="flex items-center justify-end gap-2">
											<Button
												variant="outline"
												size="sm"
												disabled={submitting}
												onclick={() => setAllUsersSelected(true)}
											>
												Select all
											</Button>
											<Button
												variant="outline"
												size="sm"
												disabled={submitting}
												onclick={() => setAllUsersSelected(false)}
											>
												Clear
											</Button>
										</div>
										<div class="grid grid-cols-1 gap-1.5 rounded-lg bg-elevated/45 p-2.5 sm:grid-cols-2">
											{#each preflight.users as user (user.userId)}
												{@const checked = Boolean(selectedUserIds[user.userId])}
												<label class="flex min-w-0 cursor-pointer items-center gap-2 rounded-md px-1.5 py-1 text-xs hover:bg-elevated/70">
													<Checkbox
														aria-label={`Include user ${user.username}`}
														{checked}
														disabled={submitting}
														onCheckedChange={(next) => {
															selectedUserIds = {
																...selectedUserIds,
																[user.userId]: next
															};
														}}
													/>
													<span class="truncate font-medium text-fg-primary">{user.username}</span>
													{#if preflight.multiServerContext && !user.linkedAccountId}
														<Tag tone="neutral" class="shrink-0">Unlinked</Tag>
													{/if}
												</label>
											{/each}
										</div>
										{#if hasNoUsersSelected}
											<p class="text-xs text-warning">Select at least one user to import.</p>
										{/if}
									{/if}
								</div>
							{/if}
						</div>
					</div>
				</div>
			</div>

			<!-- Action bar -->
			<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
				<p class="text-xs text-fg-muted text-pretty">
					{#if preflight && preflight.excludedSectionCount > 0}
						Active streams and
						<span class="font-mono tabular-nums">{preflight.excludedSectionCount}</span>
						excluded {preflight.excludedSectionCount === 1 ? 'library' : 'libraries'} are skipped automatically.
					{:else}
						Active streams and excluded libraries are skipped automatically.
					{/if}
				</p>
				<div class="flex flex-wrap items-center gap-2">
					{#if submitting}
						<Button variant="outline" size="md" onclick={handleCancelImport}>
							<X class="h-3.5 w-3.5" />
							Cancel Import
						</Button>
					{:else}
						<Button
							variant="outline"
							size="md"
							disabled={!canRunDryRun}
							onclick={() => void runImport(true)}
						>
							<FileSpreadsheet class="h-3.5 w-3.5" />
							Dry Run Preview
						</Button>
						<Button
							variant="primary"
							size="md"
							disabled={!canRunCommit}
							onclick={() => void runImport(false)}
						>
							<Download class="h-3.5 w-3.5" />
							Run Import
						</Button>
					{/if}
				</div>
			</div>
		</div>

		<!-- Honest live progress bar -->
		{#if submitting && jobProgress}
			<div
				aria-live="polite"
				class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3"
			>
				<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
					<span class="font-medium text-fg-primary">
						{progressPhaseLabel(jobProgress)}
						{#if jobProgress.phase === 'IMPORTING_HISTORY'}
							{@const dupes = jobProgress.playsSkippedExactDuplicate + jobProgress.playsSkippedSemanticDuplicate}
							· <span class="font-mono tabular-nums">{jobProgress.playsRead.toLocaleString()}</span>{#if jobProgress.totalEstimated && jobProgress.totalEstimated > 0} of <span class="font-mono tabular-nums">{jobProgress.totalEstimated.toLocaleString()}</span>{/if} read ·
							<span class="font-mono tabular-nums">{jobProgress.playsImported.toLocaleString()}</span> imported ·
							<span class="font-mono tabular-nums">{dupes.toLocaleString()}</span> duplicates
						{/if}
					</span>
					{#if jobProgress.rateLimitWaitMs > 0}
						<span class="text-xs text-fg-muted">
							Paced <span class="font-mono tabular-nums">{Math.round(jobProgress.rateLimitWaitMs / 1000)}s</span> for server rate limit
						</span>
					{/if}
				</div>
				{#if determinatePercent !== null && jobProgress.totalEstimated != null}
					<div
						role="progressbar"
						aria-label="Media server history import progress"
						aria-valuemin={0}
						aria-valuemax={jobProgress.totalEstimated}
						aria-valuenow={Math.min(jobProgress.playsRead, jobProgress.totalEstimated)}
						class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
					>
						<div
							class="h-full rounded-full bg-accent transition-[width] duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
							style:width={`${determinatePercent}%`}
						></div>
					</div>
				{:else}
					<div
						role="progressbar"
						aria-label="Media server history import progress"
						aria-valuemin={0}
						aria-valuemax={100}
						class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
					>
						<div class="h-full w-2/5 rounded-full bg-accent animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
					</div>
				{/if}
			</div>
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

		<!-- Dry-run or committed report -->
		{#if importReport}
			{@const showNoPlayDateKpi =
				importReport.playsSkippedMissingTimestamp > 0 ||
				importReport.historyExportMode === 'LAST_PLAYED_ONLY'}
			{@const showShortPlayKpi = importReport.playsSkippedShort > 0}
			{@const showExcludedLibraryKpi = importReport.playsSkippedExcludedLibrary > 0}
			{@const showActiveSessionKpi = importReport.playsSkippedActiveSession > 0}
			{@const showUnsupportedMediaKpi = importReport.playsSkippedUnsupportedMedia > 0}
			{@const extraKpiCount =
				(showNoPlayDateKpi ? 1 : 0) +
				(showShortPlayKpi ? 1 : 0) +
				(showExcludedLibraryKpi ? 1 : 0) +
				(showActiveSessionKpi ? 1 : 0) +
				(showUnsupportedMediaKpi ? 1 : 0)}
			{@const hasNonDuplicateSkips =
				importReport.playsSkippedShort > 0 ||
				importReport.playsSkippedMissingTimestamp > 0 ||
				importReport.playsSkippedExcludedLibrary > 0 ||
				importReport.playsSkippedActiveSession > 0 ||
				importReport.playsSkippedUnsupportedMedia > 0 ||
				importReport.malformedPlays > 0}
			<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex flex-wrap items-center gap-2">
						<StatusBadge tone={importReport.dryRun ? 'accent' : 'success'}>
							{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
						</StatusBadge>
						<span class="font-heading text-xs font-semibold text-fg-primary">
							{importReport.serverName}
						</span>
						<span class="text-xs text-fg-muted">
							<span class="font-mono tabular-nums">{importReport.playsRead.toLocaleString()}</span> read
						</span>
					</div>
					{#if !importReport.dryRun && importReport.playsImported > 0}
						<a
							href={`/history?serverId=${encodeURIComponent(importReport.serverId)}`}
							class={buttonVariants({ variant: 'outline', size: 'sm' })}
						>
							View History
							<ArrowRight class="h-3.5 w-3.5" />
						</a>
					{/if}
				</div>

				{#if isZeroChangeDryRun}
					<div class="rounded-lg bg-elevated/55 px-3 py-2.5 text-xs text-fg-secondary">
						{#if importReport.playsRead === 0 && !hasNonDuplicateSkips}
							No matching plays found on {importReport.serverName} for the selected filters.
						{:else if hasNonDuplicateSkips}
							No new plays to import from {importReport.serverName} — all
							<span class="font-mono font-semibold text-fg-primary tabular-nums">
								{importReport.playsRead.toLocaleString()}
							</span>
							play{importReport.playsRead === 1 ? '' : 's'} were already in Miru or skipped.
						{:else}
							All
							<span class="font-mono font-semibold text-fg-primary tabular-nums">
								{importReport.playsRead.toLocaleString()}
							</span>
							play{importReport.playsRead === 1 ? '' : 's'} from {importReport.serverName} are already in Miru — nothing new to import.
						{/if}
					</div>
				{/if}

				<div
					class={extraKpiCount > 0
						? 'grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-3 lg:grid-cols-6'
						: 'grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-3 lg:grid-cols-5'}
				>
					<div>
						<p class="text-xs font-medium text-fg-muted">Plays Read</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
							{importReport.playsRead.toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-xs font-medium text-fg-muted">
							{importReport.dryRun ? 'Would Import' : 'Imported'}
						</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
							{importReport.playsImported.toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-xs font-medium text-fg-muted">Already Imported</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{importReport.playsSkippedExactDuplicate.toLocaleString()}
						</p>
					</div>
					<div>
						<p class="text-xs font-medium text-fg-muted">Matched Existing</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{importReport.playsSkippedSemanticDuplicate.toLocaleString()}
						</p>
					</div>
					{#if showShortPlayKpi}
						<div>
							<p class="text-xs font-medium text-fg-muted">Below Min Duration</p>
							<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
								{importReport.playsSkippedShort.toLocaleString()}
							</p>
						</div>
					{/if}
					{#if showNoPlayDateKpi}
						<div>
							<p class="text-xs font-medium text-fg-muted">No Play Date</p>
							<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
								{importReport.playsSkippedMissingTimestamp.toLocaleString()}
							</p>
						</div>
					{/if}
					{#if showExcludedLibraryKpi}
						<div>
							<p class="text-xs font-medium text-fg-muted">Excluded Library</p>
							<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
								{importReport.playsSkippedExcludedLibrary.toLocaleString()}
							</p>
						</div>
					{/if}
					{#if showActiveSessionKpi}
						<div>
							<p class="text-xs font-medium text-fg-muted">Active Stream</p>
							<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
								{importReport.playsSkippedActiveSession.toLocaleString()}
							</p>
						</div>
					{/if}
					{#if showUnsupportedMediaKpi}
						<div>
							<p class="text-xs font-medium text-fg-muted">Unsupported Media</p>
							<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
								{importReport.playsSkippedUnsupportedMedia.toLocaleString()}
							</p>
						</div>
					{/if}
					<div>
						<p class="text-xs font-medium text-fg-muted">Malformed</p>
						<p class={importReport.malformedPlays > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
							{importReport.malformedPlays.toLocaleString()}
						</p>
					</div>
				</div>

				<!-- Per-user breakdown (unlinked-user safety net) -->
				{#if importReport.users.length > 0}
					<div class="border-t border-border pt-3">
						<p class="mb-2 font-heading text-xs font-semibold text-fg-primary">
							Per-user breakdown
						</p>
						<!-- Desktop/tablet table -->
						<div class="hidden overflow-x-auto sm:block">
							<table class="w-full text-left text-xs">
								<thead>
									<tr class="border-b border-border text-fg-muted">
										<th class="pb-2 pr-3 font-medium">User</th>
										<th class="pb-2 pr-3 text-right font-medium">
											{importReport.dryRun ? 'Would Import' : 'Imported'}
										</th>
										<th class="pb-2 pr-3 text-right font-medium">Already Imported</th>
										<th class="pb-2 pr-3 text-right font-medium">Matched Existing</th>
										<th class="pb-2 text-right font-medium">Skipped</th>
									</tr>
								</thead>
								<tbody class="divide-y divide-border/60">
									{#each importReport.users as user (user.userId)}
										<tr>
											<td class="py-2 pr-3">
												<div class="flex flex-wrap items-center gap-1.5">
													<span class="font-medium text-fg-primary">{user.username}</span>
													{#if preflight?.multiServerContext && !user.linkedAccountId}
														<Tag tone="neutral">Unlinked</Tag>
													{/if}
												</div>
											</td>
											<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-primary">
												{user.playsImported.toLocaleString()}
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

						<!-- Mobile stacked rows (375px safe, zero horizontal overflow) -->
						<div class="flex flex-col gap-2 sm:hidden">
							{#each importReport.users as user (user.userId)}
								<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 p-3 text-xs">
									<div class="flex flex-wrap items-center justify-between gap-2">
										<span class="font-medium text-fg-primary">{user.username}</span>
										{#if preflight?.multiServerContext && !user.linkedAccountId}
											<Tag tone="neutral">Unlinked</Tag>
										{/if}
									</div>
									<div class="grid grid-cols-2 gap-x-4 gap-y-1 text-fg-muted">
										<span>
											{importReport.dryRun ? 'Would import' : 'Imported'}:
											<span class="font-mono font-semibold text-fg-primary tabular-nums">
												{user.playsImported.toLocaleString()}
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
										<span>
											Skipped:
											<span class="font-mono text-fg-secondary tabular-nums">
												{userSkippedTotal(user).toLocaleString()}
											</span>
										</span>
									</div>
								</div>
							{/each}
						</div>
					</div>
				{/if}

				{#if importReport.warnings.length > 0}
					<div class="border-t border-border pt-2.5">
						<button
							type="button"
							aria-expanded={warningsOpen}
							aria-controls="server-history-warnings-list"
							onclick={() => (warningsOpen = !warningsOpen)}
							class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
						>
							<span>Warnings (<span class="font-mono tabular-nums">{importReport.warnings.length}</span>)</span>
							<ChevronDown
								aria-hidden="true"
								class={warningsOpen
									? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
									: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
							/>
						</button>
						<div
							id="server-history-warnings-list"
							class="miru-collapse"
							data-open={warningsOpen ? 'true' : 'false'}
							aria-hidden={!warningsOpen}
							inert={!warningsOpen}
						>
							<div class="miru-collapse-inner">
								{#if warningsOpen}
									<ul class="flex flex-col gap-1 pt-1.5 text-xs text-fg-secondary">
										{#each importReport.warnings as warning, idx (`${idx}:${warning}`)}
											<li class="text-pretty">• {warning}</li>
										{/each}
									</ul>
								{/if}
							</div>
						</div>
					</div>
				{/if}
			</div>
		{/if}

		<!-- Collapsible CLI import command -->
		<div class="border-t border-border px-4 py-3">
			<button
				type="button"
				aria-expanded={cliTipsOpen}
				aria-controls="server-history-cli-tips"
				onclick={() => (cliTipsOpen = !cliTipsOpen)}
				class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8 sm:py-0.5"
			>
				<span>CLI import for large histories</span>
				<ChevronDown
					aria-hidden="true"
					class={cliTipsOpen
						? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
						: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
				/>
			</button>
			<div
				id="server-history-cli-tips"
				class="miru-collapse"
				data-open={cliTipsOpen ? 'true' : 'false'}
				aria-hidden={!cliTipsOpen}
				inert={!cliTipsOpen}
			>
				<div class="miru-collapse-inner">
					<div class="flex min-w-0 flex-col gap-1.5 pt-3 text-xs text-fg-muted">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<p class="min-w-0 text-fg-secondary text-pretty">
								For unattended runs or large histories, run the CLI directly on the Miru host:
							</p>
							<Button variant="outline" size="sm" class="shrink-0" onclick={handleCopyCliCommand}>
								<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
									<span class="miru-icon-swap-layer" data-active={cliCmdCopied ? 'true' : 'false'}>
										<Check class="h-3.5 w-3.5 text-success" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!cliCmdCopied ? 'true' : 'false'}>
										<Copy class="h-3.5 w-3.5" />
									</span>
								</span>
								<span>{cliCmdCopied ? 'Copied' : 'Copy CLI command'}</span>
							</Button>
						</div>
						<pre class="max-w-full overflow-x-auto rounded-lg bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{cliCommand}</code></pre>
					</div>
				</div>
			</div>
		</div>
	{/if}
</section>
