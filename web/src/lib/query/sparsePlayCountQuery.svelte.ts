import type { SparseNativePlayCountResponse } from '$api/types';
import { fetchServerSparseNativePlayCount } from '$lib/tautulliUpload';
import { createMiruQuery, queryKeys } from './createMiruQuery.svelte';

export interface SparseNativePlayCountQuery {
	readonly count: number;
	readonly loading: boolean;
	refetch: () => Promise<SparseNativePlayCountResponse | null>;
}

/**
 * Shared reactive query for a server's sparse native play count eligible for rich upgrade across
 * history importer panels. Uses `queryKeys.adminImportServerSparseCount` with
 * `keepPreviousData: false` and `clearOnError: true` so switching servers or errors never show a
 * stale count from a previously selected server.
 */
export function createSparseNativePlayCountQuery(
	getServerId: () => string | null | undefined
): SparseNativePlayCountQuery {
	const query = createMiruQuery<SparseNativePlayCountResponse>(() => {
		const targetId = getServerId()?.trim() ?? '';
		return {
			key: targetId ? queryKeys.adminImportServerSparseCount(targetId) : null,
			enabled: Boolean(targetId),
			keepPreviousData: false,
			clearOnError: true,
			cache: false,
			fetcher: (signal) => fetchServerSparseNativePlayCount(targetId, signal)
		};
	});

	return {
		get count() {
			return query.data?.sparseNativePlayCount ?? 0;
		},
		get loading() {
			return query.loading;
		},
		refetch: () => query.refetch()
	};
}
