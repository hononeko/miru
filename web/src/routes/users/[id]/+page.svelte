<script lang="ts">
	import { page } from '$app/state';
	import { goto } from '$app/navigation';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		LinkedUserProfileDto,
		StatsRange,
		UserDetailResponse,
		UserStatsResponse,
		WrappedStatsResponse
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import UserNameEditor from '$components/miru/UserNameEditor.svelte';
	import WrappedSection from '$components/miru/WrappedSection.svelte';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatCalendarDate,
		formatDurationSec,
		formatStatPercent,
		getCalendarDateAxisParts,
		statBarWidth
	} from '$lib/utils';

	let lastDefaultRange = preferencesStore.prefs.defaultStatsRange;
	let range = $state<StatsRange>(lastDefaultRange);
	let selectedServerId = $state<string | null>(null);
	let detail = $state<UserDetailResponse | null>(null);
	let stats = $state<UserStatsResponse | null>(null);
	let loading = $state(true);
	let error = $state<string | null>(null);

	const currentUtcYear = new Date().getUTCFullYear();
	let wrappedYear = $state<number>(currentUtcYear);
	let wrapped = $state<WrappedStatsResponse | null>(null);
	let loadingWrapped = $state(false);

	$effect(() => {
		const nextDefault = preferencesStore.prefs.defaultStatsRange;
		if (nextDefault !== lastDefaultRange) {
			lastDefaultRange = nextDefault;
			range = nextDefault;
		}
	});

	const userId = $derived(page.params.id ?? '');
	const linkedProfiles = $derived.by<LinkedUserProfileDto[]>(() => {
		if (!detail) return [];
		if (detail.user.linkedProfiles && detail.user.linkedProfiles.length > 0) {
			return detail.user.linkedProfiles;
		}
		return [
			{
				userId: detail.user.id,
				serverId: detail.user.serverId,
				serverName: detail.user.serverName,
				serverType: detail.user.serverType,
				externalUserId: detail.user.externalUserId,
				username: detail.user.username,
				displayName: detail.user.displayName,
				isAdmin: detail.user.isAdmin,
				avatarUrl: detail.user.avatarUrl,
				lastSeenAtMs: detail.user.lastSeenAtMs
			}
		];
	});
	const showServerBadges = $derived(
		serversStore.hasMultipleServers ||
			linkedProfiles.length > 1 ||
			linkedProfiles.some((p) => serversStore.isDisconnected(p.serverId))
	);
	const userServerId = $derived(
		selectedServerId ?? (linkedProfiles.length <= 1 ? detail?.user.serverId?.trim() || null : null)
	);
	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);

	const availableYears = $derived.by(() => {
		const years = new Set<number>([currentUtcYear, currentUtcYear - 1, currentUtcYear - 2]);
		for (const play of detail?.recentPlays ?? []) {
			const y = new Date(play.stoppedAtMs).getUTCFullYear();
			if (y >= 1970 && y <= 2100) years.add(y);
		}
		return Array.from(years).sort((a, b) => b - a);
	});

	async function loadProfile(
		id: string,
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		if (!id) return;
		if (!authStore.isAdmin) {
			loading = false;
			return;
		}
		loading = true;
		error = null;
		try {
			const [dRes, sRes] = await Promise.all([
				api.GET('/api/v1/users/{id}', {
					params: {
						path: { id },
						...(serverId ? { query: { serverId } } : {})
					}
				}),
				api.GET('/api/v1/users/{id}/stats', {
					params: {
						path: { id },
						query: {
							range: selectedRange,
							metric: selectedMetric,
							...(serverId ? { serverId } : {})
						}
					}
				})
			]);
			detail = unwrap(dRes);
			stats = unwrap(sRes);
		} catch (e) {
			error = e instanceof MiruApiError ? e.detail : 'Failed to load user profile';
		} finally {
			loading = false;
		}
	}

	/** Reloads the profile for the server filter after a name was saved; the stats stay as they are. */
	async function refreshDetail() {
		const id = userId;
		const serverId = selectedServerId;
		try {
			const refreshed = unwrap(
				await api.GET('/api/v1/users/{id}', {
					params: {
						path: { id },
						...(serverId ? { query: { serverId } } : {})
					}
				})
			);
			if (id === userId && serverId === selectedServerId) detail = refreshed;
		} catch {
			// The editor already said whether the name was saved; the profile shown is just a moment older.
		}
	}

	function handleNameSaved(saved: UserDetailResponse) {
		// The saved person is the whole of them; with a server picked, the page shows only that server's part.
		if (selectedServerId) {
			void refreshDetail();
		} else {
			detail = saved;
		}
		if (authStore.principal?.accountId && saved.user.accountId === authStore.principal.accountId) {
			void authStore.refreshPrincipal();
		}
	}

	async function loadWrapped(
		id: string,
		year: number,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		if (!id || !authStore.isAdmin) return;
		loadingWrapped = true;
		try {
			wrapped = unwrap(
				await api.GET('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year },
						query: {
							userId: id,
							metric: selectedMetric,
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
		} catch {
			wrapped = null;
		} finally {
			loadingWrapped = false;
		}
	}

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
		}
	});

	$effect(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
			return;
		}
		void loadProfile(userId, range, analyticsMetric, selectedServerId);
	});

	$effect(() => {
		if (!authStore.loading && authStore.isAdmin && userId) {
			void loadWrapped(userId, wrappedYear, analyticsMetric, selectedServerId);
		}
	});

	const dailyDays = $derived(stats?.playsPerDay ?? []);

	const dailyBars = $derived.by<BarPoint[]>(() => {
		const days = dailyDays;
		return days.map((d, idx) => {
			const axis = getCalendarDateAxisParts(d.date, idx > 0 ? days[idx - 1].date : null);
			const formattedDate = formatCalendarDate(d.date, preferencesStore.prefs.dateFormat);
			const playsText = `${d.playCount} ${d.playCount === 1 ? 'play' : 'plays'}`;
			return {
				id: d.date,
				label: axis.dayLabel,
				subLabel: axis.monthLabel,
				value: analyticsMetric === 'duration' ? d.watchDurationSec : d.playCount,
				tooltip: `${formattedDate}: ${playsText} (${formatDurationSec(d.watchDurationSec)})`,
				ariaLabel: `${formattedDate}: ${playsText}, ${formatDurationSec(d.watchDurationSec)}`
			};
		});
	});

	const peakDay = $derived.by(() => {
		const days = stats?.playsPerDay ?? [];
		if (days.length === 0) return null;
		return days.reduce(
			(best, cur) =>
				(analyticsMetric === 'duration'
					? cur.watchDurationSec > best.watchDurationSec
					: cur.playCount > best.playCount)
					? cur
					: best,
			days[0]
		);
	});
