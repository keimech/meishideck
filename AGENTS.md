# AGENTS.md — MeishiDeck

This document serves as a comprehensive operational and architectural guide for AI agents working on this codebase.

---

## 1. Project Overview

- **App Name:** MeishiDeck
- **Package Name:** `com.businesscard.scanner`
- **Core Philosophy:** **Offline-first & Privacy-first (Opt-in BYOK Cloud AI).** Operates 100% on-device by default with no tracking, no accounts, and no developer-hosted servers. Users may optionally enable Google Gemini Developer API (`generativelanguage.googleapis.com`, HTTPS-only) using their own API key encrypted in `AndroidKeyStore`.
- **Repository:** `https://github.com/keimech/meishideck`

---

## 2. Tech Stack & Environment

- **Language:** Kotlin 2.0.21
- **Target / Compile SDK:** 34 | **Min SDK:** 29 (Android 10+)
- **Build System:** Android Gradle Plugin (AGP) 8.3.2, Gradle 8.6, JDK 17
- **UI Framework:** Android Views (XML Layouts, ViewBinding, Material Components 3, ViewPager2)
- **Database:** Room 2.6.1 (SQLite) with WAL mode enabled
- **On-Device AI & OCR:**
  - **ML Kit GenAI Prompt API:** `1.0.0-beta4` (`com.google.mlkit:genai-prompt`) — On-device Gemini Nano structured parsing
  - **ML Kit Text Recognition:** `16.0.1` / CJK `16.0.0` — Offline OCR for English, Japanese, Chinese (Simplified & Traditional), and Korean
- **Camera & Media:** CameraX `1.4.2`, Glide `4.16.0`
- **Sharing & Connectivity:** ZXing `3.5.3` (QR code generation), Android NFC API
- **Concurrency:** Kotlin Coroutines `1.9.0` & StateFlow / LiveData

---

## 3. Architecture & Directory Structure

```
app/src/main/java/com/businesscard/scanner/
├── App.kt                      # Application class (initializations)
├── data/                       # Data layer (Room DB, DAOs, Entities, Parsers)
│   ├── AppDatabase.kt          # Room DB setup (Version 6) & Migrations
│   ├── BusinessCard.kt         # Primary entity for contact card
│   ├── InteractionLog.kt       # Entity for calls, meetings, notes
│   ├── BusinessCardDao.kt      # DAO for card queries, search, tags
│   ├── InteractionLogDao.kt   # DAO for interaction history
│   ├── BusinessCardRepository.kt # Repository bridging ViewModel and DB
│   └── VCardParser.kt          # vCard (.vcf) import & parse logic
├── ocr/                        # OCR & GenAI Processing Layer
│   ├── GeminiCloudClient.kt    # Opt-in cloud Gemini API (REST/HTTPS) multimodal image parser & connection tester
│   ├── GeminiContactParser.kt  # On-device Gemini Nano parsing via ML Kit GenAI Prompt API
│   ├── CardReparseEngine.kt    # Shared single/batch re-parse engine (4-way cloud parallel + Mutex local fallback)
│   ├── OcrHelper.kt            # ML Kit Text Recognition wrapper (Latin, Chinese, Japanese, Korean)
│   ├── TextParser.kt           # Regex/rule-based fallback contact parser
│   ├── AutoTagger.kt           # Automatic tag classification logic
│   ├── ParsedResult.kt         # Data model for intermediate batch scan results
│   ├── BatchResultWrapper.kt   # Parcelable wrapper for passing batch scan items
│   └── CjkUtils.kt             # CJK, Hangul & multilingual space normalization utilities
├── service/                    # Background Services
│   └── BatchReparseService.kt  # Foreground Service (dataSync + WakeLock) for screen-off resilient batch re-parse
├── ui/                         # UI Presentation Layer (Activities & ViewModels)
│   ├── MainActivity.kt         # Main contacts list, persistent search, tag filter, card thumbnails
│   ├── ScanActivity.kt         # Fullscreen CameraX scan, card guide overlay, OCR & Gemini Nano extraction
│   ├── CardGuideOverlayView.kt # Business-card aspect ratio (91:55) viewfinder guide overlay
│   ├── SettingsActivity.kt     # Unified settings (theme, in-app language, Gemini Nano status/prepare, batch re-parse, backup/import/export)
│   ├── ReviewContactsActivity.kt # Step-by-step review & edit screen for batch scan verification
│   ├── ReviewAdapter.kt        # ViewPager2 adapter for card review and inline field editing
│   ├── ReviewViewModel.kt      # ViewModel for batch review persistence operations
│   ├── ContactDetailActivity.kt# Hero card viewer, quick actions, contact details, interaction logs, rescan
│   ├── EditContactActivity.kt   # 3-section contact edit form, card image preview & zoom, manual tag management
│   ├── MyCardActivity.kt       # Digital card creation, QR code, NFC tag write
│   ├── MeetingRecorderActivity.kt # Speech-to-text recording & action extraction
│   ├── MergeDuplicatesActivity.kt # Duplicate card detection & merging
│   ├── BusinessCardViewModel.kt   # Central ViewModel for contact operations
│   ├── BusinessCardAdapter.kt  # RecyclerView adapter for contacts with card thumbnails & pill badges
│   ├── BusinessCardWidget.kt   # App Widget implementation
│   └── ImageViewerActivity.kt  # Fullscreen card photo viewer
└── util/                       # Helpers
    ├── BackupManager.kt        # ZIP v3 backup/restore, vCard/CSV import & CSV export utilities
    ├── ContactIntentUtils.kt   # Phone contacts insert intent, vCard share & safe activity launch
    ├── CsvUtils.kt             # CSV import / export utilities
    ├── GeminiApiSettings.kt    # Opt-in Cloud Gemini API settings & AndroidKeyStore AES-GCM key storage
    ├── QrCodeUtils.kt          # Offline ZXing QR code bitmap generation
    ├── TagUtils.kt             # Comma-separated tag parsing, normalization, add/remove/merge
    └── VCardUtils.kt           # vCard export utilities
```

