<script lang="ts">
	import { cn } from '$lib/utils';

	type Props = {
		serverType?: string | null;
		class?: string;
	};

	let { serverType = null, class: className = 'h-4 w-4 shrink-0' }: Props = $props();

	const resolvedType = $derived((serverType ?? '').trim().toLowerCase());
	const glyphName = $derived(
		resolvedType === 'plex' ||
			resolvedType === 'jellyfin' ||
			resolvedType === 'silo' ||
			resolvedType === 'navidrome' ||
			resolvedType === 'opensubsonic' ||
			resolvedType === 'dispatcharr' ||
			resolvedType === 'nodecasttv'
			? resolvedType
			: 'generic'
	);
</script>

{#if glyphName === 'plex'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="plex" class={cn(className)}>
		<path d="M5 2.5h3.2L12.5 8l-4.3 5.5H5L9.3 8 5 2.5Z" fill="currentColor" />
	</svg>
{:else if glyphName === 'jellyfin'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="jellyfin" class={cn(className)}>
		<path
			d="M8 2.2c-1.5 0-5.4 7.1-4.7 8.6.7 1.5 8.7 1.5 9.4 0 .7-1.5-3.2-8.6-4.7-8.6Zm0 3.3c.7 0 2.5 3.3 2.2 4-.3.7-4.1.7-4.4 0-.3-.7 1.5-4 2.2-4Z"
			fill="currentColor"
			fill-rule="evenodd"
		/>
	</svg>
{:else if glyphName === 'silo'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="silo" class={cn(className)}>
		<path
			d="M8 2.2c2.9 0 5 1 5 2.3v7c0 1.3-2.1 2.3-5 2.3s-5-1-5-2.3v-7c0-1.3 2.1-2.3 5-2.3Zm0 1.4c-2.2 0-3.6.6-3.6.9s1.4.9 3.6.9 3.6-.6 3.6-.9-1.4-.9-3.6-.9Zm-3.6 3v1.6c.9.5 2.2.8 3.6.8s2.7-.3 3.6-.8V6.6c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Zm0 3.2v1.7c0 .3 1.4.9 3.6.9s3.6-.6 3.6-.9V9.8c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Z"
			fill="currentColor"
		/>
	</svg>
{:else if glyphName === 'navidrome'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="navidrome" class={cn(className)}>
		<circle cx="8" cy="8" r="5.6" fill="none" stroke="currentColor" stroke-width="1.5" />
		<circle cx="8" cy="8" r="2.2" fill="none" stroke="currentColor" stroke-width="1.4" />
		<circle cx="8" cy="8" r="0.8" fill="currentColor" />
	</svg>
{:else if glyphName === 'opensubsonic'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="opensubsonic" class={cn(className)}>
		<path
			d="M6.2 12.1a1.8 1.8 0 1 1-1.8-1.8c.3 0 .6.1.8.2V4.7l6.8-1.7v7.5a1.8 1.8 0 1 1-1.8-1.8c.3 0 .6.1.8.2V5.3L6.2 6.5v5.6Z"
			fill="currentColor"
		/>
	</svg>
{:else if glyphName === 'dispatcharr'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="dispatcharr" class={cn(className)}>
		<path
			d="M5.2 2.4 8 5.2l2.8-2.8M3 5.5h10a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1Z"
			fill="none"
			stroke="currentColor"
			stroke-width="1.5"
			stroke-linecap="round"
			stroke-linejoin="round"
		/>
		<path d="M6.6 8.1 10 9.5l-3.4 1.4V8.1Z" fill="currentColor" />
	</svg>
{:else if glyphName === 'nodecasttv'}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="nodecasttv" class={cn(className)}>
		<path
			d="M3.2 12.8a1.2 1.2 0 1 0 0-2.4 1.2 1.2 0 0 0 0 2.4Zm0-4.4a4.4 4.4 0 0 1 4.4 4.4M3.2 4.8a8 8 0 0 1 8 8"
			fill="none"
			stroke="currentColor"
			stroke-width="1.5"
			stroke-linecap="round"
		/>
		<circle cx="3.2" cy="11.6" r="1.1" fill="currentColor" />
	</svg>
{:else}
	<svg viewBox="0 0 16 16" aria-hidden="true" data-server-glyph="generic" class={cn(className)}>
		<rect x="2.5" y="3" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
		<rect x="2.5" y="9" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
	</svg>
{/if}
