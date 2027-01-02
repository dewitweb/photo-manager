# Photo Manager features

Photo Manager backs up photos, videos, and selected folders from your Android phone to a Synology NAS via SFTP. One-way direction only: phone to NAS.

> **Safety warning: other apps can delete your phone originals first.** Other backup or cleanup apps can remove photos and videos from your phone before Photo Manager has uploaded them and verified the NAS copy. In that case Photo Manager cannot restore them from the NAS, because no NAS copy exists. A copy in another app's cloud is not a Photo Manager NAS copy and is not directly accessible to Photo Manager. Recovery may still be possible through that app or the Android trash, so do not assume the file is lost for good.
> - Keep automatic phone cleanup in other apps turned off until the Photo Manager NAS copy is verified and you have an independent backup.
> - Keep an independent backup of important photos and videos.
> - Detecting a missing file in Photo Manager does not guarantee that it can be recovered.

## Implemented features

Without a NAS the app works as a phone gallery: view, lock, share and delete to the Android trash.

### Backup to NAS
- **One-way SFTP backup**: photos, videos, and custom folders copied from phone to NAS.
- **Direct connection**: data goes straight from phone to NAS; no cloud involved.
- **Resumed uploads**: if the connection breaks, uploading a large file resumes from where it stopped.
- **Verified copies**: every file is checked (size and SHA-256 hash) to confirm it arrived correctly.
- **Conflict handling**: if a photo with the same name exists, the app keeps both: `photo.jpg` and `photo (1).jpg`.
- **Conditions**: in Settings > **Backup conditions**, configure backup to run only on wifi (default: yes) and only while charging (default: no). Both conditions are independent; charging is NOT required unless you explicitly enable **Only while charging**.
- **Changed target**: if you change the NAS, account or a NAS folder during a backup, that backup stops and starts again for the new target. Other settings do not stop a running backup.
- **Changed NAS folder**: the next backup copies files that are still on the phone and part of your backup to the new folder. A file keeps the record of its old copy until the new one succeeded. A different file with the same name in the new folder is kept next to the copy. The old files stay on the NAS; the app never removes them after a folder change. Exception: if the new photo folder contains the old one, those files are in the folder that is set now, and the next backup may move those photos and videos to the layout of the new folder and remove the emptied old subfolders.

### Outside-home connections
- **Multiple NAS addresses**: the app tries the addresses in the order you entered them (for example the home IP first, then an external or VPN address).
- Works from outside home via an external address (SFTP port forwarded on your router) or a VPN address while a VPN app on the phone is connected.

### Organized folder structure
- **Photos and videos by date**: stored as `year/month/filename` on the NAS.
- **Optional folder per app**: group by source app (Camera, WhatsApp, Screenshots) with `app/year/month/filename` (default: on; can be turned off). Changing this moves already uploaded files to the new layout.
- **Custom folders**: selected folders from your phone are stored separately under their own target path on the NAS, with folder names as subfolders (not merged into the photos by-date structure). A changed file replaces only its own older NAS copy; there is no version history. If another file has that place, or the copy was changed on the NAS, both are kept, with a name like `report (1).pdf`.
- **Target folders on the NAS**: the configured backup folders do not have to exist beforehand. **Test connection** creates them with any missing parent folders, and uploads create missing folders when needed. The NAS user account needs permission to create folders and write in them. These are normal folders, not Synology DSM shared folders; create a shared folder in DSM first if you need one. This applies to the current SFTP connection only.

