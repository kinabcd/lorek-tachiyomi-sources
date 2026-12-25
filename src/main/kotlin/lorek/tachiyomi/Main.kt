package lorek.tachiyomi

import lorek.tachiyomi.rpc.serve
import java.io.File
import kotlin.system.exitProcess

const val USAGE = "usage: lorek-tachiyomi-sources [--data DIR] [--chromium PROGRAM]"

/** CHROMIUM is what WebViews run on, where it is in PATH. */
private const val CHROMIUM = "chromium"

fun main(args: Array<String>) {
    var chromium = CHROMIUM
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--data" -> Runtime.dataDir = File(args.getOrNull(++i) ?: usage())
            "--chromium" -> chromium = args.getOrNull(++i) ?: usage()
            else -> usage()
        }
        i++
    }
    Runtime.chromium = find(chromium)
    // The sources work without it, so only one that was asked for is missed.
    if (Runtime.chromium == null && chromium != CHROMIUM) System.err.println("--chromium: there is no program $chromium, using HtmlUnit instead")
    serve(TachiyomiPlugin)
    // Threads of the runtime and of extensions would keep the process alive.
    exitProcess(0)
}

/** find is the program at path, or the one of that name in PATH; null if there is none that can run. */
private fun find(path: String): File? {
    val folders = if (File.separator in path) listOf("") else System.getenv("PATH").orEmpty().split(File.pathSeparator)
    return folders
        .map { if (it.isEmpty()) File(path) else File(it, path) }
        .firstOrNull { it.isFile && it.canExecute() }
        ?.absoluteFile
}

private fun usage(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}
