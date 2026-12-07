# Zotero Reader — Android Reader (English Overview)

An independent Android reader for a **personal Zotero library** whose PDF attachments live in **OneDrive**. It syncs Zotero metadata and notes read-only, then fetches a PDF only when you open it. The UI adapts from a single phone pane to a three-pane layout on large foldable inner screens.

This document covers the **key flows** (setup, library sync, PDF opening, security, build). It is not a full translation of the Chinese guide; see [README.md](README.md) for the complete reference, FAQ and troubleshooting text.

> **Not affiliated with Zotero or Microsoft.** Zotero and OneDrive are trademarks of their respective owners. The app name `Zotero Reader` is kept: the maintainer decided on 2026-12-06 not to rename it and not to ask the trademark owner for permission (see `docs/decisions.md`, H-02).

## Language

The UI follows the system language: Chinese when the system language is Chinese, English when it is English. There is no in-app language switch. Chinese is the default resource (`app/src/main/res/values/`); English lives in `app/src/main/res/values-en/`, and other system languages fall back to the Chinese default. The English layout has not been verified on a real device or emulator.

The privacy policy (`PRIVACY.md` and the copy bundled in the APK) and `NOTICE` are legal and license texts and are currently Chinese-only; they do not switch with the UI. Whether to provide English versions is tracked as H-39 in `docs/decisions.md`; an in-app language switch or an Android 13+ per-app language entry is H-40.

When a note over 1 MB is truncated or has embedded images omitted, the notice appended to the note is currently Chinese-only, so it also displays in Chinese in the English UI (H-41 in `docs/decisions.md`).

---

## 1. Project status

This repository is a **technical preview / release candidate in preparation**, not a published product.

| Item | Current state |
| :--- | :--- |
| Package / app name | `io.github.lionelsy.zoteroreader` / `Zotero Reader` (`app/build.gradle.kts:73,77`, `app/src/main/res/values/strings.xml:3`) |
| SDK | `minSdk 26`, `targetSdk 35`, `compileSdk 35` |
| Version | `versionCode 2`, `versionName 1.0.1` — single source: `version.properties` |
| Distribution | No tag, no GitHub Release, no Play/F-Droid submission. The first release is planned for GitHub Releases only; the F-Droid metadata template is archived under `docs/release/archive/` and is not part of that release |
| Release signing | Optional: `signingConfigs.release` is registered only when a root `keystore.properties` with all four keys exists; otherwise `assembleRelease` produces an **unsigned** APK (which is what CI gets) |
| Device verification | Not recorded; `app/src/androidTest/` exists (3 classes, 9 `@Test`) but has never been executed on a device or emulator |
| OneDrive setup | You register your own Microsoft Entra application and paste its Client ID; no public Client ID is bundled |
| Screenshots | None captured yet; see [docs/screenshots/README.md](docs/screenshots/README.md) |
| Privacy policy | [PRIVACY.md](PRIVACY.md), document version 1.0.2, updated and effective 2026-12-07; not legal advice. It is also packaged as `app/src/main/assets/privacy_policy.txt` and readable offline from the settings screen's **Privacy policy** card (**View full privacy notice**; in the Chinese UI: 隐私政策 / 查看完整隐私说明). The policy text is Chinese-only (see Language). There is no public URL; the contact channel it names is this project's GitHub repository Issues. The final text, a public URL and the contact details are still subject to maintainer confirmation (H-03 in `docs/decisions.md`) |
| License | Apache-2.0 text in [LICENSE](LICENSE); final copyright/scope confirmation is still tracked as H-01 in `docs/decisions.md` |

CI run records live on GitHub Actions, not in the repository. The history was squashed into a single commit on 2026-12-06 in preparation for making the repository public. Before that, the `check` workflow had passed on each of the nine pushes of the private development phase, but those commits and runs are no longer part of the repository; check the run on the current commit with `gh run list --workflow check.yml`. The `release` workflow has never run (`gh run list --workflow release.yml`; see `SECURITY.md` and `CHANGELOG.md`). A passing run only covers the commit it ran on: do not read the presence of `.github/workflows/*.yml`, or a pass on another commit, as evidence that the current tree builds or passes tests. The commands in §7 are the intended entry points; run them in your own checkout.

