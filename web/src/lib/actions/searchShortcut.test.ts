import { afterEach, describe, expect, it, vi } from 'vitest';
import { hasOpenDialog, isEditableElement, searchShortcut } from './searchShortcut';

describe('searchShortcut action', () => {
	afterEach(() => {
		document.body.innerHTML = '';
		vi.restoreAllMocks();
	});

	function mountInput(initialValue = ''): { input: HTMLInputElement; destroy: () => void } {
		const input = document.createElement('input');
		input.type = 'search';
		input.value = initialValue;
		document.body.appendChild(input);
		const action = searchShortcut(input);
		return { input, destroy: action.destroy };
	}

	it('focuses and selects the input when `/` is pressed on the page', () => {
		const { input, destroy } = mountInput('spirited');
		const selectSpy = vi.spyOn(input, 'select');

		const event = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(event);

		expect(event.defaultPrevented).toBe(true);
		expect(document.activeElement).toBe(input);
		expect(selectSpy).toHaveBeenCalledTimes(1);
		destroy();
	});

	it('ignores `/` when modifier keys are held or another key is pressed', () => {
		const { input, destroy } = mountInput();

		for (const init of [
			{ key: '/', ctrlKey: true },
			{ key: '/', metaKey: true },
			{ key: '/', altKey: true },
			{ key: 'k' }
		]) {
			const event = new KeyboardEvent('keydown', { ...init, cancelable: true });
			window.dispatchEvent(event);
			expect(event.defaultPrevented).toBe(false);
			expect(document.activeElement).not.toBe(input);
		}
		destroy();
	});

	it('does not hijack focus when typing inside inputs, textareas, selects, contenteditable, or textbox roles', () => {
		const { input, destroy } = mountInput();

		const otherInput = document.createElement('input');
		const textarea = document.createElement('textarea');
		const select = document.createElement('select');
		const editable = document.createElement('div');
		editable.setAttribute('contenteditable', 'true');
		const editableChild = document.createElement('span');
		editable.appendChild(editableChild);
		const textbox = document.createElement('div');
		textbox.setAttribute('role', 'textbox');
		textbox.tabIndex = 0;

		document.body.append(otherInput, textarea, select, editable, textbox);

		for (const el of [otherInput, textarea, select, editableChild, textbox]) {
			expect(isEditableElement(el)).toBe(true);
			el.focus();
			const event = new KeyboardEvent('keydown', { key: '/', cancelable: true, bubbles: true });
			el.dispatchEvent(event);
			expect(event.defaultPrevented).toBe(false);
			expect(document.activeElement).not.toBe(input);
		}

		destroy();
	});

	it('does not fire while a native or ARIA dialog is open, but allows closing/closed dialogs', () => {
		const { input, destroy } = mountInput();

		const nativeDialog = document.createElement('dialog');
		nativeDialog.setAttribute('open', '');
		document.body.appendChild(nativeDialog);
		expect(hasOpenDialog()).toBe(true);

		const blocked1 = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(blocked1);
		expect(blocked1.defaultPrevented).toBe(false);
		expect(document.activeElement).not.toBe(input);
		nativeDialog.remove();

		const ariaDialog = document.createElement('div');
		ariaDialog.setAttribute('role', 'dialog');
		ariaDialog.setAttribute('data-state', 'open');
		document.body.appendChild(ariaDialog);
		expect(hasOpenDialog()).toBe(true);

		const blocked2 = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(blocked2);
		expect(blocked2.defaultPrevented).toBe(false);

		ariaDialog.setAttribute('data-state', 'closed');
		expect(hasOpenDialog()).toBe(false);

		const allowed = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(allowed);
		expect(allowed.defaultPrevented).toBe(true);
		expect(document.activeElement).toBe(input);
		destroy();
	});

	it('ignores disabled inputs and stops listening after destroy', () => {
		const { input, destroy } = mountInput();
		input.disabled = true;

		const disabledEvent = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(disabledEvent);
		expect(disabledEvent.defaultPrevented).toBe(false);

		input.disabled = false;
		destroy();

		const afterDestroy = new KeyboardEvent('keydown', { key: '/', cancelable: true });
		window.dispatchEvent(afterDestroy);
		expect(afterDestroy.defaultPrevented).toBe(false);
		expect(document.activeElement).not.toBe(input);
	});
});
