package android.webkit

/** WebResourceError as in Android; the one of the stubs cannot be made. */
abstract class WebResourceError {
    abstract fun getErrorCode(): Int

    abstract fun getDescription(): CharSequence
}
