package io.nexora.mock.raid.ui

import io.nexora.mock.StorageDevice

internal data class DriveCardPresentation(
    val model: String,
    val location: String?,
    val memberships: List<String>,
    val independentUsage: StorageCardUsage?,
)

internal data class StorageCardUsage(val used: Long, val total: Long, val available: Long?) {
    val fraction get() = (used.toDouble() / total).toFloat()
}

internal fun StorageDevice.cardUsage(): StorageCardUsage? {
    val total = fsTotal ?: return null
    val used = fsUsed?.takeIf { it in 0L..total } ?: return null
    return StorageCardUsage(used, total, fsAvailable?.takeIf { it in 0L..(total - used) })
}

internal fun StorageDevice.cardPresentation(inventory: List<StorageDevice>): DriveCardPresentation {
    val arrays = inventory.detectedArrays().filter { array ->
        id in array.childIds || array.raid?.members.orEmpty().any { it.deviceId == id }
    }
    val independentVolume = if (arrays.isEmpty()) inventory.singleOrNull {
        it.raid == null && it.kind.equals("Logical", true) && it.childIds == listOf(id) &&
            it.filesystems.any { fs -> fs.mounts.isNotEmpty() }
    } else null
    val label = primaryFilesystem?.label?.takeIf(String::isNotBlank)
        ?: independentVolume?.primaryFilesystem?.label?.takeIf(String::isNotBlank)
    val modelName = model.ifBlank { name.ifBlank { "Drive" } }
    return DriveCardPresentation(
        model = modelName,
        location = if (system) "System drive" else label?.takeUnless { it == modelName },
        memberships = arrays.map { array ->
            listOfNotNull(array.presentationName(inventory),
                array.raid?.level?.takeIf(String::isNotBlank)?.storageLabel()).joinToString(" · ")
        }.distinct(),
        independentUsage = if (arrays.isEmpty()) cardUsage() ?: independentVolume?.cardUsage() else null,
    )
}
