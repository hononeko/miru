import { afterEach, describe, expect, it, vi } from 'vitest';
import { createClipboardFeedback } from './clipboard.svelte';

describe('createClipboardFeedback', () => {
	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
	});

	it('tracks copied key, alternates VoiceOver non-breaking space on repeat copy, and resets after delay', async () => {
		vi.useFakeTimers();
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		const feedback = createClipboardFeedback<'url' | 'secret'>(1_000);

		const firstOk = await feedback.copy('url', 'https://miru.test/hook', 'URL copied.', 'Copy failed.');
		expect(firstOk).toBe(true);
		expect(writeText).toHaveBeenCalledWith('https://miru.test/hook');
		expect(feedback.copiedKey).toBe('url');
		expect(feedback.announcement).toBe('URL copied.');
		expect(feedback.error).toBeNull();

		const secondOk = await feedback.copy('url', 'https://miru.test/hook', 'URL copied.', 'Copy failed.');
		expect(secondOk).toBe(true);
		expect(feedback.announcement).toBe('URL copied.\u00A0');

		vi.advanceTimersByTime(1_000);
		expect(feedback.copiedKey).toBeNull();
		expect(feedback.announcement).toBe('');
		feedback.dispose();
	});

	it('falls back to document.execCommand(copy) on plain-HTTP origins where navigator.clipboard is undefined', async () => {
		Object.defineProperty(navigator, 'clipboard', {
			value: undefined,
			configurable: true
		});
		const execSpy = vi.fn().mockReturnValue(true);
		Object.defineProperty(document, 'execCommand', {
			value: execSpy,
			configurable: true
		});

		const feedback = createClipboardFeedback<'url'>(1_000);
		const ok = await feedback.copy('url', 'http://192.168.1.50:8080/hook', 'Copied.', 'Failed.');
		expect(ok).toBe(true);
		expect(execSpy).toHaveBeenCalledWith('copy');
		expect(feedback.copiedKey).toBe('url');
		expect(feedback.error).toBeNull();
		feedback.dispose();
	});

	it('surfaces failure message, auto-clears after error timeout, and discards stale async settlements', async () => {
		vi.useFakeTimers();
		let resolveSlow!: () => void;
		const slowPromise = new Promise<void>((resolve) => {
			resolveSlow = resolve;
		});
		const writeText = vi
			.fn()
			.mockReturnValueOnce(slowPromise)
			.mockRejectedValueOnce(new Error('Denied'));
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		const feedback = createClipboardFeedback<'url' | 'secret'>(1_000, 3_000);
		const slowCopy = feedback.copy('url', 'slow', 'Slow copied.', 'Slow failed.');
		const failedCopy = await feedback.copy('secret', 'fast', 'Fast copied.', 'Manual copy required.');
		expect(failedCopy).toBe(false);
		expect(feedback.failedKey).toBe('secret');
		expect(feedback.error).toBe('Manual copy required.');

		// Stale first copy resolving afterwards must not clobber newer state
		resolveSlow();
		expect(await slowCopy).toBe(false);
		expect(feedback.copiedKey).toBeNull();
		expect(feedback.failedKey).toBe('secret');
		expect(feedback.error).toBe('Manual copy required.');

		// Error auto-clears after configured timeout
		vi.advanceTimersByTime(3_000);
		expect(feedback.error).toBeNull();
		expect(feedback.failedKey).toBeNull();

		// markCopied sets copiedKey and resets after custom duration
		feedback.markCopied('url', 'Code copied', 500);
		expect(feedback.copiedKey).toBe('url');
		expect(feedback.announcement).toBe('Code copied');
		vi.advanceTimersByTime(500);
		expect(feedback.copiedKey).toBeNull();
		feedback.dispose();
	});

	it('persists failure state when errorResetDelayMs is 0 and clears it via markCopied', async () => {
		vi.useFakeTimers();
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('Denied')) },
			configurable: true
		});

		const feedback = createClipboardFeedback<'code'>(1_000, 0);
		expect(await feedback.copy('code', 'ABC-123', 'Copied.', 'Manual copy required.')).toBe(false);
		expect(feedback.failedKey).toBe('code');
		expect(feedback.error).toBe('Manual copy required.');

		vi.advanceTimersByTime(60_000);
		expect(feedback.failedKey).toBe('code');
		expect(feedback.error).toBe('Manual copy required.');

		feedback.markCopied('code', 'Code copied.', 500);
		expect(feedback.copiedKey).toBe('code');
		expect(feedback.failedKey).toBeNull();
		expect(feedback.error).toBeNull();
		feedback.dispose();
	});

	it('mounts execCommand fallback textarea inside the focused dialog instead of document.body', async () => {
		Object.defineProperty(navigator, 'clipboard', {
			value: undefined,
			configurable: true
		});
		const dialog = document.createElement('div');
		dialog.setAttribute('role', 'dialog');
		const trigger = document.createElement('button');
		dialog.appendChild(trigger);
		document.body.appendChild(dialog);
		trigger.focus();

		let mountedParent: Node | null = null;
		const execSpy = vi.fn(() => {
			const active = document.activeElement;
			mountedParent = active?.parentNode ?? null;
			return true;
		});
		Object.defineProperty(document, 'execCommand', {
			value: execSpy,
			configurable: true
		});

		const feedback = createClipboardFeedback<'code'>(1_000);
		const ok = await feedback.copy('code', 'XYZ-999', 'Copied.', 'Failed.');
		expect(ok).toBe(true);
		expect(mountedParent).toBe(dialog);
		expect(document.activeElement).toBe(trigger);
		expect(dialog.querySelector('textarea')).toBeNull();

		feedback.dispose();
		dialog.remove();
	});
});
