<script lang="ts">
	import type { StatsRange } from '$api/types';
	import SegmentedControl from './SegmentedControl.svelte';

	type Props = {
		value: StatsRange;
		onchange: (range: StatsRange) => void;
		/** Include the unbounded `all` range option (omitted on Live Activity; kept on user profiles). */
		includeAll?: boolean;
		class?: string;
	};

	const ALL_RANGES = (['7d', '30d', '90d', 'all'] as const).map((range) => ({ value: range, label: range }));
	const BOUNDED_RANGES = ALL_RANGES.slice(0, 3);
	let { value, onchange, includeAll = true, class: className = '' }: Props = $props();
	const options = $derived(includeAll ? ALL_RANGES : BOUNDED_RANGES);
</script>

<SegmentedControl {options} {value} {onchange} label="Time range" mono class={className} />
