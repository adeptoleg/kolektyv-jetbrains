package dev.kolektyv.phpstorm

/** A project file path found in text. [start]..[end] is the span of the whole mention in the text. */
data class PathRef(val path: String, val line: Int?, val start: Int, val end: Int)

/**
 * Finds project file paths in event summaries and question texts.
 *
 * Recognised: `app/Services/Foo.php`, `app/Services/Foo.php:42`, and an absolute path under a Collective
 * worktree `.../worktrees/<task>/<node or _task>/<relative path>` (the relative part is used).
 * A root-level file (`README.md:42`) is recognised only when the `exists` check of [find] says it is a project file.
 * Not recognised: URLs, plain words, paths without a file extension.
 */
object PathLinks {
    const val HREF_PREFIX = "kolektyv-open:"

    private const val SEG = """[\w\-][\w.\-]*"""
    private const val FILE = """[\w.\-]*\w\.[A-Za-z][A-Za-z0-9]{0,7}"""
    // Bounded depth: an unbounded group repeat backtracks over the whole token and recurses once per segment.
    private const val REL = """(?:$SEG/){0,32}$FILE"""

    // The lookbehind lets a scheme start only at the start of a scheme-character run: no rescan per character.
    private val URL = Regex("""(?i)(?<![\w+.\-])[a-z][a-z0-9+.\-]*://\S+|\bwww\.\S+""")

    /** A run of characters that can hold an absolute path. Found once, left to right, without backtracking. */
    private val TOKEN = Regex("""[^\s"'`()<>\[\]{}]+""")

    private const val WORKTREES = "/worktrees/"

    /** Applied with [Regex.matchAt] at an occurrence of [WORKTREES] only. */
    private val WORKTREE_TAIL = Regex("""/worktrees/[\w.\-]+/[\w.\-]+/($REL)(?::(\d+))?(?![\w/])""")

    private val RELATIVE = Regex("""(?<![\w.\-/:~])(?:\./)?(\.?$SEG/$REL)(?::(\d+))?(?![\w/])""")

    /** A file at the project root (`README.md:42`). Linked only when the file exists in the project. */
    private val ROOT_FILE = Regex("""(?<![\w.\-/:~])(?:\./)?($FILE)(?::(\d+))?(?![\w/])""")

    /**
     * Finds the paths in [text]. [exists] tells whether a relative path is a project file; without it,
     * root-level files (no directory) are not recognised.
     */
    fun find(text: String, exists: ((String) -> Boolean)? = null): List<PathRef> {
        // Priority: URLs block everything, then worktree paths, then relative paths, then root-level files.
        // Each pass reads its matches in text order and checks them against the taken spans with a forward
        // cursor ([Taken]), so the whole search is linear in the number of matches.
        var taken: List<IntRange> = URL.findAll(text).map { it.range }.toList()

        val worktree = mutableListOf<PathRef>()
        val wtFree = Taken(taken)
        for (token in TOKEN.findAll(text)) {
            if (!token.value.contains(WORKTREES)) continue
            var from = token.range.first
            val tokenEnd = token.range.last + 1
            while (from < tokenEnd) {
                val m = worktreeMatch(text, from, tokenEnd) ?: break
                if (wtFree.isFree(from..m.range.last)) {
                    worktree += PathRef(m.groupValues[1], m.groupValues[2].toIntOrNull(), from, m.range.last + 1)
                }
                from = m.range.last + 1
            }
        }
        taken = merge(taken, worktree)

        val relative = mutableListOf<PathRef>()
        val relFree = Taken(taken)
        for (m in RELATIVE.findAll(text)) {
            if (!relFree.isFree(m.range)) continue
            val path = m.groupValues[1]
            // A dot in the first segment is a host name (`example.com/a.js`), not a directory.
            if (path.removePrefix(".").substringBefore('/').contains('.')) continue
            relative += PathRef(path, m.groupValues[2].toIntOrNull(), m.range.first, m.range.last + 1)
        }
        var found = mergeRefs(worktree, relative)

        if (exists != null) {
            taken = merge(taken, relative)
            val root = mutableListOf<PathRef>()
            val rootFree = Taken(taken)
            for (m in ROOT_FILE.findAll(text)) {
                if (!rootFree.isFree(m.range)) continue
                val path = m.groupValues[1]
                if (!exists(path)) continue
                root += PathRef(path, m.groupValues[2].toIntOrNull(), m.range.first, m.range.last + 1)
            }
            found = mergeRefs(found, root)
        }
        return found
    }

