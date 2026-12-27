package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.restore.RestoreTarget

/** The phone's media library as far as restoring needs it; behind an interface so restoring is testable on the JVM. */
interface PhoneMediaStore {
    /** True when the media item at [uri] still exists on the phone. */
    fun exists(uri: String): Boolean

    /** True when [folder] (RELATIVE_PATH, ending with `/`) already holds a finished file [name] of [size] bytes. */
    fun hasFile(folder: String, name: String, size: Long): Boolean

    /**
     * A pending (not yet visible) item [name] in [folder]; continues the data of an earlier interrupted restore when
     * one is left. [RestoreTarget.commit] makes it visible, [RestoreTarget.discard] removes it.
     */
    fun pending(folder: String, name: String, kind: MediaKind): RestoreTarget
}