---

## 4. Key Components & Concepts

### Hybrid AI Parsing (`GeminiCloudClient.kt`, `GeminiContactParser.kt`, `OcrHelper.kt`, `TextParser.kt`)
- **3-tier fallback pipeline**: Opt-in Cloud Gemini API (multimodal image direct parsing) → On-device Gemini Nano (`com.google.mlkit:genai-prompt`, `maxOutputTokens = 512`) → Enhanced rule-based `TextParser.kt`.
- **Cloud Gemini API (BYOK)**: Disabled by default. When enabled in `SettingsActivity` with a user-provided API key (encrypted with `AndroidKeyStore` AES-256-GCM in `GeminiApiSettings`, excluded from cloud backups), `GeminiCloudClient` sends EXIF-corrected/resized card JPEG(s) directly to `generativelanguage.googleapis.com` over HTTPS (`x-goog-api-key` header) with `responseMimeType = "application/json"` and strict `responseSchema`. Automatically falls back on-device when offline or on any API error.
- Uses `@Generable` annotated `GenerableParsedContact` data class for typed schema enforcement.
- `OcrHelper.recognizeFileWithLayout()` applies EXIF orientation correction, adaptive dual-pass contrast OCR, and annotates large-font lines with `[LARGE]` layout hints for Gemini Nano while keeping clean plain text for database storage.
- `TextParser.sanitizeAndMerge()` validates Gemini Nano output against raw OCR text (rejecting hallucinated phone/email values, FAX numbers, misclassified company/department names, invalid furigana, and bare email-domain websites) and complements missing fields with enhanced rule-based parsing (Japanese mobile `090/080/070`, FAX exclusion, Japanese titles & corporate indicators, multi-line Japanese addresses).
- Must verify `isStructuredOutputFeatureAvailable()` and `isAvailable()` before invoking `generateContent()`.
- Warmed up and downloaded as needed without blocking UI; status and manual model preparation are also accessible in `SettingsActivity`.
- Fallback: If Gemini Nano is unavailable on the device, the app seamlessly falls back to `TextParser.kt` (regex/heuristics).

