package com.blissless.mangaball

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * mangaball.net scraper for the Oni manga client.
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
 *      (prefers English, then any language) and either:
 *       a) construct image URLs directly from the listing's metadata, OR
 *       b) GET /chapter-detail/<translationId>/  -> HTML with <img> tags
 *
 * The direct-URL-construction approach (a) is preferred — it avoids a
 * full HTML fetch per chapter. The URL pattern is:
 *   https://gengar.poke-black-and-white.net/storage/
 *     {titleId}/{volume}/{chapterNum}/{groupId}/{lang}/
 *     {translationId}-{page:03d}.jpg
 *
 * If the constructed URL returns 404 (some chapters use .webp instead of
 * .jpg), we fall back to fetching the chapter-detail HTML and parsing the
 * <img> tags server-side.
 *
 * Response shape (always includes totalChapters so the UI can show the
 * available range even on error):
 *
 *   Success:
 *     { "totalChapters": 5922,
 *       "chapter": {
 *         "number": "353",
 *         "title": "Chapter 353: Super Dark Horse",
 *         "group": "Tyranitar",
 *         "images": ["https://gengar.../001.jpg", ...]
 *       } }
 *
 *   Error (no manga name):
 *     { "error": "No manga name provided." }
 *
 *   Error (chapter not found — totalChapters still included):
 *     { "totalChapters": 5922,
 *       "error": "Chapter '999' not found. Available range: 1–353." }
 *
 * Chapter key = chapter number (normalized: "1" instead of "1.0").
 */
object MangaBallScraper {

    private const val BASE = "https://mangaball.net"
    private const val TAG = "MangaBall"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /** Image CDN base — no auth or referrer required. */
    private const val IMG_CDN = "https://gengar.poke-black-and-white.net"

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
     * Strategy:
     *   1. Try to construct URLs directly from the listing metadata using
     *      the deterministic pattern. This avoids a full HTML fetch.
     *      URL: {IMG_CDN}/storage/{titleId}/{volume}/{chNum}/{groupId}/
     *           {lang}/{translationId}-{page:03d}.jpg
     *      Verify the first page returns HTTP 200 — if so, generate all
     *      page URLs from 1..pages.
     *   2. If the constructed URL returns 404 (some chapters use .webp),
     *      retry with .webp extension.
     *   3. If both fail, fall back to fetching the chapter-detail HTML
     *      and parsing the <img> tags.
     */
    private fun resolveImageUrls(
        session: Session,
        mangaId: String,
        chapter: JSONObject,
        translation: JSONObject,
    ): List<String> {
        val titleId = mangaId
        val volume = translation.optInt("volume", 0)
        val chNum = chapter.optInt("number_float", 0).toInt()
        val groupId = translation.optJSONObject("group")?.optString("_id", "")
            ?: translation.optString("group_id", "")
        val lang = translation.optString("language", "en")
        val translationId = translation.optString("id", "")
        val pageCount = translation.optInt("pages", 0)

        if (translationId.isBlank() || pageCount <= 0 || groupId.isBlank()) {
            // Can't construct URLs — fall back to HTML parsing.
            return fetchImageUrlsFromHtml(translationId)
        }

        // Try .jpg first
        val jpgUrls = (1..pageCount).map { page ->
            "$IMG_CDN/storage/$titleId/$volume/$chNum/$groupId/$lang/" +
            "$translationId-${"%03d".format(page)}.jpg"
        }
        if (verifyUrl(jpgUrls[0])) {
            return jpgUrls
        }

        // Try .webp
        val webpUrls = (1..pageCount).map { page ->
            "$IMG_CDN/storage/$titleId/$volume/$chNum/$groupId/$lang/" +
            "$translationId-${"%03d".format(page)}.webp"
        }
        if (verifyUrl(webpUrls[0])) {
            return webpUrls
        }

        // Fall back to HTML parsing
        return fetchImageUrlsFromHtml(translationId)
    }

    /** HEAD request to verify a URL exists. */
    private fun verifyUrl(url: String): Boolean {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "$BASE/")
            }
            try {
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Fetch /chapter-detail/<translationId>/ and parse the page image URLs
     * from the server-rendered HTML.
     */
    private fun fetchImageUrlsFromHtml(translationId: String): List<String> {
        if (translationId.isBlank()) return emptyList()
        val (body, _) = httpGetWithHeaders("$BASE/chapter-detail/$translationId/")
        val pattern = Regex(
            """https://gengar\.poke-black-and-white\.net/storage/[^"'\s]+\.(?:jpg|webp|png)"""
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
