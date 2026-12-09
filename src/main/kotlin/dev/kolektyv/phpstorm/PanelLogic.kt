package dev.kolektyv.phpstorm

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/**
 * Order of the card responses of one project (thread-safe). Each card request takes a number with [start] before it
 * is sent; [accept] drops a response when a response of a request started later was accepted for the same task.
 * The selected card, the window batch and the background batch all use it, so an old card never undoes a newer state.
 */
class CardOrder {
    private var seq = 0L
    private val accepted = HashMap<String, Long>()

    /** The number of a card request; call just before the request is sent. */
    @Synchronized
    fun start(): Long = ++seq

    /**
     * True when the response of the request [started] of task [id] is the newest one, and records [started] as the
     * watermark of that task. False when a request that started after [started] was accepted already for that task.
     */
    @Synchronized
    fun accept(id: String, started: Long): Boolean {
        if ((accepted[id] ?: 0L) > started) return false
        accepted[id] = started
        return true
    }
}

/** Waits for the single-thread poll executors of a polling mode that stops. */
object ExecutorDrain {
    /**
     * Blocks until each executor of [executors] has finished the work it runs or holds now: a no-op submitted now
     * runs only after it (one thread each). A shut down executor runs nothing more and counts as finished.
     * Call off the EDT. Throws [InterruptedException] when the waiting thread is interrupted.
     */
    fun await(executors: List<ExecutorService>) {
        for (e in executors) {
            try {
                e.submit(Runnable {}).get()
            } catch (_: RejectedExecutionException) {
                // Shut down: no more work runs there.
            } catch (_: ExecutionException) {
                // The no-op cannot fail; the earlier work has exited anyway.
            }
        }
    }
}

/** The steps of one background tick. */
object BackgroundSteps {
    /**
     * Runs the due steps of [plan] in order: the task list, the roster, the active cards. A failure of the task list
     * or of the roster (for example HTTP 503) does not cancel the cards: they use the last known task statuses.
     * [PollStopped] and [CredentialReadFailed] stop the tick at once. Returns the first other failure, or null.
     */
    fun run(plan: PollPlan, taskList: () -> Unit, roster: () -> Unit, cards: () -> Unit): RuntimeException? {
        var failure: RuntimeException? = null
        fun step(due: Boolean, body: () -> Unit) {
            if (!due) return
            try {
                body()
            } catch (e: PollStopped) {
                throw e
            } catch (e: CredentialReadFailed) {
                throw e
            } catch (e: RuntimeException) {
                if (failure == null) failure = e
            }
        }
        step(plan.taskList, taskList)
        step(plan.roster, roster)
        step(plan.activeCards, cards)
        return failure
    }
}

/**
 * Connection generation: a number that changes each time the server URL or the token changes.
 * Panel state and panel actions carry the generation they were made in; a result of an older generation is dropped.
 *
 * The first [observe] only records the connection (generation stays 0). Thread-safe. The token itself is not
 * kept: only its SHA-256 digest is compared.
 */
class ConnectionGeneration {
    private var key: String? = null
    private val listeners = CopyOnWriteArrayList<(Long) -> Unit>()

    @Volatile
    var current: Long = 0L
        private set

    /**
     * Adds [listener]: it gets each new generation at once (from [bump] or [observe]), on the thread of that call,
     * before the first response of the new connection. The panel clears the shown data in it. Returns the remover.
     */
    fun addListener(listener: (Long) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** Records the connection of [url] and [token]; returns the generation, a new one when either changed. */
    @Synchronized
    fun observe(url: String, token: String?): Long {
        val k = fingerprint(url, token)
        val changed = key != null && key != k
        if (changed) current++
        key = k
        if (changed) changedTo(current)
        return current
    }

    private fun changedTo(gen: Long) {
        listeners.forEach { it(gen) }
    }

    /**
     * Starts a new generation now, without a settings read (Settings → Apply of a new URL or token). Every result of
     * an older generation is stale at once. The next [observe] only records the new connection: the caller must
     * publish the new settings before it calls [bump], under the same lock as its [observe] calls.
     */
    @Synchronized
    fun bump(): Long {
        current++
        key = null
        changedTo(current)
        return current
    }

    fun isCurrent(gen: Long): Boolean = gen == current

    private fun fingerprint(url: String, token: String?): String {
        val digest = MessageDigest.getInstance("SHA-256").digest((token ?: "").toByteArray(StandardCharsets.UTF_8))
        return url.trim() + "\u0000" + (if (token.isNullOrBlank()) "-" else digest.joinToString("") { "%02x".format(it) })
    }
}

/** Result of one background card batch: each task fails or succeeds alone. */
data class CardBatchResult(
    val cards: Map<String, TaskCard>,
    /** Tasks the server no longer has (HTTP 404). */
    val missing: Set<String>,
    /** Other failures by task id: the error text for the user. */
    val failed: Map<String, String>,
) {
    /** Short status text for the failed tasks, or null when nothing failed. */
    fun failureText(): String? {
        if (failed.isEmpty()) return null
        val first = failed.values.first()
        return if (failed.size == 1) I18n.message("error.card", first) else I18n.message("error.cards", failed.size, first)
    }
}

object CardBatch {
    /**
     * Loads the card of each id in [ids] with [fetch]. A failure of one task (an API error, an unexpected
     * response) is recorded in [CardBatchResult.failed] and the next task is still loaded.
     * [beforeEach] runs before each request outside the per-task handling: its exception stops the batch.
     */
    fun load(ids: List<String>, beforeEach: () -> Unit = {}, fetch: (String) -> TaskCard): CardBatchResult {
        val cards = LinkedHashMap<String, TaskCard>()
        val missing = LinkedHashSet<String>()
        val failed = LinkedHashMap<String, String>()
        for (id in ids) {
            beforeEach()
            try {
                cards[id] = fetch(id)
            } catch (e: CollectiveApiException) {
                if (e.status == 404) missing += id else failed[id] = e.message
            } catch (e: RuntimeException) {
                failed[id] = I18n.message("error.unexpected_with", e.javaClass.simpleName)
            }
        }
        return CardBatchResult(cards, missing, failed)
    }
}

/**
 * Result line of the user actions (decision, answer, message), separate from the polling status.
 * Rules: starting an action clears the line; an error stays until [dismiss] or the next [start];
 * a success never replaces an error. Use on one thread (the EDT).
 */
class ActionStatus {
    data class Result(val text: String, val error: Boolean)

    var current: Result? = null
        private set

    /** Call when the user starts an action. */
    fun start() {
        current = null
    }

    fun success(text: String) {
        if (current?.error != true) current = Result(text, false)
    }

    fun error(text: String) {
        current = Result(I18n.message("error.prefix", text), true)
    }

    fun dismiss() {
        current = null
    }
}
