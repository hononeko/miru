<script lang="ts">
	import { cn } from '$lib/utils';

	type Props = {
		size?: number;
		class?: string;
	};
	let { size = 32, class: className = '' }: Props = $props();
</script>

<svg
	width={size}
	height={size}
	viewBox="0 0 64 64"
	fill="none"
	aria-hidden="true"
	class={cn('miru-logo', className)}
>
	<rect width="64" height="64" rx="16" fill="var(--logo-bg)" />
	<rect
		x="1.5"
		y="1.5"
		width="61"
		height="61"
		rx="14.5"
		fill="none"
		stroke="var(--logo-border)"
		stroke-width="3"
	/>
	<circle cx="32" cy="32" r="20" stroke="var(--logo-ring)" stroke-width="4" />
	<circle
		cx="32"
		cy="32"
		r="10"
		fill="var(--logo-iris-fill)"
		stroke="var(--logo-iris-stroke)"
		stroke-width="1.5"
		class="miru-logo-iris"
	/>
	<circle cx="38" cy="24" r="3.5" fill="var(--logo-glint)" class="miru-logo-glint" />
</svg>
