// Package lorek.tachiyomi.rpc is Lorek's source plugin protocol (v1): JSON-RPC
// 2.0, one message per line, requests from Lorek on standard input and
// responses on standard output. See docs/source-plugin.md in Lorek.
package lorek.tachiyomi.rpc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

const val PROTOCOL_VERSION = 1

object Method {
    const val INITIALIZE = "initialize"
    const val OPEN = "open"
    const val CLOSE = "close"
    const val CATALOGS = "catalogs"
    const val BROWSE = "browse"
    const val SERIES = "series"
    const val REFRESH = "refresh"
    const val ARTICLE = "article"
    const val PAGES = "pages"
    const val COVER = "cover"
    const val PAGE = "page"
    const val ASSET = "asset"
    const val SUGGEST = "suggest"
    const val FIELDS = "fields"
    const val SHUTDOWN = "shutdown"
    const val CANCEL = "\$/cancelRequest"
}

object Code {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL = -32603

    const val NOT_FOUND = -32001 // the series, unit or page does not exist
    const val INVALID = -32002 // a request the source cannot serve
    const val WRONG_KIND = -32003 // article of a comic, pages of a novel
    const val REMOTE = -32004 // the site behind the source failed
    const val NOT_OPEN = -32005 // the instance is not open
    const val CANCELLED = -32800 // cancelled by $/cancelRequest
}

/** RpcException is a failure answered to Lorek with its code. */
open class RpcException(val code: Int, message: String, cause: Throwable? = null) : Exception(message, cause)

class NotFoundException(message: String = "not found") : RpcException(Code.NOT_FOUND, message)

class InvalidException(message: String) : RpcException(Code.INVALID, message)

class WrongKindException(message: String = "wrong series type") : RpcException(Code.WRONG_KIND, message)

class RemoteException(message: String, cause: Throwable? = null) : RpcException(Code.REMOTE, message, cause)

@Serializable
data class Message(
    val jsonrpc: String = "2.0",
    val id: JsonElement? = null,
    val method: String? = null,
    val params: JsonElement? = null,
    val result: JsonElement? = null,
    val error: Error? = null,
)

@Serializable
data class Error(val code: Int, val message: String)

// ---- initialize ----

@Serializable
data class InitializeParams(val protocol: Int)

/** InitializeResult says what the plugin is; features are the optional methods it serves. */
@Serializable
data class InitializeResult(
    val protocol: Int,
    val name: String,
    val settings: List<Field>,
    val features: List<String> = emptyList(),
)

/**
 * Field is one setting of an instance. Its type is text, url, password,
 * select, multiselect (a JSON array of values) or bool ("true", "false").
 */
@Serializable
data class Field(
    val key: String,
    val label: String,
    val type: String = "text",
    val required: Boolean = false,
    val default: String? = null,
    val placeholder: String? = null,
    val help: String? = null,
    /** The choices of a select or multiselect. */
    val options: List<Option>? = null,
    /** Values of this text field are suggested as one types (suggest). */
    val suggest: Boolean = false,
)

@Serializable
data class Option(
    val value: String,
    val label: String,
    val detail: String? = null,
)

// ---- settings form ----

@Serializable
data class SuggestParams(
    val key: String,
    val query: String = "",
    val settings: Map<String, String> = emptyMap(),
)

@Serializable
data class SuggestResult(val options: List<Option>)

@Serializable
data class FieldsParams(val settings: Map<String, String> = emptyMap())

@Serializable
data class FieldsResult(val fields: List<Field>)

// ---- instances ----

@Serializable
data class OpenParams(
    val instance: String,
    val settings: Map<String, String> = emptyMap(),
    val services: Services? = null,
)

/** Services are what Lorek's own settings offer to every source. */
@Serializable
data class Services(val flaresolverr: String? = null)

@Serializable
data class InstanceParams(val instance: String)

// ---- source methods ----

@Serializable
data class Catalog(
    val id: String,
    val name: String,
    val lang: String,
    val nsfw: Boolean,
    val latest: Boolean,
)

@Serializable
data class Category(val id: String, val name: String)

@Serializable
data class CatalogsResult(val catalogs: List<Catalog>, val categories: List<Category>)

@Serializable
enum class BrowseMode {
    @SerialName("library") LIBRARY,
    @SerialName("popular") POPULAR,
    @SerialName("latest") LATEST,
    @SerialName("search") SEARCH,
}

@Serializable
data class BrowseParams(
    val instance: String,
    val mode: BrowseMode,
    val catalog: String = "",
    val category: String = "",
    val query: String = "",
    val page: Int = 1,
)

@Serializable
enum class Kind {
    @SerialName("comic") COMIC,
    @SerialName("novel") NOVEL,
}

@Serializable
enum class Status {
    @SerialName("ongoing") ONGOING,
    @SerialName("completed") COMPLETED,
}

@Serializable
data class Item(
    val id: String,
    val type: Kind,
    val name: String,
    val authors: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val status: Status = Status.ONGOING,
    val inLibrary: Boolean = false,
    val categories: List<String> = emptyList(),
)

@Serializable
data class BrowseResult(val items: List<Item>, val hasMore: Boolean)

@Serializable
data class SeriesParams(val instance: String, val series: String)

@Serializable
data class SeriesDetail(
    val id: String,
    val type: Kind,
    val name: String,
    val authors: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val status: Status = Status.ONGOING,
    val summary: String = "",
    val url: String? = null,
    val books: List<Book>,
)

/** Book is a book of a series; a series of one book has the book "-". */
@Serializable
data class Book(val id: String, val title: String, val units: List<Chapter>)

/** Chapter is a unit of a book: a chapter. uploaded is RFC 3339. */
@Serializable
data class Chapter(
    val id: String,
    val title: String,
    val number: Double? = null,
    val group: String? = null,
    val uploaded: String? = null,
)

@Serializable
data class UnitParams(val instance: String, val series: String, val book: String, val unit: String)

@Serializable
data class ArticleResult(val markdown: String)

@Serializable
data class Page(val name: String, val w: Int = 0, val h: Int = 0)

@Serializable
data class PagesResult(val pages: List<Page>)

/** PageParams asks for a page of a unit; index counts from 0. */
@Serializable
data class PageParams(
    val instance: String,
    val series: String,
    val book: String,
    val unit: String,
    val index: Int,
)

@Serializable
data class AssetParams(
    val instance: String,
    val series: String,
    val book: String,
    val unit: String,
    val path: String,
)

/**
 * Blob is an image: an address Lorek downloads with the headers, or the bytes
 * themselves, in base64.
 */
@Serializable
data class Blob(
    val url: String? = null,
    val headers: Map<String, String>? = null,
    val data: String? = null,
    val type: String? = null,
)

@Serializable
data class CancelParams(val id: JsonElement)
