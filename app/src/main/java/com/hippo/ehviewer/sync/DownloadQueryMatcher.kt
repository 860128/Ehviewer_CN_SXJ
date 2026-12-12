package com.hippo.ehviewer.sync

import com.hippo.ehviewer.client.EhTagDatabase
import com.hippo.ehviewer.dao.DownloadInfo
import java.util.Locale

/**
 * Online-compatible local gallery query parser and matcher.
 *
 * Supports:
 * - Single-space AND terms (`f:stockings l:chinese`)
 * - OR terms (`~f:stockings ~f:pantyhose`)
 * - Exclusion (`-f:netorare`, `-黑丝`)
 * - Quoted phrases (`f:"big breasts$"`, `"sole female"`)
 * - Exact match suffix `$` (`f:stockings$`, `f:"big breasts$"`)
 * - Full namespaces and E-Hentai short prefixes (`f:`, `m:`, `a:`, `l:`, `c:`, `p:`, `g:`, `cos:`, `loc:`, `x:`, `o:`, `r:`, `n:`, `uploader:`, `tag:`)
 * - Direct Chinese tag search via [TagTranslator]
 * - Legacy double-space unquoted multi-word tag queries (`female:big breasts  language:chinese`)
 */
object DownloadQueryMatcher {

    fun interface TagTranslator {
        fun translate(namespace: String?, tagName: String): String?
    }

    data class QueryTerm(
        val namespace: String?,
        val value: String,
        val exact: Boolean,
        val negated: Boolean,
        val isOr: Boolean
    )

    data class ParsedQuery(
        val requiredTerms: List<QueryTerm>,
        val orTerms: List<QueryTerm>,
        val excludedTerms: List<QueryTerm>
    ) {
        val isEmpty: Boolean
            get() = requiredTerms.isEmpty() && orTerms.isEmpty() && excludedTerms.isEmpty()
    }

    private data class ParsedTag(
        val namespace: String?,
        val name: String
    )

    private val DOUBLE_SPACE_REGEX = Regex("\\s{2,}")

