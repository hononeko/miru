<script lang="ts">
	import { onDestroy } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import { api, unwrap } from '$api/client';
	import type {
		InboundWebhookEndpointDto,
		InboundWebhookReceiptDto,
		InboundWebhookReceiptStatus
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import ModeCrossfade from '$components/ui/ModeCrossfade.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import {
		logEventIn,
		logEventInOptions,
		logEventOut,
		logEventOutOptions,
		miruFlip,
		modalBanner
	} from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import {
		formatInboundEventLabel,
		formatInboundReceiptOutcomeLabel,
		formatInboundReceiptStatusLabel,
		formatInboundReceiptStatusTone,
		INBOUND_TOPIC_LABELS
	} from './inboundWebhookCatalog';

	type Props = {
		endpoints: ReadonlyArray<InboundWebhookEndpointDto>;
		onRefreshEndpoints?: () => void;
	};

	let { endpoints, onRefreshEndpoints }: Props = $props();

	const RECEIPT_PAGE_SIZE = 20;
	const RECEIPT_STATUS_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | InboundWebhookReceiptStatus>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'FAILED', label: 'Failed' },
		{ value: 'ACCEPTED', label: 'Accepted' },
		{ value: 'TEST_PING', label: 'Test Ping' },
		{ value: 'IGNORED', label: 'Ignored' }
	];

	interface CachedInboundReceipts {
		items: InboundWebhookReceiptDto[];
		totalCount: number;
	}

	let statusFilter = $state<'ALL' | InboundWebhookReceiptStatus>('ALL');
	let loadedStatusFilter = $state<'ALL' | InboundWebhookReceiptStatus>('ALL');
	let endpointFilter = $state<string>('ALL');
	let loadedEndpointFilter = $state<string>('ALL');
	let offset = $state(0);
	let loadedOffset = $state(0);
	let animateSettle = $state(false);
	let expandedErrorIds = $state<Record<string, boolean>>({});
	const receiptArrivals = createLogArrivalsTracker();
	let nextAnimate = false;

	function scopeKey(status: 'ALL' | InboundWebhookReceiptStatus, epId: string): string {
		return `${status}:${epId}`;
	}

	function receiptFingerprint(item: InboundWebhookReceiptDto): string {
		return `${item.status}:${item.httpStatus}:${item.outcomeCode}`;
	}

	const receiptsQuery = createMiruQuery<CachedInboundReceipts>(() => {
		const status = statusFilter;
		const epId = endpointFilter;
		const pageOffset = offset;
		const isDefault = status === 'ALL' && epId === 'ALL' && pageOffset === 0;
		return {
			key: queryKeys.adminInboundWebhookReceipts(status, epId, pageOffset),
			cache: isDefault,
			keepPreviousData: true,
			fallbackError: 'Could not load recent inbound webhook receipts.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/webhooks/inbound/receipts', {
						params: {
							query: {
								status: status === 'ALL' ? undefined : status,
								endpointId: epId === 'ALL' ? undefined : epId,
								limit: RECEIPT_PAGE_SIZE,
								offset: pageOffset
							}
						},
						signal
					})
					.then(unwrap)
					.then((data) => ({
						items: data.items,
						totalCount: data.totalCount
					})),
			onSuccess: (data) => {
				if (pageOffset > 0 && data.items.length === 0) {
					const clampedOffset =
						data.totalCount > 0
							? Math.floor((data.totalCount - 1) / RECEIPT_PAGE_SIZE) * RECEIPT_PAGE_SIZE
							: 0;
					if (clampedOffset < pageOffset) {
						offset = clampedOffset;
						return;
					}
				}
				const animate = nextAnimate;
				nextAnimate = false;
				receiptArrivals.commit(data.items, {
					scopeKey: scopeKey(status, epId),
					offset: pageOffset,
					getId: (r) => r.id,
					getFingerprint: receiptFingerprint,
					animate
				});
				if (
					loadedStatusFilter !== status ||
					loadedEndpointFilter !== epId ||
					loadedOffset !== pageOffset
				) {
					animateSettle = true;
				}
				loadedStatusFilter = status;
				loadedEndpointFilter = epId;
				loadedOffset = pageOffset;
			}
		};
	});

	if (receiptsQuery.data !== null) {
		receiptArrivals.commit(receiptsQuery.data.items, {
			scopeKey: scopeKey('ALL', 'ALL'),
			offset: 0,
			getId: (r) => r.id,
			getFingerprint: receiptFingerprint,
			animate: false
		});
	}

	export function refresh(options: { resetEndpointFilterId?: string; animate?: boolean } = {}) {
		const { resetEndpointFilterId, animate = true } = options;
		const nextEp =
			resetEndpointFilterId && endpointFilter === resetEndpointFilterId ? 'ALL' : endpointFilter;
		const nextOffset = resetEndpointFilterId ? 0 : offset;
		void loadReceipts(statusFilter, nextEp, nextOffset, { animate });
	}

	function loadReceipts(
		nextStatus: 'ALL' | InboundWebhookReceiptStatus = statusFilter,
		nextEndpoint: string = endpointFilter,
		nextOffset: number = offset,
		options: { animate?: boolean } = {}
	) {
		const { animate = false } = options;
		const sameKey =
			nextStatus === statusFilter && nextEndpoint === endpointFilter && nextOffset === offset;
		if (!animate || !sameKey) {
			receiptArrivals.clear();
		}
		nextAnimate = animate;
		if (sameKey) {
			return receiptsQuery.refetch();
		}
		statusFilter = nextStatus;
		endpointFilter = nextEndpoint;
		offset = nextOffset;
		return Promise.resolve(null);
	}

	function toggleErrorDetail(id: string) {
		expandedErrorIds = {
			...expandedErrorIds,
			[id]: !expandedErrorIds[id]
		};
	}

	const items = $derived(receiptsQuery.data?.items ?? []);
	const totalCount = $derived(receiptsQuery.data?.totalCount ?? 0);
	const initialLoading = $derived(receiptsQuery.loading);
	const fetching = $derived(receiptsQuery.fetching);
	const refreshing = $derived(receiptsQuery.refreshing);
	const hasLoaded = $derived(receiptsQuery.hasLoaded);
	const loadError = $derived(receiptsQuery.error);
	const hasStaleRefreshError = $derived(Boolean(loadError && hasLoaded));
	const hasFilterMismatch = $derived(
		hasStaleRefreshError &&
			(statusFilter !== loadedStatusFilter ||
				endpointFilter !== loadedEndpointFilter ||
				offset !== loadedOffset)
	);
	const bodyMode = $derived<'loading' | 'error' | 'empty' | 'rows'>(
		!hasLoaded && initialLoading
			? 'loading'
			: loadError && !hasLoaded
				? 'error'
				: items.length === 0
					? 'empty'
					: 'rows'
	);
	const pageKey = $derived(`${loadedStatusFilter}:${loadedEndpointFilter}:${loadedOffset}`);
	const canPrevPage = $derived(offset > 0);
	const canNextPage = $derived(offset + RECEIPT_PAGE_SIZE < totalCount);

	onDestroy(() => {
		receiptArrivals.dispose();
	});
