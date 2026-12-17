package dev.quickupi

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal fun obj(vararg values: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in values) put(key, value)
}
internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal fun rich(value: String) = JSONArray().put(obj("text" to obj("content" to value)))
private fun titleOf(a: JSONArray?) = a?.objects()?.joinToString("") { it.optString("plain_text") }.orEmpty()

data class Destination(val id: String, val name: String, val database: String = "")

internal val coreTypes = linkedMapOf("Used for.." to "title", "Amount" to "number", "Date" to "date", "Category" to "select")
internal val editableTypes = setOf("rich_text","number","date","select","multi_select","checkbox","url","email","phone_number")
internal fun JSONObject.fields() = keys().asSequence().map { getJSONObject(it) }.toList()
internal fun JSONObject.options(): List<String> =
    optJSONObject(optString("type"))?.optJSONArray("options")?.objects()?.map { it.getString("name") }.orEmpty()
internal fun JSONObject.extraFields() = fields().filter { it.getString("name") !in coreTypes }
internal fun JSONObject.isSpecial(schema: JSONObject) = schema.has("Comment") && schema.has("Day") &&
    schema.has("Statement order") && optString("name") in setOf("Comment","Day","Statement order")

internal class ApiFailure(val code: Int, message: String) : Exception(message)

internal class MissingExpenseFieldException(val fieldName: String) :
    IllegalStateException("$fieldName is not filled.")

internal open class NotionSync(context: Context) {
    private val historyCache = NotionHistoryCache(context)
    private val prefs = context.applicationContext.getSharedPreferences("notion", Context.MODE_PRIVATE)
    private val tokenStore = NotionTokenStore(context)
    private val starterCategories = context.resources.getStringArray(R.array.starter_categories)
    private val token get() = tokenStore.read()
    val source get() = prefs.getString("source", "").orEmpty()
    val connected get() = token.isNotBlank() && source.isNotEmpty() && prefs.getBoolean("ready",false)
    /** A key is saved, but the connection may still have no page or table. */
    val hasKey get() = token.isNotBlank()

    /** The last check failed, so the pill must not show Connected. */
    fun markUnready() {
        prefs.edit().putBoolean("ready",false).apply()
    }
    val key get() = token
    /** Name of the connected Notion page or table. */
    val name get() = prefs.getString("name", "").orEmpty()
    /** The page that holds the table. Empty for an older connection. */
    private val page get() = prefs.getString("page", "").orEmpty()
    val schema get() = JSONObject(prefs.getString("schema","{}")!!)
    private fun matches(properties: JSONObject) = coreTypes.all { (name,type) -> properties.optJSONObject(name)?.optString("type") == type }

