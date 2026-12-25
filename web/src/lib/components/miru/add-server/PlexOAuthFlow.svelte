<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import { api, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		DiscoveredServerLibraryDto,
		PlexConnectionOptionDto,
		PlexDiscoveredServerDto,
		PlexSelectServerResponse
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn, safeHttpUrl } from '$lib/utils';
	import LibraryProbeStep from './LibraryProbeStep.svelte';
	import ServerConnectedCard from './ServerConnectedCard.svelte';
	import {
		EMPTY_LIBRARY_SUMMARY,
		formatAddServerApiError,
		type LibraryStepSummary,
		type PlexWizardStep
	} from './types';

	type Props = {
		open: boolean;
		reconnectServer: AdminServerStatusDto | null;
		isReconnecting: boolean;
		connectedMachineIds: ReadonlySet<string>;
		existingSlugs: ReadonlySet<string>;
		supportsHistoryExport: boolean;
		hadExistingServersOnOpen: boolean;
		onConnected: (notice: string) => void | Promise<void>;
		onClose: () => void;
		onBannerTransitionStart: () => void;
		onBannerTransitionEnd: () => void;
		step?: PlexWizardStep;
		error?: string | null;
		busy?: boolean;
		discoveredCount?: number;
		availableCount?: number;
		selectedServerName?: string | null;
		canContinueSelect?: boolean;
		librarySummary?: LibraryStepSummary;
		doneServerRef?: string | null;
	};

	let {
		open,
		reconnectServer,
		isReconnecting,
		connectedMachineIds,
		existingSlugs,
		supportsHistoryExport,
		hadExistingServersOnOpen,
		onConnected,
		onClose,
		onBannerTransitionStart,
		onBannerTransitionEnd,
		step = $bindable<PlexWizardStep>('starting'),
		error = $bindable<string | null>(null),
		busy = $bindable(false),
		discoveredCount = $bindable(0),
		availableCount = $bindable(0),
		selectedServerName = $bindable<string | null>(null),
		canContinueSelect = $bindable(false),
		librarySummary = $bindable<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY }),
		doneServerRef = $bindable<string | null>(null)
	}: Props = $props();

	let oauthPinId = $state<number | null>(null);
	let oauthAuthUrl = $state('');
	let oauthExpiresAtMs = $state(0);
	let authUrlCopied = $state(false);
	let nowTickMs = $state(Date.now());
	let discoveredServers = $state<PlexDiscoveredServerDto[]>([]);
	let selectedMachineId = $state('');
	let selectedConnectionUri = $state('');
	let externalUrlInput = $state('');
	let slugInput = $state('');
	let selectResult = $state<PlexSelectServerResponse | null>(null);

	let probedLibraries = $state.raw<DiscoveredServerLibraryDto[]>([]);
	let probedLibrariesUnavailable = $state(false);
	let probedServerName = $state('');
	let probedServerBaseUrl = $state('');
	let excludedLibraryKeys = $state<Set<string>>(new Set());
	let libraryRescanning = $state(false);
	let lastSavedMonitoredCount = $state<number | null>(null);
	let lastSavedTotalLibraries = $state<number | null>(null);

	let flowToken = 0;
	let pollTimerId: ReturnType<typeof setInterval> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;
	let copyResetTimerId: ReturnType<typeof setTimeout> | null = null;

	const slugError = $derived(validateServerSlug(slugInput, { existingSlugs }));

	function isAlreadyConnected(machineId: string): boolean {
		return !isReconnecting && connectedMachineIds.has(machineId);
	}

	const selectedServer = $derived(
		discoveredServers.find((s) => s.machineId === selectedMachineId) ?? null
	);

	const availableServers = $derived(
		discoveredServers.filter((srv) => !isAlreadyConnected(srv.machineId))
	);

	const monitoredLibraryCount = $derived(
		probedLibraries.filter((lib) => !excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const excludedLibraryCount = $derived(
		probedLibraries.filter((lib) => excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const remainingCountdown = $derived.by(() => {
		const remainingSec = Math.max(0, Math.floor((oauthExpiresAtMs - nowTickMs) / 1000));
		const mins = Math.floor(remainingSec / 60);
		const secs = remainingSec % 60;
		return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
	});

	$effect(() => {
		busy = step === 'scanning-libraries' || step === 'saving' || libraryRescanning;
		discoveredCount = discoveredServers.length;
		availableCount = availableServers.length;
		selectedServerName = selectedServer?.name ?? null;
		canContinueSelect = Boolean(
			selectedMachineId && selectedConnectionUri.trim() && !slugError
		);
		librarySummary = {
			total: probedLibraries.length,
			monitored: monitoredLibraryCount,
			excluded: excludedLibraryCount,
			unavailable: probedLibrariesUnavailable,
			rescanning: libraryRescanning
		};
		doneServerRef = selectResult?.slug ?? selectResult?.serverId ?? null;
	});

	function stopTimers() {
		if (pollTimerId !== null) {
			clearInterval(pollTimerId);
			pollTimerId = null;
		}
		if (countdownTimerId !== null) {
			clearInterval(countdownTimerId);
			countdownTimerId = null;
		}
		if (copyResetTimerId !== null) {
			clearTimeout(copyResetTimerId);
			copyResetTimerId = null;
		}
	}

	function invalidateFlow() {
		flowToken += 1;
		stopTimers();
	}

	function isActiveFlow(token: number): boolean {
		return token === flowToken && open;
	}

	function resetLibraryState() {
		probedLibraries = [];
		probedLibrariesUnavailable = false;
		probedServerName = '';
		probedServerBaseUrl = '';
		excludedLibraryKeys = new Set();
		libraryRescanning = false;
		lastSavedMonitoredCount = null;
		lastSavedTotalLibraries = null;
	}

	function selectedExclusionPayload(includeExclusions: boolean): { excludedSectionKeys?: string[] } {
		if (!includeExclusions) return {};
		if (probedLibrariesUnavailable && probedLibraries.length === 0) return {};
		return { excludedSectionKeys: [...excludedLibraryKeys] };
	}

	export async function startOAuth() {
		invalidateFlow();
		step = 'starting';
		error = null;
		oauthPinId = null;
		oauthAuthUrl = '';
		authUrlCopied = false;
		discoveredServers = [];
		selectedMachineId = '';
		selectedConnectionUri = '';
		externalUrlInput = '';
		slugInput = '';
		selectResult = null;
		resetLibraryState();

		const token = flowToken;
		try {
			const started = unwrap(await api.POST('/api/v1/admin/plex/oauth/start'));
			if (!isActiveFlow(token)) return;
			const validatedAuthUrl = safeHttpUrl(started.authUrl);
			if (!validatedAuthUrl) {
				error = 'Plex returned an invalid authorization URL';
				step = 'expired';
				return;
			}
			oauthPinId = started.pinId;
			oauthAuthUrl = validatedAuthUrl;
			oauthExpiresAtMs = started.expiresAtMs;
			nowTickMs = Date.now();
			step = 'waiting';

			countdownTimerId = setInterval(() => {
				if (!isActiveFlow(token)) {
					stopTimers();
					return;
				}
				nowTickMs = Date.now();
				if (nowTickMs >= oauthExpiresAtMs && step === 'waiting') {
					stopTimers();
					step = 'expired';
				}
			}, 1000);

			pollTimerId = setInterval(() => {
				void pollPinOnce(token);
			}, 2000);
		} catch (err) {
			if (!isActiveFlow(token)) return;
			error = formatAddServerApiError(err, 'Failed to start Plex sign-in');
			step = 'expired';
		}
	}

	async function pollPinOnce(token: number) {
		if (!isActiveFlow(token) || oauthPinId === null || step !== 'waiting') return;
		const pinId = oauthPinId;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/poll/{pinId}', {
					params: { path: { pinId } }
				})
			);
			if (!isActiveFlow(token) || step !== 'waiting') return;
			oauthExpiresAtMs = poll.expiresAtMs;
			if (poll.status === 'AUTHORIZED') {
				stopTimers();
				await loadDiscoveredServers(pinId, token);
			} else if (poll.status === 'EXPIRED') {
				stopTimers();
				step = 'expired';
			}
		} catch (err) {
			if (!isActiveFlow(token)) return;
			stopTimers();
			error = formatAddServerApiError(err, 'Failed to poll Plex authorization');
			step = 'expired';
		}
	}

	async function loadDiscoveredServers(pinId: number, token: number) {
		if (!isActiveFlow(token)) return;
		step = 'discovering';
		error = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/servers', {
					params: { query: { pinId } }
				})
			);
			if (!isActiveFlow(token)) return;
			discoveredServers = res.servers;
			const preferred =
				(reconnectServer?.machineId
					? res.servers.find((s) => s.machineId === reconnectServer.machineId)
					: null) ??
				res.servers.find((s) => !isAlreadyConnected(s.machineId)) ??
				null;
			if (preferred) {
				selectedMachineId = preferred.machineId;
				selectedConnectionUri = preferred.connections[0]?.uri ?? '';
				if (reconnectServer && preferred.machineId === reconnectServer.machineId) {
					externalUrlInput = reconnectServer.externalUrl ?? '';
				}
			} else {
				selectedMachineId = '';
				selectedConnectionUri = '';
			}
			step = 'select';
		} catch (err) {
			if (!isActiveFlow(token)) return;
			error = formatAddServerApiError(err, 'Failed to discover Plex servers');
			step = 'expired';
		}
	}

	function chooseServer(server: PlexDiscoveredServerDto) {
		if (isAlreadyConnected(server.machineId)) return;
		if (server.machineId !== selectedMachineId) {
			externalUrlInput =
				reconnectServer && server.machineId === reconnectServer.machineId
					? (reconnectServer.externalUrl ?? '')
					: '';
		}
		selectedMachineId = server.machineId;
		selectedConnectionUri = server.connections[0]?.uri ?? '';
	}

	async function probeLibraries(isRetry = false) {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		if (slugError) {
			error = slugError;
			return;
		}
		const token = flowToken;
		if (isRetry) {
			libraryRescanning = true;
		} else {
			step = 'scanning-libraries';
		}
		error = null;
		const trimmedExternalUrl = externalUrlInput.trim();
		const trimmedSlug = normalizeServerSlug(slugInput);
		try {
			const probed = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/libraries', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {}),
						...(trimmedSlug ? { slug: trimmedSlug } : {})
					}
				})
			);
			if (!isActiveFlow(token)) return;
			if (!probed.supportsLibraries) {
				resetLibraryState();
				await confirmSelection(false);
				return;
			}
			probedLibraries = probed.libraries;
			probedLibrariesUnavailable = probed.librariesFetchUnavailable;
			probedServerName = probed.serverName;
			probedServerBaseUrl = probed.baseUrl;
			excludedLibraryKeys = new Set(probed.existingExcludedSectionKeys);
			step = 'libraries';
		} catch (err) {
			if (!isActiveFlow(token)) return;
			error = formatAddServerApiError(err, 'Failed to scan Plex server libraries');
			if (!isRetry) {
				step = 'select';
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function confirmSelection(includeExclusions = true) {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		if (slugError) {
			error = slugError;
			return;
		}
		const token = flowToken;
		const totalLibraries =
			includeExclusions && !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;
		step = 'saving';
		error = null;
		const trimmedExternalUrl = externalUrlInput.trim();
		const trimmedSlug = normalizeServerSlug(slugInput);
		try {
			const result = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/select', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {}),
						...(trimmedSlug ? { slug: trimmedSlug } : {}),
						...selectedExclusionPayload(includeExclusions)
					}
				})
			);
			if (!isActiveFlow(token)) return;
			selectResult = result;
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			await onConnected(`Connected Plex server '${result.serverName}' (${result.slug}).`);
			if (!isActiveFlow(token)) return;
			step = 'done';
		} catch (err) {
			if (!isActiveFlow(token)) return;
			error = formatAddServerApiError(err, 'Failed to save Plex server selection');
			step = includeExclusions ? 'libraries' : 'select';
		}
	}

	export function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (step === 'select') {
			void probeLibraries(false);
		} else if (step === 'libraries') {
			void confirmSelection(true);
		}
	}

	export function goBackToSelect() {
		error = null;
		step = 'select';
	}

	async function copyAuthUrl() {
		if (!oauthAuthUrl) return;
		try {
			await navigator.clipboard.writeText(oauthAuthUrl);
			authUrlCopied = true;
			if (copyResetTimerId !== null) clearTimeout(copyResetTimerId);
			copyResetTimerId = setTimeout(() => {
				copyResetTimerId = null;
				authUrlCopied = false;
			}, 2500);
		} catch {
			// ignore clipboard permission issues
		}
	}

	function connectionLabel(conn: PlexConnectionOptionDto): string {
		if (conn.relay) return 'Relay';
		if (conn.local) return 'Local LAN';
		return 'Remote';
	}

	onMount(() => {
		if (open) {
			void startOAuth();
		}
	});

	$effect(() => {
		if (!open) {
			invalidateFlow();
		}
	});

	onDestroy(() => {
		invalidateFlow();
	});
