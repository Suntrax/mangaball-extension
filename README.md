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
6. **Resolve image URLs** — Fetch `/chapter-detail/<translationId>/` HTML
   and parse the server-rendered `<img>` URLs. The regex matches any host
   under `.poke-black-and-white.net` or `.red-and-blue.net` (the two CDN
   host families mangaball uses) and any of `.jpg`/`.jpeg`/`.webp`/`.png`
   extensions, filtering to `/storage/` paths only (skips cover images).

## Data contract

The extension exposes two `ContentProvider` URI paths:

### Path 1: `chapters` — List all chapters (metadata only)

```
content://com.blissless.mangaball.provider/chapters?manga=<title>&anilistId=<id>
```

Called when the user opens the chapter selection screen. Returns the full
chapter list WITHOUT image URLs (images are fetched on-demand via the `scrape`
path when the user opens a chapter).

**Success response:**
```json
{
  "totalChapters": 514,
  "chapters": [
    {
      "number": "1",
      "title": "Sonho",
      "id": "<translation-id>",
      "index": 0,
      "pageCount": 40
    },
    {
      "number": "2",
      "title": "Chapter 2",
      "id": "<translation-id>",
      "index": 1,
      "pageCount": 38
    }
  ]
}
```

The `id` field is the translation ID of the best (English-preferred)
translation for each chapter. This is what the `scrape` path uses to fetch
images.

**Error responses:**
```json
{"error": "No manga name provided."}
{"error": "No manga found for '<name>'."}
{"error": "Failed to list chapters: <network error>"}
```

### Path 2: `scrape` — Fetch a single chapter's image URLs

```
content://com.blissless.mangaball.provider/scrape?manga=<title>&anilistId=<id>&chapter=<number>
```

Called when the user opens a specific chapter. The `chapter` parameter matches
the `number` field returned by the `chapters` path. **Required.**

**Success response:**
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

**Error responses:**
```json
{"error": "No manga name provided."}
{"error": "No chapter provided. This extension requires a chapter number ..."}
{"totalChapters": 5922, "error": "Chapter '999' not found. Available range: 1–353."}
```

### How the two paths work together

1. User opens a manga → Oni calls `chapters` → extension returns the full
   chapter list (metadata only, 2 HTTP calls: search + chapter-listing).
2. Oni displays the chapter list in the chapter selection screen.
3. User taps a chapter → Oni calls `scrape` with that chapter's `number` →
   extension fetches and returns the image URLs (3 HTTP calls: search +
   chapter-listing + chapter-detail HTML parse).
4. Oni displays the images in the reader.

This two-step design means the chapter list loads fast (no image fetching),
and images are only fetched when the user actually opens a chapter.

## Image URL resolution

Mangaball serves chapter page images from multiple CDN hosts:
- `gengar.poke-black-and-white.net` (older chapters, .jpg)
- `totodile.red-and-blue.net` (newer chapters, .webp)
- Possibly other hosts we haven't observed yet

The host is NOT predictable from the chapter-listing metadata — it's only
discoverable by fetching the chapter-detail HTML page. So we always fetch
the chapter-detail HTML and regex-extract the image URLs from the
server-rendered `<img>` tags.

The regex matches any host under the two known CDN families:
```
https://[a-z0-9-]+\.(?:poke-black-and-white|red-and-blue)\.net/storage/[^"'\s]+\.(?:jpg|jpeg|webp|png)
```

If a third CDN family appears in the future, just add it to the
`(?:poke-black-and-white|red-and-blue)` alternation in the regex.

The CDN requires no authentication and no `Referer` header — image URLs
work directly in any image viewer or reader app.

## Translation selection

Each chapter has multiple translations (different scanlation groups and
languages). The extension picks the best translation in this order:

1. The first translation with `language == "en"` (English)
2. The first available translation (any language)

If you want to extend the extension to support language selection, add a
`lang` query parameter to the ContentProvider and filter the translations
list in `pickTranslation()`.

## Why fetch HTML for every chapter?

The previous version tried to construct image URLs directly from the
chapter-listing metadata using a deterministic pattern. That approach was
unreliable because:

1. **Multiple CDN hosts** — Mangaball uses at least two CDN families
   (`poke-black-and-white.net` and `red-and-blue.net`) and the host isn't
   predictable from the listing metadata. Some chapters are on one host,
   some on the other.
2. **Mixed file extensions** — Older chapters use `.jpg`, newer ones use
   `.webp`, and the extension isn't predictable.

The HTML parse approach is slightly slower (~350KB extra fetch per chapter)
but always correct because the page URLs are server-rendered in the `<img>`
tags. If you want to speed things up, you could cache the chapter-detail
HTML in the MangaClient and only re-fetch when the user re-opens the chapter.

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
│   ├── ScraperProvider.kt           # ContentProvider entry point — routes /chapters and /scrape
│   └── MangaBallScraper.kt          # scraper logic — listChapters() + scrape()
└── keepRules/rules.keep             # R8 keep rules
```

## Comparison with atsumaru-extension

| Aspect                  | Atsumaru (atsu.moe)             | MangaBall (mangaball.net)                     |
| ----------------------- | ------------------------------- | --------------------------------------------- |
| Auth                    | None                            | CSRF token + PHPSESSID cookie                 |
| Search endpoint         | GET `/api/search/manga`         | POST `/api/v1/smart-search/search/`           |
| Chapter list endpoint   | GET `/api/manga/info`           | POST `/api/v1/chapter/chapter-listing-by-title-id/` |
| Chapter pages endpoint  | GET `/api/read/chapter` (JSON)  | GET `/chapter-detail/<id>/` (HTML parse)    |
| Chapter titles          | "Chapter N" (generic)           | Real titles (e.g. "Sonho", "Chapter 353: Super Dark Horse") |
| Multiple translations   | No                              | Yes (multiple groups/languages per chapter)   |
| Image CDN               | atsu.moe/static/pages/          | Multiple hosts: gengar.poke-black-and-white.net, totodile.red-and-blue.net |
| Image CDN auth          | None                            | None                                          |
