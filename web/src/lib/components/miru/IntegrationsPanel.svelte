<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plug from '@lucide/svelte/icons/plug';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ExternalIntegrationTestResponse, SeerrConfigResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { formatCount } from '$lib/format/numbers';
	import { cn } from '$lib/utils';
	import MediaRequestsConfigCard, {
		type MediaServerRequestsState
	} from './MediaRequestsConfigCard.svelte';

	interface Props {
		onOpenTasks?: () => void;
		onOpenServers?: () => void;
		seerrIntegrationEnabled?: boolean;
		showMediaServerRequests?: boolean;
	}

	let {
		onOpenTasks,
		onOpenServers,
		seerrIntegrationEnabled = true,
		showMediaServerRequests = false
	}: Props = $props();

	const badgePulses = createBadgePulseTracker();
	let baseUrl = $state('');
	let externalUrl = $state('');
	let showExternalUrlToViewers = $state(false);
	let allowTriage = $state(true);
	let apiKey = $state('');
	let enabled = $state(true);
	let showApiKey = $state(false);

	let saving = $state(false);
	let testing = $state(false);
	let formError = $state<string | null>(null);
	let baseUrlError = $state<string | null>(null);
	let externalUrlError = $state<string | null>(null);
	let apiKeyError = $state<string | null>(null);
	let notice = $state<string | null>(null);
	let noticeSuggestsTasks = $state(false);
	let testResult = $state<ExternalIntegrationTestResponse | null>(null);
	let hydratedSignature = $state<string | null>(null);

	let baseUrlInputEl = $state<HTMLInputElement | null>(null);
	let externalUrlInputEl = $state<HTMLInputElement | null>(null);
	let apiKeyInputEl = $state<HTMLInputElement | null>(null);
	let mediaServerRequestsRef = $state<MediaRequestsConfigCard | null>(null);
	let mediaServerState = $state<MediaServerRequestsState>({
		sourceCount: 0,
		loading: false,
		refreshing: false,
		anySaving: false
	});
	let syncingAll = $state(false);
	let syncNotice = $state<string | null>(null);
	let syncError = $state<string | null>(null);

	const seerrQuery = createMiruQuery<SeerrConfigResponse>(() => ({
		key: seerrIntegrationEnabled ? queryKeys.adminSeerrIntegration() : null,
		enabled: seerrIntegrationEnabled,
		cache: false,
		fallbackError: 'Could not load Seerr settings. Check that Miru is reachable and try again.',
		fetcher: (signal) => api.GET('/api/v1/admin/integrations/seerr', { signal }).then(unwrap)
	}));

	const config = $derived(seerrQuery.data ?? null);
	const loading = $derived(seerrQuery.loading);
	const refreshing = $derived(seerrQuery.refreshing);
	const loadError = $derived(seerrQuery.error);
	const encryptionKeyConfigured = $derived(config?.encryptionKeyConfigured ?? true);
	const hasSavedApiKey = $derived(config?.hasApiKey === true);
	const hasExternalUrlInput = $derived(externalUrl.trim().length > 0);
	const hasAnySyncableSource = $derived(
		(showMediaServerRequests && mediaServerState.sourceCount > 0) ||
			(seerrIntegrationEnabled && config?.configured === true)
	);
	const anyHeaderBusy = $derived(
		syncingAll ||
			saving ||
			testing ||
			mediaServerState.anySaving ||
			(seerrIntegrationEnabled && loading) ||
			(showMediaServerRequests && mediaServerState.loading)
	);
	const anyRefreshing = $derived(
		(seerrIntegrationEnabled && refreshing) ||
			(showMediaServerRequests && mediaServerState.refreshing)
	);

	async function handleRefreshAll() {
		if (anyHeaderBusy || anyRefreshing) return;
		const tasks: Promise<unknown>[] = [];
		if (showMediaServerRequests && mediaServerRequestsRef) {
			tasks.push(mediaServerRequestsRef.refetch());
		}
		if (seerrIntegrationEnabled) {
			tasks.push(seerrQuery.refetch());
		}
		await Promise.all(tasks);
	}

	async function handleSyncAll() {
		if (syncingAll || !hasAnySyncableSource) return;
		syncingAll = true;
		syncError = null;
		syncNotice = null;
		try {
			const res = await api.POST('/api/v1/admin/requests/sync').then(unwrap);
			if (res.sourcesFailed > 0) {
				syncError = res.summary || 'One or more media request sources failed to sync.';
			} else {
				syncNotice = res.summary || 'Media requests synced.';
			}
			void invalidateMiruQueries(
				'admin:requests:',
				'admin:issues:',
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			const refreshes: Promise<unknown>[] = [];
			if (showMediaServerRequests && mediaServerRequestsRef) {
				refreshes.push(mediaServerRequestsRef.refetch());
			}
			if (seerrIntegrationEnabled) {
				refreshes.push(seerrQuery.refetch());
			}
			await Promise.all(refreshes);
		} catch (err) {
			syncError =
				err instanceof MiruApiError ? err.detail : 'Could not sync media requests right now.';
		} finally {
			syncingAll = false;
		}
	}

	const hasUnsavedChanges = $derived.by(() => {
		if (!config) return false;
		const trimmedExternalUrl = externalUrl.trim();
		const effectiveShowToViewers = trimmedExternalUrl.length > 0 && showExternalUrlToViewers;
		if (!config.configured) {
			return (
				baseUrl.trim().length > 0 ||
				apiKey.trim().length > 0 ||
				trimmedExternalUrl.length > 0
			);
		}
		return (
			baseUrl.trim() !== (config.baseUrl ?? '') ||
			apiKey.trim().length > 0 ||
			enabled !== config.enabled ||
			allowTriage !== (config.allowTriage ?? true) ||
			trimmedExternalUrl !== (config.externalUrl ?? '') ||
			effectiveShowToViewers !== Boolean(config.externalUrl && config.showExternalUrlToViewers)
		);
	});

	const statusBadge = $derived.by((): { tone: 'success' | 'warning' | 'neutral'; label: string } => {
		if (!config?.configured) return { tone: 'neutral', label: 'Not configured' };
		return config.enabled
			? { tone: 'success', label: 'Enabled' }
			: { tone: 'warning', label: 'Paused' };
	});

	const removeDescription = $derived.by(() => {
		const cached = config?.cachedRequestCount ?? 0;
		if (cached > 0) {
			return `Deletes saved Seerr credentials and clears ${formatCount(cached, 'cached request', 'cached requests')} from Miru. Your Seerr instance is not changed.`;
		}
		return 'Deletes saved Seerr credentials from Miru. Your Seerr instance is not changed.';
	});

	function hydrateFromConfig(next: SeerrConfigResponse, force = false) {
		const sig = `${next.configured}:${next.baseUrl ?? ''}:${next.externalUrl ?? ''}:${next.showExternalUrlToViewers}:${next.allowTriage ?? true}:${next.enabled}:${next.updatedAtMs ?? ''}`;
		if (!force && hydratedSignature === sig) return;
		hydratedSignature = sig;
		baseUrl = next.baseUrl ?? '';
		externalUrl = next.externalUrl ?? '';
		showExternalUrlToViewers = Boolean(next.externalUrl && next.showExternalUrlToViewers);
		allowTriage = next.allowTriage ?? true;
		apiKey = '';
		showApiKey = false;
		enabled = next.configured ? next.enabled : true;
	}

	$effect(() => {
		if (config) {
			hydrateFromConfig(config);
		}
	});

	function clearFieldFeedback(
		field: 'baseUrl' | 'externalUrl' | 'apiKey' | 'enabled' | 'allowTriage' | 'showExternalUrlToViewers'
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

	async function handleTestConnection() {
		if (testing || saving) return;
		formError = null;
		baseUrlError = null;
		apiKeyError = null;
		notice = null;
		noticeSuggestsTasks = false;
		testResult = null;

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

		testing = true;
		try {
			const res = await api
				.POST('/api/v1/admin/integrations/seerr/test', {
					body: {
						baseUrl: trimmedUrl || null,
						apiKey: trimmedKey || null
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
		if (saving || testing) return;

		formError = null;
		baseUrlError = null;
		externalUrlError = null;
		apiKeyError = null;
		notice = null;
		noticeSuggestsTasks = false;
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
			const saved = await api
				.PUT('/api/v1/admin/integrations/seerr', {
					body: {
						baseUrl: trimmedUrl,
						apiKey: trimmedKey || null,
						enabled,
						externalUrl: trimmedExternalUrl || null,
						showExternalUrlToViewers: trimmedExternalUrl ? showExternalUrlToViewers : false,
						allowTriage
					}
				})
				.then(unwrap);
			seerrQuery.setData(saved);
			void invalidateMiruQueries(
				'admin:requests:',
				'admin:issues:',
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			hydrateFromConfig(saved, true);
			if (saved.enabled) {
				badgePulses.trigger('seerr-status');
			}
			notice = saved.enabled
				? 'Seerr settings saved. Requests will sync on the Tasks schedule.'
				: 'Seerr settings saved. Scheduled sync is paused.';
			noticeSuggestsTasks = saved.enabled;
		} catch (err) {
			applyApiError(err, 'Could not save Seerr settings. Please try again.');
		} finally {
			saving = false;
		}
	}

	async function handleRemove(): Promise<string | null> {
		formError = null;
		baseUrlError = null;
		externalUrlError = null;
		apiKeyError = null;
		notice = null;
		noticeSuggestsTasks = false;
		testResult = null;
		const hadCached = (config?.cachedRequestCount ?? 0) > 0;
		try {
			const res = await api.DELETE('/api/v1/admin/integrations/seerr', {
				params: { query: { clearCache: true } }
			});
			if (res.error !== undefined || !res.response.ok) {
				const problem =
					res.error && typeof res.error === 'object' ? (res.error as Record<string, unknown>) : undefined;
				throw new MiruApiError(res.response.status, problem);
			}
			const refreshed = await seerrQuery.refetch();
			void invalidateMiruQueries(
				'admin:requests:',
				'admin:issues:',
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			if (refreshed) {
				hydrateFromConfig(refreshed, true);
			} else {
				hydratedSignature = null;
				baseUrl = '';
				externalUrl = '';
				showExternalUrlToViewers = false;
				allowTriage = true;
				apiKey = '';
				showApiKey = false;
				enabled = true;
			}
			notice = hadCached
				? 'Seerr integration removed and cached requests cleared.'
				: 'Seerr integration removed.';
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Could not remove Seerr settings.';
		}
	}
</script>

{#if showMediaServerRequests || seerrIntegrationEnabled}
	<section
		aria-labelledby="media-requests-integrations-heading"
		data-testid="media-requests-integrations-panel"
		class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
	>
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0 flex-1">
				<div class="flex flex-wrap items-center gap-2">
					<span class="inline-flex items-center gap-2">
						<Inbox class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
						<h2
							id="media-requests-integrations-heading"
							class="font-heading text-sm font-semibold text-fg-primary"
						>
							Media Requests
						</h2>
					</span>
				</div>
				<p class="mt-1 text-xs leading-relaxed text-fg-muted text-pretty">
					Configure request syncing, inline triage actions, and viewer deep-links across your connected request sources.
					<span class="mt-1 inline-flex flex-wrap items-center gap-x-2 gap-y-1 sm:mt-0 sm:ml-1.5">
						<a
							href="/requests"
							class="whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
						>
							Open Requests
						</a>
						{#if onOpenTasks}
							<span aria-hidden="true" class="text-fg-muted">·</span>
							<button
								type="button"
								onclick={onOpenTasks}
								class="inline cursor-pointer text-left whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
							>
								Manage schedule in Tasks
							</button>
						{/if}
					</span>
				</p>
			</div>
			<div class="flex shrink-0 items-center gap-1.5 self-start">
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={anyHeaderBusy || !hasAnySyncableSource}
					onclick={() => void handleSyncAll()}
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', syncingAll && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					<span>{syncingAll ? 'Syncing…' : 'Sync now'}</span>
				</Button>
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={anyHeaderBusy || anyRefreshing}
					aria-label="Refresh media request settings"
					title="Refresh settings"
					onclick={() => void handleRefreshAll()}
					class="px-2"
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', anyRefreshing && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
				</Button>
			</div>
		</div>

		{#if syncError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				data-testid="media-requests-sync-error"
				class="flex items-start justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
					<p class="min-w-0 leading-relaxed break-words">{syncError}</p>
				</div>
				<button
					type="button"
					aria-label="Dismiss sync error"
					onclick={() => (syncError = null)}
					class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/if}

		{#if syncNotice}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="status"
				data-testid="media-requests-sync-notice"
				class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
			>
				<div class="flex min-w-0 items-start gap-2">
					<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<p class="min-w-0 leading-relaxed">{syncNotice}</p>
				</div>
				<button
					type="button"
					aria-label="Dismiss sync notice"
					onclick={() => (syncNotice = null)}
					class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/if}

		<div class="divide-y divide-border">
			{#if showMediaServerRequests}
				<MediaRequestsConfigCard
					bind:this={mediaServerRequestsRef}
					{onOpenServers}
					onStateChange={(state) => (mediaServerState = state)}
				/>
			{/if}

			{#if seerrIntegrationEnabled}
				<div
					aria-labelledby="seerr-integration-heading"
					data-testid="seerr-integration-panel"
				>
					<div class="flex flex-wrap items-center justify-between gap-2 px-4 pt-4">
						<div class="min-w-0 flex-1">
							<div class="flex flex-wrap items-center gap-2">
								<span class="inline-flex items-center gap-2">
									<Plug class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
									<h3 id="seerr-integration-heading" class="font-heading text-sm font-semibold text-fg-primary">
										Seerr
									</h3>
								</span>
								{#if config}
									<StatusBadge
										tone={statusBadge.tone}
										confirmPulse={badgePulses.get('seerr-status')}
									>
										{statusBadge.label}
									</StatusBadge>
									{#if config.configured}
										<Tag tone="neutral" mono>
											{formatCount(config.cachedRequestCount, 'cached request', 'cached requests')}
										</Tag>
									{/if}
								{:else if loading}
									<Skeleton inline rounded="full" class="h-5 w-24" />
								{/if}
							</div>
							<p class="mt-1 text-xs text-fg-muted text-pretty">
								Connect Seerr, Overseerr, or Jellyseerr to sync standalone media requests.
							</p>
						</div>
					</div>

	{#if loadError && config}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="seerr-load-error"
			class="flex flex-wrap items-center justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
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
			>
				Retry
			</Button>
		</div>
	{/if}

	{#if config && !encryptionKeyConfigured}
		<div
			role="note"
			data-testid="seerr-encryption-key-warning"
			class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary"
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

	{#if notice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			data-testid="seerr-notice"
			class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<div class="flex min-w-0 flex-wrap items-start gap-x-2 gap-y-1">
				<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<p class="min-w-0 leading-relaxed">{notice}</p>
				{#if noticeSuggestsTasks && onOpenTasks}
					<button
						type="button"
						onclick={onOpenTasks}
						class="cursor-pointer font-heading font-semibold underline underline-offset-2 hover:opacity-85 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Open Tasks
					</button>
				{/if}
			</div>
			<button
				type="button"
				aria-label="Dismiss Seerr notice"
				onclick={() => {
					notice = null;
					noticeSuggestsTasks = false;
				}}
				class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 transition-colors hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if loading && !config}
		<div role="status" aria-busy="true" data-testid="seerr-loading-skeleton" class="flex flex-col gap-4 p-4">
			<span class="sr-only">Loading Seerr integration settings…</span>
			<div aria-hidden="true" class="flex flex-col gap-4">
				<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
				<div class="grid gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-2">
						<Skeleton class="h-3.5 w-16" />
						<Skeleton rounded="lg" class="h-9 w-full" />
						<Skeleton class="h-3 w-48 opacity-75" />
					</div>
					<div class="flex flex-col gap-2">
						<Skeleton class="h-3.5 w-14" />
						<Skeleton rounded="lg" class="h-9 w-full" />
						<Skeleton class="h-3 w-52 opacity-75" />
					</div>
				</div>
				<div class="flex flex-col gap-3.5 border-t border-border pt-4">
					<div class="flex flex-col gap-2">
						<Skeleton class="h-3.5 w-36" />
						<Skeleton rounded="lg" class="h-9 w-full" />
						<Skeleton class="h-3 w-64 opacity-75" />
					</div>
					<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
				</div>
				<div class="flex items-center justify-between border-t border-border pt-3.5">
					<Skeleton rounded="lg" class="h-8 w-32" />
					<Skeleton rounded="lg" class="h-8 w-28" />
				</div>
			</div>
		</div>
	{:else if loadError && !config}
		<div class="p-4" data-testid="seerr-load-error">
			<EmptyState
				compact
				icon={AlertTriangle}
				title="Couldn't load Seerr settings"
				description={loadError}
				action={{ label: 'Retry', onclick: () => void seerrQuery.refetch() }}
			/>
		</div>
	{:else}
		<form
			novalidate
			class={cn(
				'flex flex-col gap-4 p-4 transition-opacity duration-150 motion-reduce:transition-none',
				refreshing && 'opacity-65'
			)}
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
						{#if testResult.ok && (!config?.configured || hasUnsavedChanges)}
							<p class="mt-0.5 opacity-90">
								Connection verified — save settings to apply these changes.
							</p>
						{/if}
					</div>
				</div>
			{/if}

			<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
				<div class="min-w-0">
					<label
						for="seerr-enabled-switch"
						id="seerr-enabled-label"
						class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary"
					>
						Sync requests
					</label>
					<p id="seerr-enabled-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
						Pull new and updated requests from Seerr automatically. Pause anytime without deleting saved credentials.
					</p>
				</div>
				<Switch
					id="seerr-enabled-switch"
					checked={enabled}
					disabled={saving || testing}
					onCheckedChange={(v) => {
						enabled = v;
						clearFieldFeedback('enabled');
					}}
					aria-labelledby="seerr-enabled-label"
					aria-describedby="seerr-enabled-desc"
				/>
			</div>

			<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
				<div class="min-w-0">
					<label
						for="seerr-allow-triage-switch"
						id="seerr-allow-triage-label"
						class={cn(
							'block font-heading text-xs font-semibold',
							enabled ? 'cursor-pointer text-fg-primary' : 'text-fg-secondary'
						)}
					>
						Allow inline triage actions
					</label>
					<p id="seerr-allow-triage-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
						Allow admins to approve, decline, retry, or cancel Seerr requests directly from Miru. Turn off to keep Seerr view-only.
						{#if !enabled}
							<span>Enable Seerr above to change triage settings.</span>
						{/if}
					</p>
				</div>
				<Switch
					id="seerr-allow-triage-switch"
					checked={allowTriage}
					disabled={saving || testing || !enabled}
					onCheckedChange={(v) => {
						allowTriage = v;
						clearFieldFeedback('allowTriage');
					}}
					aria-labelledby="seerr-allow-triage-label"
					aria-describedby="seerr-allow-triage-desc"
				/>
			</div>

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
						disabled={saving || testing}
						autocomplete="url"
						placeholder="http://seerr.local:5055"
						aria-invalid={baseUrlError ? 'true' : undefined}
						aria-describedby={baseUrlError ? 'seerr-base-url-error seerr-base-url-help' : 'seerr-base-url-help'}
						class={cn(
							'h-9 rounded-lg border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60',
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
						{#if hasSavedApiKey}
							<Tag tone="neutral">Saved</Tag>
						{/if}
					</div>
					<div class="relative">
						<input
							bind:this={apiKeyInputEl}
							id="seerr-api-key-input"
							type={showApiKey ? 'text' : 'password'}
							bind:value={apiKey}
							oninput={() => {
								if (!apiKey) showApiKey = false;
								clearFieldFeedback('apiKey');
							}}
							disabled={saving || testing}
							autocomplete="new-password"
							placeholder={hasSavedApiKey ? 'Leave blank to keep saved key' : 'Paste Seerr API key'}
							aria-invalid={apiKeyError ? 'true' : undefined}
							aria-describedby={apiKeyError ? 'seerr-api-key-error seerr-api-key-help' : 'seerr-api-key-help'}
							class={cn(
								'h-9 w-full rounded-lg border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60',
								apiKey.length > 0 && 'pr-9',
								apiKeyError ? 'border-danger' : 'border-input-border'
							)}
						/>
						{#if apiKey.length > 0}
							<button
								type="button"
								aria-label={showApiKey ? 'Hide API key' : 'Show API key'}
								disabled={saving || testing}
								onclick={() => (showApiKey = !showApiKey)}
								class="absolute right-1 top-1 inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-50 motion-reduce:transition-none"
							>
								<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
									<span class="miru-icon-swap-layer" data-active={showApiKey ? 'true' : 'false'}>
										<EyeOff class="h-3.5 w-3.5" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!showApiKey ? 'true' : 'false'}>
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
						{#if hasSavedApiKey}
							Encrypted at rest. Leave blank to keep it, or paste a new key to rotate.
						{:else}
							Copy from Seerr under <span class="font-medium text-fg-secondary">Settings → General → API Key</span>.
						{/if}
					</p>
				</div>
			</div>

			<div class="flex flex-col gap-3.5 border-t border-border pt-4">
				<div class="flex flex-col gap-1.5 text-xs">
					<div class="flex min-h-6 items-center justify-between gap-2">
						<label for="seerr-external-url-input" class="font-heading font-semibold text-fg-primary">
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
						disabled={saving || testing}
						autocomplete="url"
						placeholder="https://requests.example.com"
						aria-invalid={externalUrlError ? 'true' : undefined}
						aria-describedby={externalUrlError ? 'seerr-external-url-error seerr-external-url-help' : 'seerr-external-url-help'}
						class={cn(
							'h-9 rounded-lg border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60',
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
								hasExternalUrlInput ? 'cursor-pointer text-fg-primary' : 'text-fg-secondary'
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
							{/if}
						</p>
					</div>
					<Switch
						id="seerr-show-external-url-to-viewers-switch"
						checked={hasExternalUrlInput && showExternalUrlToViewers}
						disabled={!hasExternalUrlInput || saving || testing}
						onCheckedChange={(v) => {
							showExternalUrlToViewers = v;
							clearFieldFeedback('showExternalUrlToViewers');
						}}
						aria-labelledby="seerr-show-external-url-to-viewers-label"
						aria-describedby="seerr-show-external-url-to-viewers-desc"
					/>
				</div>
			</div>

			{#if (config?.configured && config.updatedAtMs != null) || hasUnsavedChanges}
				<div class="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
					{#if config?.configured && config.updatedAtMs != null}
						<span>
							Last saved <Timestamp at={config.updatedAtMs} />
						</span>
					{/if}
					{#if config?.configured && hasUnsavedChanges}
						<Tag tone="warning">Unsaved changes</Tag>
					{/if}
				</div>
			{/if}

			<div class="flex flex-col-reverse gap-2.5 border-t border-border pt-3.5 sm:flex-row sm:items-center sm:justify-between">
				<div class="flex flex-wrap items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 md:min-h-0"
						disabled={testing || saving}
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
					{#if config?.configured}
						<ConfirmDestructiveButton
							id="delete-seerr-integration"
							title="Remove Seerr integration?"
							description={removeDescription}
							confirmLabel="Remove Seerr"
							busyLabel="Removing…"
							triggerLabel="Remove Seerr integration"
							onconfirm={handleRemove}
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Remove</span>
						</ConfirmDestructiveButton>
					{/if}
				</div>

				<Button
					type="submit"
					variant={!config?.configured || hasUnsavedChanges ? 'primary' : 'outline'}
					size="sm"
					disabled={saving || testing || !encryptionKeyConfigured}
					class="min-h-11 w-full sm:w-auto md:min-h-0"
				>
					{#if saving}
						<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
						<span>Saving…</span>
					{:else}
						<span>Save Settings</span>
					{/if}
				</Button>
			</div>
		</form>
	{/if}
				</div>
			{/if}
		</div>
	</section>
{/if}
