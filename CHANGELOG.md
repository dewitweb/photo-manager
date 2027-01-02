# Changelog

## [0.2.1] - 2027-01-02

### Fixes
- New photos and videos, such as the first ones of a new year, now show in the NAS tab: by itself after a backup, and when you tap Refresh. Before, Refresh did not read the newest months again.

### Status
- The app now checks the NAS by itself shortly after you deleted photos or videos, once for deletes shortly after each other and at most about once a minute while you go on deleting. This follows "Only over wifi".
- The result of every complete NAS check now shows in the Status tab: also of the check after a backup, after deletes and when you open the NAS tab. Before, only a tap on "Verify NAS" showed a result. The result now tells when that check ended.
- Deleting the last copy of a file on the NAS now waits up to 30 seconds for a NAS check to end. Before, it failed at once.

## [0.2.0] - 2027-01-02

### Exclusions
- Leave phone photos and videos out of the backup by app, by folder, or one by one, on a new Exclusions screen in Settings.
- If the NAS copy of an excluded photo is gone, the app now tells you in a separate group, and you can open the photo from there. It is not backed up again by itself.

### Gallery
- Zoom a full-screen photo with two fingers or a double tap, and drag to move it. While it is zoomed, a swipe does not delete, lock or change the photo.
- If a photo cannot be opened full screen, the app now says so instead of showing a black page.

### Status
- If files on your phone are no longer on the NAS, "Back up now" first asks whether to back them up again too, with the buttons "Also back up these 3" and "Skip these 3" (the count is the number of missing files).
- "Back up again" no longer queues files that no backup would copy, such as videos while Include videos is off. The app tells why.
- The app now says "Missing files" instead of "Deleted by another app", because it does not know who removed a file.
- Files gone from both the phone and the NAS leave the list after you tap OK. If a file you confirmed earlier is later gone from both, the app warns you again.
- The NAS check says how many files are gone from both the phone and the NAS, until you tap OK. It does not count them as missing files that can be backed up again, nor as files still on the NAS.

### Fixes
- Pending and failed files of an extra folder you removed from the settings, and videos while Include videos is off, no longer stay in the counts of the Status tab.
- A full-screen photo or video stays open when you rotate the phone. Before, the app went back to the list.
- After you rotate the phone, Back closes the full-screen photo first and then the open folder.
- In the differences, Keep stays on the same file. Before, the text above the photo was about the next file and the buttons stopped working.
- After you rotate the phone, the message after a delete stays, with Undo for as long as it works. Before, the message was gone but the delete went on.
- An interrupted restore can continue on Android 13 or older; before, it stopped without a message.
- Thumbnails of NAS videos without a Synology thumbnail can load on Android 11 and 12.
- Test connection reports a backup folder with `.` or `..` in its path instead of crashing.
- The update check also accepts the future file name `photo-manager-<version>-<versionCode>.apk`.

## [0.1.1] - 2026-12-30

### Test version
- The test (debug) build is a separate app, Photo Manager TEST, with its own icon, so it installs next to the official release.

### Settings
- If you add extra folders but leave the NAS folder empty, Settings now marks that field and says what to fill in.
- Backup conditions and App data (database and settings backup) have their own pages in Settings; the videos switch is on the Backup page.

### Backup
- If you change the NAS or a NAS folder during a backup, that backup stops and starts again for the new target. A backup to the old folder no longer goes on.
- After you set another NAS folder, files backed up to the earlier folder no longer count as "Safely on NAS". The Status tab shows them on a separate line, and the Phone tab marks them.
- The next backup copies the files that are still on the phone and part of your backup to the new NAS folder by itself. The files in the earlier folder stay there. If a file cannot be copied, a notification tells you and the next backup tries again.
- The NAS check now tells how many files it did not check, because they belong to another NAS folder or their folder is not there. It no longer says that all files are on the NAS in that case.
- The differences between phone and NAS can be refreshed again when some files are in an earlier NAS folder. Those files are shown as not checked.
- A file from an extra folder now replaces only its own older copy on the NAS. If another file has that place, or the copy was changed on the NAS, both files are kept, with a name like "report (1).pdf". Before, the NAS copy of another file could be lost. A changed file that was still waiting for its backup when you update can get such a name once.
- The app no longer closes when the phone storage is full while it looks for database backups on the NAS. It says that nothing is copied to the NAS until there is room, and looks again later.

