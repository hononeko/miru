<script lang="ts">
	import { tick } from 'svelte';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import X from '@lucide/svelte/icons/x';
	import { api, unwrap } from '$api/client';
	import type {
		HistoryDetailResponse,
		HistoryItemDto,
		TranscodeCauseCode,
		UserSummaryDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import PlayDetailContent from '$components/miru/PlayDetailContent.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import PlaybackLogFilterBar, {
		type SortField
	} from '$components/miru/PlaybackLogFilterBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import type { UnrecognizedSearchToken } from '$lib/historySearchShorthand';
	import type {
		HistoryFilterState,
		HistorySearchContext
	} from '$lib/history/HistoryFilterState.svelte';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { isHistoryExportEligible } from '$lib/serverHistoryImport';
	import { formatDurationSec, formatIsoDateInTimeZone } from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import {
		formatMediaTitle,
		formatTranscodeCauseLabel,
		getDecisionMeta,
		hasHistoricalCompletion,
		mediaUserLabel
	} from '$lib/format/streams';
	import { buildPaginationItems, cn } from '$lib/utils';
	import { useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';

	const COLUMNS: ReadonlyArray<{
		label: string;
		sort?: SortField;
		alignRight?: boolean;
		srOnly?: boolean;
	}> = [
		{ label: 'When', sort: 'stopped_at' },
		{ label: 'User' },
		{ label: 'Media', sort: 'title' },
		{ label: 'Player' },
		{ label: 'Decision' },
		{ label: 'Duration', sort: 'watched_duration', alignRight: true },
		{ label: 'Done', sort: 'completion_percent', alignRight: true },
		{ label: 'Details', alignRight: true, srOnly: true }
	];

	const PAGE_SIZE_OPTIONS: ReadonlyArray<SelectOption<string>> = [
		{ value: '25', label: '25 / page' },
		{ value: '50', label: '50 / page' },
		{ value: '100', label: '100 / page' }
	];

	interface Props {
		filters: HistoryFilterState;
		searchContext: HistorySearchContext;
		users: UserSummaryDto[];
		availablePlayers: string[];
		availablePlatforms: string[];
		unrecognizedSearchTokens: UnrecognizedSearchToken[];
		items: HistoryItemDto[];
		totalCount: number;
		totalPages: number;
		hasLoaded: boolean;
		loading: boolean;
		refreshing: boolean;
		error: string | null;
		maxJumpDate: string;
		onJumpDateOpen: () => void;
		onJumpDateChange: (next: string) => void;
		onGoToPage: (target: number) => void;
		onPageSizeChange: (next: string) => void;
		onRetry: () => void;
		onJumpToAnalytics?: (event: MouseEvent) => void;
		onFilterDetailCause: (cause: TranscodeCauseCode) => void;
		sectionEl?: HTMLElement | undefined;
		paginationFooterEl?: HTMLDivElement | undefined;
	}

	let {
		filters,
		searchContext,
		users,
		availablePlayers,
		availablePlatforms,
		unrecognizedSearchTokens,
		items,
		totalCount,
		totalPages,
		hasLoaded,
		loading,
		refreshing,
		error,
		maxJumpDate,
		onJumpDateOpen,
		onJumpDateChange,
		onGoToPage,
		onPageSizeChange,
		onRetry,
		onJumpToAnalytics,
		onFilterDetailCause,
		sectionEl = $bindable(),
		paginationFooterEl = $bindable()
	}: Props = $props();

	const isCompactLog = useMediaQuery('(max-width: 1279px)');

	const visibleColumns = $derived(
		authStore.isAdmin ? COLUMNS : COLUMNS.filter((column) => column.label !== 'User')
	);

	const activeServerLabel = $derived(
		filters.selectedServerId
			? (serversStore.byId(filters.selectedServerId)?.name ?? filters.selectedServerId)
			: null
	);
	const showAdminHistoryImportCta = $derived(
		authStore.isAdmin &&
			serversStore.configuredServers.some((server) => isHistoryExportEligible(server))
	);
	const primaryUnrecognizedToken = $derived(unrecognizedSearchTokens[0] ?? null);
	const paginationItems = $derived(buildPaginationItems(filters.pageNum, totalPages));

	// Page-jump draft resets automatically whenever pageNum changes without an `$effect`.
	let pageJumpDraft = $state<{ page: number; value: string } | null>(null);
	const pageJumpValue = $derived(
		pageJumpDraft?.page === filters.pageNum ? pageJumpDraft.value : ''
	);

	function submitPageJump(event: SubmitEvent) {
		event.preventDefault();
		const parsed = Number.parseInt(pageJumpValue.trim(), 10);
		pageJumpDraft = null;
		if (!Number.isFinite(parsed) || totalPages <= 0) return;
		onGoToPage(parsed);
	}

	// Detail drawer / mobile bottom sheet
	let selectedId = $state<string | null>(null);
	let detailOpen = $state(false);

	const detailQuery = createMiruQuery<HistoryDetailResponse>(() => {
		const id = selectedId;
		return {
			key: detailOpen && id ? queryKeys.historyDetail(id) : null,
			enabled: detailOpen && id !== null,
			cache: false,
			keepPreviousData: false,
			fallbackError: 'Couldn’t load play details.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history/{id}', {
						params: { path: { id: id! } },
						signal
					})
					.then(unwrap)
		};
	});

	const detail = $derived(detailQuery.data);
	const detailLoading = $derived(detailQuery.loading);
	const detailError = $derived(detailQuery.error);

	const selectedIndex = $derived(
		selectedId ? items.findIndex((item) => item.id === selectedId) : -1
	);
	const prevPlay = $derived(selectedIndex > 0 ? items[selectedIndex - 1] : null);
	const nextPlay = $derived(
		selectedIndex >= 0 && selectedIndex < items.length - 1 ? items[selectedIndex + 1] : null
	);

	function openDetail(id: string) {
		selectedId = id;
		detailOpen = true;
	}

	/** The sheet closes first: its focus trap and dismiss handling do not work around a dialog on top of it. */
	async function openMediaFromDetail(
		ratingKey: string,
		meta?: {
			serverId?: string | null;
			mediaAvailable?: boolean | null;
			title?: string | null;
			serverName?: string | null;
		}
	) {
		detailOpen = false;
		await tick();
		const sid = meta?.serverId?.trim();
		void mediaDetailsModal.open(ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: meta?.mediaAvailable,
			title: meta?.title,
			serverName: meta?.serverName
		});
	}

	function handleDetailCauseFilter(cause: TranscodeCauseCode) {
		detailOpen = false;
		onFilterDetailCause(cause);
	}
