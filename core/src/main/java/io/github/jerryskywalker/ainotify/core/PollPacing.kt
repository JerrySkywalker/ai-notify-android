package io.github.jerryskywalker.ainotify.core

class PollPacing {
    private var idle = 0
    private var failures = 0

    fun success(fresh: Boolean): Long {
        failures = 0
        idle = if (fresh) 0 else (idle + 1).coerceAtMost(9)
        return if (idle <= 4) 2_000 else if (idle <= 8) 5_000 else 10_000
    }

    fun failure(): Long {
        idle = 0
        failures = (failures + 1).coerceAtMost(5)
        return (2_000L shl (failures - 1)).coerceAtMost(30_000)
    }
}
