<script lang="ts">
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import Layers from '@lucide/svelte/icons/layers';
	import type {
		LibrarySectionResponse,
		LibraryStorageRoiResponse,
		StorageRoiRange
	} from '$api/types';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import StorageRoiQualityTiers from '$components/miru/StorageRoiQualityTiers.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import {
		formatBytes,
		formatCount,
		formatStatPercent,
		statBarWidth
	} from '$lib/format/numbers';
	import { sectionIcon } from '$lib/mediaTypes';
	import {
		buildStorageActivitySlices,
		formatRoiActivePercent,
		formatRoiWatchTime,
		formatStorageActivitySubtitle,
		formatStorageRoiWindowLabel,
		formatWatchHoursPerTiB,
		INITIAL_STORAGE_ROI_SORT_DIR,
		sortStorageRoiRows,
		STORAGE_ROI_RANGE_OPTIONS,
		type StorageRoiRowItem,
		type StorageRoiSortDirection,
		type StorageRoiSortField
	} from '$lib/storageRoi';
	import { cn } from '$lib/utils';
	import { serversStore } from '$stores/servers.svelte';

	const ROI_COLUMNS: ReadonlyArray<{
		field: StorageRoiSortField;
		label: string;
		alignRight?: boolean;
		hideOnMobile?: boolean;
	}> = [
		{ field: 'title', label: 'Library' },
		{ field: 'size', label: 'Disk', alignRight: true },
		{ field: 'watch', label: 'Watch Time', alignRight: true, hideOnMobile: true },
		{ field: 'roi', label: 'ROI', alignRight: true },
		{ field: 'active', label: 'Active', alignRight: true, hideOnMobile: true },
		{ field: 'neverPlayed', label: 'Never Played', alignRight: true, hideOnMobile: true }
	];

	type Props = {
		storageRoi: LibraryStorageRoiResponse | null;
		loading: boolean;
		refreshing?: boolean;
		error: string | null;
		roiRange: StorageRoiRange;
		onRangeChange: (next: StorageRoiRange) => void;
		bundleHref: (bundleId: string, tab?: 'hygiene') => string;
		libraryHref: (
			lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>,
			tab?: 'hygiene'
		) => string;
	};

	let {
		storageRoi,
		loading,
		refreshing = false,
		error,
		roiRange,
		onRangeChange,
		bundleHref,
		libraryHref
	}: Props = $props();

	let roiSortField = $state<StorageRoiSortField>('size');
	let roiSortDir = $state<StorageRoiSortDirection>('desc');

	const sortedRoiRows = $derived.by<StorageRoiRowItem[]>(() =>
		storageRoi
			? sortStorageRoiRows(storageRoi.sections, storageRoi.bundles ?? [], roiSortField, roiSortDir)
			: []
	);

	const overviewActivitySlices = $derived(
		storageRoi ? buildStorageActivitySlices(storageRoi) : []
	);

	function toggleRoiColumnSort(field: StorageRoiSortField) {
		if (roiSortField === field) {
			roiSortDir = roiSortDir === 'desc' ? 'asc' : 'desc';
		} else {
			roiSortField = field;
			roiSortDir = INITIAL_STORAGE_ROI_SORT_DIR[field];
		}
	}
</script>

