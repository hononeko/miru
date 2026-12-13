<script lang="ts">
	import { Switch } from 'bits-ui';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Folder from '@lucide/svelte/icons/folder';
	import Image from '@lucide/svelte/icons/image';
	import Layers from '@lucide/svelte/icons/layers';
	import Radio from '@lucide/svelte/icons/radio';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerLibrariesResponse,
		AdminServerLibraryDto,
		AdminServerStatusDto,
		UpdateExcludedLibrariesResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn, formatBytes, formatCount, pluralize } from '$lib/utils';

	type Props = {
		open: boolean;
		server: AdminServerStatusDto | null;
		onOpenChange: (open: boolean) => void;
		onSaved: (result: UpdateExcludedLibrariesResponse) => void | Promise<void>;
	};

	let { open = $bindable(), server, onOpenChange, onSaved }: Props = $props();

	let loading = $state(false);
	let loadError = $state<string | null>(null);
	let saveError = $state<string | null>(null);
	let submitting = $state(false);
	let confirmDiscard = $state(false);
	let response = $state.raw<AdminServerLibrariesResponse | null>(null);
	let excludedKeys = $state<Set<string>>(new Set());
	let initialExcludedKeys = $state<Set<string>>(new Set());
	let requestSeq = 0;

	const libraries = $derived(response?.libraries ?? []);
	const liveFetchUnavailable = $derived(response?.liveFetchUnavailable ?? false);

	const monitoredCount = $derived(libraries.filter((lib) => !excludedKeys.has(lib.sectionKey)).length);
	const excludedCount = $derived(libraries.filter((lib) => excludedKeys.has(lib.sectionKey)).length);

	const isDirty = $derived.by(() => {
		if (excludedKeys.size !== initialExcludedKeys.size) return true;
		for (const key of excludedKeys) {
			if (!initialExcludedKeys.has(key)) return true;
		}
		return false;
	});

	const newlyExcludedLibraries = $derived(
		libraries.filter(
			(lib) => excludedKeys.has(lib.sectionKey) && !initialExcludedKeys.has(lib.sectionKey)
		)
	);

	const activeStreamsImpacted = $derived(
		newlyExcludedLibraries.reduce((sum, lib) => sum + (lib.activeStreamCount ?? 0), 0)
	);

	const degradedBundles = $derived.by(() => {
		const countsByBundle = new Map<string, { name: string; remaining: number }>();
		for (const lib of newlyExcludedLibraries) {
			if (!lib.bundleId || !lib.bundleName || lib.bundleActiveMemberCount == null) continue;
			const existing = countsByBundle.get(lib.bundleId);
			if (existing) {
				existing.remaining = Math.max(0, existing.remaining - 1);
			} else {
				countsByBundle.set(lib.bundleId, {
					name: lib.bundleName,
					remaining: Math.max(0, lib.bundleActiveMemberCount - 1)
				});
			}
		}
		return [...countsByBundle.values()].filter((entry) => entry.remaining < 2);
	});

	const monitoredZeroSizeKeys = $derived(
		libraries
			.filter((lib) => !excludedKeys.has(lib.sectionKey) && lib.synced && lib.totalSizeBytes <= 0)
			.map((lib) => lib.sectionKey)
	);

	function sectionIcon(sectionType: string) {
		switch (sectionType.toLowerCase()) {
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
		switch (sectionType.toLowerCase()) {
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

	async function loadLibraries(serverId: string) {
		const seq = ++requestSeq;
		loading = true;
		loadError = null;
		saveError = null;
		confirmDiscard = false;
		response = null;
		excludedKeys = new Set();
		initialExcludedKeys = new Set();
		try {
			const data = unwrap(
				await api.GET('/api/v1/admin/servers/{id}/libraries', {
					params: { path: { id: serverId } }
				})
			);
			if (seq !== requestSeq) return;
			response = data;
			const initial = new Set(data.libraries.filter((lib) => lib.excluded).map((lib) => lib.sectionKey));
			excludedKeys = new Set(initial);
			initialExcludedKeys = new Set(initial);
		} catch (err) {
			if (seq !== requestSeq) return;
			loadError = err instanceof MiruApiError ? err.detail : 'Failed to load server libraries';
		} finally {
			if (seq === requestSeq) {
				loading = false;
			}
		}
	}

	$effect(() => {
		const serverId = open ? server?.id ?? null : null;
		if (serverId) {
			void loadLibraries(serverId);
		} else {
			requestSeq++;
			confirmDiscard = false;
			saveError = null;
		}
	});

	function setMonitored(sectionKey: string, monitored: boolean) {
		const next = new Set(excludedKeys);
		if (monitored) {
			next.delete(sectionKey);
		} else {
			next.add(sectionKey);
		}
		excludedKeys = next;
		confirmDiscard = false;
		saveError = null;
	}

	function excludeZeroSizeLibraries() {
		if (monitoredZeroSizeKeys.length === 0) return;
		const next = new Set(excludedKeys);
		for (const key of monitoredZeroSizeKeys) {
			next.add(key);
		}
		excludedKeys = next;
		confirmDiscard = false;
		saveError = null;
	}

	function monitorAllLibraries() {
		if (excludedKeys.size === 0) return;
		excludedKeys = new Set();
		confirmDiscard = false;
		saveError = null;
	}

	function handleOpenChange(next: boolean) {
		if (submitting) return;
		if (!next && isDirty && !confirmDiscard) {
			confirmDiscard = true;
			return;
		}
		confirmDiscard = false;
		onOpenChange(next);
	}

	function discardAndClose() {
		confirmDiscard = false;
		onOpenChange(false);
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		const serverId = server?.id;
		if (!serverId || submitting || loading) return;
		if (!isDirty) {
			onOpenChange(false);
			return;
		}
		submitting = true;
		saveError = null;
		confirmDiscard = false;
		try {
			const updated = unwrap(
				await api.PUT('/api/v1/admin/servers/{id}/excluded-libraries', {
					params: { path: { id: serverId } },
					body: {
						excludedSectionKeys: [...excludedKeys]
					}
				})
			);
			const syncedExcluded = new Set(
				updated.libraries.filter((lib) => lib.excluded).map((lib) => lib.sectionKey)
			);
			response = updated;
			excludedKeys = new Set(syncedExcluded);
			initialExcludedKeys = new Set(syncedExcluded);
			await onSaved(updated);
			onOpenChange(false);
		} catch (err) {
			saveError = err instanceof MiruApiError ? err.detail : 'Failed to save library monitoring settings';
		} finally {
			submitting = false;
		}
	}

	function libraryMetaSummary(lib: AdminServerLibraryDto): string {
		const parts: string[] = [];
		if (lib.itemCount > 0 || lib.synced) {
			parts.push(`${lib.itemCount.toLocaleString()} ${sectionUnit(lib.sectionType, lib.itemCount)}`);
		}
		if (lib.totalSizeBytes > 0) {
			parts.push(formatBytes(lib.totalSizeBytes));
		} else if (!lib.synced) {
			parts.push('Not synced yet');
		} else {
			parts.push('0 B');
		}
		return parts.join(' · ');
	}
</script>

<Modal
	{open}
	onOpenChange={handleOpenChange}
	title={server ? `Libraries · ${server.name}` : 'Manage libraries'}
	description="Choose which libraries Miru monitors and syncs. Excluded libraries stop tracking live streams and new plays; existing playback history stays intact."
	size="md"
	busy={submitting}
	onsubmit={handleSubmit}
>
	{#snippet banner()}
		{#if confirmDiscard}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs"
			>
				<span class="font-medium text-fg-primary">Discard unsaved library monitoring changes?</span>
				<div class="flex items-center gap-2">
					<Button variant="outline" size="sm" onclick={() => (confirmDiscard = false)}>
						Keep editing
					</Button>
					<Button variant="destructive" size="sm" onclick={discardAndClose}>
						Discard
					</Button>
				</div>
			</div>
		{/if}
		{#if saveError}
			<div
				role="alert"
				class="border-b border-danger/40 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{saveError}
			</div>
		{/if}
		{#if activeStreamsImpacted > 0}
			<div
				role="status"
				class="flex items-start gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<span>
					{formatCount(activeStreamsImpacted, 'active stream', 'active streams')} in newly excluded
					{pluralize(newlyExcludedLibraries.length, 'library', 'libraries')} will stop tracking immediately without saving to history.
				</span>
			</div>
		{/if}
		{#if degradedBundles.length > 0}
			<div
				role="status"
				class="flex items-start gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs text-fg-secondary"
			>
				<Layers class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<span>
					{#if degradedBundles.length === 1}
						Part of '{degradedBundles[0].name}' bundle — excluding leaves {formatCount(degradedBundles[0].remaining, 'active server', 'active servers')} and falls back to standalone view.
					{:else}
						Excluding these libraries leaves {degradedBundles.length} bundles with fewer than 2 active servers, falling back to standalone view.
					{/if}
				</span>
			</div>
		{/if}
		{#if !loading && liveFetchUnavailable && libraries.length > 0}
			<div
				role="status"
				class="border-b border-border bg-elevated/70 px-5 py-2 text-xs text-fg-secondary"
			>
				Server unreachable — showing last synced libraries.
			</div>
		{/if}
	{/snippet}

	{#if loading}
		<div role="status" class="flex flex-col divide-y divide-border">
			<span class="sr-only">Loading server libraries…</span>
			{#each [0, 1, 2, 3] as idx (idx)}
				<div class="flex items-center justify-between gap-3 py-3">
					<div class="flex items-center gap-2.5">
						<div class="h-8 w-8 animate-pulse rounded-lg bg-subtle"></div>
						<div class="flex flex-col gap-1.5">
							<div class="h-3.5 w-32 animate-pulse rounded bg-subtle"></div>
							<div class="h-3 w-24 animate-pulse rounded bg-subtle"></div>
						</div>
					</div>
					<div class="h-5 w-9 animate-pulse rounded-full bg-subtle"></div>
				</div>
			{/each}
		</div>
	{:else if loadError}
		<div role="alert" class="rounded-lg border border-danger/40 bg-danger-soft px-4 py-3 text-xs text-danger">
			<p>{loadError}</p>
			{#if server?.id}
				<div class="mt-2.5">
					<Button
						variant="outline"
						size="sm"
						onclick={() => {
							if (server?.id) void loadLibraries(server.id);
						}}
					>
						Retry
					</Button>
				</div>
			{/if}
		</div>
	{:else if libraries.length === 0}
		<EmptyState
			compact
			title="No libraries found"
			description={liveFetchUnavailable
				? 'This server is unreachable and has no synced libraries cached yet.'
				: 'No library sections were returned by this server.'}
		/>
	{:else}
		<div class="flex flex-col gap-3">
			{#if monitoredZeroSizeKeys.length > 0 || excludedCount > 0}
				<div class="flex flex-wrap items-center justify-end gap-2">
					{#if monitoredZeroSizeKeys.length > 0}
						<Button variant="outline" size="sm" onclick={excludeZeroSizeLibraries}>
							Exclude 0 B ({monitoredZeroSizeKeys.length})
						</Button>
					{/if}
					{#if excludedCount > 0}
						<Button variant="ghost" size="sm" onclick={monitorAllLibraries}>
							Monitor all
						</Button>
					{/if}
				</div>
			{/if}

			<div class="divide-y divide-border border-y border-border">
				{#each libraries as lib (lib.sectionKey)}
					{@const Icon = sectionIcon(lib.sectionType)}
					{@const monitored = !excludedKeys.has(lib.sectionKey)}
					{@const switchId = `monitor-library-${lib.sectionKey}`}
					<div
						data-testid="excluded-library-row"
						data-section-key={lib.sectionKey}
						class={cn(
							'flex items-center justify-between gap-3 py-3 transition-opacity duration-150',
							!monitored && 'opacity-75'
						)}
					>
						<div class="flex min-w-0 flex-1 items-center gap-2.5">
							<div
								class={cn(
									'flex h-8 w-8 shrink-0 items-center justify-center rounded-lg',
									monitored ? 'bg-elevated text-fg-secondary' : 'bg-subtle text-fg-muted'
								)}
								aria-hidden="true"
							>
								<Icon class="h-4 w-4" />
							</div>
							<div class="min-w-0 flex-1">
								<div class="flex flex-wrap items-center gap-1.5">
									<label
										for={switchId}
										class="cursor-pointer truncate font-heading text-sm font-semibold text-fg-primary"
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
									{#if lib.activeStreamCount > 0}
										<Tag tone="warning" mono>
											<span class="inline-flex items-center gap-1">
												<Radio class="h-3 w-3" aria-hidden="true" />
												{formatCount(lib.activeStreamCount, 'live stream', 'live streams')}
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
							aria-label={`Monitor ${lib.title} on ${server?.name ?? 'server'}`}
							disabled={submitting}
							class={cn(
								'relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 [-webkit-tap-highlight-color:transparent]',
								monitored ? 'border-switch-on bg-switch-on' : 'border-border-strong bg-subtle'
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
		</div>
	{/if}

	{#snippet footer()}
		<span class="font-mono text-xs text-fg-muted tabular-nums">
			{#if !loading && !loadError && libraries.length > 0}
				{monitoredCount} monitored · {excludedCount} excluded
			{/if}
		</span>
		<div class="flex items-center gap-2">
			<Button variant="outline" size="md" disabled={submitting} onclick={() => handleOpenChange(false)}>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="primary"
				size="md"
				disabled={loading || Boolean(loadError) || submitting || !isDirty}
			>
				{submitting ? 'Saving…' : 'Save changes'}
			</Button>
		</div>
	{/snippet}
</Modal>
