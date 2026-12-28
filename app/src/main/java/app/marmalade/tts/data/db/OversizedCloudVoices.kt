package app.marmalade.tts.data.db

import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import app.marmalade.tts.data.CloudApiVoiceCatalog
import app.marmalade.tts.data.cloud.CloudProviders

/**
 * Deletes cloud voices no provider list should have put in the table (#469),
 * each time the database opens, so before anything reads it: a row over 2 MB
 * can't be read at all, and every start read them. Versions up to 2.0.0 stored
 * whatever a provider sent; the lists are limited now ([CloudProviders]), and
 * the sync at start puts back the voices that are fine.
 */
internal object OversizedCloudVoices : RoomDatabase.Callback() {

    override fun onOpen(db: SupportSQLiteDatabase) {
        db.execSQL(
            "DELETE FROM voice_meta WHERE engine = ? AND " +
                "(length(id) > $MAX_CHARS OR length(displayName) > $MAX_CHARS OR " +
                "(SELECT COUNT(*) FROM voice_meta WHERE engine = ?) > ${CloudProviders.MAX_VOICES})",
            arrayOf<Any>(CloudApiVoiceCatalog.ENGINE, CloudApiVoiceCatalog.ENGINE),
        )
    }

    /** More than any id made of names within [CloudProviders]' limits. */
    private const val MAX_CHARS = 1_000
}
