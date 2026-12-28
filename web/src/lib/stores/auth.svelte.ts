import { api, MiruApiError, unwrap } from '$api/client';
import type { AuthProvidersResponse, PrincipalResponse, ProblemDetails } from '$api/types';
import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
import { registerRouteCacheAuthScopeReader, type RouteCacheScope } from '$lib/routeCache';
import { safeHttpUrl } from '$lib/utils';
import { preferencesStore } from './preferences.svelte';
import { registerAuthStoreResetter, resetSessionStores } from './sessionReset';

export function computePrincipalScopeKey(principal: PrincipalResponse): string {
	const sortedLinked = Array.from(new Set(principal.linkedMediaUserIds ?? [])).sort().join('\u0000');
	return `${principal.accountId}\u0001${principal.role}\u0001${sortedLinked}`;
}

function computeRouteCacheScopeFingerprint(principal: PrincipalResponse | null): string | null {
	if (principal === null) return null;
	const isUnlinked = principal.role !== 'ADMIN' && principal.linkedMediaUserIds.length === 0;
	if (isUnlinked) return null;
	return computePrincipalScopeKey(principal);
}

export class AuthStore {
	loading = $state(true);
	authMode = $state<'local' | 'oidc' | 'none'>('local');
	localEnabled = $state(true);
	oidcEnabled = $state(false);
	oidcDisplayName = $state('SSO');
	oidcLoginUrl = $state<string | null>(null);
	oidcLogoutUrl = $state<string | null>(null);
	setupRequired = $state(false);
	serverVersion = $state<string | null>(null);
	#principal = $state<PrincipalResponse | null>(null);
	#scopeFingerprint: string | null = null;
	#routeCacheScope = $state.raw<RouteCacheScope | null>(null);
	loggingOut = $state(false);
	error = $state<string | null>(null);

	get principal(): PrincipalResponse | null {
		return this.#principal;
	}

	set principal(next: PrincipalResponse | null) {
		this.#principal = next;
		const nextFingerprint = computeRouteCacheScopeFingerprint(next);
		if (nextFingerprint === null) {
			this.#scopeFingerprint = null;
			this.#routeCacheScope = null;
		} else if (nextFingerprint !== this.#scopeFingerprint || this.#routeCacheScope === null) {
			this.#scopeFingerprint = nextFingerprint;
			this.#routeCacheScope = Object.freeze({ id: Symbol('RouteCacheScope') });
		}
	}

	get routeCacheScope(): RouteCacheScope | null {
		return this.#routeCacheScope;
	}

	get authenticated(): boolean {
		return this.#principal !== null;
	}

	get isAdmin(): boolean {
		return this.#principal?.role === 'ADMIN';
	}

	get isUnlinkedUser(): boolean {
		return (
			this.#principal !== null &&
			this.#principal.role !== 'ADMIN' &&
			this.#principal.linkedMediaUserIds.length === 0
		);
	}

	async init(): Promise<void> {
		this.loading = true;
		this.error = null;
		try {
			const [providersRes, meRes] = await Promise.all([
				api.GET('/api/v1/auth/providers'),
				api.GET('/api/v1/auth/me').catch(() => ({ data: undefined, error: undefined }))
			]);
			const providers: AuthProvidersResponse = unwrap(providersRes);
			this.authMode = providers.authMode;
			this.localEnabled = providers.localEnabled;
			this.oidcEnabled = providers.oidcEnabled;
			this.oidcDisplayName = providers.oidcDisplayName;
			this.oidcLoginUrl = providers.oidcLoginUrl ?? null;
			this.oidcLogoutUrl = providers.oidcLogoutUrl ?? null;
			this.setupRequired = providers.setupRequired;
			this.serverVersion = providers.version ?? null;

			if (!providers.setupRequired && meRes.data) {
				this.principal = meRes.data;
				// Kick off preferences hydration synchronously before `loading = false` mounts routes,
				// preventing cold-load analytics queries from firing and aborting mid-flight.
				const accountKey = meRes.data.accountId ?? 'default';
				if (preferencesStore.loadedAccountId !== accountKey) {
					void preferencesStore.loadForAccount(accountKey);
				}
			} else {
				this.principal = null;
			}
		} catch (e) {
			this.error = e instanceof MiruApiError ? e.detail : 'Unable to reach Miru backend';
			this.principal = null;
		} finally {
			this.loading = false;
		}
	}

