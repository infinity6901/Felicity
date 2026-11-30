package app.simple.felicity.extensions.fragments

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.BuildConfig
import app.simple.felicity.R
import app.simple.felicity.adapters.preference.GenericPreferencesAdapter
import app.simple.felicity.databinding.FragmentPreferenceAppearanceBinding
import app.simple.felicity.databinding.HeaderPreferencesGenericBinding
import app.simple.felicity.decorations.seekbars.FelicitySeekbar
import app.simple.felicity.dialogs.app.JamendoClientIdDialog.Companion.showJamendoClientIdDialog
import app.simple.felicity.decorations.toggles.FelicityButtonGroup
import app.simple.felicity.decorations.toggles.FelicityButtonGroup.Companion.Button
import app.simple.felicity.decorations.toggles.FelicitySwitch
import app.simple.felicity.preferences.LiquidGlassPreferences
import app.simple.felicity.preferences.LyricsPreferences
import app.simple.felicity.decorations.views.AppHeader
import app.simple.felicity.decorations.views.PopupMenuItem
import app.simple.felicity.decorations.views.SharedScrollViewPopup
import app.simple.felicity.enums.PreferenceType
import app.simple.felicity.models.Preference
import app.simple.felicity.models.SeekbarState
import app.simple.felicity.preferences.AccessibilityPreferences
import app.simple.felicity.widget.WidgetGlass
import app.simple.felicity.widget.WidgetLyricStyle
import app.simple.felicity.preferences.AlbumArtPreferences
import app.simple.felicity.preferences.AppearancePreferences
import app.simple.felicity.preferences.AudioPreferences
import app.simple.felicity.preferences.BehaviourPreferences
import app.simple.felicity.preferences.ConfigurationPreferences
import app.simple.felicity.preferences.CrossfadePreferences
import app.simple.felicity.preferences.EqualizerPreferences
import androidx.documentfile.provider.DocumentFile
import app.simple.felicity.preferences.LibraryPreferences
import app.simple.felicity.preferences.PlayerPreferences
import app.simple.felicity.preferences.ServerPreferences
import app.simple.felicity.preferences.UserInterfacePreferences
import app.simple.felicity.repository.repositories.SongStatRepository
import app.simple.felicity.repository.services.AudioDatabaseService
import app.simple.felicity.theme.accents.AlbumArt
import app.simple.felicity.ui.preferences.sub.AccentColors
import app.simple.felicity.ui.preferences.sub.ArtistWhitelist
import app.simple.felicity.ui.preferences.sub.Language
import app.simple.felicity.ui.preferences.sub.MusicFolders
import app.simple.felicity.ui.preferences.sub.PanelVisibility
import app.simple.felicity.ui.preferences.sub.Themes
import app.simple.felicity.ui.preferences.sub.TypeFaces
import app.simple.felicity.ui.subpanels.PlaybackAnalytics
import com.bumptech.glide.Glide
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.function.Supplier

@Suppress("unused")
abstract class PreferenceFragment : MediaFragment() {

    private var _binding: FragmentPreferenceAppearanceBinding? = null
    protected val binding: FragmentPreferenceAppearanceBinding
        get() = _binding!!

    private var _headerBinding: HeaderPreferencesGenericBinding? = null
    protected val headerBinding: HeaderPreferencesGenericBinding
        get() = _headerBinding!!

    protected open val titleRes: Int = 0
    protected open val iconRes: Int = 0

    override val wantsMiniPlayerVisible: Boolean
        get() = false

    protected open fun getPreferencesList(): List<Preference> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        if (titleRes != 0) {
            _binding = FragmentPreferenceAppearanceBinding.inflate(inflater, container, false)
            _headerBinding = HeaderPreferencesGenericBinding.inflate(inflater, container, false)
            return _binding!!.root
        }
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireHiddenMiniPlayer()

        if (titleRes != 0) {
            _headerBinding?.title?.text = getString(titleRes)
            _headerBinding?.icon?.setImageResource(iconRes)
            _binding?.header?.setContentView(_headerBinding!!.root)
            _binding?.recyclerView?.setHasFixedSize(false)
            _binding?.recyclerView?.adapter = GenericPreferencesAdapter(getPreferencesList())
            _binding?.header?.attachTo(_binding!!.recyclerView, AppHeader.ScrollMode.HIDE_ON_SCROLL)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        _headerBinding = null
    }

    /**
     * Bookmarks:
     * Appearance Preferences: [createAppearancePanel]
     * User Interface Preferences: [createUserInterfacePanel]
     * Configuration Preferences: [createConfigurationPreferences]
     * Behavior Preferences: [createBehaviorPanel]
     * Engine Preferences: [createEnginePanel]
     * Library Preferences: [createLibraryPanel]
     * Widgets Preferences: [createWidgetsPanel]
     * Accessibility Preferences: [createAccessibilityPanel]
     * About Preferences: [createAboutPanel]
     */

    /** Liquid glass: a switch and one "how much glass" slider. */
    private fun createLiquidGlassPreferences(): List<Preference> = listOf(
            Preference(type = PreferenceType.SUB_HEADER, title = R.string.liquid_glass),
            Preference(
                    title = R.string.liquid_glass,
                    summary = R.string.liquid_glass_summary,
                    icon = R.drawable.ic_invert,
                    type = PreferenceType.SWITCH,
                    onPreferenceAction = { view, _ -> LiquidGlassPreferences.setLiquidGlass((view as FelicitySwitch).isChecked) },
                    valueProvider = Supplier { LiquidGlassPreferences.isLiquidGlass() }
            ),
            Preference(
                    title = R.string.glass_intensity,
                    summary = R.string.glass_intensity_summary,
                    icon = R.drawable.ic_invert,
                    type = PreferenceType.SLIDER,
                    onPreferenceAction = { view, _ ->
                        LiquidGlassPreferences.setIntensity((view as FelicitySeekbar).getProgress() / 100f)
                    },
                    valueProvider = Supplier {
                        SeekbarState(
                                position = LiquidGlassPreferences.getIntensity() * 100f, max = 100f, min = 0f,
                                default = LiquidGlassPreferences.DEFAULT_INTENSITY * 100f,
                                leftLabel = false, rightLabel = true,
                                rightLabelProvider = { progress, _, _ -> String.format(Locale.getDefault(), "%.0f %%", progress) },
                        )
                    }
            ),
    )

    protected fun createAppearancePanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val colors = Preference(type = PreferenceType.SUB_HEADER, title = R.string.colors)

