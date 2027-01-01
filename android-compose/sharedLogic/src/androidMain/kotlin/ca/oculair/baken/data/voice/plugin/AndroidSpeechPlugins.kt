package ca.oculair.baken.data.voice.plugin

import android.os.Build
import android.os.Process
import ca.oculair.baken.data.voice.local.LocalSpeechRecognizer
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.data.voice.vad.EndOfTurnPolicy
import java.io.File
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private const val REVISION = "498b3147c4750e775a09d7de59778cbc600a9b82"
private val miskal = SpeechManifest(
    id = "miskal-en", version = REVISION, kind = Role.LISTENING,
    license = "Apache-2.0", credits = "Freya Voice AI", languages = listOf("en"),
    files = listOf(
        Weight("miskal-en.fry", 5_854_208, "4e33219daf775b16fc2ea7decd5d8c689e833d67d9ad525382e9876e75b1030e"),
        Weight("spm-en-1024-v1.model", 15_934, "277660be595c3c99abecbcc7b5375507920cf76a6a6d7f765389cd3331f74d4f"),
    ),
    capabilities = Claims(externalVad = true),
)

/** Android catalog. Only an explicit installation opens a network connection. */
internal class AndroidSpeechPlugins(root: File, setup: VoiceSetupStore, notice: (String) -> Unit) {
    private val files = SpeechFiles(root)
    private val supported = Process.is64Bit() && Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a"
    val registry = SpeechRegistry(if (supported) listOf(miskal) else emptyList(), setup, files, notice)

    suspend fun restore() = files.restore(registry.engines)

    suspend fun installMiskal() = withContext(Dispatchers.IO) {
        check(supported)
        files.install(miskal) { weight ->
            URL("https://huggingface.co/freyavoice/miskal-en/resolve/$REVISION/${weight.name}").openStream()
        }
    }

    suspend fun listening(
        frames: () -> Flow<Frame>,
        policy: EndOfTurnPolicy,
        default: () -> LocalSpeechRecognizer,
    ): LocalSpeechRecognizer = registry.resolve(Role.LISTENING, default) { engine ->
        try {
            System.loadLibrary("miskal")
        } catch (missing: LinkageError) {
            throw IllegalStateException(missing)
        }
        PluginRecognizer(engine, frames, policy, batch = { MiskalDecoder(files.directory(engine), MiskalJni) }) {
            _, _ -> error("Batch decoder required")
        }
    }
}
