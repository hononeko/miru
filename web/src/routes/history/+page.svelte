<script lang="ts">
	import { onMount, tick } from 'svelte';
	import { page } from '$app/state';
	import { ArrowDown, ArrowUp, ArrowUpDown, ChevronLeft, ChevronRight, Search, X } from '@lucide/svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { HistoryDetailResponse, HistoryItemDto, UserSummaryDto } from '$api/types';
	import Badge from '$components/ui/Badge.svelte';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import PlayDetailContent from '$components/miru/PlayDetailContent.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { latestRequest } from '$lib/latestRequest';
	import {
		cn,
		formatCalendarDate,
		formatDurationSec,
		formatMediaTitle,
		formatShortDateTime,
		getDecisionMeta,
		mediaUserLabel
	} from '$lib/utils';

	type MediaFilter = '' | 'movie' | 'episode' | 'track' | 'clip' | 'live_tv';
	type DecisionFilter = '' | 'direct_play' | 'direct_stream' | 'transcode';
	type SortField = 'stopped_at' | 'title' | 'watched_duration' | 'completion_percent';
	type SortDirection = 'asc' | 'desc';

	const COLUMNS: ReadonlyArray<{ label: string; sort?: SortField; alignRight?: boolean }> = [
		{ label: 'When', sort: 'stopped_at' },
		{ label: 'User' },
		{ label: 'Media', sort: 'title' },
		{ label: 'Player' },
		{ label: 'Decision' },
		{ label: 'Duration', sort: 'watched_duration', alignRight: true },
		{ label: 'Done', sort: 'completion_percent', alignRight: true }
	];

	/** The direction a column starts with: newest, longest or most complete first, but titles from A to Z. */
	const INITIAL_SORT_DIR: Record<SortField, SortDirection> = {
		stopped_at: 'desc',
		title: 'asc',
		watched_duration: 'desc',
		completion_percent: 'desc'
	};

	let items = $state<HistoryItemDto[]>([]);
	let users = $state<UserSummaryDto[]>([]);
	let pageNum = $state(1);
	let pageSize = $state(25);
	let totalCount = $state(0);
	let totalPages = $state(0);
	let loading = $state(true);
	let error = $state<string | null>(null);

	let searchInput = $state('');
	let q = $state('');
	let selectedServerId = $state<string | null>(null);
	let userId = $state('');
	let mediaType = $state<MediaFilter>('');
	let decision = $state<DecisionFilter>('');
	// Plays stopped within these inclusive ISO-8601 bounds, e.g. one heatmap hour linked from the dashboard
	let fromIso = $state<string | null>(null);
	let toIso = $state<string | null>(null);
	let sortBy = $state<SortField>('stopped_at');
	let sortDir = $state<SortDirection>('desc');

	// Detail drawer / mobile bottom sheet
	let selectedId = $state<string | null>(null);
	let detailOpen = $state(false);
	let detail = $state<HistoryDetailResponse | null>(null);
	let detailLoading = $state(false);
	let detailError = $state<string | null>(null);

	let debounceTimer: ReturnType<typeof setTimeout> | null = null;

	function onSearchInput(val: string) {
		searchInput = val;
		if (debounceTimer) clearTimeout(debounceTimer);
		debounceTimer = setTimeout(() => {
			q = val.trim();
			pageNum = 1;
		}, 250);
	}

	function sortByField(field: SortField) {
		if (sortBy === field) {
			sortDir = sortDir === 'desc' ? 'asc' : 'desc';
		} else {
			sortBy = field;
			sortDir = INITIAL_SORT_DIR[field];
		}
		pageNum = 1;
	}

	function clearFilters() {
		if (debounceTimer) clearTimeout(debounceTimer);
		searchInput = '';
		q = '';
		selectedServerId = null;
		userId = '';
		mediaType = '';
		decision = '';
		fromIso = null;
		toIso = null;
		pageNum = 1;
	}

	function clearTimeWindow() {
		fromIso = null;
		toIso = null;
		pageNum = 1;
	}

	function isoParam(name: string): string | null {
		const raw = page.url.searchParams.get(name)?.trim();
		return raw && !Number.isNaN(Date.parse(raw)) ? raw : null;
	}

	function formatUtcInstant(iso: string): string {
		const at = new Date(iso);
		const time = at.toISOString().slice(11, 16);
		return `${formatCalendarDate(at.toISOString().slice(0, 10), preferencesStore.prefs.dateFormat)} ${time} UTC`;
	}

	/** One UTC hour reads as a date and hour slot; any other window as its two ends. */
	function formatTimeWindow(from: string | null, to: string | null): string {
		if (from && to) {
			const start = new Date(from);
			const end = new Date(to);
			const isOneHour =
				start.getUTCMinutes() === 0 &&
				start.getUTCSeconds() === 0 &&
				start.getUTCMilliseconds() === 0 &&
				end.getTime() - start.getTime() === 3_600_000 - 1;
			if (isOneHour) {
				const h = String(start.getUTCHours()).padStart(2, '0');
				const date = formatCalendarDate(start.toISOString().slice(0, 10), preferencesStore.prefs.dateFormat);
				return `${date} · ${h}:00–${h}:59 UTC`;
			}
			return `${formatUtcInstant(from)} – ${formatUtcInstant(to)}`;
		}
		if (from) return `since ${formatUtcInstant(from)}`;
		return to ? `until ${formatUtcInstant(to)}` : '';
	}

	async function loadUsers(serverId: string | null = selectedServerId) {
		if (!authStore.isAdmin) {
			users = [];
			return;
		}
		try {
			const res = unwrap(
				await api.GET('/api/v1/users', serverId ? { params: { query: { serverId } } } : undefined)
			);
			users = res.users;
		} catch {
			// Optional user filter dropdown
		}
	}

	const startHistoryRequest = latestRequest();
	const startDetailRequest = latestRequest();

	async function loadHistory() {
		const isLatest = startHistoryRequest();
		if (authStore.isUnlinkedUser) {
			items = [];
			totalCount = 0;
			totalPages = 0;
			error = null;
			loading = false;
			return;
		}
		loading = true;
		error = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/history', {
					params: {
						query: {
							q: q || undefined,
							serverId: selectedServerId || undefined,
							userId: authStore.isAdmin ? userId || undefined : undefined,
							mediaType: mediaType || undefined,
							decision: decision || undefined,
							from: fromIso || undefined,
							to: toIso || undefined,
							sortBy,
							sortDir,
							page: pageNum,
							pageSize
						}
					}
				})
			);
			if (!isLatest()) return;
			items = res.items;
			totalCount = res.totalCount;
			totalPages = res.totalPages;
		} catch (e) {
			if (!isLatest()) return;
			error = e instanceof MiruApiError ? e.detail : 'Failed to load playback history';
		} finally {
			if (isLatest()) loading = false;
		}
	}

	async function openDetail(id: string) {
		const isLatest = startDetailRequest();
		selectedId = id;
		detailOpen = true;
		detailLoading = true;
		detailError = null;
		detail = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/history/{id}', {
					params: { path: { id } }
				})
			);
			if (isLatest()) detail = res;
		} catch (e) {
			if (!isLatest()) return;
			detailError = e instanceof MiruApiError ? e.detail : 'Failed to load play details';
		} finally {
			if (isLatest()) detailLoading = false;
		}
	}

	/** The sheet closes first: its focus trap and dismiss handling do not work around a dialog on top of it. */
	async function openMediaFromDetail(ratingKey: string, serverId?: string | null) {
		detailOpen = false;
		await tick();
		const sid = serverId?.trim();
		void mediaDetailsModal.open(ratingKey, sid ? { serverId: sid } : undefined);
	}

	onMount(() => {
		void loadUsers(selectedServerId);
	});

	let lastUrlQ = $state<string | null>(null);
	let lastUrlServerId = $state<string | null>(null);
	let lastUrlWindow = $state<string | null>(null);
	$effect(() => {
		const paramFrom = isoParam('from');
		const paramTo = isoParam('to');
		const windowKey = `${paramFrom ?? ''}/${paramTo ?? ''}`;
		if (windowKey !== lastUrlWindow) {
			lastUrlWindow = windowKey;
			if (paramFrom || paramTo) {
				fromIso = paramFrom;
				toIso = paramTo;
				pageNum = 1;
			}
		}
		const paramQ = page.url.searchParams.get('q')?.trim() ?? '';
		if (paramQ !== lastUrlQ) {
			lastUrlQ = paramQ;
			if (paramQ) {
				searchInput = paramQ;
				q = paramQ;
				pageNum = 1;
			}
		}
		const paramServerId = page.url.searchParams.get('serverId')?.trim() || null;
		if (paramServerId !== lastUrlServerId) {
			lastUrlServerId = paramServerId;
			if (paramServerId) {
				selectedServerId = paramServerId;
				pageNum = 1;
			}
		}
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
			userId = '';
			pageNum = 1;
		}
	});

	// Re-run whenever query inputs change
	$effect(() => {
		void authStore.isUnlinkedUser;
		void q;
		void selectedServerId;
		void userId;
		void mediaType;
		void decision;
		void fromIso;
		void toIso;
		void sortBy;
		void sortDir;
		void pageNum;
		void pageSize;
		void loadHistory();
	});

	// The text as typed, so that Reset is there before the search is applied and for blank searches too
	const hasActiveFilters = $derived(
		Boolean(searchInput || q || selectedServerId || userId || mediaType || decision || fromIso || toIso)
	);