    internal open fun call(method: String, path: String, key: String = token, payload: JSONObject? = null): JSONObject {
        require(key.isNotBlank()) { "Connect Notion first." }
        for (attempt in 0..2) {
            val c = URL("https://api.notion.com/v1/$path").openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.requestMethod = method
                c.connectTimeout = 10000
                c.readTimeout = 15000
                c.setRequestProperty("Authorization","Bearer $key")
                c.setRequestProperty("Notion-Version","2026-03-11")
                if (payload != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type","application/json")
                    val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                    c.setFixedLengthStreamingMode(bytes.size)
                    c.outputStream.use { it.write(bytes) }
                }
                val code = c.responseCode
                if (code in 200..299) return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val wait = c.getHeaderField("Retry-After")?.toLongOrNull() ?: 2
                if (code == 429 && attempt < 2 && wait <= 20) {
                    Thread.sleep(wait.coerceAtLeast(1) * 1000)
                    continue
                }
                if (key == token && (code == 401 || (method == "GET" && path == "data_sources/$source" && code in setOf(403,404)))) {
                    prefs.edit().putBoolean("ready",false).commit()
                }
                // Status code only: the request carries the key, so never log the reply body.
                android.util.Log.w("PayNote", "$method -> $code")
                throw ApiFailure(code, when(code) {
                    400 -> "Notion rejected these fields. Refresh your table and check the values."
                    401 -> "This key is invalid or expired."
                    403 -> "Allow Read, Insert and Update content for this connection in Notion."
                    404 -> "Notion cannot find this table. Check that the page is shared with this connection."
                    429 -> "Notion is busy. Retry after $wait seconds."
                    else -> "Notion could not finish the request ($code). Try again later."
                })
            } catch (e: java.net.UnknownHostException) {
                throw ApiFailure(0,"Could not reach Notion. Retry when online.")
            } catch (e: java.net.ConnectException) {
                throw ApiFailure(0,"Could not connect to Notion. Retry when online.")
            } finally { c.disconnect() }
        }
        error("Try again later.")
    }

    private fun list(path: String, key: String, post: JSONObject? = null): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        var cursor = ""
        do {
            val target = if (cursor.isEmpty() || post != null) path else path +
                (if ('?' in path) "&" else "?") + "start_cursor=" + Uri.encode(cursor)
            if (post != null && cursor.isNotEmpty()) post.put("start_cursor",cursor)
            val response = call(if (post == null) "GET" else "POST",target,key,post)
            result += response.getJSONArray("results").objects()
            cursor = if (response.optBoolean("has_more")) response.getString("next_cursor") else ""
        } while (cursor.isNotEmpty())
        return result
    }

    fun discover(key: String): List<Destination> {
        call("GET","users/me",key)
        if (key == token && source.isNotEmpty()) {
            val s = call("GET","data_sources/$source",key)
            return listOf(Destination(source,titleOf(s.optJSONArray("title")),s.getJSONObject("parent").getString("database_id")))
        }
        val results = list("search",key,JSONObject())
        val tables = results.filter { it.optString("object") == "data_source" && matches(it.optJSONObject("properties") ?: JSONObject()) }
            .map { Destination(it.getString("id"),titleOf(it.optJSONArray("title")),it.getJSONObject("parent").getString("database_id")) }
        val pages = results.filter { it.optString("object") == "page" &&
            it.optJSONObject("parent")?.optString("type") !in setOf("database_id","data_source_id") }
            .map { Destination(it.getString("id"),titleOf(it.optJSONObject("properties")?.optJSONObject("title")?.optJSONArray("title"))) }
        return tables + pages.filter { p -> results.none { it.optString("id") in tables.map { t -> t.id } &&
            it.optJSONObject("database_parent")?.optString("page_id") == p.id } }
    }

    fun pageFromLink(link: String): Destination {
        val path = Uri.parse(link.trim()).path.orEmpty()
        val raw = Regex("(?i)([0-9a-f]{32}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$").find(path.trimEnd('/'))?.value
            ?: error("Paste a Notion page link.")
        val hex = raw.replace("-","")
        return Destination(UUID.fromString("${hex.take(8)}-${hex.substring(8,12)}-${hex.substring(12,16)}-${hex.substring(16,20)}-${hex.substring(20)}").toString(),"Shared page")
    }

    fun children(key: String, page: Destination): List<Destination> {
        val children = list("blocks/${page.id}/children",key)
        return children.filter { it.optString("type") == "child_database" }.flatMap { block ->
            val database = block.getString("id")
            call("GET","databases/$database",key).getJSONArray("data_sources").objects().mapNotNull { ref ->
                val s = call("GET","data_sources/${ref.getString("id")}",key)
                if (matches(s.getJSONObject("properties"))) Destination(s.getString("id"),ref.optString("name"),database) else null
            }
        }
    }

    fun connect(key: String, choice: Destination) {
        val pageId = if (choice.database.isEmpty()) choice.id else runCatching {
            call("GET","databases/${choice.database}",key).getJSONObject("parent")
                .takeIf { it.optString("type") == "page_id" }?.optString("page_id").orEmpty()
        }.getOrDefault("")
        val target = if (choice.database.isNotEmpty()) choice else {
            val known = children(key,choice)
            require(known.size <= 1) { "Several expense tables were found. Refresh and select one." }
            known.singleOrNull() ?: createDatabase(key,choice.id)
        }
        val fallbackName = if (choice.database.isEmpty() && choice.name != "Shared page") choice.name else ""
        store(key,target,pageId,fallbackName)
    }

    /** Save a working table and the page that holds it. */
    private fun store(key: String, target: Destination, pageId: String, fallbackName: String = "") {
        val sourceObj = call("GET","data_sources/${target.id}",key)
        val properties = sourceObj.getJSONObject("properties")
        require(matches(properties)) { "The expense table needs Used for.., Amount, Date and Category." }
        if (prefs.getBoolean("views.${target.database}", false)) {
            // A new table may need a moment before Notion answers for its views.
            runCatching { configureViews(key,target,properties) }
            check(prefs.edit().remove("views.${target.database}").commit())
        }
        // The dialog shows the name of the page, not the name of the table.
        val pageName = pageTitle(pageId,key)
            .ifBlank { nameOf(target.database,key) }
            .ifBlank { titleOf(sourceObj.optJSONArray("title")) }
            .ifBlank { target.name }
            .ifBlank { fallbackName }
        tokenStore.write(key)
        check(prefs.edit().putString("database",target.database).putString("source",target.id)
            .putString("page",pageId).putString("name",pageName)
            .putString("schema",inViewOrder(key,target.database,target.id,properties).toString())
            .putBoolean("ready",true).commit())
    }

    /** The page this key can write to. Only one page is safe to choose by itself. */
    private fun findPage(): String {
        val pages = list("search", token, JSONObject()).filter { it.optString("object") == "page" &&
            it.optJSONObject("parent")?.optString("type") !in setOf("database_id","data_source_id") }
        return pages.singleOrNull()?.getString("id").orEmpty()
    }

    /** The table is gone from the page: add an untitled one again, so syncing can go on. */
    private fun repair(): Boolean {
        // One new table is enough. Do not build another while Notion wakes it up.
        if (System.currentTimeMillis() - prefs.getLong("created",0) < 60_000) return false
        val holder = page.ifBlank { runCatching { findPage() }.getOrDefault("") }
        val done = holder.isNotBlank() && runCatching {
            store(token,createDatabase(token,holder),holder)
            check(prefs.edit().putLong("created",System.currentTimeMillis()).commit())
        }.isSuccess
        if (!done) check(prefs.edit().putBoolean("ready",false).commit())
        return done
    }

    /** Forget the key and the page. Payments in the app are kept. */
    fun disconnect() {
        historyCache.clear()
        tokenStore.clear()
        check(prefs.edit().remove("database").remove("source").remove("name").remove("page")
            .remove("schema").remove("created").putBoolean("ready",false).commit())
    }

    private fun createDatabase(key: String, parent: String): Destination {
        val guard = "creating.$parent"
        check(!prefs.getBoolean(guard,false)) { "A table creation is awaiting confirmation. Refresh the shared page." }
        val options = JSONArray()
        starterCategories.toList()
            .zip(listOf("green","red","orange","blue","yellow","purple","pink","gray")).forEach { (name,color) ->
                options.put(obj("name" to name,"color" to color))
            }
        val properties = obj("Used for.." to obj("title" to obj()),"Amount" to obj("number" to obj("format" to "rupee")),
            "Date" to obj("date" to obj()),"Category" to obj("select" to obj("options" to options)))
        check(prefs.edit().putBoolean(guard,true).commit())
        val created = try {
            // No name: the table stays untitled and the page keeps its own name.
            call("POST","databases",key,obj("parent" to obj("type" to "page_id","page_id" to parent),
                "is_inline" to true, "show_data_source_title" to false,
                "initial_data_source" to obj("properties" to properties)))
        } catch (e: ApiFailure) {
            if (e.code == 0 || e.code in 400..499) prefs.edit().remove(guard).commit()
            throw e
        }
        val id = created.getJSONArray("data_sources").getJSONObject(0).getString("id")
        val database = created.getString("id")
        check(prefs.edit().putBoolean("views.$database", true).remove(guard).commit())
        return Destination(id,"",database)
    }

    private fun configureViews(key: String, t: Destination, props: JSONObject) {
        val views = list("views?database_id=${t.database}",key).map { call("GET","views/${it.getString("id")}",key) }
        val names = listOf("Grouped by month","All expenses","Grouped by category")
        val date = props.getJSONObject("Date").getString("id")
        for ((index,name) in names.withIndex()) {
            val found = views.firstOrNull { it.optString("name") == name && it.optString("data_source_id",t.id) == t.id }
            val columns = JSONArray()
            for (column in coreTypes.keys) {
                val display = obj("property_id" to props.getJSONObject(column).getString("id"), "visible" to true)
                if (column == "Date") display.put("date_format","day_month_year")
                columns.put(display)
            }
            val config = obj("type" to "table","properties" to columns)
            if (index != 1) {
                val byDate = index == 0
                val group = obj("property_id" to if (byDate) date else props.getJSONObject("Category").getString("id"),
                    "type" to if (byDate) "date" else "select","sort" to obj("type" to if (byDate) "descending" else "ascending"))
                if (byDate) group.put("group_by","month")
                config.put("group_by",group)
            }
            val body = obj("name" to name,"sorts" to JSONArray().put(obj("property" to date,"direction" to "descending")),
                "configuration" to config)
            val initial = if (index == 0 && views.size == 1 && views[0].optString("type") == "table" &&
                views[0].optString("name") !in names) views[0] else null
            val existing = found ?: initial
            if (existing != null) call("PATCH","views/${existing.getString("id")}",key,body)
            else call("POST","views",key,body.put("database_id",t.database).put("data_source_id",t.id).put("type","table"))
        }
    }

    private fun inViewOrder(key: String, database: String, sourceId: String, properties: JSONObject): JSONObject {
        // Only the display order depends on the view, so a failure keeps the schema order.
        return try { viewOrder(key,database,sourceId,properties) } catch (e: Exception) {
            android.util.Log.w("PayNote", "Could not resolve Notion view order.")
            properties
        }
    }

    private fun viewOrder(key: String, database: String, sourceId: String, properties: JSONObject): JSONObject {
        // The schema lists fields; the table view controls their display order.
        val refs = list("views?database_id=$database",key)
        val view = refs.asSequence().map { call("GET","views/${it.getString("id")}",key) }
            .firstOrNull { it.optString("type") == "table" && it.optString("data_source_id",sourceId) == sourceId }
        val columns = view?.optJSONObject("configuration")?.optJSONArray("properties") ?: return properties
        val byId = properties.fields().associateBy { it.getString("id") }
        val sorted = JSONObject()
        for (column in columns.objects()) {
            byId[column.optString("property_id")]?.let { sorted.put(it.getString("name"),it) }
        }
        for (field in properties.fields()) if (!sorted.has(field.getString("name"))) sorted.put(field.getString("name"),field)
        return sorted
    }

    private fun pageTitle(pageId: String, key: String = token): String {
        if (pageId.isBlank()) return ""
        return try {
            call("GET","pages/$pageId",key).getJSONObject("properties").fields()
                .firstOrNull { it.optString("type") == "title" }
                ?.let { titleOf(it.optJSONArray("title")) }.orEmpty()
        } catch (e: Exception) {
            android.util.Log.w("PayNote", "Could not resolve the Notion page name.")
            ""
        }
    }

    /** Name of the page that holds the connected table. Empty when Notion gives no name. */
    private fun nameOf(database: String, key: String = token): String {
        if (database.isBlank()) return ""
        val db = try {
            call("GET","databases/$database",key)
        } catch (e: Exception) {
            android.util.Log.w("PayNote", "Could not resolve the Notion table name.")
            return ""
        }
        val holder = db.optJSONObject("parent")
            ?.takeIf { it.optString("type") == "page_id" }?.optString("page_id").orEmpty()
        return pageTitle(holder,key).ifBlank { titleOf(db.optJSONArray("title")) }
    }

    /** Read the table. If Notion says it is gone, add a fresh one and read that. */
    private fun readSource(): JSONObject = try {
        call("GET","data_sources/$source")
    } catch (e: Exception) {
        if (e !is ApiFailure || e.code != 404 || !repair()) throw e
        call("GET","data_sources/$source")
    }

    /** Read the connected table and say which local payments are already there. */
    fun verify(db: Payments, suppliedRows: List<JSONObject>? = null): Int {
        val rows = try {
            suppliedRows ?: list("data_sources/$source/query", token, JSONObject())
        } catch (e: Exception) {
            if (e !is ApiFailure || e.code != 404 || !repair()) throw e
            // The new table is empty, so no payment is on Notion yet.
            for (p in db.all()) db.setLinked(p.id, null, "")
            return 0
        }
        val activeIds = HashSet<String>(rows.size)
        val found = HashMap<String, MutableList<String>>()
        for (row in rows) {
            if (row.optBoolean("in_trash")) continue
            val rowId = row.getString("id")
            activeIds.add(rowId)
            val props = row.optJSONObject("properties") ?: continue
            val title = titleOf(props.optJSONObject("Used for..")?.optJSONArray("title"))
            val date = props.optJSONObject("Date")?.optJSONObject("date")?.optString("start").orEmpty()
            val amount = props.optJSONObject("Amount")
            if (date.isBlank() || amount == null || !amount.has("number") || amount.isNull("number")) continue
            val paise = Math.round(amount.optDouble("number") * 100.0)
            found.getOrPut("$title|$date|$paise") { mutableListOf() }.add(rowId)
        }
        val all = db.all()
        val ownedIds = HashSet<String>()
        for (p in all) {
            if (p.source == source && !p.notionPageId.isNullOrBlank() && p.notionPageId in activeIds) {
                ownedIds.add(p.notionPageId)
            }
        }
        var linked = 0
        for (p in all) {
            if (!p.notionPageId.isNullOrBlank() && p.source == source) {
                if (p.notionPageId in activeIds) {
                    val keepWaiting = p.waitingSync || !p.notionSynced
                    db.setLinked(p.id, p.notionPageId, source, keepWaiting = keepWaiting)
                    if (!keepWaiting) linked++
                } else {
                    // Row was deleted in Notion by hand: mark Not on Notion without recreating it.
                    db.markRemovedFromNotion(p.id, byUser = true)
                }
            } else if (!p.notionRemoved && p.canSync && !p.isManualEntry) {
                val match = found["${p.note}|${p.localDate}|${p.amount}"]
                    ?.firstOrNull { it !in ownedIds }
                if (match != null) {
                    ownedIds.add(match)
                    db.setLinked(p.id, match, source)
                    linked++
                } else {
                    db.setLinked(p.id, null, "")
                }
            } else if (!p.notionPageId.isNullOrBlank() && p.source != source) {
                db.setLinked(p.id, null, "")
            }
        }
        return linked
    }

    fun refresh(background: Boolean = false): JSONObject {
        val view = readSource()
        val data = view.getJSONObject("properties")
        require(matches(data)) { "Check the four expense columns in Notion." }
        val ordered = if (background && schema.length() > 0) JSONObject().apply {
            for (key in schema.keys()) if (data.has(key)) put(key, data.get(key))
            for (key in data.keys()) if (!has(key)) put(key, data.get(key))
        } else inViewOrder(token,prefs.getString("database","")!!,source,data)
        // Keep the page name on the phone, so the connected dialog can show it offline.
        // An inline table has its own name, so use the page that holds it.
        val resolved = if (background && name.isNotBlank()) name else nameOf(prefs.getString("database", "").orEmpty())
        val title = resolved.ifBlank { titleOf(view.optJSONArray("title")).ifBlank { name } }
        prefs.edit().putString("schema",ordered.toString()).putString("name",title).putBoolean("ready", true).apply()
        return ordered
    }

    fun cachedTransactions(): List<Payment> {
        if (!hasKey) return emptyList()
        return runCatching {
            historyCache.read(source)?.getJSONArray("rows")?.objects()?.let(::parseTransactions).orEmpty()
        }.getOrDefault(emptyList())
    }

    fun cachedHistoryTime(): Long = if (hasKey) historyCache.read(source)?.optLong("savedAt") ?: 0 else 0

    /** Fetch once for history and local-link verification, then replace the display snapshot. */
    fun transactions(db: Payments? = null): List<Payment> {
        val requestedSource = source
        val rows = list("data_sources/$requestedSource/query", token, JSONObject())
        check(source == requestedSource) { "The Notion table changed. Refresh its history." }
        if (db != null) verify(db, rows)
        val result = parseTransactions(rows)
        // Cache failure must not turn a successful network refresh into a payment/sync failure.
        runCatching { historyCache.write(source, rows) }
        return result
    }

    private fun parseTransactions(rows: List<JSONObject>): List<Payment> {
        val currentSchema = schema
        val ordered = rows.filterNot { it.optBoolean("in_trash") }
        return ordered.mapIndexedNotNull { index, row ->
            val properties = row.optJSONObject("properties") ?: return@mapIndexedNotNull null
            fun property(name: String): JSONObject? {
                val field = currentSchema.optJSONObject(name)
                return properties.optJSONObject(name)
                    ?: field?.optString("id")?.takeIf(String::isNotBlank)?.let(properties::optJSONObject)
            }
            fun richValue(name: String): String {
                val field = currentSchema.optJSONObject(name) ?: return ""
                val values = property(name)?.optJSONArray(field.optString("type")) ?: return ""
                return (0 until values.length()).mapNotNull { i ->
                    values.optJSONObject(i)?.optString("plain_text")
                        ?.ifBlank { values.optJSONObject(i)?.optJSONObject("text")?.optString("content").orEmpty() }
                }.joinToString("")
            }

            val rawDate = property("Date")?.optJSONObject("date")?.optString("start").orEmpty()
            val localDate = rawDate.take(10).takeIf {
                runCatching { java.time.LocalDate.parse(it) }.isSuccess
            }.orEmpty()
            val dateTime = if (rawDate.contains('T')) runCatching {
                java.time.Instant.parse(rawDate).toEpochMilli()
            }.getOrNull() else null
            val timestamp = dateTime ?: localDate.takeIf(String::isNotBlank)?.let {
                java.time.LocalDate.parse(it).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            } ?: runCatching { java.time.Instant.parse(row.optString("created_time")).toEpochMilli() }
                .getOrDefault(0L)

            val amountProperty = property("Amount")
            val paise = if (amountProperty == null || amountProperty.isNull("number")) 0L
                else Math.round(amountProperty.optDouble("number") * 100.0)
            val category = property("Category")?.optJSONObject("select")?.optString("name").orEmpty()
            val extra = JSONObject()
            for (field in currentSchema.extraFields()) {
                val id = field.optString("id")
                val name = field.optString("name")
                val type = field.optString("type")
                val sourceProperty = property(name) ?: continue
                val value: Any? = when (type) {
                    "rich_text" -> sourceProperty.optJSONArray("rich_text")?.let { values ->
                        (0 until values.length()).mapNotNull { values.optJSONObject(it)?.optString("plain_text") }
                            .joinToString("")
                    }
                    "number" -> if (sourceProperty.isNull("number")) null else sourceProperty.optDouble("number").toString()
                    "select" -> sourceProperty.optJSONObject("select")?.optString("name")
                    "multi_select" -> sourceProperty.optJSONArray("multi_select")?.let { values ->
                        JSONArray().apply { for (i in 0 until values.length()) put(values.getJSONObject(i).optString("name")) }.toString()
                    }
                    "checkbox" -> sourceProperty.optBoolean("checkbox")
                    "date" -> sourceProperty.optJSONObject("date")?.optString("start")
                    "url", "email", "phone_number" -> sourceProperty.optString(type)
                    else -> null
                }
                if (value != null) extra.put(id, value)
            }

            var payee = Payee("", "Notion transaction")
            var status = Status.UNKNOWN
            val comment = currentSchema.optJSONObject("Comment")
            if (comment != null && comment.optString("type") == "rich_text") {
                val parts = richValue("Comment").split(" · ")
                if (parts.size >= 2 && parts[0].isNotBlank()) {
                    payee = Payee(parts[1], parts[0].ifBlank { parts[1] })
                    parts.lastOrNull()?.let { runCatching { Status.valueOf(it) }.getOrNull() }?.let { status = it }
                }
            }
            Payment(
                id = -index.toLong() - 1L,
                payee = payee,
                amount = paise,
                note = richValue("Used for.."),
                time = timestamp,
                status = status,
                category = category,
                notionPageId = row.optString("id").takeIf(String::isNotBlank),
                notionSynced = true,
                extra = extra.toString(),
                source = source,
                localDate = localDate,
                notionOnly = true
            )
        }
    }

    /** Update a Notion-owned row in place without creating or changing any local payment. */
    fun updateTransaction(p: Payment, currentSchema: JSONObject = schema) {
        val pageId = requireNotNull(p.notionPageId) { "This Notion transaction has no page ID." }
        fun field(name: String) = currentSchema.getJSONObject(name)
        val properties = JSONObject()
        properties.put(field("Used for..").getString("id"), obj("title" to
            if (p.note.isBlank()) JSONArray() else rich(p.note)))
        properties.put(field("Amount").getString("id"), obj("number" to
            if (p.amount <= 0) JSONObject.NULL else p.amount / 100.0))
        properties.put(field("Date").getString("id"), obj("date" to
            if (p.localDate.isBlank()) JSONObject.NULL else obj("start" to p.localDate)))
        properties.put(field("Category").getString("id"), obj("select" to
            if (p.category.isBlank()) JSONObject.NULL else obj("name" to p.category)))

        val extras = JSONObject(p.extra)
        for (f in currentSchema.extraFields()) {
            val id = f.getString("id")
            val name = f.getString("name")
            val type = f.getString("type")
            if (type !in editableTypes || f.isSpecial(currentSchema)) continue
            val raw = extras.optString(id)
            val value: Any = when (type) {
                "rich_text" -> if (raw.isBlank()) JSONArray() else rich(raw)
                "number" -> if (raw.isBlank()) JSONObject.NULL else
                    raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("$name must be a number.")
                "select" -> if (raw.isBlank()) JSONObject.NULL else {
                    require(raw in f.options()) { "Choose a valid $name." }
                    obj("name" to raw)
                }
                "multi_select" -> JSONArray().apply {
                    val choices = if (raw.isBlank()) JSONArray() else JSONArray(raw)
                    for (i in 0 until choices.length()) {
                        val choice = choices.getString(i)
                        require(choice in f.options()) { "Choose valid $name options." }
                        put(obj("name" to choice))
                    }
                }
                "checkbox" -> extras.optBoolean(id)
                "date" -> if (raw.isBlank()) JSONObject.NULL else {
                    require(runCatching { java.time.LocalDate.parse(raw) }.isSuccess) { "$name must be a date." }
                    obj("start" to raw)
                }
                else -> raw
            }
            properties.put(id, obj(type to value))
        }
        call("PATCH", "pages/$pageId", payload = obj("properties" to properties))
    }

    fun trashTransaction(pageId: String) = trashPage(pageId)

    fun addCategory(name: String) {
        val field = refresh().getJSONObject("Category")
        val existing = field.getJSONObject("select").getJSONArray("options")
        require(name.isNotBlank() && ',' !in name) { "Enter one category name." }
        if (name in field.options()) return
        require(field.options().none { it.equals(name,true) }) { "That category already exists. Choose it from the list." }
        val options = JSONArray()
        existing.objects().forEach { options.put(obj("id" to it.getString("id"),"name" to it.getString("name"),"color" to it.getString("color"))) }
        options.put(obj("name" to name))
        call("PATCH","data_sources/$source",payload=obj("properties" to obj(field.getString("id") to obj("select" to obj("options" to options)))))
        refresh()
    }

    fun trash(db: Payments, id: Long) {
        val p = db.get(id) ?: return
        val page = p.notionPageId
        if (!page.isNullOrBlank() && (p.source.isEmpty() || p.source == source)) {
            trashPage(page)
        }
        db.markRemovedFromNotion(id, byUser = true)
    }

    private fun trashPage(pageId: String) {
        try {
            call("PATCH", "pages/$pageId", payload = obj("in_trash" to true))
        } catch (e: ApiFailure) {
            // Already deleted in Notion by hand -> treat as gone cleanly.
            if (e.code != 404) throw e
        }
        runCatching { historyCache.remove(source, pageId) }
    }

    fun update(db: Payments, id: Long, schema: JSONObject): Boolean {
        val p = db.get(id) ?: return false
        if (!p.canSync) return false
        if (p.notionRemoved || p.notionSynced) return false
        val props = expenseProperties(p, schema)
        // A row that belongs to another table is added again in this one.
        val known = p.source == source
        var page = if (known) p.notionPageId else null
        if (page != null) {
            val existingPage = try {
                call("GET", "pages/$page")
            } catch (e: ApiFailure) {
                if (e.code == 404) {
                    db.markRemovedFromNotion(id, byUser = true)
                    return false
                }
                throw e
            }
            if (existingPage.optBoolean("in_trash")) {
                db.markRemovedFromNotion(id, byUser = true)
                return false
            }
            val parent = existingPage.optJSONObject("parent")
            if (parent?.optString("data_source_id") != source) page = null
        }
        if (page == null) {
            if (known && p.marker.isNotEmpty()) {
                // A previous POST may have committed even if the phone lost its response.
                val filter = obj("property" to "title", "title" to obj("equals" to p.marker))
                page = list("data_sources/$source/query", token, obj("filter" to filter)).singleOrNull()?.getString("id")
                    ?: error("Notion has not confirmed the earlier update. Will retry.")
            } else {
                val owned = db.all().mapNotNull { if (it.id != id && it.source == source) it.notionPageId else null }.toHashSet()
                val same = obj("and" to JSONArray()
                    .put(obj("property" to "title", "title" to obj("equals" to p.note)))
                    .put(obj("property" to "Date", "date" to obj("equals" to p.localDate)))
                    .put(obj("property" to "Amount", "number" to obj("equals" to p.amount / 100.0))))
                val existing = if (p.isManualEntry) null else list("data_sources/$source/query", token, obj("filter" to same))
                    .firstOrNull { !it.optBoolean("in_trash") && it.getString("id") !in owned }
                    ?.getString("id")
                if (existing != null) {
                    page = existing
                } else {
                    val marker = "PayNote " + UUID.randomUUID()
                    db.reserve(p, source, marker)
                    val draft = JSONObject(props.toString()).put("Used for..", obj("title" to rich(marker)))
                    val response = try {
                        call("POST", "pages", payload = obj("parent" to obj("data_source_id" to source), "properties" to draft))
                    } catch (e: ApiFailure) {
                        if (e.code == 0 || e.code in 400..499) db.reserve(p, source, "")
                        throw e
                    }
                    page = response.getString("id")
                }
            }
            db.link(id, requireNotNull(page), source)
        }
        call("PATCH", "pages/$page", payload = obj("properties" to props))
        db.markUpdated(p)
        // Until the next fetch, prefer the fresh local record over an older remote snapshot.
        runCatching { historyCache.remove(source, requireNotNull(page)) }
        return true
    }
}

