package com.xiao.feng.features.core

import android.content.Context
import com.xiao.feng.data.KvStore
import com.xiao.feng.utils.WeLogger

abstract class SwitchFeature : BaseFeature() {

    /** Optional order override within each concrete settings category. Lower values appear first. */
    open val displayOrder: Int? = null

    /**
     * Default state when the user has never toggled this feature.
     *
     * Public so the settings UI can seed its switches with the same default [startup] uses —
     * otherwise a feature defaulting to on would show as off until first toggled.
     */
    open val defaultEnabled: Boolean = false

    /** Whether the feature should be active at startup, given the cached preference. */
    protected open val shouldEnableOnStartup: Boolean
        get() = _isEnabled

    /**
     * Applies the cached user preference from [stored].
     *
     * [stored] is the single-query snapshot of every boolean preference ([KvStore.getBooleanEntries]);
     * a technicalId absent from it was never stored, so the feature keeps [defaultEnabled]. Reading
     * per feature instead costs one SQLite query on the cold-start main thread for each of the
     * 250+ switch features.
     */
    fun loadPersistedState(stored: Map<String, Boolean>) {
        _isEnabled = stored[technicalId] ?: defaultEnabled
    }

    final override fun startup() {
        if (shouldEnableOnStartup) enable()
    }

    /** Cached user preference (desired state). Distinct from [isActive], the runtime truth. */
    @Suppress("PropertyName")
    protected var _isEnabled = false

    var isEnabled
        get() = _isEnabled
        set(value) {
            if (_isEnabled == value) return
            _isEnabled = value
            if (value) {
                WeLogger.i("SwitchFeature", "enabling $technicalPath...")
                enable()
            } else {
                WeLogger.i("SwitchFeature", "disabling $technicalPath...")
                disable()
            }
        }

    private var toggleCompletionCallback: Runnable? = null

    open fun onBeforeToggle(newState: Boolean, context: Context): Boolean = true

    fun setToggleCompletionCallback(callback: Runnable) {
        toggleCompletionCallback = callback
    }

    fun applyToggle(newState: Boolean) {
        KvStore.putBool(technicalId, newState)
        isEnabled = newState
        toggleCompletionCallback?.run()
    }
}