<section
	use:smoothResize
	aria-label="Storage ROI"
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
		<div class="min-w-0">
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Storage ROI
			</h2>
			<p class="text-xs text-fg-muted text-pretty">
				Disk footprint vs. watch hours across libraries · {formatStorageRoiWindowLabel(roiRange)}
			</p>
		</div>
		<SegmentedControl
			options={STORAGE_ROI_RANGE_OPTIONS}
			value={roiRange}
			onchange={onRangeChange}
			label="Storage ROI watch window"
			mono
		/>
	</div>

	{#if error}
		<div class="p-4">
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
				{error}
			</div>
		</div>
	{:else if loading && !storageRoi}
		<div role="status" aria-busy="true" class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
			<span class="sr-only">Loading storage ROI…</span>
			{#each [0, 1, 2] as idx (idx)}
				<div class="flex flex-col gap-2 px-4 py-3.5">
					<Skeleton class="h-3.5 w-24" />
					<Skeleton class="h-7 w-28" />
					<Skeleton class="h-3.5 w-36" />
				</div>
			{/each}
		</div>
	{:else if storageRoi}
		<div class={cn('flex flex-col transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
			<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Watch Efficiency
					</span>
					<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
						{formatWatchHoursPerTiB(storageRoi.watchHoursPerTiB)}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{storageRoi.totalSizeBytes > 0
							? `${formatBytes(storageRoi.totalSizeBytes)} across ${formatCount(storageRoi.itemCount, 'item', 'items')}`
							: 'Run a deep sync to populate file sizes'}
					</p>
				</div>
				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Active Storage
					</span>
					<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
						{formatRoiActivePercent(storageRoi.activePercent)}
					</p>
					{#if overviewActivitySlices.length > 0}
						<div
							aria-hidden="true"
							class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle"
						>
							{#each overviewActivitySlices as slice (slice.key)}
								<div
									class={cn(
										'h-full rounded-full transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										slice.colorClass,
										slice.percent > 0 && 'min-w-0.5'
									)}
									style:width={statBarWidth(slice.percent)}
									title={`${slice.label}: ${formatBytes(slice.bytes)} (${formatStatPercent(slice.percent, 1)})`}
								></div>
							{/each}
						</div>
					{/if}
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{formatStorageActivitySubtitle(storageRoi)}
					</p>
				</div>
				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Watch Time
					</span>
					<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
						{formatRoiWatchTime(storageRoi.watchDurationSec)}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{storageRoi.playCount > 0
							? `${formatCount(storageRoi.playCount, 'play', 'plays')} in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`
							: `No plays recorded in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`}
					</p>
				</div>
			</div>

			{#if sortedRoiRows.length > 0}
				<div class="overflow-x-auto border-t border-border">
					<table class="w-full border-collapse text-left">
						<thead>
							<tr class="border-b border-border bg-elevated/70 font-heading text-xs font-semibold text-fg-muted">
								{#each ROI_COLUMNS as column (column.field)}
									{@const active = roiSortField === column.field}
									<th
										aria-sort={active ? (roiSortDir === 'desc' ? 'descending' : 'ascending') : 'none'}
										class={cn(
											'p-0',
											column.alignRight && 'text-right',
											column.hideOnMobile && 'hidden md:table-cell'
										)}
									>
										<button
											type="button"
											onclick={() => toggleRoiColumnSort(column.field)}
											class={cn(
												'group inline-flex w-full cursor-pointer items-center gap-1 px-3 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:px-4',
												column.alignRight && 'justify-end',
												active && 'text-fg-primary'
											)}
										>
											{column.label}
											{#if !active}
												<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
											{:else if roiSortDir === 'desc'}
												<ArrowDown class="h-3 w-3 text-fg-primary" />
											{:else}
												<ArrowUp class="h-3 w-3 text-fg-primary" />
											{/if}
										</button>
									</th>
								{/each}
							</tr>
						</thead>
						<tbody class="divide-y divide-border text-xs">
							{#each sortedRoiRows as row (row.key)}
								{@const Icon = sectionIcon(row.sectionType)}
								{@const rowHref =
									row.kind === 'bundle'
										? bundleHref(row.bundleId, 'hygiene')
										: libraryHref(row, 'hygiene')}
								{@const showSectionBadge =
									row.kind === 'section' &&
									(serversStore.hasMultipleServers || serversStore.isDisconnected(row.serverId))}
								<tr class="transition-colors hover:bg-elevated/60">
									<td class="px-3 py-2.5 align-top sm:px-4">
										<div class="flex min-w-0 flex-col gap-1">
											<div class="flex flex-wrap items-center gap-2">
												<a
													href={rowHref}
													class="inline-flex min-h-6 items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary hover:text-accent-hi hover:underline"
												>
													{#if row.kind === 'bundle'}
														<Layers class="h-3.5 w-3.5 shrink-0 text-accent" aria-hidden="true" />
													{:else}
														<Icon class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
													{/if}
													<span class="truncate">{row.title}</span>
												</a>
												{#if row.kind === 'bundle'}
													<div class="hidden flex-nowrap items-center gap-1 sm:flex">
														{#each row.members as member (`${member.serverId}:${member.sectionKey}`)}
															<ServerBadge
																serverId={member.serverId}
																serverType={member.serverType}
																serverName={member.serverName}
																compact
															/>
														{/each}
													</div>
													<span class="font-mono text-xs text-fg-muted tabular-nums sm:hidden">
														{formatCount(row.members.length, 'server', 'servers')}
													</span>
												{:else if showSectionBadge}
													<ServerBadge
														serverId={row.serverId}
														serverType={row.serverType}
														serverName={row.serverName}
													/>
												{/if}
											</div>
											<div class="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 font-mono text-xs text-fg-muted tabular-nums md:hidden">
												<span class="whitespace-nowrap">
													{row.watchDurationSec > 0
														? `${formatRoiWatchTime(row.watchDurationSec)} watched`
														: 'No watch time'}
												</span>
												<span class="whitespace-nowrap">
													{formatRoiActivePercent(row.activePercent)} active
												</span>
												<span class="whitespace-nowrap">
													{formatRoiActivePercent(row.neverPlayedPercent)} never played
												</span>
											</div>
										</div>
									</td>
									<td class="whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4">
										{row.totalSizeBytes > 0 ? formatBytes(row.totalSizeBytes) : '—'}
									</td>
									<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
										{formatRoiWatchTime(row.watchDurationSec)}
									</td>
									<td class="whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs font-semibold text-fg-primary tabular-nums sm:px-4">
										{formatWatchHoursPerTiB(row.watchHoursPerTiB)}
									</td>
									<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
										{formatRoiActivePercent(row.activePercent)}
									</td>
									<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
										{formatRoiActivePercent(row.neverPlayedPercent)}
									</td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			{:else}
				<div class="border-t border-border px-4">
					<EmptyState
						compact
						title="No storage ROI data yet"
						description="Run a deep library sync so Miru can compare file sizes against watch history."
						class="py-6"
					/>
				</div>
			{/if}

			{#if storageRoi.qualityTiers.length > 0}
				<div class="border-t border-border px-4 py-3.5">
					<StorageRoiQualityTiers tiers={storageRoi.qualityTiers} />
				</div>
			{/if}
		</div>
	{/if}
</section>
