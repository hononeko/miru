<script lang="ts">
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import { pluralize } from '$lib/format/numbers';

	type Props = {
		serverName: string;
		baseUrl: string;
		slug?: string | null;
		version?: string | null;
		hotReloaded?: boolean;
		fallbackSavedCopy?: string;
		monitoredCount: number | null;
		totalLibraries: number | null;
		excludedFromServer?: number;
		showHistoryImportHandoff: boolean;
		showIntegrationsHandoff?: boolean;
		showIntegrationsRequests?: boolean;
		showIntegrationsIssues?: boolean;
		hadExistingServersOnOpen: boolean;
		onClose: () => void;
	};

	let {
		serverName,
		baseUrl,
		slug = null,
		version = null,
		hotReloaded = false,
		fallbackSavedCopy = 'Credentials saved.',
		monitoredCount,
		totalLibraries,
		excludedFromServer,
		showHistoryImportHandoff,
		showIntegrationsHandoff = false,
		showIntegrationsRequests = true,
		showIntegrationsIssues = true,
		hadExistingServersOnOpen,
		onClose
	}: Props = $props();

	const integrationsHandoffPrefix = $derived.by(() => {
		const parts: string[] = [];
		if (showIntegrationsRequests) parts.push('requests');
		if (showIntegrationsIssues) parts.push('reported issues');
		parts.push('real-time webhook', 'companion plugin settings');
		const head = parts.slice(0, -1).join(', ');
		const tail = parts[parts.length - 1];
		const joined = parts.length === 2 ? `${head} and ${tail}` : `${head}, and ${tail}`;
		return `${joined.charAt(0).toUpperCase()}${joined.slice(1)}`;
	});
</script>

<div
	class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center"
>
	<CheckCircle2 class="animate-icon-pop h-8 w-8 text-success" />
	<div class="max-w-md">
		<p class="font-heading text-sm font-semibold text-fg-primary">
			{serverName} Connected
		</p>
		<p class="mt-1 font-mono text-xs text-fg-secondary">
			{baseUrl}
			{#if slug}
				{' '}· {slug}
			{/if}
			{#if version}
				{' '}· v{version}
			{/if}
		</p>
		<p class="mt-2 text-xs text-fg-secondary text-pretty">
			{#if hotReloaded}
				Live monitoring is active — no restart needed.
			{:else}
				{fallbackSavedCopy}
			{/if}
		</p>

		{#if totalLibraries !== null && totalLibraries > 0 && monitoredCount !== null}
			{@const excluded = totalLibraries - monitoredCount}
			<p class="mt-1.5 font-mono text-xs text-fg-secondary tabular-nums">
				{`Monitoring ${monitoredCount} of ${totalLibraries} ${pluralize(totalLibraries, 'library', 'libraries')}${excluded > 0 ? ` · ${excluded} excluded` : ''}`}
			</p>
			<p class="mt-1 text-xs text-fg-muted">
				You can adjust library exclusions anytime in Admin → Servers → Libraries.
			</p>
		{:else if excludedFromServer != null && excludedFromServer > 0}
			<p class="mt-1.5 font-mono text-xs text-fg-secondary tabular-nums">
				{`${excludedFromServer} ${pluralize(excludedFromServer, 'library', 'libraries')} excluded`}
			</p>
		{/if}

		{#if showIntegrationsHandoff}
			<p class="mt-2.5 border-t border-success/20 pt-2.5 text-xs leading-relaxed text-fg-secondary text-pretty">
				{integrationsHandoffPrefix} for {serverName} are available anytime under
				<strong class="font-medium text-fg-primary">Admin → Integrations</strong>.
			</p>
		{/if}

		{#if showHistoryImportHandoff}
			<p class="mt-2.5 border-t border-success/20 pt-2.5 text-xs leading-relaxed text-fg-secondary text-pretty">
				{#if hadExistingServersOnOpen}
					Migrating from an older server? Import that server first and link users in
					<a
						href="/users"
						onclick={onClose}
						class="rounded-xs font-medium text-fg-primary underline decoration-border-strong underline-offset-2 transition-colors hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>People</a>
					before importing {serverName}.
				{:else}
					You can backfill past plays from {serverName} now or anytime under Admin → Import.
				{/if}
			</p>
		{/if}
	</div>
</div>
