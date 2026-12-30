import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AccountNotificationPreferencesResponse,
	AccountNotificationTopicPreferenceDto,
	PrincipalResponse
} from '$api/types';
import Toaster from '$components/ui/Toaster.svelte';
import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import SettingsNotificationsPanel from './SettingsNotificationsPanel.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

const baseUser: PrincipalResponse = {
	accountId: 'acc-user-1',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: ['u-plex'],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: 'Elena'
};

const baseAdmin: PrincipalResponse = {
	...baseUser,
	accountId: 'acc-admin-1',
	username: 'admin',
	role: 'ADMIN',
	displayName: 'Admin'
};

function topicDto(
	overrides: Partial<AccountNotificationTopicPreferenceDto> & {
		topic: AccountNotificationTopicPreferenceDto['topic'];
	}
): AccountNotificationTopicPreferenceDto {
	return {
		category: 'requests',
		group: 'alerts',
		audience: 'admin',
		supportedModes: ['off', 'in_app', 'in_app_and_push'],
		policyMode: 'in_app_and_push',
		savedMode: null,
		effectiveMode: 'in_app_and_push',
		clampedByPolicy: false,
		disabledByPolicy: false,
		capabilityGate: 'media_requests',
		featureActive: true,
		...overrides
	};
}

describe('SettingsNotificationsPanel', () => {
	const originalNotification = globalThis.Notification;

	beforeEach(() => {
		Object.defineProperty(globalThis, 'Notification', {
			configurable: true,
			writable: true,
			value: { permission: 'default', requestPermission: vi.fn(async () => 'default') }
		});
		clearRouteCache();
		browserNotificationsStore.reset();
		authStore.loading = false;
		authStore.principal = { ...baseUser };
		vi.spyOn(browserNotificationsStore, 'refreshServerConfig').mockResolvedValue();
	});

	afterEach(() => {
		Object.defineProperty(globalThis, 'Notification', {
			configurable: true,
			writable: true,
			value: originalNotification
		});
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		browserNotificationsStore.reset();
		authStore.principal = null;
	});

	it('renders USER role-aware copy, hides inactive features with EmptyState, and shows policy-disabled static tags', async () => {
		const emptyResponse: AccountNotificationPreferencesResponse = {
			webPushAvailable: false,
			webPushPolicyEnabled: false,
			webPushDisabledReason: 'admin_policy_disabled',
			hasCustomizations: false,
			updatedAtMs: null,
			topics: [
				topicDto({
					topic: 'media_requests_available',
					audience: 'all_users',
					featureActive: false
				})
			]
		};
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(emptyResponse));

		render(SettingsNotificationsPanel, { active: true });

		await waitFor(() => {
			expect(screen.getByText('No notification events are active on this server yet')).toBeTruthy();
		});
		expect(screen.getByTestId('settings-notifications-section').textContent).toContain(
			'when your requested titles become available'
		);
		expect(screen.getByTestId('settings-web-push-disabled-hint').textContent).toContain(
			'paused by server policy'
		);
		expect(screen.queryByRole('link', { name: /Server policy/i })).toBeNull();
		expect(toastsStore.isInlineScopeActive('settings:notifications')).toBe(true);

		cleanup();
		clearRouteCache();
		getSpy.mockResolvedValueOnce(
			ok({
				webPushAvailable: true,
				webPushPolicyEnabled: true,
				webPushDisabledReason: null,
				hasCustomizations: false,
				updatedAtMs: null,
				topics: [
					topicDto({
						topic: 'media_requests_available',
						audience: 'all_users',
						policyMode: 'off',
						effectiveMode: 'off',
						disabledByPolicy: true,
						featureActive: true
					})
				]
			})
		);

		render(SettingsNotificationsPanel, { active: true });
		await waitFor(() => {
			expect(screen.getByText('Disabled by server administrator')).toBeTruthy();
		});
		expect(
			within(screen.getByTestId('notification-topic-row-media_requests_available')).queryByRole('radiogroup')
		).toBeNull();
	});

	it('renders ADMIN grouped topics, policy-clamped controls, Server policy link, Reset, rollback, and 409 drift refetch', async () => {
		authStore.principal = { ...baseAdmin };

		const initialAdminPrefs: AccountNotificationPreferencesResponse = {
			webPushAvailable: true,
			webPushPolicyEnabled: true,
			webPushDisabledReason: null,
			hasCustomizations: true,
			updatedAtMs: 1_000,
			topics: [
				topicDto({
					topic: 'media_requests_pending',
					group: 'alerts',
					policyMode: 'in_app',
					savedMode: 'in_app_and_push',
					effectiveMode: 'in_app',
					clampedByPolicy: true
				}),
				topicDto({
					topic: 'media_requests_auto_approved',
					group: 'alerts',
					policyMode: 'off',
					effectiveMode: 'off',
					disabledByPolicy: true
				}),
				topicDto({
					topic: 'backups_failed',
					category: 'backups',
					group: 'alerts',
					capabilityGate: 'sqlite_backups',
					featureActive: false,
					savedMode: null
				}),
				topicDto({
					topic: 'scheduled_tasks_completed',
					category: 'tasks',
					group: 'actions',
					supportedModes: ['off', 'in_app'],
					policyMode: 'in_app',
					savedMode: 'off',
					effectiveMode: 'off',
					capabilityGate: 'none'
				})
			]
		};

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(ok(initialAdminPrefs));
		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockResolvedValueOnce({
				error: { title: 'Conflict', detail: 'Policy changed', status: 409 },
				response: new Response(null, { status: 409 })
			} as never)
			.mockResolvedValueOnce({
				error: { title: 'Unavailable', detail: 'Database busy', status: 503 },
				response: new Response(null, { status: 503 })
			} as never)
			.mockResolvedValueOnce(
				ok({
					...initialAdminPrefs,
					topics: initialAdminPrefs.topics.map((t) =>
						t.topic === 'scheduled_tasks_completed'
							? { ...t, savedMode: 'in_app', effectiveMode: 'in_app' }
							: t
					)
				})
			);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce(
			ok({
				...initialAdminPrefs,
				hasCustomizations: false,
				topics: initialAdminPrefs.topics.map((t) => ({ ...t, savedMode: null, clampedByPolicy: false }))
			})
		);

		render(SettingsNotificationsPanel, { active: true });
		render(Toaster);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Alerts & Activity' })).toBeTruthy();
			expect(screen.getByRole('heading', { name: 'Background Actions' })).toBeTruthy();
		});
		expect(screen.getByRole('link', { name: /Server policy/i }).getAttribute('href')).toBe(
			'/admin#notifications'
		);
		// Inactive uncustomized SQLite backup row is hidden
		expect(screen.queryByTestId('notification-topic-row-backups_failed')).toBeNull();
		// Disabled-by-policy row shows static tag
		expect(screen.getByText('Off · Disabled by policy')).toBeTruthy();

		// Clamped row disables 'In-app + Push' and shows policy limit note
		const pendingRow = screen.getByTestId('notification-topic-row-media_requests_pending');
		expect(pendingRow.textContent).toContain('Limited to In-app by server policy.');
		expect(
			(within(pendingRow).getByRole('radio', { name: 'In-app + Push' }) as HTMLButtonElement).disabled
		).toBe(true);

		// 409 Conflict triggers auto-refetch and calm status notice
		const getsBefore409 = getSpy.mock.calls.length;
		await fireEvent.click(within(pendingRow).getByRole('radio', { name: 'Off' }));
		await waitFor(() => {
			expect(screen.getByTestId('notification-policy-drift-notice').textContent).toContain(
				'Server notification policy changed'
			);
		});
		expect(getSpy.mock.calls.length).toBeGreaterThan(getsBefore409);

		// 503 error rolls back optimistic selection and surfaces sticky error toast
		const tasksRow = screen.getByTestId('notification-topic-row-scheduled_tasks_completed');
		await fireEvent.click(within(tasksRow).getByRole('radio', { name: 'In-app' }));
		await waitFor(() => {
			const errorToast = screen.getByTestId('miru-toast');
			expect(errorToast.dataset.toastTone).toBe('error');
			expect(errorToast.textContent).toContain('Database busy');
		});
		expect(within(tasksRow).getByRole('radio', { name: 'Off' }).getAttribute('aria-checked')).toBe('true');

		// Successful save replaces error toast with compact Saved toast
		await fireEvent.click(within(tasksRow).getByRole('radio', { name: 'In-app' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/notifications/preferences', {
				body: { topics: { scheduled_tasks_completed: 'in_app' } }
			});
			expect(within(tasksRow).getByRole('radio', { name: 'In-app' }).getAttribute('aria-checked')).toBe('true');
			const savedToast = screen.getByTestId('miru-toast');
			expect(savedToast.dataset.toastTone).toBe('success');
			expect(savedToast.dataset.toastVariant).toBe('compact');
			expect(savedToast.textContent).toContain('Saved');
		});

		// Reset to defaults clears customizations and updates compact toast
		await fireEvent.click(screen.getByRole('button', { name: 'Reset to defaults' }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/notifications/preferences/reset');
			expect(screen.queryByRole('button', { name: 'Reset to defaults' })).toBeNull();
			expect(screen.getByTestId('miru-toast').textContent).toContain('Reset to defaults');
		});
	});

	it('renders registered push devices even when Web Push is paused and handles revoke success & 503 error', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok({
				webPushAvailable: false,
				webPushPolicyEnabled: false,
				webPushDisabledReason: 'admin_policy_disabled',
				hasCustomizations: false,
				updatedAtMs: null,
				topics: []
			})
		);
		browserNotificationsStore.disabledReason = 'admin_policy_disabled';
		browserNotificationsStore.currentEndpointHash = 'hash-self';
		browserNotificationsStore.subscriptions = [
			{
				id: 'sub-self',
				endpointHash: 'hash-self',
				userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) Safari/604.1',
				createdAtMs: 1_000,
				updatedAtMs: 1_000,
				lastSuccessAtMs: 5_000
			},
			{
				id: 'sub-laptop',
				endpointHash: 'hash-laptop',
				userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0 Safari/537.36',
				createdAtMs: 2_000,
				updatedAtMs: 2_000,
				lastSuccessAtMs: null
			}
		];
		const removeSpy = vi
			.spyOn(browserNotificationsStore, 'removeSubscription')
			.mockResolvedValueOnce({
				ok: false,
				status: 503,
				errorDetail: 'Only accepted by the active leader instance.'
			})
			.mockImplementationOnce(async (id) => {
				browserNotificationsStore.subscriptions = browserNotificationsStore.subscriptions.filter(
					(s) => s.id !== id
				);
				return { ok: true, status: 204, errorDetail: null };
			});

		render(SettingsNotificationsPanel, { active: true });
		render(Toaster);

		const list = await screen.findByRole('list', { name: 'Registered push devices' });
		expect(within(list).getByText('Safari on iOS')).toBeTruthy();
		expect(screen.getByTestId('push-device-row-sub-self').getAttribute('data-device-kind')).toBe('mobile');
		expect(within(list).getByText('This device')).toBeTruthy();
		expect(within(list).getByText(/Last delivered/)).toBeTruthy();
		expect(within(list).getByText('Chrome on Linux')).toBeTruthy();
		expect(screen.getByTestId('push-device-row-sub-laptop').getAttribute('data-device-kind')).toBe('desktop');
		expect(within(list).getByText(/Added/)).toBeTruthy();

		// 503 error shows inline alert
		await fireEvent.click(within(list).getByRole('button', { name: 'Remove Chrome on Linux' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('active leader instance');
		});

		// Retry succeeds, updates list, and emits unified compact confirmation toast
		await fireEvent.click(within(list).getByRole('button', { name: 'Remove Chrome on Linux' }));
		await waitFor(() => {
			expect(removeSpy).toHaveBeenLastCalledWith('sub-laptop');
			expect(within(list).queryByText('Chrome on Linux')).toBeNull();
			const toast = screen.getByTestId('miru-toast');
			expect(toast.dataset.toastVariant).toBe('compact');
			expect(toast.textContent).toContain('Removed Chrome on Linux from Web Push');
		});
	});

	it('serializes rapid topic toggle followed immediately by Reset to defaults so PUT never overwrites reset', async () => {
		const initial: AccountNotificationPreferencesResponse = {
			webPushAvailable: true,
			webPushPolicyEnabled: true,
			webPushDisabledReason: null,
			hasCustomizations: true,
			updatedAtMs: 1_000,
			topics: [
				topicDto({
					topic: 'media_requests_available',
					audience: 'all_users',
					savedMode: 'in_app',
					effectiveMode: 'in_app'
				})
			]
		};
		const callOrder: string[] = [];
		let resolvePut!: (value: unknown) => void;
		const putPromise = new Promise((resolve) => {
			resolvePut = resolve;
		});

		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(initial));
		const putSpy = vi.spyOn(api, 'PUT').mockImplementationOnce((async () => {
			callOrder.push('PUT:start');
			const res = await putPromise;
			callOrder.push('PUT:end');
			return res;
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockImplementationOnce((async () => {
			callOrder.push('RESET:start');
			return ok({
				...initial,
				hasCustomizations: false,
				topics: initial.topics.map((t) => ({
					...t,
					savedMode: null,
					effectiveMode: 'in_app_and_push'
				}))
			});
		}) as never);

		render(SettingsNotificationsPanel, { active: true });
		const row = await screen.findByTestId('notification-topic-row-media_requests_available');

		await fireEvent.click(within(row).getByRole('radio', { name: 'Off' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Reset to defaults' }));

		expect(putSpy).toHaveBeenCalledTimes(1);
		expect(postSpy).not.toHaveBeenCalled();

		resolvePut(
			ok({
				...initial,
				topics: initial.topics.map((t) => ({ ...t, savedMode: 'off', effectiveMode: 'off' }))
			})
		);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/notifications/preferences/reset');
			expect(within(row).getByRole('radio', { name: 'In-app + Push' }).getAttribute('aria-checked')).toBe(
				'true'
			);
			expect(screen.queryByRole('button', { name: 'Reset to defaults' })).toBeNull();
		});
		expect(callOrder).toEqual(['PUT:start', 'PUT:end', 'RESET:start']);
	});

	it('hides Reset to defaults above empty state when customized viewer topics become inactive', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok({
				webPushAvailable: true,
				webPushPolicyEnabled: true,
				webPushDisabledReason: null,
				hasCustomizations: true,
				topics: [
					{
						topic: 'media_requests_available',
						category: 'requests',
						group: 'alerts',
						audience: 'all_users',
						supportedModes: ['off', 'in_app', 'in_app_and_push'],
						policyMode: 'in_app_and_push',
						savedMode: 'in_app',
						effectiveMode: 'in_app',
						clampedByPolicy: false,
						disabledByPolicy: false,
						capabilityGate: 'media_requests',
						featureActive: false
					}
				]
			})
		);

		render(SettingsNotificationsPanel);

		expect(await screen.findByText('No notification events are active on this server yet')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Reset to defaults' })).toBeNull();
	});

	it('surfaces Web Push sync error when toggling browser notifications on hits a 503 standby response', async () => {
		authStore.principal = baseAdmin;
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok<AccountNotificationPreferencesResponse>({
				webPushAvailable: true,
				webPushPolicyEnabled: true,
				webPushDisabledReason: null,
				hasCustomizations: false,
				topics: [topicDto({ topic: 'media_requests_pending' })]
			})
		);
		browserNotificationsStore.permission = 'granted';
		browserNotificationsStore.enabled = false;
		vi.spyOn(browserNotificationsStore, 'setEnabled').mockImplementation(async () => {
			browserNotificationsStore.enabled = true;
			browserNotificationsStore.lastPushSyncError =
				'Web Push registration is temporarily unavailable while a standby node hands off. Hidden-tab alerts still work while Miru is open.';
			return { enabled: true, permission: 'granted' };
		});
		vi.spyOn(browserNotificationsStore, 'refreshServerConfig').mockResolvedValue(undefined);

		render(SettingsNotificationsPanel);
		const toggle = await screen.findByRole('switch', { name: /Browser notifications on this device/i });
		await fireEvent.click(toggle);

		expect(
			await screen.findByText(/Web Push registration is temporarily unavailable while a standby node hands off/i)
		).toBeTruthy();
	});
});
