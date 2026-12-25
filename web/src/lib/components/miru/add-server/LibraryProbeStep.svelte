<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import type { DiscoveredServerLibraryDto } from '$api/types';
	import LibrarySelectionList from '$components/miru/LibrarySelectionList.svelte';
	import Button from '$components/ui/Button.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { pluralize } from '$lib/format/numbers';
	import { modalBanner } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		mode: 'scanning' | 'select';
		heading?: string;
		subtitle?: string;
		serverName?: string;
		serverBaseUrl?: string;
		libraries?: ReadonlyArray<DiscoveredServerLibraryDto>;
		excludedKeys?: ReadonlySet<string>;
		librariesUnavailable?: boolean;
		rescanning?: boolean;
		disabled?: boolean;
		onRetryScan?: () => void;
		onChangeExcludedKeys?: (next: Set<string>) => void;
		onBannerTransitionStart?: () => void;
		onBannerTransitionEnd?: () => void;
	};

	let {
		mode,
		heading = 'Scanning libraries…',
		subtitle = 'Fetching library sections and item counts.',
		serverName = '',
		serverBaseUrl = '',
		libraries = [],
		excludedKeys = new Set<string>(),
		librariesUnavailable = false,
		rescanning = false,
		disabled = false,
		onRetryScan,
		onChangeExcludedKeys,
		onBannerTransitionStart,
		onBannerTransitionEnd
	}: Props = $props();
</script>

{#snippet scanningSkeleton(title: string, desc: string)}
	<div role="status" aria-busy="true" class="flex flex-col gap-4 py-1">
		<div class="flex items-center gap-2.5">
			<Loader2 class="h-4 w-4 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none" aria-hidden="true" />
			<div class="min-w-0">
				<p class="font-heading text-sm font-semibold text-fg-primary">{title}</p>
				<p class="text-xs text-fg-muted">{desc}</p>
			</div>
		</div>
		<div class="divide-y divide-border/70 overflow-hidden rounded-xl bg-elevated/45">
			{#each [0, 1, 2, 3] as idx (idx)}
				<div class="flex items-center justify-between gap-3 px-3.5 py-3">
					<div class="flex items-center gap-3">
						<Skeleton rounded="lg" class="h-8 w-8" />
						<div class="flex flex-col gap-1.5">
							<Skeleton class="h-3.5 w-36" />
							<Skeleton tone="muted" class="h-3 w-24" />
						</div>
					</div>
					<Skeleton rounded="full" class="h-5 w-9" />
				</div>
			{/each}
		</div>
	</div>
{/snippet}

{#if mode === 'scanning'}
	{@render scanningSkeleton(heading, subtitle)}
{:else}
	<div class="flex flex-col gap-4">
		<div class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-elevated/70 px-3.5 py-2.5">
			<div class="min-w-0 flex-1">
				<p class="truncate font-heading text-sm font-semibold text-fg-primary">
					{serverName || 'Media Server'}
				</p>
				{#if serverBaseUrl}
					<p class="truncate font-mono text-xs text-fg-muted">{serverBaseUrl}</p>
				{/if}
			</div>
			{#if !librariesUnavailable && libraries.length > 0}
				<Tag tone="accent">
					<span class="font-mono tabular-nums">{libraries.length}</span>
					{pluralize(libraries.length, 'library', 'libraries')}
				</Tag>
			{/if}
		</div>

		{#if librariesUnavailable}
			<div
				transition:modalBanner={{ duration: 220 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="status"
				class="flex flex-wrap items-start justify-between gap-3 rounded-lg border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs leading-relaxed text-fg-primary"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<span class="text-pretty">
						Could not fetch libraries from {serverName || 'this server'}. You can retry the scan or connect now and configure library exclusions later in Admin → Servers → Libraries.
					</span>
				</div>
				{#if onRetryScan}
					<Button
						type="button"
						variant="outline"
						size="sm"
						disabled={rescanning}
						onclick={onRetryScan}
					>
						<RefreshCw class={cn('h-3.5 w-3.5', rescanning && 'animate-spin motion-reduce:animate-none')} />
						{rescanning ? 'Scanning…' : 'Retry scan'}
					</Button>
				{/if}
			</div>
		{/if}

		{#if rescanning}
			{@render scanningSkeleton(
				`Scanning libraries on ${serverName || 'server'}…`,
				'Fetching library sections and item counts.'
			)}
		{:else if !librariesUnavailable || libraries.length > 0}
			<LibrarySelectionList
				{libraries}
				{excludedKeys}
				serverName={serverName || null}
				mode="onboarding"
				{disabled}
				liveFetchUnavailable={librariesUnavailable}
				idPrefix="onboard-library"
				emptyTitle="No libraries found on this server"
				emptyDescription="You can still save the connection now; Miru will monitor libraries once they are added."
				onRetry={onRetryScan}
				onChangeExcludedKeys={onChangeExcludedKeys ?? (() => {})}
			/>
		{/if}
	</div>
{/if}
