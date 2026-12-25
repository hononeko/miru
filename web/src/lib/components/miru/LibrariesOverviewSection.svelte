<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Layers from '@lucide/svelte/icons/layers';
	import Server from '@lucide/svelte/icons/server';
	import type {
		BundleHygieneSummaryResponse,
		LibraryBundleSummaryResponse,
		LibraryHygieneSummaryResponse,
		LibrarySectionResponse,
		SectionHygieneSummaryResponse
	} from '$api/types';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import LibrariesHygieneCard from '$components/miru/LibrariesHygieneCard.svelte';
	import SegmentedBar, { type ShareSegment } from '$components/miru/SegmentedBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatCatalogDuration } from '$lib/format/datetime';
	import {
		formatBytes,
		formatCount,
		formatStatPercent,
		pluralize,
		statBarScale
	} from '$lib/format/numbers';
	import { sectionIcon, sectionUnit } from '$lib/mediaTypes';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';

	export type LibrarySortMode = 'size' | 'items' | 'name';

	type LibraryGridCardItem =
		| { kind: 'bundle'; key: string; bundle: LibraryBundleSummaryResponse }
		| { kind: 'section'; key: string; section: LibrarySectionResponse };

	const SORT_OPTIONS: ReadonlyArray<SegmentOption<LibrarySortMode>> = [
		{ value: 'size', label: 'Largest' },
		{ value: 'items', label: 'Most items' },
		{ value: 'name', label: 'A–Z' }
	];

	const STORAGE_PALETTE = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4', 'bg-fg-muted'] as const;

	type Props = {
		visibleBundles: ReadonlyArray<LibraryBundleSummaryResponse>;
		visibleLibraries: ReadonlyArray<LibrarySectionResponse>;
		hasActiveBundles: boolean;
		isUnifiedBundled: boolean;
		viewMode: 'unified' | 'by-server';
		totalBytes: number;
		totalDurationSec: number;
		distinctServerCount: number;
		canGroupByServer: boolean;
		effectiveGroupByServer: boolean;
		groupByServer: boolean;
		animateGrouping: boolean;
		sortBy: LibrarySortMode;
		hygiene: LibraryHygieneSummaryResponse | null;
		loadingHygiene: boolean;
		onToggleGroupByServer: () => void;
		onSortChange: (next: LibrarySortMode) => void;
		bundleHref: (bundleId: string, tab?: 'hygiene') => string;
		libraryHref: (
			lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>,
			tab?: 'hygiene'
		) => string;
	};

	let {
		visibleBundles,
		visibleLibraries,
		hasActiveBundles,
		isUnifiedBundled,
		viewMode,
		totalBytes,
		totalDurationSec,
		distinctServerCount,
		canGroupByServer,
		effectiveGroupByServer,
		groupByServer,
		animateGrouping,
		sortBy,
		hygiene,
		loadingHygiene,
		onToggleGroupByServer,
		onSortChange,
		bundleHref,
		libraryHref
	}: Props = $props();

	function libraryKey(lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>): string {
		return `${lib.serverId}:${lib.sectionKey}`;
	}

	function splitFormattedUnit(formatted: string): { value: string; unit: string } {
		const idx = formatted.indexOf(' ');
		if (idx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
	}

	function compareCatalogItems(
		a: { title: string; totalSizeBytes: number; itemCount: number; leafCount: number; tieKey: string },
		b: { title: string; totalSizeBytes: number; itemCount: number; leafCount: number; tieKey: string },
		mode: LibrarySortMode
	): number {
		if (mode === 'size') {
			if (b.totalSizeBytes !== a.totalSizeBytes) return b.totalSizeBytes - a.totalSizeBytes;
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
		} else if (mode === 'items') {
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
			if (b.leafCount !== a.leafCount) return b.leafCount - a.leafCount;
		}
		const titleCmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
		if (titleCmp !== 0) return titleCmp;
		return a.tieKey.localeCompare(b.tieKey, undefined, { sensitivity: 'base' });
	}

	const visibleCatalogUnitCount = $derived(visibleBundles.length + visibleLibraries.length);
	const unsyncedBundleMembersTotal = $derived(
		visibleBundles.reduce((sum, b) => sum + (b.unsyncedMemberCount ?? 0), 0)
	);
	const unmatchedBundleItemsTotal = $derived(
		visibleBundles.reduce((sum, b) => sum + (b.unmatchedItemCount ?? 0), 0)
	);
	const storageParts = $derived(splitFormattedUnit(formatBytes(totalBytes)));

	const catalogSummary = $derived.by(() => {
		let movies = 0;
		let shows = 0;
		let episodes = 0;
		let artists = 0;
		let albums = 0;
		let tracks = 0;
		let photos = 0;
		let other = 0;
		const itemsForCatalog: Array<{
			sectionType: string;
			itemCount: number;
			childCount: number;
			leafCount: number;
		}> = [...visibleBundles, ...visibleLibraries];
		for (const lib of itemsForCatalog) {
			switch (lib.sectionType.toLowerCase()) {
				case 'movie':
					movies += lib.itemCount;
					break;
				case 'show':
					shows += lib.itemCount;
					episodes += lib.leafCount;
					break;
				case 'artist':
					artists += lib.itemCount;
					albums += lib.childCount;
					tracks += lib.leafCount;
					break;
				case 'photo':
					photos += lib.itemCount;
					break;
				default:
					other += lib.itemCount;
					break;
			}
		}
		const primary: Array<{ count: number; unit: string }> = [];
		if (movies > 0) primary.push({ count: movies, unit: pluralize(movies, 'movie', 'movies') });
		if (shows > 0) primary.push({ count: shows, unit: pluralize(shows, 'show', 'shows') });
		if (artists > 0) primary.push({ count: artists, unit: pluralize(artists, 'artist', 'artists') });
		if (photos > 0) primary.push({ count: photos, unit: pluralize(photos, 'photo', 'photos') });
		if (other > 0) primary.push({ count: other, unit: pluralize(other, 'item', 'items') });

		const secondary: string[] = [];
		if (episodes > 0) secondary.push(formatCount(episodes, 'episode', 'episodes'));
		if (albums > 0) secondary.push(formatCount(albums, 'album', 'albums'));
		if (tracks > 0 && albums === 0) secondary.push(formatCount(tracks, 'track', 'tracks'));
		return { primary, secondary };
	});

	const hygieneBySectionKey = $derived.by(() => {
		const map = new Map<string, SectionHygieneSummaryResponse>();
		if (!hygiene) return map;
		for (const sec of hygiene.sections) {
			map.set(`${sec.serverId}:${sec.sectionKey}`, sec);
		}
		return map;
	});

	const hygieneByBundleId = $derived.by(() => {
		const map = new Map<string, BundleHygieneSummaryResponse>();
		if (!hygiene) return map;
		for (const bundle of hygiene.bundles ?? []) {
			map.set(bundle.bundleId, bundle);
		}
		return map;
	});

	const topHygieneTarget = $derived.by<{ href: string; title: string } | null>(() => {
		if (!hygiene) return null;
		const candidates: Array<{ href: string; title: string; bytes: number }> = [
			...hygiene.sections.map((s) => ({
				href: libraryHref(s, 'hygiene'),
				title: s.title,
				bytes: s.reclaimableBytes
			})),
			...(hygiene.bundles ?? []).map((b) => ({
				href: bundleHref(b.bundleId, 'hygiene'),
				title: b.name,
				bytes: b.reclaimableBytes
			}))
		].sort((a, b) => b.bytes - a.bytes);
		return candidates[0] ?? null;
	});

	const sortedLibraries = $derived.by(() =>
		[...visibleLibraries].sort((a, b) =>
			compareCatalogItems(
				{
					title: a.title,
					totalSizeBytes: a.totalSizeBytes,
					itemCount: a.itemCount,
					leafCount: a.leafCount,
					tieKey: a.serverName ?? a.serverId
				},
				{
					title: b.title,
					totalSizeBytes: b.totalSizeBytes,
					itemCount: b.itemCount,
					leafCount: b.leafCount,
					tieKey: b.serverName ?? b.serverId
				},
				sortBy
			)
		)
	);

	const sortedUnifiedCards = $derived.by<LibraryGridCardItem[]>(() => {
		const cards: LibraryGridCardItem[] = [
			...visibleBundles.map((bundle): LibraryGridCardItem => ({
				kind: 'bundle',
				key: `bundle:${bundle.id}`,
				bundle
			})),
			...visibleLibraries.map((section): LibraryGridCardItem => ({
				kind: 'section',
				key: libraryKey(section),
				section
			}))
		];
		return cards.sort((a, b) => {
			const metaA =
				a.kind === 'bundle'
					? {
							title: a.bundle.name,
							totalSizeBytes: a.bundle.totalSizeBytes,
							itemCount: a.bundle.itemCount,
							leafCount: a.bundle.leafCount,
							tieKey: a.bundle.id
						}
					: {
							title: a.section.title,
							totalSizeBytes: a.section.totalSizeBytes,
							itemCount: a.section.itemCount,
							leafCount: a.section.leafCount,
							tieKey: a.section.serverName ?? a.section.serverId
						};
			const metaB =
				b.kind === 'bundle'
					? {
							title: b.bundle.name,
							totalSizeBytes: b.bundle.totalSizeBytes,
							itemCount: b.bundle.itemCount,
							leafCount: b.bundle.leafCount,
							tieKey: b.bundle.id
						}
					: {
							title: b.section.title,
							totalSizeBytes: b.section.totalSizeBytes,
							itemCount: b.section.itemCount,
							leafCount: b.section.leafCount,
							tieKey: b.section.serverName ?? b.section.serverId
						};
			return compareCatalogItems(metaA, metaB, sortBy);
		});
	});

	const storageFootprint = $derived.by(() => {
		const colorByKey = new Map<string, string>();
		const sized: Array<{
			key: string;
			title: string;
			serverLabel: string | null;
			sectionType: string;
			itemCount: number;
			totalSizeBytes: number;
		}> = [
			...visibleBundles
				.filter((b) => b.totalSizeBytes > 0)
				.map((b) => ({
					key: `bundle:${b.id}`,
					title: b.name,
					serverLabel: `${b.members.length} servers`,
					sectionType: b.sectionType,
					itemCount: b.itemCount,
					totalSizeBytes: b.totalSizeBytes
				})),
			...visibleLibraries
				.filter((l) => l.totalSizeBytes > 0)
				.map((l) => ({
					key: libraryKey(l),
					title: l.title,
					serverLabel: l.serverName ?? serversStore.byId(l.serverId)?.name ?? l.serverId,
					sectionType: l.sectionType,
					itemCount: l.itemCount,
					totalSizeBytes: l.totalSizeBytes
				}))
		].sort((a, b) => b.totalSizeBytes - a.totalSizeBytes || a.title.localeCompare(b.title));

		if (sized.length === 0 || totalBytes <= 0) {
			return { segments: [] as ShareSegment[], colorByKey };
		}

		const titleCounts = new Map<string, number>();
		for (const item of sized) {
			const norm = item.title.trim().toLowerCase();
			titleCounts.set(norm, (titleCounts.get(norm) ?? 0) + 1);
		}
		const uniqueName = (item: (typeof sized)[number]) => {
			const dup = (titleCounts.get(item.title.trim().toLowerCase()) ?? 0) > 1;
			if (!dup || !item.serverLabel) return item.title;
			return `${item.title} (${item.serverLabel})`;
		};

		const useOtherBucket = sized.length > 5;
		const head = useOtherBucket ? sized.slice(0, 4) : sized;
		const tail = useOtherBucket ? sized.slice(4) : [];

		const segments: ShareSegment[] = head.map((item, idx) => {
			const colorClass = STORAGE_PALETTE[idx % STORAGE_PALETTE.length];
			colorByKey.set(item.key, colorClass);
			const percent = (item.totalSizeBytes / totalBytes) * 100;
			const name = uniqueName(item);
			return {
				name,
				percent,
				colorClass,
				title: `${formatBytes(item.totalSizeBytes)} · ${item.itemCount.toLocaleString()} ${sectionUnit(item.sectionType, item.itemCount)}`
			};
		});

		if (tail.length > 0) {
			const otherBytes = tail.reduce((sum, l) => sum + l.totalSizeBytes, 0);
			const otherPercent = (otherBytes / totalBytes) * 100;
			const otherColor = STORAGE_PALETTE[4];
			for (const item of tail) {
				colorByKey.set(item.key, otherColor);
			}
			segments.push({
				name: 'Other',
				percent: otherPercent,
				colorClass: otherColor,
				title: `${formatBytes(otherBytes)} across ${formatCount(tail.length, 'library', 'libraries')}`,
				items: tail.map((item) => ({
					name: uniqueName(item),
					summary: formatBytes(item.totalSizeBytes)
				}))
			});
		}

		return { segments, colorByKey };
	});

	const groupedByServer = $derived.by(() => {
		const groups = new Map<
			string,
			{
				serverId: string;
				serverName: string | null;
				serverType: string | null;
				totalBytes: number;
				libraries: LibrarySectionResponse[];
			}
		>();
		for (const lib of sortedLibraries) {
			const existing = groups.get(lib.serverId);
			if (existing) {
				existing.libraries.push(lib);
				existing.totalBytes += lib.totalSizeBytes;
			} else {
				const storeServer = serversStore.byId(lib.serverId);
				groups.set(lib.serverId, {
					serverId: lib.serverId,
					serverName: lib.serverName ?? storeServer?.name ?? null,
					serverType: lib.serverType ?? storeServer?.serverType ?? null,
					totalBytes: lib.totalSizeBytes,
					libraries: [lib]
				});
			}
		}
		return [...groups.values()].sort((a, b) => {
			if (sortBy === 'size' && b.totalBytes !== a.totalBytes) return b.totalBytes - a.totalBytes;
			return (a.serverName ?? a.serverId).localeCompare(b.serverName ?? b.serverId, undefined, {
				sensitivity: 'base'
			});
		});
	});
</script>

{#snippet cardMetricsAndFooter(
	sectionType: string,
	itemCount: number,
	childCount: number,
	leafCount: number,
	totalSizeBytes: number,
	totalDurationMs: number,
	sharePct: number,
	barColor: string,
	reclaimableBytes: number,
	fallbackLabel: string
)}
	<div class="flex flex-col gap-2">
		<div class="flex items-baseline justify-between gap-2">
			<div class="flex items-baseline gap-1.5 font-mono tabular-nums">
				<span class="text-2xl font-bold tracking-tight text-fg-primary">
					{itemCount.toLocaleString()}
				</span>
				<span class="text-xs font-medium text-fg-muted">
					{sectionUnit(sectionType, itemCount)}
				</span>
			</div>
			<div class="flex items-baseline gap-1.5 text-right font-mono tabular-nums">
				<span class="text-sm font-semibold text-fg-primary">
					{formatBytes(totalSizeBytes)}
				</span>
				{#if sharePct > 0}
					<span class="text-xs text-fg-muted">
						{formatStatPercent(sharePct, 0)}
					</span>
				{/if}
			</div>
		</div>

		<div aria-hidden="true" class="h-1 w-full overflow-hidden rounded-full bg-subtle">
			<div
				class={cn('h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none', barColor)}
				style:transform={statBarScale(sharePct)}
			></div>
		</div>
	</div>

	<div class="mt-auto flex flex-wrap items-center justify-between gap-x-2 gap-y-1 border-t border-border pt-2.5 text-xs">
		<p class="min-w-0 truncate text-fg-muted">
			{#if sectionType === 'show'}
				{formatCount(childCount, 'season', 'seasons')} · {formatCount(leafCount, 'episode', 'episodes')}
			{:else if sectionType === 'artist'}
				{formatCount(childCount, 'album', 'albums')} · {formatCount(leafCount, 'track', 'tracks')}
			{:else if totalDurationMs > 0}
				{formatCatalogDuration(Math.floor(totalDurationMs / 1000))} runtime
			{:else}
				{fallbackLabel}
			{/if}
		</p>
		{#if reclaimableBytes > 0}
			<span class="shrink-0 font-mono text-xs text-warning tabular-nums">
				{formatBytes(reclaimableBytes)} stale
			</span>
		{:else if (sectionType === 'show' || sectionType === 'artist') && totalDurationMs > 0}
			<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
				{formatCatalogDuration(Math.floor(totalDurationMs / 1000))} runtime
			</span>
		{/if}
	</div>
{/snippet}

{#snippet bundleCard(bundle: LibraryBundleSummaryResponse)}
	{@const Icon = sectionIcon(bundle.sectionType)}
	{@const sharePct = totalBytes > 0 && bundle.totalSizeBytes > 0 ? (bundle.totalSizeBytes / totalBytes) * 100 : 0}
	{@const barColor = storageFootprint.colorByKey.get(`bundle:${bundle.id}`) ?? 'bg-chart-1'}
	{@const bundleHygiene = authStore.isAdmin ? hygieneByBundleId.get(bundle.id) : undefined}
	<a
		href={bundleHref(bundle.id)}
		data-testid="library-bundle-card"
		class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs hover:border-accent hover:shadow-sm dark:shadow-none dark:hover:shadow-none"
	>
		<div class="flex items-start gap-2.5">
			<div
				class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary transition-colors duration-150 motion-reduce:transition-none group-hover:bg-accent-soft group-hover:text-accent-hi"
				aria-hidden="true"
			>
				<Icon class="h-4 w-4" />
			</div>
			<div class="min-w-0 flex-1">
				<h3 class="flex items-center gap-1.5 truncate font-heading text-base font-semibold text-fg-primary group-hover:text-accent-hi">
					<Layers class="h-3.5 w-3.5 shrink-0 text-accent" aria-hidden="true" />
					<span class="truncate">{bundle.name}</span>
				</h3>
				<div class="mt-1 hidden flex-nowrap items-center gap-1 overflow-hidden sm:flex">
					{#each bundle.members as member (`${member.serverId}:${member.sectionKey}`)}
						<ServerBadge
							serverId={member.serverId}
							serverType={member.serverType}
							serverName={member.serverName}
							compact
						/>
					{/each}
				</div>
				<p class="mt-0.5 font-mono text-xs text-fg-muted tabular-nums sm:hidden">
					{formatCount(bundle.members.length, 'server', 'servers')}
				</p>
			</div>
			<ChevronRight
				aria-hidden="true"
				class="mt-1 h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:group-hover:translate-x-0"
			/>
		</div>

		{@render cardMetricsAndFooter(
			bundle.sectionType,
			bundle.itemCount,
			bundle.childCount,
			bundle.leafCount,
			bundle.totalSizeBytes,
			bundle.totalDurationMs,
			sharePct,
			barColor,
			bundleHygiene?.reclaimableBytes ?? 0,
			'Deduplicated bundle'
		)}
	</a>
{/snippet}

{#snippet sectionCard(lib: LibrarySectionResponse, hideServerBadge: boolean)}
	{@const Icon = sectionIcon(lib.sectionType)}
	{@const sharePct = totalBytes > 0 && lib.totalSizeBytes > 0 ? (lib.totalSizeBytes / totalBytes) * 100 : 0}
	{@const barColor = storageFootprint.colorByKey.get(libraryKey(lib)) ?? 'bg-chart-1'}
	{@const secHygiene = authStore.isAdmin ? hygieneBySectionKey.get(libraryKey(lib)) : undefined}
	{@const showBadge = (!hideServerBadge && serversStore.hasMultipleServers) || serversStore.isDisconnected(lib.serverId)}
	<a
		href={libraryHref(lib)}
		class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs hover:border-accent hover:shadow-sm dark:shadow-none dark:hover:shadow-none"
	>
		<div class="flex items-start gap-2.5">
			<div
				class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary transition-colors duration-150 motion-reduce:transition-none group-hover:bg-accent-soft group-hover:text-accent-hi"
				aria-hidden="true"
			>
				<Icon class="h-4 w-4" />
			</div>
			<div class="min-w-0 flex-1">
				<h3 class="truncate font-heading text-base font-semibold text-fg-primary group-hover:text-accent-hi">
					{lib.title}
				</h3>
				{#if showBadge}
					<div class="mt-1 flex flex-wrap items-center gap-1.5">
						<ServerBadge
							serverId={lib.serverId}
							serverType={lib.serverType}
							serverName={lib.serverName}
						/>
					</div>
				{/if}
			</div>
			<ChevronRight
				aria-hidden="true"
				class="mt-1 h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:group-hover:translate-x-0"
			/>
		</div>

		{@render cardMetricsAndFooter(
			lib.sectionType,
			lib.itemCount,
			lib.childCount,
			lib.leafCount,
			lib.totalSizeBytes,
			lib.totalDurationMs,
			sharePct,
			barColor,
			secHygiene?.reclaimableBytes ?? 0,
			'Synced section'
		)}
	</a>
{/snippet}

<!-- Library Overview Hero Card -->
<section
	use:smoothResize
	aria-label="Library overview"
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
		<!-- Total Storage -->
		<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
			<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
				<HardDrive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
				Total Storage
			</span>
			<p class="font-mono leading-none tabular-nums">
				<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
					{storageParts.value}
				</span>{#if storageParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
					{storageParts.unit}
				</span>{/if}
			</p>
			<p class="mt-auto pt-0.5 text-xs text-fg-muted" data-testid="storage-provenance">
				{#if isUnifiedBundled}
					Deduplicated across {formatCount(visibleBundles.length, 'bundle', 'bundles')}{#if unsyncedBundleMembersTotal > 0}{' '}· {formatCount(unsyncedBundleMembersTotal, 'server unsynced', 'servers unsynced')}{/if}{#if unmatchedBundleItemsTotal > 0}{' '}· {unmatchedBundleItemsTotal.toLocaleString()} unmatched{/if}
				{:else if hasActiveBundles && viewMode === 'by-server'}
					Raw per-server totals · shared files counted per server
				{:else}
					Across {formatCount(visibleLibraries.length, 'section', 'sections')}{#if distinctServerCount > 1}{' '}· {formatCount(distinctServerCount, 'server', 'servers')}{/if}
				{/if}
			</p>
		</div>

		<!-- Catalog -->
		<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
			<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
				<Layers class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
				Catalog
			</span>
			<div class="flex flex-wrap items-baseline gap-x-3.5 gap-y-1 font-mono leading-none tabular-nums">
				{#if catalogSummary.primary.length > 0}
					{#each catalogSummary.primary as entry (entry.unit)}
						<span class="whitespace-nowrap">
							<span class="text-xl font-bold tracking-tight text-fg-primary sm:text-2xl">
								{entry.count.toLocaleString()}
							</span>{' '}<span class="text-xs font-medium text-fg-muted">{entry.unit}</span>
						</span>
					{/each}
				{:else}
					<span class="text-2xl font-bold tracking-tight text-fg-primary">0</span>
				{/if}
			</div>
			<p class="mt-auto pt-0.5 text-xs text-fg-muted">
				{#if authStore.isAdmin}
					{#if catalogSummary.secondary.length > 0 && totalDurationSec > 0}
						{catalogSummary.secondary.join(' · ')} · {formatCatalogDuration(totalDurationSec)} runtime
					{:else if catalogSummary.secondary.length > 0}
						{catalogSummary.secondary.join(' · ')}
					{:else if totalDurationSec > 0}
						{formatCatalogDuration(totalDurationSec)} total runtime
					{:else}
						Run a deep sync for duration totals
					{/if}
				{:else if catalogSummary.secondary.length > 0}
					{catalogSummary.secondary.join(' · ')}
				{:else}
					Synced across shared libraries
				{/if}
			</p>
		</div>

		<!-- Storage Hygiene (Admin) or Total Runtime (Viewer) -->
		<LibrariesHygieneCard
			{hygiene}
			{loadingHygiene}
			{topHygieneTarget}
			{totalBytes}
			{totalDurationSec}
			visibleLibraryCount={visibleLibraries.length}
		/>
	</div>

	{#if storageFootprint.segments.length > 0}
		<div class="flex flex-col gap-2 border-t border-border px-3.5 py-3 sm:px-4">
			<span class="font-heading text-xs font-semibold text-fg-secondary">
				Storage Footprint
			</span>
			<SegmentedBar segments={storageFootprint.segments} />
		</div>
	{/if}
</section>

<!-- Section Cards Header + Sort / Grouping Controls -->
<div use:smoothResize class="flex flex-col gap-3">
	<div class={cn('flex flex-wrap items-center justify-between gap-2', visibleCatalogUnitCount <= 1 && !canGroupByServer && 'sr-only')}>
		<h2 class="font-heading text-sm font-semibold text-fg-primary">
			{isUnifiedBundled ? 'Libraries & Bundles' : 'Sections'}
		</h2>
		{#if visibleCatalogUnitCount > 1 || canGroupByServer}
			<div class="flex flex-wrap items-center gap-2">
				{#if canGroupByServer}
					<button
						type="button"
						aria-pressed={groupByServer}
						onclick={onToggleGroupByServer}
						class={cn(
							'inline-flex min-h-[38px] sm:min-h-[34px] cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 font-heading text-xs font-medium transition-colors',
							groupByServer
								? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
								: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
						)}
					>
						<Server class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						By server
					</button>
				{/if}
				{#if visibleCatalogUnitCount > 1}
					<SegmentedControl
						options={SORT_OPTIONS}
						value={sortBy}
						onchange={onSortChange}
						label="Sort library sections"
					/>
				{/if}
			</div>
		{/if}
	</div>

	{#if effectiveGroupByServer}
		<div class={cn('flex flex-col gap-5', animateGrouping && 'animate-panel-in')}>
			{#each groupedByServer as group (group.serverId)}
				<section aria-label={group.serverName ?? group.serverId} class="flex flex-col gap-2.5">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex items-center gap-2">
							<ServerBadge
								serverId={group.serverId}
								serverType={group.serverType}
								serverName={group.serverName}
							/>
						</div>
						<span class="font-mono text-xs text-fg-muted tabular-nums">
							{formatCount(group.libraries.length, 'section', 'sections')} · {formatBytes(group.totalBytes)}
						</span>
					</div>
					<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4">
						{#each group.libraries as lib (libraryKey(lib))}
							{@render sectionCard(lib, true)}
						{/each}
					</div>
				</section>
			{/each}
		</div>
	{:else if isUnifiedBundled}
		<section
			aria-label="Library bundles and sections"
			class={cn('grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4', animateGrouping && 'animate-panel-in')}
		>
			{#each sortedUnifiedCards as card (card.key)}
				{#if card.kind === 'bundle'}
					{@render bundleCard(card.bundle)}
				{:else}
					{@render sectionCard(card.section, false)}
				{/if}
			{/each}
		</section>
	{:else}
		<section
			aria-label="Library sections"
			class={cn('grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4', animateGrouping && 'animate-panel-in')}
		>
			{#each sortedLibraries as lib (libraryKey(lib))}
				{@render sectionCard(lib, false)}
			{/each}
		</section>
	{/if}
</div>
