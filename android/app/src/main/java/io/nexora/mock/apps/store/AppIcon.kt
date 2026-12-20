package io.nexora.mock.apps.store

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.nexora.mock.R
import io.nexora.mock.apps.data.AppCategory
import io.nexora.mock.apps.data.AppsCatalog
import io.nexora.mock.design.attentionColor
import io.nexora.mock.design.shadedSurface
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object StoreColors {
    val Surface @Composable get() = MaterialTheme.colorScheme.surfaceContainer
    val Elevated @Composable get() = MaterialTheme.colorScheme.surfaceContainerHigh
    val Primary @Composable get() = MaterialTheme.colorScheme.primary
    val OnPrimary @Composable get() = MaterialTheme.colorScheme.onPrimary
    val Text @Composable get() = MaterialTheme.colorScheme.onSurface
    val SecondaryText @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
    val Warning @Composable get() = attentionColor()
    val Error @Composable get() = MaterialTheme.colorScheme.error
}

private val iconKeys = setOf(
    "immich", "jellyfin", "photoprism", "navidrome", "audiobookshelf", "syncthing", "nextcloud",
    "filebrowser", "seafile", "paperless", "vikunja", "bookstack", "joplinserver", "homeassistant",
    "nodered", "mosquitto", "vaultwarden", "adguard", "pihole", "uptimekuma", "grafana", "netdata",
    "gitea", "forgejo", "codeserver", "homepage", "homebox", "stirlingpdf", "freshrss"
)

fun knownIconKeys(): Set<String> = iconKeys

/** Launcher artwork uses the existing Nexora-drawn category glyphs. */
internal val launcherIconCategories = AppCategory.entries.associateBy { "category-${it.name}" }

/** The integration provides a hash of the current profile ID so another profile's icon cannot render. */
val LocalAppIconProfileHash = staticCompositionLocalOf<String?> { null }
private val localIconPattern = Regex("^local-icon:([a-f0-9]{64})/([a-f0-9-]{36}\\.png)$")

private fun iconResource(key: String?): Int? = when (key) {
    "immich" -> R.drawable.ic_app_immich
    "jellyfin" -> R.drawable.ic_app_jellyfin
    "photoprism" -> R.drawable.ic_app_photoprism
    "navidrome" -> R.drawable.ic_app_navidrome
    "audiobookshelf" -> R.drawable.ic_app_audiobookshelf
    "syncthing" -> R.drawable.ic_app_syncthing
    "nextcloud" -> R.drawable.ic_app_nextcloud
    "filebrowser" -> R.drawable.ic_app_filebrowser
    "seafile" -> R.drawable.ic_app_seafile
    "paperless" -> R.drawable.ic_app_paperless
    "vikunja" -> R.drawable.ic_app_vikunja
    "bookstack" -> R.drawable.ic_app_bookstack
    "joplinserver" -> R.drawable.ic_app_joplinserver
    "homeassistant" -> R.drawable.ic_app_homeassistant
    "nodered" -> R.drawable.ic_app_nodered
    "mosquitto" -> R.drawable.ic_app_mosquitto
    "vaultwarden" -> R.drawable.ic_app_vaultwarden
    "adguard" -> R.drawable.ic_app_adguard
    "pihole" -> R.drawable.ic_app_pihole
    "uptimekuma" -> R.drawable.ic_app_uptimekuma
    "grafana" -> R.drawable.ic_app_grafana
    "netdata" -> R.drawable.ic_app_netdata
    "gitea" -> R.drawable.ic_app_gitea
    "forgejo" -> R.drawable.ic_app_forgejo
    "codeserver" -> R.drawable.ic_app_codeserver
    "homepage" -> R.drawable.ic_app_homepage
    "homebox" -> R.drawable.ic_app_homebox
    "stirlingpdf" -> R.drawable.ic_app_stirlingpdf
    "freshrss" -> R.drawable.ic_app_freshrss
    else -> null
}

@Composable
fun ApplicationIcon(iconKey: String?, name: String, size: Dp = 48.dp, modifier: Modifier = Modifier) {
    val resource = iconResource(iconKey)
    val context = LocalContext.current
    val profileHash = LocalAppIconProfileHash.current
    val localBitmap by produceState<android.graphics.Bitmap?>(null, iconKey, profileHash, context) {
        val match = iconKey?.let(localIconPattern::matchEntire)
        value = if (match == null || match.groupValues[1] != profileHash) null else withContext(Dispatchers.IO) {
            runCatching {
                val root = File(context.filesDir, "app-icons").canonicalFile
                val child = File(root, iconKey.removePrefix("local-icon:")).canonicalFile
                if (!child.path.startsWith(root.path + File.separator) || !child.isFile || child.length() !in 1L..2_000_000L) null
                else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(child.path, bounds)
                    if (bounds.outWidth !in 1..256 || bounds.outHeight !in 1..256) null
                    else BitmapFactory.decodeFile(child.path)
                }
            }.getOrNull()
        }
    }
    Box(
        modifier = modifier.size(size).shadedSurface(RoundedCornerShape(10.dp), elevated = true),
        contentAlignment = Alignment.Center
    ) {
        val artwork = Modifier.size(size * 0.625f)
        if (localBitmap != null) {
            Image(bitmap = localBitmap!!.asImageBitmap(), contentDescription = null,
                modifier = artwork.clip(RoundedCornerShape(8.dp)))
        } else if (resource != null) {
            Icon(painterResource(resource), contentDescription = null, artwork, tint = Color.Unspecified)
        } else {
            val category = iconKey?.let(launcherIconCategories::get)
                ?: iconKey?.let(AppsCatalog::find)?.category
                ?: AppsCatalog.find(name.trim())?.category
                ?: AppsCatalog.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.category
                ?: AppCategory.Utilities
            Icon(categoryIconFor(category), contentDescription = null, artwork, tint = StoreColors.Primary)
        }
    }
}

