<script lang="ts">
	import ArrowUpCircle from '@lucide/svelte/icons/arrow-up-circle';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import type {
		HealthResponse,
		ReadinessResponse,
		SystemUpdateStatusResponse
	} from '$api/types';
	import { buttonVariants } from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { formatTimestamp } from '$lib/format/datetime';
	import { parseReleaseNotes, type ReleaseNoteInline } from '$lib/releaseNotes';
	import { safeHttpUrl } from '$lib/utils';
	import { preferencesStore } from '$stores/preferences.svelte';

	type Props = {
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
		systemUpdate: SystemUpdateStatusResponse | null;
	};

	let { health, readiness, systemUpdate }: Props = $props();

	let releaseNotesOpen = $state(false);

	const latestRelease = $derived(
		systemUpdate?.updateAvailable ? (systemUpdate.latestRelease ?? null) : null
	);
	const releaseNotesBlocks = $derived(
		releaseNotesOpen && latestRelease ? parseReleaseNotes(latestRelease.body) : []
	);
	const releaseSheetDescription = $derived.by(() => {
		if (!latestRelease) return undefined;
		const installed = health?.version ?? systemUpdate?.currentVersion;
		const parts: string[] = [];
		if (installed) parts.push(`Installed v${installed}`);
		if (latestRelease.publishedAtMs != null) {
			parts.push(`Released ${formatTimestamp(latestRelease.publishedAtMs, preferencesStore.prefs)}`);
		}
		return parts.length > 0 ? parts.join(' · ') : undefined;
	});
	const releaseGitHubHref = $derived(
		safeHttpUrl(latestRelease?.htmlUrl) ?? 'https://github.com/hononeko/miru/releases'
	);

	function formatCheckLabel(name: string, status: string): string {
		const titleName = name.charAt(0).toUpperCase() + name.slice(1).toLowerCase();
		const titleStatus = status.charAt(0).toUpperCase() + status.slice(1).toLowerCase();
		return `${titleName} · ${titleStatus}`;
	}
</script>

{#if readiness || health}
	<section class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-surface px-4 py-3 shadow-xs dark:shadow-none">
		<div class="flex flex-wrap items-center gap-2">
			<span class="font-heading text-xs font-semibold text-fg-primary">System Status</span>
			{#if health?.version}
				<Tag tone="accent" mono>v{health.version}</Tag>
			{/if}
			{#if latestRelease}
				<button
					type="button"
					onclick={() => (releaseNotesOpen = true)}
					class="inline-flex min-h-6 cursor-pointer items-center gap-1.5 rounded-full border border-primary/50 bg-primary-soft px-2.5 py-0.5 font-mono text-xs font-semibold text-primary-text transition-[background-color,border-color,transform,translate,scale] duration-150 hover:border-primary hover:bg-primary/20 active:scale-[0.97] motion-reduce:active:scale-100"
				>
					<ArrowUpCircle class="h-3.5 w-3.5 shrink-0" />
					v{latestRelease.version} available
				</button>
			{/if}
		</div>
		{#if readiness?.checks}
			<div class="flex flex-wrap items-center gap-2">
				{#each Object.entries(readiness.checks) as [name, check] (name)}
					<StatusBadge tone={check.status === 'healthy' ? 'success' : 'danger'}>
						{formatCheckLabel(name, check.status)}
					</StatusBadge>
				{/each}
			</div>
		{/if}
	</section>
{/if}

{#snippet renderReleaseInline(spans: ReleaseNoteInline[])}
	{#each spans as span, idx (idx)}
		{#if span.type === 'bold'}
			<strong class="font-semibold text-fg-primary">{span.text}</strong>
		{:else if span.type === 'code'}
			<code class="rounded bg-elevated px-1 py-0.5 font-mono text-xs text-fg-primary">{span.text}</code>
		{:else if span.type === 'link'}
			<a
				href={span.href}
				target="_blank"
				rel="noopener noreferrer"
				class="text-primary-text underline decoration-primary/40 underline-offset-2 hover:text-accent-hi"
			>
				{span.label}
			</a>
		{:else}
			{span.text}
		{/if}
	{/each}
{/snippet}

<Sheet
	bind:open={releaseNotesOpen}
	onOpenChange={(v) => {
		releaseNotesOpen = v;
	}}
	title={latestRelease ? `Miru v${latestRelease.version}` : 'Release Notes'}
	description={releaseSheetDescription}
>
	{#if latestRelease}
		<div class="flex flex-col gap-4">
			{#if releaseNotesBlocks.length === 0}
				<p class="text-xs text-fg-muted">No release notes provided for this release.</p>
			{:else}
				<div class="flex flex-col gap-3">
					{#each releaseNotesBlocks as block, idx (idx)}
						{#if block.type === 'heading'}
							{#if block.level === 2}
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									{@render renderReleaseInline(block.spans)}
								</h3>
							{:else if block.level === 3}
								<h4 class="font-heading text-xs font-semibold text-fg-primary">
									{@render renderReleaseInline(block.spans)}
								</h4>
							{:else}
								<h5 class="font-heading text-xs font-medium text-fg-secondary">
									{@render renderReleaseInline(block.spans)}
								</h5>
							{/if}
						{:else if block.type === 'list'}
							<ul class="list-disc space-y-1.5 pl-4 text-xs leading-relaxed text-fg-secondary">
								{#each block.items as item, itemIdx (itemIdx)}
									<li>{@render renderReleaseInline(item)}</li>
								{/each}
							</ul>
						{:else}
							<p class="text-xs leading-relaxed text-fg-secondary">
								{@render renderReleaseInline(block.spans)}
							</p>
						{/if}
					{/each}
				</div>
			{/if}

			<div class="border-t border-border pt-3">
				<a
					href={releaseGitHubHref}
					target="_blank"
					rel="noopener noreferrer"
					class={buttonVariants({ variant: 'outline', size: 'md', class: 'w-full justify-center' })}
				>
					<ExternalLink class="h-3.5 w-3.5" />
					View release on GitHub
				</a>
			</div>
		</div>
	{/if}
</Sheet>
