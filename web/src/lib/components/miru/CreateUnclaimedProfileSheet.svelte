<script lang="ts">
	import { tick } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Sheet, { type SheetCloseReason } from '$components/ui/Sheet.svelte';
	import MediaUserPicker from './MediaUserPicker.svelte';
	import { sameIdSet } from '$lib/accounts';
	import { modalBanner } from '$lib/motion';
	import { cn, shouldAutoFocusInput } from '$lib/utils';

	type Props = {
		open: boolean;
		accounts: ReadonlyArray<AccountResponse>;
		/** Unmerged per-server media users (`GET /api/v1/users?merged=false`). */
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		/** Optional media user to pre-select when opened from a viewer row. */
		initialLinkedMediaUser?: UserSummaryDto | null;
		oncreated?: (account: AccountResponse) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		accounts,
		mediaUsers,
		initialLinkedMediaUser = null,
		oncreated
	}: Props = $props();

	let displayName = $state('');
	let selectedMediaUserIds = $state<string[]>([]);
	let initialDisplayName = $state('');
	let initialSelectedIds = $state<string[]>([]);
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let invalidField = $state<'displayName' | 'mediaUsers' | null>(null);
	let confirmDiscardOpen = $state(false);
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let nameInputEl: HTMLInputElement | undefined = $state();
	let mediaPickerContainerEl: HTMLDivElement | undefined = $state();
	let keepEditingBtnEl: HTMLButtonElement | null = $state(null);
	let lastFocusedBeforeDiscard: HTMLElement | null = null;
	let wasOpen = false;

	/** Set of media user IDs already owned by any account or unclaimed profile. */
	const claimedMediaUserIds = $derived.by(() => {
		const ids = new Set<string>();
		for (const acc of accounts) {
			for (const muId of acc.linkedMediaUserIds) {
				ids.add(muId);
			}
		}
		return ids;
	});

	/** Only unlinked media users can be added to a new unclaimed profile. */
	const availableMediaUsers = $derived.by(() =>
		mediaUsers.filter((mu) => !claimedMediaUserIds.has(mu.id))
	);

	const hasUnsavedChanges = $derived(
		displayName.trim() !== initialDisplayName ||
			!sameIdSet(selectedMediaUserIds, initialSelectedIds)
	);

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			error = null;
			invalidField = null;
			confirmDiscardOpen = false;
			lastFocusedBeforeDiscard = null;
			if (initialLinkedMediaUser) {
				displayName = initialLinkedMediaUser.displayName || initialLinkedMediaUser.username;
				const preselectId =
					initialLinkedMediaUser.linkedProfiles?.[0]?.userId ?? initialLinkedMediaUser.id;
				selectedMediaUserIds = claimedMediaUserIds.has(preselectId) ? [] : [preselectId];
			} else {
				displayName = '';
				selectedMediaUserIds = [];
			}
			initialDisplayName = displayName.trim();
			initialSelectedIds = [...selectedMediaUserIds];
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
			invalidField = null;
			confirmDiscardOpen = false;
			lastFocusedBeforeDiscard = null;
		}
	});

	function closeImmediate() {
		open = false;
		error = null;
		invalidField = null;
		confirmDiscardOpen = false;
		lastFocusedBeforeDiscard = null;
	}

	async function openDiscardConfirm() {
		if (!confirmDiscardOpen) {
			lastFocusedBeforeDiscard =
				document.activeElement instanceof HTMLElement ? document.activeElement : null;
			confirmDiscardOpen = true;
		}
		await tick();
		keepEditingBtnEl?.focus();
	}

	async function dismissDiscardConfirm() {
		confirmDiscardOpen = false;
		await tick();
		if (
			lastFocusedBeforeDiscard &&
			lastFocusedBeforeDiscard.isConnected &&
			dialogContentEl?.contains(lastFocusedBeforeDiscard)
		) {
			lastFocusedBeforeDiscard.focus();
		} else {
			nameInputEl?.focus() ?? dialogContentEl?.focus({ preventScroll: true });
		}
		lastFocusedBeforeDiscard = null;
	}

	function requestClose() {
		if (submitting) return;
		if (hasUnsavedChanges) {
			void openDiscardConfirm();
			return;
		}
		closeImmediate();
	}

	function handleBeforeClose(reason: SheetCloseReason): boolean {
		if (submitting) return false;
		if (reason === 'escape' && confirmDiscardOpen) {
			void dismissDiscardConfirm();
			return false;
		}
		if (reason === 'outside' && confirmDiscardOpen) {
			keepEditingBtnEl?.focus();
			return false;
		}
		if (hasUnsavedChanges) {
			void openDiscardConfirm();
			return false;
		}
		return true;
	}

	function handleOpenChange(v: boolean) {
		if (v) {
			open = true;
			return;
		}
		closeImmediate();
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !confirmDiscardOpen) {
			const formEl = (e.currentTarget as HTMLElement | null)?.querySelector('form');
			if (formEl) {
				e.preventDefault();
				formEl.requestSubmit();
			}
		}
	}

	/** Unified 1-click swap per server (matches ManageAccountSheet). */
	function toggleMediaUser(id: string) {
		if (invalidField === 'mediaUsers') {
			invalidField = null;
		}
		if (selectedMediaUserIds.includes(id)) {
			selectedMediaUserIds = selectedMediaUserIds.filter((x) => x !== id);
			return;
		}
		const mu = availableMediaUsers.find((m) => m.id === id);
		if (!mu) return;
		const onOtherServers = selectedMediaUserIds.filter(
			(x) => availableMediaUsers.find((m) => m.id === x)?.serverId !== mu.serverId
		);
		selectedMediaUserIds = [...onOtherServers, id];
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting) return;
		error = null;
		invalidField = null;
		confirmDiscardOpen = false;

		const trimmedName = displayName.trim();
		if (!trimmedName) {
			error = 'Enter a display name for this unclaimed profile.';
			invalidField = 'displayName';
			nameInputEl?.focus();
			return;
		}
		if (selectedMediaUserIds.length === 0) {
			error =
				availableMediaUsers.length === 0
					? 'All synced media-server users are already linked to an account or unclaimed profile.'
					: 'Select at least one media-server user to link.';
			invalidField = 'mediaUsers';
			await tick();
			mediaPickerContainerEl?.querySelector<HTMLElement>('button, input, a')?.focus();
			return;
		}

		submitting = true;
		try {
			const created = unwrap(
				await api.POST('/api/v1/admin/accounts/unclaimed', {
					body: {
						displayName: trimmedName,
						linkedMediaUserIds: selectedMediaUserIds
					}
				})
			);
			open = false;
			displayName = '';
			selectedMediaUserIds = [];
			await oncreated?.(created);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to create unclaimed profile';
		} finally {
			submitting = false;
		}
	}
