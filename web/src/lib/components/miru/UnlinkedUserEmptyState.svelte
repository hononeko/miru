<script lang="ts">
	import Link2 from '@lucide/svelte/icons/link-2';
	import EmptyState from '$components/ui/EmptyState.svelte';

	type Props = {
		context: string;
	};

	let { context }: Props = $props();
</script>

<div role="status">
	<EmptyState
		icon={Link2}
		title="No media user linked to your account"
		description={`An administrator must link your media user in Admin & Access Control before your ${context} can appear here.`}
	/>
</div>
