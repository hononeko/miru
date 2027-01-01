<script lang="ts" module>
	export type {
		AddServerMode,
		ServerOnboardingMethod,
		ServerProviderCategory,
		ServerProviderType
	} from './add-server/types';
</script>

<script lang="ts">
	import { untrack } from 'svelte';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import Check from '@lucide/svelte/icons/check';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Link2 from '@lucide/svelte/icons/link-2';
	import QrCode from '@lucide/svelte/icons/qr-code';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import type { AdminServerStatusDto, MediaServerProviderDescriptorDto } from '$api/types';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		DEFAULT_AVAILABLE_PROVIDERS,
		PROVIDER_CATEGORY_ORDER,
		getProviderDescription,
		getProviderDisplayName,
		getProviderManualDescription,
		getProviderOnboardingMethods,
		isKnownProviderType,
		normalizeProviderType,
		resolveAvailableProviders
	} from '$lib/providers/registry';
	import { cn } from '$lib/utils';
	import JellyfinQuickConnectFlow from './add-server/JellyfinQuickConnectFlow.svelte';
	import ManualServerConnectFlow from './add-server/ManualServerConnectFlow.svelte';
	import PlexOAuthFlow from './add-server/PlexOAuthFlow.svelte';
	import {
		EMPTY_LIBRARY_SUMMARY,
		JELLYFIN_WIZARD_STEPS,
		MANUAL_WIZARD_STEPS,
		MANUAL_WIZARD_STEPS_DIRECT,
		PLEX_WIZARD_STEPS,
		type ActiveFlow,
		type AddServerMode,
		type JellyfinWizardStep,
		type LibraryStepSummary,
		type ManualStep,
		type PlexWizardStep,
		type ServerOnboardingMethod,
		type ServerProviderType,
		type WizardStepDescriptor
	} from './add-server/types';

	type Props = {
		open: boolean;
		mode: AddServerMode;
		existingServers: ReadonlyArray<AdminServerStatusDto>;
		availableProviders?: ReadonlyArray<MediaServerProviderDescriptorDto>;
		maxServers: number;
		activeCount: number;
		onOpenChange: (open: boolean) => void;
		onConnected: (notice: string) => void | Promise<void>;
		onOpenHistoryImport?: (serverRef: string) => void;
		onOpenIntegrations?: () => void;
	};

	let {
		open = $bindable(false),
		mode,
		existingServers,
		availableProviders = DEFAULT_AVAILABLE_PROVIDERS,
		maxServers,
		activeCount,
		onOpenChange,
		onConnected,
		onOpenHistoryImport,
		onOpenIntegrations
	}: Props = $props();

	let activeFlow = $state<ActiveFlow>('choose');
	let flowSessionId = $state(0);
	let selectedProvider = $state<ServerProviderType>('plex');
	let selectedMethod = $state<ServerOnboardingMethod>('oauth');
	let manualInitialBaseUrl = $state('');
	let manualInitialExternalUrl = $state('');

	// Flow coordination state bound from the active flow component
	let plexStep = $state<PlexWizardStep>('starting');
	let plexError = $state<string | null>(null);
	let plexBusy = $state(false);
	let plexDiscoveredCount = $state(0);
	let plexAvailableCount = $state(0);
	let plexSelectedServerName = $state<string | null>(null);
	let plexCanContinueSelect = $state(false);
	let plexLibrarySummary = $state<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY });
	let plexDoneServerRef = $state<string | null>(null);

	let jellyfinStep = $state<JellyfinWizardStep>('url');
	let jellyfinError = $state<string | null>(null);
	let jellyfinBusy = $state(false);
	let jellyfinSlugInvalid = $state(false);
	let jellyfinLibrarySummary = $state<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY });
	let jellyfinDoneServerRef = $state<string | null>(null);

	let manualStep = $state<ManualStep>('form');
	let manualAuthMethod = $state<'TOKEN' | 'USERNAME_PASSWORD'>('TOKEN');
	let manualError = $state<string | null>(null);
	let manualBusy = $state(false);
	let manualCanSubmitForm = $state(false);
	let manualLibrarySummary = $state<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY });
	let manualDoneServerRef = $state<string | null>(null);

	let plexFlowRef = $state<PlexOAuthFlow | undefined>(undefined);
	let jellyfinFlowRef = $state<JellyfinQuickConnectFlow | undefined>(undefined);
	let manualFlowRef = $state<ManualServerConnectFlow | undefined>(undefined);

	let hadExistingServersOnOpen = $state(false);
	let bannerTransitionCount = $state(0);
	let detachedFromReconnect = $state(false);
	let wasOpen = false;

	function onBannerTransitionStart() {
		bannerTransitionCount += 1;
	}

	function onBannerTransitionEnd() {
		bannerTransitionCount = Math.max(0, bannerTransitionCount - 1);
	}

	const reconnectServer = $derived(
		mode.kind === 'reconnect' && !detachedFromReconnect ? mode.server : null
	);
	const isReconnecting = $derived(Boolean(reconnectServer?.configured));

	const connectedMachineIds = $derived.by(() => {
		const ids = new Set<string>();
		const targetMachineId = reconnectServer?.machineId ?? null;
		for (const srv of existingServers) {
			if (srv.configured && srv.machineId && srv.machineId !== targetMachineId) {
				ids.add(srv.machineId);
			}
		}
		return ids;
	});

	const existingSlugsExcludingReconnect = $derived.by(() => {
		const slugs = new Set<string>();
		const targetId = reconnectServer?.id ?? null;
		for (const srv of existingServers) {
			if (srv.slug && srv.id !== targetId) {
				slugs.add(srv.slug.trim().toLowerCase());
			}
		}
		return slugs;
	});

	const effectiveProviders = $derived(resolveAvailableProviders(availableProviders));

	const groupedProviders = $derived.by(() =>
		PROVIDER_CATEGORY_ORDER.map((cat) => ({
			category: cat.category,
			label: cat.label,
			providers: effectiveProviders
				.filter((p) => p.category === cat.category)
				.sort((a, b) => a.sortOrder - b.sortOrder || a.serverType.localeCompare(b.serverType))
		})).filter((group) => group.providers.length > 0)
	);

	const orderedProviderTypes = $derived<ReadonlyArray<ServerProviderType>>(
		groupedProviders.flatMap((group) => group.providers.map((p) => p.serverType))
	);

	const selectedProviderDescriptor = $derived(
		effectiveProviders.find((p) => p.serverType === selectedProvider) ?? effectiveProviders[0]
	);

	const supportsHistoryExport = $derived(
		selectedProviderDescriptor.capabilities.historyExportMode !== 'NONE'
	);

	const supportsCapabilityIntegrations = $derived(
		selectedProviderDescriptor.capabilities.supportsMediaRequests ||
			selectedProviderDescriptor.capabilities.supportsReportedIssues
	);

	const manualSupportsLibraries = $derived(
		selectedProviderDescriptor.capabilities.supportsLibraries
	);
	const manualWizardSteps = $derived(
		manualSupportsLibraries ? MANUAL_WIZARD_STEPS : MANUAL_WIZARD_STEPS_DIRECT
	);

	const plexWizardStepIndex = $derived<number>(
		plexStep === 'done'
			? 4
			: plexStep === 'scanning-libraries' || plexStep === 'libraries' || plexStep === 'saving'
				? 3
				: plexStep === 'discovering' || plexStep === 'select'
					? 2
					: 1
	);

	const jellyfinWizardStepIndex = $derived<number>(
		jellyfinStep === 'done'
			? 4
			: jellyfinStep === 'libraries' || jellyfinStep === 'saving'
				? 3
				: jellyfinStep === 'waiting' || jellyfinStep === 'expired' || jellyfinStep === 'error'
					? 2
					: 1
	);

	const manualWizardStepIndex = $derived<number>(
		manualStep === 'done'
			? manualSupportsLibraries
				? 3
				: 2
			: manualSupportsLibraries && (manualStep === 'libraries' || manualStep === 'submitting')
				? 2
				: 1
	);

	const modalBusy = $derived(
		(activeFlow === 'plex-oauth' && plexBusy) ||
			(activeFlow === 'jellyfin-qc' && jellyfinBusy) ||
			(activeFlow === 'manual' && manualBusy)
	);

	const isInLibrariesStep = $derived(
		(activeFlow === 'plex-oauth' && plexStep === 'libraries') ||
			(activeFlow === 'jellyfin-qc' && jellyfinStep === 'libraries') ||
			(activeFlow === 'manual' && manualStep === 'libraries')
	);

	const isScanningLibraries = $derived(
		(activeFlow === 'plex-oauth' && plexStep === 'scanning-libraries') ||
			(activeFlow === 'manual' && manualStep === 'probing')
	);

	function providerLabel(provider: string): string {
		return getProviderDisplayName(provider, effectiveProviders);
	}

	function providerDescription(provider: MediaServerProviderDescriptorDto): string {
		return getProviderDescription(provider.serverType, provider.displayName);
	}

	function methodsForProvider(provider: ServerProviderType): ReadonlyArray<ServerOnboardingMethod> {
		const descriptor = effectiveProviders.find((p) => p.serverType === provider);
		return getProviderOnboardingMethods(provider, descriptor);
	}

	function defaultMethodForProvider(provider: ServerProviderType): ServerOnboardingMethod {
		return methodsForProvider(provider)[0] ?? 'manual';
	}

	const availableMethods = $derived<ReadonlyArray<ServerOnboardingMethod>>(
		methodsForProvider(selectedProvider)
	);

	const modalTitle = $derived.by(() => {
		if (activeFlow === 'choose') return 'Add Media Server';
		if (activeFlow === 'plex-oauth') {
			return isReconnecting ? 'Reconnect Plex Media Server' : 'Connect Plex Media Server';
		}
		if (activeFlow === 'jellyfin-qc') {
			return isReconnecting ? 'Reconnect Jellyfin Server' : 'Connect Jellyfin Server';
		}
		if (selectedProvider === 'plex') {
			return isReconnecting ? 'Reconnect Plex with Token' : 'Connect Plex with Token';
		}
		if (selectedProvider === 'jellyfin') {
			return isReconnecting ? 'Reconnect Jellyfin with API Key' : 'Connect Jellyfin with API Key';
		}
		const label = providerLabel(selectedProvider);
		return isReconnecting ? `Reconnect ${label}` : `Connect ${label}`;
	});

	const modalDescription = $derived.by(() => {
		if (activeFlow === 'choose') {
			return `Choose a media server to connect (${activeCount} of ${maxServers} active)`;
		}
		if (isInLibrariesStep) {
			return 'Choose which libraries Miru monitors before saving. Excluded libraries skip initial syncs and live tracking.';
		}
		if (isScanningLibraries) {
			return 'Verifying server connectivity and scanning available library sections.';
		}
		if (activeFlow === 'plex-oauth') {
			return 'Sign in with Plex PIN OAuth to auto-retrieve credentials and discover servers';
		}
		if (activeFlow === 'jellyfin-qc') {
			return 'Pair your Jellyfin server with Quick Connect — requires a Jellyfin administrator account';
		}
		return getProviderManualDescription(
			selectedProvider,
			manualAuthMethod,
			selectedProviderDescriptor
		);
	});

	const activeBannerError = $derived.by(() => {
		if (activeFlow === 'plex-oauth') return plexError;
		if (activeFlow === 'jellyfin-qc') {
			return jellyfinStep !== 'expired' && jellyfinStep !== 'error' ? jellyfinError : null;
		}
		if (activeFlow === 'manual') return manualError;
		return null;
	});

	function handleModalSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (
			activeFlow === 'plex-oauth' &&
			((plexStep === 'select' && plexAvailableCount > 0) || plexStep === 'libraries')
		) {
			plexFlowRef?.handleSubmit(e);
			return;
		}
		if (activeFlow === 'jellyfin-qc' && (jellyfinStep === 'url' || jellyfinStep === 'libraries')) {
			jellyfinFlowRef?.handleSubmit(e);
			return;
		}
		if (activeFlow === 'manual' && (manualStep === 'form' || manualStep === 'libraries')) {
			manualFlowRef?.handleSubmit(e);
		}
	}

	const modalAutoFocus = $derived.by(() => {
		if (activeFlow === 'jellyfin-qc' && jellyfinStep === 'url') return '#jellyfin-server-url-input';
		if (activeFlow === 'manual' && manualStep === 'form') return '#manual-server-url-input';
		return undefined;
	});

	function resetFlowShellState(nextManualAuth: 'TOKEN' | 'USERNAME_PASSWORD' = 'TOKEN') {
		plexStep = 'starting';
		plexError = null;
		plexBusy = false;
		plexDiscoveredCount = 0;
		plexAvailableCount = 0;
		plexSelectedServerName = null;
		plexCanContinueSelect = false;
		plexLibrarySummary = { ...EMPTY_LIBRARY_SUMMARY };
		plexDoneServerRef = null;

		jellyfinStep = 'url';
		jellyfinError = null;
		jellyfinBusy = false;
		jellyfinSlugInvalid = false;
		jellyfinLibrarySummary = { ...EMPTY_LIBRARY_SUMMARY };
		jellyfinDoneServerRef = null;

		manualStep = 'form';
		manualAuthMethod = nextManualAuth;
		manualError = null;
		manualBusy = false;
		manualCanSubmitForm = false;
		manualLibrarySummary = { ...EMPTY_LIBRARY_SUMMARY };
		manualDoneServerRef = null;
		manualInitialBaseUrl = '';
		manualInitialExternalUrl = '';
	}

	function initializeForMode(nextMode: AddServerMode) {
		bannerTransitionCount = 0;
		detachedFromReconnect = false;
		hadExistingServersOnOpen = existingServers.length > 0;
		flowSessionId += 1;

		if (nextMode.kind === 'reconnect') {
			const rawType = normalizeProviderType(nextMode.server.serverType);
			const matchedProvider = effectiveProviders.find((p) => p.serverType === rawType);
			const provider: ServerProviderType = matchedProvider
				? matchedProvider.serverType
				: isKnownProviderType(rawType)
					? rawType
					: 'plex';
			selectedProvider = provider;
			if (provider === 'plex') {
				selectedMethod = 'oauth';
				resetFlowShellState('TOKEN');
				activeFlow = 'plex-oauth';
			} else if (provider === 'jellyfin') {
				selectedMethod = 'quick-connect';
				resetFlowShellState('TOKEN');
				activeFlow = 'jellyfin-qc';
			} else {
				const reconnectAuth: 'TOKEN' | 'USERNAME_PASSWORD' =
					nextMode.server.authMethod === 'USERNAME_PASSWORD'
						? 'USERNAME_PASSWORD'
						: defaultMethodForProvider(provider) === 'credentials' &&
							  nextMode.server.authMethod !== 'TOKEN'
							? 'USERNAME_PASSWORD'
							: 'TOKEN';
				selectedMethod = reconnectAuth === 'USERNAME_PASSWORD' ? 'credentials' : 'manual';
				resetFlowShellState(reconnectAuth);
				activeFlow = 'manual';
			}
			return;
		}

		const fallbackProvider = orderedProviderTypes[0] ?? 'plex';
		const initialProvider =
			nextMode.initialProvider && orderedProviderTypes.includes(nextMode.initialProvider)
				? nextMode.initialProvider
				: (nextMode.initialProvider ?? fallbackProvider);
		selectedProvider = initialProvider;
		selectedMethod = nextMode.initialMethod ?? defaultMethodForProvider(initialProvider);

		if (nextMode.initialMethod === 'oauth') {
			resetFlowShellState('TOKEN');
			activeFlow = 'plex-oauth';
		} else if (nextMode.initialMethod === 'quick-connect') {
			resetFlowShellState('TOKEN');
			activeFlow = 'jellyfin-qc';
		} else if (nextMode.initialMethod === 'manual' || nextMode.initialMethod === 'credentials') {
			resetFlowShellState(
				nextMode.initialMethod === 'credentials' ? 'USERNAME_PASSWORD' : 'TOKEN'
			);
			activeFlow = 'manual';
		} else {
			resetFlowShellState('TOKEN');
			activeFlow = 'choose';
		}
	}

	$effect.pre(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			untrack(() => initializeForMode(mode));
		} else if (!open && wasOpen) {
			wasOpen = false;
			bannerTransitionCount = 0;
		}
	});

	function selectProvider(provider: ServerProviderType) {
		selectedProvider = provider;
		selectedMethod = defaultMethodForProvider(provider);
	}

	function moveRadioSelection<T>(
		event: KeyboardEvent,
		options: ReadonlyArray<T>,
		current: T,
		onSelect: (next: T) => void
	) {
		if (options.length <= 1) return;
		const idx = options.indexOf(current);
		let nextIdx: number | null = null;
		if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
			nextIdx = (idx + 1) % options.length;
		} else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
			nextIdx = (idx - 1 + options.length) % options.length;
		} else if (event.key === 'Home') {
			nextIdx = 0;
		} else if (event.key === 'End') {
			nextIdx = options.length - 1;
		}
		if (nextIdx === null || nextIdx === idx) return;
		event.preventDefault();
		onSelect(options[nextIdx]);
		const group = (event.currentTarget as HTMLElement | null)?.closest('[role="radiogroup"]');
		const radios = group?.querySelectorAll<HTMLButtonElement>('[role="radio"]:not(:disabled)');
		radios?.[nextIdx]?.focus();
	}

	function proceedFromChoice() {
		flowSessionId += 1;
		if (selectedMethod === 'manual' || selectedMethod === 'credentials') {
			resetFlowShellState(selectedMethod === 'credentials' ? 'USERNAME_PASSWORD' : 'TOKEN');
			activeFlow = 'manual';
			return;
		}
		if (selectedMethod === 'oauth' && selectedProvider === 'plex') {
			resetFlowShellState('TOKEN');
			activeFlow = 'plex-oauth';
		} else if (selectedMethod === 'quick-connect' && selectedProvider === 'jellyfin') {
			resetFlowShellState('TOKEN');
			activeFlow = 'jellyfin-qc';
		} else {
			resetFlowShellState('TOKEN');
			activeFlow = 'manual';
		}
	}

	function returnToChoice() {
		detachedFromReconnect = true;
		flowSessionId += 1;
		resetFlowShellState('TOKEN');
		activeFlow = 'choose';
	}

	function switchToManualConnect() {
		const carried =
			activeFlow === 'jellyfin-qc' ? jellyfinFlowRef?.getCarriedUrls() : undefined;
		flowSessionId += 1;
		resetFlowShellState('TOKEN');
		manualInitialBaseUrl = carried?.baseUrl ?? '';
		manualInitialExternalUrl = carried?.externalUrl ?? '';
		selectedMethod = 'manual';
		activeFlow = 'manual';
	}

	function handleClose(nextOpen: boolean) {
		if (!nextOpen && modalBusy) return;
		open = nextOpen;
		onOpenChange(nextOpen);
	}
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