/** Custom vectors keep category icons available without material-icons-extended. */
@Composable
fun categoryIconFor(category: AppCategory): ImageVector = when (category) {
    AppCategory.PhotosMedia -> CategoryGlyphs.Photo
    AppCategory.FileSyncCloud -> CategoryGlyphs.Folder
    AppCategory.Productivity -> CategoryGlyphs.Task
    AppCategory.SmartHome -> CategoryGlyphs.Home
    AppCategory.Security -> CategoryGlyphs.Shield
    AppCategory.Monitoring -> CategoryGlyphs.Pulse
    AppCategory.DeveloperTools -> CategoryGlyphs.Code
    AppCategory.Utilities -> CategoryGlyphs.Apps
}

internal fun storeLineVector(name: String, draw: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = draw
        ).build()

private object CategoryGlyphs {
    val Photo = storeLineVector("Photo") {
        moveTo(3f, 5f); lineTo(21f, 5f); lineTo(21f, 19f); lineTo(3f, 19f); close()
        moveTo(3f, 16f); lineTo(8.5f, 10.5f); lineTo(13.5f, 15.5f)
        lineTo(16.5f, 12.5f); lineTo(21f, 17f)
        moveTo(16.5f, 8f); lineTo(16.5f, 8.1f)
    }
    val Folder = storeLineVector("Folder") {
        moveTo(3f, 6f); lineTo(9.5f, 6f); lineTo(11.5f, 8f); lineTo(21f, 8f)
        lineTo(21f, 18f); lineTo(3f, 18f); close()
        moveTo(7f, 13f); lineTo(17f, 13f)
    }
    val Task = storeLineVector("Task") {
        moveTo(5f, 3f); lineTo(19f, 3f); lineTo(19f, 21f); lineTo(5f, 21f); close()
        moveTo(8f, 12f); lineTo(11f, 15f); lineTo(16f, 9f)
    }
    val Home = storeLineVector("Home") {
        moveTo(3f, 11f); lineTo(12f, 3f); lineTo(21f, 11f)
        moveTo(5f, 9.5f); lineTo(5f, 21f); lineTo(10f, 21f); lineTo(10f, 15f)
        lineTo(14f, 15f); lineTo(14f, 21f); lineTo(19f, 21f); lineTo(19f, 9.5f)
    }
    val Shield = storeLineVector("Shield") {
        moveTo(12f, 3f); lineTo(20f, 6f); lineTo(20f, 11f)
        curveTo(20f, 15.7f, 17f, 19.3f, 12f, 21f)
        curveTo(7f, 19.3f, 4f, 15.7f, 4f, 11f); lineTo(4f, 6f); close()
        moveTo(8.5f, 12f); lineTo(11f, 14.5f); lineTo(15.5f, 10f)
    }
    val Pulse = storeLineVector("Pulse") {
        moveTo(2f, 13f); lineTo(6.5f, 13f); lineTo(9.5f, 6f); lineTo(13.5f, 18f)
        lineTo(16.5f, 11f); lineTo(22f, 11f)
    }
    val Code = storeLineVector("Code") {
        moveTo(8f, 7f); lineTo(3f, 12f); lineTo(8f, 17f)
        moveTo(16f, 7f); lineTo(21f, 12f); lineTo(16f, 17f)
        moveTo(13.5f, 5f); lineTo(10.5f, 19f)
    }
    val Apps = storeLineVector("Apps") {
        moveTo(4f, 4f); lineTo(10f, 4f); lineTo(10f, 10f); lineTo(4f, 10f); close()
        moveTo(14f, 4f); lineTo(20f, 4f); lineTo(20f, 10f); lineTo(14f, 10f); close()
        moveTo(4f, 14f); lineTo(10f, 14f); lineTo(10f, 20f); lineTo(4f, 20f); close()
        moveTo(14f, 14f); lineTo(20f, 14f); lineTo(20f, 20f); lineTo(14f, 20f); close()
    }
}
