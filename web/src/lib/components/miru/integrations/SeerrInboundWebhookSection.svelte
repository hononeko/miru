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
		SeerrInboundWebhookStatusResponse,
		SeerrWebhookTestResultDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import {
		composeInboundReceiverUrl,
		formatInboundAuthBadge,
		formatInboundEventLabel,
		INBOUND_TOPIC_LABELS,
		splitCompactInboundReceiverUrl,
		type InboundWebhookComposerPreset
	} from '$components/miru/inboundWebhookCatalog';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';
	import { modalBanner, prefersReducedMotion } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	const SEERR_WEBHOOK_JSON_TEMPLATE =
		'{"notification_type":"{{notification_type}}","event":"{{event}}","subject":"{{subject}}"}';
	const SEERR_WEBHOOK_TOAST_KEY = 'admin:integrations:seerr:inbound-webhook';
	const MAX_MIRU_BASE_URL_LENGTH = 512;

	interface Props {
		externalUrl?: string | null;
		syncPaused?: boolean;
		hasUnsavedParentChanges?: boolean;
		onOpenInboundWebhooks?: (options?: InboundWebhookComposerPreset) => void;
	}

	let {
		externalUrl = null,
		syncPaused = false,
		hasUnsavedParentChanges = false,
		onOpenInboundWebhooks
	}: Props = $props();

	const copyFeedback = createClipboardFeedback<'url' | 'template'>();

	const seerrWebhookSettingsHref = $derived.by(() => {
		const raw = externalUrl?.trim();
		if (!raw) return null;
		try {
			const parsed = new URL(raw);
			if (
				(parsed.protocol !== 'http:' && parsed.protocol !== 'https:') ||
				parsed.username ||
				parsed.password
			) {
				return null;
			}
			const basePath = parsed.pathname.replace(/\/+$/, '');
			return `${parsed.origin}${basePath}/settings/notifications/webhook`;
		} catch {
			return null;
		}
	});

	const defaultOrigin =
		typeof window !== 'undefined' &&
		window.location?.origin &&
		/^https?:\/\//i.test(window.location.origin)
			? window.location.origin
			: '';

	let miruBaseUrl = $state(defaultOrigin);
	let overwriteExisting = $state(false);
	let conflictRequiresOverwrite = $state(false);
	let reconfiguring = $state(false);
	let setupGuideOpen = $state(false);
	let manualGuideOpen = $state(false);

	let configuring = $state(false);
	let syncingTopics = $state(false);
	let testing = $state(false);
	let rotating = $state(false);
	let removing = $state(false);
	let actionError = $state<string | null>(null);
	let urlError = $state<string | null>(null);
	let overwriteError = $state<string | null>(null);
	let lastTestResult = $state<SeerrWebhookTestResultDto | null>(null);
	let lastTestError = $state<string | null>(null);
	let statusAnnouncement = $state('');

	let headingEl = $state<HTMLHeadingElement | null>(null);
	let editBtnEl = $state<HTMLButtonElement | null>(null);
	let baseUrlInputEl = $state<HTMLInputElement | null>(null);
	let overwriteCheckboxEl = $state<HTMLInputElement | null>(null);
	let setupGuideScrollEl = $state<HTMLDivElement | null>(null);

	function revealExpandedManualGuide() {
		if (!setupGuideScrollEl) return;
		if (setupGuideScrollEl.scrollHeight <= setupGuideScrollEl.clientHeight + 1) return;
		setupGuideScrollEl.scrollTo({
			top: setupGuideScrollEl.scrollHeight,
			behavior: prefersReducedMotion() ? 'auto' : 'smooth'
		});
	}

	function handleSetupGuideOpenChange(next: boolean) {
		setupGuideOpen = next;
		if (next) {
			manualGuideOpen = false;
		}
	}

	onDestroy(() => {
		copyFeedback.dispose();
		toastsStore.dismissByDedupeKey(SEERR_WEBHOOK_TOAST_KEY, { onlyErrors: true });
	});

	const statusQuery = createMiruQuery<SeerrInboundWebhookStatusResponse>(() => ({
		key: queryKeys.adminSeerrInboundWebhook(),
		cache: false,
		fallbackError: 'Could not load Seerr inbound webhook status.',
		fetcher: (signal) =>
			api.GET('/api/v1/admin/integrations/seerr/inbound-webhook', { signal }).then(unwrap)
	}));

	const status = $derived(statusQuery.data ?? null);
	const loading = $derived(statusQuery.loading);
	const fetching = $derived(statusQuery.fetching);
	const loadError = $derived(statusQuery.error);
	const endpoint = $derived(status?.endpoint ?? null);
	const managedRemotely = $derived(status?.managedRemotely === true);
	const remoteDrifted = $derived(Boolean(endpoint && status?.remoteMatchesMiru === false));
	const endpointDisabled = $derived(Boolean(endpoint && !endpoint.enabled));
	const remoteTargetBusy = $derived(
		Boolean(
			conflictRequiresOverwrite ||
				(status?.remoteEnabled === true &&
					status?.remoteConfigured === true &&
					status?.remoteMatchesMiru === false)
		)
	);
	const envRequestsEnabled = $derived(capabilitiesStore.mediaRequestsEnabled);
	const envIssuesEnabled = $derived(capabilitiesStore.reportedIssuesEnabled);
	const envFeaturesDisabled = $derived(!envRequestsEnabled && !envIssuesEnabled);
	const topicsOutOfSync = $derived(Boolean(endpoint && status?.topicsOutOfSync === true));
	const anyBusy = $derived(configuring || syncingTopics || testing || rotating || removing);
	const mutationsBlocked = $derived(anyBusy || hasUnsavedParentChanges || envFeaturesDisabled);
	const displayedAlert = $derived(actionError ?? copyFeedback.error);
	const showRemoteActions = $derived(managedRemotely && !remoteDrifted);
	const liveAnnouncement = $derived(copyFeedback.announcement || statusAnnouncement);

	const fullReceiverUrl = $derived(
		endpoint
			? composeInboundReceiverUrl(endpoint.receiverPath, endpoint.receiverBaseUrl ?? undefined)
			: ''
	);
	const compactMobileUrlParts = $derived(splitCompactInboundReceiverUrl(fullReceiverUrl));
	const formattedLastEvent = $derived(formatInboundEventLabel(endpoint?.lastEventLabel));

	const desiredTopics = $derived.by((): ReadonlyArray<InboundWebhookTopic> => {
		const topics: InboundWebhookTopic[] = [];
		if (envRequestsEnabled && status?.requestsEnabled !== false) topics.push('media_requests');
		if (envIssuesEnabled && status?.issuesEnabled !== false) topics.push('reported_issues');
		if (topics.length > 0) return topics;
		const envTopics: InboundWebhookTopic[] = [];
		if (envRequestsEnabled) envTopics.push('media_requests');
		if (envIssuesEnabled) envTopics.push('reported_issues');
		if (envTopics.length > 0) return envTopics;
		return endpoint?.allowedTopics ?? [];
	});

	function handleCopyUrlSelection(event: ClipboardEvent) {
		if (!event.clipboardData || !fullReceiverUrl) return;
		event.preventDefault();
		event.clipboardData.setData('text/plain', fullReceiverUrl);
	}

	function dismissDisplayedAlert() {
		actionError = null;
		copyFeedback.clear();
	}

	function dismissTestBanner() {
		lastTestResult = null;
		lastTestError = null;
		statusAnnouncement = '';
	}

	async function startReconfigure() {
		if (!endpoint || mutationsBlocked) return;
		actionError = null;
		urlError = null;
		overwriteError = null;
		overwriteExisting = false;
		conflictRequiresOverwrite = false;
		miruBaseUrl = endpoint.receiverBaseUrl ?? defaultOrigin;
		reconfiguring = true;
		await tick();
		baseUrlInputEl?.focus();
	}

	async function cancelReconfigure() {
		if (configuring) return;
		reconfiguring = false;
		overwriteExisting = false;
		conflictRequiresOverwrite = false;
		urlError = null;
		overwriteError = null;
		actionError = null;
		await tick();
		(editBtnEl ?? headingEl)?.focus();
	}

	function validateMiruUrl(raw: string): string | null {
		const trimmed = raw.trim();
		if (!trimmed) {
			return 'Enter the URL Seerr can use to reach Miru (for example, http://miru:8080 or https://miru.example.com).';
		}
		if (trimmed.length > MAX_MIRU_BASE_URL_LENGTH) {
			return `URL must be ${MAX_MIRU_BASE_URL_LENGTH} characters or fewer.`;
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

	function isOverwriteConflictError(err: MiruApiError): boolean {
		return (
			err.status === 409 &&
			!overwriteExisting &&
			(/already has an active webhook|overwrite/i.test(err.detail) ||
				Boolean(status?.remoteEnabled && status?.remoteConfigured && !status?.remoteMatchesMiru))
		);
	}

	async function handleSyncTopics() {
		if (mutationsBlocked || !endpoint) return;
		const existingBaseUrl = endpoint.receiverBaseUrl?.trim();
		if (!existingBaseUrl || remoteTargetBusy) {
			await startReconfigure();
			return;
		}
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		syncingTopics = true;
		try {
			const res = unwrap(
				await api.PUT('/api/v1/admin/integrations/seerr/inbound-webhook', {
					body: {
						miruBaseUrl: existingBaseUrl,
						overwriteExisting: false,
						sendTest: false
					}
				})
			);
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: res.endpoint,
							managedRemotely: true,
							remoteEnabled: true,
							remoteConfigured: true,
							remoteMatchesMiru: true,
							remoteProbeError: null,
							topicsOutOfSync: false
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			statusAnnouncement = 'Synced webhook topics with Seerr.';
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: 'Synced webhook topics with Seerr',
				dedupeKey: SEERR_WEBHOOK_TOAST_KEY,
				notifyInBackground: false
			});
		} catch (err) {
			if (err instanceof MiruApiError && err.status === 409) {
				void statusQuery.refetch();
			}
			actionError =
				err instanceof MiruApiError ? err.detail : 'Could not sync webhook topics with Seerr.';
		} finally {
			syncingTopics = false;
		}
	}

	async function handleAutoConfigureOrReconfigure(e: SubmitEvent) {
		e.preventDefault();
		if (mutationsBlocked) return;
		actionError = null;
		urlError = null;
		overwriteError = null;
		lastTestResult = null;
		lastTestError = null;

		const validation = validateMiruUrl(miruBaseUrl);
		if (validation) {
			urlError = validation;
			baseUrlInputEl?.focus();
			return;
		}
		if (remoteTargetBusy && !overwriteExisting) {
			overwriteError =
				'Confirm replacing Seerr’s existing webhook before continuing, or leave Seerr’s webhook unchanged and use scheduled syncs.';
			overwriteCheckboxEl?.focus();
			return;
		}

		const isUpdate = reconfiguring && Boolean(endpoint);
		let focusAfterDone: 'edit' | 'overwrite' | null = null;
		configuring = true;
		try {
			const body = {
				miruBaseUrl: miruBaseUrl.trim(),
				overwriteExisting,
				sendTest: true
			};
			const res = unwrap(
				isUpdate
					? await api.PUT('/api/v1/admin/integrations/seerr/inbound-webhook', { body })
					: await api.POST('/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure', {
							body
						})
			);
			reconfiguring = false;
			overwriteExisting = false;
			conflictRequiresOverwrite = false;
			lastTestResult = res.testResult ?? null;
			lastTestError = res.testError ?? null;
			if (res.testResult?.ok) {
				statusAnnouncement =
					res.testResult.message ?? 'Test notification delivered from Seerr.';
			}
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: res.endpoint,
							managedRemotely: true,
							remoteEnabled: true,
							remoteConfigured: true,
							remoteMatchesMiru: true,
							remoteProbeError: null,
							topicsOutOfSync: false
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
							? 'Webhook updated in Seerr, but test failed'
							: 'Webhook configured in Seerr, but test failed'
						: isUpdate
							? 'Updated webhook in Seerr'
							: 'Auto-configured webhook in Seerr',
				dedupeKey: SEERR_WEBHOOK_TOAST_KEY,
				notifyInBackground: false
			});
			focusAfterDone = 'edit';
		} catch (err) {
			if (err instanceof MiruApiError) {
				const fieldErr = err.fieldErrors?.miruBaseUrl;
				if (fieldErr) {
					urlError = fieldErr;
					baseUrlInputEl?.focus();
				} else if (isOverwriteConflictError(err)) {
					conflictRequiresOverwrite = true;
					overwriteError = err.detail;
					void statusQuery.refetch();
					focusAfterDone = 'overwrite';
				} else {
					if (err.status === 409) {
						void statusQuery.refetch();
					}
					actionError = err.detail;
				}
			} else {
				actionError = isUpdate
					? 'Could not update webhook in Seerr.'
					: 'Could not auto-configure webhook in Seerr.';
			}
		} finally {
			configuring = false;
		}
		if (focusAfterDone === 'edit') {
			await tick();
			(editBtnEl ?? headingEl)?.focus();
		} else if (focusAfterDone === 'overwrite') {
			await tick();
			overwriteCheckboxEl?.focus();
		}
	}

	async function handleTestWebhook() {
		if (mutationsBlocked || !showRemoteActions || endpointDisabled) return;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		testing = true;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/integrations/seerr/inbound-webhook/test')
			);
			lastTestResult = res.testResult;
			if (res.testResult.ok) {
				statusAnnouncement =
					res.testResult.message ?? 'Test notification delivered from Seerr.';
			}
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: res.endpoint,
							remoteProbeError: null
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
		} catch (err) {
			if (err instanceof MiruApiError && err.status === 409) {
				void statusQuery.refetch();
			}
			actionError =
				err instanceof MiruApiError
					? err.detail
					: 'Could not trigger a test webhook from Seerr.';
		} finally {
			testing = false;
		}
	}

	async function handleRotateSecret(): Promise<string | null> {
		if (mutationsBlocked || !showRemoteActions) return null;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		rotating = true;
		try {
			const updated = unwrap(
				await api.POST('/api/v1/admin/integrations/seerr/inbound-webhook/rotate-secret')
			);
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: updated,
							remoteProbeError: null
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: 'Rotated Bearer token in Seerr & Miru',
				dedupeKey: SEERR_WEBHOOK_TOAST_KEY,
				notifyInBackground: false
			});
			return null;
		} catch (err) {
			if (err instanceof MiruApiError && err.status === 409) {
				void statusQuery.refetch();
			}
			return err instanceof MiruApiError
				? err.detail
				: 'Could not rotate Bearer token for Seerr.';
		} finally {
			rotating = false;
		}
	}

	async function handleRemove(): Promise<string | null> {
		if (anyBusy || !endpoint) return null;
		actionError = null;
		lastTestResult = null;
		lastTestError = null;
		let removedOk = false;
		removing = true;
		try {
			const res = unwrap(
				await api.DELETE('/api/v1/admin/integrations/seerr/inbound-webhook')
			);
			reconfiguring = false;
			overwriteExisting = false;
			conflictRequiresOverwrite = false;
			statusQuery.setData((prev) =>
				prev
					? {
							...prev,
							endpoint: undefined,
							managedRemotely: false,
							remoteEnabled: prev.remoteMatchesMiru ? false : prev.remoteEnabled,
							remoteConfigured: prev.remoteMatchesMiru ? false : prev.remoteConfigured,
							remoteMatchesMiru: false,
							remoteProbeError: null,
							topicsOutOfSync: false
						}
					: prev
			);
			void invalidateMiruQueries('admin:webhooks:inbound');
			toastsStore.push({
				variant: 'compact',
				tone: res.remoteCleanupWarning ? 'warning' : 'success',
				title: res.remoteCleanupWarning
					? 'Webhook removed from Miru (check Seerr)'
					: 'Removed inbound webhook from Seerr & Miru',
				detail: res.remoteCleanupWarning ?? undefined,
				dedupeKey: SEERR_WEBHOOK_TOAST_KEY,
				notifyInBackground: false
			});
			removedOk = true;
		} catch (err) {
			return err instanceof MiruApiError
				? err.detail
				: 'Could not remove inbound webhook for Seerr.';
		} finally {
			removing = false;
		}
		if (removedOk) {
			await tick();
			(baseUrlInputEl ?? headingEl)?.focus();
		}
		return null;
	}
