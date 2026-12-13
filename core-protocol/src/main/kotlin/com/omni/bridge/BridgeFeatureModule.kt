package com.omni.bridge

import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin contract for a modular Bridge capability (audio relay, file server,
 * clipboard sync, call mirror, etc.).
 *
 * Kept free of `android.*` imports so this interface and [FeatureModuleRegistry] can be
 * extracted directly into `:core-protocol` in Phase 8C-3.
 */
interface BridgeFeatureModule {

    /**
     * Stable identifier matching [BridgeModuleKeys] constants (e.g. `audio_engine`).
     */
    val moduleId: String

    /**
     * Human-readable name surfaced in diagnostics and module toggle UIs.
     */
    val displayName: String

    /**
     * Dispatch/startup ordering priority; higher values run earlier on start/dispatch
     * and later on stop.
     */
    val priority: Int
        get() = 0

    /**
     * Whether this module is currently enabled for lifecycle and packet dispatch.
     */
    val isEnabled: Boolean

    /**
     * Updates the enabled state of this module.
     */
    fun setEnabled(enabled: Boolean)

    /**
     * Called when the module is started as part of an active bridge session.
     */
    suspend fun onStart() {}

    /**
     * Called when the module is stopped or the bridge session tears down.
     */
    suspend fun onStop() {}

    /**
     * Handles an inbound [ControlPacket] from [peerId].
     *
     * @return `true` if this module consumed the packet, `false` otherwise.
     */
    suspend fun onPacket(peerId: String, packet: ControlPacket): Boolean = false
}

/**
 * Thread-safe registry coordinating [BridgeFeatureModule] registration, toggle state,
 * lifecycle transitions, and inbound [ControlPacket] dispatch.
 *
 * Pure Kotlin (zero `android.*` imports) for `:core-protocol` extraction.
 */
class FeatureModuleRegistry {

    private val modules = ConcurrentHashMap<String, BridgeFeatureModule>()

    /**
     * Registers [module] under its [BridgeFeatureModule.moduleId], replacing any existing
     * registration with the same ID.
     *
     * @return the previously registered module with the same ID, or `null`.
     */
    fun register(module: BridgeFeatureModule): BridgeFeatureModule? {
        require(module.moduleId.isNotBlank()) { "BridgeFeatureModule.moduleId must not be blank" }
        return modules.put(module.moduleId, module)
    }

    /**
     * Removes the module registered under [moduleId], if present.
     */
    fun unregister(moduleId: String): BridgeFeatureModule? = modules.remove(moduleId)

    /**
     * Returns the module registered under [moduleId], or `null` if not registered.
     */
    fun get(moduleId: String): BridgeFeatureModule? = modules[moduleId]

    /**
     * Returns all registered modules sorted by descending [BridgeFeatureModule.priority],
     * then ascending [BridgeFeatureModule.moduleId].
     */
    fun allModules(): List<BridgeFeatureModule> =
        modules.values.sortedWith(
            compareByDescending<BridgeFeatureModule> { it.priority }
                .thenBy { it.moduleId }
        )

    /**
     * Returns only currently enabled modules in priority order.
     */
    fun enabledModules(): List<BridgeFeatureModule> =
        allModules().filter { it.isEnabled }

    /**
     * Sets the enabled state for the module identified by [moduleId].
     *
     * @return `true` if the module was found and updated, `false` if not registered.
     */
    fun setModuleEnabled(moduleId: String, enabled: Boolean): Boolean {
        val module = modules[moduleId] ?: return false
        module.setEnabled(enabled)
        return true
    }

    /**
     * Applies a map of module toggles (e.g. from [ControlPacket.ModeToggleCommand.moduleToggles])
     * to all matching registered modules.
     */
    fun applyModuleToggles(toggles: Map<String, Boolean>) {
        for ((moduleId, enabled) in toggles) {
            modules[moduleId]?.setEnabled(enabled)
        }
    }

    /**
     * Captures a snapshot of `moduleId -> isEnabled` for all registered modules.
     */
    fun snapshotToggles(): Map<String, Boolean> =
        modules.values.associate { it.moduleId to it.isEnabled }

    /**
     * Starts all currently enabled modules in priority order.
     */
    suspend fun startAll() {
        for (module in enabledModules()) {
            module.onStart()
        }
    }

    /**
     * Stops all registered modules in reverse priority order.
     */
    suspend fun stopAll() {
        for (module in allModules().asReversed()) {
            module.onStop()
        }
    }

    /**
     * Dispatches [packet] from [peerId] to enabled modules in priority order until one
     * consumes it.
     *
     * @return `true` if a module handled the packet, `false` otherwise.
     */
    suspend fun dispatchPacket(peerId: String, packet: ControlPacket): Boolean {
        for (module in enabledModules()) {
            if (module.onPacket(peerId, packet)) {
                return true
            }
        }
        return false
    }

    /**
     * Removes all registered modules from this registry.
     */
    fun clear() {
        modules.clear()
    }
}
