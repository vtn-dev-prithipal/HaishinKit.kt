package com.haishinkit.gles

import android.graphics.Rect
import android.opengl.GLES20
import android.opengl.GLES30

/**
 * A ring of offscreen framebuffers shared by a single writer and multiple readers on
 * different GL contexts of the same share group.
 *
 * The writer renders into the oldest slot and publishes it with a fence. Readers wait on
 * that fence before sampling and leave their own fence, which the writer waits on before
 * reusing the slot. Without OpenGL ES 3.0, publishing falls back to [GLES20.glFinish].
 */
internal class FramebufferChain(
    private val useFences: Boolean,
    private val size: Int = DEFAULT_SIZE,
) {
    val isEnabled: Boolean
        get() = bounds.width() != 0 && bounds.height() != 0

    var bounds = Rect()
        set(value) {
            if (field == value) return
            field = value
            allocate(value)
        }

    /**
     * The texture of the most recently published frame, or 0 if none.
     */
    val latestTextureId: Int
        get() = synchronized(lock) { if (latest == NONE) 0 else slots[latest].textureId }

    @Volatile
    private var slots = Array(size) { Framebuffer() }
    private val writeFences = LongArray(size)
    private val readFences = Array(size) { HashMap<Any, Long>() }
    private val lock = Any()
    private var latest = NONE
    private var hasStorage = false

    /**
     * Renders into the next slot and publishes it. Must be called on the writer's GL thread.
     */
    fun render(lambda: () -> Unit) {
        if (!isEnabled) return
        if (!hasStorage) allocate(bounds)
        if (!hasStorage) return
        val index = (latest + 1) % size
        waitForReaders(index)
        slots[index].render(lambda)
        publish(index)
    }

    /**
     * Binds the most recently published slot. Must be called on the writer's GL thread.
     */
    fun renderLatest(lambda: () -> Unit) {
        val index = synchronized(lock) { latest }
        if (index == NONE) return
        slots[index].render(lambda)
    }

    /**
     * Returns the index of the most recently published slot, or [NONE].
     *
     * Must be called with the reader's GL context current; the wait is queued on that context.
     */
    fun acquireFrame(canWait: Boolean): Int =
        synchronized(lock) {
            val index = latest
            if (index == NONE) return NONE
            val fence = writeFences[index]
            if (canWait && fence != 0L) {
                GLES30.glWaitSync(fence, 0, GLES30.GL_TIMEOUT_IGNORED)
            }
            index
        }

    fun textureIdAt(index: Int): Int = slots[index].textureId

    /**
     * Signals that [reader] has issued its draw commands for the slot at [index].
     *
     * Must be called with the reader's GL context current.
     */
    fun releaseFrame(
        index: Int,
        reader: Any,
        canWait: Boolean,
    ) {
        if (!useFences || !canWait || index == NONE) return
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES20.glFlush()
        // Commands on one context complete in order, so the newer fence supersedes the older one.
        val previous = synchronized(lock) { readFences[index].put(reader, fence) }
        if (previous != null) {
            GLES30.glDeleteSync(previous)
        }
    }

    fun release() {
        synchronized(lock) {
            latest = NONE
        }
        deleteAllFences()
        if (hasStorage) {
            slots.forEach { it.release() }
            hasStorage = false
        }
    }

    private fun allocate(value: Rect) {
        release()
        if (value.width() == 0 || value.height() == 0) return
        // New instances, because Framebuffer ignores a bounds value equal to its previous one.
        slots = Array(size) { Framebuffer().apply { bounds = value } }
        hasStorage = slots.all { it.textureId != 0 }
        if (!hasStorage) slots.forEach { it.release() }
    }

    private fun waitForReaders(index: Int) {
        if (!useFences) return
        val pending: List<Long>
        val previousWriteFence: Long
        synchronized(lock) {
            pending = readFences[index].values.toList()
            readFences[index].clear()
            previousWriteFence = writeFences[index]
            writeFences[index] = 0L
        }
        for (fence in pending) {
            GLES30.glWaitSync(fence, 0, GLES30.GL_TIMEOUT_IGNORED)
            GLES30.glDeleteSync(fence)
        }
        if (previousWriteFence != 0L) {
            GLES30.glDeleteSync(previousWriteFence)
        }
    }

    private fun publish(index: Int) {
        val fence =
            if (useFences) {
                GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0).also { GLES20.glFlush() }
            } else {
                GLES20.glFinish()
                0L
            }
        Utils.checkGlError("publish")
        synchronized(lock) {
            writeFences[index] = fence
            latest = index
        }
    }

    private fun deleteAllFences() {
        if (!useFences) return
        val fences = mutableListOf<Long>()
        synchronized(lock) {
            for (i in 0 until size) {
                if (writeFences[i] != 0L) fences.add(writeFences[i])
                writeFences[i] = 0L
                fences.addAll(readFences[i].values)
                readFences[i].clear()
            }
        }
        fences.forEach { GLES30.glDeleteSync(it) }
    }

    companion object {
        const val NONE = -1
        private const val DEFAULT_SIZE = 3
    }
}
