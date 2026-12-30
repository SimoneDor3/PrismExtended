package com.prism.family

import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process

/**
 * The family door: what one Prism app shows another. Each app has one, a content provider at `<its package>.family` with
 * an intent filter for [ACTION] (how the others find it). A caller asks with `call(<method>)` and gets a [Bundle], or
 * null when it isn't family ([FamilyCard]) or the app doesn't offer that. It hears of changes by watching [uri], so
 * neither app has to stay awake for the other.
 *
 * A null answer says nothing about the app's state: it doesn't offer that, failed or took too long. Keep the last answer.
 * An answer without something says it isn't there: [NOW] without a [TITLE] means there's nothing to show, so clear it.
 *
 * It can grow: a new method or key raises [VERSION]; an app skips what it doesn't know and does without what's missing.
 * Nothing is ever renamed or given another meaning.
 */
object FamilyDoor {
    const val ACTION = "com.prism.family.DOOR"
    /** The door's version, in every answer ([V]). */
    const val VERSION = 1
    /** The version of this folder, the same in every app that copies it ([FamilyCard]'s note). */
    const val CODE_VERSION = 1

    // What can be asked. Everything but HELLO and LOOK may be left out by an app.
    /** Who this is: [NAME], [COLORS], [OFFERS]. */
    const val HELLO = "hello"
    /** What's going on now: [TITLE], [SUBTITLE], [PICTURE], [COLOR], [ACTIVE], the line's [START], [END], [AT],
     *  [AT_TIME] and [SPEED], [TAP], [BUTTONS], [MORE]; and asked with [ARG_LINE], [LINE] and [NEXT_LINE_AT]. */
    const val NOW = "now"
    /** The `arg` of [NOW] that asks for the line of text too, for a caller that shows it. */
    const val ARG_LINE = "line"
    /** Whether there's something new: [ITEMS], each with [ID], [TITLE], [TAP] and perhaps [SUBTITLE] and [PICTURE]. Empty when there isn't. */
    const val NEWS = "news"
    /** The shared part of a Look, as [FamilyLook] has it, in [LOOK_DOC]. */
    const val LOOK = "look"
    /** Rows of pictures: at most [MAX_ROWS] [ROWS], each with [ID], [TITLE] and at most [MAX_ITEMS] [ITEMS]. An item has [ID], [KIND],
     *  [TITLE] and [TAP], and perhaps [SUBTITLE] and [PICTURE]. So it is for [ACTIONS] and [FIND] too. */
    const val SHELF = "shelf"
    /** What can be put on a gesture, on Home or in search: [ITEMS] of the [KIND] "action", perhaps with an [ICON]. */
    const val ACTIONS = "actions"
    /** Answers to the words in the call's `arg`, from the phone only: [ITEMS]. */
    const val FIND = "find"
    /** One item by its [ID], given in the call's `arg`: [ITEM_FOUND], and when that's true the item as it is now, with a new [TAP].
     *  For what someone keeps on Home: a [PendingIntent] doesn't outlive a restart of the phone, an [ID] does. */
    const val ITEM = "item"

