<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Info from '@lucide/svelte/icons/info';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import UserRound from '@lucide/svelte/icons/user-round';
	import { api, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		ConnectMediaServerResponse,
		DiscoveredServerLibraryDto,
		MediaServerProviderDescriptorDto
	} from '$api/types';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tooltip from '$components/ui/Tooltip.svelte';
	import {
		AUTH_METHOD_LABELS,
		getProviderAuthTip,
		getProviderDisplayName,
		getProviderPlaceholders,
		getProviderTokenFieldCopy
	} from '$lib/providers/registry';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import LibraryProbeStep from './LibraryProbeStep.svelte';
	import ServerConnectedCard from './ServerConnectedCard.svelte';
	import ServerInboundWebhookSection from '$components/miru/integrations/ServerInboundWebhookSection.svelte';
	import {
		EMPTY_LIBRARY_SUMMARY,
		formatAddServerApiError,
		type LibraryStepSummary,
		type ManualStep,
		type ServerProviderType
	} from './types';

	type Props = {
		open: boolean;
		provider: ServerProviderType;
		providerDescriptor: MediaServerProviderDescriptorDto;
		effectiveProviders: ReadonlyArray<MediaServerProviderDescriptorDto>;
		reconnectServer: AdminServerStatusDto | null;
		existingSlugs: ReadonlySet<string>;
		initialBaseUrl?: string;
		initialExternalUrl?: string;
		hadExistingServersOnOpen: boolean;
		onConnected: (notice: string) => void | Promise<void>;
		onClose: () => void;
		onBannerTransitionStart: () => void;
		onBannerTransitionEnd: () => void;
		step?: ManualStep;
		authMethod?: 'TOKEN' | 'USERNAME_PASSWORD';
		error?: string | null;
		busy?: boolean;
		canSubmitForm?: boolean;
		librarySummary?: LibraryStepSummary;
		doneServerRef?: string | null;
	};

	let {
		open,
		provider,
		providerDescriptor,
		effectiveProviders,
		reconnectServer,
		existingSlugs,
		initialBaseUrl = '',
		initialExternalUrl = '',
		hadExistingServersOnOpen,
		onConnected,
		onClose,
		onBannerTransitionStart,
		onBannerTransitionEnd,
		step = $bindable<ManualStep>('form'),
		authMethod = $bindable<'TOKEN' | 'USERNAME_PASSWORD'>('TOKEN'),
		error = $bindable<string | null>(null),
		busy = $bindable(false),
		canSubmitForm = $bindable(false),
		librarySummary = $bindable<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY }),
		doneServerRef = $bindable<string | null>(null)
	}: Props = $props();

	let urlInput = $state(untrack(() => initialBaseUrl || reconnectServer?.baseUrl || ''));
	let tokenInput = $state('');
	let usernameInput = $state(untrack(() => reconnectServer?.authUsername ?? ''));
	let passwordInput = $state('');
	let showToken = $state(false);
	let nameInput = $state('');
	let slugInput = $state('');
	let externalUrlInput = $state(
		untrack(() => initialExternalUrl || reconnectServer?.externalUrl || '')
	);
	let attemptedSubmit = $state(false);
	let result = $state<ConnectMediaServerResponse | null>(null);

	let probedLibraries = $state.raw<DiscoveredServerLibraryDto[]>([]);
	let probedLibrariesUnavailable = $state(false);
	let probedServerName = $state('');
	let probedServerBaseUrl = $state('');
	let excludedLibraryKeys = $state<Set<string>>(new Set());
	let libraryRescanning = $state(false);
	let lastSavedMonitoredCount = $state<number | null>(null);
	let lastSavedTotalLibraries = $state<number | null>(null);

	const providerDisplayName = $derived(getProviderDisplayName(provider, effectiveProviders));
	const supportsLibraries = $derived(providerDescriptor.capabilities.supportsLibraries);
	const supportsHistoryExport = $derived(
		providerDescriptor.capabilities.historyExportMode !== 'NONE'
	);

	const authOptions = $derived<ReadonlyArray<SegmentOption<'TOKEN' | 'USERNAME_PASSWORD'>>>(
		providerDescriptor.authMethods.map((method) => ({
			value: method,
			label: AUTH_METHOD_LABELS[method],
			icon: method === 'USERNAME_PASSWORD' ? UserRound : KeyRound
		}))
	);

	const authTip = $derived(
		getProviderAuthTip(provider, authMethod, providerDescriptor.authMethods.length)
	);
	const placeholders = $derived(getProviderPlaceholders(provider));
	const tokenFieldCopy = $derived(getProviderTokenFieldCopy(provider, effectiveProviders));
	const slugError = $derived(validateServerSlug(slugInput, { existingSlugs }));

	const credentialsMissing = $derived(
		authMethod === 'USERNAME_PASSWORD'
			? !usernameInput.trim() || passwordInput.length === 0
			: !tokenInput.trim()
	);

	const monitoredLibraryCount = $derived(
		probedLibraries.filter((lib) => !excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const excludedLibraryCount = $derived(
		probedLibraries.filter((lib) => excludedLibraryKeys.has(lib.sectionKey)).length
	);

	$effect(() => {
		busy = step === 'probing' || step === 'submitting' || libraryRescanning;
		canSubmitForm = Boolean(urlInput.trim()) && !credentialsMissing && !slugError;
		librarySummary = {
			total: probedLibraries.length,
			monitored: monitoredLibraryCount,
			excluded: excludedLibraryCount,
			unavailable: probedLibrariesUnavailable,
			rescanning: libraryRescanning
		};
		doneServerRef = result?.slug ?? result?.serverId ?? null;
	});

	$effect(() => {
		if (!open) {
			tokenInput = '';
			passwordInput = '';
		}
	});

	onDestroy(() => {
		tokenInput = '';
		passwordInput = '';
	});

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

	function buildCredentialPayload():
		| { authMethod: 'USERNAME_PASSWORD'; username: string; password: string }
		| { token: string } {
		if (authMethod === 'USERNAME_PASSWORD') {
			return {
				authMethod: 'USERNAME_PASSWORD',
				username: usernameInput.trim(),
				password: passwordInput
			};
		}
		return { token: tokenInput.trim() };
	}

	function selectedExclusionPayload(includeExclusions: boolean): { excludedSectionKeys?: string[] } {
		if (!includeExclusions) return {};
		if (probedLibrariesUnavailable && probedLibraries.length === 0) return {};
		return { excludedSectionKeys: [...excludedLibraryKeys] };
	}

	async function probeSubmit(e?: SubmitEvent, isRetry = false) {
		e?.preventDefault();
		attemptedSubmit = true;
		const baseUrl = urlInput.trim();
		const externalUrl = externalUrlInput.trim();
		const slug = normalizeServerSlug(slugInput);
		const name = nameInput.trim();

		if (!baseUrl) {
			error = `Enter your ${providerDisplayName} server URL.`;
			return;
		}
		if (authMethod === 'USERNAME_PASSWORD') {
			if (!usernameInput.trim()) {
				error = `Enter your ${providerDisplayName} username.`;
				return;
			}
			if (passwordInput.length === 0) {
				error = `Enter your ${providerDisplayName} password.`;
				return;
			}
		} else if (!tokenInput.trim()) {
			error =
				provider === 'plex'
					? 'Enter your X-Plex-Token.'
					: `Enter your ${providerDisplayName} API key.`;
			return;
		}
		if (slugError) {
			error = slugError;
			return;
		}
		attemptedSubmit = false;

		if (isRetry) {
			libraryRescanning = true;
		} else {
			step = 'probing';
		}
		error = null;
		try {
			const probed = unwrap(
				await api.POST('/api/v1/admin/servers/probe', {
					body: {
						serverType: provider,
						baseUrl,
						...buildCredentialPayload(),
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {}),
						...(name ? { name } : {})
					}
				})
			);
			if (!probed.supportsLibraries) {
				resetLibraryState();
				await confirmConnect(false);
				return;
			}
			probedLibraries = probed.libraries;
			probedLibrariesUnavailable = probed.librariesFetchUnavailable;
			probedServerName = probed.serverName;
			probedServerBaseUrl = probed.baseUrl;
			excludedLibraryKeys = new Set(probed.existingExcludedSectionKeys);
			step = 'libraries';
		} catch (err) {
			error = formatAddServerApiError(err, 'Failed to verify media server connection');
			if (!isRetry) {
				step = 'form';
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function confirmConnect(includeExclusions = true) {
		const baseUrl = urlInput.trim();
		const externalUrl = externalUrlInput.trim();
		const slug = normalizeServerSlug(slugInput);
		const name = nameInput.trim();

		const totalLibraries =
			includeExclusions && !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;

		step = 'submitting';
		error = null;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/servers/connect', {
					body: {
						serverType: provider,
						baseUrl,
						...buildCredentialPayload(),
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {}),
						...(name ? { name } : {}),
						...selectedExclusionPayload(includeExclusions)
					}
				})
			);
			result = res;
			tokenInput = '';
			passwordInput = '';
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			await onConnected(
				`Connected ${getProviderDisplayName(res.serverType, effectiveProviders)} server '${res.serverName}' (${res.slug}).`
			);
			step = 'done';
		} catch (err) {
			error = formatAddServerApiError(err, 'Failed to connect media server');
			step = includeExclusions ? 'libraries' : 'form';
		}
	}

	export function handleSubmit(e: SubmitEvent) {
		if (step === 'form') {
			if (reconnectServer?.configured) {
				e.preventDefault();
				void submitReconnectDirect();
			} else {
				void probeSubmit(e, false);
			}
		} else if (step === 'libraries') {
			e.preventDefault();
			void confirmConnect(true);
		}
	}

	export function probeLibraries() {
		if (step === 'form') {
			void probeSubmit(undefined, false);
		}
	}

	async function submitReconnectDirect() {
		attemptedSubmit = true;
		const baseUrl = urlInput.trim();
		if (!baseUrl) {
			error = `Enter your ${providerDisplayName} server URL.`;
			return;
		}
		if (authMethod === 'USERNAME_PASSWORD') {
			if (!usernameInput.trim()) {
				error = `Enter your ${providerDisplayName} username.`;
				return;
			}
			if (passwordInput.length === 0) {
				error = `Enter your ${providerDisplayName} password.`;
				return;
			}
		} else if (!tokenInput.trim()) {
			error =
				provider === 'plex'
					? 'Enter your X-Plex-Token.'
					: `Enter your ${providerDisplayName} API key.`;
			return;
		}
		if (slugError) {
			error = slugError;
			return;
		}
		attemptedSubmit = false;
		await confirmConnect(false);
	}

	export function goBackToForm() {
		error = null;
		step = 'form';
	}
