package com.example.mobiledigger.util

/** Free Java heap. Garbage not collected yet counts as used, so when it looks low, collect and look again. */
object Heap {
    private fun freeMb(): Long {
        val r = Runtime.getRuntime()
        return (r.maxMemory() - r.totalMemory() + r.freeMemory()) / (1024 * 1024)
    }

    /** Free heap in MB; runs a GC first when it's under [lowMb], so leftover buffers don't look like a shortage. */
    fun availableMb(lowMb: Long = 50): Long {
        val first = freeMb()
        if (first >= lowMb) return first
        System.gc()
        return freeMb()
    }
}
