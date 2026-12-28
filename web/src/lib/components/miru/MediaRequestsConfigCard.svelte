<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Inbox from '@lucide/svelte/icons/inbox';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Loader2 from '@lucide/svelte/icons/loader-2';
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

	interface SourceDraft {
		syncEnabled: boolean;
		allowTriage: boolean;
		showExternalUrlToViewers: boolean;
	}

	export interface MediaServerRequestsState {
		sourceCount: number;
		loading: boolean;
		refreshing: boolean;
		anySaving: boolean;
	}

	interface Props {
		onOpenServers?: () => void;
		onStateChange?: (state: MediaServerRequestsState) => void;
	}

	let { onOpenServers, onStateChange }: Props = $props();

	let drafts = $state<Record<string, SourceDraft>>({});
	let savingKeys = $state<Record<string, boolean>>({});
	let sourceNotices = $state<Record<string, string>>({});
	let sourceErrors = $state<Record<string, string>>({});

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
	const anySaving = $derived(Object.keys(savingKeys).length > 0);

	$effect(() => {
		onStateChange?.({
			sourceCount: sources.length,
			loading,
			refreshing,
			anySaving
		});
	});

	export async function refetch(): Promise<void> {
		await configQuery.refetch();
	}

	function sourceKey(src: Pick<MediaRequestSourceConfigDto, 'sourceType' | 'sourceInstanceId'>): string {
		return `${src.sourceType}:${src.sourceInstanceId}`;
	}

	function savedDraft(src: MediaRequestSourceConfigDto): SourceDraft {
		return {
			syncEnabled: src.syncEnabled,
			allowTriage: src.allowTriage,
			showExternalUrlToViewers: src.hasExternalUrl && src.showExternalUrlToViewers
		};
	}

	function getDraft(src: MediaRequestSourceConfigDto): SourceDraft {
		const key = sourceKey(src);
		const existing = drafts[key];
		if (!existing) return savedDraft(src);
		return {
			...existing,
			showExternalUrlToViewers: src.hasExternalUrl && existing.showExternalUrlToViewers
		};
	}

	function isDirty(src: MediaRequestSourceConfigDto): boolean {
		const draft = getDraft(src);
		const saved = savedDraft(src);
		return (
			draft.syncEnabled !== saved.syncEnabled ||
			draft.allowTriage !== saved.allowTriage ||
			draft.showExternalUrlToViewers !== saved.showExternalUrlToViewers
		);
	}

	function patchDraft(src: MediaRequestSourceConfigDto, patch: Partial<SourceDraft>) {
		const key = sourceKey(src);
		const current = getDraft(src);
		const next: SourceDraft = {
			syncEnabled: patch.syncEnabled ?? current.syncEnabled,
			allowTriage: patch.allowTriage ?? current.allowTriage,
			showExternalUrlToViewers:
				src.hasExternalUrl && (patch.showExternalUrlToViewers ?? current.showExternalUrlToViewers)
		};
		drafts = { ...drafts, [key]: next };
		if (sourceErrors[key]) {
			const nextErrors = { ...sourceErrors };
			delete nextErrors[key];
			sourceErrors = nextErrors;
		}
		if (sourceNotices[key]) {
			const nextNotices = { ...sourceNotices };
			delete nextNotices[key];
			sourceNotices = nextNotices;
		}
	}

	function resetDraft(src: MediaRequestSourceConfigDto) {
		const key = sourceKey(src);
		const nextDrafts = { ...drafts };
		delete nextDrafts[key];
		drafts = nextDrafts;
		if (sourceErrors[key]) {
			const nextErrors = { ...sourceErrors };
			delete nextErrors[key];
			sourceErrors = nextErrors;
		}
	}

	function sourceStatusBadge(src: MediaRequestSourceConfigDto): {
		tone: 'success' | 'warning' | 'danger' | 'neutral';
		label: string;
	} {
		if (!src.syncEnabled) return { tone: 'warning', label: 'Paused' };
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

	async function saveSource(src: MediaRequestSourceConfigDto, event?: SubmitEvent) {
		event?.preventDefault();
		const key = sourceKey(src);
		if (savingKeys[key]) return;
		const draft = getDraft(src);
		savingKeys = { ...savingKeys, [key]: true };

		const clearedErrors = { ...sourceErrors };
		delete clearedErrors[key];
		sourceErrors = clearedErrors;

		const clearedNotices = { ...sourceNotices };
		delete clearedNotices[key];
		sourceNotices = clearedNotices;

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
						syncEnabled: draft.syncEnabled,
						allowTriage: draft.allowTriage,
						showExternalUrlToViewers: src.hasExternalUrl && draft.showExternalUrlToViewers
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
			const nextDrafts = { ...drafts };
			delete nextDrafts[key];
			drafts = nextDrafts;
			void invalidateMiruQueries(
				'admin:requests:',
				'libraries:zombie-requests:',
				'stats:request-funnel:',
				'stats:request-funnel-requesters:',
				'stats:request-funnel-me:'
			);
			sourceNotices = {
				...sourceNotices,
				[key]: `Saved request settings for ${updated.displayName}.`
			};
		} catch (err) {
			sourceErrors = {
				...sourceErrors,
				[key]:
					err instanceof MiruApiError
						? err.detail
						: `Could not update request settings for ${src.displayName}.`
			};
		} finally {
			const next = { ...savingKeys };
			delete next[key];
			savingKeys = next;
		}
	}
