<script lang="ts" module>
	let cachedTerminateSheet:
		| typeof import('$components/miru/TerminateStreamSheet.svelte').default
		| null = null;
	let cachedServerFilterBar:
		| typeof import('$components/miru/ServerFilterBar.svelte').default
		| null = null;
</script>

<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { flip } from 'svelte/animate';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ActiveStreamDto,
		HistoryItemDto,
		PlexConnectionStatus,
		TerminateStreamResponse
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import StreamCard from '$components/miru/StreamCard.svelte';
	import LiveSummaryCard from '$components/miru/LiveSummaryCard.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import RecentlyWatchedPanel from '$components/miru/RecentlyWatchedPanel.svelte';
	import PersonalHighlightsPeek from '$components/miru/PersonalHighlightsPeek.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { easeOutQuart, motionDuration, streamCardIn, streamCardOut } from '$lib/motion';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { TerminationTracker } from '$stores/terminations.svelte';
	import {
		cn,
		formatRelativeTime,
		streamKey
	} from '$lib/utils';
	import CircleAlert from '@lucide/svelte/icons/circle-alert';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Server from '@lucide/svelte/icons/server';
	import Tv from '@lucide/svelte/icons/tv';
	import WifiOff from '@lucide/svelte/icons/wifi-off';
	import X from '@lucide/svelte/icons/x';
	import { describeLiveConnection } from '$lib/liveConnection';

	const RECENT_PLAYS_LIMIT = 6;
	const recentCacheKey = (serverId: string | null) => `live:recent:${serverId ?? 'all'}`;
	const initialRecent = readRouteCache<HistoryItemDto[]>(recentCacheKey(null));

	let recentPlays = $state<HistoryItemDto[]>(initialRecent ?? []);
	let hasLoadedRecent = $state(initialRecent !== null);
	let loadingRecent = $state(initialRecent === null);
	let refreshingRecent = $state(false);
	let recentError = $state<string | null>(null);
	let recentArrivals = $state<ReadonlySet<string>>(new Set());
	let plexStatus = $state<PlexConnectionStatus | null>(readRouteCache<PlexConnectionStatus>('live:plexStatus'));
	let selectedServerId = $state<string | null>(null);
	let terminateTarget = $state<ActiveStreamDto | null>(null);
	let terminateSheetOpen = $state(false);
	let TerminateStreamSheetComponent = $state.raw(cachedTerminateSheet);
	let ServerFilterBarComponent = $state.raw(cachedServerFilterBar);
	const terminations = new TerminationTracker();

	$effect(() => {
		if (terminateSheetOpen && !TerminateStreamSheetComponent) {
			void import('$components/miru/TerminateStreamSheet.svelte').then((mod) => {
				cachedTerminateSheet = mod.default;
				TerminateStreamSheetComponent = mod.default;
			});
		}
	});

	$effect(() => {
		if (serversStore.servers.length > 1 && !ServerFilterBarComponent) {
			void import('$components/miru/ServerFilterBar.svelte').then((mod) => {
				cachedServerFilterBar = mod.default;
				ServerFilterBarComponent = mod.default;
			});
		}
	});
	let recentRefreshTimer: ReturnType<typeof setTimeout> | null = null;
	let recentArrivalsTimer: ReturnType<typeof setTimeout> | null = null;
	let recentRetryTimer: ReturnType<typeof setTimeout> | null = null;
	let recentBaselineScope: string | null = initialRecent !== null ? '__all__' : null;
	let seenRecentIds = new Set<string>((initialRecent ?? []).map((item) => item.id));

	function clearRecentRefreshTimer() {
		if (recentRefreshTimer !== null) {
			clearTimeout(recentRefreshTimer);
			recentRefreshTimer = null;
		}
	}

	function clearRecentArrivals() {
		if (recentArrivalsTimer !== null) {
			clearTimeout(recentArrivalsTimer);
			recentArrivalsTimer = null;
		}
		if (recentArrivals.size > 0) {
			recentArrivals = new Set();
		}
	}

	function clearRecentRetryTimer() {
		if (recentRetryTimer !== null) {
			clearTimeout(recentRetryTimer);
			recentRetryTimer = null;
		}
	}

	onDestroy(() => {
		clearRecentRefreshTimer();
		clearRecentArrivals();
		clearRecentRetryTimer();
		terminations.dispose();
	});

	function openTerminateSheet(stream: ActiveStreamDto) {
		terminateTarget = stream;
		terminateSheetOpen = true;
	}

	function handleStreamTerminated(result: TerminateStreamResponse, stream: ActiveStreamDto) {
		const userLabel = stream.user.displayName || stream.user.username || 'viewer';
		terminations.start(streamKey(stream), `${userLabel} — ${stream.media.title}`, result.reason);
	}

	$effect(() => {
		if (authStore.isAdmin) {
			void api.GET('/api/v1/admin/plex/status').then((res) => {
				if (res.data) {
					plexStatus = res.data;
					writeRouteCache('live:plexStatus', res.data);
				}
			}).catch(() => {});
		}
	});

	const analyticsHref = $derived(
		selectedServerId ? `/history?serverId=${encodeURIComponent(selectedServerId)}` : '/history'
	);

	const startRecentRequest = latestRequest();

	async function loadRecentPlays(
		serverId: string | null,
		options: { fromStreamStop?: boolean; allowRetry?: boolean } = {}
	) {
		const { fromStreamStop = false, allowRetry = false } = options;
		const isLatest = startRecentRequest();
		clearRecentRefreshTimer();
		clearRecentRetryTimer();
		if (authStore.isUnlinkedUser) {
			clearRecentArrivals();
			recentBaselineScope = null;
			seenRecentIds = new Set();
			recentPlays = [];
			recentError = null;
			loadingRecent = false;
			refreshingRecent = false;
			return;
		}
		const scopeKey = serverId ?? '__all__';
		const scopeChanged = recentBaselineScope !== scopeKey;
		if (scopeChanged) {
			clearRecentArrivals();
		}
		const canAnimateArrival = fromStreamStop && !scopeChanged && hasLoadedRecent;
		const previousTopId = recentPlays[0]?.id ?? null;
		const previousSeen = canAnimateArrival ? new Set(seenRecentIds) : null;

		const key = recentCacheKey(serverId);
		const cached = readRouteCache<HistoryItemDto[]>(key);
		if (cached && !fromStreamStop) {
			recentPlays = cached;
			hasLoadedRecent = true;
			loadingRecent = false;
			if (scopeChanged) {
				recentBaselineScope = scopeKey;
				seenRecentIds = new Set(cached.map((item) => item.id));
			}
		} else if (!hasLoadedRecent) {
			loadingRecent = true;
		}
		if (hasLoadedRecent) {
			recentRefreshTimer = setTimeout(() => {
				if (isLatest()) refreshingRecent = true;
			}, 150);
		}
		recentError = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/history', {
					params: {
						query: {
							page: 1,
							pageSize: RECENT_PLAYS_LIMIT,
							sortBy: 'stopped_at',
							sortDir: 'desc',
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
			if (!isLatest()) return;

			const nextItems = res.items;
			if (canAnimateArrival && previousSeen) {
				const newlyArrived = nextItems.filter((item) => !previousSeen.has(item.id)).map((item) => item.id);
				if (newlyArrived.length > 0) {
					clearRecentArrivals();
					recentArrivals = new Set(newlyArrived);
					recentArrivalsTimer = setTimeout(() => {
						recentArrivalsTimer = null;
						recentArrivals = new Set();
					}, 950);
				} else if (allowRetry && (nextItems[0]?.id ?? null) === previousTopId) {
					// If the backend history write finished just after the SSE stop snapshot, retry once.
					recentRetryTimer = setTimeout(() => {
						recentRetryTimer = null;
						void loadRecentPlays(serverId, { fromStreamStop: true, allowRetry: false });
					}, 550);
				}
			}

			recentBaselineScope = scopeKey;
			seenRecentIds = new Set(nextItems.map((item) => item.id));
			recentPlays = nextItems;
			hasLoadedRecent = true;
			writeRouteCache(key, nextItems);
		} catch (e) {
			if (!isLatest()) return;
			recentError = e instanceof MiruApiError ? e.detail : 'Failed to load recent plays';
		} finally {
			if (isLatest()) {
				clearRecentRefreshTimer();
				loadingRecent = false;
				refreshingRecent = false;
			}
		}
	}

	let prevStreamKeys = new Set<string>();
	$effect(() => {
		const keys = new Set(streamsStore.streams.map((s) => streamKey(s)));
		terminations.sync(keys);

		const stoppedAny = Array.from(prevStreamKeys).some((key) => !keys.has(key));
		prevStreamKeys = keys;
		if (stoppedAny) {
			untrack(() => {
				if (authStore.isUnlinkedUser) return;
				void loadRecentPlays(selectedServerId, { fromStreamStop: true, allowRetry: true });
			});
		}
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
		}
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		const serverId = selectedServerId;
		untrack(() => {
			void loadRecentPlays(serverId);
		});
	});

	const visibleStreams = $derived(
		selectedServerId
			? streamsStore.streams.filter((s) => s.serverId === selectedServerId)
			: streamsStore.streams
	);
	const visibleTotalBandwidthKbps = $derived(
		selectedServerId
			? visibleStreams.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
			: streamsStore.totalBandwidthKbps
	);
	const visibleLanBandwidthKbps = $derived(
		selectedServerId
			? visibleStreams
					.filter((s) => (s.player.location ?? 'lan').toLowerCase() !== 'wan')
					.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
			: streamsStore.lanBandwidthKbps
	);
	const visibleWanBandwidthKbps = $derived(
		selectedServerId
			? visibleStreams
					.filter((s) => (s.player.location ?? 'lan').toLowerCase() === 'wan')
					.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
			: streamsStore.wanBandwidthKbps
	);

	const connection = $derived(describeLiveConnection(streamsStore.status));
	const pageConnectionBadge = $derived(
		connection.live && serversStore.allOffline
			? {
					tone: 'danger' as const,
					pulse: false,
					label: 'Offline',
					title: 'Connected to Miru, but all configured media servers are offline'
				}
			: {
					tone: connection.tone,
					pulse: connection.live,
					label: connection.label,
					title: undefined
				}
	);
	let nowMs = $state(Date.now());

	// Ticks only while the page is not live, to say how old what it shows is
	$effect(() => {
		if (connection.live) return;
		nowMs = Date.now();
		const timer = setInterval(() => {
			nowMs = Date.now();
		}, 1_000);
		return () => clearInterval(timer);
	});

	const lastUpdateLabel = $derived(
		streamsStore.lastEventAtMs === null
			? null
			: formatRelativeTime(streamsStore.lastEventAtMs, nowMs, preferencesStore.prefs)
	);
