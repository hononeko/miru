import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AdminLibraryBundleDto,
	AdminServerStatusDto,
	LibraryBundleSuggestionDto
} from '$api/types';
import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
import { clearRouteCache } from '$lib/routeCache';
import LibraryBundlesPanel from './LibraryBundlesPanel.svelte';

function makeServer(id: string, name: string, serverType: string): AdminServerStatusDto {
	return {
		id,
		slug: id,
		name,
		serverType,
		configured: true,
		credentialSource: 'STORED_ENCRYPTED',
		envManaged: false,
		envKey: null,
		machineId: `mach-${id}`,
		baseUrl: `http://${id}.local`,
		externalUrl: null,
		pollIntervalSeconds: 10,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		statusMessage: null,
		lastCheckedAtMs: 1_700_000_000_000,
		canDisconnect: true,
		canRemove: false,
		dataSummary: { plays: 5, users: 2, libraries: 2 },
		tautulliBasePath: null,
		excludedLibraryCount: 0
	};
}

describe('LibraryBundlesPanel', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('accepts >=80% suggestion with Undo + View on Libraries, previews <80% suggestion in modal, and displays degraded bundles', async () => {
		const highSuggestion: LibraryBundleSuggestionDto = {
			suggestedName: 'Movies',
			sectionType: 'movie',
			sharedEntityCount: 200,
			overlapPercent: 95,
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Movies',
					itemCount: 205,
					totalSizeBytes: 2_000_000_000_000
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: 'jf-1',
					title: 'Movies',
					itemCount: 200,
					totalSizeBytes: 2_000_000_000_000
				}
			]
		};
		const mediumSuggestion: LibraryBundleSuggestionDto = {
			suggestedName: 'Anime',
			sectionType: 'show',
			sharedEntityCount: 30,
			overlapPercent: 65,
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '2',
					title: 'Anime',
					itemCount: 45,
					totalSizeBytes: 500_000_000_000
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: 'jf-2',
					title: 'Anime',
					itemCount: 40,
					totalSizeBytes: 500_000_000_000
				}
			]
		};
		const degradedBundle: AdminLibraryBundleDto = {
			id: 'b-degraded',
			name: 'Music',
			sectionType: 'artist',
			activeMemberCount: 1,
			degraded: true,
			createdAtMs: 1_000,
			updatedAtMs: 1_000,
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '3',
					title: 'Music',
					itemCount: 50,
					totalSizeBytes: 10_000_000,
					status: 'ACTIVE'
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: 'jf-3',
					title: 'Music',
					itemCount: 50,
					totalSizeBytes: 10_000_000,
					status: 'EXCLUDED'
				}
			]
		};

		let currentBundles: AdminLibraryBundleDto[] = [degradedBundle];
		let currentSuggestions: LibraryBundleSuggestionDto[] = [highSuggestion, mediumSuggestion];

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({
					data: { bundles: currentBundles },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/admin/library-bundles/suggestions') {
				return Promise.resolve({
					data: { suggestions: currentSuggestions },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					liveFetchUnavailable: false,
					libraries: []
				},
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const createdMovies: AdminLibraryBundleDto = {
			id: 'b-movies',
			name: 'Movies',
			sectionType: 'movie',
			activeMemberCount: 2,
			degraded: false,
			createdAtMs: 2_000,
			updatedAtMs: 2_000,
			members: highSuggestion.members.map((m) => ({ ...m, status: 'ACTIVE' as const }))
		};

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async () => {
			currentBundles = [degradedBundle, createdMovies];
			currentSuggestions = [mediumSuggestion];
			return { data: createdMovies, response: new Response(null, { status: 201 }) };
		}) as never);

		const deleteSpy = vi.spyOn(api, 'DELETE').mockImplementation((async () => {
			currentBundles = [degradedBundle];
			currentSuggestions = [highSuggestion, mediumSuggestion];
			return { data: undefined, response: new Response(null, { status: 204 }) };
		}) as never);

		render(LibraryBundlesPanel, {
			servers: [makeServer('srv-plex', 'Home Plex', 'plex'), makeServer('srv-jf', 'Studio Jellyfin', 'jellyfin')]
		});

		await screen.findByText('Detected overlapping libraries');
		expect(screen.getByText('Inactive · 1 active server')).toBeTruthy();
		const bundleBtn = screen.getByRole('button', { name: 'Bundle' });
		const reviewBtn = screen.getByRole('button', { name: 'Review & Bundle' });
		const editBtn = screen.getByRole('button', { name: 'Edit' });
		const removeBtn = screen.getByRole('button', { name: 'Remove Music bundle' });
		for (const btn of [
			screen.getByRole('button', { name: 'New Bundle' }),
			bundleBtn,
			reviewBtn,
			editBtn,
			removeBtn
		]) {
			expect(btn.className).toContain('min-h-11');
			expect(btn.className).toContain('md:min-h-0');
		}

		// Accepting >=80% suggestion shows Undo + View on Libraries
		await fireEvent.click(screen.getByRole('button', { name: 'Bundle' }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/library-bundles', {
				body: {
					name: 'Movies',
					members: [
						{ serverId: 'srv-plex', sectionKey: '1' },
						{ serverId: 'srv-jf', sectionKey: 'jf-1' }
					]
				}
			});
			expect(screen.getByRole('button', { name: 'Undo' })).toBeTruthy();
			expect(screen.getByRole('link', { name: /View on Libraries/i }).getAttribute('href')).toBe('/libraries');
		});

		// Clicking Undo deletes the newly created bundle
		await fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/library-bundles/{id}', {
				params: { path: { id: 'b-movies' } }
			});
		});

		// Clicking <80% suggestion opens prefilled modal
		await fireEvent.click(screen.getByRole('button', { name: 'Review & Bundle' }));
		await screen.findByRole('heading', { name: 'New library bundle' });
	});

	it('preserves Edit bundle title and submit button label throughout the modal exit transition', async () => {
		const existingBundle: AdminLibraryBundleDto = {
			id: 'b-music',
			name: 'Music',
			sectionType: 'artist',
			activeMemberCount: 2,
			degraded: false,
			createdAtMs: 1_000,
			updatedAtMs: 1_000,
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '3',
					title: 'Music',
					itemCount: 50,
					totalSizeBytes: 10_000_000,
					status: 'ACTIVE'
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: 'jf-3',
					title: 'Music',
					itemCount: 50,
					totalSizeBytes: 10_000_000,
					status: 'ACTIVE'
				}
			]
		};

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({
					data: { bundles: [existingBundle] },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/admin/library-bundles/suggestions') {
				return Promise.resolve({
					data: { suggestions: [] },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					liveFetchUnavailable: false,
					libraries: []
				},
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibraryBundlesPanel, {
			servers: [makeServer('srv-plex', 'Home Plex', 'plex'), makeServer('srv-jf', 'Studio Jellyfin', 'jellyfin')]
		});

		const editButton = await screen.findByRole('button', { name: 'Edit' });
		await fireEvent.click(editButton);
		await screen.findByRole('heading', { name: 'Edit bundle · Music' });
		expect(screen.getByRole('button', { name: 'Save bundle' })).toBeTruthy();

		const dialog = screen.getByRole('dialog');
		let finishExit!: () => void;
		const exitFinished = new Promise<void>((resolve) => {
			finishExit = resolve;
		});
		dialog.getAnimations = () => [{ finished: exitFinished } as unknown as Animation];

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));

		expect(dialog.getAttribute('data-state')).toBe('closed');
		expect(screen.getByRole('heading', { name: 'Edit bundle · Music' })).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Save bundle' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'New library bundle' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Create bundle' })).toBeNull();

		finishExit();
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
		});
	});

	it('disables New Bundle when fewer than two servers support libraries', async () => {
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({
					data: { bundles: [] },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { suggestions: [] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const plex = {
			...makeServer('srv-plex', 'Home Plex', 'plex'),
			capabilities: {
				supportsLibraries: true,
				supportsLibraryAccess: true,
				supportsUserRoster: true,
				supportsTermination: true,
				supportsRealtime: true,
				supportsDeepLinks: true,
				supportsMediaChildren: true,
				supportsMediaDetails: true,
				supportsPlaybackProgress: true,
				supportsUserIdentity: true,
				supportsMediaRequests: false,
				supportsReportedIssues: false,
				supportedMediaTypes: ['movie' as const, 'episode' as const],
				historyExportMode: 'PER_PLAY_LOG' as const
			}
		};
		const dispatcharr = {
			...makeServer('srv-disp', 'Dispatcharr', 'dispatcharr'),
			capabilities: {
				supportsLibraries: false,
				supportsLibraryAccess: false,
				supportsUserRoster: false,
				supportsTermination: false,
				supportsRealtime: false,
				supportsDeepLinks: false,
				supportsMediaChildren: false,
				supportsMediaDetails: false,
				supportsPlaybackProgress: false,
				supportsUserIdentity: false,
				supportsMediaRequests: false,
				supportsReportedIssues: false,
				supportedMediaTypes: ['live_tv' as const],
				historyExportMode: 'NONE' as const
			}
		};

		render(LibraryBundlesPanel, {
			servers: [plex, dispatcharr]
		});

		const newBtn = (await screen.findByRole('button', { name: 'New Bundle' })) as HTMLButtonElement;
		expect(newBtn.disabled).toBe(true);
	});

	it('refetches bundles and suggestions automatically on admin:bundles query invalidation', async () => {
		let bundles: AdminLibraryBundleDto[] = [];
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({
					data: { bundles },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { suggestions: [] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibraryBundlesPanel, {
			servers: [makeServer('srv-plex', 'Home Plex', 'plex'), makeServer('srv-jf', 'Studio Jellyfin', 'jellyfin')]
		});

		await screen.findByText('No library bundles yet');

		bundles = [
			{
				id: 'b-refreshed',
				name: '4K Movies',
				sectionType: 'movie',
				activeMemberCount: 2,
				degraded: false,
				createdAtMs: 1_000,
				updatedAtMs: 1_000,
				members: [
					{
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						sectionKey: '1',
						title: '4K Movies',
						itemCount: 50,
						totalSizeBytes: 500_000_000_000,
						status: 'ACTIVE'
					},
					{
						serverId: 'srv-jf',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						sectionKey: 'jf-1',
						title: '4K Movies',
						itemCount: 50,
						totalSizeBytes: 500_000_000_000,
						status: 'ACTIVE'
					}
				]
			}
		];

		await invalidateMiruQueries(queryKeys.adminLibraryBundles());
		await screen.findByRole('button', { name: 'Remove 4K Movies bundle' });
		expect(
			(getSpy.mock.calls as unknown[][]).filter(([url]) => url === '/api/v1/admin/library-bundles').length
		).toBe(2);
		expect(
			(getSpy.mock.calls as unknown[][]).filter(([url]) => url === '/api/v1/admin/library-bundles/suggestions').length
		).toBe(2);
	});

	it('omits the redundant empty state when suggestions exist with zero active bundles, shows member titles/counts, and guards concurrent quick-accepts', async () => {
		let resolvePost!: (val: unknown) => void;
		let resolveRefresh!: (val: unknown) => void;
		let suggestionsGetCount = 0;
		const suggestions: LibraryBundleSuggestionDto[] = [
			{
				suggestedName: 'Movies',
				sectionType: 'movie',
				sharedEntityCount: 198,
				overlapPercent: 92,
				members: [
					{
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						sectionKey: '1',
						title: 'Movies 4K',
						itemCount: 205,
						totalSizeBytes: 2_000_000_000_000
					},
					{
						serverId: 'srv-jf',
						serverName: 'Home Jellyfin',
						serverType: 'jellyfin',
						sectionKey: 'jf-1',
						title: 'Cinema Archive',
						itemCount: 200,
						totalSizeBytes: 2_000_000_000_000
					}
				]
			},
			{
				suggestedName: 'TV Shows',
				sectionType: 'show',
				sharedEntityCount: 512,
				overlapPercent: 88,
				members: [
					{
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						sectionKey: '3',
						title: 'TV Shows',
						itemCount: 520,
						totalSizeBytes: 3_000_000_000_000
					},
					{
						serverId: 'srv-jf',
						serverName: 'Home Jellyfin',
						serverType: 'jellyfin',
						sectionKey: 'jf-3',
						title: 'Series',
						itemCount: 515,
						totalSizeBytes: 3_000_000_000_000
					}
				]
			},
			{
				suggestedName: 'Anime',
				sectionType: 'show',
				sharedEntityCount: 954,
				overlapPercent: 34,
				members: [
					{
						serverId: 'srv-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						sectionKey: '2',
						title: 'Anime',
						itemCount: 1000,
						totalSizeBytes: 500_000_000_000
					},
					{
						serverId: 'srv-jf',
						serverName: 'Home Jellyfin',
						serverType: 'jellyfin',
						sectionKey: 'jf-2',
						title: 'Anime Series',
						itemCount: 980,
						totalSizeBytes: 500_000_000_000
					}
				]
			}
		];

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({ data: { bundles: [] }, response: new Response(null, { status: 200 }) });
			}
			suggestionsGetCount += 1;
			if (suggestionsGetCount === 1) {
				return Promise.resolve({ data: { suggestions }, response: new Response(null, { status: 200 }) });
			}
			return new Promise((resolve) => {
				resolveRefresh = resolve;
			});
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation(
			(() =>
				new Promise((resolve) => {
					resolvePost = resolve;
				})) as never
		);

		render(LibraryBundlesPanel, {
			servers: [makeServer('srv-plex', 'Home Plex', 'plex'), makeServer('srv-jf', 'Home Jellyfin', 'jellyfin')]
		});

		await screen.findByText('Detected overlapping libraries');
		// No redundant centered EmptyState box below actionable suggestions
		expect(screen.queryByText('No library bundles yet')).toBeNull();
		expect(screen.getByText(/No active bundles yet/i)).toBeTruthy();

		// Member library titles and item counts are visible directly on each suggestion row
		expect(screen.getByText('Movies 4K')).toBeTruthy();
		expect(screen.getByText('Cinema Archive')).toBeTruthy();
		expect(screen.getByText('(205)')).toBeTruthy();
		expect(screen.getByText('Anime Series')).toBeTruthy();

		// High-confidence Bundle uses calm accent button while <80% stays outline
		const bundleBtns = screen.getAllByRole('button', { name: 'Bundle' }) as HTMLButtonElement[];
		const reviewBtn = screen.getByRole('button', { name: 'Review & Bundle' }) as HTMLButtonElement;
		expect(bundleBtns[0].className).toContain('bg-accent');
		expect(reviewBtn.className).toContain('bg-transparent');

		// Clicking Bundle disables quick-accept buttons through POST AND post-write refresh (preserving Undo)
		await fireEvent.click(bundleBtns[0]);
		expect(postSpy).toHaveBeenCalledTimes(1);
		expect(bundleBtns[0].disabled).toBe(true);
		expect(bundleBtns[1].disabled).toBe(true);

		resolvePost({
			data: {
				id: 'b-1',
				name: 'Movies',
				sectionType: 'movie',
				activeMemberCount: 2,
				degraded: false,
				createdAtMs: 1_000,
				updatedAtMs: 1_000,
				members: suggestions[0].members.map((m) => ({ ...m, status: 'ACTIVE' as const }))
			},
			response: new Response(null, { status: 201 })
		});
		await screen.findByText(/Bundled 'Movies'/i);
		// Still disabled until the post-create suggestion refresh completes
		expect(bundleBtns[0].disabled).toBe(true);
		expect(bundleBtns[1].disabled).toBe(true);

		resolveRefresh({
			data: { suggestions: suggestions.slice(1) },
			response: new Response(null, { status: 200 })
		});
		await waitFor(() => {
			expect((screen.getByRole('button', { name: 'Bundle' }) as HTMLButtonElement).disabled).toBe(false);
		});
	});

	it('keeps active bundles visible when suggestions fail to load and supports Retry + collapsing large suggestion lists', async () => {
		let failSuggestions = true;
		const manySuggestions: LibraryBundleSuggestionDto[] = Array.from({ length: 8 }, (_, idx) => ({
			suggestedName: `Collection ${idx + 1}`,
			sectionType: 'movie',
			sharedEntityCount: 50 + idx,
			overlapPercent: 60,
			members: [
				{
					serverId: 'srv-jf-1',
					serverName: 'Home Jellyfin',
					serverType: 'jellyfin',
					sectionKey: `a-${idx}`,
					title: `Movies A${idx + 1}`,
					itemCount: 100,
					totalSizeBytes: 1_000_000
				},
				{
					serverId: 'srv-jf-2',
					serverName: 'Offsite Jellyfin',
					serverType: 'jellyfin',
					sectionKey: `b-${idx}`,
					title: `Movies B${idx + 1}`,
					itemCount: 100,
					totalSizeBytes: 1_000_000
				}
			]
		}));

		const activeBundle: AdminLibraryBundleDto = {
			id: 'b-active',
			name: 'Documentaries',
			sectionType: 'movie',
			activeMemberCount: 2,
			degraded: false,
			createdAtMs: 1_000,
			updatedAtMs: 1_000,
			members: manySuggestions[0].members.map((m) => ({ ...m, status: 'ACTIVE' as const }))
		};

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				return Promise.resolve({
					data: { bundles: [activeBundle] },
					response: new Response(null, { status: 200 })
				});
			}
			if (failSuggestions) {
				return Promise.resolve({
					error: { title: 'Unavailable', detail: 'Suggestions timed out', status: 503 },
					response: new Response(null, { status: 503 })
				});
			}
			return Promise.resolve({
				data: { suggestions: manySuggestions },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibraryBundlesPanel, {
			servers: [
				makeServer('srv-jf-1', 'Home Jellyfin', 'jellyfin'),
				makeServer('srv-jf-2', 'Offsite Jellyfin', 'jellyfin')
			]
		});

		// Active bundle stays visible despite suggestions failing; Retry recovers suggestions
		await screen.findByText('Documentaries');
		expect(screen.getByRole('alert').textContent).toContain('Suggestions timed out');

		failSuggestions = false;
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		await screen.findByText('Detected overlapping libraries');
		expect(screen.getAllByTestId('bundle-suggestion-row')).toHaveLength(6);
		// Duplicate server types render distinct server names rather than identical JELLYFIN tags
		expect(screen.getAllByText('Home Jellyfin').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Offsite Jellyfin').length).toBeGreaterThan(0);

		// Expand remaining suggestions and collapse back
		await fireEvent.click(screen.getByRole('button', { name: /Show 2 more suggestions/i }));
		expect(screen.getAllByTestId('bundle-suggestion-row')).toHaveLength(8);
		await fireEvent.click(screen.getByRole('button', { name: 'Show fewer' }));
		expect(screen.getAllByTestId('bundle-suggestion-row')).toHaveLength(6);

		// A subsequent refresh failure after initial load still keeps active rows visible AND surfaces Retry
		let failBundlesRefresh = true;
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles') {
				if (failBundlesRefresh) {
					return Promise.resolve({
						error: { title: 'Unavailable', detail: 'Bundle refresh failed', status: 503 },
						response: new Response(null, { status: 503 })
					});
				}
				return Promise.resolve({
					data: { bundles: [activeBundle] },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { suggestions: manySuggestions },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		await invalidateMiruQueries(queryKeys.adminLibraryBundles());
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Bundle refresh failed');
		});
		expect(screen.getByText('Documentaries')).toBeTruthy();

		failBundlesRefresh = false;
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(screen.queryByText('Bundle refresh failed')).toBeNull();
		});
	});
});
