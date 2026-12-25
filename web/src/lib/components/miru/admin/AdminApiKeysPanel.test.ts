import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { ApiKeyResponse } from '$api/types';
import AdminApiKeysPanel from './AdminApiKeysPanel.svelte';

function makeApiKey(idx: number, overrides: Partial<ApiKeyResponse> = {}): ApiKeyResponse {
	return {
		id: `key-${idx}`,
		accountId: 'acc-admin',
		name: `Service Key ${idx}`,
		keyPrefix: `miru_pfx${idx}`,
		role: idx % 2 === 0 ? 'ADMIN' : 'USER',
		createdAtMs: 1_700_000_000_000 - idx * 60_000,
		expiresAtMs: null,
		lastUsedAtMs: null,
		revokedAtMs: null,
		...overrides
	};
}

describe('AdminApiKeysPanel', () => {
	let deleteSpy: ReturnType<typeof vi.spyOn>;

	beforeEach(() => {
		deleteSpy = vi.spyOn(api, 'DELETE');
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('hides the bulk management toolbar when 5 or fewer active keys exist', () => {
		const keys = [1, 2, 3, 4, 5].map((i) => makeApiKey(i));
		render(AdminApiKeysPanel, {
			props: {
				apiKeys: keys,
				loading: false,
				hasLoaded: true,
				onRefreshKeys: vi.fn().mockResolvedValue(undefined)
			}
		});

		expect(screen.queryByTestId('api-keys-toolbar')).toBeNull();
		expect(screen.getByText('Service Key 1')).toBeTruthy();
	});

	it('shows search, role filter, and multi-select bulk revoke when more than 5 active keys exist', async () => {
		const keys = [1, 2, 3, 4, 5, 6].map((i) =>
			makeApiKey(i, {
				name: i === 2 ? 'Grafana Admin' : `Integration ${i}`,
				role: i <= 2 ? 'ADMIN' : 'USER'
			})
		);
		const onRefreshKeys = vi.fn().mockResolvedValue(undefined);
		deleteSpy.mockResolvedValue({
			data: undefined,
			error: undefined,
			response: new Response(null, { status: 204 })
		} as never);

		render(AdminApiKeysPanel, {
			props: {
				apiKeys: keys,
				loading: false,
				hasLoaded: true,
				onRefreshKeys
			}
		});

		const toolbar = screen.getByTestId('api-keys-toolbar');
		expect(toolbar).toBeTruthy();

		// Filter by role (Admin -> 2 keys)
		const roleFilter = within(toolbar).getByRole('radiogroup', { name: 'Filter API keys by role' });
		await fireEvent.click(within(roleFilter).getByRole('radio', { name: 'Admin' }));
		await waitFor(() => expect(screen.queryByText('Integration 3')).toBeNull());
		expect(screen.getByText('Grafana Admin')).toBeTruthy();
		expect(screen.getByText('Integration 1')).toBeTruthy();

		// Search narrows further
		await fireEvent.input(within(toolbar).getByLabelText('Filter API keys'), {
			target: { value: 'grafana' }
		});
		await waitFor(() => expect(screen.queryByText('Integration 1')).toBeNull());
		expect(screen.getByText('Grafana Admin')).toBeTruthy();

		// Clear search, select all visible Admin keys (2), and bulk-revoke via confirmation popover
		await fireEvent.click(within(toolbar).getByRole('button', { name: 'Clear API key search' }));
		await fireEvent.click(within(toolbar).getByLabelText('Select all visible API keys'));

		const bulkBar = screen.getByTestId('api-keys-bulk-actions');
		expect(bulkBar.textContent).toContain('2 selected');

		await fireEvent.click(within(bulkBar).getByRole('button', { name: /Revoke 2 selected API keys/i }));
		const dialog = await screen.findByRole('dialog');
		const confirmBtn = within(dialog).getByRole('button', { name: /Revoke 2 keys/i });
		// Click-twice accessible fallback for hold-to-confirm
		await fireEvent.click(confirmBtn);
		await fireEvent.click(confirmBtn);

		await waitFor(() => expect(deleteSpy).toHaveBeenCalledTimes(2));
		expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/api-keys/{id}', {
			params: { path: { id: 'key-1' } }
		});
		expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/api-keys/{id}', {
			params: { path: { id: 'key-2' } }
		});
		expect(onRefreshKeys).toHaveBeenCalled();
	});
});
