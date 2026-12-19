package lorek.tachiyomi.rpc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ServerTest {
    private val started = CompletableDeferred<Unit>()
    private var background = false
    private var closed = 0

    private val plugin =
        object : Plugin {
            override val name = "Fake"
            override val settings = listOf(Field("url", "位址", "url", required = true))

            override suspend fun open(
                instance: String,
                settings: Map<String, String>,
                services: Services,
            ): Instance {
                if (settings["url"] == null) throw InvalidException("no url")
                return object : Instance {
                    override suspend fun catalogs() = CatalogsResult(listOf(Catalog("1", "One", "zh", false, true)), emptyList())

                    override suspend fun browse(p: BrowseParams): BrowseResult {
                        // Blocks until cancelled.
                        started.complete(Unit)
                        awaitCancellation()
                    }

                    override suspend fun series(id: String): SeriesDetail {
                        if (id == "7") background = isBackground()
                        if (id != "7") throw NotFoundException("no series $id")
                        return SeriesDetail(id, Kind.COMIC, "七", books = listOf(Book("-", "-", listOf(Chapter("11", "第1話", number = 1.0)))))
                    }

                    override suspend fun pages(
                        series: String,
                        book: String,
                        unit: String,
                    ) = listOf(Page("001"))

                    override suspend fun cover(series: String) = Blob(data = "AA==", type = "image/png")

                    override suspend fun page(
                        series: String,
                        book: String,
                        unit: String,
                        index: Int,
                    ) = Blob(url = "https://example.com/$index")

                    override fun close() {
                        closed++
                    }
                }
            }
        }

    /**
     * talk sends lines to a Server and returns its responses by ID. As Lorek
     * does, it waits for the response of a request before sending the next
     * line, except for a line that starts with "NOWAIT "; the line "WAIT"
     * waits for browse to start.
     */
    private fun talk(vararg lines: String): Map<Int, Message> {
        val input = PipedOutputStream()
        val read = PipedInputStream(input)
        val out = ByteArrayOutputStream()
        val t = thread { Server(plugin, out).run(read) }
        val responses = { parse(out) }
        for (line in lines) {
            if (line == "WAIT") {
                runBlocking { withTimeout(5.seconds) { started.await() } }
                continue
            }
            val l = line.removePrefix("NOWAIT ")
            input.write((l + "\n").toByteArray())
            input.flush()
            val id = json.decodeFromString<Message>(l).id ?: continue
            if (l != line) continue
            val deadline = System.nanoTime() + 5_000_000_000
            while (id.jsonPrimitive.int !in responses()) {
                check(System.nanoTime() < deadline) { "no response to $l" }
                Thread.sleep(5)
            }
        }
        input.close()
        t.join(10_000)
        check(!t.isAlive) { "the server did not stop" }
        return responses()
    }

    private fun parse(out: ByteArrayOutputStream): Map<Int, Message> =
        out
            .toString(Charsets.UTF_8)
            .lines()
            .filter { it.isNotBlank() }
            .map { json.decodeFromString<Message>(it) }
            .associateBy { it.id!!.jsonPrimitive.int }

    @Test
    fun requests() {
        val r =
            talk(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocol":1}}""",
                """{"jsonrpc":"2.0","id":2,"method":"catalogs","params":{"instance":"a"}}""",
                """{"jsonrpc":"2.0","id":3,"method":"open","params":{"instance":"a","settings":{}}}""",
                """{"jsonrpc":"2.0","id":4,"method":"open","params":{"instance":"a","settings":{"url":"http://x"}}}""",
                """{"jsonrpc":"2.0","id":5,"method":"series","params":{"instance":"a","series":"7","background":true}}""",
                """{"jsonrpc":"2.0","id":6,"method":"series","params":{"instance":"a","series":"8"}}""",
                """{"jsonrpc":"2.0","id":7,"method":"article","params":{"instance":"a","series":"7","book":"-","unit":"11"}}""",
                """{"jsonrpc":"2.0","id":8,"method":"nope","params":{}}""",
                """{"jsonrpc":"2.0","id":9,"method":"cover","params":{"instance":"a","series":"7"}}""",
            )
        val init = r[1]!!.result!!.jsonObject
        assertEquals(1, init["protocol"]!!.jsonPrimitive.int)
        assertEquals("Fake", init["name"]!!.jsonPrimitive.content)
        assertEquals(Code.NOT_OPEN, r[2]!!.error!!.code)
        assertEquals(Code.INVALID, r[3]!!.error!!.code)
        assertNull(r[4]!!.error)
        val s = json.decodeFromJsonElement<SeriesDetail>(r[5]!!.result!!)
        assertEquals("第1話", s.books[0].units[0].title)
        assertTrue(background)
        assertEquals(Code.NOT_FOUND, r[6]!!.error!!.code)
        assertEquals(Code.WRONG_KIND, r[7]!!.error!!.code)
        assertEquals(Code.METHOD_NOT_FOUND, r[8]!!.error!!.code)
        assertEquals("AA==", r[9]!!.result!!.jsonObject["data"]!!.jsonPrimitive.content)
        assertEquals(1, closed, "instances are closed at the end")
    }

    @Test
    fun cancel() {
        val r =
            talk(
                """{"jsonrpc":"2.0","id":1,"method":"open","params":{"instance":"a","settings":{"url":"http://x"}}}""",
                """NOWAIT {"jsonrpc":"2.0","id":2,"method":"browse","params":{"instance":"a","mode":"popular","page":1}}""",
                "WAIT",
                """{"jsonrpc":"2.0","method":"${'$'}/cancelRequest","params":{"id":2}}""",
                """{"jsonrpc":"2.0","method":"shutdown"}""",
            )
        assertEquals(Code.CANCELLED, r[2]!!.error!!.code)
    }
}
