package lorek.tachiyomi.webview

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private val logger = KotlinLogging.logger {}

internal fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.number(name: String) = (this[name] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.child(name: String) = this[name] as? JsonObject

/**
 * Devtools is a headless Chromium and the DevTools Protocol to it, over a
 * pipe: there is no port that others could use, and Chromium ends when the
 * pipe closes, also if this process is killed.
 */
internal class Devtools(
    command: File,
    profiles: File,
) {
    /** A Listener hears the events of a session, on the thread that reads the pipe: it must not wait. */
    fun interface Listener {
        fun event(
            method: String,
            params: JsonObject,
        )
    }

    private val profile = Files.createTempDirectory(profiles.apply { mkdirs() }.toPath(), "").toFile()
    private val process =
        ProcessBuilder(
            // Chromium reads the protocol from descriptor 3 and writes it to 4.
            listOf("/bin/sh", "-c", "exec \"$0\" \"$@\" 3<&0 4>&1 </dev/null >/dev/null", command.path) +
                FLAGS + "--user-data-dir=$profile" + "about:blank",
        ).redirectError(ProcessBuilder.Redirect.PIPE).start()
    private val output = process.outputStream
    private val ids = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val listeners = ConcurrentHashMap<String, Listener>()
    private val lastError = ArrayDeque<String>()

    @Volatile
    var closed = false
        private set

    @Volatile
    private var answered = false

    init {
        thread(isDaemon = true, name = "chromium-errors") {
            try {
                process.errorStream.bufferedReader().forEachLine {
                    logger.debug { "chromium: $it" }
                    synchronized(lastError) {
                        if (lastError.size == 5) lastError.removeFirst()
                        lastError += it
                    }
                }
            } catch (_: IOException) {
                // It ended.
            }
        }
        thread(isDaemon = true, name = "chromium") {
            try {
                read()
            } catch (e: IOException) {
                logger.debug(e) { "chromium: ${e.message}" }
            } finally {
                // One that never answered is told of by who started it.
                if (!closed && answered) logger.warn { gone().message!!.replaceFirst("is not running", "ended by itself") }
                close()
            }
        }
    }

    fun listen(
        session: String,
        listener: Listener,
    ) {
        listeners[session] = listener
    }

    fun forget(session: String) {
        listeners.remove(session)
    }

    /** send calls a method; commands of a session are carried out in the order sent. */
    fun send(
        method: String,
        session: String? = null,
        params: JsonObjectBuilder.() -> Unit = {},
    ): CompletableFuture<JsonObject> {
        val id = ids.incrementAndGet()
        val answer = CompletableFuture<JsonObject>()
        waiting[id] = answer
        val message =
            buildJsonObject {
                put("id", id)
                put("method", method)
                put("params", buildJsonObject(params))
                session?.let { put("sessionId", it) }
            }.toString().toByteArray()
        try {
            synchronized(output) {
                output.write(message)
                output.write(0)
                output.flush()
            }
        } catch (e: IOException) {
            close()
        }
        if (closed) waiting.remove(id)?.completeExceptionally(gone())
        return answer
    }

    private fun read() {
        val input = process.inputStream
        val message = ByteArrayOutputStream()
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            var from = 0
            for (i in 0 until n) {
                if (buffer[i] != 0.toByte()) continue
                message.write(buffer, from, i - from)
                handle(message.toString(Charsets.UTF_8))
                message.reset()
                from = i + 1
            }
            message.write(buffer, from, n - from)
        }
    }

    private fun handle(text: String) {
        val message = Json.parseToJsonElement(text) as JsonObject
        answered = true
        val id = message.number("id")
        if (id != null) {
            val answer = waiting.remove(id) ?: return
            val error = message.child("error")
            if (error == null) {
                answer.complete(message.child("result") ?: JsonObject(emptyMap()))
            } else {
                answer.completeExceptionally(IOException("chromium: ${error.text("message")}"))
            }
            return
        }
        val listener = listeners[message.text("sessionId") ?: return] ?: return
        try {
            listener.event(message.text("method").orEmpty(), message.child("params") ?: JsonObject(emptyMap()))
        } catch (e: Exception) {
            logger.warn(e) { "WebView: ${message.text("method")}: ${e.message}" }
        }
    }

    private fun gone() = IOException("Chromium is not running" + synchronized(lastError) { lastError.joinToString("") { "\n$it" } })

    /** close ends Chromium, and fails what still waits for it. */
    fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        process.destroy()
        waiting.keys.toList().forEach { waiting.remove(it)?.completeExceptionally(gone()) }
        listeners.values.toList().forEach { it.event(GONE, JsonObject(emptyMap())) }
        listeners.clear()
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        profile.deleteRecursively()
    }

    companion object {
        /** GONE is the event every session gets when Chromium ends. */
        const val GONE = "gone"

        private val FLAGS =
            listOf(
                "--headless",
                "--remote-debugging-pipe",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-auto-reload", // of pages that could not be loaded
                "--disable-background-networking",
                "--disable-component-update",
                "--disable-default-apps",
                "--disable-dev-shm-usage",
                "--disable-extensions",
                "--disable-sync",
                "--mute-audio",
                "--password-store=basic",
            )
    }
}

/**
 * Chromium is the one browser that all WebViews share; it runs only while
 * there are some. Its profiles, one per run, are in the folder [profiles].
 */
internal class Chromium(
    private val command: File,
    private val profiles: File,
) {
    private var running: Devtools? = null
    private var users = 0
    private var idle = 0

    init {
        // What is left of a process that was killed.
        profiles.deleteRecursively()
        Runtime.getRuntime().addShutdownHook(thread(start = false) { synchronized(this) { running }?.close() })
    }

    /** works says whether it starts: it does not as root, or where a library is missing. Found out once. */
    val works by lazy {
        try {
            val browser = acquire()
            try {
                browser.send("Browser.getVersion").get(START, TimeUnit.SECONDS)
                true
            } finally {
                release()
            }
        } catch (e: Exception) {
            logger.warn { "$command does not start, using HtmlUnit instead: ${e.cause?.message ?: e}" }
            false
        }
    }

    @Synchronized
    fun acquire(): Devtools {
        val browser =
            running?.takeIf { !it.closed } ?: Devtools(command, profiles).also {
                running = it
                it.send("Browser.getVersion").thenAccept { v -> logger.info { "Chromium started: ${v.text("product")}" } }
            }
        users++
        return browser
    }

    @Synchronized
    fun release() {
        if (--users > 0) return
        val turn = ++idle
        CompletableFuture.delayedExecutor(IDLE, TimeUnit.SECONDS).execute {
            val unused = synchronized(this) { if (users == 0 && turn == idle) running.also { running = null } else null }
            if (unused != null && !unused.closed) {
                logger.info { "Chromium stopped: not used for $IDLE seconds" }
                unused.close()
            }
        }
    }

    private companion object {
        const val IDLE = 60L
        const val START = 15L
    }
}