    const val V = "v"
    const val NAME = "name"
    /** IntArray of opaque colors: the app's own light, for whatever wants to look like it. */
    const val COLORS = "colors"
    /** String array of the methods above this app answers. */
    const val OFFERS = "offers"
    /** An item's own name, the same for one thing wherever it's listed ([SHELF], [FIND], [ACTIONS]), after a restart and
     *  after an update. A button's is one of the [ICON] names' plain ones ("play", "like", "repeat"). */
    const val ID = "id"
    /** Boolean: the thing asked for with [ITEM] is still there. False: it's gone and can be taken away. */
    const val ITEM_FOUND = "found"
    const val TITLE = "title"
    const val SUBTITLE = "subtitle"
    /** A `content://` address the caller can open as a picture (JPEG or PNG), with no internet of its own. */
    const val PICTURE = "picture"
    /** An opaque color that goes with the picture: the page color the app itself shows with it on a dark page, the same one
     *  whether the phone is light or dark. Left out until it's known; [NOW] is told as changed when it is. */
    const val COLOR = "color"
    /** Boolean: it's running (a song playing, a timer counting). */
    const val ACTIVE = "active"
    /** The line's start and end, and how far it was ([AT]) at [AT_TIME] (`SystemClock.elapsedRealtime`), all in ms. */
    const val START = "start"
    const val END = "end"
    const val AT = "at"
    const val AT_TIME = "at_time"
    /** How fast [AT] moves on while [ACTIVE] (1 = real time). */
    const val SPEED = "speed"
    /** One line of text that changes as it goes (the lyric being sung), and [NEXT_LINE_AT]: the [AT] at which it changes. */
    const val LINE = "line"
    const val NEXT_LINE_AT = "next_line_at"
    /** The [PendingIntent] a tap sends, with [FamilyCaller.tap]. */
    const val TAP = "tap"
    /** Up to three: Bundles with [ID], [TITLE], [ICON], [ON] (for one that is on or off) and [TAP]. */
    const val BUTTONS = "buttons"
    /** Further controls, shaped like [BUTTONS], for a caller with room for them (a menu); at most [MAX_ITEMS]. */
    const val MORE = "more"
    /** The picture on a button, by name, drawn by the caller in its own style and showing the state: "play", "pause", "stop",
     *  "next", "previous", "like", "liked", "shuffle", "repeat", "repeat_one", "radio", "queue", "lyrics", "timer",
     *  "download", "search", "mic", "add", "check", "open". A name the caller doesn't know: show the [TITLE]. */
    const val ICON = "icon"
    const val ON = "on"
    /** ArrayList of Bundles. */
    const val ITEMS = "items"
    const val ROWS = "rows"
    /** An item's kind, for a caller that sorts them: "song", "album", "artist", "playlist", "action", or whatever the app has. */
    const val KIND = "kind"
    const val LOOK_DOC = "look"

    /** How long a caller waits before it does without. */
    const val PATIENCE_MS = 500L
    /** The most rows and items (a whole answer must stay well under Android's 1 MB). */
    const val MAX_ROWS = 8
    const val MAX_ITEMS = 12
    /** The longest search a door reads. */
    const val MAX_WORDS = 200

    fun authority(pkg: String) = "$pkg.family"

    /** What to watch for changes in [what] ([NOW], [LOOK], …) in the app [pkg]. */
    fun uri(pkg: String, what: String): Uri = Uri.parse("content://${authority(pkg)}/$what")

    /** Tells whoever is watching that [what] changed. Costs next to nothing when nobody is. */
    fun changed(context: Context, what: String) {
        runCatching { context.contentResolver.notifyChange(uri(context.packageName, what), null) }
    }
}

/**
 * An app's door. The app says what's behind it in [answer]; who may knock is settled here, on every call, before
 * anything of the app is touched. Nothing can be read, written or opened any other way.
 */
abstract class FamilyDoorProvider : ContentProvider() {
    /** The answer to [method], or null when the app doesn't offer it. Runs on a binder thread; keep it well under [FamilyDoor.PATIENCE_MS]. */
    protected abstract fun answer(context: Context, method: String, arg: String?): Bundle?

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!invited(ctx)) return null
        // The rest is this app's own work, done as itself and never on the caller's behalf.
        val identity = Binder.clearCallingIdentity()
        return try {
            runCatching { answer(ctx, method, arg?.take(FamilyDoor.MAX_WORDS)) }.getOrNull()?.apply { putInt(FamilyDoor.V, FamilyDoor.VERSION) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /** Android's word for who is calling (it checks the name against the caller's uid), then that app's card. */
    private fun invited(ctx: Context): Boolean {
        if (Binder.getCallingUid() == Process.myUid()) return true
        val caller = runCatching { callingPackage }.getOrNull() ?: return false
        return FamilyCard.isFamily(ctx, caller)
    }

    final override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    final override fun getType(uri: Uri): String? = null
    final override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    final override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    final override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
    final override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = null
}