</script>

{#if step === 'probing'}
	<LibraryProbeStep
		mode="scanning"
		heading={supportsLibraries
			? `Verifying ${providerDisplayName} credentials & scanning libraries…`
			: `Verifying ${providerDisplayName} credentials…`}
		subtitle={supportsLibraries
			? 'Checking server health and discovering available library sections.'
			: 'Checking server reachability and authenticating credentials.'}
	/>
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
		onRetryScan={() => void probeSubmit(undefined, true)}
		onChangeExcludedKeys={(next) => {
			excludedLibraryKeys = next;
		}}
		{onBannerTransitionStart}
		{onBannerTransitionEnd}
	/>
{:else if step === 'submitting'}
	<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
		<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
		<div class="space-y-1">
			<p class="font-heading text-sm font-semibold text-fg-primary">
				Saving {providerDisplayName} server connection…
			</p>
			<p class="text-xs text-fg-muted">
				{supportsLibraries
					? 'Encrypting credentials, saving library exclusions, and activating live monitoring.'
					: 'Encrypting credentials and activating live monitoring.'}
			</p>
		</div>
	</div>
{:else if step === 'done' && result}
	{@const activeRequestsSupport =
		providerDescriptor.capabilities.supportsMediaRequests &&
		capabilitiesStore.mediaRequestsEnabled}
	{@const activeIssuesSupport =
		providerDescriptor.capabilities.supportsReportedIssues &&
		capabilitiesStore.reportedIssuesEnabled}
	{@const isSiloServer = result.serverType.toLowerCase() === 'silo'}
	{@const hasActiveServerIntegrations = isSiloServer || activeRequestsSupport || activeIssuesSupport}
	<div class="flex flex-col gap-4">
		<ServerConnectedCard
			serverName={result.serverName}
			baseUrl={result.baseUrl}
			slug={result.slug}
			hotReloaded={result.hotReloaded}
			fallbackSavedCopy="Credentials saved encrypted at rest."
			monitoredCount={lastSavedMonitoredCount}
			totalLibraries={lastSavedTotalLibraries}
			excludedFromServer={result.excludedLibraryCount}
			showHistoryImportHandoff={!reconnectServer && supportsHistoryExport}
			showIntegrationsHandoff={!reconnectServer && hasActiveServerIntegrations}
			showIntegrationsRequests={activeRequestsSupport}
			showIntegrationsIssues={activeIssuesSupport}
			{hadExistingServersOnOpen}
			{onClose}
		/>
		{#if !reconnectServer && result.serverType.toLowerCase() === 'silo' && result.serverId && hasActiveServerIntegrations}
			<div class="rounded-xl border border-border bg-surface px-4 py-3.5">
				<ServerInboundWebhookSection
					source={{
						sourceType: 'silo',
						sourceInstanceId: result.serverId,
						displayName: result.serverName,
						externalUrl: externalUrlInput.trim() || null
					}}
					embeddedInConnectFlow
				/>
			</div>
		{/if}
	</div>
{:else}
	<div class="flex flex-col gap-4">
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">
				{providerDisplayName} Server URL
			</span>
			<input
				id="manual-server-url-input"
				type="url"
				name="server-base-url"
				autocomplete="url"
				spellcheck="false"
				data-1p-ignore
				data-lpignore="true"
				data-bwignore="true"
				required
				placeholder={placeholders.url}
				bind:value={urlInput}
				aria-invalid={attemptedSubmit && !urlInput.trim() ? 'true' : undefined}
				class={cn(
					'rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2 sm:text-sm',
					attemptedSubmit && !urlInput.trim()
						? 'border-danger focus:border-danger focus:ring-danger/40'
						: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
				)}
			/>
			<span class="text-xs text-fg-muted text-pretty">
				Direct HTTP/HTTPS address Miru uses to reach the server.
			</span>
		</label>

		{#if providerDescriptor.authMethods.length > 1}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Method</span>
				<SegmentedControl
					options={authOptions}
					value={authMethod}
					onchange={(next) => {
						authMethod = next;
						showToken = false;
						error = null;
						attemptedSubmit = false;
					}}
					label="Authentication method"
					fullWidth
					size="md"
					surface="canvas"
					mobileTouchTarget
				/>
				{#if authTip}
					<div
						data-testid="auth-method-tip"
						class={cn(
							'flex items-start gap-2 rounded-lg border px-3 py-2 text-xs leading-relaxed text-fg-secondary transition-colors duration-150',
							authTip.recommended
								? 'border-accent/30 bg-accent-soft/35'
								: 'border-border/70 bg-elevated/60'
						)}
					>
						<Info
							aria-hidden="true"
							class={cn(
								'mt-0.5 h-3.5 w-3.5 shrink-0',
								authTip.recommended ? 'text-accent-hi' : 'text-fg-muted'
							)}
						/>
						<p class="min-w-0 text-pretty">
							{#if authTip.recommended}
								<span class="font-semibold text-fg-primary">Recommended.</span>{' '}
							{/if}
							{authTip.text}
						</p>
					</div>
				{/if}
			</div>
		{/if}

		{#if authMethod === 'USERNAME_PASSWORD'}
			<div class="flex flex-col gap-1">
				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">Username</span>
						<input
							id="manual-server-username-input"
							type="text"
							name="server-username"
							required
							autocomplete="username"
							placeholder="Enter username"
							bind:value={usernameInput}
							aria-invalid={attemptedSubmit && !usernameInput.trim() ? 'true' : undefined}
							class={cn(
								'rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2 sm:text-sm',
								attemptedSubmit && !usernameInput.trim()
									? 'border-danger focus:border-danger focus:ring-danger/40'
									: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
							)}
						/>
					</label>

					<div class="flex flex-col gap-1">
						<label
							for="manual-server-password-input"
							class="font-heading text-xs font-semibold text-fg-primary"
						>
							Password
						</label>
						<div class="relative">
							<input
								id="manual-server-password-input"
								type={showToken ? 'text' : 'password'}
								name="server-password"
								required
								autocomplete="current-password"
								placeholder="Enter password"
								bind:value={passwordInput}
								aria-invalid={attemptedSubmit && passwordInput.length === 0 ? 'true' : undefined}
								class={cn(
									'w-full rounded-lg border bg-canvas py-2 pr-11 pl-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2 sm:text-sm',
									attemptedSubmit && passwordInput.length === 0
										? 'border-danger focus:border-danger focus:ring-danger/40'
										: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
								)}
							/>
							<button
								type="button"
								aria-label={showToken ? 'Hide password' : 'Show password'}
								aria-pressed={showToken}
								onclick={() => (showToken = !showToken)}
								class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
									<span class="miru-icon-swap-layer" data-active={showToken ? 'true' : 'false'}>
										<EyeOff class="h-4 w-4" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!showToken ? 'true' : 'false'}>
										<Eye class="h-4 w-4" />
									</span>
								</span>
							</button>
						</div>
					</div>
				</div>
				<span class="text-xs text-fg-muted text-pretty">
					Encrypted with AES-256-GCM at rest and never logged.
				</span>
			</div>
		{:else}
			<div class="flex flex-col gap-1">
				<div class="flex items-center gap-1.5">
					<label
						for="manual-server-token-input"
						class="font-heading text-xs font-semibold text-fg-primary"
					>
						{tokenFieldCopy.label}
					</label>
					{#if provider === 'silo'}
						<Tooltip
							side="top"
							align="start"
							alignOffset={-12}
							testId="silo-api-key-tooltip"
							class="max-w-[min(20rem,calc(100vw-1.5rem))]"
						>
							{#snippet trigger({ props })}
								<button
									type="button"
									{...props}
									aria-label="Why an unscoped Silo admin key is needed"
									class="relative inline-flex h-5 w-5 cursor-pointer items-center justify-center rounded-full text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring before:absolute before:-inset-2 before:content-['']"
								>
									<Info class="h-3.5 w-3.5" aria-hidden="true" />
								</button>
							{/snippet}
							<p class="text-pretty">
								An <strong class="font-medium text-fg-primary">unscoped admin key</strong> is needed
								for full monitoring, request triage, the full issue queue, one-click webhook
								auto-configuration, and Miru Companion plugin pairing. Miru automatically generates a scoped
								<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-primary">admin:monitor:read</code>
								key for realtime WebSocket updates.
							</p>
						</Tooltip>
					{/if}
				</div>
				<div class="relative">
					<input
						id="manual-server-token-input"
						type={showToken ? 'text' : 'password'}
						name="server-api-token"
						required
						autocomplete="off"
						spellcheck="false"
						data-1p-ignore
						data-lpignore="true"
						data-bwignore="true"
						placeholder={tokenFieldCopy.placeholder}
						bind:value={tokenInput}
						aria-invalid={attemptedSubmit && !tokenInput.trim() ? 'true' : undefined}
						aria-describedby="manual-server-token-hint"
						class={cn(
							'w-full rounded-lg border bg-canvas py-2 pr-11 pl-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2 sm:text-sm',
							attemptedSubmit && !tokenInput.trim()
								? 'border-danger focus:border-danger focus:ring-danger/40'
								: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
						)}
					/>
					<button
						type="button"
						aria-label={showToken ? 'Hide credential' : 'Show credential'}
						aria-pressed={showToken}
						onclick={() => (showToken = !showToken)}
						class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
							<span class="miru-icon-swap-layer" data-active={showToken ? 'true' : 'false'}>
								<EyeOff class="h-4 w-4" />
							</span>
							<span class="miru-icon-swap-layer" data-active={!showToken ? 'true' : 'false'}>
								<Eye class="h-4 w-4" />
							</span>
						</span>
					</button>
				</div>
				<span id="manual-server-token-hint" class="text-xs text-fg-muted text-pretty">
					{#if provider === 'silo'}
						Create an <strong class="font-medium text-fg-secondary">unscoped admin key</strong> in
						Silo under Admin → Sign-in &amp; Security → API Keys. Encrypted with AES-256-GCM at rest
						and never logged.
					{:else}
						Encrypted with AES-256-GCM at rest and never logged.
					{/if}
				</span>
				{#if provider === 'silo'}
					<details class="group mt-0.5 text-xs leading-relaxed text-fg-secondary">
						<summary
							class="inline-flex cursor-pointer list-none items-center gap-1 rounded-xs py-0.5 font-heading font-medium text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring [&::-webkit-details-marker]:hidden"
						>
							<ChevronRight
								class="h-3.5 w-3.5 shrink-0 transition-transform group-open:rotate-90 motion-reduce:transition-none"
								aria-hidden="true"
							/>
							<span>Using a scoped key instead?</span>
						</summary>
						<p class="mt-1.5 rounded-lg bg-elevated/60 px-3 py-2.5 text-pretty">
							A <strong class="font-medium text-fg-primary">Selected scopes</strong> key with
							<code class="rounded bg-surface px-1 py-0.5 font-mono text-fg-primary">admin:monitor:read</code>
							(plus
							<code class="rounded bg-surface px-1 py-0.5 font-mono text-fg-primary">admin:sessions:control</code>
							to terminate streams) works for read-only monitoring and issue counts, without
							request triage, full issue lists, one-click webhook setup, or Miru Companion pairing.
						</p>
					</details>
				{/if}
			</div>
		{/if}

		<div class="flex flex-col gap-4 border-t border-border pt-4">
			<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
			{#if !reconnectServer}
				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
						</span>
						<input
							id="manual-server-slug-input"
							type="text"
							name="server-slug"
							autocomplete="off"
							spellcheck="false"
							placeholder={placeholders.slug}
							bind:value={slugInput}
							aria-invalid={slugError ? 'true' : undefined}
							aria-describedby="manual-server-slug-hint"
							class={cn(
								'rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2 sm:text-sm',
								slugError
									? 'border-danger focus:border-danger focus:ring-danger/40'
									: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
							)}
						/>
						{#if slugError}
							<span id="manual-server-slug-hint" role="alert" class="text-xs text-danger">{slugError}</span>
						{:else}
							<span id="manual-server-slug-hint" class="text-xs text-fg-muted">Auto-generated if left blank.</span>
						{/if}
					</label>

					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Display Name <span class="font-normal text-fg-muted">(optional)</span>
						</span>
						<input
							id="manual-server-name-input"
							type="text"
							name="server-display-name"
							autocomplete="off"
							placeholder="Defaults to server name"
							bind:value={nameInput}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-base text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:text-sm"
						/>
						<span class="text-xs text-fg-muted">Overrides upstream server name.</span>
					</label>
				</div>
			{/if}

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					id="manual-server-external-url-input"
					type="url"
					name="server-external-url"
					autocomplete="url"
					spellcheck="false"
					data-1p-ignore
					data-lpignore="true"
					data-bwignore="true"
					placeholder={placeholders.externalUrl}
					bind:value={externalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:text-sm"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					{#if providerDescriptor.capabilities.supportsDeepLinks}
						Browser-reachable URL used for &ldquo;Open in {providerDisplayName}&rdquo; links and webhooks.
					{:else}
						Optional browser-reachable URL used for server links and outbound webhooks.
					{/if}
				</span>
			</label>
		</div>
	</div>
{/if}
