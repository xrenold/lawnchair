package app.lawnchair.metro.start

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Process
import android.provider.Settings
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.PopupMenu
import app.lawnchair.metro.ui.showPane
import android.widget.TextView
import app.lawnchair.metro.ui.PaneDialog
import android.widget.Toast
import app.lawnchair.LawnchairLauncher
import app.lawnchair.metro.data.AutoGroups
import app.lawnchair.metro.data.OldGaps
import app.lawnchair.metro.data.MetroTile
import app.lawnchair.metro.data.MetroTileStore
import app.lawnchair.metro.data.LayoutLock
import app.lawnchair.metro.data.TileSize
import app.lawnchair.metro.auto.AutoLayout
import app.lawnchair.metro.data.MetroShortcuts
import app.lawnchair.metro.data.MetroUsage
import app.lawnchair.metro.widgets.MetroWidgets
import app.lawnchair.metro.live.LiveInfo
import app.lawnchair.metro.motion.AppOpen
import app.lawnchair.metro.motion.Turnstile
import app.lawnchair.metro.live.LiveTileData
import app.lawnchair.metro.info.InfoKind
import app.lawnchair.metro.info.InfoTiles
import app.lawnchair.metro.notify.NotificationPanel
import app.lawnchair.metro.notify.PanelSwipe
import app.lawnchair.metro.theme.BackgroundDim
import app.lawnchair.metro.theme.MetroTheme
import app.lawnchair.preferences.PreferenceManager
import com.android.launcher3.Insettable
import com.android.launcher3.LauncherState
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The Metro Start screen: a vertically scrolling grid of tiles that replaces Launcher3's
 * workspace and dock.
 *
 * - Tap a tile to open the app; long-press for resize, colour, unpin and app info.
 * - Swipe left or tap the arrow to open the app list (Lawnchair's drawer for now).
 * - Long-press empty space for wallpaper, widgets and settings.
 */
@SuppressLint("ViewConstructor")
class StartView(private val launcher: LawnchairLauncher) : FrameLayout(launcher), Insettable {

    private val store = MetroTileStore.get(launcher)
    private var tiles: MutableList<MetroTile> = mutableListOf()

    // Android's stretch overscroll is replaced by the Windows Phone edge bounce, which moves
    // the tiles and the window-mode mask together.
    private val scroller = BounceScrollView(launcher).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = true
        clipToPadding = false
    }
    private val prefs = PreferenceManager.getInstance(launcher)
    private var parallax: ParallaxBackgroundView? = null
    private val grid = TileGridView(launcher)
    private val arrow = ArrowButton(
        launcher,
        onTap = { openAppList() },
        onHoldComplete = { onHoldDone() },
        onHoldProgress = { p, releasing -> showHold(p, releasing) },
        holdAllowed = { !LayoutLock.isLocked(launcher) },
        onHoldBlocked = { showLockedBar(null) },
    )
    /**
     * Legibility: an even black layer over the background (photo or wallpaper), stronger the
     * brighter the background. It sits behind the tiles and doesn't move with them, so it also
     * covers the app list when that slides in.
     */
    private val dimView = View(launcher).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
    /** Black behind the status bar, fading out below it: tiles dissolve as they scroll up. */
    private val statusStrip = StatusFade(launcher)

    private val background = MetroTheme.background(launcher)
    private val windowMode = background == MetroTheme.BG_WINDOW
    /** Glass tile style (see Glass), read once: changing it rebuilds Pane. */
    private val glass = app.lawnchair.metro.theme.Glass.enabled(launcher).also { app.lawnchair.metro.theme.Glass.on = it }

    private var colorListener: MetroTheme.Listener? = null
    private val storeListener = Runnable { post { reload() } }
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val swipeDetector = GestureDetector(launcher, object : GestureDetector.SimpleOnGestureListener() {
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val start = e1 ?: return false
            val dx = e2.x - start.x
            val dy = e2.y - start.y
            // Right-to-left swipe: open the app list.
            if (dx < -dp(60f) && abs(dx) > abs(dy) * 1.3f && vx < -dp(250f)) {
                openAppList()
                return true
            }
            return false
        }
    })

    init {
        id = View.generateViewId()
        InfoTiles.loadOverrides(launcher)
        when (background) {
            MetroTheme.BG_BLACK -> setBackgroundColor(Color.BLACK)
            else -> setBackgroundColor(Color.TRANSPARENT)
        }

        grid.columns = MetroTheme.columns(launcher)
        grid.windowMode = windowMode
        grid.isLongClickable = true
        grid.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showStartMenu()
            true
        }
        // WP 8.1 parallax: our own background photo, drifting slower than the tiles.
        if (background != MetroTheme.BG_BLACK && prefs.metroBackgroundPhoto.get() > 0) {
            val bg = ParallaxBackgroundView(launcher)
            bg.load()
            bg.glass = glass
            // Depth layers for photos (not generated gradients: nothing to separate there).
            if (prefs.metroDepthParallax.get() && prefs.metroBackgroundKind.get() != "gradient") bg.loadDepth()
            if (bg.hasImage) {
                addView(bg, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                parallax = bg
                scroller.onScrollFraction = { bg.setScrollFraction(it) }
            }
        }
        if (background != MetroTheme.BG_BLACK) {
            addView(dimView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            updateDim()
        }
        scroller.addView(grid, ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(statusStrip, LayoutParams(LayoutParams.MATCH_PARENT, 0, Gravity.TOP))

        // The app-list arrow scrolls with the tiles and only shows at the end of Start.
        grid.footerSize = dp(46f).toInt()
        grid.footer = arrow

        // Group gaps depend on how many rows fill the first screen.
        scroller.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ -> grid.viewportHeight = bottom - top }

        // Brand colours depend on where tiles sit; re-check after every layout change.
        grid.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleBrands() }

        // Scrolling to tiles that got news while out of view starts their dwell.
        scroller.setOnScrollChangeListener { _, _, _, _, _ ->
            app.lawnchair.metro.info.PhotoSlideshow.onScroll()
            markVisibleNews()
        }

        // Pulling down past the top opens the notification shade.
        scroller.onPullPastTop = { openNotifications() }

        reload()
    }

    private val systemInsets = Rect()

    /** Status bar and gesture bar insets, delivered by Launcher's DragLayer. */
    override fun setInsets(insets: Rect) {
        systemInsets.set(insets)
        (statusStrip.layoutParams as LayoutParams).height = StatusFade.heightFor(insets.top)
        statusStrip.requestLayout()
        grid.topPadding = insets.top
        grid.bottomInset = insets.bottom
        grid.requestLayout()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        store.addListener(storeListener)
        colorListener = MetroTheme.Listener(launcher) { refreshColors() }
        LiveTileData.addListener(launcher, liveListener)
        InfoTiles.addListener(infoListener)
        InfoTiles.start(launcher)
        // After a crash: offer to share the report (it never leaves the phone otherwise).
        // Checked a moment later: freezes and native crashes are read from Android's record in the
        // background as Pane starts.
        run {
            postDelayed({
                if (!app.lawnchair.metro.CrashLog.takeUnseen(launcher)) return@postDelayed
                val latest = app.lawnchair.metro.CrashLog.reports(launcher).firstOrNull()?.first ?: return@postDelayed
                undoBar.show(
                    this,
                    message = "Pane stopped unexpectedly",
                    hint = null,
                    onUndo = { app.lawnchair.metro.CrashLog.share(launcher, latest) },
                    onHint = {},
                    actionLabel = "share report",
                )
            }, 1200)
        }
        // First run: Pane's setup explains and asks for what it needs; afterwards, Start asks
        // only for what a newly made info tile needs.
        post {
            if (!prefs.paneOnboarded.get()) app.lawnchair.metro.setup.PaneSetupActivity.start(launcher) else askInfoPermissions()
        }
        LayoutLock.showLockedBar = { onUnlock -> showLockedBar(onUnlock) }
        removeCallbacks(liveTicker)
        postDelayed(liveTicker, LIVE_TICK_MS)
    }

    /**
     * Start stopped being shown (an app is in front, or the screen is off): the flip scheduler
     * and the info tiles' minute tick and weather checks stop entirely, and pick up again when
     * Start is back.
     */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (!isAttachedToWindow) return
        removeCallbacks(liveTicker)
        if (visibility == View.VISIBLE) {
            InfoTiles.start(launcher)
            postDelayed(liveTicker, LIVE_TICK_MS)
        } else {
            InfoTiles.stop()
            leftForApp = true
        }
    }

    // ---- Tips ---------------------------------------------------------------------------

    /** An app was opened from Start since it was last shown (for the app list tip). */
    private var leftForApp = false
    private val tipCheck = Runnable { maybeTip() }

    /** Offers the first useful tip not yet seen (at most one a day; see PaneTips). */
    private fun maybeTip() {
        if (!prefs.paneOnboarded.get() || !isShown) return
        val access = androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(launcher).contains(launcher.packageName)
        val candidates = buildList {
            add(PaneTips.Tip.TILES)
            if (leftForApp) add(PaneTips.Tip.APP_LIST)
            if (grid.tiles.size >= 10 && !LayoutLock.isLocked(launcher)) add(PaneTips.Tip.AUTO_LAYOUT)
            if (!access) add(PaneTips.Tip.LIVE_OFF) else if (prefs.metroLiveTiles.get()) add(PaneTips.Tip.LIVE)
        }
        candidates.firstOrNull { !PaneTips.seen(launcher, it) }?.let { offerTip(it) }
    }

    /** Shows [tip] if it hasn't been seen and nothing else is in the bottom bar. */
    fun offerTip(tip: PaneTips.Tip, now: Boolean = false): Boolean {
        if (undoBar.isShown) return false
        if (!PaneTips.claim(launcher, tip, now)) return false
        val host: FrameLayout = launcher.metroAppList?.takeIf { it.isOpen } ?: this
        val toSettings = tip == PaneTips.Tip.LIVE_OFF
        undoBar.show(
            host,
            message = tip.text,
            hint = null,
            onUndo = {
                if (toSettings) {
                    runCatching {
                        launcher.startActivity(
                            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
            },
            onHint = {},
            actionLabel = if (toSettings) "settings" else "got it",
        )
        return true
    }

    override fun onDetachedFromWindow() {
        LayoutLock.showLockedBar = null
        removeCallbacks(liveTicker)
        LiveTileData.removeListener(liveListener)
        InfoTiles.removeListener(infoListener)
        InfoTiles.stop()
        store.removeListener(storeListener)
        colorListener?.close()
        colorListener = null
        super.onDetachedFromWindow()
    }

    /** Re-reads tiles from storage and rebuilds the grid. */
    fun reload() = reload(animate = false)

    private var groupingPending = false

    /**
     * Rebuilds the grid. With [animate], tiles glide from where they were to their new places
     * and newly pinned tiles grow in (used after auto layout and undo).
     */
    fun reload(animate: Boolean) {
        if (drag != null) return
        val oldSpots = if (animate) {
            grid.tiles.associate { (it as TileHolder).tile.id to (it.left to it.top) }
        } else {
            emptyMap()
        }
        val startPrefs = launcher.getSharedPreferences("pane_start", android.content.Context.MODE_PRIVATE)
        val migrated = startPrefs.getBoolean("auto_groups", false)
        tiles = store.load().let { if (migrated) normalizedGroups(it) else it }.toMutableList()
        if (!migrated || (tiles.isNotEmpty() && !tiles[0].isGroup)) {
            // An older layout: its automatic gaps (exactly where they were) become automatic
            // groups, once Start knows how many rows fit on screen. Tiles in no group later
            // (shouldn't happen) are grouped the same way.
            if (scroller.height > 0 && grid.width > 0) {
                val rows = grid.rowsInViewport(scroller.height)
                tiles = if (!migrated) {
                    OldGaps.convert(tiles, grid.columns, rows, store.nextId(tiles))
                } else {
                    val n = tiles.indexOfFirst { it.isGroup }.let { if (it < 0) tiles.size else it }
                    AutoGroups.grouped(tiles.subList(0, n), grid.columns, rows, store.nextId(tiles)) + tiles.subList(n, tiles.size)
                }.let(::normalizedGroups).toMutableList()
                store.save(tiles)
                startPrefs.edit().putBoolean("auto_groups", true).apply()
            } else if (!groupingPending) {
                groupingPending = true
                scroller.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, l0: Int, t0: Int, r0: Int, b0: Int) {
                        if (v.height <= 0 || grid.width <= 0) return
                        v.removeOnLayoutChangeListener(this)
                        groupingPending = false
                        v.post { reload(animate = false) }
                    }
                })
            }
        }
        // Remove tiles only; the grid also holds the app-list arrow.
        grid.tiles.forEach(grid::removeView)
        val views = tiles.map { createTileView(it) }
        views.forEach { grid.addView(it, grid.childCount - if (grid.footer != null) 1 else 0) }
        grid.setOrder(views)
        if (animate) {
            grid.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    grid.viewTreeObserver.removeOnPreDrawListener(this)
                    views.forEachIndexed { i, v ->
                        val old = oldSpots[(v as TileHolder).tile.id]
                        if (old != null) {
                            v.translationX = (old.first - v.left).toFloat()
                            v.translationY = (old.second - v.top).toFloat()
                            v.animate().translationX(0f).translationY(0f).setStartDelay(i * 12L).setDuration(320)
                                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
                                .setUpdateListener { grid.invalidate() }.start()
                        } else {
                            v.scaleX = 0.6f
                            v.scaleY = 0.6f
                            v.alpha = 0f
                            v.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(120 + i * 12L).setDuration(260)
                                .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
                                .setUpdateListener { grid.invalidate() }.start()
                        }
                    }
                    return true
                }
            })
        }
        // Live data arrives via the listener once attached (fields below aren't ready during init).
        if (isAttachedToWindow) applyLive(LiveTileData.snapshot)
        invalidate()
    }

    // ---- Info tiles (calendar, weather, next alarm, photos) -------------------------------------

    private val infoListener: () -> Unit = {
        for (i in 0 until grid.childCount) {
            val tv = grid.getChildAt(i) as? TileView ?: continue
            if (tv.infoKind != null) tv.infoChanged()
        }
        panel?.refresh()
    }

    private var grantedInfo = emptySet<String>()

    /**
     * Asks once for what the info tiles on Start need (calendar, location for weather,
     * photos). Each permission is asked at most once; tiles fall back to their icon without it.
     */
    private fun askInfoPermissions() {
        // First run: Pane's setup asks for these itself, with an explanation for each.
        if (!prefs.paneOnboarded.get()) return
        val kinds = grid.tiles.mapNotNull { (it as? TileView)?.infoKind }.toSet()
        val store = launcher.getSharedPreferences("metro_info", Context.MODE_PRIVATE)
        val needed = kinds.mapNotNull { InfoTiles.permissionFor(it) }
            .filter { !InfoTiles.hasPermission(launcher, it) && !store.getBoolean("asked_$it", false) }
            .filter { it != InfoTiles.permissionFor(InfoKind.PHOTOS) || !InfoTiles.hasPhotoAccess(launcher) }
        grantedInfo = kinds.mapNotNull { InfoTiles.permissionFor(it) }.filter { InfoTiles.hasPermission(launcher, it) }.toSet()
        if (needed.isEmpty()) return
        store.edit().apply { needed.forEach { putBoolean("asked_$it", true) } }.apply()
        runCatching { launcher.requestPermissions(needed.toTypedArray(), REQUEST_INFO_PERMISSIONS) }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) return
        post { if (!landing) markVisibleNews() }
        // A moment after Start settles, maybe a tip.
        removeCallbacks(tipCheck)
        postDelayed(tipCheck, 1500)
        // Back from the permission prompt (or settings): reload what was just allowed.
        val kinds = grid.tiles.mapNotNull { (it as? TileView)?.infoKind }.toSet()
        val now = kinds.mapNotNull { InfoTiles.permissionFor(it) }.filter { InfoTiles.hasPermission(launcher, it) }.toSet()
        if (now != grantedInfo) {
            grantedInfo = now
            InfoTiles.start(launcher)
        } else {
            InfoTiles.refreshAlarm()
            infoListener() // settings such as the photo slideshow may have changed
        }
    }

    // ---- Live tiles -----------------------------------------------------------------------

    private val liveListener: (Map<String, LiveInfo>) -> Unit = { applyLive(it) }

    /** Newest notification time seen per app, to spot new arrivals. */
    private val seenTimes = HashMap<String, Long>()
    private var livePrimed = false

    /**
     * Applies new live data. A tile flips the moment a new notification arrives for its app,
     * rather than waiting for the scheduler, so tiles react in a lively, unsynchronised way.
     * Ongoing content (music, downloads) turns its tile over and keeps it there.
     */
    private fun applyLive(data: Map<String, LiveInfo>) {
        panel?.refresh()
        updateAlbumGradient(data)
        val visible = Rect()
        for (i in 0 until grid.childCount) {
            val tv = grid.getChildAt(i) as? TileView ?: continue
            if (!tv.tile.isApp) continue
            val pkg = tv.tile.component.packageName
            val info = data[pkg]
            val oldCount = tv.live?.count ?: 0
            tv.live = info
            if (info == null) continue
            val looking = isViewing()
            val visibleNow = looking && !panelOpen && tv.getLocalVisibleRect(visible)
            val onScreen = visibleNow && !landing
            val isNew = livePrimed && info.latestTime > (seenTimes[pkg] ?: 0L)
            when {
                tv.isPinned && !tv.showingBack -> if (onScreen && livePrimed) tv.flip() else tv.showBackNow()
                isNew && tv.hasBackFace && onScreen -> {
                    tv.pickBackDwell(random)
                    if (tv.showingBack) tv.flipRefresh() else tv.flip()
                }
                // Visible but the tiles are still landing: flip once they've settled.
                isNew && tv.hasBackFace && visibleNow && landing -> afterLanding += tv
                // Arrived while you weren't looking (screen off, in an app, or scrolled away):
                // the tile quietly turns to it, so it's already showing when you look.
                isNew && tv.hasBackFace -> {
                    tv.pickBackDwell(random)
                    tv.showUnseen()
                }
                // Small tiles have no content side: one quick turn as the count goes up.
                isNew && tv.tile.size == TileSize.SMALL && info.count > oldCount && onScreen -> flipSmall(tv, oldCount)
            }
        }
        data.forEach { (pkg, info) -> if (info.latestTime > 0) seenTimes[pkg] = info.latestTime }
        livePrimed = true
    }

    private val visibleRect = Rect()
    private val random = java.util.Random()

    /** True when you can actually see Start: screen on, Start in front and not covered. */
    private fun isViewing(): Boolean {
        val pm = launcher.getSystemService(android.os.PowerManager::class.java)
        return isShown && hasWindowFocus() && (pm?.isInteractive ?: true) && panProgress == 0f && !TileView.turnsHeld
    }

    /**
     * A small tile's single turn when its count rises: the new number appears at the edge-on
     * moment. At most once per tile every 10 seconds; if a neighbour is mid-flip it waits a beat.
     */
    private fun flipSmall(tv: TileView, oldCount: Int, retry: Boolean = true) {
        val now = System.currentTimeMillis()
        if (now - tv.lastCountFlip < 10_000L) return
        val busyNeighbour = grid.tiles.any { it !== tv && (it as? TileView)?.isFlipping == true && touches(it, tv) }
        if (busyNeighbour) {
            if (retry) {
                // Keep showing the old count while waiting, so the new one arrives with the turn.
                tv.holdCount(oldCount)
                postDelayed({
                    if (isViewing() && !landing) flipSmall(tv, oldCount, retry = false) else tv.releaseCount()
                }, 450)
            } else {
                tv.releaseCount()
            }
            return
        }
        tv.flipCount(oldCount)
    }

    /** Tiles that got news while landing; they flip once the tiles have settled. */
    private val afterLanding = LinkedHashSet<TileView>()

    /**
     * Tiles showing news that came while you weren't looking start their dwell once they're
     * actually in view (after the app list closes, a panel closes, or you scroll to them).
     */
    private fun markVisibleNews() {
        if (!isViewing()) return
        for (i in 0 until grid.childCount) {
            val tv = grid.getChildAt(i) as? TileView ?: continue
            if (tv.unseen && tv.getLocalVisibleRect(visibleRect)) tv.markShownNow(0)
        }
    }

    // ---- Landing: tiles settle onto Start when it comes into view ----------------------------

    private var landing = false

    /**
     * After unlocking, or coming back from an app, the tiles on screen descend onto Start: each
     * starts slightly enlarged (108%, as if just above the surface) and transparent, and settles
     * at 100% in a quick wave from the top-left. Live flips wait until it's done.
     */
    private var landingAnim: android.animation.ValueAnimator? = null

    fun playLanding() {
        if (panProgress > 0f || drag != null || panel != null || width == 0) return
        // Tiles mid-flip finish their flip instead.
        val tiles = grid.tiles.filter { it.getLocalVisibleRect(visibleRect) && (it as? TileView)?.isFlipping != true }
        if (tiles.isEmpty()) return
        landingAnim?.cancel()
        landing = true
        val pitch = grid.rowPitch.coerceAtLeast(1)
        val delays = tiles.associateWith { v ->
            (((v.left / pitch) + (v.top - scroller.scrollY) / pitch).coerceAtLeast(0) * 12L)
        }
        val duration = 350L
        val longest = (delays.values.maxOrNull() ?: 0L) + duration
        val ease = android.view.animation.DecelerateInterpolator(2f)
        fun apply(elapsed: Long) {
            for ((v, delay) in delays) {
                if (v === grid.draggedView || v.parent == null) continue
                val p = ease.getInterpolation(((elapsed - delay).toFloat() / duration).coerceIn(0f, 1f))
                val s = 1.08f - 0.08f * p
                v.scaleX = s
                v.scaleY = s
                val tv = v as? TileView
                if (windowMode && tv != null) {
                    // Window tiles: lights come on as each tile lands (opacity would show nothing).
                    v.alpha = 1f
                    tv.landingShade = 1f - p
                } else {
                    v.alpha = p
                }
            }
            grid.invalidate()
        }
        apply(0)
        // One animator for the whole wave, so nothing lingers on the tiles' own animators.
        landingAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = longest
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { apply((it.animatedFraction * longest).toLong()) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    apply(longest + duration)
                    landing = false
                    // News that came in while landing: flip now, one by one through the rules.
                    afterLanding.forEach { tv ->
                        if (tv.parent != null && tv.hasBackFace && !tv.isFlipping) {
                            tv.pickBackDwell(random)
                            if (tv.showingBack) tv.flipRefresh() else tv.flip()
                        }
                    }
                    afterLanding.clear()
                }
            })
            start()
        }
        // Tiles already showing news count their dwell from now, not from when it arrived.
        tiles.forEach { (it as? TileView)?.let { t -> if (t.showingBack && !t.isPinned) t.markShownNow(longest) } }
    }

    /**
     * Flip scheduler. Every second or so, at most one on-screen tile flips: one that has shown
     * its content long enough goes back to its icon, otherwise a live tile that has shown its
     * icon long enough (3–4s) turns over. At most two tiles are ever mid-flip, and never two
     * neighbours, so Start stays calm and tiles never flip in sync, as on Windows Phone.
     * Nothing animates while Start is hidden.
     */
    private val liveTicker = object : Runnable {
        override fun run() {
            turnPhotoTiles()
            // Sleeps (checks every few seconds) while nothing on Start is live; stops altogether
            // while Start isn't shown (see onWindowVisibilityChanged).
            val idle = !prefs.metroLiveTiles.get() || !isShown || !hasWindowFocus() || TileView.turnsHeld ||
                (0 until grid.childCount).none { (grid.getChildAt(it) as? TileView)?.let { t -> t.hasBackFace || t.showingBack } == true }
            postDelayed(this, if (idle) 5000L else LIVE_TICK_MS + random.nextInt(600))
            if (idle || panelOpen || holdShown || landing) return
            val now = System.currentTimeMillis()
            val onScreen = (0 until grid.childCount)
                .mapNotNull { grid.getChildAt(it) as? TileView }
                .filter { it.getLocalVisibleRect(visibleRect) && visibleRect.height() > it.height / 2 }
            val busy = onScreen.filter { it.isFlipping }
            if (busy.size >= 2) return
            val free = onScreen.filter { t -> !t.isFlipping && busy.none { b -> touches(t, b) } }

            free.filter { it.isPinned && !it.showingBack }.randomOrNull()?.let {
                it.flip()
                return
            }
            free.filter { it.showingBack && !it.isPinned && now - it.lastFlipAt > it.backDwellMs }
                .randomOrNull()?.let {
                    it.frontDwellMs = 3000L + random.nextInt(1000)
                    it.flip()
                    return
                }
            free.filter { !it.showingBack && !it.isPinned && it.hasBackFace && now - it.lastFlipAt > it.frontDwellMs }
                .randomOrNull()?.let {
                    it.pickBackDwell(random)
                    it.flip()
                }
        }
    }

    /**
     * The Photos tile's turns (to the next photo, to its icon and back) go through here, so
     * they follow the same rules as live-tile flips: never next to a tile that's flipping.
     */
    private fun turnPhotoTiles() {
        if (!prefs.metroLiveTiles.get() || !isShown || !hasWindowFocus() || panelOpen || holdShown || landing || TileView.turnsHeld) return
        val tiles = (0 until grid.childCount).mapNotNull { grid.getChildAt(it) as? TileView }
        val photo = tiles.filter { it.photoWantsTurn() && it.getLocalVisibleRect(visibleRect) }
        if (photo.isEmpty()) return
        val busy = tiles.filter { it.isFlipping }
        if (busy.size >= 2) return
        photo.firstOrNull { p -> busy.none { touches(p, it) } }?.turnPhoto()
    }

    private val touchA = Rect()
    private val touchB = Rect()

    /** True when two tiles share an edge or corner (or overlap). */
    private fun touches(a: View, b: View): Boolean {
        val slack = dp(8f).toInt()
        touchA.set(a.left - slack, a.top - slack, a.right + slack, a.bottom + slack)
        touchB.set(b.left, b.top, b.right, b.bottom)
        return Rect.intersects(touchA, touchB)
    }

    // ---- Brand-coloured tiles -----------------------------------------------------------

    private val brandRunnable = Runnable { assignBrands() }

    private fun scheduleBrands() {
        removeCallbacks(brandRunnable)
        postDelayed(brandRunnable, 120)
    }

    /** Brand colours depend on where tiles sit (see BrandTiles). */
    private fun assignBrands() {
        if (drag != null) return
        if (BrandTiles.assign(grid, scroller.height) && windowMode) grid.invalidate()
    }

    // ---- Gradient background: album colours while music plays -------------------------------

    private val gradientBackground: Boolean
        get() = background != MetroTheme.BG_BLACK && prefs.metroBackgroundKind.get() == "gradient" && parallax != null
    private var albumKey: String? = null
    private var lastPlayingAt = 0L
    private val albumWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** A pause of more than a minute counts as stopped: back to the saved gradient. */
    private val albumStopCheck = Runnable {
        val playing = LiveTileData.snapshot.values.any { it.isMusic && it.isPlaying }
        if (!playing && System.currentTimeMillis() - lastPlayingAt >= ALBUM_HOLD_MS - 500) {
            albumKey = null
            parallax?.showOverlay(null)
        }
    }

    /**
     * With a gradient background, playing music turns Start's background into a gradient made
     * from the album art (a new one for each song); it goes back to your saved gradient once the
     * music has stopped for a minute. The phone wallpaper isn't touched.
     */
    private fun updateAlbumGradient(data: Map<String, LiveInfo>) {
        val bg = parallax ?: return
        if (!gradientBackground) return
        val music = data.values.firstOrNull { it.isMusic && it.isPlaying && it.image != null }
        if (music == null) {
            if (albumKey != null) {
                removeCallbacks(albumStopCheck)
                postDelayed(albumStopCheck, ALBUM_HOLD_MS)
            }
            return
        }
        lastPlayingAt = System.currentTimeMillis()
        removeCallbacks(albumStopCheck)
        val key = music.packageName + "|" + music.title
        if (key == albumKey) return
        albumKey = key
        val art = music.image ?: return
        // Half resolution is plenty for soft colour; the view scales it up smoothly.
        val w = (bg.width / 2).coerceAtLeast(64)
        val h = (bg.height / 2).coerceAtLeast(64)
        val level = prefs.metroLegibility.get()
        albumWorker.execute {
            val bmp = runCatching {
                app.lawnchair.metro.theme.GradientGen.fromArt(art, w, h).also { g ->
                    val dim = BackgroundDim.dimFor(BackgroundDim.luminanceOf(g), level)
                    if (dim > 0f) android.graphics.Canvas(g).drawColor(android.graphics.Color.argb((dim * 255).toInt(), 0, 0, 0))
                }
            }.getOrNull() ?: return@execute
            post { if (albumKey == key) bg.showOverlay(bmp) }
        }
    }

    /** Measures the background's brightness and sets the dim to match. */
    private fun updateDim() {
        if (background == MetroTheme.BG_BLACK) return
        val level = prefs.metroLegibility.get()
        if (level == 0) {
            dimView.alpha = 0f
            return
        }
        val bg = parallax
        if (bg?.image != null) {
            // Your own photo: the dim is painted into it once (no extra layer per frame).
            if (bg.dimBaked) return
            dimView.alpha = 0f
            BackgroundDim.measure(launcher, bg.image) { lum -> bg.bakeDim(BackgroundDim.dimFor(lum, level)) }
            return
        }
        BackgroundDim.measure(launcher, null) { lum ->
            dimView.animate().alpha(BackgroundDim.dimFor(lum, level)).setDuration(250).start()
        }
    }

    /** Repaints every tile, e.g. after the Monet palette changed. */
    fun refreshColors() {
        updateDim()
        // Material You icon packs recolour with the wallpaper: load them again.
        if (prefs.metroIconPack.get().isNotEmpty()) {
            app.lawnchair.metro.theme.MetroIcons.clear()
            for (i in 0 until grid.childCount) (grid.getChildAt(i) as? TileView)?.reloadIcon()
        }
        for (i in 0 until grid.childCount) (grid.getChildAt(i) as? TileView)?.refreshColors()
        for (i in 0 until grid.childCount) (grid.getChildAt(i) as? WidgetTileView)?.refreshColors()
        arrow.invalidate()
        invalidate()
    }

    fun scrollToTop() = scroller.smoothScrollTo(0, 0)

    private var panProgress = 0f

    /** True while a notification panel is open over Start: tiles hold still. */
    private var panelOpen = false

    /**
     * Called while the app list slides in (0 = Start, 1 = app list). Start and the list are one
     * wide surface: the tiles slide out exactly as the list slides in, over a background that
     * moves more slowly (photo) or not at all (system wallpaper), which gives the parallax.
     */
    fun setPanProgress(p: Float) {
        panProgress = p
        if (p == 0f) post { markVisibleNews() }
        scroller.translationX = -width * p
        parallax?.setPanFraction(p)
        if (parallax == null) {
            runCatching {
                android.app.WallpaperManager.getInstance(launcher)
                    .setWallpaperOffsets(windowToken, 0.5f * p, 0.5f)
            }
        }
    }

    // ---- Turnstile ------------------------------------------------------------------------

    /** Tiles currently on screen, in grid order. */
    private fun visibleTiles(): List<TileView> = (0 until grid.childCount)
        .mapNotNull { grid.getChildAt(it) as? TileView }
        .filter { it.getLocalVisibleRect(visibleRect) }

    private fun allTiles(): List<TileView> = (0 until grid.childCount).mapNotNull { grid.getChildAt(it) as? TileView }

    /** True between launching an app and coming back, so the return plays the turnstile. */
    private var turnedAway = false

    /** Every tile on screen (app and widget tiles), for the turnstile. */
    private fun swingViews(): List<View> = grid.tiles.filter { it.getLocalVisibleRect(visibleRect) }

    /** Back on Start after an app: tiles swing back in if they turned away, else they settle. */
    fun playComeBack() {
        launchGuardUntil = 0L
        // Anything left mid-turn when Start was left lies flat again before the tiles come back.
        allTiles().forEach { it.settleTurn() }
        if (turnedAway) playReturn() else {
            playLanding()
            releaseTurnsAfter(450L)
        }
    }

    /**
     * Called when Start becomes visible again after an app, or whenever Pane is in front while
     * Start is still swung away (home pressed mid-swing, or before the app took over): tiles
     * swing back in. A swing-away still running is stopped, and its app isn't opened.
     */
    fun playReturn() {
        launchGuardUntil = 0L
        if (!turnedAway) return
        turnedAway = false
        val all = grid.tiles
        Turnstile.reset(all)
        all.forEach { it.scaleX = 1f; it.scaleY = 1f }
        allTiles().forEach { it.settleTurn() }
        Turnstile.into(swingViews()) { grid.invalidate() }
        releaseTurnsAfter(650L)
    }

    /** True while Start is swung away for an app. */
    val isTurnedAway: Boolean get() = turnedAway

    private val releaseTurnsRun = Runnable {
        TileView.releaseTurns()
        // Turns asked for meanwhile run now, a beat apart so they don't go in step.
        allTiles().forEachIndexed { i, t -> t.postDelayed({ t.runHeldTurn() }, i * 120L) }
    }

    private fun releaseTurnsAfter(delay: Long) {
        removeCallbacks(releaseTurnsRun)
        postDelayed(releaseTurnsRun, delay)
    }

    // ---- Double tap turns a tile over ----------------------------------------------------------

    private var pendingTap: TileView? = null
    private val pendingTapRun = Runnable {
        val tv = pendingTap ?: return@Runnable
        pendingTap = null
        openTile(tv)
    }

    /**
     * A tap on a tile. Tiles that turn on a double tap (see [TileView.turnsOnDoubleTap]) wait a
     * moment for a second tap: two taps turn the tile over, one opens the app. Every other tile
     * opens straight away.
     */
    private fun onTileTap(tv: TileView) {
        if (pendingTap === tv) {
            removeCallbacks(pendingTapRun)
            pendingTap = null
            tv.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            tv.turnOver()
            return
        }
        // A tap on another tile while one waits: the waiting one opens now.
        pendingTap?.let {
            removeCallbacks(pendingTapRun)
            pendingTap = null
            openTile(it)
            return
        }
        if (!tv.turnsOnDoubleTap) {
            openTile(tv)
            return
        }
        pendingTap = tv
        postDelayed(pendingTapRun, DOUBLE_TAP_MS)
    }

    /** Opens the app on [view]: with the turnstile when that's the chosen animation. */
    /**
     * After a tap opens an app, further touches are ignored for a moment (rapid taps would
     * otherwise land on tiles mid-animation and open things twice). Lifted early when the
     * view comes back to rest.
     */
    private var launchGuardUntil = 0L
    private var swallowing = false

    private fun startLaunchGuard() {
        launchGuardUntil = android.os.SystemClock.uptimeMillis() + 1000L
    }

    /** True if [ev] belongs to a touch that started during the launch guard. */
    private fun swallowDuringLaunch(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowing = android.os.SystemClock.uptimeMillis() < launchGuardUntil
        }
        val eat = swallowing
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowing = false
        return eat
    }

    private fun openTile(view: TileView) {
        startLaunchGuard()
        if (!AppOpen.turnstile(launcher) || panel != null) {
            startApp(view)
            return
        }
        turnedAway = true
        removeCallbacks(releaseTurnsRun)
        TileView.holdTurns()
        // The tapped tile swings at full size, not still pressed in; a tile mid-turn lies flat.
        view.releasePress()
        allTiles().forEach { it.settleTurn() }
        Turnstile.out(swingViews(), view, onFrame = { grid.invalidate() }, onLaunch = {
            startApp(view)
            // If we're still in front (launch failed or slow), bring the tiles back.
            postDelayed({ if (hasWindowFocus()) playReturn() }, 1200)
        })
    }

    private fun createTileView(tile: MetroTile): View {
        if (tile.isGroup) {
            return GroupHeaderView(launcher, tile).apply {
                // Tap for the group's menu; hold to drag the whole group.
                setOnClickListener { showGroupMenu(this) }
                setOnLongClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    beginDrag(this)
                    true
                }
            }
        }
        if (tile.kind == MetroTile.Kind.WIDGET) {
            val host = MetroWidgets.createView(launcher, tile.widgetId)
            return WidgetTileView(launcher, tile, host) { beginDrag(it) }.apply {
                windowMode = this@StartView.windowMode
                // Taps the widget doesn't take open its app.
                setOnClickListener { openWidgetApp(this) }
            }
        }
        return createAppTile(tile)
    }

    private fun createAppTile(tile: MetroTile) = TileView(launcher, tile).apply {
        windowMode = this@StartView.windowMode
        // An app tile showing its widget (see TileView.widgetView).
        if (tile.isApp && tile.widgetId != 0) widgetView = MetroWidgets.createView(launcher, tile.widgetId)
        if (tile.isApp) InfoTiles.kindOf(tile.component.packageName)?.let { infoKind = it }
        infoChanged()
        onIconLoaded = { scheduleBrands() }
        setOnClickListener { onTileTap(this) }
        // Long-press picks the tile up: drag to move it, or let go in place for its menu.
        setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            beginDrag(this)
            true
        }
    }

    private fun openWidgetApp(view: WidgetTileView) {
        startLaunchGuard()
        val app = MetroWidgets.appFor(launcher, view.tile.component) ?: return
        val bounds = Rect()
        view.getGlobalVisibleRect(bounds)
        val options = AppOpen.options(launcher, view)
        runCatching {
            launcher.getSystemService(LauncherApps::class.java)?.startMainActivity(app, Process.myUserHandle(), bounds, options)
            MetroUsage.recordLaunch(launcher, app.packageName)
        }
    }

    /** Shows one of the app's widgets in place of [tile] (asking which, if it has several). */
    /**
     * Picks a widget for an app tile: any app's widget, the tile's own app's listed first (a
     * weather widget on the calendar tile, a music player on the headphones app, and so on).
     */
    private fun pickWidgetFor(tile: MetroTile) {
        val widgets = MetroWidgets.providers(launcher)
        if (widgets.isEmpty()) {
            Toast.makeText(launcher, "No widgets installed", Toast.LENGTH_SHORT).show()
            return
        }
        app.lawnchair.metro.widgets.WidgetPicker.show(launcher, widgets, firstPackage = tile.component.packageName) { info ->
            MetroWidgets.add(launcher, info, forTileId = tile.id)
        }
    }

    private fun startApp(view: TileView) {
        val launcherApps = launcher.getSystemService(LauncherApps::class.java) ?: return
        val bounds = Rect()
        view.getGlobalVisibleRect(bounds)
        val options = AppOpen.options(launcher, view)
        // Info tiles: tap an event on the calendar tile to open it; the clock tile opens the alarm.
        view.calendarEventAt(view.downX, view.downY)?.let {
            InfoTiles.openEvent(launcher, it)
            return
        }
        if (view.infoKind == InfoKind.CLOCK) {
            // The alarm's own screen when it's an activity; otherwise just open the clock app.
            val pi = InfoTiles.alarm?.showIntent?.takeIf { android.os.Build.VERSION.SDK_INT < 31 || it.isActivity }
            if (pi != null) {
                val opts = if (android.os.Build.VERSION.SDK_INT >= 34) {
                    ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        .toBundle()
                } else {
                    null
                }
                if (runCatching { pi.send(launcher, 0, null, null, null, null, opts) }.isSuccess) return
            }
        }
        runCatching {
            val t = view.tile
            if (t.kind == MetroTile.Kind.SHORTCUT) {
                check(MetroShortcuts.start(launcher, t.component.packageName, t.shortcutId ?: "", bounds, options))
            } else {
                launcherApps.startMainActivity(t.component, Process.myUserHandle(), bounds, options)
            }
            MetroUsage.recordLaunch(launcher, t.component.packageName)
        }.onFailure {
            Toast.makeText(launcher, "Couldn't open ${view.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTileMenu(view: View) {
        if (view is GroupHeaderView) {
            showGroupMenu(view)
            return
        }
        val tile = (view as TileHolder).tile
        val isWidget = tile.kind == MetroTile.Kind.WIDGET
        val locked = LayoutLock.isLocked(launcher)
        val menu = PopupMenu(launcher, view, Gravity.END)
        if (!locked) {
            val sizes = menu.menu.addSubMenu(Menu.NONE, MENU_RESIZE, 0, "resize")
            TileSize.entries.forEachIndexed { i, size ->
                if (isWidget && size == TileSize.SMALL) return@forEachIndexed // widgets need room
                sizes.add(GROUP_SIZE, i, i, size.label.lowercase()).setCheckable(true).isChecked = size == tile.size
            }
            sizes.setGroupCheckable(GROUP_SIZE, true, true)
        }

        run {
            val colors = menu.menu.addSubMenu(Menu.NONE, MENU_COLOR, 1, "tile colour")
            // In 8.1 window mode the default is a window onto the background.
            colors.add(GROUP_COLOR, 0, 0, if (windowMode) "transparent" else "automatic")
            if (isWidget) {
                colors.add(GROUP_COLOR, COLOR_ITEM_WIDGET_OWN, 1, "widget's own look")
            } else {
                colors.add(GROUP_COLOR, 1, 1, "brand colour")
            }
            MetroTheme.CLASSIC_ACCENTS.keys.forEachIndexed { i, name ->
                colors.add(GROUP_COLOR, i + 3, i + 3, name)
            }
        }
        if (tile.isApp) {
            // Make this app's tile one of the live info tiles.
            val current = (view as? TileView)?.infoKind
            val live = menu.menu.addSubMenu(Menu.NONE, MENU_LIVE, 2, "live tile")
            listOf(InfoKind.CALENDAR to "calendar", InfoKind.PHOTOS to "photos", InfoKind.WEATHER to "weather", InfoKind.CLOCK to "next alarm")
                .forEachIndexed { i, (kind, name) ->
                    live.add(GROUP_LIVE, i, i, name).setCheckable(true).isChecked = current == kind
                }
            live.setGroupCheckable(GROUP_LIVE, true, true)
        }
        if (view is TileView) menu.menu.add(Menu.NONE, MENU_TURN, 2, "turn over")
        val isPhotos = (view as? TileView)?.infoKind == InfoKind.PHOTOS
        if (isPhotos) {
            if (app.lawnchair.metro.info.PhotoPicks.pickerOnly) {
                val have = app.lawnchair.metro.info.PhotoPicks.count(launcher) > 0
                menu.menu.add(Menu.NONE, MENU_PICK_PHOTOS, 2, if (have) "choose new photos" else "choose photos")
                if (have) menu.menu.add(Menu.NONE, MENU_ADD_PHOTOS, 2, "add photos")
            }
            menu.menu.add(Menu.NONE, MENU_SLIDESHOW, 2, if (prefs.metroPhotoSlideshow.get()) "turn slideshow off" else "turn slideshow on")
        }
        // Showing a widget on an app tile keeps the tile where it is, so it's allowed on a locked layout.
        // Any widget can go on any app tile (the app's own are listed first).
        if (tile.isApp && tile.widgetId == 0) {
            menu.menu.add(Menu.NONE, MENU_SHOW_WIDGET, 2, "show widget")
        }
        if (tile.isApp && tile.widgetId != 0) {
            // What the tile turns between: the widget alone (and notifications), or widget and icon.
            val shows = menu.menu.addSubMenu(Menu.NONE, MENU_TILE_SHOWS, 2, "tile shows")
            shows.add(GROUP_SHOWS, 0, 0, "widget").setCheckable(true).isChecked = !tile.widgetLoop
            shows.add(GROUP_SHOWS, 1, 1, "widget and icon").setCheckable(true).isChecked = tile.widgetLoop
            shows.setGroupCheckable(GROUP_SHOWS, true, true)
            // Widget size: laid out bigger and shrunk to fit, so more of it shows on a small tile.
            val zoom = menu.menu.addSubMenu(Menu.NONE, MENU_WIDGET_SIZE, 2, "widget size")
            val auto = if (MetroTheme.columns(launcher) >= 6) 70 else 85
            val current = if (tile.widgetScale == 0) auto else tile.widgetScale
            listOf(100, 85, 70, 60).forEachIndexed { i, pct ->
                zoom.add(GROUP_ZOOM, pct, i, "$pct%").setCheckable(true).isChecked = pct == current
            }
            zoom.setGroupCheckable(GROUP_ZOOM, true, true)
            menu.menu.add(Menu.NONE, MENU_CHANGE_WIDGET, 2, "change widget")
            menu.menu.add(Menu.NONE, MENU_SHOW_APP_TILE, 2, "hide widget")
        }
        if (isWidget) {
            // Widget size, as for widgets on app tiles: smaller text and spacing, more of it fits.
            val zoom = menu.menu.addSubMenu(Menu.NONE, MENU_WIDGET_SIZE, 2, "widget size")
            val current = if (tile.widgetScale == 0) Math.round(WidgetTileView.defaultZoom(launcher) * 100) else tile.widgetScale
            listOf(100, 85, 70, 60, 50).forEachIndexed { i, pct ->
                zoom.add(GROUP_ZOOM, pct, i, "$pct%").setCheckable(true).isChecked = pct == current
            }
            zoom.setGroupCheckable(GROUP_ZOOM, true, true)
        }
        if (!locked && isWidget && MetroWidgets.providers(launcher, tile.component.packageName).size > 1) {
            menu.menu.add(Menu.NONE, MENU_CHANGE_WIDGET, 2, "change widget")
        }
        if (!locked) {
            menu.menu.add(Menu.NONE, MENU_LOCK, 2, if (tile.locked) "unlock tile" else "lock tile (auto layout keeps it)")
            // A group you make starts at this tile (not offered when it's already a group's first).
            val before = grid.tiles.getOrNull(grid.tiles.indexOf(view) - 1)
            if (before !is GroupHeaderView || before.isAuto) menu.menu.add(Menu.NONE, MENU_NEW_GROUP, 3, "start new group here")
            menu.menu.add(Menu.NONE, MENU_UNPIN, 3, "unpin from start")
        }
        menu.menu.add(Menu.NONE, MENU_INFO, 4, "app info")
        if (locked) menu.menu.add(Menu.NONE, MENU_UNLOCK_LAYOUT, 5, "unlock layout")

        menu.showPane(view, Gravity.END) { item ->
            when {
                item.groupId == GROUP_SIZE -> {
                    tile.size = TileSize.entries[item.itemId]
                    if (tile.isApp) MetroUsage.recordSize(launcher, tile.component.packageName, tile.size)
                    commit(view)
                }
                item.groupId == GROUP_LIVE -> {
                    val kind = listOf(InfoKind.CALENDAR, InfoKind.PHOTOS, InfoKind.WEATHER, InfoKind.CLOCK)[item.itemId]
                    InfoTiles.setApp(launcher, kind, tile.component.packageName) // Start reloads
                }
                item.itemId == MENU_SHOW_WIDGET -> pickWidgetFor(tile)
                item.itemId == MENU_TURN -> (view as? TileView)?.let { tv -> postDelayed({ tv.turnOver() }, 150) }
                item.groupId == GROUP_SHOWS -> {
                    tile.widgetLoop = item.itemId == 1
                    commit(view)
                }
                item.groupId == GROUP_ZOOM -> {
                    tile.widgetScale = item.itemId
                    commit(view)
                    (view as? WidgetTileView)?.applyZoom()
                }
                item.itemId == MENU_CHANGE_WIDGET -> {
                    // Any widget; the current app's first.
                    val widgets = MetroWidgets.providers(launcher)
                    app.lawnchair.metro.widgets.WidgetPicker.show(launcher, widgets, firstPackage = tile.component.packageName) { info ->
                        if (tile.isApp) {
                            // The old widget is let go once the new one is on the tile.
                            MetroWidgets.add(launcher, info, forTileId = tile.id)
                        } else {
                            // A widget tile of its own: the new widget takes its place.
                            val oldId = tile.widgetId
                            tiles.removeAll { it.id == tile.id }
                            store.save(tiles)
                            MetroWidgets.delete(launcher, oldId)
                            MetroWidgets.add(launcher, info)
                        }
                    }
                }
                item.itemId == MENU_SHOW_APP_TILE -> {
                    val oldId = store.setTileWidget(tile.id, 0, tile.size)
                    if (oldId != 0) MetroWidgets.delete(launcher, oldId)
                }
                item.itemId == MENU_PICK_PHOTOS -> app.lawnchair.metro.info.PhotoPicks.open(launcher, replace = true)
                item.itemId == MENU_ADD_PHOTOS -> app.lawnchair.metro.info.PhotoPicks.open(launcher, replace = false)
                item.itemId == MENU_SLIDESHOW -> {
                    prefs.metroPhotoSlideshow.set(!prefs.metroPhotoSlideshow.get())
                    (view as? TileView)?.infoChanged()
                }
                item.itemId == MENU_LOCK -> {
                    tile.locked = !tile.locked
                    store.save(tiles)
                }
                item.groupId == GROUP_COLOR -> {
                    val picked = when (item.itemId) {
                        0 -> 0
                        COLOR_ITEM_WIDGET_OWN -> MetroTile.COLOR_WIDGET
                        1 -> MetroTile.COLOR_BRAND
                        2 -> MetroTile.COLOR_WINDOW
                        else -> MetroTheme.CLASSIC_ACCENTS.values.elementAt(item.itemId - 3)
                    }
                    // 8.1 window mode keeps its own colour choice for each tile.
                    if (windowMode) tile.windowColor = picked else tile.color = picked
                    commit(view)
                    (view as? WidgetTileView)?.refreshColors()
                    scheduleBrands()
                }
                item.itemId == MENU_UNPIN -> {
                    tiles.removeAll { it.id == tile.id }
                    store.save(tiles)
                    if (tile.isApp) MetroUsage.recordUnpinned(launcher, tile.component.packageName)
                    if (tile.widgetId != 0) MetroWidgets.delete(launcher, tile.widgetId)
                    grid.setOrder(grid.tiles.filter { it !== view })
                    grid.removeView(view)
                    grid.animateReflow()
                    invalidate()
                }
                item.itemId == MENU_NEW_GROUP -> askGroupName("new group") { name -> insertGroupBefore(view, name) }
                item.itemId == MENU_UNLOCK_LAYOUT -> {
                    LayoutLock.setLocked(launcher, false)
                    Toast.makeText(launcher, "Start unlocked", Toast.LENGTH_SHORT).show()
                }
                item.itemId == MENU_INFO -> {
                    launcher.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.fromParts("package", tile.component.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                else -> return@showPane false
            }
            true
        }
    }

    private fun commit(view: View) {
        store.save(tiles)
        (view as? TileView)?.setTileData(view.tile)
        grid.animateReflow()
        invalidate()
    }

    /** Long-press on empty Start space: lock or unlock the layout, settings. */
    private fun showStartMenu() {
        val anchor = View(launcher)
        addView(anchor, LayoutParams(1, 1).apply {
            leftMargin = lastTouchX.toInt()
            topMargin = lastTouchY.toInt()
        })
        val menu = PopupMenu(launcher, anchor)
        val locked = LayoutLock.isLocked(launcher)
        if (!locked) menu.menu.add(0, 5, 0, "add widget")
        if (!locked) menu.menu.add(0, 6, 0, "add group")
        menu.menu.add(0, 4, 1, if (locked) "unlock start layout" else "lock start layout")
        menu.menu.add(0, 3, 2, "pane settings")
        menu.showPane(anchor, onDismiss = { removeView(anchor) }) { item ->
            when (item.itemId) {
                4 -> {
                    LayoutLock.setLocked(launcher, !locked)
                    // The first lock explains how to undo it; otherwise a short confirmation.
                    if (locked || !offerTip(PaneTips.Tip.LOCKED, now = true)) {
                        Toast.makeText(launcher, if (locked) "Start unlocked" else "Start layout locked", Toast.LENGTH_SHORT).show()
                    }
                }
                3 -> launcher.startActivity(Intent(launcher, app.lawnchair.ui.preferences.PreferenceActivity::class.java))
                // Every app's widgets, to add as a tile of its own at the end of Start.
                5 -> app.lawnchair.metro.widgets.WidgetPicker.show(launcher, MetroWidgets.providers(launcher)) { info ->
                    MetroWidgets.add(launcher, info)
                }
                // An empty group at the end of Start, to drag tiles into.
                6 -> askGroupName("add group") { name ->
                    tiles.add(MetroTile.group(store.nextId(tiles), name))
                    store.save(tiles)
                    reload(animate = true)
                    post { scroller.smoothScrollTo(0, grid.height) }
                }
            }
            true
        }
    }

    private fun openAppList() = launcher.openMetroAppList()

    // ---- Groups you make ------------------------------------------------------------------

    /** Drops automatic groups left with no tiles (a group you made stays, even empty). */
    private fun normalizedGroups(list: List<MetroTile>): List<MetroTile> =
        list.filterIndexed { i, t -> !t.isAutoGroup || list.getOrNull(i + 1).let { it != null && !it.isGroup } }

    /** Saves [tiles] after dropping empty automatic groups; true if that changed them (reload Start). */
    private fun saveTidy(): Boolean {
        val tidy = normalizedGroups(tiles)
        val changed = tidy.size != tiles.size
        tiles = tidy.toMutableList()
        store.save(tiles)
        return changed
    }

    /** The tiles of the group [header] starts: everything after it, up to the next group. */
    private fun membersOf(header: View): List<View> {
        val all = grid.tiles
        val i = all.indexOf(header)
        if (i < 0) return emptyList()
        return all.drop(i + 1).takeWhile { it !is GroupHeaderView }
    }

    /** Asks for a group's name (optional: leave it empty for an unnamed group). */
    private fun askGroupName(title: String, current: String? = null, onDone: (String?) -> Unit) {
        val input = android.widget.EditText(launcher).apply {
            setText(current.orEmpty())
            hint = "name (optional)"
            setSingleLine()
            typeface = app.lawnchair.metro.theme.PaneFonts.regular
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(0x80FFFFFF.toInt())
            setSelection(text.length)
        }
        PaneDialog.custom(
            launcher, title, input,
            buttons = listOf("cancel" to {}, "done" to { onDone(input.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }) }),
        )
        input.requestFocus()
        input.postDelayed({
            launcher.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, 150)
    }

    /** Starts a group you made at [view]: it and the tiles after it (to the next group) move into it. */
    private fun insertGroupBefore(view: View, name: String?) {
        val at = tiles.indexOfFirst { it.id == (view as TileHolder).tile.id }
        if (at < 0) return
        tiles.add(at, MetroTile.group(store.nextId(tiles), name))
        saveTidy()
        reload(animate = true)
    }

    private fun showGroupMenu(header: GroupHeaderView) {
        val locked = LayoutLock.isLocked(launcher)
        val menu = PopupMenu(launcher, header)
        menu.menu.add(0, 1, 0, if (header.name == null) "name group" else "rename group")
        if (header.name != null) menu.menu.add(0, 2, 1, "remove name")
        if (!locked) {
            menu.menu.add(0, 3, 2, "add group below")
            menu.menu.add(0, 4, 3, "remove group")
        }
        menu.showPane(header) { item ->
            val id = header.tile.id
            when (item.itemId) {
                1 -> askGroupName(if (header.name == null) "name group" else "rename group", header.name) { name -> renameGroup(id, name) }
                2 -> renameGroup(id, null)
                3 -> askGroupName("add group") { name ->
                    // Right after this group's last tile.
                    val members = membersOf(header).map { (it as TileHolder).tile.id }.toSet()
                    val last = tiles.indexOfLast { it.id == id || it.id in members }
                    tiles.add(last + 1, MetroTile.group(store.nextId(tiles), name))
                    store.save(tiles)
                    reload(animate = true)
                }
                4 -> confirmRemoveGroup(header)
            }
            true
        }
    }

    private fun renameGroup(id: Long, name: String?) {
        val i = tiles.indexOfFirst { it.id == id }
        if (i < 0) return
        // Named, an automatic group becomes one of yours (auto layout then leaves it alone).
        tiles[i] = if (tiles[i].isAutoGroup) {
            if (name.isNullOrBlank()) return
            MetroTile.group(tiles[i].id, name)
        } else {
            tiles[i].copy(title = name?.trim()?.takeIf { it.isNotEmpty() })
        }
        store.save(tiles)
        reload(animate = true)
    }

    /** Removes a group you made with all its tiles (after asking). */
    private fun confirmRemoveGroup(header: GroupHeaderView) {
        val members = membersOf(header).map { (it as TileHolder).tile }
        val what = header.name?.let { "\"${it.lowercase()}\"" } ?: "this group"
        val text = TextView(launcher).apply {
            typeface = app.lawnchair.metro.theme.PaneFonts.regular
            setTextColor(0xCCFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            this.text = if (members.isEmpty()) {
                "Remove $what from Start?"
            } else {
                "Remove $what and its ${members.size} tile${if (members.size == 1) "" else "s"} from Start? The apps stay installed."
            }
        }
        PaneDialog.custom(
            launcher, "remove group", text,
            buttons = listOf("cancel" to {}, "remove" to {
                val ids = members.map { it.id }.toSet() + header.tile.id
                members.forEach { t ->
                    if (t.widgetId != 0) MetroWidgets.delete(launcher, t.widgetId)
                    if (t.isApp) MetroUsage.recordUnpinned(launcher, t.component.packageName)
                }
                tiles.removeAll { it.id in ids }
                saveTidy()
                reload(animate = true)
            }),
        )
    }

    // ---- Drag to rearrange --------------------------------------------------------------

    private class Drag(val view: View, val grabX: Float, val grabY: Float, val downRawX: Float, val downRawY: Float) {
        var moved = false
        var rawX = downRawX
        var rawY = downRawY
        var lastTarget: View? = null
        val holder: TileHolder get() = view as TileHolder
        /** A group being dragged: its tiles, which come along. */
        var members: List<View> = emptyList()
        /** A new group made by this drag (removed again if the tile moves on). */
        var newHeader: View? = null
        var tempKey: String? = null
        /** What the finger was last over, so nothing changes until it moves to something else. */
        var lastKey: String? = null
    }

    private var drag: Drag? = null
    private val touchSlop = android.view.ViewConfiguration.get(launcher).scaledTouchSlop
    private val gridLoc = IntArray(2)
    private val scrollerLoc = IntArray(2)

    /** Picks [view] up: it lifts slightly and follows the finger until released. */
    private fun beginDrag(view: View) {
        if (drag != null) return
        // Locked layout: a long press opens the tile's menu instead of picking it up.
        if (LayoutLock.isLocked(launcher)) {
            showTileMenu(view)
            return
        }
        val h = view as TileHolder
        val d = Drag(view, h.downX, h.downY, h.downRawX, h.downRawY)
        drag = d
        view.parent?.requestDisallowInterceptTouchEvent(true)
        grid.draggedView = view
        h.lifted = true
        if (view is GroupHeaderView) {
            // The group's tiles come along: dimmed while it moves.
            d.members = membersOf(view)
            d.members.forEach { it.animate().alpha(0.45f).setDuration(140).start() }
        }
        view.translationZ = dp(8f)
        view.animate().scaleX(1.06f).scaleY(1.06f).alpha(0.92f).setDuration(140)
            .setUpdateListener { grid.invalidate() }.start()
        h.dragHandler = { ev -> onDragEvent(d, ev) }
    }

    private fun onDragEvent(d: Drag, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                d.rawX = ev.rawX
                d.rawY = ev.rawY
                if (!d.moved && Math.hypot((ev.rawX - d.downRawX).toDouble(), (ev.rawY - d.downRawY).toDouble()) > touchSlop * 2) {
                    d.moved = true
                }
                if (d.moved) {
                    followFinger(d)
                    reorderUnderFinger(d)
                    autoScroll(d)
                }
            }
            MotionEvent.ACTION_UP -> endDrag(d, showMenu = !d.moved)
            MotionEvent.ACTION_CANCEL -> endDrag(d, showMenu = false)
        }
        return true
    }

    /** Finger position in grid coordinates. */
    private fun fingerInGrid(d: Drag): Pair<Float, Float> {
        grid.getLocationOnScreen(gridLoc)
        return (d.rawX - gridLoc[0]) to (d.rawY - gridLoc[1])
    }

    private fun followFinger(d: Drag) {
        val (gx, gy) = fingerInGrid(d)
        d.view.translationX = gx - d.grabX - d.view.left
        d.view.translationY = gy - d.grabY - d.view.top
        grid.invalidate()
    }

    /** Moves the dragged tile in the order to where the finger is; the rest reflow around it. */
    private fun reorderUnderFinger(d: Drag) {
        if (d.view is GroupHeaderView) {
            reorderGroupUnderFinger(d)
            return
        }
        val (gx, gy) = fingerInGrid(d)
        val v = d.view
        // Over the tile's own spot: it's where it should be.
        if (gx >= v.left && gx < v.right && gy >= v.top && gy < v.bottom) return
        val temp = d.newHeader
        // Within the new group this drag made (its gap and the tile): nothing changes.
        if (temp != null && gy >= temp.top && gy < v.bottom) return
        val rest = grid.tiles.filter { it !== v && it !== temp }
        val headers = rest.filterIsInstance<GroupHeaderView>()
        val lastBottom = rest.maxOfOrNull { it.bottom } ?: 0

        // Over another tile (its inner part, so tiles don't swap back and forth on edges).
        val target = rest.firstOrNull { t ->
            if (t is GroupHeaderView) return@firstOrNull false
            val ix = t.width * 0.18f
            val iy = t.height * 0.18f
            gx > t.left + ix && gx < t.right - ix && gy > t.top + iy && gy < t.bottom - iy
        }
        // Over a group's header: a name, or the gap above an automatic group.
        val headerHit = if (target != null) null else headers.firstOrNull { h ->
            h.bandHeight > 0 && gy >= h.top && gy < h.top + h.bandHeight
        }
        // Otherwise, inside a group's space (beside or below its tiles, up to the next group).
        val areaOf = if (target != null || headerHit != null) null else headers.withIndex().firstOrNull { (k, h) ->
            val end = headers.getOrNull(k + 1)?.top ?: (lastBottom + grid.rowPitch * 1.2f).toInt()
            gy >= h.top && gy < end
        }?.value
        val belowAll = target == null && headerHit == null && areaOf == null && gy > lastBottom + grid.rowPitch * 1.2f

        val key = when {
            target != null -> "tile:${(target as TileHolder).tile.id}"
            headerHit != null -> "head:${headerHit.tile.id}"
            areaOf != null -> "area:${areaOf.tile.id}"
            belowAll -> "end"
            else -> return
        }
        if (key == d.lastKey) return
        d.lastKey = key

        // A new group made earlier in this drag goes unless the tile is still making it.
        val keepsTemp = temp != null && (key == d.tempKey)
        if (temp != null && !keepsTemp) {
            grid.removeView(temp)
            d.newHeader = null
            d.tempKey = null
        }
        fun newGroupBefore(at: Int): List<View> {
            val h = createTileView(MetroTile.autoGroup(store.nextId(tiles)))
            grid.addView(h, grid.childCount - if (grid.footer != null) 1 else 0)
            d.newHeader = h
            d.tempKey = key
            return rest.toMutableList().apply { addAll(at, listOf(h, v)) }
        }
        val newOrder: List<View>? = when {
            keepsTemp -> null
            target != null -> rest.toMutableList().apply {
                // Before the tile when coming from below it, after it when coming from above.
                val from = grid.tiles.indexOf(v)
                val to = grid.tiles.indexOf(target)
                add(indexOf(target) + if (from < to) 1 else 0, v)
            }
            // Onto a name: first in that group.
            headerHit != null && !headerHit.isAuto -> rest.toMutableList().apply { add(indexOf(headerHit) + 1, v) }
            // Onto the gap above an automatic group: a new group of its own, there.
            headerHit != null -> newGroupBefore(rest.indexOf(headerHit))
            // In a group's empty space: last in that group.
            areaOf != null -> rest.toMutableList().apply {
                val i = indexOf(areaOf)
                var end = i + 1
                while (end < size && this[end] !is GroupHeaderView) end++
                add(end, v)
            }
            // Well below everything: a new group at the end.
            else -> newGroupBefore(rest.size)
        }
        if (newOrder != null && newOrder != grid.tiles) {
            grid.setOrder(newOrder)
            tiles = newOrder.map { (it as TileHolder).tile }.toMutableList()
            grid.animateReflow()
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            // The dragged tile's slot moved; keep it under the finger after the relayout.
            grid.post { if (drag === d) followFinger(d) }
        }
    }

    /**
     * Moves a dragged group (its header and tiles) to where the finger is, between the other
     * groups. Tiles you haven't put in a group, at the top of Start, stay at the top.
     */
    private fun reorderGroupUnderFinger(d: Drag) {
        val (_, gy) = fingerInGrid(d)
        val all = grid.tiles
        val mine = listOf(d.view) + membersOf(d.view)
        val rest = all.filter { it !in mine }
        // Between groups only (every tile is in a group): the groups themselves don't change.
        fun allowed(i: Int) = i == rest.size || rest[i] is GroupHeaderView
        fun slotY(i: Int): Float = rest.getOrNull(i)?.top?.toFloat() ?: (rest.maxOfOrNull { it.bottom } ?: 0).toFloat()
        val current = all.indexOf(d.view)
        var best = current
        var bestDist = kotlin.math.abs(d.view.top - gy) - grid.rowPitch * 0.3f
        for (i in 0..rest.size) {
            if (i == current || !allowed(i)) continue
            val dist = kotlin.math.abs(slotY(i) - gy)
            if (dist < bestDist) {
                best = i
                bestDist = dist
            }
        }
        if (best == current) return
        val newOrder = rest.toMutableList().apply { addAll(best, mine) }
        if (newOrder != all) {
            grid.setOrder(newOrder)
            tiles = newOrder.map { (it as TileHolder).tile }.toMutableList()
            grid.animateReflow()
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            grid.post { if (drag === d) followFinger(d) }
        }
    }

    private var scrolling = false

    /** Scrolls Start while the dragged tile is held near the top or bottom edge. */
    private fun autoScroll(d: Drag) {
        if (scrolling) return
        scroller.getLocationOnScreen(scrollerLoc)
        val edge = dp(72f)
        val top = scrollerLoc[1] + grid.topPadding
        val bottom = scrollerLoc[1] + scroller.height
        val speed = when {
            d.rawY < top + edge -> -dp(14f) * (1f - ((d.rawY - top) / edge).coerceIn(0f, 1f)).coerceAtLeast(0.3f)
            d.rawY > bottom - edge -> dp(14f) * (1f - ((bottom - d.rawY) / edge).coerceIn(0f, 1f)).coerceAtLeast(0.3f)
            else -> 0f
        }
        if (speed == 0f) return
        scrolling = true
        scroller.scrollBy(0, speed.toInt())
        followFinger(d)
        reorderUnderFinger(d)
        scroller.postOnAnimation {
            scrolling = false
            if (drag === d) autoScroll(d)
        }
    }

    private fun endDrag(d: Drag, showMenu: Boolean) {
        drag = null
        val v = d.view
        d.members.forEach { it.animate().alpha(1f).setDuration(200).start() }
        d.holder.dragHandler = null
        grid.draggedView = null
        v.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(200)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .setUpdateListener { grid.invalidate() }
            .withEndAction {
                v.translationZ = 0f
                d.holder.lifted = false
                grid.invalidate()
            }
            .start()
        if (d.moved) {
            tiles = grid.tiles.map { (it as TileHolder).tile }.toMutableList()
            if (saveTidy()) post { reload(animate = true) }
            val t = d.holder.tile
            if (t.isApp) MetroUsage.recordMoved(launcher, t.component.packageName, regionOf(v))
        }
        if (showMenu) showTileMenu(v)
    }

    /** Which part of Start a tile sits in: top or bottom of the first screen, or below it. */
    private fun regionOf(v: View): MetroUsage.Region {
        val rows = grid.rowsInViewport(scroller.height)
        val row = grid.cellRowOf(v).coerceAtLeast(0)
        return when {
            row >= rows -> MetroUsage.Region.BELOW
            row >= rows * 0.6 -> MetroUsage.Region.BOTTOM
            else -> MetroUsage.Region.TOP
        }
    }

    /**
     * "Start is locked" at the bottom of whatever is on screen (Start or the app list), with an
     * Unlock button. [onUnlock] finishes what was blocked (a pin) after unlocking; without it,
     * the button just unlocks.
     */
    private fun showLockedBar(onUnlock: (() -> Unit)?) {
        val host: FrameLayout = launcher.metroAppList?.takeIf { it.isOpen } ?: this
        undoBar.show(
            host,
            message = "Start is locked",
            hint = null,
            onUndo = {
                if (onUnlock != null) {
                    onUnlock()
                } else {
                    LayoutLock.setLocked(launcher, false)
                    Toast.makeText(launcher, "Start unlocked", Toast.LENGTH_SHORT).show()
                }
            },
            onHint = {},
            actionLabel = "unlock",
        )
    }

    // ---- Auto layout --------------------------------------------------------------------

    /** True while the hold on the arrow is being shown on the tiles. */
    private var holdShown = false
    private val holdLoc = IntArray(2)
    private val tileLoc = IntArray(2)

    /**
     * Shows the arrow hold across Start, so it's visible past the thumb: every tile on screen
     * sinks back (to ~92%) and dims slightly, led by the tiles nearest the arrow. From a third
     * of the way, tiles start to wiggle, each at its own rhythm, growing to about 3°. Winding
     * back (let go, or done) the wiggle stops at once and the tiles rise again.
     */
    private fun showHold(p: Float, releasing: Boolean) {
        if (!releasing) holdCompleted = false
        if (releasing && holdCompleted) return // onHoldDone restores the tiles itself
        holdShown = p > 0f
        arrow.getLocationOnScreen(holdLoc)
        val ax = holdLoc[0] + arrow.width / 2f
        val ay = holdLoc[1] + arrow.height / 2f
        val reach = hypot(width.toFloat(), height.toFloat()).coerceAtLeast(1f)
        val now = android.os.SystemClock.uptimeMillis()
        for (v in grid.tiles) {
            if (v === grid.draggedView) continue
            v.getLocationOnScreen(tileLoc)
            val d = (hypot(tileLoc[0] + v.width / 2f - ax, tileLoc[1] + v.height / 2f - ay) / reach).coerceIn(0f, 1f)
            // Nearest tiles lead, farther ones follow a little behind.
            val local = ((p * 1.3f) - d * 0.3f).coerceIn(0f, 1f)
            val s = 1f - 0.08f * local
            v.scaleX = s
            v.scaleY = s
            v.alpha = 1f - 0.22f * local
            v.rotation = if (releasing || p < 1f / 3f) {
                0f
            } else {
                val w = ((p - 1f / 3f) / (2f / 3f)).coerceIn(0f, 1f)
                val id = (v as TileHolder).tile.id
                val freq = 0.018f + (id % 7) * 0.0025f // radians per ms: a few wobbles a second
                val phase = (id * 1.7f) % 6.28f
                (1f + 2f * w) * kotlin.math.sin(now * freq + phase)
            }
        }
        grid.invalidate()
    }

    /** Hold finished: the wiggle stops, a beat of stillness, then the tiles rearrange. */
    private fun onHoldDone() {
        holdCompleted = true
        holdShown = false
        grid.tiles.forEach {
            it.rotation = 0f
            it.postDelayed({
                it.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(160)
                    .setUpdateListener { grid.invalidate() }.start()
            }, 120)
        }
        grid.invalidate()
        postDelayed({ runAutoLayout() }, 200)
    }

    private var holdCompleted = false

    /**
     * Runs auto layout if setup asked for it (see [requestAutoLayout]): once Start is laid out,
     * with the usual undo bar.
     */
    fun runRequestedAutoLayout(tries: Int = 0) {
        val p = launcher.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean(KEY_AUTO_LAYOUT, false)) return
        if (!isAttachedToWindow || scroller.height == 0 || grid.width == 0) {
            if (tries < 10) postDelayed({ runRequestedAutoLayout(tries + 1) }, 300)
            return
        }
        p.edit().putBoolean(KEY_AUTO_LAYOUT, false).apply()
        if (LayoutLock.isLocked(launcher) || !MetroUsage.hasUsageAccess(launcher)) return
        postDelayed({ runAutoLayout() }, 500)
    }

    private val undoBar = UndoBar(launcher)

    /** Rearranges Start from usage (hold the arrow). Undo restores the previous layout. */
    private fun runAutoLayout() {
        val before = tiles.map { it.copy() }
        val columns = grid.columns
        val rows = grid.rowsInViewport(scroller.height)
        val ctx = launcher.applicationContext
        // Groups you made stay as you made them. Start's own tiles (its automatic groups) are
        // arranged and grouped again where the gaps fall; each of your groups goes back after
        // the automatic group it followed (apps already in one of yours aren't added again).
        class Block(val anchor: String?, val autoBefore: Int, val tiles: MutableList<MetroTile>)
        val main = ArrayList<MetroTile>()
        val blocks = ArrayList<Block>()
        run {
            var inUser = false
            for (t in before) when {
                t.isAutoGroup -> inUser = false
                t.isGroup -> {
                    inUser = true
                    blocks += Block(main.lastOrNull()?.key, main.size, mutableListOf(t))
                }
                inUser -> blocks.last().tiles += t
                else -> main += t
            }
        }
        val inYours = blocks.flatMap { b -> b.tiles.filter { !it.isGroup }.map { it.key } }.toSet()
        val idBase = store.nextId(before)
        java.util.concurrent.Executors.newSingleThreadExecutor().execute {
            val result = runCatching {
                AutoLayout.compute(ctx, main, columns, rows).let { r ->
                    val arranged = r.tiles.filter { it.key !in inYours }
                    val groups = AutoGroups.split(arranged, columns, rows)
                    // Which automatic group each of yours follows (-1: above them all).
                    fun groupOf(key: String) = groups.indexOfFirst { g -> g.any { it.key == key } }
                    val after = blocks.map { b ->
                        when {
                            b.anchor == null -> -1
                            groupOf(b.anchor) >= 0 -> groupOf(b.anchor)
                            else -> Math.round(b.autoBefore.toFloat() / main.size.coerceAtLeast(1) * groups.size) - 1
                        }.coerceIn(-1, groups.size - 1)
                    }
                    val out = ArrayList<MetroTile>()
                    var id = idBase
                    for (g in -1 until groups.size) {
                        if (g >= 0) {
                            out += MetroTile.autoGroup(id++)
                            out += groups[g]
                        }
                        blocks.indices.filter { after[it] == g }.forEach { out += blocks[it].tiles }
                    }
                    AutoLayout.Result(normalizedGroups(out), r.added, r.removed)
                }
            }.getOrNull()
            post {
                if (result == null) {
                    Toast.makeText(launcher, "Couldn't arrange Start", Toast.LENGTH_SHORT).show()
                    return@post
                }
                scroller.smoothScrollTo(0, 0)
                store.save(result.tiles)
                reload(animate = true)
                val parts = buildList {
                    if (result.added > 0) add("${result.added} added")
                    if (result.removed > 0) add("${result.removed} removed")
                }
                val msg = if (parts.isEmpty()) "Start arranged" else "Start arranged · " + parts.joinToString(", ")
                undoBar.show(
                    this,
                    message = msg,
                    hint = if (MetroUsage.hasUsageAccess(launcher)) null else "Allow usage access for better results",
                    onUndo = {
                        store.save(before)
                        reload(animate = true)
                    },
                    onHint = {
                        launcher.startActivity(
                            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                )
            }
        }
    }

    // Watched here rather than in onInterceptTouchEvent: once the tiles start scrolling, the
    // scroller blocks interception, which would hide a sideways swipe from us.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (swallowDuringLaunch(ev)) return true
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lastTouchX = ev.x
            lastTouchY = ev.y
        }
        if (drag == null && (panel == null || panelSwipe.active) && panelSwipe.onTouch(ev)) return true
        if (panel != null && !panelSwipe.active) return super.dispatchTouchEvent(ev)
        if (drag == null && swipeDetector.onTouchEvent(ev)) {
            // Swipe handled: cancel whatever the tiles were doing with this gesture.
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    // ---- Notification panel (swipe right on a tile) ------------------------------------------

    private var panel: NotificationPanel? = null
    private val hostLoc = IntArray(2)
    private val viewLoc = IntArray(2)

    private val panelSwipe = PanelSwipe(this, find = { x, y -> panelTargetAt(x, y) }, create = { openPanel(it) })

    val isPanelOpen: Boolean get() = panel != null

    /** Closes the notification panel; returns false if none was open. */
    fun closePanel(): Boolean {
        val p = panel ?: return false
        p.close(animate = true)
        return true
    }

    /** The tile under (x, y), in this view's coordinates, if it has notifications to act on. */
    private fun panelTargetAt(x: Float, y: Float): NotificationPanel.Target? {
        if (drag != null || panProgress > 0f) return null
        getLocationOnScreen(hostLoc)
        grid.getLocationOnScreen(viewLoc)
        // Layout positions, not the tiles' current transforms (a tile may be mid-flip).
        val gx = viewLoc[0] - hostLoc[0] - grid.scrollX
        val gy = viewLoc[1] - hostLoc[1] - grid.scrollY
        for (v in grid.tiles) {
            val tv = v as? TileView ?: continue
            if (!tv.tile.isApp) continue
            val l = gx + tv.left
            val t = gy + tv.top
            if (x < l || x >= l + tv.width || y < t || y >= t + tv.height) continue
            val pkg = tv.tile.component.packageName
            if (tv.infoKind == InfoKind.CALENDAR && InfoTiles.hasPermission(launcher, android.Manifest.permission.READ_CALENDAR)) {
                return NotificationPanel.Target(pkg, tv.label, tv.iconInfo?.brandColor ?: 0, Rect(l, t, l + tv.width, t + tv.height), tv, agenda = true)
            }
            // Unread notifications, or something ongoing (navigation, a download, a timer).
            if (!LiveTileData.hasPanelContent(pkg)) return null
            val brand = tv.iconInfo?.brandColor ?: 0
            return NotificationPanel.Target(pkg, tv.label, brand, Rect(l, t, l + tv.width, t + tv.height), tv)
        }
        return null
    }

    private fun openPanel(target: NotificationPanel.Target): NotificationPanel {
        panel?.close(animate = false)
        val p = NotificationPanel(launcher, target, panelCallbacks)
        addView(p, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        panel = p
        panelOpen = true
        launcher.setMetroBackEnabled(true)
        return p
    }

    private val panelCallbacks = object : NotificationPanel.Callbacks {
        override fun onClosed(panel: NotificationPanel, emptied: Boolean) {
            if (this@StartView.panel === panel) {
                this@StartView.panel = null
                panelOpen = false
                launcher.setMetroBackEnabled(false)
                markVisibleNews()
            }
            // Last card gone: the tile goes back to its icon side.
            val tv = panel.target.view as? TileView
            if (emptied && tv != null && tv.showingBack && !tv.isPinned) tv.flip()
        }

        override fun targetAt(x: Float, y: Float) = panelTargetAt(x, y)

        override fun switchTo(target: NotificationPanel.Target) {
            openPanel(target).animateOpen()
        }

        override fun insets() = systemInsets
    }

    /** Expands the notification shade (Android lets launchers do this; no extra permission prompt). */
    @SuppressLint("WrongConstant")
    private fun openNotifications() {
        runCatching {
            val sbm = launcher.getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(sbm)
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    companion object {
        private const val SETUP_PREFS = "pane_setup"
        private const val KEY_AUTO_LAYOUT = "autoLayoutPending"

        /** Setup finished with usage access: arrange Start when it next shows. */
        fun requestAutoLayout(context: Context) {
            context.getSharedPreferences(SETUP_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_LAYOUT, true).apply()
        }

        private const val MENU_RESIZE = 100
        private const val MENU_COLOR = 101
        private const val MENU_UNPIN = 102
        private const val MENU_INFO = 103
        private const val MENU_LOCK = 104
        private const val MENU_SLIDESHOW = 105
        private const val MENU_LIVE = 106
        private const val MENU_UNLOCK_LAYOUT = 107
        private const val MENU_PICK_PHOTOS = 108
        private const val MENU_ADD_PHOTOS = 109
        private const val MENU_SHOW_WIDGET = 110
        private const val MENU_TURN = 113
        /** How long a tile that turns on a double tap waits for the second tap. */
        private const val DOUBLE_TAP_MS = 260L
        private const val MENU_TILE_SHOWS = 114
        private const val GROUP_SHOWS = 4
        private const val GROUP_ZOOM = 5
        private const val MENU_WIDGET_SIZE = 115
        private const val MENU_WIDGET_NAME = 116
        private const val MENU_SHOW_APP_TILE = 111
        private const val MENU_CHANGE_WIDGET = 112
        private const val MENU_NEW_GROUP = 117
        private const val COLOR_ITEM_WIDGET_OWN = 99
        private const val GROUP_LIVE = 3
        private const val REQUEST_INFO_PERMISSIONS = 7400
        private const val GROUP_SIZE = 1
        private const val GROUP_COLOR = 2
        private const val LIVE_TICK_MS = 1100L
        private const val ALBUM_HOLD_MS = 60_000L
    }
}
