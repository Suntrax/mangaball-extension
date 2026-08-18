package com.blissless.mangaball

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * mangaball.net scraper for the MangaClient manga client.
 *
 * One chapter at a time — the caller MUST specify which chapter to fetch.
 * The extension never returns a chapter list; it always fetches and returns
 * the image URLs for the single requested chapter.
 *
 * API endpoints used (all POST, all require a CSRF token from any HTML page):
 *
 *   1. POST /api/v1/smart-search/search/
 *      body: search_input=<title>
 *      -> pick best match (top hit's manga id, parsed from the slug URL)
 *
 *   2. POST /api/v1/chapter/chapter-listing-by-title-id/
 *      body: title_id=<mangaId>
 *      -> all chapters (with per-chapter translation list: id, language,
 *         group, page count, etc.)
 *
 *   3. Pick the best translation for the requested chapter number
 *      (prefers English, then any language), then fetch the chapter-detail
 *      HTML page and parse the server-rendered <img> URLs.
 *
 * Why fetch HTML instead of constructing URLs directly?
 *   Mangaball uses MULTIPLE CDN hosts (gengar.poke-black-and-white.net,
 *   totodile.red-and-blue.net, etc.) and the host isn't predictable from
 *   the listing metadata. File extensions also vary (.jpg vs .webp).
 *   The HTML parse approach is slightly slower but always correct.
 *
 * The image URL regex matches any host under .poke-black-and-white.net or
 * .red-and-blue.net (the two CDN host families observed), any of
 * .jpg/.jpeg/.webp/.png extensions, and only /storage/ paths (skips covers).
 *
 * Response shape (always includes totalChapters so the UI can show the
 * available range even on error):
 *
 *   Success:
 *     { "totalChapters": 514,
 *       "chapter": {
 *         "number": "1",
 *         "title": "Sonho",
 *         "group": "bato",
 *         "images": ["https://totodile.red-and-blue.net/storage/.../001.webp", ...]
 *       } }
 *
 *   Error (no manga name):
 *     { "error": "No manga name provided." }
 *
 *   Error (chapter not found — totalChapters still included):
 *     { "totalChapters": 514,
 *       "error": "Chapter '999' not found. Available range: 0–353." }
 *
 * Chapter key = chapter number (normalized: "1" instead of "1.0").
 */
object MangaBallScraper {

    private const val BASE = "https://mangaball.net"
    private const val TAG = "MangaBall"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /**
     * @param context    Application context (unused for HTTP; kept for parity).
     * @param mangaName  Manga title to search for.
     * @param anilistId  AniList ID (unused by mangaball.net, but available).
     * @param chapter    REQUIRED chapter identifier (as a string — supports
     *                   "1", "1.5", or even a chapter title).
     * @return A Map serializable to JSON. See class KDoc for shapes.
     */
    fun scrape(
        context: Context,
        mangaName: String?,
        anilistId: String?,
        chapter: String?
    ): Any {
        if (mangaName.isNullOrBlank()) {
            return mapOf("error" to "No manga name provided.")
        }
        if (chapter.isNullOrBlank()) {
            return mapOf(
                "error" to "No chapter provided. This extension requires a " +
                "chapter number (e.g. '1', '1.5') or a chapter title."
            )
        }

        // 1. Bootstrap a session — fetch any HTML page to get the CSRF token
        //    and the PHPSESSID cookie.
        val session = try {
            bootstrapSession()
        } catch (e: Exception) {
            return mapOf("error" to "Failed to bootstrap session: ${e.message}")
        }

        // 2. Search for the manga.
        val mangaId = try {
            searchManga(session, mangaName)
        } catch (e: Exception) {
            return mapOf("error" to "Search failed: ${e.message}")
        } ?: return mapOf("error" to "No manga found for '$mangaName'.")

        // 3. List chapters (metadata only — used to find the requested
        //    chapter and to report totalChapters in the response).
        val chapters = try {
            listChapters(session, mangaId)
        } catch (e: Exception) {
            return mapOf("error" to "Failed to list chapters: ${e.message}")
        }
        val totalChapters = chapters.length()

        // 4. Find the requested chapter and pick the best translation
        //    (prefers English, falls back to any language).
        val match = findChapter(chapters, chapter.trim())
        if (match == null) {
            return mapOf(
                "totalChapters" to totalChapters,
                "error" to "Chapter '$chapter' not found. " +
                           "Available range: 1–$totalChapters."
            )
        }

        val translation = pickTranslation(match)
            ?: return mapOf(
                "totalChapters" to totalChapters,
                "error" to "Chapter $chapter has no usable translations."
            )

        // 5. Construct image URLs (preferred) or fall back to HTML parsing.
        val images = try {
            resolveImageUrls(session, mangaId, match, translation)
        } catch (e: Exception) {
            return mapOf(
                "totalChapters" to totalChapters,
                "error" to "Failed to fetch chapter $chapter pages: ${e.message}"
            )
        }

        if (images.isEmpty()) {
            return mapOf(
                "totalChapters" to totalChapters,
                "error" to "Chapter $chapter returned no pages."
            )
        }

        val chapterObj = JSONObject()
        chapterObj.put("number", chapter.trim())
        chapterObj.put("title", translation.optString("name", ""))
        chapterObj.put("group", translation.optJSONObject("group")?.optString("name", "") ?: "")
        chapterObj.put("images", JSONArray(images))

        return mapOf(
            "totalChapters" to totalChapters,
            "chapter" to chapterObj
        )
    }

    /**
     * List all chapters for a manga (metadata only — no image URLs).
     *
     * Called when the user opens the chapter selection screen. Performs the
     * same search + chapter-listing flow as [scrape] but returns the FULL
     * chapter list instead of a single chapter's images.
     *
     * Response shape:
     *   Success:
     *     { "totalChapters": 514,
     *       "chapters": [
     *         {"number":"1","title":"Sonho","id":"<translation-id>","index":0,"pageCount":40},
     *         {"number":"2","title":"Chapter 2","id":"...","index":1,"pageCount":38},
     *         ...
     *       ] }
     *
     *   Error (no manga name):
     *     { "error": "No manga name provided." }
     *
     *   Error (manga not found):
     *     { "error": "No manga found for '...'." }
     *
     * The `id` field is the translation ID of the best (English-preferred)
     * translation for each chapter. This is what [scrape] uses to fetch images.
     *
     * @param context    Application context (unused for HTTP; kept for parity).
     * @param mangaName  Manga title to search for.
     * @param anilistId  AniList ID (unused by mangaball.net, but available).
     * @return A Map serializable to JSON. See class KDoc for shapes.
     */
    fun listChapters(
        context: Context,
        mangaName: String?,
        anilistId: String?
    ): Any {
        if (mangaName.isNullOrBlank()) {
            return mapOf("error" to "No manga name provided.")
        }

        // 1. Bootstrap a session — fetch any HTML page to get the CSRF token
        //    and the PHPSESSID cookie.
        val session = try {
            bootstrapSession()
        } catch (e: Exception) {
            return mapOf("error" to "Failed to bootstrap session: ${e.message}")
        }

        // 2. Search for the manga.
        val mangaId = try {
            searchManga(session, mangaName)
        } catch (e: Exception) {
            return mapOf("error" to "Search failed: ${e.message}")
        } ?: return mapOf("error" to "No manga found for '$mangaName'.")

        // 3. List chapters (metadata only).
        val chapters = try {
            listChapters(session, mangaId)
        } catch (e: Exception) {
            return mapOf("error" to "Failed to list chapters: ${e.message}")
        }
        val totalChapters = chapters.length()

        // 4. Build a clean chapter list with normalized fields.
        //    For each chapter, pick the best translation (English-preferred)
        //    and use its ID so [scrape] can fetch images directly.
        val chapterList = mutableListOf<Map<String, Any?>>()
        for (i in 0 until chapters.length()) {
            val ch = chapters.optJSONObject(i) ?: continue
            val translation = pickTranslation(ch)
            chapterList.add(mapOf(
                "number" to normalizeChapterNumber(ch),
                "title" to (translation?.optString("name", "") ?: ""),
                "id" to (translation?.optString("id", "") ?: ""),
                "index" to i,
                "pageCount" to (translation?.optInt("page_count", 0) ?: 0)
            ))
        }

        return mapOf(
            "totalChapters" to totalChapters,
            "chapters" to chapterList
        )
    }

    // ---------- Session bootstrap ----------

    /** Holds the session cookie + CSRF token needed for all POST requests. */
    data class Session(
        val cookies: Map<String, String>,
        val csrfToken: String,
    )

    /**
     * GET the homepage to obtain the PHPSESSID cookie and the CSRF token
     * embedded in the `<meta name="csrf-token">` tag.
     */
    private fun bootstrapSession(): Session {
        val (body, headers) = httpGetWithHeaders("$BASE/")
        val csrfMatch = Regex("""name="csrf-token"\s+content="([^"]+)"""").find(body)
            ?: throw IOException("CSRF token not found on homepage")
        val csrf = csrfMatch.groupValues[1]

        // Parse Set-Cookie headers into a simple map.
        val cookies = mutableMapOf<String, String>()
        for ((k, v) in headers) {
            if (k.equals("set-cookie", ignoreCase = true)) {
                // Set-Cookie: PHPSESSID=abc; path=/
                val parts = v.split(";")[0].split("=", limit = 2)
                if (parts.size == 2) {
                    cookies[parts[0].trim()] = parts[1].trim()
                }
            }
        }
        return Session(cookies, csrf)
    }

    // ---------- Chapter matching ----------

    /**
     * Find the first chapter whose normalized number matches [requested],
     * falling back to a case-insensitive title match, then numeric equality.
     */
    private fun findChapter(chapters: JSONArray, requested: String): JSONObject? {
        val requestedNorm = requested.trim()

        // Pass 1: exact match on chapter `number` (e.g. "Ch. 353" vs "353").
        for (i in 0 until chapters.length()) {
            val ch = chapters.optJSONObject(i) ?: continue
            val numStr = normalizeChapterNumber(ch)
            if (numStr == requestedNorm) return ch
        }

        // Pass 2: case-insensitive title match (matches any translation's
        // `name` field — e.g. "Chapter 353: Super Dark Horse").
        for (i in 0 until chapters.length()) {
            val ch = chapters.optJSONObject(i) ?: continue
            val translations = ch.optJSONArray("translations") ?: continue
            for (j in 0 until translations.length()) {
                val t = translations.optJSONObject(j) ?: continue
                val name = t.optString("name", "")
                if (name.equals(requestedNorm, ignoreCase = true)) return ch
            }
        }

        // Pass 3: numeric equality — "1" matches number_float 1.0, "1.5" matches 1.5.
        val requestedNum = requestedNorm.toDoubleOrNull()
        if (requestedNum != null) {
            for (i in 0 until chapters.length()) {
                val ch = chapters.optJSONObject(i) ?: continue
                val numFloat = ch.optDouble("number_float", Double.NaN)
                if (!numFloat.isNaN() && numFloat == requestedNum) return ch
            }
        }

        return null
    }

    /**
     * Pick the best translation for a chapter. Prefers English, then falls
     * back to the first available translation.
     */
    private fun pickTranslation(chapter: JSONObject): JSONObject? {
        val translations = chapter.optJSONArray("translations") ?: return null
        if (translations.length() == 0) return null

        // Prefer English
        for (i in 0 until translations.length()) {
            val t = translations.optJSONObject(i) ?: continue
            if (t.optString("language", "") == "en") return t
        }

        // Fallback: first translation
        return translations.optJSONObject(0)
    }

    // ---------- Image URL resolution ----------

    /**
     * Resolve the image URLs for a chapter translation.
     *
     * Strategy: always fetch the chapter-detail HTML and parse the
     * server-rendered <img> URLs. We previously tried constructing URLs
     * directly from the listing metadata using a deterministic CDN pattern,
     * but that turned out to be unreliable because:
     *
     *   - Mangaball uses MULTIPLE CDN hosts (gengar.poke-black-and-white.net,
     *     totodile.red-and-blue.net, etc.) and the host is not predictable
     *     from the listing metadata alone.
     *   - File extensions vary (.jpg, .webp) and aren't predictable.
     *
     * The HTML parse approach is slightly slower (~350KB extra fetch per
     * chapter) but always correct because the page URLs are server-rendered
     * in the <img> tags.
     *
     * The regex matches any host under .poke-black-and-white.net or
     * .red-and-blue.net (the two CDN host families we've observed) and any
     * of .jpg/.jpeg/.webp/.png extensions.
     */
    private fun resolveImageUrls(
        session: Session,
        mangaId: String,
        chapter: JSONObject,
        translation: JSONObject,
    ): List<String> {
        val translationId = translation.optString("id", "")
        if (translationId.isBlank()) return emptyList()
        return fetchImageUrlsFromHtml(translationId)
    }

    /**
     * Fetch /chapter-detail/<translationId>/ and parse the page image URLs
     * from the server-rendered HTML.
     *
     * Matches any host under the known CDN families:
     *   - *.poke-black-and-white.net
     *   - *.red-and-blue.net
     *
     * Skips cover images (which are under /covers/, not /storage/).
     */
    private fun fetchImageUrlsFromHtml(translationId: String): List<String> {
        if (translationId.isBlank()) return emptyList()
        val (body, _) = httpGetWithHeaders("$BASE/chapter-detail/$translationId/")
        val pattern = Regex(
            """https://[a-z0-9-]+\.(?:poke-black-and-white|red-and-blue)\.net/storage/[^"'\s]+\.(?:jpg|jpeg|webp|png)""",
            RegexOption.IGNORE_CASE,
        )
        return pattern.findAll(body).map { it.value }.distinct().toList()
    }

    // ---------- API helpers ----------

    /** Search mangaball.net and return the top hit's manga ID. */
    private fun searchManga(session: Session, query: String): String? {
        val body = httpPostForm(
            "$BASE/api/v1/smart-search/search/",
            session,
            mapOf("search_input" to query),
        )
        val data = JSONObject(body)
        if (data.optInt("code", 0) != 200) return null
        val manga = data.optJSONObject("data")?.optJSONArray("manga") ?: return null
        if (manga.length() == 0) return null
        val first = manga.optJSONObject(0) ?: return null
        val url = first.optString("url", "")
        // URL looks like: /title-detail/blue-lock-6851532d702284f834178115/
        // Extract the 24-char hex ID at the end.
        val idMatch = Regex("""([a-f0-9]{24})""").find(url) ?: return null
        return idMatch.groupValues[1]
    }

    /** Returns the `ALL_CHAPTERS` array from /api/v1/chapter/chapter-listing-by-title-id/. */
    private fun listChapters(session: Session, mangaId: String): JSONArray {
        val body = httpPostForm(
            "$BASE/api/v1/chapter/chapter-listing-by-title-id/",
            session,
            mapOf("title_id" to mangaId),
        )
        val data = JSONObject(body)
        return data.optJSONArray("ALL_CHAPTERS") ?: JSONArray()
    }

    private fun normalizeChapterNumber(ch: JSONObject): String {
        val raw = ch.opt("number_float")
        return when (raw) {
            null -> ch.optString("number", "?").replace(Regex("^Ch\\.\\s*"), "")
            is Number -> {
                val d = raw.toDouble()
                if (d == d.toLong().toDouble()) d.toLong().toString()
                else d.toString().trimEnd('0').trimEnd('.')
            }
            else -> raw.toString()
        }
    }

    // ---------- HTTP ----------

    /**
     * GET a URL and return both the response body and the response headers
     * (needed to extract Set-Cookie for session bootstrap).
     */
    private fun httpGetWithHeaders(urlStr: String): Pair<String, Map<String, String>> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            setRequestProperty("Referer", "$BASE/")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                throw IOException("HTTP $code for $urlStr${if (err.isNotBlank()) ": ${err.take(200)}" else ""}")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            // Collect all headers (Set-Cookie can appear multiple times)
            val headers = mutableMapOf<String, String>()
            for (k in conn.headerFields.keys) {
                if (k == null) continue
                val values = conn.headerFields[k] ?: continue
                // For Set-Cookie, join all values; for others, take the first
                headers[k] = if (k.equals("set-cookie", ignoreCase = true)) {
                    values.joinToString("\n")
                } else {
                    values.joinToString(", ")
                }
            }
            return Pair(body, headers)
        } finally {
            conn.disconnect()
        }
    }

    /** POST form data with the session's CSRF token + cookies. */
    private fun httpPostForm(
        urlStr: String,
        session: Session,
        formData: Map<String, String>,
    ): String {
        val body = formData.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json, */*;q=0.8")
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("X-CSRF-TOKEN", session.csrfToken)
            setRequestProperty("X-Requested-With", "XMLHttpRequest")
            setRequestProperty("Referer", "$BASE/")
            // Cookies
            val cookieHeader = session.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            if (cookieHeader.isNotEmpty()) {
                setRequestProperty("Cookie", cookieHeader)
            }
            doOutput = true
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in 200..299) {
                return conn.inputStream.bufferedReader().use { it.readText() }
            }
            val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            throw IOException("HTTP $code for $urlStr${if (err.isNotBlank()) ": ${err.take(200)}" else ""}")
        } finally {
            conn.disconnect()
        }
    }
}
