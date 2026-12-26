<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import { api, unwrap } from '$api/client';
	import type { GuardrailRulesResponse } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { formatCount } from '$lib/format/numbers';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { getActiveGuardrailLabels } from '$lib/trackingIgnore';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		id: string;
		targetName: string;
		serverId?: string | null;
		serverType?: string | null;
		serverName?: string | null;
		activeStreamCount?: number;
		onconfirm: () => Promise<string | null>;
		returnFocusTo?: HTMLElement | null;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		id,
		targetName,
		serverId = null,
		serverType = null,
		serverName = null,
		activeStreamCount = 0,
		onconfirm,
		returnFocusTo = null
	}: Props = $props();

	const guardrailsQuery = createMiruQuery<GuardrailRulesResponse>(() => ({
		key: queryKeys.adminGuardrails(),
		enabled: open && authStore.isAdmin,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fallbackError: 'Failed to load guardrail rules',
		fetcher: (signal) => api.GET('/api/v1/admin/guardrails', { signal }).then(unwrap)
	}));

	const activeGuardrailLabels = $derived(
		getActiveGuardrailLabels(guardrailsQuery.data?.rules)
	);
	const hasServerContext = $derived(Boolean(serverId || serverType || serverName));
</script>

<ConfirmDialog
	bind:open
	{onOpenChange}
	{id}
	tone="warning"
	title={`Turn off tracking for ${targetName}?`}
	confirmLabel="Turn off tracking"
	busyLabel="Updating…"
	{onconfirm}
	{returnFocusTo}
>
	{#snippet targetContent()}
		<div class="mt-2.5 flex flex-wrap items-center justify-between gap-2 rounded-xl bg-elevated px-3 py-2">
			<span class="min-w-0 font-heading text-xs font-semibold text-fg-primary [overflow-wrap:anywhere]">
				{targetName}
			</span>
			{#if hasServerContext}
				<ServerBadge {serverId} {serverType} {serverName} omitRedundantType />
			{/if}
		</div>
	{/snippet}

	{#snippet details()}
		<ul class="space-y-2 text-xs leading-relaxed text-fg-secondary">
			{#if activeStreamCount > 0}
				<li class="flex items-start gap-2">
					<span aria-hidden="true" class="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-warning"></span>
					<span class="min-w-0 text-pretty">
						<strong class="font-semibold text-fg-primary tabular-nums">
							{formatCount(activeStreamCount, 'active stream', 'active streams')}
						</strong>
						will be cleared from Live Activity immediately without saving to history.
					</span>
				</li>
			{/if}
			<li class="flex items-start gap-2">
				<span aria-hidden="true" class="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-fg-muted"></span>
				<div class="min-w-0 flex-1 space-y-1.5">
					<p class="text-pretty">
						Live Activity, playback history, stats, webhooks, and all stream guardrails will be bypassed while tracking is off.
					</p>
					{#if guardrailsQuery.loading && !guardrailsQuery.data}
						<div class="flex items-center gap-2" aria-busy="true">
							<Skeleton class="h-4 w-48 max-w-full" />
							<span class="sr-only">Checking active guardrail rules…</span>
						</div>
					{:else if guardrailsQuery.error && !guardrailsQuery.data}
						<p class="inline-flex items-start gap-1.5 font-medium text-warning">
							<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							<span class="text-pretty">
								Could not check active guardrail rules — all active rules will still be bypassed.
							</span>
						</p>
					{:else if activeGuardrailLabels.length > 0}
						<p class="text-fg-primary text-pretty">
							<span class="font-medium text-warning">Active guardrails bypassed:</span>
							{activeGuardrailLabels.join(', ')}.
						</p>
					{/if}
				</div>
			</li>
			<li class="flex items-start gap-2">
				<span aria-hidden="true" class="mt-1.5 h-1.5 w-1.5 shrink-0 rounded-full bg-fg-muted"></span>
				<span class="min-w-0 text-pretty">
					<strong class="font-semibold text-fg-primary">Existing history is kept.</strong>
					Activity while tracking is off cannot be recovered later.
				</span>
			</li>
		</ul>
	{/snippet}
</ConfirmDialog>
