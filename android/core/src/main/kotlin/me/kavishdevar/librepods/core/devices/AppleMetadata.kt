package me.kavishdevar.librepods.core.devices

import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.data.apple.DeviceColor

@Serializable
data class AppleMetadata(
    override val name: String = "",

    val model: AirPodsModel = AirPodsModel.UNKNOWN,
    val modelName: String = "",
    val modelNumber: String = "",
    val manufacturer: String = "",

    val serialNumber: String = "",
    val leftSerialNumber: String = "",
    val rightSerialNumber: String = "",

    val version1: String = "",
    val version2: String = "",
    val version3: String = "",

    val hardwareRevision: String = "",
    val updaterIdentifier: String = "",

    val color: DeviceColor = DeviceColor.Unknown
): DeviceMetadata {
    override val iconName: String
        get() = AirPodsSpecs.getSpec(model).genericIconName

    fun displayFirmwareVersion(): String =
        version3.ifBlank { version1.ifBlank { version2 } }

    fun firmwareMajorVersion(): Int? =
        listOf(version3, version1, version2)
            .firstNotNullOfOrNull { it.trim().firstOrNull()?.digitToIntOrNull() }
}
