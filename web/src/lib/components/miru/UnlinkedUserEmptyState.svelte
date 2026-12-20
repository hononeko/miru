<script lang="ts">
	import Link2 from '@lucide/svelte/icons/link-2';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		context: string;
		username?: string | null;
	};

	let { context, username = null }: Props = $props();

	const resolvedUsername = $derived((username ?? authStore.principal?.username ?? '').trim());
	const description = $derived(
		resolvedUsername
			? `Ask your server administrator to link your media server profile to @${resolvedUsername} so your ${context} can appear here.`
			: `Ask your server administrator to link your media server profile so your ${context} can appear here.`
	);
</script>

<div role="status">
	<EmptyState
		icon={Link2}
		title="No media user linked to your account"
		{description}
	/>
</div>
