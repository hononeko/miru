<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Copy from '@lucide/svelte/icons/copy';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plug from '@lucide/svelte/icons/plug';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Send from '@lucide/svelte/icons/send';
	import Unplug from '@lucide/svelte/icons/unplug';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		RemoteCompanionCheckResultDto,
		ServerCompanionPluginStatusResponse,
		ServerIntegrationConfigDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import {
		formatInboundAuthBadge,
		INBOUND_TOPIC_LABELS
	} from '$components/miru/inboundWebhookCatalog';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { toastsStore } from '$stores/toasts.svelte';

	const CATALOG_REPOSITORY_URL =
		'https://raw.githubusercontent.com/hononeko/silo-plugin-miru/catalog/manifest.json';

	type ServerCompanionSourceRef = Pick<
		ServerIntegrationConfigDto,
		'sourceType' | 'sourceInstanceId' | 'displayName'
	>;

	interface Props {
		source: ServerCompanionSourceRef;
		isScopedReadOnlyKey?: boolean;
		parentShowsScopedKeyCallout?: boolean;
		onOpenServers?: () => void;
		onReconnectServer?: () => void;
		onOpenInboundWebhooks?: (options?: { presetClassifier?: string }) => void;
	}

	let {
		source,
		isScopedReadOnlyKey = false,
		parentShowsScopedKeyCallout = false,
		onOpenServers,
		onReconnectServer,
		onOpenInboundWebhooks
	}: Props = $props();

	const key = $derived(`${source.sourceType}:${source.sourceInstanceId}`);
	const toastKey = $derived(`admin:integrations:server:companion-plugin:${key}`);
	const copyFeedback = createClipboardFeedback<'catalog' | 'endpointId'>();

	const defaultOrigin =
		typeof window !== 'undefined' && window.location?.origin ? window.location.origin : '';

	let miruBaseUrl = $state(defaultOrigin);
	let configureIssueTracker = $state(true);
	let configureEventPush = $state(true);
	let pushCatalogEvents = $state(true);
	let pushSessionEvents = $state(true);
	let matchByEmail = $state(true);
	let relayComments = $state(true);
	let showTrackerMessages = $state(true);
	let allowPrivateUrls = $state(true);
	let replaceExistingTracker = $state(false);
	let editing = $state(false);

	let pairing = $state(false);
	let testing = $state(false);
	let unpairing = $state(false);
	let actionError = $state<string | null>(null);
	let urlError = $state<string | null>(null);
	let trackerTestResult = $state<RemoteCompanionCheckResultDto | null>(null);
	let trackerTestError = $state<string | null>(null);
	let eventPushTestResult = $state<RemoteCompanionCheckResultDto | null>(null);
	let eventPushTestError = $state<string | null>(null);

	let baseUrlInputEl = $state<HTMLInputElement | null>(null);

	onDestroy(() => {
		copyFeedback.dispose();
		toastsStore.dismissByDedupeKey(toastKey, { onlyErrors: true });
	});

	const statusQuery = createMiruQuery<ServerCompanionPluginStatusResponse>(() => ({
		key: queryKeys.adminServerCompanionPlugin(source.sourceType, source.sourceInstanceId),
		cache: false,
		fallbackError: 'Could not inspect companion plugin status.',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin', {
					params: {
						path: {
							sourceType: source.sourceType,
							sourceInstanceId: source.sourceInstanceId
						}
					},
					signal
				})
				.then(unwrap)
	}));

	const status = $derived(statusQuery.data ?? null);
	const loading = $derived(statusQuery.loading);
	const loadError = $derived(statusQuery.error);
	const endpoint = $derived(status?.endpoint ?? null);
	const issueTracker = $derived(status?.issueTracker ?? null);
	const eventPush = $derived(status?.eventPush ?? null);
	const conflictingTracker = $derived(status?.conflictingActiveTracker ?? null);
	const effectiveScopedReadOnlyKey = $derived(
		status?.scopedReadOnlyKey === true || isScopedReadOnlyKey
	);
	const pluginApiSupported = $derived(status?.pluginApiSupported !== false);
	const pluginInstalled = $derived(status?.pluginInstalled === true);
	const pluginEnabled = $derived(status?.pluginEnabled === true);
	const trackerCapabilityAvailable = $derived(status?.trackerCapabilityAvailable === true);
	const eventPushEnvManaged = $derived(eventPush?.envManaged === true);
	const paired = $derived(status?.paired === true);
	const anyBusy = $derived(pairing || testing || unpairing);
	const displayedAlert = $derived(actionError ?? copyFeedback.error);
	const hasTestBanner = $derived(
		Boolean(trackerTestResult || trackerTestError || eventPushTestResult || eventPushTestError)
	);
	const allTestsPassed = $derived(
		hasTestBanner &&
			!trackerTestError &&
			!eventPushTestError &&
			(trackerTestResult ? trackerTestResult.ok : true) &&
			(eventPushTestResult ? eventPushTestResult.ok : true)
	);
	const effectiveConfigureTracker = $derived(configureIssueTracker && trackerCapabilityAvailable);
	const effectiveConfigureEventPush = $derived(configureEventPush && !eventPushEnvManaged);
	const needsReplaceConfirmation = $derived(
		effectiveConfigureTracker && Boolean(conflictingTracker) && !replaceExistingTracker
	);
	const keySwitchAction = $derived(onReconnectServer ?? onOpenServers);
	const keySwitchLabel = $derived(onReconnectServer ? 'Switch API Key' : 'Open Servers');

	function dismissDisplayedAlert() {
		actionError = null;
		copyFeedback.clear();
	}

	function dismissTestBanner() {
		trackerTestResult = null;
		trackerTestError = null;
		eventPushTestResult = null;
		eventPushTestError = null;
	}

	async function startEditing() {
		if (!status || anyBusy) return;
		actionError = null;
		urlError = null;
		miruBaseUrl =
			status.endpoint?.receiverBaseUrl ??
			status.issueTracker?.baseUrl ??
			status.eventPush?.miruBaseUrl ??
			defaultOrigin;
		configureIssueTracker =
			status.issueTrackerPaired ||
			(!status.paired && status.trackerCapabilityAvailable === true);
		configureEventPush =
			!eventPushEnvManaged && (status.eventPushPaired || !status.paired);
		pushCatalogEvents = status.eventPush?.pushCatalogEvents ?? true;
		pushSessionEvents = status.eventPush?.pushSessionEvents ?? true;
		matchByEmail = status.issueTracker?.matchByEmail ?? true;
		relayComments = status.issueTracker?.relayComments ?? true;
		showTrackerMessages = status.issueTracker?.showTrackerMessages ?? true;
		allowPrivateUrls =
			status.eventPush?.allowPrivateUrls ?? true;
		replaceExistingTracker = false;
		editing = true;
		await tick();
		baseUrlInputEl?.focus();
	}

	function cancelEditing() {
		if (pairing) return;
		editing = false;
		urlError = null;
		actionError = null;
	}

	function validateMiruUrl(raw: string): string | null {
		const trimmed = raw.trim();
		if (!trimmed) {
			return `Enter the URL ${source.displayName} can use to reach Miru (for example, http://miru:8080 or https://miru.example.com).`;
		}
		if (trimmed.includes('?') || trimmed.includes('#')) {
			return 'URL must not include a query string or fragment.';
		}
		try {
			const parsed = new URL(trimmed);
			if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
				return 'URL must start with http:// or https://.';
			}
			if (!parsed.hostname || parsed.username || parsed.password) {
				return 'URL must include a valid host without embedded credentials.';
			}
		} catch {
			return 'Enter a valid http:// or https:// URL.';
		}
		return null;
	}

	async function handlePair(e: SubmitEvent) {
		e.preventDefault();
		if (anyBusy || !status) return;
		actionError = null;
		urlError = null;
		dismissTestBanner();

		const validation = validateMiruUrl(miruBaseUrl);
		if (validation) {
			urlError = validation;
			baseUrlInputEl?.focus();
			return;
		}
		const willConfigureEventPush = effectiveConfigureEventPush && (pushCatalogEvents || pushSessionEvents);
		if (!effectiveConfigureTracker && !willConfigureEventPush) {
			actionError = 'Enable at least one capability (Issue Tracker or Event Push with a topic) to pair.';
			return;
		}
		if (needsReplaceConfirmation) {
			actionError = `Confirm replacing “${conflictingTracker?.name}” as ${source.displayName}’s active issue tracker, or turn off Bidirectional issue tracker.`;
			return;
		}

		const isUpdate = editing && paired;
		pairing = true;
		try {
			const res = unwrap(
				await api.POST(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/pair',
					{
						params: {
							path: {
								sourceType: source.sourceType,
								sourceInstanceId: source.sourceInstanceId
							}
						},
						body: {
							miruBaseUrl: miruBaseUrl.trim(),
							configureIssueTracker: effectiveConfigureTracker,
							configureEventPush: willConfigureEventPush,
							pushCatalogEvents,
							pushSessionEvents,
							matchByEmail,
							relayComments,
							showTrackerMessages,
							allowPrivateUrls,
							replaceExistingTracker,
							sendTest: true
						}
					}
				)
			);
			editing = false;
			statusQuery.setData(res.status);
			trackerTestResult = res.trackerTestResult ?? null;
			trackerTestError = res.trackerTestError ?? null;
			eventPushTestResult = res.eventPushTestResult ?? null;
			eventPushTestError = res.eventPushTestError ?? null;
			void invalidateMiruQueries('admin:webhooks:inbound', 'admin:issues:');

			const anyTestFailure =
				Boolean(res.trackerTestError || res.eventPushTestError) ||
				res.trackerTestResult?.ok === false ||
				res.eventPushTestResult?.ok === false;
			toastsStore.push({
				variant: 'compact',
				tone: anyTestFailure ? 'warning' : 'success',
				title: anyTestFailure
					? isUpdate
						? `Updated Miru Companion in ${source.displayName}, but a check failed`
						: `Paired Miru Companion in ${source.displayName}, but a check failed`
					: isUpdate
						? `Updated Miru Companion pairing in ${source.displayName}`
						: `Paired Miru Companion in ${source.displayName}`,
				dedupeKey: toastKey,
				notifyInBackground: false
			});
		} catch (err) {
			if (err instanceof MiruApiError) {
				const fieldErr = err.fieldErrors?.miruBaseUrl;
				if (fieldErr) {
					urlError = fieldErr;
					baseUrlInputEl?.focus();
				} else {
					actionError = err.detail;
				}
			} else {
				actionError = `Could not pair Miru Companion on ${source.displayName}.`;
			}
		} finally {
			pairing = false;
		}
	}

	async function handleTestPairing() {
		if (anyBusy || !paired) return;
		actionError = null;
		dismissTestBanner();
		testing = true;
		try {
			const res = unwrap(
				await api.POST(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/test',
					{
						params: {
							path: {
								sourceType: source.sourceType,
								sourceInstanceId: source.sourceInstanceId
							}
						}
					}
				)
			);
			statusQuery.setData(res.status);
			trackerTestResult = res.trackerTestResult ?? null;
			trackerTestError = res.trackerTestError ?? null;
			eventPushTestResult = res.eventPushTestResult ?? null;
			eventPushTestError = res.eventPushTestError ?? null;
		} catch (err) {
			actionError =
				err instanceof MiruApiError
					? err.detail
					: `Could not test Miru Companion on ${source.displayName}.`;
		} finally {
			testing = false;
		}
	}

	async function handleUnpair(): Promise<string | null> {
		if (anyBusy) return null;
		actionError = null;
		dismissTestBanner();
		unpairing = true;
		try {
			const res = unwrap(
				await api.DELETE(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin',
					{
						params: {
							path: {
								sourceType: source.sourceType,
								sourceInstanceId: source.sourceInstanceId
							}
						}
					}
				)
			);
			editing = false;
			void statusQuery.refetch();
			void invalidateMiruQueries('admin:webhooks:inbound', 'admin:issues:');
			toastsStore.push({
				variant: 'compact',
				tone: res.remoteCleanupWarning ? 'warning' : 'success',
				title: res.remoteCleanupWarning
					? 'Unpaired locally (check Silo)'
					: `Unpaired Miru Companion from ${source.displayName}`,
				detail: res.remoteCleanupWarning ?? undefined,
				dedupeKey: toastKey,
				notifyInBackground: false
			});
			return null;
		} catch (err) {
			return err instanceof MiruApiError
				? err.detail
				: `Could not unpair Miru Companion from ${source.displayName}.`;
		} finally {
			unpairing = false;
		}
	}
