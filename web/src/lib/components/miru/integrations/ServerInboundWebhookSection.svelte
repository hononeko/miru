<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import CircleHelp from '@lucide/svelte/icons/circle-help';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Pencil from '@lucide/svelte/icons/pencil';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Send from '@lucide/svelte/icons/send';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import X from '@lucide/svelte/icons/x';
	import Zap from '@lucide/svelte/icons/zap';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		InboundWebhookTopic,
		RemoteWebhookTestResultDto,
		ServerInboundWebhookStatusResponse,
		ServerIntegrationConfigDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import {
		composeInboundReceiverUrl,
		formatInboundAuthBadge,
		formatInboundEventLabel,
		INBOUND_TOPIC_LABELS,
		type InboundWebhookComposerPreset
	} from '$components/miru/inboundWebhookCatalog';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type ServerWebhookSourceRef = Pick<
		ServerIntegrationConfigDto,
		'sourceType' | 'sourceInstanceId' | 'displayName'
	> & {
		externalUrl?: string | null;
	};

	interface Props {
		source: ServerWebhookSourceRef;
		isScopedReadOnlyKey?: boolean;
		parentShowsScopedKeyCallout?: boolean;
		syncPaused?: boolean;
		embeddedInConnectFlow?: boolean;
		onOpenServers?: () => void;
		onReconnectServer?: () => void;
		onOpenInboundWebhooks?: (options?: InboundWebhookComposerPreset) => void;
	}

	let {
		source,
		isScopedReadOnlyKey = false,
		parentShowsScopedKeyCallout = false,
		syncPaused = false,
		embeddedInConnectFlow = false,
		onOpenServers,
		onReconnectServer,
		onOpenInboundWebhooks
	}: Props = $props();

	const key = $derived(`${source.sourceType}:${source.sourceInstanceId}`);
	const toastKey = $derived(`admin:integrations:server:inbound-webhook:${key}`);
	const mediaRequestsFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.mediaRequestsEnabled
	);
	const reportedIssuesFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.reportedIssuesEnabled
	);
	const catalogSyncRequired = $derived(!mediaRequestsFeatureEnabled);
	const manualPresetTopics = $derived.by<InboundWebhookTopic[]>(() => {
		const topics: InboundWebhookTopic[] = [];
		if (mediaRequestsFeatureEnabled) topics.push('media_requests');
		if (reportedIssuesFeatureEnabled && mediaRequestsFeatureEnabled) topics.push('reported_issues');
		return topics.length > 0 ? topics : ['library_catalog'];
	});
	const notificationsSettingsHref = $derived.by(() => {
		const raw = source.externalUrl?.trim();
		if (!raw) return null;
		try {
			const parsed = new URL(raw);
			if ((parsed.protocol !== 'http:' && parsed.protocol !== 'https:') || parsed.username || parsed.password) {
				return null;
			}
			const basePath = parsed.pathname.replace(/\/+$/, '');
			return `${parsed.origin}${basePath}/admin/settings/notifications`;
		} catch {
			return null;
		}
	});
	const copyFeedback = createClipboardFeedback<'url'>();

	const defaultOrigin =
		typeof window !== 'undefined' && window.location?.origin ? window.location.origin : '';
	const initialSafeOrigin = defaultOrigin.toLowerCase().startsWith('https://')
		? defaultOrigin
		: '';

	let miruBaseUrl = $state(initialSafeOrigin);
	let includeLibraryCatalog = $state(false);
	let reconfiguring = $state(false);

	$effect(() => {
		if (catalogSyncRequired && !includeLibraryCatalog) {
			includeLibraryCatalog = true;
		}
	});

	let configuring = $state(false);
	let testing = $state(false);
	let rotating = $state(false);
	let removing = $state(false);
	let actionError = $state<string | null>(null);
	let urlError = $state<string | null>(null);
	let lastTestResult = $state<RemoteWebhookTestResultDto | null>(null);
	let lastTestError = $state<string | null>(null);

	let baseUrlInputEl = $state<HTMLInputElement | null>(null);
	let setupGuideScrollEl = $state<HTMLDivElement | null>(null);
	let advancedOpen = $state(false);

	onDestroy(() => {
		copyFeedback.dispose();
		toastsStore.dismissByDedupeKey(toastKey, { onlyErrors: true });
	});

	const statusQuery = createMiruQuery<ServerInboundWebhookStatusResponse>(() => ({
		key: queryKeys.adminServerInboundWebhook(source.sourceType, source.sourceInstanceId),
		cache: false,
		fallbackError: 'Could not load inbound webhook status.',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook', {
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
	const managedRemotely = $derived(status?.managedRemotely === true);
	const supportsAutoConfig = $derived(status?.supportsAutoConfig === true);
	const requiresHttpsUrl = $derived(status?.requiresHttpsUrl ?? true);
	const encryptionKeyConfigured = $derived(status?.encryptionKeyConfigured ?? true);
	const effectiveScopedReadOnlyKey = $derived(
		status?.scopedReadOnlyKey === true || isScopedReadOnlyKey
	);
	const anyBusy = $derived(configuring || testing || rotating || removing);
	const displayedAlert = $derived(actionError ?? copyFeedback.error);
	const hmacKeyMissingOnExisting = $derived(
		Boolean(endpoint && endpoint.authMode === 'hmac_sha256' && !encryptionKeyConfigured)
	);

	const fullReceiverUrl = $derived(
		endpoint
			? composeInboundReceiverUrl(endpoint.receiverPath, endpoint.receiverBaseUrl ?? undefined)
			: ''
	);
	const formattedLastEvent = $derived(formatInboundEventLabel(endpoint?.lastEventLabel));
	const isBrowserOriginHttp = $derived(
		requiresHttpsUrl && defaultOrigin.toLowerCase().startsWith('http://')
	);
	const keySwitchAction = $derived(onReconnectServer ?? onOpenServers);
	const keySwitchLabel = $derived(onReconnectServer ? 'Switch API Key' : 'Open Servers');

	function dismissDisplayedAlert() {
		actionError = null;
		copyFeedback.clear();
	}

	function dismissTestBanner() {
		lastTestResult = null;
		lastTestError = null;
	}

	async function startReconfigure() {
		if (!endpoint || anyBusy) return;
		actionError = null;
		urlError = null;
		miruBaseUrl = endpoint.receiverBaseUrl ?? initialSafeOrigin;
		includeLibraryCatalog =
			catalogSyncRequired || endpoint.allowedTopics.includes('library_catalog');
		reconfiguring = true;
		await tick();
		baseUrlInputEl?.focus();
	}

	function cancelReconfigure() {
		if (configuring) return;
		reconfiguring = false;
		advancedOpen = false;
		urlError = null;
		actionError = null;
	}

	function validateMiruUrl(raw: string): string | null {
		const trimmed = raw.trim();
		if (!trimmed) {
			return `Enter the ${requiresHttpsUrl ? 'HTTPS ' : ''}URL ${source.displayName} can use to reach Miru (for example, https://miru.example.com).`;
		}
		if (trimmed.includes('?') || trimmed.includes('#')) {
			return 'URL must not include a query string or fragment.';
		}
		try {
			const parsed = new URL(trimmed);
			if (requiresHttpsUrl && parsed.protocol !== 'https:') {
				return `${source.displayName} requires an https:// URL for webhook destinations.`;
			}
			if (!requiresHttpsUrl && parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
				return 'URL must start with http:// or https://.';
			}
			if (!parsed.hostname || parsed.username || parsed.password) {
				return 'URL must include a valid host without embedded credentials.';
			}
		} catch {
			return 'Enter a valid URL (for example, https://miru.example.com).';
		}
		return null;
	}

	async function handleAutoConfigureOrReconfigure(e: SubmitEvent) {
		e.preventDefault();
		if (anyBusy) return;
		actionError = null;
		urlError = null;
		lastTestResult = null;
		lastTestError = null;

		const validation = validateMiruUrl(miruBaseUrl);
		if (validation) {
			urlError = validation;
			baseUrlInputEl?.focus();
			return;
		}
		if (!encryptionKeyConfigured) {
			actionError =
				'Set MIRU_ENCRYPTION_KEY (at least 32 characters) before auto-configuring HMAC webhooks.';
			return;
		}

		const isUpdate = reconfiguring && Boolean(endpoint);
		configuring = true;
		try {
			const body = {
				miruBaseUrl: miruBaseUrl.trim(),
				includeLibraryCatalog,
				sendTest: true
			};
			const params = {
				path: {
					sourceType: source.sourceType,
					sourceInstanceId: source.sourceInstanceId
				}
			};
			const res = unwrap(
				isUpdate
					? await api.PUT(
							'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook',
							{ params, body }
						)
					: await api.POST(
							'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/auto-configure',
							{ params, body }
						)
			);
			reconfiguring = false;
			advancedOpen = false;
			lastTestResult = res.testResult ?? null;
			lastTestError = res.testError ?? null;
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: res.endpoint,
							managedRemotely: Boolean(res.endpoint.externalWebhookId)
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			toastsStore.push({
				variant: 'compact',
				tone: res.testResult?.ok === false || res.testError ? 'warning' : 'success',
				title:
					res.testResult?.ok === false || res.testError
						? isUpdate
							? `Webhook updated in ${source.displayName}, but test failed`
							: `Webhook created in ${source.displayName}, but test failed`
						: isUpdate
							? `Updated webhook in ${source.displayName}`
							: `Auto-configured webhook in ${source.displayName}`,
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
				actionError = isUpdate
					? `Could not update webhook in ${source.displayName}.`
					: `Could not auto-configure webhook in ${source.displayName}.`;
			}
		} finally {
			configuring = false;
		}
	}

	async function handleTestWebhook() {
		if (anyBusy || !managedRemotely) return;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		testing = true;
		try {
			const res = unwrap(
				await api.POST(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/test',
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
			lastTestResult = res.testResult;
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: res.endpoint
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
		} catch (err) {
			actionError =
				err instanceof MiruApiError
					? err.detail
					: `Could not trigger a test webhook from ${source.displayName}.`;
		} finally {
			testing = false;
		}
	}

	async function handleRotateSecret(): Promise<string | null> {
		if (anyBusy || !managedRemotely) return null;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		rotating = true;
		try {
			const updated = unwrap(
				await api.POST(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/rotate-secret',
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
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: updated
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: `Rotated signing secret in ${source.displayName} & Miru`,
				dedupeKey: toastKey,
				notifyInBackground: false
			});
			return null;
		} catch (err) {
			return err instanceof MiruApiError
				? err.detail
				: `Could not rotate signing secret for ${source.displayName}.`;
		} finally {
			rotating = false;
		}
	}

	async function handleRemove(): Promise<string | null> {
		if (anyBusy || !endpoint) return null;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		removing = true;
		try {
			const res = unwrap(
				await api.DELETE(
					'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook',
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
			reconfiguring = false;
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: undefined,
							managedRemotely: false
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			toastsStore.push({
				variant: 'compact',
				tone: res.remoteCleanupWarning ? 'warning' : 'success',
				title: res.remoteCleanupWarning
					? 'Webhook removed from Miru (check upstream)'
					: `Removed inbound webhook from ${source.displayName} & Miru`,
				detail: res.remoteCleanupWarning ?? undefined,
				dedupeKey: toastKey,
				notifyInBackground: false
			});
			return null;
		} catch (err) {
			return err instanceof MiruApiError
				? err.detail
				: `Could not remove inbound webhook for ${source.displayName}.`;
		} finally {
			removing = false;
		}
	}
</script>

{#snippet notificationsSettingsLink()}
	{#if notificationsSettingsHref}
		<a
			href={notificationsSettingsHref}
			target="_blank"
			rel="noopener noreferrer"
			class="inline-flex items-center gap-0.5 rounded-sm font-medium text-accent-hi underline underline-offset-2 hover:text-accent focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			<span>Settings → Notifications</span>
			<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
			<span class="sr-only"> (opens in a new tab)</span>
		</a>
	{:else}
		<code class="font-mono text-fg-primary">/admin/settings/notifications</code>
	{/if}
{/snippet}

<div
	class={cn('flex flex-col gap-3', !embeddedInConnectFlow && 'border-t border-border pt-3.5')}
	data-testid="server-inbound-webhook-section"
>
	<span role="status" aria-live="polite" class="sr-only">
		{copyFeedback.announcement}
	</span>

	<div class="flex flex-col gap-2 sm:flex-row sm:items-start sm:justify-between sm:gap-3">
		<div class="min-w-0 flex-1">
			<div class="flex min-w-0 flex-wrap items-center gap-1.5">
				<Zap class="h-3.5 w-3.5 shrink-0 text-fg-secondary" aria-hidden="true" />
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Instant Sync Webhook
				</span>
				{#if endpoint}
					<StatusBadge tone={endpoint.enabled ? 'success' : 'neutral'}>
						{endpoint.enabled ? 'Enabled' : 'Disabled'}
					</StatusBadge>
					{#if managedRemotely}
						<Tag tone="primary">Auto-configured</Tag>
					{/if}
				{:else if embeddedInConnectFlow}
					<Tag tone="neutral">Optional</Tag>
				{/if}
			</div>
			<p
				data-testid="server-webhook-subtitle"
				class="mt-1 text-xs leading-relaxed text-fg-muted text-pretty"
			>
				{#if status && !status.supportsAutoConfig}
					Triggers immediate {source.displayName} syncs when server events change.
				{:else if mediaRequestsFeatureEnabled}
					Instant media request updates via {source.displayName}’s Server Notification Channel.
				{:else}
					Instant library catalog sync via {source.displayName}’s Server Notification Channel.
				{/if}
			</p>
		</div>
		<div class="-my-1.5 flex shrink-0 flex-wrap items-center gap-x-3 gap-y-0 sm:my-0 sm:gap-y-1 sm:pt-0.5">
			<Popover
				side="bottom"
				align="end"
				ariaLabel="Instant Sync Webhook setup guide"
				testId="server-webhook-setup-guide-popover"
				class="w-[min(32rem,calc(100vw-1.5rem))] p-0"
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						data-testid="server-webhook-setup-guide-trigger"
						class="inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading text-xs font-semibold text-fg-muted transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
					>
						<CircleHelp class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Setup guide</span>
					</button>
				{/snippet}
				<div class="relative overflow-hidden rounded-[inherit]">
					<div
						bind:this={setupGuideScrollEl}
						data-testid="server-webhook-setup-guide-scroll"
						class="miru-overlay-scroll flex max-h-[min(calc(var(--bits-popover-content-available-height,36rem)_-_2px),75dvh,36rem)] flex-col gap-3 overflow-y-auto overscroll-contain p-4 text-xs"
					>
						<div class="flex flex-col gap-1">
							<p class="font-heading text-xs font-semibold text-fg-primary">
								Instant Sync Webhook setup
							</p>
							<p class="leading-relaxed text-fg-muted text-pretty">
								{#if mediaRequestsFeatureEnabled}
									Connects {source.displayName}’s Server Notification Channel (<code class="font-mono text-fg-secondary">silo_v1</code>) so new and updated <strong class="font-semibold text-fg-primary">media requests</strong> sync immediately.
								{:else}
									Connects {source.displayName}’s Server Notification Channel (<code class="font-mono text-fg-secondary">silo_v1</code>) so server events sync immediately.
								{/if}
							</p>
						</div>

						<ol class="list-decimal space-y-2 pl-4 leading-relaxed text-fg-secondary">
							<li>
								<strong class="font-semibold text-fg-primary">HTTPS URL required:</strong>
								{source.displayName} strictly requires an <code class="font-mono text-fg-primary">https://</code> destination URL — plain <code class="font-mono text-fg-primary">http://</code> is rejected even on private networks.
							</li>
							<li>
								<strong class="font-semibold text-fg-primary">Private / LAN / Homelab Miru:</strong>
								Open {@render notificationsSettingsLink()} in {source.displayName} → <strong class="font-semibold text-fg-primary">Personal webhooks → Advanced</strong> and enable <strong class="font-semibold text-fg-primary">Allow webhooks to private addresses</strong> (applies to server channels too).
							</li>
							<li>
								<strong class="font-semibold text-fg-primary">Click Auto-configure:</strong>
								Requires <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) and an unscoped admin API key.
							</li>
						</ol>

						{#if reportedIssuesFeatureEnabled}
							<p class="border-t border-border/70 pt-2.5 leading-relaxed text-fg-muted text-pretty">
								<strong class="font-semibold text-fg-secondary">Want instant reported issues?</strong>
								Install and pair the <strong class="font-semibold text-fg-secondary">Miru Companion Plugin</strong> ({#if embeddedInConnectFlow}under Admin → Integrations{:else}above{/if}) for instant issues, two-way triage and replies, and live catalog/session push.
							</p>
						{/if}
					</div>
					<OverlayScrollbar target={setupGuideScrollEl} alwaysVisible />
				</div>
			</Popover>
			{#if onOpenInboundWebhooks && !embeddedInConnectFlow}
				<button
					type="button"
					onclick={() =>
						onOpenInboundWebhooks(
							endpoint
								? undefined
								: {
										presetClassifier: status?.classifierKey ?? source.sourceType,
										presetHmacScheme: 'silo_v1',
										presetTopics: manualPresetTopics
									}
						)}
					class="inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading text-xs font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
				>
					<ArrowDownLeft class="h-3 w-3" aria-hidden="true" />
					<span>{endpoint ? 'View receipts' : 'Manual setup in Webhooks'}</span>
				</button>
			{/if}
		</div>
	</div>

	{#if loading && !status}
		<div role="status" aria-busy="true" class="flex flex-col gap-2">
			<span class="sr-only">Loading webhook auto-configuration status…</span>
			<Skeleton tone="muted" rounded="lg" class="h-12 w-full" />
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
				data-testid="server-webhook-action-error"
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

		{#if lastTestResult}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="status"
				data-testid="server-webhook-test-result"
				class={cn(
					'flex items-start justify-between gap-2 rounded-lg px-3 py-2.5 text-xs',
					lastTestResult.ok ? 'bg-success-soft text-success' : 'bg-warning-soft text-warning'
				)}
			>
				<div class="flex min-w-0 items-start gap-2">
					{#if lastTestResult.ok}
						<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{:else}
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{/if}
					<p class="min-w-0 leading-relaxed break-words">
						{#if lastTestResult.ok}
							Test delivery from {source.displayName} succeeded
							{#if lastTestResult.httpStatus}
								(HTTP {lastTestResult.httpStatus}{#if lastTestResult.durationMs != null} · {lastTestResult.durationMs} ms{/if})
							{/if}.
						{:else}
							Test delivery from {source.displayName} failed
							{#if lastTestResult.httpStatus}(HTTP {lastTestResult.httpStatus}){/if}
							{#if lastTestResult.message}: {lastTestResult.message}{/if}. Check that {source.displayName} can reach Miru at that HTTPS URL.
						{/if}
					</p>
				</div>
				<button
					type="button"
					aria-label="Dismiss test result"
					onclick={dismissTestBanner}
					class="-m-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md opacity-80 transition-opacity hover:opacity-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-m-0.5 sm:h-6 sm:w-6"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{:else if lastTestError}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="status"
				class="flex items-start justify-between gap-2 rounded-lg bg-warning-soft px-3 py-2.5 text-xs text-warning"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<p class="min-w-0 leading-relaxed break-words">
						Webhook was configured, but the initial test request could not complete: {lastTestError}
					</p>
				</div>
				<button
					type="button"
					aria-label="Dismiss test warning"
					onclick={dismissTestBanner}
					class="-m-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md opacity-80 transition-opacity hover:opacity-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-m-0.5 sm:h-6 sm:w-6"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/if}

		{#if syncPaused && !embeddedInConnectFlow}
			<p
				role="note"
				data-testid="server-webhook-sync-paused-note"
				class="text-xs text-fg-muted text-pretty"
			>
				{#if endpoint}
					Requests and issues sync are paused above — incoming webhook events for paused domains will be ignored until re-enabled.
				{:else}
					Requests and issues sync are currently paused above. You can still configure a webhook now; incoming events will trigger syncs once enabled.
				{/if}
			</p>
		{/if}

		{#if endpoint && !reconfiguring}
			<div class="flex flex-col gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3">
				<div class="flex flex-wrap items-center gap-1.5 text-xs">
					<Tag tone="neutral">{formatInboundAuthBadge(endpoint)}</Tag>
					{#each endpoint.allowedTopics as topic (topic)}
						<Tag tone="neutral">{INBOUND_TOPIC_LABELS[topic] ?? topic}</Tag>
					{/each}
					<span class="text-fg-muted">
						· Secret <code class="font-mono text-fg-secondary">{endpoint.secretPrefix}…</code>
					</span>
				</div>

				<div class="flex items-center gap-2 rounded-lg bg-canvas/80 p-1.5 pl-2.5">
					<code
						data-testid="server-webhook-receiver-url"
						title={fullReceiverUrl}
						class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary select-all"
					>
						{fullReceiverUrl}
					</code>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() =>
							void copyFeedback.copy(
								'url',
								fullReceiverUrl,
								'Copied inbound webhook URL to clipboard.',
								'Could not copy URL to clipboard.'
							)}
						class="min-h-11 shrink-0 bg-surface sm:h-7 sm:min-h-7 sm:px-2"
					>
						{#if copyFeedback.copiedKey === 'url'}
							<Check class="h-3 w-3 text-success" aria-hidden="true" />
							<span class="text-success">Copied</span>
						{:else}
							<Copy class="h-3 w-3" aria-hidden="true" />
							<span>Copy URL</span>
						{/if}
					</Button>
				</div>

				{#if hmacKeyMissingOnExisting}
					<p
						role="note"
						class="flex items-start gap-1.5 text-xs text-warning text-pretty"
					>
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span>
							Incoming HMAC deliveries return HTTP 401 and secret rotation is disabled until
							<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) is configured.
						</span>
					</p>
				{/if}

				<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5 text-xs">
					<span class="text-fg-muted">
						{#if endpoint.lastReceivedAtMs}
							Last received <Timestamp at={endpoint.lastReceivedAtMs} />
							{#if formattedLastEvent}
								· <span class="text-fg-secondary">{formattedLastEvent}</span>
							{/if}
						{:else}
							No deliveries received yet
						{/if}
					</span>

					<div class="flex flex-wrap items-center gap-1.5">
						{#if managedRemotely}
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={anyBusy}
								onclick={() => void handleTestWebhook()}
								class="min-h-11 bg-surface sm:min-h-8"
							>
								{#if testing}
									<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
									<span>Testing…</span>
								{:else}
									<Send class="h-3.5 w-3.5" aria-hidden="true" />
									<span>Send test</span>
								{/if}
							</Button>
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={anyBusy || !encryptionKeyConfigured}
								title={!encryptionKeyConfigured
									? 'Set MIRU_ENCRYPTION_KEY (>= 32 chars) to reconfigure HMAC webhooks.'
									: undefined}
								onclick={() => void startReconfigure()}
								class="min-h-11 bg-surface sm:min-h-8"
							>
								<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Edit</span>
							</Button>
							<span
								title={!encryptionKeyConfigured
									? 'Set MIRU_ENCRYPTION_KEY (>= 32 chars) to rotate HMAC signing secrets.'
									: undefined}
							>
								<ConfirmDestructiveButton
									id={`rotate-server-webhook-${key}`}
									title={`Rotate ${source.displayName} webhook secret?`}
									target={`${endpoint.secretPrefix}…`}
									description={`Generates a new HMAC signing secret in ${source.displayName} and updates Miru immediately. The previous secret is revoked right away.`}
									confirmLabel="Rotate secret"
									busyLabel="Rotating…"
									quiet
									disabled={anyBusy || !encryptionKeyConfigured}
									onconfirm={handleRotateSecret}
									class="min-h-11 bg-surface sm:min-h-8"
								>
									<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
									<span>Rotate secret</span>
								</ConfirmDestructiveButton>
							</span>
						{/if}
						<ConfirmDestructiveButton
							id={`remove-server-webhook-${key}`}
							title={`Remove ${source.displayName} inbound webhook?`}
							description={managedRemotely
								? `Deletes the server notification channel in ${source.displayName} and removes this inbound webhook endpoint from Miru. Scheduled syncs will continue running.`
								: 'Removes this inbound webhook endpoint from Miru. Scheduled syncs will continue running.'}
							confirmLabel="Remove webhook"
							busyLabel="Removing…"
							quiet
							disabled={anyBusy}
							onconfirm={handleRemove}
							class="min-h-11 sm:min-h-8"
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Remove</span>
						</ConfirmDestructiveButton>
					</div>
				</div>
			</div>
		{:else if !supportsAutoConfig}
			<p class="text-xs text-fg-muted text-pretty">
				Configure a receiver endpoint in Admin → Webhooks to trigger immediate {source.displayName} syncs when requests or issues change.
			</p>
		{:else if !encryptionKeyConfigured}
			<div
				role="note"
				data-testid="server-webhook-encryption-warning"
				class="flex items-start gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
				<p class="min-w-0 leading-relaxed text-pretty">
					Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) to
					enable one-click webhook setup. {source.displayName} signs deliveries with HMAC-SHA256,
					which requires storing the signing secret encrypted at rest.
				</p>
			</div>
		{:else if effectiveScopedReadOnlyKey}
			{#if parentShowsScopedKeyCallout}
				<p
					role="note"
					data-testid="server-webhook-scoped-key-notice"
					class="text-xs leading-relaxed text-fg-muted text-pretty"
				>
					One-click auto-configuration requires an unscoped admin API key (see notice above), or configure a manual webhook in Webhooks.
				</p>
			{:else}
				<div
					role="note"
					data-testid="server-webhook-scoped-key-notice"
					class="flex flex-col gap-2 rounded-lg bg-elevated/60 px-3.5 py-3 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between"
				>
					<div class="flex min-w-0 items-start gap-2">
						<KeyRound class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						<p class="min-w-0 leading-relaxed text-pretty">
							One-click webhook auto-configuration requires an unscoped {source.displayName} admin API key. Switch keys in Servers, or create a manual webhook in Admin → Webhooks.
						</p>
					</div>
					{#if keySwitchAction}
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
			{/if}
		{:else}
			<form
				novalidate
				onsubmit={handleAutoConfigureOrReconfigure}
				data-testid="server-webhook-autoconfig-form"
				class="flex flex-col gap-3 rounded-lg bg-elevated/60 px-3.5 py-3"
			>
				<p class="text-xs leading-relaxed text-fg-muted text-pretty">
					{#if reconfiguring}
						Updates the webhook URL or topics in {source.displayName}. Miru creates the new channel before removing the old one.
					{:else if embeddedInConnectFlow}
						{#if mediaRequestsFeatureEnabled}
							Optional — configure now for instant media request updates, or set up webhooks and the companion plugin later in Admin → Integrations.
						{:else}
							Optional — configure now for instant library catalog updates, or set up webhooks and the companion plugin later in Admin → Integrations.
						{/if}
					{:else}
						Creates a Server Notification Channel in {source.displayName} and runs a delivery check automatically.
					{/if}
				</p>

				<div class="flex flex-col gap-1.5 text-xs">
					<label
						for={`srv-webhook-base-url-${key}`}
						class="font-heading font-semibold text-fg-primary"
					>
						Miru Webhook Base URL
					</label>
					<input
						bind:this={baseUrlInputEl}
						id={`srv-webhook-base-url-${key}`}
						type="url"
						bind:value={miruBaseUrl}
						disabled={anyBusy}
						placeholder="https://miru.example.com"
						aria-invalid={urlError ? 'true' : undefined}
						aria-describedby={urlError
							? `srv-webhook-url-error-${key} srv-webhook-url-help-${key}`
							: `srv-webhook-url-help-${key}`}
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
						<p id={`srv-webhook-url-error-${key}`} role="alert" class="text-xs text-danger">
							{urlError}
						</p>
					{/if}
					<p id={`srv-webhook-url-help-${key}`} class="text-xs leading-relaxed text-fg-muted text-pretty">
						{#if isBrowserOriginHttp}
							<span class="font-medium text-warning">HTTPS required:</span>
							enter the <code class="font-mono text-fg-secondary">https://</code> address {source.displayName} will call ({source.displayName} requires HTTPS).
						{:else}
							Must use <code class="font-mono text-fg-secondary">https://</code> ({source.displayName} requires HTTPS).
						{/if}
						{' '}On a private network, enable
						<span class="font-medium text-fg-secondary">Allow webhooks to private addresses</span>
						in {source.displayName} under {@render notificationsSettingsLink()} (Personal webhooks → Advanced).
					</p>
				</div>

				<div class="border-t border-border/70 pt-2.5 text-xs">
					<button
						type="button"
						aria-expanded={advancedOpen}
						aria-controls={`srv-webhook-advanced-panel-${key}`}
						onclick={() => (advancedOpen = !advancedOpen)}
						class="inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
					>
						<ChevronRight
							class={cn(
								'h-3.5 w-3.5 shrink-0 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								advancedOpen && 'rotate-90 text-fg-primary'
							)}
							aria-hidden="true"
						/>
						<span>Advanced options</span>
					</button>
					{#if advancedOpen}
						<div
							id={`srv-webhook-advanced-panel-${key}`}
							transition:modalBanner={{ duration: 220, slideY: 0 }}
							class="pt-2.5"
						>
							<div class="flex items-center justify-between gap-3">
								<div class="min-w-0">
									<label
										for={`srv-webhook-catalog-${key}`}
										id={`srv-webhook-catalog-label-${key}`}
										class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary"
									>
										Also trigger library catalog sync
									</label>
									<p
										id={`srv-webhook-catalog-desc-${key}`}
										class="mt-0.5 text-xs text-fg-muted text-pretty"
									>
										{#if catalogSyncRequired}
											Required while media requests are disabled so {source.displayName}’s notification channel subscribes to catalog events.
										{:else}
											Only needed if live WebSocket catalog updates are disabled for {source.displayName}.
										{/if}
									</p>
								</div>
								<Switch
									id={`srv-webhook-catalog-${key}`}
									bind:checked={includeLibraryCatalog}
									disabled={anyBusy || catalogSyncRequired}
									size="sm"
									aria-labelledby={`srv-webhook-catalog-label-${key}`}
									aria-describedby={`srv-webhook-catalog-desc-${key}`}
								/>
							</div>
						</div>
					{/if}
				</div>

				<div class="flex flex-wrap items-center justify-end gap-2 pt-0.5">
					{#if reconfiguring}
						<Button
							type="button"
							variant="ghost"
							size="sm"
							disabled={anyBusy}
							onclick={cancelReconfigure}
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
						{#if configuring}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>{reconfiguring ? 'Updating…' : 'Configuring…'}</span>
						{:else}
							<Zap class="h-3.5 w-3.5" aria-hidden="true" />
							<span>{reconfiguring ? 'Save & update webhook' : `Auto-configure in ${source.displayName}`}</span>
						{/if}
					</Button>
				</div>
			</form>
		{/if}
	{/if}
</div>
