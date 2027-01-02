<script lang="ts">
	import { untrack } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AdminServerStatusDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import { modalBanner } from '$lib/motion';
	import { getProviderPlaceholders } from '$lib/providers/registry';
	import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn } from '$lib/utils';
	import { serversStore } from '$stores/servers.svelte';

	type Props = {
		open: boolean;
		target: AdminServerStatusDto | null;
		allServers: ReadonlyArray<AdminServerStatusDto>;
		initialFocusSelector?: string;
		onOpenChange: (open: boolean) => void;
		onClosed: () => void;
		onSaved: (notice: string, selfLinkingWarning?: string | null) => void;
	};

	let {
		open = $bindable(false),
		target,
		allServers,
		initialFocusSelector = '#edit-server-name-input',
		onOpenChange,
		onClosed,
		onSaved
	}: Props = $props();

	let nameInput = $state('');
	let externalUrlInput = $state('');
	let slugInput = $state('');
	let allowSelfLinkingInput = $state(false);
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let wasOpen = false;

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			untrack(() => {
				nameInput = target?.name ?? '';
				externalUrlInput = target?.externalUrl ?? '';
				slugInput = target?.slug ?? '';
				allowSelfLinkingInput = Boolean(target?.allowSelfLinking);
				error = null;
			});
		} else if (!open && wasOpen) {
			wasOpen = false;
		}
	});

	const siblingSlugs = $derived.by(() => {
		const targetId = target?.id ?? null;
		const slugs = new Set<string>();
		for (const srv of allServers) {
			if (srv.slug && srv.id !== targetId) {
				slugs.add(srv.slug.trim().toLowerCase());
			}
		}
		return slugs;
	});

	const nameValidationError = $derived.by(() => {
		if (!target) return null;
		const raw = nameInput;
		const trimmed = raw.trim();
		if (trimmed.length === 0) return 'Server name is required.';
		if (trimmed.length > 128) return 'Server name must be 128 characters or fewer.';
		for (let i = 0; i < raw.length; i += 1) {
			const code = raw.charCodeAt(i);
			if (code < 0x20 || code === 0x7f) {
				return 'Server name cannot contain control characters.';
			}
		}
		return null;
	});

	const slugValidationError = $derived(
		target
			? validateServerSlug(slugInput, {
					required: Boolean(target.slug),
					existingSlugs: siblingSlugs
				})
			: null
	);

	async function submitServerUpdate(options: {
		name?: string;
		externalUrl?: string | null;
		slug?: string;
		allowSelfLinking?: boolean;
	}) {
		const current = target;
		const serverId = current?.id;
		if (!current || !serverId || submitting) return;
		submitting = true;
		error = null;
		try {
			const body: {
				name?: string;
				externalUrl?: string | null;
				slug?: string;
				allowSelfLinking?: boolean;
			} = {};
			if (options.name !== undefined) body.name = options.name;
			if ('externalUrl' in options) body.externalUrl = options.externalUrl ?? null;
			if (options.slug !== undefined) body.slug = options.slug;
			if (options.allowSelfLinking !== undefined) {
				body.allowSelfLinking = options.allowSelfLinking;
			}

			const updated = unwrap(
				await api.PATCH('/api/v1/admin/servers/{id}', {
					params: { path: { id: serverId } },
					body
				})
			);
			const changes: string[] = [];
			if (options.name !== undefined && updated.name !== current.name) {
				changes.push(`renamed from “${current.name}”`);
			}
			if (options.slug !== undefined && updated.slug && updated.slug !== current.slug) {
				changes.push(`slug “${updated.slug}”`);
			}
			if ('externalUrl' in options && updated.externalUrl !== current.externalUrl) {
				changes.push(
					updated.externalUrl ? `external URL ${updated.externalUrl}` : 'cleared external URL'
				);
			}
			if (
				options.allowSelfLinking !== undefined &&
				Boolean(updated.allowSelfLinking) !== Boolean(current.allowSelfLinking)
			) {
				changes.push(
					updated.allowSelfLinking ? 'self-linking enabled' : 'self-linking disabled'
				);
			}
			const notice =
				changes.length > 0
					? `Updated “${updated.name}” (${changes.join(', ')}).`
					: `Saved settings for “${updated.name}”.`;
			onOpenChange(false);
			onSaved(notice, updated.selfLinkingWarning ?? null);
			await Promise.all([
				serversStore.refresh(true),
				invalidateMiruQueries(
					'admin:console',
					'admin:guardrails',
					'admin:bundles',
					'admin:integrations:servers',
					'admin:requests:',
					'admin:issues:',
					'libraries:',
					'history:',
					'live:recent:',
					queryKeys.selfLinkOptions()
				)
			]);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to update server settings';
		} finally {
			submitting = false;
		}
	}

	function buildPendingServerUpdates(overrideExternalUrl?: string | null): {
		name?: string;
		externalUrl: string | null;
		slug?: string;
		allowSelfLinking?: boolean;
	} | null {
		const current = target;
		if (!current) return null;
		if (nameValidationError) {
			error = nameValidationError;
			return null;
		}
		const normalizedSlug = normalizeServerSlug(slugInput);
		if (slugValidationError) {
			error = slugValidationError;
			return null;
		}
		const trimmedName = nameInput.trim();
		const nameChanged = trimmedName !== current.name;
		const trimmedUrl = externalUrlInput.trim();
		const nextExternalUrl =
			overrideExternalUrl !== undefined
				? overrideExternalUrl
				: trimmedUrl.length > 0
					? trimmedUrl
					: null;
		const slugChanged = normalizedSlug !== (current.slug ?? '');
		const allowSelfLinkingChanged =
			Boolean(current.supportsSelfLinking) &&
			allowSelfLinkingInput !== Boolean(current.allowSelfLinking);
		return {
			...(nameChanged ? { name: trimmedName } : {}),
			externalUrl: nextExternalUrl,
			...(slugChanged ? { slug: normalizedSlug } : {}),
			...(allowSelfLinkingChanged ? { allowSelfLinking: allowSelfLinkingInput } : {})
		};
	}

	async function handleSaveServerSettings(e: SubmitEvent) {
		e.preventDefault();
		const updates = buildPendingServerUpdates();
		if (!updates) return;
		await submitServerUpdate(updates);
	}

	async function handleClearExternalUrl() {
		const updates = buildPendingServerUpdates(null);
		if (!updates) return;
		await submitServerUpdate(updates);
	}

	const selfLinkingHelperText = $derived.by(() => {
		const type = target?.serverType.trim().toLowerCase();
		if (type === 'jellyfin') {
			return 'Viewers with Miru logins verify via Jellyfin Quick Connect without passwords (requires Quick Connect enabled in Jellyfin; setting External URL enables a one-tap link). Viewers can link their own account, but only an admin can change or remove links.';
		}
		if (type === 'plex') {
			return 'Viewers with Miru logins verify via plex.tv without sharing passwords with Miru (Plex Managed Home profiles still require an administrator to link). Viewers can link their own account, but only an admin can change or remove links.';
		}
		if (type === 'silo') {
			return 'Viewers with Miru logins verify via Silo Device Login without passwords (requires Device Login enabled in Silo; PIN-protected household profiles still require an administrator to link; setting External URL enables a one-tap approval link). Viewers can link their own account, but only an admin can change or remove links.';
		}
		return 'Viewers with Miru logins can verify and link their own profile on this server without passwords. Viewers can link their own account, but only an admin can change or remove links.';
	});

	const showManualCodeOnlyHint = $derived.by(() => {
		const type = target?.serverType.trim().toLowerCase();
		return (
			allowSelfLinkingInput &&
			externalUrlInput.trim().length === 0 &&
			(type === 'silo' || type === 'jellyfin')
		);
	});
