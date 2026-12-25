package lorek.tachiyomi.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

val json =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

private fun log(msg: String) = System.err.println(msg)

/**
 * serve runs plugin on the standard input and output until Lorek sends
 * shutdown or closes the input. Whatever else the program prints to
 * System.out goes to the standard error instead, so it cannot break the
 * protocol.
 */
fun serve(plugin: Plugin) {
    val out = System.out
    System.setOut(PrintStream(System.err, true))
    Server(plugin, out).run(System.`in`)
}

/** Server answers the requests of one Lorek, in parallel. */
class Server(
    private val plugin: Plugin,
    output: OutputStream,
) {
    private val out = output.bufferedWriter(Charsets.UTF_8)
    private val instances = ConcurrentHashMap<String, Instance>()
    private val running = ConcurrentHashMap<String, Job>() // by request ID

    /** run reads requests from input until shutdown or its end, then closes every instance. */
    fun run(input: InputStream) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val reader = input.bufferedReader(Charsets.UTF_8)
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    if (handle(scope, line)) break
                }
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
                instances.values.forEach(::closeQuietly)
                instances.clear()
            }
        }

    /** handle dispatches one message; it reports true for shutdown. */
    private fun handle(
        scope: CoroutineScope,
        line: String,
    ): Boolean {
        val m =
            try {
                json.decodeFromString<Message>(line)
            } catch (e: SerializationException) {
                log("plugin: bad message: $line")
                reply(null, null, Error(Code.PARSE_ERROR, "parse error"))
                return false
            }
        val method = m.method
        if (method == null) {
            log("plugin: bad message: $line")
            return false
        }
        when (method) {
            Method.SHUTDOWN -> return true
            Method.CANCEL -> {
                val id = m.params?.let { runCatching { json.decodeFromJsonElement<CancelParams>(it) }.getOrNull() }?.id
                if (id != null) running[id.toString()]?.cancel()
                return false
            }
        }
        val id = m.id ?: return false // an unknown notification
        val key = id.toString()
        val background = (m.params as? JsonObject)?.get("background")?.jsonPrimitive?.booleanOrNull == true
        val ctx: CoroutineContext = if (background) Background else EmptyCoroutineContext
        val job =
            scope.launch(ctx, start = CoroutineStart.LAZY) {
                try {
                    reply(id, call(method, m.params ?: JsonNull), null)
                } catch (e: CancellationException) {
                    reply(id, null, Error(Code.CANCELLED, "cancelled"))
                } catch (e: Throwable) {
                    // An extension's own message may hide what went wrong.
                    generateSequence(e.cause) { it.cause }.lastOrNull()?.let { log("plugin: $method: $e, caused by $it") }
                    reply(id, null, toError(e))
                } finally {
                    running.remove(key)
                }
            }
        running[key] = job
        job.start()
        return false
    }

    @Synchronized
    private fun reply(
        id: JsonElement?,
        result: JsonElement?,
        error: Error?,
    ) {
        val m = Message(id = id ?: JsonNull, result = if (error == null) (result ?: JsonNull) else null, error = error)
        out.write(json.encodeToString(m))
        out.write("\n")
        out.flush()
    }

    private fun toError(e: Throwable): Error =
        when (e) {
            is RpcException -> Error(e.code, e.message ?: "")
            is SerializationException, is IllegalArgumentException -> Error(Code.INVALID_PARAMS, "invalid params: ${e.message}")
            else -> {
                log("plugin: ${e.stackTraceToString()}")
                Error(Code.INTERNAL, e.message ?: e.toString())
            }
        }

    private fun instance(name: String): Instance = instances[name] ?: throw RpcException(Code.NOT_OPEN, "instance \"$name\" is not open")

    private inline fun <reified T> decode(params: JsonElement): T = json.decodeFromJsonElement(params)

    private fun <T> encode(
        serializer: KSerializer<T>,
        value: T,
    ): JsonElement = json.encodeToJsonElement(serializer, value)

    private inline fun <reified T> encode(value: T): JsonElement = encode(serializer<T>(), value)

    private suspend fun call(
        method: String,
        params: JsonElement,
    ): JsonElement {
        when (method) {
            Method.INITIALIZE -> {
                decode<InitializeParams>(params)
                return encode(InitializeResult(PROTOCOL_VERSION, plugin.name, plugin.settings, plugin.features))
            }

            Method.SUGGEST -> {
                val p = decode<SuggestParams>(params)
                val options = plugin.suggest(p.key, p.query, p.settings) ?: throw RpcException(Code.METHOD_NOT_FOUND, "unknown method $method")
                return encode(SuggestResult(options))
            }

            Method.FIELDS -> {
                val p = decode<FieldsParams>(params)
                val fields = plugin.fields(p.settings) ?: throw RpcException(Code.METHOD_NOT_FOUND, "unknown method $method")
                return encode(FieldsResult(fields))
            }

            Method.OPEN -> {
                val p = decode<OpenParams>(params)
                val opened = plugin.open(p.instance, p.settings, p.services ?: Services())
                instances.put(p.instance, opened)?.let(::closeQuietly)
                return JsonNull
            }

            Method.CLOSE -> {
                val p = decode<InstanceParams>(params)
                instances.remove(p.instance)?.let(::closeQuietly)
                return JsonNull
            }

            Method.CATALOGS -> {
                val p = decode<InstanceParams>(params)
                return encode(instance(p.instance).catalogs())
            }

            Method.BROWSE -> {
                val p = decode<BrowseParams>(params)
                return encode(instance(p.instance).browse(p))
            }

            Method.SERIES -> {
                val p = decode<SeriesParams>(params)
                return encode(instance(p.instance).series(p.series))
            }

            Method.REFRESH -> {
                val p = decode<SeriesParams>(params)
                instance(p.instance).refresh(p.series)
                return JsonNull
            }

            Method.ARTICLE -> {
                val p = decode<UnitParams>(params)
                return encode(ArticleResult(instance(p.instance).article(p.series, p.book, p.unit)))
            }

            Method.PAGES -> {
                val p = decode<UnitParams>(params)
                return encode(PagesResult(instance(p.instance).pages(p.series, p.book, p.unit)))
            }

            Method.COVER -> {
                val p = decode<SeriesParams>(params)
                return encode(instance(p.instance).cover(p.series))
            }

            Method.PAGE -> {
                val p = decode<PageParams>(params)
                return encode(instance(p.instance).page(p.series, p.book, p.unit, p.index))
            }

            Method.ASSET -> {
                val p = decode<AssetParams>(params)
                return encode(instance(p.instance).asset(p.series, p.book, p.unit, p.path))
            }
        }
        throw RpcException(Code.METHOD_NOT_FOUND, "unknown method $method")
    }

    private fun closeQuietly(i: Instance) {
        try {
            i.close()
        } catch (e: Exception) {
            log("plugin: closing an instance: $e")
        }
    }
}
