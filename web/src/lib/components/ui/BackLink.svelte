<script lang="ts">
	import { ArrowLeft } from '@lucide/svelte';
	import { cn } from '$lib/utils';

	/** The way back to the list a page belongs to, drawn the same on every page: "← Users" */
	type Props = {
		href: string;
		label: string;
		class?: string;
	};

	let { href, label, class: className = '' }: Props = $props();
</script>

<a
	{href}
	class={cn(
		'inline-flex w-fit items-center gap-1.5 rounded-sm text-xs font-medium text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-cyan',
		className
	)}
>
	<ArrowLeft class="h-3.5 w-3.5" aria-hidden="true" />
	{label}
</a>
