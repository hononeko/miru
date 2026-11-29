<script lang="ts">
	import type { StatsRange } from '$api/types';
	import SegmentedControl from './SegmentedControl.svelte';

	type Props = {
		value: StatsRange;
		onchange: (range: StatsRange) => void;
		class?: string;
	};

	const RANGES = (['7d', '30d', '90d', 'all'] as const).map((range) => ({ value: range, label: range }));
	let { value, onchange, class: className = '' }: Props = $props();
</script>

<SegmentedControl options={RANGES} {value} {onchange} label="Time range" mono class={className} />