</script>

<section
	id="playback-log"
	bind:this={sectionEl}
	aria-label="Playback log"
	class="mt-2 flex scroll-mt-20 flex-col gap-4 border-t border-border pt-6 sm:pt-7 md:scroll-mt-4"
>
	<div class="flex flex-wrap items-center justify-between gap-2">
		<div class="flex flex-wrap items-center gap-2">
			<h2 class="font-heading text-base font-semibold text-fg-primary">Playback Log</h2>
			{#if filters.selectedServerId && activeServerLabel}
				<span
					data-testid="playback-log-server-scope"
					class="inline-flex h-11 items-center rounded-md border border-accent/35 bg-accent-soft/70 text-xs sm:h-7"
				>
					<span class="shrink-0 select-none pl-2.5 pr-1.5 font-medium text-fg-secondary">Server</span>
					<span aria-hidden="true" class="h-4 w-px shrink-0 bg-accent/25 sm:h-3.5"></span>
					<span class="max-w-44 truncate px-2 font-heading font-semibold text-accent-hi">
						{activeServerLabel}
					</span>
					<span aria-hidden="true" class="h-4 w-px shrink-0 bg-accent/25 sm:h-3.5"></span>
					<button
						type="button"
						onclick={() => filters.clearServerScope()}
						aria-label={`Clear server filter (${activeServerLabel})`}
						title="Show all servers"
						class="inline-flex h-full w-11 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] text-accent-hi/80 transition-colors hover:bg-accent/20 hover:text-accent-hi focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:w-7"
					>
						<X class="h-3.5 w-3.5 sm:h-3 sm:w-3" aria-hidden="true" />
					</button>
				</span>
			{/if}
		</div>
		<div class="flex items-center gap-3">
			{#if hasLoaded}
				<span data-testid="playback-log-count" class="font-mono text-xs text-fg-muted tabular-nums">
					{formatCount(totalCount, 'play', 'plays')}
				</span>
			{/if}
			{#if onJumpToAnalytics}
				<a
					href="#activity-analytics"
					onclick={onJumpToAnalytics}
					data-testid="jump-to-analytics"
					class="inline-flex min-h-7 items-center gap-1 rounded-md border border-border bg-surface px-2 py-1 font-heading text-xs font-medium text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
				>
					<ArrowUp class="h-3 w-3" aria-hidden="true" />
					<span>Analytics</span>
				</a>
			{/if}
		</div>
	</div>

	<div class="flex flex-col">
		<PlaybackLogFilterBar
			searchInput={filters.searchInput}
			onSearchInput={(val) => filters.onSearchInput(val, searchContext)}
			onSearchCommit={() => filters.onSearchCommit(searchContext)}
			onClearSearch={() => filters.clearSearch()}
			rangePreset={filters.rangePreset}
			fromIso={filters.fromIso}
			toIso={filters.toIso}
			customWindowLabel={filters.customWindowLabel}
			onRangeChange={(preset) => filters.setRangePreset(preset)}
			onCustomRangeApply={(window) => filters.applyCustomRange(window)}
			onClearTimeWindow={() => filters.clearTimeWindow()}
			showUserFilter={authStore.isAdmin}
			{users}
			userIds={filters.userIds}
			onUsersChange={(next) => filters.setUsers(next)}
			mediaTypes={filters.mediaTypes}
			onMediaTypesChange={(next) => filters.setMediaTypes(next)}
			decisions={filters.decisions}
			onDecisionsChange={(next) => filters.setDecisions(next)}
			transcodeCauses={filters.transcodeCauses}
			onTranscodeCausesChange={(next) => filters.setTranscodeCauses(next)}
			{availablePlayers}
			playerFilters={filters.playerFilters}
			onPlayersChange={(next) => filters.setPlayers(next)}
			{availablePlatforms}
			platformFilters={filters.platformFilters}
			onPlatformsChange={(next) => filters.setPlatforms(next)}
			jumpDate={filters.jumpDate}
			{maxJumpDate}
			jumpingToDate={filters.jumpingToDate}
			{onJumpDateOpen}
			{onJumpDateChange}
			sortBy={filters.sortBy}
			sortDir={filters.sortDir}
			onSortChange={(field) => filters.sortByField(field)}
			canClearFilters={filters.canClearFilters}
			onClearFilters={() => filters.clearFilters()}
			{unrecognizedSearchTokens}
		/>

		{#if filters.drilldownUndo}
			<div
				in:modalBanner={{ duration: 180, slideY: 4 }}
				out:modalBanner={{ duration: 150, slideY: 4 }}
				role="status"
				data-testid="history-drilldown-banner"
				class="mt-3 flex flex-wrap items-center justify-between gap-2 rounded-lg border border-accent/35 bg-accent-soft/55 px-3 py-2 text-xs text-fg-primary"
			>
				<span>
					Filtered by
					<strong class="font-heading font-semibold text-accent-hi">
						{filters.drilldownUndo.label}
					</strong>
					<span class="text-fg-secondary"> (replaced previous filters)</span>
				</span>
				<div class="flex items-center gap-1.5">
					<Button
						variant="outline"
						size="sm"
						onclick={() => filters.undoDrilldown()}
						class="min-h-8"
					>
						<RotateCcw class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Undo</span>
					</Button>
					<button
						type="button"
						onclick={() => filters.dismissDrilldownUndo()}
						aria-label="Dismiss drill-down notice"
						class="inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				</div>
			</div>
		{/if}

		{#if filters.jumpStatus}
			<p
				in:modalBanner={{ duration: 160, slideY: 4 }}
				out:modalBanner={{ duration: 140, slideY: 4 }}
				role="status"
				data-testid="history-jump-status"
				class="mt-2.5 text-xs text-fg-muted"
			>
				{filters.jumpStatus}
			</p>
		{/if}
	</div>

	{#if error}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{error}</span>
			<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
		</div>
	{/if}

	{#if !isCompactLog.current}
		<!-- DESKTOP TABLE (>= xl) -->
		<div
			class={cn(
				'overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none',
				refreshing && items.length > 0 && 'opacity-65'
			)}
		>
			<div class="relative overflow-x-auto">
				<table class="w-full border-collapse text-left">
					<thead>
						<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
							{#each visibleColumns as column (column.label)}
								{#if column.sort}
									{@const sort = column.sort}
									{@const active = filters.sortBy === sort}
									<th
										aria-sort={active
											? filters.sortDir === 'desc'
												? 'descending'
												: 'ascending'
											: 'none'}
										class={cn('p-0', column.alignRight && 'text-right')}
									>
										<button
											type="button"
											onclick={() => filters.sortByField(sort)}
											class={cn(
												'group inline-flex w-full cursor-pointer items-center gap-1 px-3 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
												column.label === 'When' && 'pl-4',
												column.alignRight && 'justify-end',
												active && 'text-fg-primary'
											)}
										>
											{column.label}
											{#if !active}
												<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
											{:else if filters.sortDir === 'desc'}
												<ArrowDown class="h-3 w-3 text-fg-primary" />
											{:else}
												<ArrowUp class="h-3 w-3 text-fg-primary" />
											{/if}
										</button>
									</th>
								{:else if column.srOnly}
									<th class={cn('relative px-3 py-2.5 last:pr-4', column.alignRight && 'text-right')}>
										<span class="sr-only">{column.label}</span>
									</th>
								{:else}
									<th class="px-3 py-2.5">{column.label}</th>
								{/if}
							{/each}
						</tr>
					</thead>
					<tbody
						aria-busy={loading && items.length === 0 ? 'true' : undefined}
						class="divide-y divide-border text-xs"
					>
						{#if loading && items.length === 0}
							{#each [0, 1, 2, 3, 4] as idx (idx)}
								<tr>
									<td class="whitespace-nowrap py-3.5 pl-4 pr-3">
										{#if idx === 0}
											<span role="status" class="sr-only">Loading playback history…</span>
										{/if}
										<Skeleton class="h-3.5 w-24" />
									</td>
									{#if authStore.isAdmin}
										<td class="whitespace-nowrap px-3 py-3.5">
											<Skeleton class="h-3.5 w-20" />
										</td>
									{/if}
									<td class="px-3 py-3.5">
										<div class="flex flex-col gap-1.5">
											<Skeleton class={cn('h-3.5', idx % 2 === 0 ? 'w-44' : 'w-36')} />
											<Skeleton tone="muted" class={cn('h-3', idx % 2 === 0 ? 'w-28' : 'w-32')} />
										</div>
									</td>
									<td class="whitespace-nowrap px-3 py-3.5">
										<Skeleton tone="muted" class="h-3.5 w-24" />
									</td>
									<td class="whitespace-nowrap px-3 py-3.5">
										<Skeleton rounded="full" class="h-5 w-24" />
									</td>
									<td class="whitespace-nowrap px-3 py-3.5 text-right">
										<Skeleton inline tone="muted" class="h-3.5 w-12" />
									</td>
									<td class="whitespace-nowrap px-3 py-3.5 text-right">
										<Skeleton inline tone="muted" class="h-3.5 w-9" />
									</td>
									<td class="whitespace-nowrap py-3.5 pl-3 pr-4 text-right">
										<Skeleton inline tone="muted" class="h-3.5 w-11" />
									</td>
								</tr>
							{/each}
						{:else if !error && items.length === 0}
							<tr>
								<td colspan={visibleColumns.length}>
									{#if primaryUnrecognizedToken}
										<EmptyState
											compact
											title="Unrecognized search filter"
											description={`${primaryUnrecognizedToken.token} didn’t match any known value. ${primaryUnrecognizedToken.hint}.`}
											action={{ label: 'Clear search', onclick: () => filters.clearSearch() }}
											class="py-12"
										/>
									{:else if filters.hasActiveFilters}
										<EmptyState
											compact
											title="No plays match these filters"
											description="Try widening the time range or removing a filter above."
											action={{ label: 'Clear filters', onclick: () => filters.clearFilters() }}
											class="py-12"
										/>
									{:else if filters.selectedServerId && activeServerLabel}
										<EmptyState
											compact
											title={`No playback history for ${activeServerLabel}`}
											description="Completed playback sessions on this server appear here automatically."
											action={{
												label: 'Show all servers',
												onclick: () => filters.clearServerScope()
											}}
											class="py-12"
										/>
									{:else}
										<EmptyState
											compact
											title="No playback history yet"
											description={showAdminHistoryImportCta
												? 'Completed playback sessions appear here automatically, or you can import past plays from your media server.'
												: 'Completed playback sessions appear here automatically.'}
											action={showAdminHistoryImportCta
												? {
														label: 'Import Past History',
														href: '/admin?section=import&source=server',
														variant: 'outline'
													}
												: undefined}
											class="py-12"
										/>
									{/if}
								</td>
							</tr>
						{:else}
							{#each items as item (item.id)}
								{@const titles = formatMediaTitle(item)}
								{@const dec = getDecisionMeta(item.streamDecision, item.hwTranscode, {
									videoDecision: item.videoDecision,
									audioDecision: item.audioDecision,
									mediaType: item.mediaType
								})}
								{@const userLabel = mediaUserLabel(
									item.displayName || item.username || item.userId,
									item.userDeactivated
								)}
								{@const playerLabel =
									item.playerName || item.playerProduct || item.playerPlatform || '—'}
								{@const canOpenMedia = serversStore.supportsMediaDetails(
									item.serverId,
									item.serverType
								)}
								{@const selected = selectedId === item.id && detailOpen}
								{@const isJumpMatch =
									filters.highlightedJumpDate !== null &&
									formatIsoDateInTimeZone(item.stoppedAtMs, preferencesStore.prefs.timeZone) ===
										filters.highlightedJumpDate}
								<tr
									data-jump-match={isJumpMatch ? 'true' : undefined}
									onclick={() => openDetail(item.id)}
									class={cn(
										'cursor-pointer transition-colors',
										selected
											? 'bg-primary-soft/80'
											: isJumpMatch
												? 'bg-accent-soft/55 ring-1 ring-inset ring-accent/40 hover:bg-accent-soft/75'
												: 'hover:bg-elevated/70'
									)}
								>
									<td class="whitespace-nowrap py-3 pl-4 pr-3 font-mono text-xs text-fg-secondary tabular-nums">
										<Timestamp at={item.stoppedAtMs} />
									</td>
									{#if authStore.isAdmin}
										<td
											title={userLabel}
											class="max-w-[9rem] truncate whitespace-nowrap px-3 py-3 font-heading text-xs font-semibold text-fg-primary"
										>
											{userLabel}
										</td>
									{/if}
									<td class="max-w-[20rem] px-3 py-3">
										{#if canOpenMedia}
											<button
												type="button"
												title="View media details"
												onclick={(e) => {
													e.stopPropagation();
													const sid = item.serverId?.trim();
													void mediaDetailsModal.open(item.ratingKey, {
														...(sid ? { serverId: sid } : {}),
														mediaAvailable: item.mediaAvailable,
														title: titles.primary,
														serverName: item.serverName,
														anchorEl: e.currentTarget
													});
												}}
												class="inline-flex min-h-6 max-w-full cursor-pointer items-center rounded-sm text-left text-fg-primary underline decoration-border-strong/80 underline-offset-2 transition-colors hover:text-accent-hi hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
											>
												<span class="block truncate font-heading text-xs font-semibold">
													{titles.primary}
												</span>
											</button>
										{:else}
											<div class="inline-flex min-h-6 max-w-full items-center text-left text-fg-primary">
												<span class="block truncate font-heading text-xs font-semibold">
													{titles.primary}
												</span>
											</div>
										{/if}
										{#if titles.secondary}
											<p class="truncate text-xs text-fg-muted" title={titles.secondary}>
												{titles.secondary}
											</p>
										{/if}
									</td>
									<td class="max-w-[9.5rem] px-3 py-3 text-fg-secondary">
										<div class="flex min-w-0 flex-col items-start gap-0.5">
											<span class="block max-w-full truncate" title={playerLabel}>
												{playerLabel}
											</span>
											{#if serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
												<ServerBadge
													serverId={item.serverId}
													serverType={item.serverType}
													serverName={item.serverName}
													omitRedundantType
													class="max-w-full"
												/>
											{/if}
										</div>
									</td>
									<td class="whitespace-nowrap px-3 py-3">
										<div class="flex flex-col items-start gap-0.5">
											<StatusBadge tone={dec.tone}>{dec.shortLabel}</StatusBadge>
											{#if filters.transcodeCauses.length > 0 && item.primaryTranscodeCause && !filters.transcodeCauses.includes(item.primaryTranscodeCause)}
												<span class="text-xs text-fg-muted">
													Primary: {formatTranscodeCauseLabel(item.primaryTranscodeCause)}
												</span>
											{/if}
										</div>
									</td>
									<td class="whitespace-nowrap px-3 py-3 text-right font-mono text-xs text-fg-primary tabular-nums">
										{formatDurationSec(item.watchedDurationSec)}
									</td>
									<td
										class={cn(
											'whitespace-nowrap px-3 py-3 text-right font-mono text-xs font-semibold tabular-nums',
											hasHistoricalCompletion(item.mediaType) && item.isWatched
												? 'text-accent-hi'
												: 'text-fg-muted'
										)}
									>
										{hasHistoricalCompletion(item.mediaType)
											? `${Math.round(item.completionPercent)}%`
											: 'Live'}
									</td>
									<td class="whitespace-nowrap py-3 pl-3 pr-4 text-right">
										<button
											type="button"
											onclick={(e) => {
												e.stopPropagation();
												openDetail(item.id);
											}}
											aria-label={`Play details for ${titles.primary}`}
											title={`View play details for ${titles.primary}`}
											class="inline-flex min-h-6 cursor-pointer items-center rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
										>
											Details
										</button>
									</td>
								</tr>
							{/each}
						{/if}
					</tbody>
				</table>
			</div>
		</div>
	{:else}
		<!-- COMPACT CARDS (< xl: phone, tablet & narrow desktop) -->
		<div
			class={cn(
				'flex flex-col gap-2.5 transition-opacity duration-150',
				refreshing && items.length > 0 && 'opacity-65'
			)}
		>
			{#if loading && items.length === 0}
				<div role="status" aria-busy="true" class="flex flex-col gap-2.5">
					<span class="sr-only">Loading playback history…</span>
					{#each [0, 1, 2] as idx (idx)}
						<div class="flex flex-col gap-2.5 rounded-xl border border-border bg-surface p-3">
							<div class="flex items-start justify-between gap-2">
								<div class="flex flex-1 flex-col gap-1.5">
									<Skeleton class="h-4 w-40" />
									<Skeleton tone="muted" class="h-3 w-56 max-w-full" />
								</div>
								<Skeleton tone="muted" class="h-3.5 w-10 shrink-0" />
							</div>
							<div class="flex items-center justify-between gap-2">
								<Skeleton rounded="full" class="h-5 w-24" />
								<Skeleton tone="muted" class="h-3 w-28" />
							</div>
						</div>
					{/each}
				</div>
			{:else if !error && items.length === 0}
				{#if primaryUnrecognizedToken}
					<EmptyState
						title="Unrecognized search filter"
						description={`${primaryUnrecognizedToken.token} didn’t match any known value. ${primaryUnrecognizedToken.hint}.`}
						action={{ label: 'Clear search', onclick: () => filters.clearSearch() }}
					/>
				{:else if filters.hasActiveFilters}
					<EmptyState
						title="No plays match these filters"
						description="Try widening the time range or removing a filter above."
						action={{ label: 'Clear filters', onclick: () => filters.clearFilters() }}
					/>
				{:else if filters.selectedServerId && activeServerLabel}
					<EmptyState
						title={`No playback history for ${activeServerLabel}`}
						description="Completed playback sessions on this server appear here automatically."
						action={{
							label: 'Show all servers',
							onclick: () => filters.clearServerScope()
						}}
					/>
				{:else}
					<EmptyState
						title="No playback history yet"
						description={showAdminHistoryImportCta
							? 'Completed playback sessions appear here automatically, or you can import past plays from your media server.'
							: 'Completed playback sessions appear here automatically.'}
						action={showAdminHistoryImportCta
							? {
									label: 'Import Past History',
									href: '/admin?section=import&source=server',
									variant: 'outline'
								}
							: undefined}
					/>
				{/if}
			{:else}
				{#each items as item (item.id)}
					{@const isJumpMatch =
						filters.highlightedJumpDate !== null &&
						formatIsoDateInTimeZone(item.stoppedAtMs, preferencesStore.prefs.timeZone) ===
							filters.highlightedJumpDate}
					<PlayRow
						play={item}
						showUser={authStore.isAdmin}
						showServer={serversStore.hasMultipleServers ||
							serversStore.isDisconnected(item.serverId)}
						selected={selectedId === item.id && detailOpen}
						highlighted={isJumpMatch}
						causeHint={filters.transcodeCauses.length > 0 &&
						item.primaryTranscodeCause &&
						!filters.transcodeCauses.includes(item.primaryTranscodeCause)
							? `Primary: ${formatTranscodeCauseLabel(item.primaryTranscodeCause)}`
							: null}
						onopen={() => openDetail(item.id)}
					/>
				{/each}
			{/if}
		</div>
	{/if}

	<!-- Pagination Footer -->
	{#if totalPages > 0}
		<div
			bind:this={paginationFooterEl}
			data-testid="history-pagination-footer"
			class="flex flex-wrap items-center justify-between gap-3 pt-1"
		>
			<div class="flex flex-wrap items-center gap-2.5">
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					Page {filters.pageNum} of {totalPages} · {totalCount.toLocaleString()} total
				</span>
				<Select
					options={PAGE_SIZE_OPTIONS}
					value={String(filters.pageSize)}
					onchange={(next) => {
						pageJumpDraft = null;
						onPageSizeChange(next);
					}}
					ariaLabel="Plays per page"
					size="sm"
					surface="surface"
					fullWidth={false}
					mono
					class="h-11 sm:h-8"
				/>
			</div>
			<nav aria-label="History pagination" class="flex flex-wrap items-center gap-2">
				<div class="flex items-center gap-1.5">
					<Button
						variant="outline"
						size="sm"
						class="h-11 sm:h-8"
						disabled={filters.pageNum <= 1 || loading}
						onclick={() => {
							pageJumpDraft = null;
							onGoToPage(filters.pageNum - 1);
						}}
					>
						<ChevronLeft class="h-3.5 w-3.5" />
						Prev
					</Button>

					{#if totalPages > 1}
						<div class="hidden items-center gap-1 sm:flex">
							{#each paginationItems as item, idx (`${item}-${idx}`)}
								{#if item === 'ellipsis'}
									<span aria-hidden="true" class="px-1.5 font-mono text-xs text-fg-muted">…</span>
								{:else}
									{@const active = item === filters.pageNum}
									<Button
										variant="outline"
										size="sm"
										disabled={loading}
										aria-label={`Page ${item}`}
										aria-current={active ? 'page' : undefined}
										onclick={() => {
											pageJumpDraft = null;
											onGoToPage(item);
										}}
										class={cn(
											'min-w-8 px-2 font-mono tabular-nums',
											active &&
												'border-accent/60 bg-accent-soft text-accent-hi hover:bg-accent-soft'
										)}
									>
										{item}
									</Button>
								{/if}
							{/each}
						</div>
					{/if}

					<Button
						variant="outline"
						size="sm"
						class="h-11 sm:h-8"
						disabled={filters.pageNum >= totalPages || loading}
						onclick={() => {
							pageJumpDraft = null;
							onGoToPage(filters.pageNum + 1);
						}}
					>
						Next
						<ChevronRight class="h-3.5 w-3.5" />
					</Button>
				</div>

				{#if totalPages > 7}
					<form onsubmit={submitPageJump} novalidate class="flex items-center gap-1.5">
						<label for="history-page-jump" class="sr-only">Go to page</label>
						<input
							id="history-page-jump"
							type="number"
							inputmode="numeric"
							min={1}
							max={totalPages}
							placeholder="Page #"
							value={pageJumpValue}
							oninput={(e) => {
								pageJumpDraft = { page: filters.pageNum, value: e.currentTarget.value };
							}}
							aria-label="Go to page"
							class="h-11 w-20 rounded-lg border border-input-border bg-surface px-2 text-center font-mono text-xs text-fg-primary placeholder:text-fg-muted tabular-nums [appearance:textfield] focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:h-8 [&::-webkit-inner-spin-button]:appearance-none [&::-webkit-outer-spin-button]:appearance-none"
						/>
						<Button type="submit" variant="outline" size="sm" class="h-11 sm:h-8" disabled={loading}>
							Go
						</Button>
					</form>
				{/if}
			</nav>
		</div>
	{/if}
</section>

<!-- Responsive Slide-Over Drawer (Desktop) / Bottom Sheet (Mobile) -->
<Sheet
	bind:open={detailOpen}
	onOpenChange={(v) => (detailOpen = v)}
	title="Play Details"
	description="Stream quality, player, and session timing"
>
	{#snippet headerActions()}
		{#if selectedIndex >= 0 && items.length > 1}
			<div class="flex items-center gap-1" data-testid="play-detail-stepper">
				<span class="mr-0.5 font-mono text-xs text-fg-muted tabular-nums">
					{selectedIndex + 1}/{items.length}
				</span>
				<button
					type="button"
					disabled={!prevPlay}
					onclick={() => {
						if (prevPlay) selectedId = prevPlay.id;
					}}
					aria-label="Previous play"
					title="Previous play"
					class="inline-flex h-9 w-9 cursor-pointer items-center justify-center rounded-lg border border-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronLeft class="h-4 w-4" aria-hidden="true" />
				</button>
				<button
					type="button"
					disabled={!nextPlay}
					onclick={() => {
						if (nextPlay) selectedId = nextPlay.id;
					}}
					aria-label="Next play"
					title="Next play"
					class="inline-flex h-9 w-9 cursor-pointer items-center justify-center rounded-lg border border-border text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronRight class="h-4 w-4" aria-hidden="true" />
				</button>
			</div>
		{/if}
	{/snippet}

	{#if detailLoading}
		<div role="status" aria-busy="true" data-testid="play-detail-skeleton" class="flex flex-col gap-4 py-1">
			<span class="sr-only">Loading play details…</span>
			<div class="flex items-start gap-3.5">
				<Skeleton rounded="lg" class="h-24 w-16 shrink-0" />
				<div class="flex min-w-0 flex-1 flex-col gap-2 pt-0.5">
					<Skeleton class="h-5 w-3/4 max-w-52" />
					<Skeleton tone="muted" class="h-3.5 w-1/2 max-w-36" />
					<div class="flex flex-wrap gap-1.5 pt-0.5">
						<Skeleton rounded="md" class="h-5 w-20" />
						<Skeleton tone="muted" rounded="md" class="h-5 w-16" />
					</div>
				</div>
			</div>
			<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
				<div class="flex items-center justify-between">
					<Skeleton class="h-3.5 w-20" />
					<Skeleton class="h-3.5 w-28" />
				</div>
				<Skeleton rounded="full" class="h-1.5 w-full" />
			</div>
			{#each [0, 1, 2] as idx (idx)}
				<div data-testid="play-detail-skeleton-block" class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
					<Skeleton class="h-3.5 w-32" />
					<div class="flex items-center justify-between gap-2">
						<Skeleton tone="muted" class="h-3 w-20" />
						<Skeleton class="h-3.5 w-28" />
					</div>
					<div class="flex items-center justify-between gap-2">
						<Skeleton tone="muted" class="h-3 w-24" />
						<Skeleton class="h-3.5 w-36" />
					</div>
				</div>
			{/each}
		</div>
	{:else if detailError}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft p-3 text-xs text-danger"
		>
			<span>{detailError}</span>
			<Button variant="outline" size="sm" onclick={() => void detailQuery.refetch()}>Retry</Button>
		</div>
	{:else if detail}
		<PlayDetailContent
			{detail}
			onopenMedia={(ratingKey, meta) => void openMediaFromDetail(ratingKey, meta)}
			onFilterCause={handleDetailCauseFilter}
		/>
	{/if}
</Sheet>