{#snippet wizardStepBar(
	steps: ReadonlyArray<WizardStepDescriptor>,
	currentStep: number,
	label: string
)}
	<ol aria-label={label} class="flex items-center gap-1.5 sm:gap-2">
		{#each steps as item, idx (item.step)}
			{@const active = currentStep === item.step}
			{@const completed = currentStep > item.step}
			<li
				aria-current={active ? 'step' : undefined}
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 py-1 font-heading text-xs font-semibold',
					active
						? 'bg-elevated text-fg-primary ring-1 ring-border-strong'
						: completed
							? 'text-fg-primary'
							: 'text-fg-muted'
				)}
			>
				<span
					class={cn(
						'inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full font-mono text-xs tabular-nums transition-colors duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						active
							? 'bg-primary text-primary-fg'
							: completed
								? 'bg-success-soft text-success'
								: 'bg-elevated text-fg-muted'
					)}
				>
					{#if completed}
						<Check class="h-3 w-3" />
					{:else}
						{item.step}
					{/if}
				</span>
				<span class="sm:hidden">{item.shortLabel}</span>
				<span class="hidden sm:inline">{item.label}</span>
			</li>
			{#if idx < steps.length - 1}
				<li
					aria-hidden="true"
					class="relative h-0.5 flex-1 overflow-hidden rounded-full bg-border"
				>
					<span
						data-step-connector={item.step}
						data-completed={completed ? 'true' : 'false'}
						class={cn(
							'block h-full w-full origin-left rounded-full bg-success/75 transition-transform duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							completed ? 'scale-x-100' : 'scale-x-0'
						)}
					></span>
				</li>
			{/if}
		{/each}
	</ol>
{/snippet}

{#snippet doneFooterActions(serverRef: string | null | undefined)}
	{@const resolvedRef = serverRef?.trim() || ''}
	<span class="text-xs text-fg-muted">Live telemetry ready</span>
	<div class="ml-auto flex flex-wrap items-center gap-2">
		{#if !reconnectServer && supportsCapabilityIntegrations && onOpenIntegrations}
			<Button
				type="button"
				variant="outline"
				size="sm"
				onclick={() => {
					handleClose(false);
					onOpenIntegrations();
				}}
			>
				Configure Integrations
			</Button>
		{/if}
		{#if !reconnectServer && supportsHistoryExport && resolvedRef}
			<a
				href={`/admin?section=import&source=server&server=${encodeURIComponent(resolvedRef)}`}
				onclick={(e) => {
					if (
						onOpenHistoryImport &&
						!e.metaKey &&
						!e.ctrlKey &&
						!e.shiftKey &&
						!e.altKey &&
						e.button === 0
					) {
						e.preventDefault();
						handleClose(false);
						onOpenHistoryImport(resolvedRef);
					} else {
						handleClose(false);
					}
				}}
				class={buttonVariants({ variant: 'outline', size: 'sm' })}
			>
				Import Watch History
			</a>
		{/if}
		<Button type="button" variant="primary" size="sm" onclick={() => handleClose(false)}>
			Done
		</Button>
	</div>
{/snippet}

{#snippet wizardHeader()}
	{#if activeFlow === 'plex-oauth'}
		{@render wizardStepBar(PLEX_WIZARD_STEPS, plexWizardStepIndex, 'Plex connection steps')}
	{:else if activeFlow === 'jellyfin-qc'}
		{@render wizardStepBar(
			JELLYFIN_WIZARD_STEPS,
			jellyfinWizardStepIndex,
			'Jellyfin connection steps'
		)}
	{:else if activeFlow === 'manual'}
		{@render wizardStepBar(
			manualWizardSteps,
			manualWizardStepIndex,
			`${providerLabel(selectedProvider)} connection steps`
		)}
	{/if}
{/snippet}

<Modal
	bind:open
	onOpenChange={handleClose}
	size="lg"
	busy={modalBusy}
	smoothHeight={bannerTransitionCount === 0}
	onsubmit={handleModalSubmit}
	autoFocusSelector={modalAutoFocus}
	title={modalTitle}
	description={modalDescription}
	headerExtra={activeFlow !== 'choose' ? wizardHeader : undefined}
>
	{#snippet banner()}
		{#if activeBannerError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{activeBannerError}
			</div>
		{/if}
	{/snippet}

	{#if activeFlow === 'choose'}
		<div class="flex flex-col gap-5">
			<div class="flex flex-col gap-2.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Media server</span>
				<div role="radiogroup" aria-label="Media server type" class="flex flex-col gap-4">
					{#each groupedProviders as group (group.category)}
						<div class="flex flex-col gap-2" data-provider-category={group.category}>
							{#if groupedProviders.length > 1}
								<span class="font-heading text-xs font-semibold tracking-wide text-fg-muted uppercase">
									{group.label}
								</span>
							{/if}
							<div
								class={cn(
									'grid grid-cols-1 gap-2.5',
									group.providers.length === 2 ? 'sm:grid-cols-2' : 'sm:grid-cols-3'
								)}
							>
								{#each group.providers as provider (provider.serverType)}
									{@const checked = selectedProvider === provider.serverType}
									<button
										type="button"
										role="radio"
										aria-checked={checked}
										tabindex={checked ? 0 : -1}
										onclick={() => selectProvider(provider.serverType)}
										ondblclick={() => {
											selectProvider(provider.serverType);
											if (methodsForProvider(provider.serverType).length === 1) {
												proceedFromChoice();
											}
										}}
										onkeydown={(e) =>
											moveRadioSelection(
												e,
												orderedProviderTypes,
												selectedProvider,
												selectProvider
											)}
										class={cn(
											'flex cursor-pointer flex-col gap-2 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform,translate,scale] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
											checked
												? 'border-accent bg-accent-soft/75 ring-1 ring-accent'
												: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
										)}
									>
										<span class="flex w-full items-center justify-between gap-2">
											<span class="flex min-w-0 items-center gap-2">
												<ServerProviderGlyph
													serverType={provider.serverType}
													class={cn(
														'h-4 w-4 shrink-0',
														checked ? 'text-accent-hi' : 'text-fg-secondary'
													)}
												/>
												<span class="font-heading text-sm font-semibold text-fg-primary">
													{provider.displayName}
												</span>
											</span>
											{@render radioIndicator(checked)}
										</span>
										<span class="block text-xs leading-relaxed text-fg-secondary text-pretty">
											{providerDescription(provider)}
										</span>
									</button>
								{/each}
							</div>
						</div>
					{/each}
				</div>
			</div>

			{#if availableMethods.length > 1}
				<div class="flex flex-col gap-2.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">Connection method</span>
					<div role="radiogroup" aria-label="Connection method" class="flex flex-col gap-2">
						{#each availableMethods as method, idx (method)}
							{@const checked = selectedMethod === method}
							{@const recommended = idx === 0}
							<button
								type="button"
								role="radio"
								aria-checked={checked}
								tabindex={checked ? 0 : -1}
								onclick={() => (selectedMethod = method)}
								onkeydown={(e) =>
									moveRadioSelection(
										e,
										availableMethods,
										selectedMethod,
										(next) => (selectedMethod = next)
									)}
								class={cn(
									'flex cursor-pointer items-start justify-between gap-3 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform,translate,scale] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
									checked
										? 'border-accent bg-accent-soft/75 ring-1 ring-accent'
										: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
								)}
							>
								<span class="flex min-w-0 items-start gap-2.5">
									{#if method === 'oauth'}
										<Link2
											class={cn(
												'mt-0.5 h-4 w-4 shrink-0',
												checked ? 'text-accent-hi' : 'text-fg-secondary'
											)}
										/>
									{:else if method === 'quick-connect'}
										<QrCode
											class={cn(
												'mt-0.5 h-4 w-4 shrink-0',
												checked ? 'text-accent-hi' : 'text-fg-secondary'
											)}
										/>
									{:else}
										<KeyRound
											class={cn(
												'mt-0.5 h-4 w-4 shrink-0',
												checked ? 'text-accent-hi' : 'text-fg-secondary'
											)}
										/>
									{/if}
									<span class="min-w-0">
										<span class="flex flex-wrap items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
											{#if method === 'oauth'}
												Plex OAuth
											{:else if method === 'quick-connect'}
												Quick Connect
											{:else if selectedProvider === 'plex'}
												Manual Token Connect
											{:else}
												Manual API Key Connect
											{/if}
											{#if recommended}
												<Tag tone="accent">Recommended</Tag>
											{/if}
										</span>
										<span class="mt-1 block text-xs leading-relaxed text-fg-secondary text-pretty">
											{#if method === 'oauth'}
												Sign in with plex.tv and choose from the Plex servers on your account.
											{:else if method === 'quick-connect'}
												Pair with a one-time code approved by a Jellyfin administrator.
											{:else if selectedProvider === 'plex'}
												Connect directly with your Plex server URL and X-Plex-Token.
											{:else}
												Connect directly with your Jellyfin server URL and an administrator API key.
											{/if}
										</span>
									</span>
								</span>
								{@render radioIndicator(checked)}
							</button>
						{/each}
					</div>
				</div>
			{:else}
				<div class="flex flex-col gap-2 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">Connection method</span>
					<div class="flex items-start gap-2.5 rounded-xl border border-border bg-elevated/50 px-3.5 py-3 text-left">
						<KeyRound class="mt-0.5 h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
						<div class="min-w-0">
							<p class="font-heading text-xs font-semibold text-fg-primary">
								{selectedProvider === 'silo' ? 'Admin API Key' : 'Server URL & Credentials'}
							</p>
							<p class="mt-0.5 text-xs leading-relaxed text-fg-secondary text-pretty">
								{getProviderManualDescription(
									selectedProvider,
									manualAuthMethod,
									selectedProviderDescriptor
								)}
							</p>
						</div>
					</div>
				</div>
			{/if}
		</div>
	{:else}
		{#key flowSessionId}
			{#if activeFlow === 'plex-oauth'}
				<PlexOAuthFlow
					bind:this={plexFlowRef}
					{open}
					{reconnectServer}
					{isReconnecting}
					{connectedMachineIds}
					existingSlugs={existingSlugsExcludingReconnect}
					{supportsHistoryExport}
					{hadExistingServersOnOpen}
					{onConnected}
					onClose={() => handleClose(false)}
					{onBannerTransitionStart}
					{onBannerTransitionEnd}
					bind:step={plexStep}
					bind:error={plexError}
					bind:busy={plexBusy}
					bind:discoveredCount={plexDiscoveredCount}
					bind:availableCount={plexAvailableCount}
					bind:selectedServerName={plexSelectedServerName}
					bind:canContinueSelect={plexCanContinueSelect}
					bind:librarySummary={plexLibrarySummary}
					bind:doneServerRef={plexDoneServerRef}
				/>
			{:else if activeFlow === 'jellyfin-qc'}
				<JellyfinQuickConnectFlow
					bind:this={jellyfinFlowRef}
					{open}
					{reconnectServer}
					existingSlugs={existingSlugsExcludingReconnect}
					{supportsHistoryExport}
					{hadExistingServersOnOpen}
					{onConnected}
					onClose={() => handleClose(false)}
					{onBannerTransitionStart}
					{onBannerTransitionEnd}
					bind:step={jellyfinStep}
					bind:error={jellyfinError}
					bind:busy={jellyfinBusy}
					bind:slugInvalid={jellyfinSlugInvalid}
					bind:librarySummary={jellyfinLibrarySummary}
					bind:doneServerRef={jellyfinDoneServerRef}
				/>
			{:else if activeFlow === 'manual'}
				<ManualServerConnectFlow
					bind:this={manualFlowRef}
					{open}
					provider={selectedProvider}
					providerDescriptor={selectedProviderDescriptor}
					{effectiveProviders}
					{reconnectServer}
					existingSlugs={existingSlugsExcludingReconnect}
					initialBaseUrl={manualInitialBaseUrl}
					initialExternalUrl={manualInitialExternalUrl}
					{hadExistingServersOnOpen}
					{onConnected}
					onClose={() => handleClose(false)}
					{onBannerTransitionStart}
					{onBannerTransitionEnd}
					bind:step={manualStep}
					bind:authMethod={manualAuthMethod}
					bind:error={manualError}
					bind:busy={manualBusy}
					bind:canSubmitForm={manualCanSubmitForm}
					bind:librarySummary={manualLibrarySummary}
					bind:doneServerRef={manualDoneServerRef}
				/>
			{/if}
		{/key}
	{/if}

	{#snippet footer()}
		{#if activeFlow === 'choose'}
			<span class="text-xs text-fg-muted">Credentials are encrypted at rest</span>
			<div class="ml-auto flex items-center gap-2">
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
					Cancel
				</Button>
				<Button type="button" variant="primary" size="sm" onclick={proceedFromChoice}>
					Continue
				</Button>
			</div>
		{:else if activeFlow === 'plex-oauth'}
			{#if plexStep === 'waiting'}
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				</div>
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if plexStep === 'expired'}
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				</div>
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button type="button" variant="primary" size="sm" onclick={() => void plexFlowRef?.startOAuth()}>
						<RefreshCw class="h-3.5 w-3.5" />
						Retry
					</Button>
				</div>
			{:else if plexStep === 'select'}
				{#if plexDiscoveredCount === 0 || plexAvailableCount === 0}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
					<div class="ml-auto flex items-center gap-2">
						<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
							Close
						</Button>
						<Button type="button" variant="primary" size="sm" onclick={() => void plexFlowRef?.startOAuth()}>
							Try Another Account
						</Button>
					</div>
				{:else}
					<span class="truncate text-xs text-fg-muted">
						{plexSelectedServerName ? `Selected: ${plexSelectedServerName}` : 'Select a Plex server'}
					</span>
					<div class="ml-auto flex items-center gap-2">
						<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
							Cancel
						</Button>
						<Button type="submit" variant="primary" size="sm" disabled={!plexCanContinueSelect}>
							Continue to Libraries
						</Button>
					</div>
				{/if}
			{:else if plexStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={plexLibrarySummary.rescanning}
					onclick={() => plexFlowRef?.goBackToSelect()}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Back
				</Button>
				{#if !plexLibrarySummary.unavailable && plexLibrarySummary.total > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{plexLibrarySummary.monitored} monitored · {plexLibrarySummary.excluded} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={plexLibrarySummary.rescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={plexLibrarySummary.rescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if plexStep === 'done'}
				{@render doneFooterActions(plexDoneServerRef)}
			{:else}
				{#if plexStep === 'starting'}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				{:else}
					<span class="text-xs text-fg-muted">
						{plexStep === 'scanning-libraries' ? 'Scanning libraries…' : 'Please wait…'}
					</span>
				{/if}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={plexStep === 'saving' || plexStep === 'scanning-libraries'}
					onclick={() => handleClose(false)}
					class="ml-auto"
				>
					Cancel
				</Button>
			{/if}
		{:else if activeFlow === 'jellyfin-qc'}
			{#if jellyfinStep === 'url'}
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use API key instead
					</Button>
				</div>
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={jellyfinSlugInvalid}>
						<Link2 class="h-3.5 w-3.5" />
						Connect
					</Button>
				</div>
			{:else if jellyfinStep === 'waiting'}
				<div class="flex flex-wrap items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => jellyfinFlowRef?.changeUrl()}
					>
						<ArrowLeft class="h-3.5 w-3.5" />
						Change URL
					</Button>
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use API key instead
					</Button>
				</div>
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if jellyfinStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={jellyfinLibrarySummary.rescanning}
					onclick={() => jellyfinFlowRef?.changeUrl()}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Change URL
				</Button>
				{#if !jellyfinLibrarySummary.unavailable && jellyfinLibrarySummary.total > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{jellyfinLibrarySummary.monitored} monitored · {jellyfinLibrarySummary.excluded} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={jellyfinLibrarySummary.rescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={jellyfinLibrarySummary.rescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if jellyfinStep === 'expired'}
				<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
					<KeyRound class="h-3.5 w-3.5" />
					Use API key instead
				</Button>
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button type="button" variant="primary" size="sm" onclick={() => void jellyfinFlowRef?.startQuickConnect()}>
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			{:else if jellyfinStep === 'error'}
				<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
					<KeyRound class="h-3.5 w-3.5" />
					Use API key instead
				</Button>
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button
						type="button"
						variant="primary"
						size="sm"
						onclick={() => jellyfinFlowRef?.resetToUrl()}
					>
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			{:else if jellyfinStep === 'done'}
				{@render doneFooterActions(jellyfinDoneServerRef)}
			{:else}
				<span class="text-xs text-fg-muted">Please wait…</span>
				<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
					Cancel
				</Button>
			{/if}
		{:else if activeFlow === 'manual'}
			{#if manualStep === 'form'}
				{#if !isReconnecting}
					<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
						<ArrowLeft class="h-3.5 w-3.5" />
						Back
					</Button>
				{/if}
				<div class="ml-auto flex flex-wrap items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Cancel
					</Button>
					{#if isReconnecting && manualSupportsLibraries}
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={!manualCanSubmitForm}
							onclick={() => manualFlowRef?.probeLibraries()}
						>
							Review Libraries
						</Button>
					{/if}
					<Button type="submit" variant="primary" size="sm" disabled={!manualCanSubmitForm}>
						<Link2 class="h-3.5 w-3.5" />
						{isReconnecting
							? 'Save & Reconnect'
							: manualSupportsLibraries
								? 'Continue to Libraries'
								: 'Save & Connect Server'}
					</Button>
				</div>
			{:else if manualStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={manualLibrarySummary.rescanning}
					onclick={() => manualFlowRef?.goBackToForm()}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Back
				</Button>
				{#if !manualLibrarySummary.unavailable && manualLibrarySummary.total > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{manualLibrarySummary.monitored} monitored · {manualLibrarySummary.excluded} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={manualLibrarySummary.rescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={manualLibrarySummary.rescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if manualStep === 'done'}
				{@render doneFooterActions(manualDoneServerRef)}
			{:else}
				<span class="text-xs text-fg-muted">
					{manualStep === 'probing'
						? manualSupportsLibraries
							? 'Scanning libraries…'
							: 'Verifying connection…'
						: 'Saving connection…'}
				</span>
				<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
					Cancel
				</Button>
			{/if}
		{/if}
	{/snippet}
</Modal>