</script>

<Sheet
	{open}
	onOpenChange={handleOpenChange}
	onBeforeClose={handleBeforeClose}
	busy={submitting}
	desktopLayout="center"
	title="Create Unclaimed Profile"
	titleClass="truncate"
	description="Link media-server users across servers under one shared name and avatar without creating a Miru sign-in"
	contentClass="md:w-[min(760px,calc(100vw-2rem))]"
	footerClass="flex-col sm:flex-row sm:items-center sm:justify-between"
	onsubmit={handleSubmit}
	novalidate
	onkeydown={handleDialogKeydown}
	onOpenAutoFocus={(e) => {
		if (!shouldAutoFocusInput()) {
			e.preventDefault();
			dialogContentEl?.focus({ preventScroll: true });
			return;
		}
		if (nameInputEl) {
			e.preventDefault();
			nameInputEl.focus();
		}
	}}
	bind:contentRef={dialogContentEl}
>
	{#snippet banner()}
		{#if confirmDiscardOpen}
			<div
				transition:modalBanner={{ duration: 200 }}
				role="alert"
				class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs"
			>
				<span class="font-heading font-semibold text-warning">
					Discard this unclaimed profile draft?
				</span>
				<div class="flex items-center gap-2">
					<Button
						bind:ref={keepEditingBtnEl}
						type="button"
						variant="ghost"
						size="sm"
						onclick={() => void dismissDiscardConfirm()}
						class="min-h-11 sm:min-h-8"
					>
						Keep editing
					</Button>
					<Button
						type="button"
						variant="destructive"
						size="sm"
						onclick={closeImmediate}
						class="min-h-11 sm:min-h-8"
					>
						Discard
					</Button>
				</div>
			</div>
		{/if}

		{#if error}
			<div
				id="create-unclaimed-error"
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/40 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{error}
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-4">
							<div class="flex flex-col gap-1">
								<label for="create-unclaimed-display-name" class="font-heading text-xs font-semibold text-fg-primary">
									Display Name
								</label>
								<input
									id="create-unclaimed-display-name"
									bind:this={nameInputEl}
									type="text"
									required
									maxlength={100}
									placeholder="e.g. Alex"
									aria-invalid={invalidField === 'displayName' ? 'true' : undefined}
									aria-describedby={invalidField === 'displayName'
										? 'create-unclaimed-error create-unclaimed-name-hint'
										: 'create-unclaimed-name-hint'}
									bind:value={displayName}
									oninput={() => {
										if (invalidField === 'displayName') invalidField = null;
									}}
									class={cn(
										'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
										invalidField === 'displayName' ? 'border-danger' : 'border-input-border'
									)}
								/>
								<span id="create-unclaimed-name-hint" class="text-xs text-fg-muted">
									Shown everywhere in Miru for the linked media-server users. Can be changed or merged into a real account later.
								</span>
							</div>

							<div
								bind:this={mediaPickerContainerEl}
								class={cn(
									'flex flex-col gap-2.5 rounded-xl',
									invalidField === 'mediaUsers' && 'ring-1 ring-danger/70 p-2 -m-2'
								)}
							>
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Available Media-Server Users
								</span>
								<p class="text-xs text-fg-muted">
									Pick one or more media-server users not yet linked to a Miru account or unclaimed profile (at most one per server). Selecting another user on the same server replaces your previous pick.
								</p>

								<MediaUserPicker
									mediaUsers={availableMediaUsers}
									selectedIds={selectedMediaUserIds}
									ontoggle={toggleMediaUser}
									emptyMessage="All synced media-server users are already linked to an account or unclaimed profile."
									searchPlaceholder="Filter available media-server users…"
									searchLabel="Filter available media-server users"
								/>
							</div>
	</div>

	{#snippet footer()}
		<span class="text-xs text-fg-muted">
			<span class="font-mono tabular-nums">{selectedMediaUserIds.length}</span>
			{selectedMediaUserIds.length === 1 ? 'media-server user' : 'media-server users'} selected
		</span>
		<div class="flex items-center justify-end gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={submitting}
				onclick={requestClose}
				class="min-h-11 sm:min-h-8"
			>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="primary"
				size="sm"
				disabled={submitting}
				class="min-h-11 sm:min-h-8"
			>
				{submitting ? 'Creating…' : 'Create Unclaimed Profile'}
			</Button>
		</div>
	{/snippet}
</Sheet>