### Delete
- "Delete only if on NAS" now keeps a photo whose NAS copy is not in the NAS folder that is set now. If you delete from both, that NAS copy is kept.

### Lock
- A locked photo stays locked after you restore it, also when the app stops during the restore.
- If a locked photo disappears from the phone and the same photo is still there or comes back, that photo gets the lock. This also applies to a restored database.

### Restore
- A screenshot or WhatsApp photo from an earlier NAS folder with a folder per app goes back to its own phone folder, not to the camera folder.
- If a backup is running, restoring a database now shows that it waits. You can cancel the wait.
- If the NAS settings changed after the database backups were listed, nothing is restored and the app asks you to choose again.
- If restoring a database succeeds only in part, the app now tells what did and did not work. "Nothing was changed" appears only when that is true.

## [0.1.0] - 2026-12-29

### Backup
- Copies photos, videos and folders you choose from the phone to a Synology NAS over SFTP.
- Resumes an interrupted upload where it stopped.
- Checks each uploaded file by size and SHA-256 hash.
- Keeps both files when two different photos have the same name.
- Stores photos and videos by year and month, optionally in a folder per source app.
- Runs on Wi-Fi only by default. You can also require charging.
- Checks that backed-up files are still on the NAS.
- Shows on the Status tab why a requested backup waits, such as a low battery, missing Wi-Fi or missing charging.
- Lists photos and videos that are only on the phone and not backed up yet in their own group in the differences overview.

### Gallery
- Shows phone photos and videos in a timeline, with the backup status of each item.
- Refresh button at the top of the Phone tab to show new photos and videos at once.
- Browses NAS photos and videos by year and month, and opens them full screen.
- Shows for each NAS item whether it is on the phone, missing from the phone, or unknown.
- Shares photos and videos from the phone or the NAS with other apps.
- Locks photos and videos against deletion.

### Delete
- Every delete from the NAS gallery asks first and names the file. The question tells whether a recycle bin folder was found on the NAS.
- Phone files go to the Android trash. You can choose to delete them only when the last backup and NAS check show that a NAS backup is safe (also offline).
- A phone delete waits if you are still away from the app when the undo time ends. When you return, waiting deletes come back one after the other, each with its own Undo.
- After a NAS delete without a clear answer, the app no longer counts that NAS file as a backup.

### Restore
- Restores one file, a selection, or a whole folder with its subfolders from the NAS to the phone.
- Does not restore files that are already on the phone.
- Restores files of unknown status only after you confirm.

### Settings and updates
- Enter the NAS address, port, user name, password and folders. Test the connection and confirm the host key.
- Saves a copy of the app database to the NAS once a day, in a folder named `photomanager backup`, after a successful backup.
- When you connect to a NAS that has existing database copies, you choose whether to restore one.
- Saves the app settings to the NAS, without the password. You choose whether to restore them.
- Installs an update only after you tap Install and confirm in Android.

### Privacy and security
- Stores the NAS password encrypted with the Android Keystore.
- Remembers the NAS host key and stops the backup when it changes.
- No cloud service. Besides your NAS, the app only contacts GitHub: for the daily update check (you can turn it off) and when you check, install an update or open a help link yourself.

### Known limits
- Requires Android 11 or newer.
- This is not a full backup. Keep a separate backup of important photos and videos.
- If another app deletes a phone photo before this app has backed it up, no NAS copy exists.
- A deleted NAS file can be gone for good. That depends on the recycle bin of your NAS.
- In chosen folders, a changed file replaces its older NAS copy. There is no version history.
- Outside home, the app does not check yet whether a VPN is active.
