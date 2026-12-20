<script lang="ts">
	import { Popover } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Search from '@lucide/svelte/icons/search';
	import Server from '@lucide/svelte/icons/server';
	import X from '@lucide/svelte/icons/x';
	import Sheet from '$components/ui/Sheet.svelte';
	import type { MediaServerSummaryDto } from '$api/types';
	import { serversStore } from '$stores/servers.svelte';
	import { formatDisambiguatedServerName, getServerDisambiguator } from '$lib/serverLabels';
	import { getServerStatus } from '$lib/serverStatus';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { cn } from '$lib/utils';

	/** On desktop, 2–3 servers keep the inline segmented bar; 4+ switch to a compact Popover picker. */
	const INLINE_DESKTOP_MAX_SERVERS = 3;
	/** Show a quick filter input inside the picker when more than this many servers exist. */
	const SEARCH_THRESHOLD = 6;

	type Props = {
		selectedServerId: string | null;
		onchange: (serverId: string | null) => void;
		/** Optional subset of servers to display (defaults to all servers in `serversStore`). */
		servers?: MediaServerSummaryDto[];
		class?: string;
	};

	let { selectedServerId, onchange, servers: serversProp, class: className = '' }: Props = $props();

	const availableServers = $derived(serversProp ?? serversStore.servers);
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	const usePicker = $derived(
		isMobile.current || availableServers.length > INLINE_DESKTOP_MAX_SERVERS
	);

	// Inline segmented bar indicator state (desktop with 2–3 servers)
	let scrollerEl: HTMLDivElement | undefined = $state();
	let canScrollRight = $state(false);
	let buttons = $state<(HTMLButtonElement | null)[]>([]);
	let indicator = $state<{ x: number; right: number; y: number; height: number } | null>(null);
	let indicatorDirection = $state<'left' | 'right' | 'none'>('none');
	let animateIndicator = $state(false);
	let hasMeasured = false;
	let lastRect: { x: number; right: number; y: number; height: number } | null = null;

	// Adaptive picker state (mobile any 2+ servers, desktop 4+ servers)
	let pickerOpen = $state(false);
	let searchQuery = $state('');
	let searchInputEl = $state<HTMLInputElement | null>(null);
	let listboxEl = $state<HTMLDivElement | null>(null);

	const activeIndex = $derived.by(() => {
		if (selectedServerId === null) return 0;
		const serverIdx = availableServers.findIndex((s) => s.id === selectedServerId);
		return serverIdx >= 0 ? serverIdx + 1 : 0;
	});

	const selectedServer = $derived(
		selectedServerId ? (availableServers.find((s) => s.id === selectedServerId) ?? null) : null
	);
	const selectedServerStatus = $derived(
		selectedServer?.configured
			? getServerStatus(selectedServer, { stale: serversStore.stale })
			: null
	);

	const configuredServers = $derived(availableServers.filter((s) => s.configured));
	const allServersStatusSummary = $derived.by(() => {
		if (configuredServers.length === 0) {
			return `${availableServers.length} servers`;
		}
		const statuses = configuredServers.map((s) => getServerStatus(s, { stale: serversStore.stale }));
		const allUnknown =
			serversStore.stale || statuses.every((status) => status.kind === 'unknown');
		if (allUnknown) {
			return `?/${configuredServers.length} unknown`;
		}
		const upCount = statuses.filter(
			(status) => status.kind !== 'offline' && status.kind !== 'unknown'
		).length;
		return `${upCount}/${configuredServers.length} up`;
	});

	const showSearch = $derived(availableServers.length > SEARCH_THRESHOLD);
	const trimmedQuery = $derived(searchQuery.trim().toLowerCase());
	const showAllOption = $derived(!trimmedQuery || 'all servers'.includes(trimmedQuery));
	const filteredServers = $derived.by(() => {
		if (!trimmedQuery) return availableServers;
		return availableServers.filter(
			(server) =>
				server.name.toLowerCase().includes(trimmedQuery) ||
				server.serverType.toLowerCase().includes(trimmedQuery) ||
				(server.slug?.toLowerCase().includes(trimmedQuery) ?? false)
		);
	});

	function handlePickerOpenChange(open: boolean) {
		pickerOpen = open;
		if (open) {
			searchQuery = '';
		} else if (!isMobile.current) {
			searchQuery = '';
		}
	}

	function handlePickerOpenChangeComplete(open: boolean) {
		if (!open && !pickerOpen) {
			searchQuery = '';
		}
	}

	function selectServer(serverId: string | null) {
		onchange(serverId);
		pickerOpen = false;
		if (!isMobile.current) {
			searchQuery = '';
		}
	}

	function optionButtons(): HTMLButtonElement[] {
		if (!listboxEl) return [];
		return Array.from(listboxEl.querySelectorAll<HTMLButtonElement>('button[role="option"]'));
	}

	function focusPickerContent(event: Event) {
		if (showSearch && searchInputEl) {
			event.preventDefault();
			searchInputEl.focus();
			return;
		}
		const opts = optionButtons();
		const selected = opts.find((el) => el.getAttribute('aria-selected') === 'true') ?? opts[0];
		if (selected) {
			event.preventDefault();
			selected.focus();
		}
	}

	function handleSearchKeydown(event: KeyboardEvent) {
		if (event.key === 'ArrowDown') {
			const opts = optionButtons();
			if (opts.length > 0) {
				event.preventDefault();
				opts[0].focus();
			}
		}
	}

	function handleListboxKeydown(event: KeyboardEvent) {
		const opts = optionButtons();
		if (opts.length === 0) return;
		const currentIdx = opts.findIndex((el) => el === document.activeElement);
		if (event.key === 'ArrowDown') {
			event.preventDefault();
			const next = currentIdx < 0 ? 0 : (currentIdx + 1) % opts.length;
			opts[next]?.focus();
		} else if (event.key === 'ArrowUp') {
			event.preventDefault();
			const prev = currentIdx <= 0 ? opts.length - 1 : currentIdx - 1;
			opts[prev]?.focus();
		} else if (event.key === 'Home') {
			event.preventDefault();
			opts[0]?.focus();
		} else if (event.key === 'End') {
			event.preventDefault();
			opts[opts.length - 1]?.focus();
		}
	}

	function updateOverflow() {
		if (!scrollerEl) {
			canScrollRight = false;
			return;
		}
		canScrollRight = scrollerEl.scrollWidth - scrollerEl.clientWidth - scrollerEl.scrollLeft > 4;
	}

	function measureIndicator(allowAnimate: boolean) {
		const el = scrollerEl;
		const btn = buttons[activeIndex];
		if (!el || !btn || btn.offsetWidth === 0 || btn.offsetHeight === 0) {
			if (lastRect !== null) {
				lastRect = null;
				indicator = null;
				indicatorDirection = 'none';
			}
			hasMeasured = false;
			return;
		}
		const next = {
			x: btn.offsetLeft,
			right: el.clientWidth - (btn.offsetLeft + btn.offsetWidth),
			y: btn.offsetTop,
			height: btn.offsetHeight
		};
		if (
			lastRect &&
			lastRect.x === next.x &&
			lastRect.right === next.right &&
			lastRect.y === next.y &&
			lastRect.height === next.height
		) {
			return;
		}
		const prevX = lastRect?.x ?? next.x;
		lastRect = next;
		if (!hasMeasured) {
			hasMeasured = true;
			animateIndicator = false;
			indicatorDirection = 'none';
			indicator = next;
			if (typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					animateIndicator = true;
				});
			}
		} else {
			indicatorDirection =
				allowAnimate && next.x > prevX
					? 'right'
					: allowAnimate && next.x < prevX
						? 'left'
						: 'none';
			animateIndicator = allowAnimate;
			indicator = next;
			if (!allowAnimate && typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					animateIndicator = true;
				});
			}
		}
	}

	$effect(() => {
		if (usePicker) {
			lastRect = null;
			indicator = null;
			indicatorDirection = 'none';
			hasMeasured = false;
			return;
		}
		void activeIndex;
		void availableServers.length;
		measureIndicator(true);
	});

	$effect(() => {
		if (usePicker) return;
		const el = scrollerEl;
		void availableServers.length;
		if (!el) return;
		updateOverflow();
		measureIndicator(false);
		if (typeof ResizeObserver === 'undefined') return;
		const observer = new ResizeObserver(() => {
			updateOverflow();
			measureIndicator(false);
		});
		observer.observe(el);
		return () => observer.disconnect();
	});

	// Close picker if mode switches back to inline bar (e.g. resizing from phone to desktop with 2 servers)
	$effect(() => {
		if (!usePicker && pickerOpen) {
			pickerOpen = false;
			searchQuery = '';
		}
	});
	function handleInlineKeydown(e: KeyboardEvent, currentIndex: number) {
		const total = availableServers.length + 1;
		let nextIndex = -1;
		if (e.key === 'ArrowRight' || e.key === 'ArrowDown') {
			nextIndex = (currentIndex + 1) % total;
		} else if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') {
			nextIndex = (currentIndex - 1 + total) % total;
		} else if (e.key === 'Home') {
			nextIndex = 0;
		} else if (e.key === 'End') {
			nextIndex = total - 1;
		}
		if (nextIndex < 0) return;
		e.preventDefault();
		// Move focus without auto-selecting so role="group" + aria-pressed toggle buttons obey WAI-ARIA APG
		buttons[nextIndex]?.focus();
	}