</script>

{#snippet seerrWebhookSettingsLink()}
	{#if seerrWebhookSettingsHref}
		<a
			href={seerrWebhookSettingsHref}
			target="_blank"
			rel="noopener noreferrer"
			class="inline-flex items-center gap-0.5 rounded-sm font-medium text-accent-hi underline underline-offset-2 hover:text-accent focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			<span>Settings → Notifications → Webhook</span>
			<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
			<span class="sr-only"> (opens in a new tab)</span>
		</a>
	{:else}
		<strong class="font-semibold text-fg-primary">Settings → Notifications → Webhook</strong>
	{/if}
{/snippet}

<div
	class="flex flex-col gap-3 border-t border-border pt-3.5"
	data-testid="seerr-inbound-webhook-section"
>
	<span role="status" aria-live="polite" class="sr-only">
		{liveAnnouncement}
	</span>

	<div class="flex flex-col gap-2 sm:flex-row sm:items-start sm:justify-between sm:gap-3">
		<div class="min-w-0 flex-1">
			<div class="flex min-w-0 flex-wrap items-center gap-1.5">
				<Zap class="h-3.5 w-3.5 shrink-0 text-fg-secondary" aria-hidden="true" />
				<h3
					bind:this={headingEl}
					id="seerr-inbound-webhook-heading"
					tabindex="-1"
					class="font-heading text-xs font-semibold text-fg-primary focus:outline-none"
				>
					Instant Sync Webhook
				</h3>
				{#if endpoint}
					<StatusBadge tone={endpoint.enabled ? 'success' : 'neutral'}>
						{endpoint.enabled ? 'Enabled' : 'Disabled'}
					</StatusBadge>
					{#if showRemoteActions}
						<Tag tone="primary">Auto-configured</Tag>
					{/if}
				{/if}
			</div>
			<p
				data-testid="seerr-webhook-subtitle"
				class="mt-1 text-xs leading-relaxed text-fg-muted text-pretty"
			>
				{#if envRequestsEnabled && envIssuesEnabled}
					Instant media request and reported issue updates via Seerr’s Webhook notification agent.
				{:else if envRequestsEnabled}
					Instant media request updates via Seerr’s Webhook notification agent.
				{:else if envIssuesEnabled}
					Instant reported issue updates via Seerr’s Webhook notification agent.
				{:else}
					Instant sync updates via Seerr’s Webhook notification agent.
				{/if}
			</p>
		</div>

		<div class="-my-1.5 flex shrink-0 flex-wrap items-center gap-x-3 gap-y-0 sm:my-0 sm:gap-y-1 sm:pt-0.5">
			<Popover
				open={setupGuideOpen}
				onOpenChange={handleSetupGuideOpenChange}
				side="bottom"
				align="end"
				ariaLabel="Seerr instant sync webhook setup guide"
				testId="seerr-webhook-setup-guide-popover"
				class="w-[min(32rem,calc(100vw-1.5rem))] p-0"
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						type="button"
						data-testid="seerr-webhook-setup-guide-trigger"
						class="inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading text-xs font-semibold text-fg-muted transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
					>
						<CircleHelp class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Setup guide</span>
					</button>
				{/snippet}
				<div class="relative overflow-hidden rounded-[inherit]">
					<div
						bind:this={setupGuideScrollEl}
						data-testid="seerr-webhook-setup-guide-scroll"
						class="miru-overlay-scroll flex max-h-[min(calc(var(--bits-popover-content-available-height,36rem)_-_2px),75dvh,36rem)] flex-col gap-3 overflow-y-auto overscroll-contain p-4 text-xs"
					>
						<div class="flex flex-col gap-1">
							<p class="font-heading text-xs font-semibold text-fg-primary">
								Seerr Instant Sync Webhook
							</p>
							<p class="leading-relaxed text-fg-muted text-pretty">
								Pushes lightweight wakeups from Seerr to Miru so new and updated requests or issues sync right away instead of waiting for scheduled polls.
							</p>
						</div>

						<ol class="list-decimal space-y-2 pl-4 leading-relaxed text-fg-secondary">
							<li>
								<strong class="font-semibold text-fg-primary">Internal or public URLs:</strong>
								Both <code class="font-mono text-fg-primary">http://</code> (LAN, Docker, Kubernetes) and <code class="font-mono text-fg-primary">https://</code> work as long as Seerr can reach that address.
							</li>
							<li>
								<strong class="font-semibold text-fg-primary">Works for UI-managed and env-managed Seerr:</strong>
								Authenticates with a hashed <code class="font-mono text-fg-primary">Authorization: Bearer</code> token (no <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> needed for the webhook).
							</li>
							<li>
								<strong class="font-semibold text-fg-primary">Single global webhook in Seerr:</strong>
								Seerr only supports one global Webhook agent ({@render seerrWebhookSettingsLink()}). If another service already uses it, Miru asks before overwriting.
							</li>
						</ol>

						<div class="border-t border-border/70 pt-2.5">
							<button
								type="button"
								aria-expanded={manualGuideOpen}
								aria-controls="seerr-webhook-manual-guide"
								data-testid="seerr-webhook-manual-guide-toggle"
								onclick={() => (manualGuideOpen = !manualGuideOpen)}
								class="inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
							>
								<ChevronRight
									class={cn(
										'h-3.5 w-3.5 shrink-0 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										manualGuideOpen && 'rotate-90 text-fg-primary'
									)}
									aria-hidden="true"
								/>
								<span>Manual setup</span>
							</button>

							{#if manualGuideOpen}
								<div
									id="seerr-webhook-manual-guide"
									transition:modalBanner={{ duration: 200, slideY: 0 }}
									onintroend={revealExpandedManualGuide}
									class="mt-2.5 flex flex-col gap-2.5 text-fg-secondary"
								>
									<ol class="list-decimal space-y-1.5 pl-4 leading-relaxed">
										<li>
											Open <strong class="font-semibold text-fg-primary">Admin → Webhooks → Inbound</strong> (or click <strong class="font-semibold text-fg-primary">Manual setup in Webhooks</strong> when unconfigured, which pre-selects <code class="font-mono text-fg-primary">Seerr</code> and <code class="font-mono text-fg-primary">Bearer Token</code>) and create the endpoint.
										</li>
										<li>
											In Seerr {@render seerrWebhookSettingsLink()}, paste the Receiver URL into <strong class="font-semibold text-fg-primary">Webhook URL</strong> and <code class="font-mono text-fg-primary">Bearer &lt;secret&gt;</code> into <strong class="font-semibold text-fg-primary">Authorization Header</strong>.
										</li>
										<li>
											Use the minimal JSON payload below (or Seerr’s default template), select your request/issue notification types, and save:
										</li>
									</ol>
									<div class="flex items-start gap-2 rounded-lg bg-canvas/80 p-2">
										<code class="min-w-0 flex-1 break-all font-mono text-xs leading-relaxed text-fg-secondary select-all">
											{SEERR_WEBHOOK_JSON_TEMPLATE}
										</code>
										<Button
											type="button"
											variant="outline"
											size="sm"
											aria-label={copyFeedback.copiedKey === 'template'
												? 'Copied Seerr JSON payload template'
												: 'Copy Seerr JSON payload template'}
											onclick={() =>
												void copyFeedback.copy(
													'template',
													SEERR_WEBHOOK_JSON_TEMPLATE,
													'Copied Seerr JSON payload template to clipboard.',
													'Could not copy JSON payload template.'
												)}
											class="min-h-11 shrink-0 bg-surface sm:h-7 sm:min-h-7 sm:px-2"
										>
											{#if copyFeedback.copiedKey === 'template'}
												<Check class="h-3 w-3 text-success" aria-hidden="true" />
												<span class="text-success">Copied</span>
											{:else}
												<Copy class="h-3 w-3" aria-hidden="true" />
												<span>Copy</span>
											{/if}
										</Button>
									</div>
								</div>
							{/if}
						</div>
					</div>
					<OverlayScrollbar target={setupGuideScrollEl} alwaysVisible />
				</div>
			</Popover>

			{#if onOpenInboundWebhooks && (endpoint || !envFeaturesDisabled)}
				<button
					type="button"
					onclick={() =>
						onOpenInboundWebhooks(
							endpoint
								? undefined
								: {
										presetClassifier: 'seerr',
										presetTopics: desiredTopics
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
			<span class="sr-only">Loading Seerr inbound webhook status…</span>
			<Skeleton tone="muted" rounded="lg" class="h-12 w-full" />
		</div>
	{:else if loadError && !status}
		<div
			role="alert"
			class="flex items-center justify-between gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
		>
			<span class="min-w-0 break-words">{loadError}</span>
			<Button
				type="button"
				variant="outline"
				size="sm"
				onclick={() => void statusQuery.refetch()}
				class="min-h-11 bg-surface sm:min-h-8"
			>
				Retry
			</Button>
		</div>
	{:else if status}
		{#if displayedAlert}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="alert"
				data-testid="seerr-webhook-action-error"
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
				role={lastTestResult.ok ? 'status' : 'alert'}
				data-testid="seerr-webhook-test-result"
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
							{lastTestResult.message ?? 'Test notification delivered from Seerr.'}
						{:else}
							Test delivery from Seerr failed{#if lastTestResult.message}: {lastTestResult.message}{/if}. Check that Seerr can reach Miru at that URL.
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
				role="alert"
				class="flex items-start justify-between gap-2 rounded-lg bg-warning-soft px-3 py-2.5 text-xs text-warning"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<p class="min-w-0 leading-relaxed break-words">
						Webhook was configured in Seerr, but the test delivery could not complete: {lastTestError}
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

		{#if hasUnsavedParentChanges}
			<p
				role="note"
				data-testid="seerr-webhook-unsaved-parent-note"
				class="rounded-lg border border-warning/35 bg-warning-soft/70 px-3 py-2 text-xs text-fg-secondary text-pretty"
			>
				Save your Seerr settings above before configuring or updating the webhook.
			</p>
		{/if}

		{#if status.remoteProbeError}
			<div
				role="note"
				data-testid="seerr-webhook-probe-error"
				class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warning/35 bg-warning-soft/70 px-3 py-2 text-xs text-fg-secondary"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
					<p class="min-w-0 leading-relaxed break-words">
						Could not check Seerr’s live webhook settings: {status.remoteProbeError}
					</p>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={fetching || anyBusy}
					onclick={() => void statusQuery.refetch()}
					class="min-h-11 bg-surface sm:min-h-7"
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', fetching && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					<span>{fetching ? 'Checking…' : 'Recheck'}</span>
				</Button>
			</div>
		{/if}

		{#if envFeaturesDisabled}
			<p
				role="note"
				data-testid="seerr-webhook-env-disabled-note"
				class="rounded-lg bg-elevated/60 px-3.5 py-2.5 text-xs text-fg-muted text-pretty"
			>
				{#if endpoint}
					Media requests and reported issues are both disabled in your deployment configuration (<code class="font-mono text-fg-secondary">ENABLE_MEDIA_REQUESTS=false</code>, <code class="font-mono text-fg-secondary">ENABLE_REPORTED_ISSUES=false</code>) — incoming Seerr events are ignored. You can still remove this webhook below.
				{:else}
					Enable at least one of <code class="font-mono text-fg-secondary">ENABLE_MEDIA_REQUESTS</code> or <code class="font-mono text-fg-secondary">ENABLE_REPORTED_ISSUES</code> in your deployment configuration to set up Seerr instant sync webhooks.
				{/if}
			</p>
		{:else if syncPaused && !hasUnsavedParentChanges}
			<p
				role="note"
				data-testid="seerr-webhook-sync-paused-note"
				class="text-xs text-fg-muted text-pretty"
			>
				{#if endpoint}
					{#if envRequestsEnabled && envIssuesEnabled}
						Requests and issues sync are paused above — incoming Seerr webhook events will be ignored until re-enabled.
					{:else if envRequestsEnabled}
						Requests sync is paused above — incoming Seerr webhook events will be ignored until re-enabled.
					{:else}
						Issues sync is paused above — incoming Seerr webhook events will be ignored until re-enabled.
					{/if}
				{:else}
					{#if envRequestsEnabled && envIssuesEnabled}
						Requests and issues sync are currently paused above. You can still configure a webhook now; incoming events will trigger syncs once enabled.
					{:else if envRequestsEnabled}
						Requests sync is currently paused above. You can still configure a webhook now; incoming events will trigger syncs once enabled.
					{:else}
						Issues sync is currently paused above. You can still configure a webhook now; incoming events will trigger syncs once enabled.
					{/if}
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
						data-testid="seerr-webhook-receiver-url"
						title={fullReceiverUrl}
						oncopy={handleCopyUrlSelection}
						class="block min-w-0 flex-1 overflow-hidden font-mono text-xs text-fg-secondary"
					>
						<span class="sr-only select-all sm:not-sr-only sm:block sm:truncate">{fullReceiverUrl}</span>
						<span aria-hidden="true" class="inline-flex w-full min-w-0 items-center select-none sm:hidden">
							{#if compactMobileUrlParts.tail}
								<span class="min-w-0 truncate">{compactMobileUrlParts.prefix}</span><span class="shrink-0">{compactMobileUrlParts.tail}</span>
							{:else}
								<span class="min-w-0 truncate">{compactMobileUrlParts.prefix}</span>
							{/if}
						</span>
					</code>
					<Button
						type="button"
						variant="outline"
						size="sm"
						aria-label={copyFeedback.copiedKey === 'url'
							? 'Copied Seerr webhook URL'
							: 'Copy URL for Seerr webhook'}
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

				{#if endpointDisabled}
					<p
						role="note"
						data-testid="seerr-webhook-disabled-note"
						class="text-xs leading-relaxed text-warning text-pretty"
					>
						This webhook is disabled in Miru — incoming Seerr deliveries return HTTP 401 until re-enabled in Webhooks.
					</p>
				{/if}

				{#if remoteDrifted}
					<div
						role="note"
						data-testid="seerr-webhook-drift-notice"
						class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2 text-xs text-fg-secondary"
					>
						<div class="flex min-w-0 items-start gap-2">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
							<p class="min-w-0 leading-relaxed text-pretty">
								{#if status.remoteConfigured && status.remoteUrlHost}
									Seerr’s webhook currently points to <code class="font-mono text-fg-primary">{status.remoteUrlHost}</code> instead of Miru.
								{:else}
									Seerr’s webhook is currently cleared or disabled upstream.
								{/if}
								{' '}Re-apply Miru’s webhook settings.
							</p>
						</div>
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={mutationsBlocked}
							onclick={() => void startReconfigure()}
							class="min-h-11 bg-surface sm:min-h-7"
						>
							Re-apply
						</Button>
					</div>
				{:else if topicsOutOfSync}
					<div
						role="note"
						data-testid="seerr-webhook-topics-drift"
						class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-canvas/70 px-3 py-2 text-xs text-fg-secondary"
					>
						<p class="min-w-0 leading-relaxed text-pretty">
							Your enabled Seerr features don’t match this webhook’s topics.
						</p>
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={mutationsBlocked}
							onclick={() => void handleSyncTopics()}
							class="min-h-11 bg-surface sm:min-h-7"
						>
							{#if syncingTopics}
								<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Syncing…</span>
							{:else}
								<span>Sync topics</span>
							{/if}
						</Button>
					</div>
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
						{#if showRemoteActions}
							<Button
								type="button"
								variant="outline"
								size="sm"
								aria-label="Send test to Seerr webhook"
								disabled={mutationsBlocked || endpointDisabled}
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
						{/if}
						<Button
							bind:ref={editBtnEl}
							type="button"
							variant="outline"
							size="sm"
							aria-label="Edit Seerr inbound webhook"
							disabled={mutationsBlocked}
							onclick={() => void startReconfigure()}
							class="min-h-11 bg-surface sm:min-h-8"
						>
							<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Edit</span>
						</Button>
						{#if showRemoteActions}
							<ConfirmDestructiveButton
								id="rotate-seerr-webhook"
								title="Rotate Seerr webhook Bearer token?"
								target={`${endpoint.secretPrefix}…`}
								description="Generates a new Bearer token in Miru and updates Seerr’s Authorization Header immediately. The previous token is revoked right away."
								confirmLabel="Rotate secret"
								busyLabel="Rotating…"
								triggerLabel="Rotate secret for Seerr webhook"
								quiet
								disabled={mutationsBlocked}
								onconfirm={handleRotateSecret}
								class="min-h-11 bg-surface sm:min-h-8"
							>
								<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Rotate secret</span>
							</ConfirmDestructiveButton>
						{/if}
						<ConfirmDestructiveButton
							id="remove-seerr-webhook"
							title="Remove Seerr inbound webhook?"
							description="Disables Seerr’s webhook agent (only if it still points to Miru) and removes this inbound webhook endpoint from Miru. Scheduled syncs will continue running."
							confirmLabel="Remove webhook"
							busyLabel="Removing…"
							triggerLabel="Remove Seerr inbound webhook"
							quiet
							disabled={anyBusy}
							onconfirm={handleRemove}
							class="min-h-11 bg-surface sm:min-h-8"
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Remove</span>
						</ConfirmDestructiveButton>
					</div>
				</div>
			</div>
		{:else if !envFeaturesDisabled}
			<form
				novalidate
				aria-labelledby="seerr-inbound-webhook-heading"
				onsubmit={handleAutoConfigureOrReconfigure}
				data-testid="seerr-webhook-autoconfig-form"
				class="flex flex-col gap-3 rounded-lg bg-elevated/60 px-3.5 py-3"
			>
				<div class="flex flex-wrap items-center justify-between gap-2">
					<p class="text-xs leading-relaxed text-fg-muted text-pretty">
						{#if reconfiguring}
							Updates Seerr’s Webhook notification agent with your Miru URL, active topics, and a fresh Bearer token.
						{:else}
							Configures Seerr’s Webhook notification agent automatically with a Bearer token and sends a test notification.
						{/if}
					</p>
					{#if reconfiguring}
						<div class="flex flex-wrap items-center gap-1 text-xs">
							<span class="text-fg-muted">Topics:</span>
							{#each desiredTopics as topic (topic)}
								<Tag tone="neutral">{INBOUND_TOPIC_LABELS[topic] ?? topic}</Tag>
							{/each}
						</div>
					{/if}
				</div>

				<div class="flex flex-col gap-1.5 text-xs">
					<label for="seerr-webhook-base-url" class="font-heading font-semibold text-fg-primary">
						Miru Webhook Base URL
					</label>
					<input
						bind:this={baseUrlInputEl}
						id="seerr-webhook-base-url"
						name="miruBaseUrl"
						type="url"
						required
						maxlength={MAX_MIRU_BASE_URL_LENGTH}
						bind:value={miruBaseUrl}
						disabled={mutationsBlocked}
						autocorrect="off"
						autocapitalize="none"
						spellcheck="false"
						enterkeyhint="done"
						placeholder="http://miru:8080 or https://miru.example.com"
						aria-invalid={urlError ? 'true' : undefined}
						aria-describedby={urlError
							? 'seerr-webhook-url-error seerr-webhook-url-help'
							: 'seerr-webhook-url-help'}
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
						<p id="seerr-webhook-url-error" role="alert" class="text-xs text-danger">
							{urlError}
						</p>
					{/if}
					<p id="seerr-webhook-url-help" class="text-xs leading-relaxed text-fg-muted text-pretty">
						Reachable from Seerr — <code class="font-mono text-fg-secondary">http://</code> (LAN, Docker, or Kubernetes) or <code class="font-mono text-fg-secondary">https://</code>.
					</p>
				</div>

				{#if remoteTargetBusy}
					<div
						role="note"
						data-testid="seerr-webhook-overwrite-warning"
						class="flex flex-col gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2.5 text-xs text-fg-secondary"
					>
						<div class="flex items-start gap-2">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
							<p class="min-w-0 leading-relaxed text-pretty">
								Seerr only supports one global Webhook agent, and it is already enabled for
								{#if status.remoteUrlHost}
									<code class="font-mono text-fg-primary">{status.remoteUrlHost}</code>.
								{:else}
									another destination.
								{/if}
								{' '}{reconfiguring ? 'Updating' : 'Auto-configuring'} will replace that webhook in Seerr.
							</p>
						</div>

						<div class="flex flex-col gap-1 pl-5.5">
							<label
								for="seerr-webhook-overwrite-checkbox"
								class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1 font-medium leading-snug text-fg-primary sm:min-h-7 sm:py-0"
							>
								<Checkbox
									bind:ref={overwriteCheckboxEl}
									id="seerr-webhook-overwrite-checkbox"
									name="overwriteExisting"
									bind:checked={overwriteExisting}
									disabled={mutationsBlocked}
									aria-invalid={overwriteError ? 'true' : undefined}
									aria-describedby={overwriteError ? 'seerr-webhook-overwrite-error' : undefined}
									onCheckedChange={() => {
										overwriteError = null;
										actionError = null;
									}}
								/>
								<span>
									Overwrite Seerr’s existing webhook{status.remoteUrlHost
										? ` (${status.remoteUrlHost})`
										: ''}
								</span>
							</label>
							{#if overwriteError}
								<p id="seerr-webhook-overwrite-error" role="alert" class="text-xs text-danger">
									{overwriteError}
								</p>
							{/if}
						</div>
					</div>
				{/if}

				<div class="flex flex-wrap items-center justify-end gap-2 pt-0.5">
					{#if reconfiguring}
						<Button
							type="button"
							variant="ghost"
							size="sm"
							disabled={anyBusy}
							onclick={() => void cancelReconfigure()}
							class="min-h-11 sm:min-h-8"
						>
							Cancel
						</Button>
					{/if}
					<Button
						type="submit"
						variant={hasUnsavedParentChanges ? 'outline' : 'primary'}
						size="sm"
						disabled={mutationsBlocked}
						class="min-h-11 sm:min-h-8"
					>
						{#if configuring}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>{reconfiguring ? 'Updating…' : 'Configuring…'}</span>
						{:else}
							<Zap class="h-3.5 w-3.5" aria-hidden="true" />
							<span>{reconfiguring ? 'Save & update webhook' : 'Auto-configure in Seerr'}</span>
						{/if}
					</Button>
				</div>
			</form>
		{/if}
	{/if}
</div>
