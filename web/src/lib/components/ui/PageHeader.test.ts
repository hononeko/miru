import { cleanup, render, screen } from '@testing-library/svelte';
import { createRawSnippet } from 'svelte';
import { afterEach, describe, expect, it } from 'vitest';
import PageHeader, { PAGE_TITLE_CLASS } from './PageHeader.svelte';

const html = (markup: string) => createRawSnippet(() => ({ render: () => markup }));

describe('PageHeader', () => {
	afterEach(() => cleanup());

	it('draws the title in the shared page-title style, with its subtitle', () => {
		render(PageHeader, { props: { title: 'Playback History', subtitle: '30 plays · Searchable log' } });

		const title = screen.getByRole('heading', { level: 1, name: 'Playback History' });
		expect(title.className).toBe(PAGE_TITLE_CLASS);
		expect(screen.getByText('30 plays · Searchable log')).toBeTruthy();
		expect(screen.queryByRole('link')).toBeNull();
	});

	it('leads with a way back, and keeps badges beside the title and actions on the right', () => {
		render(PageHeader, {
			props: {
				title: 'Movies',
				back: { href: '/libraries', label: 'Libraries' },
				badges: html('<span>PLEX · Home Plex</span>'),
				actions: html('<button type="button">Sync Libraries</button>')
			}
		});

		const back = screen.getByRole('link', { name: 'Libraries' });
		expect(back.getAttribute('href')).toBe('/libraries');
		const header = screen.getByTestId('page-header');
		expect(header.firstElementChild?.contains(back)).toBe(true);
		expect(screen.getByRole('heading', { level: 1 }).parentElement?.textContent).toContain('PLEX · Home Plex');
		expect(header.lastElementChild?.textContent).toContain('Sync Libraries');
	});

	it('lets a page draw its own heading, such as an editable name', () => {
		render(PageHeader, { props: { heading: html('<h1>Alice</h1>'), leading: html('<span>avatar</span>') } });

		expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
		expect(screen.getByRole('heading', { name: 'Alice' })).toBeTruthy();
		expect(screen.getByText('avatar')).toBeTruthy();
	});

	it('merges custom actionsClass onto the actions container', () => {
		render(PageHeader, {
			props: {
				title: 'Playback History',
				actionsClass: 'w-full md:w-auto',
				actions: html('<button type="button">Playback Log</button>')
			}
		});

		const actionsWrapper = screen.getByRole('button', { name: 'Playback Log' }).parentElement;
		expect(actionsWrapper?.className).toContain('w-full');
		expect(actionsWrapper?.className).toContain('md:w-auto');
	});
});
