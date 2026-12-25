const EDITABLE_ROLES = new Set(['textbox', 'searchbox', 'combobox']);

type NavigatorWithUAData = Partial<Navigator> & {
	userAgentData?: { platform?: string };
};

/**
 * Returns true on Apple platforms (macOS, iOS, iPadOS) where Command (`⌘`) is the primary
 * shortcut modifier instead of `Ctrl`. Checks `navigator.userAgentData.platform` first,
 * then falls back to `navigator.platform` and `navigator.userAgent`.
 */
export function isApplePlatform(
	nav: NavigatorWithUAData | undefined = typeof navigator !== 'undefined'
		? (navigator as NavigatorWithUAData)
		: undefined
): boolean {
	if (!nav) return false;
	const source = nav.userAgentData?.platform || nav.platform || nav.userAgent || '';
	return /(Mac|iPhone|iPad|iPod)/i.test(source);
}

/** Returns `'⌘'` on Apple platforms and `'Ctrl'` on Windows, Linux, and other platforms. */
export function primaryModifierKey(nav?: NavigatorWithUAData): '⌘' | 'Ctrl' {
	return isApplePlatform(nav) ? '⌘' : 'Ctrl';
}

/** Formats a primary-modifier shortcut for tooltips and compact hints (e.g. `⌘B` or `Ctrl+B`). */
export function formatPrimaryShortcut(key: string, nav?: NavigatorWithUAData): string {
	return isApplePlatform(nav) ? `⌘${key}` : `Ctrl+${key}`;
}

/** Returns true when keyboard input should stay in the current control rather than triggering page shortcuts. */
export function isEditableElement(target: EventTarget | null): boolean {
	if (!(target instanceof HTMLElement)) return false;
	const tag = target.tagName;
	if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return true;
	if (target.isContentEditable) return true;
	if (target.closest('[contenteditable=""], [contenteditable="true"], [contenteditable="plaintext-only"]') !== null) {
		return true;
	}
	const role = target.getAttribute('role');
	if (role !== null && EDITABLE_ROLES.has(role)) return true;
	return target.getAttribute('aria-haspopup') === 'listbox';
}

/** Returns true when a modal dialog or drawer is open and should own keyboard input. */
export function hasOpenDialog(): boolean {
	if (typeof document === 'undefined') return false;
	return Boolean(
		document.querySelector(
			'dialog[open], [role="dialog"]:not([data-state="closed"]), [role="alertdialog"]:not([data-state="closed"])'
		)
	);
}

/** Focuses and selects a search input when the user presses `/` outside editable controls and dialogs. */
export function searchShortcut(node: HTMLInputElement) {
	const onKeyDown = (event: KeyboardEvent) => {
		if (event.defaultPrevented || event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey) {
			return;
		}
		if (node.disabled || !node.isConnected) return;
		if (isEditableElement(event.target) || isEditableElement(document.activeElement) || hasOpenDialog()) {
			return;
		}
		event.preventDefault();
		node.focus();
		node.select();
	};

	window.addEventListener('keydown', onKeyDown);
	return {
		destroy() {
			window.removeEventListener('keydown', onKeyDown);
		}
	};
}
