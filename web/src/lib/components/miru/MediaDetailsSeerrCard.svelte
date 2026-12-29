<script lang="ts">
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import type { MediaSeerrRequestDto } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { formatCalendarDate, formatDateTime, formatIsoDateInTimeZone } from '$lib/format/datetime';
	import { safeHttpUrl } from '$lib/utils';

	type Props = {
		requests: ReadonlyArray<MediaSeerrRequestDto>;
		itemKey: string;
		onNavigateToUser: () => void;
	};

	let { requests, itemKey, onNavigateToUser }: Props = $props();

	let showAllSeerrRequests = $state(false);
	let lastItemKey: string | null = null;

	$effect(() => {
		if (itemKey !== lastItemKey) {
			lastItemKey = itemKey;
			showAllSeerrRequests = false;
		}
	});

	const primarySeerrRequest = $derived(requests[0] ?? null);
	const extraSeerrRequests = $derived(requests.slice(1));

	function formatSeerrRequestDate(atMs: number | null | undefined): {
		iso: string;
		label: string;
		full: string;
	} | null {
		if (typeof atMs !== 'number' || !Number.isFinite(atMs) || atMs <= 0) return null;
		const prefs = preferencesStore.prefs;
		const isoDay = formatIsoDateInTimeZone(atMs, prefs.timeZone);
		return {
			iso: new Date(atMs).toISOString(),
			label: formatCalendarDate(isoDay, prefs.dateFormat),
			full: formatDateTime(atMs, { ...prefs, relativeTimestamps: false })
		};
	}

	function seerrRequesterHref(req: MediaSeerrRequestDto): string | null {
		if (!authStore.isAdmin || !req.requesterMatched) return null;
		const target = req.miruAccountId ?? req.miruUserId;
		return target ? `/users/${encodeURIComponent(target)}` : null;
	}

	function requestQueueHref(req: MediaSeerrRequestDto): string | null {
		if (!authStore.isAdmin) return null;
		const id = req.id?.trim();
		return id ? `/requests?request=${encodeURIComponent(id)}` : null;
	}

	function requestSourceLabel(req: MediaSeerrRequestDto): string | null {
		const display = req.sourceDisplayName?.trim();
		if (display) return display;
		const type = req.sourceType?.trim().toLowerCase();
		if (type === 'silo') return 'Silo';
		if (type === 'seerr') return 'Seerr';
		return null;
	}
</script>

{#if primarySeerrRequest}
	{@const primaryDate = formatSeerrRequestDate(primarySeerrRequest.requestedAtMs)}
	{@const primaryHref = seerrRequesterHref(primarySeerrRequest)}
	{@const primaryQueueHref = requestQueueHref(primarySeerrRequest)}
	{@const primarySource = requestSourceLabel(primarySeerrRequest)}
	{@const primaryExternalUrl = safeHttpUrl(primarySeerrRequest.externalUrl)}
	<div
		data-testid="media-details-seerr-provenance"
		class="flex flex-col gap-1.5 pt-0.5 text-xs text-fg-secondary"
	>
		<div class="flex flex-wrap items-center gap-x-2 gap-y-1">
			<span class="inline-flex items-center gap-1">
				<span>Requested by</span>
				{#if !authStore.isAdmin}
					<span class="font-medium text-fg-primary">you</span>
				{:else if primaryHref}
					<a
						href={primaryHref}
						onclick={onNavigateToUser}
						class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
					>{primarySeerrRequest.requesterDisplayName}</a>
				{:else}
					<span class="font-medium text-fg-primary">{primarySeerrRequest.requesterDisplayName}</span>
				{/if}
			</span>
			{#if primaryDate}
				<span class="text-fg-muted" aria-hidden="true">·</span>
				<time
					datetime={primaryDate.iso}
					title={primaryDate.full}
					class="font-mono text-fg-muted tabular-nums"
				>{primaryDate.label}</time>
			{/if}
			{#if primarySource}
				<Tag tone="neutral">{primarySource}</Tag>
			{/if}
			{#if primarySeerrRequest.is4k}
				<Tag tone="accent" mono>4K</Tag>
			{/if}
			{#if primaryQueueHref}
				<a
					href={primaryQueueHref}
					onclick={onNavigateToUser}
					class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
				>View in Requests</a>
			{/if}
			{#if primaryExternalUrl}
				<a
					href={primaryExternalUrl}
					target="_blank"
					rel="noopener noreferrer"
					class="inline-flex min-h-9 items-center gap-1 rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
				>
					<span>Open in {primarySource ?? 'Source'}</span>
					<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
				</a>
			{/if}
			{#if extraSeerrRequests.length > 0}
				<button
					type="button"
					aria-expanded={showAllSeerrRequests}
					aria-controls="media-details-seerr-extra-requests"
					onclick={() => (showAllSeerrRequests = !showAllSeerrRequests)}
					class="inline-flex min-h-9 cursor-pointer items-center rounded-md px-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
				>
					{#if showAllSeerrRequests}
						Show less<span class="sr-only"> requests</span>
					{:else}
						+{extraSeerrRequests.length} more<span class="sr-only"> requests</span>
					{/if}
				</button>
			{/if}
		</div>

		{#if showAllSeerrRequests && extraSeerrRequests.length > 0}
			<ul
				id="media-details-seerr-extra-requests"
				data-testid="media-details-seerr-extra-requests"
				class="flex flex-col gap-0.5 rounded-lg bg-surface/75 px-2.5 py-1.5 text-xs text-fg-secondary"
			>
				{#each extraSeerrRequests as req (req.id ?? req.requestId)}
					{@const reqDate = formatSeerrRequestDate(req.requestedAtMs)}
					{@const reqHref = seerrRequesterHref(req)}
					{@const reqQueueHref = requestQueueHref(req)}
					{@const reqSource = requestSourceLabel(req)}
					{@const reqExternalUrl = safeHttpUrl(req.externalUrl)}
					<li class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
						{#if !authStore.isAdmin}
							<span class="inline-flex min-h-7 items-center font-medium text-fg-primary">You</span>
						{:else if reqHref}
							<a
								href={reqHref}
								onclick={onNavigateToUser}
								class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
							>{req.requesterDisplayName}</a>
						{:else}
							<span class="inline-flex min-h-7 items-center font-medium text-fg-primary">{req.requesterDisplayName}</span>
						{/if}
						{#if reqDate}
							<span class="text-fg-muted" aria-hidden="true">·</span>
							<time
								datetime={reqDate.iso}
								title={reqDate.full}
								class="font-mono text-fg-muted tabular-nums"
							>{reqDate.label}</time>
						{/if}
						{#if reqSource}
							<Tag tone="neutral">{reqSource}</Tag>
						{/if}
						{#if req.is4k}
							<Tag tone="accent" mono>4K</Tag>
						{/if}
						{#if reqQueueHref}
							<a
								href={reqQueueHref}
								onclick={onNavigateToUser}
								class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
							>View in Requests</a>
						{/if}
						{#if reqExternalUrl}
							<a
								href={reqExternalUrl}
								target="_blank"
								rel="noopener noreferrer"
								class="inline-flex min-h-7 items-center gap-1 rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<span>Open in {reqSource ?? 'Source'}</span>
								<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
							</a>
						{/if}
					</li>
				{/each}
			</ul>
		{/if}
	</div>
{/if}
