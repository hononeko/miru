/**
 * Tracks active unsaved Settings sections so chrome-level Sign Out triggers (like AppShell's sidebar)
 * warn before discarding edits made on `/settings`.
 */
class SettingsDirtyState {
	sections = $state<string[]>([]);

	set(next: ReadonlyArray<string>): void {
		this.sections = [...next];
	}

	clear(): void {
		this.sections = [];
	}
}

export const settingsDirty = new SettingsDirtyState();

export function formatUnsavedSignOutWarning(sections: ReadonlyArray<string>): string | undefined {
	if (sections.length === 0) return undefined;
	if (sections.length === 1) {
		return `Your unsaved changes in ${sections[0]} will be lost.`;
	}
	const head = sections.slice(0, -1).join(', ');
	const tail = sections[sections.length - 1];
	return `Your unsaved changes in ${head} and ${tail} will be lost.`;
}
