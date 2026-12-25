<script lang="ts">
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Lock from '@lucide/svelte/icons/lock';
	import Server from '@lucide/svelte/icons/server';
	import type { WebhookEventType, WebhookServerScope } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';

	const REVIEW_EVENTS_CAP = 8;

	type Props = {
		name: string;
		url: string;
		enabled: boolean;
		cooldownSeconds: string;
		hasSigningSecret: boolean;
		authHeaderName: string;
		serverScope: WebhookServerScope;
		serverLabels: ReadonlyArray<string>;
		thresholdTags: ReadonlyArray<string>;
		events: ReadonlyArray<WebhookEventType>;
		showAllEvents: boolean;
	};

	let {
		name,
		url,
		enabled,
		cooldownSeconds,
		hasSigningSecret,
		authHeaderName,
		serverScope,
		serverLabels,
		thresholdTags,
		events,
		showAllEvents = $bindable(false)
	}: Props = $props();

	const visibleEvents = $derived(showAllEvents ? events : events.slice(0, REVIEW_EVENTS_CAP));
	const hiddenCount = $derived(Math.max(0, events.length - visibleEvents.length));
</script>

<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5 text-xs">
	<div class="flex items-center justify-between gap-2 border-b border-border pb-2">
		<span class="font-heading text-xs font-semibold text-fg-primary">Summary</span>
		<span class="font-mono text-xs tabular-nums text-fg-muted">
			Cooldown {cooldownSeconds.trim() || '—'}s
		</span>
	</div>

	<div class="flex flex-wrap items-center gap-1.5">
		<span class="font-heading font-semibold text-fg-primary">
			{name.trim() || 'Untitled Webhook'}
		</span>
		<StatusBadge tone={enabled ? 'success' : 'neutral'}>
			{enabled ? 'Enabled' : 'Disabled'}
		</StatusBadge>
		{#if hasSigningSecret}
			<Tag tone="neutral">
				<Lock class="h-3 w-3" />
				Signed
			</Tag>
		{/if}
		{#if authHeaderName.trim().length > 0}
			<Tag tone="neutral">
				<KeyRound class="h-3 w-3" />
				{authHeaderName.trim()}
			</Tag>
		{/if}
	</div>

	<p class="truncate font-mono text-xs text-fg-muted" title={url}>
		{url.trim()}
	</p>

	<div class="flex flex-wrap items-center gap-1.5">
		{#if serverScope === 'SELECTED'}
			{#each serverLabels as label, idx (`${label}-${idx}`)}
				<Tag tone="neutral">
					<Server class="h-3 w-3" />
					{label}
				</Tag>
			{/each}
		{:else}
			<Tag tone="neutral">All servers</Tag>
		{/if}
		{#each thresholdTags as rule (rule)}
			<Tag tone="accent">{rule}</Tag>
		{/each}
	</div>

	<div class="flex flex-wrap items-center gap-1.5 pt-0.5">
		{#each visibleEvents as ev (ev)}
			<Tag tone="neutral" mono>{ev}</Tag>
		{/each}
		{#if hiddenCount > 0}
			<button
				type="button"
				onclick={() => (showAllEvents = true)}
				class="inline-flex min-h-7 cursor-pointer items-center rounded-md bg-surface px-2 font-mono text-xs font-medium text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				+{hiddenCount} more
			</button>
		{:else if showAllEvents && events.length > REVIEW_EVENTS_CAP}
			<button
				type="button"
				onclick={() => (showAllEvents = false)}
				class="inline-flex min-h-7 cursor-pointer items-center rounded-md bg-surface px-2 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				Show less
			</button>
		{/if}
	</div>
</div>
