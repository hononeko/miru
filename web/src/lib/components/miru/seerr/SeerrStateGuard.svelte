<script lang="ts">
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Link2 from '@lucide/svelte/icons/link-2';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import EmptyState from '$components/ui/EmptyState.svelte';

	type Props = {
		seerrConfigured: boolean;
		seerrEnabled: boolean;
		cachedRequestCount: number;
		unconfiguredTitle: string;
		unconfiguredDescription: string;
		pausedDescription: string;
	};

	let {
		seerrConfigured,
		seerrEnabled,
		cachedRequestCount,
		unconfiguredTitle,
		unconfiguredDescription,
		pausedDescription
	}: Props = $props();
</script>

{#if !seerrConfigured}
	<EmptyState
		icon={Link2}
		title={unconfiguredTitle}
		description={unconfiguredDescription}
		action={{ label: 'Configure Seerr', href: '/admin#integrations' }}
	/>
{:else if !seerrEnabled && cachedRequestCount === 0}
	<EmptyState
		icon={PauseCircle}
		title="Seerr request sync is paused"
		description={pausedDescription}
		action={{ label: 'Open Integrations', href: '/admin#integrations' }}
	/>
{:else if cachedRequestCount === 0}
	<EmptyState
		icon={CalendarClock}
		title="No Seerr requests synced yet"
		description="Run the Seerr request sync in Admin, or wait for the next scheduled run."
		action={{ label: 'Open Scheduled Tasks', href: '/admin#tasks' }}
	/>
{:else if !seerrEnabled}
	<div
		role="status"
		class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft/50 px-4 py-2.5 text-xs"
	>
		<div class="flex min-w-0 items-center gap-2 text-fg-secondary">
			<PauseCircle class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
			<span>
				Seerr request sync is paused. Showing results from <span class="font-mono tabular-nums">{cachedRequestCount.toLocaleString()}</span> {cachedRequestCount === 1 ? 'cached request' : 'cached requests'}.
			</span>
		</div>
		<a
			href="/admin#integrations"
			class="shrink-0 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			Manage in Admin
		</a>
	</div>
{/if}
