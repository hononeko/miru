<script lang="ts">
	import { untrack } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Folder from '@lucide/svelte/icons/folder';
	import Image from '@lucide/svelte/icons/image';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminLibraryBundleDto,
		AdminServerLibraryDto,
		AdminServerStatusDto,
		LibraryBundleMemberRequest,
		LibraryBundleSuggestionDto
	} from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner } from '$lib/motion';
	import { cn, formatBytes, pluralize } from '$lib/utils';

	type Props = {
		open: boolean;
		servers: AdminServerStatusDto[];
		editingBundle?: AdminLibraryBundleDto | null;
		prefillSuggestion?: LibraryBundleSuggestionDto | null;
		onOpenChange: (open: boolean) => void;
		onOpenChangeComplete?: (open: boolean) => void;
		onSaved: (bundle: AdminLibraryBundleDto, mode: 'create' | 'edit') => void | Promise<void>;
	};

	type ServerSectionGroup = {
		serverId: string;
		serverName: string;
		serverType: string;
		libraries: AdminServerLibraryDto[];
		failed: boolean;
	};

	let {
		open = $bindable(),
		servers,
		editingBundle = null,
		prefillSuggestion = null,
		onOpenChange,
		onOpenChangeComplete,
		onSaved
	}: Props = $props();

	// Preserve edit/create context during exit animations even if the parent clears editingBundle on close.
	let displayEditingBundle = $state.raw<AdminLibraryBundleDto | null>(untrack(() => editingBundle));

	$effect.pre(() => {
		if (open) {
			displayEditingBundle = editingBundle;
		}
	});

	function handleOpenChangeComplete(next: boolean) {
		if (!next && !open) {
			displayEditingBundle = editingBundle;
		}
		onOpenChangeComplete?.(next);
	}

	let loading = $state(false);
	let loadError = $state<string | null>(null);
	let saveError = $state<string | null>(null);
	let submitting = $state(false);
	let confirmDiscard = $state(false);
	let name = $state('');
	let initialName = $state('');
	let selectedKeys = $state<Set<string>>(new Set());
	let initialSelectedKeys = $state<Set<string>>(new Set());
	let serverGroups = $state.raw<ServerSectionGroup[]>([]);
	let requestSeq = 0;

	const isEditing = $derived(displayEditingBundle != null);

	const sectionByComposite = $derived.by(() => {
		const map = new Map<string, { group: ServerSectionGroup; lib: AdminServerLibraryDto }>();
		for (const group of serverGroups) {
			for (const lib of group.libraries) {
				map.set(memberKey(group.serverId, lib.sectionKey), { group, lib });
			}
		}
		return map;
	});

	const selectedType = $derived.by(() => {
		for (const key of selectedKeys) {
			const entry = sectionByComposite.get(key);
			if (entry) return entry.lib.sectionType.toLowerCase();
		}
		return editingBundle?.sectionType?.toLowerCase() ?? prefillSuggestion?.sectionType?.toLowerCase() ?? null;
	});

	const isDirty = $derived.by(() => {
		if (name.trim() !== initialName.trim()) return true;
		if (selectedKeys.size !== initialSelectedKeys.size) return true;
		for (const k of selectedKeys) {
			if (!initialSelectedKeys.has(k)) return true;
		}
		return false;
	});

	const canSubmit = $derived(
		!loading && !submitting && name.trim().length > 0 && selectedKeys.size >= 2 && (isDirty || !isEditing)
	);

	function memberKey(serverId: string, sectionKey: string): string {
		return `${serverId}::${sectionKey}`;
	}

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

	function sectionTypeLabel(sectionType: string): string {
		switch (sectionType.toLowerCase()) {
			case 'movie':
				return 'movie';
			case 'show':
				return 'TV show';
			case 'artist':
				return 'music';
			case 'photo':
				return 'photo';
			default:
				return sectionType.toLowerCase();
		}
	}

	function ineligibleReason(serverId: string, lib: AdminServerLibraryDto): string | null {
		const key = memberKey(serverId, lib.sectionKey);
		const alreadySelected = selectedKeys.has(key);
		if (alreadySelected) return null;

		if (lib.bundleId && lib.bundleId !== editingBundle?.id) {
			return `In '${lib.bundleName ?? 'another'}' bundle`;
		}
		if (lib.excluded) {
			return 'Excluded from monitoring';
		}
		if (!lib.synced) {
			return 'Not synced yet';
		}
		if (selectedType && lib.sectionType.toLowerCase() !== selectedType) {
			return `${sectionTypeLabel(selectedType)} libraries only`;
		}
		return null;
	}

	async function loadAllServerLibraries() {
		const seq = ++requestSeq;
		loading = true;
		loadError = null;
		saveError = null;
		confirmDiscard = false;

		const targetServers = servers.filter((srv) => srv.id);
		if (editingBundle) {
			name = editingBundle.name;
			initialName = editingBundle.name;
			const keys = new Set(editingBundle.members.map((m) => memberKey(m.serverId, m.sectionKey)));
			selectedKeys = new Set(keys);
			initialSelectedKeys = new Set(keys);
		} else if (prefillSuggestion) {
			name = prefillSuggestion.suggestedName;
			initialName = '';
			const keys = new Set(prefillSuggestion.members.map((m) => memberKey(m.serverId, m.sectionKey)));
			selectedKeys = new Set(keys);
			initialSelectedKeys = new Set();
		} else {
			name = '';
			initialName = '';
			selectedKeys = new Set();
			initialSelectedKeys = new Set();
		}

		try {
			const settled = await Promise.all(
				targetServers.map(async (srv): Promise<ServerSectionGroup> => {
					const serverId = srv.id!;
					try {
						const data = unwrap(
							await api.GET('/api/v1/admin/servers/{id}/libraries', {
								params: { path: { id: serverId } }
							})
						);
						return {
							serverId,
							serverName: data.serverName,
							serverType: data.serverType,
							libraries: data.libraries,
							failed: false
						};
					} catch {
						return {
							serverId,
							serverName: srv.name,
							serverType: srv.serverType,
							libraries: [],
							failed: true
						};
					}
				})
			);
			if (seq !== requestSeq) return;
			serverGroups = settled;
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
		if (open) {
			void loadAllServerLibraries();
		} else {
			requestSeq++;
			confirmDiscard = false;
			saveError = null;
		}
	});

	function toggleLibrary(serverId: string, lib: AdminServerLibraryDto) {
		const reason = ineligibleReason(serverId, lib);
		if (reason) return;
		const key = memberKey(serverId, lib.sectionKey);
		const next = new Set(selectedKeys);
		if (next.has(key)) {
			next.delete(key);
		} else {
			next.add(key);
		}
		selectedKeys = next;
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
		if (!canSubmit) return;
		submitting = true;
		saveError = null;
		confirmDiscard = false;

		const members: LibraryBundleMemberRequest[] = [...selectedKeys].map((composite) => {
			const sep = composite.indexOf('::');
			return {
				serverId: composite.slice(0, sep),
				sectionKey: composite.slice(sep + 2)
			};
		});

		try {
			if (editingBundle) {
				const updated = unwrap(
					await api.PATCH('/api/v1/admin/library-bundles/{id}', {
						params: { path: { id: editingBundle.id } },
						body: {
							name: name.trim(),
							members
						}
					})
				);
				await onSaved(updated, 'edit');
			} else {
				const created = unwrap(
					await api.POST('/api/v1/admin/library-bundles', {
						body: {
							name: name.trim(),
							members
						}
					})
				);
				await onSaved(created, 'create');
			}
			onOpenChange(false);
		} catch (err) {
			saveError = err instanceof MiruApiError ? err.detail : 'Failed to save library bundle';
		} finally {
			submitting = false;
		}
	}
