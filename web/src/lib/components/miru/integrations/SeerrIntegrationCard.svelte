<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import CircleHelp from '@lucide/svelte/icons/circle-help';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Info from '@lucide/svelte/icons/info';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plug from '@lucide/svelte/icons/plug';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ExternalIntegrationTestResponse, SeerrConfigResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import IntegrationCollapsibleCard from './IntegrationCollapsibleCard.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { formatCount } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	export interface SeerrCardState {
		loading: boolean;
		refreshing: boolean;
		busy: boolean;
		configured?: boolean;
	}

	interface Props {
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		onStateChange?: (state: SeerrCardState) => void;
		onOpenInboundWebhooks?: () => void;
	}

	let {
		open = $bindable(false),
		onOpenChange,
		onStateChange,
		onOpenInboundWebhooks
	}: Props = $props();

	const SEERR_TOAST_KEY = 'admin:integrations:seerr';
	const badgePulses = createBadgePulseTracker();

	let baseUrl = $state('');
	let externalUrl = $state('');
	let showExternalUrlToViewers = $state(false);
	let requestsEnabled = $state(true);
	let issuesEnabled = $state(true);
	let apiKey = $state('');
	let showApiKey = $state(false);

	let saving = $state(false);
	let testing = $state(false);
	let removing = $state(false);
	let formError = $state<string | null>(null);
	let baseUrlError = $state<string | null>(null);
	let externalUrlError = $state<string | null>(null);
	let apiKeyError = $state<string | null>(null);
	let testResult = $state<ExternalIntegrationTestResponse | null>(null);
	let hydratedSignature = $state<string | null>(null);

	let baseUrlInputEl = $state<HTMLInputElement | null>(null);
	let externalUrlInputEl = $state<HTMLInputElement | null>(null);
	let apiKeyInputEl = $state<HTMLInputElement | null>(null);
	let setupGuideScrollEl = $state<HTMLDivElement | null>(null);

	onDestroy(() => {
		toastsStore.dismissByDedupeKey(SEERR_TOAST_KEY, { onlyErrors: true });
	});

	const seerrQuery = createMiruQuery<SeerrConfigResponse>(() => ({
		key: queryKeys.adminSeerrIntegration(),
		cache: false,
		fallbackError: 'Could not load Seerr settings. Check that Miru is reachable and try again.',
		fetcher: (signal) => api.GET('/api/v1/admin/integrations/seerr', { signal }).then(unwrap)
	}));

	const config = $derived(seerrQuery.data ?? null);
	const loading = $derived(seerrQuery.loading);
	const refreshing = $derived(seerrQuery.refreshing);
	const loadError = $derived(seerrQuery.error);
	const envManaged = $derived(config?.envManaged === true);
	const encryptionKeyConfigured = $derived(config?.encryptionKeyConfigured ?? true);
	const hasSavedApiKey = $derived(config?.hasApiKey === true);
	const hasExternalUrlInput = $derived(externalUrl.trim().length > 0);
	const seerrWebhookSettingsHref = $derived.by(() => {
		const raw = (externalUrl.trim() || config?.externalUrl?.trim() || '');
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
	const envMediaRequestsEnabled = $derived(capabilitiesStore.mediaRequestsEnabled);
	const envReportedIssuesEnabled = $derived(capabilitiesStore.reportedIssuesEnabled);
	const envTriageEnabled = $derived(capabilitiesStore.mediaRequestTriageEnabled);
	const anyEnvFeatureEnabled = $derived(envMediaRequestsEnabled || envReportedIssuesEnabled);
	const effectiveRequestsEnabled = $derived(envMediaRequestsEnabled && requestsEnabled);
	const effectiveIssuesEnabled = $derived(envReportedIssuesEnabled && issuesEnabled);
	const anyFeatureOn = $derived(effectiveRequestsEnabled || effectiveIssuesEnabled);
	const anyMutating = $derived(saving || testing || removing);

	$effect(() => {
		onStateChange?.({
			loading,
			refreshing,
			busy: anyMutating,
			configured: config ? config.configured : undefined
		});
	});

	export async function refetch(): Promise<void> {
		await seerrQuery.refetch();
	}

	const hasUnsavedChanges = $derived.by(() => {
		if (!config || envManaged) return false;
		const trimmedExternalUrl = externalUrl.trim();
		const effectiveShowToViewers = trimmedExternalUrl.length > 0 && showExternalUrlToViewers;
		if (!config.configured) {
			return (
				baseUrl.trim().length > 0 ||
				apiKey.trim().length > 0 ||
				trimmedExternalUrl.length > 0 ||
				(envMediaRequestsEnabled && !requestsEnabled) ||
				(envReportedIssuesEnabled && !issuesEnabled)
			);
		}
		return (
			baseUrl.trim() !== (config.baseUrl ?? '') ||
			apiKey.trim().length > 0 ||
			(envMediaRequestsEnabled && requestsEnabled !== config.requestsEnabled) ||
			(envReportedIssuesEnabled && issuesEnabled !== config.issuesEnabled) ||
			trimmedExternalUrl !== (config.externalUrl ?? '') ||
			effectiveShowToViewers !== Boolean(config.externalUrl && config.showExternalUrlToViewers)
		);
	});

	const statusBadge = $derived.by((): { tone: 'success' | 'warning' | 'neutral'; label: string } => {
		if (!config?.configured) return { tone: 'neutral', label: 'Not configured' };
		const effectiveActive =
			(envMediaRequestsEnabled && config.requestsEnabled) ||
			(envReportedIssuesEnabled && config.issuesEnabled);
		return effectiveActive
			? { tone: 'success', label: 'Active' }
			: { tone: 'warning', label: 'Paused' };
	});

	const removeDescription = $derived.by(() => {
		const cachedRequests = config?.cachedRequestCount ?? 0;
		const cachedIssues = config?.cachedIssueCount ?? 0;
		const parts: string[] = [];
		if (cachedRequests > 0) {
			parts.push(formatCount(cachedRequests, 'cached request', 'cached requests'));
		}
		if (cachedIssues > 0) {
			parts.push(formatCount(cachedIssues, 'cached issue', 'cached issues'));
		}
		if (parts.length > 0) {
			return `Deletes saved Seerr credentials and clears ${parts.join(' and ')} from Miru. Your Seerr instance is not changed.`;
		}
		return 'Deletes saved Seerr credentials from Miru. Your Seerr instance is not changed.';
	});

	function hydrateFromConfig(next: SeerrConfigResponse, force = false) {
		const sig = `${next.configured}:${next.envManaged}:${next.baseUrl ?? ''}:${next.externalUrl ?? ''}:${next.showExternalUrlToViewers}:${next.requestsEnabled}:${next.issuesEnabled}:${next.updatedAtMs ?? ''}`;
		if (!force && hydratedSignature === sig) return;
		hydratedSignature = sig;
		baseUrl = next.baseUrl ?? '';
		externalUrl = next.externalUrl ?? '';
		showExternalUrlToViewers = Boolean(next.externalUrl && next.showExternalUrlToViewers);
		requestsEnabled = next.configured ? next.requestsEnabled : true;
		issuesEnabled = next.configured ? next.issuesEnabled : true;
		apiKey = '';
		showApiKey = false;
	}

	$effect(() => {
		if (config) {
			hydrateFromConfig(config);
		}
	});

	function clearFieldFeedback(
		field:
			| 'baseUrl'
			| 'externalUrl'
			| 'apiKey'
			| 'requestsEnabled'
			| 'issuesEnabled'
			| 'showExternalUrlToViewers'
	) {
		if (field === 'baseUrl') baseUrlError = null;
		if (field === 'externalUrl') externalUrlError = null;
		if (field === 'apiKey') apiKeyError = null;
		formError = null;
		if (field === 'baseUrl' || field === 'apiKey') {
			testResult = null;
		}
	}

	function validateUrl(raw: string): string | null {
		if (!raw) {
			return 'Enter your Seerr base URL (for example, http://seerr.local:5055).';
		}
		if (!/^https?:\/\/\S+$/i.test(raw)) {
			return 'Base URL must start with http:// or https://.';
		}
		return null;
	}

	function validateExternalUrl(raw: string): string | null {
		if (!raw) return null;
		if (!/^https?:\/\/\S+$/i.test(raw)) {
			return 'External URL must start with http:// or https://.';
		}
		if (raw.includes('?') || raw.includes('#')) {
			return 'External URL must not contain a query string or fragment.';
		}
		try {
			const parsed = new URL(raw);
			const authority = raw.slice(raw.indexOf('://') + 3).split('/')[0] ?? '';
			if (!parsed.hostname || parsed.username || parsed.password || authority.includes('@')) {
				return 'External URL must not contain embedded credentials.';
			}
		} catch {
			return 'External URL must be a valid http:// or https:// URL.';
		}
		return null;
	}

	function applyApiError(err: unknown, fallback: string) {
		if (err instanceof MiruApiError) {
			const urlErr = err.fieldErrors?.baseUrl;
			const extUrlErr = err.fieldErrors?.externalUrl;
			const keyErr = err.fieldErrors?.apiKey;
			if (urlErr) baseUrlError = urlErr;
			if (extUrlErr) externalUrlError = extUrlErr;
			if (keyErr) apiKeyError = keyErr;
			if (!urlErr && !extUrlErr && !keyErr) {
				formError = err.detail;
			} else if (urlErr) {
				baseUrlInputEl?.focus();
			} else if (keyErr) {
				apiKeyInputEl?.focus();
			} else if (extUrlErr) {
				externalUrlInputEl?.focus();
			}
			return;
		}
		formError = fallback;
	}

	function invalidateFeatureQueries() {
		void invalidateMiruQueries(
			'admin:requests:',
			'admin:issues:',
			'libraries:zombie-requests:',
			'stats:request-funnel:',
			'stats:request-funnel-requesters:',
			'stats:request-funnel-me:',
			'media:details:',
			'admin:notifications:policy',
			'account:notifications:preferences'
		);
	}

	async function handleTestConnection() {
		if (anyMutating) return;
		formError = null;
		baseUrlError = null;
		apiKeyError = null;
		testResult = null;

		if (!envManaged) {
			const trimmedUrl = baseUrl.trim();
			const trimmedKey = apiKey.trim();

			const urlValidation = trimmedUrl
				? validateUrl(trimmedUrl)
				: !config?.configured
					? validateUrl('')
					: null;
			const keyValidation =
				!hasSavedApiKey && !trimmedKey
					? 'Enter your Seerr API key from Settings → General → API Key.'
					: null;

			if (urlValidation || keyValidation) {
				baseUrlError = urlValidation;
				apiKeyError = keyValidation;
				if (urlValidation) {
					baseUrlInputEl?.focus();
				} else {
					apiKeyInputEl?.focus();
				}
				return;
			}
		}

		testing = true;
		try {
			const res = await api
				.POST('/api/v1/admin/integrations/seerr/test', {
					body: envManaged
						? {}
						: {
								baseUrl: baseUrl.trim() || null,
								apiKey: apiKey.trim() || null
							}
				})
				.then(unwrap);
			testResult = res;
		} catch (err) {
			applyApiError(
				err,
				'Could not reach Seerr. Check the URL, API key, and network access from Miru.'
			);
		} finally {
			testing = false;
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (envManaged || saving || testing) return;

		formError = null;
		baseUrlError = null;
		externalUrlError = null;
		apiKeyError = null;
		testResult = null;

		const trimmedUrl = baseUrl.trim();
		const trimmedExternalUrl = externalUrl.trim();
		const trimmedKey = apiKey.trim();
		const urlValidation = validateUrl(trimmedUrl);
		const externalUrlValidation = validateExternalUrl(trimmedExternalUrl);
		const keyValidation =
			!hasSavedApiKey && !trimmedKey
				? 'Enter your Seerr API key from Settings → General → API Key.'
				: null;

		if (urlValidation || keyValidation || externalUrlValidation) {
			baseUrlError = urlValidation;
			apiKeyError = keyValidation;
			externalUrlError = externalUrlValidation;
			if (urlValidation) {
				baseUrlInputEl?.focus();
			} else if (keyValidation) {
				apiKeyInputEl?.focus();
			} else if (externalUrlValidation) {
				externalUrlInputEl?.focus();
			}
			return;
		}
		if (!encryptionKeyConfigured) {
			formError =
				'Set MIRU_ENCRYPTION_KEY (at least 32 characters) in your environment before saving API keys.';
			return;
		}

		saving = true;
		try {
			// Submit raw persisted/toggled feature flags so saving while an env flag is off does not
			// permanently overwrite the hidden preference to false in the database.
			const submitRequestsEnabled = envMediaRequestsEnabled
				? requestsEnabled
				: (config?.configured ? config.requestsEnabled : true);
			const submitIssuesEnabled = envReportedIssuesEnabled
				? issuesEnabled
				: (config?.configured ? config.issuesEnabled : true);
			const submitAnyFeature = submitRequestsEnabled || submitIssuesEnabled;
			const saved = await api
				.PUT('/api/v1/admin/integrations/seerr', {
					body: {
						baseUrl: trimmedUrl,
						apiKey: trimmedKey || null,
						enabled: submitAnyFeature,
						requestsEnabled: submitRequestsEnabled,
						issuesEnabled: submitIssuesEnabled,
						externalUrl: trimmedExternalUrl || null,
						showExternalUrlToViewers: trimmedExternalUrl ? showExternalUrlToViewers : false,
						allowTriage: true
					}
				})
				.then(unwrap);
			seerrQuery.setData(saved);
			invalidateFeatureQueries();
			hydrateFromConfig(saved, true);
			const savedEffectiveActive =
				(envMediaRequestsEnabled && saved.requestsEnabled) ||
				(envReportedIssuesEnabled && saved.issuesEnabled);
			if (savedEffectiveActive) {
				badgePulses.trigger('seerr-status');
			}
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: savedEffectiveActive ? 'Seerr settings saved' : 'Seerr paused',
				dedupeKey: SEERR_TOAST_KEY,
				notifyInBackground: false
			});
		} catch (err) {
			applyApiError(err, 'Could not save Seerr settings. Please try again.');
		} finally {
			saving = false;
		}
	}

	async function handleRemove(): Promise<string | null> {
		if (envManaged || anyMutating) return null;
		removing = true;
		formError = null;
		baseUrlError = null;
		externalUrlError = null;
		apiKeyError = null;
		testResult = null;
		const hadCached = (config?.cachedRequestCount ?? 0) > 0 || (config?.cachedIssueCount ?? 0) > 0;
		try {
			const res = await api.DELETE('/api/v1/admin/integrations/seerr', {
				params: { query: { clearCache: true } }
			});
			if (res.error !== undefined || !res.response.ok) {
				const problem =
					res.error && typeof res.error === 'object'
						? (res.error as Record<string, unknown>)
						: undefined;
				throw new MiruApiError(res.response.status, problem);
			}
			const refreshed = await seerrQuery.refetch();
			invalidateFeatureQueries();
			if (refreshed) {
				hydrateFromConfig(refreshed, true);
			} else {
				hydratedSignature = null;
				baseUrl = '';
				externalUrl = '';
				showExternalUrlToViewers = false;
				requestsEnabled = true;
				issuesEnabled = true;
				apiKey = '';
				showApiKey = false;
			}
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: hadCached ? 'Seerr removed & cache cleared' : 'Seerr removed',
				dedupeKey: SEERR_TOAST_KEY,
				notifyInBackground: false
			});
			await tick();
			baseUrlInputEl?.focus();
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Could not remove Seerr settings.';
		} finally {
			removing = false;
		}
	}
