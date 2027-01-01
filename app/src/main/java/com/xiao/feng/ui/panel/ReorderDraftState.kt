package com.xiao.feng.ui.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class ReorderDraftState<T> {
    var target: T? by mutableStateOf<T?>(null)
        private set

    var packId: String? by mutableStateOf<String?>(null)
        private set

    var keys: List<String> by mutableStateOf<List<String>>(emptyList())
        private set

    val isReordering: Boolean
        get() = target != null

    fun begin(target: T, keys: List<String>, packId: String? = null): Boolean {
        if (keys.isEmpty()) return false
        this.packId = packId
        this.keys = keys
        this.target = target
        return true
    }

    fun move(from: Int, to: Int) {
        keys = keys.moveItem(from, to)
    }

    fun cancel() {
        target = null
        packId = null
        keys = emptyList()
    }
}
