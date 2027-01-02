<script lang="ts">
	import { tick } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Search from '@lucide/svelte/icons/search';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import type { WebhookEventType } from '$api/types';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import {
		CONFIGURABLE_EVENT_KEYS,
		WEBHOOK_EVENT_GROUPS,
		WEBHOOK_PRESETS,
		digitsOnly,
		preventNonDigitKeydown,
		preventNonDigitPaste,
		type EventGroup,
		type EventMeta,
		type WebhookPreset
	} from './webhookCatalog';

	export type EventPickerInvalidField =
		| 'concurrent'
		| 'bufferingSpikes'
		| 'bufferingWindow'
		| 'bandwidth'
		| 'staleMediaDays'
		| null;

	type Props = {
		selectedEvents: WebhookEventType[];
		legacyPreservedEvents?: ReadonlyArray<WebhookEventType>;
		transcode4kOnly: boolean;
		transcodeSwOnly: boolean;
		concurrentThreshold: string;
		bufferingThreshold: string;
		bufferingWindowSeconds: string;
		bandwidthThresholdMbps: string;
		bandwidthWanOnly: boolean;
		staleMediaUnwatchedDays?: string;
		initialCategory?: 'all' | 'selected' | string;
		showPresets?: boolean;
		invalidField?: EventPickerInvalidField;
		class?: string;
	};

	let {
		selectedEvents = $bindable<WebhookEventType[]>([]),
		legacyPreservedEvents = undefined,
		transcode4kOnly = $bindable(false),
		transcodeSwOnly = $bindable(false),
		concurrentThreshold = $bindable('3'),
		bufferingThreshold = $bindable('3'),
		bufferingWindowSeconds = $bindable('120'),
		bandwidthThresholdMbps = $bindable('50'),
		bandwidthWanOnly = $bindable(true),
		staleMediaUnwatchedDays = $bindable('180'),
		initialCategory = 'all',
		showPresets = false,
		invalidField = null,
		class: className = ''
	}: Props = $props();

	let activeCategory = $state<'all' | 'selected' | string>('all');
	let selectedViewSnapshot = $state<ReadonlySet<WebhookEventType>>(new Set());
	let searchQuery = $state('');
	let listScrollEl: HTMLDivElement | undefined = $state();
	let railScrollEl: HTMLElement | undefined = $state();
	let concurrentInputEl: HTMLInputElement | undefined = $state();
	let bufferingSpikesInputEl: HTMLInputElement | undefined = $state();
	let bufferingWindowInputEl: HTMLInputElement | undefined = $state();
	let bandwidthInputEl: HTMLInputElement | undefined = $state();
	let staleMediaDaysInputEl: HTMLInputElement | undefined = $state();

	let initialized = false;
	let standaloneInitialEvents = $state.raw<ReadonlyArray<WebhookEventType>>([]);
	$effect(() => {
		if (!initialized) {
			initialized = true;
			activeCategory = initialCategory;
			if (initialCategory === 'selected') {
				selectedViewSnapshot = new Set(selectedEvents);
			}
			if (legacyPreservedEvents === undefined && capabilitiesStore.loaded) {
				standaloneInitialEvents = [...selectedEvents];
			}
		}
	});

	const selectedSet = $derived(new Set(selectedEvents));
	const effectiveLegacyPreserved = $derived(
		legacyPreservedEvents ?? standaloneInitialEvents
	);
	const legacyPreservedSet = $derived(new Set(effectiveLegacyPreserved));
	const mediaRequestsFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.mediaRequestsEnabled
	);
	const reportedIssuesFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.reportedIssuesEnabled
	);

	function isGroupFeatureEnabled(groupId: string): boolean {
		if (groupId === 'requests') return mediaRequestsFeatureEnabled;
		if (groupId === 'issues') return reportedIssuesFeatureEnabled;
		return true;
	}

	const availableEventGroups = $derived.by<ReadonlyArray<EventGroup>>(() => {
		const groups: EventGroup[] = [];
		for (const group of WEBHOOK_EVENT_GROUPS) {
			if (isGroupFeatureEnabled(group.id)) {
				groups.push(group);
			} else {
				// Anchor disabled-feature visibility to persisted legacy subscriptions (or initial
				// selections when mounted standalone) so unchecking before save never removes focus
				// or breaks tab switching, while preventing Create mode from leaking disabled rows.
				const legacyVisible = group.events.filter(
					(ev) => legacyPreservedSet.has(ev.key) || selectedSet.has(ev.key)
				);
				if (legacyVisible.length > 0) {
					groups.push({ ...group, events: legacyVisible });
				}
			}
		}
		return groups;
	});

	// Keep activeCategory valid when a disabled group disappears, and prune any Create-mode
	// selections that became disabled once capabilities resolve.
	$effect(() => {
		if (
			activeCategory !== 'all' &&
			activeCategory !== 'selected' &&
			!availableEventGroups.some((group) => group.id === activeCategory)
		) {
			activeCategory = 'all';
		}
	});

	$effect(() => {
		if (!capabilitiesStore.loaded || effectiveLegacyPreserved.length > 0) return;
		const allowedKeys = new Set(
			WEBHOOK_EVENT_GROUPS.filter((group) => isGroupFeatureEnabled(group.id)).flatMap((group) =>
				group.events.map((ev) => ev.key)
			)
		);
		if (selectedEvents.some((ev) => !allowedKeys.has(ev))) {
			selectedEvents = selectedEvents.filter((ev) => allowedKeys.has(ev));
		}
	});

	const availableWebhookEvents = $derived<ReadonlyArray<EventMeta>>(
		availableEventGroups.flatMap((group) => group.events)
	);

	function selectCategory(next: 'all' | 'selected' | string) {
		if (next === 'selected') {
			selectedViewSnapshot = new Set(selectedEvents);
		}
		activeCategory = next;
	}

	function isPresetActive(preset: WebhookPreset): boolean {
		return preset.events.length > 0 && preset.events.every((key) => selectedSet.has(key));
	}

	function togglePreset(preset: WebhookPreset) {
		if (isPresetActive(preset)) {
			const toRemove = new Set(preset.events);
			selectedEvents = selectedEvents.filter((item) => !toRemove.has(item));
		} else {
			const merged = new Set([...selectedEvents, ...preset.events]);
			selectedEvents = Array.from(merged);
		}
	}

	export async function revealInvalidField(field: NonNullable<EventPickerInvalidField>) {
		searchQuery = '';
		selectCategory(field === 'staleMediaDays' ? 'library' : 'streams');
		await tick();
		const targetEl =
			field === 'concurrent'
				? concurrentInputEl
				: field === 'bufferingSpikes'
					? bufferingSpikesInputEl
					: field === 'bufferingWindow'
						? bufferingWindowInputEl
						: field === 'staleMediaDays'
							? staleMediaDaysInputEl
							: bandwidthInputEl;
		targetEl?.focus();
		targetEl?.scrollIntoView?.({ block: 'nearest' });
	}

	const categoryEvents = $derived.by<ReadonlyArray<EventMeta>>(() => {
		if (activeCategory === 'all') return availableWebhookEvents;
		if (activeCategory === 'selected') {
			return availableWebhookEvents.filter(
				(ev) => selectedViewSnapshot.has(ev.key) || selectedSet.has(ev.key)
			);
		}
		const group = availableEventGroups.find((g) => g.id === activeCategory);
		return group ? group.events : availableWebhookEvents;
	});

	const visibleEvents = $derived.by<ReadonlyArray<EventMeta>>(() => {
		const q = searchQuery.trim().toLowerCase();
		if (!q) return categoryEvents;
		return categoryEvents.filter(
			(ev) =>
				ev.label.toLowerCase().includes(q) ||
				ev.key.toLowerCase().includes(q) ||
				ev.description.toLowerCase().includes(q)
		);
	});

	const showGroupedAll = $derived(activeCategory === 'all' && !searchQuery.trim());

	const allVisibleSelected = $derived(
		visibleEvents.length > 0 && visibleEvents.every((ev) => selectedSet.has(ev.key))
	);

	function toggleEvent(key: WebhookEventType) {
		if (selectedSet.has(key)) {
			selectedEvents = selectedEvents.filter((item) => item !== key);
		} else {
			selectedEvents = [...selectedEvents, key];
		}
	}

	function toggleAllVisible() {
		const keys = visibleEvents.map((ev) => ev.key);
		if (keys.length === 0) return;
		if (allVisibleSelected) {
			const toRemove = new Set(keys);
			selectedEvents = selectedEvents.filter((item) => !toRemove.has(item));
		} else {
			const merged = new Set([...selectedEvents, ...keys]);
			selectedEvents = Array.from(merged);
		}
	}

	function countInGroup(groupId: string): number {
		const group = availableEventGroups.find((g) => g.id === groupId);
		if (!group) return 0;
		return group.events.filter((ev) => selectedSet.has(ev.key)).length;
	}