</script>

{#snippet seerrMeta()}
	{#if config?.configured && config.updatedAtMs != null}
		<span>
			Last saved <Timestamp at={config.updatedAtMs} />
		</span>
	{/if}
{/snippet}

{#snippet seerrLoadErrorBanner()}
	{#if loadError && config}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="seerr-load-error"
			class="flex flex-wrap items-center justify-between gap-2.5 bg-danger-soft px-4 py-2.5 text-xs text-danger sm:px-5"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
				<p class="min-w-0 leading-relaxed break-words">{loadError}</p>
			</div>
			<Button
				type="button"
				variant="outline"
				size="sm"
				disabled={refreshing}
				onclick={() => void seerrQuery.refetch()}
				class="min-h-11 bg-surface sm:min-h-8"
			>
				Retry
			</Button>
		</div>
	{:else if loadError && !config}
		<div class="p-4 sm:p-5" data-testid="seerr-load-error">
			<EmptyState
				compact
				icon={AlertTriangle}
				title="Couldn't load Seerr settings"
				description={loadError}
				action={{ label: 'Retry', onclick: () => void seerrQuery.refetch() }}
			/>
		</div>
	{/if}
{/snippet}

<IntegrationCollapsibleCard
	headingId="seerr-integration-heading"
	panelId="seerr-integration-body"
	title="Seerr"
	bind:open
	{onOpenChange}
	{refreshing}
	testId="seerr-integration-panel"
	triggerTestId="seerr-integration-toggle"
	meta={config?.configured && config.updatedAtMs != null ? seerrMeta : undefined}
	alertBanner={loadError ? seerrLoadErrorBanner : undefined}
>
	{#snippet leadingIcon()}
		<Plug class="h-4 w-4 shrink-0" aria-hidden="true" />
	{/snippet}

	{#snippet badges()}
		{#if config}
			<StatusBadge tone={statusBadge.tone} confirmPulse={badgePulses.get('seerr-status')}>
				{statusBadge.label}
			</StatusBadge>
			{#if envManaged}
				<Tag tone="primary">Env-managed</Tag>
			{/if}
			{#if !envManaged && hasUnsavedChanges}
				<Tag tone="warning">Unsaved changes</Tag>
			{/if}
			{#if config.configured && envMediaRequestsEnabled && config.requestsEnabled}
				<Tag tone="neutral" mono>
					{formatCount(config.cachedRequestCount, 'request', 'requests')}
				</Tag>
			{/if}
			{#if config.configured && envReportedIssuesEnabled && config.issuesEnabled}
				<Tag tone="neutral" mono>
					{formatCount(config.cachedIssueCount, 'issue', 'issues')}
				</Tag>
			{/if}
		{:else if loading}
			<Skeleton inline rounded="full" class="h-5 w-24" />
		{:else if loadError}
			<StatusBadge tone="danger">Unavailable</StatusBadge>
		{/if}
	{/snippet}

	{#snippet subtitle()}
		Connect Seerr, Overseerr, or Jellyseerr for standalone media requests and reported issues.
	{/snippet}

	{#if config && envManaged}
		<div
			role="note"
			data-testid="seerr-env-managed-banner"
			class="flex items-start gap-2.5 border-b border-border bg-elevated/50 px-4 py-2.5 text-xs text-fg-secondary sm:px-5"
		>
			<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
			<p class="min-w-0 leading-relaxed text-pretty">
				Configured via <code class="font-mono text-fg-primary">SEERR_*</code> environment variables. Update your deployment config to change these settings.
			</p>
		</div>
	{:else if config && !encryptionKeyConfigured}
		<div
			role="note"
			data-testid="seerr-encryption-key-warning"
			class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary sm:px-5"
		>
			<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
			<div class="min-w-0">
				<p class="font-heading font-semibold text-warning">Encryption key required to save</p>
				<p class="mt-0.5 text-xs leading-relaxed text-pretty">
					Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (32+ characters) in your environment so Miru can encrypt API keys at rest. You can still test a connection.
				</p>
			</div>
		</div>
	{/if}

	{#if loading && !config}
		<div
			role="status"
			aria-busy="true"
			data-testid="seerr-loading-skeleton"
			class="flex flex-col gap-4 p-4 sm:p-5"
		>
			<span class="sr-only">Loading Seerr integration settings…</span>
			<div aria-hidden="true" class="flex flex-col gap-4">
				<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
				<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
				<div class="grid gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-2">
						<Skeleton class="h-3.5 w-16" />
						<Skeleton rounded="lg" class="h-9 w-full" />
					</div>
					<div class="flex flex-col gap-2">
						<Skeleton class="h-3.5 w-14" />
						<Skeleton rounded="lg" class="h-9 w-full" />
					</div>
				</div>
				<div class="flex items-center justify-between border-t border-border pt-3.5">
					<Skeleton rounded="lg" class="h-8 w-32" />
					<Skeleton rounded="lg" class="h-8 w-28" />
				</div>
			</div>
		</div>
	{:else if !loadError || config}
		<form
			novalidate
			class="flex flex-col gap-4 p-4 sm:p-5"
			onsubmit={handleSubmit}
		>
			{#if formError}
				<div
					transition:modalBanner={{ duration: 220 }}
					role="alert"
					data-testid="seerr-form-error"
					class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span class="min-w-0 leading-relaxed break-words">{formError}</span>
				</div>
			{/if}

			{#if testResult}
				<div
					transition:modalBanner={{ duration: 220 }}
					role="status"
					data-testid="seerr-test-result"
					class={cn(
						'flex items-start gap-2 rounded-lg px-3 py-2.5 text-xs',
						testResult.ok ? 'bg-success-soft text-success' : 'bg-danger-soft text-danger'
					)}
				>
					{#if testResult.ok}
						<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{:else}
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{/if}
					<div class="min-w-0 leading-relaxed">
						<p class="font-medium">
							{testResult.message ?? (testResult.ok ? 'Connected to Seerr' : 'Connection failed')}
						</p>
						{#if testResult.ok && !envManaged && (!config?.configured || hasUnsavedChanges)}
							<p class="mt-0.5 opacity-90">
								Connection verified — save settings to apply these changes.
							</p>
						{/if}
					</div>
				</div>
			{/if}

			{#if anyEnvFeatureEnabled}
				<div class="flex flex-col gap-2.5">
					<div class="flex flex-wrap items-baseline justify-between gap-2">
						<span class="font-heading text-xs font-semibold text-fg-secondary">Features</span>
						{#if !envManaged}
							<span class="text-xs text-fg-muted">Applied when you save settings</span>
						{/if}
					</div>

					{#if envMediaRequestsEnabled}
						<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
							<div class="min-w-0">
								<label
									for="seerr-requests-enabled-switch"
									id="seerr-requests-enabled-label"
									class={cn(
										'block font-heading text-xs font-semibold',
										envManaged ? 'text-fg-secondary' : 'cursor-pointer text-fg-primary'
									)}
								>
									Enable requests
								</label>
								<p
									id="seerr-requests-enabled-desc"
									class="mt-0.5 text-xs text-fg-muted text-pretty"
								>
									Sync and show media requests from Seerr.
									{#if !envTriageEnabled}
										<span class="mt-1 block text-fg-secondary">
											Inline triage is disabled via <code class="font-mono">MEDIA_REQUESTS_ALLOW_TRIAGE=false</code> (view-only).
										</span>
									{/if}
								</p>
							</div>
							<Switch
								id="seerr-requests-enabled-switch"
								checked={requestsEnabled}
								disabled={envManaged || anyMutating}
								onCheckedChange={(v) => {
									requestsEnabled = v;
									clearFieldFeedback('requestsEnabled');
								}}
								aria-labelledby="seerr-requests-enabled-label"
								aria-describedby="seerr-requests-enabled-desc"
							/>
						</div>
					{/if}

					{#if envReportedIssuesEnabled}
						<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
							<div class="min-w-0">
								<label
									for="seerr-issues-enabled-switch"
									id="seerr-issues-enabled-label"
									class={cn(
										'block font-heading text-xs font-semibold',
										envManaged ? 'text-fg-secondary' : 'cursor-pointer text-fg-primary'
									)}
								>
									Enable issues
								</label>
								<p
									id="seerr-issues-enabled-desc"
									class="mt-0.5 text-xs text-fg-muted text-pretty"
								>
									Sync and show reported playback and media issues from Seerr.
								</p>
							</div>
							<Switch
								id="seerr-issues-enabled-switch"
								checked={issuesEnabled}
								disabled={envManaged || anyMutating}
								onCheckedChange={(v) => {
									issuesEnabled = v;
									clearFieldFeedback('issuesEnabled');
								}}
								aria-labelledby="seerr-issues-enabled-label"
								aria-describedby="seerr-issues-enabled-desc"
							/>
						</div>
					{/if}
				</div>
			{:else}
				<div
					role="note"
					data-testid="seerr-features-disabled-by-env"
					class="rounded-lg bg-elevated/60 px-3.5 py-3 text-xs text-fg-muted text-pretty"
				>
					Media requests and reported issues are both disabled in your deployment configuration (<code class="font-mono text-fg-secondary">ENABLE_MEDIA_REQUESTS=false</code>, <code class="font-mono text-fg-secondary">ENABLE_REPORTED_ISSUES=false</code>).
				</div>
			{/if}

			<div class="flex flex-col gap-4 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold text-fg-secondary">Connection &amp; links</span>

				<div class="grid gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5 text-xs">
						<div class="flex min-h-6 items-center justify-between gap-2">
							<label for="seerr-base-url-input" class="font-heading font-semibold text-fg-primary">
								Base URL
							</label>
						</div>
						<input
							bind:this={baseUrlInputEl}
							id="seerr-base-url-input"
							type="url"
							bind:value={baseUrl}
							oninput={() => clearFieldFeedback('baseUrl')}
							disabled={envManaged || anyMutating}
							autocomplete="url"
							placeholder="http://seerr.local:5055"
							aria-invalid={baseUrlError ? 'true' : undefined}
							aria-describedby={baseUrlError
								? 'seerr-base-url-error seerr-base-url-help'
								: 'seerr-base-url-help'}
							class={cn(
								'min-h-11 rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60 sm:h-9 sm:min-h-9 sm:py-0 sm:text-xs',
								baseUrlError ? 'border-danger' : 'border-input-border'
							)}
						/>
						{#if baseUrlError}
							<p id="seerr-base-url-error" role="alert" class="text-xs text-danger">
								{baseUrlError}
							</p>
						{/if}
						<p id="seerr-base-url-help" class="text-xs text-fg-muted">
							HTTP or HTTPS URL reachable from Miru — omit <code class="font-mono text-fg-secondary">/api/v1</code>.
						</p>
					</div>

					<div class="flex flex-col gap-1.5 text-xs">
						<div class="flex min-h-6 items-center justify-between gap-2">
							<label for="seerr-api-key-input" class="font-heading font-semibold text-fg-primary">
								API Key
							</label>
							{#if envManaged && hasSavedApiKey}
								<Tag tone="neutral">Env</Tag>
							{:else if hasSavedApiKey}
								<Tag tone="neutral">Saved</Tag>
							{/if}
						</div>
						<div class="relative">
							<input
								bind:this={apiKeyInputEl}
								id="seerr-api-key-input"
								type={!envManaged && showApiKey ? 'text' : 'password'}
								bind:value={apiKey}
								oninput={() => {
									if (!apiKey) showApiKey = false;
									clearFieldFeedback('apiKey');
								}}
								disabled={envManaged || anyMutating}
								autocomplete="new-password"
								placeholder={envManaged
									? 'Configured via SEERR_API_KEY'
									: hasSavedApiKey
										? 'Leave blank to keep saved key'
										: 'Paste Seerr API key'}
								aria-invalid={apiKeyError ? 'true' : undefined}
								aria-describedby={apiKeyError
									? 'seerr-api-key-error seerr-api-key-help'
									: 'seerr-api-key-help'}
								class={cn(
									'min-h-11 w-full rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60 sm:h-9 sm:min-h-9 sm:py-0 sm:text-xs',
									!envManaged && apiKey.length > 0 && 'pr-12 sm:pr-9',
									apiKeyError ? 'border-danger' : 'border-input-border'
								)}
							/>
							{#if !envManaged && apiKey.length > 0}
								<button
									type="button"
									aria-label={showApiKey ? 'Hide API key' : 'Show API key'}
									disabled={anyMutating}
									onclick={() => (showApiKey = !showApiKey)}
									class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-50 motion-reduce:transition-none sm:right-1 sm:h-7 sm:w-7"
								>
									<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
										<span
											class="miru-icon-swap-layer"
											data-active={showApiKey ? 'true' : 'false'}
										>
											<EyeOff class="h-3.5 w-3.5" />
										</span>
										<span
											class="miru-icon-swap-layer"
											data-active={!showApiKey ? 'true' : 'false'}
										>
											<Eye class="h-3.5 w-3.5" />
										</span>
									</span>
								</button>
							{/if}
						</div>
						{#if apiKeyError}
							<p id="seerr-api-key-error" role="alert" class="text-xs text-danger">
								{apiKeyError}
							</p>
						{/if}
						<p id="seerr-api-key-help" class="text-xs text-fg-muted">
							{#if envManaged}
								Supplied by <code class="font-mono text-fg-secondary">SEERR_API_KEY</code> (not stored in the database).
							{:else if hasSavedApiKey}
								Encrypted at rest. Leave blank to keep it, or paste a new key to rotate.
							{:else}
								Copy from Seerr under <span class="font-medium text-fg-secondary">Settings → General → API Key</span>.
							{/if}
						</p>
					</div>
				</div>

				<div class="flex flex-col gap-3.5">
					<div class="flex flex-col gap-1.5 text-xs">
						<div class="flex min-h-6 items-center justify-between gap-2">
							<label
								for="seerr-external-url-input"
								class="font-heading font-semibold text-fg-primary"
							>
								External URL <span class="font-normal text-fg-muted">(optional)</span>
							</label>
						</div>
						<input
							bind:this={externalUrlInputEl}
							id="seerr-external-url-input"
							type="url"
							bind:value={externalUrl}
							oninput={() => {
								if (!externalUrl.trim()) {
									showExternalUrlToViewers = false;
								}
								clearFieldFeedback('externalUrl');
							}}
							disabled={envManaged || anyMutating}
							autocomplete="url"
							placeholder="https://requests.example.com"
							aria-invalid={externalUrlError ? 'true' : undefined}
							aria-describedby={externalUrlError
								? 'seerr-external-url-error seerr-external-url-help'
								: 'seerr-external-url-help'}
							class={cn(
								'min-h-11 rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60 sm:h-9 sm:min-h-9 sm:py-0 sm:text-xs',
								externalUrlError ? 'border-danger' : 'border-input-border'
							)}
						/>
						{#if externalUrlError}
							<p id="seerr-external-url-error" role="alert" class="text-xs text-danger">
								{externalUrlError}
							</p>
						{/if}
						<p id="seerr-external-url-help" class="text-xs text-fg-muted text-pretty">
							Browser-reachable Seerr URL for “Open in Seerr” links. Leave blank to hide Seerr links and keep internal Base URLs private.
						</p>
					</div>

					<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
						<div class="min-w-0">
							<label
								for="seerr-show-external-url-to-viewers-switch"
								id="seerr-show-external-url-to-viewers-label"
								class={cn(
									'block font-heading text-xs font-semibold',
									!envManaged && hasExternalUrlInput && effectiveRequestsEnabled
										? 'cursor-pointer text-fg-primary'
										: 'text-fg-secondary'
								)}
							>
								Show “Open in Seerr” links to non-admin viewers
							</label>
							<p
								id="seerr-show-external-url-to-viewers-desc"
								class="mt-0.5 text-xs text-fg-muted text-pretty"
							>
								Enable only if all Miru viewers have access to Seerr.
								{#if !hasExternalUrlInput}
									<span> Set an External URL above to enable.</span>
								{:else if !effectiveRequestsEnabled}
									<span> Enable requests above to show Seerr links to viewers.</span>
								{/if}
							</p>
						</div>
						<Switch
							id="seerr-show-external-url-to-viewers-switch"
							checked={hasExternalUrlInput && effectiveRequestsEnabled && showExternalUrlToViewers}
							disabled={envManaged || !hasExternalUrlInput || !effectiveRequestsEnabled || anyMutating}
							onCheckedChange={(v) => {
								showExternalUrlToViewers = v;
								clearFieldFeedback('showExternalUrlToViewers');
							}}
							aria-labelledby="seerr-show-external-url-to-viewers-label"
							aria-describedby="seerr-show-external-url-to-viewers-desc"
						/>
					</div>
				</div>
			</div>

			{#if config?.configured && onOpenInboundWebhooks}
				<div class="flex flex-col gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3 sm:flex-row sm:items-center sm:justify-between sm:gap-6">
					<div class="min-w-0">
						<div class="flex flex-wrap items-center gap-x-2.5 gap-y-0 sm:gap-y-1">
							<p class="font-heading text-xs font-semibold text-fg-primary">
								Instant sync via Inbound Webhooks
							</p>
							<Popover
								side="bottom"
								align="start"
								ariaLabel="Seerr inbound webhook setup guide"
								testId="seerr-webhook-setup-guide-popover"
								class="w-[min(28rem,calc(100vw-1.5rem))] p-0"
							>
								{#snippet trigger({ props })}
									<button
										{...props}
										type="button"
										data-testid="seerr-webhook-setup-guide-trigger"
										class="-my-2 inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md font-heading text-xs font-semibold text-fg-muted transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0"
									>
										<CircleHelp class="h-3.5 w-3.5" aria-hidden="true" />
										<span>Setup guide</span>
									</button>
								{/snippet}
								<div class="relative overflow-hidden rounded-[inherit]">
									<div
										bind:this={setupGuideScrollEl}
										data-testid="seerr-webhook-setup-guide-scroll"
										class="miru-overlay-scroll flex max-h-[min(calc(var(--bits-popover-content-available-height,32rem)_-_2px),75dvh,32rem)] flex-col gap-3 overflow-y-auto overscroll-contain p-4 text-xs"
									>
										<div class="flex flex-col gap-1">
											<p class="font-heading text-xs font-semibold text-fg-primary">
												Seerr webhook setup
											</p>
											<p class="leading-relaxed text-fg-muted text-pretty">
												Triggers immediate request and issue syncs whenever Seerr sends a notification.
											</p>
										</div>
										<ol class="list-decimal space-y-2 pl-4 leading-relaxed text-fg-secondary">
											<li>
												Click <strong class="font-semibold text-fg-primary">Open Inbound Webhooks</strong> and create an endpoint (<code class="font-mono text-fg-primary">Generic</code> classifier, <code class="font-mono text-fg-primary">Bearer Token</code> auth, and <strong class="font-semibold text-fg-primary">Media Requests</strong> / <strong class="font-semibold text-fg-primary">Reported Issues</strong> topics).
											</li>
											<li>
												Copy the <strong class="font-semibold text-fg-primary">Receiver URL</strong> and click <strong class="font-semibold text-fg-primary">Copy Bearer header</strong>.
											</li>
											<li>
												In Seerr{' '}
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
												, paste the URL into <strong class="font-semibold text-fg-primary">Webhook URL</strong>, paste <code class="font-mono text-fg-primary">Bearer &lt;secret&gt;</code> into <strong class="font-semibold text-fg-primary">Authorization Header</strong>, choose the request/issue notification types, and save.
											</li>
										</ol>
									</div>
									<OverlayScrollbar target={setupGuideScrollEl} alwaysVisible />
								</div>
							</Popover>
						</div>
						<p class="mt-1 text-xs leading-relaxed text-fg-muted text-pretty">
							Connect an inbound webhook in Seerr’s notification settings to trigger syncs immediately instead of waiting for scheduled polls.
						</p>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={onOpenInboundWebhooks}
						class="min-h-11 shrink-0 self-start bg-surface sm:min-h-8 sm:self-center"
					>
						<ArrowDownLeft class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Open Inbound Webhooks</span>
					</Button>
				</div>
			{/if}

			<div class="flex flex-col-reverse gap-2.5 border-t border-border pt-3.5 sm:flex-row sm:items-center sm:justify-between">
				<div class="flex flex-wrap items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 sm:min-h-8"
						disabled={anyMutating}
						onclick={handleTestConnection}
					>
						{#if testing}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Testing…</span>
						{:else}
							<PlugZap class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Test Connection</span>
						{/if}
					</Button>
					{#if !envManaged && config?.configured}
						<ConfirmDestructiveButton
							id="delete-seerr-integration"
							title="Remove Seerr integration?"
							description={removeDescription}
							confirmLabel="Remove Seerr"
							busyLabel="Removing…"
							triggerLabel="Remove Seerr integration"
							disabled={saving || testing}
							onconfirm={handleRemove}
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Remove</span>
						</ConfirmDestructiveButton>
					{/if}
				</div>

				{#if !envManaged}
					<Button
						type="submit"
						variant={!config?.configured || hasUnsavedChanges ? 'primary' : 'outline'}
						size="sm"
						disabled={anyMutating || !encryptionKeyConfigured}
						class="min-h-11 w-full sm:min-h-8 sm:w-auto"
					>
						{#if saving}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Saving…</span>
						{:else}
							<span>Save Settings</span>
						{/if}
					</Button>
				{/if}
			</div>
		</form>
	{/if}
</IntegrationCollapsibleCard>
