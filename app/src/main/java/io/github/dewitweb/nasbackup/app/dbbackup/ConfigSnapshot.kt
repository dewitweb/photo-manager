// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** A config snapshot that cannot be used: damaged, too large or with an unexpected content. */
open class InvalidConfigSnapshotException(message: String) : IOException(message)

/** A config snapshot made by a newer app version with a format this version cannot read. */
class NewerConfigSnapshotException(val version: Int) :
    InvalidConfigSnapshotException("Config snapshot format $version is newer than this app")

/** A parsed config snapshot plus the fields this version does not know and ignored (as paths like `backup.newOption`). */
data class ParsedConfigSnapshot(val snapshot: ConfigSnapshot, val ignoredFields: List<String>)

/**
 * The portable app preferences, as a whitelist of explicit values. Holds no secrets, permission grants or runtime data:
 * no password, host key fingerprint, folder tree URIs, risk consent, installation ID, backup results or dismissed messages.
 * Every field but [configBackupEnabled] and [sharedDir] is required in the JSON, so a missing value never falls back to a default. An instance is always valid.
 */
data class ConfigSnapshot(
    val addresses: List<NasAddress>,
    val username: String,
    val photoBaseDir: String,
    val photoFolderPerApp: Boolean,
    val folderBaseDir: String,
    val wifiOnly: Boolean,
    val chargingOnly: Boolean,
    val includeVideos: Boolean,
    val dbBackupEnabled: Boolean,
    val nasContinuous: Boolean,
    val phoneByFolder: Boolean,
    val folderSortDescending: Boolean,
    val phoneSwipeDelete: PhoneDeleteMode,
    /**
     * Names of the extra folders, in order, exactly as shown in the app; their tree URIs are a grant of this phone and are
     * not part of the snapshot. A name is never used as a path as is: the backup makes it safe with
     * [RemotePaths.sanitizeSegmentUnique], so spaces, `..` or `/` in a name cannot leave the folder base folder.
     */
    val folderNames: List<String>,
    val language: AppLanguage,
    /** The user's choice to check once a day for a new app version. */
    val dailyUpdateCheck: Boolean,
    /**
     * The settings backup itself; optional, as snapshots made before it was added lack it. Null: not
     * saved, so restoring keeps this phone's choice. When present it must be true or false.
     */
    val configBackupEnabled: Boolean? = null,
    /**
     * The folder for shared copies; optional like [configBackupEnabled], empty when sharing is off. An overlap with a
     * backup folder is no reason to refuse the snapshot: [NasSettings.problems] reports it after restoring.
     */
    val sharedDir: String? = null,
) {
    init {
        problem()?.let { throw IllegalArgumentException(it) }
    }

    /** Fails with [InvalidConfigSnapshotException] when the JSON would exceed [MAX_JSON_BYTES]. */
    fun toJson(): String {
        val out = StringWriter()
        JsonWriter(out).use { w ->
            w.setIndent("  ")
            w.beginObject()
            w.name(TYPE).value(TYPE_VALUE)
            w.name(FORMAT_VERSION).value(FORMAT.toLong())
            w.name(CONNECTION).beginObject()
            w.name(ADDRESSES).beginArray()
            addresses.forEach { w.beginObject().name(HOST).value(it.host).name(PORT).value(it.port.toLong()).endObject() }
            w.endArray()
            w.name(USERNAME).value(username)
            w.endObject()
            w.name(TARGETS).beginObject()
            w.name(PHOTO_BASE_DIR).value(photoBaseDir)
            w.name(PHOTO_FOLDER_PER_APP).value(photoFolderPerApp)
            w.name(FOLDER_BASE_DIR).value(folderBaseDir)
            sharedDir?.let { w.name(SHARED_DIR).value(it) }
            w.endObject()
            w.name(BACKUP).beginObject()
            w.name(WIFI_ONLY).value(wifiOnly)
            w.name(CHARGING_ONLY).value(chargingOnly)
            w.name(INCLUDE_VIDEOS).value(includeVideos)
            w.name(DB_BACKUP_ENABLED).value(dbBackupEnabled)
            configBackupEnabled?.let { w.name(CONFIG_BACKUP_ENABLED).value(it) }
            w.endObject()
            w.name(GALLERY).beginObject()
            w.name(NAS_CONTINUOUS).value(nasContinuous)
            w.name(PHONE_BY_FOLDER).value(phoneByFolder)
            w.name(FOLDER_SORT_DESCENDING).value(folderSortDescending)
            w.name(PHONE_SWIPE_DELETE).value(phoneSwipeDelete.name)
            w.endObject()
            w.name(FOLDERS).beginArray()
            folderNames.forEach { w.beginObject().name(NAME).value(it).endObject() }
            w.endArray()
            w.name(APP).beginObject()
            w.name(LANGUAGE).value(language.tag)
            w.name(DAILY_UPDATE_CHECK).value(dailyUpdateCheck)
            w.endObject()
            w.endObject()
        }
        val json = out.toString()
        if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) throw InvalidConfigSnapshotException("Config snapshot too large")
        return json
    }

    private fun problem(): String? = when {
        addresses.size > MAX_ADDRESSES -> "Too many addresses"
        addresses.any { it.host.length > MAX_TEXT_CHARS || NasAddress.parse(it.toString()) != it } -> "Bad address"
        !isCleanText(username) -> "Bad username"
        !isValidDirOrEmpty(photoBaseDir) -> "Bad photo folder"
        !isValidDirOrEmpty(folderBaseDir) -> "Bad folder base folder"
        !sharedDir.isNullOrEmpty() && !(isCleanText(sharedDir) && NasSettings.isValidSharedDir(sharedDir)) -> "Bad shared folder"
        folderNames.size > MAX_FOLDERS -> "Too many folders"
        folderNames.any { !isValidFolderName(it) } -> "Bad folder name"
        // Same rule as NasSettings: two names that end up in the same NAS folder would replace each other's files.
        folderNames.map { RemotePaths.sanitizeSegmentUnique(it).lowercase() }.let { it.size != it.toSet().size } -> "Duplicate folder name"
        else -> null
    }

    companion object {
        const val FORMAT = 1
        const val MAX_JSON_BYTES = 16 * 1024
        const val MAX_ADDRESSES = 16
        const val MAX_FOLDERS = 32
        private const val MAX_TEXT_CHARS = 255
        private const val MAX_DEPTH = 8

        private const val TYPE = "type"
        private const val TYPE_VALUE = "nas-backup-config"
        private const val FORMAT_VERSION = "formatVersion"
        private const val CONNECTION = "connection"
        private const val ADDRESSES = "addresses"
        private const val HOST = "host"
        private const val PORT = "port"
        private const val USERNAME = "username"
        private const val TARGETS = "targets"
        private const val PHOTO_BASE_DIR = "photoBaseDir"
        private const val PHOTO_FOLDER_PER_APP = "photoFolderPerApp"
        private const val FOLDER_BASE_DIR = "folderBaseDir"
        private const val SHARED_DIR = "sharedDir"
        private const val BACKUP = "backup"
        private const val WIFI_ONLY = "wifiOnly"
        private const val CHARGING_ONLY = "chargingOnly"
        private const val INCLUDE_VIDEOS = "includeVideos"
        private const val DB_BACKUP_ENABLED = "dbBackupEnabled"
        private const val CONFIG_BACKUP_ENABLED = "configBackupEnabled"
        private const val GALLERY = "gallery"
        private const val NAS_CONTINUOUS = "nasContinuous"
        private const val PHONE_BY_FOLDER = "phoneByFolder"
        private const val FOLDER_SORT_DESCENDING = "folderSortDescending"
        private const val PHONE_SWIPE_DELETE = "phoneSwipeDelete"
        private const val FOLDERS = "folders"
        private const val NAME = "name"
        private const val APP = "app"
        private const val LANGUAGE = "language"
        private const val DAILY_UPDATE_CHECK = "dailyUpdateCheck"

        /**
         * The portable part of [settings], with text values as [io.github.dewitweb.nasbackup.app.settings.SettingsRepository]
         * stores them (username and NAS folders trimmed; tabs and line breaks in folder names become spaces, other
         * characters of a folder name are kept). Throws [IllegalArgumentException]
         * when a value cannot be part of a snapshot, for example a photo folder that is not an absolute NAS path.
         */
        fun from(settings: NasSettings, language: AppLanguage, dailyUpdateCheck: Boolean) = ConfigSnapshot(
            addresses = settings.addresses,
            username = settings.username.trim(),
            photoBaseDir = settings.photoBaseDir.trim(),
            photoFolderPerApp = settings.photoFolderPerApp,
            folderBaseDir = settings.folderBaseDir.trim(),
            sharedDir = settings.sharedDir.trim(),
            wifiOnly = settings.wifiOnly,
            chargingOnly = settings.chargingOnly,
            includeVideos = settings.includeVideos,
            dbBackupEnabled = settings.dbBackupEnabled,
            configBackupEnabled = settings.configBackupEnabled,
            nasContinuous = settings.nasContinuous,
            phoneByFolder = settings.phoneByFolder,
            folderSortDescending = settings.folderSortDescending,
            phoneSwipeDelete = settings.phoneSwipeDelete,
            folderNames = settings.folders.map { it.name.replace('\t', ' ').replace('\n', ' ') },
            language = language,
            dailyUpdateCheck = dailyUpdateCheck,
        )

        /**
         * Strict: at most [MAX_JSON_BYTES] of valid UTF-8 with one JSON object, no duplicate keys, all known fields present
         * with the right type and range. A newer [FORMAT] gives [NewerConfigSnapshotException]; unknown fields of this
         * format are ignored and listed in [ParsedConfigSnapshot.ignoredFields].
         */
        fun parse(bytes: ByteArray): ParsedConfigSnapshot {
            if (bytes.size > MAX_JSON_BYTES) throw InvalidConfigSnapshotException("Config snapshot too large")
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                throw InvalidConfigSnapshotException("Config snapshot is not UTF-8")
            }
            return parse(text)
        }

        fun parse(json: String): ParsedConfigSnapshot {
            if (json.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) throw InvalidConfigSnapshotException("Config snapshot too large")
            val tree = try {
                StrictJson.parseObject(json)
            } catch (e: IOException) {
                throw e as? InvalidConfigSnapshotException ?: InvalidConfigSnapshotException("Unreadable config snapshot: ${e.message}")
            } catch (e: IllegalStateException) {
                throw InvalidConfigSnapshotException("Unreadable config snapshot: ${e.message}")
            }
            val ignored = mutableListOf<String>()
            val root = Fields(tree, "", ignored)
            if (root.string(TYPE) != TYPE_VALUE) throw InvalidConfigSnapshotException("Not a config snapshot")
            val format = root.int(FORMAT_VERSION, 1..Int.MAX_VALUE)
            if (format > FORMAT) throw NewerConfigSnapshotException(format)
            val connection = root.obj(CONNECTION)
            val addresses = connection.array(ADDRESSES, MAX_ADDRESSES).map { a ->
                a.finish(NasAddress(a.string(HOST), a.int(PORT, 1..65535)))
            }
            val targets = root.obj(TARGETS)
            val backup = root.obj(BACKUP)
            val gallery = root.obj(GALLERY)
            val app = root.obj(APP)
            val swipe = gallery.string(PHONE_SWIPE_DELETE)
            val languageTag = app.string(LANGUAGE)
            val snapshot = try {
                ConfigSnapshot(
                    addresses = addresses,
                    username = connection.finish(connection.string(USERNAME)),
                    photoBaseDir = targets.string(PHOTO_BASE_DIR),
                    photoFolderPerApp = targets.bool(PHOTO_FOLDER_PER_APP),
                    folderBaseDir = targets.string(FOLDER_BASE_DIR),
                    sharedDir = targets.finish(targets.optionalString(SHARED_DIR)),
                    wifiOnly = backup.bool(WIFI_ONLY),
                    chargingOnly = backup.bool(CHARGING_ONLY),
                    includeVideos = backup.bool(INCLUDE_VIDEOS),
                    dbBackupEnabled = backup.bool(DB_BACKUP_ENABLED),
                    configBackupEnabled = backup.finish(backup.optionalBool(CONFIG_BACKUP_ENABLED)),
                    nasContinuous = gallery.bool(NAS_CONTINUOUS),
                    phoneByFolder = gallery.bool(PHONE_BY_FOLDER),
                    folderSortDescending = gallery.finish(gallery.bool(FOLDER_SORT_DESCENDING)),
                    phoneSwipeDelete = PhoneDeleteMode.entries.firstOrNull { it.name == swipe }
                        ?: throw InvalidConfigSnapshotException("Unknown swipe delete mode"),
                    folderNames = root.array(FOLDERS, MAX_FOLDERS).map { it.finish(it.string(NAME)) },
                    language = AppLanguage.entries.firstOrNull { it.tag == languageTag }
                        ?: throw InvalidConfigSnapshotException("Unknown language"),
                    dailyUpdateCheck = app.finish(app.bool(DAILY_UPDATE_CHECK)),
                )
            } catch (e: IllegalArgumentException) {
                throw InvalidConfigSnapshotException(e.message ?: "Bad config snapshot")
            }
            root.finish(Unit)
            return ParsedConfigSnapshot(snapshot, ignored.toList())
        }

        private fun isCleanText(text: String) = text.length <= MAX_TEXT_CHARS && isWellFormed(text) && text == text.trim() &&
            text.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

        /** True when every surrogate in [text] is part of a valid pair, so it encodes to UTF-8 and back unchanged. */
        private fun isWellFormed(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return false
                    i++
                } else if (Character.isLowSurrogate(c)) {
                    return false
                }
                i++
            }
            return true
        }

        /** Empty (not set) or an absolute NAS folder, by the same rule as [NasSettings]; kept exactly as given. */
        private fun isValidDirOrEmpty(dir: String) = dir.isEmpty() ||
            (isCleanText(dir) && dir.startsWith("/") && dir.trim('/').isNotEmpty() && runCatching { RemotePaths.normalizeBaseDir(dir) }.isSuccess)

        /**
         * Any name the settings can store: not empty and without tabs or line breaks (their separators). Spaces at the
         * ends and other characters are kept as they are; see [folderNames] for why that is safe.
         */
        private fun isValidFolderName(name: String) = name.isNotEmpty() && name.length <= MAX_TEXT_CHARS && isWellFormed(name) &&
            name.none { it == '\t' || it == '\n' || it == '\r' }
    }

    /** Typed, checked access to one JSON object; every key read is known, the rest is reported in [ignored] on [finish]. */
    private class Fields(private val values: Map<String, Any?>, private val path: String, private val ignored: MutableList<String>) {
        private val used = HashSet<String>()

        private fun at(key: String) = if (path.isEmpty()) key else "$path.$key"

        private fun raw(key: String): Any? {
            if (!values.containsKey(key)) throw InvalidConfigSnapshotException("Missing ${at(key)}")
            used += key
            return values[key]
        }

        fun string(key: String): String = raw(key) as? String ?: throw InvalidConfigSnapshotException("${at(key)} is not text")

        fun bool(key: String): Boolean = raw(key) as? Boolean ?: throw InvalidConfigSnapshotException("${at(key)} is not true or false")

        /** Null only when [key] is absent; a present value (also null) must be true or false. */
        fun optionalBool(key: String): Boolean? = if (values.containsKey(key)) bool(key) else null

        /** Null only when [key] is absent; a present value (also null) must be text. */
        fun optionalString(key: String): String? = if (values.containsKey(key)) string(key) else null

        fun int(key: String, range: IntRange): Int {
            val text = (raw(key) as? StrictJson.Number)?.text ?: throw InvalidConfigSnapshotException("${at(key)} is not a number")
            val value = text.toIntOrNull()
            if (value == null || value.toString() != text || value !in range) throw InvalidConfigSnapshotException("Bad ${at(key)}")
            return value
        }

        fun obj(key: String): Fields {
            @Suppress("UNCHECKED_CAST")
            val map = raw(key) as? Map<String, Any?> ?: throw InvalidConfigSnapshotException("${at(key)} is not an object")
            return Fields(map, at(key), ignored)
        }

        fun array(key: String, max: Int): List<Fields> {
            val list = raw(key) as? List<*> ?: throw InvalidConfigSnapshotException("${at(key)} is not a list")
            if (list.size > max) throw InvalidConfigSnapshotException("Too many items in ${at(key)}")
            return list.mapIndexed { i, item ->
                @Suppress("UNCHECKED_CAST")
                val map = item as? Map<String, Any?> ?: throw InvalidConfigSnapshotException("${at(key)}[$i] is not an object")
                Fields(map, "${at(key)}[$i]", ignored)
            }
        }

        /** Call after the last read of this object; returns [result] so it can wrap that read. */
        fun <T> finish(result: T): T {
            values.keys.filterNot { it in used }.forEach { ignored += at(it) }
            return result
        }
    }

    /**
     * Reads one JSON object into maps, lists, strings, booleans, [Number]s and nulls with the platform's strict
     * [JsonReader], and rejects what it lets through: duplicate keys, nesting deeper than [MAX_DEPTH] and trailing content.
     */
    private object StrictJson {
        /** A number exactly as written, so that `22.0` or `2e1` is never silently taken as a whole number. */
        class Number(val text: String)

        fun parseObject(json: String): Map<String, Any?> {
            val reader = JsonReader(StringReader(json))
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw InvalidConfigSnapshotException("Config snapshot is not an object")
            val root = readObject(reader, 1)
            if (reader.peek() != JsonToken.END_DOCUMENT) throw InvalidConfigSnapshotException("Content after config snapshot")
            return root
        }

        private fun readObject(reader: JsonReader, depth: Int): Map<String, Any?> {
            if (depth > MAX_DEPTH) throw InvalidConfigSnapshotException("Config snapshot nested too deep")
            val map = LinkedHashMap<String, Any?>()
            reader.beginObject()
            while (reader.hasNext()) {
                val key = wellFormed(reader.nextName())
                if (map.containsKey(key)) throw InvalidConfigSnapshotException("Duplicate key $key")
                map[key] = readValue(reader, depth)
            }
            reader.endObject()
            return map
        }

        private fun readArray(reader: JsonReader, depth: Int): List<Any?> {
            if (depth > MAX_DEPTH) throw InvalidConfigSnapshotException("Config snapshot nested too deep")
            val list = ArrayList<Any?>()
            reader.beginArray()
            while (reader.hasNext()) list += readValue(reader, depth)
            reader.endArray()
            return list
        }

        private fun readValue(reader: JsonReader, depth: Int): Any? = when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readObject(reader, depth + 1)
            JsonToken.BEGIN_ARRAY -> readArray(reader, depth + 1)
            JsonToken.STRING -> wellFormed(reader.nextString())
            JsonToken.NUMBER -> Number(reader.nextString())
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> reader.nextNull().let { null }
            else -> throw InvalidConfigSnapshotException("Unexpected JSON content")
        }

        /** [JsonReader] decodes `\ud800` escapes to lone surrogates; those are not valid Unicode text. */
        private fun wellFormed(text: String): String =
            if (isWellFormed(text)) text else throw InvalidConfigSnapshotException("Invalid Unicode in config snapshot")
    }
}