</script>

<svelte:head>
	<title>Playback History · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<!-- Page Header -->
	<div class="flex flex-wrap items-center justify-between gap-3">
		<div>
			<h1 class="font-display text-2xl font-bold tracking-wide text-fg-primary sm:text-3xl">
				Playback History
			</h1>
			<p class="mt-0.5 text-xs text-fg-secondary sm:text-sm">
				{authStore.isAdmin
					? 'Searchable, filterable playback log across all users & devices'
					: 'Your scoped playback history across linked media profiles and devices'}
			</p>
		</div>
		<Badge tone="cyan" mono>{totalCount.toLocaleString()} PLAYS</Badge>
	</div>

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="playback history" />
	{:else}
	<ServerFilterBar
		{selectedServerId}
		onchange={(serverId) => {
			selectedServerId = serverId;
			userId = '';
			pageNum = 1;
			void loadUsers(serverId);
		}}
	/>

	<!-- Filter Toolbar -->
	<div class="flex flex-col gap-2.5 lg:flex-row lg:items-center">
		<div class="relative flex-1">
			<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
			<input
				type="search"
				value={searchInput}
				oninput={(e) => onSearchInput(e.currentTarget.value)}
				placeholder="Search title, show, season…"
				aria-label="Search playback history"
				class={cn(
					'w-full rounded-lg border border-input-border bg-surface py-2 pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-cyan focus:outline-none focus:ring-2 focus:ring-cyan [&::-webkit-search-cancel-button]:hidden',
					hasActiveFilters ? 'pr-24' : 'pr-3'
				)}
			/>
			{#if hasActiveFilters}
				<Button
					variant="ghost"
					size="sm"
					onclick={clearFilters}
					title="Clear the search and all filters"
					class="absolute right-1 top-1/2 h-7 -translate-y-1/2 gap-1.5 px-2.5"
				>
					Reset
					<X class="h-3.5 w-3.5" />
				</Button>
			{/if}
		</div>

		<div class="flex flex-wrap items-center gap-2">
			{#if authStore.isAdmin}
				<select
					value={userId}
					onchange={(e) => {
						userId = e.currentTarget.value;
						pageNum = 1;
					}}
					aria-label="Filter by user"
					class="rounded-lg border border-input-border bg-surface px-2.5 py-2 text-xs font-medium text-fg-primary focus:border-cyan focus:outline-none focus:ring-2 focus:ring-cyan"
				>
					<option value="">All Users</option>
					{#each users as u}
						<option value={u.id}>{u.displayName || u.username}</option>
					{/each}
				</select>
			{/if}

			<select
				bind:value={mediaType}
				onchange={() => (pageNum = 1)}
				aria-label="Filter by media type"
				class="rounded-lg border border-input-border bg-surface px-2.5 py-2 text-xs font-medium text-fg-primary focus:border-cyan focus:outline-none focus:ring-2 focus:ring-cyan"
			>
				<option value="">All Types</option>
				<option value="movie">Movies</option>
				<option value="episode">Episodes</option>
				<option value="track">Music</option>
				<option value="live_tv">Live TV</option>
			</select>

			<select
				bind:value={decision}
				onchange={() => (pageNum = 1)}
				aria-label="Filter by stream decision"
				class="rounded-lg border border-input-border bg-surface px-2.5 py-2 text-xs font-medium text-fg-primary focus:border-cyan focus:outline-none focus:ring-2 focus:ring-cyan"
			>
				<option value="">All Decisions</option>
				<option value="direct_play">Direct Play</option>
				<option value="direct_stream">Direct Stream</option>
				<option value="transcode">Transcode</option>
			</select>

			<!-- The compact cards below md have no column headers to sort by -->
			<div class="flex items-center gap-2 md:hidden">
				<select
					value={sortBy}
					onchange={(e) => sortByField(e.currentTarget.value as SortField)}
					aria-label="Sort by"
					class="rounded-lg border border-input-border bg-surface px-2.5 py-2 text-xs font-medium text-fg-primary focus:border-cyan focus:outline-none focus:ring-2 focus:ring-cyan"
				>
					{#each COLUMNS as column (column.label)}
						{#if column.sort}
							<option value={column.sort}>Sort: {column.label}</option>
						{/if}
					{/each}
				</select>
				<Button
					variant="outline"
					size="icon"
					onclick={() => sortByField(sortBy)}
					aria-label={sortDir === 'desc' ? 'Sorted descending, switch to ascending' : 'Sorted ascending, switch to descending'}
				>
					{#if sortDir === 'desc'}
						<ArrowDown class="h-3.5 w-3.5" />
					{:else}
						<ArrowUp class="h-3.5 w-3.5" />
					{/if}
				</Button>
			</div>
		</div>
	</div>

	{#if fromIso || toIso}
		<div class="flex flex-wrap items-center gap-2">
			<span
				class="inline-flex items-center gap-1.5 rounded-full border border-cyan/60 bg-cyan-soft py-1 pl-3 pr-1 text-xs text-cyan-hi"
				data-testid="history-time-window"
			>
				<span class="font-medium">Stopped</span>
				<span class="font-mono tabular-nums">{formatTimeWindow(fromIso, toIso)}</span>
				<button
					type="button"
					onclick={clearTimeWindow}
					aria-label="Remove the time filter"
					class="inline-flex h-5 w-5 cursor-pointer items-center justify-center rounded-full hover:bg-cyan/20"
				>
					<X class="h-3 w-3" />
				</button>
			</span>
		</div>
	{/if}

	{#if error}
		<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{/if}

	<!-- DESKTOP TABLE (>= md) -->
	<div class="hidden md:block overflow-hidden rounded-xl border border-border bg-surface">
		<div class="overflow-x-auto">
			<table class="w-full border-collapse text-left">
				<thead>
					<tr class="border-b border-border bg-elevated font-heading text-[10px] font-semibold uppercase tracking-wider text-fg-muted">
						{#each COLUMNS as column (column.label)}
							{#if column.sort}
								{@const sort = column.sort}
								{@const active = sortBy === sort}
								<th
									aria-sort={active ? (sortDir === 'desc' ? 'descending' : 'ascending') : 'none'}
									class={cn('p-0', column.alignRight && 'text-right')}
								>
									<button
										type="button"
										onclick={() => sortByField(sort)}
										class={cn(
											'group inline-flex w-full cursor-pointer items-center gap-1 px-4 py-2.5 uppercase transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-cyan',
											column.alignRight && 'justify-end',
											active && 'text-fg-primary'
										)}
									>
										{column.label}
										{#if !active}
											<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
										{:else if sortDir === 'desc'}
											<ArrowDown class="h-3 w-3 text-primary-text" />
										{:else}
											<ArrowUp class="h-3 w-3 text-primary-text" />
										{/if}
									</button>
								</th>
							{:else}
								<th class="px-4 py-2.5">{column.label}</th>
							{/if}
						{/each}
					</tr>
				</thead>
				<tbody class="divide-y divide-border text-xs">
					{#if loading && items.length === 0}
						<tr>
							<td colspan="7" class="px-4 py-12 text-center font-mono text-xs text-fg-muted">
								Loading playback history…
							</td>
						</tr>
					{:else if items.length === 0}
						<tr>
							<td colspan="7" class="px-4 py-12 text-center text-xs text-fg-muted">
								No playback records match your current filters.
							</td>
						</tr>
					{:else}
						{#each items as item (item.id)}
							{@const titles = formatMediaTitle(item)}
							{@const dec = getDecisionMeta(item.streamDecision, item.hwTranscode)}
							{@const selected = selectedId === item.id && detailOpen}
							<tr
								onclick={() => openDetail(item.id)}
								class={cn(
									'cursor-pointer transition-colors',
									selected ? 'bg-primary-soft/80' : 'hover:bg-elevated/70'
								)}
							>
								<td class="whitespace-nowrap px-4 py-3 font-mono text-[11px] text-fg-secondary tabular-nums">
									{formatShortDateTime(item.stoppedAtMs, preferencesStore.prefs)}
								</td>
								<td class="whitespace-nowrap px-4 py-3 font-heading text-xs font-semibold text-fg-primary">
									{mediaUserLabel(item.displayName || item.username || item.userId, item.userDeactivated)}
								</td>
								<td class="max-w-[300px] px-4 py-3">
									<button
										type="button"
										onclick={(e) => {
											e.stopPropagation();
											const sid = item.serverId?.trim();
											void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
										}}
										class="block max-w-full cursor-pointer text-left hover:text-cyan-hi hover:underline"
									>
										<p class="truncate font-heading text-xs font-semibold text-fg-primary hover:text-cyan-hi">
											{titles.primary}
										</p>
									</button>
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="truncate text-[11px] text-fg-muted">{titles.secondary}</p>
										{#if serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
											<ServerBadge
												serverId={item.serverId}
												serverType={item.serverType}
												serverName={item.serverName}
											/>
										{/if}
									</div>
								</td>
								<td class="whitespace-nowrap px-4 py-3 text-fg-secondary">
									{item.playerName || item.playerProduct || item.playerPlatform || '—'}
								</td>
								<td class="whitespace-nowrap px-4 py-3">
									<Badge tone={dec.tone} dot>{dec.shortLabel}</Badge>
								</td>
								<td class="whitespace-nowrap px-4 py-3 text-right font-mono text-[11px] text-fg-primary tabular-nums">
									{formatDurationSec(item.watchedDurationSec)}
								</td>
								<td
									class={cn(
										'whitespace-nowrap px-4 py-3 text-right font-mono text-[11px] font-semibold tabular-nums',
										item.isWatched ? 'text-direct-play' : 'text-fg-muted'
									)}
								>
									{Math.round(item.completionPercent)}%
								</td>
							</tr>
						{/each}
					{/if}
				</tbody>
			</table>
		</div>
	</div>

	<!-- MOBILE COMPACT CARDS (< md) -->
	<div class="flex flex-col gap-2.5 md:hidden">
		{#if loading && items.length === 0}
			<div class="rounded-xl border border-border bg-surface p-8 text-center font-mono text-xs text-fg-muted">
				Loading playback history…
			</div>
		{:else if items.length === 0}
			<div class="rounded-xl border border-border bg-surface p-8 text-center text-xs text-fg-muted">
				No playback records match your current filters.
			</div>
		{:else}
			{#each items as item (item.id)}
				{@const titles = formatMediaTitle(item)}
				{@const dec = getDecisionMeta(item.streamDecision, item.hwTranscode)}
				{@const selected = selectedId === item.id && detailOpen}
				<div
					class={cn(
						'flex w-full flex-col gap-2 rounded-xl border p-3 text-left transition-colors',
						selected
							? 'border-primary bg-primary-soft/60'
							: 'border-border bg-surface'
					)}
				>
					<div class="flex items-start justify-between gap-2">
						<div class="min-w-0">
							<button
								type="button"
								onclick={() => {
									const sid = item.serverId?.trim();
									void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
								}}
								class="block max-w-full cursor-pointer text-left hover:text-cyan-hi hover:underline"
							>
								<p class="truncate font-heading text-sm font-semibold text-fg-primary">
									{titles.primary}
								</p>
							</button>
							<p class="truncate text-[11px] text-fg-secondary">
								{titles.secondary} · {mediaUserLabel(item.displayName || item.username || item.userId, item.userDeactivated)}
							</p>
							{#if serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
								<div class="mt-1">
									<ServerBadge
										serverId={item.serverId}
										serverType={item.serverType}
										serverName={item.serverName}
									/>
								</div>
							{/if}
						</div>
						<span
							class={cn(
								'shrink-0 font-mono text-xs font-bold tabular-nums',
								item.isWatched ? 'text-direct-play' : 'text-fg-muted'
							)}
						>
							{Math.round(item.completionPercent)}%
						</span>
					</div>
					<div class="flex items-center justify-between gap-2">
						<Badge tone={dec.tone} dot>{dec.label}</Badge>
						<div class="flex items-center gap-2.5">
							<span class="font-mono text-[10px] text-fg-muted tabular-nums">
								{formatDurationSec(item.watchedDurationSec)} · {formatShortDateTime(item.stoppedAtMs, preferencesStore.prefs)}
							</span>
							<button
								type="button"
								onclick={() => openDetail(item.id)}
								class="cursor-pointer font-mono text-[10px] font-semibold text-cyan-hi hover:underline"
							>
								Details
							</button>
						</div>
					</div>
				</div>
			{/each}
		{/if}
	</div>

	<!-- Pagination Footer -->
	{#if totalPages > 0}
		<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
			<span class="font-mono text-[11px] text-fg-muted tabular-nums">
				Page {pageNum} of {totalPages} · {totalCount.toLocaleString()} total
			</span>
			<div class="flex items-center gap-1.5">
				<Button
					variant="secondary"
					size="sm"
					disabled={pageNum <= 1 || loading}
					onclick={() => (pageNum = Math.max(1, pageNum - 1))}
				>
					<ChevronLeft class="h-3.5 w-3.5" />
					Prev
				</Button>
				<Button
					variant="secondary"
					size="sm"
					disabled={pageNum >= totalPages || loading}
					onclick={() => (pageNum = Math.min(totalPages, pageNum + 1))}
				>
					Next
					<ChevronRight class="h-3.5 w-3.5" />
				</Button>
			</div>
		</div>
	{/if}
	{/if}
</div>

<!-- Responsive Slide-Over Drawer (Desktop) / Bottom Sheet (Mobile) -->
<Sheet
	bind:open={detailOpen}
	onOpenChange={(v) => (detailOpen = v)}
	title="Play Details"
	description="Technical stream, player, and timing breakdown"
>
	{#if detailLoading}
		<div class="py-10 text-center font-mono text-xs text-fg-muted">Loading session details…</div>
	{:else if detailError}
		<div class="rounded-lg border border-danger/50 bg-danger-soft p-3 text-xs text-danger">
			{detailError}
		</div>
	{:else if detail}
		<PlayDetailContent
			{detail}
			onopenMedia={(ratingKey, serverId) => void openMediaFromDetail(ratingKey, serverId)}
		/>
	{/if}
</Sheet>
