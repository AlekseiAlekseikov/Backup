package com.timhss.capyenergy.carplay

object CarplayAttachPolicy {

    /** Installed by the Android host; keeping the policy itself JVM-testable. */
    @Volatile
    internal var decisionLogger: ((String) -> Unit)? = null

    /**
     * R1 + R7. All five must hold before a single pixel is worth asking for.
     * Zero dimensions are rejected here because `p.f()` silently keeps the
     * previous value (§4.1) and the render loop then bails out with
     * "Missing content area" (§4.3) — a black screen with no error anywhere.
     */
    fun shouldRender(inputs: CarplayInputs): Boolean =
        inputs.dartActive &&
            inputs.activityResumed &&
            inputs.serviceConnected &&
            inputs.surfaceReady &&
            inputs.bufferWidth > 0 &&
            inputs.bufferHeight > 0

    fun decide(
        inputs: CarplayInputs,
        attached: Boolean,
        refreshRequested: Boolean,
    ): CarplayAction {
        val render = shouldRender(inputs)
        val action = when {
            render && !attached -> CarplayAction.TAKE_OVER
            render && refreshRequested -> CarplayAction.REFRESH
            !render && attached -> CarplayAction.RELEASE
            else -> CarplayAction.NONE
        }
        logDecision(action, reasonFor(action, inputs, attached, refreshRequested, render))
        return action
    }

    private fun reasonFor(
        action: CarplayAction,
        inputs: CarplayInputs,
        attached: Boolean,
        refreshRequested: Boolean,
        render: Boolean,
    ): String = when (action) {
        CarplayAction.TAKE_OVER -> "render_ready_not_attached"
        CarplayAction.REFRESH -> "refresh_requested"
        CarplayAction.RELEASE -> "render_gate_${renderGateReason(inputs)}"
        CarplayAction.NONE -> when {
            !render -> "render_gate_${renderGateReason(inputs)}"
            attached -> "already_attached"
            refreshRequested -> "no_action"
            else -> "no_refresh_requested"
        }
    }

    private fun renderGateReason(inputs: CarplayInputs): String = when {
        !inputs.dartActive -> "tab_inactive"
        !inputs.activityResumed -> "activity_paused"
        !inputs.serviceConnected -> "service_disconnected"
        !inputs.surfaceReady -> "surface_not_ready"
        inputs.bufferWidth <= 0 || inputs.bufferHeight <= 0 -> "invalid_buffer"
        else -> "not_renderable"
    }

    private fun logDecision(action: CarplayAction, reason: String) {
        runCatching { decisionLogger?.invoke("CARPLAY_ATTACH decision=${action.name} reason=$reason") }
    }
}
