package io.github.c4software.gliff.transport

/** How to reach a gliff server over ssh. */
data class SshTarget(
    val host: String,
    val user: String,
    val port: Int = 22,
    /**
     * Remote `gliff-server`. A shell fragment, as in the reference client, so
     * `env WAYLAND_DISPLAY=wayland-1 gliff-server` works; the default expects
     * the binary on `PATH`.
     */
    val serverBin: String = "gliff-server",
    /** Arguments after `--stdio`: `--headless`, or `--output NAME`. */
    val serverArgs: List<String> = emptyList(),
) {
    /**
     * The remote command line. It runs under `sh` whatever the login shell,
     * and fills in `XDG_RUNTIME_DIR` when the ssh server left it out: without
     * a PAM session (Tailscale SSH) it is unset, and the server then cannot
     * find the running Hyprland.
     */
    val command: String
        get() {
            val server = (listOf(serverBin, "--stdio") + serverArgs.map { shellQuote(it) }).joinToString(" ")
            val before = if ("--headless" in serverArgs) HIDE_POINTER else ""
            return "exec sh -c " + shellQuote("$RUNTIME_DIR_DEFAULT; ${before}exec $server")
        }

    companion object {
        /** Parse `[user@]host[:port]`. */
        fun parse(spec: String, defaultUser: String): SshTarget {
            val user = spec.substringBefore('@', defaultUser)
            val rest = spec.substringAfter('@')
            val port = rest.substringAfterLast(':', "").toIntOrNull()
            val host = if (port != null) rest.substringBeforeLast(':') else rest
            require(host.isNotEmpty() && user.isNotEmpty()) { "expected [user@]host[:port], got \"$spec\"" }
            return SshTarget(host = host, user = user, port = port ?: 22)
        }

        private const val RUNTIME_DIR_DEFAULT =
            "export XDG_RUNTIME_DIR=\"\${XDG_RUNTIME_DIR:-/run/user/\$(id -u)}\""

        /**
         * Hides Hyprland's own pointer while a private screen is open.
         * Hyprland draws it into that screen's video, where it trails the
         * finger by the stream's delay; the app draws one that does not.
         * The setting is global: the remote's own monitors lose theirs too.
         *
         * Giving the pointer back cannot be left to a command after the
         * server, as the ssh server may kill them all together. The server
         * inherits a shared lock instead, which the kernel releases however
         * it ends, and a detached watcher (`w`) waits to have it alone. With
         * several private screens, that is when the last one closes.
         *
         * Until then, the watcher looks every two seconds (status 75: still
         * locked) and hides the pointer again if something showed it:
         * Omarchy's screensaver does when it ends, which the first touch
         * from here makes it do, and so does a reload of the configuration.
         *
         * Hyprland takes `eval` with a Lua configuration, `keyword` without.
         * Nothing here may write to stdout, which carries the protocol.
         */
        private val HIDE_POINTER = """
l="${'$'}XDG_RUNTIME_DIR/gliff-pointer.lock"
i="${'$'}{HYPRLAND_INSTANCE_SIGNATURE:-${'$'}(ls -t "${'$'}XDG_RUNTIME_DIR/hypr" 2>/dev/null | head -n 1)}"
s='[ "${'$'}(hyprctl -i "${'$'}0" eval "hl.config({ cursor = { invisible = ${'$'}1 } })")" = ok ] || hyprctl -i "${'$'}0" keyword cursor:invisible "${'$'}1"'
w='while flock -x -w 2 -E 75 "${'$'}1" sh -c "${'$'}2" "${'$'}0" false; [ ${'$'}? = 75 ]; do
hyprctl -i "${'$'}0" getoption cursor:invisible | grep -Eq "^(bool: true|int: 1)" || sh -c "${'$'}2" "${'$'}0" true
done'
if [ -w "${'$'}XDG_RUNTIME_DIR" ] && command -v flock >/dev/null && command -v setsid >/dev/null; then
exec 9>"${'$'}l"
if flock -s -w 2 9; then
sh -c "${'$'}s" "${'$'}i" true </dev/null >/dev/null 2>&1 9>&-
setsid sh -c "${'$'}w" "${'$'}i" "${'$'}l" "${'$'}s" </dev/null >/dev/null 2>&1 9>&- &
fi
fi
""".trimStart()

        internal fun shellQuote(arg: String): String =
            if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "-_./=:@," }) {
                arg
            } else {
                "'" + arg.replace("'", "'\\''") + "'"
            }
    }
}

/**
 * Asking the remote for its keymap, on a channel of its own before the
 * session's. Every platform runs the same command under the same limits.
 */
object RemoteKeymap {
    /**
     * Prints the keymap Hyprland is configured with: its `input:kb_*` options,
     * compiled by `xkbcli`, which comes with the libxkbcommon Hyprland needs.
     */
    private val SCRIPT = """
export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/run/user/${'$'}(id -u)}"
: "${'$'}{HYPRLAND_INSTANCE_SIGNATURE:=${'$'}(ls -t "${'$'}XDG_RUNTIME_DIR/hypr" 2>/dev/null | head -n 1)}"
export HYPRLAND_INSTANCE_SIGNATURE
o() { hyprctl getoption "input:kb_${'$'}1" 2>/dev/null | sed -n "s/^str: //p" | head -n 1; }
set --
for k in rules model layout variant options; do v=${'$'}(o ${'$'}k); if [ -n "${'$'}v" ] && [ "${'$'}v" != "[[EMPTY]]" ]; then set -- "${'$'}@" "--${'$'}k" "${'$'}v"; fi; done
exec xkbcli compile-keymap "${'$'}@"
""".trim()

    /** The remote command line; its output is the keymap, as XKB text. */
    val command: String = "exec sh -c " + SshTarget.shellQuote(SCRIPT)

    /** Past either limit there is no keymap: the session runs on the US default. */
    const val TIMEOUT_MS = 6_000L
    const val MAX_BYTES = 512 * 1024
}
