import type { SseStatus } from '$stores/streams.svelte';

/** How this browser's live connection to Miru is shown, the same wherever it appears */
export type LiveConnectionView = {
	label: string;
	tone: 'success' | 'warning' | 'danger';
	dotClass: string;
	/** Whether what the page shows can be trusted as current */
	live: boolean;
};

const PULSING_WARNING_DOT = 'bg-warning animate-pulse motion-reduce:animate-none';

export function describeLiveConnection(status: SseStatus): LiveConnectionView {
	switch (status) {
		case 'connected':
			return { label: 'Live', tone: 'success', dotClass: 'bg-success', live: true };
		case 'connecting':
			return { label: 'Connecting', tone: 'warning', dotClass: PULSING_WARNING_DOT, live: false };
		case 'reconnecting':
			return { label: 'Reconnecting', tone: 'warning', dotClass: PULSING_WARNING_DOT, live: false };
		default:
			return { label: 'Offline', tone: 'danger', dotClass: 'bg-danger', live: false };
	}
}