### Scanning & Camera Features (`ScanActivity.kt`)
- **CameraX Enhancements:** Uses `CAPTURE_MODE_MAXIMIZE_QUALITY`, tap-to-focus (`FocusMeteringAction`), pinch-to-zoom, `1.0x`/`2.0x` zoom quick toggles, and haptic vibration feedback on capture to confirm photo taking.
- **System Camera Integration:** Supports launching external system camera app (`MediaStore.ACTION_IMAGE_CAPTURE`) for device-native camera processing.
- **Automatic Card Cropping:** Automatically detects text bounding box union to crop out surrounding background desk/surroundings, saving neatly framed card images.
- **Continuous Batch Scan & Sequential Queue:** Non-blocking continuous capture mode backed by a background FIFO `Channel` queue (`ScanActivity`) that performs smart adaptive OCR + Gemini Nano extraction strictly one card at a time in order, draining and waiting for all queued images before opening the batch review screen.
- **Smart Adaptive Dual-Pass OCR (`OcrHelper.kt`)**: Combines high-res raw image recognition with conditional gamma correction and edge sharpening for glare/shadow recovery without speed penalty for normal cards. Captured images remain available for manual review when OCR returns no text or fails.
- **Extracted Details Preview:** Instantly renders a card preview panel showing classified details (Name, Company, Title, Phone, Email, Address) upon scan.

### Offline Storage & Privacy
- **Database:** SQLite DB located at `/data/data/com.businesscard.scanner/databases/business_card_database` (Version 6).
- **Card Images:** Stored as JPGs in internal private storage `context.filesDir` (`/data/data/com.businesscard.scanner/files/`). Never saved to public gallery unless explicitly exported.
- **Rescan from Stored Images:** Allows re-parsing already-loaded / stored business card images (`frontImagePath` / `backImagePath`) via `BusinessCardViewModel` from both `ContactDetailActivity` and `EditContactActivity` to update contact details while preserving user notes, manual tags, and interaction logs.
- **Batch Audit & Re-parse Cards:** Allows users to trigger an automatic audit and batch re-parse of registered cards using the latest OCR & AI algorithms (`BusinessCardViewModel.batchReparseCards`), updating contact details while strictly preserving user notes, manual tags, and interaction history. When Cloud Gemini API is enabled, cards are processed up to 4-way in parallel (`Semaphore(4)`) with `Mutex`-serialized on-device fallback, and successfully cloud-parsed cards are auto-tagged with `TagUtils.TAG_CLOUD_PARSED` (`Gemini解析済`) so subsequent runs can skip already-parsed cards.
- **Handwritten Notes & Date Extraction:** Automatically detects handwritten notes, marginalia, and dates on business cards during parsing (`GeminiContactParser` & `TextParser`), populating contact notes and automatically inserting an initial `InteractionLog` entry upon saving.
- **Backups:** Version 3 ZIP backups include contact fields, phonetic names, interaction logs, original card photos, and raw OCR text. Older backups remain readable. Restore uses unique image filenames and a database transaction; failed restores remove newly created images. Duplicate contacts are skipped, including their associated logs.
- **Deletion and merging:** Swipe deletion is committed after the Undo window; duplicate merging moves interaction logs to the surviving contact in the same database transaction.

---

## 5. Development & Strict Guidelines for Agents

1. **Offline-First & Minimal Network Scope:** Keep the app strictly offline by default. Do not introduce analytics, crash reporters, ad SDKs, or developer backend servers. Network calls are permitted ONLY to the official `generativelanguage.googleapis.com` HTTPS endpoint when explicitly enabled by the user with their own API key (`GeminiApiSettings.isReadyToUse`), and API keys must never be logged or passed in URL query strings.
2. **File Modifications:** ALWAYS use built-in tools (`write_file`, `replace_file_content`, `multi_replace_file_content`). NEVER use shell commands (`sed`, `echo >`, etc.) to edit files.
3. **Room Database Migrations:** If modifying `BusinessCard` or `InteractionLog` entities, bump the database version in `AppDatabase.kt` and provide an explicit `Migration` object.
4. **Error Handling:** On-device ML Kit / Gemini Nano operations must be wrapped in `try-catch` blocks and fail gracefully to fallback parsers.
5. **Keep AGENTS.md Updated:** Whenever new features, database schema/entities, dependencies, or structural changes are added or modified, ALWAYS update this `AGENTS.md` file to keep the documentation accurate and up to date for subsequent AI agents.

---

## 6. Build & Test Commands

```bash
# Debug Build & Run Unit Tests
./gradlew assembleDebug testDebugUnitTest

# Release Build (Requires environment variables)
export KEYSTORE_PASSWORD=<password>
export KEY_ALIAS=<alias>
export KEY_PASSWORD=<password>
./gradlew assembleRelease
```