</script>

<svelte:head>
	<title>Live Activity · Miru</title>
</svelte:head>

<div class="flex flex-col gap-4 sm:gap-5">
	<PageHeader title="Live Activity">
		{#snippet actions()}
			<span
				class="hidden items-center gap-2 sm:inline-flex"
				data-testid="live-page-connection"
				data-status={streamsStore.status}
			>
				<StatusBadge
					tone={pageConnectionBadge.tone}
					pulse={pageConnectionBadge.pulse}
					title={pageConnectionBadge.title}
				>
					{pageConnectionBadge.label}
				</StatusBadge>
				{#if !connection.live && lastUpdateLabel}
					<span class="text-xs text-fg-secondary">Last update {lastUpdateLabel}</span>
				{/if}
			</span>
		{/snippet}
	</PageHeader>

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="live streams and playback activity" />
	{:else}
		{#if ServerFilterBarComponent}
			<ServerFilterBarComponent {selectedServerId} onchange={(id) => (selectedServerId = id)} />
		{/if}

		{#if authStore.isAdmin && plexStatus?.credentialSource === 'NOT_CONFIGURED' && !serversStore.servers.some((s) => s.configured)}
			<div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-cyan/40 bg-cyan-soft/50 px-4 py-3 text-xs">
				<div class="flex items-center gap-2.5">
					<Server class="h-4 w-4 shrink-0 text-cyan-hi" />
					<div>
						<p class="font-heading font-semibold text-fg-primary">Connect your Media Server</p>
						<p class="text-fg-secondary">Sign in with Plex PIN OAuth or Jellyfin Quick Connect in Admin to start tracking live streams.</p>
					</div>
				</div>
				<a
					href="/admin"
					class="btn-sheen inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 font-heading text-xs font-semibold text-primary-fg transition-[background-color,box-shadow,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-primary/90 hover:-translate-y-px hover:shadow-[0_4px_14px_-3px_color-mix(in_srgb,var(--primary)_45%,transparent)] active:translate-y-0 active:scale-[0.98] motion-reduce:hover:translate-y-0 motion-reduce:active:scale-100"
				>
					<Link2 class="h-3.5 w-3.5" />
					Connect in Admin
				</a>
			</div>
		{/if}

		<LiveSummaryCard
			streams={visibleStreams}
			totalCount={selectedServerId ? visibleStreams.length : streamsStore.totalCount}
			totalBandwidthKbps={visibleTotalBandwidthKbps}
			lanBandwidthKbps={visibleLanBandwidthKbps}
			wanBandwidthKbps={visibleWanBandwidthKbps}
			stale={!connection.live}
		/>

		<!-- Active Streams Section -->
		<section use:smoothResize class="flex flex-col gap-3">
			<div class="flex items-center justify-between gap-2">
				<h2 class="font-heading text-base font-semibold text-fg-primary">
					Active Streams ({selectedServerId ? visibleStreams.length : streamsStore.totalCount})
				</h2>
			</div>

			{#if !connection.live && streamsStore.lastEventAtMs !== null}
				<!-- The cards below are what Miru last heard; say so rather than present them as current.
				     Keep role="status" on static copy only so the 1 Hz age counter doesn't spam screen readers. -->
				<div
					class="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs"
					data-testid="live-stale-notice"
				>
					<WifiOff class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<div>
						<p role="status" class="font-heading font-semibold text-fg-primary">
							Not receiving live updates
							<span class="sr-only">
								{streamsStore.status === 'offline'
									? 'Live updates are offline.'
									: 'Miru is reconnecting and will catch up on its own.'}
							</span>
						</p>
						<p class="mt-0.5 text-fg-secondary">
							{#if visibleStreams.length > 0}
								This shows what was playing {lastUpdateLabel}.
							{:else}
								Last heard from the server {lastUpdateLabel}.
							{/if}
							{streamsStore.status === 'offline'
								? 'Live updates are offline.'
								: 'Miru is reconnecting and will catch up on its own.'}
						</p>
					</div>
				</div>
			{/if}

			{#each terminations.notices as notice (notice.key)}
				{@const NoticeIcon = notice.overdue ? CircleAlert : CheckCircle2}
				<div
					role={notice.overdue ? 'alert' : 'status'}
					class={cn(
						'animate-fade-up flex items-start justify-between gap-3 rounded-xl border px-3.5 py-2.5 text-xs',
						notice.overdue
							? 'border-warning/40 bg-warning-soft'
							: 'border-success/40 bg-success-soft'
					)}
				>
					<div class="flex items-start gap-2.5">
						<NoticeIcon
							class={cn('mt-0.5 h-4 w-4 shrink-0', notice.overdue ? 'text-warning' : 'text-success')}
						/>
						<div>
							<p class="font-heading font-semibold text-fg-primary">
								{notice.overdue ? `Still active: ${notice.label}` : `Termination requested for ${notice.label}`}
							</p>
							<p class="mt-0.5 text-xs text-fg-secondary">
								{#if notice.overdue}
									The media server accepted the termination, but the stream has not stopped. You can terminate it again.
								{:else}
									Viewer message: &ldquo;{notice.reason}&rdquo; · Buffered content can keep playing for a few
									seconds until the app checks in with the server.
								{/if}
							</p>
						</div>
					</div>
					<button
						type="button"
						onclick={() => terminations.dismiss(notice.key)}
						aria-label="Dismiss termination notice"
						class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors motion-reduce:transition-none hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3.5 w-3.5" />
					</button>
				</div>
			{/each}

			<div class="grid">
				{#if visibleStreams.length === 0}
					<div
						class="col-start-1 row-start-1"
						in:streamCardIn={{ duration: 200, delay: 40 }}
						out:streamCardOut={{ duration: 130 }}
					>
						{#if connection.live}
							<EmptyState
								icon={Tv}
								title="No active streams right now"
								description="New playback sessions appear here as they start, without refreshing."
							/>
						{:else if streamsStore.lastEventAtMs !== null}
							<EmptyState
								icon={Tv}
								title="Live updates paused"
								description={streamsStore.status === 'offline'
									? 'No streams were playing at the last update. Live updates are currently offline.'
									: 'No streams were playing at the last update. Streams will update here once Miru reconnects.'}
							/>
						{:else}
							<EmptyState
								icon={Tv}
								title="No live updates yet"
								description={`Miru is ${connection.label.toLowerCase()}. Streams will appear here once it hears from the server.`}
							/>
						{/if}
					</div>
				{:else}
					<div
						class="col-start-1 row-start-1 grid grid-cols-1 gap-4 xl:grid-cols-2"
						out:streamCardOut={{ duration: 150 }}
					>
						{#each visibleStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
							<div
								in:streamCardIn
								out:streamCardOut
								animate:flip={{ duration: () => motionDuration(220), easing: easeOutQuart }}
							>
								<StreamCard
									{stream}
									stale={!connection.live}
									onTerminate={authStore.isAdmin ? openTerminateSheet : undefined}
									terminating={terminations.isTerminating(streamKey(stream))}
								/>
							</div>
						{/each}
					</div>
				{/if}
			</div>
		</section>

		<RecentlyWatchedPanel
			items={recentPlays}
			loading={hasLoadedRecent ? refreshingRecent : loadingRecent}
			error={recentError}
			{analyticsHref}
			showUser={authStore.isAdmin}
			arrivedIds={recentArrivals}
			class="mt-3 border-t border-border pt-6 sm:mt-4 sm:pt-7"
		/>

		<PersonalHighlightsPeek
			{selectedServerId}
			class="mt-3 border-t border-border pt-6 sm:mt-4 sm:pt-7"
		/>
	{/if}
</div>

{#if authStore.isAdmin && TerminateStreamSheetComponent}
	<TerminateStreamSheetComponent
		stream={terminateTarget}
		bind:open={terminateSheetOpen}
		onOpenChange={(v) => (terminateSheetOpen = v)}
		onTerminated={handleStreamTerminated}
	/>
{/if}