</script>

<svelte:head>
	<title>{detail ? `${detail.user.displayName || detail.user.username} · Users · Miru` : 'User Profile · Miru'}</title>
</svelte:head>

<div class="flex flex-col gap-5">
	{#if !authStore.isAdmin}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			Administrator role is required to view user profiles.
		</div>
	{:else if error}
		<div class="flex flex-col gap-3">
			<PageHeader title="User profile" back={{ href: '/users', label: 'Users' }} />
			<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
				{error}
			</div>
		</div>
	{:else if loading && !detail}
		<div class="rounded-xl border border-border bg-surface p-10 text-center font-mono text-xs text-fg-muted">
			Loading user profile…
		</div>
	{:else if detail && stats}
		<PageHeader back={{ href: '/users', label: 'Users' }}>
			{#snippet leading()}
				<ProxiedImage
					src={detail!.user.avatarUrl}
					alt=""
					fallbackLabel={detail!.user.displayName || detail!.user.username}
					variant="avatar"
					class="h-14 w-14 text-xl"
				/>
			{/snippet}
			{#snippet heading()}
				{#key detail!.user.id}
					<UserNameEditor
						user={detail!.user}
						profiles={linkedProfiles}
						canEdit={authStore.isAdmin}
						onsaved={handleNameSaved}
					/>
				{/key}
			{/snippet}
			{#snippet badges()}
				{#if detail!.user.isAdmin}
					<Tag tone="primary">ADMIN</Tag>
				{/if}
				{#if showServerBadges}
					{#each linkedProfiles as profile (profile.userId)}
						<ServerBadge
							serverId={profile.serverId}
							serverType={profile.serverType}
							serverName={profile.serverName}
						/>
					{/each}
				{/if}
				{#if detail!.activeStreams.length > 0}
					<StatusBadge tone="direct-play" pulse>
						WATCHING {detail!.activeStreams[0].media.title}
					</StatusBadge>
				{/if}
			{/snippet}
			{#snippet details()}
				<p class="text-xs text-fg-secondary">
					{#if linkedProfiles.length > 1}
						Linked across {linkedProfiles.length} servers · Last seen {#if detail!.user.isStreaming}Active now{:else}<Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{:else}
						External ID #{detail!.user.externalUserId} · Last seen {#if detail!.user.isStreaming}Active now{:else}<Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{/if}
				</p>
			{/snippet}
			{#snippet actions()}
				<RangeTabs value={range} onchange={(r) => (range = r)} />
			{/snippet}
		</PageHeader>

		<ServerFilterBar
			{selectedServerId}
			onchange={(serverId) => {
				selectedServerId = serverId;
			}}
		/>

		<!-- KPIs (Plays, Watch Time, Avg Completion, Longest Binge Streak, Direct Play, HW Transcode) -->
		<section class="grid grid-cols-2 gap-3 lg:grid-cols-3 xl:grid-cols-6 lg:gap-4">
			<KpiCard
				label={`Plays (${range})`}
				value={stats.totalPlays.toLocaleString()}
				subtitle={`${detail.totalPlays.toLocaleString()} lifetime plays`}
				dotClass="bg-primary"
			/>
			<KpiCard
				label={`Watch Time (${range})`}
				value={formatDurationSec(stats.totalWatchDurationSec)}
				subtitle={`${formatDurationSec(detail.totalWatchDurationSec)} lifetime`}
				dotClass="bg-cyan"
			/>
			<KpiCard
				label="Avg Completion"
				value={formatStatPercent(stats.averageCompletionPercent)}
				subtitle={`${stats.completedPlays.toLocaleString()} completed plays`}
				dotClass="bg-direct-play"
			/>
			<KpiCard
				label="Longest Binge Streak"
				value={`${stats.longestBingeStreakDays} ${stats.longestBingeStreakDays === 1 ? 'day' : 'days'}`}
				subtitle={`Peak ${stats.maxDailyPlays} ${stats.maxDailyPlays === 1 ? 'play' : 'plays'} in a day`}
				dotClass="bg-primary"
			/>
			<KpiCard
				label="Direct Play"
				value={formatStatPercent(stats.decisionBreakdown.directPlayPercent)}
				subtitle={`${stats.decisionBreakdown.directPlay} Direct · ${stats.decisionBreakdown.directStream} Remux`}
				dotClass="bg-direct-play"
			/>
			<KpiCard
				label="HW Transcode"
				value={formatStatPercent(stats.decisionBreakdown.hwTranscodePercent)}
				subtitle={`${stats.decisionBreakdown.hwTranscode} GPU · ${stats.decisionBreakdown.transcode} total transcodes`}
				dotClass="bg-hw-transcode"
			/>
		</section>

		<!-- Charts Row + Most Rewatched -->
		<section class="grid grid-cols-1 gap-4 lg:grid-cols-3">
			<div class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4">
				<div class="flex items-center justify-between gap-2">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Daily Activity ({range})
					</h2>
					{#if peakDay && (analyticsMetric === 'duration' ? peakDay.watchDurationSec > 0 : peakDay.playCount > 0)}
						<span class="font-mono text-[11px] font-medium text-primary-text">
							Peak: {analyticsMetric === 'duration' ? formatDurationSec(peakDay.watchDurationSec) : `${peakDay.playCount} plays`} ({peakDay.date})
						</span>
					{/if}
				</div>
				<BarChart points={dailyBars} heightClass="h-36">
					{#snippet detail(_point, idx, close)}
						{@const day = dailyDays[idx]}
						{#if day}
							<div class="flex flex-col gap-2 text-xs">
								<div class="flex items-center justify-between gap-2 border-b border-border pb-2">
									<div class="flex items-center gap-1.5">
										<span class="font-mono text-xs font-semibold text-fg-primary">
											{formatCalendarDate(day.date, preferencesStore.prefs.dateFormat)}
										</span>
										{#if peakDay?.date === day.date}
											<Tag tone="primary" mono>PEAK</Tag>
										{/if}
									</div>
									<span class="font-mono text-[11px] text-cyan-hi tabular-nums">
										{day.playCount} {day.playCount === 1 ? 'play' : 'plays'} · {formatDurationSec(day.watchDurationSec)}
									</span>
								</div>

								{#if day.media.length > 0}
									<div class="flex max-h-48 flex-col gap-1 overflow-y-auto">
										{#each day.media as item (`${item.mediaType}:${item.ratingKey}:${item.title}`)}
											<button
												type="button"
												onclick={() => {
													close();
													void mediaDetailsModal.open(item.ratingKey, {
														preferSeries: item.mediaType === 'show',
														...(userServerId ? { serverId: userServerId } : {})
													});
												}}
												class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-2.5 py-1.5 text-left transition-colors hover:bg-subtle/80"
											>
												<span class="truncate font-heading text-[11px] font-semibold text-fg-primary group-hover:text-cyan-hi">
													{item.title}
												</span>
												<span class="shrink-0 font-mono text-[10px] text-fg-secondary tabular-nums">
													{item.playCount} {item.playCount === 1 ? 'play' : 'plays'} · {formatDurationSec(item.watchDurationSec)}
												</span>
											</button>
										{/each}
									</div>
								{/if}
							</div>
						{/if}
					{/snippet}
				</BarChart>
			</div>

			<div class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4">
				<div class="flex flex-col gap-3">
					<div class="flex items-center justify-between gap-2">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">Most Rewatched</h2>
					</div>
					{#if stats.mostRewatched.length === 0}
						<EmptyState compact title="Nothing watched twice in this range" />
					{:else}
						<div class="flex flex-col gap-2">
							{#each stats.mostRewatched.slice(0, 4) as item, idx (item.ratingKey)}
								<button
									type="button"
									onclick={() => {
										void mediaDetailsModal.open(item.ratingKey, userServerId ? { serverId: userServerId } : undefined);
									}}
									class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-colors hover:bg-subtle/60"
								>
									<div class="flex min-w-0 items-center gap-2.5">
										<span
											class={idx === 0
												? 'font-mono text-xs font-bold text-primary-text'
												: 'font-mono text-xs font-bold text-cyan-hi'}
										>
											{String(idx + 1).padStart(2, '0')}
										</span>
										<div class="min-w-0">
											<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
												{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
											</p>
											<p class="text-[10px] text-fg-muted">
												{item.playCount} plays · {formatDurationSec(item.watchDurationSec)}
											</p>
										</div>
									</div>
									<Tag tone={idx === 0 ? 'primary' : 'cyan'} mono>{item.playCount}x</Tag>
								</button>
							{/each}
						</div>
					{/if}
				</div>
			</div>

			<div class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4">
				<div class="flex flex-col gap-3">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">Top Platforms</h2>
					{#if stats.topPlatforms.length === 0}
						<EmptyState compact title="No plays in this range" />
					{:else}
						{#each stats.topPlatforms.slice(0, 4) as plat, idx}
							<div class="flex flex-col gap-1">
								<div class="flex items-center justify-between text-xs">
									<span class="truncate font-medium text-fg-primary">{plat.platform}</span>
									<span class="shrink-0 font-mono text-[11px] text-fg-secondary tabular-nums">
										{analyticsMetric === 'duration' ? formatDurationSec(plat.watchDurationSec) : plat.playCount} · {formatStatPercent(plat.percent)}
									</span>
								</div>
								<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
									<div
										class={`h-full rounded-full transition-[width] duration-500 ease-[var(--ease-out-quart)] ${idx === 0 ? 'bg-primary' : 'bg-cyan'} ${plat.percent > 0 ? 'min-w-0.5' : ''}`}
										style:width={statBarWidth(plat.percent)}
									></div>
								</div>
							</div>
						{/each}
					{/if}
				</div>

				{#if stats.libraryBreakdown.length > 0}
					<div class="flex flex-wrap gap-1.5 border-t border-border pt-3">
						{#each stats.libraryBreakdown as lib}
							<Tag tone="cyan" mono>
								Sec {lib.librarySectionKey ?? 'unknown'} · {formatStatPercent(lib.percent, 0)}
							</Tag>
						{/each}
					</div>
				{/if}
			</div>
		</section>

		<!-- Year in Review (Wrapped) Section -->
		<WrappedSection
			{wrapped}
			loading={loadingWrapped}
			year={wrappedYear}
			years={availableYears}
			onyearchange={(year) => (wrappedYear = year)}
			subjectName={detail.user.displayName || detail.user.username || 'User'}
			{analyticsMetric}
		/>

		<!-- Recent Plays -->
		<section class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
			<div class="flex items-center justify-between">
				<h2 class="font-heading text-sm font-semibold text-fg-primary">Recent Plays</h2>
				<a href="/history" class="font-heading text-xs font-semibold text-cyan-hi hover:underline">
					View full history →
				</a>
			</div>

			{#if detail.recentPlays.length === 0}
				<EmptyState compact title="No plays yet" />
			{:else}
				<div class="flex flex-col gap-2">
					{#each detail.recentPlays.slice(0, 6) as play (play.id)}
						<PlayRow
							play={{ ...play, serverId: play.serverId ?? detail.user.serverId }}
							showUser={false}
							showServer={serversStore.hasMultipleServers ||
								linkedProfiles.length > 1 ||
								serversStore.isDisconnected(play.serverId)}
							inset
						/>
					{/each}
				</div>
			{/if}
		</section>
	{/if}
</div>
