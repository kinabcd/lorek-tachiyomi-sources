// Stand-ins for the parts of Suwayomi-Server that third_party/suwayomi refers
// to but this plugin does not take: the server itself.
package suwayomi.tachidesk.manga.impl.util.storage

object ImageUtil {
    enum class ImageType(
        val mime: String,
        val extension: String,
    ) {
        AVIF("image/avif", "avif"),
        GIF("image/gif", "gif"),
        HEIF("image/heif", "heif"),
        JPEG("image/jpeg", "jpg"),
        JXL("image/jxl", "jxl"),
        PNG("image/png", "png"),
        WEBP("image/webp", "webp"),
    }
}