</script>

<div data-testid="media-server-requests-config-panel" class="divide-y divide-border">
	{#if loadError && configQuery.data}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="media-server-requests-refresh-error"
			class="flex items-start justify-between gap-2.5 bg-danger-soft px-4 py-2.5 text-xs text-danger"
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

	{#if loading && !configQuery.data}
		<div role="status" aria-busy="true" class="flex flex-col gap-3 p-4">
			<span class="sr-only">Loading media server request settings…</span>
			<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
			<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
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
		{#each sources as src (sourceKey(src))}
			{@const key = sourceKey(src)}
			{@const draft = getDraft(src)}
			{@const dirty = isDirty(src)}
			{@const busy = Boolean(savingKeys[key])}
			{@const badge = sourceStatusBadge(src)}
			{@const rowError = sourceErrors[key] ?? null}
			{@const rowNotice = sourceNotices[key] ?? null}
			{@const readOnlyKeyScope =
				src.syncEnabled &&
				src.allowTriage &&
				src.accessMode === 'READ_ONLY' &&
				src.supportedDecisions.length > 0}
			<form
				novalidate
				onsubmit={(e) => void saveSource(src, e)}
				data-testid="media-server-request-source"
				data-source-key={key}
				class={cn(
					'flex flex-col gap-4 p-4 transition-opacity duration-150 motion-reduce:transition-none',
					refreshing && 'opacity-65'
				)}
			>
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex flex-wrap items-center gap-2">
						<h3 class="font-heading text-sm font-semibold text-fg-primary">
							{src.displayName}
						</h3>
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

				{#if rowError}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="alert"
						data-testid="media-server-requests-error"
						class="flex items-start justify-between gap-2.5 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger"
					>
						<div class="flex min-w-0 items-start gap-2">
							<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
							<p class="min-w-0 leading-relaxed break-words">{rowError}</p>
						</div>
						<button
							type="button"
							aria-label="Dismiss error"
							onclick={() => {
								const next = { ...sourceErrors };
								delete next[key];
								sourceErrors = next;
							}}
							class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</div>
				{/if}

				{#if rowNotice}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="status"
						data-testid="media-server-requests-notice"
						class="flex items-start justify-between gap-3 rounded-lg bg-success-soft px-3 py-2.5 text-xs text-success"
					>
						<div class="flex min-w-0 items-start gap-2">
							<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							<p class="min-w-0 leading-relaxed">{rowNotice}</p>
						</div>
						<button
							type="button"
							aria-label="Dismiss notice"
							onclick={() => {
								const next = { ...sourceNotices };
								delete next[key];
								sourceNotices = next;
							}}
							class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</div>
				{/if}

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
							checked={draft.syncEnabled}
							disabled={busy}
							onCheckedChange={(v) => patchDraft(src, { syncEnabled: v })}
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
									draft.syncEnabled ? 'cursor-pointer text-fg-primary' : 'text-fg-secondary'
								)}
							>
								Allow inline triage actions
							</label>
							<p id={`req-triage-desc-${key}`} class="mt-0.5 text-xs text-fg-muted text-pretty">
								Allow admins to approve, decline, retry, or cancel {src.displayName} requests directly from Miru. Turn off to keep Miru view-only.
								{#if !draft.syncEnabled}
									<span> Enable syncing above to change triage settings.</span>
								{/if}
							</p>
						</div>
						<Switch
							id={`req-triage-${key}`}
							checked={draft.allowTriage}
							disabled={busy || !draft.syncEnabled}
							onCheckedChange={(v) => patchDraft(src, { allowTriage: v })}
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
							checked={src.hasExternalUrl && draft.showExternalUrlToViewers}
							disabled={busy || !src.hasExternalUrl}
							onCheckedChange={(v) => patchDraft(src, { showExternalUrlToViewers: v })}
							aria-labelledby={`req-viewer-links-label-${key}`}
							aria-describedby={`req-viewer-links-desc-${key}`}
						/>
					</div>
				</div>

				<div class="flex flex-col-reverse gap-2.5 pt-0.5 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
						{#if src.updatedAtMs != null}
							<span>
								Last saved <Timestamp at={src.updatedAtMs} />
							</span>
						{/if}
						{#if dirty}
							<Tag tone="warning">Unsaved changes</Tag>
						{/if}
					</div>

					<div class="flex flex-wrap items-center justify-end gap-2">
						{#if dirty}
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={busy}
								onclick={() => resetDraft(src)}
								class="min-h-11 md:min-h-0"
							>
								Discard changes
							</Button>
						{/if}
						<Button
							type="submit"
							variant={dirty ? 'primary' : 'outline'}
							size="sm"
							disabled={busy || !dirty}
							class="min-h-11 w-full sm:w-auto md:min-h-0"
						>
							{#if busy}
								<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
								<span>Saving…</span>
							{:else}
								<span>Save Settings</span>
							{/if}
						</Button>
					</div>
				</div>
			</form>
		{/each}
	{/if}
</div>
