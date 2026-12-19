// Stand-ins for the parts of Suwayomi-Server that third_party/suwayomi refers
// to but this plugin does not take: the server itself.
package suwayomi.tachidesk.manga.impl.util.source

object GetSource {
    /** onUnregisterAll is called when the user agent changes: sources must be made again for their headers. */
    @Volatile
    var onUnregisterAll: () -> Unit = {}

    fun unregisterAllSources() = onUnregisterAll()
}
