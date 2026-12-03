const EDITABLE_ROLES = new Set(['textbox', 'searchbox', 'combobox']);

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
