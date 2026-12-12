package com.noyclic.questphonexr.runtime

/** Lifecycle of a camera started only for one managed launch, not an already running user service. */
internal class EndXrGameCameraScope(
    token: String? = null,
    dispatched: Boolean = false
) {
    var token: String? = token
        private set
    var dispatched: Boolean = dispatched && token != null
        private set

    fun beginIfNeeded(newToken: String, serviceAlreadyActive: Boolean): String? {
        if (serviceAlreadyActive) return null
        token = newToken
        dispatched = false
        return newToken
    }

    fun gameDispatched() {
        dispatched = token != null
    }

    fun takeOnCancel(): String? = if (!dispatched) takeAny() else null
    fun takeAfterReturn(): String? = if (dispatched) takeAny() else null

    fun takeAny(): String? = token.also {
        token = null
        dispatched = false
    }
}

internal object EndXrCameraCommandPolicy {
    fun acceptLiveUpdate(active: Boolean, started: Boolean, permissionGranted: Boolean): Boolean =
        active && started && permissionGranted

    fun shouldStopForRevocation(active: Boolean, permissionGranted: Boolean): Boolean =
        active && !permissionGranted
}
