<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Plug from '@lucide/svelte/icons/plug';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import { api, unwrap } from '$api/client';
	import type { ServerIntegrationConfigDto, ServerIntegrationsConfigResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import SeerrIntegrationCard, { type SeerrCardState } from './integrations/SeerrIntegrationCard.svelte';
	import ServerIntegrationCard from './integrations/ServerIntegrationCard.svelte';
	import type { InboundWebhookComposerPreset } from './inboundWebhookCatalog';

	interface Props {
		onOpenTasks?: () => void;
		onOpenServers?: () => void;
		onEditServer?: (serverId: string, focusField?: 'externalUrl') => void;
		onReconnectServer?: (serverId: string) => void;
		onOpenInboundWebhooks?: (options?: InboundWebhookComposerPreset) => void;
		seerrIntegrationEnabled?: boolean;
		showMediaServerIntegrations?: boolean;
	}

	let {
		onOpenTasks,
		onOpenServers,
		onEditServer,
		onReconnectServer,
		onOpenInboundWebhooks,
		seerrIntegrationEnabled = true,
		showMediaServerIntegrations = false
	}: Props = $props();

	let seerrCardRef = $state<SeerrIntegrationCard | null>(null);
	let seerrState = $state<SeerrCardState>({
		loading: false,
		refreshing: false,
		busy: false,
		configured: undefined
	});

	const serverIntegrationsQuery = createMiruQuery<ServerIntegrationsConfigResponse>(() => ({
		key: showMediaServerIntegrations ? queryKeys.adminServerIntegrations() : null,
		enabled: showMediaServerIntegrations,
		cache: false,
		fallbackError: 'Could not load media server integration settings.',
		fetcher: (signal) => api.GET('/api/v1/admin/integrations/servers', { signal }).then(unwrap)
	}));

	const serverSources = $derived(serverIntegrationsQuery.data?.servers ?? []);
	const hasAutoConfigWebhookCard = $derived(
		serverSources.some((src) => src.supportsInboundWebhookAutoConfig)
	);
	const showStripInboundWebhookLink = $derived(
		Boolean(onOpenInboundWebhooks) &&
			!hasAutoConfigWebhookCard &&
			(!seerrIntegrationEnabled || seerrState.configured === false)
	);
	const serversLoading = $derived(showMediaServerIntegrations && serverIntegrationsQuery.loading);
	const serversRefreshing = $derived(
		showMediaServerIntegrations && serverIntegrationsQuery.refreshing
	);
	const serversError = $derived(showMediaServerIntegrations ? serverIntegrationsQuery.error : null);

	const anyBusy = $derived(
		(seerrIntegrationEnabled && (seerrState.busy || seerrState.loading)) || serversLoading
	);
	const anyRefreshing = $derived(
		(seerrIntegrationEnabled && seerrState.refreshing) || serversRefreshing
	);

	function serverKey(src: Pick<ServerIntegrationConfigDto, 'sourceType' | 'sourceInstanceId'>): string {
		return `${src.sourceType}:${src.sourceInstanceId}`;
	}

	function handleServerUpdated(updated: ServerIntegrationConfigDto) {
		const updatedKey = serverKey(updated);
		serverIntegrationsQuery.setData((prev) =>
			prev
				? {
						servers: prev.servers.map((item) => (serverKey(item) === updatedKey ? updated : item))
					}
				: prev
		);
	}

	async function handleRefreshAll() {
		if (anyBusy || anyRefreshing) return;
		const tasks: Promise<unknown>[] = [];
		if (showMediaServerIntegrations) {
			tasks.push(serverIntegrationsQuery.refetch());
			tasks.push(invalidateMiruQueries('admin:integrations:servers:inbound-webhook:'));
		}
		if (seerrIntegrationEnabled && seerrCardRef) {
			tasks.push(seerrCardRef.refetch());
		}
		await Promise.all(tasks);
	}
</script>

{#if showMediaServerIntegrations || seerrIntegrationEnabled}
	<div class="flex flex-col gap-5" data-testid="integrations-hub">
		<!-- Hub orientation strip -->
		<div class="flex flex-col gap-2.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0 max-w-2xl flex-1">
				<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
					Choose which features each integration syncs. Turning one off pauses sync and hides its items without deleting cached records.
				</p>
				{#if capabilitiesStore.mediaRequestsEnabled || capabilitiesStore.reportedIssuesEnabled || onOpenTasks || showStripInboundWebhookLink}
					<div class="mt-1 flex flex-wrap items-center gap-x-4 gap-y-0.5 text-xs sm:mt-1.5 sm:gap-y-1">
						{#if capabilitiesStore.mediaRequestsEnabled}
							<a
								href="/requests"
								class="inline-flex min-h-11 min-w-11 items-center justify-center whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-0 sm:min-w-0 sm:justify-start"
							>
								Requests
							</a>
						{/if}
						{#if capabilitiesStore.reportedIssuesEnabled}
							<a
								href="/issues"
								class="inline-flex min-h-11 min-w-11 items-center justify-center whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-0 sm:min-w-0 sm:justify-start"
							>
								Issues
							</a>
						{/if}
						{#if onOpenTasks}
							<button
								type="button"
								onclick={onOpenTasks}
								class="inline-flex min-h-11 cursor-pointer items-center text-left whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-0"
							>
								Manage schedule in Tasks
							</button>
						{/if}
						{#if showStripInboundWebhookLink}
							<button
								type="button"
								onclick={() => onOpenInboundWebhooks?.()}
								class="inline-flex min-h-11 cursor-pointer items-center text-left whitespace-nowrap font-heading font-semibold text-accent-hi underline decoration-accent-hi/50 underline-offset-2 transition-colors hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-0"
							>
								Instant sync via Inbound Webhooks
							</button>
						{/if}
					</div>
				{/if}
			</div>

			<div class="flex shrink-0 items-center gap-1.5 self-start sm:self-auto">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={anyBusy || anyRefreshing}
					aria-label="Refresh integration settings"
					title="Refresh settings"
					onclick={() => void handleRefreshAll()}
					class="-ml-2 min-h-11 px-2 sm:ml-0 sm:min-h-8"
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', anyRefreshing && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					<span>Refresh</span>
				</Button>
			</div>
		</div>

		{#if serversError && serverIntegrationsQuery.data}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				data-testid="server-integrations-refresh-error"
				class="flex items-start justify-between gap-2.5 rounded-xl border border-danger/40 bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
					<p class="min-w-0 leading-relaxed break-words">{serversError}</p>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => void serverIntegrationsQuery.refetch()}
				>
					Retry
				</Button>
			</div>
		{/if}

		<!-- Connected media server integrations (e.g. Silo) -->
		{#if showMediaServerIntegrations}
			{#if serversLoading && !serverIntegrationsQuery.data}
				<div
					role="status"
					aria-busy="true"
					data-testid="server-integrations-skeleton"
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 sm:p-5"
				>
					<span class="sr-only">Loading media server integration settings…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
					<Skeleton tone="muted" rounded="lg" class="h-14 w-full" />
				</div>
			{:else if serversError && !serverIntegrationsQuery.data}
				<div class="rounded-xl border border-border bg-surface p-4 sm:p-5">
					<EmptyState
						compact
						icon={AlertTriangle}
						title="Couldn't load media server integrations"
						description={serversError}
						action={{ label: 'Retry', onclick: () => void serverIntegrationsQuery.refetch() }}
					/>
				</div>
			{:else if serverSources.length > 0}
				{#each serverSources as src (serverKey(src))}
					<ServerIntegrationCard
						source={src}
						refreshing={serversRefreshing}
						{onOpenServers}
						{onEditServer}
						{onReconnectServer}
						{onOpenInboundWebhooks}
						onUpdated={handleServerUpdated}
					/>
				{/each}
			{:else if !seerrIntegrationEnabled}
				<div class="rounded-xl border border-border bg-surface p-4 sm:p-5">
					<EmptyState
						compact
						icon={Plug}
						title="No integrations available"
						description="Connect a Silo server in Servers or enable an external integration in your deployment configuration."
						action={onOpenServers ? { label: 'Open Servers', onclick: onOpenServers } : undefined}
					/>
				</div>
			{/if}
		{/if}

		<!-- External integrations (Seerr, extensible to N future integrations) -->
		{#if seerrIntegrationEnabled}
			<SeerrIntegrationCard
				bind:this={seerrCardRef}
				onOpenInboundWebhooks={onOpenInboundWebhooks ? () => onOpenInboundWebhooks() : undefined}
				onStateChange={(state) => (seerrState = state)}
			/>
		{/if}
	</div>
{/if}