    fun parseQuery(rawQuery: String?): ParsedQuery {
        if (rawQuery.isNullOrBlank()) {
            return ParsedQuery(emptyList(), emptyList(), emptyList())
        }

        val trimmed = rawQuery.trim()
        val rawTokens = if (!trimmed.contains('"') && trimmed.contains("  ")) {
            val segments = trimmed.split(DOUBLE_SPACE_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (segments.isNotEmpty() && segments.all { startsWithKnownNamespace(it) }) {
                segments
            } else {
                tokenize(trimmed)
            }
        } else {
            tokenize(trimmed)
        }

        val required = ArrayList<QueryTerm>()
        val orList = ArrayList<QueryTerm>()
        val excluded = ArrayList<QueryTerm>()

        for (token in rawTokens) {
            val term = parseToken(token) ?: continue
            when {
                term.negated -> excluded.add(term)
                term.isOr -> orList.add(term)
                else -> required.add(term)
            }
        }

        return ParsedQuery(required, orList, excluded)
    }

    private fun startsWithKnownNamespace(segment: String): Boolean {
        var s = segment.trim()
        if (s.startsWith("-") || s.startsWith("~")) {
            s = s.substring(1).trimStart()
        }
        val colonIdx = s.indexOf(':')
        if (colonIdx <= 0) {
            return false
        }
        val prefix = s.substring(0, colonIdx)
        return resolveQueryNamespace(prefix) != null
    }

    private fun tokenize(input: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    current.append(ch)
                }
                ch.isWhitespace() && !inQuotes -> {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.setLength(0)
                    }
                }
                else -> current.append(ch)
            }
            i++
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }

    private fun parseToken(rawToken: String): QueryTerm? {
        var rest = rawToken.trim()
        if (rest.isEmpty()) {
            return null
        }

        var negated = false
        var isOr = false
        if (rest.startsWith("-")) {
            negated = true
            rest = rest.substring(1).trimStart()
        } else if (rest.startsWith("~")) {
            isOr = true
            rest = rest.substring(1).trimStart()
        }

        if (rest.isEmpty()) {
            return null
        }

        var namespace: String? = null
        val colonIdx = rest.indexOf(':')
        if (colonIdx > 0) {
            val candidatePrefix = rest.substring(0, colonIdx)
            if (!candidatePrefix.contains('"') && !candidatePrefix.any { it.isWhitespace() }) {
                val resolved = resolveQueryNamespace(candidatePrefix)
                if (resolved != null) {
                    namespace = resolved
                    rest = rest.substring(colonIdx + 1).trimStart()
                }
            }
        }

        var exact = false
        var value = rest.trim()
        if (value.endsWith("$")) {
            exact = true
            value = value.dropLast(1)
        }
        if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length - 1)
        } else {
            value = value.replace("\"", "")
        }
        if (!exact && value.endsWith("$")) {
            exact = true
            value = value.dropLast(1)
        }
        value = value.trim()

        if (value.isEmpty()) {
            return null
        }

        return QueryTerm(
            namespace = namespace,
            value = value,
            exact = exact,
            negated = negated,
            isOr = isOr
        )
    }

    private fun resolveQueryNamespace(raw: String): String? {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower == "uploader" || lower == "tag") {
            return lower
        }
        return GalleryTagsHelper.normalizeNamespace(lower)
    }

    fun matches(
        info: DownloadInfo,
        rawGalleryTags: List<String>?,
        query: ParsedQuery,
        translator: TagTranslator? = null
    ): Boolean {
        if (query.isEmpty) {
            return true
        }

        val parsedTags = parseGalleryTags(rawGalleryTags)

        for (term in query.requiredTerms) {
            if (!matchesTerm(info, parsedTags, term, translator)) {
                return false
            }
        }

        if (query.orTerms.isNotEmpty()) {
            var anyOrMatched = false
            for (term in query.orTerms) {
                if (matchesTerm(info, parsedTags, term, translator)) {
                    anyOrMatched = true
                    break
                }
            }
            if (!anyOrMatched) {
                return false
            }
        }

        for (term in query.excludedTerms) {
            if (matchesTerm(info, parsedTags, term, translator)) {
                return false
            }
        }

        return true
    }

    private fun parseGalleryTags(rawTags: List<String>?): List<ParsedTag> {
        if (rawTags.isNullOrEmpty()) {
            return emptyList()
        }
        val list = ArrayList<ParsedTag>(rawTags.size)
        for (raw in rawTags) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            val colonIdx = trimmed.indexOf(':')
            if (colonIdx > 0) {
                val ns = GalleryTagsHelper.normalizeNamespace(trimmed.substring(0, colonIdx))
                if (ns != null) {
                    val name = trimmed.substring(colonIdx + 1).trim()
                    if (name.isNotEmpty()) {
                        list.add(ParsedTag(ns, name))
                    }
                    continue
                }
            }
            list.add(ParsedTag("misc", trimmed))
        }
        return list
    }

    private fun matchesTerm(
        info: DownloadInfo,
        parsedTags: List<ParsedTag>,
        term: QueryTerm,
        translator: TagTranslator?
    ): Boolean {
        val ns = term.namespace
        if (ns == "uploader") {
            return matchText(info.uploader, term.value, term.exact)
        }

        if (ns != null) {
            for (tag in parsedTags) {
                if (ns != "tag" && tag.namespace != ns) {
                    continue
                }
                if (matchesTag(tag, term, translator)) {
                    return true
                }
            }
            return false
        }

        // Bare keyword: if '$' exact flag is set, match exact tag name (English or translated).
        // Otherwise match title, titleJpn, uploader, OR any tag (English or translated).
        if (!term.exact) {
            if (matchText(info.title, term.value, exact = false) ||
                matchText(info.titleJpn, term.value, exact = false) ||
                matchText(info.uploader, term.value, exact = false)
            ) {
                return true
            }
        }

        for (tag in parsedTags) {
            if (matchesTag(tag, term, translator)) {
                return true
            }
        }
        return false
    }

    private fun matchesTag(
        tag: ParsedTag,
        term: QueryTerm,
        translator: TagTranslator?
    ): Boolean {
        if (matchText(tag.name, term.value, term.exact)) {
            return true
        }
        if (translator != null) {
            val translated = translator.translate(tag.namespace, tag.name)
            if (matchText(translated, term.value, term.exact)) {
                return true
            }
        }
        return false
    }

    private fun matchText(candidate: String?, target: String, exact: Boolean): Boolean {
        if (candidate.isNullOrEmpty()) {
            return false
        }
        return if (exact) {
            candidate.trim().equals(target, ignoreCase = true)
        } else {
            candidate.contains(target, ignoreCase = true)
        }
    }

    fun createEhTagTranslator(db: EhTagDatabase?): TagTranslator? {
        if (db == null) {
            return null
        }
        val cache = HashMap<String, String?>()
        return TagTranslator { namespace, tagName ->
            val prefix = if (namespace.isNullOrEmpty()) {
                ""
            } else {
                EhTagDatabase.namespaceToPrefix(namespace) ?: ""
            }
            val key = prefix + tagName
            if (cache.containsKey(key)) {
                cache[key]
            } else {
                val translation = db.getTranslation(key)
                cache[key] = translation
                translation
            }
        }
    }
}
