<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import Pencil from '@lucide/svelte/icons/pencil';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LinkedUserProfileDto, UserDetailResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import { PAGE_TITLE_CLASS } from '$components/ui/PageHeader.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		/** The person whose name this shows and, for admins, edits. */
		user: UserSummaryDto;
		/** Their media users, whose names on the servers are the fallback. */
		profiles: LinkedUserProfileDto[];
		canEdit?: boolean;
		/** Called with the person as saved, so the page can show them. */
		onsaved?: (detail: UserDetailResponse) => void;
	};

	let { user, profiles, canEdit = false, onsaved }: Props = $props();

	/** The longest name the server accepts (`AuthService.MAX_DISPLAY_NAME_LENGTH`). */
	const MAX_NAME_LENGTH = 100;

	let editing = $state(false);
	let draft = $state('');
	let saving = $state(false);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let inputEl = $state<HTMLInputElement | null>(null);
	let editBtnEl = $state<HTMLButtonElement | null>(null);
	let lastUserId: string | null = null;
	let messageTimer: ReturnType<typeof setTimeout> | null = null;

	function clearMessageTimer() {
		if (messageTimer !== null) {
			clearTimeout(messageTimer);
			messageTimer = null;
		}
	}

	onDestroy(clearMessageTimer);

	$effect(() => {
		const id = user.id;
		if (lastUserId !== null && lastUserId !== id) {
			clearMessageTimer();
			editing = false;
			draft = '';
			error = null;
			message = null;
		}
		lastUserId = id;
	});

	const shownName = $derived(user.displayName || user.username);
	const serverNames = $derived(
		profiles.map((p) => ({
			id: p.userId,
			server: p.serverName || p.serverType?.toUpperCase() || 'Server',
			name: p.displayName || p.username
		}))
	);
	const fallbackName = $derived(
		user.hasCustomDisplayName ? serverNames[0]?.name || user.username : shownName
	);

	async function startEditing() {
		clearMessageTimer();
		draft = user.hasCustomDisplayName ? (user.displayName ?? '') : '';
		error = null;
		message = null;
		editing = true;
		await tick();
		inputEl?.focus();
		inputEl?.select();
	}

	async function exitEditingAndRestoreFocus() {
		editing = false;
		await tick();
		editBtnEl?.focus();
	}

	async function save(displayName: string | null, successMessage: string) {
		clearMessageTimer();
		saving = true;
		error = null;
		try {
			const saved = unwrap(
				await api.PATCH('/api/v1/users/{id}', {
					params: { path: { id: user.id } },
					body: { displayName }
				})
			);
			message = successMessage;
			messageTimer = setTimeout(() => {
				message = null;
				messageTimer = null;
			}, 4000);
			onsaved?.(saved);
			await exitEditingAndRestoreFocus();
		} catch (e) {
			const fieldError = e instanceof MiruApiError ? e.fieldErrors?.displayName : undefined;
			error = fieldError
				? `The name ${fieldError}.`
				: e instanceof MiruApiError
					? e.detail
					: 'Failed to save the name';
		} finally {
			saving = false;
		}
	}

	function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		const trimmed = draft.trim();
		void save(trimmed || null, trimmed ? 'Name saved.' : 'Name cleared. The names from the servers show again.');
	}
</script>

{#if editing}
	<form class="animate-panel-in flex basis-full flex-col gap-1.5" onsubmit={handleSubmit}>
		<label for="user-display-name" class="sr-only">Name</label>
		<div class="flex flex-wrap items-center gap-2">
			<input
				bind:this={inputEl}
				id="user-display-name"
				type="text"
				maxlength={MAX_NAME_LENGTH}
				autocomplete="off"
				placeholder={fallbackName}
				aria-invalid={error ? 'true' : undefined}
				aria-describedby={error ? 'user-display-name-error user-display-name-hint' : 'user-display-name-hint'}
				bind:value={draft}
				disabled={saving}
				oninput={() => {
					if (error) error = null;
				}}
				onkeydown={(e) => {
					if (e.key === 'Escape') {
						e.preventDefault();
						void exitEditingAndRestoreFocus();
					}
				}}
				class={cn(
					'min-w-0 flex-1 basis-full rounded-lg border bg-canvas px-3 py-1.5 font-display text-lg font-bold text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:max-w-sm sm:basis-0',
					error ? 'border-danger' : 'border-input-border'
				)}
			/>
			<Button type="submit" size="sm" disabled={saving} class="min-h-11 sm:min-h-8">Save</Button>
			{#if user.hasCustomDisplayName}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={saving}
					onclick={() => void save(null, 'Name cleared. The names from the servers show again.')}
					class="min-h-11 sm:min-h-8"
				>
					Use server names
				</Button>
			{/if}
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={saving}
				onclick={() => void exitEditingAndRestoreFocus()}
				class="min-h-11 sm:min-h-8"
			>
				Cancel
			</Button>
		</div>
		<p id="user-display-name-hint" class="text-xs text-fg-muted">
			Shown everywhere in Miru.
			{#if serverNames.length > 0}
				Names on the servers:
				{#each serverNames as entry, idx (entry.id)}{idx > 0 ? ', ' : ''}<span class="text-fg-secondary"
						>{entry.server} · {entry.name}</span
					>{/each}.
			{/if}
		</p>
		{#if error}
			<p id="user-display-name-error" role="alert" class="text-xs text-danger">{error}</p>
		{/if}
	</form>
{:else}
	<h1 class={PAGE_TITLE_CLASS}>{shownName}</h1>
	{#if canEdit}
		<button
			bind:this={editBtnEl}
			type="button"
			aria-label="Edit name"
			title="Edit name"
			onclick={() => void startEditing()}
			class="inline-flex h-11 w-11 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-95 motion-reduce:active:scale-100 sm:h-8 sm:w-8"
		>
			<Pencil class="h-3.5 w-3.5" />
		</button>
	{/if}
	{#if message}
		<p role="status" class="animate-fade-in basis-full text-xs text-success">{message}</p>
	{/if}
{/if}