</script>

<Modal
	{open}
	onOpenChange={handleOpenChange}
	onOpenChangeComplete={handleOpenChangeComplete}
	title={isEditing ? `Edit bundle · ${displayEditingBundle?.name ?? ''}` : 'New library bundle'}
	description="Select two or more matching libraries backed by the same storage across your media servers."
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
				<span class="font-medium text-fg-primary">Discard unsaved bundle changes?</span>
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
	{/snippet}

	{#if loading}
		<div role="status" aria-busy="true" class="flex flex-col gap-3">
			<span class="sr-only">Loading libraries across servers…</span>
			<Skeleton rounded="lg" class="h-9 w-full" />
			{#each [0, 1, 2] as idx (idx)}
				<Skeleton rounded="lg" class="h-12 w-full" />
			{/each}
		</div>
	{:else if loadError}
		<div role="alert" class="rounded-lg border border-danger/40 bg-danger-soft px-4 py-3 text-xs text-danger">
			{loadError}
		</div>
	{:else}
		<div class="flex flex-col gap-5">
			<div class="flex flex-col gap-1.5">
				<label for="bundle-name-input" class="font-heading text-xs font-semibold text-fg-secondary">
					Bundle name
				</label>
				<input
					id="bundle-name-input"
					type="text"
					bind:value={name}
					placeholder="e.g. Movies, 4K TV Shows"
					maxlength={128}
					disabled={submitting}
					required
					class="h-9 w-full rounded-lg border border-border-strong bg-elevated px-3 text-sm text-fg-primary placeholder:text-fg-muted focus-visible:border-cyan focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-50"
				/>
			</div>

			{#if serverGroups.every((g) => g.libraries.length === 0)}
				<EmptyState
					compact
					title="No synced libraries found"
					description="Sync at least two media servers before bundling libraries."
				/>
			{:else}
				<div class="flex flex-col gap-4">
					{#each serverGroups as group (group.serverId)}
						<div class="flex flex-col gap-1.5">
							<div class="flex items-center gap-2">
								<ServerBadge
									serverId={group.serverId}
									serverName={group.serverName}
									serverType={group.serverType}
								/>
								{#if group.failed}
									<span class="text-xs text-fg-muted">Could not load libraries</span>
								{/if}
							</div>

							{#if group.libraries.length > 0}
								<div class="divide-y divide-border border-y border-border">
									{#each group.libraries as lib (lib.sectionKey)}
										{@const key = memberKey(group.serverId, lib.sectionKey)}
										{@const selected = selectedKeys.has(key)}
										{@const reason = ineligibleReason(group.serverId, lib)}
										{@const Icon = sectionIcon(lib.sectionType)}
										<button
											type="button"
											role="checkbox"
											aria-checked={selected}
											aria-disabled={reason != null || submitting}
											onclick={() => toggleLibrary(group.serverId, lib)}
											class={cn(
												'flex w-full items-center justify-between gap-3 py-2.5 text-left transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
												reason
													? 'cursor-not-allowed opacity-55'
													: 'cursor-pointer hover:bg-elevated/60'
											)}
										>
											<div class="flex min-w-0 flex-1 items-center gap-2.5">
												<span
													aria-hidden="true"
													class={cn(
														'flex h-5 w-5 shrink-0 items-center justify-center rounded border transition-colors',
														selected
															? 'border-cyan bg-cyan text-base'
															: 'border-border-strong bg-surface text-transparent'
													)}
												>
													<Check class="h-3.5 w-3.5" />
												</span>
												<Icon class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
												<div class="min-w-0 flex-1">
													<div class="flex flex-wrap items-center gap-1.5">
														<span class="truncate font-heading text-sm font-semibold text-fg-primary">
															{lib.title}
														</span>
														{#if reason}
															<Tag tone="neutral">{reason}</Tag>
														{/if}
													</div>
													<p class="mt-0.5 truncate font-mono text-xs text-fg-muted tabular-nums">
														{lib.itemCount.toLocaleString()} {pluralize(lib.itemCount, 'item', 'items')} · {formatBytes(lib.totalSizeBytes)}
													</p>
												</div>
											</div>
										</button>
									{/each}
								</div>
							{/if}
						</div>
					{/each}
				</div>
			{/if}
		</div>
	{/if}

	{#snippet footer()}
		<span class="font-mono text-xs text-fg-muted tabular-nums">
			{selectedKeys.size} {pluralize(selectedKeys.size, 'library', 'libraries')} selected
		</span>
		<div class="flex items-center gap-2">
			<Button variant="outline" size="md" disabled={submitting} onclick={() => handleOpenChange(false)}>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="md" disabled={!canSubmit}>
				{submitting ? 'Saving…' : isEditing ? 'Save bundle' : 'Create bundle'}
			</Button>
		</div>
	{/snippet}
</Modal>
