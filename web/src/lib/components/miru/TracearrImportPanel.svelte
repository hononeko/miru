<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import Link2 from '@lucide/svelte/icons/link-2';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import { MiruApiError } from '$api/client';
	import type {
		InspectTracearrResponse,
		TracearrDiscoveredServer,
		TracearrImportProgress,
		TracearrImportReport,
		TracearrServerMappingRequest
	} from '$api/types';
	import ImportCliCommandTip from '$components/miru/imports/ImportCliCommandTip.svelte';
	import ImportCollapsibleSection from '$components/miru/imports/ImportCollapsibleSection.svelte';
	import ImportProgressBar from '$components/miru/imports/ImportProgressBar.svelte';
	import ImportWarningsSection from '$components/miru/imports/ImportWarningsSection.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { AsyncImportController } from '$lib/asyncImportController.svelte';
	import { modalBanner } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { providerSupportsTautulliCompat } from '$lib/providers/core';
	import {
		cancelTracearrImportJob,
		inspectTracearrInstance,
		pollTracearrImportJob,
		startTracearrImportJob
	} from '$lib/tracearrImport';

	const PLACEHOLDER_TARGET = '__placeholder__';
	const TRACEARR_CLI_COMMAND =
		'TRACEARR_API_TOKEN=trr_pub_... miru import tracearr --url http://tracearr:3000 --auto-map';

	type Props = {
		onImportCompleted?: (report?: TracearrImportReport) => void | Promise<void>;
		onActivityChange?: (active: boolean) => void;
	};

	let { onImportCompleted, onActivityChange }: Props = $props();

	let baseUrl = $state('');
	let apiToken = $state('');
	let showApiToken = $state(false);
	let inspecting = $state(false);
	let cancelling = $state(false);
	let inspectError = $state<string | null>(null);
	let inspectResult = $state.raw<InspectTracearrResponse | null>(null);

	let selectedByServerId = $state<Record<string, boolean>>({});
	let targetByServerId = $state<Record<string, string>>({});
	let sinceDate = $state('');
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);

	const jobController = new AsyncImportController();
	let jobProgress = $state.raw<TracearrImportProgress | null>(null);
	let importReport = $state.raw<TracearrImportReport | null>(null);
	let reportOptionsSignature = $state<string | null>(null);
	let warningsOpen = $state(false);
	let cliTipsOpen = $state(false);

	let inspectAbortController: AbortController | null = null;

	const submitting = $derived(jobController.submitting || cancelling);
	const activeRunDryRun = $derived(jobController.activeRunDryRun);
	const importError = $derived(jobController.error);
	const cancelledNotice = $derived(jobController.cancelledNotice);

	$effect(() => {
		onActivityChange?.(inspecting || submitting || inspectResult !== null);
	});

	onDestroy(() => {
		apiToken = '';
		showApiToken = false;
		inspectAbortController?.abort();
	});

	const supportedServers = $derived(inspectResult?.servers.filter((server) => server.supported) ?? []);
	const unsupportedServers = $derived(inspectResult?.servers.filter((server) => !server.supported) ?? []);

	const activeMappings = $derived.by((): TracearrServerMappingRequest[] => {
		if (!inspectResult) return [];
		const mappings: TracearrServerMappingRequest[] = [];
		for (const server of supportedServers) {
			if (!selectedByServerId[server.tracearrServerId]) continue;
			const target = targetByServerId[server.tracearrServerId] ?? '';
			if (!target) continue;
			if (target === PLACEHOLDER_TARGET) {
				mappings.push({
					tracearrServerId: server.tracearrServerId,
					targetMode: 'CREATE_PLACEHOLDER',
					miruServerId: null
				});
			} else {
				mappings.push({
					tracearrServerId: server.tracearrServerId,
					targetMode: 'EXISTING_SERVER',
					miruServerId: target
				});
			}
		}
		return mappings;
	});

	const hasIncompleteSelection = $derived.by(() => {
		for (const server of supportedServers) {
			if (selectedByServerId[server.tracearrServerId] && !targetByServerId[server.tracearrServerId]) {
				return true;
			}
		}
		return false;
	});

	const hasSelectedTautulliCompatServer = $derived(
		supportedServers.some(
			(server) =>
				providerSupportsTautulliCompat(server.serverType) &&
				Boolean(selectedByServerId[server.tracearrServerId])
		)
	);

	const selectedSparsePlayCount = $derived.by(() => {
		if (!inspectResult) return 0;
		const seenTargets = new Set<string>();
		let total = 0;
		for (const mapping of activeMappings) {
			if (mapping.targetMode !== 'EXISTING_SERVER' || !mapping.miruServerId) continue;
			if (seenTargets.has(mapping.miruServerId)) continue;
			seenTargets.add(mapping.miruServerId);
			const target = inspectResult.miruServers.find((srv) => srv.id === mapping.miruServerId);
			total += target?.sparseNativePlayCount ?? 0;
		}
		return total;
	});

	const currentOptionsSignature = $derived(
		`${sinceDate.trim()}|${upgradeSparsePlays}|${deduplicateExistingPlays}|${activeMappings
			.map((m) => `${m.tracearrServerId}:${m.targetMode}:${m.miruServerId ?? ''}`)
			.join(',')}`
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
		if (sinceDate) notes.push(`since ${sinceDate}`);
		if (!upgradeSparsePlays) notes.push('sparse upgrade off');
		if (!deduplicateExistingPlays) notes.push('dedup off');
		return notes.length > 0 ? ` (${notes.join(', ')})` : '';
	});

	const canRunImport = $derived(
		inspectResult !== null &&
			!submitting &&
			activeMappings.length > 0 &&
			!hasIncompleteSelection
	);

	function targetOptionsFor(server: TracearrDiscoveredServer): SelectOption<string>[] {
		const matchingMiruServers =
			inspectResult?.miruServers.filter((miru) => miru.serverType === server.serverType) ?? [];
		const options: SelectOption<string>[] = matchingMiruServers.map((miru) => ({
			value: miru.id,
			label: miru.name
		}));
		options.push({
			value: PLACEHOLDER_TARGET,
			label: 'Create offline historical server'
		});
		return options;
	}

	function resolveTargetServerLabel(srv: TracearrImportReport['servers'][number]): string {
		if (srv.miruServerId.startsWith('dry-run-server:')) {
			return 'New offline historical server (dry-run)';
		}
		const match = inspectResult?.miruServers.find((item) => item.id === srv.miruServerId);
		if (match) return match.name;
		if (srv.createdPlaceholder) {
			return `${srv.tracearrServerName} (new offline server)`;
		}
		return srv.miruServerId;
	}

	function parseSinceMs(dateValue: string): number | null {
		const trimmed = dateValue.trim();
		if (!trimmed) return null;
		const parsed = Date.parse(`${trimmed}T00:00:00.000Z`);
		return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
	}

	function formatJobStatusText(progress: TracearrImportProgress): string {
		switch (progress.phase) {
			case 'CONNECTING':
				return 'Connecting to Tracearr…';
			case 'READING_USERS':
				return 'Reading Tracearr users and server accounts…';
			case 'IMPORTING_HISTORY': {
				const serverStep =
					progress.serversTotal > 0
						? `Server ${Math.min(progress.serversCompleted + 1, progress.serversTotal)} of ${progress.serversTotal}`
						: 'Importing history';
				const serverName = progress.currentServerName ? ` · ${progress.currentServerName}` : '';
				const upgradedSuffix =
					(progress.historyUpgraded ?? 0) > 0
						? ` · ${(progress.historyUpgraded ?? 0).toLocaleString()} upgraded`
						: '';
				const counts = `${progress.rowsRead.toLocaleString()} read · ${progress.historyImported.toLocaleString()} imported${upgradedSuffix}`;
				return `${serverStep}${serverName} (${counts})`;
			}
			case 'DONE':
				return 'Finalizing import…';
		}
	}

	async function handleInspect(event: SubmitEvent) {
		event.preventDefault();
		const trimmedUrl = baseUrl.trim();
		const trimmedToken = apiToken.trim();
		if (!trimmedUrl || !trimmedToken) {
			inspectError = 'Enter both your Tracearr base URL and Public API token.';
			return;
		}

		inspectAbortController?.abort();
		const controller = new AbortController();
		inspectAbortController = controller;
		inspecting = true;
		inspectError = null;
		jobController.error = null;
		importReport = null;

		try {
			const response = await inspectTracearrInstance(
				{
					baseUrl: trimmedUrl,
					apiToken: trimmedToken
				},
				controller.signal
			);
			if (controller.signal.aborted) return;
			inspectResult = response;

			const nextSelected: Record<string, boolean> = {};
			const nextTargets: Record<string, string> = {};
			for (const server of response.servers) {
				if (!server.supported) continue;
				const suggested = server.suggestedMiruServerId ?? '';
				if (suggested) {
					nextSelected[server.tracearrServerId] = true;
					nextTargets[server.tracearrServerId] = suggested;
				} else if (server.historical) {
					nextSelected[server.tracearrServerId] = true;
					nextTargets[server.tracearrServerId] = PLACEHOLDER_TARGET;
				} else {
					const matching = response.miruServers.filter((m) => m.serverType === server.serverType);
					nextSelected[server.tracearrServerId] = matching.length === 0;
					nextTargets[server.tracearrServerId] = matching.length === 0 ? PLACEHOLDER_TARGET : '';
				}
			}
			selectedByServerId = nextSelected;
			targetByServerId = nextTargets;
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') return;
			if (err instanceof MiruApiError) {
				inspectError = err.detail;
			} else {
				inspectError = 'Could not connect to Tracearr. Verify the URL and network connectivity.';
			}
		} finally {
			if (inspectAbortController === controller) {
				inspectAbortController = null;
				inspecting = false;
			}
		}
	}

	function resetConnection() {
		if (submitting) return;
		inspectAbortController?.abort();
		inspectResult = null;
		apiToken = '';
		showApiToken = false;
		sinceDate = '';
		inspectError = null;
		jobController.error = null;
		jobController.cancelledNotice = null;
		importReport = null;
		reportOptionsSignature = null;
		selectedByServerId = {};
		targetByServerId = {};
	}

	async function runImport(dryRun: boolean) {
		if (!canRunImport) return;
		const optionsSig = currentOptionsSignature;
		const controller = jobController.beginRun(dryRun);
		warningsOpen = false;
		jobProgress = {
			phase: 'CONNECTING',
			serversCompleted: 0,
			serversTotal: activeMappings.length,
			currentServerName: null,
			rowsRead: 0,
			historyImported: 0,
			historySkippedDuplicate: 0,
			historySkippedUnsupportedMedia: 0,
			historySkippedActive: 0,
			malformedRows: 0,
			rateLimitWaitMs: 0
		};

		try {
			const started = await startTracearrImportJob(
				{
					baseUrl: baseUrl.trim(),
					apiToken: apiToken.trim(),
					dryRun,
					sinceMs: parseSinceMs(sinceDate),
					serverMappings: activeMappings,
					upgradeSparsePlays,
					deduplicateExistingPlays
				},
				controller.signal
			);
			if (controller.signal.aborted) {
				void cancelTracearrImportJob(started.jobId);
				return;
			}
			jobController.activeJobId = started.jobId;
			jobProgress = started.progress;

			const completed = await pollTracearrImportJob({
				jobId: started.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					jobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			reportOptionsSignature = optionsSig;
			if (!dryRun && completed.report) {
				await onImportCompleted?.(completed.report);
				if (baseUrl.trim() && apiToken.trim()) {
					const refreshController = new AbortController();
					inspectAbortController?.abort();
					inspectAbortController = refreshController;
					try {
						const refreshed = await inspectTracearrInstance(
							{
								baseUrl: baseUrl.trim(),
								apiToken: apiToken.trim()
							},
							refreshController.signal
						);
						if (!refreshController.signal.aborted) {
							inspectResult = refreshed;
						}
					} catch {
						// Best-effort refresh of sparse native play counts and target servers
					} finally {
						if (inspectAbortController === refreshController) {
							inspectAbortController = null;
						}
					}
				}
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				jobController.error = null;
			} else if (err instanceof MiruApiError) {
				jobController.error = err.detail;
			} else {
				jobController.error = 'Tracearr import failed unexpectedly before Miru could finish.';
			}
		} finally {
			jobController.finishRun(controller);
			jobProgress = null;
		}
	}

	async function cancelImport() {
		if (cancelling) return;
		const jobId = jobController.activeJobId;
		const wasDryRun = jobController.activeRunDryRun === true;
		const importedSoFar = jobProgress?.historyImported ?? 0;
		cancelling = true;
		try {
			jobController.abort();
			if (jobId) {
				await cancelTracearrImportJob(jobId);
			}
			jobController.cancelledNotice = wasDryRun
				? 'Dry-run preview cancelled.'
				: importedSoFar > 0
					? `Tracearr import cancelled after saving ${importedSoFar.toLocaleString()} play${importedSoFar === 1 ? '' : 's'}. Re-running skips already imported plays automatically.`
					: 'Tracearr import cancelled. Re-running skips any plays already saved.';
			if (!wasDryRun && importedSoFar > 0) {
				await onImportCompleted?.();
			}
		} finally {
			cancelling = false;
		}
	}
</script>

<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<Link2 class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Import from Tracearr
			</h2>
		</div>
		<p class="mt-0.5 max-w-2xl text-xs text-fg-muted text-pretty">
			Connect to a Tracearr instance to import Plex and Jellyfin playback history for movies, episodes, and music. Safe to re-run — duplicate plays are skipped automatically.
		</p>
	</div>

	{#if !inspectResult}
		<form novalidate onsubmit={handleInspect} class="flex flex-col gap-4 px-4 py-4">
			<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
				<div class="flex min-w-0 flex-col gap-1.5">
					<label for="tracearr-base-url" class="font-heading text-xs font-semibold text-fg-primary">
						Tracearr Base URL
					</label>
					<input
						id="tracearr-base-url"
						type="url"
						required
						placeholder="http://tracearr:3000"
						bind:value={baseUrl}
						oninput={() => {
							if (inspectError) inspectError = null;
						}}
						disabled={inspecting}
						class="min-h-11 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm"
					/>
					<p class="text-xs text-fg-muted">
						Include any reverse-proxy subpath (e.g. <span class="font-mono">https://host/tracearr</span>).
					</p>
				</div>

				<div class="flex min-w-0 flex-col gap-1.5">
					<label for="tracearr-api-token" class="font-heading text-xs font-semibold text-fg-primary">
						Public API Token
					</label>
					<div class="relative">
						<input
							id="tracearr-api-token"
							type={showApiToken ? 'text' : 'password'}
							required
							autocomplete="off"
							placeholder="trr_pub_..."
							bind:value={apiToken}
							oninput={() => {
								if (!apiToken) showApiToken = false;
								if (inspectError) inspectError = null;
							}}
							disabled={inspecting}
							class={cn(
								'min-h-11 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:h-9 sm:min-h-9 sm:text-sm',
								apiToken.length > 0 && 'pr-12 sm:pr-9'
							)}
						/>
						{#if apiToken.length > 0}
							<button
								type="button"
								aria-label={showApiToken ? 'Hide Public API token' : 'Show Public API token'}
								disabled={inspecting}
								onclick={() => (showApiToken = !showApiToken)}
								class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-50 motion-reduce:transition-none sm:right-1 sm:h-7 sm:w-7"
							>
								{#if showApiToken}
									<EyeOff class="h-3.5 w-3.5" aria-hidden="true" />
								{:else}
									<Eye class="h-3.5 w-3.5" aria-hidden="true" />
								{/if}
							</button>
						{/if}
					</div>
					<p class="text-xs text-fg-muted">
						Created in Tracearr under <span class="font-medium text-fg-secondary">Settings → API Keys</span>. Never saved by Miru.
					</p>
				</div>
			</div>

			<div class="flex flex-wrap items-center justify-end gap-2">
				<Button
					type="submit"
					variant="primary"
					size="md"
					disabled={inspecting || !baseUrl.trim() || !apiToken.trim()}
					class="min-h-11 sm:min-h-9"
				>
					<RefreshCw class={inspecting ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'} />
					{inspecting ? 'Connecting…' : 'Connect & Inspect'}
				</Button>
			</div>
		</form>

		{#if inspectError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				class="border-t border-border bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				{inspectError}
			</div>
		{/if}
	{:else}
		<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-elevated/35 px-4 py-2.5">
			<div class="flex min-w-0 flex-wrap items-center gap-2 text-xs">
				<StatusBadge tone="success">Connected</StatusBadge>
				<span class="min-w-0 break-all font-mono text-fg-primary">{baseUrl.trim()}</span>
				{#if inspectResult.tracearrVersion}
					<Tag tone="neutral" mono>v{inspectResult.tracearrVersion}</Tag>
				{/if}
			</div>
			<Button
				variant="outline"
				size="sm"
				disabled={submitting}
				onclick={resetConnection}
				class="min-h-11 shrink-0 sm:min-h-8"
			>
				Change Connection
			</Button>
		</div>

		<div class="flex flex-col divide-y divide-border">
			{#if inspectResult.servers.length === 0}
				<div class="px-4 py-6 text-center text-xs text-fg-muted">
					No media servers were found on this Tracearr instance.
				</div>
			{:else}
				<div class="flex flex-col gap-3 px-4 py-4">
					<div class="flex flex-col gap-0.5">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Map Tracearr Servers
						</h3>
						<p class="text-xs text-fg-muted">
							Choose which Plex and Jellyfin servers to import and where their history should land in Miru.
						</p>
					</div>

					<div class="flex flex-col gap-2">
						{#each supportedServers as server (server.tracearrServerId)}
							{@const checked = Boolean(selectedByServerId[server.tracearrServerId])}
							<div class="flex flex-col gap-2 rounded-lg bg-elevated/55 p-3 sm:flex-row sm:items-center sm:justify-between">
								<label class="flex min-h-11 min-w-0 flex-1 cursor-pointer items-center gap-2.5 sm:min-h-0">
									<Checkbox
										aria-label={`Include ${server.name}`}
										{checked}
										disabled={submitting}
										onCheckedChange={(next) => {
											selectedByServerId = {
												...selectedByServerId,
												[server.tracearrServerId]: next
											};
										}}
									/>
									<div class="flex min-w-0 flex-wrap items-center gap-2">
										<span title={server.name} class="min-w-0 break-words font-heading text-xs font-semibold text-fg-primary [overflow-wrap:anywhere]">
											{server.name}
										</span>
										<ServerBadge serverType={server.serverType} compact />
										{#if server.historical}
											<Tag tone="neutral">Historical</Tag>
										{/if}
									</div>
								</label>

								<div class="w-full sm:w-72 shrink-0">
									<Select
										id={`tracearr-target-${server.tracearrServerId}`}
										options={targetOptionsFor(server)}
										bind:value={targetByServerId[server.tracearrServerId]}
										placeholder="Select Miru target server…"
										mobileTouchTarget
										disabled={!checked || submitting}
									/>
								</div>
							</div>
						{/each}

						{#each unsupportedServers as server (server.tracearrServerId)}
							<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/30 p-3 opacity-75 sm:flex-row sm:items-center sm:justify-between">
								<div class="flex min-w-0 flex-wrap items-center gap-2">
									<span class="truncate font-heading text-xs font-medium text-fg-secondary">
										{server.name}
									</span>
									<ServerBadge serverType={server.serverType} compact />
									<Tag tone="neutral">Unsupported</Tag>
								</div>
								<span class="text-xs text-fg-muted">
									{server.unsupportedReason ?? 'Not supported by Miru.'}
								</span>
							</div>
						{/each}
					</div>

					{#if selectedSparsePlayCount > 0 && upgradeSparsePlays}
						<div class="flex items-start gap-2 rounded-lg bg-accent-soft/50 px-3 py-2 text-xs text-fg-secondary">
							<Sparkles class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
							<p class="text-pretty">
								<span class="font-mono font-semibold text-fg-primary tabular-nums">{selectedSparsePlayCount.toLocaleString()}</span>
								basic server history row{selectedSparsePlayCount === 1 ? '' : 's'} across the selected target server{activeMappings.length === 1 ? '' : 's'} will be upgraded in place with Tracearr stream &amp; player telemetry.
							</p>
						</div>
					{/if}

					{#if hasSelectedTautulliCompatServer}
						<div class="flex items-start gap-2 rounded-lg bg-warning-soft/75 px-3 py-2 text-xs text-fg-secondary">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
							<p class="text-pretty">
								If you already imported Tautulli history for a selected Plex server, set a start date under <span class="font-medium text-fg-primary">Import options</span> to avoid overlapping plays.
							</p>
						</div>
					{/if}
				</div>

				<ImportCollapsibleSection
					id="tracearr-import-options"
					label={`Import options${activeOptionsSummary}`}
					bind:open={optionsOpen}
				>
					<div class="flex flex-col gap-3 pt-3">
								<div class="flex items-start justify-between gap-3">
									<div class="min-w-0">
										<label for="tracearr-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
											Upgrade basic server history plays
										</label>
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Replace matching basic Plex/Jellyfin watch rows in place with richer Tracearr stream and player telemetry.
										</p>
									</div>
									<Switch
										id="tracearr-upgrade-sparse"
										bind:checked={upgradeSparsePlays}
										disabled={submitting}
									/>
								</div>

								<div class="flex items-start justify-between gap-3">
									<div class="min-w-0">
										<label for="tracearr-dedup-existing" class="font-heading text-xs font-semibold text-fg-primary">
											Skip plays already in Miru
										</label>
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Skip plays that semantically overlap live Miru tracking or linked cross-server watch history.
										</p>
									</div>
									<Switch
										id="tracearr-dedup-existing"
										bind:checked={deduplicateExistingPlays}
										disabled={submitting}
									/>
								</div>

								<div class="flex flex-col gap-2 border-t border-border/60 pt-3 sm:flex-row sm:items-center sm:justify-between">
									<div class="min-w-0">
										<label for="tracearr-since-date" class="font-heading text-xs font-semibold text-fg-primary">
											Only import plays starting on or after (UTC)
										</label>
										<p class="mt-0.5 text-xs text-fg-muted">
											Optional. Leave blank to import all available history.
										</p>
									</div>
									<div class="flex items-center gap-2 shrink-0">
										<DatePicker
											id="tracearr-since-date"
											ariaLabel="Only import plays starting on or after"
											bind:value={sinceDate}
											disabled={submitting}
										/>
										{#if sinceDate}
											<Button
												variant="outline"
												size="sm"
												disabled={submitting}
												onclick={() => (sinceDate = '')}
												class="min-h-11 sm:min-h-8"
											>
												Clear
											</Button>
										{/if}
									</div>
								</div>
							</div>
				</ImportCollapsibleSection>

				<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
					{#if hasIncompleteSelection}
						<p role="status" class="text-xs font-medium text-warning text-pretty">
							Select a Miru target server for each checked Tracearr server.
						</p>
					{:else if activeMappings.length === 0 && supportedServers.length > 0}
						<p class="text-xs text-fg-muted text-pretty">
							Check at least one Tracearr server above to import.
						</p>
					{:else}
						<p class="text-xs text-fg-muted text-pretty">
							Live TV, photos, trailers, and active sessions are automatically skipped.
						</p>
					{/if}
					<div class="flex flex-wrap items-center gap-2">
						{#if submitting}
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
							onclick={() => runImport(true)}
							class="min-h-11 sm:min-h-9"
						>
							<FileSpreadsheet class="h-3.5 w-3.5" />
							{submitting && activeRunDryRun === true ? 'Previewing…' : 'Dry Run Preview'}
						</Button>
						<Button
							variant="primary"
							size="md"
							disabled={!canRunImport}
							onclick={() => runImport(false)}
							class="min-h-11 sm:min-h-9"
						>
							<Upload class="h-3.5 w-3.5" />
							{submitting && activeRunDryRun === false ? 'Importing…' : 'Run Import'}
						</Button>
					</div>
				</div>
			{/if}
		</div>
	{/if}

	{#if submitting && jobProgress}
		<ImportProgressBar ariaLabel="Tracearr import progress">
			{#snippet status()}
				{formatJobStatusText(jobProgress!)}
			{/snippet}
			{#snippet aside()}
				{#if jobProgress!.rateLimitWaitMs > 0}
					<span class="text-xs text-fg-muted">
						Paced <span class="font-mono tabular-nums">{Math.round(jobProgress!.rateLimitWaitMs / 1000)}s</span> for Tracearr rate limit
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
					<span class="text-xs text-fg-muted">
						<span class="font-mono tabular-nums">{importReport.servers.length}</span> server{importReport.servers.length === 1 ? '' : 's'}
					</span>
					<span class="text-xs text-fg-muted">
						Users synced: <span class="font-mono tabular-nums">{importReport.usersUpserted.toLocaleString()}</span>
					</span>
				</div>
				{#if !importReport.dryRun && (importReport.historyImported > 0 || (importReport.historyUpgraded ?? 0) > 0)}
					<a href="/history" class={buttonVariants({ variant: 'outline', size: 'sm', class: 'min-h-11 sm:min-h-8' })}>
						View History
						<ArrowRight class="h-3.5 w-3.5" />
					</a>
				{/if}
			</div>

			{#if isReportStale}
				<div class="rounded-lg bg-warning-soft/65 px-3 py-2 text-xs text-fg-secondary">
					Selections or options changed since this preview — run <span class="font-medium text-fg-primary">Dry Run Preview</span> again to refresh counts.
				</div>
			{:else if isZeroChangeDryRun}
				<div class="rounded-lg bg-elevated/55 px-3 py-2 text-xs text-fg-secondary">
					No new plays to import — all <span class="font-mono font-semibold text-fg-primary tabular-nums">{importReport.historyRowsRead.toLocaleString()}</span> rows are already in Miru or skipped.
				</div>
			{/if}

			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-6">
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
					<p class="text-xs font-medium text-fg-muted">Unsupported Media</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{importReport.historySkippedUnsupportedMedia.toLocaleString()}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Malformed</p>
					<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
						{importReport.malformedRows.toLocaleString()}
					</p>
				</div>
			</div>

			{#if importReport.servers.length > 0}
				<div class="border-t border-border pt-3">
					<!-- Desktop/tablet table -->
					<div class="hidden max-h-80 overflow-auto overscroll-contain sm:block">
						<table class="w-full text-left text-xs">
							<caption class="sr-only">Per-server Tracearr import breakdown</caption>
							<thead>
								<tr class="border-b border-border text-fg-muted">
									<th scope="col" class="pb-2 pr-3 font-medium">Tracearr Server</th>
									<th scope="col" class="pb-2 pr-3 font-medium">Miru Target</th>
									<th scope="col" class="pb-2 pr-3 text-right font-medium">
										{importReport.dryRun ? 'Would Import' : 'Imported'}
									</th>
									<th scope="col" class="pb-2 pr-3 text-right font-medium">Duplicates</th>
									<th scope="col" class="pb-2 text-right font-medium">Unsupported</th>
								</tr>
							</thead>
							<tbody class="divide-y divide-border/60">
								{#each importReport.servers as srv (srv.tracearrServerId)}
									<tr>
										<td class="py-2 pr-3 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">
											{srv.tracearrServerName}
										</td>
										<td class="py-2 pr-3 break-words text-fg-secondary [overflow-wrap:anywhere]">
											{resolveTargetServerLabel(srv)}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-primary">
											{srv.historyImported.toLocaleString()}
										</td>
										<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-secondary">
											{srv.historySkippedDuplicate.toLocaleString()}
										</td>
										<td class="py-2 text-right font-mono tabular-nums text-fg-secondary">
											{srv.historySkippedUnsupportedMedia.toLocaleString()}
										</td>
									</tr>
								{/each}
							</tbody>
						</table>
					</div>

					<!-- Mobile stacked rows (375px safe, zero horizontal overflow) -->
					<div class="flex flex-col gap-2 sm:hidden">
						{#each importReport.servers as srv (srv.tracearrServerId)}
							<div class="flex flex-col gap-1.5 rounded-lg bg-elevated/55 p-3 text-xs">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<span class="min-w-0 break-words font-medium text-fg-primary [overflow-wrap:anywhere]">{srv.tracearrServerName}</span>
									<span class="min-w-0 break-words text-fg-secondary [overflow-wrap:anywhere]">{resolveTargetServerLabel(srv)}</span>
								</div>
								<div class="grid grid-cols-3 gap-2 text-fg-muted">
									<span>
										{importReport.dryRun ? 'Would import' : 'Imported'}:
										<span class="font-mono font-semibold text-fg-primary tabular-nums">
											{srv.historyImported.toLocaleString()}
										</span>
									</span>
									<span>
										Duplicates:
										<span class="font-mono text-fg-secondary tabular-nums">
											{srv.historySkippedDuplicate.toLocaleString()}
										</span>
									</span>
									<span>
										Unsupported:
										<span class="font-mono text-fg-secondary tabular-nums">
											{srv.historySkippedUnsupportedMedia.toLocaleString()}
										</span>
									</span>
								</div>
							</div>
						{/each}
					</div>
				</div>
			{/if}

			<ImportWarningsSection
				id="tracearr-import-warnings-list"
				warnings={importReport.warnings}
				bind:open={warningsOpen}
			/>
		</div>
	{/if}

	<ImportCollapsibleSection
		id="tracearr-cli-tips"
		label="CLI import for large histories"
		bordered
		bind:open={cliTipsOpen}
	>
		<div class="pt-3 text-xs text-fg-muted">
			<ImportCliCommandTip command={TRACEARR_CLI_COMMAND}>
				{#snippet description()}
					For unattended runs or large histories, run the CLI directly on the Miru host:
				{/snippet}
			</ImportCliCommandTip>
		</div>
	</ImportCollapsibleSection>
</section>
