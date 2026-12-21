# Zotero Reader User Guide

This guide is for people who have installed Zotero Reader and plan to read with it over the long term. It does not explain how the project is implemented; it answers the practical questions that come up in use: how sync works, where PDFs are stored, what is lost when you uninstall or change phones, how to carry your configuration over, and what happens when you change Zotero accounts. For first-time setup, see "Setup paths" in the [README](../README.en.md).

## How sync works

### Day-to-day sync pulls only changes

When you tap **Sync now**, the app fetches only collections, items, attachments, notes, and annotations that changed since the last successful sync; unchanged content is not fetched again. Sync itself does not download PDFs; a PDF is fetched only when you open an item, explicitly cache a collection for offline use, or batch download translations.

The first sync is a full sync: N in the progress display is the total number of Zotero objects (papers, attachments, notes, and annotations), not the number of papers. A large library may take several minutes. Sync does not depend on the screen you have open, and a foreground service runs and shows progress during it. On Android 13 and later, if notifications are not allowed in system settings, the notification shade does not show progress, but sync continues normally. By design, the app can keep working when you switch to another app, but it is safest to stay in the foreground during the first sync of a large library.

Settings offers an off-by-default **Incremental sync on return**. When enabled, it tries one incremental sync only when you open or return to the app and more than 6 hours have passed since the last successful sync; the first sync still needs a manual run, a pending full re-fetch is never started automatically, and failures back off starting at 30 minutes. There is no scheduled background sync, boot start, or system-scheduled job, and no network-state permission is requested.

### Failures do not lose progress

Each batch of changes is saved on your phone before sync moves on, and sync never moves backward. Whether the network drops, the server returns an error, requests are rate-limited, or the process is killed mid-sync, everything already saved and sync's progress are kept. The failure reason appears in the error strip at the top of the list, in the sidebar, and in Settings.

**Retry** on the error strip runs the failed operation again: an incremental sync continues from where it stopped, while a failed full re-fetch starts over from the beginning. Saved batches are not lost by retrying.

### Re-fetching everything

Use this only when items are missing or the data is clearly wrong. **Re-fetch everything** in Settings goes through collections, items, and deletion records again from the beginning and refreshes the local library data. It fetches metadata only, does not re-download PDFs, and may take several minutes. It does not reset where sync has reached; after it finishes, the next **Sync now** is still incremental.

If a re-fetch fails, **Retry reruns it from the beginning**, not from the failure point; the failure message says so as well. While a re-fetch is unfinished, ordinary sync can still fetch only changes and is never blocked, but the error strip keeps the reminder that the re-fetch has not finished. Any sync failure during this period is reported as a failure of this re-fetch, and **Retry** always reruns the full re-fetch.

To abandon the re-fetch, tap **Discard re-fetch** on the error strip: the reminder is cleared, and content already saved stays on your phone. If you need to finish the re-fetch later, use **Re-fetch everything** in Settings again. If the process is killed and you reopen the app, **Retry** still reruns the full re-fetch from the beginning as long as the re-fetch has not been discarded.

### Rate limiting, backoff, and retry

When Zotero asks the app to wait through `Retry-After` or `Backoff`, the app backs off and retries automatically, and the progress bar shows "Retrying (attempt N); resuming in M seconds…". If the server-requested cooldown exceeds 60 seconds, the app reports an error instead of silently shortening the wait. Do not tap sync repeatedly or kill the process; wait for the cooldown to end and try again.

## Where PDFs come from and how the cache is counted

There are two sources for PDFs; you can configure one or both:

- **OneDrive**: the app looks up files by attachment key under the root path you configure (default `Zotero/storage`), and downloads them on demand.
- **Local folder**: grant access to the `Zotero/storage` directory on your phone through the system file picker; when you open a PDF, the app copies it from the local folder first, using no mobile data.

| Source | File the app opens | Counts toward the cache |
| :--- | :--- | :--- |
| OneDrive | A copy in the app-private cache | Yes |
| Local folder (system file picker) | A copy in the app-private cache (copied from the original) | Yes; the original is untouched |
| External reader (file not in the cache directory) | A temporary preview copy in the app-private cache | Yes |

