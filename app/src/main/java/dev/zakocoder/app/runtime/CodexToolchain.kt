package dev.zakocoder.app.runtime

/** Optional complete CLI package, downloaded into Ubuntu after tool-package confirmation. */
object CodexToolchain {
    const val VERSION = "0.172.0"
    const val PATH = "/root/.local/bin"
    val packages = listOf("curl", "ca-certificates", "tar", "gzip", "coreutils", "util-linux")

    // The PID-managed server assumes a working ps and a persistent process namespace.
    // Only adjust interactive starts of our standalone installation, not user CLIs or scripts.
    val interactiveStartup = """
        if [[ /root/.local/bin/codex -ef /root/.codex/packages/standalone/current/bin/codex &&
              $(command -v codex) == /root/.local/bin/codex ]]; then
            codex() {
                case "${'$'}{1-}" in
                    ''|resume|fork) command codex --no-daemon "${'$'}@" ;;
                    *) command codex "${'$'}@" ;;
                esac
            }
        fi
    """.trimIndent()

    // A standalone binary can print its version while still being unable to start. Follow the
    // selected executable and verify its companion files, including installations updated by Codex.
    val PROBE = """
        (codex_binary=${'$'}(readlink -f "${'$'}(command -v codex)") &&
         codex_package=${'$'}(dirname "${'$'}(dirname "${'$'}codex_binary")") &&
         test -s "${'$'}codex_package/codex-package.json" &&
         test -x "${'$'}codex_package/bin/codex-code-mode-host" &&
         test -x "${'$'}codex_package/bin/codex-exec-server" &&
         test -x "${'$'}codex_package/codex-path/rg" &&
         test -x "${'$'}codex_package/codex-resources/bwrap" &&
         codex --version)
    """.trimIndent().replace('\n', ' ')
}