### Media management from the gallery
- **NAS gallery view**: browse year/month folders on the NAS; tap to preview photos and videos.
- **Photo zoom**: zoom a full-screen photo from the phone or the NAS up to 5x with two fingers or a double tap. Swipes to delete, lock or change the photo are off while it is zoomed. A sharper version (at most 4096 pixels on the longest side) loads after you zoom in; a NAS photo that is still in the cache of the phone is not downloaded again.
- **Timeline or folders**: choose Timeline or By folder at the top of the Phone and NAS tabs; folders can be sorted both ways.
- **Index existing NAS photos**: scan the configured photo backup root, or a folder inside it, without moving, uploading, deleting, or changing files, folders, or dates. Arbitrary subfolder layouts are kept. Extra backup roots and hidden or NAS system folders, including the database backup folder, are not included. The scan reads file contents, follows the Wi-Fi preference, and offers progress, cancel, and resume. Discard a paused unfinished scan to choose another folder; indexed results and original protection remain.
- **Original protection**: indexed pre-existing files are protected from automatic backup moves and replacements. Older backups without proof that this app uploaded them are protected too. An explicit NAS delete still requires confirmation and fresh checks. Portable database copies retain conservative path restrictions but not index jobs, hashes, host identity, or upload provenance.
- **Content matches**: compare phone originals by size and SHA-256, not by name. A later backup can reuse a NAS copy only after a fresh content and scope check.
- **Phone viewer NAS status**: the full-screen phone viewer shows whether the item is on the NAS, not on the NAS, in an earlier NAS folder, or unknown. This is the last known backup or verification status, not a new network check.
- **Locking**: mark photos as locked to prevent accidental deletion.
- **Sharing**: share one or more photos or videos from the phone or the NAS. NAS files are first copied to the phone; copies older than 1 day are removed at the next app start.
- **Deletion**: explicitly delete photos from NAS using full-screen swipe left or red delete button (the app always asks first: a confirmation, or a choice for the phone copy; then undo ~5s; locked NAS items block deletion; locked or non-MediaStore phone copies block the phone-delete option only). See [Important scope note](#important-scope-note) below.
- **Restore**: retrieve photos and videos from NAS back to phone (see also [Restore to phone](#restore-to-phone)).

### Restore to phone
- **From NAS gallery**: the NAS tab shows each photo with a small icon indicating its status on the phone (present, missing, unknown, or being restored).
- **Why a question mark**: the icon comes from the last phone scan and the app's backup records. A question mark means the app cannot prove whether the phone has the file, for example when the file was never backed up by this app (put on the NAS by another device), when access to photos or videos is missing, or when a memory card is not available.
- **Search on phone**: the full-screen NAS viewer shows the status with its reason under the file name. For a question mark it offers **Search on phone**. The app then reads the gallery of the phone again in full, compares the content (SHA-256) of each phone file of exactly the same size with the NAS file, and shows the bytes compared. The NAS file is read only when a phone file of the same size exists. The result replaces the question mark in the viewer and on the tile:
  - **Found on the phone**: a phone file has the same content. When exactly one phone file matches and its record is free, the app saves this, so later scans know it too. Otherwise the result stays until the next phone check.
  - **Not found in phone gallery**: the app saw the whole gallery and no phone file has the same content.
  - **Unknown, with a reason**: the app could not see or read everything (for example no access, videos off, no permission for original files, memory card not available, the phone still saving files, a phone file not readable, the phone or the NAS file changed during the search, or a NAS error). The app never shows "not found" in these cases.
- The search only reads. It does not delete, restore or upload anything. It runs one file at a time and stops when you close the viewer or swipe to another file. Results stay until the next phone scan.
- **Single item restore**: long-press a photo or video and choose **Restore to phone**.
- **Folder restore**: long-press a folder and choose **Restore folder to phone** (includes subfolders).
- **Selection restore**: long-press a photo, tap **Select**, then tap other photos/videos to add them. Tap **Restore** in the selection bar.
- **If files have unknown presence**: a dialog shows categories and allows you to choose:
  - **Cancel**: do not restore.
  - **Restore anyway**: also download files whose presence is unknown (can create duplicates).
  - **Only missing** (appears only if some files are definitely missing): restore only the definitely missing files, skip unknown.
- **Progress**: while restoring, the app shows how many files are being restored in the background and how many were skipped. When complete, a notification reports the final count: "Restored: N. Already on phone: N. Failed: N."

### Database backup and restore
- **Automatic daily snapshots**: the app saves its own database (what is on the NAS, exclusions, locked status) once daily to `photomanager backup` folder on the NAS (maximum once per day, only after a successful backup).
- **Manual backup**: button to back up the database immediately.
- **Restore from NAS**: on first connection to a NAS with existing backups, the app offers to restore one; nothing uploads until you choose. While a backup runs, the restore waits for it and says so; you can cancel the wait. If the NAS settings changed after the list was made, nothing is restored and you choose again.
- **Additive restore**: restored data is merged by SHA-256 hash with current app data; nothing is overwritten. Files matching excluded files from the backup offer a choice: keep excluded or back up anyway.

### Settings backup and restore
- **Daily settings copy**: with **Save the settings to NAS daily** (on by default, separate from the database toggle) each database backup also saves the settings next to it. When the database backup is off, the app saves the settings alone, at most once per day after a successful backup. Turning it off makes no new copies and deletes no old ones; no version is ever deleted.
- **What is in it**: NAS addresses, ports, username, NAS folders, language, backup, gallery and delete choices, folder names and the daily update check. Never the password, the confirmed host key, phone folder access, the risk consent or app state.
- **Older versions**: database versions made before this feature have no settings; the list says so.
- **Explicit restore**: choose a version, see what changes and choose which parts to restore. Connection and NAS folder changes start unchecked. A different NAS address, port or username removes the password and the confirmed host key. Nothing connects, backs up or counts as a database restore by itself. Restored phone folders wait until you choose a folder on this phone; the app gives back its access to the replaced phone folders. If the settings were saved meanwhile, nothing is restored. Restored Wi-Fi and charging rules apply to the planned backup at once (its time stays the same), and each backup checks them before it connects. The setting **Save the settings to NAS daily** is restored too when the version contains it.
- **Both off**: with the database and the settings backup off, **Save to the NAS now** is disabled and nothing is saved; the photo backup goes on.

### Status and verification
- **Backup status per file**: pending, in progress, done, failed, or excluded.
- **On NAS (last verification)**: tracked backup records found in reachable configured base folders at the last successful NAS check, including records whose phone files are gone. It is not a count of distinct NAS files or a full NAS inventory. The count is unknown before the first complete check, after **Verify NAS** failed, or when the NAS scope changes; it is kept only until the app process ends. A check that the app starts by itself and that fails changes nothing.
- **In an earlier NAS folder**: files backed up to a NAS folder that is not set now. They have their own count, shown only when there are any, and do not count as safely on the NAS until the next backup copied them to the folder that is set now.
- **Indexed NAS inventory**: a separate count of distinct physical NAS paths in the current photo root. It can be partial or historical and is not the tracked backup count or proof that a file is safe now.
- **Notifications**: when backup needs attention (wrong password, unknown or changed host key, no media permission, not configured, media unreadable, or folder unreadable), a notification shows "Backup needs attention".
- **Offline waits**: if wifi or charging conditions are not met, backup status shows "Waiting for wifi or charging...".
- **Failed files list**: appears automatically in Status when any files fail to back up.
- **Checks by itself**: the app also checks the NAS at the end of a backup, when you open the NAS tab, when you refresh the differences, and shortly after you deleted photos or videos in the app. The result shows in the Status tab, as after a tap on **Verify NAS**, with the time the check ended (and the date when that was not today). The check of the NAS tab goes on when you leave the tab.
  - **After deletes**: one check for deletes shortly after each other, and at most about one per minute while you go on deleting, once the undo time ended, no delete runs and no queued NAS delete is active. A backup that runs or waits goes first; when it checked the NAS, no other check follows. The check needs the accepted risk warning and a complete NAS setup, follows **Only over wifi**, and does not start while an app update is installed. If it cannot run or the app process ends first, it is not planned again; the next backup, opened NAS tab or delete checks.
- **Verify NAS**: check that files backed up are still there. The result also tells how many files were not checked, because they belong to another NAS folder or their folder is not there. The app categorizes missing files:
  - **On NAS, gone from phone**: can be restored to phone
  - **Gone from phone, copy in an earlier NAS folder**: not checked; photos and videos can be restored if that copy is still there
  - **On phone, gone from NAS**: can be backed up again
  - **Excluded, NAS copy gone**: on the phone, but excluded by you; only reported, with a view of the photo. It is not backed up. After you include it again, it is reported as gone from the NAS and can be backed up again
  - **Gone from both**: only reported for awareness; leaves the list and the count after **OK**
  - **Phone folder files**: gone from phone but kept on NAS in the custom folder backup (restore manually from the NAS using an SFTP client or browser)
- **Missing files on the NAS are never uploaded again by themselves**: when files on the phone are no longer on the NAS, **Back up now** asks first: **Also back up these 3**, **Skip these 3** or **Cancel** (the number is the count of missing files). See [the how-to guide](how-to.md#when-you-delete-photos-on-the-nas-yourself).
- **Only what is backed up counts**: pending and failed files of an extra folder that is no longer in the settings, and videos while **Include videos** is off, do not count.
- **View one group**: in the warning, **View on NAS** (gone from phone) or **View on phone** (gone from NAS) opens the remaining copies of only that group, from the first file. A banner shows the group, the position (for example "2 of 5") and **Back to notification**; the system Back does the same. Opening, swiping and going back change nothing and do not confirm the warning.
  - **Actions per file**: **Restore** or **Back up again** queues only the shown file; **Delete NAS copy** or **Delete from phone** deletes the remaining copy after a warning that it can be the last copy. Before each action the app checks both copies again; if a copy came back, changed, cannot be checked, or is locked or used by another file, nothing is done and the reason is shown. Your delete setting still applies: with **delete phone only if already on NAS**, a file gone from the NAS is not deleted from the phone.
  - **NAS copy as it is now**: a NAS copy is read when you view it; if it cannot be read (for example the NAS folder is not mounted), no picture is shown and the reason is. A NAS copy is only deleted while no backup, scan or NAS check runs (the delete waits up to 30 seconds for a NAS check to end), and only when it is unchanged since you viewed it. A phone file is only offered to Android when, right before, its NAS copy is still missing and the NAS folder can be seen; it counts as deleted only when Android reports it in the trash.
  - **When a file leaves the group**: only after a confirmed result (its own restore finished with the file restored, the NAS copy is backed up again, or the delete ran). Queued and failed files stay, with their status. If backing up again fails, use **Status > Retry failed files**. When no file is left, the warning shows again with fresh rows.
  - **Known limit**: if the app stops right after deleting a NAS copy and before recording it, a later check can report that file as gone from both.
  - **No preview**: files from backup folders and files gone from both have no view; the warning tells why.
  - **OK** confirms only the files the warning showed, as it showed them; files found while a group was open show in the next warning.

### Differences between phone and NAS
- **Always available**: **Status** > **Differences between phone and NAS** shows how many files are only on the NAS, only on the phone, on both, only on the phone and not backed up yet, or unknown. Tap a count to filter the list. Tap a file to page through that group only; a banner shows the group, the position and **Back to overview**.
- **Saved comparison**: tap **Refresh** to make the first comparison. The last successful comparison and its original phone and NAS check times stay on this phone after a restart, also when the NAS is offline. Saved results are marked and may be out of date, even for the same NAS. Changed records are unknown; a changed NAS requires a new comparison. Tap **Refresh** and reopen a saved group before taking action. A failed scan or NAS check keeps the saved comparison and shows an error. If the NAS setting changes while a completed comparison is being saved, that comparison remains historical for its original NAS and is not shown for the new NAS. Read or save errors are also shown.
- **Proof, not guesses**: current proof needs **Refresh** to check the phone and NAS in this app run. Without access, an available memory card or a reachable NAS, a file may be unknown. Files without a known backup that are left out of the backup (excluded, or kept on the phone after you deleted their NAS copy) are unknown. Excluded files with a known backup keep their place in the comparison and are marked as excluded from the backup. Files deleted with this app are marked.
- **Only on the phone, not backed up yet**: photos and videos that the last phone check saw and that have no known backup, also when the backup failed. This list follows each phone check, without **Refresh**. In doubt a file stays unknown: when it was not seen or changed after the check, or when a file of the same size is already known on the NAS, was backed up but not found on the phone, or is in a restored record that is not compared yet. It can be the same file. After its backup, a file is unknown until you tap **Refresh**.
- **Scope**: the overview compares tracked files and indexed NAS paths. Indexed files without a backup record are view-only, are never saved with a comparison and have no actions. Use **Check content on phone** to compare an indexed file; an incomplete or unreadable phone check is unknown, not proof of absence. A photo that another app removed from the phone before this app backed it up might have no NAS copy; the overview cannot recover a copy that does not exist. Keep automatic phone cleanup in other apps turned off.
- **Actions per file**: **Keep** changes nothing. Only on NAS: **Restore** or **Delete NAS file**. Only on phone: **Back up again** or **Delete**. On both: **Delete**. Not backed up yet: only **Keep**. **Delete** works as in the gallery: your delete settings and the usual questions decide whether the NAS copy is deleted too. Unknown files have no delete.
- **NAS delete queue**: **Delete NAS file** asks for confirmation of the file as shown, then adds it to the queue on this phone (see [Phone tab: swipe to delete](#phone-tab-swipe-to-delete) for when it runs). You can cancel a request until it is sent to the NAS; cancelling does not undo anything on the phone. A restore attempt pauses an unsent delete, even if the restore does not start or fails. A completed restore of the file cancels it; **Last results** shows this. When the result of a sent request is unknown, it shows **Review needed** and is never retried. While it is open, its NAS copy does not count as a backup when you delete the phone file, and the app sends no other delete for that NAS file. You can close it with **Seen: close** only one hour after it was sent, because the NAS may still finish the delete. Closing undoes nothing; the app then treats the NAS copy as missing until a NAS check finds it. A delete of only the NAS file, for example in the NAS gallery, does not wait in the queue: the app sends it at once. The list shows its result, also when that is unknown.

### Phone tab: swipe to delete
- **Open a photo** in the Phone tab, then **swipe left** to delete it.
- **What happens depends on your setting** (default: delete phone only if already on NAS):
  - Delete only from phone
  - Delete from phone only if already safely on NAS (otherwise the photo stays and the app shows why: not yet safely on NAS, also when the copy is in an earlier NAS folder; changed after the backup; or a delete of its NAS copy is running or still open in the NAS delete queue). This uses the last backup and NAS check, so it also works offline.
  - Delete from both phone and NAS
  - Always ask (choose each time)
- **When you choose "ask"**: the app offers two choices: Only from phone, or From phone and NAS. When the question does not say that the photo is not on the NAS, "Only from phone" also needs a backup of the current version.
- **Undo**: after any deletion, you can tap **Undo** (available for about 5 seconds) to restore the phone copy before it reaches Android's trash.
- **If you leave the app**: if you are still away when the undo time ends, a delete from the phone waits. When you return, you get a new **Undo** (about 5 seconds). If more deletes wait, they come back one after the other, each with its own **Undo**. If a photo changed during the wait, nothing of that delete runs. If Android closes the app completely while a delete waits, the delete is dropped and the photo stays on the phone and the NAS.
- **If the NAS copy is locked or shared**: the app keeps it and shows a message explaining why. The phone copy is deleted (moved to Android trash).
- **After the undo window** (about 5 seconds): the phone copy moves to Android's trash (recoverable from there). When you chose to delete from the NAS too, the NAS file is deleted only after Android confirmed every phone copy is in its trash. The NAS file waits in a queue on this phone and is deleted when the NAS can be reached, also after the app restarted. Right before that the app checks it again (same NAS, same content, no other backup record refers to it, not locked); if anything changed, it is kept. Android decides the exact time: the app tries after a backup or NAS check, when you open it, and while the NAS cannot be reached again after 15 minutes, then less often (at most every 6 hours); with **Wi-Fi only** it waits for Wi-Fi. When you start a restore of the photo before that, the NAS deletion is paused; a completed restore cancels it. If the restore fails, the NAS file stays kept until you choose. A NAS deletion already sent cannot be stopped. NAS deletions can be permanent, see [Use the NAS recycle bin](how-to.md#use-the-nas-recycle-bin).
- **Swipe right**: locks a photo in the full-screen viewer (see [how-to.md: Lock or unlock media](how-to.md#lock-or-unlock-media) for unlock).
- **Delete a selection**: in the Phone tab, select photos/videos (long-press, **Select**, tap more) and tap the trash button in the selection bar. The same swipe setting applies to every item. With "ask" the app asks once for the whole selection and shows the counts per answer. Locked items, and items not yet safely on NAS in the "only if on NAS" mode, are left out and counted. One notice with one **Undo** (about 5 seconds) covers the whole selection. Android may ask for confirmation in parts (at most 2000 items per request). A NAS copy is queued for deletion only when every phone file that uses it is confirmed in Android's trash; otherwise it is kept. The notice counts the NAS files that wait to be deleted. If not everything went as announced (declined, unknown, app update started, or not recorded in the app), one notice gives the counts; select the rest again to retry. Only one selection delete runs at a time.

### Language and consent
- **Language choice**: Settings main screen. Choose Dutch (Nederlands) or English. Takes effect immediately; default is Dutch.
- **Risk consent**: the app displays a warning on first launch and again if the warning version changes (not on every app update); must accept to proceed. No connection to NAS or background work until accepted (see [Important scope note](#important-scope-note)).
- **No tracking**: no analytics, crash reporting, or cloud services. The only third party is GitHub: the daily update check (can be turned off), and when you check, install an update or open a help link yourself.

### Exclude photos from the app

- Leave phone photos and videos out of the backup by app, by folder, or one by one. A switch that is on leaves the app or folder out.
- A folder rule also covers its subfolders.
- Excluded photos and videos are not backed up and are hidden in the Phone tab.
- Change the rules on the Exclusions screen in Settings. Nothing is deleted on the phone or on the NAS, and existing backups stay.
- After you set another NAS folder, excluded photos and videos are not copied to it until you include them again. Their copies in the earlier folder stay.
- Excluded photos and videos in an extra chosen folder are still backed up through that folder.
- Exclusions are not part of the settings backup.

### Privacy and security
- **Block screen capture**: **Settings > Privacy and security > Block screen capture** protects the whole app from normal screenshots, screen recordings and casting. It is on by default for new and existing installations. The switch takes effect immediately and stays set after restart. Turn it off to make your own captures; **Share photo** still works when it is on.
- **Limits**: this protects the display, not the original files from other apps with photo access, root or an external camera. The choice stays on this phone and is not included in settings backups or changed by restoring them.

### App updates (without an app store)
- **Status**: 0.1.0 is the first official release. The app reports newer releases.
- **Daily check**: after you accept the risk warning, the app asks GitHub (`api.github.com`) once a day for the newest release of this project. GitHub sees your IP address. On by default; turn it off in **Settings → App updates**.
- **Your choice**: a new version is announced once (notification and popup). **Later** hides the popup for that version; it stays available in the settings. Nothing is downloaded or installed until you tap **Install**, and Android always asks you to confirm.
- **Checks**: only the official release (no draft or pre-release) with exactly one APK from GitHub over HTTPS. The app checks the size, the SHA-256 when GitHub provides it, the package name, the version, the Android version and that the APK is signed with the same key as the installed app. Android does the final signature check.
- **Never during work**: no install starts while a backup, restore, delete or database import runs. While an install waits, a delete or database import that you start is refused with a message (nothing changes; start it again after the update). Background backups and restores start later by themselves; a waiting restore keeps its list of files. This lasts until Android no longer has the installation open, not for a fixed time; if Android keeps it open (also after the app was stopped, or after you left Android's screen with Home), the app says so when you open it and **Stop** tries to end it. A waiting backup or restore shows a notification.
- **After the install**: Android closes the app; open it again to use the new version.
- **Test (debug) versions** are separate apps named Photo Manager TEST. They do not get official updates; the official version installs next to them, and both have their own settings. Give the test version its own folder on the NAS. The app never uninstalls anything itself.
- **Help links**: **Settings → App updates** has links to the how-to guide, this feature list and the releases page on GitHub. They open GitHub in your browser only when you tap them. If a page is not published or your account has no access, GitHub may show "not found". Private pages may require sign-in. If the page cannot be opened, the app shows a message.

## Important scope note

Photo Manager is a management app for a **one-way backup workflow**, not a guaranteed full backup solution.

**Deletion is explicit, not automatic**: The app does NOT automatically delete NAS copies when you delete photos from your phone. Swipe left in the Phone viewer moves the photo to Android trash (undoable via Undo button for ~5 seconds). However, the app CAN explicitly delete NAS copies when you:
- **Swipe left with "delete both" setting**: deletes from both phone and NAS (phone goes to trash; the NAS file is deleted when the NAS can be reached).
- **Swipe left with "always ask" setting**: prompts you to choose delete phone only, or phone and NAS.
- **NAS gallery delete**: swipe left or tap the red delete button in the full-screen viewer; the app always asks first. Without a known phone copy you confirm the delete; otherwise you choose what to do with the phone copy (delete, keep without backing up, or keep and back up again). Every choice deletes the NAS file; Cancel deletes nothing. After you confirm or choose, Undo is available for ~5 seconds to cancel the NAS deletion. When you also delete the phone copy, the NAS file is deleted when the NAS can be reached, after Android confirmed the phone copy is in its trash.
- **For locked NAS copies**: locked photos cannot be deleted from the NAS tab. When swiping in the Phone viewer, the NAS copy is kept (not deleted) and the app shows why.

**NAS recycle bin**: a NAS delete is not always permanent. Tested on a Synology NAS, for a backup folder in the DSM home folder only: with the recycle bin of the shared folder `homes` on, a file deleted over SFTP goes to `home/#recycle`. Not tested by us, but general DSM behaviour: other shared folders have their own `#recycle`, a delete is permanent when the recycle bin is off, and DSM may empty the recycle bin on a schedule. The delete questions in the full-screen viewer tell whether a recycle bin folder was found; that folder does not prove that the recycle bin is still on. The app only looks: it never moves files to `#recycle`, never empties it and does not show it in the gallery. See [Use the NAS recycle bin](how-to.md#use-the-nas-recycle-bin).

**No guarantee**: files are not automatically protected from deletion, corruption, or failure. There is no version history. Unknown or unreachable NAS state is not treated as "missing" (the app does not assume worst case).

**Essential**: always maintain a separate, independent, versioned offline backup outside this app and outside your NAS for important photos and videos. This app supplements but does not replace a full backup strategy.

## Not yet implemented
- Scheduled offline restore with exclusions
- Person recognition and labeling
- Automatic labels (date, camera, place)
- Subject recognition (dogs, documents, beaches)
- Alternative cloud backup targets (OneDrive, Dropbox, Google Photos)
- VPN requirement (back up away from home only when a VPN is active) and setup guides for outside-home access.

See [ROADMAP.md](../ROADMAP.md) for other planned features and phases.
