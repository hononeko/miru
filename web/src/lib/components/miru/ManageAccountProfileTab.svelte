<script lang="ts">
	import Download from '@lucide/svelte/icons/download';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Upload from '@lucide/svelte/icons/upload';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Confirmation from '$components/ui/Confirmation.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import Select from '$components/ui/Select.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { optimizeAvatarFile, validateAvatarSourceFile } from '$lib/avatarUpload';
	import { cn } from '$lib/utils';

	type Props = {
		target: AccountResponse;
		isUnclaimed: boolean;
		isNoAuth: boolean;
		linkedMediaUsers: ReadonlyArray<UserSummaryDto>;
		submitting: boolean;
		tabTransitionClass: string;
		manageDisplayName: string;
		manageImportServerId: string;
		avatarBusy: boolean;
		removeAvatarOpen: boolean;
		displayNameInputRef?: HTMLInputElement | undefined;
		onAvatarSaved: (
			updated: AccountResponse,
			notice: string,
			inlineNotice: string
		) => Promise<void>;
		onError: (message: string | null) => void;
	};

	let {
		target,
		isUnclaimed,
		isNoAuth,
		linkedMediaUsers,
		submitting,
		tabTransitionClass,
		manageDisplayName = $bindable(''),
		manageImportServerId = $bindable(''),
		avatarBusy = $bindable(false),
		removeAvatarOpen = $bindable(false),
		displayNameInputRef = $bindable<HTMLInputElement | undefined>(undefined),
		onAvatarSaved,
		onError
	}: Props = $props();

	let avatarDragOver = $state(false);
	let removeAvatarError = $state<string | null>(null);
	let removeAvatarPopoverEl = $state<HTMLDivElement | null>(null);

	async function uploadAvatarFile(file: File) {
		if (avatarBusy) return;
		onError(null);
		const sourceValidationMsg = validateAvatarSourceFile(file);
		if (sourceValidationMsg) {
			onError(sourceValidationMsg);
			return;
		}
		avatarBusy = true;
		try {
			const preparedFile = await optimizeAvatarFile(file);
			const validationMsg = validateAvatarFile(preparedFile);
			if (validationMsg) {
				onError(validationMsg);
				return;
			}
			const updated = await uploadBinaryAvatar<AccountResponse>(
				`/api/v1/admin/accounts/${encodeURIComponent(target.id)}/avatar`,
				preparedFile
			);
			await onAvatarSaved(
				updated,
				`Updated avatar for '${updated.username}'.`,
				'Avatar uploaded and saved.'
			);
		} catch (err) {
			onError(err instanceof MiruApiError ? err.detail : 'Failed to upload avatar');
		} finally {
			avatarBusy = false;
		}
	}

	function handleAvatarFileSelected(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		input.value = '';
		if (!file) return;
		void uploadAvatarFile(file);
	}

	function handleAvatarDragOver(e: DragEvent) {
		if (avatarBusy) return;
		e.preventDefault();
		avatarDragOver = true;
	}

	function handleAvatarDragLeave(e: DragEvent) {
		if (
			e.currentTarget instanceof HTMLElement &&
			e.relatedTarget instanceof Node &&
			e.currentTarget.contains(e.relatedTarget)
		) {
			return;
		}
		avatarDragOver = false;
	}

	function handleAvatarDrop(e: DragEvent) {
		e.preventDefault();
		avatarDragOver = false;
		if (avatarBusy) return;
		const file = e.dataTransfer?.files?.[0];
		if (!file) return;
		void uploadAvatarFile(file);
	}

	function handleRemoveAvatarOpenChange(next: boolean) {
		if (avatarBusy) return;
		removeAvatarOpen = next;
		removeAvatarError = null;
	}

	async function handleRemoveAvatar() {
		if (avatarBusy) return;
		onError(null);
		removeAvatarError = null;
		avatarBusy = true;
		try {
			const updated = unwrap(
				await api.DELETE('/api/v1/admin/accounts/{id}/avatar', {
					params: { path: { id: target.id } }
				})
			);
			removeAvatarOpen = false;
			await onAvatarSaved(
				updated,
				`Removed custom avatar for '${updated.username}'.`,
				'Custom avatar removed and saved.'
			);
		} catch (err) {
			removeAvatarError = err instanceof MiruApiError ? err.detail : 'Failed to remove avatar';
		} finally {
			avatarBusy = false;
		}
	}

	async function handleImportAvatar() {
		if (!manageImportServerId || avatarBusy || submitting) return;
		onError(null);
		avatarBusy = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/accounts/{id}', {
					params: { path: { id: target.id } },
					body: { importAvatarFromServerId: manageImportServerId }
				})
			);
			const server = linkedMediaUsers.find((mu) => mu.serverId === manageImportServerId);
			const from = server?.serverName || manageImportServerId;
			await onAvatarSaved(
				updated,
				`Imported the avatar from the server for '${updated.username}'.`,
				`Avatar imported from ${from} and saved.`
			);
		} catch (err) {
			onError(
				err instanceof MiruApiError ? err.detail : 'Failed to import the avatar from the server'
			);
		} finally {
			avatarBusy = false;
		}
	}
</script>

<div
	role="tabpanel"
	id="manage-account-panel-profile"
	aria-labelledby="manage-account-tab-profile"
	class={cn('flex flex-col gap-4', tabTransitionClass)}
