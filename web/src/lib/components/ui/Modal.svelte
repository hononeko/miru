<script lang="ts">
	import type { Snippet } from 'svelte';
	import Sheet, { type SheetCloseReason, type SheetSize } from '$components/ui/Sheet.svelte';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Fired after enter/exit animations complete and closed content has unmounted. */
		onOpenChangeComplete?: (open: boolean) => void;
		/** Optional close guard (e.g., unsaved changes); return `false` to block closing. */
		onBeforeClose?: (reason: SheetCloseReason) => boolean;
		title: string;
		description?: string;
		titleClass?: string;
		size?: SheetSize;
		/** Enable mobile swipe-to-dismiss gesture (default true). */
		draggable?: boolean;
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
		onCloseAutoFocus?: (e: Event) => void;
		contentRef?: HTMLDivElement | null;
		headerExtra?: Snippet;
		banner?: Snippet;
		children?: Snippet;
		footer?: Snippet;
	};

	let {
		open = $bindable(),
		onOpenChange,
		onOpenChangeComplete,
		onBeforeClose,
		title,
		description,
		titleClass = 'text-balance',
		size = 'md',
		draggable = true,
		busy = false,
		showCloseButton,
		onsubmit,
		novalidate = false,
		autoFocusSelector,
		smoothHeight = false,
		onCloseAutoFocus,
		contentRef = $bindable<HTMLDivElement | null>(null),
		headerExtra,
		banner,
		children,
		footer
	}: Props = $props();
</script>

<Sheet
	bind:open
	bind:contentRef
	{onOpenChange}
	{onOpenChangeComplete}
	{onBeforeClose}
	desktopLayout="center"
	{title}
	{description}
	{titleClass}
	descriptionClass="text-pretty"
	footerClass="flex-wrap justify-between"
	{size}
	{draggable}
	{busy}
	{showCloseButton}
	{onsubmit}
	{novalidate}
	{autoFocusSelector}
	{smoothHeight}
	{onCloseAutoFocus}
	{headerExtra}
	{banner}
	{children}
	{footer}
/>
