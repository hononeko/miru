<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plug from '@lucide/svelte/icons/plug';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import X from '@lucide/svelte/icons/x';
	import { Switch } from 'bits-ui';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ExternalIntegrationTestResponse, SeerrConfigResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn, formatCount } from '$lib/utils';

	let baseUrl = $state('');
	let apiKey = $state('');
	let enabled = $state(true);

	let saving = $state(false);
	let testing = $state(false);
	let formError = $state<string | null>(null);
	let notice = $state<string | null>(null);
	let testResult = $state<ExternalIntegrationTestResponse | null>(null);
	let hydratedSignature = $state<string | null>(null);

	const seerrQuery = createMiruQuery<SeerrConfigResponse>(() => ({
		key: queryKeys.adminSeerrIntegration(),
		cache: false,
		fallbackError: 'Failed to load Seerr integration settings.',
		fetcher: (signal) => api.GET('/api/v1/admin/integrations/seerr', { signal }).then(unwrap)
	}));

	const config = $derived(seerrQuery.data ?? null);
	const loading = $derived(seerrQuery.loading);
	const refreshing = $derived(seerrQuery.refreshing);
	const loadError = $derived(seerrQuery.error);
	const encryptionKeyConfigured = $derived(config?.encryptionKeyConfigured ?? true);
	const hasSavedApiKey = $derived(config?.hasApiKey === true);

	const statusBadge = $derived.by((): { tone: 'success' | 'warning' | 'neutral'; label: string } => {
		if (!config?.configured) return { tone: 'neutral', label: 'Not configured' };
		return config.enabled
			? { tone: 'success', label: 'Enabled' }
			: { tone: 'warning', label: 'Paused' };
	});

	function hydrateFromConfig(next: SeerrConfigResponse, force = false) {
		const sig = `${next.configured}:${next.baseUrl ?? ''}:${next.enabled}:${next.updatedAtMs ?? ''}`;
		if (!force && hydratedSignature === sig) return;
		hydratedSignature = sig;
		baseUrl = next.baseUrl ?? '';
		apiKey = '';
		enabled = next.configured ? next.enabled : true;
	}

	$effect(() => {
		if (config) {
			hydrateFromConfig(config);
		}
	});

	async function handleTestConnection() {
		if (testing || saving) return;
		formError = null;
		notice = null;
		testResult = null;

		const trimmedUrl = baseUrl.trim();
		const trimmedKey = apiKey.trim();
		if (!config?.configured && !trimmedUrl) {
			formError = 'Seerr base URL is required.';
			return;
		}
		if (!hasSavedApiKey && !trimmedKey) {
			formError = 'Seerr API key is required.';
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
			formError = err instanceof MiruApiError ? err.detail : 'Seerr connection test failed.';
		} finally {
			testing = false;
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (saving || testing) return;

		formError = null;
		notice = null;
		testResult = null;

		const trimmedUrl = baseUrl.trim();
		const trimmedKey = apiKey.trim();
		if (!trimmedUrl) {
			formError = 'Seerr base URL is required.';
			return;
		}
		if (!hasSavedApiKey && !trimmedKey) {
			formError = 'Seerr API key is required.';
			return;
		}
		if (!encryptionKeyConfigured) {
			formError = 'MIRU_ENCRYPTION_KEY (at least 32 characters) must be configured before saving API keys.';
			return;
		}

		saving = true;
		try {
			const saved = await api
				.PUT('/api/v1/admin/integrations/seerr', {
					body: {
						baseUrl: trimmedUrl,
						apiKey: trimmedKey || null,
						enabled
					}
				})
				.then(unwrap);
			seerrQuery.setData(saved);
			hydrateFromConfig(saved, true);
			notice = saved.enabled
				? 'Saved Seerr integration settings. Scheduled request sync is active in Admin → Tasks.'
				: 'Saved Seerr integration settings (sync paused).';
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to save Seerr integration settings.';
		} finally {
			saving = false;
		}
	}

	async function handleRemove(): Promise<string | null> {
		formError = null;
		notice = null;
		testResult = null;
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
			if (refreshed) {
				hydrateFromConfig(refreshed, true);
			} else {
				hydratedSignature = null;
				baseUrl = '';
				apiKey = '';
				enabled = true;
			}
			notice = 'Removed Seerr integration settings and cleared cached requests.';
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to remove Seerr integration settings.';
		}
	}
</script>

