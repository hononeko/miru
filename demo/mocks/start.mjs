import { startDispatcharrMock } from './mock-dispatcharr.mjs';
import { startJellyfinMock } from './mock-jellyfin.mjs';
import { startNavidromeMock } from './mock-navidrome.mjs';
import { startPlexMock } from './mock-plex.mjs';
import { startSiloMock } from './mock-silo.mjs';

const ALL_SERVICES = ['plex', 'jellyfin', 'silo', 'navidrome', 'dispatcharr'];

const args = process.argv.slice(2);
const noAuto = args.includes('--no-auto');
const noHealth = args.includes('--no-health');
const onlyArg = args.find((a) => a.startsWith('--only='));
const hostArg = args.find((a) => a.startsWith('--host='));

const enabled = onlyArg
	? new Set(
			onlyArg
				.slice('--only='.length)
				.split(',')
				.map((s) => s.trim().toLowerCase())
				.filter(Boolean)
		)
	: new Set(ALL_SERVICES);

const overrideHost = hostArg ? hostArg.slice('--host='.length).trim() : null;
const autoSimulate = !noAuto && (process.env.MOCK_AUTO_SIMULATE ?? 'true').toLowerCase() !== 'false';
const healthHost = overrideHost ?? process.env.MOCK_BIND_HOST ?? '127.0.0.1';
const healthPort = noHealth ? 0 : Number(process.env.MOCK_HEALTH_PORT ?? 19000);

const instances = [];

function startService(key, fn) {
	if (!enabled.has(key)) return;
	const overrides = { autoSimulate };
	if (overrideHost) overrides.host = overrideHost;
	const inst = fn(overrides);
	instances.push({ key, ...inst });
}

startService('plex', startPlexMock);
startService('jellyfin', startJellyfinMock);
startService('silo', startSiloMock);
startService('navidrome', startNavidromeMock);
startService('dispatcharr', startDispatcharrMock);

let healthServer = null;
if (healthPort > 0) {
	healthServer = Bun.serve({
		hostname: healthHost,
		port: healthPort,
		fetch(req) {
			const { pathname } = new URL(req.url);
			if (pathname === '/healthz' || pathname === '/readyz') {
				return Response.json({
					status: 'ok',
					autoSimulate,
					services: instances.map(({ key, config }) => ({
						service: key,
						host: config.host,
						port: config.port
					}))
				});
			}
			if (pathname === '/status' || pathname === '/') {
				return Response.json({
					status: 'ok',
					autoSimulate,
					services: Object.fromEntries(
						instances.map(({ key, config }) => [
							key,
							{
								url: `http://${config.host}:${config.port}`,
								controlUrl: `http://${config.host}:${config.port}/__mock/status`
							}
						])
					)
				});
			}
			return Response.json({ error: 'Not found' }, { status: 404 });
		}
	});
}

console.log('=== Miru Demo Mock Media Server Suite ===');
console.log(`Auto-simulation: ${autoSimulate ? 'ENABLED' : 'DISABLED'}`);
for (const { key, config } of instances) {
	console.log(`  [${key.padEnd(11)}] http://${config.host}:${config.port}  (control: /__mock/status)`);
}
if (healthServer) {
	console.log(`  [${'healthz'.padEnd(11)}] http://${healthHost}:${healthPort}/healthz`);
}
console.log('');
console.log('Press Ctrl+C to stop all mock servers.');

function shutdown() {
	console.log('\nShutting down mock servers...');
	for (const inst of instances) {
		try {
			inst.stop();
		} catch {
			// ignore
		}
	}
	if (healthServer) {
		try {
			healthServer.stop(true);
		} catch {
			// ignore
		}
	}
	process.exit(0);
}

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
