package app.hiflift.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.OutputSize
import app.hiflift.engine.SdrStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "hiflift_prefs")

enum class DestinationMode(val label: String) {
    PHONE_GALLERY("Phone gallery"),
    SD_CARD_FOLDER("SD card or folder"),
}

/** What to do when a photo that was converted before is converted again. */
enum class DuplicateMode(val label: String) {
    ASK("Ask"),
    SKIP("Skip"),
    REPLACE("Replace"),
    KEEP_BOTH("Keep both"),
}

enum class SortOrder(val label: String) {
    NEWEST("Newest first"),
    OLDEST("Oldest first"),
    NAME("File name"),
    LARGEST("Largest first"),
}

data class AppSettings(
    val outputFormat: OutputFormat = OutputFormat.ULTRA_HDR_HEIC,
    val outputSize: OutputSize = OutputSize.FULL,
    val quality: Int = 95,
    /** Kept apart from [quality], because a good setting for a HEIC is a poor one for a master copy. */
    val maxQuality: Int = 98,
    val colourHdr: Boolean = true,
    /** HEIC files come out about as large as the camera's own. Replaces [quality] when on. */
    val matchSourceSize: Boolean = true,
    val sdrStyle: SdrStyle = SdrStyle.NATURAL,
    val destinationMode: DestinationMode = DestinationMode.PHONE_GALLERY,
    val phoneSubfolder: String = "HifLift/{date}",
    val filenameTemplate: String = "{name}",
    val duplicateMode: DuplicateMode = DuplicateMode.ASK,
    val copyPairedArw: Boolean = false,
    val tenBitHeic: Boolean = false,
    val hdrBoost: Boolean = true,
    val sourceTreeUri: String? = null,
    val sourceLabel: String? = null,
    val sdOutputTreeUri: String? = null,
    val sdOutputLabel: String? = null,
    val sortOrder: SortOrder = SortOrder.NEWEST,
    val gridColumns: Int = 3,
    val wallpaperColors: Boolean = false,
    /** Measured in the last batch on this phone. 0 until one has finished. */
    val msPerPhoto: Int = 0,
) {
    /** Quality of the format in use. */
    val activeQuality: Int get() = if (outputFormat == OutputFormat.MAX_JPEG) maxQuality else quality

    val matchesSize: Boolean get() = matchSourceSize && outputFormat.isHeic

    fun withActiveQuality(q: Int) =
        if (outputFormat == OutputFormat.MAX_JPEG) copy(maxQuality = q) else copy(quality = q)

    fun toConvertOptions(): ConvertOptions = ConvertOptions(
        format = outputFormat,
        quality = activeQuality,
        colourHdr = colourHdr,
        matchSourceSize = matchesSize,
        sdrStyle = sdrStyle,
        preserveMetadata = true,
        tenBitHeic = tenBitHeic,
        hdrBoost = hdrBoost,
        size = outputSize,
    )
}

class SettingsStore(private val context: Context) {
    private object Keys {
        val FORMAT = stringPreferencesKey("output_format")
        val SIZE = stringPreferencesKey("output_size")
        val QUALITY = intPreferencesKey("quality")
        val MAX_QUALITY = intPreferencesKey("max_quality")
        val COLOUR_HDR = booleanPreferencesKey("colour_hdr")
        val MATCH_SIZE = booleanPreferencesKey("match_source_size")

        /** 0.5 moved everyone to Maximum quality. Below 2, that choice is taken back once. */
        val FORMAT_GENERATION = intPreferencesKey("format_generation")
        val SDR_STYLE = stringPreferencesKey("sdr_style")
        val DEST_MODE = stringPreferencesKey("dest_mode")
        val PHONE_SUBFOLDER = stringPreferencesKey("phone_subfolder")
        val FILENAME_TEMPLATE = stringPreferencesKey("filename_template")
        val DUPLICATES = stringPreferencesKey("duplicate_mode")
        val COPY_ARW = booleanPreferencesKey("copy_arw")
        val TEN_BIT_HEIC = booleanPreferencesKey("ten_bit_heic")
        val HDR_BOOST = booleanPreferencesKey("hdr_boost")
        val SOURCE_URI = stringPreferencesKey("source_tree_uri")
        val SOURCE_LABEL = stringPreferencesKey("source_label")
        val SD_OUT_URI = stringPreferencesKey("sd_out_tree_uri")
        val SD_OUT_LABEL = stringPreferencesKey("sd_out_label")
        val SORT = stringPreferencesKey("sort_order")
        val COLUMNS = intPreferencesKey("grid_columns")
        val WALLPAPER = booleanPreferencesKey("wallpaper_colors")
        val MS_PER_PHOTO = intPreferencesKey("ms_per_photo")