</script>

<section
	use:smoothResize={{ duration: 220 }}
	data-testid="inbound-webhook-receipts-card"
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0">
			<div class="flex items-center gap-2">
				<h3 class="font-heading text-sm font-semibold text-fg-primary">Recent Receipts</h3>
				{#if hasLoaded}
					<Tag tone="neutral" mono>{totalCount}</Tag>
				{:else if initialLoading}
					<Skeleton tone="muted" rounded="md" class="h-5 w-7" />
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Incoming webhook requests, HTTP status codes, and rejection diagnostics.
			</p>
		</div>
		<div class="flex flex-wrap items-center gap-1.5">
			<SegmentedControl
				options={RECEIPT_STATUS_OPTIONS}
				value={statusFilter}
				onchange={(next) => {
					if (next === statusFilter) return;
					void loadReceipts(next, endpointFilter, 0);
				}}
				label="Receipt status"
				mobileTouchTarget
			/>

			{#if endpoints.length > 0}
				<Select
					ariaLabel="Filter receipts by inbound webhook"
					size="sm"
					surface="canvas"
					fullWidth={false}
					mobileTouchTarget
					class="max-w-full sm:max-w-56"
					options={[
						{ value: 'ALL', label: 'All webhooks' },
						...endpoints.map((ep) => ({ value: ep.id, label: ep.name }))
					]}
					value={endpointFilter}
					onchange={(next) => void loadReceipts(statusFilter, next, 0)}
				/>
			{/if}

			<Button
				variant="outline"
				size="sm"
				disabled={fetching}
				onclick={() => {
					onRefreshEndpoints?.();
					void loadReceipts(statusFilter, endpointFilter, offset, { animate: true });
				}}
				class="min-h-11 sm:min-h-8"
			>
				<RefreshCw
					class={cn('h-3.5 w-3.5', fetching && 'animate-spin motion-reduce:animate-none')}
					aria-hidden="true"
				/>
				<span>Refresh</span>
			</Button>
		</div>
	</div>

	{#if hasStaleRefreshError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<p class="min-w-0 flex-1 text-pretty">
				{loadError}{#if hasFilterMismatch}{' '}Showing previous results.{/if}
			</p>
			<Button
				type="button"
				variant="outline"
				size="sm"
				disabled={fetching}
				onclick={() => void receiptsQuery.refetch()}
				class="min-h-11 shrink-0 bg-surface sm:min-h-7"
			>
				Retry
			</Button>
		</div>
	{/if}

	<ModeCrossfade mode={bodyMode}>
		{#if bodyMode === 'loading'}
			<div role="status" aria-busy="true" class="divide-y divide-border">
				<span class="sr-only">Loading recent inbound webhook receipts…</span>
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex flex-wrap items-center justify-between gap-2 px-4 py-3">
						<div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
							<Skeleton rounded="full" class="h-5 w-16" />
							<Skeleton class="h-4 w-28" />
							<Skeleton tone="muted" rounded="md" class="h-5 w-16" />
							<Skeleton tone="muted" rounded="md" class="h-5 w-24" />
						</div>
						<Skeleton tone="muted" class="h-3.5 w-20" />
					</div>
				{/each}
			</div>
		{:else if bodyMode === 'error'}
			<div class="p-4">
				<EmptyState
					compact
					icon={AlertTriangle}
					title="Couldn’t load recent receipts"
					description={loadError ?? 'Check that Miru is reachable and try again.'}
					action={{
						label: 'Retry',
						onclick: () => void receiptsQuery.refetch()
					}}
					class="py-4"
				/>
			</div>
		{:else if bodyMode === 'empty'}
			<div class="p-4">
				{#if loadedStatusFilter !== 'ALL' || loadedEndpointFilter !== 'ALL'}
					<EmptyState
						compact
						title="No receipts match these filters"
						action={{
							label: 'Clear filters',
							onclick: () => {
								void loadReceipts('ALL', 'ALL', 0);
							}
						}}
						class="py-4"
					/>
				{:else}
					<EmptyState
						compact
						title="No receipts yet"
						description="Incoming requests, test pings, and rejected deliveries will appear here."
						class="py-4"
					/>
				{/if}
			</div>
		{:else}
			{#key pageKey}
				<div
					class={cn(
						'divide-y divide-border transition-opacity duration-150',
						animateSettle && 'animate-content-settle',
						hasStaleRefreshError ? 'opacity-50' : refreshing && 'opacity-65'
					)}
				>
					{#each items as item (item.id)}
						{@const errorExpanded = Boolean(expandedErrorIds[item.id])}
						{@const arrived = receiptArrivals.arrivedIds.has(item.id)}
						{@const updated = !arrived && receiptArrivals.updatedIds.has(item.id)}
						{@const arrivalIdx = receiptArrivals.arrivalIndex(item.id)}
						{@const formattedEvent = formatInboundEventLabel(item.eventLabel)}
						{@const outcomeLabel = formatInboundReceiptOutcomeLabel(item.outcomeCode)}
						{@const showOutcomeReason =
							item.status === 'FAILED' ||
							(item.status === 'IGNORED' &&
								Boolean(item.outcomeCode) &&
								item.outcomeCode.toLowerCase() !== 'ignored')}
						{@const topicLabelSet = new Set(
							item.triggeredTopics.map((t) => (INBOUND_TOPIC_LABELS[t] ?? t).toLowerCase())
						)}
						{@const showEventTag =
							Boolean(formattedEvent) &&
							item.status !== 'TEST_PING' &&
							!topicLabelSet.has(formattedEvent!.toLowerCase())}
						<div
							data-arrived={arrived ? 'true' : undefined}
							data-updated={updated ? 'true' : undefined}
							in:logEventIn={logEventInOptions(arrived, arrivalIdx)}
							out:logEventOut={logEventOutOptions(receiptArrivals.hasArrivals)}
							animate:flip={miruFlip(220, receiptArrivals.hasArrivals)}
							class={cn(
								'flex flex-col gap-1.5 px-4 py-3 text-xs',
								arrived && 'miru-log-arrived',
								updated && 'miru-log-updated'
							)}
						>
							<div class="flex flex-wrap items-center justify-between gap-2">
								<div class="flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-1">
									<StatusBadge tone={formatInboundReceiptStatusTone(item.status)}>
										{formatInboundReceiptStatusLabel(item.status)}
									</StatusBadge>
									<span class="min-w-0 break-words font-heading font-semibold text-fg-primary">
										{item.endpointName}
									</span>
									<Tag tone="neutral" mono>HTTP {item.httpStatus}</Tag>
									{#if showOutcomeReason}
										<Tag tone="neutral">{outcomeLabel}</Tag>
									{:else if showEventTag}
										<Tag tone="neutral">{formattedEvent}</Tag>
									{/if}
									{#if item.outcomeCode === 'relayed'}
										<Tag tone="neutral">Relayed</Tag>
									{/if}
									{#each item.triggeredTopics as topic (topic)}
										<Tag tone="neutral">{INBOUND_TOPIC_LABELS[topic] ?? topic}</Tag>
									{/each}
								</div>

								<div class="flex shrink-0 items-center gap-2.5">
									{#if item.errorMessage}
										<button
											type="button"
											onclick={() => toggleErrorDetail(item.id)}
											aria-expanded={errorExpanded}
											aria-controls={`inbound-receipt-error-${item.id}`}
											class={cn(
												'inline-flex min-h-11 cursor-pointer items-center gap-1 rounded-md border px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7 sm:px-2 sm:py-0.5',
												errorExpanded
													? 'border-danger/40 bg-danger-soft text-danger'
													: 'border-input-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
											)}
										>
											<span>{errorExpanded ? 'Hide details' : 'Error details'}</span>
											<ChevronDown
												aria-hidden="true"
												class={cn(
													'h-3 w-3 shrink-0 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
													errorExpanded && 'rotate-180'
												)}
											/>
										</button>
									{/if}
									<span class="text-left font-mono text-xs text-fg-muted tabular-nums sm:min-w-[7.5rem] sm:text-right">
										<Timestamp at={item.receivedAtMs} />
									</span>
								</div>
							</div>

							{#if item.errorMessage}
								<div id={`inbound-receipt-error-${item.id}`}>
									{#if errorExpanded}
										<p class="animate-panel-in break-words rounded-lg bg-danger-soft px-3 py-2 font-mono text-xs text-danger">
											{item.errorMessage}
										</p>
									{/if}
								</div>
							{/if}
						</div>
					{/each}
				</div>
			{/key}

			{#if totalCount > RECEIPT_PAGE_SIZE}
				<div class="flex items-center justify-between border-t border-border px-4 py-2.5 text-xs text-fg-muted">
					<span class="font-mono tabular-nums">
						Showing {offset + 1}–{Math.min(offset + items.length, totalCount)} of {totalCount}
					</span>
					<div class="flex items-center gap-1.5">
						<Button
							variant="outline"
							size="sm"
							disabled={!canPrevPage || refreshing}
							onclick={() =>
								void loadReceipts(statusFilter, endpointFilter, Math.max(0, offset - RECEIPT_PAGE_SIZE))}
							class="min-h-11 sm:min-h-8"
						>
							Previous
						</Button>
						<Button
							variant="outline"
							size="sm"
							disabled={!canNextPage || refreshing}
							onclick={() => void loadReceipts(statusFilter, endpointFilter, offset + RECEIPT_PAGE_SIZE)}
							class="min-h-11 sm:min-h-8"
						>
							Next
						</Button>
					</div>
				</div>
			{/if}
		{/if}
	</ModeCrossfade>
</section>
