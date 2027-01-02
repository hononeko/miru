<script lang="ts">
	import { untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Film from '@lucide/svelte/icons/film';
	import Library from '@lucide/svelte/icons/library';
	import Link2 from '@lucide/svelte/icons/link-2';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, unwrap } from '$api/client';
	import type {
		MediaRequestDetailResponse,
		MediaRequestItemDto,
		MediaRequestSourceInfoDto
	} from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatBytes, statBarScale } from '$lib/format/numbers';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import RequestActionControls from './RequestActionControls.svelte';
	import {
		formatDownloadMetrics,
		formatDownloadPhaseLabel,
		formatEventTypeLabel,
		formatRequestStatus,
		formatSeasonSummary,
		formatSourceActionLabel,
		formatTargetStatus,
		formatTimelineActor,
		requesterProfileHref,
		safeRequestExternalUrl,
		type RequestDecisionKind,
		type RequestDecisionResult
	} from './requestHelpers';

	type Props = {
		requestId: string | null;
		fallbackItem?: MediaRequestItemDto | null;
		sources?: ReadonlyArray<MediaRequestSourceInfoDto>;
		busyAction?: RequestDecisionKind | null;
		pendingApproval?: boolean;
		onClose: () => void;
		onCloseAutoFocus?: (e: Event) => void;
		onUndoApproval?: (id: string) => void;
		onDecision: (
			item: MediaRequestItemDto,
			kind: RequestDecisionKind,
			reason?: string
		) => Promise<RequestDecisionResult | void> | RequestDecisionResult | void;
	};

	let {
		requestId,
		fallbackItem = null,
		sources = [],
		busyAction = null,
		pendingApproval = false,
		onClose,
		onCloseAutoFocus,
		onUndoApproval,
		onDecision
	}: Props = $props();

	const featureAllowed = $derived(!capabilitiesStore.loaded || capabilitiesStore.mediaRequestsEnabled);
	const open = $derived(requestId !== null && featureAllowed);
	let nestedPopoverOpen = $state(false);

	const detailQuery = createMiruQuery<MediaRequestDetailResponse>(() => {
		const id = requestId;
		return {
			key: id && featureAllowed ? queryKeys.adminRequestDetail(id) : null,
			enabled: id !== null && featureAllowed,
			cache: false,
			fallbackError: "Couldn't load request details.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/requests/{id}', {
						params: { path: { id: id! } },
						signal
					})
					.then(unwrap)
		};
	});

	const item = $derived(detailQuery.data?.item ?? fallbackItem ?? null);

	let lastAppliedFallbackItem: MediaRequestItemDto | null = null;
	$effect(() => {
		const fb = fallbackItem;
		const activeId = requestId;
		if (!fb || !activeId || fb.id !== activeId) {
			lastAppliedFallbackItem = null;
			return;
		}
		if (fb === lastAppliedFallbackItem) return;
		lastAppliedFallbackItem = fb;
		untrack(() => {
			if (detailQuery.data && detailQuery.data.item.id === fb.id && detailQuery.data.item !== fb) {
				detailQuery.setData((prev) => (prev ? { ...prev, item: fb } : prev));
			}
		});
	});
	const sourceInfo = $derived(
		item
			? (sources.find(
					(src) =>
						src.sourceType === item.sourceType &&
						src.sourceInstanceId === item.sourceInstanceId
				) ?? null)
			: null
	);
	const sourceSupportsDecisions = $derived(
		sourceInfo ? sourceInfo.supportedDecisions.length > 0 : true
	);
	const triageDisabledByAdmin = $derived(sourceInfo?.triageDisabledByAdmin ?? false);
	const status = $derived(item ? formatRequestStatus(item.requestStatus, item.mediaStatus) : null);
	const seasonSummary = $derived(
		item && item.mediaType === 'tv' ? formatSeasonSummary(item.seasons) : null
	);
	const profileHref = $derived(item ? requesterProfileHref(item) : null);
	const primaryExternalUrl = $derived(item ? safeRequestExternalUrl(item.externalUrl) : null);
	const mirroredExternalLinks = $derived(
		item
			? item.mirroredSources
					.map((mirrored) => ({
						mirrored,
						url: safeRequestExternalUrl(mirrored.externalUrl)
					}))
					.filter((entry): entry is { mirrored: (typeof item.mirroredSources)[number]; url: string } => entry.url !== null)
			: []
	);
	const hasLibraryLink = $derived(Boolean(item?.liveRatingKey && item?.liveServerId));
	const hasLinks = $derived(
		hasLibraryLink || primaryExternalUrl !== null || mirroredExternalLinks.length > 0
	);
	const hasDecisions = $derived(
		Boolean(
			item &&
				(pendingApproval ||
					item.availableDecisions.length > 0 ||
					((item.sourceAccessMode === 'READ_ONLY' || item.sourceAccessMode === 'DISABLED') &&
						(item.queueView === 'needs_approval' ||
							item.queueView === 'in_progress' ||
							item.queueView === 'failed')))
		)
	);
	const hasActionsOrLinks = $derived(hasDecisions || hasLinks);
	const downloadMetrics = $derived(item ? formatDownloadMetrics(item.download) : null);
	const downloadPercent = $derived(
		item?.download &&
			typeof item.download.percent === 'number' &&
			Number.isFinite(item.download.percent)
			? Math.max(0, Math.min(100, item.download.percent))
			: null
	);

	function openInLibrary() {
		if (!item?.liveRatingKey) return;
		onClose();
		void mediaDetailsModal.open(item.liveRatingKey, {
			serverId: item.liveServerId ?? undefined,
			title: item.title,
			preferSeries: item.mediaType === 'tv'
		});
	}

	async function handleDecision(
		kind: RequestDecisionKind,
		reason?: string
	): Promise<RequestDecisionResult | void> {
		if (!item) return;
		const res = await onDecision(item, kind, reason);
		if (res && res.ok && res.item) {
			const updated = res.item;
			detailQuery.setData((prev) => (prev ? { ...prev, item: updated } : prev));
		}
		return res;
	}