</script>

{#snippet serverTypeGlyph(rawType: string)}
	{@const kind = rawType.trim().toLowerCase()}
	{#if kind === 'plex'}
		<svg
			viewBox="0 0 16 16"
			aria-hidden="true"
			data-server-glyph="plex"
			class="h-3 w-3 shrink-0 text-fg-secondary"
		>
			<path d="M5 2.5h3.2L12.5 8l-4.3 5.5H5L9.3 8 5 2.5Z" fill="currentColor" />
		</svg>
	{:else if kind === 'jellyfin'}
		<svg
			viewBox="0 0 16 16"
			aria-hidden="true"
			data-server-glyph="jellyfin"
			class="h-3 w-3 shrink-0 text-fg-secondary"
		>
			<path
				d="M8 2.2c-1.5 0-5.4 7.1-4.7 8.6.7 1.5 8.7 1.5 9.4 0 .7-1.5-3.2-8.6-4.7-8.6Zm0 3.3c.7 0 2.5 3.3 2.2 4-.3.7-4.1.7-4.4 0-.3-.7 1.5-4 2.2-4Z"
				fill="currentColor"
				fill-rule="evenodd"
			/>
		</svg>
	{:else if kind === 'silo'}
		<svg
			viewBox="0 0 16 16"
			aria-hidden="true"
			data-server-glyph="silo"
			class="h-3 w-3 shrink-0 text-fg-secondary"
		>
			<path
				d="M8 2.2c2.9 0 5 1 5 2.3v7c0 1.3-2.1 2.3-5 2.3s-5-1-5-2.3v-7c0-1.3 2.1-2.3 5-2.3Zm0 1.4c-2.2 0-3.6.6-3.6.9s1.4.9 3.6.9 3.6-.6 3.6-.9-1.4-.9-3.6-.9Zm-3.6 3v1.6c.9.5 2.2.8 3.6.8s2.7-.3 3.6-.8V6.6c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Zm0 3.2v1.7c0 .3 1.4.9 3.6.9s3.6-.6 3.6-.9V9.8c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Z"
				fill="currentColor"
			/>
		</svg>
	{:else}
		<svg
			viewBox="0 0 16 16"
			aria-hidden="true"
			data-server-glyph="generic"
			class="h-3 w-3 shrink-0 text-fg-secondary"
		>
			<rect x="2.5" y="3" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
			<rect x="2.5" y="9" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
		</svg>
	{/if}
{/snippet}

{#snippet triggerBody()}
	<span class="flex min-w-0 items-center gap-2">
		{#if selectedServer}
			<span
				aria-hidden="true"
				data-status={selectedServerStatus?.kind ?? 'not-connected'}
				class={cn(
					'h-2 w-2 shrink-0 rounded-full',
					selectedServerStatus?.dotClass ?? 'bg-fg-muted',
					selectedServerStatus?.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
				)}
			></span>
			<span class="shrink-0 font-heading text-xs font-medium text-fg-secondary">
				{selectedServer.serverType.toUpperCase()}
			</span>
			<span class="truncate font-heading text-xs font-semibold text-accent-hi">
				{formatDisambiguatedServerName(selectedServer, serversStore.servers)}
			</span>
			{#if !selectedServer.configured}
				<span class="shrink-0 text-xs font-normal text-fg-secondary">(Disconnected)</span>
			{/if}
		{:else}
			<Server aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
			<span class="font-heading text-xs font-semibold text-fg-primary">All Servers</span>
		{/if}
	</span>
	<span class="flex shrink-0 items-center gap-2">
		{#if !selectedServer}
			<span class="text-xs font-medium text-fg-muted">
				<span class="font-mono tabular-nums">{availableServers.length}</span> servers
			</span>
		{/if}
		<ChevronDown
			aria-hidden="true"
			class={cn(
				'h-3.5 w-3.5 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				pickerOpen && 'rotate-180'
			)}
		/>
	</span>
	<span class="sr-only"> — Filter by media server</span>
{/snippet}

{#snippet pickerContent()}
	{#if showSearch}
		<div class="relative mb-2">
			<Search
				aria-hidden="true"
				class="pointer-events-none absolute top-1/2 left-2.5 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
			/>
			<input
				bind:this={searchInputEl}
				type="search"
				bind:value={searchQuery}
				onkeydown={handleSearchKeydown}
				aria-label="Filter servers"
				placeholder="Filter servers…"
				class={cn(
					'w-full rounded-lg border border-input-border bg-canvas pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden',
					isMobile.current ? 'py-2.5 pr-10' : 'py-1.5 pr-8'
				)}
			/>
			{#if searchQuery}
				<button
					type="button"
					onclick={() => (searchQuery = '')}
					aria-label="Clear server filter"
					class={cn(
						'absolute top-1/2 -translate-y-1/2 inline-flex cursor-pointer items-center justify-center rounded-md text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
						isMobile.current ? 'right-1 h-9 w-9' : 'right-1.5 h-6 w-6'
					)}
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			{/if}
		</div>
	{/if}

	{#if !showAllOption && filteredServers.length === 0}
		<div class="flex flex-col items-center gap-2 rounded-lg bg-elevated/50 px-3 py-5 text-center">
			<p class="text-xs text-fg-secondary">No servers match &ldquo;{searchQuery.trim()}&rdquo;</p>
			<button
				type="button"
				onclick={() => (searchQuery = '')}
				class="cursor-pointer rounded-md px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi hover:bg-accent-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				Clear filter
			</button>
		</div>
	{:else}
		<div
			bind:this={listboxEl}
			role="listbox"
			tabindex={-1}
			aria-label="Media servers"
			onkeydown={handleListboxKeydown}
			class="flex max-h-[min(55dvh,22rem)] flex-col gap-0.5 overflow-y-auto focus:outline-none"
		>
			{#if showAllOption}
				{@const allActive = selectedServerId === null}
				<button
					type="button"
					role="option"
					aria-selected={allActive}
					onclick={() => selectServer(null)}
					class={cn(
						'flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg px-3 text-left transition-colors duration-150 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
						isMobile.current ? 'min-h-12 py-2.5' : 'min-h-10 py-2',
						allActive ? 'bg-accent-soft text-accent-hi' : 'text-fg-primary hover:bg-elevated'
					)}
				>
					<span class="flex min-w-0 items-center gap-2.5">
						<Server
							aria-hidden="true"
							class={cn('h-4 w-4 shrink-0', allActive ? 'text-accent-hi' : 'text-fg-muted')}
						/>
						<span class="font-heading text-xs font-semibold">All Servers</span>
					</span>
					<span class="flex shrink-0 items-center gap-2">
						<span
							class={cn(
								'font-mono text-xs tabular-nums',
								allActive ? 'text-accent-hi' : 'text-fg-muted'
							)}
						>
							{allServersStatusSummary}
						</span>
						{#if allActive}
							<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-accent-hi" />
						{/if}
					</span>
				</button>
			{/if}

			{#if showAllOption && filteredServers.length > 0}
				<div role="presentation" class="my-1 h-px shrink-0 bg-border"></div>
			{/if}

			{#each filteredServers as server (server.id)}
				{@const active = selectedServerId === server.id}
				{@const status = server.configured ? getServerStatus(server, { stale: serversStore.stale }) : null}
				{@const statusLabel = status ? status.label : 'Disconnected'}
				{@const disambiguator = getServerDisambiguator(server, serversStore.servers)}
				<button
					type="button"
					role="option"
					aria-selected={active}
					onclick={() => selectServer(server.id)}
					class={cn(
						'flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg px-3 text-left transition-colors duration-150 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
						isMobile.current ? 'min-h-12 py-2.5' : 'min-h-10 py-2',
						active ? 'bg-accent-soft text-accent-hi' : 'text-fg-primary hover:bg-elevated'
					)}
				>
					<span class="flex min-w-0 items-start gap-2.5">
						<span
							aria-hidden="true"
							data-status={status?.kind ?? 'not-connected'}
							class={cn(
								'mt-1.5 h-2 w-2 shrink-0 rounded-full',
								status?.dotClass ?? 'bg-fg-muted',
								status?.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
							)}
						></span>
						<span class="flex min-w-0 flex-col gap-0.5">
							<span
								class={cn(
									'font-heading text-xs font-semibold break-words',
									active ? 'text-accent-hi' : 'text-fg-primary'
								)}
							>
								{server.name}
								{#if disambiguator}
									<span class="ml-1 font-mono font-normal text-fg-muted">({disambiguator})</span>
								{/if}
							</span>
							<span class="flex flex-wrap items-center gap-1.5 text-xs">
								<span
									class={cn(
										'font-heading font-medium',
										active ? 'text-fg-secondary' : 'text-fg-muted'
									)}
								>
									{server.serverType.toUpperCase()}
								</span>
								<span aria-hidden="true" class={active ? 'text-fg-secondary' : 'text-fg-muted'}>·</span>
								<span
									class={cn(
										'font-medium',
										active ? 'text-fg-secondary' : status ? status.textClass : 'text-fg-muted'
									)}
								>
									{statusLabel}
								</span>
							</span>
						</span>
					</span>
					{#if active}
						<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-accent-hi" />
					{/if}
				</button>
			{/each}
		</div>
	{/if}
{/snippet}

{#if availableServers.length > 1}
	{#if usePicker}
		<div
			role="group"
			aria-label="Filter by media server"
			class={cn(isMobile.current ? 'w-full' : 'inline-flex max-w-full self-start', className)}
		>
			{#if isMobile.current}
				<div class="flex w-full items-center gap-1.5">
					<button
						type="button"
						aria-haspopup="dialog"
						aria-expanded={pickerOpen}
						data-testid="server-filter-trigger"
						onclick={() => (pickerOpen = true)}
						class={cn(
							'flex min-h-11 min-w-0 flex-1 cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 py-2 text-left shadow-xs transition-[border-color,background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							selectedServer
								? 'border-accent/60 bg-accent-soft/75 hover:border-accent'
								: 'border-input-border bg-surface hover:border-accent'
						)}
					>
						{@render triggerBody()}
					</button>
					{#if selectedServer}
						<button
							type="button"
							onclick={() => onchange(null)}
							aria-label="Clear server filter"
							title="Show all servers"
							data-testid="server-filter-clear"
							class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg border border-accent/60 bg-accent-soft/75 text-fg-secondary shadow-xs transition-[border-color,background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-accent hover:text-fg-primary active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
						>
							<X class="h-4 w-4" aria-hidden="true" />
						</button>
					{/if}
				</div>
				<Sheet
					open={pickerOpen}
					onOpenChange={handlePickerOpenChange}
					onOpenChangeComplete={handlePickerOpenChangeComplete}
					title="Filter by Server"
					description="Show all servers or narrow this view to one"
				>
					{@render pickerContent()}
				</Sheet>
			{:else}
				<Popover.Root open={pickerOpen} onOpenChange={handlePickerOpenChange}>
					<Popover.Trigger
						type="button"
						aria-haspopup="listbox"
						aria-expanded={pickerOpen}
						data-testid="server-filter-trigger"
						class={cn(
							'inline-flex min-h-9 min-w-56 max-w-sm cursor-pointer items-center justify-between gap-3 rounded-lg border px-3 py-1.5 text-left shadow-xs transition-[border-color,background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none motion-reduce:transition-none motion-reduce:active:scale-100',
							selectedServer
								? 'border-accent/60 bg-accent-soft/75 hover:border-accent'
								: 'border-border bg-surface hover:border-border-strong'
						)}
					>
						{@render triggerBody()}
					</Popover.Trigger>
					<Popover.Portal>
						<Popover.Content
							side="bottom"
							align="start"
							sideOffset={6}
							collisionPadding={12}
							aria-label="Filter by media server"
							onOpenAutoFocus={focusPickerContent}
							class="miru-popover z-50 w-80 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-2 text-fg-primary shadow-xl outline-none"
						>
							{@render pickerContent()}
						</Popover.Content>
					</Popover.Portal>
				</Popover.Root>
			{/if}
		</div>
	{:else}
		<div
			class={cn(
				'relative inline-flex max-w-full self-start overflow-hidden rounded-lg border border-input-border bg-surface shadow-xs dark:shadow-none',
				className
			)}
		>
			<div
				bind:this={scrollerEl}
				onscroll={updateOverflow}
				role="group"
				aria-label="Filter by media server"
				class="relative flex flex-nowrap items-center gap-0.5 overflow-x-auto p-0.5 sm:flex-wrap sm:overflow-visible"
			>
				{#if indicator}
					<span
						aria-hidden="true"
						data-testid="server-filter-indicator"
						data-animate={animateIndicator ? 'true' : 'false'}
						data-direction={indicatorDirection}
						class="miru-segmented-indicator pointer-events-none absolute rounded-md border border-accent/60 bg-accent-soft"
						style:left={`${indicator.x}px`}
						style:right={`${indicator.right}px`}
						style:top={`${indicator.y}px`}
						style:height={`${indicator.height}px`}
					></span>
				{/if}
				<button
					bind:this={buttons[0]}
					type="button"
					aria-pressed={selectedServerId === null}
					onclick={() => onchange(null)}
					onkeydown={(e) => handleInlineKeydown(e, 0)}
					class={cn(
						'relative z-[1] inline-flex min-h-8 sm:min-h-7 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-md border px-2.5 py-1 font-heading text-xs font-semibold duration-150 ease-[var(--ease-in-out)] active:scale-[0.97] motion-reduce:transition-none motion-reduce:active:scale-100',
						indicator
							? 'transition-[color,scale]'
							: 'transition-[color,background-color,border-color,scale]',
						selectedServerId === null
							? indicator
								? 'border-transparent text-accent-hi'
								: 'border-accent/60 bg-accent-soft text-accent-hi'
							: 'border-transparent text-fg-secondary hover:text-fg-primary'
					)}
				>
					All Servers
				</button>
				{#each availableServers as server, i (server.id)}
					{@const active = selectedServerId === server.id}
					{@const status = server.configured ? getServerStatus(server, { stale: serversStore.stale }) : null}
					{@const displayName = formatDisambiguatedServerName(server, serversStore.servers)}
					<button
						bind:this={buttons[i + 1]}
						type="button"
						aria-pressed={active}
						title={status ? `${displayName}: ${status.label}` : `${displayName}: not connected`}
						onclick={() => onchange(server.id)}
						onkeydown={(e) => handleInlineKeydown(e, i + 1)}
						class={cn(
							'relative z-[1] inline-flex min-h-8 sm:min-h-7 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-md border px-2.5 py-1 font-heading text-xs font-semibold duration-150 ease-[var(--ease-in-out)] active:scale-[0.97] motion-reduce:transition-none motion-reduce:active:scale-100',
							indicator
								? 'transition-[color,scale]'
								: 'transition-[color,background-color,border-color,scale]',
							active
								? indicator
									? 'border-transparent text-accent-hi'
									: 'border-accent/60 bg-accent-soft text-accent-hi'
								: 'border-transparent text-fg-secondary hover:text-fg-primary'
						)}
					>
						<span
							aria-hidden="true"
							data-status={status?.kind ?? 'not-connected'}
							class={cn('h-1.5 w-1.5 rounded-full', status?.dotClass ?? 'bg-fg-muted')}
						></span>
						{@render serverTypeGlyph(server.serverType)}
						<span class="max-w-[220px] truncate">{displayName}</span>
						{#if !server.configured}
							<span class="font-normal text-fg-muted">(Disconnected)</span>
						{:else if status && status.kind !== 'live'}
							<span class={cn('font-medium', status.textClass)}>({status.label})</span>
						{/if}
						<span class="sr-only"> — {status ? status.label : 'Disconnected'}</span>
					</button>
				{/each}
			</div>
			{#if canScrollRight}
				<div
					aria-hidden="true"
					class="pointer-events-none absolute inset-y-0 right-0 z-[2] w-7 bg-gradient-to-l from-surface to-transparent sm:hidden"
				></div>
			{/if}
		</div>
	{/if}
{/if}
