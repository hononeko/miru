import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { LinkedUserProfileDto, UserDetailResponse, UserSummaryDto } from '$api/types';
import UserNameEditor from './UserNameEditor.svelte';

const profiles: LinkedUserProfileDto[] = [
	{
		userId: 'mu-plex',
		serverId: 'srv-plex',
		serverName: 'Kerrlab Plex',
		serverType: 'plex',
		externalUserId: '1',
		username: 'Vehkiya',
		displayName: 'Sergiu',
		isAdmin: true,
		trackingIgnored: false
	},
	{
		userId: 'mu-jf',
		serverId: 'srv-jf',
		serverName: 'Jellyfin',
		serverType: 'jellyfin',
		externalUserId: 'jf-1',
		username: 'vehkiya',
		displayName: null,
		isAdmin: false,
		trackingIgnored: false
	}
];

const person: UserSummaryDto = {
	id: 'acc-1',
	accountId: 'acc-1',
	serverId: 'srv-plex',
	externalUserId: '1',
	username: 'Vehkiya',
	displayName: 'Sergiu',
	hasCustomDisplayName: false,
	isAdmin: true,
	isStreaming: false,
	activeStreamCount: 0,
	totalPlays: 0,
	totalWatchDurationSec: 0,
	linkedProfiles: profiles,
	trackingIgnored: false
};

const detailOf = (user: UserSummaryDto): UserDetailResponse => ({
	user,
	activeStreams: [],
	recentPlays: [],
	totalPlays: 0,
	totalWatchDurationSec: 0,
	topClients: [],
	topPlatforms: [],
	decisionBreakdown: {
		directPlay: 0,
		directStream: 0,
		transcode: 0,
		hwTranscode: 0,
		total: 0,
		directPlayPercent: 0,
		directStreamPercent: 0,
		transcodePercent: 0,
		hwTranscodePercent: 0
	},
	libraryBreakdown: []
});

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

afterEach(() => {
	vi.restoreAllMocks();
	cleanup();
});

describe('UserNameEditor', () => {
	it('shows the name without an edit button to someone who cannot edit it', () => {
		render(UserNameEditor, { user: person, profiles, canEdit: false });

		expect(screen.getByRole('heading', { name: 'Sergiu' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Edit name' })).toBeNull();
	});

	it('saves a name for the whole person, with every server name shown as a hint', async () => {
		const saved = detailOf({ ...person, displayName: 'Serghei', hasCustomDisplayName: true });
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce(ok(saved));
		const onsaved = vi.fn();
		render(UserNameEditor, { user: person, profiles, canEdit: true, onsaved });

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		const input = screen.getByLabelText('Name') as HTMLInputElement;
		// Nothing set in Miru yet: the field is empty, with the name shown now as its placeholder
		expect(input.value).toBe('');
		expect(input.placeholder).toBe('Sergiu');
		expect(input.maxLength).toBe(100);
		expect(document.activeElement).toBe(input);
		expect(screen.getByText('Kerrlab Plex · Sergiu')).toBeTruthy();
		expect(screen.getByText('Jellyfin · vehkiya')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Use server names' })).toBeNull();

		await fireEvent.input(input, { target: { value: '  Serghei  ' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save' }));

		await waitFor(() => expect(onsaved).toHaveBeenCalledWith(saved));
		expect(patchSpy).toHaveBeenCalledWith('/api/v1/users/{id}', {
			params: { path: { id: 'acc-1' } },
			body: { displayName: 'Serghei' }
		});
		expect(screen.getByRole('status').textContent).toContain('Name saved.');
		expect(screen.queryByLabelText('Name')).toBeNull();
	});

	it('clears a name set in Miru with "Use server names", or by saving it empty', async () => {
		const named = { ...person, displayName: 'Serghei', hasCustomDisplayName: true };
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValue(ok(detailOf(person)));
		render(UserNameEditor, { user: named, profiles, canEdit: true });

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		expect((screen.getByLabelText('Name') as HTMLInputElement).value).toBe('Serghei');
		await fireEvent.click(screen.getByRole('button', { name: 'Use server names' }));
		await waitFor(() => expect(screen.getByRole('status').textContent).toContain('names from the servers show again'));
		expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/users/{id}', {
			params: { path: { id: 'acc-1' } },
			body: { displayName: null }
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		await fireEvent.input(screen.getByLabelText('Name'), { target: { value: '   ' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save' }));
		await waitFor(() => expect(patchSpy).toHaveBeenCalledTimes(2));
		expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/users/{id}', {
			params: { path: { id: 'acc-1' } },
			body: { displayName: null }
		});
	});

	it('keeps the field open with the reason when the server refuses a name, and Escape cancels', async () => {
		vi.spyOn(api, 'PATCH').mockResolvedValueOnce({
			error: {
				type: 'about:blank',
				title: 'Invalid display name',
				status: 400,
				detail: 'Invalid display name',
				errors: { displayName: 'must not contain control characters' }
			},
			response: new Response(null, { status: 400 })
		} as never);
		const onsaved = vi.fn();
		render(UserNameEditor, { user: person, profiles, canEdit: true, onsaved });

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		const input = screen.getByLabelText('Name') as HTMLInputElement;
		await fireEvent.input(input, { target: { value: 'Bad name' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save' }));

		await waitFor(() =>
			expect(screen.getByRole('alert').textContent).toContain('The name must not contain control characters.')
		);
		expect(input.getAttribute('aria-invalid')).toBe('true');
		expect(input.getAttribute('aria-describedby')).toContain('user-display-name-error');
		expect(input.getAttribute('aria-describedby')).toContain('user-display-name-hint');
		expect(onsaved).not.toHaveBeenCalled();
		expect(input.value).toBe('Bad name');

		await fireEvent.keyDown(input, { key: 'Escape' });
		expect(screen.queryByLabelText('Name')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Sergiu' })).toBeTruthy();
		// Focus is restored to the Edit name button on Escape (F21)
		const editBtn = screen.getByRole('button', { name: 'Edit name' });
		await waitFor(() => expect(document.activeElement).toBe(editBtn));
		// Mobile >= 44px touch target class (F25)
		expect(editBtn.className).toContain('h-11');
		expect(editBtn.className).toContain('w-11');
	});

	it('restores focus to Edit name button after saving or clicking Cancel (F21)', async () => {
		const saved = detailOf({ ...person, displayName: 'Serghei', hasCustomDisplayName: true });
		vi.spyOn(api, 'PATCH').mockResolvedValueOnce(ok(saved));
		render(UserNameEditor, { user: person, profiles, canEdit: true });

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Edit name' })));

		await fireEvent.click(screen.getByRole('button', { name: 'Edit name' }));
		await fireEvent.input(screen.getByLabelText('Name'), { target: { value: 'Serghei' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save' }));
		await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Edit name' })));
	});
});
