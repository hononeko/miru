<script lang="ts">
	import type { Snippet } from 'svelte';
	import Sheet, { type SheetSize } from '$components/ui/Sheet.svelte';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Fired after enter/exit animations complete and closed content has unmounted. */
		onOpenChangeComplete?: (open: boolean) => void;
		title: string;
		description?: string;
		size?: SheetSize;
		/** When true, prevents dismissal via backdrop, Escape, swipe, or close button while a request is in flight. */
		busy?: boolean;
		/** Show the header close (`X`) button; defaults to true only when no footer (with Close/Cancel) is provided. */
		showCloseButton?: boolean;
		/** Optional submit handler; wraps header, banners, body, and footer in a single form so Enter and Cmd/Ctrl+Enter submit cleanly. */
		onsubmit?: (e: SubmitEvent) => void;
		novalidate?: boolean;
		/** Optional CSS selector inside the dialog to auto-focus on desktop (fine-pointer) devices when opened. */
		autoFocusSelector?: string;
		/** Smoothly animate vertical height changes as step/body content expands or contracts. */
		smoothHeight?: boolean;
		headerExtra?: Snippet;
		banner?: Snippet;
		children?: Snippet;
		footer?: Snippet;
	};

	let {
		open = $bindable(),
		onOpenChange,
		onOpenChangeComplete,
		title,
		description,
		size = 'md',
		busy = false,
		showCloseButton,
		onsubmit,
		novalidate = false,
		autoFocusSelector,
		smoothHeight = false,
		headerExtra,
		banner,
		children,
		footer
	}: Props = $props();
</script>

<Sheet
	bind:open
	{onOpenChange}
	{onOpenChangeComplete}
	desktopLayout="center"
	{title}
	{description}
	titleClass="text-balance"
	descriptionClass="text-pretty"
	footerClass="flex-wrap justify-between"
	{size}
	{busy}
	{showCloseButton}
	{onsubmit}
	{novalidate}
	{autoFocusSelector}
	{smoothHeight}
	{headerExtra}
	{banner}
	{children}
	{footer}
/>
