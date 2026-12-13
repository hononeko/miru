<script lang="ts">
	import { Switch } from 'bits-ui';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Folder from '@lucide/svelte/icons/folder';
	import Image from '@lucide/svelte/icons/image';
	import Layers from '@lucide/svelte/icons/layers';
	import Radio from '@lucide/svelte/icons/radio';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Search from '@lucide/svelte/icons/search';
	import Tv from '@lucide/svelte/icons/tv';
	import X from '@lucide/svelte/icons/x';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn, formatBytes, formatCount, pluralize } from '$lib/utils';

	export type SelectableLibraryItem = {
		sectionKey: string;
		title: string;
		sectionType: string;
		itemCount?: number | null;
		totalSizeBytes?: number | null;
		synced?: boolean;
		activeStreamCount?: number;
		bundleName?: string | null;
	};

	type LibraryGroupKey = 'movie' | 'show' | 'artist' | 'photo' | 'other';

	const GROUP_ORDER: ReadonlyArray<{ key: LibraryGroupKey; label: string }> = [
		{ key: 'movie', label: 'Movies' },
		{ key: 'show', label: 'TV Shows' },
		{ key: 'artist', label: 'Music' },
		{ key: 'photo', label: 'Photos' },
		{ key: 'other', label: 'Other' }
	];

	const SEARCH_THRESHOLD = 6;

	type Props = {
		libraries: ReadonlyArray<SelectableLibraryItem>;
		excludedKeys: ReadonlySet<string>;
		serverName?: string | null;
		mode?: 'onboarding' | 'manage';
		disabled?: boolean;
		liveFetchUnavailable?: boolean;
		emptyTitle?: string;
		emptyDescription?: string;
		idPrefix?: string;
		onRetry?: (() => void) | null;
		onChangeExcludedKeys: (next: Set<string>) => void;
	};

	let {
		libraries,
		excludedKeys,
		serverName = null,
		mode = 'manage',
		disabled = false,
		liveFetchUnavailable = false,
		emptyTitle = 'No libraries found',
		emptyDescription,
		idPrefix = 'monitor-library',
		onRetry = null,
		onChangeExcludedKeys
	}: Props = $props();

	let searchQuery = $state('');

	function normalizeGroupKey(sectionType: string): LibraryGroupKey {
		const normalized = sectionType.toLowerCase();
		if (normalized === 'movie') return 'movie';
		if (normalized === 'show') return 'show';
		if (normalized === 'artist') return 'artist';
		if (normalized === 'photo') return 'photo';
		return 'other';
	}

	function groupLabelFor(key: LibraryGroupKey): string {
		return GROUP_ORDER.find((entry) => entry.key === key)?.label ?? 'Other';
	}

	function sectionIcon(sectionType: string) {
		switch (normalizeGroupKey(sectionType)) {
			case 'movie':
				return Film;
			case 'show':
				return Tv;
			case 'artist':
				return Disc3;
			case 'photo':
				return Image;
			default:
				return Folder;
		}
	}

	function sectionUnit(sectionType: string, count: number): string {
		switch (normalizeGroupKey(sectionType)) {
			case 'movie':
				return pluralize(count, 'movie', 'movies');
			case 'show':
				return pluralize(count, 'show', 'shows');
			case 'artist':
				return pluralize(count, 'artist', 'artists');
			case 'photo':
				return pluralize(count, 'photo', 'photos');
			default:
				return pluralize(count, 'item', 'items');
		}
	}

	function libraryMetaSummary(lib: SelectableLibraryItem): string {
		if (mode === 'onboarding') {
			if (lib.itemCount != null) {
				const countLabel = `${lib.itemCount.toLocaleString()} ${sectionUnit(lib.sectionType, lib.itemCount)}`;
				return lib.itemCount === 0 ? `Empty · ${countLabel}` : countLabel;
			}
			return groupLabelFor(normalizeGroupKey(lib.sectionType));
		}

		const parts: string[] = [];
		const itemCount = lib.itemCount ?? 0;
		const synced = Boolean(lib.synced);
		const totalSizeBytes = lib.totalSizeBytes ?? 0;
		if (itemCount > 0 || synced) {
			parts.push(`${itemCount.toLocaleString()} ${sectionUnit(lib.sectionType, itemCount)}`);
		}
		if (totalSizeBytes > 0) {
			parts.push(formatBytes(totalSizeBytes));
		} else if (!synced) {
			parts.push('Not synced yet');
		} else {
			parts.push('0 B');
		}
		return parts.join(' · ');
	}

	const monitoredCount = $derived(libraries.filter((lib) => !excludedKeys.has(lib.sectionKey)).length);
	const excludedCount = $derived(libraries.filter((lib) => excludedKeys.has(lib.sectionKey)).length);

	const showSearch = $derived(libraries.length > SEARCH_THRESHOLD);
	const normalizedQuery = $derived(searchQuery.trim().toLowerCase());

	const totalGroupCount = $derived.by(() => {
		const present = new Set<LibraryGroupKey>();
		for (const lib of libraries) {
			present.add(normalizeGroupKey(lib.sectionType));
		}
		return present.size;
	});

	const filteredLibraries = $derived.by(() => {
		if (!showSearch || !normalizedQuery) return libraries;
		return libraries.filter((lib) => {
			const groupLabel = groupLabelFor(normalizeGroupKey(lib.sectionType)).toLowerCase();
			return (
				lib.title.toLowerCase().includes(normalizedQuery) ||
				lib.sectionType.toLowerCase().includes(normalizedQuery) ||
				groupLabel.includes(normalizedQuery)
			);
		});
	});

	const groupedLibraries = $derived.by(() => {
		const buckets = new Map<LibraryGroupKey, SelectableLibraryItem[]>();
		for (const lib of filteredLibraries) {
			const key = normalizeGroupKey(lib.sectionType);
			const list = buckets.get(key);
			if (list) {
				list.push(lib);
			} else {
				buckets.set(key, [lib]);
			}
		}
		return GROUP_ORDER.flatMap(({ key, label }) => {
			const items = buckets.get(key);
			if (!items || items.length === 0) return [];
			const sorted = [...items].sort((a, b) => {
				const cmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
				return cmp !== 0 ? cmp : a.sectionKey.localeCompare(b.sectionKey);
			});
			const monitoredInGroup = sorted.filter((lib) => !excludedKeys.has(lib.sectionKey)).length;
			return [{ key, label, items: sorted, monitoredCount: monitoredInGroup }];
		});
	});

	const monitoredQuickExcludeKeys = $derived.by(() => {
		if (mode === 'onboarding') {
			return libraries
				.filter((lib) => !excludedKeys.has(lib.sectionKey) && lib.itemCount === 0)
				.map((lib) => lib.sectionKey);
		}
		return libraries
			.filter((lib) => !excludedKeys.has(lib.sectionKey) && Boolean(lib.synced) && (lib.totalSizeBytes ?? 0) <= 0)
			.map((lib) => lib.sectionKey);
	});

	const resolvedEmptyDescription = $derived(
		emptyDescription ??
			(liveFetchUnavailable
				? 'This server is unreachable and has no synced libraries cached yet.'
				: 'No library sections were returned by this server.')
	);

	function setMonitored(sectionKey: string, monitored: boolean) {
		const next = new Set(excludedKeys);
		if (monitored) {
			next.delete(sectionKey);
		} else {
			next.add(sectionKey);
		}
		onChangeExcludedKeys(next);
	}

	function quickExcludeEmptyOrZeroSize() {
		if (monitoredQuickExcludeKeys.length === 0) return;
		const next = new Set(excludedKeys);
		for (const key of monitoredQuickExcludeKeys) {
			next.add(key);
		}
		onChangeExcludedKeys(next);
	}

	function monitorAllLibraries() {
		if (excludedCount === 0) return;
		onChangeExcludedKeys(new Set());
	}

	function excludeAllLibraries() {
		if (monitoredCount === 0) return;
		onChangeExcludedKeys(new Set(libraries.map((lib) => lib.sectionKey)));
	}
	const isFiltering = $derived(showSearch && normalizedQuery.length > 0);

	function handleRowClick(e: MouseEvent, sectionKey: string, monitored: boolean) {
		if (disabled) return;
		const target = e.target as HTMLElement | null;
		if (target?.closest('button, a, input, label, [role="switch"]')) return;
		setMonitored(sectionKey, !monitored);
	}
