<script lang="ts">
	import { onDestroy } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ApiKeyResponse, MiruRole } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import {
		API_KEY_EXPIRY_PRESETS,
		formatApiKeyExpiry,
		getApiKeyStatus,
		resolveApiKeyExpiresAtMs,
		type ApiKeyExpiryPreset
	} from '$lib/admin/apiKeys';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { formatTimestamp } from '$lib/format/datetime';
	import { easeOutQuart, modalBanner, motionDuration, prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';

	const ROLE_OPTIONS: ReadonlyArray<SegmentOption<MiruRole>> = [
		{ value: 'USER', label: 'User' },
		{ value: 'ADMIN', label: 'Admin' }
	];

	const ROLE_FILTER_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | MiruRole>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'ADMIN', label: 'Admin' },
		{ value: 'USER', label: 'User' }
	];

	/** Threshold above which search, role filter, and multi-select bulk revoke appear. */
	const BULK_TOOLBAR_THRESHOLD = 5;

	/** Grace period before a freshly revoked API key glides down into the revoked group at the bottom. */
	const API_KEY_REVOKE_SETTLE_MS = 1100;

	type Props = {
		apiKeys: ReadonlyArray<ApiKeyResponse>;
		loading: boolean;
		hasLoaded: boolean;
		onRefreshKeys: () => Promise<unknown>;
	};

	let { apiKeys: rawApiKeys, loading, hasLoaded, onRefreshKeys }: Props = $props();

	const badgePulses = createBadgePulseTracker();

	let pinnedRevokedKeyIds = $state<Record<string, true>>({});
	let revokedKeysExpanded = $state(false);
	let revokedKeysToggleEl: HTMLButtonElement | undefined = $state();
	let cancelRevokedRevealScroll: (() => void) | null = null;
	const revokeSettleTimers = new Map<string, ReturnType<typeof setTimeout>>();

	// Search, role filter, and multi-select bulk revoke (shown when >5 active/expired keys)
	let searchQuery = $state('');
	let roleFilter = $state<'ALL' | MiruRole>('ALL');
	let selectedKeyIds = $state<Record<string, true>>({});

	// Newly created / rotated API key one-time reveal
	let createdRawKey = $state<string | null>(null);
	let createdRawKeyMode = $state<'created' | 'rotated'>('created');
	let copied = $state(false);

	// Create API Key Modal
	let createKeyOpen = $state(false);
	let newKeyName = $state('');
	let newKeyRole = $state<MiruRole>('USER');
	let newKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let newKeyCustomDate = $state('');
	let createKeyError = $state<string | null>(null);
	let keySubmitting = $state(false);

	// Rotate API Key Modal
	let rotateKeyOpen = $state(false);
	let rotateKeyTarget = $state<ApiKeyResponse | null>(null);
	let rotateKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let rotateKeyCustomDate = $state('');
	let rotateKeyError = $state<string | null>(null);
	let rotateKeySubmitting = $state(false);

	const apiKeys = $derived.by(() =>
		[...rawApiKeys].sort((a, b) => {
			const aRevoked = a.revokedAtMs != null && !pinnedRevokedKeyIds[a.id] ? 1 : 0;
			const bRevoked = b.revokedAtMs != null && !pinnedRevokedKeyIds[b.id] ? 1 : 0;
			if (aRevoked !== bRevoked) return aRevoked - bRevoked;
			if (a.createdAtMs !== b.createdAtMs) return b.createdAtMs - a.createdAtMs;
			return b.id.localeCompare(a.id);
		})
	);

	const primaryApiKeys = $derived(
		apiKeys.filter((k) => k.revokedAtMs == null || Boolean(pinnedRevokedKeyIds[k.id]))
	);
	const settledRevokedApiKeys = $derived(
		apiKeys.filter((k) => k.revokedAtMs != null && !pinnedRevokedKeyIds[k.id])
	);
	const showManageToolbar = $derived(primaryApiKeys.length > BULK_TOOLBAR_THRESHOLD);
	const hasActiveFilters = $derived(searchQuery.trim().length > 0 || roleFilter !== 'ALL');
	const filteredPrimaryApiKeys = $derived.by(() => {
		if (!showManageToolbar) return primaryApiKeys;
		const q = searchQuery.trim().toLowerCase();
		return primaryApiKeys.filter((key) => {
			if (roleFilter !== 'ALL' && key.role !== roleFilter) return false;
			if (!q) return true;
			return (
				key.name.toLowerCase().includes(q) ||
				key.keyPrefix.toLowerCase().includes(q)
			);
		});
	});
	const selectableVisibleKeys = $derived(
		filteredPrimaryApiKeys.filter((k) => getApiKeyStatus(k) !== 'REVOKED')
	);
	const activeSelectedIds = $derived(
		primaryApiKeys
			.filter((k) => getApiKeyStatus(k) !== 'REVOKED' && Boolean(selectedKeyIds[k.id]))
			.map((k) => k.id)
	);
	const allVisibleSelected = $derived(
		selectableVisibleKeys.length > 0 &&
			selectableVisibleKeys.every((k) => Boolean(selectedKeyIds[k.id]))
	);
	const someVisibleSelected = $derived(
		selectableVisibleKeys.some((k) => Boolean(selectedKeyIds[k.id])) && !allVisibleSelected
	);

	const apiKeySummaryParts = $derived.by(() => {
		if (!hasLoaded || apiKeys.length === 0) return null;
		let active = 0;
		let expired = 0;
		let revoked = 0;
		for (const key of apiKeys) {
			const status = getApiKeyStatus(key);
			if (status === 'REVOKED') revoked += 1;
			else if (status === 'EXPIRED') expired += 1;
			else active += 1;
		}
		const parts: Array<{ count: number; label: string }> = [{ count: active, label: 'active' }];
		if (expired > 0) parts.push({ count: expired, label: 'expired' });
		if (revoked > 0) parts.push({ count: revoked, label: 'revoked' });
		return parts;
	});

	const newKeyRoleDescription = $derived(
		newKeyRole === 'ADMIN'
			? 'Full administrative access including server settings, guardrails, webhooks, and accounts.'
			: 'Read-only access to playback history, library stats, and user endpoints.'
	);

	function buildExpiryPreview(preset: ApiKeyExpiryPreset, customDate: string) {
		if (preset === 'never') {
			return {
				text: 'Never expires — revoke manually at any time.',
				timestamp: null as string | null
			};
		}
		if (preset === 'custom' && !customDate) {
			return {
				text: 'Pick a future calendar date in your configured time zone.',
				timestamp: null as string | null
			};
		}
		const resolved = resolveApiKeyExpiresAtMs(
			preset,
			customDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (resolved === null || Number.isNaN(resolved)) {
			return { text: 'Choose a future date.', timestamp: null as string | null };
		}
		return { text: 'Expires', timestamp: formatTimestamp(resolved, preferencesStore.prefs) };
	}

	const newKeyExpiryPreview = $derived(buildExpiryPreview(newKeyExpiryPreset, newKeyCustomDate));
	const rotateKeyExpiryPreview = $derived(
		buildExpiryPreview(rotateKeyExpiryPreset, rotateKeyCustomDate)
	);

	function apiKeyStatusLabel(status: ReturnType<typeof getApiKeyStatus>): string {
		switch (status) {
			case 'ACTIVE':
				return 'Active';
			case 'EXPIRED':
				return 'Expired';
			case 'REVOKED':
				return 'Revoked';
		}
	}

	function inferApiKeyExpiryPreset(key: ApiKeyResponse): ApiKeyExpiryPreset {
		if (key.expiresAtMs == null) return 'never';
		const lifetimeDays = Math.round((key.expiresAtMs - key.createdAtMs) / 86_400_000);
		if (Math.abs(lifetimeDays - 7) <= 1) return '7d';
		if (Math.abs(lifetimeDays - 30) <= 2) return '30d';
		if (Math.abs(lifetimeDays - 90) <= 2) return '90d';
		if (Math.abs(lifetimeDays - 365) <= 3) return '365d';
		return '90d';
	}

	function scrollToRevealRevokedKeys() {
		cancelRevokedRevealScroll?.();
		cancelRevokedRevealScroll = null;
		if (
			!revokedKeysToggleEl ||
			typeof window === 'undefined' ||
			typeof window.scrollTo !== 'function'
		) {
			return;
		}

		const toggleRect = revokedKeysToggleEl.getBoundingClientRect();
		const rowCount = settledRevokedApiKeys.length;
		const rowHeightPx = 71;
		const bottomInset = window.innerWidth < 768 ? 90 : 0;
		const visibleViewportBottom = window.innerHeight - bottomInset;
		const estimatedRevealPx = rowCount > 5 ? 5.5 * rowHeightPx : rowCount * rowHeightPx + 16;
		const neededScroll = Math.max(0, toggleRect.bottom + estimatedRevealPx - visibleViewportBottom);
		const maxScrollKeepingHeader = Math.max(0, toggleRect.top - 72);
		const delta = Math.min(neededScroll, maxScrollKeepingHeader);
		if (delta < 4) return;

		const startY = window.scrollY;
		if (prefersReducedMotion() || typeof requestAnimationFrame !== 'function') {
			window.scrollTo(0, startY + delta);
			return;
		}

		const duration = 260;
		const startTime = performance.now();
		let rafId: number | null = null;
		let stopped = false;

		const stop = () => {
			if (stopped) return;
			stopped = true;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			window.removeEventListener('wheel', stop);
			window.removeEventListener('touchstart', stop);
			if (cancelRevokedRevealScroll === stop) cancelRevokedRevealScroll = null;
		};

		window.addEventListener('wheel', stop, { passive: true });
		window.addEventListener('touchstart', stop, { passive: true });
		cancelRevokedRevealScroll = stop;

		const step = (now: number) => {
			if (stopped) return;
			const progress = Math.min(1, Math.max(0, (now - startTime) / duration));
			window.scrollTo(0, startY + delta * easeOutQuart(progress));
			if (progress < 1) {
				rafId = requestAnimationFrame(step);
			} else {
				stop();
			}
		};

		rafId = requestAnimationFrame(step);
	}

	function toggleRevokedKeys() {
		const next = !revokedKeysExpanded;
		revokedKeysExpanded = next;
		if (next) {
			scrollToRevealRevokedKeys();
		} else {
			cancelRevokedRevealScroll?.();
		}
	}

	function clearRevokeSettleTimers() {
		for (const timer of revokeSettleTimers.values()) clearTimeout(timer);
		revokeSettleTimers.clear();
		pinnedRevokedKeyIds = {};
	}

	function pinRevokedKey(id: string) {
		const existing = revokeSettleTimers.get(id);
		if (existing) {
			clearTimeout(existing);
			revokeSettleTimers.delete(id);
		}
		pinnedRevokedKeyIds = { ...pinnedRevokedKeyIds, [id]: true };
	}

	function scheduleRevokedKeySettle(id: string) {
		const existing = revokeSettleTimers.get(id);
		if (existing) clearTimeout(existing);
		const timer = setTimeout(() => {
			revokeSettleTimers.delete(id);
			if (!(id in pinnedRevokedKeyIds)) return;
			const next = { ...pinnedRevokedKeyIds };
			delete next[id];
			pinnedRevokedKeyIds = next;
		}, API_KEY_REVOKE_SETTLE_MS);
		revokeSettleTimers.set(id, timer);
	}

	function openRotateKeyModal(key: ApiKeyResponse) {
		rotateKeyTarget = key;
		rotateKeyExpiryPreset = inferApiKeyExpiryPreset(key);
		rotateKeyCustomDate = '';
		rotateKeyError = null;
		rotateKeyOpen = true;
	}

	async function handleCreateKey(e: SubmitEvent) {
		e.preventDefault();
		createKeyError = null;
		const expiresAtMs = resolveApiKeyExpiresAtMs(
			newKeyExpiryPreset,
			newKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (Number.isNaN(expiresAtMs)) {
			createKeyError = 'Expiration date must be a valid future date.';
			return;
		}
		keySubmitting = true;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/api-keys', {
					body: {
						name: newKeyName.trim(),
						role: newKeyRole,
						expiresAtMs
					}
				})
			);
			createdRawKey = res.rawKey;
			createdRawKeyMode = 'created';
			copied = false;
			createKeyOpen = false;
			newKeyName = '';
			newKeyRole = 'USER';
			newKeyExpiryPreset = 'never';
			newKeyCustomDate = '';
			badgePulses.trigger(`api-key:${res.apiKey.id}`);
			await onRefreshKeys();
		} catch (err) {
			createKeyError = err instanceof MiruApiError ? err.detail : 'Failed to create API key';
		} finally {
			keySubmitting = false;
		}
	}

	async function handleRotateKey(e: SubmitEvent) {
		e.preventDefault();
		const target = rotateKeyTarget;
		if (!target || rotateKeySubmitting) return;
		rotateKeyError = null;
		const expiresAtMs = resolveApiKeyExpiresAtMs(
			rotateKeyExpiryPreset,
			rotateKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (Number.isNaN(expiresAtMs)) {
			rotateKeyError = 'Expiration date must be a valid future date.';
			return;
		}
		rotateKeySubmitting = true;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/api-keys/{id}/rotate', {
					params: { path: { id: target.id } },
					body: { expiresAtMs }
				})
			);
			createdRawKey = res.rawKey;
			createdRawKeyMode = 'rotated';
			copied = false;
			rotateKeyOpen = false;
			pinRevokedKey(target.id);
			badgePulses.trigger(`api-key:${res.apiKey.id}`);
			badgePulses.trigger(`api-key:${target.id}`);
			await onRefreshKeys();
			scheduleRevokedKeySettle(target.id);
		} catch (err) {
			rotateKeyError = err instanceof MiruApiError ? err.detail : 'Failed to rotate API key';
		} finally {
			rotateKeySubmitting = false;
		}
	}

	/** Revokes the key. Resolves to the reason when that did not work, which keeps the confirmation open. */
	async function handleRevokeKey(id: string): Promise<string | null> {
		try {
			const res = await api.DELETE('/api/v1/admin/api-keys/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
			if (id in selectedKeyIds) {
				const next = { ...selectedKeyIds };
				delete next[id];
				selectedKeyIds = next;
			}
			pinRevokedKey(id);
			badgePulses.trigger(`api-key:${id}`);
			await onRefreshKeys();
			scheduleRevokedKeySettle(id);
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to revoke API key';
		}
	}

	function toggleKeySelected(id: string, checked: boolean) {
		if (checked) {
			selectedKeyIds = { ...selectedKeyIds, [id]: true };
		} else if (id in selectedKeyIds) {
			const next = { ...selectedKeyIds };
			delete next[id];
			selectedKeyIds = next;
		}
	}

	function toggleSelectAllVisible(checked: boolean) {
		const next = { ...selectedKeyIds };
		for (const key of selectableVisibleKeys) {
			if (checked) next[key.id] = true;
			else delete next[key.id];
		}
		selectedKeyIds = next;
	}

	function clearApiKeyFilters() {
		searchQuery = '';
		roleFilter = 'ALL';
	}

	async function handleBulkRevoke(): Promise<string | null> {
		const targetIds = [...activeSelectedIds];
		if (targetIds.length === 0) return null;
		const succeeded: string[] = [];
		const errors: string[] = [];
		const results = await Promise.allSettled(
			targetIds.map(async (id) => {
				const res = await api.DELETE('/api/v1/admin/api-keys/{id}', {
					params: { path: { id } }
				});
				if (res.error) throw new MiruApiError(res.response.status, res.error);
				return id;
			})
		);
		for (const result of results) {
			if (result.status === 'fulfilled') {
				succeeded.push(result.value);
			} else {
				const reason = result.reason;
				errors.push(reason instanceof MiruApiError ? reason.detail : 'Failed to revoke API key');
			}
		}
		if (succeeded.length > 0) {
			const nextSelected = { ...selectedKeyIds };
			for (const id of succeeded) {
				delete nextSelected[id];
				pinRevokedKey(id);
				badgePulses.trigger(`api-key:${id}`);
			}
			selectedKeyIds = nextSelected;
			await onRefreshKeys();
			for (const id of succeeded) scheduleRevokedKeySettle(id);
		}
		if (errors.length > 0) {
			return `Revoked ${succeeded.length} of ${targetIds.length} keys: ${errors[0]}`;
		}
		return null;
	}

	function revokeKeyDescription(key: ApiKeyResponse): string {
		const lastUsed = key.lastUsedAtMs
			? `It was last used ${formatTimestamp(key.lastUsedAtMs, preferencesStore.prefs)}.`
			: 'It has not been used yet.';
		const expired = Boolean(key.expiresAtMs && key.expiresAtMs <= Date.now());
		if (expired) {
			return `This ${key.role.toLowerCase()} key is already expired, and revoking marks it permanently inactive. ${lastUsed} This can't be undone.`;
		}
		return `Anything that signs in with this ${key.role.toLowerCase()} key stops working at once. ${lastUsed} This can't be undone: to reconnect, create a new key.`;
	}

	async function copyKey() {
		if (!createdRawKey) return;
		try {
			await navigator.clipboard.writeText(createdRawKey);
			copied = true;
		} catch {
			// ignore clipboard permission issues
		}
	}

	onDestroy(() => {
		clearRevokeSettleTimers();
		cancelRevokedRevealScroll?.();
		cancelRevokedRevealScroll = null;
	});
</script>

<!-- API Keys -->
<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<KeyRound class="h-4 w-4 shrink-0 text-fg-secondary" />
				<h2 class="font-heading text-sm font-semibold text-fg-primary">API Keys</h2>
				{#if apiKeySummaryParts}
					<span
						data-testid="api-keys-summary"
						class="rounded-md bg-elevated px-2 py-0.5 text-xs text-fg-muted"
					>
						{#each apiKeySummaryParts as part, idx (part.label)}{#if idx > 0}{' · '}{/if}<span class="font-mono font-medium text-fg-secondary tabular-nums">{part.count}</span>{' '}{part.label}{/each}
					</span>
				{/if}
			</div>
			<p class="mt-1 text-xs text-fg-muted text-pretty">
				Authenticate scripts, widgets, or integrations via the <code class="font-mono">X-Api-Key</code> or <code class="font-mono">Authorization: Bearer</code> header. Keys are hashed at rest and shown once.
			</p>
		</div>
		<Button
			variant="primary"
			size="sm"
			onclick={() => {
				createKeyError = null;
				createKeyOpen = true;
			}}
			class="shrink-0 self-start"
		>
			<KeyRound class="h-3.5 w-3.5" />
			New API Key
		</Button>
	</div>

	{#if createdRawKey}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			class="flex flex-col gap-3 border-b border-border bg-success-soft px-4 py-3.5 sm:flex-row sm:items-end sm:justify-between"
		>
			<div class="min-w-0 flex-1">
				<p class="font-heading text-xs font-semibold text-success text-pretty">
					{createdRawKeyMode === 'rotated'
						? "API key rotated — copy the new secret now, it won't be shown again"
						: "API key created — copy it now, it won't be shown again"}
				</p>
				<p class="mt-2 select-all break-all rounded-lg border border-success/25 bg-surface/85 px-3 py-2 font-mono text-xs font-semibold text-fg-primary">
					{createdRawKey}
				</p>
			</div>
			<div class="flex shrink-0 items-center gap-2">
				<Button variant="outline" size="sm" onclick={copyKey} class="min-h-11 flex-1 sm:flex-none md:min-h-8">
					<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
						<span class="miru-icon-swap-layer" data-active={copied ? 'true' : 'false'}>
							<Check class="h-3.5 w-3.5 text-success" />
						</span>
						<span class="miru-icon-swap-layer" data-active={!copied ? 'true' : 'false'}>
							<Copy class="h-3.5 w-3.5" />
						</span>
					</span>
					<span>{copied ? 'Copied' : 'Copy Key'}</span>
				</Button>
				<Button
					variant="ghost"
					size="sm"
					onclick={() => {
						createdRawKey = null;
						copied = false;
					}}
					aria-label="Dismiss API key banner"
					class="min-h-11 md:min-h-8"
				>
					<X class="h-3.5 w-3.5" />
					Dismiss
				</Button>
			</div>
		</div>
	{/if}

	{#if loading && !hasLoaded}
		<div role="status" aria-busy="true" class="divide-y divide-border">
			<span class="sr-only">Loading API keys…</span>
			{#each [0, 1, 2] as idx (idx)}
				<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<Skeleton class="h-4 w-32" />
							<Skeleton tone="muted" rounded="md" class="h-5 w-14" />
						</div>
						<Skeleton tone="muted" class="h-3.5 w-56 max-w-full" />
					</div>
					<div class="flex items-center gap-2">
						<Skeleton rounded="full" class="h-6 w-16" />
						<Skeleton tone="muted" rounded="lg" class="h-8 w-20 shrink-0" />
						<Skeleton tone="muted" rounded="lg" class="h-8 w-16 shrink-0" />
					</div>
				</div>
			{/each}
		</div>
	{:else if apiKeys.length === 0}
		<div class="p-4">
			<EmptyState
				compact
				title="No API keys yet"
				description="Tools like Kometa, Seerr, or Grafana authenticate with an API key."
			/>
		</div>
	{:else}
		{#if primaryApiKeys.length > 0}
			{#if showManageToolbar}
				<div
					data-testid="api-keys-toolbar"
					class="flex flex-col gap-2.5 border-b border-border bg-elevated/35 px-4 py-2.5 sm:flex-row sm:flex-wrap sm:items-center sm:justify-between"
				>
					<div class="flex min-w-0 flex-1 flex-wrap items-center gap-2">
						{#if selectableVisibleKeys.length > 0}
							<label class="inline-flex min-h-9 cursor-pointer items-center gap-2 rounded-md px-1 text-xs font-medium text-fg-secondary hover:text-fg-primary">
								<Checkbox
									aria-label="Select all visible API keys"
									checked={allVisibleSelected}
									indeterminate={someVisibleSelected}
									onCheckedChange={toggleSelectAllVisible}
								/>
								<span class="sr-only sm:not-sr-only">Select all</span>
							</label>
						{/if}

						<div class="relative min-w-0 flex-1 sm:max-w-xs">
							<Search
								aria-hidden="true"
								class="pointer-events-none absolute top-1/2 left-2.5 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
							/>
							<input
								type="search"
								bind:value={searchQuery}
								placeholder="Filter API keys…"
								aria-label="Filter API keys"
								class="h-8 w-full rounded-lg border border-input-border bg-canvas pr-8 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							{#if searchQuery}
								<button
									type="button"
									aria-label="Clear API key search"
									onclick={() => (searchQuery = '')}
									class="absolute top-1/2 right-1 inline-flex h-6 w-6 -translate-y-1/2 cursor-pointer items-center justify-center rounded text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
								>
									<X class="h-3.5 w-3.5" aria-hidden="true" />
								</button>
							{/if}
						</div>

						<SegmentedControl
							options={ROLE_FILTER_OPTIONS}
							value={roleFilter}
							onchange={(next) => (roleFilter = next)}
							label="Filter API keys by role"
						/>
					</div>

					{#if activeSelectedIds.length > 0}
						<div
							data-testid="api-keys-bulk-actions"
							class="flex flex-wrap items-center gap-2"
						>
							<span class="font-mono text-xs font-medium text-fg-secondary tabular-nums">
								{activeSelectedIds.length} selected
							</span>
							<Button
								type="button"
								variant="ghost"
								size="sm"
								onclick={() => (selectedKeyIds = {})}
							>
								Clear
							</Button>
							<ConfirmDestructiveButton
								id="bulk-revoke-api-keys"
								title={`Revoke ${activeSelectedIds.length} API ${activeSelectedIds.length === 1 ? 'key' : 'keys'}?`}
								description={`Anything authenticating with these ${activeSelectedIds.length} selected ${activeSelectedIds.length === 1 ? 'key' : 'keys'} will stop working immediately. This can't be undone.`}
								confirmLabel={`Revoke ${activeSelectedIds.length} ${activeSelectedIds.length === 1 ? 'key' : 'keys'}`}
								busyLabel="Revoking…"
								triggerLabel={`Revoke ${activeSelectedIds.length} selected API keys`}
								holdToConfirm
								onconfirm={handleBulkRevoke}
							>
								Revoke selected
							</ConfirmDestructiveButton>
						</div>
					{/if}
				</div>
			{/if}

			{#if filteredPrimaryApiKeys.length === 0}
				<div class="p-4">
					<EmptyState
						compact
						title="No API keys match these filters"
						description={hasActiveFilters
							? 'Try a different key name, prefix, or role filter.'
							: undefined}
						action={hasActiveFilters
							? { label: 'Clear filters', onclick: clearApiKeyFilters }
							: undefined}
					/>
				</div>
			{:else}
				<div class="divide-y divide-border">
					{#each filteredPrimaryApiKeys as key (key.id)}
						{@const status = getApiKeyStatus(key)}
						{@const revoked = status === 'REVOKED'}
						{@const expired = status === 'EXPIRED'}
						<div
							animate:flip={{
								duration: (d) => motionDuration(Math.min(380, Math.max(240, Math.sqrt(d) * 16))),
								easing: easeOutQuart
							}}
							out:modalBanner={{ duration: 220, slideY: 0 }}
							class="flex flex-col gap-3 bg-surface px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between"
						>
							<div class="flex min-w-0 flex-1 items-start gap-3">
								{#if showManageToolbar}
									<div class="pt-0.5">
										<Checkbox
											aria-label={`Select API key ${key.name}`}
											checked={Boolean(selectedKeyIds[key.id])}
											disabled={revoked}
											onCheckedChange={(checked) => toggleKeySelected(key.id, checked)}
										/>
									</div>
								{/if}
								<div class="min-w-0 flex-1">
									<div class="flex flex-wrap items-center gap-1.5">
										<p
											class={cn(
												'font-heading text-sm font-semibold text-pretty',
												revoked || expired ? 'text-fg-muted line-through' : 'text-fg-primary'
											)}
										>
											{key.name}
										</p>
										<Tag tone={key.role === 'ADMIN' ? 'primary' : 'neutral'}>
											{key.role === 'ADMIN' ? 'Admin' : 'User'}
										</Tag>
									</div>
									<p class="mt-1 text-xs text-fg-muted text-pretty">
										<span class="font-mono">{key.keyPrefix}…</span>{#if revoked} · Revoked <Timestamp at={key.revokedAtMs} />{#if key.lastUsedAtMs} · Last used <Timestamp at={key.lastUsedAtMs} />{/if}{:else} · {#if key.lastUsedAtMs}Last used <Timestamp at={key.lastUsedAtMs} />{:else}Never used{/if} · {formatApiKeyExpiry(key.expiresAtMs, Date.now(), preferencesStore.prefs)}{/if}
									</p>
								</div>
							</div>
							<div class="flex flex-wrap items-center justify-between gap-2 sm:shrink-0 sm:justify-end">
								<StatusBadge
									tone={revoked ? 'danger' : expired ? 'warning' : 'success'}
									confirmPulse={badgePulses.get(`api-key:${key.id}`)}
								>
									{apiKeyStatusLabel(status)}
								</StatusBadge>
								{#if !revoked}
									<div class="flex items-center gap-2">
										<Button
											type="button"
											variant="outline"
											size="sm"
											aria-label={`Rotate API key ${key.name}`}
											onclick={() => openRotateKeyModal(key)}
											class="min-h-11 md:min-h-8"
										>
											<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
											Rotate
										</Button>
										<ConfirmDestructiveButton
											id={`revoke-key-${key.id}`}
											title={`Revoke API key '${key.name}'?`}
											target={`${key.keyPrefix}…`}
											description={revokeKeyDescription(key)}
											confirmLabel="Revoke API key"
											busyLabel="Revoking…"
											triggerLabel={`Revoke API key ${key.name}`}
											quiet
											holdToConfirm
											onconfirm={() => handleRevokeKey(key.id)}
										>
											Revoke
										</ConfirmDestructiveButton>
									</div>
								{/if}
							</div>
						</div>
					{/each}
				</div>
			{/if}
		{:else if settledRevokedApiKeys.length > 0}
			<div class="px-4 py-4 text-xs text-fg-muted">
				No active API keys. Create a new key above, or inspect previously revoked keys below.
			</div>
		{/if}

		{#if settledRevokedApiKeys.length > 0}
			<div class="border-t border-border">
				<button
					bind:this={revokedKeysToggleEl}
					type="button"
					data-testid="revoked-api-keys-toggle"
					aria-expanded={revokedKeysExpanded}
					aria-controls="admin-revoked-api-keys"
					onclick={toggleRevokedKeys}
					class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-3 bg-elevated/40 px-4 py-2.5 text-left transition-colors hover:bg-elevated/75 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring md:min-h-9"
				>
					<span class="flex items-center gap-2">
						<span class="font-heading text-xs font-semibold text-fg-secondary">Revoked keys</span>
						<span class="rounded-md bg-subtle px-1.5 py-0.5 font-mono text-xs text-fg-muted tabular-nums">
							{settledRevokedApiKeys.length}
						</span>
					</span>
					<span class="inline-flex items-center gap-1.5 text-xs font-medium text-fg-muted">
						<span>{revokedKeysExpanded ? 'Hide' : 'Show'}</span>
						<ChevronDown
							aria-hidden="true"
							class={cn(
								'h-3.5 w-3.5 transition-transform duration-200 ease-[var(--ease-in-out)] motion-reduce:transition-none',
								revokedKeysExpanded && 'rotate-180'
							)}
						/>
					</span>
				</button>

				{#if revokedKeysExpanded}
					<div
						id="admin-revoked-api-keys"
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						class="divide-y divide-border border-t border-border"
					>
						{#each settledRevokedApiKeys as key (key.id)}
							<div
								in:modalBanner={{ duration: 220, slideY: 0 }}
								class="flex flex-col gap-2.5 bg-elevated/20 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between sm:gap-3"
							>
								<div class="min-w-0 flex-1">
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="font-heading text-sm font-semibold text-fg-muted line-through text-pretty">
											{key.name}
										</p>
										<Tag tone={key.role === 'ADMIN' ? 'primary' : 'neutral'}>
											{key.role === 'ADMIN' ? 'Admin' : 'User'}
										</Tag>
									</div>
									<p class="mt-1 text-xs text-fg-muted text-pretty">
										<span class="font-mono">{key.keyPrefix}…</span> · Revoked <Timestamp at={key.revokedAtMs} />{#if key.lastUsedAtMs} · Last used <Timestamp at={key.lastUsedAtMs} />{/if}
									</p>
								</div>
								<div class="flex shrink-0 items-center gap-2">
									<StatusBadge tone="danger">
										{apiKeyStatusLabel('REVOKED')}
									</StatusBadge>
								</div>
							</div>
						{/each}
					</div>
				{/if}
			</div>
		{/if}
	{/if}
</section>

<!-- Create API Key Modal -->
<Modal
	bind:open={createKeyOpen}
	onOpenChange={(v) => {
		if (keySubmitting) return;
		createKeyOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !createKeyOpen) createKeyError = null;
	}}
	size="md"
	busy={keySubmitting}
	onsubmit={handleCreateKey}
	autoFocusSelector="#new-api-key-name-input"
	title="Create API Key"
	description="Authenticate scripts, widgets, or integrations like Kometa and Seerr"
>
	{#snippet banner()}
		{#if createKeyError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{createKeyError}
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-4">
		{#if authStore.authMode === 'none'}
			<div
				role="note"
				class="flex items-start gap-2.5 rounded-xl border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
				<p class="text-pretty">
					<strong class="font-heading font-semibold text-fg-primary">Authentication is disabled</strong>
					(<code class="font-mono text-fg-primary">AUTH_MODE=none</code>). All API requests currently have full admin access, including <span class="font-medium text-fg-primary">User</span> keys. Key validation and role restrictions apply automatically once you switch to <code class="font-mono text-fg-primary">local</code> or <code class="font-mono text-fg-primary">oidc</code> auth.
				</p>
			</div>
		{/if}

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Key Name</span>
			<input
				id="new-api-key-name-input"
				type="text"
				required
				placeholder="e.g. Homepage Widget"
				bind:value={newKeyName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<div class="flex flex-col gap-1.5">
			<span class="font-heading text-xs font-semibold text-fg-primary">Role</span>
			<SegmentedControl
				options={ROLE_OPTIONS}
				value={newKeyRole}
				onchange={(role) => (newKeyRole = role)}
				label="API key role"
				fullWidth
			/>
			<span class="text-xs text-fg-muted text-pretty">{newKeyRoleDescription}</span>
		</div>

		<div class="flex flex-col gap-1">
			<label for="new-api-key-expiry" class="font-heading text-xs font-semibold text-fg-primary">
				Expiration
			</label>
			<Select
				id="new-api-key-expiry"
				options={API_KEY_EXPIRY_PRESETS}
				bind:value={newKeyExpiryPreset}
				openUpOnMobile
			/>
			<span class="text-xs text-fg-muted">
				{#if newKeyExpiryPreview.timestamp}
					{newKeyExpiryPreview.text} <span class="font-mono tabular-nums">{newKeyExpiryPreview.timestamp}</span>.
				{:else}
					{newKeyExpiryPreview.text}
				{/if}
			</span>
		</div>

		{#if newKeyExpiryPreset === 'custom'}
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Custom Expiration Date</span>
				<input
					type="date"
					required
					bind:value={newKeyCustomDate}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
		{/if}
	</div>

	{#snippet footer()}
		<span class="text-xs text-fg-muted">The raw key is shown once after creation.</span>
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={keySubmitting}
				onclick={() => (createKeyOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={keySubmitting}>
				{keySubmitting ? 'Generating…' : 'Generate API Key'}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Rotate API Key Modal -->
<Modal
	bind:open={rotateKeyOpen}
	onOpenChange={(v) => {
		if (rotateKeySubmitting) return;
		rotateKeyOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !rotateKeyOpen) {
			rotateKeyError = null;
			rotateKeyTarget = null;
		}
	}}
	size="md"
	busy={rotateKeySubmitting}
	onsubmit={handleRotateKey}
	title="Rotate API Key"
	description={rotateKeyTarget && getApiKeyStatus(rotateKeyTarget) === 'EXPIRED'
		? "Issue a fresh active secret using this key's name and role."
		: 'Issue a replacement secret and immediately revoke the current key.'}
>
	{#snippet banner()}
		{#if rotateKeyError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{rotateKeyError}
			</div>
		{/if}
	{/snippet}

	{#if rotateKeyTarget}
		{@const rotateTargetStatus = getApiKeyStatus(rotateKeyTarget)}
		<div class="flex flex-col gap-4">
			<div class="flex items-start justify-between gap-3 rounded-xl bg-elevated/60 px-3.5 py-2.5">
				<div class="min-w-0 flex-1">
					<div class="flex flex-wrap items-center gap-1.5">
						<p class="font-heading text-sm font-semibold text-fg-primary text-pretty">
							{rotateKeyTarget.name}
						</p>
						<Tag tone={rotateKeyTarget.role === 'ADMIN' ? 'primary' : 'neutral'}>
							{rotateKeyTarget.role === 'ADMIN' ? 'Admin' : 'User'}
						</Tag>
					</div>
					<p class="mt-0.5 font-mono text-xs text-fg-muted">
						{rotateKeyTarget.keyPrefix}…
					</p>
				</div>
				<StatusBadge
					tone={rotateTargetStatus === 'EXPIRED' ? 'warning' : 'success'}
					class="shrink-0"
				>
					{apiKeyStatusLabel(rotateTargetStatus)}
				</StatusBadge>
			</div>

			{#if rotateTargetStatus === 'EXPIRED'}
				<div
					role="note"
					class="rounded-xl bg-elevated/45 px-3.5 py-2.5 text-xs text-fg-secondary text-pretty"
				>
					This key has expired. Rotating issues a fresh active secret with the same name and role, and archives the expired key under <strong class="font-heading font-semibold text-fg-primary">Revoked keys</strong>.
				</div>
			{:else}
				<div
					role="note"
					class="flex items-start gap-2.5 rounded-xl border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs text-fg-secondary"
				>
					<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
					<p class="text-pretty">
						<strong class="font-heading font-semibold text-fg-primary">Current key stops working immediately.</strong>
						Rotating revokes <code class="font-mono text-fg-primary">{rotateKeyTarget.keyPrefix}…</code> as soon as the replacement is generated — update any integrations using it with the new secret.
					</p>
				</div>
			{/if}

			<div class="flex flex-col gap-1">
				<label for="rotate-api-key-expiry" class="font-heading text-xs font-semibold text-fg-primary">
					New Expiration
				</label>
				<Select
					id="rotate-api-key-expiry"
					options={API_KEY_EXPIRY_PRESETS}
					bind:value={rotateKeyExpiryPreset}
					openUpOnMobile
				/>
				<span class="text-xs text-fg-muted">
					{#if rotateKeyExpiryPreview.timestamp}
						{rotateKeyExpiryPreview.text} <span class="font-mono tabular-nums">{rotateKeyExpiryPreview.timestamp}</span>.
					{:else}
						{rotateKeyExpiryPreview.text}
					{/if}
				</span>
			</div>

			{#if rotateKeyExpiryPreset === 'custom'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Custom Expiration Date</span>
					<input
						type="date"
						required
						bind:value={rotateKeyCustomDate}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
				</label>
			{/if}
		</div>
	{/if}

	{#snippet footer()}
		<span class="text-xs text-fg-muted">The new raw key is shown once after rotation.</span>
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={rotateKeySubmitting}
				onclick={() => (rotateKeyOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={rotateKeySubmitting}>
				{rotateKeySubmitting ? 'Rotating…' : 'Rotate API Key'}
			</Button>
		</div>
	{/snippet}
</Modal>
