package app.hiflift.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.SdrStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File

private val Context.dataStore by preferencesDataStore(name = "hiflift_prefs")

enum class DestinationMode(val label: String, val description: String) {
    PHONE_GALLERY("Phone Gallery", "Save to Pictures/HifLift on this phone"),
    SD_CARD_FOLDER("SD Card / Folder", "Save a copy to a chosen folder on your SD card (never modifies originals)"),
}

data class AppSettings(
    val outputFormat: OutputFormat = OutputFormat.ULTRA_HDR_HEIC,
    val quality: Int = 95,
    val sdrStyle: SdrStyle = SdrStyle.NATURAL,
    val destinationMode: DestinationMode = DestinationMode.PHONE_GALLERY,
    val phoneSubfolder: String = "HifLift/{date}",
    val filenameTemplate: String = "{name}",
    val skipAlreadyConverted: Boolean = true,
    val copyPairedArw: Boolean = false,
    val tenBitHeic: Boolean = false,
    val hdrBoost: Boolean = true,
    val sourceTreeUri: String? = null,
    val sourceLabel: String? = null,
    val sdOutputTreeUri: String? = null,
    val sdOutputLabel: String? = null,
    val convertedKeys: Set<String> = emptySet(),
) {
    fun toConvertOptions(): ConvertOptions = ConvertOptions(
        format = outputFormat,
        quality = quality,
        sdrStyle = sdrStyle,
        preserveMetadata = true,
        tenBitHeic = tenBitHeic,
        hdrBoost = hdrBoost,
    )
}

