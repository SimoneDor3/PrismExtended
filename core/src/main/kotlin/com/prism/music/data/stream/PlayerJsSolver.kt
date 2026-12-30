package com.prism.music.data.stream

import com.prism.music.core.CoreLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Solves the challenges in signed-in stream URLs (the "s" signature and the "n" throttling parameter)
 * with YouTube's own player JS. NewPipe's regexes no longer find those functions, so this runs yt-dlp's
 * EJS solver (assets/ejs, Unlicense), which finds them in the player's syntax tree, in [engine]: WebView's V8
 * through Jetpack's JavaScriptEngine on the phone (`AndroidJsEngine` in :app), V8 on the desktop. Blocking: never call
 * it on a UI thread.
 *
 * With [kept] (1.9.1, I419) EJS prepares each player once: what it made of it is kept, and from then on loaded by itself in
 * a context without EJS, which takes milliseconds and little memory.
 */
class PlayerJsSolver(
    private val http: OkHttpClient,
    private val engine: JsEngine,
    private val kept: KeptPlayers? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** [variant]: which of [VARIANTS] the code is. [code] null: only its prepared form is here, in [kept]. */
    private class Player(val id: String, val code: String?, val sts: Int, val variant: Int = 0)

    private val lock = Any()
    /** The latest player and the one before it, so songs resolved just before a player change still decipher. */
    private val players = LinkedHashMap<String, Player>()
    private var latestId: String? = null
    private var checkedAt = 0L
    /** The context EJS and the player's solvers are loaded in. */
    private var context: JsContext? = null
    /** The player whose solvers the context holds. */
    private var loadedId: String? = null
    /** The context has EJS in it, to prepare a player with; one for a kept player hasn't. */
    private var hasEjs = false
    /** Players EJS couldn't prepare here just now, and until when another kept one is used instead. */
    private val unprepared = HashMap<String, Long>()
    /** Keeping a prepared player didn't work here: not tried again until then. */
    private var cantKeepUntil = 0L
    /** The EJS (and the code around it) a player was prepared by: another version's are prepared again. */
    private val ejs: String by lazy { Integer.toHexString((engine.ejs(LIB) + engine.ejs(CORE) + LOCALE_GUARD + GLUE + KEPT_GLUE).hashCode()) }

    /** The current player's id and signature timestamp; player requests send the timestamp so their ciphers match it. */
    fun currentPlayer(): Pair<String, Int> = synchronized(lock) { latest().let { it.id to it.sts } }

    /** Solves [sig] and [n] (either may be null) with player [playerId]'s functions. */
    fun solve(playerId: String, sig: String?, n: String?): Pair<String?, String?> = synchronized(lock) {
        engine.checkThread()
        val started = now()
        repeat(TRIES - 1) {
            try {
                return solved(contextFor(playerId), sig, n)
            } catch (e: JsContextGoneException) {
                // Every other song waits for this one's lock: no more than about what one try may take.
                if (now() - started > RETRY_FOR_MS) throw e
                // Its process was ended, perhaps long before this call (Android in the background): the song can wait the
                // moment a fresh one takes, where failing here left it loading until the player's own tries ran out.
                CoreLog.w("PlayerJsSolver", "The JavaScript context went away (${e.message}); trying a fresh one")
            }
        }
        solved(contextFor(playerId), sig, n)
    }

    private fun solved(cx: JsContext, sig: String?, n: String?): Pair<String?, String?> {
        val args = buildJsonArray { add(sig); add(n) }.toString()
        val out = Json.parseToJsonElement(evaluate(cx, "prismSolve.apply(null, $args)", SOLVE_TIMEOUT_S)) as JsonObject
        out["error"]?.jsonPrimitive?.contentOrNull?.let { throw IOException("Player JS: $it") }
        return out["sig"]?.jsonPrimitive?.contentOrNull to out["n"]?.jsonPrimitive?.contentOrNull
    }

    /** The player to ask YouTube with: its latest, or the one kept before it while the latest can't be prepared here. */
    private fun latest(): Player {
        val p = newest()
        val until = unprepared[p.id] ?: return p
        if (now() >= until) { unprepared -= p.id; return p }
        return kept?.other(p.id, ejs)?.let { h -> players[h.id] ?: Player(h.id, null, h.sts, h.variant).also(::remember) } ?: p
    }

    private fun newest(): Player {
        val now = now()
        val known = latestId?.let { players[it] }
        if (known != null && now - checkedAt < RECHECK_MS) return known
        val id = try {
            PLAYER_ID.find(get("https://www.youtube.com/iframe_api"))?.groupValues?.get(1) ?: throw IOException("No player id in iframe_api")
        } catch (e: IOException) {
            return known ?: throw e
        }
        checkedAt = now
        latestId = id
        return player(id)
    }

    private fun player(id: String, from: Int = 0): Player {
        players[id]?.let { if (it.variant >= from && (it.code != null || from == 0)) return it }
        if (from == 0) kept?.head(id, ejs)?.let { h -> return Player(id, null, h.sts, h.variant).also(::remember) }
        var last: IOException? = null
        for (v in from until VARIANTS.size) {
            val p = try {
                val code = get(playerUrl(id, VARIANTS[v]))
                val sts = STS.find(code)?.groupValues?.get(1)?.toInt() ?: throw IOException("No signature timestamp in player $id (${VARIANTS[v]})")
                Player(id, code, sts, v)
            } catch (e: IOException) { last = e; continue }
            remember(p)
            return p
        }
        throw last ?: IOException("No player $id")
    }

    private fun remember(p: Player) {
        players[p.id] = p
        while (players.size > 2) players.remove(players.keys.first { it != p.id })
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url).header("User-Agent", DESKTOP_UA).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code} for $url")
            return r.body.string()
        }
    }

    private fun contextFor(playerId: String): JsContext {
        context?.let { if (loadedId == playerId) return it }
        keptContext(playerId)?.let { return it }
        // Fetched first: a player that couldn't be says nothing about whether it can be prepared here.
        var p = player(playerId)
        if (p.code == null) {
            kept?.forget(playerId, ejs)
            players -= playerId
            p = player(playerId)
        }
        return try {
            prepared(p)
        } catch (e: IOException) {
            // Not when the listener moved on to another song meanwhile, nor when it was prepared and kept, and only the
            // context for the kept one went away.
            if (e.cause !is InterruptedException && kept?.head(playerId, ejs) == null) unprepared[playerId] = now() + UNPREPARED_MS
            throw e
        }
    }

    /** A context with nothing but [playerId]'s kept solvers; null when it isn't kept, or what's kept doesn't work. */
    private fun keptContext(playerId: String): JsContext? {
        val code = kept?.code(playerId, ejs) ?: return null
        reset()
        val cx = engine.open()
        context = cx
        hasEjs = false
        val result = try {
            evaluate(cx, "$LOCALE_GUARD\n$KEPT_GLUE", LOAD_TIMEOUT_S)
            evaluate(cx, "prismLoadKept(${JsonPrimitive(code)})", LOAD_TIMEOUT_S, large = true)
        } catch (e: JsScriptException) { e.message }
        if (result == "ok") {
            loadedId = playerId
            unprepared -= playerId
            return cx
        }
        CoreLog.w("PlayerJsSolver", "Kept player $playerId didn't load: ${result?.take(120)}; preparing it again")
        kept.forget(playerId, ejs)
        players -= playerId
        reset()
        return null
    }

    /** [fetched] prepared by EJS, kept for the next time where it can be, and loaded. */
    private fun prepared(fetched: Player): JsContext {
        val playerId = fetched.id
        var p = fetched
        while (true) {
            if (!hasEjs) reset()
            val cx = context ?: newContext()
            val result = evaluate(cx, "prismLoad(${JsonPrimitive(p.code)})", LOAD_TIMEOUT_S, large = true)
            if (result == "ok") {
                loadedId = playerId
                unprepared -= playerId
                return keepPrepared(cx, p) ?: cx
            }
            // This copy of the player doesn't load in EJS: the next variant, if there is one (yt-dlp #18123).
            if (p.variant + 1 >= VARIANTS.size) throw IOException("Player JS $playerId: $result")
            CoreLog.w("PlayerJsSolver", "Player $playerId (${VARIANTS[p.variant]}) didn't load: ${result.take(120)}; trying ${VARIANTS[p.variant + 1]}")
            p = player(playerId, p.variant + 1)
        }
    }

    /**
     * Keeps what EJS made of [p] and loads that in a context of its own, so the one that prepared it (some 200 MB of
     * process) is let go. Null: it couldn't be kept, and [cx] goes on.
     */
    private fun keepPrepared(cx: JsContext, p: Player): JsContext? {
        if (kept == null || now() < cantKeepUntil || !cx.returnsLarge) return null
        val code = try {
            evaluate(cx, "prismTakePrepared()", LOAD_TIMEOUT_S, large = true)
        } catch (e: JsContextGoneException) {
            throw e
        } catch (e: IOException) {
            if (e.cause is InterruptedException) throw e
            // This engine can't hand it over: as before 1.9.1 then, prepared anew in each context.
            cantKeepUntil = now() + UNPREPARED_MS
            return if (context === cx) null else prepared(p)
        }
        if (code.isEmpty() || !kept.keep(p.id, ejs, p.sts, p.variant, code)) return null
        val light = keptContext(p.id)
        if (light == null) {
            cantKeepUntil = now() + UNPREPARED_MS
            remember(p)
            return prepared(p)
        }
        // Its 2.7 MB aren't needed while the prepared one works.
        remember(Player(p.id, null, p.sts, p.variant))
        return light
    }

    /**
     * A context with EJS loaded. It becomes [context] only once EJS has loaded: one that failed half way (EJS threw, or
     * the engine gave up) is closed here, so the next solve opens a fresh one rather than calling a context without
     * `prismLoad` in it.
     */
    private fun newContext(): JsContext {
        val lib = engine.ejs(LIB)
        val core = engine.ejs(CORE)
        val cx = engine.open()
        try {
            evaluate(cx, "$LOCALE_GUARD\n$lib\nvar meriyah = lib.meriyah, astring = lib.astring;\n$core\n$GLUE", LOAD_TIMEOUT_S)
        } catch (e: Throwable) {
            runCatching { cx.close() }
            throw e
        }
        context = cx
        loadedId = null
        hasEjs = true
        return cx
    }

    /**
     * Evaluates [script] in [cx]. A script that threw ([JsScriptException]) leaves the context as it was; any other failure
     * means the context is gone or stuck, so it's dropped (the next solve opens a fresh one).
     */
    private fun evaluate(cx: JsContext, script: String, timeoutS: Long, large: Boolean = false): String = try {
        cx.evaluate(script, timeoutS, large)
    } catch (e: JsScriptException) {
        throw e
    } catch (e: StreamException) {
        // The device can't run it at all ("Update Android System WebView"): said as it is, and the context let go.
        reset()
        throw e
    } catch (e: Exception) {
        reset()
        throw e as? IOException ?: IOException("Player JS failed: $e", e)
    }

    /** Lets the sandbox go (the self-test's own solver, once it has solved its one signature). */
    fun close() = synchronized(lock) { reset() }

    private fun reset() {
        runCatching { context?.close() }
        context = null
        loadedId = null
        hasEjs = false
    }

    companion object {
        private val PLAYER_ID = Regex("""player\\?/([0-9a-fA-F]{8})\\?/""")
        private val STS = Regex("""(?:signatureTimestamp|sts)\s*:\s*(\d{5})""")

        /**
         * The copies of a player Prism asks for, in order. Since 23 November 2026 the desktop copy (`player_ias`) of
         * players 05a4ffc0, b485e332, b17b74e6 and 92eef845 stops EJS ("a.addOnDisposeCallback is not a function"), so
         * no signed-in link could be unlocked: Premium's 256 kbps fell back to the usual stream, and songs only the
         * account may play failed. yt-dlp 2026.11.23 asks for the TV copy instead (yt-dlp #18123, #18124); the
         * desktop copy stays as the fallback.
         */
        internal val VARIANTS = listOf("tv-player-ias.vflset/tv-player-ias.js", "player_ias.vflset/en_US/base.js")

        internal fun playerUrl(id: String, variant: String) = "https://www.youtube.com/s/player/$id/$variant"
        private const val LIB = "yt.solver.lib.min.js"
        private const val CORE = "yt.solver.core.min.js"
        private const val RECHECK_MS = 60 * 60_000L
        /** How often a solve asks, each time in a fresh context, when its context went away. */
        internal const val TRIES = 3
        /** ...and for how long after the solve began. */
        internal const val RETRY_FOR_MS = 20_000L
        /** How long another kept player stands in for one that couldn't be prepared. */
        internal const val UNPREPARED_MS = 30 * 60_000L
        private const val LOAD_TIMEOUT_S = 60L
        private const val SOLVE_TIMEOUT_S = 15L

        /**
         * The sandbox's V8 can come without locale data, and then every locale call throws "Internal error. Icu
         * error." YouTube's player 6b2fce74 calls `Number.toLocaleString` while it loads, so no ciphered link could
         * be solved: Premium quality and every song only the account may play failed (GitHub #179). Each locale call
         * falls back to its plain form when the real one throws; with locale data present nothing changes.
         */
        val LOCALE_GUARD = """
            (function () {
              function guard(proto, name, plain) {
                var real = proto && proto[name];
                if (typeof real !== "function") return;
                proto[name] = function () {
                  try { return real.apply(this, arguments); } catch (e) { return plain.apply(this, arguments); }
                };
              }
              guard(Number.prototype, "toLocaleString", function () { return String(Number(this)); });
              guard(typeof BigInt === "function" ? BigInt.prototype : null, "toLocaleString", function () { return String(this); });
              guard(Array.prototype, "toLocaleString", function () { return this.join(","); });
              guard(String.prototype, "toLocaleUpperCase", function () { return String(this).toUpperCase(); });
              guard(String.prototype, "toLocaleLowerCase", function () { return String(this).toLowerCase(); });
              guard(String.prototype, "localeCompare", function (other) {
                var a = String(this), b = String(other);
                return a < b ? -1 : a > b ? 1 : 0;
              });
              guard(String.prototype, "normalize", function () { return String(this); });
              guard(Date.prototype, "toLocaleString", function () { return this.toISOString(); });
              guard(Date.prototype, "toLocaleDateString", function () { return this.toISOString().slice(0, 10); });
              guard(Date.prototype, "toLocaleTimeString", function () { return this.toISOString().slice(11, 19); });
              if (typeof Intl === "object" && Intl) {
                ["NumberFormat", "DateTimeFormat", "Collator", "PluralRules", "RelativeTimeFormat", "ListFormat", "Segmenter"].forEach(function (k) {
                  var Real = Intl[k];
                  if (typeof Real !== "function") return;
                  try { new Real(); return; } catch (e) {}
                  Intl[k] = function () {
                    return {
                      format: function (v) { return String(v); },
                      formatToParts: function (v) { return [{ type: "literal", value: String(v) }]; },
                      compare: function (a, b) { a = String(a); b = String(b); return a < b ? -1 : a > b ? 1 : 0; },
                      select: function () { return "other"; },
                      segment: function (s) { return [{ segment: String(s), index: 0, input: String(s) }]; },
                      resolvedOptions: function () { return { locale: "en-US" }; },
                    };
                  };
                  Intl[k].supportedLocalesOf = function () { return ["en-US"]; };
                });
              }
            })();
        """.trimIndent()

        private const val SOLVE_GLUE = """
            function prismSolve(sig, n) {
              try {
                return JSON.stringify({
                  sig: sig == null ? null : prismSolvers.sig(sig),
                  n: n == null || !prismSolvers.n ? n : prismSolvers.n(n),
                });
              } catch (e) {
                return JSON.stringify({ error: String(e).slice(0, 2000) });
              }
            }"""

        /**
         * prismLoad preprocesses a player with EJS and keeps its solvers (what EJS's getFromPrepared does
         * with a preprocessed player), so each solve is just two calls. Results are always strings.
         */
        private val GLUE = """
            var prismSolvers = null;
            var prismPrepared = null;
            function prismTakePrepared() { var p = prismPrepared; prismPrepared = null; return p || ""; }
            function prismLoad(code) {
              try {
                var out = jsc({ type: "player", player: code, requests: [], output_preprocessed: true });
                if (out.type !== "result") return String(out.error).slice(0, 2000);
                var r = { n: null, sig: null };
                Function("_result", out.preprocessed_player)(r);
                if (!r.sig) return "no signature function found";
                prismSolvers = r;
                prismPrepared = out.preprocessed_player;
                return "ok";
              } catch (e) {
                return String((e && e.stack) || e).slice(0, 2000);
              }
            }
$SOLVE_GLUE
            "ready";
        """.trimIndent()

        /** A kept player's side: only its own solvers, put back as [GLUE] does. */
        private val KEPT_GLUE = """
            var prismSolvers = null;
            function prismLoadKept(code) {
              try {
                var r = { n: null, sig: null };
                Function("_result", code)(r);
                if (!r.sig) return "no signature function found";
                prismSolvers = r;
                return "ok";
              } catch (e) {
                return String((e && e.stack) || e).slice(0, 2000);
              }
            }
$SOLVE_GLUE
            "ready";
        """.trimIndent()
    }
}
