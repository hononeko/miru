import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AdminServerLibrariesResponse,
	AdminServerStatusDto,
	UpdateExcludedLibrariesResponse
} from '$api/types';
import ExcludedLibrariesModal from './ExcludedLibrariesModal.svelte';

function makeServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-plex-1',
		slug: 'plex-home',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		credentialSource: 'STORED_ENCRYPTED',
		envManaged: false,
		envKey: null,
		machineId: 'mach-plex-1',
		baseUrl: 'http://plex-1.local:32400',
		externalUrl: null,
		pollIntervalSeconds: 10,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		statusMessage: null,
		lastCheckedAtMs: 1_700_000_000_000,
		canDisconnect: true,
		canRemove: false,
		dataSummary: { plays: 12, users: 3, libraries: 3 },
		tautulliBasePath: null,
		excludedLibraryCount: 1,
		...overrides
	};
}

function makeLibrariesResponse(
	overrides: Partial<AdminServerLibrariesResponse> = {}
): AdminServerLibrariesResponse {
	return {
		serverId: 'srv-plex-1',
		serverName: 'Home Plex',
		serverType: 'plex',
		liveFetchUnavailable: false,
		libraries: [
			{
				sectionKey: '1',
				title: 'Movies',
				sectionType: 'movie',
				itemCount: 120,
				childCount: 0,
				leafCount: 120,
				totalSizeBytes: 500_000_000_000,
				lastSyncedAtMs: 1_700_000_000_000,
				synced: true,
				excluded: false,
				activeStreamCount: 2
			},
			{
				sectionKey: '2',
				title: 'Empty Clips',
				sectionType: 'movie',
				itemCount: 0,
				childCount: 0,
				leafCount: 0,
				totalSizeBytes: 0,
				lastSyncedAtMs: 1_700_000_000_000,
				synced: true,
				excluded: false,
				activeStreamCount: 0
			},
			{
				sectionKey: '3',
				title: 'Home Videos',
				sectionType: 'photo',
				itemCount: 0,
				childCount: 0,
				leafCount: 0,
				totalSizeBytes: 0,
				lastSyncedAtMs: null,
				synced: false,
				excluded: true,
				activeStreamCount: 0
			}
		],
		...overrides
	};
}

