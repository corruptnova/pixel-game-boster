package com.pixel.gamebooster.utils

/**
 * In-memory stand-in for the Shizuku shell. Emulates `settings get/put/delete` against
 * [settings] (keyed "namespace/name") and records every other command in [commands].
 */
class FakeShell(
    val settings: MutableMap<String, String> = mutableMapOf(),
) : PrivilegedShell {
    @Volatile
    var available: Boolean = true

    val commands = mutableListOf<String>()

    override fun exec(command: String, timeoutSeconds: Long): ShellResult? {
        if (!available) return null
        val stdout = StringBuilder()
        command.split("; ")
            .flatMap { it.split(" && ") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { segment -> handle(segment, stdout) }
        return ShellResult(exitCode = 0, stdout = stdout.toString(), stderr = "")
    }

    fun commandsStartingWith(prefix: String): List<String> = commands.filter { it.startsWith(prefix) }

    private fun handle(segment: String, stdout: StringBuilder) {
        if (segment.startsWith("printf")) {
            val match = GET.find(segment) ?: error("Unexpected read command: $segment")
            val (namespace, name) = match.destructured
            stdout.append('#').append(settings["$namespace/$name"] ?: "null").append('\n')
            return
        }
        PUT.matchEntire(segment)?.let { match ->
            val (namespace, name, value) = match.destructured
            settings["$namespace/$name"] = unquote(value)
            return
        }
        DELETE.matchEntire(segment)?.let { match ->
            val (namespace, name) = match.destructured
            settings.remove("$namespace/$name")
            return
        }
        commands += segment
    }

    private companion object {
        val GET = Regex("""settings get (\w+) (\S+) 2>/dev/null""")
        val PUT = Regex("""settings put (\w+) (\S+) (.+)""")
        val DELETE = Regex("""settings delete (\w+) (\S+)""")

        fun unquote(value: String): String =
            if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value.substring(1, value.length - 1).replace("'\\''", "'")
            } else {
                value
            }
    }
}