- There are five cache limits: `500MB`, `1GB`, `2GB` (default), `5GB`, and `unlimited`. When the limit is exceeded, the app first removes leftover files in the cache that have no record, then deletes cached PDFs, starting with the least recently opened one; a PDF just downloaded or copied is not deleted by that cleanup.
- Opening a PDF, completing a download, and completing a local copy all update the "last opened" time. OneDrive downloads and local copies write to a temporary file first and replace the final file only on success, so a partial file is never treated as a complete PDF. If the process is killed mid-transfer, leftover temporary files are cleaned up at the next launch or when you view the cache usage; only old temporary files in `pdf_cache` whose attachment has no download or copy in progress are removed.
- **Clear offline cache** deletes only PDFs in the app cache (including temporary copies for external readers) and updates attachments so they no longer show as cached. Bibliographic data, notes, annotations, reading progress, credentials, and local folder access are all kept.
- **Cached offline** counts PDFs in the app cache. Copies made from a local folder are already in the cache, so they also appear in this view; the original files in `storage` are not counted in the app cache and are not deleted by **Clear offline cache**.
- If local folder access becomes invalid or the folder is moved, opening a PDF uses only copies already in the cache; with no cached copy, the app asks you to re-select the folder and does not switch to OneDrive automatically. When OneDrive is signed in, **Re-download** in the attachment menu accesses OneDrive; when only a local folder is configured, it re-reads only the local folder.
- The app first looks for the exact path `<root>/<attachmentKey>/<filename>` in OneDrive; if that is not found, it lists only the `<root>/<attachmentKey>` level, ignores hidden, temporary, and empty files, and accepts only a PDF that uniquely matches the Zotero file name. If several similar files exist, it reports "Attachment match failed" rather than picking one arbitrarily. The safest approach is to keep the file names in OneDrive identical to the Zotero attachment file names.

## What uninstall, upgrade, or clearing data loses

| Operation | Library / notes / annotations | Reading progress (read status, page) | Offline PDFs | Credentials / folder access |
| :--- | :--- | :--- | :--- | :--- |
| In-place upgrade with the same signature | Kept | Kept | Kept | Kept |
| Overwrite install with a different signature | Install fails; after manual uninstall the library and notes are lost (they can be synced again) | Lost; a backup exported before uninstalling that includes reading progress can restore it (see below) | Lost | Export a Configuration backup before uninstalling to restore the key, sign-in, and preferences; the local folder must be authorized again |
| Uninstall the app | Deleted | Deleted; only a backup exported before uninstalling that includes reading progress can restore it (see below) | Deleted | Deleted; original files in `storage` are kept |
| Settings **Clear all data** | Deleted | Deleted; collapsed and pinned groups are kept, and other progress can be restored only by a backup exported before clearing that includes reading progress (see below) | Deleted | Deleted; reading preferences are kept, but the list sort returns to the default |
| Settings **Clear offline cache** | Kept | Kept | Deleted | Kept |

