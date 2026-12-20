package app.hermes.android

import android.app.Activity
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

internal typealias DeliverySaver = (String, String, suspend () -> ByteArray) -> Unit

private val LocalDeliverySaver = staticCompositionLocalOf<DeliverySaver?> { null }
private val stagedName = Regex("save-[a-zA-Z0-9-]+\\.tmp")

/** Keep the chosen bytes across a picker round trip, even if the originating message leaves the screen. */
@Composable
internal fun rememberDeliverySaver(
    owner: String,
    allowed: () -> Boolean = { true },
    recheck: (suspend () -> Unit)? = null,
    onMessage: (String?) -> Unit,
): DeliverySaver {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val report by rememberUpdatedState(onMessage)
    val currentOwner by rememberUpdatedState(owner)
    val canSave by rememberUpdatedState(allowed)
    val verifySource by rememberUpdatedState(recheck)
    val directory = remember(context) { File(context.cacheDir, "group-downloads") }
    var staged by rememberSaveable { mutableStateOf<String?>(null) }
    var stagedOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val name = staged
            val origin = stagedOwner
            staged = null
            stagedOwner = null
            if (name != null && stagedName.matches(name)) {
                val source = File(directory, name)
                val destination = result.data?.data
                scope.launch {
                    try {
                        if (result.resultCode == Activity.RESULT_OK && destination != null) {
                            if (origin != currentOwner || !canSave()) {
                                report("文件来源已不可访问")
                                return@launch
                            }
                            verifySource?.invoke()
                            withContext(Dispatchers.IO) {
                                source.inputStream().use { input ->
                                    check(origin == currentOwner && canSave())
                                    checkNotNull(context.contentResolver.openOutputStream(destination, "wt")).use { output ->
                                        val buffer = ByteArray(32 * 1024)
                                        var copied = 0L
                                        while (true) {
                                            val length = input.read(buffer)
                                            if (length < 0) break
                                            check(origin == currentOwner && canSave())
                                            output.write(buffer, 0, length)
                                            copied += length
                                        }
                                        check(copied == source.length() && origin == currentOwner && canSave())
                                    }
                                }
                            }
                            report(if (origin == currentOwner && canSave()) "文件已保存" else "文件来源已不可访问，请核对保存位置")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: ApiException) {
                        report(failure.message ?: "无法核实文件来源")
                    } catch (_: Exception) {
                        report(if (origin == currentOwner && canSave()) "无法保存文件，请重新选择保存位置" else "文件来源已不可访问，请核对保存位置")
                    } finally {
                        source.delete()
                    }
                }
            }
        }
    return { name, mime, load ->
        if (staged == null && !busy) {
            busy = true
            scope.launch {
                val file = File(directory, "save-${UUID.randomUUID()}.tmp")
                var handedToPicker = false
                try {
                    val bytes = load()
                    withContext(Dispatchers.IO) {
                        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法准备保存文件")
                        writeStagedDocument(file, bytes)
                    }
                    check(currentOwner == owner && canSave()) { "文件来源已不可访问" }
                    staged = file.name
                    stagedOwner = owner
                    save.launch(
                        Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(mime)
                            .putExtra(Intent.EXTRA_TITLE, name),
                    )
                    handedToPicker = true
                    report(null)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    report(failure.message ?: "无法准备保存文件")
                } finally {
                    if (!handedToPicker) {
                        staged = null
                        stagedOwner = null
                        file.delete()
                    }
                    busy = false
                }
            }
        }
    }
}

@Composable
internal fun DeliveryDocumentHost(
    owner: String = "reply",
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val save =
        rememberDeliverySaver(owner) { message ->
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    CompositionLocalProvider(LocalDeliverySaver provides save, content = content)
}

@Composable
internal fun currentDeliverySaver(): DeliverySaver? = LocalDeliverySaver.current

@Composable
internal fun DeliveryTextAction(
    label: String,
    name: String,
    mime: String,
    text: () -> String,
) {
    val save = LocalDeliverySaver.current ?: return
    TextButton(onClick = {
        save(name, mime) { withContext(Dispatchers.Default) { text().toByteArray(Charsets.UTF_8) } }
    }) { Text(label) }
}

private val csvNumber = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?%?""")

/** UTF-8 BOM for desktop spreadsheets. Preserve CSV delimiters and display formula-like input as text. */
internal fun AssistantTable.toCsv(): String =
    buildString {
        append('\uFEFF')
        for (row in listOf(header) + rows) {
            for (column in 0 until columns) {
                if (column > 0) append(',')
                val value = row.getOrNull(column).orEmpty().joinToString("") { it.text }
                val trimmed = value.trimStart()
                append('"')
                if (trimmed.firstOrNull() in listOf('=', '+', '-', '@') && !csvNumber.matches(trimmed)) append('\'')
                append(value.replace("\"", "\"\""))
                append('"')
            }
            append("\r\n")
        }
    }
