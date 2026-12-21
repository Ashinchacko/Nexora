package io.nexora.mock.raid.ui

import io.nexora.mock.StorageDevice

internal data class DriveCardPresentation(
    val model: String,
    val location: String?,
    val memberships: List<String>,
    val capacityBytes: Long?,
    val temperatureC: Double?,
    val independentCapacity: StorageCapacity?,
) {
    val independentUsage get() = independentCapacity?.usage
}

internal data class StorageCardUsage(val used: Long, val total: Long, val available: Long?) {
    val fraction get() = (used.toDouble() / total).toFloat()
}

internal data class StorageCapacity(val used: Long?, val total: Long?, val available: Long?) {
    val usage get() = if (used != null && total != null && total > 0 && used in 0L..total) {
        StorageCardUsage(used, total, available)
    } else null
}

internal fun StorageDevice.filesystemCapacity(): StorageCapacity? {
    val total = fsTotal
    val used = fsUsed?.takeIf { total == null || it in 0L..total }
    val available = fsAvailable?.takeIf { total == null || it in 0L..(total - (used ?: 0)) }
    return if (used == null && total == null && available == null) null else StorageCapacity(used, total, available)
}

internal fun StorageDevice.cardUsage() = filesystemCapacity()?.usage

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
    val capacity = filesystemCapacity()
    val logicalCapacity = independentVolume?.filesystemCapacity()
    return DriveCardPresentation(
        model = modelName,
        location = if (system) "System drive" else label?.takeUnless { it == modelName },
        memberships = arrays.map { array ->
            listOfNotNull(array.presentationName(inventory),
                array.raid?.level?.takeIf(String::isNotBlank)?.storageLabel()).joinToString(" · ")
        }.distinct(),
        capacityBytes = capacityBytes,
        temperatureC = health?.temperatureC,
        independentCapacity = when {
            arrays.isNotEmpty() -> null
            capacity?.usage != null -> capacity
            else -> logicalCapacity ?: capacity
        },
    )
}
