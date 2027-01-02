import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { flushSync } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
import {
	createLazyComponent,
	createLazyRegistry,
	LAZY_COMPONENT_ERROR_MESSAGE,
	type LazyComponentModule
} from './lazyComponent.svelte';

function deferred<T>() {
	let resolve!: (value: T) => void;
	let reject!: (reason?: unknown) => void;
	const promise = new Promise<T>((res, rej) => {
		resolve = res;
		reject = rej;
	});
	return { promise, resolve, reject };
}

async function flushMicrotasks() {
	for (let i = 0; i < 4; i++) {
		await Promise.resolve();
	}
}

describe('createLazyComponent', () => {
	afterEach(() => {
		cleanup();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
	});

	it('loads a component, deduplicates concurrent calls, and caches successful loads across mounts', async () => {
		const FakeComponent = () => null;
		const req = deferred<LazyComponentModule<typeof FakeComponent>>();
		const loader = vi.fn(() => req.promise);

		const state = createLazyComponent(loader);
		expect(state.Component).toBeNull();
		expect(state.loading).toBe(false);
		expect(state.error).toBeNull();

		const p1 = state.load();
		const p2 = state.load();
		expect(p1).toBe(p2);
		expect(loader).toHaveBeenCalledTimes(1);
		expect(state.loading).toBe(true);

		req.resolve({ default: FakeComponent });
		const resolved = await p1;
		flushSync();

		expect(resolved).toBe(FakeComponent);
		expect(state.Component).toBe(FakeComponent);
		expect(state.loading).toBe(false);
		expect(state.error).toBeNull();

		// Subsequent instance sharing the same module-level loader hydrates synchronously on frame 0
		const secondMount = createLazyComponent(loader);
		expect(secondMount.Component).toBe(FakeComponent);
		expect(secondMount.loading).toBe(false);
		await expect(secondMount.load()).resolves.toBe(FakeComponent);
		expect(loader).toHaveBeenCalledTimes(1);
	});

	it('catches chunk 404 failures, avoids reactive retry loops on load(), and recovers cleanly on retry()', async () => {
		const FakeComponent = () => null;
		let attempts = 0;
		const loader = vi.fn(async () => {
			attempts += 1;
			if (attempts === 1) {
				throw new TypeError('Failed to fetch dynamically imported module: /_app/immutable/chunks/old.js');
			}
			return { default: FakeComponent };
		});

		const state = createLazyComponent(loader);
		const first = await state.load();
		expect(first).toBeNull();
		expect(state.Component).toBeNull();
		expect(state.loading).toBe(false);
		expect(state.error).toBe(LAZY_COMPONENT_ERROR_MESSAGE);
		expect(loader).toHaveBeenCalledTimes(1);

		// Calling load() again while in error state is a no-op (prevents $effect infinite retry loops)
		await expect(state.load()).resolves.toBeNull();
		expect(loader).toHaveBeenCalledTimes(1);

		// Failed load was NOT cached for fresh mounts
		const freshMount = createLazyComponent(loader);
		expect(freshMount.Component).toBeNull();

		// Explicit retry() clears the error and succeeds
		const recovered = await state.retry();
		expect(recovered).toBe(FakeComponent);
		expect(state.Component).toBe(FakeComponent);
		expect(state.loading).toBe(false);
		expect(state.error).toBeNull();
		expect(loader).toHaveBeenCalledTimes(2);
	});

	it('handles synchronous throws and ignores stale resolutions after reset()', async () => {
		const syncThrowingLoader = vi.fn(() => {
			throw new Error('module evaluation failed');
		});
		const state1 = createLazyComponent(syncThrowingLoader);
		await expect(state1.load()).resolves.toBeNull();
		expect(state1.error).toBe(LAZY_COMPONENT_ERROR_MESSAGE);

		const req = deferred<LazyComponentModule<() => null>>();
		const slowLoader = vi.fn(() => req.promise);
		const state2 = createLazyComponent(slowLoader);
		const pending = state2.load();
		expect(state2.loading).toBe(true);

		state2.reset();
		expect(state2.loading).toBe(false);
		expect(state2.error).toBeNull();

		req.resolve({ default: () => null });
		await pending;
		await flushMicrotasks();
		expect(state2.Component).toBeNull();
	});

	it('renders LazyLoadFallback with accessible alert, Retry, Reload page, and optional Dismiss actions', async () => {
		const onretry = vi.fn();
		const ondismiss = vi.fn();
		const reloadSpy = vi.fn();
		vi.stubGlobal('location', { ...window.location, reload: reloadSpy });

		render(LazyLoadFallback, {
			props: {
				variant: 'floating',
				label: 'Outbound Webhooks',
				error: LAZY_COMPONENT_ERROR_MESSAGE,
				onretry,
				ondismiss
			}
		});

		const alert = screen.getByRole('alert');
		expect(alert.textContent).toContain("Couldn't load Outbound Webhooks");
		expect(alert.textContent).toContain(LAZY_COMPONENT_ERROR_MESSAGE);

		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		expect(onretry).toHaveBeenCalledTimes(1);

		await fireEvent.click(screen.getByRole('button', { name: 'Reload page' }));
		expect(reloadSpy).toHaveBeenCalledTimes(1);

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss error' }));
		expect(ondismiss).toHaveBeenCalledTimes(1);
	});

	it('createLazyRegistry loads registered panels by key while keeping other panels unloaded', async () => {
		const PanelA = () => 'A';
		const PanelB = () => 'B';
		const loadA = vi.fn(async () => ({ default: PanelA }));
		const loadB = vi.fn(async () => ({ default: PanelB }));

		const registry = createLazyRegistry({
			alpha: loadA,
			beta: loadB
		});

		expect(registry.alpha.Component).toBeNull();
		expect(registry.beta.Component).toBeNull();

		await expect(registry.load('alpha')).resolves.toBe(PanelA);
		expect(registry.alpha.Component).toBe(PanelA);
		expect(registry.beta.Component).toBeNull();
		expect(loadA).toHaveBeenCalledTimes(1);
		expect(loadB).not.toHaveBeenCalled();

		// Unknown keys and reserved "load" key safely resolve to null without throwing
		const dynamicLoad = registry.load as (key: string) => Promise<unknown>;
		await expect(dynamicLoad('nonexistent')).resolves.toBeNull();
		await expect(dynamicLoad('load')).resolves.toBeNull();

		// Even if a runtime-cast loader map passes a reserved "load" key, it is ignored
		const loadShadow = vi.fn(async () => ({ default: () => 'Shadow' }));
		const guarded = createLazyRegistry({
			alpha: loadA,
			...({ load: loadShadow } as unknown as Record<string, never>)
		});
		await expect((guarded.load as (key: string) => Promise<unknown>)('load')).resolves.toBeNull();
		expect(loadShadow).not.toHaveBeenCalled();
	});
});
