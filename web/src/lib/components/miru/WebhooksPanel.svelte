<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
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
		WebhookEventType,
		WebhookServerScope,
		WebhookTargetDto
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Button from '$components/ui/Button.svelte';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import { latestRequest } from '$lib/latestRequest';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import { easeOutQuart, logEventIn, logEventOut, motionDuration } from '$lib/motion';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { cn } from '$lib/utils';

	type ScopeableServer = {
		id?: string | null;
		name: string;
		serverType: string;
		configured: boolean;
	};

	type Props = {
		servers?: ReadonlyArray<ScopeableServer>;
	};

	let { servers: propServers }: Props = $props();

	type EventMeta = {
		key: WebhookEventType;
		label: string;
		description: string;
	};

	type EventGroup = {
		id: string;
		label: string;
		events: ReadonlyArray<EventMeta>;
	};

	const SERVER_SCOPE_OPTIONS: ReadonlyArray<SegmentOption<WebhookServerScope>> = [
		{ value: 'ALL', label: 'All servers' },
		{ value: 'SELECTED', label: 'Selected servers' }
	];

	const WEBHOOK_EVENT_GROUPS: ReadonlyArray<EventGroup> = [
		{
			id: 'playback',
			label: 'Playback Lifecycle',
			events: [
				{
					key: 'playback.started',
					label: 'Playback Started',
					description: 'A viewer begins a new playback session'
				},
				{
					key: 'playback.stopped',
					label: 'Playback Stopped',
					description: 'Any playback session ends, with final duration and completion %'
				},
				{
					key: 'playback.paused',
					label: 'Playback Paused',
					description: 'A playing stream transitions into paused'
				},
				{
					key: 'playback.resumed',
					label: 'Playback Resumed',
					description: 'A paused stream returns to playing'
				},
				{
					key: 'playback.watched',
					label: 'Playback Watched',
					description: 'A play finishes and reaches the watched threshold for the first time'
				}
			]
		},
		{
			id: 'streams',
			label: 'Streams & Bandwidth',
			events: [
				{
					key: 'transcode.started',
					label: 'Transcode Started',
					description: 'A stream begins or transitions into video transcoding'
				},
				{
					key: 'stream.decision_changed',
					label: 'Stream Decision Changed',
					description: 'A stream switches between Direct Play, Direct Stream, and Transcode'
				},
				{
					key: 'stream.concurrent_limit',
					label: 'Concurrent Stream Limit',
					description: 'A user exceeds the configured simultaneous stream threshold'
				},
				{
					key: 'stream.buffering_spike',
					label: 'Buffering Spike',
					description: 'A session buffers repeatedly inside the sliding window'
				},
				{
					key: 'bandwidth.threshold',
					label: 'Bandwidth Threshold',
					description: 'Aggregate WAN or total server bandwidth exceeds the Mbps threshold'
				}
			]
		},
		{
			id: 'guardrails',
			label: 'Guardrails & Stream Control',
			events: [
				{
					key: 'stream.terminated',
					label: 'Stream Terminated',
					description: 'An admin or automated guardrail terminates a live stream'
				},
				{
					key: 'stream.terminate_failed',
					label: 'Stream Terminate Failed',
					description: 'A manual or guardrail stream termination fails upstream'
				},
				{
					key: 'guardrail.warned',
					label: 'Guardrail Warned',
					description: 'A guardrail in WARN (dry-run) mode triggers on a live stream'
				}
			]
		},
		{
			id: 'library',
			label: 'Library & Imports',
			events: [
				{
					key: 'library.item_added',
					label: 'Library Item Added',
					description: 'New media items detected after a debounced scan (grouped per show/artist)'
				},
				{
					key: 'library.sync_completed',
					label: 'Library Sync Completed',
					description: 'A fast or deep library sync finishes with section & item counts'
				},
				{
					key: 'library.sync_failed',
					label: 'Library Sync Failed',
					description: 'One or more library sections fail to sync'
				},
				{
					key: 'import.completed',
					label: 'Import Completed',
					description: 'An async Tautulli SQLite import job completes'
				},
				{
					key: 'import.failed',
					label: 'Import Failed',
					description: 'An async Tautulli SQLite import job fails'
				}
			]
		},
		{
			id: 'users-auth',
			label: 'Users & Authentication',
			events: [
				{
					key: 'user.new_device',
					label: 'User New Device',
					description: 'A user streams from a client/device machine ID never seen in history'
				},
				{
					key: 'user.added',
					label: 'User Added',
					description: 'User sync detects a newly added media server user'
				},
				{
					key: 'user.access_revoked',
					label: 'User Access Revoked',
					description: 'User sync deactivates a user who lost server access'
				},
				{
					key: 'auth.unlinked_user_login',
					label: 'Unlinked SSO Login',
					description: 'A non-admin OIDC user signs in without a linked media profile'
				},
				{
					key: 'auth.rate_limited',
					label: 'Auth Rate Limited',
					description: 'Login or setup requests trip Miru’s auth rate limiter'
				}
			]
		},
		{
			id: 'server-health',
			label: 'Server Health & Realtime',
			events: [
				{
					key: 'server.unreachable',
					label: 'Server Unreachable',
					description: 'A configured media server fails consecutive health/reconciliation checks'
				},
				{
					key: 'server.recovered',
					label: 'Server Recovered',
					description: 'Media server reachability returns after an outage'
				},
				{
					key: 'server.realtime_degraded',
					label: 'Realtime Degraded',
					description: 'A media server WebSocket stays in polling fallback past the threshold'
				},
				{
					key: 'server.realtime_restored',
					label: 'Realtime Restored',
					description: 'A media server WebSocket reconnects after realtime degradation'
				}
			]
		}
	];

	const EVENT_LABELS: Record<string, string> = Object.fromEntries([
		...WEBHOOK_EVENT_GROUPS.flatMap((group) => group.events.map((ev) => [ev.key, ev.key])),
		['webhook.test', 'webhook.test']
	]);

	const DELIVERY_PAGE_SIZE = 20;
	const WEBHOOKS_TARGETS_CACHE_KEY = 'admin:webhooks:targets';
	const WEBHOOKS_DELIVERIES_CACHE_KEY = 'admin:webhooks:deliveries:default';

	interface CachedWebhookTargets {
		targets: WebhookTargetDto[];
		encryptionKeyConfigured: boolean;
	}

	interface CachedWebhookDeliveries {
		items: WebhookDeliveryDto[];
		totalCount: number;
	}

	const cachedTargets = readRouteCache<CachedWebhookTargets>(WEBHOOKS_TARGETS_CACHE_KEY);
	const cachedDeliveries = readRouteCache<CachedWebhookDeliveries>(WEBHOOKS_DELIVERIES_CACHE_KEY);

	let targets = $state<WebhookTargetDto[]>(cachedTargets?.targets ?? []);
	let fetchedServers = $state<Array<ScopeableServer & { id: string }>>([]);
	let encryptionKeyConfigured = $state(cachedTargets?.encryptionKeyConfigured ?? true);
	let loadingTargets = $state(cachedTargets === null);
	let refreshingTargets = $state(false);
	let hasLoadedTargets = $state(cachedTargets !== null);
	let panelError = $state<string | null>(null);
	const startTargetsRequest = latestRequest();
	let targetsRefreshTimer: ReturnType<typeof setTimeout> | null = null;
	let deliveriesRefreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearTargetsRefreshTimer() {
		if (targetsRefreshTimer !== null) {
			clearTimeout(targetsRefreshTimer);
			targetsRefreshTimer = null;
		}
	}

	function clearDeliveriesRefreshTimer() {
		if (deliveriesRefreshTimer !== null) {
			clearTimeout(deliveriesRefreshTimer);
			deliveriesRefreshTimer = null;
		}
	}

	onDestroy(() => {
		clearTargetsRefreshTimer();
		clearDeliveriesRefreshTimer();
		deliveryArrivals.dispose();
	});

	const availableServers = $derived.by(() => {
		const source = propServers ?? fetchedServers;
		return source.filter((srv): srv is ScopeableServer & { id: string } => Boolean(srv.id && srv.id.trim()));
	});

	function serverLabel(serverId: string): string {
		return availableServers.find((srv) => srv.id === serverId)?.name ?? serverId;
	}

	function serverTypeLabel(serverType: string): string {
		const lower = serverType.toLowerCase();
		if (lower === 'plex') return 'Plex';
		if (lower === 'jellyfin') return 'Jellyfin';
		return serverType;
	}

	let deliveries = $state<WebhookDeliveryDto[]>(cachedDeliveries?.items ?? []);
	let deliveryTotalCount = $state(cachedDeliveries?.totalCount ?? 0);
	let deliveryStatusFilter = $state<'ALL' | WebhookDeliveryStatus>('ALL');
	let loadedDeliveryStatusFilter = $state<'ALL' | WebhookDeliveryStatus>('ALL');
	const DELIVERY_STATUS_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | WebhookDeliveryStatus>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'DELIVERED', label: 'Delivered' },
		{ value: 'RETRYING', label: 'Retrying' },
		{ value: 'FAILED', label: 'Failed' }
	];
	let deliveryTargetFilter = $state<string>('ALL');
	let loadedDeliveryTargetFilter = $state<string>('ALL');
	let deliveryOffset = $state(0);
	let loadingDeliveries = $state(false);
	let refreshingDeliveries = $state(false);
	let expandedErrorIds = $state<Record<string, boolean>>({});
	let expandedEventGroups = $state<Record<string, boolean>>({});
	const startDeliveriesRequest = latestRequest();
	const deliveryArrivals = createLogArrivalsTracker();

	function deliveryScopeKey(statusFilter: 'ALL' | WebhookDeliveryStatus, targetFilter: string): string {
		return `${statusFilter}:${targetFilter}`;
	}

	function deliveryFingerprint(item: WebhookDeliveryDto): string {
		return `${item.status}:${item.attemptCount}`;
	}

	if (cachedDeliveries) {
		deliveryArrivals.commit(cachedDeliveries.items, {
			scopeKey: deliveryScopeKey('ALL', 'ALL'),
			offset: 0,
			getId: (d) => d.id,
			getFingerprint: deliveryFingerprint,
			animate: false
		});
	}

	// Per-target transient states
	let testingTargetId = $state<string | null>(null);
	let togglingTargetId = $state<string | null>(null);
	let testResultsByTargetId = $state<Record<string, WebhookDeliveryDto>>({});
	let menuTriggerRefs = $state<Record<string, HTMLButtonElement | null>>({});

	// Delete confirmation dialog state
	let deleteTarget = $state<WebhookTargetDto | null>(null);
	let deleteOpen = $state(false);
	let deleteTriggerEl = $state<HTMLButtonElement | null>(null);

	function openDeleteConfirm(target: WebhookTargetDto) {
		deleteTarget = target;
		deleteTriggerEl = menuTriggerRefs[target.id] ?? null;
		deleteOpen = true;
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

	// Create / Edit Sheet state
	let sheetOpen = $state(false);
	let editingTarget = $state<WebhookTargetDto | null>(null);
	let formName = $state('');
	let formUrl = $state('');
	let formOriginalRedactedUrl = $state('');
	let formEnabled = $state(true);
	let formEvents = $state<WebhookEventType[]>(['transcode.started', 'stream.terminated']);
	let formCooldownSeconds = $state(60);
	let formConcurrentThreshold = $state(3);
	let formBufferingThreshold = $state(3);
	let formBufferingWindowSeconds = $state(120);
	let formTranscode4kOnly = $state(false);
	let formTranscodeSwOnly = $state(false);
	let formBandwidthThresholdMbps = $state(50);
	let formBandwidthWanOnly = $state(true);
	let formServerScope = $state<WebhookServerScope>('ALL');
	let formServerIds = $state<string[]>([]);
	let formSigningSecret = $state('');
	let formClearSigningSecret = $state(false);
	let formAuthHeaderName = $state('');
	let formAuthHeaderValue = $state('');
	let formClearAuthHeader = $state(false);
	let formSubmitting = $state(false);
	let formError = $state<string | null>(null);

	async function loadTargets() {
		const isLatest = startTargetsRequest();
		clearTargetsRefreshTimer();
		loadingTargets = !hasLoadedTargets;
		if (hasLoadedTargets) {
			targetsRefreshTimer = setTimeout(() => {
				if (isLatest()) refreshingTargets = true;
			}, 150);
		}
		panelError = null;
		try {
			const res = unwrap(await api.GET('/api/v1/admin/webhooks'));
			if (!isLatest()) return;
			targets = res.targets;
			encryptionKeyConfigured = res.encryptionKeyConfigured;
			hasLoadedTargets = true;
			writeRouteCache<CachedWebhookTargets>(WEBHOOKS_TARGETS_CACHE_KEY, {
				targets: res.targets,
				encryptionKeyConfigured: res.encryptionKeyConfigured
			});
		} catch (e) {
			if (!isLatest()) return;
			panelError = e instanceof MiruApiError ? e.detail : 'Failed to load outbound webhooks';
		} finally {
			if (isLatest()) {
				clearTargetsRefreshTimer();
				loadingTargets = false;
				refreshingTargets = false;
			}
		}
	}

	async function loadDeliveries(
		statusFilter: 'ALL' | WebhookDeliveryStatus = deliveryStatusFilter,
		targetFilter: string = deliveryTargetFilter,
		offset: number = deliveryOffset,
		options: { animate?: boolean; explicitArrivedIds?: ReadonlyArray<string> } = {}
	) {
		const { animate = false, explicitArrivedIds } = options;
		const isLatest = startDeliveriesRequest();
		clearDeliveriesRefreshTimer();
		if (
			!animate ||
			statusFilter !== deliveryStatusFilter ||
			targetFilter !== deliveryTargetFilter ||
			offset !== deliveryOffset
		) {
			deliveryArrivals.clear();
		}
		deliveryStatusFilter = statusFilter;
		deliveryTargetFilter = targetFilter;
		deliveryOffset = offset;
		loadingDeliveries = true;
		if (deliveries.length > 0) {
			deliveriesRefreshTimer = setTimeout(() => {
				if (isLatest()) refreshingDeliveries = true;
			}, 150);
		}
		try {
			const data = unwrap(
				await api.GET('/api/v1/admin/webhooks/deliveries', {
					params: {
						query: {
							status: statusFilter === 'ALL' ? undefined : statusFilter,
							targetId: targetFilter === 'ALL' ? undefined : targetFilter,
							limit: DELIVERY_PAGE_SIZE,
							offset
						}
					}
				})
			);
			if (!isLatest()) return;
			deliveryArrivals.commit(data.items, {
				scopeKey: deliveryScopeKey(statusFilter, targetFilter),
				offset,
				getId: (d) => d.id,
				getFingerprint: deliveryFingerprint,
				animate,
				explicitArrivedIds
			});
			deliveries = data.items;
			deliveryTotalCount = data.totalCount;
			loadedDeliveryStatusFilter = statusFilter;
			loadedDeliveryTargetFilter = targetFilter;
			if (statusFilter === 'ALL' && targetFilter === 'ALL' && offset === 0) {
				writeRouteCache<CachedWebhookDeliveries>(WEBHOOKS_DELIVERIES_CACHE_KEY, {
					items: data.items,
					totalCount: data.totalCount
				});
			}
		} catch (e) {
			if (!isLatest()) return;
			panelError = e instanceof MiruApiError ? e.detail : 'Failed to load webhook deliveries';
		} finally {
			if (isLatest()) {
				clearDeliveriesRefreshTimer();
				loadingDeliveries = false;
				refreshingDeliveries = false;
			}
		}
	}

	async function loadServers() {
		if (propServers !== undefined) return;
		try {
			const res = unwrap(await api.GET('/api/v1/servers'));
			fetchedServers = Array.isArray(res?.servers)
				? res.servers
						.filter((srv) => Boolean(srv.id && srv.id.trim()))
						.map((srv) => ({
							id: srv.id,
							name: srv.name,
							serverType: srv.serverType,
							configured: srv.configured
						}))
				: [];
		} catch {
			fetchedServers = [];
		}
	}

	async function refreshAll() {
		await Promise.all([loadTargets(), loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, 0), loadServers()]);
	}

	onMount(() => {
		void refreshAll();
	});

	function initExpandedEventGroups(selectedEvents: ReadonlyArray<WebhookEventType>) {
		const next: Record<string, boolean> = {};
		let anyExpanded = false;
		for (const group of WEBHOOK_EVENT_GROUPS) {
			const hasSelected = group.events.some((ev) => selectedEvents.includes(ev.key));
			next[group.id] = hasSelected;
			if (hasSelected) anyExpanded = true;
		}
		if (!anyExpanded && WEBHOOK_EVENT_GROUPS.length > 0) {
			next[WEBHOOK_EVENT_GROUPS[0].id] = true;
		}
		expandedEventGroups = next;
	}

	function toggleEventGroupExpanded(groupId: string) {
		expandedEventGroups = {
			...expandedEventGroups,
			[groupId]: !expandedEventGroups[groupId]
		};
	}

	function openCreateSheet() {
		editingTarget = null;
		formName = '';
		formUrl = '';
		formOriginalRedactedUrl = '';
		formEnabled = true;
		formEvents = ['transcode.started', 'stream.terminated'];
		formCooldownSeconds = 60;
		formConcurrentThreshold = 3;
		formBufferingThreshold = 3;
		formBufferingWindowSeconds = 120;
		formTranscode4kOnly = false;
		formTranscodeSwOnly = false;
		formBandwidthThresholdMbps = 50;
		formBandwidthWanOnly = true;
		formServerScope = 'ALL';
		formServerIds = [];
		formSigningSecret = '';
		formClearSigningSecret = false;
		formAuthHeaderName = '';
		formAuthHeaderValue = '';
		formClearAuthHeader = false;
		formError = null;
		initExpandedEventGroups(formEvents);
		sheetOpen = true;
	}

	function openEditSheet(target: WebhookTargetDto) {
		editingTarget = target;
		formName = target.name;
		formUrl = target.url;
		formOriginalRedactedUrl = target.url;
		formEnabled = target.enabled;
		formEvents = [...target.subscribedEvents];
		formCooldownSeconds = target.cooldownSeconds;
		formConcurrentThreshold = target.concurrentStreamThreshold;
		formBufferingThreshold = target.bufferingSpikeThreshold;
		formBufferingWindowSeconds = target.bufferingWindowSeconds;
		formTranscode4kOnly = target.transcode4kOnly;
		formTranscodeSwOnly = target.transcodeSwOnly ?? false;
		formBandwidthThresholdMbps = target.bandwidthThresholdMbps ?? 50;
		formBandwidthWanOnly = target.bandwidthWanOnly ?? true;
		formServerScope = target.serverScope ?? 'ALL';
		formServerIds = [...(target.serverIds ?? [])];
		formSigningSecret = '';
		formClearSigningSecret = false;
		formAuthHeaderName = target.authHeaderName ?? '';
		formAuthHeaderValue = '';
		formClearAuthHeader = false;
		formError = null;
		initExpandedEventGroups(formEvents);
		sheetOpen = true;
	}

	function toggleEvent(eventKey: WebhookEventType) {
		if (formEvents.includes(eventKey)) {
			formEvents = formEvents.filter((item) => item !== eventKey);
		} else {
			formEvents = [...formEvents, eventKey];
		}
	}

	function toggleEventGroup(group: EventGroup) {
		const keys = group.events.map((ev) => ev.key);
		const allSelected = keys.every((key) => formEvents.includes(key));
		if (allSelected) {
			formEvents = formEvents.filter((item) => !keys.includes(item));
		} else {
			const merged = new Set([...formEvents, ...keys]);
			formEvents = Array.from(merged);
		}
	}

	function toggleServer(serverId: string) {
		if (formServerIds.includes(serverId)) {
			formServerIds = formServerIds.filter((id) => id !== serverId);
		} else {
			formServerIds = [...formServerIds, serverId];
		}
	}

	function handleServerScopeChange(nextScope: WebhookServerScope) {
		formServerScope = nextScope;
		if (nextScope === 'ALL') {
			formServerIds = [];
		} else if (formServerIds.length === 0 && availableServers.length === 1) {
			formServerIds = [availableServers[0].id];
		}
	}

	async function handleSaveTarget(e: SubmitEvent) {
		e.preventDefault();
		if (formSubmitting) return;
		formError = null;

		if (formEvents.length === 0) {
			formError = 'Select at least one webhook event to subscribe to.';
			return;
		}
		if (formServerScope === 'SELECTED' && formServerIds.length === 0) {
			formError = 'Select at least one media server or switch scope to All servers.';
			return;
		}

		formSubmitting = true;
		try {
			const trimmedName = formName.trim();
			const trimmedUrl = formUrl.trim();
			const trimmedHeaderName = formAuthHeaderName.trim();

			if (editingTarget) {
				const urlChanged = trimmedUrl !== formOriginalRedactedUrl;
				const headerNameChanged = trimmedHeaderName !== (editingTarget.authHeaderName ?? '');
				const saved = unwrap(
					await api.PATCH('/api/v1/admin/webhooks/{id}', {
						params: { path: { id: editingTarget.id } },
						body: {
							name: trimmedName,
							url: urlChanged ? trimmedUrl : null,
							enabled: formEnabled,
							subscribedEvents: formEvents,
							cooldownSeconds: Number(formCooldownSeconds),
							concurrentStreamThreshold: Number(formConcurrentThreshold),
							bufferingSpikeThreshold: Number(formBufferingThreshold),
							bufferingWindowSeconds: Number(formBufferingWindowSeconds),
							transcode4kOnly: formTranscode4kOnly,
							transcodeSwOnly: formTranscodeSwOnly,
							bandwidthThresholdMbps: Number(formBandwidthThresholdMbps),
							bandwidthWanOnly: formBandwidthWanOnly,
							serverScope: formServerScope,
							serverIds: formServerScope === 'SELECTED' ? formServerIds : [],
							signingSecret:
								!formClearSigningSecret && formSigningSecret.length > 0 ? formSigningSecret : null,
							clearSigningSecret: formClearSigningSecret,
							authHeaderName:
								!formClearAuthHeader && (headerNameChanged || formAuthHeaderValue.length > 0) && trimmedHeaderName
									? trimmedHeaderName
									: null,
							authHeaderValue:
								!formClearAuthHeader && formAuthHeaderValue.length > 0 ? formAuthHeaderValue : null,
							clearAuthHeader: formClearAuthHeader
						}
					})
				);
				targets = targets.map((t) => (t.id === saved.id ? saved : t));
			} else {
				const created = unwrap(
					await api.POST('/api/v1/admin/webhooks', {
						body: {
							name: trimmedName,
							url: trimmedUrl,
							enabled: formEnabled,
							subscribedEvents: formEvents,
							cooldownSeconds: Number(formCooldownSeconds),
							concurrentStreamThreshold: Number(formConcurrentThreshold),
							bufferingSpikeThreshold: Number(formBufferingThreshold),
							bufferingWindowSeconds: Number(formBufferingWindowSeconds),
							transcode4kOnly: formTranscode4kOnly,
							transcodeSwOnly: formTranscodeSwOnly,
							bandwidthThresholdMbps: Number(formBandwidthThresholdMbps),
							bandwidthWanOnly: formBandwidthWanOnly,
							serverScope: formServerScope,
							serverIds: formServerScope === 'SELECTED' ? formServerIds : [],
							signingSecret: formSigningSecret.length > 0 ? formSigningSecret : null,
							authHeaderName: trimmedHeaderName.length > 0 ? trimmedHeaderName : null,
							authHeaderValue: formAuthHeaderValue.length > 0 ? formAuthHeaderValue : null
						}
					})
				);
				targets = [...targets, created];
			}
			sheetOpen = false;
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to save webhook target';
		} finally {
			formSubmitting = false;
		}
	}

	async function handleToggleEnabled(target: WebhookTargetDto) {
		if (togglingTargetId === target.id) return;
		togglingTargetId = target.id;
		panelError = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/webhooks/{id}', {
					params: { path: { id: target.id } },
					body: { enabled: !target.enabled }
				})
			);
			targets = targets.map((t) => (t.id === updated.id ? updated : t));
		} catch (err) {
			panelError = err instanceof MiruApiError ? err.detail : 'Failed to toggle webhook target';
		} finally {
			togglingTargetId = null;
		}
	}

	async function handleSendTest(target: WebhookTargetDto) {
		if (testingTargetId === target.id) return;
		testingTargetId = target.id;
		panelError = null;
		try {
			const delivery = unwrap(
				await api.POST('/api/v1/admin/webhooks/{id}/test', {
					params: { path: { id: target.id } }
				})
			);
			testResultsByTargetId = {
				...testResultsByTargetId,
				[target.id]: delivery
			};
			const wasLaterPage = deliveryOffset > 0;
			await loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, 0, {
				animate: true,
				explicitArrivedIds: wasLaterPage ? (delivery?.id ? [delivery.id] : []) : undefined
			});
		} catch (err) {
			panelError = err instanceof MiruApiError ? err.detail : 'Failed to dispatch test webhook';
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
		targets = targets.filter((t) => t.id !== id);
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
	<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
			<div class="min-w-0 flex-1">
				<div class="flex items-center gap-2">
					<Webhook class="h-4 w-4 shrink-0 text-fg-secondary" />
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Outbound Webhooks
					</h2>
				</div>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Push signed JSON events for transcodes, stream caps, buffering spikes, terminations, and media server outages
				</p>
			</div>
			<Button variant="primary" size="sm" onclick={openCreateSheet} class="self-start shrink-0">
				<Plus class="h-3.5 w-3.5" />
				Add Webhook
			</Button>
		</div>

		{#if panelError}
			<div role="alert" class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger">
				{panelError}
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
			<p class="px-4 py-6 text-center text-xs text-fg-muted">Loading outbound webhooks…</p>
		{:else if targets.length === 0}
			<div class="p-4">
				<EmptyState
					compact
					title="No webhooks yet"
					description="Add an HTTP endpoint, such as media-webhook-notifier or your own automation, to receive Miru's events."
				/>
			</div>
		{:else}
			<div class={cn('divide-y divide-border transition-opacity duration-150', refreshingTargets && 'opacity-65')}>
				{#each targets as target (target.id)}
					{@const lastTest = testResultsByTargetId[target.id]}
					<div class="flex flex-col gap-3 px-4 py-3.5">
						<div class="flex flex-col gap-2.5 lg:flex-row lg:items-start lg:justify-between">
							<div class="min-w-0 flex-1">
								<div class="flex flex-wrap items-center gap-1.5">
									<h3 class="font-heading text-sm font-semibold text-fg-primary">{target.name}</h3>
									<StatusBadge tone={target.enabled ? 'success' : 'neutral'}>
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
									{#each target.subscribedEvents as ev (ev)}
										<Tag tone="neutral" mono>{EVENT_LABELS[ev] ?? ev}</Tag>
									{/each}
								</div>

								<p class="mt-2 text-xs text-fg-muted text-pretty">
									Cooldown <span class="font-mono tabular-nums">{target.cooldownSeconds}s</span> · Concurrent <span class="font-mono tabular-nums">&gt;&nbsp;{target.concurrentStreamThreshold}</span> ·
									Buffering <span class="font-mono tabular-nums">&ge;&nbsp;{target.bufferingSpikeThreshold}&nbsp;/&nbsp;{target.bufferingWindowSeconds}s</span>
								</p>
							</div>

							<div class="flex shrink-0 items-center gap-1.5">
								<Button variant="outline" size="sm" onclick={() => openEditSheet(target)}>
									<Pencil class="h-3.5 w-3.5" />
									Edit
								</Button>
								<ActionMenu
									label={`More actions for ${target.name}`}
									items={webhookMenuItems(target)}
									bind:triggerRef={menuTriggerRefs[target.id]}
								/>
							</div>
						</div>

						{#if lastTest}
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
						{/if}
					</div>
				{/each}
			</div>
		{/if}
	</section>

	<!-- Recent Deliveries -->
	<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
		<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-3.5">
			<div class="flex items-center gap-2">
				<h3 class="font-heading text-sm font-semibold text-fg-primary">Recent Deliveries</h3>
				<Tag tone="neutral" mono>{deliveryTotalCount}</Tag>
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
				/>

				{#if targets.length > 0}
					<select
						aria-label="Filter deliveries by target"
						value={deliveryTargetFilter}
						onchange={(e) => void loadDeliveries(deliveryStatusFilter, e.currentTarget.value, 0)}
						class="h-8 rounded-lg border border-input-border bg-canvas px-2 py-1 text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					>
						<option value="ALL">All targets</option>
						{#each targets as t (t.id)}
							<option value={t.id}>{t.name}</option>
						{/each}
					</select>
				{/if}

				<Button
					variant="outline"
					size="sm"
					disabled={loadingDeliveries}
					onclick={() =>
						void loadDeliveries(deliveryStatusFilter, deliveryTargetFilter, deliveryOffset, { animate: true })}
				>
					<RefreshCw class={`h-3 w-3 ${loadingDeliveries ? 'animate-spin' : ''}`} />
					Refresh
				</Button>
			</div>
		</div>

		{#if deliveries.length === 0}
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
					<EmptyState compact title="No deliveries yet" class="py-4" />
				{/if}
			</div>
		{:else}
			<div
				use:smoothResize={{ enabled: deliveryArrivals.hasArrivals }}
				class={cn('divide-y divide-border transition-opacity duration-150', refreshingDeliveries && 'opacity-65')}
			>
				{#each deliveries as item (item.id)}
					{@const errorExpanded = Boolean(expandedErrorIds[item.id])}
					{@const arrived = deliveryArrivals.arrivedIds.has(item.id)}
					{@const updated = !arrived && deliveryArrivals.updatedIds.has(item.id)}
					{@const arrivalIdx = deliveryArrivals.arrivalIndex(item.id)}
					<div
						data-arrived={arrived ? 'true' : undefined}
						data-updated={updated ? 'true' : undefined}
						in:logEventIn={{
							duration: arrived ? 220 : 0,
							delay: arrived && arrivalIdx >= 0 ? Math.min(arrivalIdx * 30, 120) : 0
						}}
						out:logEventOut={{ duration: deliveryArrivals.hasArrivals ? 140 : 0 }}
						animate:flip={{
							duration: () => (deliveryArrivals.hasArrivals ? motionDuration(220) : 0),
							easing: easeOutQuart
						}}
						class={cn(
							'flex flex-col gap-1.5 px-4 py-3 text-xs',
							arrived && 'miru-log-arrived',
							updated && 'miru-log-updated'
						)}
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex flex-wrap items-center gap-1.5">
								<StatusBadge tone={deliveryStatusTone(item.status)}>
									{deliveryStatusLabel(item.status)}
								</StatusBadge>
								<Tag tone="neutral" mono>{item.eventType}</Tag>
								<span class="font-heading font-semibold text-fg-primary">{item.targetName}</span>
								{#if item.httpStatus !== null && item.httpStatus !== undefined}
									<Tag tone="neutral" mono>HTTP {item.httpStatus}</Tag>
								{/if}
								{#if item.durationMs !== null && item.durationMs !== undefined}
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										{item.durationMs}ms
									</span>
								{/if}
								<span class="font-mono text-xs text-fg-muted tabular-nums">
									{item.attemptCount} {item.attemptCount === 1 ? 'attempt' : 'attempts'}
								</span>
							</div>

							<div class="flex items-center gap-2">
								{#if item.errorMessage}
									<button
										type="button"
										onclick={() => toggleErrorDetail(item.id)}
										aria-expanded={errorExpanded}
										aria-controls={`webhook-delivery-error-${item.id}`}
										class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-md border border-danger/40 bg-danger-soft px-2 py-0.5 font-heading text-xs font-semibold text-danger transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
									>
										<span>{errorExpanded ? 'Hide error' : 'Error details'}</span>
										<ChevronDown
											aria-hidden="true"
											class={cn(
												'h-3 w-3 shrink-0 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
												errorExpanded && 'rotate-180'
											)}
										/>
									</button>
								{/if}
								<span class="font-mono text-xs text-fg-muted">
									<Timestamp at={item.createdAtMs} />
								</span>
							</div>
						</div>

						{#if item.errorMessage}
							<div id={`webhook-delivery-error-${item.id}`} use:smoothResize={{ duration: 200 }}>
								{#if errorExpanded}
									<p class="animate-panel-in rounded-lg bg-danger-soft px-3 py-1.5 font-mono text-xs text-danger">
										{item.errorMessage}
									</p>
								{/if}
							</div>
						{/if}
					</div>
				{/each}
			</div>

			{#if deliveryTotalCount > DELIVERY_PAGE_SIZE}
				<div class="flex items-center justify-between border-t border-border px-4 py-2.5 text-xs text-fg-muted">
					<span class="font-mono tabular-nums">
						Showing {deliveryOffset + 1}–{Math.min(deliveryOffset + deliveries.length, deliveryTotalCount)} of {deliveryTotalCount}
					</span>
					<div class="flex items-center gap-1.5">
						<Button
							variant="outline"
							size="sm"
							disabled={!canPrevPage || loadingDeliveries}
							onclick={() =>
								void loadDeliveries(
									deliveryStatusFilter,
									deliveryTargetFilter,
									Math.max(0, deliveryOffset - DELIVERY_PAGE_SIZE)
								)}
						>
							Previous
						</Button>
						<Button
							variant="outline"
							size="sm"
							disabled={!canNextPage || loadingDeliveries}
							onclick={() =>
								void loadDeliveries(
									deliveryStatusFilter,
									deliveryTargetFilter,
									deliveryOffset + DELIVERY_PAGE_SIZE
								)}
						>
							Next
						</Button>
					</div>
				</div>
			{/if}
		{/if}
	</section>
</div>

<!-- Create / Edit Webhook Sheet -->
<Sheet
	bind:open={sheetOpen}
	onOpenChange={(v) => {
		sheetOpen = v;
		if (!v) formError = null;
	}}
	title={editingTarget ? `Edit Webhook · ${editingTarget.name}` : 'Add Outbound Webhook'}
	description="Configure destination URL, event subscriptions, cooldowns, and optional authentication"
>
	<form onsubmit={handleSaveTarget} class="flex flex-col gap-3.5">
		{#if formError}
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
				{formError}
			</div>
		{/if}

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Target Name</span>
			<input
				type="text"
				required
				maxlength={100}
				placeholder="e.g. Media Webhook Notifier"
				bind:value={formName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Destination URL</span>
			<input
				type="url"
				required
				maxlength={2048}
				placeholder="http://media-webhook-notifier.media.svc.cluster.local:8080/events"
				bind:value={formUrl}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
			{#if editingTarget && formOriginalRedactedUrl.includes('?***')}
				<span class="text-xs text-fg-muted">
					Query parameters are redacted; leave unchanged to keep the existing stored URL.
				</span>
			{/if}
		</label>

		<label class="flex cursor-pointer items-center justify-between rounded-lg bg-elevated px-3 py-2.5 text-xs">
			<span class="font-heading font-semibold text-fg-primary">Enabled</span>
			<input type="checkbox" bind:checked={formEnabled} class="h-4 w-4 accent-cyan" />
		</label>

		<!-- Server Scope -->
		<div use:smoothResize={{ duration: 220 }} class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Media Servers</span>
				<SegmentedControl
					options={SERVER_SCOPE_OPTIONS}
					value={formServerScope}
					onchange={handleServerScopeChange}
					label="Webhook server scope"
				/>
			</div>
			{#if formServerScope === 'ALL'}
				<p class="text-xs text-fg-muted">
					Receives events from every media server, including servers connected later.
				</p>
			{:else if availableServers.length === 0}
				<p class="text-xs text-warning">
					No saved media servers are available yet. Connect a server first or choose All servers.
				</p>
			{:else}
				<div class="flex flex-col gap-1.5">
					{#each availableServers as srv (srv.id)}
						{@const checked = formServerIds.includes(srv.id)}
						<label class="flex cursor-pointer items-center justify-between gap-2 rounded-lg bg-surface px-3 py-2 text-xs">
							<div class="flex min-w-0 items-center gap-2">
								<span class="truncate font-heading font-semibold text-fg-primary">{srv.name}</span>
								<span class="text-xs text-fg-muted">{serverTypeLabel(srv.serverType)}</span>
								{#if !srv.configured}
									<span class="text-xs text-fg-muted">(Disconnected)</span>
								{/if}
							</div>
							<input
								type="checkbox"
								{checked}
								onchange={() => toggleServer(srv.id)}
								class="h-4 w-4 shrink-0 accent-cyan"
							/>
						</label>
					{/each}
				</div>
			{/if}
		</div>

		<div class="flex flex-col gap-2">
			<div class="flex items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Subscribed Events</span>
				<span class="font-mono text-xs text-fg-muted tabular-nums">{formEvents.length} selected</span>
			</div>
			<div class="flex flex-col gap-2">
				{#each WEBHOOK_EVENT_GROUPS as group (group.id)}
					{@const groupSelectedCount = group.events.filter((ev) => formEvents.includes(ev.key)).length}
					{@const allGroupSelected = groupSelectedCount === group.events.length}
					{@const groupExpanded = Boolean(expandedEventGroups[group.id])}
					<div class="flex flex-col rounded-xl bg-elevated p-2.5">
						<div class="flex items-center justify-between gap-2">
							<button
								type="button"
								aria-expanded={groupExpanded}
								aria-controls={`webhook-event-group-${group.id}`}
								onclick={() => toggleEventGroupExpanded(group.id)}
								class="flex min-h-7 min-w-0 flex-1 cursor-pointer items-center gap-2 rounded-md px-0.5 text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<ChevronDown
									aria-hidden="true"
									class={cn(
										'h-3.5 w-3.5 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										groupExpanded && 'rotate-180'
									)}
								/>
								<span class="truncate font-heading text-xs font-semibold text-fg-primary">
									{group.label}
								</span>
								<Tag
									tone={groupSelectedCount > 0 ? 'cyan' : 'neutral'}
									mono
									class="px-1.5 py-0.5"
								>
									{groupSelectedCount}/{group.events.length}
								</Tag>
							</button>
							<button
								type="button"
								onclick={() => toggleEventGroup(group)}
								class="inline-flex min-h-6 shrink-0 cursor-pointer items-center rounded-sm px-1 font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								{allGroupSelected ? 'Clear' : 'Select all'}
							</button>
						</div>
						<div id={`webhook-event-group-${group.id}`} use:smoothResize={{ duration: 220 }}>
							{#if groupExpanded}
								<div class="animate-panel-in flex flex-col gap-1.5 pt-2.5">
									{#each group.events as ev (ev.key)}
										{@const checked = formEvents.includes(ev.key)}
										<label class="flex cursor-pointer items-start justify-between gap-2 rounded-lg bg-surface px-3 py-2 text-xs">
											<div class="min-w-0">
												<p class="font-heading font-semibold text-fg-primary">
													{ev.label}
													<span class="ml-1 font-mono text-xs font-normal text-fg-muted">{ev.key}</span>
												</p>
												<p class="mt-0.5 text-xs text-fg-muted">{ev.description}</p>
											</div>
											<input
												type="checkbox"
												{checked}
												onchange={() => toggleEvent(ev.key)}
												class="mt-0.5 h-4 w-4 shrink-0 accent-cyan"
											/>
										</label>
									{/each}
								</div>
							{/if}
						</div>
					</div>
				{/each}
			</div>
		</div>

		<label class="flex cursor-pointer items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
			<div>
				<span class="font-heading font-semibold text-fg-primary">4K Video Transcodes Only</span>
				<p class="text-xs text-fg-muted">Only emit transcode.started for 4K / UHD streams</p>
			</div>
			<input type="checkbox" bind:checked={formTranscode4kOnly} class="h-4 w-4 accent-cyan" />
		</label>

		<label class="flex cursor-pointer items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
			<div>
				<span class="font-heading font-semibold text-fg-primary">Software Transcodes Only</span>
				<p class="text-xs text-fg-muted">Only emit transcode.started when hardware acceleration is not used</p>
			</div>
			<input type="checkbox" bind:checked={formTranscodeSwOnly} class="h-4 w-4 accent-cyan" />
		</label>

		<div class="grid grid-cols-2 gap-2.5">
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Cooldown (sec)</span>
				<input
					type="number"
					min={0}
					max={86400}
					required
					bind:value={formCooldownSeconds}
					class="rounded-lg border border-input-border bg-canvas px-2.5 py-1.5 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Concurrent Limit</span>
				<input
					type="number"
					min={2}
					max={50}
					required
					bind:value={formConcurrentThreshold}
					class="rounded-lg border border-input-border bg-canvas px-2.5 py-1.5 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Buffering Spikes</span>
				<input
					type="number"
					min={2}
					max={20}
					required
					bind:value={formBufferingThreshold}
					class="rounded-lg border border-input-border bg-canvas px-2.5 py-1.5 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Buffering Window (sec)</span>
				<input
					type="number"
					min={10}
					max={3600}
					required
					bind:value={formBufferingWindowSeconds}
					class="rounded-lg border border-input-border bg-canvas px-2.5 py-1.5 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Bandwidth Limit (Mbps)</span>
				<input
					type="number"
					min={1}
					max={10000}
					required
					bind:value={formBandwidthThresholdMbps}
					class="rounded-lg border border-input-border bg-canvas px-2.5 py-1.5 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex cursor-pointer items-center justify-between self-end rounded-lg bg-elevated px-3 py-2 text-xs">
				<span class="font-heading font-semibold text-fg-primary">WAN Only</span>
				<input type="checkbox" bind:checked={formBandwidthWanOnly} class="h-4 w-4 accent-cyan" />
			</label>
		</div>

		<!-- Signing Secret -->
		<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					HMAC Signing Secret (optional)
				</span>
				<input
					type="password"
					autocomplete="new-password"
					maxlength={512}
					disabled={formClearSigningSecret}
					placeholder={editingTarget?.hasSigningSecret ? 'Leave blank to keep existing secret' : 'Sent as X-Miru-Signature-256'}
					bind:value={formSigningSecret}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			{#if editingTarget?.hasSigningSecret}
				<label class="flex cursor-pointer items-center gap-2 text-xs text-fg-secondary">
					<input
						type="checkbox"
						bind:checked={formClearSigningSecret}
						onchange={() => {
							if (formClearSigningSecret) formSigningSecret = '';
						}}
						class="h-3.5 w-3.5 accent-cyan"
					/>
					<span>Clear existing signing secret</span>
				</label>
			{/if}
		</div>

		<!-- Optional Custom Auth Header -->
		<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
			<span class="font-heading text-xs font-semibold text-fg-primary">
				Custom Auth Header (optional)
			</span>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs text-fg-secondary">Header Name</span>
				<input
					type="text"
					maxlength={128}
					disabled={formClearAuthHeader}
					placeholder="e.g. Authorization or X-Api-Key"
					bind:value={formAuthHeaderName}
					class="rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs text-fg-secondary">Header Value</span>
				<input
					type="password"
					autocomplete="new-password"
					maxlength={2048}
					disabled={formClearAuthHeader}
					placeholder={editingTarget?.hasAuthHeader ? 'Leave blank to keep existing value' : 'e.g. Bearer <token>'}
					bind:value={formAuthHeaderValue}
					class="rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
			{#if editingTarget?.hasAuthHeader}
				<label class="flex cursor-pointer items-center gap-2 text-xs text-fg-secondary">
					<input
						type="checkbox"
						bind:checked={formClearAuthHeader}
						onchange={() => {
							if (formClearAuthHeader) {
								formAuthHeaderName = '';
								formAuthHeaderValue = '';
							}
						}}
						class="h-3.5 w-3.5 accent-cyan"
					/>
					<span>Clear existing auth header</span>
				</label>
			{/if}
		</div>

		<div class="sticky -bottom-5 -mx-5 mt-1 border-t border-border bg-surface/95 px-5 py-3.5 backdrop-blur-sm">
			<Button type="submit" variant="primary" size="lg" disabled={formSubmitting} class="w-full">
				{formSubmitting ? 'Saving…' : editingTarget ? 'Save Webhook Changes' : 'Create Webhook'}
			</Button>
		</div>
	</form>
</Sheet>

<ConfirmDialog
	bind:open={deleteOpen}
	onOpenChange={(next) => {
		deleteOpen = next;
	}}
	id={`delete-webhook-${deleteTarget?.id ?? 'none'}`}
	title={`Delete webhook '${deleteTarget?.name ?? ''}'?`}
	description="Miru stops sending events to it, and its delivery log is deleted with it. This can't be undone."
	confirmLabel="Delete"
	busyLabel="Deleting…"
	onconfirm={() => (deleteTarget ? handleDeleteTarget(deleteTarget.id) : Promise.resolve(null))}
	returnFocusTo={deleteTriggerEl}
/>
