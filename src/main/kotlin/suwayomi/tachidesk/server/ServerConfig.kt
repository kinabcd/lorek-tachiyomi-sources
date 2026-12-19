// Stand-ins for the parts of Suwayomi-Server that third_party/suwayomi refers
// to but this plugin does not take: the server itself.
package suwayomi.tachidesk.server

import kotlinx.coroutines.flow.MutableStateFlow

/** ServerConfig holds the settings CloudflareInterceptor reads, set from Lorek's services. */
object ServerConfig {
    val flareSolverrEnabled = MutableStateFlow(false)

    /** The address of FlareSolverr without its /v1. */
    val flareSolverrUrl = MutableStateFlow("")

    /** In seconds. */
    val flareSolverrTimeout = MutableStateFlow(60)
    val flareSolverrSessionName = MutableStateFlow("lorek")

    /** In minutes. */
    val flareSolverrSessionTtl = MutableStateFlow(15)
    val flareSolverrAsResponseFallback = MutableStateFlow(false)
}

val serverConfig = ServerConfig

/** ApplicationDirs are where the plugin keeps its files. */
class ApplicationDirs(
    val dataRoot: String,
) {
    val extensionsRoot = "$dataRoot/extensions"
}
