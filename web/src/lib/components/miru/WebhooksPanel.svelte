<script lang="ts" module>
	const loadWebhookComposerModal = () => import('./WebhookComposerModal.svelte');
	const loadInboundWebhooksSection = () => import('./InboundWebhooksSection.svelte');
</script>

<script lang="ts">
	import { onDestroy } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import ArrowUpRight from '@lucide/svelte/icons/arrow-up-right';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Lock from '@lucide/svelte/icons/lock';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plus from '@lucide/svelte/icons/plus';
	import Power from '@lucide/svelte/icons/power';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Send from '@lucide/svelte/icons/send';
	import Server from '@lucide/svelte/icons/server';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Webhook from '@lucide/svelte/icons/webhook';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		WebhookDeliveryDto,
		WebhookDeliveryStatus,
		WebhookTargetDto
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Button from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import ConfirmPopover from '$components/ui/ConfirmPopover.svelte';
	import ModeCrossfade from '$components/ui/ModeCrossfade.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import {
		logEventIn,
		logEventInOptions,
		logEventOut,
		logEventOutOptions,
		miruFlip,
		modalBanner
	} from '$lib/motion';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { cn } from '$lib/utils';
	import type { InboundWebhookComposerPreset } from './inboundWebhookCatalog';
	import { EVENT_LABELS, activeThresholdSummaries, type ScopeableServer } from './webhookCatalog';

	type WebhookDirection = 'outbound' | 'inbound';

	type Props = {
		servers?: ReadonlyArray<ScopeableServer>;
		direction?: WebhookDirection;
		onDirectionChange?: (direction: WebhookDirection) => void;
		onOpenIntegrations?: () => void;
		pendingInboundPresetClassifier?: string | null;
		pendingInboundPreset?: InboundWebhookComposerPreset | null;
		onConsumedInboundPreset?: () => void;
	};

	let {
		servers: propServers,
		direction: propDirection,
		onDirectionChange,
		onOpenIntegrations,
		pendingInboundPresetClassifier = null,
		pendingInboundPreset = null,
		onConsumedInboundPreset
	}: Props = $props();

	const DELIVERY_PAGE_SIZE = 20;
	const MAX_VISIBLE_TARGET_EVENTS = 3;

	const WEBHOOK_DIRECTION_TABS: ReadonlyArray<{
		value: WebhookDirection;
		label: string;
		icon: typeof ArrowUpRight;
	}> = [
		{ value: 'outbound', label: 'Outbound', icon: ArrowUpRight },
		{ value: 'inbound', label: 'Inbound', icon: ArrowDownLeft }
	];

	function readStandaloneDirection(): WebhookDirection {
		if (typeof window === 'undefined') return 'outbound';
		const raw = new URLSearchParams(window.location.search).get('direction')?.trim().toLowerCase();
		return raw === 'inbound' ? 'inbound' : 'outbound';
	}

	let localDirection = $state<WebhookDirection>(readStandaloneDirection());
	const activeDirection = $derived<WebhookDirection>(propDirection ?? localDirection);
	let inboundMounted = $state(false);
	let animateDirectionPanel = $state(false);
	let directionTabButtons = $state<Array<HTMLButtonElement | null>>([]);
	const inboundWebhooksSection = createLazyComponent(loadInboundWebhooksSection);

	$effect(() => {
		if (activeDirection === 'inbound' && !inboundMounted) {
			inboundMounted = true;
		}
	});

	$effect(() => {
		if (inboundMounted) {
			void inboundWebhooksSection.load();
		}
	});

	function selectDirection(direction: WebhookDirection) {
		if (direction !== activeDirection) {
			animateDirectionPanel = true;
		}
		localDirection = direction;
		if (direction === 'inbound') {
			inboundMounted = true;
		}
		onDirectionChange?.(direction);
	}

	function handleDirectionTabKeydown(event: KeyboardEvent, current: WebhookDirection) {
		const idx = WEBHOOK_DIRECTION_TABS.findIndex((t) => t.value === current);
		if (idx < 0) return;
		const last = WEBHOOK_DIRECTION_TABS.length - 1;
		const nextIdx =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? (idx + 1) % WEBHOOK_DIRECTION_TABS.length
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? (idx - 1 + WEBHOOK_DIRECTION_TABS.length) % WEBHOOK_DIRECTION_TABS.length
					: event.key === 'Home'
						? 0
						: event.key === 'End'
							? last
							: -1;
		if (nextIdx < 0) return;
		event.preventDefault();
		const target = WEBHOOK_DIRECTION_TABS[nextIdx];
		selectDirection(target.value);
		directionTabButtons[nextIdx]?.focus();
	}

	interface CachedWebhookTargets {
		targets: WebhookTargetDto[];
		encryptionKeyConfigured: boolean;
	}

	interface CachedWebhookDeliveries {
		items: WebhookDeliveryDto[];
		totalCount: number;
	}

	const badgePulses = createBadgePulseTracker();
	let mutationError = $state<string | null>(null);
	let saveNotice = $state<string | null>(null);
	let saveNoticeTimer: ReturnType<typeof setTimeout> | null = null;
	let deliveryStatusFilter = $state<'ALL' | WebhookDeliveryStatus>('ALL');
	let loadedDeliveryStatusFilter = $state<'ALL' | WebhookDeliveryStatus>('ALL');
	const DELIVERY_STATUS_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | WebhookDeliveryStatus>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'FAILED', label: 'Failed' },
		{ value: 'RETRYING', label: 'Retrying' },
		{ value: 'DELIVERED', label: 'Delivered' }
	];
	let deliveryTargetFilter = $state<string>('ALL');
	let loadedDeliveryTargetFilter = $state<string>('ALL');
	let deliveryOffset = $state(0);
	let loadedDeliveryOffset = $state(0);
	let animateDeliveriesSettle = $state(false);
	let expandedErrorIds = $state<Record<string, boolean>>({});
	const deliveryArrivals = createLogArrivalsTracker();

	let nextDeliveryAnimate = false;
	let nextExplicitArrivedIds: ReadonlyArray<string> | undefined = undefined;

	function deliveryScopeKey(statusFilter: 'ALL' | WebhookDeliveryStatus, targetFilter: string): string {
		return `${statusFilter}:${targetFilter}`;
	}

	function deliveryFingerprint(item: WebhookDeliveryDto): string {
		return `${item.status}:${item.attemptCount}`;
	}

	const targetsQuery = createMiruQuery<CachedWebhookTargets>(() => ({
		key: queryKeys.adminWebhooksTargets(),
		fallbackError: 'Failed to load outbound webhooks',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/webhooks', { signal })
				.then(unwrap)
				.then((res) => ({
					targets: res.targets,
					encryptionKeyConfigured: res.encryptionKeyConfigured
				}))
	}));

	const deliveriesQuery = createMiruQuery<CachedWebhookDeliveries>(() => {
		const statusFilter = deliveryStatusFilter;
		const targetFilter = deliveryTargetFilter;
		const offset = deliveryOffset;
		const isDefault = statusFilter === 'ALL' && targetFilter === 'ALL' && offset === 0;
		return {
			key: queryKeys.adminWebhooksDeliveries(statusFilter, targetFilter, offset),
			cache: isDefault,
			keepPreviousData: true,
			fallbackError: 'Failed to load webhook deliveries',
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/webhooks/deliveries', {
						params: {
							query: {
								status: statusFilter === 'ALL' ? undefined : statusFilter,
								targetId: targetFilter === 'ALL' ? undefined : targetFilter,
								limit: DELIVERY_PAGE_SIZE,
								offset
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
				const animate = nextDeliveryAnimate;
				const explicitArrivedIds = nextExplicitArrivedIds;
				nextDeliveryAnimate = false;
				nextExplicitArrivedIds = undefined;
				deliveryArrivals.commit(data.items, {
					scopeKey: deliveryScopeKey(statusFilter, targetFilter),
					offset,
					getId: (d) => d.id,
					getFingerprint: deliveryFingerprint,
					animate,
					explicitArrivedIds
				});
				if (
					loadedDeliveryStatusFilter !== statusFilter ||
					loadedDeliveryTargetFilter !== targetFilter ||
					loadedDeliveryOffset !== offset
				) {
					animateDeliveriesSettle = true;
				}
				loadedDeliveryStatusFilter = statusFilter;
				loadedDeliveryTargetFilter = targetFilter;
				loadedDeliveryOffset = offset;
			}
		};
	});

	if (deliveriesQuery.data !== null) {
		deliveryArrivals.commit(deliveriesQuery.data.items, {
			scopeKey: deliveryScopeKey('ALL', 'ALL'),
			offset: 0,
			getId: (d) => d.id,
			getFingerprint: deliveryFingerprint,
			animate: false
		});
	}

	const serversQuery = createMiruQuery<Array<ScopeableServer & { id: string }>>(() => ({
		key: propServers === undefined ? queryKeys.adminWebhooksServers() : null,
		enabled: propServers === undefined,
		cache: false,
		fetcher: (signal) =>
			api
				.GET('/api/v1/servers', { signal })
				.then(unwrap)
				.then((res) =>
					Array.isArray(res?.servers)
						? res.servers
								.filter((srv) => Boolean(srv.id && srv.id.trim()))
								.map((srv) => ({
									id: srv.id,
									name: srv.name,
									serverType: srv.serverType,
									configured: srv.configured
								}))
						: []
				)
	}));

	onDestroy(() => {
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		for (const timer of testResultTimers.values()) clearTimeout(timer);
		testResultTimers.clear();
		deliveryArrivals.dispose();
	});

	const targets = $derived(targetsQuery.data?.targets ?? []);
	const encryptionKeyConfigured = $derived(targetsQuery.data?.encryptionKeyConfigured ?? true);
	const loadingTargets = $derived(targetsQuery.loading);
	const refreshingTargets = $derived(targetsQuery.refreshing);
	const hasLoadedTargets = $derived(targetsQuery.hasLoaded);
	const deliveries = $derived(deliveriesQuery.data?.items ?? []);
	const deliveryTotalCount = $derived(deliveriesQuery.data?.totalCount ?? 0);
	const deliveriesBodyMode = $derived<'empty' | 'rows'>(deliveries.length === 0 ? 'empty' : 'rows');
	const deliveriesPageKey = $derived(
		`${loadedDeliveryStatusFilter}:${loadedDeliveryTargetFilter}:${loadedDeliveryOffset}`
	);
	const loadingDeliveries = $derived(deliveriesQuery.fetching);
	const refreshingDeliveries = $derived(deliveriesQuery.refreshing);
	const panelError = $derived(mutationError ?? targetsQuery.error ?? deliveriesQuery.error);

	const availableServers = $derived.by(() => {
		const source = propServers ?? (serversQuery.data ?? []);
		return source.filter((srv): srv is ScopeableServer & { id: string } => Boolean(srv.id && srv.id.trim()));
	});

	function serverLabel(serverId: string): string {
		const matched = availableServers.find((srv) => srv.id === serverId);
		return matched ? formatDisambiguatedServerName(matched, availableServers) : serverId;
	}

	function loadDeliveries(
		statusFilter: 'ALL' | WebhookDeliveryStatus = deliveryStatusFilter,
		targetFilter: string = deliveryTargetFilter,
		offset: number = deliveryOffset,
		options: { animate?: boolean; explicitArrivedIds?: ReadonlyArray<string> } = {}
	) {
		const { animate = false, explicitArrivedIds } = options;
		const sameKey =
			statusFilter === deliveryStatusFilter &&
			targetFilter === deliveryTargetFilter &&
			offset === deliveryOffset;
		if (!animate || !sameKey) {
			deliveryArrivals.clear();
		}
		nextDeliveryAnimate = animate;
		nextExplicitArrivedIds = explicitArrivedIds;
		if (sameKey) {
			return deliveriesQuery.refetch();
		}
		deliveryStatusFilter = statusFilter;
		deliveryTargetFilter = targetFilter;
		deliveryOffset = offset;
		return Promise.resolve(null);
	}

	// Per-target transient states
	const TEST_RESULT_DELIVERED_TTL_MS = 6_000;
	const TEST_RESULT_FAILED_TTL_MS = 10_000;
	let testingTargetId = $state<string | null>(null);
	let togglingTargetId = $state<string | null>(null);
	let testResultsByTargetId = $state<Record<string, WebhookDeliveryDto>>({});
	const testResultTimers = new Map<string, ReturnType<typeof setTimeout>>();
	let menuTriggerRefs = $state<Record<string, HTMLButtonElement | null>>({});

	function clearTargetTestResult(targetId: string) {
		const existingTimer = testResultTimers.get(targetId);
		if (existingTimer !== undefined) {
			clearTimeout(existingTimer);
			testResultTimers.delete(targetId);
		}
		if (targetId in testResultsByTargetId) {
			const next = { ...testResultsByTargetId };
			delete next[targetId];
			testResultsByTargetId = next;
		}
	}

	function setTargetTestResult(targetId: string, delivery: WebhookDeliveryDto) {
		const existingTimer = testResultTimers.get(targetId);
		if (existingTimer !== undefined) {
			clearTimeout(existingTimer);
		}
		testResultsByTargetId = {
			...testResultsByTargetId,
			[targetId]: delivery
		};
		const ttlMs =
			delivery.status === 'DELIVERED' ? TEST_RESULT_DELIVERED_TTL_MS : TEST_RESULT_FAILED_TTL_MS;
		testResultTimers.set(
			targetId,
			setTimeout(() => {
				clearTargetTestResult(targetId);
			}, ttlMs)
		);
	}

	// Delete confirmation popover state (anchored to the row's overflow trigger)
	let deleteTarget = $state<WebhookTargetDto | null>(null);
	let deleteOpen = $state(false);
	let deleteBusy = $state(false);
	let deleteError = $state<string | null>(null);
	let deleteTriggerEl = $state<HTMLButtonElement | null>(null);
	const deleteTitleId = $derived(`confirm-delete-webhook-${deleteTarget?.id ?? 'none'}`);

	function openDeleteConfirm(target: WebhookTargetDto) {
		deleteTarget = target;
		deleteTriggerEl = menuTriggerRefs[target.id] ?? null;
		deleteError = null;
		deleteOpen = true;
	}

	function handleDeleteOpenChange(next: boolean) {
		if (deleteBusy) return;
		deleteOpen = next;
		deleteError = null;
	}

	async function confirmDeleteTarget() {
		if (deleteBusy || !deleteTarget) return;
		deleteBusy = true;
		deleteError = null;
		try {
			deleteError = await handleDeleteTarget(deleteTarget.id);
		} catch (err) {
			deleteError =
				err instanceof Error && err.message ? err.message : 'Failed to delete webhook.';
		} finally {
			deleteBusy = false;
		}
		if (deleteError === null) {
			deleteOpen = false;
		}
	}

	function webhookMenuItems(target: WebhookTargetDto): ActionMenuItem[] {
		return [
			{
				id: 'test',
				label: testingTargetId === target.id ? 'Sending…' : 'Send Test',
				icon: Send,
				disabled: testingTargetId === target.id,
				onselect: () => void handleSendTest(target)
			},
			{
				id: 'toggle',
				label: target.enabled ? 'Disable' : 'Enable',
				icon: Power,
				disabled: togglingTargetId === target.id,
				onselect: () => void handleToggleEnabled(target)
			},
			{
				id: 'delete',
				label: 'Delete',
				icon: Trash2,
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: () => openDeleteConfirm(target)
			}
		];
	}

	// Create / Edit Composer Modal state
	let composerOpen = $state(false);
	let editingTarget = $state<WebhookTargetDto | null>(null);
	const webhookComposerModal = createLazyComponent(loadWebhookComposerModal);

	$effect(() => {
		if (composerOpen) {
			void webhookComposerModal.load();
		}
	});

	function openCreateModal() {
		editingTarget = null;
		composerOpen = true;
	}

	function openEditModal(target: WebhookTargetDto) {
		editingTarget = target;
		composerOpen = true;
	}

	function showSaveNotice(message: string) {
		saveNotice = message;
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		saveNoticeTimer = setTimeout(() => {
			saveNotice = null;
			saveNoticeTimer = null;
		}, 5000);
	}

	function handleComposerSaved(saved: WebhookTargetDto, mode: 'create' | 'edit') {
		if (mode === 'edit') {
			targetsQuery.setData((prev) => ({
				targets: (prev?.targets ?? []).map((t) => (t.id === saved.id ? saved : t)),
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true
			}));
			showSaveNotice(`Saved changes to “${saved.name}”.`);
		} else {
			targetsQuery.setData((prev) => ({
				targets: [...(prev?.targets ?? []), saved],
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true
			}));
			showSaveNotice(`Created webhook “${saved.name}”.`);
		}
		if (saved.enabled) {
			badgePulses.trigger(`webhook:${saved.id}`);
		}
	}

	function handleComposerTestDelivered(targetId: string, delivery: WebhookDeliveryDto) {
		setTargetTestResult(targetId, delivery);
		if (delivery?.id && (delivery.status === 'DELIVERED' || delivery.status === 'FAILED')) {
			badgePulses.trigger(`delivery:${delivery.id}`);
		}
		const wasLaterPage = deliveryOffset > 0;
		void loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, 0, {
			animate: true,
			explicitArrivedIds: wasLaterPage ? (delivery?.id ? [delivery.id] : []) : undefined
		});
	}

	async function handleToggleEnabled(target: WebhookTargetDto) {
		if (togglingTargetId === target.id) return;
		togglingTargetId = target.id;
		mutationError = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/webhooks/{id}', {
					params: { path: { id: target.id } },
					body: { enabled: !target.enabled }
				})
			);
			targetsQuery.setData((prev) => ({
				targets: (prev?.targets ?? []).map((t) => (t.id === updated.id ? updated : t)),
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true
			}));
			if (updated.enabled) {
				badgePulses.trigger(`webhook:${updated.id}`);
			}
		} catch (err) {
			mutationError = err instanceof MiruApiError ? err.detail : 'Failed to toggle webhook target';
		} finally {
			togglingTargetId = null;
		}
	}

	async function handleSendTest(target: WebhookTargetDto) {
		if (testingTargetId === target.id) return;
		testingTargetId = target.id;
		mutationError = null;
		try {
			const delivery = unwrap(
				await api.POST('/api/v1/admin/webhooks/{id}/test', {
					params: { path: { id: target.id } }
				})
			);
			setTargetTestResult(target.id, delivery);
			if (delivery?.id && (delivery.status === 'DELIVERED' || delivery.status === 'FAILED')) {
				badgePulses.trigger(`delivery:${delivery.id}`);
			}
			const wasLaterPage = deliveryOffset > 0;
			await loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, 0, {
				animate: true,
				explicitArrivedIds: wasLaterPage ? (delivery?.id ? [delivery.id] : []) : undefined
			});
		} catch (err) {
			mutationError = err instanceof MiruApiError ? err.detail : 'Failed to dispatch test webhook';
		} finally {
			testingTargetId = null;
		}
	}

	/** Deletes the target. Resolves to the reason when that did not work, which keeps the confirmation open. */
	async function handleDeleteTarget(id: string): Promise<string | null> {
		try {
			const res = await api.DELETE('/api/v1/admin/webhooks/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to delete webhook target';
		}
		clearTargetTestResult(id);
		targetsQuery.setData((prev) => ({
			targets: (prev?.targets ?? []).filter((t) => t.id !== id),
			encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true
		}));
		const nextFilter = deliveryTargetFilter === id ? 'ALL' : deliveryTargetFilter;
		await loadDeliveries(deliveryStatusFilter, nextFilter, 0);
		return null;
	}

	function deliveryStatusTone(status: WebhookDeliveryStatus): 'success' | 'warning' | 'danger' {
		switch (status) {
			case 'DELIVERED':
				return 'success';
			case 'RETRYING':
				return 'warning';
			case 'FAILED':
				return 'danger';
		}
	}

	function deliveryStatusLabel(status: WebhookDeliveryStatus): string {
		switch (status) {
			case 'DELIVERED':
				return 'Delivered';
			case 'RETRYING':
				return 'Retrying';
			case 'FAILED':
				return 'Failed';
		}
	}

	function toggleErrorDetail(id: string) {
		expandedErrorIds = {
			...expandedErrorIds,
			[id]: !expandedErrorIds[id]
		};
	}

	const canPrevPage = $derived(deliveryOffset > 0);
	const canNextPage = $derived(deliveryOffset + DELIVERY_PAGE_SIZE < deliveryTotalCount);
</script>

<div class="flex flex-col gap-5">
	<div
		role="tablist"
		aria-label="Webhook direction"
		class="miru-no-scrollbar flex items-center gap-1 overflow-x-auto border-b border-border"
	>
		{#each WEBHOOK_DIRECTION_TABS as tab, idx (tab.value)}
			{@const Icon = tab.icon}
			{@const isTabActive = activeDirection === tab.value}
			<button
				bind:this={directionTabButtons[idx]}
				type="button"
				id={`webhooks-tab-${tab.value}`}
				role="tab"
				aria-selected={isTabActive}
				aria-controls={`webhooks-panel-${tab.value}`}
				tabindex={isTabActive ? 0 : -1}
				onclick={() => selectDirection(tab.value)}
				onkeydown={(e) => handleDirectionTabKeydown(e, tab.value)}
				class={isTabActive
					? 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-accent px-3 py-2 font-heading text-xs font-semibold whitespace-nowrap text-accent-hi transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'
					: 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-transparent px-3 py-2 font-heading text-xs font-medium whitespace-nowrap text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'}
			>
				<Icon class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span class="miru-reserve-bold" data-text={tab.label}><span>{tab.label}</span></span>
			</button>
		{/each}
	</div>

	<div
		role="tabpanel"
		id="webhooks-panel-outbound"
		aria-labelledby="webhooks-tab-outbound"
		hidden={activeDirection !== 'outbound'}
		class={activeDirection === 'outbound'
			? animateDirectionPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
	<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0 flex-1">
				<div class="flex items-center gap-2">
					<Webhook class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Outbound Webhooks
					</h2>
					{#if hasLoadedTargets}
						<Tag tone="neutral" mono>{targets.length}</Tag>
					{/if}
				</div>
				<p class="mt-0.5 max-w-2xl text-xs text-fg-muted text-pretty">
					Send signed JSON webhooks when streams transcode, buffer, get stopped, or when a media server goes offline.
				</p>
			</div>
			<Button variant="primary" size="sm" onclick={openCreateModal} class="min-h-11 self-start shrink-0 sm:min-h-8">
				<Plus class="h-3.5 w-3.5" aria-hidden="true" />
				Add Outbound Webhook
			</Button>
		</div>

		{#if panelError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				{panelError}
			</div>
		{/if}

		{#if saveNotice}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="status"
				aria-live="polite"
				class="flex items-center gap-2 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
			>
				<CheckCircle2 class="h-3.5 w-3.5 shrink-0" />
				<span class="font-heading font-semibold">{saveNotice}</span>
			</div>
		{/if}

		{#if !encryptionKeyConfigured}
			<div class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary">
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
				<div>
					<p class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY is not configured</p>
					<p class="mt-0.5 text-xs text-pretty">
						Webhooks without a signing secret or auth header work normally, but set
						<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) to store
						HMAC signing secrets or custom auth headers encrypted at rest.
					</p>
				</div>
			</div>
		{/if}

		{#if loadingTargets && !hasLoadedTargets}
			<div role="status" aria-busy="true" class="divide-y divide-border">
				<span class="sr-only">Loading outbound webhooks…</span>
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
						<div class="flex min-w-0 flex-1 flex-col gap-2">
							<div class="flex flex-wrap items-center gap-2">
								<Skeleton class="h-4 w-36" />
								<Skeleton rounded="full" class="h-5 w-16" />
								<Skeleton tone="muted" rounded="md" class="h-5 w-24" />
							</div>
							<Skeleton tone="muted" class="h-3.5 w-60 max-w-full" />
						</div>
						<div class="flex items-center gap-1.5">
							<Skeleton tone="muted" rounded="lg" class="h-8 w-20" />
							<Skeleton tone="muted" rounded="lg" class="h-8 w-8" />
						</div>
					</div>
				{/each}
			</div>
		{:else if targets.length === 0}
			<div class="p-4">
				<EmptyState
					compact
					title="No webhooks yet"
					description="Add an HTTP endpoint, such as media-webhook-notifier or your own automation, to receive Miru’s events."
					action={{
						label: 'Add Outbound Webhook',
						onclick: openCreateModal
					}}
				/>
			</div>
		{:else}
			<div class={cn('divide-y divide-border transition-opacity duration-150', refreshingTargets && 'opacity-65')}>
				{#each targets as target (target.id)}
					{@const lastTest = testResultsByTargetId[target.id]}
					{@const visibleEvents = target.subscribedEvents.slice(0, MAX_VISIBLE_TARGET_EVENTS)}
					{@const hiddenEvents = target.subscribedEvents.slice(MAX_VISIBLE_TARGET_EVENTS)}
					{@const targetThresholds = activeThresholdSummaries({
						subscribedEvents: target.subscribedEvents.filter((ev) => ev !== 'bandwidth.threshold'),
						transcode4kOnly: false,
						transcodeSwOnly: false,
						concurrentStreamThreshold: target.concurrentStreamThreshold,
						bufferingSpikeThreshold: target.bufferingSpikeThreshold,
						bufferingWindowSeconds: target.bufferingWindowSeconds,
						bandwidthThresholdMbps: target.bandwidthThresholdMbps ?? 50,
						bandwidthWanOnly: target.bandwidthWanOnly ?? true,
						staleMediaUnwatchedDays: target.staleMediaUnwatchedDays ?? 180
					})}
					<div class="flex flex-col px-4 py-3.5">
						<div class="flex flex-col gap-2.5 lg:flex-row lg:items-start lg:justify-between">
							<div class="min-w-0 flex-1">
								<div class="flex flex-wrap items-center gap-1.5">
									<h3 class="font-heading text-sm font-semibold text-fg-primary">{target.name}</h3>
									<StatusBadge
										tone={target.enabled ? 'success' : 'neutral'}
										confirmPulse={badgePulses.get(`webhook:${target.id}`)}
									>
										{target.enabled ? 'Enabled' : 'Disabled'}
									</StatusBadge>
									{#if target.hasSigningSecret}
										<Tag tone="neutral">
											<Lock class="h-3 w-3" />
											Signed
										</Tag>
									{/if}
									{#if target.hasAuthHeader}
										<Tag tone="neutral">
											<KeyRound class="h-3 w-3" />
											Auth header{target.authHeaderName ? `: ${target.authHeaderName}` : ''}
										</Tag>
									{/if}
									{#if target.transcode4kOnly}
										<Tag tone="neutral">4K only</Tag>
									{/if}
									{#if target.transcodeSwOnly}
										<Tag tone="neutral">SW only</Tag>
									{/if}
									{#if target.subscribedEvents.includes('bandwidth.threshold')}
										<Tag tone="neutral">
											{target.bandwidthWanOnly ? 'WAN' : 'Total'} &gt; {target.bandwidthThresholdMbps} Mbps
										</Tag>
									{/if}
									{#if target.serverScope === 'SELECTED'}
										{#if (target.serverIds ?? []).length === 0}
											<Tag tone="warning">
												<AlertTriangle class="h-3 w-3" />
												No servers (removed)
											</Tag>
										{:else}
											{#each target.serverIds as sid (sid)}
												<Tag tone="neutral">
													<Server class="h-3 w-3" />
													{serverLabel(sid)}
												</Tag>
											{/each}
										{/if}
									{:else if availableServers.length > 1}
										<Tag tone="neutral">All servers</Tag>
									{/if}
								</div>

								<p class="mt-1 truncate font-mono text-xs text-fg-muted" title={target.url}>
									{target.url}
								</p>

								<div class="mt-2 flex flex-wrap items-center gap-1.5">
									{#each visibleEvents as ev (ev)}
										<span title={ev}>
											<Tag tone="neutral">{EVENT_LABELS[ev] ?? ev}</Tag>
										</span>
									{/each}
									{#if hiddenEvents.length > 0}
										<span
											data-testid="webhook-events-overflow"
											title={hiddenEvents.map((ev) => EVENT_LABELS[ev] ?? ev).join(', ')}
										>
											<Tag tone="neutral" mono>+{hiddenEvents.length} more</Tag>
										</span>
									{/if}
								</div>

								<p class="mt-2 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted">
									<span>
										Cooldown <span class="font-mono tabular-nums">{target.cooldownSeconds}s</span>
									</span>
									{#each targetThresholds as rule (rule)}
										<span aria-hidden="true">·</span>
										<span class="font-mono tabular-nums">{rule}</span>
									{/each}
								</p>
							</div>

							<div class="flex shrink-0 items-center gap-1.5">
								<Button variant="outline" size="sm" onclick={() => openEditModal(target)} class="min-h-11 sm:min-h-8">
									<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
									Edit
								</Button>
								<ActionMenu
									label={`More actions for ${target.name}`}
									items={webhookMenuItems(target)}
									bind:triggerRef={menuTriggerRefs[target.id]}
									class="h-11 w-11 sm:h-8 sm:w-8"
								/>
							</div>
						</div>

						{#if lastTest}
							<div transition:modalBanner={{ duration: 240 }} class="pt-3">
								<div
									role="status"
									class={cn(
										'flex flex-wrap items-center justify-between gap-2 rounded-lg px-3 py-2 text-xs',
										lastTest.status === 'DELIVERED'
											? 'bg-success-soft text-success'
											: 'bg-danger-soft text-danger'
									)}
								>
									<div class="flex items-center gap-2">
										{#if lastTest.status === 'DELIVERED'}
											<CheckCircle2 class="h-3.5 w-3.5 shrink-0" />
										{:else}
											<AlertTriangle class="h-3.5 w-3.5 shrink-0" />
										{/if}
										<span class="font-heading font-semibold">
											Test {lastTest.status === 'DELIVERED' ? 'Delivered' : 'Failed'}
										</span>
										{#if lastTest.httpStatus !== null && lastTest.httpStatus !== undefined}
											<span class="font-mono text-xs tabular-nums">HTTP {lastTest.httpStatus}</span>
										{/if}
										{#if lastTest.durationMs !== null && lastTest.durationMs !== undefined}
											<span class="font-mono text-xs tabular-nums">{lastTest.durationMs}ms</span>
										{/if}
									</div>
									{#if lastTest.errorMessage}
										<span class="font-mono text-xs">{lastTest.errorMessage}</span>
									{/if}
								</div>
							</div>
						{/if}
					</div>
				{/each}
			</div>
		{/if}
	</section>

	<!-- Recent Deliveries -->
	<section
		use:smoothResize={{ duration: 220 }}
		class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
	>
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0">
				<div class="flex items-center gap-2">
					<h3 class="font-heading text-sm font-semibold text-fg-primary">Recent Deliveries</h3>
					<Tag tone="neutral" mono>{deliveryTotalCount}</Tag>
				</div>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Delivery attempts, HTTP status codes, and error details.
				</p>
			</div>
			<div class="flex flex-wrap items-center gap-1.5">
				<SegmentedControl
					options={DELIVERY_STATUS_OPTIONS}
					value={deliveryStatusFilter}
					onchange={(status) => {
						if (status === deliveryStatusFilter) return;
						void loadDeliveries(status, deliveryTargetFilter, 0);
					}}
					label="Delivery status"
					mobileTouchTarget
				/>

				{#if targets.length > 0}
					<Select
						ariaLabel="Filter deliveries by target"
						size="sm"
						surface="canvas"
						fullWidth={false}
						mobileTouchTarget
						class="max-w-full sm:max-w-56"
						options={[
							{ value: 'ALL', label: 'All targets' },
							...targets.map((t) => ({ value: t.id, label: t.name }))
						]}
						value={deliveryTargetFilter}
						onchange={(next) => void loadDeliveries(deliveryStatusFilter, next, 0)}
					/>
				{/if}

				<Button
					variant="outline"
					size="sm"
					disabled={loadingDeliveries}
					onclick={() =>
						void loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, deliveryOffset, { animate: true })}
					class="min-h-11 sm:min-h-8"
				>
					<RefreshCw
						class={cn('h-3.5 w-3.5', loadingDeliveries && 'animate-spin motion-reduce:animate-none')}
						aria-hidden="true"
					/>
					Refresh
				</Button>
			</div>
		</div>

		<ModeCrossfade mode={deliveriesBodyMode}>
			{#if deliveriesBodyMode === 'empty'}
						<div class="p-4">
							{#if loadedDeliveryStatusFilter !== 'ALL' || loadedDeliveryTargetFilter !== 'ALL'}
								<EmptyState
									compact
									title="No deliveries match these filters"
									action={{
										label: 'Clear filters',
										onclick: () => {
											deliveryStatusFilter = 'ALL';
											deliveryTargetFilter = 'ALL';
											void loadDeliveries('ALL', 'ALL', 0);
										}
									}}
									class="py-4"
								/>
							{:else}
								<EmptyState
									compact
									title="No deliveries yet"
									description="Webhook delivery attempts and test sends will appear here."
									class="py-4"
								/>
							{/if}
						</div>
					{:else}
						{#key deliveriesPageKey}
							<div
								class={cn(
									'divide-y divide-border transition-opacity duration-150',
									animateDeliveriesSettle && 'animate-content-settle',
									refreshingDeliveries && 'opacity-65'
								)}
							>
				{#each deliveries as item (item.id)}
					{@const errorExpanded = Boolean(expandedErrorIds[item.id])}
					{@const arrived = deliveryArrivals.arrivedIds.has(item.id)}
					{@const updated = !arrived && deliveryArrivals.updatedIds.has(item.id)}
					{@const arrivalIdx = deliveryArrivals.arrivalIndex(item.id)}
					<div
						data-arrived={arrived ? 'true' : undefined}
						data-updated={updated ? 'true' : undefined}
						in:logEventIn={logEventInOptions(arrived, arrivalIdx)}
						out:logEventOut={logEventOutOptions(deliveryArrivals.hasArrivals)}
						animate:flip={miruFlip(220, deliveryArrivals.hasArrivals)}
						class={cn(
							'flex flex-col gap-1.5 px-4 py-3 text-xs',
							arrived && 'miru-log-arrived',
							updated && 'miru-log-updated'
						)}
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex min-w-0 flex-wrap items-center gap-x-1.5 gap-y-1">
								<StatusBadge
									tone={deliveryStatusTone(item.status)}
									confirmPulse={badgePulses.get(`delivery:${item.id}`)}
								>
									{deliveryStatusLabel(item.status)}
								</StatusBadge>
								<Tag tone="neutral" mono>{item.eventType}</Tag>
								<span class="font-heading font-semibold text-fg-primary">{item.targetName}</span>
								{#if item.httpStatus !== null && item.httpStatus !== undefined}
									<Tag tone="neutral" mono>HTTP {item.httpStatus}</Tag>
								{/if}
								{#if item.durationMs !== null && item.durationMs !== undefined}
									<span aria-hidden="true" class="text-fg-muted">·</span>
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										{item.durationMs}ms
									</span>
								{/if}
								<span aria-hidden="true" class="text-fg-muted">·</span>
								<span class="font-mono text-xs text-fg-muted tabular-nums">
									{item.attemptCount} {item.attemptCount === 1 ? 'attempt' : 'attempts'}
								</span>
							</div>

							<div class="flex shrink-0 items-center gap-2.5">
								{#if item.errorMessage}
									<button
										type="button"
										onclick={() => toggleErrorDetail(item.id)}
										aria-expanded={errorExpanded}
										aria-controls={`webhook-delivery-error-${item.id}`}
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
									<Timestamp at={item.createdAtMs} />
								</span>
							</div>
						</div>

						{#if item.errorMessage}
							<div id={`webhook-delivery-error-${item.id}`}>
								{#if errorExpanded}
									<p class="animate-panel-in break-words rounded-lg bg-danger-soft px-3 py-1.5 font-mono text-xs text-danger">
										{item.errorMessage}
									</p>
								{/if}
							</div>
						{/if}
					</div>
				{/each}
							</div>
						{/key}

			{#if deliveryTotalCount > DELIVERY_PAGE_SIZE}
				<div class="flex items-center justify-between border-t border-border px-4 py-2.5 text-xs text-fg-muted">
					<span class="font-mono tabular-nums">
						Showing {deliveryOffset + 1}–{Math.min(deliveryOffset + deliveries.length, deliveryTotalCount)} of {deliveryTotalCount}
					</span>
					<div class="flex items-center gap-1.5">
						<Button
							variant="outline"
							size="sm"
							disabled={!canPrevPage || refreshingDeliveries}
							onclick={() =>
								void loadDeliveries(
									deliveryStatusFilter,
									deliveryTargetFilter,
									Math.max(0, deliveryOffset - DELIVERY_PAGE_SIZE)
								)}
							class="min-h-11 sm:min-h-8"
						>
							Previous
						</Button>
						<Button
							variant="outline"
							size="sm"
							disabled={!canNextPage || refreshingDeliveries}
							onclick={() =>
								void loadDeliveries(
									deliveryStatusFilter,
									deliveryTargetFilter,
									deliveryOffset + DELIVERY_PAGE_SIZE
								)}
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
	</div>

	<div
		role="tabpanel"
		id="webhooks-panel-inbound"
		aria-labelledby="webhooks-tab-inbound"
		hidden={activeDirection !== 'inbound'}
		class={activeDirection === 'inbound'
			? animateDirectionPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if inboundMounted}
			{#if inboundWebhooksSection.Component}
				{@const InboundWebhooksSection = inboundWebhooksSection.Component}
				<InboundWebhooksSection
					active={activeDirection === 'inbound'}
					servers={availableServers}
					{onOpenIntegrations}
					pendingPresetClassifier={pendingInboundPresetClassifier}
					pendingPreset={pendingInboundPreset}
					onConsumedPreset={onConsumedInboundPreset}
				/>
			{:else if inboundWebhooksSection.error}
				<LazyLoadFallback
					variant="panel"
					label="Inbound Webhooks"
					error={inboundWebhooksSection.error}
					onretry={() => void inboundWebhooksSection.retry()}
				/>
			{:else}
				<div
					role="status"
					aria-busy="true"
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4"
				>
					<span class="sr-only">Loading Inbound Webhooks…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-20 w-full rounded-lg" />
				</div>
			{/if}
		{/if}
	</div>
</div>

<!-- Create / Edit Webhook Composer Modal -->
{#if webhookComposerModal.Component}
	{@const WebhookComposerModal = webhookComposerModal.Component}
	<WebhookComposerModal
		bind:open={composerOpen}
		{editingTarget}
		{availableServers}
		{encryptionKeyConfigured}
		onOpenChange={(v) => {
			composerOpen = v;
		}}
		onSaved={handleComposerSaved}
		onTestDelivered={handleComposerTestDelivered}
	/>
{:else if composerOpen && webhookComposerModal.error}
	<LazyLoadFallback
		variant="floating"
		label="webhook composer"
		error={webhookComposerModal.error}
		onretry={() => void webhookComposerModal.retry()}
		ondismiss={() => {
			composerOpen = false;
			webhookComposerModal.reset();
		}}
	/>
{/if}

<ConfirmPopover
	bind:open={() => deleteOpen, handleDeleteOpenChange}
	onOpenChange={handleDeleteOpenChange}
	customAnchor={deleteTriggerEl}
	returnFocusTo={deleteTriggerEl}
	titleId={deleteTitleId}
	title={`Delete webhook “${deleteTarget?.name ?? ''}”?`}
	description="Miru stops sending events to it, and its delivery log is deleted with it. This can’t be undone."
	confirmLabel="Delete webhook"
	busyLabel="Deleting…"
	busy={deleteBusy}
	error={deleteError}
	holdToConfirm
	onconfirm={() => void confirmDeleteTarget()}
/>
