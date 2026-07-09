# MangaBall Extension

A scraper extension for the [MangaClient](https://github.com/Suntrax/manga-client)
app that resolves manga chapter page image URLs via **mangaball.net**.

## How it works

When MangaClient queries this extension with a manga name and chapter number,
the extension:

1. **Bootstrap session** — GET `https://mangaball.net/` to obtain the
   `PHPSESSID` cookie and the CSRF token from `<meta name="csrf-token">`.
2. **Search** — POST `/api/v1/smart-search/search/` with `search_input=<title>`.
   Picks the top hit and extracts the manga ID from its slug URL
   (`/title-detail/<slug>-<24-char-hex-id>/`).
3. **List chapters** — POST `/api/v1/chapter/chapter-listing-by-title-id/`
   with `title_id=<mangaId>`. Returns all chapters with per-chapter
   translation list (id, language, group, page count, etc.).
4. **Find chapter** — Three-pass matcher (exact `number` → case-insensitive
   translation `name` → numeric equality on `number_float`).
5. **Pick translation** — Prefers English, falls back to the first available
   translation.
6. **Resolve image URLs** — Constructs URLs directly from the listing's
   metadata using the deterministic CDN pattern, with HTML-parsing fallback:
   - Try `https://gengar.poke-black-and-white.net/storage/{titleId}/{volume}/{chNum}/{groupId}/{lang}/{translationId}-{page:03d}.jpg`
   - If 404, retry with `.webp`
   - If both fail, fetch `/chapter-detail/<translationId>/` and regex-extract image URLs from the server-rendered HTML

## Data contract

Query URI (chapter is REQUIRED):
```
content://com.blissless.mangaball.provider/scrape?manga=<title>&anilistId=<id>&chapter=<number>
```

### Success response

```json
{
  "totalChapters": 5922,
  "chapter": {
    "number": "353",
    "title": "Chapter 353: Super Dark Horse",
    "group": "Tyranitar",
    "images": [
      "https://gengar.poke-black-and-white.net/storage/6851532d702284f834178115/0/353/mangakatana/en/6a4da798b617755de80cea5f-001.jpg",
      "https://gengar.poke-black-and-white.net/storage/6851532d702284f834178115/0/353/mangakatana/en/6a4da798b617755de80cea5f-002.jpg",
      "..."
    ]
  }
}
```

### Error responses

```json
{"error": "No manga name provided."}
{"error": "No chapter provided. This extension requires a chapter number ..."}
{"totalChapters": 5922, "error": "Chapter '999' not found. Available range: 1–353."}
```

## Image URL pattern

The CDN URLs are deterministic, so we can construct them without fetching the
chapter-detail HTML:

```
https://gengar.poke-black-and-white.net/storage/
  {titleId}/{volume}/{chapterNum}/{groupId}/{lang}/
  {translationId}-{page:03d}.{ext}
```

Where:
- `titleId` — 24-char hex manga ID (e.g. `6851532d702284f834178115`)
- `volume` — from the chapter listing's `volume` field (usually `0`)
- `chapterNum` — `number_float` as an integer (e.g. `353`)
- `groupId` — translation's `group._id` (e.g. `mangakatana`)
- `lang` — translation's `language` code (e.g. `en`, `id`, `es`, `es-la`)
- `translationId` — translation's `id` (24-char hex)
- `page` — 1 to `pages` (zero-padded to 3 digits)
- `ext` — `.jpg` (preferred) or `.webp` (fallback)

The CDN requires no authentication and no `Referer` header — image URLs work
directly in any image viewer or reader app.

## Translation selection

Each chapter has multiple translations (different scanlation groups and
languages). The extension picks the best translation in this order:

1. The first translation with `language == "en"` (English)
2. The first available translation (any language)

If you want to extend the extension to support language selection, add a
`lang` query parameter to the ContentProvider and filter the translations
list in `pickTranslation()`.

## Why two image-resolution strategies?

The direct URL construction (preferred) is faster — it avoids fetching a
~350KB HTML page per chapter. But some chapters use `.webp` instead of `.jpg`,
so we try both extensions and fall back to HTML parsing if neither works.
The HTML parsing approach is slower but always correct because the page URLs
are server-rendered in the `<img>` tags.

## Package info

| Field                     | Value                                              |
| ------------------------- | -------------------------------------------------- |
| Package                   | `com.blissless.mangaball`                          |
| Display name              | `MangaClient: MangaBall`                           |
| ContentProvider authority | `com.blissless.mangaball.provider`                 |
| Beacon action             | `com.blissless.mangaclient.EXTENSION_BEACON`       |

## Dependencies

None. Uses only Android built-in APIs (`HttpURLConnection`, `org.json`) per
the extension rules. APK size ~40-50KB.

## Files

```
app/src/main/
├── AndroidManifest.xml
├── java/com/blissless/mangaball/
│   ├── ExtensionBeaconReceiver.kt   # empty — exists only for discovery
│   ├── ScraperProvider.kt           # ContentProvider entry point
│   └── MangaBallScraper.kt          # the actual scraper logic
└── keepRules/rules.keep             # R8 keep rules
```

## Comparison with atsumaru-extension

| Aspect                  | Atsumaru (atsu.moe)             | MangaBall (mangaball.net)                     |
| ----------------------- | ------------------------------- | --------------------------------------------- |
| Auth                    | None                            | CSRF token + PHPSESSID cookie                 |
| Search endpoint         | GET `/api/search/manga`         | POST `/api/v1/smart-search/search/`           |
| Chapter list endpoint   | GET `/api/manga/info`           | POST `/api/v1/chapter/chapter-listing-by-title-id/` |
| Chapter pages endpoint  | GET `/api/read/chapter` (JSON)  | Constructed URL pattern or HTML parse         |
| Chapter titles          | "Chapter N" (generic)           | Real titles (e.g. "Chapter 353: Super Dark Horse") |
| Multiple translations   | No                              | Yes (multiple groups/languages per chapter)   |
| Image CDN               | atsu.moe/static/pages/          | gengar.poke-black-and-white.net/storage/      |
| Image CDN auth          | None                            | None                                          |
