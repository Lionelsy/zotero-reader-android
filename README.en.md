[简体中文](README.md) | English

# Zotero Reader

Browse your Zotero library, notes, and PDFs on an Android phone in read-only mode.

Zotero Reader is an unofficial, read-only Zotero client: it syncs bibliographic data, notes, and annotations from a personal Zotero library, and reads PDFs on demand from OneDrive or a local folder on the phone. The app has no server or account system of its own; requests go directly to Zotero, Microsoft, and GitHub, and you authenticate with your own Zotero API key and a self-registered Azure app.

> **Status:** Current version `1.3.0`. Signed APKs are distributed through GitHub Releases, or you can build from source.

![Expanded three-pane view: collections and tags on the left, the item list in the middle, the selected item's details on the right](docs/screenshots/library-en.png)

## Features

- Read-only sync of a personal Zotero library: items, multi-level collections and tags, HTML notes, and PDF annotations; day-to-day sync fetches only changes.
- Abstracts, notes, and annotations can be read offline; PDFs already cached also open without a network connection.
- PDFs on demand: a personal OneDrive account (read-only), or a `Zotero/storage` copy already on the phone; original files are never modified or deleted.
- Built-in PDF reader: zoom, two-page spread, four paper tints (Original white / Warm paper / Soft gray / Night), keep screen on, double-tap smart fit, and page memory; a "Continue reading" card at the top of the item list returns to the last PDF and page read. When an item has exactly one bilingual PDF (file name containing `_zh-CN_dual`, or tagged `BabelDOC_translated`) and exactly one ordinary PDF, and neither file name looks like supplementary material, you can switch between the two with one tap while preserving the reading position as far as possible. You can also designate the original and translation by hand from the PDF menu in the detail page; a manual pair takes precedence over the file-name rule.
- An in-app PDF download queue with one merged progress notification shared by single, batch, translation, and collection downloads; the cache limit can be set to 500MB, 1GB, 2GB (default), 5GB, or unlimited, the least recently opened PDFs are evicted first, and an Android 15 system-timeout stop keeps already committed cache files.
- Batch download translated PDFs: long-press an item or use the top-bar action to enter multi-select, sharing one docked bottom confirmation card with collection prefetch; temporarily switch between "Translations only / Original if untranslated / All PDFs" and "Single-column first / Dual-language first / Both", defaulting to translations only and single-column first. Evidence priority is a manual pair > `BabelDOC_translated` tag > strict file-name markers; papers without a translation, ambiguous candidates, and already-offline files are skipped.
- Optional "Incremental sync on return" (off by default): tries one incremental sync only when you open or return to the app and more than 6 hours have passed since the last successful sync; it never requests a full sync, backs off on failures, adds no network permission, and never runs as a scheduled background job.
- Adapts to one, two, or three columns on foldables and tablets; when reading a PDF, you can view notes and annotations side by side in a split view.
- Views include All items, Unread, Recently read, Cached offline, and All notes; item search covers titles, authors, abstracts, tags, and note text, matches any author, and requires every word you type; except in All items and All notes, search is limited to the current view by default, and one tap searches the whole library.
- Configuration backup: export the Zotero key, OneDrive sign-in, and reading preferences to a password-encrypted `.zoterood` file, and import it after reinstalling or changing phones; optionally include local reading progress (read marks and last read times, PDF pages and total pages, and collapsed or pinned groups). After import, collapsed and pinned group state is merged with the local state immediately, read marks and pages fill only items and attachments that have no local progress, and rows the library has not synced yet are filled in after a successful sync.
- The UI follows the system language by default and displays in Chinese or English; on Android 13 and later you can choose the app language separately in Settings (follow system, Simplified Chinese, or English); the privacy policy and open-source licenses can be viewed offline.

## Screenshots

| Reader: PDF with annotations side by side | Search across titles, authors, tags, and note text |
| :---: | :---: |
| ![The reader shows the PDF on the left and this item's annotations on the right](docs/screenshots/reader-en.png) | ![The result list for the search "learning"](docs/screenshots/search-en.png) |

| Phone: item list | Phone: PDF reading | First launch |
| :---: | :---: | :---: |
| ![The single-column item list on a phone](docs/screenshots/phone-library-en.png) | ![Reading a PDF on a phone](docs/screenshots/phone-reader-en.png) | ![The three-path guide on first launch](docs/screenshots/onboarding-en.png) |

The screenshots were taken on an Android emulator with a sample library of public papers.

## Download and installation

- Download `zotero-reader-<version>.apk` from [GitHub Releases](https://github.com/Lionelsy/zotero-reader-android/releases) (you can verify the file against `SHA256SUMS.txt` on the same page), or build it yourself following "Build from source" below.
- System requirements: Android 8.0 (API 26) or later.

## Setup paths

All three paths share the Zotero library configuration; a local folder or OneDrive only decides where PDFs are read from and does not replace library sync.

| What you want to read | What you need to do | Extra preparation |
| :--- | :--- | :--- |
| Abstracts, notes, annotations | **A (required)** | A read-only Zotero API key |
| PDFs already on your phone | **A + B (optional)** | A local copy of `Zotero/storage` |
| PDFs in OneDrive | **A + C (optional)** | A self-registered Azure app with its Client ID entered |

### A. Zotero library and notes (required)

1. Install and open the app. On the first-run card, tap **Paste API key**; you can also open **Settings → Zotero library** from the sidebar.
2. Open <https://www.zotero.org/settings/keys/new> and fill in the description (anything works).
    - For a personal library, select only **`Allow library access`** and **`Allow notes access`**.
    - **Do not select `Allow write access`**; leave Default Group Permissions at `None`.
    - Click **Save Key**, then copy the key, which is shown only once.
3. Return to the app, paste the key, and tap **Verify and save**. Once you see "Verified read-only Zotero API key", tap **Sync now**.
4. The first sync pulls the whole library: N in the progress display is the total count of papers, attachments, notes, and annotations, not the number of papers. A foreground service runs and shows progress during sync; on Android 13 and later, if notifications are not allowed, the notification shade does not show progress, but sync continues normally. By design, the app can run in the background; if sync is interrupted, everything already saved and the point sync had reached are kept, and tapping sync again resumes from there.

After sync completes, abstracts, notes, and annotations can be read offline; PDFs have not been downloaded yet, so continue with B or C.

### B. PDFs already on your phone (local folder, optional)

1. Copy the `storage` folder from your Zotero data directory to your phone (FolderSync, Syncthing, or USB all work). The structure must be `storage/<attachmentKey>/<filename>.pdf`; `<attachmentKey>` is the 8-character key of the Zotero attachment.
2. Open the **Settings → OneDrive (PDF cloud storage)** card. This card manages both OneDrive and the local folder; scroll to the bottom of the card, tap the **Local PDF folder (optional) · status** row, then tap **Choose folder**.
3. Select the `storage` directory itself, not its parent `Zotero` and not a single `<attachmentKey>` subdirectory.
4. Open an item that has a PDF. The app copies the file into its app-private cache before reading it; the original file is read-only and is never modified or deleted. This copy counts toward the cache and is subject to eviction when the cache limit is reached.

### C. PDFs in OneDrive (optional)

Prerequisites: a personal Microsoft account; work or school accounts will fail to sign in. You need to register an Azure app once (usually 5–10 minutes); signing in afterwards takes about 1 minute.

1. Sign in to <https://portal.azure.com/> with a personal Microsoft account and go to **Microsoft Entra ID → App registrations → New registration**.
2. The name can be anything; for **Supported account types**, choose **Personal Microsoft accounts only**.
3. Under **Redirect URI**, choose the **Public client/native (mobile & desktop)** platform, enter exactly `zoterood://oauth/callback`, then click **Register**.
4. On the **Overview** page, copy the **Application (client) ID**. Do not create a client secret.
5. Back in the app, open **Settings → OneDrive (PDF cloud storage)**: paste the Client ID; **PDF folder in OneDrive** defaults to `Zotero/storage`, so change it if your layout differs; tap **Sign in to OneDrive**, sign in through the system browser, and consent to read-only access. On success, the card shows the connected account.
6. If the browser does not return to the app automatically: in the waiting panel, tap **Switch browser** and choose Chrome or Edge; or copy the entire URL from the address bar that starts with `zoterood://oauth/callback` and contains both `code=` and `state=`, expand **The browser didn't return to the app after sign-in?**, paste it, and tap **Complete sign-in**. The sign-in session lasts only 10 minutes, and this URL contains a one-time authorization code, so do not send it to anyone.

Path rule: the app first looks up the exact path `<OneDrive root>/<attachmentKey>/<filename>`; if the file name does not match, it accepts only a PDF that uniquely matches the Zotero file name. If several similar files exist, it reports "Attachment match failed" rather than picking one arbitrarily.

## Privacy and permissions

- There is no server of its own, and no ads, analytics, or third-party crash reporting; library data moves only between the phone, Zotero, and OneDrive.
- It sends only `GET` requests to Zotero and never creates, modifies, or deletes items, notes, annotations, or attachment records.
- For OneDrive, the app requests only two data-read scopes (`Files.Read`, `User.Read`) and `offline_access` to stay signed in; on the service side, `Files.Read` covers the entire personal OneDrive, while the app code accesses only the path you configure.
- The app declares only the internet, foreground-service, and notification permissions; a local folder is authorized through the system file picker, and no storage permission is requested.
- The Zotero API key and OneDrive tokens are encrypted with the Android Keystore; the local library and PDF cache have no app-layer encryption and rely on the Android app sandbox.
- The app sends one request without credentials to GitHub only when you tap **Check for updates** in Settings.

See [PRIVACY.md](PRIVACY.md) for details; the document is currently in Chinese.

## Known limitations

- Only personal Zotero libraries are synced; group libraries are out of scope for this version.
- OneDrive supports personal Microsoft accounts only, and there is no built-in public Client ID: every user must register their own Azure app, and work or school accounts will fail to sign in.
- There is no scheduled background sync, boot start, or system-scheduled job; sync, sign-in, and downloads are started by you in the app (the optional "Incremental sync on return" is off by default and only runs incrementally when you return). The first sync of a large library and a full re-fetch may take several minutes.
- On Microsoft's side, the OneDrive `Files.Read` permission covers the entire personal OneDrive and cannot be limited to a single subfolder.
- The local library and PDF cache have no app-layer encryption; on a rooted device or one with an unlocked bootloader, programs with root access may be able to read these files.
- The built-in reader cannot decrypt password-protected PDFs; open them in an external reader.
- Notes larger than about 1 MB are truncated at the end, or have their embedded images removed, and a notice is inserted into the note.
- **Check for updates** only reads existing stable Releases on GitHub; the app does not download or install updates.

## Frequently asked questions

| Question | Short answer |
| :--- | :--- |
| Why can't I open a PDF after syncing? | You haven't set up a local folder (B) or OneDrive (C) yet; item details and notes are unaffected. |
| OneDrive says it can't find this PDF? | The attachment hasn't been uploaded to OneDrive from your computer yet, or the root path is wrong; check `Zotero/storage/<attachmentKey>/<filename>`. |
| It says "Attachment match failed"? | The same attachment folder contains several similar files, or the file name doesn't match the Zotero record; keep only one file, or rename it to match the Zotero file name. |
| Does the app say the local folder's access is no longer valid? | Re-select `storage` in Settings; while the grant is invalid, only already cached copies are used, and the app does not switch to downloading from OneDrive on its own. |
| Is the PDF password-protected? | The built-in reader does not decrypt it; use **Open with external reader** in the attachment menu. |
| Sync stays stuck on retry? | Wait for the automatic backoff to finish, and do not tap sync repeatedly; check that the network is reachable and the key has not been revoked. |
| How do I keep my configuration when reinstalling or changing phones? | Export a configuration backup first (select **Include local reading progress** to carry reading progress too), then import it in the new installation with the same Zotero account; the library and PDFs must be synced and downloaded again. Collapsed and pinned group state is merged with the local state immediately after import, read marks and pages fill only items and attachments that have no local progress, and rows the library has not synced yet are filled in after a successful sync. |
| Can I change the UI language? | Yes. On Android 13 and later, choose Follow system, Simplified Chinese, or English under **Settings → Reading, cache, and security → App language**. On Android 12 and earlier the row is unavailable and the UI follows the system language. |

For how sync, cache, batch downloads, backup, and uninstall affect your data, see the [user guide](docs/guide.en.md).

## Build from source

You need JDK 17 and Android SDK 35, or you can build with Docker alone by running `bash docker-build.sh`; the debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. For the full environment, test, and artifact details, see [CONTRIBUTING.md](CONTRIBUTING.md) (currently in Chinese).

## Trademark and non-affiliation

The license text is in [LICENSE](LICENSE); third-party attributions are in [NOTICE](NOTICE). Zotero is a registered trademark of the Corporation for Digital Scholarship. This project is a third-party unofficial client and is not affiliated with, sponsored by, or endorsed by the Zotero project, the Corporation for Digital Scholarship, or Microsoft. OneDrive, Microsoft, and other names belong to their respective owners.

## Documentation

Except for the user guide, these documents are currently in Chinese.

- [User guide](docs/guide.en.md)
- [Architecture](docs/architecture.md)
- [Design decisions](docs/decisions.md)
- [Release process](docs/releasing.md)
- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md)
- [Changelog](CHANGELOG.md)