</script>

<div
	class="flex flex-col gap-3 border-t border-border pt-3.5"
	data-testid="server-companion-plugin-section"
>
	<span role="status" aria-live="polite" class="sr-only">
		{copyFeedback.announcement}
	</span>

	<div class="flex flex-wrap items-center justify-between gap-2">
		<div class="flex min-w-0 flex-wrap items-center gap-1.5">
			<Plug class="h-3.5 w-3.5 shrink-0 text-fg-secondary" aria-hidden="true" />
			<span class="font-heading text-xs font-semibold text-fg-primary">
				Miru Companion Plugin
			</span>
			{#if status}
				{#if paired}
					<StatusBadge tone="success">Paired</StatusBadge>
				{:else if pluginInstalled && pluginEnabled}
					<StatusBadge tone="neutral">Detected</StatusBadge>
				{:else if pluginInstalled}
					<StatusBadge tone="warning">Disabled in {source.displayName}</StatusBadge>
				{/if}
				{#if status.pluginVersion}
					<Tag tone="neutral" mono>v{status.pluginVersion}</Tag>
				{/if}
			{/if}
		</div>
		<div class="flex items-center gap-2">
			{#if status && !loading && pluginApiSupported && !effectiveScopedReadOnlyKey}
				<button
					type="button"
					disabled={anyBusy}
					onclick={() => void statusQuery.refetch()}
					class="inline-flex min-h-11 cursor-pointer items-center gap-1 font-heading text-xs font-semibold text-fg-muted transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:opacity-50 sm:min-h-0"
				>
					<RefreshCw class="h-3 w-3" aria-hidden="true" />
					<span>Recheck</span>
				</button>
			{/if}
			{#if onOpenInboundWebhooks}
				<button
					type="button"
					onclick={() => onOpenInboundWebhooks({ presetClassifier: 'silo' })}
					class="inline-flex min-h-11 cursor-pointer items-center gap-1 font-heading text-xs font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
				>
					<ArrowDownLeft class="h-3 w-3" aria-hidden="true" />
					<span>{endpoint ? 'View endpoint' : 'Manual setup'}</span>
				</button>
			{/if}
		</div>
	</div>

	{#if loading && !status}
		<div role="status" aria-busy="true" class="flex flex-col gap-2">
			<span class="sr-only">Checking companion plugin status…</span>
			<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
		</div>
	{:else if loadError && !status}
		<div
			role="alert"
			class="flex items-center justify-between gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
		>
			<span class="min-w-0 break-words">{loadError}</span>
			<Button type="button" variant="outline" size="sm" onclick={() => void statusQuery.refetch()}>
				Retry
			</Button>
		</div>
	{:else if status}
		{#if displayedAlert}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="alert"
				data-testid="companion-plugin-action-error"
				class="flex items-start justify-between gap-2 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<p class="min-w-0 leading-relaxed break-words">{displayedAlert}</p>
				</div>
				<button
					type="button"
					aria-label="Dismiss error"
					onclick={dismissDisplayedAlert}
					class="-m-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 transition-colors hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-m-0.5 sm:h-6 sm:w-6"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/if}

		{#if hasTestBanner}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="status"
				data-testid="companion-plugin-test-result"
				class={cn(
					'flex items-start justify-between gap-2 rounded-lg px-3 py-2.5 text-xs',
					allTestsPassed ? 'bg-success-soft text-success' : 'bg-warning-soft text-warning'
				)}
			>
				<div class="flex min-w-0 flex-col gap-1">
					{#if trackerTestResult || trackerTestError}
						<div class="flex items-start gap-2">
							{#if trackerTestResult?.ok}
								<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>
									Issue tracker check passed{trackerTestResult.message ? `: ${trackerTestResult.message}` : '.'}
								</span>
							{:else}
								<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>
									Issue tracker check failed: {trackerTestError ?? trackerTestResult?.message ?? 'Unknown error'}.
								</span>
							{/if}
						</div>
					{/if}
					{#if eventPushTestResult || eventPushTestError}
						<div class="flex items-start gap-2">
							{#if eventPushTestResult?.ok}
								<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>
									Event push check passed{eventPushTestResult.message ? `: ${eventPushTestResult.message}` : '.'}
								</span>
							{:else}
								<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>
									Event push check failed: {eventPushTestError ?? eventPushTestResult?.message ?? 'Unknown error'}.
								</span>
							{/if}
						</div>
					{/if}
				</div>
				<button
					type="button"
					aria-label="Dismiss test results"
					onclick={dismissTestBanner}
					class="-m-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md opacity-80 transition-opacity hover:opacity-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-m-0.5 sm:h-6 sm:w-6"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/if}

		{#if !pluginApiSupported}
			<p
				role="note"
				data-testid="companion-plugin-unsupported"
				class="text-xs leading-relaxed text-fg-muted text-pretty"
			>
				This {source.displayName} version does not expose the v2 plugin and issue-tracker admin APIs yet. Upgrade {source.displayName} to pair the optional Miru Companion plugin.
			</p>
		{:else if effectiveScopedReadOnlyKey}
			<div
				data-testid="companion-plugin-scoped-notice"
				class="flex flex-col gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3 text-xs text-fg-secondary"
			>
				<div class="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex min-w-0 items-start gap-2">
						<KeyRound class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						<p class="min-w-0 leading-relaxed text-pretty">
							{#if parentShowsScopedKeyCallout}
								One-click pairing for <code class="font-mono text-fg-primary">hononeko.miru</code> requires an unscoped admin API key (see notice above), or pair manually below.
							{:else}
								One-click pairing for the optional Miru Companion plugin requires an unscoped {source.displayName} admin API key, or you can configure it manually inside {source.displayName}.
							{/if}
						</p>
					</div>
					{#if !parentShowsScopedKeyCallout && keySwitchAction}
						<Button
							type="button"
							variant="outline"
							size="sm"
							onclick={keySwitchAction}
							class="min-h-11 shrink-0 self-start bg-surface sm:min-h-8 sm:self-auto"
						>
							{keySwitchLabel}
						</Button>
					{/if}
				</div>

				<details class="group border-t border-border/70 pt-2">
					<summary
						class="inline-flex min-h-9 cursor-pointer list-none items-center gap-1 font-heading font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0 [&::-webkit-details-marker]:hidden"
					>
						<ChevronRight
							class="h-3.5 w-3.5 shrink-0 transition-transform group-open:rotate-90 motion-reduce:transition-none"
							aria-hidden="true"
						/>
						<span>Manual setup instructions</span>
					</summary>
					<ol class="mt-2 list-decimal space-y-1.5 pl-4 leading-relaxed text-fg-muted">
						<li>
							In {source.displayName} → Admin → Plugins → Repositories, add the catalog URL and install
							<code class="font-mono text-fg-primary">hononeko.miru</code>:
							<div class="mt-1 flex items-center gap-2 rounded-lg bg-canvas/80 p-1.5 pl-2.5">
								<code class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary select-all">
									{CATALOG_REPOSITORY_URL}
								</code>
								<Button
									type="button"
									variant="outline"
									size="sm"
									onclick={() =>
										void copyFeedback.copy(
											'catalog',
											CATALOG_REPOSITORY_URL,
											'Copied plugin catalog URL to clipboard.',
											'Could not copy catalog URL.'
										)}
									class="min-h-11 shrink-0 bg-surface sm:h-7 sm:min-h-7 sm:px-2"
								>
									{#if copyFeedback.copiedKey === 'catalog'}
										<Check class="h-3 w-3 text-success" aria-hidden="true" />
										<span class="text-success">Copied</span>
									{:else}
										<Copy class="h-3 w-3" aria-hidden="true" />
										<span>Copy</span>
									{/if}
								</Button>
							</div>
						</li>
						<li>
							In Miru → Admin → Webhooks, create a Silo-bound inbound endpoint (auth:
							<code class="font-mono text-fg-primary">{status.recommendedAuthMode === 'hmac_sha256' ? 'HMAC-SHA256 (Miru)' : 'Bearer Token'}</code>,
							topics: <code class="font-mono text-fg-primary">reported_issues</code>,
							<code class="font-mono text-fg-primary">library_catalog</code>,
							<code class="font-mono text-fg-primary">live_sessions</code>).
						</li>
						<li>
							Paste Miru’s Base URL, Endpoint ID, and secret into {source.displayName} → Admin → Issues → Issue Trackers (and optional Event Push settings).
						</li>
					</ol>
				</details>
			</div>
		{:else if status.probeError}
			<div
				role="alert"
				data-testid="companion-plugin-probe-error"
				class="flex flex-col gap-2 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger sm:flex-row sm:items-center sm:justify-between"
			>
				<span class="min-w-0 leading-relaxed break-words">
					Could not inspect companion plugin on {source.displayName}: {status.probeError}
				</span>
				<div class="flex shrink-0 items-center gap-1.5">
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => void statusQuery.refetch()}
						class="min-h-11 bg-surface sm:min-h-8"
					>
						Retry
					</Button>
					{#if endpoint}
						<ConfirmDestructiveButton
							id={`unpair-offline-companion-${key}`}
							title="Remove local companion pairing?"
							description={`Removes Miru's paired inbound endpoint for ${source.displayName}. You may also need to remove the connection inside ${source.displayName} once it is back online.`}
							confirmLabel="Unpair locally"
							busyLabel="Unpairing…"
							quiet
							disabled={anyBusy}
							onconfirm={handleUnpair}
							class="min-h-11 bg-surface sm:min-h-8"
						>
							<Unplug class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Unpair</span>
						</ConfirmDestructiveButton>
					{/if}
				</div>
			</div>
		{:else if !pluginInstalled}
			<div
				data-testid="companion-plugin-install-prompt"
				class="flex flex-col gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3 text-xs"
			>
				<p class="leading-relaxed text-fg-muted text-pretty">
					Optional — install the <strong class="font-semibold text-fg-primary">Miru Companion</strong>
					plugin (<code class="font-mono text-fg-secondary">{status.pluginId ?? 'hononeko.miru'}</code>)
					in {source.displayName} for bidirectional issue triage/replies and LAN-friendly catalog &amp; live-session push wakeups.
				</p>
				<div class="flex flex-col gap-1">
					<span class="font-heading font-semibold text-fg-secondary">
						Custom Plugin Repository URL
					</span>
					<div class="flex items-center gap-2 rounded-lg bg-canvas/80 p-1.5 pl-2.5">
						<code
							data-testid="companion-catalog-url"
							title={CATALOG_REPOSITORY_URL}
							class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary select-all"
						>
							{CATALOG_REPOSITORY_URL}
						</code>
						<Button
							type="button"
							variant="outline"
							size="sm"
							onclick={() =>
								void copyFeedback.copy(
									'catalog',
									CATALOG_REPOSITORY_URL,
									'Copied plugin catalog URL to clipboard.',
									'Could not copy catalog URL.'
								)}
							class="min-h-11 shrink-0 bg-surface sm:h-7 sm:min-h-7 sm:px-2"
						>
							{#if copyFeedback.copiedKey === 'catalog'}
								<Check class="h-3 w-3 text-success" aria-hidden="true" />
								<span class="text-success">Copied</span>
							{:else}
								<Copy class="h-3 w-3" aria-hidden="true" />
								<span>Copy URL</span>
							{/if}
						</Button>
					</div>
					<p class="text-fg-muted text-pretty">
						Add this URL in {source.displayName} → Admin → Plugins → Repositories, install &amp; enable Miru Companion, then click Recheck.
					</p>
				</div>
			</div>
		{:else if !pluginEnabled}
			<div
				data-testid="companion-plugin-disabled-prompt"
				class="flex flex-col gap-2 rounded-lg border border-warning/35 bg-warning-soft/50 px-3.5 py-3 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between"
			>
				<p class="leading-relaxed text-pretty">
					Miru Companion (<code class="font-mono text-fg-primary">{status.pluginId}</code>{#if status.pluginVersion} v{status.pluginVersion}{/if})
					is installed on {source.displayName} but currently disabled. Enable it in {source.displayName} → Admin → Plugins, then click Recheck.
				</p>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => void statusQuery.refetch()}
					class="min-h-11 shrink-0 self-start bg-surface sm:min-h-8 sm:self-auto"
				>
					Recheck
				</Button>
			</div>
		{:else if paired && !editing}
			<div
				data-testid="companion-plugin-paired-card"
				class="flex flex-col gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3 text-xs"
			>
				<div class="flex flex-wrap items-center gap-1.5">
					{#if status.issueTrackerPaired}
						<Tag tone="primary">Issue tracker active</Tag>
					{/if}
					{#if status.eventPushPaired}
						<Tag tone="primary">Event push active</Tag>
					{/if}
					{#if endpoint}
						<Tag tone="neutral">{formatInboundAuthBadge(endpoint)}</Tag>
						{#each endpoint.allowedTopics as topic (topic)}
							<Tag tone="neutral">{INBOUND_TOPIC_LABELS[topic] ?? topic}</Tag>
						{/each}
					{/if}
				</div>

				{#if status.reportingEnabledOnServer === false && status.issueTrackerPaired}
					<p role="note" class="flex items-start gap-1.5 text-warning text-pretty">
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span>
							User issue reporting is currently turned off in {source.displayName}’s Issue Settings.
						</span>
					</p>
				{/if}

				<div class="grid gap-1.5 text-fg-muted">
					{#if issueTracker}
						<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
							<span class="font-medium text-fg-secondary">Issue tracker:</span>
							<span>{issueTracker.name}</span>
							{#if issueTracker.lastCheckAtMs}
								<span>·</span>
								<span class={issueTracker.lastCheckOk ? 'text-success' : 'text-warning'}>
									{issueTracker.lastCheckOk ? 'Last check OK' : 'Last check failed'}
								</span>
								<Timestamp at={issueTracker.lastCheckAtMs} />
							{/if}
						</div>
					{/if}
					{#if eventPush && (eventPush.enabled || eventPush.envManaged)}
						<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
							<span class="font-medium text-fg-secondary">Event push:</span>
							<span>
								{[
									eventPush.pushCatalogEvents ? 'Catalog & scans' : null,
									eventPush.pushSessionEvents ? 'Live sessions' : null
								]
									.filter(Boolean)
									.join(' + ') || 'Configured'}
							</span>
							{#if eventPush.envManaged}
								<Tag tone="neutral">Env-managed</Tag>
							{/if}
						</div>
					{/if}
					{#if endpoint}
						<div class="flex items-center gap-2 rounded-lg bg-canvas/80 p-1.5 pl-2.5">
							<span class="shrink-0 text-fg-muted">Endpoint ID</span>
							<code
								data-testid="companion-endpoint-id"
								class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary select-all"
							>
								{endpoint.id}
							</code>
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() =>
									void copyFeedback.copy(
										'endpointId',
										endpoint.id,
										'Copied companion endpoint ID to clipboard.',
										'Could not copy endpoint ID.'
									)}
								class="min-h-11 shrink-0 bg-surface sm:h-7 sm:min-h-7 sm:px-2"
							>
								{#if copyFeedback.copiedKey === 'endpointId'}
									<Check class="h-3 w-3 text-success" aria-hidden="true" />
									<span class="text-success">Copied</span>
								{:else}
									<Copy class="h-3 w-3" aria-hidden="true" />
									<span>Copy ID</span>
								{/if}
							</Button>
						</div>
					{/if}
				</div>

				<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5">
					<span class="text-fg-muted">
						{#if endpoint?.lastReceivedAtMs}
							Last push <Timestamp at={endpoint.lastReceivedAtMs} />
						{:else if endpoint?.receiverBaseUrl}
							Target <code class="font-mono text-fg-secondary">{endpoint.receiverBaseUrl}</code>
						{/if}
					</span>

					<div class="flex flex-wrap items-center gap-1.5">
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={anyBusy}
							onclick={() => void handleTestPairing()}
							class="min-h-11 bg-surface sm:min-h-8"
						>
							{#if testing}
								<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Testing…</span>
							{:else}
								<Send class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Test</span>
							{/if}
						</Button>
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={anyBusy}
							onclick={() => void startEditing()}
							class="min-h-11 bg-surface sm:min-h-8"
						>
							<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Edit</span>
						</Button>
						<ConfirmDestructiveButton
							id={`unpair-companion-${key}`}
							title={`Unpair Miru Companion from ${source.displayName}?`}
							description={`Removes the Miru issue tracker connection, disables companion event push in ${source.displayName}, and deletes the paired Miru inbound endpoint. Existing issues remain intact.`}
							confirmLabel="Unpair"
							busyLabel="Unpairing…"
							quiet
							disabled={anyBusy}
							onconfirm={handleUnpair}
							class="min-h-11 sm:min-h-8"
						>
							<Unplug class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Unpair</span>
						</ConfirmDestructiveButton>
					</div>
				</div>
			</div>
		{:else}
			<form
				novalidate
				onsubmit={handlePair}
				data-testid="companion-plugin-pair-form"
				class="flex flex-col gap-3 rounded-lg bg-elevated/60 px-3.5 py-3 text-xs"
			>
				<p class="leading-relaxed text-fg-muted text-pretty">
					{#if editing && paired}
						Update companion plugin settings for {source.displayName}. Miru preserves your endpoint ID so mirrored issue links remain intact and rotates the shared secret automatically.
					{:else}
						Miru Companion is installed and enabled on {source.displayName}. Pair in one click to configure bidirectional issue tracking and real-time event push (signed with
						<code class="font-mono text-fg-secondary">{status.recommendedAuthMode === 'hmac_sha256' ? 'HMAC-SHA256' : 'Bearer Token'}</code>).
					{/if}
				</p>

				<div class="flex flex-col gap-1.5">
					<label
						for={`companion-base-url-${key}`}
						class="font-heading font-semibold text-fg-primary"
					>
						Miru Base URL (as reached by {source.displayName})
					</label>
					<input
						bind:this={baseUrlInputEl}
						id={`companion-base-url-${key}`}
						type="url"
						bind:value={miruBaseUrl}
						disabled={anyBusy}
						placeholder="http://miru:8080 or https://miru.example.com"
						aria-invalid={urlError ? 'true' : undefined}
						aria-describedby={urlError
							? `companion-url-error-${key} companion-url-help-${key}`
							: `companion-url-help-${key}`}
						oninput={() => {
							urlError = null;
							actionError = null;
						}}
						class={cn(
							'min-h-11 rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60 sm:h-9 sm:min-h-9 sm:py-0 sm:text-xs',
							urlError ? 'border-danger' : 'border-input-border'
						)}
					/>
					{#if urlError}
						<p id={`companion-url-error-${key}`} role="alert" class="text-danger">
							{urlError}
						</p>
					{/if}
					<p id={`companion-url-help-${key}`} class="text-fg-muted text-pretty">
						Both <code class="font-mono text-fg-secondary">http://</code> (LAN/Docker) and
						<code class="font-mono text-fg-secondary">https://</code> addresses are supported.
					</p>
				</div>

				<div class="flex flex-col gap-2 border-t border-border/70 pt-2.5">
					<div class="flex items-center justify-between gap-3">
						<div class="min-w-0">
							<label
								for={`companion-tracker-${key}`}
								id={`companion-tracker-label-${key}`}
								class="block cursor-pointer font-heading font-semibold text-fg-primary"
							>
								Bidirectional issue tracker
							</label>
							<p id={`companion-tracker-desc-${key}`} class="mt-0.5 text-fg-muted text-pretty">
								Mirror {source.displayName} reported issues, status changes, and replies directly with Miru.
							</p>
						</div>
						<Switch
							id={`companion-tracker-${key}`}
							bind:checked={configureIssueTracker}
							disabled={anyBusy || !trackerCapabilityAvailable}
							size="sm"
							aria-labelledby={`companion-tracker-label-${key}`}
							aria-describedby={`companion-tracker-desc-${key}`}
						/>
					</div>

					{#if effectiveConfigureTracker && conflictingTracker}
						<div
							role="alert"
							data-testid="companion-conflicting-tracker-warning"
							class="flex flex-col gap-2 rounded-lg border border-warning/40 bg-warning-soft/50 px-3 py-2.5 text-fg-secondary"
						>
							<div class="flex items-start gap-2">
								<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
								<p class="leading-relaxed text-pretty">
									{source.displayName} currently routes new reported issues to
									<strong class="font-semibold text-fg-primary">{conflictingTracker.name}</strong>
									(<code class="font-mono text-fg-primary">{conflictingTracker.pluginId}</code>).
									Silo supports one active issue tracker at a time.
								</p>
							</div>
							<label class="flex cursor-pointer items-center gap-2 pl-5 font-medium text-fg-primary">
								<Checkbox
									bind:checked={replaceExistingTracker}
									disabled={anyBusy}
									aria-label={`Replace ${conflictingTracker.name} as active issue tracker`}
								/>
								<span>Replace “{conflictingTracker.name}” as {source.displayName}’s active issue tracker</span>
							</label>
						</div>
					{/if}

					<div class="flex items-center justify-between gap-3">
						<div class="min-w-0">
							<label
								for={`companion-event-push-${key}`}
								id={`companion-event-push-label-${key}`}
								class="block cursor-pointer font-heading font-semibold text-fg-primary"
							>
								Real-time catalog &amp; session push
							</label>
							<p id={`companion-event-push-desc-${key}`} class="mt-0.5 text-fg-muted text-pretty">
								{#if eventPushEnvManaged}
									Managed by environment variables in {source.displayName} ({(eventPush?.envManagedFields ?? []).join(', ')}).
								{:else}
									Push signed catalog, scan, and playback session wakeups to Miru’s inbound receiver.
								{/if}
							</p>
						</div>
						<Switch
							id={`companion-event-push-${key}`}
							bind:checked={configureEventPush}
							disabled={anyBusy || eventPushEnvManaged}
							size="sm"
							aria-labelledby={`companion-event-push-label-${key}`}
							aria-describedby={`companion-event-push-desc-${key}`}
						/>
					</div>
				</div>

				<details class="group border-t border-border/70 pt-2.5">
					<summary
						class="inline-flex min-h-9 cursor-pointer list-none items-center gap-1 font-heading font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0 [&::-webkit-details-marker]:hidden"
					>
						<ChevronRight
							class="h-3.5 w-3.5 shrink-0 transition-transform group-open:rotate-90 motion-reduce:transition-none"
							aria-hidden="true"
						/>
						<span>Advanced options</span>
					</summary>
					<div class="mt-2.5 flex flex-col gap-2">
						{#if effectiveConfigureTracker}
							<label class="flex cursor-pointer items-center justify-between gap-3">
								<span class="text-fg-secondary">Match reporters by email</span>
								<Switch bind:checked={matchByEmail} disabled={anyBusy} size="sm" />
							</label>
							<label class="flex cursor-pointer items-center justify-between gap-3">
								<span class="text-fg-secondary">Relay issue comments between {source.displayName} and Miru</span>
								<Switch bind:checked={relayComments} disabled={anyBusy} size="sm" />
							</label>
							<label class="flex cursor-pointer items-center justify-between gap-3">
								<span class="text-fg-secondary">Show Miru admin replies to reporters</span>
								<Switch bind:checked={showTrackerMessages} disabled={anyBusy} size="sm" />
							</label>
						{/if}
						{#if effectiveConfigureEventPush}
							<label class="flex cursor-pointer items-center justify-between gap-3">
								<span class="text-fg-secondary">Push library &amp; scan changes</span>
								<Switch bind:checked={pushCatalogEvents} disabled={anyBusy} size="sm" />
							</label>
							<label class="flex cursor-pointer items-center justify-between gap-3">
								<span class="text-fg-secondary">Push playback session wakeups</span>
								<Switch bind:checked={pushSessionEvents} disabled={anyBusy} size="sm" />
							</label>
						{/if}
						<label class="flex cursor-pointer items-center justify-between gap-3">
							<span class="text-fg-secondary">Allow private / LAN Miru URLs</span>
							<Switch bind:checked={allowPrivateUrls} disabled={anyBusy} size="sm" />
						</label>
					</div>
				</details>

				<div class="flex flex-wrap items-center justify-end gap-2 pt-0.5">
					{#if editing && paired}
						<Button
							type="button"
							variant="ghost"
							size="sm"
							disabled={anyBusy}
							onclick={cancelEditing}
							class="min-h-11 sm:min-h-8"
						>
							Cancel
						</Button>
					{/if}
					<Button
						type="submit"
						variant="primary"
						size="sm"
						disabled={anyBusy}
						class="min-h-11 sm:min-h-8"
					>
						{#if pairing}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>{editing && paired ? 'Updating…' : 'Pairing…'}</span>
						{:else}
							<Plug class="h-3.5 w-3.5" aria-hidden="true" />
							<span>{editing && paired ? 'Save & re-pair' : 'Pair companion plugin'}</span>
						{/if}
					</Button>
				</div>
			</form>
		{/if}
	{/if}
</div>
