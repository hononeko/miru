export type NamedServer = {
	id?: string | null;
	slug?: string | null;
	name: string;
	serverType?: string | null;
};

/**
 * Returns a concise disambiguator (`slug`, else short `id` prefix) when two or more servers in
 * [allServers] share the same display name (case-insensitive, trimmed), or `null` when the name
 * is unique.
 */
export function getServerDisambiguator(
	server: NamedServer,
	allServers: ReadonlyArray<NamedServer>
): string | null {
	const normalizedName = server.name.trim().toLowerCase();
	if (!normalizedName) return null;

	let matches = 0;
	for (const candidate of allServers) {
		if (candidate.name.trim().toLowerCase() === normalizedName) {
			matches += 1;
			if (matches > 1) break;
		}
	}
	if (matches <= 1) return null;

	const slug = server.slug?.trim();
	if (slug) return slug;

	const id = server.id?.trim();
	if (id) return id.length > 8 ? id.slice(0, 8) : id;

	return null;
}

/**
 * Formats a server's display name, appending ` (${disambiguator})` only when another server in
 * [allServers] shares the same display name.
 */
export function formatDisambiguatedServerName(
	server: NamedServer,
	allServers: ReadonlyArray<NamedServer>
): string {
	const name = server.name.trim();
	const disambiguator = getServerDisambiguator(server, allServers);
	if (!disambiguator) return name;
	return `${name} (${disambiguator})`;
}
