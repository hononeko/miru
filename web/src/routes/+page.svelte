<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ActiveStreamDto,
		AnalyticsMetricPreference,
		HistoryItemDto,
		OverviewStatsResponse,
		PlexConnectionStatus,
		StatsRange,
		TerminateStreamResponse
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import StreamCard from '$components/miru/StreamCard.svelte';
	import LiveSummaryCard from '$components/miru/LiveSummaryCard.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import TerminateStreamSheet from '$components/miru/TerminateStreamSheet.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import RecentlyWatchedPanel from '$components/miru/RecentlyWatchedPanel.svelte';
	import TopWatchedPanel from '$components/miru/TopWatchedPanel.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { latestRequest } from '$lib/latestRequest';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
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

	const RECENT_PLAYS_LIMIT = 5;

	function normalizeLiveRange(r: StatsRange): StatsRange {
		return r === 'all' ? '30d' : r;
	}

	let recentPlays = $state<HistoryItemDto[]>([]);
	let loadingRecent = $state(true);
	let recentError = $state<string | null>(null);
	let overview = $state<OverviewStatsResponse | null>(null);
	let loadingTopWatched = $state(true);
	let plexStatus = $state<PlexConnectionStatus | null>(null);
	let selectedServerId = $state<string | null>(null);
	let terminateTarget = $state<ActiveStreamDto | null>(null);
	let terminateSheetOpen = $state(false);
	const terminations = new TerminationTracker();
	onDestroy(() => terminations.dispose());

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
				if (res.data) plexStatus = res.data;
			}).catch(() => {});
		}
	});

	const topWatchedRange = $derived(normalizeLiveRange(preferencesStore.prefs.defaultStatsRange));
	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);
	const analyticsHref = $derived(
		selectedServerId ? `/history?serverId=${encodeURIComponent(selectedServerId)}` : '/history'
	);

	const startRecentRequest = latestRequest();
	const startTopWatchedRequest = latestRequest();

	async function loadRecentPlays(serverId: string | null) {
		const isLatest = startRecentRequest();
		if (authStore.isUnlinkedUser) {
			recentPlays = [];
			recentError = null;
			loadingRecent = false;
			return;
		}
		loadingRecent = true;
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
			recentPlays = res.items;
		} catch (e) {
			if (!isLatest()) return;
			recentError = e instanceof MiruApiError ? e.detail : 'Failed to load recent plays';
		} finally {
			if (isLatest()) loadingRecent = false;
		}
	}

	async function loadTopWatched(
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		const isLatest = startTopWatchedRequest();
		if (authStore.isUnlinkedUser) {
			overview = null;
			loadingTopWatched = false;
			return;
		}
		loadingTopWatched = true;
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/overview', {
					params: {
						query: {
							range: selectedRange,
							metric: selectedMetric,
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
			if (isLatest()) overview = res;
		} catch {
			// Keep previous Top Watched items when a background refresh fails
		} finally {
			if (isLatest()) loadingTopWatched = false;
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
				void loadRecentPlays(selectedServerId);
				void loadTopWatched(topWatchedRange, analyticsMetric, selectedServerId);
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
		void loadRecentPlays(selectedServerId);
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		void loadTopWatched(topWatchedRange, analyticsMetric, selectedServerId);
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

	const topWatched = $derived.by(() => {
		if (!overview) return [];
		const combined = [
			...(overview.topShows ?? []).map((s) => ({ ...s, kind: 'TV Show' as const })),
			...(overview.topMovies ?? []).map((m) => ({ ...m, kind: 'Movie' as const }))
		];
		return combined
			.sort((a, b) =>
				analyticsMetric === 'duration'
					? b.watchDurationSec - a.watchDurationSec || b.playCount - a.playCount
					: b.playCount - a.playCount || b.watchDurationSec - a.watchDurationSec
			)
			.slice(0, 5);
	});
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
		<ServerFilterBar {selectedServerId} onchange={(id) => (selectedServerId = id)} />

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
							: 'border-direct-play/40 bg-direct-play-soft'
					)}
				>
					<div class="flex items-start gap-2.5">
						<NoticeIcon
							class={cn('mt-0.5 h-4 w-4 shrink-0', notice.overdue ? 'text-warning' : 'text-direct-play')}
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
						class="cursor-pointer rounded-md p-1 text-fg-muted hover:bg-surface hover:text-fg-primary"
					>
						<X class="h-3.5 w-3.5" />
					</button>
				</div>
			{/each}

			{#if visibleStreams.length === 0}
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
			{:else}
				<div class="grid grid-cols-1 gap-4 xl:grid-cols-2">
					{#each visibleStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
						<StreamCard
							{stream}
							stale={!connection.live}
							onTerminate={authStore.isAdmin ? openTerminateSheet : undefined}
							terminating={terminations.isTerminating(streamKey(stream))}
						/>
					{/each}
				</div>
			{/if}
		</section>

		<!-- Recently Watched & Compact Top Watched -->
		<section
			aria-label="Recent activity and highlights"
			class="mt-3 grid grid-cols-1 gap-4 border-t border-border pt-6 sm:mt-4 sm:pt-7 lg:grid-cols-3"
		>
			<RecentlyWatchedPanel
				items={recentPlays}
				loading={loadingRecent}
				error={recentError}
				{analyticsHref}
				showUser={authStore.isAdmin}
				class="lg:col-span-2"
			/>

			<TopWatchedPanel
				items={topWatched}
				range={topWatchedRange}
				metric={analyticsMetric}
				loading={loadingTopWatched}
				headingTag="h2"
				class={cn('transition-opacity duration-150', loadingTopWatched && overview && 'opacity-65')}
				onselect={(item) =>
					void mediaDetailsModal.open(item.ratingKey, {
						preferSeries: item.kind === 'TV Show',
						...(selectedServerId ? { serverId: selectedServerId } : {})
					})}
			/>
		</section>
	{/if}
</div>

{#if authStore.isAdmin}
	<TerminateStreamSheet
		stream={terminateTarget}
		bind:open={terminateSheetOpen}
		onOpenChange={(v) => (terminateSheetOpen = v)}
		onTerminated={handleStreamTerminated}
	/>
{/if}