describe('ExcludedLibrariesModal', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('renders positive Monitor switches, active stream impact warning, dirty close confirmation, and saves exclusions', async () => {
		const initial = makeLibrariesResponse();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: initial,
			response: new Response(null, { status: 200 })
		} as never);

		const savedResponse: UpdateExcludedLibrariesResponse = {
			...initial,
			libraries: initial.libraries.map((lib) => ({
				...lib,
				excluded: lib.sectionKey === '1' || lib.sectionKey === '2' || lib.sectionKey === '3'
			})),
			discardedStreamCount: 2,
			reEnabledSectionKeys: []
		};
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: savedResponse,
			response: new Response(null, { status: 200 })
		} as never);

		const onOpenChange = vi.fn();
		const onSaved = vi.fn();

		render(ExcludedLibrariesModal, {
			open: true,
			server: makeServer(),
			onOpenChange,
			onSaved
		});

		await screen.findByRole('switch', { name: 'Monitor Movies on Home Plex' });
		expect(screen.getByText('2 monitored · 1 excluded')).toBeTruthy();
		expect(screen.getByText('2 live streams')).toBeTruthy();
		expect(screen.getByText('Not synced yet')).toBeTruthy();
		expect(screen.getAllByTestId('library-group-header')).toHaveLength(2);

		// Exclude 0 B quick action marks Empty Clips excluded without touching Movies
		await fireEvent.click(screen.getByRole('button', { name: 'Exclude 0 B (1)' }));
		expect(screen.getByText('1 monitored · 2 excluded')).toBeTruthy();

		// Toggling Movies off triggers the live-stream impact warning and 0-monitored warning
		const moviesSwitch = screen.getByRole('switch', { name: 'Monitor Movies on Home Plex' });
		await fireEvent.click(moviesSwitch);
		expect(
			screen.getByText(/2 active streams in newly excluded libraries will stop tracking immediately/i)
		).toBeTruthy();
		expect(screen.getByTestId('zero-monitored-warning')).toBeTruthy();

		// Clicking Cancel while dirty opens the discard confirmation banner instead of closing
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		expect(screen.getByText('Discard unsaved library monitoring changes?')).toBeTruthy();
		expect(onOpenChange).not.toHaveBeenCalled();

		// Keep editing dismisses the banner
		await fireEvent.click(screen.getByRole('button', { name: 'Keep editing' }));
		await waitFor(() =>
			expect(screen.queryByText('Discard unsaved library monitoring changes?')).toBeNull()
		);

		// Saving sends PUT /api/v1/admin/servers/{id}/excluded-libraries and invokes onSaved
		await fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}/excluded-libraries', {
				params: { path: { id: 'srv-plex-1' } },
				body: {
					excludedSectionKeys: expect.arrayContaining(['1', '2', '3'])
				}
			});
			expect(onSaved).toHaveBeenCalledWith(savedResponse);
			expect(onOpenChange).toHaveBeenCalledWith(false);
		});
	});

	it('shows unreachable fallback notice, Monitor all action, and surfaces API save errors inline', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeLibrariesResponse({ liveFetchUnavailable: true }),
			response: new Response(null, { status: 200 })
		} as never);
		vi.spyOn(api, 'PUT').mockResolvedValue({
			error: {
				title: 'Service Unavailable',
				status: 503,
				detail: 'Instance is standing by during rolling update'
			},
			response: new Response(null, { status: 503 })
		} as never);

		const onOpenChange = vi.fn();
		const onSaved = vi.fn();

		render(ExcludedLibrariesModal, {
			open: true,
			server: makeServer({ reachable: false }),
			onOpenChange,
			onSaved
		});

		await screen.findByText('Server unreachable — showing last synced libraries.');
		await fireEvent.click(screen.getByRole('button', { name: 'Monitor all' }));
		expect(screen.getByText('3 monitored · 0 excluded')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));
		await screen.findByText('Instance is standing by during rolling update');
		expect(onSaved).not.toHaveBeenCalled();
		expect(onOpenChange).not.toHaveBeenCalled();
	});

	it('displays bundle tags and warns before saving when excluding a library degrades a 2-member bundle', async () => {
		const initial = makeLibrariesResponse({
			libraries: [
				{
					sectionKey: '1',
					title: 'Movies',
					sectionType: 'movie',
					itemCount: 120,
					childCount: 0,
					leafCount: 120,
					totalSizeBytes: 500_000_000_000,
					lastSyncedAtMs: 1_700_000_000_000,
					synced: true,
					excluded: false,
					activeStreamCount: 0,
					bundleId: 'b-movies',
					bundleName: 'Shared Movies',
					bundleActiveMemberCount: 2
				}
			]
		});
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: initial,
			response: new Response(null, { status: 200 })
		} as never);

		render(ExcludedLibrariesModal, {
			open: true,
			server: makeServer(),
			onOpenChange: vi.fn(),
			onSaved: vi.fn()
		});

		await screen.findByText('Movies');
		expect(screen.getByText('Shared Movies')).toBeTruthy();

		// Toggling Movies off triggers the pre-save bundle degradation warning
		await fireEvent.click(screen.getByRole('switch', { name: 'Monitor Movies on Home Plex' }));
		expect(
			screen.getByText(/Part of 'Shared Movies' bundle — excluding leaves 1 active server/i)
		).toBeTruthy();
	});

	it('preserves the server-specific header title throughout the close transition even if server clears on close', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeLibrariesResponse(),
			response: new Response(null, { status: 200 })
		} as never);

		const onOpenChangeComplete = vi.fn();
		const view = render(ExcludedLibrariesModal, {
			open: true,
			server: makeServer({ name: 'Living Room Plex' }),
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			onSaved: vi.fn()
		});

		await screen.findByRole('heading', { name: 'Libraries · Living Room Plex' });
		const dialog = screen.getByRole('dialog');

		let finishExit!: () => void;
		const exitFinished = new Promise<void>((resolve) => {
			finishExit = resolve;
		});
		dialog.getAnimations = () => [{ finished: exitFinished } as unknown as Animation];

		// Simulate parent immediately closing and nulling server
		await view.rerender({
			open: false,
			server: null,
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			onSaved: vi.fn()
		});

		expect(dialog.getAttribute('data-state')).toBe('closed');
		expect(screen.getByRole('heading', { name: 'Libraries · Living Room Plex' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Manage libraries' })).toBeNull();

		finishExit();
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
			expect(onOpenChangeComplete).toHaveBeenCalledWith(false);
		});
	});
});
