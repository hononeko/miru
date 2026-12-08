package app.hononeko.miru

import app.hononeko.miru.importer.TautulliCli
import app.hononeko.miru.importer.tracearr.TracearrCli
import io.ktor.server.config.ApplicationConfig
import java.io.PrintStream

/**
 * Unified CLI router for `miru import <source> ...` supporting `tautulli` and `tracearr`.
 */
object ImportCli {
    private const val USAGE =
        "Usage: import <tautulli|tracearr> [options]  (run 'import <source> --help' for source options)"

    fun run(
        args: List<String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        env: Map<String, String> = System.getenv(),
        hocon: ApplicationConfig? = defaultHoconConfig(),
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
            "tracearr" -> TracearrCli.run(args = args.drop(1), out = out, err = err, env = env, hocon = hocon)
            else -> {
                err.println("Unsupported import source '$subcommand'. Expected 'tautulli' or 'tracearr'.")
                err.println(USAGE)
                1
            }
        }
    }

    private fun defaultHoconConfig(): ApplicationConfig? =
        runCatching { ApplicationConfig("application.conf") }.getOrNull()
}
