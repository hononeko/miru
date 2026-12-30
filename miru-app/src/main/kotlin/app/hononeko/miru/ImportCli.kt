package app.hononeko.miru

import app.hononeko.miru.config.ConfigSource
import app.hononeko.miru.importer.cli.JellystatCli
import app.hononeko.miru.importer.cli.PlaybackReportingCli
import app.hononeko.miru.importer.cli.ReconcileCli
import app.hononeko.miru.importer.cli.ServerHistoryCli
import app.hononeko.miru.importer.cli.StreamystatsCli
import app.hononeko.miru.importer.cli.TautulliCli
import app.hononeko.miru.importer.cli.TracearrCli
import java.io.PrintStream

/**
 * Unified CLI router for `miru import <source> ...` supporting `tautulli`, `jellystat`,
 * `tracearr`, `playback-reporting`, `streamystats`, `server`, and `reconcile`.
 */
object ImportCli {
    private const val USAGE =
        "Usage: import <tautulli|jellystat|tracearr|playback-reporting|streamystats|server|reconcile> [options]  " +
            "(run 'import <source> --help' for source options)"

    fun run(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        env: Map<String, String> = System.getenv(),
        hocon: ConfigSource? = ConfigSource.fromClasspathResource(),
    ): Int {
        if (args.isEmpty()) {
            err.println(USAGE)
            return 1
        }
        return when (val subcommand = args.first().trim().lowercase()) {
            "--help", "-h", "help" -> {
                out.println(USAGE)
                0
            }

            "tautulli" -> TautulliCli.run(args = args, out = out, err = err, env = env, hocon = hocon)
            "jellystat" -> JellystatCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            "tracearr" -> TracearrCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            "playback-reporting" -> PlaybackReportingCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            "streamystats" -> StreamystatsCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            "server" -> ServerHistoryCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            "reconcile" -> ReconcileCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            else -> {
                err.println(
                    "Unsupported import source '$subcommand'. Expected 'tautulli', 'jellystat', 'tracearr', " +
                        "'playback-reporting', 'streamystats', 'server', or 'reconcile'.",
                )
                err.println(USAGE)
                1
            }
        }
    }
}