    /**
     * Taken spans: sorted by start and pairwise disjoint (so also sorted by end). [isFree] must get its ranges in
     * increasing start order; the cursor only moves forward, so one pass over n ranges costs O(n + spans).
     */
    private class Taken(private val spans: List<IntRange>) {
        private var i = 0

        fun isFree(r: IntRange): Boolean {
            while (i < spans.size && spans[i].last < r.first) i++
            return i >= spans.size || spans[i].first > r.last
        }
    }

    /** Linear merge of disjoint sorted spans with disjoint sorted refs that do not overlap them. */
    private fun merge(spans: List<IntRange>, refs: List<PathRef>): List<IntRange> {
        val out = ArrayList<IntRange>(spans.size + refs.size)
        var i = 0
        var j = 0
        while (i < spans.size || j < refs.size) {
            if (j >= refs.size || (i < spans.size && spans[i].first < refs[j].start)) {
                out += spans[i++]
            } else {
                out += refs[j].start until refs[j].end
                j++
            }
        }
        return out
    }

    /** Linear merge of two ref lists, each sorted by start. */
    private fun mergeRefs(a: List<PathRef>, b: List<PathRef>): List<PathRef> {
        val out = ArrayList<PathRef>(a.size + b.size)
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            if (j >= b.size || (i < a.size && a[i].start <= b[j].start)) out += a[i++] else out += b[j++]
        }
        return out
    }

    /**
     * Like the greedy `[^...]*` prefix of a worktree path: tries the last [WORKTREES] occurrence in
     * [from]..[tokenEnd] first. The match is anchored at each occurrence, so the text is not rescanned per character.
     */
    private fun worktreeMatch(text: String, from: Int, tokenEnd: Int): MatchResult? {
        var idx = text.lastIndexOf(WORKTREES, tokenEnd - WORKTREES.length)
        while (idx >= from) {
            WORKTREE_TAIL.matchAt(text, idx)?.takeIf { it.range.last < tokenEnd }?.let { return it }
            idx = if (idx == 0) -1 else text.lastIndexOf(WORKTREES, idx - 1)
        }
        return null
    }

    /** Escapes [text] for HTML and wraps each found path in a link with [href]. See [find] for [exists]. */
    fun toHtml(text: String, exists: ((String) -> Boolean)? = null): String {
        val sb = StringBuilder()
        var pos = 0
        for (ref in find(text, exists)) {
            sb.append(escape(text.substring(pos, ref.start)))
            sb.append("<a href=\"").append(escape(href(ref))).append("\">")
                .append(escape(text.substring(ref.start, ref.end))).append("</a>")
            pos = ref.end
        }
        sb.append(escape(text.substring(pos)))
        return sb.toString().replace("\n", "<br>")
    }

    fun href(ref: PathRef): String = HREF_PREFIX + ref.path + (ref.line?.let { ":$it" } ?: "")

    /** Reverse of [href]: returns the relative path and the line, or null for another link. */
    fun parseHref(href: String?): Pair<String, Int?>? {
        if (href == null || !href.startsWith(HREF_PREFIX)) return null
        val rest = href.removePrefix(HREF_PREFIX)
        val line = rest.substringAfterLast(':', "").toIntOrNull()
        val path = if (line != null) rest.substringBeforeLast(':') else rest
        return if (path.isBlank()) null else path to line
    }

    fun escape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '&' -> append("&amp;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}
