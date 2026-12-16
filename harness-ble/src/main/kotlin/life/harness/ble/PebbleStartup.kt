package life.harness.ble

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import life.harness.live.VoiceStore
import life.harness.runtime.VoiceRuntime
import life.harness.runtime.WatchInstaller
import java.security.SecureRandom

/** Present only in the paired companion's opt-in debug build. No exported provider API. */
class PebbleStartup : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context ?: return false
        VoiceRuntime.get(app).attach(object : WatchInstaller {
            private val random = SecureRandom()
            override val fingerprint = "dae42da42fe413f5bc139c62ace7d7c929508128e74178f086f9652d959b6049"
            override fun install(peerFor: (String) -> VoiceStore?): () -> Unit =
                installHarnessBridge(fingerprint, {
                    var n: UInt
                    do { n = random.nextInt().toUInt() } while (n == 0u)
                    n
                }, peerFor)
        })
        return true
    }

    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