</script>

<Sheet
	{open}
	ignoreOutsideAndEscape={nestedPopoverOpen}
	{onCloseAutoFocus}
	onOpenChange={(next) => {
		if (!next) onClose();
	}}
	title={item?.title ?? 'Media Request'}
	description={item
		? `${item.mediaType === 'tv' ? 'TV Show' : 'Movie'}${item.year ? ` · ${item.year}` : ''} · ${item.sourceDisplayName}`
		: 'Request details and fulfillment status'}
	contentClass="md:max-w-[520px]"
>
	{#if detailQuery.loading && !item}
		<div role="status" aria-busy="true" class="flex flex-col gap-4">
			<span class="sr-only">Loading request details…</span>
			<div class="flex items-start gap-3">
				<Skeleton rounded="md" class="h-24 w-16 shrink-0" />
				<div class="flex flex-1 flex-col gap-2">
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-32" />
					<Skeleton tone="muted" class="h-3.5 w-24" />
				</div>
			</div>
			<Skeleton rounded="xl" class="h-20 w-full" />
			<Skeleton rounded="xl" class="h-28 w-full" />
		</div>
	{:else if detailQuery.error && !item}
		<div
			role="alert"
			class="flex flex-col gap-3 rounded-xl border border-danger/50 bg-danger-soft p-4 text-xs text-danger"
		>
			<p>{detailQuery.error}</p>
			<div class="flex justify-end">
				<Button variant="outline" size="sm" onclick={() => void detailQuery.refetch()}>
					<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
					Try again
				</Button>
			</div>
		</div>
	{:else if item && status}
		<div class="flex flex-col gap-5" data-testid="request-detail-sheet-body">
			<!-- Top Summary Block -->
			<div class="flex items-start gap-3.5">
				{#if item.thumbUrl}
					<ProxiedImage
						src={item.thumbUrl}
						serverId={item.liveServerId ?? undefined}
						alt=""
						fallbackLabel={item.title}
						variant="poster"
						width={64}
						height={96}
						aspect="poster"
						sizes="64px"
						eager
						class="h-24 w-16 shrink-0 rounded-lg"
					/>
				{:else}
					<span
						aria-hidden="true"
						class="flex h-24 w-16 shrink-0 items-center justify-center rounded-lg border border-border bg-elevated text-fg-muted"
					>
						{#if item.mediaType === 'tv'}
							<Tv class="h-6 w-6" />
						{:else}
							<Film class="h-6 w-6" />
						{/if}
					</span>
				{/if}

				<div class="flex min-w-0 flex-1 flex-col gap-2">
					<div class="flex flex-wrap items-center gap-1.5">
						<StatusBadge tone={status.tone} pulse={status.pulse}>
							{status.label}
						</StatusBadge>
						{#if item.is4k}
							<Tag tone="accent" mono>4K</Tag>
						{/if}
						<Tag tone="neutral" class="gap-1">
							{#if item.sourceType === 'silo'}
								<ServerProviderGlyph serverType="silo" class="h-3 w-3 shrink-0 text-fg-muted" />
							{/if}
							<span>{item.sourceDisplayName}</span>
						</Tag>
					</div>

					<dl class="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1 text-xs">
						<dt class="text-fg-muted">Requester</dt>
						<dd class="min-w-0 truncate text-fg-primary">
							{#if profileHref}
								<a
									href={profileHref}
									onclick={onClose}
									class="font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									{item.requesterDisplayName}
								</a>
							{:else}
								<span class="font-medium">{item.requesterDisplayName}</span>
							{/if}
						</dd>

						<dt class="text-fg-muted">Requested</dt>
						<dd class="text-fg-primary">
							<Timestamp at={item.requestedAtMs} absolute />
						</dd>

						{#if item.approvedAtMs}
							<dt class="text-fg-muted">Approved</dt>
							<dd class="text-fg-primary">
								<Timestamp at={item.approvedAtMs} absolute />
							</dd>
						{/if}

						{#if item.availableAtMs}
							<dt class="text-fg-muted">Available</dt>
							<dd class="text-fg-primary">
								<Timestamp at={item.availableAtMs} absolute />
							</dd>
						{/if}

						{#if seasonSummary}
							<dt class="text-fg-muted">Seasons</dt>
							<dd class="font-mono text-fg-primary tabular-nums">{seasonSummary}</dd>
						{/if}

						{#if item.mirroredSources.length > 0}
							<dt class="text-fg-muted">Also in</dt>
							<dd class="text-fg-primary">
								{item.mirroredSources.map((m) => m.displayName).join(', ')}
							</dd>
						{/if}
					</dl>
				</div>
			</div>

			<!-- Actions & Links -->
			{#if hasActionsOrLinks}
				<div class="flex flex-col gap-2.5 rounded-2xl border border-border bg-elevated/50 p-3">
					{#if hasDecisions}
						<RequestActionControls
							{item}
							{sourceSupportsDecisions}
							{triageDisabledByAdmin}
							sourceKnown={sourceInfo !== null}
							{busyAction}
							{pendingApproval}
							popoverAlign="start"
							onDecision={handleDecision}
							onUndoApproval={() => onUndoApproval?.(item.id)}
							onPopoverOpenChange={(isOpen) => (nestedPopoverOpen = isOpen)}
						/>
					{/if}

					{#if hasLinks}
						<div class={cn('flex flex-wrap items-center gap-2', hasDecisions && 'border-t border-border/70 pt-2.5')}>
							{#if hasLibraryLink}
								<Button variant="outline" size="sm" class="min-h-11 bg-surface sm:min-h-8" onclick={openInLibrary}>
									<Library class="h-3.5 w-3.5" aria-hidden="true" />
									View in Library
								</Button>
							{/if}

							{#if primaryExternalUrl}
								<a
									href={primaryExternalUrl}
									target="_blank"
									rel="noopener noreferrer"
									class={cn(buttonVariants({ variant: 'outline', size: 'sm' }), 'min-h-11 bg-surface sm:min-h-8')}
								>
									<span>{formatSourceActionLabel(item.sourceType, item.sourceDisplayName)}</span>
									<ExternalLink class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								</a>
							{/if}

							{#each mirroredExternalLinks as { mirrored, url } (`${mirrored.sourceType}:${mirrored.sourceInstanceId}:${mirrored.externalRequestId}`)}
								<a
									href={url}
									target="_blank"
									rel="noopener noreferrer"
									class={cn(buttonVariants({ variant: 'outline', size: 'sm' }), 'min-h-11 bg-surface text-fg-secondary sm:min-h-8')}
								>
									<Link2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
									<span>{formatSourceActionLabel(mirrored.sourceType, mirrored.displayName)}</span>
									<ExternalLink class="h-3 w-3 shrink-0 text-fg-muted" aria-hidden="true" />
								</a>
							{/each}
						</div>
					{/if}
				</div>
			{/if}

			{#if item.outcomeReason}
				<div class="rounded-xl border border-border bg-elevated/40 px-3.5 py-3 text-xs">
					<p class="font-heading font-semibold text-fg-primary">Outcome note</p>
					<p class="mt-1 text-fg-secondary text-pretty">{item.outcomeReason}</p>
				</div>
			{/if}

			{#if item.download}
				<section aria-label="Download progress" class="flex flex-col gap-2 rounded-xl border border-border bg-surface p-3.5">
					<div class="flex items-center justify-between gap-2">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">Download Progress</h3>
						<Tag tone="accent">{formatDownloadPhaseLabel(item.download.phase)}</Tag>
					</div>
					{#if downloadMetrics}
						<p class="font-mono text-xs text-fg-secondary tabular-nums">{downloadMetrics}</p>
					{/if}
					{#if downloadPercent !== null}
						<div aria-hidden="true" class="h-2 w-full overflow-hidden rounded-full bg-subtle">
							<div
								class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
								style:transform={statBarScale(downloadPercent)}
							></div>
						</div>
					{/if}
					<div class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-fg-muted">
						{#if item.download.downloads > 0}
							<span class="font-mono tabular-nums">{item.download.downloads} active {item.download.downloads === 1 ? 'file' : 'files'}</span>
						{/if}
						{#if item.download.bytesTotal != null && item.download.bytesTotal > 0}
							<span class="font-mono tabular-nums">Total {formatBytes(item.download.bytesTotal)}</span>
						{/if}
						{#if item.download.estimatedCompletionAtMs}
							<span>ETA <Timestamp at={item.download.estimatedCompletionAtMs} /></span>
						{/if}
					</div>
				</section>
			{/if}

			{#if item.targets.length > 0}
				<section aria-label="Fulfillment targets" class="flex flex-col gap-2">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">Fulfillment Targets</h3>
					<ul class="flex flex-col gap-2">
						{#each item.targets as target (target.id)}
							{@const targetStatus = formatTargetStatus(target.status)}
							<li class="flex flex-col gap-1.5 rounded-xl border border-border bg-elevated/40 p-3 text-xs">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<div class="flex flex-wrap items-center gap-1.5">
										<span class="font-heading font-semibold text-fg-primary">
											{target.instanceName ?? target.routeName ?? target.integrationKind ?? 'Target'}
										</span>
										{#if target.quality}
											<Tag tone="neutral" mono>{target.quality}</Tag>
										{/if}
										{#if target.isAnime}
											<Tag tone="primary">Anime</Tag>
										{/if}
									</div>
									<StatusBadge tone={targetStatus.tone}>
										{targetStatus.label}
									</StatusBadge>
								</div>
								{#if target.lastError}
									<p class="text-xs text-danger">{target.lastError}</p>
								{/if}
							</li>
						{/each}
					</ul>
				</section>
			{/if}

			{#if item.seasonProgress.length > 0}
				<section aria-label="Season availability" class="flex flex-col gap-2">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">Season Availability</h3>
					<div class="grid grid-cols-2 gap-2 sm:grid-cols-3">
						{#each item.seasonProgress as sp (sp.seasonNumber)}
							<div class="flex items-center justify-between gap-2 rounded-lg border border-border bg-elevated/40 px-3 py-2 text-xs">
								<span class="font-heading font-medium text-fg-primary">Season {sp.seasonNumber}</span>
								<span class="font-mono text-fg-secondary tabular-nums">
									{sp.episodesAvailable}/{sp.episodesAired}
								</span>
							</div>
						{/each}
					</div>
				</section>
			{/if}

			{#if detailQuery.data?.eventsSupported}
				<section aria-label="Request activity timeline" class="flex flex-col gap-2.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">Activity Timeline</h3>
					{#if detailQuery.data.eventsError}
						<div class="flex items-center gap-2 rounded-lg border border-warning/40 bg-warning-soft/50 px-3 py-2 text-xs text-fg-secondary">
							<AlertTriangle class="h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
							<span>Couldn't load upstream timeline: {detailQuery.data.eventsError}</span>
						</div>
					{:else if detailQuery.data.events.length === 0}
						<p class="text-xs text-fg-muted">No timeline events recorded yet.</p>
					{:else}
						<ol class="flex flex-col gap-2 border-l border-border pl-3.5">
							{#each detailQuery.data.events as ev (ev.id)}
								{@const actorLabel = formatTimelineActor(ev.actorUsername, ev.type, item.requesterDisplayName)}
								<li class="relative flex flex-col gap-0.5 text-xs">
									<span
										aria-hidden="true"
										class="absolute top-1.5 -left-[18px] h-2 w-2 rounded-full border border-border-strong bg-surface"
									></span>
									<div class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
										<span class="font-heading font-semibold text-fg-primary">
											{formatEventTypeLabel(ev.type)}
											{#if actorLabel}
												<span class="font-normal text-fg-secondary"> by {actorLabel}</span>
											{/if}
										</span>
										<Timestamp at={ev.createdAtMs} class="text-fg-muted" />
									</div>
									{#if ev.message}
										<p class="text-fg-secondary text-pretty">{ev.message}</p>
									{/if}
								</li>
							{/each}
						</ol>
					{/if}
				</section>
			{/if}
		</div>
	{/if}
</Sheet>