>
	<!-- Display Name -->
	<section class="flex flex-col gap-2 rounded-xl bg-elevated p-4">
		<label
			for="manage-account-display-name"
			class="font-heading text-xs font-semibold text-fg-primary"
		>
			Display Name
		</label>
		<div class="flex items-center gap-2">
			<input
				id="manage-account-display-name"
				bind:this={displayNameInputRef}
				type="text"
				maxlength={100}
				placeholder={isUnclaimed ? 'Shared viewer name' : isNoAuth ? 'Admin' : target.username}
				bind:value={manageDisplayName}
				class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
			{#if manageDisplayName.trim().length > 0}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					onclick={() => (manageDisplayName = '')}
				>
					Clear
				</Button>
			{/if}
		</div>
		<p class="text-xs text-fg-muted text-pretty">
			Shown for this person everywhere in Miru. Leave blank to follow their media-server name.
		</p>
	</section>

	<!-- Avatar (saves immediately) -->
	<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
		<div class="flex flex-wrap items-center justify-between gap-2">
			<span class="font-heading text-xs font-semibold text-fg-primary">Avatar</span>
			<Tag tone="neutral">Saves immediately</Tag>
		</div>
		<div
			role="group"
			aria-label="Account Avatar"
			ondragover={handleAvatarDragOver}
			ondragleave={handleAvatarDragLeave}
			ondrop={handleAvatarDrop}
			class={cn(
				'flex flex-col items-center gap-2.5 rounded-xl border border-dashed px-4 py-5 text-center transition-colors motion-reduce:transition-none',
				avatarDragOver
					? 'border-accent bg-accent-soft/40'
					: 'border-border-strong bg-canvas'
			)}
		>
			<Upload class="h-5 w-5 text-fg-muted" aria-hidden="true" />
			<div class="flex flex-wrap items-center justify-center gap-2">
				<label
					class={cn(
						buttonVariants({ variant: 'outline', size: 'sm' }),
						'focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring',
						avatarBusy && 'pointer-events-none opacity-50'
					)}
				>
					<input
						type="file"
						accept="image/png,image/jpeg,image/webp"
						aria-label="Upload Account Avatar"
						disabled={avatarBusy}
						onchange={handleAvatarFileSelected}
						class="sr-only"
					/>
					{avatarBusy ? 'Uploading…' : 'Choose image'}
				</label>
				{#if target.hasCustomAvatar}
					<Popover
						open={removeAvatarOpen}
						onOpenChange={handleRemoveAvatarOpenChange}
						bind:contentRef={removeAvatarPopoverEl}
						side="bottom"
						align="center"
						arrowClass="text-surface"
						ariaLabelledby="manage-account-remove-avatar-title"
						ariaDescribedby="manage-account-remove-avatar-title-description"
						onOpenAutoFocus={(e) => {
							const cancelBtn =
								removeAvatarPopoverEl?.querySelector<HTMLButtonElement>('[data-confirm-cancel]');
							if (cancelBtn) {
								e.preventDefault();
								cancelBtn.focus();
							}
						}}
						class="z-[60] w-68 rounded-2xl"
					>
						{#snippet trigger({ props })}
							<Button
								{...props}
								type="button"
								variant="destructive"
								size="sm"
								disabled={avatarBusy}
							>
								<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
								Remove custom avatar
							</Button>
						{/snippet}
						<Confirmation
							titleId="manage-account-remove-avatar-title"
							title="Remove custom avatar?"
							description="Removes the saved custom avatar and reverts to initials."
							confirmLabel="Remove"
							busyLabel="Removing…"
							busy={avatarBusy}
							error={removeAvatarError}
							oncancel={() => handleRemoveAvatarOpenChange(false)}
							onconfirm={() => void handleRemoveAvatar()}
						/>
					</Popover>
				{/if}
			</div>
			<p class="text-xs text-fg-muted">
				{#if avatarDragOver}
					Drop image to upload as the new avatar.
				{:else}
					PNG, JPEG, or WebP · up to 512 KiB (larger images are resized automatically)
				{/if}
			</p>
		</div>

		{#if linkedMediaUsers.length > 0}
			<div class="flex flex-col gap-2 border-t border-border pt-3">
				<label
					for="manage-account-import-server"
					class="font-heading text-xs font-semibold text-fg-primary"
				>
					Import avatar from server
				</label>
				<div class="flex flex-col items-stretch gap-2 sm:flex-row sm:items-center">
					<Select
						id="manage-account-import-server"
						ariaLabel="Import avatar from server"
						size="md"
						openUpOnMobile
						disabled={avatarBusy}
						options={linkedMediaUsers.map((mu) => ({
							value: mu.serverId,
							label: `${mu.serverName || mu.serverId} (${mu.displayName || mu.username})`
						}))}
						bind:value={manageImportServerId}
						class="min-w-0 text-xs font-normal sm:flex-1"
					/>
					<Button
						type="button"
						variant="outline"
						size="sm"
						disabled={avatarBusy || !manageImportServerId}
						onclick={() => void handleImportAvatar()}
						class="shrink-0"
					>
						<Download class="h-3.5 w-3.5" />
						Import Avatar
					</Button>
				</div>
			</div>
		{/if}
	</section>
</div>