- **An in-place upgrade** requires the same package name, the same signing certificate, and a version that is not lower. When these are met, Android keeps the app-private data, and local fields such as reading progress are not cleared.
- A different signature cannot be installed over the existing app: the system reports an install failure. First export a **Configuration backup** in Settings, then uninstall the old package, install the new one, and import the backup. Exporting before uninstalling restores the key, OneDrive sign-in, and reading preferences; if **Include local reading progress** was selected, reading progress is also restored after importing: collapsed and pinned groups are merged immediately, rows the library already has are filled in, and the rest are filled in after the library syncs. The library and downloaded PDFs still need to be synced or downloaded again.
- **Uninstalling deletes the app-private directory**: the local library (including notes and annotations), PDF cache, encrypted key and OneDrive tokens, and local folder access are all deleted; the JSON file that stages imported reading progress is deleted with them. Original files in the `storage` directory, the Zotero cloud library, and OneDrive files are unaffected.
- **There is no cloud backup**: the app disables Android cloud backup and device transfer, so local reading progress cannot be recovered from a system backup after uninstalling or changing phones. The only thing you can carry over is a configuration backup exported manually from Settings; reading progress comes back only if the backup was exported with **Include local reading progress** and imported with the same Zotero account that made it: collapsed and pinned groups are merged immediately, and rows the library does not have yet are filled in after the library syncs. Otherwise it still cannot be recovered.
- **Clear all data** deletes credentials, the OneDrive Client ID (Azure app ID) and path, local folder access, the local library, downloaded PDFs, and the file that stages imported reading progress, but keeps reading preferences such as the cache limit, night inversion, and screenshot protection, collapsed and pinned groups, as well as the crash diagnostic record `last_crash.txt`. The list sort choice is not kept: it returns to the default **Recently added**. Clearing runs in the background; if the process is killed and the operation is interrupted, the next launch finishes it and notifies you. If a step fails or is aborted, the app lists the steps that did not finish but does not retry them automatically at the next launch. A backup exported before clearing with reading progress included can restore read marks and pages after it is imported with the same Zotero account: the group state was kept anyway, and rows the library does not have yet are filled in after the library syncs; without such a backup, read marks and pages are still lost. To delete the crash diagnostic record, use **Clear** on the **Recent crash diagnostics** card in Settings, or clear the app's storage in system settings.
- **If an install fails, read the message first**: do not uninstall immediately when the signature does not match or the version is lower; export a configuration backup first, then decide whether to uninstall or switch packages.

## Configuration backup (reinstall / new device)

Open **Settings → Configuration backup (reinstall / new device)**. It backs up the configuration that a re-sync cannot recover, optionally with local reading progress; it is not a full data export.

| Item | Contents |
| :--- | :--- |
| Included | Zotero API key, userId / username, read-only verification result; OneDrive Client ID, cloud path, sign-in refresh token, account email / display name; reading preferences (cache limit, automatic tags, night inversion, screenshot protection); with **Include local reading progress** selected, also read marks and last read times, each PDF's last read page and total pages, and collapsed / pinned group keys |
| Not included | Library, notes, annotations, downloaded PDFs, local folder (SAF) access; reading progress as well when the option is not selected |
| Format | A password-encrypted `.zoterood` file; currently format version 2, and version 1 backups are still accepted; whether it can be opened depends on the password |
| Password | At least 12 characters, entered twice when exporting; can't be all spaces or one repeated character; older backups still import with their original password; not stored, and cannot be recovered if forgotten |
| Saved to | The system file picker, at a location you choose; the app never uploads it automatically |

In the backup, **automatic tags** are the keywords Zotero extracts from items, shown in the sidebar; **Screenshot protection**, when enabled, blocks screenshots and screen recording. Both are in **Reading, cache, and security** in Settings.