</script>

{#snippet radioIndicator(checked: boolean)}
	<span
		aria-hidden="true"
		class={cn(
			'mt-0.5 inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full border transition-colors duration-150',
			checked ? 'border-accent bg-accent text-accent-fg' : 'border-input-border bg-surface'
		)}
	>
		{#if checked}
			<Check class="h-2.5 w-2.5 stroke-[3]" />
		{/if}
	</span>
{/snippet}

{#if step === 'scanning-libraries'}
	<LibraryProbeStep
		mode="scanning"
		heading={`Scanning libraries on ${selectedServer?.name ?? 'Plex server'}…`}
		subtitle="Checking connection reachability and fetching library sections with item counts."
	/>
{:else if step === 'starting' || step === 'discovering' || step === 'saving'}
	<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
		<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
		<div class="space-y-1">
			<p class="font-heading text-sm font-semibold text-fg-primary">
				{#if step === 'starting'}
					Creating Plex OAuth PIN…
				{:else if step === 'discovering'}
					Discovering Plex servers…
				{:else}
					Saving encrypted credentials &amp; reloading…
				{/if}
			</p>
			<p class="text-xs text-fg-muted">
				{#if step === 'starting'}
					Preparing a temporary authorization link with plex.tv.
				{:else if step === 'discovering'}
					Checking accessible Plex Media Servers and connection endpoints.
				{:else}
					Applying server configuration and starting live telemetry.
				{/if}
			</p>
		</div>
	</div>
{:else if step === 'waiting'}
	<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
		<div class="flex items-center justify-between gap-2">
			<span class="inline-flex items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
				<Loader2 class="h-3.5 w-3.5 animate-spin text-accent-hi motion-reduce:animate-none" />
				Waiting for Plex authorization…
			</span>
			<Tag tone="accent" mono>{remainingCountdown}</Tag>
		</div>
		<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
			Open the Plex sign-in page below to authorize Miru with your Plex account, or copy the link to sign in on another device.
		</p>
		<div class="flex flex-col gap-2 sm:flex-row">
			<a
				href={oauthAuthUrl}
				target="_blank"
				rel="noopener noreferrer"
				class={buttonVariants({ variant: 'primary', size: 'md', class: 'w-full sm:w-auto sm:flex-1' })}
			>
				<ExternalLink class="h-3.5 w-3.5" />
				Open app.plex.tv Sign-In
			</a>
			<Button variant="outline" size="md" onclick={copyAuthUrl} class="w-full shrink-0 sm:w-auto">
				<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
					<span class="miru-icon-swap-layer" data-active={authUrlCopied ? 'true' : 'false'}>
						<Check class="h-3.5 w-3.5 text-success" />
					</span>
					<span class="miru-icon-swap-layer" data-active={!authUrlCopied ? 'true' : 'false'}>
						<Copy class="h-3.5 w-3.5" />
					</span>
				</span>
				<span>{authUrlCopied ? 'Link Copied' : 'Copy Sign-In URL'}</span>
			</Button>
		</div>
		<p class="break-all rounded-lg border border-border/70 bg-canvas px-3 py-2 font-mono text-xs text-fg-muted">
			{oauthAuthUrl}
		</p>
	</div>
{:else if step === 'expired'}
	<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
		<AlertTriangle class="h-6 w-6 text-warning" />
		<div class="max-w-sm">
			<p class="font-heading text-sm font-semibold text-fg-primary">Plex Sign-In Expired or Interrupted</p>
			<p class="mt-1 text-xs text-fg-secondary text-pretty">
				Start a fresh PIN session to authorize Miru with your Plex account.
			</p>
		</div>
	</div>
{:else if step === 'select'}
	{#if discoveredServers.length === 0}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<p class="font-heading text-sm font-semibold text-fg-primary">No Plex Servers Found</p>
			<p class="max-w-sm text-xs text-fg-secondary text-pretty">
				This Plex account does not have any accessible Plex Media Server resources.
			</p>
		</div>
	{:else}
		<div class="flex flex-col gap-4">
			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">1. Select Plex Server</span>
				{#if availableServers.length === 0}
					<div
						role="note"
						class="rounded-xl border border-accent/35 bg-accent-soft/50 px-3.5 py-2.5 text-xs text-fg-secondary"
					>
						Every Plex server on this account is already connected to Miru. Use Reconnect on an existing server row to rotate credentials, or try another Plex account.
					</div>
				{/if}
				<div role="group" aria-label="Discovered Plex servers" class="flex flex-col gap-2">
					{#each discoveredServers as srv (srv.machineId)}
						{@const alreadyConnected = isAlreadyConnected(srv.machineId)}
						{@const active = !alreadyConnected && srv.machineId === selectedMachineId}
						<button
							type="button"
							aria-pressed={active}
							disabled={alreadyConnected}
							aria-disabled={alreadyConnected}
							data-already-connected={alreadyConnected ? 'true' : undefined}
							onclick={() => chooseServer(srv)}
							class={cn(
								'flex items-start justify-between gap-3 rounded-xl border p-3 text-left transition-[border-color,background-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								alreadyConnected
									? 'cursor-not-allowed border-border/60 bg-elevated/45 opacity-60'
									: active
										? 'cursor-pointer border-accent bg-accent-soft/75 ring-1 ring-accent'
										: 'cursor-pointer border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
							)}
						>
							<span class="flex min-w-0 flex-1 flex-col gap-1">
								<span class="flex flex-wrap items-center justify-between gap-2">
									<span class="font-heading text-sm font-semibold text-fg-primary">{srv.name}</span>
									<span class="flex flex-wrap items-center gap-1">
										{#if alreadyConnected}
											<Tag tone="accent">Already connected</Tag>
										{/if}
										{#if srv.owned}
											<Tag tone="neutral">Owned</Tag>
										{/if}
										<StatusBadge tone={srv.presence ? 'success' : 'neutral'}>
											{srv.presence ? 'Online' : 'Offline'}
										</StatusBadge>
									</span>
								</span>
								<span class="font-mono text-xs text-fg-muted">
									{[srv.platform, srv.productVersion ? `v${srv.productVersion}` : null, srv.machineId]
										.filter(Boolean)
										.join(' · ')}
								</span>
							</span>
							{#if !alreadyConnected}
								{@render radioIndicator(active)}
							{/if}
						</button>
					{/each}
				</div>
			</div>

			{#if selectedServer}
				<div class="flex flex-col gap-2.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">2. Choose Connection URI</span>
					<div class="flex flex-col gap-1.5">
						{#each selectedServer.connections as conn (conn.uri)}
							{@const checked = selectedConnectionUri === conn.uri}
							<label
								class={cn(
									'flex cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 py-2.5 text-xs transition-colors',
									checked
										? 'border-accent bg-accent-soft/50'
										: 'border-transparent bg-elevated hover:border-border-strong'
								)}
							>
								<div class="flex min-w-0 items-center gap-2.5">
									<input
										type="radio"
										name="plex-connection-uri"
										value={conn.uri}
										{checked}
										onchange={() => (selectedConnectionUri = conn.uri)}
										class="shrink-0 accent-accent"
									/>
									<span class="truncate font-mono text-xs text-fg-primary" title={conn.uri}>
										{conn.uri}
									</span>
								</div>
								<div class="flex shrink-0 items-center gap-1">
									<Tag tone={conn.local ? 'accent' : conn.relay ? 'warning' : 'neutral'}>
										{connectionLabel(conn)}
									</Tag>
									<Tag tone="neutral" mono>{conn.protocol.toUpperCase()}</Tag>
								</div>
							</label>
						{/each}
					</div>

					<label class="mt-1 flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-secondary">
							Or enter custom connection URI
						</span>
						<input
							type="url"
							bind:value={selectedConnectionUri}
							placeholder="http://192.168.1.50:32400"
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
					</label>

					<div class="mt-1 flex flex-col gap-3 border-t border-border pt-4">
						<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
						{#if !reconnectServer}
							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
								</span>
								<input
									id="plex-oauth-slug-input"
									type="text"
									bind:value={slugInput}
									placeholder="e.g. plex-main"
									aria-invalid={slugError ? 'true' : undefined}
									aria-describedby="plex-oauth-slug-hint"
									class={cn(
										'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
										slugError
											? 'border-danger focus:border-danger focus:ring-danger/40'
											: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
									)}
								/>
								{#if slugError}
									<span id="plex-oauth-slug-hint" role="alert" class="text-xs text-danger">{slugError}</span>
								{:else}
									<span id="plex-oauth-slug-hint" class="text-xs text-fg-muted text-pretty">
										URL-safe identifier used in <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">/tautulli/&lt;slug&gt;</code> and duplicate-name labels. Auto-generated if left blank.
									</span>
								{/if}
							</label>
						{/if}

						<label class="flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								External URL <span class="font-normal text-fg-muted">(optional)</span>
							</span>
							<input
								id="plex-oauth-external-url-input"
								type="url"
								autocomplete="url"
								spellcheck="false"
								bind:value={externalUrlInput}
								placeholder="https://plex.example.com"
								class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							<span class="text-xs text-fg-muted text-pretty">
								Browser-reachable URL (e.g. <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://plex.example.com</code> or <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://app.plex.tv</code>) for &ldquo;Open in Plex&rdquo; links and webhooks.
							</span>
						</label>
					</div>
				</div>
			{/if}
		</div>
	{/if}
{:else if step === 'libraries'}
	<LibraryProbeStep
		mode="select"
		serverName={probedServerName}
		serverBaseUrl={probedServerBaseUrl}
		libraries={probedLibraries}
		excludedKeys={excludedLibraryKeys}
		librariesUnavailable={probedLibrariesUnavailable}
		rescanning={libraryRescanning}
		disabled={busy}
		onRetryScan={() => void probeLibraries(true)}
		onChangeExcludedKeys={(next) => {
			excludedLibraryKeys = next;
		}}
		{onBannerTransitionStart}
		{onBannerTransitionEnd}
	/>
{:else if step === 'done' && selectResult}
	<ServerConnectedCard
		serverName={selectResult.serverName}
		baseUrl={selectResult.baseUrl}
		slug={selectResult.slug}
		hotReloaded={selectResult.hotReloaded}
		monitoredCount={lastSavedMonitoredCount}
		totalLibraries={lastSavedTotalLibraries}
		excludedFromServer={selectResult.excludedLibraryCount}
		showHistoryImportHandoff={!reconnectServer && supportsHistoryExport}
		{hadExistingServersOnOpen}
		{onClose}
	/>
{/if}