internal fun missingExpenseField(p: Payment, schema: JSONObject): String? {
    if (p.note.isBlank()) return "Reason"
    if (p.amount <= 0) return "Amount"
    if (p.localDate.isBlank()) return "Date"
    val catObj = schema.optJSONObject("Category")
    if (p.category.isBlank() || (catObj != null && p.category !in catObj.options())) return "Category"
    if (schema.length() == 0) return null
    val extras = runCatching { JSONObject(p.extra) }.getOrDefault(JSONObject())
    for (f in schema.extraFields()) {
        val id = f.getString("id")
        val name = f.getString("name")
        val type = f.getString("type")
        if (type !in editableTypes || f.isSpecial(schema)) continue
        val raw = extras.optString(id)
        if (raw.isBlank()) return name
        when (type) {
            "number" -> if (raw.toDoubleOrNull()?.takeIf { it.isFinite() } == null) return name
            "select" -> if (raw !in f.options()) return name
            "multi_select" -> {
                val options = runCatching { JSONArray(raw) }.getOrNull() ?: return name
                if (options.length() == 0) return name
                for (i in 0 until options.length()) {
                    if (options.getString(i) !in f.options()) return name
                }
            }
            "date" -> if (runCatching { java.time.LocalDate.parse(raw) }.isFailure) return name
        }
    }
    return null
}

