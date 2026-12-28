<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Compass from '@lucide/svelte/icons/compass';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import { page } from '$app/state';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import { reloadPage } from '$lib/lazyComponent.svelte';

	const isNotFound = $derived(page.status === 404);
	const rawMessage = $derived(page.error?.message?.trim() ?? '');
	const description = $derived.by(() => {
		if (isNotFound) {
			return 'The page you tried to open doesn’t exist or may have moved.';
		}
		if (rawMessage && rawMessage !== 'Internal Error') {
			return rawMessage;
		}
		return 'Miru hit an unexpected error loading this page. Reloading usually resolves this after an update.';
	});
</script>

<svelte:head>
	<title>{isNotFound ? 'Page Not Found · Miru' : 'Error · Miru'}</title>
</svelte:head>

<div
	class="flex min-h-[50dvh] w-full items-center justify-center py-8"
	role={isNotFound ? undefined : 'alert'}
>
	<EmptyState
		icon={isNotFound ? Compass : AlertTriangle}
		title={isNotFound ? 'Page not found' : 'Something went wrong'}
		{description}
		class="w-full max-w-md"
	>
		<p class="font-mono text-xs text-fg-muted tabular-nums">HTTP {page.status}</p>
		<div class="mt-2 flex flex-wrap items-center justify-center gap-2">
			{#if isNotFound}
				<a href="/" class={buttonVariants({ variant: 'primary', size: 'sm', class: 'min-h-11 sm:min-h-8' })}>
					Go to Live Activity
				</a>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={reloadPage}
					class="min-h-11 sm:min-h-8"
				>
					<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
					Reload page
				</Button>
			{:else}
				<Button
					type="button"
					variant="primary"
					size="sm"
					onclick={reloadPage}
					class="min-h-11 sm:min-h-8"
				>
					<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
					Reload page
				</Button>
				<a href="/" class={buttonVariants({ variant: 'outline', size: 'sm', class: 'min-h-11 sm:min-h-8' })}>
					Go to Live Activity
				</a>
			{/if}
		</div>
	</EmptyState>
</div>
