<script lang="ts">
	import { onDestroy } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ActiveStreamDto,
		AnalyticsMetricPreference,
		ClientStatsResponse,
		HeatmapRange,
		HeatmapStatsResponse,
		OverviewStatsResponse,
		PlexConnectionStatus,
		StatsRange,
		TerminateStreamResponse
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import StreamCard from '$components/miru/StreamCard.svelte';
	import LiveSummaryCard from '$components/miru/LiveSummaryCard.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import TerminateStreamSheet from '$components/miru/TerminateStreamSheet.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import DailyActivityPanel from '$components/miru/DailyActivityPanel.svelte';
	import ViewingHeatmap from '$components/miru/ViewingHeatmap.svelte';
	import ClientsCodecsPanel from '$components/miru/ClientsCodecsPanel.svelte';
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
		formatCount,
		formatDurationSec,
		formatRelativeTime,
		formatStatPercent,
		statBarWidth,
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

	function normalizeLiveRange(r: StatsRange): StatsRange {
		return r === 'all' ? '30d' : r;
	}

	let lastDefaultRange = normalizeLiveRange(preferencesStore.prefs.defaultStatsRange);
	let range = $state<StatsRange>(lastDefaultRange);
	let heatmapRange = $state<HeatmapRange>('7d');
	let overview = $state<OverviewStatsResponse | null>(null);
	let heatmap = $state<HeatmapStatsResponse | null>(null);
	let clientStats = $state<ClientStatsResponse | null>(null);
	let loadingStats = $state(true);
	let loadingHeatmap = $state(true);
	let statsError = $state<string | null>(null);
	let plexStatus = $state<PlexConnectionStatus | null>(null);
	let selectedServerId = $state<string | null>(null);
	let terminateTarget = $state<ActiveStreamDto | null>(null);
	let terminateSheetOpen = $state(false);
	const terminations = new TerminationTracker();
	onDestroy(() => terminations.dispose());

	$effect(() => {
		terminations.sync(new Set(streamsStore.streams.map((s) => streamKey(s))));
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
		const nextDefault = normalizeLiveRange(preferencesStore.prefs.defaultStatsRange);
		if (nextDefault !== lastDefaultRange) {
			lastDefaultRange = nextDefault;
			range = nextDefault;
		}
	});

	$effect(() => {
		if (authStore.isAdmin) {
			void api.GET('/api/v1/admin/plex/status').then((res) => {
				if (res.data) plexStatus = res.data;
			}).catch(() => {});
		}
	});

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);

	const startOverviewRequest = latestRequest();
	const startHeatmapRequest = latestRequest();

	async function loadOverview(
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		const isLatest = startOverviewRequest();
		if (authStore.isUnlinkedUser) {
			overview = null;
			clientStats = null;
			statsError = null;
			loadingStats = false;
			return;
		}
		loadingStats = true;
		statsError = null;
		const query = {
			range: selectedRange,
			metric: selectedMetric,
			...(serverId ? { serverId } : {})
		};
		try {
			const [overviewRes, clientsRes] = await Promise.all([
				api.GET('/api/v1/stats/overview', { params: { query } }),
				api.GET('/api/v1/stats/clients', { params: { query } })
			]);
			if (!isLatest()) return;
			overview = unwrap(overviewRes);
			clientStats = unwrap(clientsRes);
		} catch (e) {
			if (!isLatest()) return;
			statsError = e instanceof MiruApiError ? e.detail : 'Failed to load overview stats';
		} finally {
			if (isLatest()) loadingStats = false;
		}
	}

	async function loadHeatmap(
		selectedHeatmapRange: HeatmapRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		const isLatest = startHeatmapRequest();
		if (authStore.isUnlinkedUser) {
			heatmap = null;
			loadingHeatmap = false;
			return;
		}
		loadingHeatmap = true;
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/heatmap', {
					params: {
						query: {
							range: selectedHeatmapRange,
							metric: selectedMetric,
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
			if (isLatest()) heatmap = res;
		} catch {
			// Keep previous heatmap state if overview already reports error
		} finally {
			if (isLatest()) loadingHeatmap = false;
		}
	}

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
		}
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		void loadOverview(range, analyticsMetric, selectedServerId);
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		void loadHeatmap(heatmapRange, analyticsMetric, selectedServerId);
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
			...overview.topShows.map((s) => ({ ...s, kind: 'TV Show' })),
			...overview.topMovies.map((m) => ({ ...m, kind: 'Movie' }))
		];
		return combined
			.sort((a, b) =>
				analyticsMetric === 'duration'
					? b.watchDurationSec - a.watchDurationSec || b.playCount - a.playCount
					: b.playCount - a.playCount || b.watchDurationSec - a.watchDurationSec
			)
			.slice(0, 4);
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

		<!-- Historical Activity Overview (scoped to 7d / 30d / 90d) -->
		<div class="mt-3 flex flex-col gap-4 border-t border-border pt-6 sm:mt-4 sm:pt-7">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<h2 class="font-heading text-base font-semibold text-fg-primary">Activity Overview</h2>
				<RangeTabs value={range} includeAll={false} onchange={(r) => (range = r)} />
			</div>

			{#if statsError}
				<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
					{statsError}
				</div>
			{:else}
				<section
					aria-label="Overview metrics"
					class={cn(
						'grid grid-cols-1 divide-y divide-border rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 sm:grid-cols-2 sm:divide-x sm:divide-y-0 dark:shadow-none',
						loadingStats && overview && 'opacity-65'
					)}
				>
					<div class="flex flex-col justify-between gap-2 px-4 py-3">
						<div class="flex items-baseline justify-between gap-2">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Direct Play ({range})
							</span>
							<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
								{overview
									? overview.decisionBreakdown.total > 0
										? formatStatPercent(overview.decisionBreakdown.directPlayPercent)
										: '—'
									: '—'}
							</span>
						</div>
						{#if overview && overview.totalPlays > 0}
							<div class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle">
								<div
									class={`h-full rounded-full bg-direct-play transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.directPlay > 0 ? 'min-w-0.5' : ''}`}
									style:width={statBarWidth(overview.decisionBreakdown.directPlayPercent)}
								></div>
								<div
									class={`h-full rounded-full bg-direct-stream transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.directStream > 0 ? 'min-w-0.5' : ''}`}
									style:width={statBarWidth(overview.decisionBreakdown.directStreamPercent)}
								></div>
								<div
									class={`h-full rounded-full bg-hw-transcode transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.transcode > 0 ? 'min-w-0.5' : ''}`}
									style:width={statBarWidth(overview.decisionBreakdown.transcodePercent)}
								></div>
							</div>
						{/if}
						<p class="text-xs text-pretty text-fg-muted">
							{#if overview}
								{overview.decisionBreakdown.total > 0
									? `${overview.decisionBreakdown.directPlay} Direct Play · ${overview.decisionBreakdown.directStream} Direct Stream · ${overview.decisionBreakdown.transcode} Transcode`
									: 'No plays yet'}
							{:else}
								{loadingStats ? 'Loading…' : 'Unavailable'}
							{/if}
						</p>
					</div>

					<div class="flex flex-col justify-between gap-2 px-4 py-3">
						<div class="flex items-baseline justify-between gap-2">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Watch Time ({range})
							</span>
							<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
								{overview ? (overview.totalPlays > 0 ? formatDurationSec(overview.totalWatchDurationSec) : '—') : '—'}
							</span>
						</div>
						<p class="text-xs text-pretty text-fg-muted">
							{#if overview}
								{overview.totalPlays > 0
									? `${formatCount(overview.totalPlays, 'play', 'plays')} · ${formatCount(overview.activeUsers, 'active user', 'active users')}`
									: 'No plays yet'}
							{:else}
								{loadingStats ? 'Loading…' : 'Unavailable'}
							{/if}
						</p>
					</div>
				</section>

				<section
					class={cn(
						'grid grid-cols-1 gap-4 transition-opacity duration-150 lg:grid-cols-3',
						loadingStats && overview && 'opacity-65'
					)}
				>
					<DailyActivityPanel
						playsPerDay={overview?.playsPerDay ?? []}
						{range}
						metric={analyticsMetric}
						{selectedServerId}
						loading={loadingStats}
						class="lg:col-span-2"
					/>

					<div
						class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
					>
						<h3 class="font-heading text-sm font-semibold text-fg-primary">Top Watched ({range})</h3>
						{#if topWatched.length === 0}
							<div class="flex flex-1 items-center justify-center rounded-lg bg-elevated/50 py-8 text-xs text-fg-muted">
								{loadingStats ? 'Loading stats…' : 'No plays in this range'}
							</div>
						{:else}
							<div class="flex flex-col gap-2">
								{#each topWatched as item, idx}
									<button
										type="button"
										onclick={() =>
											void mediaDetailsModal.open(item.ratingKey, {
												preferSeries: item.kind === 'TV Show',
												...(selectedServerId ? { serverId: selectedServerId } : {})
											})}
										class="group flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg border border-transparent bg-elevated px-3 py-2 text-left transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-cyan/50 hover:bg-subtle/60 active:scale-[0.99] motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors group-hover:text-cyan-hi">
													{item.title}
												</p>
												<p class="text-xs text-fg-muted">
													{item.kind} · {formatCount(item.playCount, 'play', 'plays')}
												</p>
											</div>
										</div>
										<span class="shrink-0 font-mono text-xs font-semibold text-fg-secondary tabular-nums">
											{formatDurationSec(item.watchDurationSec)}
										</span>
									</button>
								{/each}
							</div>
						{/if}
					</div>
				</section>

				<!-- Watch Analytics: Clients, Codecs & Transcode Reasons + Viewing Heatmap -->
				<section class="flex flex-col gap-4" aria-label="Watch analytics">
					<ClientsCodecsPanel {clientStats} metric={analyticsMetric} loading={loadingStats} />
					<ViewingHeatmap
						{heatmap}
						range={heatmapRange}
						metric={analyticsMetric}
						loading={loadingHeatmap}
						serverId={selectedServerId}
						onchangeRange={(next) => (heatmapRange = next)}
					/>
				</section>
			{/if}
		</div>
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
