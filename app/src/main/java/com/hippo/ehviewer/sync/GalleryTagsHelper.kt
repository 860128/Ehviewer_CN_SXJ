package com.hippo.ehviewer.sync

import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.dao.GalleryTags
import java.util.Locale

/**
 * Helper for serializing, reading, and upserting gallery tags in [GalleryTags].
 */
object GalleryTagsHelper {

    private val SHORT_PREFIX_TO_NAMESPACE = mapOf(
        "n" to "rows",
        "a" to "artist",
        "cos" to "cosplayer",
        "c" to "character",
        "f" to "female",
        "g" to "group",
        "l" to "language",
        "loc" to "location",
        "m" to "male",
        "x" to "mixed",
        "o" to "other",
        "p" to "parody",
        "r" to "reclass",
        "temp" to "misc"
    )

    private val KNOWN_NAMESPACES = setOf(
        "rows", "artist", "cosplayer", "character", "female", "group",
        "language", "location", "male", "misc", "mixed", "other", "parody", "reclass"
    )

    fun normalizeNamespace(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower in KNOWN_NAMESPACES) {
            return lower
        }
        return SHORT_PREFIX_TO_NAMESPACE[lower]
    }

    fun fromTagStrings(gid: Long, rawTags: Collection<String>?): GalleryTags {
        val tags = GalleryTags(gid)
        if (rawTags.isNullOrEmpty()) {
            return tags
        }

        val buckets = HashMap<String, LinkedHashMap<String, String>>()
        for (raw in rawTags) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            val colonIdx = trimmed.indexOf(':')
            val namespace: String
            val name: String
            if (colonIdx > 0) {
                val candidateNs = normalizeNamespace(trimmed.substring(0, colonIdx))
                if (candidateNs != null) {
                    namespace = candidateNs
                    name = trimmed.substring(colonIdx + 1).trim()
                } else {
                    namespace = "misc"
                    name = trimmed
                }
            } else {
                namespace = "misc"
                name = trimmed
            }
            if (name.isEmpty()) {
                continue
            }
            val bucket = buckets.getOrPut(namespace) { LinkedHashMap() }
            val dedupKey = name.lowercase(Locale.ROOT)
            if (!bucket.containsKey(dedupKey)) {
                bucket[dedupKey] = name
            }
        }

        tags.rows = joinBucket(buckets["rows"])
        tags.artist = joinBucket(buckets["artist"])
        tags.cosplayer = joinBucket(buckets["cosplayer"])
        tags.character = joinBucket(buckets["character"])
        tags.female = joinBucket(buckets["female"])
        tags.group = joinBucket(buckets["group"])
        tags.language = joinBucket(buckets["language"])
        tags.male = joinBucket(buckets["male"])
        tags.misc = joinBucket(buckets["misc"])
        tags.mixed = joinBucket(buckets["mixed"])
        tags.other = joinBucket(buckets["other"])
        tags.parody = joinBucket(buckets["parody"])
        tags.reclass = joinBucket(buckets["reclass"])
        tags.location = joinBucket(buckets["location"])
        return tags
    }

    private fun joinBucket(bucket: LinkedHashMap<String, String>?): String? {
        if (bucket.isNullOrEmpty()) {
            return null
        }
        return bucket.values.joinToString(",")
    }

    fun toTagList(tags: GalleryTags?): ArrayList<String> {
        val result = ArrayList<String>()
        if (tags == null) {
            return result
        }
        appendTags(result, "artist", tags.artist)
        appendTags(result, "rows", tags.rows)
        appendTags(result, "cosplayer", tags.cosplayer)
        appendTags(result, "character", tags.character)
        appendTags(result, "female", tags.female)
        appendTags(result, "group", tags.group)
        appendTags(result, "language", tags.language)
        appendTags(result, "male", tags.male)
        appendTags(result, "misc", tags.misc)
        appendTags(result, "mixed", tags.mixed)
        appendTags(result, "other", tags.other)
        appendTags(result, "parody", tags.parody)
        appendTags(result, "reclass", tags.reclass)
        appendTags(result, "location", tags.location)
        return result
    }

    private fun appendTags(out: MutableList<String>, namespace: String, csv: String?) {
        if (csv.isNullOrBlank()) {
            return
        }
        val parts = csv.split(',')
        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.isNotEmpty()) {
                out.add("$namespace:$trimmed")
            }
        }
    }

    fun hasAnyTags(tags: GalleryTags?): Boolean {
        if (tags == null) {
            return false
        }
        return !tags.rows.isNullOrBlank() ||
            !tags.artist.isNullOrBlank() ||
            !tags.cosplayer.isNullOrBlank() ||
            !tags.character.isNullOrBlank() ||
            !tags.female.isNullOrBlank() ||
            !tags.group.isNullOrBlank() ||
            !tags.language.isNullOrBlank() ||
            !tags.male.isNullOrBlank() ||
            !tags.misc.isNullOrBlank() ||
            !tags.mixed.isNullOrBlank() ||
            !tags.other.isNullOrBlank() ||
            !tags.parody.isNullOrBlank() ||
            !tags.reclass.isNullOrBlank() ||
            !tags.location.isNullOrBlank()
    }

    fun upsertFromTagStrings(gid: Long, rawTags: Collection<String>?): Boolean {
        if (gid <= 0 || rawTags.isNullOrEmpty()) {
            return false
        }
        val entity = fromTagStrings(gid, rawTags)
        if (!hasAnyTags(entity)) {
            return false
        }
        EhDB.putGalleryTags(entity)
        return true
    }

    fun buildTagMap(allTags: List<GalleryTags>?): Map<Long, List<String>> {
        if (allTags.isNullOrEmpty()) {
            return emptyMap()
        }
        val map = HashMap<Long, List<String>>(allTags.size)
        for (gt in allTags) {
            val list = toTagList(gt)
            if (list.isNotEmpty()) {
                map[gt.gid] = list
            }
        }
        return map
    }
}