	private resetClientSessionState(): void {
		resetSessionStores();
	}

	private shouldResetForPrincipalChange(next: PrincipalResponse): boolean {
		return (
			this.principal !== null &&
			computePrincipalScopeKey(this.principal) !== computePrincipalScopeKey(next)
		);
	}

	async login(username: string, password: string): Promise<PrincipalResponse> {
		const principal = unwrap(
			await api.POST('/api/v1/auth/login', {
				body: { username, password }
			})
		);
		if (this.shouldResetForPrincipalChange(principal)) {
			this.principal = null;
			this.resetClientSessionState();
		}
		this.principal = principal;
		this.setupRequired = false;
		this.error = null;
		return principal;
	}

	async setupAdmin(username: string, password: string, email?: string): Promise<PrincipalResponse> {
		const principal = unwrap(
			await api.POST('/api/v1/auth/setup', {
				body: { username, password, email: email?.trim() || null }
			})
		);
		if (this.shouldResetForPrincipalChange(principal)) {
			this.principal = null;
			this.resetClientSessionState();
		}
		this.principal = principal;
		this.setupRequired = false;
		this.error = null;
		return principal;
	}

	setPrincipal(principal: PrincipalResponse): void {
		this.principal = principal;
	}

	reset(): void {
		this.loading = true;
		this.authMode = 'local';
		this.localEnabled = true;
		this.oidcEnabled = false;
		this.oidcDisplayName = 'SSO';
		this.oidcLoginUrl = null;
		this.oidcLogoutUrl = null;
		this.setupRequired = false;
		this.serverVersion = null;
		this.principal = null;
		this.loggingOut = false;
		this.error = null;
	}

	async refreshPrincipal(): Promise<PrincipalResponse | null> {
		if (this.setupRequired) return null;
		const meRes = await api.GET('/api/v1/auth/me');
		if (meRes.data) {
			this.principal = meRes.data;
			return meRes.data;
		}
		return null;
	}

	get isOidcSession(): boolean {
		return this.oidcEnabled && this.principal?.authProvider?.toUpperCase() === 'OIDC';
	}

	async logout(): Promise<boolean> {
		if (this.loggingOut) return false;
		const useOidcLogout = this.isOidcSession;
		this.loggingOut = true;
		let endSessionUrl: string | null = null;
		try {
			await browserNotificationsStore.unsubscribeOnSignOut().catch(() => {});
			if (useOidcLogout) {
				const res: { data?: { endSessionUrl?: string | null }; error?: unknown; response: Response } =
					await api.POST('/api/v1/auth/oidc/logout');
				if (res.response.status === 401) {
					this.principal = null;
					this.resetClientSessionState();
					return false;
				}
				if (res.error !== undefined || !res.response.ok) {
					const problem =
						res.error && typeof res.error === 'object'
							? (res.error as Partial<ProblemDetails>)
							: undefined;
					throw new MiruApiError(res.response.status, problem);
				}
				endSessionUrl = safeHttpUrl(res.data?.endSessionUrl ?? null);
			} else {
				const res: { error?: unknown; response: Response } = await api.POST('/api/v1/auth/logout');
				if (res.response.status === 401) {
					this.principal = null;
					this.resetClientSessionState();
					return false;
				}
				if (res.error !== undefined || !res.response.ok) {
					const problem =
						res.error && typeof res.error === 'object'
							? (res.error as Partial<ProblemDetails>)
							: undefined;
					throw new MiruApiError(res.response.status, problem);
				}
			}
			this.principal = null;
			this.resetClientSessionState();
		} finally {
			this.loggingOut = false;
		}
		if (endSessionUrl && typeof window !== 'undefined') {
			window.location.assign(endSessionUrl);
			return true;
		}
		return false;
	}
}

export const authStore = new AuthStore();

registerRouteCacheAuthScopeReader(() => authStore.routeCacheScope);
registerAuthStoreResetter(() => authStore.reset());