</script>

{#snippet eventRow(ev: EventMeta)}
	{@const checked = selectedSet.has(ev.key)}
	{@const isConfigurable = CONFIGURABLE_EVENT_KEYS.has(ev.key)}
	<div
		class={cn(
			'transition-[background-color,opacity] duration-150',
			checked
				? 'bg-elevated/35'
				: activeCategory === 'selected'
					? 'opacity-70 hover:bg-elevated/25 hover:opacity-90'
					: 'hover:bg-elevated/25'
		)}
	>
		<label class="flex cursor-pointer items-start gap-3 px-3.5 py-2.5">
			<Checkbox {checked} onCheckedChange={() => toggleEvent(ev.key)} />
			<div class="min-w-0 flex-1">
				<div class="flex flex-wrap items-center gap-x-2 gap-y-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						{ev.label}
					</span>
					<span class="font-mono text-xs text-fg-muted">{ev.key}</span>
					{#if isConfigurable && !checked}
						<span
							class="inline-flex items-center gap-1 rounded-md bg-elevated px-1.5 py-0.5 font-heading text-xs text-fg-muted"
						>
							<SlidersHorizontal aria-hidden="true" class="h-3 w-3" />
							Configurable
						</span>
					{/if}
				</div>
				<p class="mt-0.5 text-xs text-fg-secondary text-pretty">{ev.description}</p>
			</div>
		</label>

		{#if isConfigurable}
			<div use:smoothResize={{ duration: 200 }}>
				{#if checked}
					<div class="px-3.5 pb-2.5">
						<div class="animate-panel-in ml-7 rounded-lg bg-elevated px-3 py-2 text-xs">
							{#if ev.key === 'transcode.started'}
								<div class="flex flex-col gap-0.5 sm:flex-row sm:flex-wrap sm:items-center sm:gap-x-5">
									<label
										class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1.5 text-xs text-fg-primary md:min-h-8"
									>
										<Checkbox bind:checked={transcode4kOnly} />
										<span class="font-heading font-semibold">4K Video Transcodes Only</span>
									</label>
									<label
										class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1.5 text-xs text-fg-primary md:min-h-8"
									>
										<Checkbox bind:checked={transcodeSwOnly} />
										<span class="font-heading font-semibold">Software Transcodes Only</span>
									</label>
								</div>
								<p class="mt-1 text-xs text-fg-muted text-pretty">
									Leave both unchecked to fire on every video transcode.
								</p>
							{:else if ev.key === 'stream.concurrent_limit'}
								<div class="flex flex-wrap items-center gap-2 py-1">
									<label class="flex flex-wrap items-center gap-2 text-xs text-fg-primary">
										<span class="font-heading font-semibold">Concurrent Limit</span>
										<span class="text-fg-muted">Trigger when more than</span>
										<input
											bind:this={concurrentInputEl}
											type="text"
											inputmode="numeric"
											autocomplete="off"
											spellcheck={false}
											maxlength={2}
											required
											aria-invalid={invalidField === 'concurrent' ? 'true' : undefined}
											aria-describedby={invalidField === 'concurrent' ? 'webhook-form-error' : undefined}
											value={concurrentThreshold}
											onkeydown={preventNonDigitKeydown}
											onpaste={preventNonDigitPaste}
											oninput={(e) => {
												const clean = digitsOnly(e.currentTarget.value);
												concurrentThreshold = clean;
												e.currentTarget.value = clean;
											}}
											class={cn(
												'h-9 w-20 rounded-lg border bg-canvas px-2.5 py-1 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-8',
												invalidField === 'concurrent' ? 'border-danger' : 'border-input-border'
											)}
										/>
										<span class="text-fg-muted">simultaneous streams</span>
										<span class="font-mono text-xs text-fg-muted tabular-nums">(2–50)</span>
									</label>
								</div>
							{:else if ev.key === 'stream.buffering_spike'}
								<div class="flex flex-wrap items-center gap-x-4 gap-y-2 py-1">
									<label class="flex items-center gap-2 text-xs text-fg-primary">
										<span class="font-heading font-semibold">Buffering Spikes</span>
										<input
											bind:this={bufferingSpikesInputEl}
											type="text"
											inputmode="numeric"
											autocomplete="off"
											spellcheck={false}
											maxlength={2}
											required
											aria-invalid={invalidField === 'bufferingSpikes' ? 'true' : undefined}
											aria-describedby={invalidField === 'bufferingSpikes' ? 'webhook-form-error' : undefined}
											value={bufferingThreshold}
											onkeydown={preventNonDigitKeydown}
											onpaste={preventNonDigitPaste}
											oninput={(e) => {
												const clean = digitsOnly(e.currentTarget.value);
												bufferingThreshold = clean;
												e.currentTarget.value = clean;
											}}
											class={cn(
												'h-9 w-20 rounded-lg border bg-canvas px-2.5 py-1 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-8',
												invalidField === 'bufferingSpikes' ? 'border-danger' : 'border-input-border'
											)}
										/>
										<span class="font-mono text-xs text-fg-muted tabular-nums">(2–20)</span>
									</label>
									<label class="flex items-center gap-2 text-xs text-fg-primary">
										<span class="font-heading font-semibold">Buffering Window (sec)</span>
										<input
											bind:this={bufferingWindowInputEl}
											type="text"
											inputmode="numeric"
											autocomplete="off"
											spellcheck={false}
											maxlength={4}
											required
											aria-invalid={invalidField === 'bufferingWindow' ? 'true' : undefined}
											aria-describedby={invalidField === 'bufferingWindow' ? 'webhook-form-error' : undefined}
											value={bufferingWindowSeconds}
											onkeydown={preventNonDigitKeydown}
											onpaste={preventNonDigitPaste}
											oninput={(e) => {
												const clean = digitsOnly(e.currentTarget.value);
												bufferingWindowSeconds = clean;
												e.currentTarget.value = clean;
											}}
											class={cn(
												'h-9 w-24 rounded-lg border bg-canvas px-2.5 py-1 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-8',
												invalidField === 'bufferingWindow' ? 'border-danger' : 'border-input-border'
											)}
										/>
										<span class="font-mono text-xs text-fg-muted tabular-nums">(10–3600)</span>
									</label>
								</div>
							{:else if ev.key === 'bandwidth.threshold'}
								<div class="flex flex-wrap items-center gap-x-4 gap-y-2 py-1">
									<label class="flex items-center gap-2 text-xs text-fg-primary">
										<span class="font-heading font-semibold">Bandwidth Limit (Mbps)</span>
										<input
											bind:this={bandwidthInputEl}
											type="text"
											inputmode="numeric"
											autocomplete="off"
											spellcheck={false}
											maxlength={5}
											required
											aria-invalid={invalidField === 'bandwidth' ? 'true' : undefined}
											aria-describedby={invalidField === 'bandwidth' ? 'webhook-form-error' : undefined}
											value={bandwidthThresholdMbps}
											onkeydown={preventNonDigitKeydown}
											onpaste={preventNonDigitPaste}
											oninput={(e) => {
												const clean = digitsOnly(e.currentTarget.value);
												bandwidthThresholdMbps = clean;
												e.currentTarget.value = clean;
											}}
											class={cn(
												'h-9 w-24 rounded-lg border bg-canvas px-2.5 py-1 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-8',
												invalidField === 'bandwidth' ? 'border-danger' : 'border-input-border'
											)}
										/>
										<span class="font-mono text-xs text-fg-muted tabular-nums">(1–10000)</span>
									</label>
									<label
										class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1.5 text-xs text-fg-primary md:min-h-8"
									>
										<Checkbox bind:checked={bandwidthWanOnly} />
										<span class="font-heading font-semibold">WAN Only</span>
									</label>
								</div>
							{:else if ev.key === 'library.stale_media_detected'}
								<div class="flex flex-wrap items-center gap-2 py-1">
									<label class="flex flex-wrap items-center gap-2 text-xs text-fg-primary">
										<span class="font-heading font-semibold">Unwatched Threshold (days)</span>
										<span class="text-fg-muted">Flag items unwatched for at least</span>
										<input
											bind:this={staleMediaDaysInputEl}
											type="text"
											inputmode="numeric"
											autocomplete="off"
											spellcheck={false}
											maxlength={4}
											required
											aria-invalid={invalidField === 'staleMediaDays' ? 'true' : undefined}
											aria-describedby={invalidField === 'staleMediaDays' ? 'webhook-form-error' : undefined}
											value={staleMediaUnwatchedDays}
											onkeydown={preventNonDigitKeydown}
											onpaste={preventNonDigitPaste}
											oninput={(e) => {
												const clean = digitsOnly(e.currentTarget.value);
												staleMediaUnwatchedDays = clean;
												e.currentTarget.value = clean;
											}}
											class={cn(
												'h-9 w-24 rounded-lg border bg-canvas px-2.5 py-1 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-8',
												invalidField === 'staleMediaDays' ? 'border-danger' : 'border-input-border'
											)}
										/>
										<span class="text-fg-muted">days</span>
										<span class="font-mono text-xs text-fg-muted tabular-nums">(1–3650)</span>
									</label>
								</div>
								<p class="mt-1 text-xs text-fg-muted text-pretty">
									Emits one digest per library (top 50 heaviest items). Enable <span class="font-semibold text-fg-secondary">Library Hygiene Alerts</span> in <span class="font-semibold text-fg-secondary">Admin → Tasks</span> to schedule automatic runs.
								</p>
							{/if}
						</div>
					</div>
				{/if}
			</div>
		{/if}
	</div>
{/snippet}

<div class={cn('flex min-h-0 flex-1 flex-col gap-2.5', className)}>
	{#if showPresets}
		<div class="flex shrink-0 flex-wrap items-center gap-1.5">
			<span class="mr-1 font-heading text-xs font-semibold text-fg-secondary">Quick pick:</span>
			{#each WEBHOOK_PRESETS as preset (preset.id)}
				{@const active = isPresetActive(preset)}
				<button
					type="button"
					aria-pressed={active}
					title={preset.description}
					onclick={() => togglePreset(preset)}
					class={cn(
						'inline-flex min-h-9 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:min-h-8',
						active
							? 'border-focus-ring bg-elevated text-fg-primary'
							: 'border-border bg-surface text-fg-secondary hover:bg-elevated/60 hover:text-fg-primary'
					)}
				>
					{#if active}
						<Check aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-accent-hi" />
					{/if}
					<span>{preset.label}</span>
					<span
						class={cn(
							'font-mono text-xs tabular-nums',
							active ? 'text-accent-hi' : 'text-fg-muted'
						)}
					>
						{preset.events.length}
					</span>
				</button>
			{/each}
		</div>
	{/if}

	<div
		class="flex min-h-0 flex-1 flex-col overflow-hidden rounded-xl border border-border bg-surface md:flex-row"
	>
		<!-- Mobile category strip (unified nav semantics + 44px touch targets) -->
		<nav
			aria-label="Webhook event categories"
			class="miru-no-scrollbar miru-scroll-fade-x flex shrink-0 items-center gap-1.5 overflow-x-auto border-b border-border bg-elevated/50 px-3 py-2 md:hidden"
		>
			<button
				type="button"
				aria-current={activeCategory === 'all' ? 'true' : undefined}
				onclick={() => selectCategory('all')}
				class={cn(
					'inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg px-3 py-1.5 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
					activeCategory === 'all'
						? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
						: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
				)}
			>
				<span>All</span>
				<span class="font-mono text-xs tabular-nums text-fg-muted">
					{availableWebhookEvents.length}
				</span>
			</button>

			<button
				type="button"
				aria-current={activeCategory === 'selected' ? 'true' : undefined}
				onclick={() => selectCategory('selected')}
				class={cn(
					'inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg px-3 py-1.5 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
					activeCategory === 'selected'
						? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
						: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
				)}
			>
				<span>Selected</span>
				<span
					class={cn(
						'font-mono text-xs tabular-nums',
						selectedEvents.length > 0 ? 'text-accent-hi' : 'text-fg-muted'
					)}
				>
					{selectedEvents.length}
				</span>
			</button>

			{#each availableEventGroups as group (group.id)}
				{@const count = countInGroup(group.id)}
				<button
					type="button"
					aria-current={activeCategory === group.id ? 'true' : undefined}
					onclick={() => selectCategory(group.id)}
					class={cn(
						'inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg px-3 py-1.5 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						activeCategory === group.id
							? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
							: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
					)}
				>
					<span>{group.label}</span>
					<span
						class={cn(
							'font-mono text-xs tabular-nums',
							count > 0 ? 'text-accent-hi' : 'text-fg-muted'
						)}
					>
						{count}/{group.events.length}
					</span>
				</button>
			{/each}
		</nav>

		<!-- Desktop left category rail -->
		<div class="relative hidden w-[240px] shrink-0 flex-col border-r border-border bg-elevated/45 md:flex">
			<nav
				bind:this={railScrollEl}
				aria-label="Webhook event categories"
				class="miru-overlay-scroll flex min-h-0 flex-1 flex-col gap-0.5 overflow-y-auto p-2"
			>
				<button
					type="button"
					aria-current={activeCategory === 'all' ? 'true' : undefined}
					onclick={() => selectCategory('all')}
					class={cn(
						'flex min-h-9 w-full cursor-pointer items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						activeCategory === 'all'
							? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
							: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
					)}
				>
					<span class="truncate">All Events</span>
					<span class="font-mono text-xs tabular-nums text-fg-muted">
						{availableWebhookEvents.length}
					</span>
				</button>

				<button
					type="button"
					aria-current={activeCategory === 'selected' ? 'true' : undefined}
					onclick={() => selectCategory('selected')}
					class={cn(
						'flex min-h-9 w-full cursor-pointer items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						activeCategory === 'selected'
							? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
							: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
					)}
				>
					<span class="truncate">Selected</span>
					<span
						class={cn(
							'shrink-0 font-mono text-xs tabular-nums',
							selectedEvents.length > 0 ? 'text-accent-hi' : 'text-fg-muted'
						)}
					>
						{selectedEvents.length}
					</span>
				</button>

				<div class="my-1.5 border-t border-border"></div>

				{#each availableEventGroups as group (group.id)}
					{@const count = countInGroup(group.id)}
					<button
						type="button"
						aria-current={activeCategory === group.id ? 'true' : undefined}
						onclick={() => selectCategory(group.id)}
						class={cn(
							'flex min-h-9 w-full cursor-pointer items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							activeCategory === group.id
								? 'bg-surface text-fg-primary shadow-xs ring-1 ring-border-strong'
								: 'text-fg-secondary hover:bg-surface/60 hover:text-fg-primary'
						)}
					>
						<span class="truncate">{group.label}</span>
						<span
							class={cn(
								'shrink-0 font-mono text-xs tabular-nums',
								count > 0 ? 'text-accent-hi' : 'text-fg-muted'
							)}
						>
							{count}/{group.events.length}
						</span>
					</button>
				{/each}
			</nav>
			<OverlayScrollbar target={railScrollEl} />
		</div>

		<!-- Right event list pane -->
		<div class="flex min-h-0 min-w-0 flex-1 flex-col">
			<div class="flex shrink-0 items-center gap-2 border-b border-border px-3 py-2">
				<div class="relative min-w-0 flex-1">
					<Search
						aria-hidden="true"
						class="pointer-events-none absolute top-1/2 left-2.5 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
					/>
					<input
						type="search"
						aria-label="Search webhook events"
						placeholder="Filter events…"
						bind:value={searchQuery}
						onkeydown={(e) => {
							if (e.key === 'Enter') e.preventDefault();
						}}
						class="h-11 w-full rounded-lg border border-input-border bg-canvas pr-9 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-9"
					/>
					{#if searchQuery}
						<button
							type="button"
							aria-label="Clear event search"
							onclick={() => (searchQuery = '')}
							class="absolute top-1/2 right-1 inline-flex h-9 w-9 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-focus-ring md:h-7 md:w-7"
						>
							<X class="h-3.5 w-3.5" />
						</button>
					{/if}
				</div>

				{#if visibleEvents.length > 0}
					<button
						type="button"
						onclick={toggleAllVisible}
						class="inline-flex min-h-11 shrink-0 cursor-pointer items-center rounded-lg px-2.5 font-heading text-xs font-semibold text-accent-hi hover:bg-elevated hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:min-h-8 md:px-2"
					>
						{allVisibleSelected ? 'Clear shown' : 'Select all'}
					</button>
				{/if}
			</div>

			<p class="sr-only" aria-live="polite">
				{#if searchQuery.trim()}
					{visibleEvents.length} {visibleEvents.length === 1 ? 'event' : 'events'} matching {searchQuery.trim()}
				{/if}
			</p>

			<div class="relative flex min-h-0 flex-1 flex-col">
				<div
					bind:this={listScrollEl}
					class="miru-overlay-scroll min-h-0 flex-1 overflow-y-auto divide-y divide-border"
				>
					{#if visibleEvents.length === 0}
						<div class="flex flex-col items-center justify-center gap-2 px-4 py-10 text-center">
							{#if searchQuery.trim()}
								<p class="font-heading text-xs font-semibold text-fg-primary">
									No events match “{searchQuery.trim()}”
								</p>
								<button
									type="button"
									onclick={() => (searchQuery = '')}
									class="inline-flex min-h-11 cursor-pointer items-center px-3 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:min-h-8"
								>
									Clear search
								</button>
							{:else if activeCategory === 'selected'}
								<p class="font-heading text-xs font-semibold text-fg-primary">
									No events selected yet
								</p>
								<p class="text-xs text-fg-muted">
									Choose events from any category or use Quick pick above.
								</p>
								<button
									type="button"
									onclick={() => selectCategory('all')}
									class="inline-flex min-h-11 cursor-pointer items-center px-3 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:min-h-8"
								>
									Browse all events
								</button>
							{/if}
						</div>
					{:else if showGroupedAll}
						{#each availableEventGroups as group (group.id)}
							<div
								class="bg-elevated/60 px-3.5 py-1.5 font-heading text-xs font-semibold text-fg-secondary"
							>
								{group.label}
							</div>
							{#each group.events as ev (ev.key)}
								{@render eventRow(ev)}
							{/each}
						{/each}
					{:else}
						{#each visibleEvents as ev (ev.key)}
							{@render eventRow(ev)}
						{/each}
					{/if}
				</div>
				<OverlayScrollbar target={listScrollEl} />
			</div>
		</div>
	</div>
</div>