<section
	data-testid="seerr-integration-panel"
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-3.5">
		<div class="flex flex-wrap items-center gap-2">
			<Plug class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">Seerr</h2>
			{#if config}
				<StatusBadge tone={statusBadge.tone}>{statusBadge.label}</StatusBadge>
				{#if config.configured}
					<Tag tone="neutral" mono>
						{formatCount(config.cachedRequestCount, 'cached request', 'cached requests')}
					</Tag>
				{/if}
			{:else if loading}
				<Skeleton inline rounded="md" class="h-5 w-24" />
			{/if}
		</div>
		<Button
			type="button"
			variant="outline"
			size="sm"
			disabled={loading || refreshing || saving || testing}
			onclick={() => void seerrQuery.refetch()}
		>
			<RefreshCw
				class={cn('h-3.5 w-3.5', (loading || refreshing) && 'animate-spin motion-reduce:animate-none')}
				aria-hidden="true"
			/>
			<span>Refresh</span>
		</Button>
	</div>

	<div class="border-b border-border bg-elevated/35 px-4 py-2.5 text-xs text-fg-secondary">
		Connect a Seerr, Overseerr, or Jellyseerr instance to periodically sync media requests into Miru.
		Scheduled sync cadence and manual runs are managed under <span class="font-heading font-semibold text-fg-primary">Admin → Tasks</span>.
	</div>

	{#if loadError}
		<div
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
			<div>
				<p class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY is not configured</p>
				<p class="mt-0.5 text-xs text-pretty">
					Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (at least 32 characters) in your environment to save Seerr API keys encrypted at rest.
				</p>
			</div>
		</div>
	{/if}

	{#if notice}
		<div
			role="status"
			data-testid="seerr-notice"
			class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<div class="flex min-w-0 items-start gap-2">
				<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<p class="leading-relaxed">{notice}</p>
			</div>
			<button
				type="button"
				aria-label="Dismiss Seerr notice"
				onclick={() => (notice = null)}
				class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if loading && !config}
		<div class="flex flex-col gap-3 p-4">
			<Skeleton class="h-12 w-full rounded-lg" />
			<Skeleton class="h-9 w-full rounded-lg" />
			<Skeleton class="h-9 w-full rounded-lg" />
		</div>
	{:else}
		<form class="flex flex-col gap-4 p-4" onsubmit={handleSubmit}>
			{#if formError}
				<div
					role="alert"
					data-testid="seerr-form-error"
					class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span class="min-w-0 break-words">{formError}</span>
				</div>
			{/if}

			{#if testResult}
				<div
					role="status"
					data-testid="seerr-test-result"
					class={cn(
						'flex items-start gap-2 rounded-lg px-3 py-2 text-xs',
						testResult.ok ? 'bg-success-soft text-success' : 'bg-danger-soft text-danger'
					)}
				>
					{#if testResult.ok}
						<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{:else}
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{/if}
					<div class="min-w-0">
						<div class="font-medium">
							{testResult.message ?? (testResult.ok ? 'Connected to Seerr' : 'Connection failed')}
						</div>
					</div>
				</div>
			{/if}

			<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3 py-2.5">
				<div class="min-w-0">
					<div class="font-heading text-xs font-semibold text-fg-primary">Enable Seerr sync</div>
					<div class="text-xs text-fg-muted">
						Pull media request history on schedule and resolve titles and requesters in Miru.
					</div>
				</div>
				<Switch.Root
					checked={enabled}
					disabled={saving || testing}
					onCheckedChange={(v) => (enabled = v)}
					aria-label="Enable Seerr sync"
					class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on disabled:cursor-not-allowed disabled:opacity-50"
				>
					<Switch.Thumb
						class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-white shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-switch-knob-on"
					/>
				</Switch.Root>
			</div>

			<div class="grid gap-4 sm:grid-cols-2">
				<label class="flex flex-col gap-1.5 text-xs">
					<span class="font-heading font-semibold text-fg-primary">Base URL</span>
					<input
						id="seerr-base-url-input"
						type="url"
						bind:value={baseUrl}
						disabled={saving || testing}
						placeholder="http://seerr.local:5055"
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
					/>
					<span class="text-xs text-fg-muted">
						Internal or LAN URL reachable from Miru (HTTP or HTTPS, no trailing <code class="font-mono">/api/v1</code>).
					</span>
				</label>

				<label class="flex flex-col gap-1.5 text-xs">
					<span class="font-heading font-semibold text-fg-primary">API Key</span>
					<input
						id="seerr-api-key-input"
						type="password"
						bind:value={apiKey}
						disabled={saving || testing}
						autocomplete="new-password"
						placeholder={hasSavedApiKey
							? 'Saved (write-only) — leave blank to keep'
							: 'Enter Seerr API key'}
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
					/>
					<span class="text-xs text-fg-muted">
						Found in Seerr under <span class="font-medium text-fg-secondary">Settings → General → API Key</span>.
					</span>
				</label>
			</div>

			{#if config?.configured && config.updatedAtMs != null}
				<div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-fg-muted">
					<span>
						Updated <Timestamp at={config.updatedAtMs} />
					</span>
					<span aria-hidden="true">·</span>
					<span class="font-mono tabular-nums">
						{formatCount(config.cachedRequestCount, 'request', 'requests')} cached
					</span>
				</div>
			{/if}

			<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
				<div class="flex flex-wrap items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="sm"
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
							description="Remove saved Seerr credentials and clear Miru's cached Seerr requests. Your Seerr instance itself is not modified."
							confirmLabel="Remove Seerr"
							busyLabel="Removing…"
							triggerLabel="Remove Seerr integration"
							onconfirm={handleRemove}
						>
							<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
						</ConfirmDestructiveButton>
					{/if}
				</div>

				<Button
					type="submit"
					variant="primary"
					size="sm"
					disabled={saving || testing || !encryptionKeyConfigured}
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
</section>
