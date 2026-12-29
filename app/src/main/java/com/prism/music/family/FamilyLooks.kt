package com.prism.music.family

import android.content.Context
import android.database.ContentObserver
import com.prism.family.FamilyCaller
import com.prism.family.FamilyDoor
import com.prism.family.FamilyLook
import com.prism.music.data.looks.LookStore
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.ui.theme.IconWeight
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** This app's own Look, as [FamilyLooks] sees it. */
interface LookSide {
    /** The Look now, in the shared words. */
    suspend fun values(): Map<String, String>
    /** Puts another app's words on, those that differ from [values]. */
    suspend fun apply(theirs: Map<String, String>)
    /** Emits when the Look may have changed. */
    val changes: Flow<Unit>
}

/** [LookSide] over Prism's settings and Looks ([FamilyTable]). */
class PrismLookSide(private val settings: SettingsRepository, private val looks: LookStore) : LookSide {
    override suspend fun values(): Map<String, String> {
        val weight = IconWeight.entries.firstOrNull { it.name == looks.currentIcons().weight } ?: IconWeight.REGULAR
        return FamilyTable.values(settings.storedOf(settings.prefsLatest()), weight)
    }

    override suspend fun apply(theirs: Map<String, String>) {
        val edit = FamilyTable.edit(theirs, values())
        if (!edit.isEmpty) looks.applyShared(edit.prefs, edit.weight)
    }

    override val changes: Flow<Unit> = merge(settings.lookValues.map {}, looks.iconsChangeCount.map {})
}

/**
 * "Same look in all Prism apps": keeps this app's [FamilyLook], tells the other Prism apps when the listener changes a
 * shared setting here, and takes theirs when it is newer. It watches only while another Prism app is installed: without
 * one there is no observer, no collector and no question. The switch travels with the Look, so an app that is off still
 * listens for the others turning it on.
 */
@OptIn(FlowPreview::class)
class FamilyLooks(
    context: Context,
    private val mine: LookSide,
    /** Whether Prism is in front: asked again each time it comes there. */
    private val front: Flow<Boolean>,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val others: () -> List<String> = { FamilyCaller.others(context.applicationContext) },
    private val ask: (String) -> FamilyLook? = { pkg ->
        FamilyLook.fromJson(FamilyCaller.ask(context.applicationContext, pkg, FamilyDoor.LOOK)?.getString(FamilyDoor.LOOK_DOC))
    },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _kept = MutableStateFlow(FamilyLook.fromJson(prefs.getString(KEPT, null)) ?: FamilyLook())
    /** The shared Look as this app holds it: what its door answers. */
    val kept: StateFlow<FamilyLook> = _kept.asStateFlow()

    private val _on = MutableStateFlow(_kept.value.on)
    val on: StateFlow<Boolean> = _on.asStateFlow()

    private val _installed = MutableStateFlow(false)
    /** Another Prism app is on the phone, as of the last [look]: the switch shows only then. */
    val installed: StateFlow<Boolean> = _installed.asStateFlow()

    /** This app's words as they were last shared or taken: a difference is the listener's own change. */
    private var sent: Map<String, String>? = prefs.getString(SENT, null)?.let { text ->
        runCatching { JSONObject(text).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrNull()
    }

    private val lock = Mutex()
    private var watched: List<String> = emptyList()
    private var observers: List<ContentObserver> = emptyList()
    private var frontJob: Job? = null
    private var mineJob: Job? = null

    /** Looks for other Prism apps (at start, and when Settings opens) and watches them, or stops when there are none. */
    fun look(): Job = scope.launch(io) { lock.withLock { watch(others()) } }

    /** The switch. On: this app's Look goes to the others. Off: every app keeps looking as it does. */
    fun set(on: Boolean): Job = scope.launch(io) {
        lock.withLock {
            if (on == _kept.value.on) return@withLock
            watch(others())
            var from = _kept.value
            if (on) {
                // Later than anything another app holds, even one this app hasn't heard from.
                newestOfOthers()?.let { if (it.isNewerThan(from)) from = from.copy(at = it.at) }
                val v = mine.values()
                sent = v
                save(from.changed(app.packageName, now(), on = true, values = v))
            } else save(from.changed(app.packageName, now(), on = false))
            FamilyDoor.changed(app, FamilyDoor.LOOK)
            follow()
        }
    }

    private suspend fun watch(found: List<String>) {
        _installed.value = found.isNotEmpty()
        if (found == watched) return
        observers.forEach { runCatching { app.contentResolver.unregisterContentObserver(it) } }
        frontJob?.cancel()
        watched = found
        observers = found.mapNotNull { pkg ->
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) { scope.launch(io) { lock.withLock { take(flush = true) } } }
            }
            observer.takeIf { runCatching { app.contentResolver.registerContentObserver(FamilyDoor.uri(pkg, FamilyDoor.LOOK), false, it) }.isSuccess }
        }
        frontJob = null
        if (found.isNotEmpty()) {
            take(flush = false)
            // The first value is where Prism is now, and the question was just asked.
            frontJob = scope.launch(io) { front.drop(1).filter { it }.collect { lock.withLock { take(flush = true) } } }
        }
        follow()
    }

    private fun newestOfOthers(): FamilyLook? = FamilyLook.newest(watched.mapNotNull { runCatching { ask(it) }.getOrNull() })

    /**
     * Asks the others and takes theirs when it is newer. [flush]: a change made here that is still settling is stamped
     * first, so theirs doesn't undo it; without it (the start) an older change of ours never outranks a newer one of theirs.
     */
    private suspend fun take(flush: Boolean) {
        if (flush) noteMine()
        val theirs = newestOfOthers()?.takeIf { it.isNewerThan(_kept.value) }
        if (theirs == null) {
            if (!flush) noteMine()
            return
        }
        // Taken as theirs (their time and name), so nothing is announced and no app answers back.
        if (theirs.on) {
            runCatching { mine.apply(theirs.values) }
            sent = mine.values()
        }
        save(theirs)
        follow()
    }

    /** The listener changed something here: stamped and announced, when a shared word differs. */
    private suspend fun noteMine() {
        val kept = _kept.value
        if (!kept.on) return
        val v = mine.values()
        if (v == sent) return
        sent = v
        save(kept.changed(app.packageName, now(), values = v))
        FamilyDoor.changed(app, FamilyDoor.LOOK)
    }

    /** Follows the settings here only while on and watched; a burst of changes (a slider) is one. */
    private fun follow() {
        val wanted = _kept.value.on && watched.isNotEmpty()
        if (wanted && mineJob == null) {
            mineJob = scope.launch(io) { mine.changes.debounce(SETTLE_MS).collect { lock.withLock { noteMine() } } }
        } else if (!wanted) {
            mineJob?.cancel()
            mineJob = null
        }
    }

    private fun save(look: FamilyLook) {
        _kept.value = look
        _on.value = look.on
        prefs.edit().putString(KEPT, look.toJson()).putString(SENT, sent?.let { JSONObject(it).toString() }).apply()
    }

    companion object {
        /** Left out of backups: a restored one would be older than the others' anyway. */
        const val PREFS = "family_look"
        private const val KEPT = "look"
        private const val SENT = "sent"
        const val SETTLE_MS = 500L
    }
}
