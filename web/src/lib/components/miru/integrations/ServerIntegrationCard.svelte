<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Info from '@lucide/svelte/icons/info';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ServerIntegrationConfigDto } from '$api/types';
	import type { InboundWebhookComposerPreset } from '$components/miru/inboundWebhookCatalog';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import IntegrationCollapsibleCard from './IntegrationCollapsibleCard.svelte';
	import ServerCompanionPluginSection from './ServerCompanionPluginSection.svelte';
	import ServerInboundWebhookSection from './ServerInboundWebhookSection.svelte';
	import Button from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import Tooltip from '$components/ui/Tooltip.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { formatCount } from '$lib/format/numbers';
	import { getProviderBadgeLabel } from '$lib/providers/core';
	import { invalidateMiruQueries } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	interface Props {
		source: ServerIntegrationConfigDto;
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		refreshing?: boolean;
		onOpenServers?: () => void;
		onEditServer?: (serverId: string, focusField?: 'externalUrl') => void;
		onReconnectServer?: (serverId: string) => void;
		onOpenInboundWebhooks?: (options?: InboundWebhookComposerPreset) => void;
		onUpdated: (updated: ServerIntegrationConfigDto) => void;
	}

	let {
		source,
		open = $bindable(false),
		onOpenChange,
		refreshing = false,
		onOpenServers,
		onEditServer,
		onReconnectServer,
		onOpenInboundWebhooks,
		onUpdated
	}: Props = $props();

	const badgePulses = createBadgePulseTracker();
	const key = $derived(`${source.sourceType}:${source.sourceInstanceId}`);
	const toastKey = $derived(`admin:integrations:server:${key}`);
	const headingId = $derived(`server-integration-heading-${source.sourceType}-${source.sourceInstanceId}`);
	const panelId = $derived(`server-integration-body-${source.sourceType}-${source.sourceInstanceId}`);
	const providerBadgeLabel = $derived(getProviderBadgeLabel(source.sourceType));
	const envMediaRequestsEnabled = $derived(capabilitiesStore.mediaRequestsEnabled);
	const envReportedIssuesEnabled = $derived(capabilitiesStore.reportedIssuesEnabled);
	const envTriageEnabled = $derived(capabilitiesStore.mediaRequestTriageEnabled);
	const integrationSummary = $derived.by(() => {
		const parts: string[] = [];
		if (source.supportsRequests && envMediaRequestsEnabled) parts.push('media requests');
		if (source.supportsIssues && envReportedIssuesEnabled) parts.push('reported issues');
		if (source.supportsCompanionPlugin) parts.push('companion plugin');
		if (source.supportsInboundWebhookAutoConfig) parts.push('instant sync webhook');
		if (parts.length === 0) return `Manage integration settings for ${source.displayName}.`;
		if (parts.length === 1) {
			const only = parts[0];
			return `${only.charAt(0).toUpperCase()}${only.slice(1)} synced from ${source.displayName}.`;
		}
		const head = parts.slice(0, -1).join(', ');
		const tail = parts[parts.length - 1];
		const joined = parts.length === 2 ? `${head} and ${tail}` : `${head}, and ${tail}`;
		return `${joined.charAt(0).toUpperCase()}${joined.slice(1)}.`;
	});

	let optimisticRequestsEnabled = $state<boolean | null>(null);
	let optimisticIssuesEnabled = $state<boolean | null>(null);
	let optimisticShowExternalUrlToViewers = $state<boolean | null>(null);
	let writeChain: Promise<void> = Promise.resolve();
	let requestsWriteSeq = 0;
	let issuesWriteSeq = 0;
	let viewerLinksWriteSeq = 0;
	let destroyed = false;

	onDestroy(() => {
		destroyed = true;
		for (const suffix of ['requests', 'issues', 'viewer-links'] as const) {
			toastsStore.dismissByDedupeKey(`${toastKey}:${suffix}`, { onlyErrors: true });
		}
	});

	const showRequestsToggle = $derived(source.supportsRequests && envMediaRequestsEnabled);
	const showIssuesToggle = $derived(source.supportsIssues && envReportedIssuesEnabled);
	const anyVisibleToggle = $derived(showRequestsToggle || showIssuesToggle);

	const displayedRequestsEnabled = $derived(
		optimisticRequestsEnabled ?? source.requestsEnabled
	);
	const displayedIssuesEnabled = $derived(
		optimisticIssuesEnabled ?? source.issuesEnabled
	);
	const displayedShowExternalUrlToViewers = $derived(
		source.hasExternalUrl &&
			(optimisticShowExternalUrlToViewers ?? source.showExternalUrlToViewers)
	);

	const latestSyncedAtMs = $derived.by((): number | null => {
		const times = [
			displayedRequestsEnabled ? source.requestsLastSyncedAtMs : null,
			displayedIssuesEnabled ? source.issuesLastSyncedAtMs : null
		].filter((t): t is number => typeof t === 'number' && t > 0);
		return times.length > 0 ? Math.max(...times) : null;
	});

	const statusBadge = $derived.by((): {
		tone: 'success' | 'warning' | 'danger' | 'neutral';
		label: string;
	} => {
		if (!anyVisibleToggle) {
			return { tone: 'neutral', label: 'Connected' };
		}
		const reqOn = showRequestsToggle && displayedRequestsEnabled;
		const issOn = showIssuesToggle && displayedIssuesEnabled;
		if (!reqOn && !issOn) {
			return { tone: 'warning', label: 'Paused' };
		}
		if (
			(reqOn && source.requestsAccessMode === 'UNAVAILABLE') ||
			(issOn && source.issuesAccessMode === 'UNAVAILABLE')
		) {
			return { tone: 'danger', label: 'Unavailable' };
		}
		if (
			(reqOn && source.requestsAccessMode === 'FULL') ||
			(issOn && source.issuesAccessMode === 'FULL')
		) {
			return { tone: 'success', label: 'Active' };
		}
		if (
			(reqOn && source.requestsAccessMode === 'READ_ONLY') ||
			(issOn && source.issuesAccessMode === 'READ_ONLY')
		) {
			return { tone: 'neutral', label: 'Read-only' };
		}
		if (
			(reqOn && source.requestsAccessMode === 'COUNTS_ONLY') ||
			(issOn && source.issuesAccessMode === 'COUNTS_ONLY')
		) {
			return { tone: 'neutral', label: 'Counts only' };
		}
		const reqActivating = optimisticRequestsEnabled === true && !source.requestsEnabled;
		const issActivating = optimisticIssuesEnabled === true && !source.issuesEnabled;
		if (
			(reqOn && !reqActivating && source.requestsAccessMode === 'DISABLED') ||
			(issOn && !issActivating && source.issuesAccessMode === 'DISABLED')
		) {
			return { tone: 'warning', label: 'Disabled upstream' };
		}
		return { tone: 'success', label: 'Active' };
	});

	const syncPaused = $derived(
		anyVisibleToggle &&
			!(showRequestsToggle && displayedRequestsEnabled) &&
			!(showIssuesToggle && displayedIssuesEnabled)
	);

	const showReadOnlyKeyScopeCallout = $derived(
		(showRequestsToggle &&
			displayedRequestsEnabled &&
			envTriageEnabled &&
			source.requestsAccessMode === 'READ_ONLY' &&
			source.requestsSupportedDecisions.length > 0) ||
			(showIssuesToggle &&
				displayedIssuesEnabled &&
				source.issuesAccessMode === 'COUNTS_ONLY')
	);

	const activeErrorMessage = $derived.by((): string | null => {
		const errors: string[] = [];
		if (showRequestsToggle && displayedRequestsEnabled && source.requestsLastError) {
			errors.push(`Requests: ${source.requestsLastError}`);
		}
		if (showIssuesToggle && displayedIssuesEnabled && source.issuesLastError) {
			errors.push(`Issues: ${source.issuesLastError}`);
		}
		return errors.length > 0 ? errors.join(' · ') : null;
	});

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

	function persistPatch(
		field: 'requests' | 'issues' | 'viewer-links',
		patch: {
			requestsEnabled?: boolean;
			issuesEnabled?: boolean;
			showExternalUrlToViewers?: boolean;
		},
		successLabel: string
	) {
		const targetSourceType = source.sourceType;
		const targetInstanceId = source.sourceInstanceId;
		const targetDisplayName = source.displayName;
		const targetToastKey = `${toastKey}:${field}`;

		const reqSeq = patch.requestsEnabled !== undefined ? ++requestsWriteSeq : null;
		const issSeq = patch.issuesEnabled !== undefined ? ++issuesWriteSeq : null;
		const linksSeq = patch.showExternalUrlToViewers !== undefined ? ++viewerLinksWriteSeq : null;

		if (patch.requestsEnabled !== undefined) optimisticRequestsEnabled = patch.requestsEnabled;
		if (patch.issuesEnabled !== undefined) optimisticIssuesEnabled = patch.issuesEnabled;
		if (patch.showExternalUrlToViewers !== undefined) {
			optimisticShowExternalUrlToViewers = patch.showExternalUrlToViewers;
		}

		writeChain = writeChain.then(async () => {
			try {
				const updated = unwrap(
					await api.PUT('/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}', {
						params: {
							path: {
								sourceType: targetSourceType,
								sourceInstanceId: targetInstanceId
							}
						},
						body: patch
					})
				);
				invalidateFeatureQueries();
				if (destroyed) return;
				onUpdated(updated);
				if (reqSeq !== null && requestsWriteSeq === reqSeq) optimisticRequestsEnabled = null;
				if (issSeq !== null && issuesWriteSeq === issSeq) optimisticIssuesEnabled = null;
				if (linksSeq !== null && viewerLinksWriteSeq === linksSeq) {
					optimisticShowExternalUrlToViewers = null;
				}
				if (patch.requestsEnabled === true || patch.issuesEnabled === true) {
					badgePulses.trigger('server-status');
				}
				toastsStore.push({
					variant: 'compact',
					tone: 'success',
					title: successLabel,
					dedupeKey: targetToastKey,
					notifyInBackground: false
				});
			} catch (err) {
				if (destroyed) return;
				if (reqSeq !== null && requestsWriteSeq === reqSeq) optimisticRequestsEnabled = null;
				if (issSeq !== null && issuesWriteSeq === issSeq) optimisticIssuesEnabled = null;
				if (linksSeq !== null && viewerLinksWriteSeq === linksSeq) {
					optimisticShowExternalUrlToViewers = null;
				}
				const detail =
					err instanceof MiruApiError
						? err.detail
						: `Could not update settings for ${targetDisplayName}.`;
				toastsStore.push({
					variant: 'default',
					tone: 'error',
					title: `Couldn’t update ${targetDisplayName}`,
					detail,
					dedupeKey: targetToastKey,
					durationMs: null,
					notifyInBackground: false,
					action: {
						label: 'Retry',
						icon: 'retry',
						onclick: () => persistPatch(field, patch, successLabel)
					}
				});
			}
		});
	}