---

## 2. What it does

- **Read-only Zotero sync** — collections, items, tags, HTML notes and PDF annotations are pulled through the Zotero Web API v3. Only HTTP `GET` is implemented. Sync is incremental after the first full pass; a manual "re-fetch everything" rebuilds the local index from version 0 without re-downloading PDFs.
- **On-demand PDF access** — a PDF is downloaded only when opened. An optional read-only local folder (for example a `Zotero/storage` copy produced by FolderSync/Syncthing) is tried before the network.
- **Bounded local cache** — downloaded PDFs live in the app-private `files/pdf_cache/`. The cap is selectable (`500 MB` / `1 GB` / `2 GB` / `5 GB` / unlimited; default `2 GB`), with LRU eviction by `lastOpenedAt`.
- **Built-in reader** — `android.graphics.pdf.PdfRenderer` with high-DPI re-rendering, reading-position memory, night inversion, original/bilingual switching, and a PDF + notes/annotations split view on expanded foldable screens.
- **Read-only by construction** — the Zotero key is checked for write permissions and the HTTP layer refuses non-`GET` methods; OneDrive uses OAuth 2.0 Authorization Code + PKCE with `Files.Read User.Read offline_access`. A token response whose granted scopes include anything beyond these three is refused and never stored, and the OneDrive HTTP clients refuse non-`GET` methods as well.
- **Manual update check** — a card in Settings, **Version and updates**, has a **Check for updates** button. A tap sends one anonymous `GET` to the GitHub releases API and compares the newest stable release with the installed version; the result is shown on the card, and **Open the releases page** hands the download to the browser. The app never checks on its own and never downloads or installs an update.

---

## 3. Setup (about 10 minutes)

### 3.1 Create a read-only Zotero API key

1. Open <https://www.zotero.org/settings/keys/new> and sign in.
2. Tick **Allow library access** and **Allow notes access**.
3. Leave **Allow write access** unticked; keep group permissions at `None`.
4. Save and copy the key once. The app validates it against `GET /keys/current` before storing it.

The key is stored in Keystore-backed `EncryptedSharedPreferences`; the UI only shows a masked suffix. If the key has write permission, the app still refuses to send writes but warns you to replace it.

### 3.2 Register a Microsoft Entra application for OneDrive

