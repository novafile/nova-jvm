package dev.novafile.nova

/** A query response (§7.3): the selected value with the revision of the whole document and, for a singular path, its scope. */
data class QueryResponse(val revision: String, val scope: NovaPath?, val value: Value) {
    /** The response as a text document: `@revision`, `@scope` if singular, then the value; compact by default, so projected lists become tables. */
    @JvmOverloads
    fun toText(profile: Profile = Profile.COMPACT): String {
        val directives = arrayListOf(Directive("revision", revision))
        scope?.takeIf { !it.isRoot }?.let { directives.add(Directive("scope", it.toString())) }
        return NovaText.writeDocument(NovaDocument(directives, value), profile)
    }
}

/** Queries (§7.3): select parts of a document by path, with `[*]`, filters and projections. */
object NovaQuery {
    /**
     * Select [path] in [root]. `[*]` and filters produce a list of the results; a final projection keeps only the
     * named fields. Throws [PathException].
     */
    @JvmStatic
    fun select(root: Value, path: NovaPath): Value = sel(root, path.segments, 0, path)

    /** Answer a query: `@get <path>`, `@select <path>`, or just the path. Throws [PathException] or [IllegalArgumentException] for an invalid path. */
    @JvmStatic
    fun get(root: Value, request: String): QueryResponse {
        val req = request.trim()
        val text = req.removePrefix("@get").takeIf { it != req } ?: req.removePrefix("@select")
        val path = try {
            NovaPath.parse(text)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("invalid path: ${e.message}", e)
        }
        val value = select(root, path)
        val base = if (path.segments.lastOrNull() is Segment.Project) NovaPath(path.segments.dropLast(1)) else path
        return QueryResponse(root.revision(), base.takeIf { it.isSingular }, value)
    }

    private fun sel(cur: Value, segs: List<Segment>, depth: Int, full: NovaPath): Value {
        val seg = segs.firstOrNull() ?: return cur
        val here = NovaPath(full.segments.subList(0, depth))
        return when (seg) {
            is Segment.Filter -> {
                val n = segs.takeWhile { it is Segment.Filter }.size
                val filters = segs.subList(0, n).map { it as Segment.Filter }
                val rest = segs.subList(n, segs.size)
                val elems = when (cur) {
                    is ListValue -> cur.items
                    is TupleValue -> cur.items
                    is SetValue -> cur.items
                    is MapValue -> cur.entries.map { it.second }
                    else -> throw PathException(PathException.Kind.TYPE, here, "at $here: expected list, found ${NovaPath.kindName(cur)}")
                }
                ListValue(
                    elems.filter { e ->
                        filters.all { f ->
                            val got = f.path.find(e)
                            if (f.op == CmpOp.ABSENT) got == null else got != null && f.op.holds(got, f.value)
                        }
                    }.map { sel(it, rest, depth + n, full) },
                )
            }
            Segment.All -> {
                val elems = when (cur) {
                    is ListValue -> cur.items
                    is TupleValue -> cur.items
                    is SetValue -> cur.items
                    is RecordValue -> cur.fields.values.toList()
                    is MapValue -> cur.entries.map { it.second }
                    else -> throw PathException(PathException.Kind.TYPE, here, "at $here: expected container, found ${NovaPath.kindName(cur)}")
                }
                ListValue(elems.map { sel(it, segs.drop(1), depth + 1, full) })
            }
            is Segment.Project -> project(cur, seg.fields, here)
            else -> sel(NovaPath.step(cur, seg, here, NovaPath(full.segments.subList(0, depth + 1))), segs.drop(1), depth + 1, full)
        }
    }

    private fun project(v: Value, fields: List<String>, at: NovaPath): Value = when (v) {
        is RecordValue -> RecordValue(fields.mapNotNull { f -> v[f]?.let { f to it } }.toMap(LinkedHashMap()))
        is ListValue -> ListValue(v.items.map { project(it, fields, at) })
        else -> throw PathException(PathException.Kind.TYPE, at, "at $at: expected record, found ${NovaPath.kindName(v)}")
    }
}
