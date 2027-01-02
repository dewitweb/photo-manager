# Photo Manager how-to guide

Step-by-step instructions for Photo Manager on Android. See [features.md](features.md) for what is available.

## Protect your phone originals first

> **Warning:** other backup or cleanup apps can delete photos and videos from your phone before Photo Manager has uploaded them and verified the NAS copy. Then Photo Manager cannot restore them from the NAS, because no NAS copy exists. A copy in another app's cloud is not a Photo Manager NAS copy and is not directly accessible to Photo Manager. Recovery may still be possible through that app or the Android trash, so do not assume the file is lost for good.

Keep automatic phone cleanup in other apps turned off until the Photo Manager NAS copy is verified and you have an independent backup. To verify copies, see [Verify files on NAS](#verify-files-on-nas). Detecting a missing file in Photo Manager does not guarantee that it can be recovered.

## Connect to your NAS

### Enable SFTP on the NAS
1. On your Synology NAS, open **Control Panel** > **File Services** > **FTP**.
2. Enable **SFTP** (port 22, or any non-standard port you prefer).
3. Note the NAS **hostname** (or IP address) and port.

### Configure Photo Manager
1. Open **Photo Manager** > **Settings** tab (gear icon).
2. Tap **NAS connection** to enter NAS details.
3. Enter:
   - **NAS addresses**: one hostname or IP address per line, with an optional `:port` (default port 22). The app tries the addresses in the given order.
   - **Username**: your NAS login
   - **Password**: your NAS password (securely stored on phone)
4. Tap **Test connection**.
5. On first connection, the app shows the NAS **host key fingerprint**. Compare it with the fingerprint on your NAS (or ask your NAS admin). Tap **This is my NAS** only if they match.
6. Tap **Save** to store the connection settings.

**Note on backup folders:** The backup folders set under [Choose backup target](#choose-backup-target) do not have to exist on the NAS beforehand. **Test connection** creates each folder and any missing parent folders. Uploads create missing folders again when needed. The NAS user account must be allowed to create folders and to write in them. These are normal folders, not Synology DSM shared folders: create the shared folder in DSM (**Control Panel** > **Shared Folder**) first if you need one. This applies to the current SFTP connection only.

### Choose backup target
1. In Settings, tap **Backup** to open backup settings.
2. Enter **Folder for photos and videos** on the NAS (where photos and videos will be stored; example: `/photo/Phone`). Files go into subfolders `year/month`.
3. Toggle **Folder per app** (default: on) to organize photos by source app (Camera, WhatsApp, Screenshots).
4. Toggle **Include videos** (default: on): also back up videos from the phone's photo library.
5. Enter **Folder for selected folders** on the NAS (where custom folders will be stored; example: `/homes/yourname/Phone`).
6. Tap **Save** to store the changes. If a backup runs and you changed the NAS or a NAS folder, that backup stops and starts again for the new target.
7. Set when a backup runs in Settings > **Backup conditions**, and tap **Save** there:
   - **Only over wifi** (default: on): only back up when connected to wifi
   - **Only while charging** (default: off): only back up while the phone is charging

**If you change a NAS folder later:** the next backup copies the files that are still on the phone and part of your backup to the new folder. Until its copy succeeded, a file counts as **In an earlier NAS folder** in the Status tab, not as safe. If a copy fails, a notification tells how many files it concerns and the next backup tries again. If the new folder already has a different file with the same name, the app keeps both: the copy gets a name like `report (1).pdf`. The files in the old folder stay there: the app never removes them after a folder change. There is one exception: if the new photo folder contains the old one, those files are in the folder that is set now, so the next backup may move those photos and videos to the layout of the new folder and remove the emptied old subfolders. Files that are no longer on the phone are not copied; their only copy stays in the old folder, so do not delete that folder before you checked it.

### Add custom folders
First fill in **Folder for selected folders** on the NAS (see [Choose backup target](#choose-backup-target)). Without it, Settings asks you to enter that folder.

1. In Settings > **Backup**, tap **Add folder**.
2. Select a folder from your phone using the folder picker.
3. Each custom folder gets its own subfolder under the **Folder for selected folders** setting. You cannot change the destination of one folder; to organize, remove the folder and add it again.
4. Tap **Save** to store the changes.

When a file in such a folder changes on the phone, the next backup replaces its own older copy on the NAS. If another file has that place, or the copy was changed on the NAS, both are kept, with a name like `report (1).pdf`. A file that you deleted and later made again with other content also gets such a name, if a backup ran in between. The app recognises a file in an extra folder by its folder and name. If you delete a file and, before the next backup, give its name to a file that is new or changed since the last backup, the app sees that as a change of the same file. The new content then replaces the old copy on the NAS. To keep both, run a backup between the two steps, or use another name.

## Back up your photos and videos

### Start backup
1. Open the **Status** tab.
2. Tap **Back up now** to start immediately (if conditions allow).
3. Or wait for automatic backup (default: only over wifi; charging is not required unless **Only while charging** is on).
4. Automatic and started backups also wait while the battery is low; Android decides when the battery is low. While a backup you started waits, the Status tab shows the reason, such as a low battery, missing Wi-Fi or missing charging.

### Monitor progress
- **Status** tab shows how many files are pending, in progress, done, or failed. Pending and failed files of an extra folder that you removed from the settings do not count, because no backup handles them. The same applies to videos while **Include videos** is off. They count again when you add the folder again or turn on the setting.
- Notifications show backup progress in the background.
- If backup needs attention, check the notification **Backup needs attention** for details (wrong password, unknown or changed host key, no media permission, not configured, media unreadable, or folder unreadable).

### Retry failed files
1. If some files fail, tap **Retry failed files** in the Status tab.
2. The app marks the files for retry and starts a backup right away if your backup conditions are met (wifi if **Only over wifi** is on, and charging if **Only while charging** is on); otherwise it waits.

### Verify files on NAS
1. Tap **Verify NAS** to check that backed up files are still there. The app also does this check by itself after a backup, when you open the NAS tab and shortly after you deleted photos or videos in the app; the result shows here too, with the time the check ended. If such a check cannot run, for example without wifi while **Only over wifi** is on, nothing changes: tap **Verify NAS** later.
   **On NAS (last verification)** counts tracked backup records found in reachable configured base folders, including records whose phone files are gone. It is not a count of distinct NAS files or a full NAS inventory. The count is unknown before the first complete check, after **Verify NAS** failed, or when the NAS scope changes; it is kept only until the app process ends. A check that the app starts by itself and that fails changes nothing.
   If files belong to another NAS folder than the one that is set now, or their folder is not there, the result tells how many files were not checked.
   **In an earlier NAS folder** is shown when files were backed up to a NAS folder that is not set now. They do not count as **Safely on NAS**. The next backup copies the ones that are still on the phone and part of your backup to the folder that is set now. The old files stay on the NAS.
2. The app categorizes any missing files:
   - **Deleted from phone, still on NAS**: tap **Restore** to get them back.
   - **Removed from the phone; the copy is in an earlier NAS folder and was not checked**: the app did not look for this copy. For photos and videos, tap **Restore** to try to get them back.
   - **Deleted from NAS, still on phone**: tap **Back up again** to re-upload. Files that no backup would copy are not queued: files of an extra folder that is no longer in the settings, videos while **Include videos** is off, and photos or videos the app has no access to. The app then tells why; add the folder, turn on the setting or give access, and try again.
   - **Excluded, NAS copy gone**: you excluded these photos or videos and their NAS copy is gone. They are still on the phone and are not backed up again. Tap **View on phone** to open them, then **OK, understood** for one or **OK for all**. To make a backup possible, include them again in **Settings** > **Exclusions**: the app then reports them as **Deleted from NAS, still on phone**, with **Back up again**.
   - **Deleted from both phone and NAS**: reported for awareness (the app cannot restore them; a deleted NAS file can still be in the [NAS recycle bin](#use-the-nas-recycle-bin)).
   - **Deleted from phone (custom folder)**: on NAS in the custom folder backup but no longer on phone (restore manually from the NAS using an SFTP client or browser).
3. To check files one by one, tap **View on NAS** or **View on phone**. Swipe up and down through only that group. For the shown file, tap **Restore**, **Back up again**, **Delete NAS copy** or **Delete from phone**. A delete asks first, because the remaining copy can be the last one. If a backup again fails, use **Status > Retry failed files**. Tap **Back to notification** (or Back) to return.
4. Tap **OK** to close. OK only confirms that you saw the files; it deletes, restores and uploads nothing.
   - Files that you can still restore or back up again stay listed under **Missing files** in the Status tab. Tap **View missing files** to open them again.
   - Files gone from both phone and NAS leave the list and the count, because nothing can be done about them. If such a file comes back on the phone or the NAS, the app handles it again.
   - If a file that you confirmed earlier is now gone from both, the app warns you again.

### When you delete photos on the NAS yourself
The app sees that a backed-up file is missing on the NAS, not who removed it. It reports the file as missing and does not upload it again by itself: you may have deleted it on purpose, and then the app would undo your choice at every backup.

When files on your phone are no longer on the NAS, **Back up now** first asks what to do. This also applies to files that you confirmed with **OK** before. No backup starts before you answer.
- **Also back up these 3**: queues these files again and starts one backup, for these and the new files. With one missing file the button says **Also back up this file**.
- **Skip these 3**: starts the normal backup. The missing files stay listed, and the app asks again the next time. With one missing file the button says **Skip this file**.
- **Cancel**: starts nothing and changes nothing.

The question does not count files that you excluded, files of an extra folder that is no longer in the settings, or videos while **Include videos** is off. If the app cannot read your exclusions, it says so and queues no missing files. The number can then include files that you excluded. You can still choose **Skip these 3**. Automatic backups never ask and never upload these files again without your consent.

## Browse the NAS gallery

### View folders and media
1. Open the **NAS** tab.
2. Tap folders to browse year/month structure.
3. Tap a photo or video to open it in the full-screen viewer.
4. In the full-screen viewer, swipe up/down to browse other items. Swipe left deletes, after a question (the delete can be permanent, see [Use the NAS recycle bin](#use-the-nas-recycle-bin)); swipe right locks.
5. To zoom a photo, spread two fingers or double-tap it. Drag to move the zoomed photo. While it is zoomed, a swipe does not delete, lock or show another item; the buttons still work. Double-tap again or pinch to zoom out. With TalkBack, use the actions **Zoom in** and **Zoom out**. Videos do not zoom.

### Index existing NAS photos
1. In the **NAS** tab menu, choose **Index existing NAS photos**, or long-press a folder and choose **Index this folder**. The folder must be the configured photo backup root or a folder inside it.
2. Read the explanation and start the scan. The app reads files in place. It does not move, upload, delete, or change files, folders, or dates. Other backup roots are not scanned.
3. Watch progress or cancel. Resume a stopped scan when the NAS and its configured scope are available. To choose another folder instead, discard the paused unfinished scan. Indexed results and original protection remain. Scanning reads file contents and follows the Wi-Fi preference. Hidden and NAS system folders, including the database backup folder, are not scanned.
4. In **Differences**, use **Check content on phone** for an indexed path. The app compares originals by size and SHA-256, not filenames. An incomplete or unreadable phone check gives Unknown, not Only on NAS. The indexed comparison is view-only.
5. The indexed inventory counts distinct physical NAS paths and can be partial or historical. It is separate from tracked **On NAS (last verification)** records. A later backup reuses a copy only after a fresh safety check.
6. Indexed pre-existing files are protected from automatic backup moves and replacement. Older app backups without recorded upload provenance are protected too. Explicit NAS deletion asks for confirmation and makes fresh checks.

### Lock or unlock media
1. While viewing a photo full-screen, tap **Lock** (or swipe right) to prevent accidental deletion.
2. A locked photo shows a grey **Locked** button in the viewer. Swipe right does nothing on a locked photo. The viewer has no unlock button.
3. To unlock, long-press the item in the gallery and choose unlock from the menu.
4. Locked items show a lock icon in the gallery.

### Share media

In the Phone or NAS tab, open an item and tap Share, or long-press, tap Select, choose more and tap Share.

1. In the NAS gallery, tap a photo to view it full-screen.
2. Tap **Share** to send the photo or video to another app.
3. The file is temporarily fetched from the NAS to your phone, then shared.
4. The temporary copy stays in the cache until the app starts again and cleans up copies older than 1 day.

## Manage media

### Check NAS status from the phone viewer
1. Open the **Phone** tab and tap a photo or video.
2. The viewer shows whether its NAS copy is present, missing, in an earlier NAS folder or unknown. This is the last known backup or verification status, not a new NAS check.

To show new photos or videos at once, tap **Refresh** at the top of the **Phone** tab. The list scrolls to the top when the scan is done.

### Delete from phone (swipe in Phone tab)
1. Open the **Phone** tab and tap a photo to view it full-screen.
2. **Swipe left** to delete the photo. You can tap **Undo** to restore it (available for about 5 seconds).
3. **Swipe right**: locks a photo (see [Lock or unlock media](#lock-or-unlock-media) for how to unlock).
4. Set the **swipe setting** in Settings > Synchronization > Swipe left in Phone tab. What happens to the NAS copy depends on your **swipe setting** (default: "delete only if on NAS"):
   - **Delete only from phone**: removes from phone (to Android trash); NAS copy stays.
   - **Delete only if on NAS**: deletes from phone only if the current version is already safely on NAS; otherwise the photo stays and the app shows why (not yet safely on NAS, also when the copy is in an earlier NAS folder; changed after the backup; or a delete of its NAS copy is running or still open in the NAS delete queue).
     The app does not contact the NAS before it deletes. It uses its last backup record and the last NAS check, so this also works offline. If something outside the app removed the NAS file after that check, the app does not know yet and the delete goes on; the next successful check then lists the photo as deleted from both phone and NAS. If you are not sure the NAS copy is still there, tap **Status > Verify NAS** first. The photo stays in Android's trash for 30 days.
   - **Delete from both**: removes from phone (to Android trash) and removes from NAS once the NAS can be reached. The NAS delete can be permanent, see [Use the NAS recycle bin](#use-the-nas-recycle-bin).
   - **Always ask**: prompts you to choose delete phone only, or delete from both phone and NAS.
5. **If the NAS copy is locked, shared with another photo, or in an earlier NAS folder**: the NAS copy is kept and the app shows why. The phone copy is still deleted.
6. **After the undo window** (about 5 seconds): the phone copy is in Android's trash (recoverable from there for 30 days). The NAS file waits in a queue on this phone and is deleted when the NAS can be reached, also after the app restarted. Right before that the app checks it again (same NAS, same content, no other backup record refers to it, not locked); if anything changed, it is kept. Android decides the exact time: the app tries after a backup or NAS check, when you open it, and while the NAS cannot be reached again after 15 minutes, then less often (at most every 6 hours); with **Wi-Fi only** it waits for Wi-Fi. When you start a restore of the photo before that, the NAS deletion is paused; a completed restore cancels it. If the restore fails, the NAS file stays kept until you choose. A NAS deletion already sent cannot be stopped. It can be permanent, see [Use the NAS recycle bin](#use-the-nas-recycle-bin).

### If you leave the app during a phone delete
- If you are still away when the undo time ends (about 5 seconds), the delete waits. When you return, you get a new **Undo** (about 5 seconds). Then the delete runs. This applies to one photo, to a selection, and to **Also delete from phone** in the NAS tab.
- If more deletes wait, they come back one after the other, each with its own **Undo**.
- If you return before the undo time ends, nothing changes: the delete runs when that time ends, without a new **Undo**.
- After a wait, the app checks the photos again. If a photo changed, is gone or cannot be read, the app deletes nothing of that delete, tells you so and shows the photo again.
- If Android closes the app completely while a delete waits, the delete is dropped. The photo stays on the phone and the NAS. Delete it again if you still want to.
- A delete only from the NAS does not wait for you to return.

### Delete a selection from phone (Phone tab)
1. In the **Phone** tab, long-press a photo, tap **Select**, then tap other photos/videos to add them.
2. Tap the **trash** button in the selection bar.
3. Your **swipe setting** applies to every selected item. With **Always ask**, choose once for the whole selection; each option shows how many items go from the phone, how many files go from the NAS, which NAS copies are kept and why, and which items are left out.
4. Locked items, and items not yet safely on NAS with "delete only if on NAS", are left out and stay on the phone.
5. Tap **Undo** in the notice to cancel the whole selection (available for about 5 seconds).
6. Android may ask you to confirm. On Android 12 or newer, grant "Manage media" to skip Android's confirmation. A NAS copy is queued for deletion only when every phone file that uses it is in Android's trash; it is deleted when the NAS can be reached.
7. If not everything was deleted (for example you declined, an app update started, or the result is unknown), the app shows one notice with the counts. Select the remaining items again to try again.

### Delete from NAS (gallery)
1. Open the **NAS** tab and tap a photo or video to view it full-screen.
2. **Swipe left** to delete it from the NAS (or tap the red delete button at the bottom).
3. If the item is locked, the app shows "Locked" and prevents deletion. To unlock, go back to the gallery and long-press the item, then choose unlock from the menu.
4. The app always asks before it deletes. If it knows no copy on the phone, tap **Delete from NAS** to confirm or **Cancel** to keep the file. A protected original has its own confirmation. The question also tells whether the app found a recycle bin folder on the NAS; you do not have to wait for this. If there is a copy on the phone, the app asks what to do with it; every choice deletes the NAS file:
   - **Also delete from phone**: remove from phone.
   - **Keep on phone, don't back up anymore**: keep on phone but exclude from future backups.
   - **Keep on phone, back up again next time**: keep on phone and allow re-backing-up later.
   - **Keep on phone, no backup while the photo is excluded**: shown instead of these two when you excluded the photo from the app. It is backed up again only after you include it again.
5. If the phone copy is locked or is a non-MediaStore file (not managed by Photos app), the **Also delete from phone** option is greyed out. You can still delete the NAS copy by choosing either "Keep on phone…" option.
6. After you confirm or choose the phone action, a **Undo** button appears (available for about 5 seconds) to cancel the NAS deletion. After that window, the app cannot undo the deletion. With **Also delete from phone**, the NAS file is deleted when the NAS can be reached, after Android confirmed the phone copy is in its trash.

**Important**: a NAS deletion is permanent when the NAS recycle bin is off. See [Use the NAS recycle bin](#use-the-nas-recycle-bin). Phone deletions go to Android's trash (recoverable for 30 days). See [features.md: Important scope note](features.md#important-scope-note).

### Use the NAS recycle bin
On a Synology NAS, DSM can keep deleted files in a recycle bin. We tested one case: a backup folder in the DSM home folder, with the recycle bin of the shared folder `homes` on. A file deleted over SFTP then goes to `home/#recycle`.

The rest of this section is general DSM behaviour that we did not test: other shared folders, the DSM menu steps, the schedule, and that a delete is permanent when the recycle bin is off. Try it with a test file first.

**Turn it on** (as a DSM administrator, before you delete):
1. In DSM, open **Control Panel** > **Shared Folder**.
2. Select the shared folder that contains your backup folder. For a backup folder in your DSM home folder this is `homes`.
3. Click **Edit** and turn on **Enable Recycle Bin**. Save the change.

**Find a deleted file**:
1. Open **File Station** in DSM.
2. Open the folder `#recycle`:
   - Backup folder in your DSM home folder: `home/#recycle`.
   - Backup folder in another shared folder: `#recycle` directly in that shared folder, for example `photo/#recycle`.
3. Move or copy the file back to its folder.

**Know the limits**:
- DSM can empty the recycle bin on a schedule. Look in **Control Panel** > **Task Scheduler**. After that the files are gone.
- When you delete, the app only looks whether the folder `#recycle` is there. The folder can stay after the recycle bin was turned off, so a found folder is no guarantee. If access to the recycle bin is only for administrators, the app may not see it.
- The app does not show, move, restore or empty files in `#recycle`.

### Compare phone and NAS
1. Open **Status** and tap **Differences between phone and NAS**.
2. Tap **Refresh** to make the first comparison. After restart the last saved comparison is shown, even when the NAS is offline, with its original check times. It is marked as saved and may be out of date, even for the same NAS. Changed files may be unknown. New photos and videos are listed under **Only on the phone, not backed up yet** after the app checked the phone. In doubt, for example when a file of the same size is already known on the NAS, the photo stays under **Unknown**. A comparison saved while the NAS setting changes belongs only to its original NAS.
3. Tap a count to filter, then tap a file to page through that group. Tap **Back to overview** to return. A restore attempt pauses any unsent NAS delete for that file, even if the restore does not start or fails. The queue shows the pause.
4. If refresh fails, the saved comparison stays and an error is shown. A changed NAS or a read or save error is also reported. Refresh and reopen a saved group before taking action. Per file, choose **Keep**, **Restore**, **Back up again**, **Delete** or **Delete NAS file**. **Delete** works as in the gallery, with your delete settings and the usual questions. Unknown files and files not backed up yet have only **Keep**. After a backup, tap **Refresh** to compare those files.
5. **Delete NAS file** asks for confirmation and adds the request to the queue at the bottom of the overview. Tap **Cancel** there until it is sent. If it shows **Review needed**, check the NAS yourself, then tap **Seen: close**. You can do this only one hour after the request was sent, because the NAS may still finish the delete. Closing undoes nothing and does not try again. The app then treats the NAS copy as missing until a NAS check finds it.
6. A photo that another app removed from the phone before this app backed it up cannot be recovered. Keep automatic phone cleanup in other apps turned off.

## Restore to phone

### Restore from NAS
1. Open the **NAS** tab and browse to a photo, video, or folder. The app shows each item's status on the phone with a small icon (present, missing, unknown, or being restored).
2. **For a single photo or video**: long-press to open the menu and tap **Restore to phone**.
3. **For a folder**: long-press and tap **Restore folder to phone** (includes subfolders).
4. **For multiple photos/videos**: 
   - Long-press one to open the menu.
   - Tap **Select**.
   - Tap other photos/videos to add them to the selection.
   - Tap **Restore** in the selection bar at the bottom.
5. **If file presence is unknown**: the app shows a dialog explaining that restoring unknown files can create duplicates. Choose:
   - **Cancel**: do not restore.
   - **Restore anyway**: also download the unknown and missing files (can create duplicates).
   - **Only missing** (appears if some files are definitely missing): download only the definitely missing files, skip unknown and already present.
6. The app starts the restore in the background, skipping files already on the phone or already queued for restore. While restoring, the app shows progress on the NAS tab. When complete, a notification shows the final count: "Restored: N. Already on phone: N. Failed: N."

### Find out whether a file with a question mark is on the phone
A question mark means the app cannot prove whether the phone has the file, for example because this app did not back it up.
1. Open the **NAS** tab and tap the photo or video to open it full-screen. The status and its reason show under the file name.
2. Tap **Search on phone**. The app checks the whole phone gallery and compares the content of phone files of the same size with the NAS file. The progress shows the bytes compared. Tap **Cancel**, close the viewer or swipe to another file to stop.
3. The result replaces the question mark in the viewer and on the tile: **Found on the phone**, **Not found in phone gallery**, or **Unknown** with the reason (for example no access, memory card not available, or the file changed during the search). Fix the reason and try again.
4. The search does not delete, restore or upload anything. Results stay until the next phone scan.

## Database backup

### Enable or disable
1. Open **Settings** > **App data**.
2. Toggle **Save app database to NAS daily** on or off.
3. When on, the app saves its database (what is on the NAS, locked status, exclusions) to `photomanager backup` folder on the NAS daily (maximum once per day, only after a successful backup).

### Back up now
1. Tap **Save to the NAS now** to save immediately what is switched on in **App data**.
2. The app shows the label **Last database backup:** with the timestamp of the last successful database backup.

### Restore database
1. When first connecting to a NAS with existing database backups, the app offers to restore one.
2. In Settings > **App data**, tap **Restore database...** to choose a snapshot.
3. Select a date and tap **Restore database...**, then confirm. If a backup runs, the app says so and the restore starts by itself when that backup is done. Tap **Cancel** to stop waiting; nothing is restored then. If the NAS settings changed after the list was made, nothing is restored and you choose again.
4. The app merges the data by SHA-256 hash: nothing is overwritten; exclusions and locked status from the backup are restored.
5. If files have the same name and size as excluded files from the backup (but no SHA match), the app shows an **Excluded files?** dialog. Choose:
   - **Keep excluded**: keep those files excluded from uploads.
   - **Back up anyway**: remove the exclusion and allow uploads.
6. After restore, re-backing-up or restoring files is offered if needed.

## Settings backup

### Enable or disable
1. Open **Settings** > **App data**.
2. Toggle **Save the settings to NAS daily** (on by default). Turning it off makes no new copies and deletes no old ones.
3. The settings contain the connection details (NAS addresses, ports and username) and NAS folders, but never the password.
4. With the database backup on, the settings are saved together with each database backup. With it off, the settings are saved alone, at most once per day. **Save to the NAS now** then saves the settings only. With both off, the button is disabled; the photo backup goes on.

### Restore settings
1. In Settings > **App data**, tap **Restore settings**.
2. Choose a version and tap **Review**. You see each change first.
3. Check the parts to restore. Connection and NAS folders start unchecked; check them only when you want them.
4. Tap **Restore selected**. If a backup runs, the app waits for it (at most one minute) and otherwise restores nothing.
5. With a different NAS address, port or username, enter the password and test the connection again. Nothing connects or backs up by itself.
6. For restored phone folders, tap **Choose folder** under **Backup**. Until then, nothing is backed up from them. The app gives back its access to the phone folders that were replaced. If saving says the app has no access any more to a folder, remove the folder and choose it again.
7. If the settings screen shows that settings were saved or restored meanwhile, tap **Load saved settings**.
8. If a message says the language or the backup schedule could not be updated, tap **Try again**.

## Exclude photos from the app

Exclusions leave phone photos and videos out of the backup. They do not delete anything, on the phone or on the NAS, and existing backups stay. Excluded photos and videos in an extra chosen folder are still backed up through that folder. An upload that is running is finished first. Exclusions are not part of the settings backup.

After you set another NAS folder, the backup does not copy excluded photos and videos to it. Their copies in the earlier folder stay, and the **Status** tab shows them as **Excluded, in an earlier NAS folder**. If you include them again, the next backup copies them to the folder that is set now.

### Open the Exclusions screen

1. Open the Settings tab.
2. Tap **Exclusions**. The row shows how many rules there are, or how many damaged exclusions. Before the rules are read, the row shows no summary.

The explanation at the top of the screen says the same: a switch that is on leaves the app or folder out.

### Leave out an app or folder

- Switch an app on to leave out its photos and videos.
- Switch a folder on to leave out its photos and videos. This also covers its subfolders. A subfolder shows "Through" and the folder it goes through, for example "Through DCIM/Camera"; you cannot switch it alone. A folder whose photos are hidden by an app shows "Through" and every app that hides them, or "Partly through" when it also has other photos.
- Folders and apps that are not on the phone now stay in the list, so you can still change them.
- Excluded photos and videos are not backed up and are hidden in the Phone tab.

### Leave out single photos or videos

1. Select photos or videos in the Phone tab and tap **Exclude from the app** (the crossed-out eye icon). They are then hidden in the Phone tab.
2. To include one again, tap **Include again** next to it on the Exclusions screen. If it also shows "Through" and a folder or app, it stays excluded until you switch that off too.
3. To include all of them again, tap **Include all again** and confirm.

If you restore a photo from the NAS after it was removed from the phone, its own exclusion does not come back with it: exclude it again if needed.

### Remove damaged exclusions

If the screen shows damaged exclusions, tap **Remove damaged exclusions** and confirm. The photos they still kept out are backed up again at the next backup.

## Privacy and security

1. Open **Settings > Privacy and security**.
2. **Block screen capture** is on by default for new and existing installations. It blocks normal screenshots, screen recordings and casting across the app. **Share photo** still works.
3. Turn the switch off to make your own screenshots or recordings. Turn it on again to block capture. Changes take effect immediately and persist after restart.
4. This protects the display, not the original files from other apps with photo access, root or an external camera. The choice stays on this phone; settings backups do not include or restore it.

## Language and consent

### Change language
1. Open **Settings** (the main settings screen with tabs at the bottom).
2. On the Settings main menu, see the **Language** heading followed by radio button choices: **Nederlands** or **English**.
3. Tap to choose. The app switches immediately; preference is saved.

### Accept risk consent
1. When you first launch the app, it shows a **Warning: use at your own risk**.
2. Read the warning carefully.
3. Tap **I am aware of the risks of data loss from using this app and I accept them** to proceed.
4. Or tap **I do not agree** to close the app.
5. Until accepted, the app does not connect to the NAS and no background work starts.
6. The warning is shown again only if the warning version changes (not on every app update).

## App updates

The app can update itself to a newer official release. A test (debug) build is a separate app named Photo Manager TEST and does not get official updates. Install the official version from the download page; it installs next to the test version, and both have their own settings. Give the test version its own test folder on the NAS. Deleting a photo in the test version moves the real photo on the phone to the Android trash; it is the same photo that the official app shows. Test builds named Photo Manager (without TEST) still have the official package name: after a database backup, remove them yourself before you install the release. The app never removes anything itself.

### Install an update
1. When a new version is found, the app shows a notification and a popup once.
2. Tap **Install** to download it; tap **Later** to hide the popup for this version.
3. If Android asks, tap **Give permission** and allow **Install unknown apps** for Photo Manager, then go back. On Android 11 Android can close the app: open it again and tap **Install** again.
4. Confirm the installation in Android's screen. Android then closes the app; open it again to use the new version. Settings and data stay.
5. If a backup, restore, delete or database import runs, the app tells you to wait; tap **Try again** after it is done.
6. While an install waits for you, a delete or database import that you start is not done: the app says so, nothing changes, and you start it again after the update. Backups and restores in the background start later by themselves; a waiting restore keeps its list of files.
7. If the app says that Android still has the installation open, confirm or cancel it in Android's screen, or tap **Stop**. Backups and other work wait until Android has ended it. The app shows this each time you open it, also when you chose **Later** for the update, and a notification tells you when a backup or restore waits for it.

### Turn off or check yourself
1. Open **Settings → App updates**.
2. Switch off **Look for a new version every day** to stop the daily contact with GitHub (GitHub sees your IP address when the app checks).
3. Tap **Look now** to check yourself, and **Install** when a newer version is shown.
4. Tap **How-to guide**, **Features** or **Releases on GitHub** to open that page on GitHub in your browser. If a page is not published or your account has no access, GitHub may show "not found". Private pages may require sign-in. If the app says it could not open the page, check that a browser is enabled and try again.

**Note**: The app is a management tool, not a guaranteed backup. See [features.md: Important scope note](features.md#important-scope-note). Always keep independent, versioned backups outside this app.

## Future features
- SSH key login alternative
- VPN requirement for outside-home backups
- Scheduled restore with exclusions
- Person, label, and place recognition
- Alternative backup targets (OneDrive, Dropbox, Google Photos)

See [ROADMAP.md](../ROADMAP.md) for details.
