package it.frafol.camera.config

import android.content.Context

/**
 * Importer preferences, deliberately outside [ConfigRegistry]: these control
 * checklist preselection only and are not photographic settings. Their own
 * SharedPreferences namespace also keeps them out of camera-profile resets.
 */
class GCamImportPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(NAMESPACE, Context.MODE_PRIVATE)

    var preselectApproximateMappings: Boolean
        get() = prefs.getBoolean(KEY_APPROXIMATE, false)
        set(value) { prefs.edit().putBoolean(KEY_APPROXIMATE, value).apply() }

    var preselectDeviceSpecificWhenSourceUnknown: Boolean
        get() = prefs.getBoolean(KEY_DEVICE_SPECIFIC, false)
        set(value) { prefs.edit().putBoolean(KEY_DEVICE_SPECIFIC, value).apply() }

    companion object {
        const val NAMESPACE = "gcam_import_preferences_v1"
        private const val KEY_APPROXIMATE = "preselect_approximate_mappings"
        private const val KEY_DEVICE_SPECIFIC = "preselect_device_specific_unknown_source"
    }
}

/** Pure checklist selection rules, shared by Compose UI and JVM tests. */
object GCamChecklistPolicy {
    fun initialSelection(
        values: Map<String, ConfigValue>,
        disabledKeys: Set<String>,
        quality: Map<String, MappingQuality>,
        sourceDevice: ImportSourceDevice,
        preselectApproximate: Boolean,
        preselectDeviceSpecificWhenSourceUnknown: Boolean,
        deviceSpecific: (String) -> Boolean
    ): Set<String> = values.keys.filter { key ->
        key !in disabledKeys &&
            (quality[key] != MappingQuality.APPROXIMATE || preselectApproximate) &&
            (!deviceSpecific(key) || sourceDevice == ImportSourceDevice.SAME_DEVICE ||
                (sourceDevice == ImportSourceDevice.UNKNOWN_DEVICE &&
                    preselectDeviceSpecificWhenSourceUnknown))
    }.toSet()

    /** Explicit Select all may include approximate/device-specific items, never disabled ones. */
    fun selectAll(values: Map<String, ConfigValue>, disabledKeys: Set<String>): Set<String> =
        values.keys - disabledKeys
}
