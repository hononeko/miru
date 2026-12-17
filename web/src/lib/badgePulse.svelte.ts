import { onDestroy } from 'svelte';

const DEFAULT_PULSE_CLEAR_MS = 900;

/**
 * Tracks short-lived one-shot confirmation pulse counters for keyed StatusBadges
 * so pulses fire only after an explicit user-triggered mutation and never replay
 * when switching tabs or re-rendering later.
 */
export function createBadgePulseTracker(clearAfterMs = DEFAULT_PULSE_CLEAR_MS) {
	let pulses = $state<Record<string, number>>({});
	let seq = 0;
	const timers = new Map<string, ReturnType<typeof setTimeout>>();

	function trigger(id: string): void {
		const existing = timers.get(id);
		if (existing !== undefined) {
			clearTimeout(existing);
		}
		const nextSeq = ++seq;
		pulses = { ...pulses, [id]: nextSeq };
		timers.set(
			id,
			setTimeout(() => {
				timers.delete(id);
				if (pulses[id] === nextSeq) {
					const next = { ...pulses };
					delete next[id];
					pulses = next;
				}
			}, clearAfterMs)
		);
	}

	function get(id: string): number {
		return pulses[id] ?? 0;
	}

	function clear(id?: string): void {
		if (id !== undefined) {
			const timer = timers.get(id);
			if (timer !== undefined) {
				clearTimeout(timer);
				timers.delete(id);
			}
			if (id in pulses) {
				const next = { ...pulses };
				delete next[id];
				pulses = next;
			}
			return;
		}
		for (const timer of timers.values()) {
			clearTimeout(timer);
		}
		timers.clear();
		pulses = {};
	}

	onDestroy(() => clear());

	return { trigger, get, clear };
}
