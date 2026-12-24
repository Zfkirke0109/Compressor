package compress.joshattic.us

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Makes a finished copy's sound end exactly where its source's does.
 *
 * Neither muxer writes the end padding of the track it copies: Media3's and the platform's both
 * write the length of the sound to the nearest 1/10,000 s, and the platform reads what that is off
 * by as padding ([Mp4AudioEdit]). The verifier wants the source's value and nothing near it, so
 * the value is written into the finished file. A file it cannot be written into is left as it is,
 * and refused for it.
 */
internal object AudioEndPadding {

    /** What the platform read from the copy, in samples, and what it was then made to say. */
    data class Restored(val before: Int, val source: Int)

    /** Null when the copy already ends right, when it is no copy of this sound, or when nothing could be written. */
    fun restore(context: Context, source: Uri, copy: File): Restored? = runCatching {
        val (wanted, written) = AudioTrackIdentity.configurations(context, source, copy) ?: return null
        val padding = toWrite(wanted, written) ?: return null
        val rate = written.sampleRate ?: return null
        if (Mp4AudioEdit.endBefore(copy, padding, rate)) Restored(written.encoderPadding ?: 0, padding) else null
    }.getOrNull()

    /** The source's padding, for a copy that is configured like it in everything else. */
    fun toWrite(source: AudioTrackIdentity.Config, copy: AudioTrackIdentity.Config): Int? =
        if (AudioTrackIdentity.Config.differOnlyInEncoderPadding(source, copy)) source.encoderPadding ?: 0 else null
}
