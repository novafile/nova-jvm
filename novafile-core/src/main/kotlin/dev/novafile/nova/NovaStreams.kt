package dev.novafile.nova

/**
 * Binary record streams (proposal 0002 §4.3): frames with META `!header` and `!end` frames around data frames,
 * which hold batches of records. Read in recovering mode, malformed frames are skipped and reported by byte offset.
 */
object NovaStreams {
    /** Records per data frame when writing. */
    const val BATCH = 1024

    /** Whether [bytes] starts with a META frame, i.e. is a record stream rather than a single frame. */
    @JvmStatic
    fun isStream(bytes: ByteArray): Boolean = NovaBinary.readFrames(bytes, recover = false).firstOrNull()?.frame?.meta == true

    /** Write [records] as one batched segment: `!header`, data frames of [BATCH] records, `!end`. */
    @JvmStatic
    @JvmOverloads
    fun write(records: List<Value>, header: StreamHeader = StreamHeader(), positional: PositionalCodec? = null): ByteArray {
        if (header.mode == StreamMode.Positional) NovaLines.checkFingerprint(header.schema, requireNotNull(positional) { "a positional stream needs its schema" })
        val out = java.io.ByteArrayOutputStream()
        out.write(NovaBinary.writeFrame(headerValue(header), meta = true))
        for (batch in records.chunked(BATCH)) {
            val items = if (header.mode == StreamMode.Positional) batch.map { positional!!.encodeItem(it) } else batch
            out.write(NovaBinary.writeFrame(ListValue(items)))
        }
        out.write(NovaBinary.writeFrame(VariantValue("end", RecordValue(mapOf("count" to IntValue(records.size.toLong())))), meta = true))
        return out.toByteArray()
    }

    /** Read a stream in recovering mode. */
    @JvmStatic
    @JvmOverloads
    fun read(bytes: ByteArray, positional: PositionalCodec? = null): StreamRead {
        val records = ArrayList<Value>()
        val skipped = ArrayList<SkippedEntry>()
        val segments = ArrayList<StreamSegment>()
        val cur = Current(positional)
        for (r in NovaBinary.readFrames(bytes, recover = true)) {
            val f = r.frame
            try {
                when {
                    f == null -> throw IllegalArgumentException(r.error!!.reason)
                    f.meta -> cur.meta(f.value, segments)
                    else -> {
                        val (ok, bad) = cur.data(f.value)
                        records.addAll(ok)
                        bad.forEach { skipped.add(SkippedEntry(r.offset, it)) }
                    }
                }
            } catch (e: IllegalArgumentException) {
                skipped.add(SkippedEntry(r.offset, e.message ?: "invalid frame"))
            }
        }
        segments.add(cur.close())
        return StreamRead(records, skipped, segments)
    }

    private fun headerValue(h: StreamHeader): Value {
        val r = LinkedHashMap<String, Value>()
        r["nova"] = StringValue(h.nova ?: "0.2")
        h.schema?.let { r["schema"] = StringValue(it) }
        h.key?.let { r["key"] = StringValue(it) }
        when (val m = h.mode) {
            StreamMode.Values -> {}
            is StreamMode.Table -> r["columns"] = columnsValue(m.columns)
            StreamMode.Positional -> r["mode"] = StringValue("positional")
        }
        r["batched"] = BoolValue.TRUE
        for ((n, a) in h.extensions) r[n] = StringValue(a)
        return VariantValue("header", RecordValue(r))
    }

    private fun columnsValue(cols: List<Column>): Value = ListValue(
        cols.map {
            when (it) {
                is Column.Field -> StringValue(it.name)
                is Column.Nested -> RecordValue(mapOf(it.name to columnsValue(it.columns)))
                Column.Rest -> VariantValue("rest")
            }
        },
    )

    private fun columnsOf(v: Value): List<Column> {
        require(v is ListValue) { "!header columns must be a list, found ${NovaPath.kindName(v)}" }
        val cols = v.items.map { c ->
            when {
                c is StringValue -> Column.Field(c.value)
                c is RecordValue && c.fields.size == 1 -> c.fields.entries.first().let { (n, subs) -> Column.Nested(n, columnsOf(subs)) }
                c is VariantValue && c.tag == "rest" && c.payload == null -> Column.Rest
                else -> throw IllegalArgumentException("!header column must be a string, a one-field record or !rest, found ${NovaPath.kindName(c)}")
            }
        }
        Column.validate(cols)
        return cols
    }

