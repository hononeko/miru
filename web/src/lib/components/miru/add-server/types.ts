import { MiruApiError } from '$api/client';
import type { AdminServerStatusDto, MediaServerProviderDescriptorDto } from '$api/types';

export type ServerProviderType = MediaServerProviderDescriptorDto['serverType'];
export type ServerOnboardingMethod = 'oauth' | 'quick-connect' | 'manual' | 'credentials';
export type ServerProviderCategory = MediaServerProviderDescriptorDto['category'];

export type AddServerMode =
	| {
			kind: 'add';
			initialProvider?: ServerProviderType;
			initialMethod?: ServerOnboardingMethod;
	  }
	| {
			kind: 'reconnect';
			server: AdminServerStatusDto;
	  };

export type ActiveFlow = 'choose' | 'plex-oauth' | 'jellyfin-qc' | 'manual';

export type PlexWizardStep =
	| 'starting'
	| 'waiting'
	| 'expired'
	| 'discovering'
	| 'select'
	| 'scanning-libraries'
	| 'libraries'
	| 'saving'
	| 'done';

export type JellyfinWizardStep =
	| 'url'
	| 'starting'
	| 'waiting'
	| 'expired'
	| 'error'
	| 'libraries'
	| 'saving'
	| 'done';

export type ManualStep = 'form' | 'probing' | 'libraries' | 'submitting' | 'done';

export interface WizardStepDescriptor {
	step: number;
	label: string;
	shortLabel: string;
}

export interface LibraryStepSummary {
	total: number;
	monitored: number;
	excluded: number;
	unavailable: boolean;
	rescanning: boolean;
}

export const EMPTY_LIBRARY_SUMMARY: LibraryStepSummary = {
	total: 0,
	monitored: 0,
	excluded: 0,
	unavailable: false,
	rescanning: false
};

export const PLEX_WIZARD_STEPS: ReadonlyArray<WizardStepDescriptor> = [
	{ step: 1, label: 'Authorize', shortLabel: 'Sign In' },
	{ step: 2, label: 'Select Server', shortLabel: 'Server' },
	{ step: 3, label: 'Choose Libraries', shortLabel: 'Libraries' },
	{ step: 4, label: 'Connected', shortLabel: 'Done' }
];

export const JELLYFIN_WIZARD_STEPS: ReadonlyArray<WizardStepDescriptor> = [
	{ step: 1, label: 'Server URL', shortLabel: 'URL' },
	{ step: 2, label: 'Approve Code', shortLabel: 'Approve' },
	{ step: 3, label: 'Choose Libraries', shortLabel: 'Libraries' },
	{ step: 4, label: 'Connected', shortLabel: 'Done' }
];

export const MANUAL_WIZARD_STEPS: ReadonlyArray<WizardStepDescriptor> = [
	{ step: 1, label: 'Credentials', shortLabel: 'Connect' },
	{ step: 2, label: 'Choose Libraries', shortLabel: 'Libraries' },
	{ step: 3, label: 'Connected', shortLabel: 'Done' }
];

export const MANUAL_WIZARD_STEPS_DIRECT: ReadonlyArray<WizardStepDescriptor> = [
	{ step: 1, label: 'Credentials', shortLabel: 'Connect' },
	{ step: 2, label: 'Connected', shortLabel: 'Done' }
];

export function formatAddServerApiError(err: unknown, fallback: string): string {
	if (err instanceof MiruApiError) {
		if (err.fieldErrors && Object.keys(err.fieldErrors).length > 0) {
			const firstField = Object.entries(err.fieldErrors)[0];
			if (firstField && !err.detail.toLowerCase().includes(firstField[1].toLowerCase())) {
				return `${err.detail} (${firstField[0]}: ${firstField[1]})`;
			}
		}
		return err.detail;
	}
	return fallback;
}
