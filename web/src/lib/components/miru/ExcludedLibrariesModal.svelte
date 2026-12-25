<script lang="ts">
	import { untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Layers from '@lucide/svelte/icons/layers';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerLibrariesResponse,
		AdminServerStatusDto,
		UpdateExcludedLibrariesResponse
	} from '$api/types';
	import LibrarySelectionList from '$components/miru/LibrarySelectionList.svelte';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { formatCount, pluralize } from '$lib/format/numbers';

	type Props = {
		open: boolean;
		server: AdminServerStatusDto | null;
		onOpenChange: (open: boolean) => void;
		onOpenChangeComplete?: (open: boolean) => void;
		onSaved: (result: UpdateExcludedLibrariesResponse) => void | Promise<void>;
	};

	let { open = $bindable(), server, onOpenChange, onOpenChangeComplete, onSaved }: Props = $props();

	// Keep the last active server context during the close transition so header/title never flash fallback text.
	let displayServer = $state.raw<AdminServerStatusDto | null>(untrack(() => server));

	$effect.pre(() => {
		if (open) {
			displayServer = server;
		}
	});

	function handleOpenChangeComplete(next: boolean) {
		if (!next && !open) {
			displayServer = server;
		}
		onOpenChangeComplete?.(next);
	}

	let saveError = $state<string | null>(null);
	let submitting = $state(false);
	let confirmDiscard = $state(false);
	let excludedKeys = $state<Set<string>>(new Set());
	let initialExcludedKeys = $state<Set<string>>(new Set());
	let draftServerId: string | null = null;
	let draftHydrated = false;

	const serverLibrariesQuery = createMiruQuery<AdminServerLibrariesResponse>(() => {
		const serverId = open ? server?.id ?? null : null;
		return {
			key: serverId ? queryKeys.adminServerLibraries(serverId) : null,
			enabled: serverId !== null,
			keepPreviousData: (prev, next) => prev === next,
			fallbackError: 'Failed to load server libraries',
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/servers/{id}/libraries', {
						params: { path: { id: serverId! } },
						signal
					})
					.then(unwrap)
		};
	});

	const response = $derived(serverLibrariesQuery.data);
	const loading = $derived(serverLibrariesQuery.loading);
	const loadError = $derived(serverLibrariesQuery.error);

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

	function hydrateDraftFromData(data: AdminServerLibrariesResponse) {
		const initial = new Set(data.libraries.filter((lib) => lib.excluded).map((lib) => lib.sectionKey));
		excludedKeys = new Set(initial);
		initialExcludedKeys = new Set(initial);
		draftHydrated = true;
	}

	$effect(() => {
		const serverId = open ? server?.id ?? null : null;
		const data = serverLibrariesQuery.data;
		untrack(() => {
			if (!serverId) {
				draftServerId = null;
				draftHydrated = false;
				confirmDiscard = false;
				saveError = null;
				return;
			}
			if (serverId !== draftServerId) {
				draftServerId = serverId;
				draftHydrated = false;
				confirmDiscard = false;
				saveError = null;
				excludedKeys = new Set();
				initialExcludedKeys = new Set();
			}
			if (data && data.serverId === serverId && (!draftHydrated || !isDirty)) {
				hydrateDraftFromData(data);
			}
		});
	});

	function handleExcludedKeysChange(next: Set<string>) {
		excludedKeys = next;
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
			serverLibrariesQuery.setData(updated);
			hydrateDraftFromData(updated);
			await onSaved(updated);
			onOpenChange(false);
		} catch (err) {
			saveError = err instanceof MiruApiError ? err.detail : 'Failed to save library monitoring settings';
		} finally {
			submitting = false;
		}
	}
</script>

<Modal
	{open}
	onOpenChange={handleOpenChange}
	onOpenChangeComplete={handleOpenChangeComplete}
	title={displayServer ? `Libraries · ${displayServer.name}` : 'Manage libraries'}
	description="Choose which libraries Miru monitors and syncs. Excluded libraries stop tracking live streams and new plays; existing playback history stays intact."
	size="md"
	busy={submitting}
	onsubmit={handleSubmit}
>
	{#snippet banner()}
		{#if confirmDiscard}
			<div
				transition:modalBanner={{ duration: 200, slideY: 0 }}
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
				transition:modalBanner={{ duration: 200, slideY: 0 }}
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
		<div role="status" aria-busy="true" class="flex flex-col gap-3">
			<span class="sr-only">Loading server libraries…</span>
			<div class="flex items-center justify-between gap-2">
				<Skeleton class="h-3.5 w-24" />
				<Skeleton class="h-7 w-28" />
			</div>
			<div class="overflow-hidden rounded-xl bg-elevated/45 divide-y divide-border/70">
				{#each [0, 1, 2, 3] as idx (idx)}
					<div class="flex items-center justify-between gap-3 px-3.5 py-3">
						<div class="flex items-center gap-3">
							<Skeleton rounded="lg" class="h-8 w-8" />
							<div class="flex flex-col gap-1.5">
								<Skeleton class="h-3.5 w-32" />
								<Skeleton tone="muted" class="h-3 w-24" />
							</div>
						</div>
						<Skeleton rounded="full" class="h-5 w-9" />
					</div>
				{/each}
			</div>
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
							void serverLibrariesQuery.refetch();
						}}
					>
						Retry
					</Button>
				</div>
			{/if}
		</div>
	{:else}
		<LibrarySelectionList
			{libraries}
			{excludedKeys}
			serverName={displayServer?.name ?? null}
			mode="manage"
			disabled={submitting}
			{liveFetchUnavailable}
			onChangeExcludedKeys={handleExcludedKeysChange}
		/>
	{/if}

	{#snippet footer()}
		<span class="text-xs text-fg-muted tabular-nums">
			{#if !loading && !loadError && libraries.length > 0}
				{monitoredCount} monitored · {excludedCount} excluded
			{/if}
		</span>
		<div class="ml-auto flex items-center gap-2">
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
