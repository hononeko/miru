<script lang="ts">
	import type { MediaSeerrRequestDto } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { formatCalendarDate, formatDateTime, formatIsoDateInTimeZone } from '$lib/format/datetime';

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
</script>

{#if primarySeerrRequest}
	{@const primaryDate = formatSeerrRequestDate(primarySeerrRequest.requestedAtMs)}
	{@const primaryHref = seerrRequesterHref(primarySeerrRequest)}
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
			{#if primarySeerrRequest.is4k}
				<Tag tone="accent" mono>4K</Tag>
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
				{#each extraSeerrRequests as req (req.requestId)}
					{@const reqDate = formatSeerrRequestDate(req.requestedAtMs)}
					{@const reqHref = seerrRequesterHref(req)}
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
						{#if req.is4k}
							<Tag tone="accent" mono>4K</Tag>
						{/if}
					</li>
				{/each}
			</ul>
		{/if}
	</div>
{/if}