</script>

{#if libraries.length === 0}
	<div class="flex flex-col items-center gap-3">
		<EmptyState compact title={emptyTitle} description={resolvedEmptyDescription} />
		{#if onRetry}
			<Button type="button" variant="outline" size="sm" {disabled} onclick={onRetry}>
				<RefreshCw class="h-3.5 w-3.5" />
				Retry scan
			</Button>
		{/if}
	</div>
{:else}
	<div class="flex flex-col gap-4">
		{#if monitoredCount === 0}
			<div
				role="status"
				data-testid="zero-monitored-warning"
				class="flex items-start gap-2.5 rounded-lg border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs leading-relaxed text-fg-primary"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<span class="text-pretty">
					All libraries are excluded — Miru will not sync catalog items or track live streams and new plays until at least one library is monitored.
				</span>
			</div>
		{/if}

		<div class="flex flex-col gap-2.5">
			{#if showSearch}
				<div class="relative">
					<Search
						class="pointer-events-none absolute top-1/2 left-3 h-4 w-4 -translate-y-1/2 text-fg-muted"
						aria-hidden="true"
					/>
					<input
						type="search"
						aria-label="Filter libraries"
						placeholder="Filter by library name or type…"
						bind:value={searchQuery}
						{disabled}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas py-2 pr-9 pl-9 text-sm text-fg-primary placeholder:text-fg-muted transition-colors focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring disabled:opacity-50 [&::-webkit-search-cancel-button]:appearance-none [&::-webkit-search-decoration]:appearance-none"
					/>
					{#if searchQuery}
						<button
							type="button"
							aria-label="Clear library filter"
							onclick={() => (searchQuery = '')}
							class="absolute top-1/2 right-1.5 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" />
						</button>
					{/if}
				</div>
			{/if}

			<div class="flex flex-wrap items-center justify-between gap-2">
				{#if isFiltering}
					<span class="text-xs text-fg-muted tabular-nums">
						Showing {filteredLibraries.length} of {libraries.length}
					</span>
				{:else if mode === 'onboarding'}
					<span class="text-xs text-fg-muted sm:hidden">
						<span class="font-mono font-medium text-fg-secondary tabular-nums">{monitoredCount}/{libraries.length}</span> monitored
					</span>
				{/if}

				<div class="ml-auto flex flex-wrap items-center gap-1.5">
					{#if monitoredQuickExcludeKeys.length > 0}
						<Button
							type="button"
							variant="outline"
							size="sm"
							{disabled}
							onclick={quickExcludeEmptyOrZeroSize}
						>
							{mode === 'onboarding'
								? `Exclude empty (${monitoredQuickExcludeKeys.length})`
								: `Exclude 0 B (${monitoredQuickExcludeKeys.length})`}
						</Button>
					{/if}
					{#if excludedCount > 0}
						<Button type="button" variant="ghost" size="sm" {disabled} onclick={monitorAllLibraries}>
							Monitor all
						</Button>
					{/if}
					{#if monitoredCount > 0}
						<Button type="button" variant="ghost" size="sm" {disabled} onclick={excludeAllLibraries}>
							Exclude all
						</Button>
					{/if}
				</div>
			</div>
		</div>

		{#if groupedLibraries.length === 0}
			<div class="flex flex-col items-center gap-2 rounded-xl bg-elevated/55 px-4 py-7 text-center">
				<p class="font-heading text-sm font-semibold text-fg-primary">No matching libraries</p>
				<p class="text-xs text-fg-secondary text-pretty">
					No libraries match &ldquo;{searchQuery.trim()}&rdquo;.
				</p>
				<Button type="button" variant="outline" size="sm" onclick={() => (searchQuery = '')}>
					Clear filter
				</Button>
			</div>
		{:else}
			<div class="flex flex-col gap-5">
				{#each groupedLibraries as group (group.key)}
					<section aria-label={totalGroupCount > 1 ? `${group.label} libraries` : undefined} class="flex flex-col">
						{#if totalGroupCount > 1}
							<div
								data-testid="library-group-header"
								data-group={group.key}
								class="flex items-baseline justify-between gap-2 px-1 pb-2"
							>
								<h3 class="font-heading text-xs font-semibold text-fg-secondary">
									{group.label}
								</h3>
								<span class="text-xs text-fg-muted"><span class="font-mono tabular-nums">{group.monitoredCount}/{group.items.length}</span> monitored</span>
							</div>
						{/if}

						<div class="overflow-hidden rounded-xl bg-elevated/45 divide-y divide-border/70">
							{#each group.items as lib (lib.sectionKey)}
								{@const Icon = sectionIcon(lib.sectionType)}
								{@const monitored = !excludedKeys.has(lib.sectionKey)}
								{@const switchId = `${idPrefix}-${lib.sectionKey}`}
								<!-- svelte-ignore a11y_no_static_element_interactions -->
								<!-- svelte-ignore a11y_click_events_have_key_events -->
								<div
									data-testid="excluded-library-row"
									data-section-key={lib.sectionKey}
									onclick={(e) => handleRowClick(e, lib.sectionKey, monitored)}
									class={cn(
										'group flex items-start justify-between gap-3 px-3.5 py-3 transition-colors duration-150 motion-reduce:transition-none',
										disabled
											? 'cursor-not-allowed'
											: 'cursor-pointer hover:bg-elevated/90'
									)}
								>
									<div class="flex min-w-0 flex-1 items-start gap-3">
										<div
											class={cn(
												'mt-0.5 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 motion-reduce:transition-none',
												monitored
													? 'bg-surface text-fg-secondary ring-1 ring-border/70'
													: 'bg-subtle/75 text-fg-muted'
											)}
											aria-hidden="true"
										>
											<Icon class="h-4 w-4" />
										</div>
										<div class="min-w-0 flex-1">
											<div class="flex flex-wrap items-center gap-x-1.5 gap-y-1">
												<label
													for={switchId}
													class={cn(
														'truncate font-heading text-sm font-semibold transition-colors duration-150',
														disabled ? 'cursor-not-allowed' : 'cursor-pointer',
														monitored ? 'text-fg-primary' : 'text-fg-secondary'
													)}
												>
													{lib.title}
												</label>
												{#if !monitored}
													<Tag tone="neutral">Excluded</Tag>
												{/if}
												{#if lib.bundleName}
													<Tag tone="cyan">
														<span class="inline-flex items-center gap-1">
															<Layers class="h-3 w-3" aria-hidden="true" />
															{lib.bundleName}
														</span>
													</Tag>
												{/if}
												{#if (lib.activeStreamCount ?? 0) > 0}
													<Tag tone="warning" mono>
														<span class="inline-flex items-center gap-1">
															<Radio class="h-3 w-3" aria-hidden="true" />
															{formatCount(lib.activeStreamCount ?? 0, 'live stream', 'live streams')}
														</span>
													</Tag>
												{/if}
											</div>
											<p class="mt-0.5 truncate font-mono text-xs text-fg-muted tabular-nums">
												{libraryMetaSummary(lib)}
											</p>
										</div>
									</div>

									<Switch.Root
										id={switchId}
										checked={monitored}
										onCheckedChange={(checked) => setMonitored(lib.sectionKey, checked)}
										aria-label={`Monitor ${lib.title} on ${serverName ?? 'server'}`}
										{disabled}
										class={cn(
											'mt-1.5 relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border transition-[background-color,border-color] duration-150 motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 [-webkit-tap-highlight-color:transparent]',
											monitored
												? 'border-switch-on bg-switch-on'
												: 'border-input-border bg-subtle/80 group-hover:border-fg-muted'
										)}
									>
										<Switch.Thumb
											class={cn(
												'pointer-events-none block h-3.5 w-3.5 rounded-full shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
												monitored ? 'translate-x-4.5 bg-switch-knob-on' : 'translate-x-0.5 bg-white'
											)}
										/>
									</Switch.Root>
								</div>
							{/each}
						</div>
					</section>
				{/each}
			</div>
		{/if}
	</div>
{/if}