    private class Current(private val positional: PositionalCodec?) {
        var header = StreamHeader()
        var batched = false
        var count = 0
        var ended: Triple<StreamStatus, String?, String?>? = null
        val keys = HashSet<Key>()
        var started = false
        var rejected = false

        fun close(): StreamSegment {
            val (status, message, root) = ended ?: Triple(StreamStatus.OPEN, null, null)
            return StreamSegment(header, count, status, message, root)
        }

        private fun reset(h: StreamHeader, b: Boolean, rej: Boolean) {
            header = h
            batched = b
            count = 0
            ended = null
            keys.clear()
            started = true
            rejected = rej
        }

        fun meta(v: Value, done: MutableList<StreamSegment>) {
            require(v is VariantValue) { "a META frame holds a variant, found ${NovaPath.kindName(v)}" }
            when (v.tag) {
                "header" -> {
                    val parsed = runCatching { headerOf(v.payload) }
                    if (started) done.add(close())
                    val (h, b) = parsed.getOrNull() ?: (StreamHeader() to false)
                    reset(h, b, parsed.isFailure)
                    parsed.getOrThrow()
                }
                "end" -> {
                    val r = v.payload as? RecordValue ?: throw IllegalArgumentException("!end needs a record payload")
                    val n = (r["count"] as? IntValue)?.value ?: throw IllegalArgumentException("!end needs an integer count")
                    val root = when (val x = r["root"]) {
                        null -> null
                        is StringValue -> x.value
                        else -> throw IllegalArgumentException("!end root must be a string, found ${NovaPath.kindName(x)}")
                    }
                    ended = if (n == java.math.BigInteger.valueOf(count.toLong())) {
                        Triple(StreamStatus.COMPLETE, null, root)
                    } else {
                        Triple(StreamStatus.CORRUPT, "!end declares $n records, but $count were read", root)
                    }
                }
                else -> {} // Unknown META frames are skipped.
            }
        }

        private fun headerOf(p: Value?): Pair<StreamHeader, Boolean> {
            require(p is RecordValue) { "!header needs a record payload" }
            fun text(k: String): String? = when (val x = p[k]) {
                null -> null
                is StringValue -> x.value
                else -> throw IllegalArgumentException("!header $k must be a string, found ${NovaPath.kindName(x)}")
            }
            val nova = text("nova") ?: throw IllegalArgumentException("!header needs nova")
            NovaLines.checkVersion(nova)
            val mode = when {
                p["columns"] != null && text("mode") != null -> throw IllegalArgumentException("!header cannot have both columns and mode")
                p["columns"] != null -> StreamMode.Table(columnsOf(p["columns"]!!))
                text("mode") == "positional" -> StreamMode.Positional
                text("mode") != null -> throw IllegalArgumentException("unknown !header mode ${Scalars.quote(text("mode")!!)}; streams know `positional`")
                else -> StreamMode.Values
            }
            val batched = when (val b = p["batched"]) {
                null -> false
                is BoolValue -> b.value
                else -> throw IllegalArgumentException("!header batched must be a bool, found ${NovaPath.kindName(b)}")
            }
            val ext = p.fields.filterKeys { it.startsWith("x-") }.map { (k, x) -> k to ((x as? StringValue)?.value ?: NovaText.flow(x)) }
            return StreamHeader(nova, text("schema"), text("key"), mode, ext) to batched
        }

        fun data(v: Value): Pair<List<Value>, List<String>> {
            require(ended == null) { "data frame after !end; start a new segment with !header" }
            require(!rejected) { "data frame under an invalid !header" }
            if (header.mode == StreamMode.Positional) {
                NovaLines.checkFingerprint(header.schema, positional ?: throw IllegalArgumentException("this stream is positional; its schema is needed"))
            }
            started = true
            val items = when {
                batched && v is ListValue -> v.items
                batched -> throw IllegalArgumentException("a batched stream's data frames hold lists")
                else -> listOf(v)
            }
            val ok = ArrayList<Value>()
            val bad = ArrayList<String>()
            items.forEachIndexed { i, x ->
                try {
                    ok.add(record(x))
                } catch (e: IllegalArgumentException) {
                    bad.add("record $i: ${e.message}")
                }
            }
            count += ok.size
            return ok to bad
        }

        private fun record(x: Value): Value {
            val v = if (header.mode == StreamMode.Positional) positional!!.decodeItem(x) else x
            header.key?.let { key ->
                val k = (v as? RecordValue)?.get(key) ?: throw IllegalArgumentException("record has no key field ${Scalars.quote(key)}")
                require(keys.add(Key(k))) { "duplicate key $key value ${NovaText.flow(k)}" }
            }
            return v
        }
    }
}
