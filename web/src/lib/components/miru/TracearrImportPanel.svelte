<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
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
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { modalBanner } from '$lib/motion';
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
		onImportCompleted?: (report: TracearrImportReport) => void | Promise<void>;
	};

	let { onImportCompleted }: Props = $props();

	let baseUrl = $state('');
	let apiToken = $state('');
	let inspecting = $state(false);
	let inspectError = $state<string | null>(null);
	let inspectResult = $state.raw<InspectTracearrResponse | null>(null);

	let selectedByServerId = $state<Record<string, boolean>>({});
	let targetByServerId = $state<Record<string, string>>({});
	let sinceDate = $state('');
	let upgradeSparsePlays = $state(true);
	let deduplicateExistingPlays = $state(true);
	let optionsOpen = $state(false);

	let submitting = $state(false);
	let activeJobId = $state<string | null>(null);
	let jobProgress = $state.raw<TracearrImportProgress | null>(null);
	let importError = $state<string | null>(null);
	let importReport = $state.raw<TracearrImportReport | null>(null);
	let warningsOpen = $state(false);
	let cliTipsOpen = $state(false);
	let cliCmdCopied = $state(false);

	let activeAbortController: AbortController | null = null;
	let inspectAbortController: AbortController | null = null;
	let cliCopyTimer: ReturnType<typeof setTimeout> | null = null;

	onDestroy(() => {
		activeAbortController?.abort();
		inspectAbortController?.abort();
		if (cliCopyTimer) {
			clearTimeout(cliCopyTimer);
			cliCopyTimer = null;
		}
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

	const hasSelectedPlexServer = $derived(
		supportedServers.some(
			(server) =>
				server.serverType === 'plex' &&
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
		importError = null;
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
		sinceDate = '';
		inspectError = null;
		importError = null;
		importReport = null;
		selectedByServerId = {};
		targetByServerId = {};
	}

	async function runImport(dryRun: boolean) {
		if (!canRunImport) return;
		const controller = new AbortController();
		activeAbortController = controller;
		submitting = true;
		activeJobId = null;
		importError = null;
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
			activeJobId = started.jobId;
			jobProgress = started.progress;

			const completed = await pollTracearrImportJob({
				jobId: started.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					jobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			if (!dryRun && completed.report) {
				await onImportCompleted?.(completed.report);
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				importError = null;
			} else if (err instanceof MiruApiError) {
				importError = err.detail;
			} else {
				importError = 'Tracearr import failed unexpectedly before Miru could finish.';
			}
		} finally {
			activeAbortController = null;
			activeJobId = null;
			submitting = false;
			jobProgress = null;
		}
	}

	async function cancelImport() {
		const jobId = activeJobId;
		activeAbortController?.abort();
		if (jobId) {
			await cancelTracearrImportJob(jobId);
		}
	}

	async function copyCliCommand() {
		if (await copyToClipboard(TRACEARR_CLI_COMMAND)) {
			cliCmdCopied = true;
			if (cliCopyTimer) clearTimeout(cliCopyTimer);
			cliCopyTimer = setTimeout(() => {
				cliCmdCopied = false;
				cliCopyTimer = null;
			}, 2000);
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
		<p class="mt-0.5 text-xs text-fg-muted text-pretty">
			Connect to a Tracearr instance to import Plex and Jellyfin playback history for movies, episodes, and music. Safe to re-run — duplicate plays are skipped automatically.
		</p>
	</div>

	{#if !inspectResult}
		<form onsubmit={handleInspect} class="flex flex-col gap-4 px-4 py-4">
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
						disabled={inspecting}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50"
					/>
					<p class="text-xs text-fg-muted">
						Include any reverse-proxy subpath (e.g. <span class="font-mono">https://host/tracearr</span>).
					</p>
				</div>

				<div class="flex min-w-0 flex-col gap-1.5">
					<label for="tracearr-api-token" class="font-heading text-xs font-semibold text-fg-primary">
						Public API Token
					</label>
					<input
						id="tracearr-api-token"
						type="password"
						required
						autocomplete="off"
						placeholder="trr_pub_..."
						bind:value={apiToken}
						disabled={inspecting}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50"
					/>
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
				>
					<RefreshCw class={inspecting ? 'h-3.5 w-3.5 animate-spin' : 'h-3.5 w-3.5'} />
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
			<div class="flex flex-wrap items-center gap-2 text-xs">
				<StatusBadge tone="success">Connected</StatusBadge>
				<span class="font-mono text-fg-primary">{baseUrl.trim()}</span>
				{#if inspectResult.tracearrVersion}
					<Tag tone="neutral" mono>v{inspectResult.tracearrVersion}</Tag>
				{/if}
			</div>
			<Button variant="outline" size="sm" disabled={submitting} onclick={resetConnection}>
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
								<label class="flex min-w-0 flex-1 cursor-pointer items-center gap-2.5">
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
										<span class="truncate font-heading text-xs font-semibold text-fg-primary">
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
								sparse native play{selectedSparsePlayCount === 1 ? '' : 's'} across the selected target server{activeMappings.length === 1 ? '' : 's'} will be upgraded in place with Tracearr stream &amp; player telemetry.
							</p>
						</div>
					{/if}

					{#if hasSelectedPlexServer}
						<div class="flex items-start gap-2 rounded-lg bg-warning-soft/75 px-3 py-2 text-xs text-fg-secondary">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
							<p class="text-pretty">
								If you already imported Tautulli history for a selected Plex server, set a start date under <span class="font-medium text-fg-primary">Import options</span> to avoid overlapping plays.
							</p>
						</div>
					{/if}
				</div>

				<div class="px-4 py-3">
					<button
						type="button"
						aria-expanded={optionsOpen}
						aria-controls="tracearr-import-options"
						onclick={() => (optionsOpen = !optionsOpen)}
						class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span>Import options{sinceDate ? ` (since ${sinceDate})` : ''}</span>
						<ChevronDown
							aria-hidden="true"
							class={optionsOpen
								? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
								: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
						/>
					</button>
					<div
						id="tracearr-import-options"
						class="miru-collapse"
						data-open={optionsOpen ? 'true' : 'false'}
						aria-hidden={!optionsOpen}
						inert={!optionsOpen}
					>
						<div class="miru-collapse-inner">
							<div class="flex flex-col gap-3 pt-3">
								<div class="flex items-start justify-between gap-3">
									<div class="min-w-0">
										<label for="tracearr-upgrade-sparse" class="font-heading text-xs font-semibold text-fg-primary">
											Upgrade sparse native plays
										</label>
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Replace matching point-in-time Plex/Jellyfin native history rows in place with richer Tracearr stream and player telemetry.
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
											>
												Clear
											</Button>
										{/if}
									</div>
								</div>
							</div>
						</div>
					</div>
				</div>

				<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
					<p class="text-xs text-fg-muted">
						Live TV, photos, trailers, and active sessions are automatically skipped.
					</p>
					<div class="flex flex-wrap items-center gap-2">
						{#if submitting}
							<Button variant="outline" size="md" onclick={cancelImport}>
								<X class="h-3.5 w-3.5" />
								Cancel
							</Button>
						{/if}
						<Button
							variant="outline"
							size="md"
							disabled={!canRunImport}
							onclick={() => runImport(true)}
						>
							<FileSpreadsheet class="h-3.5 w-3.5" />
							{submitting ? 'Processing…' : 'Dry Run Preview'}
						</Button>
						<Button
							variant="primary"
							size="md"
							disabled={!canRunImport}
							onclick={() => runImport(false)}
						>
							<Upload class="h-3.5 w-3.5" />
							{submitting ? 'Importing…' : 'Run Import'}
						</Button>
					</div>
				</div>
			{/if}
		</div>
	{/if}

	{#if submitting && jobProgress}
		<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
			<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
				<span class="font-medium text-fg-primary">
					{formatJobStatusText(jobProgress)}
				</span>
				{#if jobProgress.rateLimitWaitMs > 0}
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						Paced {Math.round(jobProgress.rateLimitWaitMs / 1000)}s for Tracearr rate limit
					</span>
				{/if}
			</div>
			<div
				role="progressbar"
				aria-label="Tracearr import progress"
				aria-valuemin={0}
				aria-valuemax={100}
				class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
			>
				<div class="h-full w-2/5 rounded-full bg-accent animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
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
						{importReport.servers.length} server{importReport.servers.length === 1 ? '' : 's'}
					</span>
				</div>
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					Users synced: {importReport.usersUpserted}
				</span>
			</div>

			<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-6">
				<div>
					<p class="text-xs font-medium text-fg-muted">Users</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.usersDiscovered}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Rows Read</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.historyRowsRead}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">
						{importReport.dryRun ? 'Would Import' : 'Imported'}
					</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
						{importReport.historyImported}
					</p>
				</div>
				{#if (importReport.historyUpgraded ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">
							{importReport.dryRun ? 'Would Upgrade' : 'Upgraded'}
						</p>
						<p class="mt-0.5 font-mono text-base font-bold text-accent-hi tabular-nums">
							{importReport.historyUpgraded}
						</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Skipped Duplicates</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{importReport.historySkippedDuplicate}
					</p>
				</div>
				{#if (importReport.historySkippedSemanticDuplicate ?? 0) > 0}
					<div>
						<p class="text-xs font-medium text-fg-muted">Matched Existing</p>
						<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
							{importReport.historySkippedSemanticDuplicate}
						</p>
					</div>
				{/if}
				<div>
					<p class="text-xs font-medium text-fg-muted">Unsupported Media</p>
					<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">
						{importReport.historySkippedUnsupportedMedia}
					</p>
				</div>
				<div>
					<p class="text-xs font-medium text-fg-muted">Malformed</p>
					<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
						{importReport.malformedRows}
					</p>
				</div>
			</div>

			{#if importReport.servers.length > 0}
				<div class="overflow-x-auto border-t border-border pt-3">
					<table class="w-full text-left text-xs">
						<thead>
							<tr class="border-b border-border text-fg-muted">
								<th class="pb-2 pr-3 font-medium">Tracearr Server</th>
								<th class="pb-2 pr-3 font-medium">Miru Target</th>
								<th class="pb-2 pr-3 text-right font-medium">
									{importReport.dryRun ? 'Would Import' : 'Imported'}
								</th>
								<th class="pb-2 pr-3 text-right font-medium">Duplicates</th>
								<th class="pb-2 text-right font-medium">Unsupported</th>
							</tr>
						</thead>
						<tbody class="divide-y divide-border/60">
							{#each importReport.servers as srv (srv.tracearrServerId)}
								<tr>
									<td class="py-2 pr-3 font-medium text-fg-primary">
										{srv.tracearrServerName}
									</td>
									<td class="py-2 pr-3 text-fg-secondary">
										{resolveTargetServerLabel(srv)}
									</td>
									<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-primary">
										{srv.historyImported}
									</td>
									<td class="py-2 pr-3 text-right font-mono tabular-nums text-fg-secondary">
										{srv.historySkippedDuplicate}
									</td>
									<td class="py-2 text-right font-mono tabular-nums text-fg-secondary">
										{srv.historySkippedUnsupportedMedia}
									</td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			{/if}

			{#if importReport.warnings.length > 0}
				<div class="border-t border-border pt-2.5">
					<button
						type="button"
						aria-expanded={warningsOpen}
						aria-controls="tracearr-import-warnings-list"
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
						id="tracearr-import-warnings-list"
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

	<div class="border-t border-border px-4 py-3">
		<button
			type="button"
			aria-expanded={cliTipsOpen}
			aria-controls="tracearr-cli-tips"
			onclick={() => (cliTipsOpen = !cliTipsOpen)}
			class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
			id="tracearr-cli-tips"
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
						<Button variant="outline" size="sm" class="shrink-0" onclick={copyCliCommand}>
							{#if cliCmdCopied}
								<Check class="h-3.5 w-3.5 text-success" />
								Copied
							{:else}
								<Copy class="h-3.5 w-3.5" />
								Copy CLI command
							{/if}
						</Button>
					</div>
					<pre class="max-w-full overflow-x-auto rounded-lg bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{TRACEARR_CLI_COMMAND}</code></pre>
				</div>
			</div>
		</div>
	</div>
</section>
