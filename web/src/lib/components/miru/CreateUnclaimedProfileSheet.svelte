<script lang="ts">
	import { Dialog } from 'bits-ui';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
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
	let invalidName = $state(false);
	let confirmDiscardOpen = $state(false);
	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let nameInputEl: HTMLInputElement | undefined = $state();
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
			invalidName = false;
			confirmDiscardOpen = false;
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
			invalidName = false;
			confirmDiscardOpen = false;
		}
	});

	function closeImmediate() {
		open = false;
		error = null;
		invalidName = false;
		confirmDiscardOpen = false;
	}

	function requestClose() {
		if (submitting) return;
		if (hasUnsavedChanges) {
			confirmDiscardOpen = true;
			return;
		}
		closeImmediate();
	}

	function handleOpenChange(v: boolean) {
		if (v) {
			open = true;
			return;
		}
		requestClose();
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !confirmDiscardOpen) {
			if (availableMediaUsers.length === 0 || selectedMediaUserIds.length === 0 || !displayName.trim()) {
				return;
			}
			const formEl = (e.currentTarget as HTMLElement | null)?.querySelector('form');
			if (formEl) {
				e.preventDefault();
				formEl.requestSubmit();
			}
		}
	}

	/** Unified 1-click swap per server (matches ManageAccountSheet). */
	function toggleMediaUser(id: string) {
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
		invalidName = false;
		confirmDiscardOpen = false;

		const trimmedName = displayName.trim();
		if (!trimmedName) {
			error = 'Enter a display name for this unclaimed profile.';
			invalidName = true;
			nameInputEl?.focus();
			return;
		}
		if (selectedMediaUserIds.length === 0) {
			error = 'Select at least one media-server user to link.';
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

<Dialog.Root {open} onOpenChange={handleOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={dialogContentEl}
			onkeydown={handleDialogKeydown}
			onEscapeKeydown={(e) => {
				if (submitting || hasUnsavedChanges) {
					e.preventDefault();
					requestClose();
				}
			}}
			onInteractOutside={(e) => {
				if (submitting || hasUnsavedChanges) {
					e.preventDefault();
					requestClose();
				}
			}}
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
			class="fixed inset-x-0 bottom-0 z-50 flex max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:w-[min(760px,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-fade-in md:data-[state=closed]:animate-fade-out safe-pb"
		>
			<form onsubmit={handleSubmit} novalidate class="flex min-h-0 flex-1 flex-col">
				<!-- Fixed Header -->
				<div class="shrink-0 border-b border-border px-5 pt-4 pb-3.5">
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0 flex-1">
							<Dialog.Title class="truncate font-heading text-base font-semibold text-fg-primary">
								Create Unclaimed Profile
							</Dialog.Title>
							<Dialog.Description class="mt-0.5 text-xs text-fg-secondary">
								Link media-server users across servers under one shared name and avatar without creating a Miru sign-in
							</Dialog.Description>
						</div>
						<button
							type="button"
							aria-label="Close panel"
							onclick={requestClose}
							class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 md:h-9 md:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-4 w-4" />
						</button>
					</div>
				</div>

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
								type="button"
								variant="ghost"
								size="sm"
								onclick={() => (confirmDiscardOpen = false)}
							>
								Keep editing
							</Button>
							<Button type="button" variant="destructive" size="sm" onclick={closeImmediate}>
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

				<!-- Single Scrollable Body (Zero Nested Scrollbars) -->
				<div class="relative flex min-h-0 flex-1 flex-col">
					<div
						bind:this={bodyScrollEl}
						class="miru-overlay-scroll min-h-0 flex-1 overflow-y-auto px-5 py-4"
					>
						<div class="flex flex-col gap-4">
							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">Display Name</span>
								<input
									bind:this={nameInputEl}
									type="text"
									required
									maxlength={100}
									placeholder="e.g. Alex"
									aria-invalid={invalidName ? 'true' : undefined}
									aria-describedby={invalidName ? 'create-unclaimed-error' : undefined}
									bind:value={displayName}
									oninput={() => {
										if (invalidName) invalidName = false;
									}}
									class={cn(
										'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
										invalidName ? 'border-danger' : 'border-input-border'
									)}
								/>
								<span class="text-xs text-fg-muted">
									Shown everywhere in Miru for the linked media-server users. Can be changed or merged into a real account later.
								</span>
							</label>

							<div class="flex flex-col gap-2.5">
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
					</div>
					<OverlayScrollbar target={bodyScrollEl} />
				</div>

				<!-- Fixed Footer -->
				<div
					class="flex shrink-0 flex-col gap-2 border-t border-border bg-surface px-5 py-3.5 sm:flex-row sm:items-center sm:justify-between"
				>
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
							class="min-h-10 sm:min-h-8"
						>
							Cancel
						</Button>
						<Button
							type="submit"
							variant="primary"
							size="sm"
							disabled={submitting ||
								availableMediaUsers.length === 0 ||
								selectedMediaUserIds.length === 0 ||
								!displayName.trim()}
							class="min-h-10 sm:min-h-8"
						>
							{submitting ? 'Creating…' : 'Create Unclaimed Profile'}
						</Button>
					</div>
				</div>
			</form>
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
