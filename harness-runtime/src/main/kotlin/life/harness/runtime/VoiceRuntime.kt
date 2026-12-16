package life.harness.runtime

import android.content.Context
import android.util.AtomicFile
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import life.harness.data.*
import life.harness.live.VoiceStore
import life.harness.voice.OfflineVoice
import life.harness.voice.VoiceException
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The Bluetooth dependency is installed only by the opt-in stock companion debug build. */
interface WatchInstaller {
    val fingerprint: String
    fun install(peerFor: (String) -> VoiceStore?): () -> Unit
}

class VoiceRuntime private constructor(private val app: Context) {
    companion object {
        @Volatile private var instance: VoiceRuntime? = null
        fun get(context: Context): VoiceRuntime = instance ?: synchronized(this) {
            instance ?: VoiceRuntime(context.applicationContext).also { instance = it }
        }
    }

    val speech = OfflineVoice(app)
    private val store by lazy { AndroidVoiceStore.open(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updates = MutableStateFlow(0L)
    val changes = updates.asStateFlow()
    private fun changed() { synchronized(updates) { updates.value++ } }

    @Volatile private var watch: WatchInstaller? = null
    @Volatile private var grant: String? = null
    private var uninstall: (() -> Unit)? = null
    val watchSupported get() = watch != null
    val watchEnabled get() = grant != null
    val watchFingerprint get() = watch?.fingerprint
    private val grantFile = AtomicFile(File(app.noBackupFilesDir, "lh-watch-grant"))
    private val lock = Any()

    fun attach(installer: WatchInstaller) {
        watch = installer
        // ContentProvider runs before Application.onCreate. Avoid WorkManager and Keystore on main.
        scope.launch {
            try {
                synchronized(lock) {
                    val key = recoverGrant(installer)
                    if (key != null && grant == null) activate(installer, key)
                }
            } catch (_: Exception) {
                // Never start a listener if a previous grant cannot be recovered.
            } finally { changed() }
        }
    }

    /** Complete any interrupted revocation before allowing a replacement grant. */
    private fun recoverGrant(installer: WatchInstaller): String? {
        val record = try {
            grantFile.openRead().bufferedReader().use { it.readText() }
        } catch (_: java.io.FileNotFoundException) { return null }
        val key = record.substringAfter('|', "")
        check(Regex("watch-[0-9a-f-]{36}").matches(key))
        if (record == "remove|$key") {
            store.revoke(key)
            grantFile.delete()
            return null
        }
        // A rebuilt PBW needs fresh opt-in. Preserve previously saved notes.
        return key.takeIf { record.substringBefore('|') == installer.fingerprint }
    }

    private fun persist(record: String) {
        val output = grantFile.startWrite()
        try {
            output.write(record.encodeToByteArray())
            grantFile.finishWrite(output)
        } catch (e: Exception) {
            grantFile.failWrite(output)
            throw e
        }
        check(grantFile.readFully().decodeToString() == record)
    }

    private fun activate(installer: WatchInstaller, key: String) {
        check(grant == null)
        store.purgeExpired()
        uninstall = installer.install { device ->
            if (grant != key || device.isBlank()) null
            else DurablePeer(store, key, device, { grant == key }, ::schedule)
        }
        grant = key
    }

    /** Call on IO. Turning this off permanently removes this grant and its recordings. */
    fun setWatchEnabled(enabled: Boolean) {
        synchronized(lock) {
            val installer = checkNotNull(watch)
            if (enabled) {
                if (grant != null) return
                val key = recoverGrant(installer) ?: ("watch-" + UUID.randomUUID())
                persist(installer.fingerprint + "|" + key)
                try {
                    activate(installer, key)
                } catch (e: Exception) {
                    grantFile.delete()
                    throw e
                }
            } else {
                val key = grant ?: return
                persist("remove|$key")
                grant = null
                uninstall?.invoke()
                uninstall = null
                store.revoke(key)
                grantFile.delete()
            }
        }
        changed()
    }

    /** Access through an IO dispatcher only. Jobs and their results outlive this process. */
    fun jobs() = store.list()
    fun savePhone(pcm: ByteArray): String {
        val task = store.enqueue("phone", UUID.randomUUID().toString(), VoiceKind.NOTE, 16_000, pcm)
        schedule()
        return task.id
    }

    fun action(parent: String, kind: VoiceKind, question: String? = null): String {
        val id = store.requestAction(parent, kind, question)
        schedule()
        return id
    }
    fun delete(id: String) { store.delete(id); changed() }
    fun retry(id: String) { if (store.retry(id)) schedule() }
    fun resume() {
        val pending = store.list()
        if (pending.any { it.state == VoiceState.RUNNING || it.state == VoiceState.QUEUED }) schedule()
        else {
            planCleanup(pending)
            changed()
        }
    }

    private fun schedule() {
        changed()
        // The encrypted journal is authoritative if the scheduler is temporarily unavailable.
        try {
            val work = WorkManager.getInstance(app)
            work.enqueueUniqueWork("lh-drain", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<VoiceWorker>().build())
        } catch (_: Exception) {
            // A subsequent foreground resume or duplicate receipt retries scheduling.
        }
    }

    // No continuous polling. Schedule a single wake for the earliest retained recording.
    @Synchronized
    private fun planCleanup(rows: List<VoiceTask>) {
        val earliest = rows.filter {
            it.parentId == null && it.state != VoiceState.READY && it.state != VoiceState.EXPIRED
        }.minOfOrNull { it.createdAt } ?: return
        val wait = (earliest + VoiceTaskStore.RETENTION_MS - System.currentTimeMillis()).coerceAtLeast(1_000L)
        WorkManager.getInstance(app).enqueueUniqueWork(
            "lh-expire-$earliest", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<VoiceWorker>().setInitialDelay(wait, TimeUnit.MILLISECONDS).build(),
        )
    }

    internal suspend fun drain(): Boolean {
        val engine = TaskEngine(store) { bytes, rate ->
            try {
                speech.transcribe(bytes, rate)
            } catch (e: VoiceException) {
                throw LocalFailure(e.reason.name)
            } catch (_: LinkageError) {
                throw LocalFailure("ENGINE")
            }
        }
        try {
            repeat(12) {
                if (!engine.consume()) return store.list().none { it.state == VoiceState.RUNNING }
                changed()
            }
            return store.list().none { it.state == VoiceState.QUEUED || it.state == VoiceState.RUNNING }
        } finally {
            changed()
            planCleanup(store.list())
        }
    }
}

class VoiceWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            if (VoiceRuntime.get(applicationContext).drain()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount < 4) Result.retry() else Result.failure()
        }
    }
}
