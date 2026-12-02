# Pane backlog

Notes for later. Nothing here is built yet.

## Start

### Add and remove groups (2026-12-02)
- Today the spaces between groups on Start are placed automatically (TileGridView picks rows
  no tile crosses, at uneven intervals). The user can't add or remove one.
- Want: add a group break and remove one.
- To decide:
  - Where it's done. Ideas: Start's empty-space menu ("add group here"), a tile's menu
    ("start new group here"), or dragging a tile into the space below a group.
  - Whether the automatic gaps stay as the default until the user changes something, or go
    away for good once the user has made a group.
  - Whether groups get names (Windows 8 had them; Windows Phone didn't).
  - What happens when a group is removed (its tiles join the group above).
- Needs: group breaks saved with the tiles (MetroTileStore), packing that respects them, and
  auto layout keeping or redoing them.

### Widget size for widget tiles (2026-12-02)
- The "widget size" setting (100 / 85 / 70 / 60, auto = 70 on 6 columns, 85 on 4) only exists
  for app tiles showing their widget. Add it to standalone widget tiles too.
- WidgetTileView has no zoom yet: port TileView's layoutWidget / onMeasure / onLayout
  scaling, and add the submenu to the widget tile's menu.

### Stacked widgets in a widget tile (parked earlier)
- A widget tile holding several widgets and turning between them.

### Finger-following swipe from Start to the app list (parked earlier)

## Look: from flat tint to glass (2026-12-02)

### Frosted tiles with an edge highlight
- Blur behind see-through tiles, plus a 1dp top-left gradient edge (#40FFFFFF fading to
  #08FFFFFF) as a bevel.
- How: RenderEffect blurs a view's own content, not what's behind it, so it can't blur the
  wallpaper under a tile directly. The cheap way: blur a small copy of the background once
  (it's blurred, so a quarter size is enough), and draw the matching part of it under each
  tile, following the background's parallax. No live blur per frame, and little extra memory.
- The edge highlight is a gradient stroke drawn with the tile: cheap.
- Check against the earlier choices: the light dim behind widgets was turned down, and tiles
  are meant to show the background clearly. Glass should likely be a style setting (clear /
  glass) rather than replacing see-through.

### Depth by tile size
- Large tiles (wide and large) slightly clearer so the background shows; small tiles a bit
  darker for icon contrast. Vary the tint, or the blur once glass exists.

### App list icon boxes
- Give the app list's icon squares the same glass edge as the Start tiles.

### Quick row at the top of the app list
- A compact row of 3–4 suggestions above "#" and "A": recently installed, most used at this
  time of day (usage access, already used for auto layout).
- Quick toggles: a launcher can't switch Wi-Fi, Bluetooth or data itself on current Android.
  It can only open Android's settings panels for them, so toggles would be shortcuts, not
  switches.

## Performance and size
- Hidden Lawnchair home screen: the Recents (Quickstep) code is most of the APK size. It's off
  at runtime on phones that aren't set up for it, so removing it shrinks the download, not
  memory. Days of work.
- APK shrinking in general.
- Measure memory with `adb shell dumpsys meminfo app.pane.launcher` before and after changes.

## Other
- Wallpaper carousel after setup (needs which phone / background it happened with).
- Exclude TV, car, Chromebook and XR devices in Play Console's device catalog (no build
  needed); optionally require a touchscreen in the manifest to rule out TVs.
