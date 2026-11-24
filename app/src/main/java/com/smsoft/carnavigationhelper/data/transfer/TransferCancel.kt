package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// Cancels a transfer from another thread: sets a flag and closes the registered connections (a blocked read of a
// HttpURLConnection can only be interrupted by closing it, and closing waits for the read, so it is done on a helper
// thread). A child is cancelled with its parent.
class TransferCancel(private val parent: TransferCancel? = null) {
    private val flag = AtomicBoolean(false)
    private val abandonedFlag = AtomicBoolean(false)
    private val closeables = Collections.synchronizedSet(LinkedHashSet<Closeable>())
    private val children = Collections.synchronizedList(ArrayList<TransferCancel>())

    init {
        parent?.children?.add(this)
        if (parent?.isCancelled == true) flag.set(true)
    }

    val isCancelled: Boolean get() = flag.get() || parent?.isCancelled == true

    // True when the owner of the files has given them up (a newer transfer owns them): no more writes, no meta files
    val isAbandoned: Boolean get() = abandonedFlag.get() || parent?.isAbandoned == true

    fun register(closeable: Closeable) {
        closeables.add(closeable)
        if (isCancelled) {
            closeables.remove(closeable)
            closeAsync(listOf(closeable))
        }
    }

    fun unregister(closeable: Closeable) {
        closeables.remove(closeable)
    }

    fun cancel() {
        if (!flag.compareAndSet(false, true)) return
        val toClose = synchronized(closeables) { closeables.toList().also { closeables.clear() } }
        if (toClose.isNotEmpty()) closeAsync(toClose)
        synchronized(children) { children.toList() }.forEach { it.cancel() }
    }

    fun abandon() {
        abandonedFlag.set(true)
        cancel()
    }

    fun throwIfCancelled() {
        if (isCancelled) throw CancellationException("Transfer cancelled")
    }

    private fun closeAsync(list: List<Closeable>) {
        thread(isDaemon = true, name = "transfer-close") {
            for (c in list) runCatching { c.close() }
        }
    }
}

// Cancels this transfer the moment the calling coroutine is cancelled, also while the coroutine's own thread is blocked in
// the transfer. (Job.invokeOnCompletion would fire only when the job has completed, which a blocked body delays until the
// transfer ends: too late to close the connections.) A watcher child of the coroutine does it: a cancelled job cancels its
// children at once. Close the result when the work is over; a normal end cancels nothing.
suspend fun TransferCancel.followCoroutine(): Closeable {
    val finished = AtomicBoolean(false)
    val transfer = this
    // Undispatched: the watcher waits for the cancellation before this function returns, so no cancel can be missed
    val watcher = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!finished.get()) transfer.cancel()
        }
    }
    return Closeable {
        finished.set(true)
        watcher.cancel()
    }
}

// Runs blocking transfer work on Dispatchers.IO; cancelling the coroutine cancels the transfer at once
suspend fun <T> runTransfer(block: (TransferCancel) -> T): T = withContext(Dispatchers.IO) {
    val cancel = TransferCancel()
    val follow = cancel.followCoroutine()
    try {
        block(cancel)
    } finally {
        follow.close()
    }
}