1. Sign in to the [Microsoft Azure Portal](https://portal.azure.com/) with a personal Microsoft account.
2. Open **Microsoft Entra ID → App registrations → New registration**.
3. Supported account type: **Personal Microsoft accounts only**.
4. Add the platform **Public client/native (mobile & desktop)** and the redirect URI:
   ```text
   zoterood://oauth/callback
   ```
5. Copy the **Application (client) ID**. No client secret is used.

In the app, paste the Client ID and keep the default OneDrive folder `Zotero/storage` unless your Zotero attachment tree is elsewhere. The OAuth authorize endpoint is fixed to the consumer tenant; the requested scopes are `Files.Read User.Read offline_access`.

> If the browser does not hand the callback back to the app, the settings screen offers a "paste the callback URL" path. It runs through the same state comparison, 10-minute TTL and one-time PKCE consumption as a real redirect. Treat that URL like a temporary password: it contains a one-time authorization code.

### 3.3 Install and first sync

Build the debug APK (§7), install it, open **Settings**, save the Zotero key, then tap **Sync now**. The first sync is a full pass; later syncs request only changes after the stored library-version watermark. PDFs are not part of sync.

The optional local-folder path is the collapsible **Local PDF folder (optional) · <status>** row at the bottom of the OneDrive card in Settings (the Chinese UI calls it 本地文件夹 PDF（可选）· <status>; the status values are Not configured / Checking / Connected / Needs attention / Unconfirmed). Expand it and tap **Choose folder** (选择文件夹 in Chinese). It grants read-only access to one directory through the system file picker; if the grant is lost, opening a PDF uses only a copy that was already made in the app cache — with no cached copy the app asks you to re-select the folder and does not switch to OneDrive on its own.

---

## 4. Key flow: Zotero API → Room → UI

```text
Zotero Web API v3 (GET only)
  /keys/current, /collections, /items (versions + 50-key batches), /deleted
        │
        ▼
ZoteroSyncRepository
  collections → /deleted → item versions → batches → persist → advance watermark
        │  one Room transaction per batch
        ▼
Room (zotero_od.db, schema v3)
  items, collections, item_collections, item_tags, notes, attachments,
  annotations, item_fts, sync_state
        │  DAO Flow<...>
        ▼
MainViewModel (combine / filter / sort)
        │  StateFlow
        ▼
Compose UI (sidebar, list, detail, reader)
```

**What is incremental.** `sync_state.libraryVersion` is the `since` value for the next run. After each 50-key payload batch is committed, the watermark advances to just below the lowest still-unpersisted version and never above `min(Last-Modified-Version(/deleted), Last-Modified-Version(/items))`. A failed run therefore keeps every committed batch and resumes from the saved watermark. `/deleted` is fetched before item batches so tombstones cannot be skipped.

**What a batch writes.** `persistSyncBatchAndMaintainDerivedState` writes items, collection links, tags, attachments, notes and annotations in one transaction, then updates the FTS rows and the derived `hasPdfAttachment` / `hasBilingualDualPdf` / `hasCachedPdf` flags for the touched items. Local-only columns such as `isRead`, `lastReadAt`, `lastReadPage`, `totalPages`, `localCachePath` and `remoteETag` are preserved by the upsert path.

**What the UI reads.** The list is not paged over the network: DAO `Flow`s emit projections from Room, `MainViewModel` combines them with the navigation filter, debounced search and sort order, and exposes `StateFlow`s to Compose. Selecting an item opens a second local flow for metadata, notes and annotations. Detail rendering does not require a network call.

**Failure behaviour.** Transient errors, `429`/`503` and Zotero `Backoff`/`Retry-After` are retried with bounded waits. A malformed record holds the checkpoint below its version until it succeeds or reaches the quarantine threshold, so one bad payload does not pin the library forever. A full rebuild replays from version 0 but deliberately does not reset the watermark. The retry entry points replay the failed operation's mode (a failed full pull re-runs as a full pull), also after a process restart: the sync repository keeps a record, next to the error it persists, of which kind of run left it. A full pull saves no progress, so its retry starts over from the beginning, and its failure message says so. The unfinished rebuild does not go away by itself. An ordinary sync meanwhile still runs incrementally and is never blocked by it, but the error stays on record as a reminder, any sync that fails meanwhile is reported as the rebuild's failure, and Retry always replays the rebuild. To let the rebuild go, use **Discard re-fetch** on the error strip: the reminder goes and later syncs behave as usual. Nothing is rolled back; use "re-fetch everything" again if the rebuild must be completed (`docs/decisions.md`, H-42).

For entity fields, migration rules and the read-only interceptor chain, see [docs/architecture.md](docs/architecture.md).

---

## 5. Key flow: Graph → PDF cache → PdfRenderer

```text
User taps a PDF attachment
        │
        ▼
MainViewModel.openAttachmentInReader
        │  no local cache and no PDF source? → "connect a PDF source"
        ▼
OneDriveFileManager.ensureCachedAttachment
  1. optional local mirror (plain path or SAF tree URI, read-only)
  2. existing file in files/pdf_cache/<attachmentKey>/
  3. Microsoft Graph download
        │ resolve <basePath>/<attachmentKey>/<filename>, then /children fallback
        │ pre-signed @microsoft.graph.downloadUrl, else authenticated /content
        │ stream to *.part → atomic rename → write cache metadata → LRU evict
        ▼
PdfViewerScreen → PdfPageRenderer.open(file)
        │ single renderer thread, ParcelFileDescriptor MODE_READ_ONLY
        │ LruCache of page bitmaps, width buckets + render tiers
        ▼
Compose page list (zoom, prefetch, night invert, split notes)
```

**Resolution order.** A configured local mirror wins and is never modified. A plain filesystem mirror is read in place; a SAF tree URI is staged as a copy under `pdf_cache/<attachmentKey>/`, which counts toward the cache cap and participates in LRU. Otherwise a still-valid `localCachePath` is reused. Only then does the app resolve the attachment in OneDrive: exact `<basePath>/<attachmentKey>/<filename>` first, and a `/children` lookup only when the direct path is not a file. If the configured local folder is unreadable (revoked grant, missing directory), the app stops after the cache step and reports it instead of downloading from OneDrive; only an explicit re-download from the attachment menu goes to OneDrive directly. Name matching follows the attachment-match contract; it does not fall back to "largest file".

**Download mechanics.** Content is streamed into a random-suffixed `.part` file in the attachment's own cache directory, then atomically moved to the final name. A cancelled download or a "clear all data" cannot publish a cache pointer afterwards; the cache cleanup and download paths coordinate through a quiesce flag. A failed or expired pre-signed URL falls back once to the authenticated `/content` endpoint, refreshing the token if needed.

**Cache.** `files/pdf_cache/<attachmentKey>/<filename>` is the only cache root. The database stores the absolute path, ETag, size and `lastOpenedAt`; eviction reads tracked rows in `lastOpenedAt ASC` order and only deletes paths that canonicalize inside `pdf_cache`. The just-downloaded attachment is protected during that run.

**Rendering.** `PdfPageRenderer` serializes all native `PdfRenderer` calls on one executor, validates the PDF header/size, probes a few pages synchronously and the rest in the background, and holds bitmaps in an LRU sized to roughly 1/6 of the VM heap (clamped). Page bitmaps are pre-filled white before rendering. The reader classifies failures into missing / empty / password-protected / corrupted and offers re-download or external open where available.

---

## 6. Security model (summary)

| Area | Implementation |
| :--- | :--- |
| Zotero transport | Only `GET`; a header interceptor rejects other methods; a host-pin interceptor locks the destination to the configured API host; redirects are disabled |
| Zotero credential | Personal API key, validated with `/keys/current`; stored in `EncryptedSharedPreferences` (AES-256-SIV/GCM) backed by TEE/StrongBox where available; memory-only fallback, never plaintext disk |
| OneDrive OAuth | Authorization Code + PKCE (`S256`), consumer tenant, `Files.Read User.Read offline_access`; constant-time `state` comparison, 10-minute session TTL, one-time consumption; token requests disable redirects/cookies/retry |
| OneDrive token use | Every request through the OneDrive clients is GET-only (an application interceptor and a network interceptor each refuse other methods before the network); Graph download host guard; pre-signed URLs must be HTTPS public hosts; Bearer header is stripped on cross-origin CDN redirects |
| Local data | `allowBackup=false`, `fullBackupContent=false`, `data_extraction_rules` exclude cloud backup and device transfer |
| Android permissions | Four platform permissions are declared in `app/src/main/AndroidManifest.xml:5-8`: `INTERNET` (Zotero API, Microsoft sign-in and Graph, plus the GitHub release lookup when you tap Check for updates), `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` (the sync foreground service) and `POST_NOTIFICATIONS` (its progress notification). `ACCESS_NETWORK_STATE` is dropped — no code queries network state. The merged manifest additionally contains one app-specific, signature-level permission injected by androidx.core (`${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`), which is not an Android platform permission. No permission is ever requested at run time |
| Sync foreground service | `.sync.SyncForegroundService` (`dataSync` type, `exported=false`) is started only by a user-triggered sync via `SyncController.start`, shows a single low-priority ongoing progress notification and stops when the sync ends; it never touches the network or the database itself. There is no WorkManager, alarm or boot-time trigger. On Android 13+ the notification stays hidden unless the user enables notifications for the app in system settings (inferred from the Android documentation and the code, not verified on a device) |
| Notes | WebView has JavaScript, file/content access, DOM storage, network loads and remote images disabled; HTML is sanitized and rendered under a strict CSP |
| Diagnostics | Crash file stays in app-private storage, size-capped and redacted before writing; no third-party crash/analytics SDK |
| External reader | `FileProvider` exposes a temporary read-only URI scoped to `files/pdf_cache/` |
| Clear all data | Runs in the background and survives leaving the screen or the process being killed: before it starts, the app writes a "clear unfinished" note in its private storage and the next launch finishes the wipe from there and says so. Order: stop writers and sync, wait for sign-in callbacks, release folder access, delete cached PDFs, clear the library, and only then sign out of OneDrive and clear sign-in info, so the Zotero user id stays until the library is gone. A failed or aborted step is named in the message and is not retried at the next launch. If the note cannot be written, nothing is cleared and the screen stays as it was; if it cannot be removed after the wipe ran to its end, the app says the wipe will run again at the next launch |
| Update check | One anonymous `GET /repos/{owner}/{repo}/releases/latest` on `api.github.com`, started only by the Settings button: GET-only and host-pinned interceptors, HTTPS required, redirects and automatic retries disabled, `Authorization` and `Cookie` stripped. The document is read as data: the tag has to parse as a version before it is compared, and the release page is assembled from the repository name and that version, never taken from the response. Nothing is persisted |

These are code-level guarantees, not a claim that the app has passed a security audit. The Room database and cached PDFs rely on the app sandbox and file-based encryption; SQLCipher is not used.

---

## 7. Build and test

### Docker (no local Android SDK required)

From the directory **above** `ZoteroOneDriveAndroid/`:

```bash
bash ZoteroOneDriveAndroid/docker-build.sh
```

From inside the project directory:

```bash
bash docker-build.sh
```

The default tasks are `testDebugUnitTest`, `assembleDebug` and `:app:assembleDebugAndroidTest` (the instrumentation tests are compiled, not run — the image has no device); pass Gradle tasks to replace them, for example `bash docker-build.sh :app:assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Signing under Docker: `docker-build.sh` mounts only the project directory, so a keystore kept outside the repository (as the rules require) is not visible to the build. A locally signed release APK therefore cannot be produced through this entry point yet; either mount the keystore directory read-only into the container yourself or sign the unsigned APK with `apksigner` afterwards (`docs/releasing.md` §5.3, item 6).

### Direct Gradle

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease   # unsigned unless a root keystore.properties is present
./gradlew :app:connectedDebugAndroidTest   # instrumented tests; needs a device or emulator and has never been run in this repository
```

### CI definitions

- `.github/workflows/check.yml`: `bash scripts/tests/license-check-test.sh` (the NOTICE gate's own fixture tests; no Gradle, no Docker), then (line 62) `./gradlew :app:testDebugUnitTest :app:lintRelease --no-daemon --stacktrace`, on every push and pull request
- `.github/workflows/release.yml` (line 80): adds `:app:assembleRelease`, verifies the APK is unsigned, checks the packaged license files byte-for-byte, then runs `scripts/license-check.sh --runner gradle` (the resolved release dependency list against `NOTICE` §3.1/§3.2, and the OkHttp PSL NOTICE inside the APK against the repository copy) and uploads the unsigned APK and license materials only once that gate has passed; the unit test and lint reports are uploaded whatever the outcome. It does not sign or publish, and runs only on a `v*` tag or by manual dispatch

Run records are kept on GitHub Actions, not in the repository. The repository history was squashed into a single commit on 2026-12-06; before that `check.yml` had passed on every push of the private development phase, and those runs are no longer part of the repository. `release.yml` has never run, so its tag check, license-packaging check, license gate and upload steps have not been exercised. `check.yml` does not upload test reports, so per-test results on a GitHub runner cannot be read from the run record. Treat the suite as unverified for your own checkout until you run it.

---

## 8. Documentation map

| Path | Contents |
| :--- | :--- |
| [README.md](README.md) | Full Chinese guide: 3-minute setup (local folder / OneDrive), cache and offline behaviour, sync failures and retry, uninstall and upgrade impact, encrypted config backup, troubleshooting, 1.0.1 changes, known limitations, build, license and privacy |
| [docs/architecture.md](docs/architecture.md) | Single-module architecture and the two data flows, with source references |
| [docs/decisions.md](docs/decisions.md) | Release-scope decisions, temporary defaults and open maintainer items |
| [docs/releasing.md](docs/releasing.md) | Version, signing and GitHub Releases draft procedure |
| [docs/oauth-client-id.md](docs/oauth-client-id.md) | Why the app uses a user-supplied Entra Client ID |
| [docs/attachment-match-contract.md](docs/attachment-match-contract.md) | Remote/local PDF name-matching rules |
| [docs/clear-all-inventory.md](docs/clear-all-inventory.md) | What "clear all data" deletes and what it leaves |
| [docs/onboarding-test-plan.md](docs/onboarding-test-plan.md) | Clean-install test script (not executed) |
| [docs/screenshots/README.md](docs/screenshots/README.md) | Screenshot capture plan; no images captured yet |
| [PRIVACY.md](PRIVACY.md) | Privacy policy (document version 1.0.2; local text, no public URL) |
| [SECURITY.md](SECURITY.md) | Vulnerability reporting and support scope |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Contribution rules and security constraints |
| [CHANGELOG.md](CHANGELOG.md) | User-visible changes and release-preview status |

---

## 9. Known limitations

- **No device verification.** Foldable layouts, OAuth browser hand-back, SAF grants, Keystore behaviour and `PdfRenderer` output have not been recorded on a real device or emulator in this repository. The three instrumented test classes have never been executed either.
- **No screenshots.** The capture checklist exists; the images do not.
- **OneDrive onboarding requires an Azure registration.** A public Client ID is deferred, so each user must create their own Entra app.
- **No formal release certificate.** The repository ships no keystore. `assembleRelease` produces a signed APK only when a maintainer-supplied `keystore.properties` is present locally; rehearsal or debug certificates must not be distributed. With the Docker build entry point a keystore outside the repository is not visible to the build, so no locally signed release APK can be produced that way yet (§7).
- **Privacy policy has no public URL.** The policy text (document version 1.0.2, effective 2026-12-07) is packaged and readable offline from the settings screen (the **Privacy policy** card; **View full privacy notice**). The text is Chinese-only. It is not legal advice, and its final wording, a public URL and the contact details are still subject to maintainer confirmation (H-03).
- **License is not final; the name is kept.** Apache-2.0 is the current draft. On 2026-12-06 the maintainer decided to keep the app name and not to ask the trademark owner for permission (H-02 in `docs/decisions.md`).
- **Updates are checked, not installed.** **Check for updates** reads the newest stable GitHub release; it needs a public repository and a stable release to report anything (until then it says that nothing has been published). Drafts and pre-releases are never offered. Each tap uses one request of GitHub's anonymous quota (60 per hour per IP); nothing is checked automatically. Downloading and installing inside the app is not implemented: it would need the *install unknown apps* permission and is left until the signing key and the first release exist. The card itself has not been seen on a device.

---

## 10. License and trademarks

The repository contains the Apache License 2.0 text in [LICENSE](LICENSE). Final licensing, copyright ownership and third-party notices remain subject to maintainer confirmation (H-01 in `docs/decisions.md`); do not treat this file as a grant of rights beyond that text.

**Zotero is a registered trademark of the Corporation for Digital Scholarship.** This project is an unofficial client developed by a third party. It is not affiliated with, endorsed by, or sponsored by the Zotero project or the Corporation for Digital Scholarship, nor by Microsoft. All product names and trademarks belong to their respective owners. The app name `Zotero Reader` and the package name `io.github.lionelsy.zoteroreader` are kept: on 2026-12-06 the maintainer decided not to rename the app and not to ask the trademark owner for written permission (H-02 in `docs/decisions.md`).