class SettingsStore(private val context: Context) {
    private object Keys {
        val FORMAT = stringPreferencesKey("output_format")
        val QUALITY = intPreferencesKey("quality")
        val SDR_STYLE = stringPreferencesKey("sdr_style")
        val DEST_MODE = stringPreferencesKey("dest_mode")
        val PHONE_SUBFOLDER = stringPreferencesKey("phone_subfolder")
        val FILENAME_TEMPLATE = stringPreferencesKey("filename_template")
        val SKIP_CONVERTED = booleanPreferencesKey("skip_converted")
        val COPY_ARW = booleanPreferencesKey("copy_arw")
        val TEN_BIT_HEIC = booleanPreferencesKey("ten_bit_heic")
        val HDR_BOOST = booleanPreferencesKey("hdr_boost")
        val SOURCE_URI = stringPreferencesKey("source_tree_uri")
        val SOURCE_LABEL = stringPreferencesKey("source_label")
        val SD_OUT_URI = stringPreferencesKey("sd_out_tree_uri")
        val SD_OUT_LABEL = stringPreferencesKey("sd_out_label")
        val CONVERTED_KEYS = stringSetPreferencesKey("converted_keys")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            outputFormat = p[Keys.FORMAT]?.let { runCatching { OutputFormat.valueOf(it) }.getOrNull() }
                ?: OutputFormat.ULTRA_HDR_HEIC,
            quality = p[Keys.QUALITY] ?: 95,
            sdrStyle = p[Keys.SDR_STYLE]?.let { runCatching { SdrStyle.valueOf(it) }.getOrNull() }
                ?: SdrStyle.NATURAL,
            destinationMode = p[Keys.DEST_MODE]?.let { runCatching { DestinationMode.valueOf(it) }.getOrNull() }
                ?: DestinationMode.PHONE_GALLERY,
            phoneSubfolder = p[Keys.PHONE_SUBFOLDER] ?: "HifLift/{date}",
            filenameTemplate = p[Keys.FILENAME_TEMPLATE] ?: "{name}",
            skipAlreadyConverted = p[Keys.SKIP_CONVERTED] ?: true,
            copyPairedArw = p[Keys.COPY_ARW] ?: false,
            tenBitHeic = p[Keys.TEN_BIT_HEIC] ?: false,
            hdrBoost = p[Keys.HDR_BOOST] ?: true,
            sourceTreeUri = p[Keys.SOURCE_URI],
            sourceLabel = p[Keys.SOURCE_LABEL],
            sdOutputTreeUri = p[Keys.SD_OUT_URI],
            sdOutputLabel = p[Keys.SD_OUT_LABEL],
            convertedKeys = p[Keys.CONVERTED_KEYS] ?: emptySet(),
        )
    }

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val cur = AppSettings(
                outputFormat = p[Keys.FORMAT]?.let { runCatching { OutputFormat.valueOf(it) }.getOrNull() }
                    ?: OutputFormat.ULTRA_HDR_HEIC,
                quality = p[Keys.QUALITY] ?: 95,
                sdrStyle = p[Keys.SDR_STYLE]?.let { runCatching { SdrStyle.valueOf(it) }.getOrNull() }
                    ?: SdrStyle.NATURAL,
                destinationMode = p[Keys.DEST_MODE]?.let { runCatching { DestinationMode.valueOf(it) }.getOrNull() }
                    ?: DestinationMode.PHONE_GALLERY,
                phoneSubfolder = p[Keys.PHONE_SUBFOLDER] ?: "HifLift/{date}",
                filenameTemplate = p[Keys.FILENAME_TEMPLATE] ?: "{name}",
                skipAlreadyConverted = p[Keys.SKIP_CONVERTED] ?: true,
                copyPairedArw = p[Keys.COPY_ARW] ?: false,
                tenBitHeic = p[Keys.TEN_BIT_HEIC] ?: false,
                hdrBoost = p[Keys.HDR_BOOST] ?: true,
                sourceTreeUri = p[Keys.SOURCE_URI],
                sourceLabel = p[Keys.SOURCE_LABEL],
                sdOutputTreeUri = p[Keys.SD_OUT_URI],
                sdOutputLabel = p[Keys.SD_OUT_LABEL],
                convertedKeys = p[Keys.CONVERTED_KEYS] ?: emptySet(),
            )
            val next = transform(cur)
            p[Keys.FORMAT] = next.outputFormat.name
            p[Keys.QUALITY] = next.quality.coerceIn(50, 100)
            p[Keys.SDR_STYLE] = next.sdrStyle.name
            p[Keys.DEST_MODE] = next.destinationMode.name
            p[Keys.PHONE_SUBFOLDER] = next.phoneSubfolder
            p[Keys.FILENAME_TEMPLATE] = next.filenameTemplate
            p[Keys.SKIP_CONVERTED] = next.skipAlreadyConverted
            p[Keys.COPY_ARW] = next.copyPairedArw
            p[Keys.TEN_BIT_HEIC] = next.tenBitHeic
            p[Keys.HDR_BOOST] = next.hdrBoost
            if (next.sourceTreeUri != null) p[Keys.SOURCE_URI] = next.sourceTreeUri else p.remove(Keys.SOURCE_URI)
            if (next.sourceLabel != null) p[Keys.SOURCE_LABEL] = next.sourceLabel else p.remove(Keys.SOURCE_LABEL)
            if (next.sdOutputTreeUri != null) p[Keys.SD_OUT_URI] = next.sdOutputTreeUri else p.remove(Keys.SD_OUT_URI)
            if (next.sdOutputLabel != null) p[Keys.SD_OUT_LABEL] = next.sdOutputLabel else p.remove(Keys.SD_OUT_LABEL)
            p[Keys.CONVERTED_KEYS] = next.convertedKeys
        }
    }

    suspend fun markConverted(key: String, outputUri: String? = null) {
        context.dataStore.edit { p ->
            val set = (p[Keys.CONVERTED_KEYS] ?: emptySet()) + key
            p[Keys.CONVERTED_KEYS] = set
        }
        if (outputUri != null) {
            saveOutputUri(key, outputUri)
        }
    }

    suspend fun clearConvertedHistory() {
        context.dataStore.edit { p -> p.remove(Keys.CONVERTED_KEYS) }
        runCatching { outputMapFile().delete() }
    }

    private fun outputMapFile(): File = File(context.filesDir, "converted_outputs.tsv")

    @Synchronized
    fun getOutputUri(key: String): String? {
        val f = outputMapFile()
        if (!f.exists()) return null
        return f.readLines().lastOrNull { it.startsWith("$key\t") }?.substringAfter('\t')
    }

    @Synchronized
    private fun saveOutputUri(key: String, uri: String) {
        val f = outputMapFile()
        val map = LinkedHashMap<String, String>()
        if (f.exists()) {
            f.readLines().forEach { line ->
                val idx = line.indexOf('\t')
                if (idx > 0) map[line.substring(0, idx)] = line.substring(idx + 1)
            }
        }
        map[key] = uri
        f.writeText(map.entries.joinToString("\n") { "${it.key}\t${it.value}" })
    }
}
