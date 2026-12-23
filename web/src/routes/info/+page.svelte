<script lang="ts">
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import AlertCircle from '@lucide/svelte/icons/alert-circle';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import { authStore } from '$stores/auth.svelte';

	const RATING_KEY_REGEX = /^[A-Za-z0-9_.:-]{1,256}$/;

	const rawRatingKey = $derived(page.url.searchParams.get('rating_key')?.trim() ?? '');
	const validRatingKey = $derived(
		rawRatingKey && !rawRatingKey.includes('..') && RATING_KEY_REGEX.test(rawRatingKey)
			? rawRatingKey
			: null
	);
	const rawServerId = $derived(
		page.url.searchParams.get('serverId')?.trim() || page.url.searchParams.get('server_id')?.trim() || ''
	);
	const canRedirect = $derived(
		!authStore.loading &&
			!(authStore.setupRequired && authStore.localEnabled) &&
			authStore.authenticated
	);

	$effect(() => {
		if (!canRedirect || !validRatingKey) return;
		const params = new URLSearchParams({ media: validRatingKey });
		if (rawServerId) {
			params.set('serverId', rawServerId);
		}
		void goto(`/history?${params.toString()}`, { replaceState: true });
	});
</script>

<svelte:head>
	<title>Media Link · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Media Link"
		subtitle={validRatingKey
			? 'Opening media details in Playback History…'
			: 'Unable to open media details from this link'}
	/>

	{#if validRatingKey}
		<div
			role="status"
			class="flex items-center justify-center gap-2.5 rounded-xl border border-border bg-surface px-6 py-12 text-xs text-fg-muted shadow-xs dark:shadow-none"
		>
			<LoaderCircle class="h-4 w-4 animate-spin text-accent-hi" />
			<span>Redirecting to media details…</span>
		</div>
	{:else}
		<div role="alert">
			<EmptyState
				icon={AlertCircle}
				title={rawRatingKey ? 'Invalid media link' : 'Missing media link'}
				description={rawRatingKey
					? 'The rating_key parameter contains unsupported characters. Media keys may include letters, numbers, colons, dots, hyphens, and underscores.'
					: 'This link is missing a rating_key parameter, so Miru cannot look up a media item.'}
				action={{ label: 'Go to Playback History', href: '/history' }}
			/>
		</div>
	{/if}
</div>
