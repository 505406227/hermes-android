package app.hermes.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

internal class PhoneLocationAccess(
    val approximate: Boolean,
    val precise: Boolean,
    val requestIfNeeded: (PhoneLocationPrecision) -> Boolean,
)

@Composable
internal fun rememberPhoneLocationAccess(onResult: (Boolean) -> Unit = {}): PhoneLocationAccess {
    val context = LocalContext.current
    val resume = rememberProfileResumeRevision()
    var result by remember { mutableIntStateOf(0) }
    val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
    val fine = Manifest.permission.ACCESS_FINE_LOCATION

    fun granted(name: String): Boolean = context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            result++
            onResult(granted(coarse) || granted(fine))
        }
    val approximate = remember(context, resume, result) { granted(coarse) }
    val precise = remember(context, resume, result) { granted(fine) }
    return PhoneLocationAccess(approximate, precise) { wanted ->
        val permissions =
            when {
                wanted == PhoneLocationPrecision.PRECISE && !granted(fine) -> arrayOf(coarse, fine)
                !granted(coarse) && !granted(fine) -> arrayOf(coarse)
                else -> emptyArray()
            }
        if (permissions.isNotEmpty()) permission.launch(permissions)
        permissions.isNotEmpty()
    }
}