internal fun expenseProperties(p: Payment, schema: JSONObject): JSONObject {
    fun missing(name: String): Nothing = throw MissingExpenseFieldException(name)
    if (p.note.isBlank()) missing("Reason")
    if (p.amount <= 0) missing("Amount")
    if (p.localDate.isBlank()) missing("Date")
    if (p.category !in schema.getJSONObject("Category").options()) missing("Category")
    val result = obj("Used for.." to obj("title" to rich(p.note)), "Amount" to obj("number" to p.amount / 100.0),
        "Date" to obj("date" to obj("start" to p.localDate)), "Category" to obj("select" to obj("name" to p.category)))
    val extras = JSONObject(p.extra)
    for (f in schema.extraFields()) {
        val id = f.getString("id")
        val name = f.getString("name")
        val type = f.getString("type")
        if (f.isSpecial(schema) && name == "Comment" && type == "rich_text") {
            val reference = runCatching { JSONObject(p.extra).optString("paynoteReference") }.getOrDefault("")
            val referenceText = if(reference.isBlank()) "" else " · UTR: $reference"
            result.put(id, obj(type to rich("${p.payee.name} · ${p.payee.id} · ${dateTime(p.time)}$referenceText · ${p.status.name}")))
            continue
        }
        if (type !in editableTypes || f.isSpecial(schema)) continue
        val raw = extras.optString(id)
        if (raw.isBlank()) missing(name)
        val v: Any = when (type) {
            "rich_text" -> rich(raw)
            "number" -> raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: missing(name)
            "select" -> if (raw in f.options()) obj("name" to raw) else missing(name)
            "multi_select" -> {
                val options = JSONArray(raw)
                if (options.length() == 0) missing(name)
                JSONArray().apply { for (i in 0 until options.length()) {
                    val value = options.getString(i)
                    if (value !in f.options()) missing(name)
                    put(obj("name" to value))
                } }
            }
            "date" -> obj("start" to java.time.LocalDate.parse(raw).toString())
            "checkbox" -> extras.getBoolean(id)
            else -> raw
        }
        result.put(id, obj(type to v))
    }
    return result
}