        /** Written by 0.3.0 and earlier. Moved to [ConversionHistory] on first launch. */
        val LEGACY_CONVERTED = stringSetPreferencesKey("converted_keys")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map(::read).distinctUntilChanged()

    suspend fun current(): AppSettings = settings.first()

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val s = transform(read(p))
            p[Keys.FORMAT] = s.outputFormat.name
            p[Keys.FORMAT_GENERATION] = 2
            p[Keys.MAX_QUALITY] = s.maxQuality.coerceIn(90, 100)
            p[Keys.COLOUR_HDR] = s.colourHdr
            p[Keys.MATCH_SIZE] = s.matchSourceSize
            p[Keys.SIZE] = s.outputSize.name
            p[Keys.QUALITY] = s.quality.coerceIn(50, 100)
            p[Keys.SDR_STYLE] = s.sdrStyle.name
            p[Keys.DEST_MODE] = s.destinationMode.name
            p[Keys.PHONE_SUBFOLDER] = s.phoneSubfolder
            p[Keys.FILENAME_TEMPLATE] = s.filenameTemplate
            p[Keys.DUPLICATES] = s.duplicateMode.name
            p[Keys.COPY_ARW] = s.copyPairedArw
            p[Keys.TEN_BIT_HEIC] = s.tenBitHeic
            p[Keys.HDR_BOOST] = s.hdrBoost
            p[Keys.SORT] = s.sortOrder.name
            p[Keys.COLUMNS] = s.gridColumns.coerceIn(2, 6)
            p[Keys.WALLPAPER] = s.wallpaperColors
            p[Keys.MS_PER_PHOTO] = s.msPerPhoto
            fun putOrRemove(key: Preferences.Key<String>, value: String?) {
                if (value != null) p[key] = value else p.remove(key)
            }
            putOrRemove(Keys.SOURCE_URI, s.sourceTreeUri)
            putOrRemove(Keys.SOURCE_LABEL, s.sourceLabel)
            putOrRemove(Keys.SD_OUT_URI, s.sdOutputTreeUri)
            putOrRemove(Keys.SD_OUT_LABEL, s.sdOutputLabel)
        }
    }

    internal suspend fun legacyConvertedKeys(): Set<String> =
        context.dataStore.data.first()[Keys.LEGACY_CONVERTED] ?: emptySet()

    internal suspend fun dropLegacyConvertedKeys() {
        context.dataStore.edit { it.remove(Keys.LEGACY_CONVERTED) }
    }

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            outputFormat = enumOr(p[Keys.FORMAT], d.outputFormat)
                .let { if ((p[Keys.FORMAT_GENERATION] ?: 0) < 2 && it == OutputFormat.MAX_JPEG) d.outputFormat else it },
            maxQuality = p[Keys.MAX_QUALITY] ?: d.maxQuality,
            colourHdr = p[Keys.COLOUR_HDR] ?: d.colourHdr,
            matchSourceSize = p[Keys.MATCH_SIZE] ?: d.matchSourceSize,
            outputSize = enumOr(p[Keys.SIZE], d.outputSize),
            quality = p[Keys.QUALITY] ?: d.quality,
            sdrStyle = enumOr(p[Keys.SDR_STYLE], d.sdrStyle),
            destinationMode = enumOr(p[Keys.DEST_MODE], d.destinationMode),
            phoneSubfolder = p[Keys.PHONE_SUBFOLDER] ?: d.phoneSubfolder,
            filenameTemplate = p[Keys.FILENAME_TEMPLATE] ?: d.filenameTemplate,
            duplicateMode = enumOr(p[Keys.DUPLICATES], d.duplicateMode),
            copyPairedArw = p[Keys.COPY_ARW] ?: d.copyPairedArw,
            tenBitHeic = p[Keys.TEN_BIT_HEIC] ?: d.tenBitHeic,
            hdrBoost = p[Keys.HDR_BOOST] ?: d.hdrBoost,
            sourceTreeUri = p[Keys.SOURCE_URI],
            sourceLabel = p[Keys.SOURCE_LABEL],
            sdOutputTreeUri = p[Keys.SD_OUT_URI],
            sdOutputLabel = p[Keys.SD_OUT_LABEL],
            sortOrder = enumOr(p[Keys.SORT], d.sortOrder),
            gridColumns = p[Keys.COLUMNS] ?: d.gridColumns,
            wallpaperColors = p[Keys.WALLPAPER] ?: d.wallpaperColors,
            msPerPhoto = p[Keys.MS_PER_PHOTO] ?: d.msPerPhoto,
        )
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default
}
