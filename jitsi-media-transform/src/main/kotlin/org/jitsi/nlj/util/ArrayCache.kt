/*
 * Copyright @ 2019 - present 8x8, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.jitsi.nlj.util

import org.jitsi.nlj.stats.NodeStatsBlock
import org.jitsi.nlj.transform.NodeStatsProducer
import java.lang.Integer.max
import java.lang.Long.max
import java.lang.Long.min
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger

/**
 * Implements a fixed-sized cache based on a pre-filled array. The main use-case is the outgoing RTP packet cache.
 *
 * @author Boris Grozev
 */
open class ArrayCache<T>(
    val size: Int,
    private val cloneItem: (T) -> T,
    protected val synchronize: Boolean = true,
    /**
     * The function to use to clone items. The cache always saves copies of the items that are inserted.
     */
    protected val clock: Clock = Clock.systemUTC()
) : NodeStatsProducer {
    private val cache: Array<Container> = Array(size) { Container() }
    protected val syncRoot = Any()

    /**
     * The index in [cache] where the item with the highest index is stored.
     */
    private var head = -1

    /** No item in the cache has a lower index, except for items that a jump of the index left out of the window. */
    private var minIndex = Long.MAX_VALUE

    var numInserts = 0
    var numOldInserts = 0
    private val _numHits = AtomicInteger()
    private val _numMisses = AtomicInteger()
    val numHits
        get() = _numHits.get()
    val numMisses
        get() = _numMisses.get()
    val hitRate
        get() = _numHits.get() * 1.0 / max(1, _numHits.get() + _numMisses.get())

    protected val lastIndex: Long
        get() = if (head == -1) -1 else cache[head].index

    val empty: Boolean
        get() = (head == -1)

    /**
     * Inserts an item with a specific index in the cache. Stores a copy.
     */
    fun insertItem(item: T, index: Long, timeAdded: Long): Boolean = if (synchronize) {
        synchronized(syncRoot) {
            doInsert(item, index, timeAdded)
        }
    } else {
        doInsert(item, index, timeAdded)
    }

    /**
     * Inserts an item with a specific index in the cache, computing time
     * from [clock]. Stores a copy.
     */
    fun insertItem(item: T, index: Long): Boolean = insertItem(item, index, clock.millis())

    private fun position(diff: Long): Int = ((head + diff) floorMod size.toLong()).toInt()

    private fun doInsert(item: T, index: Long, timeAdded: Long): Boolean {
        val diff = if (head == -1) -1 else index - cache[head].index
        val position = when {
            head == -1 -> {
                head = 0
                head
            }

            diff <= -size -> {
                // The item is too old
                numOldInserts++
                return false
            }

            diff < 0 -> position(diff)

            else -> {
                head = position(diff)
                head
            }
        }

        numInserts++
        minIndex = min(minIndex, index)
        cache[position].item?.let { discardItem(it) }
        cache[position].item = cloneItem(item)
        cache[position].index = index
        cache[position].timeAdded = timeAdded
        cache[position].timeInserted = timeAdded
        cache[position].timeAddedUpdated = false
        return true
    }

    /**
     * Discards the items that were added before [time], from the lowest index up, until it finds one that was not.
     * Always keeps the item with the highest index.
     */
    protected fun discardAddedBefore(time: Long) = if (synchronize) {
        synchronized(syncRoot) {
            doDiscardAddedBefore(time)
        }
    } else {
        doDiscardAddedBefore(time)
    }

    private fun doDiscardAddedBefore(time: Long) {
        if (head == -1) return

        val headIndex = cache[head].index
        minIndex = max(minIndex, headIndex - size + 1)
        while (minIndex < headIndex) {
            val container = cache[position(minIndex - headIndex)]
            if (container.index == minIndex) {
                if (container.timeInserted >= time) return
                container.clear()
            }
            minIndex++
        }
    }

    /**
     * Called when an item in the cache is replaced/discarded.
     */
    protected open fun discardItem(item: T) {}

    /**
     * Gets an item from the cache with a given index. Returns 'null' if there is no item with this index in the cache.
     * The item is wrapped in a [Container] to allow access to the time it was added to the cache, and we provide a
     * copy.
     */
    @JvmOverloads
    fun getContainer(index: Long, shouldCloneItem: Boolean = true): Container? {
        val result = when {
            synchronize -> synchronized(syncRoot) {
                doGet(index, shouldCloneItem)
            }

            else -> doGet(index, shouldCloneItem)
        }

        result?.let { _numHits.incrementAndGet() } ?: _numMisses.incrementAndGet()
        return result
    }

    private fun doGet(index: Long, shouldCloneItem: Boolean): Container? {
        if (index < 0) {
            return null
        }
        if (head == -1) {
            // Not initialized (empty), or newer than head.
            return null
        }

        val diff = index - cache[head].index
        if (diff > 0) {
            // The requested index is newer than the last index we have.
            return null
        }

        val position = position(diff)
        if (cache[position].index == index) {
            return cache[position].clone(shouldCloneItem)
        }
        return null
    }

    /**
     * Checks whether the cache contains an item with a given index.
     */
    fun containsIndex(index: Long): Boolean = if (synchronize) {
        synchronized(syncRoot) {
            doContains(index)
        }
    } else {
        doContains(index)
    }

    private fun doContains(index: Long): Boolean {
        if (head == -1) {
            return false
        }

        val diff = index - cache[head].index
        if (diff > 0) {
            return false
        }

        val position = position(diff)
        return (cache[position].index == index)
    }

    /**
     * Updates the [timeAdded] value of an item with a particular index, if it is in the cache. This does not change
     * [Container.timeInserted].
     */
    protected fun updateTimeAdded(index: Long, timeAdded: Long) = if (synchronize) {
        synchronized(syncRoot) {
            doUpdateTimeAdded(index, timeAdded)
        }
    } else {
        doUpdateTimeAdded(index, timeAdded)
    }

    private fun doUpdateTimeAdded(index: Long, timeAdded: Long) {
        if (head == -1 || index > cache[head].index) {
            return
        }
        val diff = index - cache[head].index
        val position = position(diff)
        if (cache[position].index == index) {
            cache[position].timeAdded = timeAdded
            cache[position].timeAddedUpdated = true
        }
    }

    /**
     * Iterates from the last index added to the cache down at most [size] elements. For each item, if it is in the
     * last 'window', calls [predicate] with the item.  If [predicate] returns [false] for any item, stops the
     * iteration and returns.  Note that if the caller must clone the item on their own if they want to keep or modify
     * it in any way.
     */
    fun forEachDescending(predicate: (T) -> Boolean) = if (synchronize) {
        synchronized(syncRoot) {
            doForEachDescending(predicate)
        }
    } else {
        doForEachDescending(predicate)
    }

    private fun doForEachDescending(predicate: (T) -> Boolean) {
        if (head == -1) return

        val indexRange = cache[head].index downTo max(cache[head].index - size, 1L)
        for (i in 0 until size) {
            val position = (head - i) floorMod size
            if (cache[position].index in indexRange) {
                // We maintain the invariant [index==-1 iff item==null]
                if (!predicate(cache[position].item!!)) {
                    return
                }
            }
        }
    }

    /**
     * Removes all items stored in the cache, calling [discardItem] for each one.
     */
    fun flush() = if (synchronize) {
        synchronized(syncRoot) {
            doFlush()
        }
    } else {
        doFlush()
    }

    private fun doFlush() {
        cache.forEach { it.clear() }
        head = -1
        minIndex = Long.MAX_VALUE
    }

    override fun getNodeStats(): NodeStatsBlock = NodeStatsBlock("ArrayCache").apply {
        addNumber("size", size)
        addNumber("numInserts", numInserts)
        addNumber("numOldInserts", numOldInserts)
        addNumber("numHits", numHits)
        addNumber("numMisses", numMisses)
        addNumber("numRequests", numHits + numMisses)
        addRatio("hitRate", "numHits", "numRequests", 1)
    }

    inner class Container(
        var item: T? = null,
        var index: Long = -1,
        /** The time the item was added, or the last time that [updateTimeAdded] set for it. */
        var timeAdded: Long = -1,
        /** The time the item was added. [updateTimeAdded] does not change it. */
        var timeInserted: Long = -1,
        /** Whether [updateTimeAdded] set [timeAdded] after the item was added. */
        var timeAddedUpdated: Boolean = false
    ) {
        internal fun clear() {
            index = -1
            item?.let { discardItem(it) }
            item = null
            timeAdded = -1
            timeInserted = -1
            timeAddedUpdated = false
        }

        fun clone(shouldCloneItem: Boolean): Container = Container(
            item?.let { if (shouldCloneItem) cloneItem(it) else it },
            index,
            timeAdded,
            timeInserted,
            timeAddedUpdated
        )
    }
}
