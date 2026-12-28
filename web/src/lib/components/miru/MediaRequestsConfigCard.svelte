<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Inbox from '@lucide/svelte/icons/inbox';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { MediaRequestConfigResponse, MediaRequestSourceConfigDto } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatCount } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';

	interface Props {
		onOpenTasks?: () => void;
		onOpenServers?: () => void;
	}

	let { onOpenTasks, onOpenServers }: Props = $props();

	let savingKeys = $state<Record<string, boolean>>({});
	let syncing = $state(false);
	let notice = $state<string | null>(null);
	let actionError = $state<string | null>(null);

	const configQuery = createMiruQuery<MediaRequestConfigResponse>(() => ({
		key: queryKeys.adminRequestsConfig(),
		cache: false,
		fallbackError: 'Could not load media server request settings.',
		fetcher: (signal) => api.GET('/api/v1/admin/requests/config', { signal }).then(unwrap)
	}));

	const sources = $derived(configQuery.data?.sources ?? []);
	const loading = $derived(configQuery.loading);
	const refreshing = $derived(configQuery.refreshing);
	const loadError = $derived(configQuery.error);
	const totalCached = $derived(
		sources.reduce((sum, src) => sum + (src.cachedRequestCount ?? 0), 0)
	);
	const anySaving = $derived(Object.keys(savingKeys).length > 0);

	function sourceKey(src: Pick<MediaRequestSourceConfigDto, 'sourceType' | 'sourceInstanceId'>): string {
		return `${src.sourceType}:${src.sourceInstanceId}`;
	}

	function sourceStatusBadge(
		src: MediaRequestSourceConfigDto,
		busy = false
	): {
		tone: 'success' | 'warning' | 'danger' | 'neutral';
		label: string;
	} {
		if (!src.syncEnabled) return { tone: 'warning', label: 'Paused' };
		if (busy && src.accessMode === 'DISABLED') return { tone: 'neutral', label: 'Updating…' };
		switch (src.accessMode) {
			case 'FULL':
				return { tone: 'success', label: 'Full access' };
			case 'READ_ONLY':
				return { tone: 'neutral', label: 'Read-only' };
			case 'COUNTS_ONLY':
				return { tone: 'neutral', label: 'Counts only' };
			case 'DISABLED':
				return { tone: 'warning', label: 'Disabled upstream' };
			case 'UNAVAILABLE':
				return { tone: 'danger', label: 'Unavailable' };
			default:
				return { tone: 'neutral', label: src.accessMode };
		}
	}

	async function updateSource(
		src: MediaRequestSourceConfigDto,
		patch: Partial<{
			syncEnabled: boolean;
			allowTriage: boolean;
			showExternalUrlToViewers: boolean;
		}>
	) {
		const key = sourceKey(src);
		if (savingKeys[key]) return;
		savingKeys = { ...savingKeys, [key]: true };
		actionError = null;
		notice = null;
		const nextSyncEnabled = patch.syncEnabled ?? src.syncEnabled;
		const nextAllowTriage = patch.allowTriage ?? src.allowTriage;
		const nextShowToViewers =
			src.hasExternalUrl && (patch.showExternalUrlToViewers ?? src.showExternalUrlToViewers);

		const previousItem = src;
		configQuery.setData((prev) =>
			prev
				? {
						sources: prev.sources.map((item) =>
							sourceKey(item) === key
								? {
										...item,
										syncEnabled: nextSyncEnabled,
										allowTriage: nextAllowTriage,
										showExternalUrlToViewers: nextShowToViewers
									}
								: item
						)
					}
				: prev
		);

		try {
			const updated = await api
				.PUT('/api/v1/admin/requests/config/{sourceType}/{sourceInstanceId}', {
					params: {
						path: {
							sourceType: src.sourceType,
							sourceInstanceId: src.sourceInstanceId
						}
					},
					body: {
						syncEnabled: nextSyncEnabled,
						allowTriage: nextAllowTriage,
						showExternalUrlToViewers: nextShowToViewers
					}
				})
				.then(unwrap);

			configQuery.setData((prev) =>
				prev
					? {
							sources: prev.sources.map((item) => (sourceKey(item) === key ? updated : item))
						}
					: prev
			);
			void invalidateMiruQueries(
				'admin:requests:',
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			notice = `Updated request settings for ${updated.displayName}.`;
		} catch (err) {
			configQuery.setData((prev) =>
				prev
					? {
							sources: prev.sources.map((item) => (sourceKey(item) === key ? previousItem : item))
						}
					: prev
			);
			actionError =
				err instanceof MiruApiError
					? err.detail
					: `Could not update request settings for ${src.displayName}.`;
		} finally {
			const next = { ...savingKeys };
			delete next[key];
			savingKeys = next;
		}
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		actionError = null;
		notice = null;
		try {
			const res = await api.POST('/api/v1/admin/requests/sync').then(unwrap);
			if (res.sourcesFailed > 0) {
				actionError = res.summary || 'One or more media request sources failed to sync.';
			} else {
				notice = res.summary || 'Media requests synced.';
			}
			void invalidateMiruQueries(
				'admin:requests:',
				queryKeys.adminSeerrIntegration(),
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			await configQuery.refetch();
		} catch (err) {
			actionError =
				err instanceof MiruApiError ? err.detail : 'Could not sync media requests right now.';
		} finally {
			syncing = false;
		}
	}
</script>

<section
	aria-labelledby="media-server-requests-heading"
	data-testid="media-server-requests-config-panel"
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<span class="inline-flex items-center gap-2">
					<Inbox class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
					<h2
						id="media-server-requests-heading"
						class="font-heading text-sm font-semibold text-fg-primary"
					>
						Media Server Requests
					</h2>
				</span>
				{#if configQuery.data && sources.length > 1}
					<Tag tone="neutral" mono>
						{formatCount(totalCached, 'cached request', 'cached requests')}
					</Tag>
				{:else if loading}
					<Skeleton inline rounded="full" class="h-5 w-24" />
				{/if}
			</div>
			<p class="mt-1 text-xs leading-relaxed text-fg-muted text-pretty">
				Configure request syncing, inline triage actions, and viewer deep-links for connected media servers.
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
				disabled={loading || syncing || anySaving || sources.length === 0}
				onclick={() => void triggerSync()}
			>
				<RefreshCw
					class={cn('h-3.5 w-3.5', syncing && 'animate-spin motion-reduce:animate-none')}
					aria-hidden="true"
				/>
				<span>{syncing ? 'Syncing…' : 'Sync now'}</span>
			</Button>
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={loading || refreshing || syncing || anySaving}
				aria-label="Refresh media server request settings"
				title="Refresh settings"
				onclick={() => void configQuery.refetch()}
				class="px-2"
			>
				<RefreshCw
					class={cn('h-3.5 w-3.5', refreshing && 'animate-spin motion-reduce:animate-none')}
					aria-hidden="true"
				/>
			</Button>
		</div>
	</div>

	{#if loadError && configQuery.data}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="media-server-requests-refresh-error"
			class="flex items-start justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
				<p class="min-w-0 leading-relaxed break-words">{loadError}</p>
			</div>
			<Button type="button" variant="outline" size="sm" onclick={() => void configQuery.refetch()}>
				Retry
			</Button>
		</div>
	{/if}

	{#if actionError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="media-server-requests-error"
			class="flex items-start justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
				<p class="min-w-0 leading-relaxed break-words">{actionError}</p>
			</div>
			<button
				type="button"
				aria-label="Dismiss error"
				onclick={() => (actionError = null)}
				class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if notice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			data-testid="media-server-requests-notice"
			class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<div class="flex min-w-0 items-start gap-2">
				<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<p class="min-w-0 leading-relaxed">{notice}</p>
			</div>
			<button
				type="button"
				aria-label="Dismiss notice"
				onclick={() => (notice = null)}
				class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if loading && !configQuery.data}
		<div role="status" aria-busy="true" class="flex flex-col gap-3 p-4">
			<span class="sr-only">Loading media server request settings…</span>
			<Skeleton tone="muted" rounded="lg" class="h-24 w-full" />
		</div>
	{:else if loadError && !configQuery.data}
		<div class="p-4">
			<EmptyState
				compact
				icon={AlertTriangle}
				title="Couldn't load media server request settings"
				description={loadError}
				action={{ label: 'Retry', onclick: () => void configQuery.refetch() }}
			/>
		</div>
	{:else if sources.length === 0}
		<div class="p-4">
			<EmptyState
				compact
				icon={Inbox}
				title="No request-capable media servers connected"
				description="Connect a Silo server in Servers to sync and manage native media requests."
				action={onOpenServers ? { label: 'Open Servers', onclick: onOpenServers } : undefined}
			/>
		</div>
	{:else}
		<div class="divide-y divide-border">
			{#each sources as src (sourceKey(src))}
				{@const key = sourceKey(src)}
				{@const busy = Boolean(savingKeys[key])}
				{@const badge = sourceStatusBadge(src, busy)}
				{@const readOnlyKeyScope =
					!busy &&
					src.syncEnabled &&
					src.allowTriage &&
					src.accessMode === 'READ_ONLY' &&
					src.supportedDecisions.length > 0}
				<div
					data-testid="media-server-request-source"
					data-source-key={key}
					class={cn(
						'flex flex-col gap-4 p-4 transition-opacity duration-150 motion-reduce:transition-none',
						refreshing && 'opacity-65'
					)}
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<p class="font-heading text-sm font-semibold text-fg-primary">
								{src.displayName}
							</p>
							<ServerBadge serverType={src.sourceType} compact />
							<StatusBadge tone={badge.tone}>{badge.label}</StatusBadge>
							<Tag tone="neutral" mono>
								{formatCount(src.cachedRequestCount, 'cached request', 'cached requests')}
							</Tag>
							{#if src.usesManagedRealtimeKey}
								<Tag tone="accent">Auto realtime key</Tag>
							{/if}
						</div>
						{#if src.lastSyncedAtMs != null}
							<span class="text-xs text-fg-muted">
								Last synced <Timestamp at={src.lastSyncedAtMs} />
							</span>
						{/if}
					</div>

					{#if readOnlyKeyScope}
						<div class="flex flex-col gap-2.5 rounded-lg border border-warning/40 bg-warning-soft/50 px-3.5 py-3 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between sm:gap-4">
							<div class="flex min-w-0 flex-1 items-start gap-2.5">
								<KeyRound class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
								<p class="leading-relaxed text-pretty">
									Connected with a scoped read-only key (<code class="font-mono text-fg-primary">admin:monitor:read</code>). Switch to an unscoped admin API key in Servers to enable inline approvals — Miru automatically manages a temporary scoped key for realtime WebSocket updates.
								</p>
							</div>
							{#if onOpenServers}
								<Button
									type="button"
									variant="outline"
									size="sm"
									onclick={onOpenServers}
									class="ml-6 shrink-0 self-start bg-surface sm:ml-0 sm:self-auto"
								>
									Open Servers
								</Button>
							{/if}
						</div>
					{:else if src.usesManagedRealtimeKey}
						<p class="text-xs text-fg-muted text-pretty">
							Using your full-access admin key for requests and an auto-managed <code class="font-mono text-fg-secondary">admin:monitor:read</code> key for realtime WebSocket updates.
						</p>
					{/if}

					{#if src.lastError}
						<p class="text-xs text-danger break-words">
							Last sync error: {src.lastError}
						</p>
					{/if}

					<div class="grid gap-3">
						<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
							<div class="min-w-0">
								<label
									for={`req-sync-${key}`}
									id={`req-sync-label-${key}`}
									class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary"
								>
									Sync requests
								</label>
								<p id={`req-sync-desc-${key}`} class="mt-0.5 text-xs text-fg-muted text-pretty">
									Pull new and updated requests from {src.displayName} automatically. Pause anytime without disconnecting the server.
								</p>
							</div>
							<Switch
								id={`req-sync-${key}`}
								checked={src.syncEnabled}
								disabled={busy}
								onCheckedChange={(v) => void updateSource(src, { syncEnabled: v })}
								aria-labelledby={`req-sync-label-${key}`}
								aria-describedby={`req-sync-desc-${key}`}
							/>
						</div>

						<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
							<div class="min-w-0">
								<label
									for={`req-triage-${key}`}
									id={`req-triage-label-${key}`}
									class={cn(
										'block font-heading text-xs font-semibold',
										src.syncEnabled ? 'cursor-pointer text-fg-primary' : 'text-fg-secondary'
									)}
								>
									Allow inline triage actions
								</label>
								<p id={`req-triage-desc-${key}`} class="mt-0.5 text-xs text-fg-muted text-pretty">
									Allow admins to approve, decline, retry, or cancel {src.displayName} requests directly from Miru. Turn off to keep Miru view-only.
									{#if !src.syncEnabled}
										<span>Enable syncing above to change triage settings.</span>
									{/if}
								</p>
							</div>
							<Switch
								id={`req-triage-${key}`}
								checked={src.allowTriage}
								disabled={busy || !src.syncEnabled}
								onCheckedChange={(v) => void updateSource(src, { allowTriage: v })}
								aria-labelledby={`req-triage-label-${key}`}
								aria-describedby={`req-triage-desc-${key}`}
							/>
						</div>

						<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
							<div class="min-w-0">
								<label
									for={`req-viewer-links-${key}`}
									id={`req-viewer-links-label-${key}`}
									class={cn(
										'block font-heading text-xs font-semibold',
										src.hasExternalUrl ? 'cursor-pointer text-fg-primary' : 'text-fg-secondary'
									)}
								>
									Show “Open in {src.displayName}” links to non-admin viewers
								</label>
								<p
									id={`req-viewer-links-desc-${key}`}
									class="mt-0.5 text-xs text-fg-muted text-pretty"
								>
									Show external links on a viewer’s own requests in Media Details.
									{#if !src.hasExternalUrl}
										<span>
											Set an External URL for {src.displayName} in
											{#if onOpenServers}
												<button
													type="button"
													onclick={onOpenServers}
													class="inline cursor-pointer text-left font-heading font-semibold text-accent-hi underline underline-offset-2 hover:opacity-85 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
												>
													Servers
												</button>
											{:else}
												Servers
											{/if}
											to enable.
										</span>
									{/if}
								</p>
							</div>
							<Switch
								id={`req-viewer-links-${key}`}
								checked={src.hasExternalUrl && src.showExternalUrlToViewers}
								disabled={busy || !src.hasExternalUrl}
								onCheckedChange={(v) => void updateSource(src, { showExternalUrlToViewers: v })}
								aria-labelledby={`req-viewer-links-label-${key}`}
								aria-describedby={`req-viewer-links-desc-${key}`}
							/>
						</div>
					</div>
				</div>
			{/each}
		</div>
	{/if}
</section>