        val themes = Preference(
                title = R.string.theme,
                summary = R.string.theme_summary,
                icon = R.drawable.ic_invert,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(Themes.newInstance(), Themes.TAG)
                }
        )

        val accentColor = Preference(
                title = R.string.accent_color,
                summary = R.string.accent_color_summary,
                icon = R.drawable.ic_palette,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(AccentColors.newInstance(), AccentColors.TAG)
                }
        )

        val albumArtPaletteStyle = Preference(
                title = R.string.album_art_palette_style,
                summary = R.string.album_art_palette_style_summary,
                icon = R.drawable.ic_tonality,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (AlbumArtPreferences.getPaletteStyle()) {
                        AlbumArtPreferences.PALETTE_STYLE_PASTEL -> getString(R.string.album_art_palette_style_pastel)
                        AlbumArtPreferences.PALETTE_STYLE_CHIC -> getString(R.string.album_art_palette_style_chic)
                        else -> getString(R.string.album_art_palette_style_retro)
                    }
                },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.album_art_palette_style_pastel),
                                    PopupMenuItem(title = R.string.album_art_palette_style_chic),
                                    PopupMenuItem(title = R.string.album_art_palette_style_retro)
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.album_art_palette_style_pastel -> {
                                        AlbumArtPreferences.setPaletteStyle(AlbumArtPreferences.PALETTE_STYLE_PASTEL)
                                        (view as TextView).text = getString(R.string.album_art_palette_style_pastel)
                                    }
                                    R.string.album_art_palette_style_chic -> {
                                        AlbumArtPreferences.setPaletteStyle(AlbumArtPreferences.PALETTE_STYLE_CHIC)
                                        (view as TextView).text = getString(R.string.album_art_palette_style_chic)
                                    }
                                    R.string.album_art_palette_style_retro -> {
                                        AlbumArtPreferences.setPaletteStyle(AlbumArtPreferences.PALETTE_STYLE_RETRO)
                                        (view as TextView).text = getString(R.string.album_art_palette_style_retro)
                                    }
                                }
                            }
                    ).show()
                }
        )

        val font = Preference(
                title = R.string.font,
                type = PreferenceType.SUB_HEADER,
        )

        val typeface = Preference(
                title = R.string.typeface,
                summary = R.string.typeface_summary,
                icon = R.drawable.ic_text_fields,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(TypeFaces.newInstance(), TypeFaces.TAG)
                }
        )

        val header = Preference(type = PreferenceType.SUB_HEADER, title = R.string.appearance)

        val cornerRadius = Preference(
                title = R.string.corner_radius,
                summary = R.string.corner_radius_summary,
                icon = R.drawable.ic_corner,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    AppearancePreferences.setCornerRadius((view as FelicitySeekbar).getProgress())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = AppearancePreferences.getCornerRadius(),
                            max = AppearancePreferences.MAX_CORNER_RADIUS,
                            min = 0F,
                            default = AppearancePreferences.DEFAULT_CORNER_RADIUS,
                            leftLabel = false,
                            rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%.1f px", progress)
                            },
                    )
                }
        )

        val spacing = Preference(
                title = R.string.vertical_spacing,
                summary = R.string.spacing_summary,
                icon = R.drawable.ic_spacing,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    AppearancePreferences.setListSpacing((view as FelicitySeekbar).getProgress())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = AppearancePreferences.getListSpacing(),
                            max = AppearancePreferences.MAX_SPACING,
                            min = 0F,
                            default = AppearancePreferences.DEFAULT_SPACING,
                            leftLabel = false,
                            rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%.1f px", progress)
                            },
                    )
                }
        )

        val effects = Preference(type = PreferenceType.SUB_HEADER, title = R.string.effects)

        val shadowEffectToggle = Preference(
                title = R.string.shadow_effect,
                summary = R.string.shadow_effect_summary,
                icon = R.drawable.ic_shadow,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AppearancePreferences.setShadowEffect((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AppearancePreferences.isShadowEffectOn()
                }
        )

        val albumArt = Preference(type = PreferenceType.SUB_HEADER, title = R.string.album_art)

        val albumArtShadows = Preference(
                title = R.string.shadows,
                summary = R.string.album_art_shadows_summary,
                icon = R.drawable.ic_shadow,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AlbumArtPreferences.setShadowEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AlbumArtPreferences.isShadowEnabled()
                }
        )

        val albumArtCorners = Preference(
                title = R.string.rounded_corners,
                summary = R.string.album_art_rounded_corners_summary,
                icon = R.drawable.ic_corner,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AlbumArtPreferences.setRoundedCornersEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AlbumArtPreferences.isRoundedCornersEnabled()
                }
        )

        val albumArtCrop = Preference(
                title = R.string.crop,
                summary = R.string.album_art_crop_summary,
                icon = R.drawable.ic_crop,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AlbumArtPreferences.setCropEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AlbumArtPreferences.isCropEnabled()
                }
        )

        val albumArtGreyscale = Preference(
                title = R.string.greyscale,
                summary = R.string.album_art_greyscale_summary,
                icon = R.drawable.ic_invert,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AlbumArtPreferences.setGreyscaleEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AlbumArtPreferences.isGreyscaleEnabled()
                }
        )


        preferences.add(colors)
        preferences.add(themes)
        preferences.add(accentColor)
        if (AppearancePreferences.getAccentColorName() == AlbumArt.IDENTIFIER) {
            preferences.add(albumArtPaletteStyle)
        }
        preferences.add(font)
        preferences.add(typeface)
        preferences.add(header)
        preferences.add(cornerRadius)
        preferences.add(spacing)
        preferences.add(effects)
        preferences.add(shadowEffectToggle)
        preferences.add(albumArt)
        preferences.add(albumArtShadows)
        preferences.add(albumArtCorners)
        preferences.add(albumArtCrop)
        preferences.add(albumArtGreyscale)
        preferences.addAll(createLiquidGlassPreferences())

        return preferences
    }

    protected fun createWidgetsPanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        fun percentSlider(
                title: Int, summary: Int, min: Float, max: Float, default: Float,
                read: () -> Float, write: (Float) -> Unit
        ) = Preference(
                title = title,
                summary = summary,
                icon = R.drawable.ic_invert,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    write((view as FelicitySeekbar).getProgress())
                    WidgetGlass.refreshWidgets(requireContext())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = read(), max = max, min = min, default = default,
                            leftLabel = false, rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%.0f %%", progress)
                            },
                    )
                }
        )

        preferences.add(Preference(type = PreferenceType.SUB_HEADER, title = R.string.glass_widgets))
        preferences.add(Preference(
                title = R.string.glass_opacity_shared,
                summary = R.string.glass_opacity_shared_summary,
                icon = R.drawable.ic_invert,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    WidgetGlass.setShared((view as FelicitySwitch).isChecked)
                    WidgetGlass.refreshWidgets(requireContext())
                },
                valueProvider = Supplier { WidgetGlass.isShared() }
        ))

        if (WidgetGlass.isShared()) {
            preferences.add(percentSlider(
                    R.string.glass_opacity_all, R.string.glass_opacity_all_summary,
                    WidgetGlass.MIN_PERCENT, WidgetGlass.MAX_PERCENT, WidgetGlass.DEFAULT_PERCENT,
                    { WidgetGlass.getAllPercent() }, { WidgetGlass.setAllPercent(it) }))
            preferences.add(percentSlider(
                    R.string.glass_transparency_all, R.string.glass_transparency_all_summary,
                    0f, WidgetGlass.MAX_TRANSPARENCY, WidgetGlass.DEFAULT_TRANSPARENCY,
                    { WidgetGlass.getAllTransparency() }, { WidgetGlass.setAllTransparency(it) }))
        } else {
            listOf(
                    Triple(WidgetGlass.Kind.BAR, R.string.glass_opacity_bar, R.string.glass_transparency_bar),
                    Triple(WidgetGlass.Kind.CARD, R.string.glass_opacity_card, R.string.glass_transparency_card),
                    Triple(WidgetGlass.Kind.PLAYER, R.string.glass_opacity_player, R.string.glass_transparency_player),
                    Triple(WidgetGlass.Kind.LYRICS, R.string.glass_opacity_lyrics, R.string.glass_transparency_lyrics),
                    Triple(WidgetGlass.Kind.UP_NEXT, R.string.glass_opacity_up_next, R.string.glass_transparency_up_next),
            ).forEach { (kind, opacityTitle, transparencyTitle) ->
                preferences.add(percentSlider(
                        opacityTitle, R.string.glass_individual_summary,
                        WidgetGlass.MIN_PERCENT, WidgetGlass.MAX_PERCENT, WidgetGlass.DEFAULT_PERCENT,
                        { WidgetGlass.getPercent(kind) }, { WidgetGlass.setPercent(kind, it) }))
                preferences.add(percentSlider(
                        transparencyTitle, R.string.glass_individual_summary,
                        0f, WidgetGlass.MAX_TRANSPARENCY, WidgetGlass.DEFAULT_TRANSPARENCY,
                        { WidgetGlass.getTransparency(kind) }, { WidgetGlass.setTransparency(kind, it) }))
            }
        }

        fun choice(
                title: Int, summary: Int, options: List<Int>,
                read: () -> Int, write: (Int) -> Unit
        ) = Preference(
                title = title,
                summary = summary,
                icon = R.drawable.ic_text_fields,
                type = PreferenceType.POPUP,
                valueProvider = { getString(options[read().coerceIn(0, options.lastIndex)]) },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = options.map { PopupMenuItem(title = it) },
                            onMenuItemClick = { picked ->
                                val index = options.indexOf(picked)
                                if (index >= 0) {
                                    write(index)
                                    (view as TextView).text = getString(picked)
                                    WidgetLyricStyle.refresh(requireContext())
                                }
                            }
                    ).show()
                }
        )

        fun toggle(title: Int, summary: Int, read: () -> Boolean, write: (Boolean) -> Unit) = Preference(
                title = title,
                summary = summary,
                icon = R.drawable.ic_text_fields,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    write((view as FelicitySwitch).isChecked)
                    WidgetLyricStyle.refresh(requireContext())
                },
                valueProvider = Supplier { read() }
        )

        fun lyricSlider(
                title: Int, summary: Int, min: Float, max: Float, default: Float,
                unit: String, read: () -> Float, write: (Float) -> Unit
        ) = Preference(
                title = title,
                summary = summary,
                icon = R.drawable.ic_text_fields,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    write((view as FelicitySeekbar).getProgress())
                    WidgetLyricStyle.refresh(requireContext())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = read(), max = max, min = min, default = default,
                            leftLabel = false, rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%.0f %s", progress, unit)
                            },
                    )
                }
        )

        preferences.add(Preference(type = PreferenceType.SUB_HEADER, title = R.string.widget_lyrics_header))
        preferences.add(choice(
                R.string.widget_lyric_version, R.string.widget_lyric_version_summary,
                listOf(R.string.widget_lyric_version_original, R.string.widget_lyric_version_romanized,
                       R.string.widget_lyric_version_translated),
                { WidgetLyricStyle.getVersion() }, { WidgetLyricStyle.setVersion(it) }))
        preferences.add(toggle(
                R.string.widget_lyric_neighbours, R.string.widget_lyric_neighbours_summary,
                { WidgetLyricStyle.isShowNeighbours() }, { WidgetLyricStyle.setShowNeighbours(it) }))
        preferences.add(lyricSlider(
                R.string.widget_lyric_size, R.string.widget_lyric_size_summary,
                WidgetLyricStyle.SIZE_MIN, WidgetLyricStyle.SIZE_MAX, WidgetLyricStyle.SIZE_DEFAULT, "sp",
                { WidgetLyricStyle.getSize() }, { WidgetLyricStyle.setSize(it) }))
        preferences.add(choice(
                R.string.widget_lyric_color, R.string.widget_lyric_note,
                listOf(R.string.widget_lyric_color_default, R.string.widget_lyric_color_accent,
                       R.string.widget_lyric_color_white),
                { WidgetLyricStyle.getColorMode() }, { WidgetLyricStyle.setColorMode(it) }))
        preferences.add(toggle(
                R.string.widget_lyric_box, R.string.widget_lyric_box_summary,
                { WidgetLyricStyle.isBox() }, { WidgetLyricStyle.setBox(it) }))
        if (WidgetLyricStyle.isBox()) {
            preferences.add(lyricSlider(
                    R.string.widget_lyric_box_opacity, R.string.widget_lyric_box_summary,
                    WidgetLyricStyle.BOX_MIN, WidgetLyricStyle.BOX_MAX, WidgetLyricStyle.BOX_DEFAULT, "%",
                    { WidgetLyricStyle.getBoxOpacity() }, { WidgetLyricStyle.setBoxOpacity(it) }))
        }

        return preferences
    }

    private val bluetoothScanPermission = registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        // Without the permission the scan can never start, so the switch goes back off.
        if (!granted) PlayerPreferences.setProximityVolume(false)
    }

    private val excludedFolderPickerLauncher = registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val docName = DocumentFile.fromTreeUri(requireContext(), uri)?.name
                ?: uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')
                ?: uri.toString()
            if (docName.isNotBlank()) {
                LibraryPreferences.addExcludedFolder(docName)
                AudioDatabaseService.refreshScan(requireContext())
                showWarning(R.string.done)
            }
        }
    }

    /** Bluetooth resume and proximity volume, both off until switched on. */
    private fun createPlaybackExtrasPreferences(): List<Preference> {
        return listOf(
                Preference(type = PreferenceType.SUB_HEADER, title = R.string.bluetooth_extras),
                Preference(
                        title = R.string.bluetooth_resume,
                        summary = R.string.bluetooth_resume_summary,
                        icon = R.drawable.ic_play,
                        type = PreferenceType.SWITCH,
                        onPreferenceAction = { view, _ -> PlayerPreferences.setBluetoothResume((view as FelicitySwitch).isChecked) },
                        valueProvider = Supplier { PlayerPreferences.isBluetoothResume() }
                ),
                Preference(
                        title = R.string.proximity_volume,
                        summary = R.string.proximity_volume_summary,
                        icon = R.drawable.ic_equalizer,
                        type = PreferenceType.SWITCH,
                        onPreferenceAction = { view, _ ->
                            val on = (view as FelicitySwitch).isChecked
                            PlayerPreferences.setProximityVolume(on)
                            if (on && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                                    androidx.core.content.ContextCompat.checkSelfPermission(
                                            requireContext(), android.Manifest.permission.BLUETOOTH_SCAN)
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                bluetoothScanPermission.launch(android.Manifest.permission.BLUETOOTH_SCAN)
                            }
                        },
                        valueProvider = Supplier { PlayerPreferences.isProximityVolume() }
                ),
        )
    }

    /** Which lyrics sources are asked, and which one wins when several have the song. */
    private fun createLyricsSourcePreferences(): List<Preference> {
        val list = mutableListOf<Preference>()
        list.add(Preference(type = PreferenceType.SUB_HEADER, title = R.string.lyrics_sources))
        listOf(
                "Better Lyrics" to R.string.lyrics_source_better_lyrics,
                "LyricsPlus" to R.string.lyrics_source_lyricsplus,
                "LRCLib" to R.string.lyrics_source_lrclib
        ).forEach { (name, title) ->
            list.add(Preference(
                    title = title,
                    summary = R.string.lyrics_source_summary,
                    icon = R.drawable.ic_lyrics,
                    type = PreferenceType.SWITCH,
                    onPreferenceAction = { view, _ ->
                        LyricsPreferences.setSourceEnabled(name, (view as FelicitySwitch).isChecked)
                    },
                    valueProvider = Supplier { LyricsPreferences.isSourceEnabled(name) }
            ))
        }
        val names = LyricsPreferences.SOURCE_NAMES
        val sourceTitles = listOf(R.string.lyrics_source_better_lyrics, R.string.lyrics_source_lyricsplus, R.string.lyrics_source_lrclib)
        list.add(Preference(
                title = R.string.lyrics_preferred_source,
                summary = R.string.lyrics_preferred_source_summary,
                icon = R.drawable.ic_lyrics,
                type = PreferenceType.POPUP,
                valueProvider = { names[LyricsPreferences.getPreferredSource()] },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = sourceTitles.map { PopupMenuItem(title = it) },
                            onMenuItemClick = { picked ->
                                val index = sourceTitles.indexOf(picked)
                                if (index >= 0) {
                                    LyricsPreferences.setPreferredSource(index)
                                    (view as TextView).text = names[index]
                                }
                            }
                    ).show()
                }
        ))
        return list
    }

    protected fun createUserInterfacePanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val homeHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.home)

        val panelVisibility = Preference(
                title = R.string.panel_visibility,
                summary = R.string.panel_visibility_summary,
                icon = R.drawable.ic_carousel,
                type = PreferenceType.PANEL,
                onPreferenceAction = { _, _ ->
                    openFragment(PanelVisibility.newInstance(), PanelVisibility.TAG)
                }
        )

        val homeInterface = Preference(
                title = R.string.change_home_interface,
                summary = R.string.change_home_interface_summary,
                icon = R.drawable.ic_home,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (UserInterfacePreferences.getHomeInterface()) {
                        UserInterfacePreferences.HOME_INTERFACE_DASHBOARD -> getString(R.string.dashboard)
                        UserInterfacePreferences.HOME_INTERFACE_ARTFLOW -> getString(R.string.artflow)
                        UserInterfacePreferences.HOME_INTERFACE_TILED -> getString(R.string.tiled)
                        UserInterfacePreferences.HOME_INTERFACE_SIMPLE -> getString(R.string.simple)
                        else -> getString(R.string.simple)
                    }
                },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.dashboard, summary = getString(R.string.dashboard_desc), isExperimental = true),
                                    PopupMenuItem(title = R.string.tiled, summary = getString(R.string.tiled_desc)),
                                    PopupMenuItem(title = R.string.artflow, summary = getString(R.string.artflow_desc), isExperimental = true),
                                    PopupMenuItem(title = R.string.simple, summary = getString(R.string.simple_desc))
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.dashboard -> {
                                        UserInterfacePreferences.setHomeInterface(UserInterfacePreferences.HOME_INTERFACE_DASHBOARD)
                                        (view as TextView).text = getString(R.string.dashboard)
                                    }
                                    R.string.tiled -> {
                                        UserInterfacePreferences.setHomeInterface(UserInterfacePreferences.HOME_INTERFACE_TILED)
                                        (view as TextView).text = getString(R.string.tiled)
                                    }
                                    R.string.artflow -> {
                                        UserInterfacePreferences.setHomeInterface(UserInterfacePreferences.HOME_INTERFACE_ARTFLOW)
                                        (view as TextView).text = getString(R.string.artflow)
                                    }
                                    R.string.simple -> {
                                        UserInterfacePreferences.setHomeInterface(UserInterfacePreferences.HOME_INTERFACE_SIMPLE)
                                        (view as TextView).text = getString(R.string.simple)
                                    }
                                }
                            },
                            onDismiss = {

                            }
                    ).show()
                }
        )

        val miniPlayerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.miniplayer)

        val miniplayerWidth = Preference(
                title = R.string.miniplayer_width,
                summary = R.string.miniplayer_width_summary,
                icon = -1,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    UserInterfacePreferences.setMiniplayerWidth((view as FelicitySeekbar).getProgress())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = UserInterfacePreferences.getMiniplayerWidth(),
                            max = UserInterfacePreferences.MAX_LANDSCAPE_MINIPLAYER_WIDTH,
                            min = UserInterfacePreferences.MIN_LANDSCAPE_MINIPLAYER_WIDTH,
                            default = UserInterfacePreferences.DEFAULT_LANDSCAPE_MINIPLAYER_WIDTH,
                            leftLabel = false,
                            rightLabel = false,
                    )
                }
        )

        val marginAroundMiniplayerToggle = Preference(
                title = R.string.margin_around_miniplayer,
                summary = R.string.margin_around_miniplayer_summary,
                icon = R.drawable.ic_border_outer,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    UserInterfacePreferences.setMarginAroundMiniplayer((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    UserInterfacePreferences.isMarginAroundMiniplayer()
                }
        )

        val playerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.player)

        val playerInterface = Preference(
                title = R.string.change_player_interface,
                summary = R.string.change_player_interface_summary,
                icon = R.drawable.ic_radio,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (UserInterfacePreferences.getPlayerInterface()) {
                        UserInterfacePreferences.PLAYER_INTERFACE_FADED -> getString(R.string.faded)
                        UserInterfacePreferences.PLAYER_INTERFACE_DEFAULT -> getString(R.string.simple)
                        UserInterfacePreferences.PLAYER_INTERFACE_CAROUSEL -> getString(R.string.carousel)
                        UserInterfacePreferences.PLAYER_INTERFACE_VINYL -> getString(R.string.vinyl)
                        else -> getString(R.string.simple)
                    }
                },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.simple, summary = getString(R.string.simple_ui_desc)),
                                    PopupMenuItem(title = R.string.faded, summary = getString(R.string.faded_ui_desc)),
                                    PopupMenuItem(title = R.string.carousel, summary = getString(R.string.carousel_ui_desc)),
                                    PopupMenuItem(title = R.string.vinyl, summary = getString(R.string.vinyl_ui_desc))
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.simple -> {
                                        UserInterfacePreferences.setPlayerInterface(UserInterfacePreferences.PLAYER_INTERFACE_DEFAULT)
                                        (view as TextView).text = getString(R.string.simple)
                                    }
                                    R.string.faded -> {
                                        UserInterfacePreferences.setPlayerInterface(UserInterfacePreferences.PLAYER_INTERFACE_FADED)
                                        (view as TextView).text = getString(R.string.faded)
                                    }
                                    R.string.carousel -> {
                                        UserInterfacePreferences.setPlayerInterface(UserInterfacePreferences.PLAYER_INTERFACE_CAROUSEL)
                                        (view as TextView).text = getString(R.string.carousel)
                                    }
                                    R.string.vinyl -> {
                                        UserInterfacePreferences.setPlayerInterface(UserInterfacePreferences.PLAYER_INTERFACE_VINYL)
                                        (view as TextView).text = getString(R.string.vinyl)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val lyricsToggle = Preference(
                title = R.string.lyrics,
                summary = R.string.show_lyrics_summary,
                icon = R.drawable.ic_lyrics,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    PlayerPreferences.setShowLyrics((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    PlayerPreferences.isShowLyrics()
                }
        )

        val stackMediaControlsToggle = Preference(
                title = R.string.stack_media_controls,
                summary = R.string.stack_media_controls_summary,
                icon = R.drawable.ic_play,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    UserInterfacePreferences.setStackMediaControls((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    UserInterfacePreferences.isStackMediaControls()
                }
        )

        val pagesHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.pages)

        val songsFirstToggle = Preference(
                title = R.string.show_songs_first,
                summary = R.string.show_songs_first_summary,
                icon = R.drawable.ic_sort,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    UserInterfacePreferences.setSongsFirstInPages((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    UserInterfacePreferences.isSongsFirstInPages()
                }
        )

        val applicationHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.application)

        val likeButton = Preference(
                title = R.string.like_icon,
                summary = R.string.like_icon_summary,
                icon = R.drawable.ic_thumb_up,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    UserInterfacePreferences.setLikeIconInsteadOfThumb((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    UserInterfacePreferences.isLikeIconInsteadOfThumb()
                }
        )

        val volumeControls = Preference(
                title = R.string.volume_controls,
                summary = R.string.volume_controls_summary,
                icon = R.drawable.ic_volume_up,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    UserInterfacePreferences.setVolumeControls((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    UserInterfacePreferences.isVolumeControls()
                }
        )

        val onlineHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.online)

        val jamendoClientId = Preference(
                title = R.string.jamendo_client_id,
                summary = R.string.jamendo_client_id_summary_short,
                icon = R.drawable.ic_radio,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    childFragmentManager.showJamendoClientIdDialog()
                }
        )

        preferences.add(homeHeader)
        preferences.add(panelVisibility)
        preferences.add(homeInterface)
        preferences.add(playerHeader)
        preferences.add(playerInterface)
        preferences.add(lyricsToggle)
        preferences.addAll(createLyricsSourcePreferences())
        preferences.addAll(createPlaybackExtrasPreferences())
        preferences.add(stackMediaControlsToggle)
        preferences.add(pagesHeader)
        preferences.add(songsFirstToggle)
        preferences.add(miniPlayerHeader)
        preferences.add(miniplayerWidth)
        preferences.add(marginAroundMiniplayerToggle)
        preferences.add(onlineHeader)
        preferences.add(jamendoClientId)
        preferences.add(applicationHeader)
        preferences.add(likeButton)
        preferences.add(volumeControls)

        return preferences
    }

    protected fun createConfigurationPreferences(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val applicationHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.application)

        val keepScreenOn = Preference(
                title = R.string.keep_screen_on,
                summary = R.string.keep_screen_on_summary,
                icon = R.drawable.ic_keep_screen_on,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    ConfigurationPreferences.setKeepScreenOn((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    ConfigurationPreferences.isKeepScreenOn()
                }
        )

        val language = Preference(
                title = R.string.language,
                summary = R.string.language_summary,
                icon = R.drawable.ic_translate,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(Language.newInstance(), Language.TAG)
                },
        )

        val serverHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.server)

        val serverPortPref = Preference(
                title = R.string.server_port,
                summary = R.string.server_port_summary,
                icon = R.drawable.ic_radio,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { _, _ ->
                    val input = EditText(requireContext()).apply {
                        inputType = android.text.InputType.TYPE_CLASS_NUMBER
                        setText(ServerPreferences.getServerPort().toString())
                        hint = "8080 (1024–65535)"
                    }
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.server_port)
                        .setView(input)
                        .setPositiveButton(R.string.save) { _, _ ->
                            val port = input.text.toString().trim().toIntOrNull()
                            if (port != null && port in 1024..65535) {
                                ServerPreferences.setServerPort(port)
                                showWarning(R.string.done)
                            } else {
                                showWarning("Port must be between 1024 and 65535")
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
        )

        val serverAllowDeleteToggle = Preference(
                title = R.string.server_allow_remote_delete,
                summary = R.string.server_allow_remote_delete_summary,
                icon = R.drawable.ic_delete,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    ServerPreferences.setAllowRemoteDelete((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    ServerPreferences.isAllowRemoteDelete()
                }
        )

        preferences.add(applicationHeader)
        preferences.add(keepScreenOn)
        preferences.add(language)
        preferences.add(serverHeader)
        preferences.add(serverPortPref)
        preferences.add(serverAllowDeleteToggle)

        return preferences
    }

    protected fun createBehaviorPanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        // List Preference
        val listHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.list)

        val fastScrollBehavior = Preference(
                title = R.string.fast_scroll_behavior,
                summary = R.string.fast_scroll_behavior_summary,
                icon = R.drawable.ic_swipe_vertical,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (BehaviourPreferences.getFastScrollBehavior()) {
                        BehaviourPreferences.HIDE_FAST_SCROLLBAR -> getString(R.string.hide)
                        BehaviourPreferences.FADE_FAST_SCROLLBAR -> getString(R.string.fade)
                        else -> getString(R.string.fade)
                    }
                },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.hide),
                                    PopupMenuItem(title = R.string.fade)
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.hide -> {
                                        BehaviourPreferences.setFastScrollBehavior(BehaviourPreferences.HIDE_FAST_SCROLLBAR)
                                        (view as TextView).text = getString(R.string.hide)
                                    }
                                    R.string.fade -> {
                                        BehaviourPreferences.setFastScrollBehavior(BehaviourPreferences.FADE_FAST_SCROLLBAR)
                                        (view as TextView).text = getString(R.string.fade)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val applicationHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.application)

        val predictiveBackToggle = Preference(
                title = R.string.predictive_back,
                summary = R.string.predictive_back_summary,
                icon = R.drawable.ic_back_gesture,
                type = PreferenceType.SWITCH,
                valueProvider = {
                    BehaviourPreferences.isPredictiveBackEnabled()
                },
                onPreferenceAction = { view, callback ->
                    val isChecked = (view as FelicitySwitch).isChecked
                    BehaviourPreferences.setPredictiveBack(isChecked)
                }
        )

        val hapticToggle = Preference(
                title = R.string.haptic_feedback,
                summary = R.string.haptic_feedback_summary,
                icon = R.drawable.ic_vibration,
                type = PreferenceType.SWITCH,
                valueProvider = {
                    BehaviourPreferences.isHapticFeedbackEnabled()
                },
                onPreferenceAction = { view, callback ->
                    val isChecked = (view as FelicitySwitch).isChecked
                    BehaviourPreferences.setHapticFeedback(isChecked)
                }
        )

        val fragmentTransition = Preference(
                title = R.string.transition,
                summary = R.string.transition_summary,
                icon = -1,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (BehaviourPreferences.getFragmentTransition()) {
                        BehaviourPreferences.TRANSITION_Z -> getString(R.string.depth)
                        BehaviourPreferences.TRANSITION_X -> getString(R.string.drift)
                        else -> getString(R.string.fade)
                    }
                },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.fade),
                                    PopupMenuItem(title = R.string.depth),
                                    PopupMenuItem(title = R.string.drift)
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.fade -> {
                                        BehaviourPreferences.setFragmentTransition(BehaviourPreferences.TRANSITION_FADE)
                                        (view as TextView).text = getString(R.string.fade)
                                    }
                                    R.string.depth -> {
                                        BehaviourPreferences.setFragmentTransition(BehaviourPreferences.TRANSITION_Z)
                                        (view as TextView).text = getString(R.string.depth)
                                    }
                                    R.string.drift -> {
                                        BehaviourPreferences.setFragmentTransition(BehaviourPreferences.TRANSITION_X)
                                        (view as TextView).text = getString(R.string.drift)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val miniplayerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.miniplayer)

        val miniPlayerVisibilityToggle = Preference(
                title = R.string.keep_mini_player_visible,
                summary = R.string.keep_mini_player_visible_summary,
                icon = -1,
                type = PreferenceType.SWITCH,
                valueProvider = {
                    BehaviourPreferences.isMiniplayerAlwaysVisible()
                },
                onPreferenceAction = { view, callback ->
                    val isChecked = (view as FelicitySwitch).isChecked
                    BehaviourPreferences.setMiniplayerAlwaysVisible(isChecked)
                }
        )

        val playerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.player)

        val textChangeEffect = Preference(
                title = R.string.text_change_effect,
                summary = R.string.text_change_effect_summary,
                icon = -1,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (BehaviourPreferences.getTextChangeEffect()) {
                        BehaviourPreferences.TEXT_EFFECT_NONE -> getString(R.string.no_effect)
                        BehaviourPreferences.TEXT_EFFECT_FADE -> getString(R.string.fade)
                        BehaviourPreferences.TEXT_EFFECT_SLIDE -> getString(R.string.slide)
                        BehaviourPreferences.TEXT_EFFECT_TYPEWRITING -> getString(R.string.typewriting)
                        else -> getString(R.string.typewriting)
                    }
                },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.no_effect),
                                    PopupMenuItem(title = R.string.fade),
                                    PopupMenuItem(title = R.string.slide),
                                    PopupMenuItem(title = R.string.typewriting)
                            ),
                            onMenuItemClick = {
                                val effect = when (it) {
                                    R.string.no_effect -> BehaviourPreferences.TEXT_EFFECT_NONE
                                    R.string.fade -> BehaviourPreferences.TEXT_EFFECT_FADE
                                    R.string.slide -> BehaviourPreferences.TEXT_EFFECT_SLIDE
                                    else -> BehaviourPreferences.TEXT_EFFECT_TYPEWRITING
                                }
                                BehaviourPreferences.setTextChangeEffect(effect)
                                (view as TextView).text = getString(it)
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        preferences.add(listHeader)
        preferences.add(fastScrollBehavior)
        preferences.add(applicationHeader)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            preferences.add(predictiveBackToggle)
        }
        preferences.add(hapticToggle)
        preferences.add(fragmentTransition)
        preferences.add(miniplayerHeader)
        preferences.add(miniPlayerVisibilityToggle)
        preferences.add(playerHeader)
        preferences.add(textChangeEffect)

        return preferences
    }

    protected fun createEnginePanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val decoderHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.decoder)

        val currentDecoder = Preference(
                title = R.string.decoder,
                summary = R.string.audio_pipeline_summary,
                icon = R.drawable.ic_memory,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (AudioPreferences.getAudioDecoder()) {
                        AudioPreferences.LOCAL_DECODER -> getString(R.string.system_hardware)
                        AudioPreferences.FFMPEG -> getString(R.string.ffmpeg)
                        else -> getString(R.string.system_hardware)
                    }
                },
                onPreferenceAction = { view, callback ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.system_hardware),
                                    PopupMenuItem(title = R.string.ffmpeg)
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.system_hardware -> {
                                        AudioPreferences.setAudioDecoder(AudioPreferences.LOCAL_DECODER)
                                        (view as TextView).text = getString(R.string.system_hardware)
                                    }
                                    R.string.ffmpeg -> {
                                        AudioPreferences.setAudioDecoder(AudioPreferences.FFMPEG)
                                        (view as TextView).text = getString(R.string.ffmpeg)
                                    }
                                }
                            },
                            onDismiss = {

                            }
                    ).show()
                }
        )

        val fallbackToSWToggle = Preference(
                title = R.string.fallback_to_software_decoder,
                summary = R.string.fallback_to_software_decoder_summary,
                icon = R.drawable.ic_warning_12dp,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setFallbackToSoftwareDecoder((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isFallbackToSoftwareDecoderEnabled()
                }
        )

        val outputHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.output)

        /**
         * Popup that lets the user choose which low-level audio API writes the final PCM
         * to the hardware. AudioTrack is the safe default; AAudio bypasses the mixer for
         * lower latency; Oboe picks the best available API automatically at runtime.
         */
        val sinkPopup = Preference(
                title = R.string.output_sink,
                summary = R.string.output_sink_summary,
                icon = R.drawable.ic_speaker,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (AudioPreferences.getOutputSink()) {
                        AudioPreferences.SINK_AAUDIO -> getString(R.string.aaudio_enabled)
                        AudioPreferences.SINK_OBOE -> getString(R.string.oboe)
                        else -> getString(R.string.audiotrack)
                    }
                },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.audiotrack, summary = getString(R.string.audiotrack_desc)),
                                    PopupMenuItem(title = R.string.aaudio_enabled, summary = getString(R.string.aaudio_desc)),
                                    PopupMenuItem(title = R.string.oboe, summary = getString(R.string.oboe_desc))
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.aaudio_enabled -> {
                                        AudioPreferences.setOutputSink(AudioPreferences.SINK_AAUDIO)
                                        (view as TextView).text = getString(R.string.aaudio_enabled)
                                    }
                                    R.string.oboe -> {
                                        AudioPreferences.setOutputSink(AudioPreferences.SINK_OBOE)
                                        (view as TextView).text = getString(R.string.oboe)
                                    }
                                    else -> {
                                        AudioPreferences.setOutputSink(AudioPreferences.SINK_AUDIO_TRACK)
                                        (view as TextView).text = getString(R.string.audiotrack)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val usbDacControl = Preference(
                title = R.string.usb_dac,
                summary = R.string.usb_dac_control_summary,
                icon = R.drawable.ic_usb,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setUsbDac((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isUsbDacEnabled()
                }
        )

        val hiresToggle = Preference(
                title = R.string.high_resolution_output,
                summary = R.string.high_resolution_output_summary,
                icon = R.drawable.ic_hires_12dp,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setHiresOutput((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isHiresOutputEnabled()
                }
        )

        val visualizerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.visualizer)

        val fftResolutionPopup = Preference(
                title = R.string.fft_resolution,
                summary = R.string.fft_resolution_summary,
                icon = R.drawable.ic_graphic_eq,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (AudioPreferences.getFftResolution()) {
                        AudioPreferences.FFT_RESOLUTION_VERY_LOW -> getString(R.string.fft_resolution_very_low)
                        AudioPreferences.FFT_RESOLUTION_LOW -> getString(R.string.fft_resolution_low)
                        AudioPreferences.FFT_RESOLUTION_HIGH -> getString(R.string.fft_resolution_high)
                        AudioPreferences.FFT_RESOLUTION_ULTRA -> getString(R.string.fft_resolution_ultra)
                        else -> getString(R.string.fft_resolution_normal)
                    }
                },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.fft_resolution_very_low),
                                    PopupMenuItem(title = R.string.fft_resolution_low),
                                    PopupMenuItem(title = R.string.fft_resolution_normal),
                                    PopupMenuItem(title = R.string.fft_resolution_high),
                                    PopupMenuItem(title = R.string.fft_resolution_ultra)
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.fft_resolution_very_low -> {
                                        AudioPreferences.setFftResolution(AudioPreferences.FFT_RESOLUTION_VERY_LOW)
                                        (view as TextView).text = getString(R.string.fft_resolution_very_low)
                                    }
                                    R.string.fft_resolution_low -> {
                                        AudioPreferences.setFftResolution(AudioPreferences.FFT_RESOLUTION_LOW)
                                        (view as TextView).text = getString(R.string.fft_resolution_low)
                                    }
                                    R.string.fft_resolution_high -> {
                                        AudioPreferences.setFftResolution(AudioPreferences.FFT_RESOLUTION_HIGH)
                                        (view as TextView).text = getString(R.string.fft_resolution_high)
                                    }
                                    R.string.fft_resolution_ultra -> {
                                        AudioPreferences.setFftResolution(AudioPreferences.FFT_RESOLUTION_ULTRA)
                                        (view as TextView).text = getString(R.string.fft_resolution_ultra)
                                    }
                                    else -> {
                                        AudioPreferences.setFftResolution(AudioPreferences.FFT_RESOLUTION_NORMAL)
                                        (view as TextView).text = getString(R.string.fft_resolution_normal)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val playbackHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.playback)

        val stereoDownmixing = Preference(
                title = R.string.force_stereo_downmixing,
                summary = R.string.force_stereo_downmixing_summary,
                icon = R.drawable.ic_headset,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setIsStereoDownmixForced((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isStereoDownmixForced()
                }
        )

        val gaplessToggle = Preference(
                title = R.string.gapless_playback,
                summary = R.string.gapless_playback_summary,
                icon = R.drawable.ic_join,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setGaplessPlayback((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isGaplessPlaybackEnabled()
                }
        )

        val skipSilenceToggle = Preference(
                title = R.string.skip_silence,
                summary = R.string.skip_silence_summary,
                icon = R.drawable.ic_skip,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AudioPreferences.setSkipSilence((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AudioPreferences.isSkipSilenceEnabled()
                }
        )

        val replayGainHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.replay_gain)

        /**
         * Master switch for tag-based ReplayGain. When turned on, the player reads the
         * REPLAYGAIN_TRACK_GAIN or REPLAYGAIN_ALBUM_GAIN tag from each file and applies
         * the encoded gain automatically every time a new track starts. The manual preamp
         * knob on the equalizer screen still works on top of this.
         */
        val autoReplayGainToggle = Preference(
                title = R.string.auto_replay_gain,
                summary = R.string.auto_replay_gain_summary,
                icon = R.drawable.ic_volume_up,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    EqualizerPreferences.setAutoReplayGainEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    EqualizerPreferences.isAutoReplayGainEnabled()
                }
        )

        /**
         * Selects which embedded tag to read when auto ReplayGain is active.
         * Track mode is the safer default for shuffle playlists because each
         * song was analyzed independently. Album mode keeps the loudness relationship
         * between tracks intact when you listen to a full album in order.
         */
        val replayGainMode = Preference(
                title = R.string.replay_gain_mode,
                summary = R.string.replay_gain_mode_summary,
                icon = -1,
                type = PreferenceType.POPUP,
                valueProvider = {
                    when (EqualizerPreferences.getReplayGainMode()) {
                        EqualizerPreferences.REPLAY_GAIN_MODE_ALBUM -> getString(R.string.replay_gain_album)
                        else -> getString(R.string.replay_gain_track)
                    }
                },
                onPreferenceAction = { view, _ ->
                    SharedScrollViewPopup(
                            container = requireContainerView(),
                            anchorView = view,
                            menuItems = listOf(
                                    PopupMenuItem(title = R.string.replay_gain_track, summary = getString(R.string.replay_gain_track_summary)),
                                    PopupMenuItem(title = R.string.replay_gain_album, summary = getString(R.string.replay_gain_album_summary))
                            ),
                            onMenuItemClick = {
                                when (it) {
                                    R.string.replay_gain_track -> {
                                        EqualizerPreferences.setReplayGainMode(EqualizerPreferences.REPLAY_GAIN_MODE_TRACK)
                                        (view as TextView).text = getString(R.string.replay_gain_track)
                                    }
                                    R.string.replay_gain_album -> {
                                        EqualizerPreferences.setReplayGainMode(EqualizerPreferences.REPLAY_GAIN_MODE_ALBUM)
                                        (view as TextView).text = getString(R.string.replay_gain_album)
                                    }
                                }
                            },
                            onDismiss = {}
                    ).show()
                }
        )

        val crossfadeHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.crossfade)

        val crossfadeToggle = Preference(
                title = R.string.crossfade,
                summary = R.string.crossfade_summary,
                icon = R.drawable.ic_crossfade,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    CrossfadePreferences.setCrossfadeEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    CrossfadePreferences.isCrossfadeEnabled()
                }
        )

        val crossfadeDuration = Preference(
                title = R.string.crossfade_duration,
                summary = R.string.crossfade_duration_summary,
                icon = R.drawable.ic_hourglass,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    CrossfadePreferences.setCrossfadeDurationMs((view as FelicitySeekbar).getProgress().toLong())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = CrossfadePreferences.getCrossfadeDurationMs().toFloat(),
                            max = CrossfadePreferences.MAX_DURATION_MS.toFloat(),
                            min = CrossfadePreferences.MIN_DURATION_MS.toFloat(),
                            default = CrossfadePreferences.DEFAULT_DURATION_MS.toFloat(),
                            leftLabel = false,
                            rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%.1f s", progress / 1000F)
                            },
                    )
                }
        )

        val crossfadeAdaptive = Preference(
                title = R.string.crossfade_adaptive,
                summary = R.string.crossfade_adaptive_summary,
                icon = R.drawable.ic_crossfade,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    CrossfadePreferences.setAdaptiveEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    CrossfadePreferences.isAdaptiveEnabled()
                }
        )

        val crossfadeManualSkip = Preference(
                title = R.string.crossfade_manual_skip,
                summary = R.string.crossfade_manual_skip_summary,
                icon = R.drawable.ic_crossfade,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    CrossfadePreferences.setManualSkipEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    CrossfadePreferences.isManualSkipEnabled()
                }
        )

        preferences.add(decoderHeader)
        preferences.add(currentDecoder)
        preferences.add(fallbackToSWToggle)
        val karaokeModeToggle = Preference(
                title = R.string.karaoke_mode,
                summary = R.string.karaoke_mode_summary,
                icon = R.drawable.ic_lyrics,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    EqualizerPreferences.setKaraokeModeEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    EqualizerPreferences.isKaraokeModeEnabled()
                }
        )

        val nightModeToggle = Preference(
                title = R.string.night_mode_dsp,
                summary = R.string.night_mode_dsp_summary,
                icon = R.drawable.ic_volume_up,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    EqualizerPreferences.setNightModeEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    EqualizerPreferences.isNightModeEnabled()
                }
        )

        preferences.add(outputHeader)
        preferences.add(sinkPopup)
        preferences.add(usbDacControl)
        preferences.add(hiresToggle)
        preferences.add(visualizerHeader)
        preferences.add(fftResolutionPopup)
        preferences.add(playbackHeader)
        preferences.add(stereoDownmixing)
        preferences.add(karaokeModeToggle)
        preferences.add(nightModeToggle)
        preferences.add(gaplessToggle)
        preferences.add(skipSilenceToggle)
        preferences.add(crossfadeHeader)
        preferences.add(crossfadeToggle)
        preferences.add(crossfadeDuration)
        preferences.add(crossfadeAdaptive)
        preferences.add(crossfadeManualSkip)
        preferences.add(replayGainHeader)
        preferences.add(autoReplayGainToggle)
        preferences.add(replayGainMode)

        return preferences
    }

    protected fun createLibraryPanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val folders = Preference(
                title = R.string.manage_music_folders,
                summary = R.string.manage_music_folders_desc,
                icon = R.drawable.ic_folder_open_outline,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(MusicFolders.newInstance(), MusicFolders.TAG)
                }
        )

        val scanLibrary = Preference(
                title = R.string.scan_library,
                summary = R.string.scan_library_summary,
                icon = R.drawable.ic_search,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    withSureDialog {
                        if (it) {
                            AudioDatabaseService.refreshScan(requireContext())
                        }
                    }
                }
        )

        val refreshLibrary = Preference(
                title = R.string.refresh_library,
                summary = R.string.refresh_library_summary,
                icon = R.drawable.ic_refresh,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    withSureDialog {
                        if (it) {
                            AudioDatabaseService.wipeScan(requireContext())
                        }
                    }
                }
        )

        val scannerOnResumeToggle = Preference(
                title = R.string.scan_on_resume,
                summary = R.string.scan_on_resume_summary,
                icon = R.drawable.ic_refresh,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setScannerOnResumeEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isScannerOnResumeEnabled()
                }
        )

        val activityHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.activity)

        val pauseActivityToggle = Preference(
                title = R.string.pause_activity,
                summary = R.string.pause_activity_summary,
                icon = R.drawable.ic_pause,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setActivityPaused((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isActivityPaused()
                }
        )

        val clearPlaybackStats = Preference(
                title = R.string.clear_playback_stats,
                summary = R.string.clear_playback_stats_summary,
                icon = R.drawable.ic_delete,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    withSureDialog {
                        if (it) {
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                                SongStatRepository(requireContext()).wipeStats()

                                withContext(Dispatchers.Main) {
                                    showWarning(R.string.done)
                                }
                            }
                        }
                    }
                }
        )

        val queueManagementHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.queue_management)

        val confirmQueueReplacementToggle = Preference(
                title = R.string.confirm_queue_replacement,
                summary = R.string.confirm_queue_replacement_summary,
                icon = R.drawable.ic_queue,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setConfirmQueueReplacementEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isConfirmQueueReplacementEnabled()
                }
        )

        val metadataHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.metadata)

        val albumArtistsInsteadOfArtists = Preference(
                title = R.string.show_album_artists,
                summary = R.string.show_album_artists_summary,
                icon = R.drawable.ic_artist,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setAlbumArtistOverArtist((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isAlbumArtistOverArtist()
                }
        )

        val artistWhitelist = Preference(
                title = R.string.artist_whitelist,
                summary = R.string.artist_whitelist_desc,
                icon = R.drawable.ic_artist,
                type = PreferenceType.PANEL,
                onPreferenceAction = { view, callback ->
                    openFragment(ArtistWhitelist.newInstance(), ArtistWhitelist.TAG)
                }
        )

        val musicBrainz = Preference(
                title = R.string.musicbrainz_enabled,
                summary = R.string.musicbrainz_enabled_summary,
                icon = R.drawable.ic_file_info,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setMusicBrainzEnabled((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isMusicBrainzEnabled()
                }
        )

        val albumArtHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.album_art)

        val mediaStoreArt = Preference(
                title = R.string.prefer_media_store_art,
                summary = R.string.prefer_media_store_art_summary,
                icon = R.drawable.ic_image,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setUseMediaStoreArtwork((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isUseMediaStoreArtwork()
                }
        )

        val scannerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.scanner)

        val minimumAudioLength = Preference(
                title = R.string.minimum_audio_length,
                summary = R.string.minimum_audio_length_summary,
                icon = R.drawable.ic_hourglass,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setMinimumAudioLength((view as FelicitySeekbar).getProgress().toInt())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = LibraryPreferences.getMinimumAudioLength().toFloat(),
                            max = 600F, // 10 minutes max
                            min = 0F,
                            default = 0F,
                            leftLabel = false,
                            rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                DateUtils.formatElapsedTime(progress.toLong())
                            },
                    )
                }
        )

        val minimumAudioSize = Preference(
                title = R.string.minimum_audio_size,
                summary = R.string.minimum_audio_size_summary,
                icon = R.drawable.ic_filter,
                type = PreferenceType.SLIDER,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setMinimumAudioSize((view as FelicitySeekbar).getProgress().toInt())
                },
                valueProvider = Supplier {
                    SeekbarState(
                            position = LibraryPreferences.getMinimumAudioSize().toFloat(),
                            max = 1024 * 20F, // 20 MB max
                            min = 0F,
                            default = 0F,
                            leftLabel = false,
                            rightLabel = true,
                            rightLabelProvider = { progress, _, _ ->
                                String.format(Locale.getDefault(), "%d MB", (progress / 1024).toInt())
                            },
                    )
                }
        )

        val filtersHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.filters)

        val skipHiddenFilesToggle = Preference(
                title = R.string.skip_hidden_files,
                summary = R.string.skip_hidden_files_summary,
                icon = R.drawable.ic_dot_16dp,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setSkipHiddenFiles((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isSkipHiddenFiles()
                }
        )

        val skipHiddenFoldersToggle = Preference(
                title = R.string.skip_hidden_folders,
                summary = R.string.skip_hidden_folders_summary,
                icon = R.drawable.ic_folder,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    LibraryPreferences.setSkipHiddenFolders((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    LibraryPreferences.isSkipHiddenFolders()
                }
        )

        val excludedFoldersPreference = Preference(
                title = app.simple.felicity.shared.R.string.excluded_folders,
                summary = app.simple.felicity.shared.R.string.excluded_folders_summary,
                icon = R.drawable.ic_folder,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    showExcludedFoldersDialog()
                }
        )

        val cacheHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.cache)

        val clearImageCache = Preference(
                title = R.string.clear_image_cache,
                summary = R.string.clear_image_cache_summary,
                icon = R.drawable.ic_image,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    withSureDialog {
                        if (it) {
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                                Glide.get(requireContext()).clearDiskCache() // Requires bg thread

                                withContext(Dispatchers.Main) {
                                    Glide.get(requireContext()).clearMemory() // Requires main thread
                                    showWarning(R.string.done) // Obviously main thread as well
                                }
                            }
                        }
                    }
                }
        )

        val playbackAnalyticsPreference = Preference(
                title = app.simple.felicity.shared.R.string.playback_analytics,
                summary = app.simple.felicity.shared.R.string.playback_analytics_summary,
                icon = R.drawable.ic_pie_16dp,
                type = PreferenceType.NORMAL,
                onPreferenceAction = { view, callback ->
                    openFragment(PlaybackAnalytics.newInstance(), PlaybackAnalytics.TAG)
                }
        )

        preferences.add(folders)
        preferences.add(scanLibrary)
        preferences.add(refreshLibrary)
        preferences.add(scannerOnResumeToggle)
        preferences.add(activityHeader)
        preferences.add(pauseActivityToggle)
        preferences.add(clearPlaybackStats)
        preferences.add(playbackAnalyticsPreference)
        preferences.add(queueManagementHeader)
        preferences.add(confirmQueueReplacementToggle)
        preferences.add(metadataHeader)
        preferences.add(albumArtistsInsteadOfArtists)
        preferences.add(artistWhitelist)
        preferences.add(musicBrainz)
        preferences.add(albumArtHeader)
        preferences.add(mediaStoreArt)
        preferences.add(scannerHeader)
        preferences.add(minimumAudioLength)
        preferences.add(minimumAudioSize)
        preferences.add(filtersHeader)
        preferences.add(skipHiddenFilesToggle)
        preferences.add(skipHiddenFoldersToggle)
        preferences.add(excludedFoldersPreference)
        preferences.add(cacheHeader)
        preferences.add(clearImageCache)

        return preferences
    }

    protected fun showExcludedFoldersDialog() {
        val currentFolders = LibraryPreferences.getExcludedFolders().toMutableList()
        val items: Array<CharSequence> = if (currentFolders.isEmpty()) {
            arrayOf("No excluded folders added yet")
        } else {
            currentFolders.map { "$it  (Tap to remove)" as CharSequence }.toTypedArray()
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(app.simple.felicity.shared.R.string.excluded_folders)
            .setItems(items) { _, which ->
                if (currentFolders.isNotEmpty()) {
                    val folderToRemove = currentFolders[which]
                    LibraryPreferences.removeExcludedFolder(folderToRemove)
                    AudioDatabaseService.refreshScan(requireContext())
                    showWarning(R.string.done)
                }
            }
            .setPositiveButton("Pick Folder") { _, _ ->
                runCatching {
                    excludedFolderPickerLauncher.launch(null)
                }.onFailure {
                    showWarning("Could not open folder picker")
                }
            }
            .setNeutralButton("Type Name/Path") { _, _ ->
                val input = EditText(requireContext()).apply {
                    hint = "e.g. WhatsApp Audio or /Music/Recordings"
                }
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Add Excluded Folder")
                    .setView(input)
                    .setPositiveButton(R.string.save) { _, _ ->
                        val path = input.text.toString().trim()
                        if (path.isNotBlank()) {
                            LibraryPreferences.addExcludedFolder(path)
                            AudioDatabaseService.refreshScan(requireContext())
                            showWarning(R.string.done)
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    protected fun createAccessibilityPanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val userInterfaceHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.user_interface)

        val divider = Preference(
                title = R.string.dividers,
                summary = R.string.dividers_summary,
                icon = R.drawable.ic_divider,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AccessibilityPreferences.setDivider((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isDividerEnabled()
                }
        )

        val highlightClickedElement = Preference(
                title = R.string.highlight_clicked_element,
                summary = R.string.highlight_clicked_element_summary,
                icon = R.drawable.ic_highlight,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AccessibilityPreferences.setHighlightMode((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isHighlightMode()
                }
        )

        val outlineClickableElements = Preference(
                title = R.string.outline_clickable_elements,
                summary = R.string.outline_clickable_elements_summary,
                icon = R.drawable.ic_border_outer,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AccessibilityPreferences.setHighlightStroke((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isHighlightStroke()
                }
        )

        val miniPlayerHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.miniplayer)

        val strokeAroundMiniplayer = Preference(
                title = R.string.stroke_around_miniplayer,
                summary = R.string.stroke_around_miniplayer_summary,
                icon = R.drawable.ic_border_outer,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AccessibilityPreferences.setStrokeAroundMiniplayer((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isStrokeAroundMiniplayerOn()
                }
        )

        val darkerMiniplayerShadow = Preference(
                title = R.string.darker_miniplayer_shadow,
                summary = R.string.darker_miniplayer_shadow_summary,
                icon = R.drawable.ic_opacity,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, _ ->
                    AccessibilityPreferences.setDarkerMiniplayerShadow((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isDarkerMiniplayerShadow()
                }
        )

        val animationsHeader = Preference(type = PreferenceType.SUB_HEADER, title = R.string.animations)

        val reduceAnimations = Preference(
                title = R.string.reduce_animations,
                summary = R.string.reduce_animations_summary,
                icon = R.drawable.ic_animation,
                type = PreferenceType.SWITCH,
                onPreferenceAction = { view, callback ->
                    AccessibilityPreferences.setReduceAnimations((view as FelicitySwitch).isChecked)
                },
                valueProvider = Supplier {
                    AccessibilityPreferences.isAnimationReduced()
                }
        )

        preferences.add(userInterfaceHeader)
        preferences.add(divider)
        preferences.add(highlightClickedElement)
        preferences.add(outlineClickableElements)
        preferences.add(miniPlayerHeader)
        preferences.add(strokeAroundMiniplayer)
        preferences.add(darkerMiniplayerShadow)
        preferences.add(animationsHeader)
        preferences.add(reduceAnimations)

        return preferences
    }

    protected fun createAboutPanel(): List<Preference> {
        val preferences = mutableListOf<Preference>()

        val appHeader = Preference(
                title = R.string.application,
                type = PreferenceType.SUB_HEADER
        )

        val appVersion = Preference(
                title = R.string.version,
                summary = BuildConfig.VERSION_NAME,
                icon = -1,
                type = PreferenceType.INFO
        )

        val socials = Preference(
                title = R.string.socials,
                type = PreferenceType.SUB_HEADER
        )

        val telegram = Preference(
                title = R.string.telegram_channel,
                summary = R.string.telegram_channel_summary,
                icon = R.drawable.ic_telegram,
                type = PreferenceType.LINK,
                onPreferenceAction = { view, callback ->
                    val intent = Intent(Intent.ACTION_VIEW, "https://t.me/felicity_music_player".toUri())
                    startActivity(intent)
                }
        )

        preferences.add(appHeader)
        preferences.add(appVersion)
        preferences.add(socials)
        preferences.add(telegram)

        return preferences
    }

    companion object {
        private const val TAG = "PreferenceFragment"
    }
}