</script>

<Modal
	{open}
	onOpenChange={(v) => {
		if (submitting) return;
		onOpenChange(v);
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !open) {
			error = null;
			onClosed();
		}
	}}
	size="md"
	busy={submitting}
	onsubmit={handleSaveServerSettings}
	autoFocusSelector={initialFocusSelector}
	title={`Edit Server · ${target?.name ?? ''}`}
	description="Configure this server’s display name, persistent slug, optional external URL, and self-service account linking"
>
	{#snippet banner()}
		{#if error}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{error}
			</div>
		{/if}
	{/snippet}

	{#if target}
		{@const previewSlug = normalizeServerSlug(slugInput)}
		{@const editPlaceholders = getProviderPlaceholders(target.serverType)}
		<div class="flex flex-col gap-4">
			{#if target.baseUrl}
				<div class="rounded-xl bg-elevated px-3.5 py-2.5 text-xs">
					<span class="font-heading font-semibold text-fg-secondary">Internal URL</span>
					<p class="mt-0.5 truncate font-mono text-fg-muted" title={target.baseUrl}>
						{target.baseUrl}
					</p>
				</div>
			{/if}

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Server Name</span>
				<input
					id="edit-server-name-input"
					type="text"
					required
					maxlength={128}
					placeholder={editPlaceholders.name}
					bind:value={nameInput}
					aria-invalid={nameValidationError ? 'true' : undefined}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 text-base text-fg-primary focus:outline-none focus:ring-2 sm:text-sm',
						nameValidationError
							? 'border-danger focus:border-danger focus:ring-danger/40'
							: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
					)}
				/>
				{#if nameValidationError}
					<span class="text-xs text-danger">{nameValidationError}</span>
				{:else}
					<span class="text-xs text-fg-muted text-pretty">
						Display name shown across Miru (sidebar, dashboard, history, webhooks, and metrics).
					</span>
				{/if}
			</label>

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Server Slug</span>
				<input
					id="edit-server-slug-input"
					type="text"
					required={Boolean(target.slug)}
					placeholder={`e.g. ${target.serverType.toLowerCase()}-main`}
					bind:value={slugInput}
					aria-invalid={slugValidationError ? 'true' : undefined}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary focus:outline-none focus:ring-2 sm:text-sm',
						slugValidationError
							? 'border-danger focus:border-danger focus:ring-danger/40'
							: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
					)}
				/>
				{#if slugValidationError}
					<span class="text-xs text-danger">{slugValidationError}</span>
				{:else}
					<span class="text-xs text-fg-muted text-pretty">
						Lowercase letters, digits, and internal hyphens.
						{#if target.tautulliBasePath && previewSlug}
							Tautulli base path: <code class="font-mono text-fg-primary">/tautulli/{previewSlug}</code>
						{/if}
					</span>
				{/if}
			</label>

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					id="edit-external-url-input"
					type="url"
					placeholder={editPlaceholders.externalUrl}
					bind:value={externalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-base text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:text-sm"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					Browser-reachable URL (e.g. {#each editPlaceholders.externalUrlExamples as exampleUrl, idx (exampleUrl)}{#if idx > 0} or {/if}<code class="font-mono">{exampleUrl}</code>{/each}). Leave blank to clear.
				</span>
			</label>

			{#if target.supportsSelfLinking}
				<div class="flex flex-col gap-2.5 rounded-xl bg-elevated px-4 py-3">
					<div class="flex items-center justify-between gap-3">
						<div class="min-w-0">
							<p
								id="edit-server-self-linking-label"
								class="font-heading text-xs font-semibold text-fg-primary"
							>
								Allow users to link their own accounts
							</p>
							<p id="edit-server-self-linking-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
								{selfLinkingHelperText}
							</p>
						</div>
						<div class="flex min-h-11 shrink-0 items-center">
							<Switch
								size="md"
								bind:checked={allowSelfLinkingInput}
								disabled={submitting}
								aria-labelledby="edit-server-self-linking-label"
								aria-describedby="edit-server-self-linking-desc"
							/>
						</div>
					</div>
					{#if showManualCodeOnlyHint}
						<p
							data-testid="edit-server-manual-code-hint"
							class="rounded-md bg-canvas/80 px-3 py-2 text-xs text-fg-secondary text-pretty"
						>
							Without an External URL, viewers will enter the verification code manually instead of getting a one-tap approval link.
						</p>
					{/if}
				</div>
			{/if}
		</div>
	{/if}

	{#snippet footer()}
		{#if target?.externalUrl}
			<Button
				type="button"
				variant="outline"
				size="sm"
				class="min-h-11 sm:min-h-8"
				disabled={submitting || Boolean(nameValidationError) || Boolean(slugValidationError)}
				onclick={() => void handleClearExternalUrl()}
			>
				Clear URL
			</Button>
		{/if}
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				class="min-h-11 sm:min-h-8"
				disabled={submitting}
				onclick={() => onOpenChange(false)}
			>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="primary"
				size="sm"
				class="min-h-11 sm:min-h-8"
				disabled={submitting || Boolean(nameValidationError) || Boolean(slugValidationError)}
			>
				{submitting ? 'Saving…' : 'Save Changes'}
			</Button>
		</div>
	{/snippet}
</Modal>
