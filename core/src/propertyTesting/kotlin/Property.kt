package io.github.wellnoted.batchwise.core.property

import kotlin.random.Random

/**
 * The random choices behind one generated case. A generator draws from it, and a failing case is made
 * smaller by cutting and lowering the choices, so whatever the generator builds shrinks for free.
 */
class Tape(private val given: List<Int>, private val random: Random? = null) {
    private val used = mutableListOf<Int>()
    val choices: List<Int> get() = used

    /** 0 until [n]. A tape that has run out gives 0, the simplest choice, unless it is still being recorded. */
    fun pick(n: Int): Int {
        val v = given.getOrNull(used.size)?.let { it.mod(n) } ?: random?.nextInt(n) ?: 0
        used += v
        return v
    }

    fun flip() = pick(2) == 1
    fun <T> of(vararg items: T): T = items[pick(items.size)]
    fun <T> of(items: List<T>): T = items[pick(items.size)]
    fun <T> maybe(make: () -> T): T? = if (flip()) make() else null
    fun <T> list(most: Int, make: () -> T): List<T> = List(pick(most + 1)) { make() }
}

/**
 * Runs [check] on [trials] generated cases, the same ones every time. [check] returns what's wrong, or
 * null. A failure is reported at its smallest, with the tape that replays it: `replay = listOf(…)`.
 */
fun property(trials: Int = 500, seed: Int = 20261227, replay: List<Int>? = null, check: (Tape) -> String?) {
    fun run(tape: Tape): String? = try { check(tape) } catch (e: Exception) { "threw $e" }
    if (replay != null) { run(Tape(replay))?.let { throw AssertionError(it) }; return }
    repeat(trials) { i ->
        val first = Tape(emptyList(), Random(seed + i))
        run(first) ?: return@repeat
        val small = shrink(first.choices.toList()) { run(Tape(it)) != null }
        throw AssertionError("case $i: ${run(Tape(small))}\nreplay = listOf(${small.joinToString()})")
    }
}

private fun shrink(start: List<Int>, fails: (List<Int>) -> Boolean): List<Int> {
    var best = start
    var tries = 4000
    fun better(next: List<Int>): Boolean = next != best && tries-- > 0 && fails(next).also { if (it) best = next }
    do {
        val before = best
        var size = best.size
        while (size > 0) {
            var at = 0
            while (at < best.size) if (!better(best.subList(0, at) + best.subList(minOf(at + size, best.size), best.size))) at += size
            size /= 2
        }
        for (i in best.indices) {
            if (i >= best.size) break
            if (better(best.toMutableList().also { it[i] = 0 })) continue
            while (i < best.size && best[i] > 0 && better(best.toMutableList().also { it[i] = it[i] - 1 })) Unit
        }
    } while (best != before && tries > 0)
    return best
}