- **Export**: enter and confirm a password (at least 12 characters, can't be all spaces or one repeated character; the dialog shows a strength hint), then choose where to save the file. **Include local reading progress** is selected by default; the progress holds only item and attachment keys, pages and total pages, read marks and timestamps, and collapsed / pinned group keys, with no titles, notes, or PDF content. Where the file is saved is up to you in the system picker, so saving it to a cloud drive takes that progress off the device too. If you clear the option, the backup carries the same information as before, with format version 2. A backup larger than 1 MB is not written; clear the progress option and try again. The file contains long-lived credentials (the Zotero key and OneDrive refresh token): anyone who obtains the file and knows the password can use the key to access your library and can view the files in your OneDrive with read-only access. Use a strong password that you use only here, and keep the file and the password separate.
- **Import**: select a backup file and enter the same password; this replaces the current Zotero key, OneDrive sign-in, and reading preferences. Older backups exported with an 8-character password still import.
    - If the backup belongs to the same Zotero account as the current one (or this device has no key yet), the local library, read statuses, reading positions, and downloaded PDFs are kept; only when the backup's cache limit is smaller are PDFs over the limit evicted automatically. If the backup carries reading progress, collapsed and pinned groups are unioned with the local state immediately, and read marks and pages are written only into items and attachments that have no local progress; existing local progress is not overwritten.
    - If the backup belongs to another Zotero account, a dialog explains this after decryption; only after you confirm does the app clear the previous account's local library, read statuses, reading positions, and downloaded PDFs, then import. The previous account's read statuses and reading positions are not carried into the new account; progress in the backup belongs to the account that made it and is restored by the rules above. If you cancel, nothing changes.
    - Rows the library has not synced yet cannot take their progress immediately; it waits in the app's private directory and is filled in after one successful sync. Progress comes back only if it was included at export and the backup is imported into the same Zotero account.
    - A version 1 backup carries no reading progress and imports exactly as before.
- A restored OneDrive sign-in takes effect immediately, without restarting the app; local folder access must be selected again in the system picker.
- While an import or export is running, a screen rebuilt because the app language, dark mode or font size changed does not cancel it: the task continues in the background, no other import or export can be started until it has ended, and a successful import reports its result as usual. This does not apply when the system kills the process or **Clear all data** starts.
- A wrong password or corrupted ciphertext produces "The password is wrong or the backup file is corrupted"; a file that is not a backup from this app, is incomplete, or has an invalid header produces a different message.
- A normal overwrite install with the same signature does not require a backup; you need to restore from one only after uninstalling, installing with a different signature, or using **Clear all data**.

## What happens when you change Zotero accounts

- When you verify a new key in Settings, if it belongs to a different Zotero user, the app does not save it right away; it first explains the consequences in a dialog: the previous account's local library, read statuses, reading positions, and downloaded PDFs on this device will be cleared. It saves the new key only after you confirm, and the next **Sync now** then runs a full sync for the new account.
- The previous account's read statuses and reading positions are not carried into the new account; items, notes, annotations, and PDFs can be synced and downloaded again for the new account. Progress in a backup follows only the Zotero account that made it: if a backup with progress was exported before switching, import it with the original account and the progress is restored (groups immediately, rows that already exist immediately, and rows the library has not synced yet are filled in after the library syncs); without such a backup, read statuses and reading positions cannot be recovered after clearing.
- If you cancel, the new key is not saved, and the existing configuration and local data are unchanged.
- You cannot change the key while a sync is in progress.
- Importing another account's configuration backup works the same way: the app asks for confirmation first and clears the previous account's local data only after you confirm; for the same account, or if this device has no key yet, there is no confirmation and nothing is cleared.

## What data is on the device and what is in the cloud

- Zotero's cloud stores items, collections, tags, notes, and annotations; the app syncs a read-only copy to the phone, and all edits are still made in Zotero.
- The app does not download PDF files from Zotero; PDFs are read from OneDrive or a local folder only, and once fetched they are placed in the app-private cache. OneDrive files and original files in `storage` are never modified.
- Read statuses, the last page read, and the last opened time are normally stored only on this device. Zotero has no such fields; uninstalling, changing Zotero accounts, or using **Clear all data** deletes them. Read statuses and pages can be restored from a backup exported before clearing with reading progress included, imported with the same Zotero account: rows that already exist are written immediately, and rows the library does not have yet are filled in after the library syncs; the last opened time is not in the backup and is not restored.
- The Zotero API key is sent only to Zotero as an authorization header; OneDrive access and refresh tokens are sent only to Microsoft's sign-in service and Graph; the local library is never uploaded. Reading progress is written into a configuration backup only when you export one, into the file you choose to save; the app never uploads it automatically.
- When signing in to or refreshing OneDrive, the app checks the authorization scopes Microsoft returns; if they go beyond `Files.Read`, `User.Read`, and `offline_access`, it neither saves nor uses that token set, and it asks you to revoke the authorization on your Microsoft account's "Apps and services" page and sign in again.
- A configuration backup carries credentials and reading preferences; with **Include local reading progress** it also carries read marks and last read times, pages and total pages, and collapsed / pinned group state (identifiers, numbers, and booleans only), but never the library, notes, annotations, or PDFs. The library and PDFs must be synced or downloaded again.

## App language

- The **Reading, cache, and security** card in Settings has **App language**, with **Follow system**, **Chinese (Simplified)**, and **English**. The UI switches immediately; you do not need to restart the app yourself.
- This requires Android 13 or later: the choice is stored in the system's per-app language setting, and it also appears on the app's page in system Settings. On Android 12 and earlier the row is unavailable and explains that Android 13 is required; the UI then follows the system language.
- The system stores the choice; the app does not write it to its preferences or into a configuration backup.
- When the system language is another language, the UI falls back to Chinese.

## Theme

- The **Reading, cache, and security** card in Settings has **Theme**, with **Follow system**, **Light**, and **Dark**; the default is **Follow system**. The choice applies immediately: the main screens, Settings, notes, and the status and navigation bar icons switch together, and it is kept after you restart the app. Choosing **Cancel** in the dialog leaves the current theme unchanged.
- **Light** and **Dark** keep the matching palette regardless of the system setting; **Follow system** updates when the system switches between light and dark mode, and your reading position is kept.
- The theme choice is stored in the app's ordinary preferences and is not written into a configuration backup; **Clear all data** keeps it.
- **Night inversion in the built-in PDF reader** is a separate switch and does not follow the app theme: while the reader is open, the status and navigation bars follow night inversion, and leaving the reader restores the current app theme's appearance. Notes in the PDF split pane follow the reader's night inversion, while the full-screen note reader follows the app theme.

## Lists and sorting

- The item list can be sorted by **Recently added**, **Publication year**, or **Title A–Z**. The choice is saved and still applies after you restart the app. With **Title A–Z**, Chinese titles come first in pinyin order, followed by Latin titles.
- **Recently read** is ordered by when you last read each item, and sorting cannot change that order; without a search term, this view does not show a sort option. Once you enter a search term, the search results can be sorted as usual.

## Search

The search box sits above the list and searches as you type; the search key on the keyboard dismisses the keyboard.

- **Several words**: separate words with spaces. Every word must match; they do not have to be next to each other. In item search, the words can be spread across the title, author, abstract, tags, and note text; in note search, across the note body, note title, and parent item title.
- **By author**: item search matches any author, not only the one shown in the list summary. When every word of the query falls in the name of an author the summary does not show (for example the second or third of three or more), the result says "Matched: <name>".
- **Scope**: in Unread, Recently read, Cached offline, a collection (including its subcollections), or a tag, only hits that also belong to the current view are shown; the sort choice still applies. All items searches the whole library, and All notes searches all notes.
- In any view other than All items, searching shows the scope in the filter bar and offers **Search whole library**: it switches to All items and keeps the term. This applies once; switching to another view afterwards searches only that view.

## Opening and reading PDFs

- The first time you open a given PDF, the app downloads it from OneDrive or copies it from the local folder; after that it prefers the cache. Cached files also open without a network connection. Collection offline caching also fetches files in advance, so you do not need to open each one.
- Several PDFs can download at once: up to 3 in parallel, and the rest queue (the card says "Queued behind other downloads"); a queued download can still be cancelled. Opening another PDF, closing the reader, or switching attachments in the reader never interrupts a download in progress. When a download finishes, only the PDF you asked for last opens by itself; the others quietly become "Available offline" and open on demand. Tapping a PDF that is still downloading (including an annotation's "Locate") never restarts the download; it only makes that PDF open at that page once it is there. To stop one download, use "Cancel" on its card or overlay.
- When you open an item's PDF in the built-in reader with no checked cache copy available, and the copy in the local folder does not match the checksum Zotero recorded, the app does not open it directly. A dialog explains that the file may not be the version saved in Zotero: **Open anyway** opens a temporary copy in the app's private cache, leaving the original untouched; that copy does not count toward the cache and does not appear in **Cached offline**, and the file is checked again the next time you open it. **Download from OneDrive instead** appears only when OneDrive is signed in and first tries to fetch the PDF from OneDrive again, falling back to a readable local folder only when OneDrive is unavailable; when the download succeeds the PDF opens directly, failures still show the reload-failure message, and cancelling the dialog or the download opens nothing. **Cancel** changes nothing. Opening with an external reader or switching PDFs inside the reader does not show this dialog and still falls back to the checked cache or OneDrive in the previous order; collection offline caching does not show this dialog either and behaves as before.
- When an item has multiple PDFs, the detail page and the reader list the file names line by line, along with statuses such as "Current", "Downloading", "Download failed", "Available offline", and "Last read page N", and you choose; the app does not guess "the first one" by default.
- When there is no manual pair, the reader decides from file names: only when an item, after ignoring PDFs whose file names look like supplementary material, has exactly one bilingual PDF (file name containing `_zh-CN_dual`, or tagged `BabelDOC_translated`) and exactly one ordinary PDF does the reader show the **Bilingual** switch, which lets you switch between the two PDFs while preserving the current reading position as far as possible; if you switch before the page count is known, the target PDF opens at its own last read page. A PDF is never chosen as either side of a pair, and does not take the ordinary-PDF slot, when its file name contains a standalone `SI`, `mmc`, `supplement`, `supplements`, `supplemental`, `supplementary`, `appendix`, or `appendices` token, the adjacent words `supporting information`, or the Chinese marker `补充材料`; with those files excluded, two ordinary PDFs, more than one bilingual copy, or one of the two missing still hides the switch. A manual pair takes precedence over all of this.
- A password-protected PDF cannot be opened in the built-in reader; use **Open with external reader** in the attachment menu. If a PDF is corrupted or was downloaded incompletely, tap **Re-download**.
- The reader supports zoom, two-page spread, night inversion, and page memory; in a sufficiently wide window, you can put notes and annotations in a split view next to the PDF. The reading position is preserved when the system dark mode, font size, or language changes.
- **Mark as read** on the detail page only changes the local read status and is not written back to Zotero; the **Unread**, **Recently read**, and **Cached offline** views are all based on these local records.

### Pairing a bilingual PDF by hand

When the file-name rule does not apply (for example the translation's file name has no `_zh-CN_dual`, or the item contains other PDFs), you can designate which two files are the original and the translation:

1. Open the item's detail page, open the menu of one PDF card under **PDF**, and choose **Set as bilingual pair original**.
2. In the other PDF's menu, choose **Set as bilingual pair translation**. The pair takes effect once both sides are set; with only one side set it does not apply yet, and filename-based detection stays in charge. The same PDF cannot be both sides.
3. The PDF cards on the detail page and the reader's PDF list label them **Original** and **Bilingual translation**. Switching between the two (with the **Bilingual** switch or from the PDF list) moves the page; choosing any other PDF opens it at its own last read page.
4. To cancel, choose **Clear bilingual pair** in either PDF's menu on the detail page; filename-based detection applies again.

The manual pair is stored only on this device and takes precedence over the file-name rule. If either side is deleted or moved out, the pair stops applying and detection falls back to file names. Changing Zotero accounts or using **Clear all data** clears the manual pair too.

## Reading notes

Notes can be read on the item detail page, in the PDF split view, and in **All notes**; they can also be opened in the full-screen reader. The expanded preview on the item detail page shows plain text only; the rich layout and available inline images appear only in the full-screen note reader or in the note body expanded in the PDF split view.

- Inline images referenced by `data-attachment-key` (attachment images) appear only when the file is already available locally: the app reads only your configured local folder (an ordinary directory read in place, or a SAF-authorized folder streamed read-only) or image copies already present in the app-private cache `files/pdf_cache/`. It never downloads, uploads, or syncs anything from OneDrive, Zotero, or any external network to display these images. If no local source is configured, the attachment is missing, the format is unsupported (for example SVG), the data is invalid, or a limit is exceeded, the image is replaced by a localized placeholder — **Image unavailable** or **Image exceeds display limit**, depending on the reason — that keeps the note's original alt text; it does not fall back to a remote address.
- Supported attachment image formats are PNG, JPEG, GIF, and WebP. Limits are 5 MB and 16 million pixels per image, 20 MB and 16 million pixels in total per display, and at most 32 images per display: an image over 5 MB or 16 million pixels is skipped on its own while later images are still considered (subject to the total limits). Total limits are applied to the remaining allowance for each image: while the budget is not yet exhausted, an image that fits is shown as usual (an image that exactly uses up the remaining allowance does not become a placeholder); at local resolution a total-byte overrun skips only the image that triggered it and later smaller images may still be shown within the remaining allowance, while at render time once a total byte, total pixel, or image-count budget rejects an image, that image and later keyed images become placeholders. When a note references more than 32 distinct attachment keys, only the first 32 are resolved and the 33rd and later attachment images are not read and show the **Image unavailable** placeholder instead. These images are read locally only and add no permissions or data collection.
- Links in a note open only when you tap them: web links go to the system browser, and email links (`mailto:`) go to the system email app, where the app you choose handles them.
- If the rich layout fails to load, the note first falls back to plain text; **Retry rich-text rendering** loads the rich layout again, at most twice, and the button is no longer shown after that.

## Collection offline cache and batch translation downloads

Here, "collection" refers to a collection in your personal library, not a group library.

- In the menu of a collection in the sidebar, tap **Cache this collection's PDFs for offline use**; or long-press an item in the list / tap **Batch download translations** in the top bar to enter multi-select (with select-all-visible and exit). The app scans the chosen scope and opens the shared bottom confirmation card.
- The card shows selected papers, papers/files to queue, skipped counts (no translation, ambiguous, already offline), estimated new bytes, and the cache limit. You can temporarily switch between "Translations only / Original if untranslated / All PDFs" and "Single-column first / Dual-language first / Both"; changes recalculate after about one second but **never start automatically**, so you must tap **Start download**. The card's initial choice comes from the translation format preference in Settings (single-column first by default) and the temporary switch is not saved back.
- Translation evidence is checked in order: a manual bilingual pair, then the `BabelDOC_translated` tag, then strict file-name markers (for example `_zh-CN_mono`, `_zh-CN_dual`, `-mono`, `-dual`). Multiple candidates of the same format in one layer are ambiguous and skipped rather than guessed. Papers without a translation, ambiguous candidates, and already-offline files are not reported as failures.
- Single, batch, translation, and collection downloads share one in-app queue, merged notification, and cancellation. The queue bar opens a sheet with per-item progress/wait reason/failure reason and per-item cancel or retry; the in-app "Cancel all" cancels only PDF downloads, not sync, while the notification's "Cancel all" stops both sync and downloads. The queue is in memory only and is discarded on clear-all, account switch, or process end.
- Translation batch downloads and offline caching also work in a local-folder-only setup: translation files missing from the local folder are marked unavailable and the rest continue, so the batch does not stop for lack of OneDrive sign-in.
- The cache is subject to the cache limit in Settings. PDFs cached for offline use that have never been opened are evicted first, and PDFs you have actually read are evicted after them; offline caching itself does not mark items as read or change the last page read. Execution clamps the confirmed budget to the space free at that moment and reports files that no longer fit as skipped over limit.
- The final summary reports papers/files saved offline, files evicted by the limit, failures, over-limit/unavailable skips, and papers skipped as untranslated, ambiguous, or already offline. When Android 15's cumulative dataSync foreground-service time limit is reached, the app stops with normal-cancel semantics and keeps already committed cache files.

## Still have questions

- For quick fixes to common problems, see the [README FAQ](../README.en.md#frequently-asked-questions).
- For permissions, where data is stored, and the security boundaries, see [PRIVACY.md](../PRIVACY.md) (currently in Chinese).
- For private reporting of security vulnerabilities, see [SECURITY.md](../SECURITY.md) (currently in Chinese).
