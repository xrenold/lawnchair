package app.lawnchair.ui.preferences.destinations

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import app.lawnchair.metro.live.LiveTileData
import app.lawnchair.util.isDefaultLauncher
import app.lawnchair.metro.start.ParallaxBackgroundView
import app.lawnchair.ui.preferences.components.controls.ClickablePreference
import app.lawnchair.metro.theme.MetroTheme
import app.lawnchair.preferences.getAdapter
import app.lawnchair.preferences.preferenceManager
import app.lawnchair.ui.preferences.components.controls.ListPreference
import app.lawnchair.ui.preferences.components.controls.ListPreferenceEntry
import app.lawnchair.ui.preferences.components.controls.SliderPreference
import app.lawnchair.ui.preferences.components.controls.SwitchPreference
import app.lawnchair.ui.preferences.components.layout.ExpandAndShrink
import app.lawnchair.ui.preferences.components.layout.PreferenceGroup

/** Metro Start screen settings, shown at the top of the Home screen settings page. */
@Composable
fun MetroPreferenceGroups() {
    val prefs = preferenceManager()
    val startEnabled = prefs.metroTiles.getAdapter()

    SetupPreferenceGroup(visible = startEnabled.state.value)

    PreferenceGroup(heading = "start") {
        // Pane is always the Start screen; Lawnchair's home screen isn't offered any more.
        ExpandAndShrink(visible = startEnabled.state.value) {
            val ctx = LocalContext.current
            ClickablePreference(
                label = "auto layout",
                subtitle = "Hold the arrow at the end of Start to arrange it from your usage. " +
                    if (app.lawnchair.metro.data.MetroUsage.hasUsageAccess(ctx)) "Usage access is on." else "Works better with usage access (see Setup & permissions).",
                onClick = {
                    ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value) {
            SwitchPreference(
                adapter = prefs.metroLayoutLocked.getAdapter(),
                label = "lock start layout",
                description = "No moving, resizing, unpinning, pinning or auto layout. Tile settings still work.",
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value) {
            SwitchPreference(
                adapter = prefs.metroShowMoreTiles.getAdapter(),
                label = "show more tiles",
                description = "6 columns of small tiles instead of 4",
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value) {
            ListPreference(
                adapter = prefs.metroLaunchAnimation.getAdapter(),
                label = "app opening animation",
                entries = listOf(
                    ListPreferenceEntry(app.lawnchair.metro.motion.AppOpen.TURNSTILE) { "turnstile (windows phone)" },
                    ListPreferenceEntry(app.lawnchair.metro.motion.AppOpen.ZOOM) { "zoom from the tile" },
                    ListPreferenceEntry(app.lawnchair.metro.motion.AppOpen.NONE) { "none" },
                ),
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value) {
            ListPreference(
                adapter = prefs.metroBackground.getAdapter(),
                label = "background",
                entries = listOf(
                    ListPreferenceEntry(MetroTheme.BG_BLACK) { "black" },
                    ListPreferenceEntry(MetroTheme.BG_WALLPAPER) { "wallpaper" },
                    ListPreferenceEntry(MetroTheme.BG_WINDOW) { "wallpaper through tiles" },
                ),
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value && prefs.metroBackground.getAdapter().state.value == MetroTheme.BG_WINDOW) {
            ListPreference(
                adapter = prefs.metroTileStyle.getAdapter(),
                label = "tile style",
                entries = listOf(
                    ListPreferenceEntry(app.lawnchair.metro.theme.Glass.GLASS) { "glass (frosted)" },
                    ListPreferenceEntry(app.lawnchair.metro.theme.Glass.CLEAR) { "clear" },
                ),
            )
        }
        ExpandAndShrink(visible = startEnabled.state.value && prefs.metroBackground.getAdapter().state.value == MetroTheme.BG_WINDOW) {
            SwitchPreference(
                adapter = prefs.metroAppListPhoto.getAdapter(),
                label = "background behind the app list",
                description = "The app list sits over the background instead of black; app squares are solid",
            )
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value && prefs.metroBackground.getAdapter().state.value != MetroTheme.BG_BLACK) {
        PreferenceGroup(heading = "background photo") {
            val context = LocalContext.current
            val photoVersion = prefs.metroBackgroundPhoto.getAdapter()
            val hasPhoto = photoVersion.state.value > 0 && ParallaxBackgroundView.file(context).exists()
            // A picked photo opens a full-screen preview with your tiles over it; it's saved
            // (cropped to what you positioned) only when you tap Apply there.
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
                if (uri == null) return@rememberLauncherForActivityResult
                runCatching { app.lawnchair.metro.start.BackgroundPreviewActivity.start(context, uri) }
                    .onFailure { Toast.makeText(context, "Couldn't use that photo", Toast.LENGTH_SHORT).show() }
            }
            ClickablePreference(
                label = if (hasPhoto) "change background photo" else "choose background photo",
                subtitle = "Shown behind the tiles, drifting gently as you scroll. " +
                    "Android doesn't let launchers move the system wallpaper this way.",
                onClick = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
            )
            ClickablePreference(
                label = "generate gradient",
                subtitle = "A soft random colour gradient, shuffled in a preview. While music plays, Start's " +
                    "background takes the album's colours, and goes back when the music stops.",
                onClick = { app.lawnchair.metro.start.BackgroundPreviewActivity.startGradient(context) },
            )
            ExpandAndShrink(visible = hasPhoto && app.lawnchair.metro.start.DepthLayers.available(context)) {
                SwitchPreference(
                    adapter = prefs.metroDepthParallax.getAdapter(),
                    label = "depth parallax",
                    description = "Splits the photo into near, middle and far layers that drift at their own " +
                        "speeds. Prepared once per photo, on your phone, in a few seconds.\nLast: " +
                        app.lawnchair.metro.start.DepthLayers.status(context),
                )
            }
            ExpandAndShrink(visible = hasPhoto) {
                ClickablePreference(
                    label = "use system wallpaper instead",
                    onClick = {
                        ParallaxBackgroundView.file(context).delete()
                        photoVersion.onChange(0)
                    },
                )
            }
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value) {
        PreferenceGroup(heading = "tiles & colours") {
            val iconCtx = LocalContext.current
            val packs = androidx.compose.runtime.remember {
                val pm = iconCtx.packageManager
                app.lawnchair.ui.preferences.iconPackIntents
                    .flatMap { runCatching { pm.queryIntentActivities(it, 0) }.getOrDefault(emptyList()) }
                    .associateBy { it.activityInfo.packageName }
                    .map { (pkg, info) -> pkg to info.loadLabel(pm).toString() }
                    .sortedBy { it.second.lowercase() }
            }
            ListPreference(
                adapter = prefs.metroIconPack.getAdapter(),
                label = "icon pack",
                description = "Line packs like Arcticons suit tiles best. Apps the pack doesn't cover keep their usual icon.",
                entries = listOf(ListPreferenceEntry("") { "none (system icons)" }) +
                    packs.map { (pkg, name) -> ListPreferenceEntry(pkg) { name } },
            )
            SliderPreference(
                label = "tile icon size",
                adapter = prefs.metroIconSize.getAdapter(),
                valueRange = 50..150,
                step = 5,
                showUnit = "%",
            )
            ListPreference(
                adapter = prefs.metroLegibility.getAdapter(),
                label = "background dim",
                description = "Dims bright wallpapers and photos just enough for tiles and text to stay readable. Dark backgrounds aren't dimmed.",
                entries = listOf(
                    ListPreferenceEntry(0) { "off" },
                    ListPreferenceEntry(1) { "auto" },
                    ListPreferenceEntry(2) { "auto + stronger" },
                ),
            )
            val colorMode = prefs.metroColorMode.getAdapter()
            ListPreference(
                adapter = colorMode,
                label = "tile colours",
                entries = listOf(
                    ListPreferenceEntry(MetroTheme.MODE_MONET) { "material you accent" },
                    ListPreferenceEntry(MetroTheme.MODE_MONET_TONAL) { "material you mix" },
                    ListPreferenceEntry(MetroTheme.MODE_CLASSIC) { "classic accents" },
                ),
            )
            ExpandAndShrink(visible = colorMode.state.value == MetroTheme.MODE_CLASSIC) {
                ListPreference(
                    adapter = prefs.metroClassicAccent.getAdapter(),
                    label = "accent colour",
                    entries = MetroTheme.CLASSIC_ACCENTS.keys.map { name ->
                        ListPreferenceEntry(name) { name }
                    },
                )
            }
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value) {
        PreferenceGroup(heading = "info tiles") {
            val ctx = LocalContext.current
            ClickablePreference(
                label = "calendars shown",
                subtitle = "Choose which calendars appear on the calendar tile",
                onClick = {
                    val cals = app.lawnchair.metro.info.InfoTiles.calendars(ctx)
                    if (cals.isEmpty()) {
                        Toast.makeText(ctx, "Allow calendar access first", Toast.LENGTH_SHORT).show()
                    } else {
                        val hiddenPref = prefs.metroHiddenCalendars
                        val hidden = hiddenPref.get().split(',').mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
                        val checked = BooleanArray(cals.size) { cals[it].first !in hidden }
                        app.lawnchair.metro.ui.PaneDialog.chooseMany(ctx, "calendars shown", cals.map { it.second }, checked) { on ->
                            cals.forEachIndexed { i, cal -> if (on[i]) hidden -= cal.first else hidden += cal.first }
                            hiddenPref.set(hidden.joinToString(","))
                            app.lawnchair.metro.info.InfoTiles.refreshCalendar()
                        }
                    }
                },
            )
            // Live tile apps: which app's tile carries each info tile.
            listOf(
                app.lawnchair.metro.info.InfoKind.CALENDAR to "calendar tile app",
                app.lawnchair.metro.info.InfoKind.PHOTOS to "photos tile app",
                app.lawnchair.metro.info.InfoKind.WEATHER to "weather tile app",
                app.lawnchair.metro.info.InfoKind.CLOCK to "clock tile app",
            ).forEach { (kind, title) ->
                val pref = app.lawnchair.metro.info.InfoTiles.appPref(ctx, kind)
                val chosen = pref.getAdapter().state.value
                val chosenLabel = if (chosen.isEmpty()) {
                    "automatic"
                } else {
                    runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(chosen, 0)).toString() }.getOrDefault(chosen)
                }
                ClickablePreference(
                    label = title,
                    subtitle = chosenLabel,
                    onClick = { MetroAppPicker.show(ctx, title, chosen) { pkg -> app.lawnchair.metro.info.InfoTiles.setApp(ctx, kind, pkg) } },
                )
            }
            SwitchPreference(
                adapter = prefs.metroAllDayEvents.getAdapter(),
                label = "show all-day events",
                description = "On the calendar tile and agenda",
            )
            if (!app.lawnchair.metro.info.PhotoPicks.pickerForced) {
                val chosenOnly = prefs.metroPhotosChosenOnly.getAdapter()
                SwitchPreference(
                    adapter = chosenOnly,
                    label = "chosen photos only",
                    description = if (chosenOnly.state.value) {
                        "The Photos tile shows only photos you choose. Choose them under setup & permissions, or from the tile's menu."
                    } else {
                        "Off: the Photos tile picks from your recent camera photos"
                    },
                )
                androidx.compose.runtime.LaunchedEffect(chosenOnly.state.value) {
                    app.lawnchair.metro.info.InfoTiles.reloadPhotos()
                }
            }
            SwitchPreference(
                adapter = prefs.metroPhotoSlideshow.getAdapter(),
                label = "photo slideshow",
                description = if (app.lawnchair.metro.info.PhotoPicks.pickerOnly) {
                    "The Photos tile shows the photos you chose"
                } else {
                    "The Photos tile shows camera photos from the last 30 days"
                },
            )
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value) {
        PreferenceGroup(heading = "troubleshooting") {
            val ctx = LocalContext.current
            ClickablePreference(
                label = "crash reports",
                subtitle = "Saved on this phone only. Tap to see them and share one.",
                onClick = {
                    val reports = app.lawnchair.metro.CrashLog.reports(ctx)
                    if (reports.isEmpty()) {
                        Toast.makeText(ctx, "No crashes so far", Toast.LENGTH_SHORT).show()
                    } else {
                        app.lawnchair.metro.ui.PaneDialog.choose(ctx, "crash reports", reports.map { "${it.second}\n${it.third}" }) { i ->
                            app.lawnchair.metro.CrashLog.share(ctx, reports[i].first)
                        }
                    }
                },
            )
            ClickablePreference(
                label = "share activity log",
                subtitle = "What Pane has been doing lately, for when something looks wrong without crashing.",
                onClick = { app.lawnchair.metro.CrashLog.shareLog(ctx) },
            )
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value) {
        PreferenceGroup(heading = "live tiles") {
            val context = LocalContext.current
            SwitchPreference(
                adapter = prefs.metroLiveTiles.getAdapter(),
                label = "live tiles",
                description = "Tiles flip to show new messages and what's playing",
            )
            SwitchPreference(
                adapter = prefs.metroMessagePeek.getAdapter(),
                label = "show message text on tiles",
                description = "Live tiles can show the sender and first line of new messages",
            )
        }
    }

    ExpandAndShrink(visible = startEnabled.state.value) {
        PreferenceGroup(heading = "about pane") {
            val ctx = LocalContext.current
            ClickablePreference(
                label = "version",
                subtitle = com.android.launcher3.BuildConfig.VERSION_NAME,
                onClick = {},
            )
            ClickablePreference(
                label = "privacy",
                subtitle = "Nothing you see in Pane leaves your phone, apart from a weather lookup for your approximate area.",
                onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            )
            ClickablePreference(
                label = "credits and licences",
                subtitle = "Pane is open source (GPL-3.0), built on Lawnchair and Android's Launcher3. Font: Selawik.",
                onClick = {
                    val text = runCatching { ctx.assets.open("pane_licenses.txt").bufferedReader().use { it.readText() } }.getOrDefault("")
                    app.lawnchair.metro.ui.PaneDialog.message(ctx, "credits and licences", text)
                },
            )
        }
    }
}

private const val PRIVACY_URL = "https://github.com/xrenold/lawnchair/blob/metro/PRIVACY.md"

/** A simple list of launchable apps, with "Automatic" at the top. */
private object MetroAppPicker {
    fun show(context: android.content.Context, title: String, current: String, onPick: (String) -> Unit) {
        val la = context.getSystemService(android.content.pm.LauncherApps::class.java)
        val collator = java.text.Collator.getInstance()
        val apps = la?.getActivityList(null, android.os.Process.myUserHandle()).orEmpty()
            .distinctBy { it.componentName.packageName }
            .filter { it.componentName.packageName != context.packageName }
            .sortedWith { a, b -> collator.compare(a.label.toString(), b.label.toString()) }
        val labels = listOf("automatic") + apps.map { it.label.toString() }
        val values = listOf("") + apps.map { it.componentName.packageName }
        app.lawnchair.metro.ui.PaneDialog.choose(context, title, labels, values.indexOf(current).coerceAtLeast(0)) { i ->
            onPick(values[i])
        }
    }
}

/**
 * Setup & permissions: everything Pane can be allowed to do, each with its state, in one place.
 * Tapping an item opens the matching Android screen; "Run setup again" replays the first-run
 * story. States are re-read whenever this screen comes back into view.
 */
@Composable
private fun SetupPreferenceGroup(visible: Boolean) {
    ExpandAndShrink(visible = visible) {
        val ctx = LocalContext.current
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        val tick = androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
        androidx.compose.runtime.DisposableEffect(lifecycle) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) tick.intValue++
            }
            lifecycle.addObserver(obs)
            onDispose { lifecycle.removeObserver(obs) }
        }
        tick.intValue // read, so the states below refresh on resume
        val infoTiles = app.lawnchair.metro.info.InfoTiles
        val picker = app.lawnchair.metro.info.PhotoPicks.pickerOnly
        val infoNeeded = listOfNotNull(
            android.Manifest.permission.READ_CALENDAR,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
            infoTiles.permissionFor(app.lawnchair.metro.info.InfoKind.PHOTOS),
        )
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick.intValue++ }
        fun open(intent: Intent) = runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        fun state(on: Boolean, offText: String) = if (on) "On" else offText

        PreferenceGroup(heading = "setup & permissions") {
            ClickablePreference(
                label = "home app",
                subtitle = if (ctx.isDefaultLauncher()) "Pane is your home app" else "Tap to make Pane your home app",
                onClick = { open(Intent(Settings.ACTION_HOME_SETTINGS)) },
            )
            ClickablePreference(
                label = "notification access",
                subtitle = state(
                    androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName),
                    "Off: live tiles and counts need it. On Samsung, also turn on Settings › Notifications › App icon badges.",
                ),
                onClick = { open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
            )
            val missing = infoNeeded.filter { !infoTiles.hasPermission(ctx, it) }
            ClickablePreference(
                label = if (picker) "calendar and weather" else "calendar, weather and photos",
                subtitle = state(missing.isEmpty(), "Some are off. Tap to allow, so those tiles come alive. Weather uses approximate location."),
                onClick = { if (missing.isNotEmpty()) ask.launch(missing.toTypedArray()) else open(appDetails(ctx)) },
            )
            if (picker) {
                val count = app.lawnchair.metro.info.PhotoPicks.count(ctx)
                ClickablePreference(
                    label = "photos for the photos tile",
                    subtitle = if (count == 0) "None chosen yet. Tap to choose some." else "$count chosen. Tap to choose a new set; add more from the tile's menu.",
                    onClick = { app.lawnchair.metro.info.PhotoPicks.open(ctx, replace = true) },
                )
            }
            ClickablePreference(
                label = "usage access",
                subtitle = state(app.lawnchair.metro.data.MetroUsage.hasUsageAccess(ctx), "Off: auto layout works better with it"),
                onClick = { open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
            )
            ClickablePreference(
                label = "run setup again",
                subtitle = "The welcome screens from the first run",
                onClick = { app.lawnchair.metro.setup.PaneSetupActivity.start(ctx) },
            )
            ClickablePreference(
                label = "show tips again",
                subtitle = "The one-time tips that appear at the bottom of Start",
                onClick = {
                    app.lawnchair.metro.start.PaneTips.reset(ctx)
                    Toast.makeText(ctx, "Tips will show again, one a day", Toast.LENGTH_SHORT).show()
                },
            )
        }
    }
}

private fun appDetails(ctx: android.content.Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(Uri.fromParts("package", ctx.packageName, null))
