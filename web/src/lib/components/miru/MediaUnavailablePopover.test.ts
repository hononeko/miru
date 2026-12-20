import { tick } from 'svelte';
import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import MediaUnavailablePopover from './MediaUnavailablePopover.svelte';

describe('MediaUnavailablePopover', () => {
	beforeEach(() => {
		mediaDetailsModal.close();
		mediaDetailsModal.clearMissingCache();
		serversStore.servers = [];
	});

	afterEach(() => {
		mediaDetailsModal.close();
		mediaDetailsModal.clearMissingCache();
		cleanup();
	});

	it('renders nothing when unavailable state is null', () => {
		render(MediaUnavailablePopover);
		expect(screen.queryByTestId('media-unavailable-popover')).toBeNull();
	});

	it('renders anchored popover with title, server name, Filter in History, View recorded stats, and no Retry button', async () => {
		const anchor = document.createElement('button');
		anchor.getBoundingClientRect = () =>
			({
				left: 120,
				top: 200,
				right: 260,
				bottom: 230,
				width: 140,
				height: 30,
				x: 120,
				y: 200,
				toJSON: () => ({})
			}) as DOMRect;
		document.body.appendChild(anchor);

		mediaDetailsModal.unavailable = {
			ratingKey: 'del-1',
			serverId: 'srv-1',
			title: 'Spirited Away',
			serverName: 'Main Plex',
			anchorEl: anchor,
			preferSeries: false,
			canViewRecordedStats: true
		};

		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		render(MediaUnavailablePopover);

		const popover = screen.getByTestId('media-unavailable-popover');
		expect(popover.getAttribute('data-placement')).toBe('anchored');
		expect(popover.getAttribute('data-state')).toBe('open');
		expect(popover.getAttribute('data-side')).toBe('bottom');
		expect(screen.getByRole('heading', { name: 'Removed from server' })).toBeTruthy();
		expect(popover.textContent).toMatch(/Spirited Away is no longer in\s+Main Plex's library/);
		expect(screen.queryByRole('button', { name: /Retry/i })).toBeNull();

		const historyLink = screen.getByRole('link', { name: /Filter in History/i });
		expect(historyLink.getAttribute('href')).toBe('/history?q=Spirited+Away');

		const statsBtn = screen.getByRole('button', { name: /View recorded stats/i });
		await fireEvent.click(statsBtn);
		expect(openSpy).toHaveBeenCalledWith('del-1', {
			serverId: 'srv-1',
			preferSeries: false,
			title: 'Spirited Away',
			serverName: 'Main Plex',
			anchorEl: anchor,
			forceFetch: true,
			archivedOnly: true
		});

		openSpy.mockRestore();
		anchor.remove();
	});

	it('falls back to floating placement when anchorEl is absent and hides View recorded stats on bare 404', async () => {
		mediaDetailsModal.unavailable = {
			ratingKey: 'unknown-404',
			serverId: null,
			title: null,
			serverName: null,
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: false
		};

		render(MediaUnavailablePopover);

		const popover = screen.getByTestId('media-unavailable-popover');
		expect(popover.getAttribute('data-placement')).toBe('floating');
		expect(popover.getAttribute('data-state')).toBe('open');
		expect(popover.getAttribute('data-side')).toBe('top');
		expect(popover.className).not.toContain('-translate-x-1/2');
		expect(popover.className).toContain('mx-auto');
		expect(popover.textContent).toContain('This media item is no longer available on the server');
		expect(screen.queryByRole('button', { name: /View recorded stats/i })).toBeNull();
		expect(screen.queryByRole('link', { name: /Filter in History/i })).toBeNull();
		expect(screen.queryByRole('button', { name: /Retry/i })).toBeNull();
		expect(screen.getByRole('button', { name: /Check server again/i })).toBeTruthy();
		expect(popover.className).toContain('rounded-2xl');
	});

	it('dismisses on Escape key, outside click, and close button', async () => {
		mediaDetailsModal.unavailable = {
			ratingKey: 'del-2',
			serverId: null,
			title: 'Dune',
			serverName: null,
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: true
		};

		render(MediaUnavailablePopover);
		expect(screen.getByTestId('media-unavailable-popover')).toBeTruthy();

		// Escape dismisses
		await fireEvent.keyDown(window, { key: 'Escape' });
		expect(mediaDetailsModal.unavailable).toBeNull();

		// Re-open and test outside pointerdown
		mediaDetailsModal.unavailable = {
			ratingKey: 'del-2',
			serverId: null,
			title: 'Dune',
			serverName: null,
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: true
		};
		await tick();
		await fireEvent.pointerDown(document.body);
		expect(mediaDetailsModal.unavailable).toBeNull();

		// Re-open and test close button
		mediaDetailsModal.unavailable = {
			ratingKey: 'del-2',
			serverId: null,
			title: 'Dune',
			serverName: null,
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: true
		};
		const dismissBtn = await screen.findByRole('button', { name: 'Dismiss removed media notice' });
		await fireEvent.click(dismissBtn);
		expect(mediaDetailsModal.unavailable).toBeNull();
	});

	it('uses historyQuery for Filter in History while keeping Artist · Track as the display title', () => {
		mediaDetailsModal.unavailable = {
			ratingKey: 'trk-del',
			serverId: 'srv-1',
			title: 'Nujabes · Feather',
			historyQuery: 'Feather',
			serverName: 'Main Plex',
			anchorEl: null,
			preferSeries: false,
			canViewRecordedStats: true
		};

		render(MediaUnavailablePopover);
		expect(screen.getByTestId('media-unavailable-popover').textContent).toContain('Nujabes · Feather');
		expect(screen.getByRole('link', { name: /Filter in History/i }).getAttribute('href')).toBe('/history?q=Feather');
	});

	it('lets users re-check the server on bare 404 popovers and cycles Tab focus within the popover', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const anchor = document.createElement('button');
		document.body.appendChild(anchor);
		mediaDetailsModal.unavailable = {
			ratingKey: 'missing-404',
			serverId: 'srv-1',
			title: 'Ghost Item',
			serverName: 'Main Plex',
			anchorEl: anchor,
			preferSeries: false,
			canViewRecordedStats: false
		};

		render(MediaUnavailablePopover);
		await tick();
		const popover = screen.getByTestId('media-unavailable-popover');
		const closeBtn = screen.getByRole('button', { name: 'Dismiss removed media notice' });
		const recheckBtn = screen.getByRole('button', { name: /Check server again/i });
		const historyLink = screen.getByRole('link', { name: /Filter in History/i });

		// Shift+Tab from first focusable wraps to last focusable inside the popover
		closeBtn.focus();
		await fireEvent.keyDown(window, { key: 'Tab', shiftKey: true });
		expect(document.activeElement).toBe(historyLink);

		// Tab from last focusable wraps back to first focusable
		await fireEvent.keyDown(window, { key: 'Tab' });
		expect(document.activeElement).toBe(closeBtn);
		expect(popover.contains(document.activeElement)).toBe(true);

		// Clicking "Check server again" clears cache and retries live fetch
		await fireEvent.click(recheckBtn);
		expect(openSpy).toHaveBeenCalledWith('missing-404', {
			serverId: 'srv-1',
			preferSeries: false,
			title: 'Ghost Item',
			serverName: 'Main Plex',
			anchorEl: anchor,
			forceFetch: true
		});

		openSpy.mockRestore();
		anchor.remove();
	});
});
