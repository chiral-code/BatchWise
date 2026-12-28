package io.github.wellnoted.batchwise.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Where a failure no screen handled ends up. Left alone in Compose's own scopes, one stops the whole page from
 * updating until it's reloaded.
 */
object Failures {
    /** Set at start: the server no longer knows this browser, so go to the sign-in page. */
    var onSignedOut: () -> Unit = {}

    fun report(e: Throwable) {
        if (e is ApiException && e.status == 401) onSignedOut() else console.error("BatchWise: ${e.message ?: e}", e)
    }
}

/** A screen's scope for what its buttons start: one failing doesn't stop the others, or the page. Ends with the screen. */
@Composable
fun rememberScreenScope(): CoroutineScope {
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, e -> Failures.report(e) }) }
    DisposableEffect(Unit) { onDispose { scope.cancel() } }
    return scope
}

/** [LaunchedEffect] for loading what a screen shows, with failures going to [Failures]. */
@Composable
fun LoadEffect(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) = LaunchedEffect(*keys) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Failures.report(e)
    }
}