</script>

{#snippet serverMeta()}
	{#if latestSyncedAtMs != null}
		<span>
			Last synced <Timestamp at={latestSyncedAtMs} />
		</span>
	{/if}
{/snippet}

<IntegrationCollapsibleCard
	{headingId}
	{panelId}
	title={source.displayName}
	bind:open
	{onOpenChange}
	{refreshing}
	testId="server-integration-card"
	triggerTestId="server-integration-toggle"
	sourceKey={key}
	meta={latestSyncedAtMs != null ? serverMeta : undefined}
>
	{#snippet leadingIcon()}
		<ServerProviderGlyph serverType={source.sourceType} class="h-4 w-4 shrink-0" />
	{/snippet}

	{#snippet badges()}
		{#if providerBadgeLabel}
			<Tag tone="neutral">{providerBadgeLabel}</Tag>
		{/if}
		<StatusBadge tone={statusBadge.tone} confirmPulse={badgePulses.get('server-status')}>
			{statusBadge.label}
		</StatusBadge>
		{#if activeErrorMessage && statusBadge.tone !== 'danger'}
			<Tag tone="danger">Sync error</Tag>
		{/if}
		{#if showRequestsToggle && displayedRequestsEnabled}
			<Tag tone="neutral" mono>
				{formatCount(source.cachedRequestCount, 'request', 'requests')}
			</Tag>
		{/if}
		{#if showIssuesToggle && displayedIssuesEnabled}
			<Tag tone="neutral" mono>
				{formatCount(source.cachedIssueCount, 'issue', 'issues')}
			</Tag>
		{/if}
	{/snippet}

	{#snippet subtitle()}
		{integrationSummary}
	{/snippet}

	<div class="flex flex-col gap-4 p-4 sm:p-5">
		{#if showReadOnlyKeyScopeCallout}
			<div class="flex flex-col gap-2.5 rounded-lg border border-warning/40 bg-warning-soft/50 px-3.5 py-3 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between sm:gap-4">
				<div class="flex min-w-0 flex-1 items-start gap-2.5">
					<KeyRound class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
					<p class="leading-relaxed text-pretty">
						Connected with a read-only key (<code class="font-mono text-fg-primary">admin:monitor:read</code>). Switch to an unscoped admin API key to view full issues, approve requests, and set up webhooks or the companion plugin in one click — Miru manages a separate read-only key for live playback automatically.
					</p>
				</div>
				{#if onReconnectServer || onOpenServers}
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() =>
							onReconnectServer ? onReconnectServer(source.serverId) : onOpenServers?.()}
						class="ml-6 min-h-11 shrink-0 self-start bg-surface sm:ml-0 sm:min-h-8 sm:self-auto"
					>
						{onReconnectServer ? 'Switch API Key' : 'Open Servers'}
					</Button>
				{/if}
			</div>
		{/if}

		{#if activeErrorMessage}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2.5 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<p class="min-w-0 leading-relaxed break-words">
					Last sync error: {activeErrorMessage}
				</p>
			</div>
		{/if}

		{#if anyVisibleToggle}
			<div class="flex flex-col gap-2.5">
				<div class="flex flex-wrap items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Features</span>
					<div class="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
						{#if source.usesManagedRealtimeKey}
							<Tooltip
								side="top"
								align="end"
								class="max-w-[min(20rem,calc(100vw-1.5rem))]"
							>
								{#snippet trigger({ props })}
									<button
										type="button"
										{...props}
										aria-label="Auto realtime key details"
										class="inline-flex cursor-pointer items-center gap-1 rounded-md focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
									>
										<Tag tone="neutral">
											<span>Auto realtime key</span>
											<Info class="h-3 w-3 shrink-0 text-fg-muted" aria-hidden="true" />
										</Tag>
									</button>
								{/snippet}
								<p class="text-pretty">
									Miru uses your admin key for requests, issues, webhooks, and companion plugin pairing, and keeps a separate read-only
									<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-primary">admin:monitor:read</code>
									key for live playback updates.
								</p>
							</Tooltip>
						{/if}
						<span>Changes save automatically</span>
					</div>
				</div>
				{#if showRequestsToggle}
					<div class="flex flex-col gap-2 rounded-lg bg-elevated/60 px-3.5 py-3">
						<div class="flex items-center justify-between gap-3">
							<div class="min-w-0">
								<label
									for={`srv-requests-${key}`}
									id={`srv-requests-label-${key}`}
									class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary"
								>
									Enable requests
								</label>
								<p id={`srv-requests-desc-${key}`} class="mt-0.5 text-xs text-fg-muted text-pretty">
									Sync and show media requests from {source.displayName}.
									{#if !envTriageEnabled}
										<span class="mt-1 block text-fg-secondary">
											Inline triage is disabled via <code class="font-mono">MEDIA_REQUESTS_ALLOW_TRIAGE=false</code> (view-only).
										</span>
									{/if}
								</p>
							</div>
							<Switch
								id={`srv-requests-${key}`}
								checked={displayedRequestsEnabled}
								onCheckedChange={(v) =>
									persistPatch(
										'requests',
										{ requestsEnabled: v },
										v
											? `${source.displayName} requests enabled`
											: `${source.displayName} requests paused`
									)}
								aria-labelledby={`srv-requests-label-${key}`}
								aria-describedby={`srv-requests-desc-${key}`}
							/>
						</div>

						<div class="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-3 gap-y-2 border-t border-border/70 pt-2.5 sm:flex sm:items-center sm:justify-between">
							<div class="min-w-0 sm:flex-1">
								<label
									for={`srv-viewer-links-${key}`}
									id={`srv-viewer-links-label-${key}`}
									class={cn(
										'block font-heading text-xs font-semibold',
										source.hasExternalUrl && displayedRequestsEnabled
											? 'cursor-pointer text-fg-primary'
											: 'text-fg-secondary'
									)}
								>
									Show “Open in {source.displayName}” links to non-admin viewers
								</label>
								<p
									id={`srv-viewer-links-desc-${key}`}
									class="mt-0.5 text-xs text-fg-muted text-pretty"
								>
									Show external links on a viewer’s own requests in Media Details.
									{#if source.hasExternalUrl && source.externalUrl}
										<span class="mt-0.5 block">
											Links to <code class="font-mono text-fg-secondary break-all">{source.externalUrl}</code>
										</span>
									{:else if !source.hasExternalUrl}
										<span> Set a browser-reachable External URL for {source.displayName} to enable.</span>
									{:else if !displayedRequestsEnabled}
										<span> Enable requests above to show external links.</span>
									{/if}
								</p>
							</div>
							{#if !source.hasExternalUrl && (onEditServer || onOpenServers)}
								<Button
									type="button"
									variant="outline"
									size="sm"
									onclick={() =>
										onEditServer
											? onEditServer(source.serverId, 'externalUrl')
											: onOpenServers?.()}
									class="col-span-2 row-start-2 min-h-11 justify-self-start bg-surface sm:order-2 sm:min-h-8 sm:shrink-0"
								>
									{onEditServer ? 'Set External URL' : 'Open Servers'}
								</Button>
							{/if}
							<div class="col-start-2 row-start-1 justify-self-end sm:order-3 sm:shrink-0">
								<Switch
									id={`srv-viewer-links-${key}`}
									checked={displayedShowExternalUrlToViewers}
									disabled={!source.hasExternalUrl || !displayedRequestsEnabled}
									onCheckedChange={(v) =>
										persistPatch(
											'viewer-links',
											{ showExternalUrlToViewers: v },
											v ? 'Viewer links enabled' : 'Viewer links hidden'
										)}
									aria-labelledby={`srv-viewer-links-label-${key}`}
									aria-describedby={`srv-viewer-links-desc-${key}`}
								/>
							</div>
						</div>
					</div>
				{/if}

				{#if showIssuesToggle}
					<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
						<div class="min-w-0">
							<label
								for={`srv-issues-${key}`}
								id={`srv-issues-label-${key}`}
								class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary"
							>
								Enable issues
							</label>
							<p id={`srv-issues-desc-${key}`} class="mt-0.5 text-xs text-fg-muted text-pretty">
								Sync and show reported playback and media issues from {source.displayName}.
							</p>
						</div>
						<Switch
							id={`srv-issues-${key}`}
							checked={displayedIssuesEnabled}
							onCheckedChange={(v) =>
								persistPatch(
									'issues',
									{ issuesEnabled: v },
									v
										? `${source.displayName} issues enabled`
										: `${source.displayName} issues paused`
								)}
							aria-labelledby={`srv-issues-label-${key}`}
							aria-describedby={`srv-issues-desc-${key}`}
						/>
					</div>
				{/if}
			</div>
		{:else}
			<div
				role="note"
				class="rounded-lg bg-elevated/60 px-3.5 py-3 text-xs text-fg-muted text-pretty"
			>
				Media requests and reported issues are both disabled in your deployment configuration (<code class="font-mono text-fg-secondary">ENABLE_MEDIA_REQUESTS=false</code>, <code class="font-mono text-fg-secondary">ENABLE_REPORTED_ISSUES=false</code>).
			</div>
		{/if}

		{#if source.supportsCompanionPlugin}
			<ServerCompanionPluginSection
				{source}
				isScopedReadOnlyKey={showReadOnlyKeyScopeCallout}
				parentShowsScopedKeyCallout={showReadOnlyKeyScopeCallout}
				{onOpenServers}
				onReconnectServer={onReconnectServer ? () => onReconnectServer(source.serverId) : undefined}
				{onOpenInboundWebhooks}
			/>
		{/if}

		{#if source.supportsInboundWebhookAutoConfig}
			<ServerInboundWebhookSection
				{source}
				isScopedReadOnlyKey={showReadOnlyKeyScopeCallout}
				parentShowsScopedKeyCallout={showReadOnlyKeyScopeCallout}
				{syncPaused}
				{onOpenServers}
				onReconnectServer={onReconnectServer ? () => onReconnectServer(source.serverId) : undefined}
				{onOpenInboundWebhooks}
			/>
		{/if}
	</div>
</IntegrationCollapsibleCard>
