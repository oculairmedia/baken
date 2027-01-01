package ca.oculair.baken.data.voice.plugin

import ca.oculair.baken.data.voice.plugin.manifest.Claims
import ca.oculair.baken.data.voice.plugin.manifest.Role
import ca.oculair.baken.data.voice.plugin.manifest.SpeechManifest
import ca.oculair.baken.data.voice.plugin.manifest.Weight

import ca.oculair.baken.data.voice.plugin.runtime.NativeRequirements
import ca.oculair.baken.data.voice.plugin.runtime.Packaging
import java.io.File
import java.net.URL

private const val SOURCE = "https://raw.githubusercontent.com/neuphonic/neutts/dfd1c3c88297c190f69ca6b7f7b3431373a211fa"
private const val SNAPSHOT = "0d00c58515ae2063ef41a9781a64005a0bab6ed0"
internal val mini = SpeechManifest(
    id = "neutts-mini-1", version = SNAPSHOT, kind = Role.SPEAKING, displayName = "NeuTTS Mini 1",
    languages = listOf("en"), license = "NeuTTS Open License 1.1", credits = "Neuphonic Limited",
    capabilities = Claims(streaming = true, adjustableSpeed = false, presets = listOf("Arthur", "Nora")),
    files = listOf(
        Weight("neutts-backbone-q8_0.gguf", 54083840, "03385d49ed39ff33cb560cb996b4d687c2bd504d9f9cc4bc1e829ee6deb7c119"),
        Weight("neutts-decoder-q8_0.gguf", 24452704, "3d08dd4dc9ba827b15aa14dc6e3f84bf5fee78d72f4e70ceb204090025bdc72d"),
        Weight("arthur.mtv", 57572, "695b56bd17746bbe4a361a767b16325086f1c80012b412a7e71ca403f6152b65"),
        Weight("nora.mtv", 88424, "1e4c43d6a50ba9e9f0c074ce9383d772e352a80f75b6c2a681a1a3d8073fb361"),
        Weight("base.txt", 249, "9e653d0477290c36e0570901d3f6dbf35f369e06aa551dc23770bb700e154555"),
        Weight("english.txt", 447, "8e4a9a8337bda4ae2a708e32fba44eb5ac858e1200830604634dedad0e613251"),
    ),
)

private fun miniSource(weight: Weight): URL {
    val name = weight.name
    val source = when {
        name.endsWith(".mtv") -> "$SOURCE/neutts/voices/$name"
        name.endsWith(".txt") -> "$SOURCE/runtime/src/runtime/text/resources/${name.substringBefore('.')}/acronyms.txt"
        else -> "https://huggingface.co/neuphonic/neutts-mini-1/resolve/$SNAPSHOT/$name"
    }
    return URL(source)
}

internal fun miniDetails(): Map<String, String> {
    val source = "https://github.com/neuphonic/neutts/blob/dfd1c3c88297c190f69ca6b7f7b3431373a211fa"
    val info = "Neuphonic Limited 2025–2026. Commercial use below USD 1 million annual revenue. " +
        "Arthur: VCTK 0.92, University of Edinburgh, Yamagishi et al. (2019), p232_010_mic1. " +
        "Nora: Google FLEURS, Conneau et al. (2022), en_us 16941394748691877131. " +
        "Both CC BY 4.0, cleaned with NVIDIA RE-USE and encoded. Nora transcript: FLoRes, CC BY-SA 4.0."
    return mapOf(
        "credits" to info,
        "terms" to "https://huggingface.co/neuphonic/neutts-mini-1",
        "token" to "https://huggingface.co/settings/tokens",
        "license" to "$source/LICENSE",
        "sources" to "$source/neutts/voices/VOICES.md",
    )
}

internal fun localSpeaker(directory: File, nora: Boolean): Long {
    for (language in listOf("base", "english")) {
        val dest = directory.resolve("neutts-data/$language")
        dest.mkdirs()
        directory.resolve("$language.txt").copyTo(dest.resolve("acronyms.txt"), overwrite = true)
    }
    return NeuNative.open(directory.absolutePath.encodeToByteArray(), nora)
}

internal object SpeechCpu {
    external fun supported(): Boolean
}

/** Android arm64 uses baseline kernels. Never load x86 inference code to check CPU support. */
internal fun supportsSpeechCpu(): Boolean {
    if (System.getProperty("os.arch") !in listOf("amd64", "x86_64")) return true
    val root = System.getProperty("compose.application.resources.dir") ?: return false
    return try {
        System.load(File(root, System.mapLibraryName("neutts_cpu")).absolutePath)
        SpeechCpu.supported()
    } catch (_: LinkageError) {
        false
    }
}

internal fun miniEngine(port: NeuPort = NeuNative) = EngineDefinition(
    mini, WeightSource(true, ::miniSource),
    NativeRequirements(listOf("neutts", "neutts_bridge"), peak = 160, cpu = ::supportsSpeechCpu),
    SpeakerFactory { owner, preset, directory ->
        NeuSpeech(owner, port) {
            val path = directory()
            if (port === NeuNative) localSpeaker(path, preset == "Nora")
            else port.open(path.absolutePath.encodeToByteArray(), preset == "Nora")
        }
    }, miniDetails(),
    Packaging(listOf(NeuNative::class.java, AudioSink::class.java, SpeechCpu::class.java), desktopOnly = listOf("neutts_cpu")),
)
