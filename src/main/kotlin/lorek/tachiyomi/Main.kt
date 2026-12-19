package lorek.tachiyomi

import lorek.tachiyomi.rpc.serve
import java.io.File
import kotlin.system.exitProcess

const val USAGE = "usage: lorek-tachiyomi-sources [--data DIR]"

fun main(args: Array<String>) {
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--data" -> Runtime.dataDir = File(args.getOrNull(++i) ?: usage())
            else -> usage()
        }
        i++
    }
    serve(TachiyomiPlugin)
    // Threads of the runtime and of extensions would keep the process alive.
    exitProcess(0)
}

private fun usage(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}
