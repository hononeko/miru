import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { MediaServerSummaryDto } from '$api/types';
import { serversStore } from '$stores/servers.svelte';
import ServerFilterBar from './ServerFilterBar.svelte';

function makeServer(
	id: string,
	name: string,
	serverType: 'plex' | 'jellyfin' = 'plex',
	overrides: Partial<MediaServerSummaryDto> = {}
): MediaServerSummaryDto {
	return {
		id,
		name,
		serverType,
		configured: true,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		...overrides
	};
}

function mockViewport(mobile: boolean) {
	vi.spyOn(window, 'matchMedia').mockImplementation(
		(query: string) =>
			({
				matches: mobile && query.includes('767px'),
				media: query,
				onchange: null,
				addEventListener: vi.fn(),
				removeEventListener: vi.fn(),
				addListener: vi.fn(),
				removeListener: vi.fn(),
				dispatchEvent: vi.fn()
			}) as unknown as MediaQueryList
	);
}

describe('ServerFilterBar', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
	});

	it('renders nothing when 0 or 1 servers are present', () => {
		serversStore.servers = [];
		serversStore.loaded = true;
		const { container } = render(ServerFilterBar, {
			props: { selectedServerId: null, onchange: vi.fn() }
		});
		expect(container.textContent?.trim()).toBe('');
		cleanup();

		serversStore.servers = [makeServer('srv-1', 'Home Plex')];
		const single = render(ServerFilterBar, {
			props: { selectedServerId: null, onchange: vi.fn() }
		});
		expect(single.container.textContent?.trim()).toBe('');
	});

	it('renders the inline segmented bar on desktop for 2–3 servers', async () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin', 'jellyfin', {
				reachable: false,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			}),
			makeServer('srv-3', 'Archive Plex', 'plex', {
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			})
		];
		serversStore.loaded = true;

		const onchange = vi.fn();
		render(ServerFilterBar, { props: { selectedServerId: null, onchange } });

		expect(screen.queryByTestId('server-filter-trigger')).toBeNull();
		const group = screen.getByRole('group', { name: 'Filter by media server' });
		const allBtn = within(group).getByRole('button', { name: 'All Servers' });
		expect(allBtn.getAttribute('aria-pressed')).toBe('true');

		const jfBtn = within(group).getByRole('button', { name: /Studio Jellyfin/ });
		expect(jfBtn.getAttribute('aria-pressed')).toBe('false');
		expect(jfBtn.querySelector('[data-status]')?.getAttribute('data-status')).toBe('offline');
		expect(jfBtn.querySelector('[data-server-glyph="jellyfin"]')).toBeTruthy();
		expect(jfBtn.textContent).toContain('(Offline)');
		expect(jfBtn.querySelector('.sr-only')?.textContent).toContain('Offline');

		const plexBtn = within(group).getByRole('button', { name: /Kerrlab Plex/ });
		expect(plexBtn.querySelector('[data-server-glyph="plex"]')).toBeTruthy();
		expect(plexBtn.querySelector('.sr-only')?.textContent).toContain('Live');
		expect(plexBtn.textContent).not.toContain('(Live)');

		// Healthy polling server omits redundant "(Polling)" parenthetical on inline bar while keeping status dot + sr-only label
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Mock Dispatcharr', 'jellyfin', {
				reachable: true,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			})
		];
		const pollingBtn = await screen.findByRole('button', { name: /Mock Dispatcharr/ });
		expect(pollingBtn.querySelector('[data-status]')?.getAttribute('data-status')).toBe('polling');
		expect(pollingBtn.querySelector('.sr-only')?.textContent).toContain('Polling');
		expect(pollingBtn.textContent).not.toContain('(Polling)');

		// Restore original 3 servers for keyboard navigation assertions
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin', 'jellyfin', {
				reachable: false,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			}),
			makeServer('srv-3', 'Archive Plex', 'plex', {
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			})
		];
		const restoredJfBtn = await screen.findByRole('button', { name: /Studio Jellyfin/ });
		await fireEvent.click(restoredJfBtn);
		expect(onchange).toHaveBeenCalledWith('srv-2');
		onchange.mockClear();

		// Arrow / Home / End keys move focus across inline toggle buttons without auto-selecting
		allBtn.focus();
		await fireEvent.keyDown(allBtn, { key: 'ArrowRight' });
		expect(document.activeElement).toBe(plexBtn);
		expect(onchange).not.toHaveBeenCalled();

		const archiveBtn = within(group).getByRole('button', { name: /Archive Plex/ });
		await fireEvent.keyDown(plexBtn, { key: 'End' });
		expect(document.activeElement).toBe(archiveBtn);
		expect(onchange).not.toHaveBeenCalled();

		await fireEvent.keyDown(archiveBtn, { key: 'Home' });
		expect(document.activeElement).toBe(allBtn);
		expect(onchange).not.toHaveBeenCalled();
	});

	it('switches to a compact Popover picker on desktop when 4 or more servers exist', async () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin (4K HDR)', 'jellyfin', {
				reachable: true,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			}),
			makeServer('srv-3', 'Remote Plex', 'plex', {
				reachable: false,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			}),
			makeServer('srv-4', 'Old Jellyfin', 'jellyfin', {
				configured: false,
				reachable: false,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED'
			})
		];
		serversStore.loaded = true;

		const onchange = vi.fn();
		render(ServerFilterBar, { props: { selectedServerId: null, onchange } });

		const trigger = screen.getByTestId('server-filter-trigger');
		expect(trigger.textContent).toContain('All Servers');
		expect(trigger.textContent).toContain('3 active ·');
		expect(trigger.textContent).toContain('1 historical');
		expect(trigger.getAttribute('aria-expanded')).toBe('false');

		await fireEvent.click(trigger);

		const listbox = await screen.findByRole('listbox', { name: 'Media servers' });
		expect(screen.queryByRole('searchbox', { name: 'Filter servers' })).toBeNull();

		const allOption = within(listbox).getByRole('option', { name: /All Servers/ });
		expect(allOption.getAttribute('aria-selected')).toBe('true');
		expect(allOption.textContent).toContain('2/3 up · 1 historical');
		// Opening the Popover hands focus into the selected listbox option
		await waitFor(() => expect(document.activeElement).toBe(allOption));

		const jfOption = within(listbox).getByRole('option', { name: /Studio Jellyfin \(4K HDR\)/ });
		expect(jfOption.textContent).toContain('JELLYFIN');
		expect(jfOption.textContent).toContain('Polling');

		const offlineOption = within(listbox).getByRole('option', { name: /Remote Plex/ });
		expect(offlineOption.textContent).toContain('Offline');

		const discOption = within(listbox).getByRole('option', { name: /Old Jellyfin/ });
		expect(discOption.textContent).toContain('Disconnected');

		await fireEvent.click(jfOption);
		expect(onchange).toHaveBeenCalledWith('srv-2');
		expect(trigger.getAttribute('aria-expanded')).toBe('false');
		await waitFor(() => {
			expect(screen.queryByRole('listbox', { name: 'Media servers' })).toBeNull();
		});
	});

	it('keeps the compact Popover picker on desktop when total servers exceed 3 even if a page passes a 2–3 server subset', async () => {
		mockViewport(false);
		const plex = makeServer('srv-1', 'Kerrlab Plex', 'plex');
		const silo = makeServer('srv-2', 'Silo', 'jellyfin');
		const navidrome = makeServer('srv-3', 'Mock Navidrome', 'plex');
		const dispatcharr = makeServer('srv-4', 'Mock Dispatcharr', 'jellyfin');
		serversStore.servers = [plex, silo, navidrome, dispatcharr];
		serversStore.loaded = true;

		const onchange = vi.fn();
		render(ServerFilterBar, {
			props: { selectedServerId: null, servers: [plex, silo, navidrome], align: 'end', onchange }
		});

		const trigger = screen.getByTestId('server-filter-trigger');
		expect(trigger.textContent).toContain('All Servers');
		expect(trigger.textContent).toContain('3 servers');

		await fireEvent.click(trigger);
		const listbox = await screen.findByRole('listbox', { name: 'Media servers' });
		expect(within(listbox).getByRole('option', { name: /Kerrlab Plex/ })).toBeTruthy();
		expect(within(listbox).getByRole('option', { name: /Silo/ })).toBeTruthy();
		expect(within(listbox).getByRole('option', { name: /Mock Navidrome/ })).toBeTruthy();
		expect(within(listbox).queryByRole('option', { name: /Mock Dispatcharr/ })).toBeNull();
	});

	it('shows plain server count when all servers are configured and historical count when none are configured', () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin', 'jellyfin'),
			makeServer('srv-3', 'Remote Plex', 'plex'),
			makeServer('srv-4', 'Backup Jellyfin', 'jellyfin')
		];
		serversStore.loaded = true;

		const allConfigured = render(ServerFilterBar, { props: { selectedServerId: null, onchange: vi.fn() } });
		expect(screen.getByTestId('server-filter-trigger').textContent).toContain('4 servers');
		allConfigured.unmount();

		mockViewport(true);
		serversStore.servers = [
			makeServer('srv-old-1', 'Old Plex', 'plex', { configured: false, reachable: false }),
			makeServer('srv-old-2', 'Old Silo', 'jellyfin', { configured: false, reachable: false })
		];
		render(ServerFilterBar, { props: { selectedServerId: null, onchange: vi.fn() } });
		expect(screen.getByTestId('server-filter-trigger').textContent).toContain('2 historical');
	});

	it('displays the active server name and status dot on the compact trigger when filtered', () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin (4K HDR)', 'jellyfin'),
			makeServer('srv-3', 'Remote Plex', 'plex'),
			makeServer('srv-4', 'Backup Jellyfin', 'jellyfin')
		];
		serversStore.loaded = true;

		render(ServerFilterBar, { props: { selectedServerId: 'srv-2', onchange: vi.fn() } });

		const trigger = screen.getByTestId('server-filter-trigger');
		expect(trigger.textContent).toContain('JELLYFIN');
		expect(trigger.textContent).toContain('Studio Jellyfin (4K HDR)');
		expect(trigger.textContent).not.toContain('4 servers');
		expect(trigger.querySelector('[data-status]')?.getAttribute('data-status')).toBe('live');
	});

	it('renders quick search inside the picker when more than 6 servers exist and filters by name or type', async () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Living Room Plex', 'plex'),
			makeServer('srv-2', 'Basement Plex', 'plex'),
			makeServer('srv-3', 'Studio Jellyfin (4K HDR)', 'jellyfin'),
			makeServer('srv-4', 'Parents Plex', 'plex'),
			makeServer('srv-5', 'Cloud Seedbox Jellyfin', 'jellyfin'),
			makeServer('srv-6', 'Cabin Plex', 'plex'),
			makeServer('srv-7', 'Archive Plex', 'plex')
		];
		serversStore.loaded = true;

		const onchange = vi.fn();
		render(ServerFilterBar, { props: { selectedServerId: null, onchange } });

		await fireEvent.click(screen.getByTestId('server-filter-trigger'));

		const search = await screen.findByRole('searchbox', { name: 'Filter servers' });
		// Opening a searchable Popover hands focus directly to the filter input
		await waitFor(() => expect(document.activeElement).toBe(search));
		await fireEvent.input(search, { target: { value: 'jellyfin' } });

		const listbox = screen.getByRole('listbox', { name: 'Media servers' });
		const options = within(listbox).getAllByRole('option');
		expect(options).toHaveLength(2);
		expect(options[0].textContent).toContain('Studio Jellyfin (4K HDR)');
		expect(options[1].textContent).toContain('Cloud Seedbox Jellyfin');

		// Empty state when no servers match
		await fireEvent.input(search, { target: { value: 'nonexistent' } });
		expect(screen.queryByRole('listbox', { name: 'Media servers' })).toBeNull();
		expect(screen.getByText(/No servers match/)).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Clear filter' }));
		expect((search as HTMLInputElement).value).toBe('');
		expect(within(screen.getByRole('listbox', { name: 'Media servers' })).getAllByRole('option')).toHaveLength(8);
	});

	it('uses a full-width trigger and bottom Sheet on mobile even with 2 servers', async () => {
		mockViewport(true);
		serversStore.servers = [
			makeServer('srv-1', 'Kerrlab Plex Primary Media Server', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin (4K HDR Reference)', 'jellyfin', {
				reachable: false,
				websocketEnabled: false,
				websocketState: 'STOPPED'
			})
		];
		serversStore.loaded = true;

		const onchange = vi.fn();
		const { rerender } = render(ServerFilterBar, { props: { selectedServerId: null, onchange } });

		const trigger = screen.getByTestId('server-filter-trigger');
		expect(trigger.getAttribute('aria-haspopup')).toBe('dialog');
		expect(trigger.textContent).toContain('All Servers');
		expect(trigger.textContent).toContain('2 servers');
		expect(screen.queryByTestId('server-filter-clear')).toBeNull();

		await fireEvent.click(trigger);

		const dialog = await screen.findByRole('dialog');
		expect(within(dialog).getByText('Filter by Server')).toBeTruthy();

		const listbox = within(dialog).getByRole('listbox', { name: 'Media servers' });
		const longPlex = within(listbox).getByRole('option', {
			name: /Kerrlab Plex Primary Media Server/
		});
		const longJf = within(listbox).getByRole('option', {
			name: /Studio Jellyfin \(4K HDR Reference\)/
		});
		expect(longPlex.textContent).toContain('Live');
		expect(longJf.textContent).toContain('Offline');

		await fireEvent.click(longJf);
		expect(onchange).toHaveBeenCalledWith('srv-2');
		expect(trigger.getAttribute('aria-expanded')).toBe('false');
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
		});

		// When filtered on mobile, a 1-tap × clear button resets to All Servers without opening the sheet
		onchange.mockClear();
		await rerender({ selectedServerId: 'srv-2', onchange });
		const clearBtn = screen.getByTestId('server-filter-clear');
		expect(clearBtn.getAttribute('aria-label')).toBe('Clear server filter');
		expect(clearBtn.className).toContain('h-11');
		expect(clearBtn.className).toContain('w-11');
		await fireEvent.click(clearBtn);
		expect(onchange).toHaveBeenCalledWith(null);
		expect(screen.queryByRole('dialog')).toBeNull();
	});

	it('supports keyboard navigation across listbox options and from the search input', async () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Server One', 'plex'),
			makeServer('srv-2', 'Server Two', 'jellyfin'),
			makeServer('srv-3', 'Server Three', 'plex'),
			makeServer('srv-4', 'Server Four', 'jellyfin'),
			makeServer('srv-5', 'Server Five', 'plex'),
			makeServer('srv-6', 'Server Six', 'jellyfin'),
			makeServer('srv-7', 'Server Seven', 'plex')
		];
		serversStore.loaded = true;

		render(ServerFilterBar, { props: { selectedServerId: null, onchange: vi.fn() } });
		await fireEvent.click(screen.getByTestId('server-filter-trigger'));

		const search = await screen.findByRole('searchbox', { name: 'Filter servers' });
		const listbox = screen.getByRole('listbox', { name: 'Media servers' });
		const options = within(listbox).getAllByRole('option');

		await fireEvent.keyDown(search, { key: 'ArrowDown' });
		expect(document.activeElement).toBe(options[0]);

		await fireEvent.keyDown(listbox, { key: 'ArrowDown' });
		expect(document.activeElement).toBe(options[1]);

		await fireEvent.keyDown(listbox, { key: 'End' });
		expect(document.activeElement).toBe(options[options.length - 1]);

		await fireEvent.keyDown(listbox, { key: 'Home' });
		expect(document.activeElement).toBe(options[0]);

		await fireEvent.keyDown(listbox, { key: 'ArrowUp' });
		expect(document.activeElement).toBe(options[options.length - 1]);
	});

	it('applies ease-in-out trailing-edge squeeze direction on the inline desktop server switcher', async () => {
		mockViewport(false);
		serversStore.servers = [
			makeServer('srv-1', 'Home Plex', 'plex'),
			makeServer('srv-2', 'Studio Jellyfin', 'jellyfin')
		];
		serversStore.loaded = true;

		const rafQueue: FrameRequestCallback[] = [];
		const rafSpy = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
			rafQueue.push(cb);
			return rafQueue.length;
		});
		try {
			const { rerender } = render(ServerFilterBar, {
				props: { selectedServerId: null, onchange: vi.fn() }
			});
			const group = screen.getByRole('group', { name: 'Filter by media server' });
			Object.defineProperty(group, 'clientWidth', { configurable: true, value: 360 });
			const buttons = within(group).getAllByRole('button');
			for (const [i, btn] of buttons.entries()) {
				Object.defineProperty(btn, 'offsetLeft', { configurable: true, value: i * 110 });
				Object.defineProperty(btn, 'offsetTop', { configurable: true, value: 2 });
				Object.defineProperty(btn, 'offsetWidth', { configurable: true, value: 104 });
				Object.defineProperty(btn, 'offsetHeight', { configurable: true, value: 28 });
			}

			await rerender({ selectedServerId: 'srv-1', onchange: vi.fn() });
			while (rafQueue.length > 0) rafQueue.shift()?.(16);

			await rerender({ selectedServerId: 'srv-2', onchange: vi.fn() });
			const indicator = screen.getByTestId('server-filter-indicator');
			expect(indicator.className).toContain('miru-segmented-indicator');
			expect(indicator.getAttribute('data-animate')).toBe('true');
			expect(indicator.getAttribute('data-direction')).toBe('right');

			await rerender({ selectedServerId: null, onchange: vi.fn() });
			expect(indicator.getAttribute('data-direction')).toBe('left');
		} finally {
			rafSpy.mockRestore();
		}
	});
});
