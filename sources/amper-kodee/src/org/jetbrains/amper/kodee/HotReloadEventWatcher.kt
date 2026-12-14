/*
 * Copyright 2000-2026 JetBrains s.r.o. and contributors to the Kotlin Programming Language.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package org.jetbrains.amper.kodee

import kotlinx.coroutines.delay

/**
 * Watches the hot compiler daemon's control API for finished transactions and renders
 * each one as human-readable info-log events:
 *
 *   - the hot compile (its state and duration),
 *   - the reload the KoDeE VM reported (function/class/instance swap counts and the
 *     time the VM spent applying the artifact),
 *   - the total round trip from source change to live (compile + push).
 *
 * The `run --kodee` CLI attaches one watcher for the duration of the application, so a
 * developer at the terminal (or an agent reading the run log) sees every hot reload
 * land as it happens — including reloads performed by a daemon that was warmed up by
 * an earlier CLI invocation, whose own stderr went to that old session's terminal.
 *
 * The multi-unit daemon's status document carries one transaction per compilation
 * unit; a unit whose generation did not advance (it was skipped by the wave, or nothing
 * changed) produces no event.
 */
object HotReloadEventWatcher {

    /** The status document of one finished unit transaction. */
    private class Transaction(
        val generation: Long,
        val state: String,
        val compileMs: Long,
        val errors: Long,
        val pushMs: Long?,
        val reloadMs: Long?,
        val swapped: Long?,
        val reshaped: Long?,
        val migrated: Long?,
        val roundTripMs: Long?,
    )

    /**
     * Polls [daemons] (unit name -> control port) until the calling scope is cancelled;
     * [onEvent] receives one info-log line per event of each new transaction. A
     * daemon's pre-existing generations are not replayed — only transactions that
     * finish while watching are reported.
     */
    suspend fun watch(daemons: Map<String, Int>, pollMs: Long = 250, onEvent: (String) -> Unit) {
        onEvent("watching for hot reloads of ${daemons.keys.joinToString { "'$it'" }}...")
        val lastSeen = HashMap<String, Long>()
        while (true) {
            for (entry in daemons.entries) {
                val unit = entry.key
                val port = entry.value
                val status = HotDaemonClient.status(port) ?: continue
                for (transaction in parse(status, unit)) {
                    val previous = lastSeen.put(transaction.first, transaction.second.generation)
                    if (previous == null) {
                        onEvent("watching '${transaction.first}' from generation ${transaction.second.generation} (transactions before this are not reported)")
                        continue
                    }
                    if (previous >= transaction.second.generation) continue
                    for (event in describe(transaction.first, transaction.second)) onEvent(event)
                }
            }
            delay(pollMs)
        }
    }

    /** One transaction per unit of the status document (or a single flat one). */
    private fun parse(status: String, fallbackName: String): List<Pair<String, Transaction>> {
        val doc = try {
            Json.parse(status)
        } catch (_: Throwable) {
            null
        } as? Map<*, *> ?: return emptyList()

        val units = doc["units"] as? List<*>
        if (units != null) {
            return units.mapNotNull { raw ->
                val unit = raw as? Map<*, *> ?: return@mapNotNull null
                val name = unit["name"] as? String ?: return@mapNotNull null
                parseTransaction(unit)?.let { name to it }
            }
        }
        return parseTransaction(doc)?.let { listOf(fallbackName to it) }.orEmpty()
    }

    private fun parseTransaction(doc: Map<*, *>): Transaction? = Transaction(
        generation = (doc["generation"] as? Number)?.toLong() ?: return null,
        state = doc["state"] as? String ?: return null,
        compileMs = (doc["ms"] as? Number)?.toLong() ?: 0,
        errors = (doc["errors"] as? Number)?.toLong() ?: 0,
        pushMs = (doc["pushMs"] as? Number)?.toLong(),
        reloadMs = (doc["reloadMs"] as? Number)?.toLong(),
        swapped = (doc["swapped"] as? Number)?.toLong(),
        reshaped = (doc["reshaped"] as? Number)?.toLong(),
        migrated = (doc["migrated"] as? Number)?.toLong(),
        roundTripMs = (doc["roundTripMs"] as? Number)?.toLong(),
    )

    private fun describe(unit: String, t: Transaction): List<String> {
        val events = ArrayList<String>()
        if (t.state != "GREEN") {
            events.add("hot compile of '$unit' ${t.state} in ${t.compileMs} ms: ${t.errors} error(s) (generation ${t.generation})")
            return events
        }
        events.add("hot compile of '$unit' finished in ${t.compileMs} ms (generation ${t.generation})")
        if (t.reloadMs != null) {
            events.add(
                "reload applied to the running app in ${t.reloadMs} ms: " +
                        "${t.swapped ?: 0} function(s) swapped, ${t.reshaped ?: 0} class(es) reshaped, " +
                        "${t.migrated ?: 0} instance(s) migrated",
            )
            events.add(
                "round trip: source change to live in ${t.roundTripMs} ms " +
                        "(compile ${t.compileMs} ms + push ${t.pushMs ?: 0} ms)",
            )
        } else if (t.pushMs != null) {
            events.add("artifact pushed to the running app in ${t.pushMs} ms (no reload report returned)")
        }
        return events
    }
}
