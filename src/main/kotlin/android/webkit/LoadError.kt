package android.webkit

/** LoadError is a WebResourceError, whose constructor only its own package can call. */
class LoadError(
    private val description: String,
) : WebResourceError() {
    override fun getErrorCode() = WebViewClient.ERROR_UNKNOWN

    override fun getDescription(): CharSequence = description
}
