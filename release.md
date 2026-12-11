# Reverie Paint (redux fork) – interface and workflow update

An unofficial community fork of [Reverie Paint](https://github.com/LanRhyme/ReveriePaint) by LanRhyme (GPL-3.0). It is based on upstream **v1.11.4** and adds interface improvements, palette tools, pen-button navigation and a few fixes. All credit for the painting engine and the app itself goes to the original project.

> Tested in everyday use on one phone. Some pen features (see below) depend on your pen brand and are untested on other devices. Please report problems as issues.

## Quick popups

- **OKLCH colour popup**
  - Foreground and background colours are now rounded squares, like the Quick Color popup.
  - The old "Slice" view is replaced by a **Swatches** tab that shares your palettes.
  - View switching moved to an icon bar at the bottom.
  - The Sliders view now has **a and b (OKLab) sliders** under L, C and H. They don't jump while dragging, and out-of-gamut values are clipped to the nearest in-gamut colour.
- **Quick Color popup:** tap the top centre bar to minimise it. The minimised icon is a rounded square.
- **Quick Layers popup:** the top centre bar now minimises it, and the minimised icon uses the same layers icon as the top bar.
- **Stay on screen:** the OKLCH, Quick Color, Quick Layers, Quick Actions, Quick Brush and Reference popups now open fully inside the screen, even when you expand them from a corner.
- **Quick Actions:** smaller to match the toolbar in every layout (column, row, grids), with the title replaced by an icon so the edit button is always visible.
- **Quick Menu** can now be added to the toolbar as a button.
- **Quick brush settings** gained a **Stroke Assistance** section (Streamline and Taper).

## Palettes (all palette tabs)

- Palette groups can be **folded** and **reordered** (long-press the ≡ handle and drag). The group at the top is used as the default palette, so "Set as default" is gone.
- Swatch cells can be **dragged to rearrange** within a group, as in Clip Studio: press a swatch and drag it sideways to pull it out, then drop it where you want. A tap selects the colour, a long-press deletes it, and vertical swipes still scroll the palette.
- The "⋯" menu (copy codes, duplicate, rename, delete) is now in the Quick Color and OKLCH palette tabs too.
- The Quick Color and OKLCH palette tabs show the selected palette's name and its swatch grid at the top.
- No swatch limit, and every palette tab scrolls.
- **Import .aco and .ase swatch files** (Photoshop and Adobe Swatch Exchange).

## Pen and canvas

- Pen buttons can be mapped to **Hold to Pan Canvas** and **Hold to Zoom Canvas** (hold the button and drag). This works for every supported pen brand, including the third button on generic pens and tablets.
- Zoom dragging now zooms **out when you drag down**, and is smoothed to remove jerks.

## Settings

- New **Top bar at right** option for Left-Handed Mode. The Layers, Settings and Guides popups follow the top bar to that side.

## Under the hood

- Target Android version raised to 35, which removes Google Play Protect's "built for an older version of Android" warning on recent phones.
- Debug and release builds from this fork use a fixed signing key, so updates install over each other without uninstalling.

## Install

Download the APK that matches your phone. **arm64-v8a** is the right one for almost all current phones. If you already have a build from this fork with a different signing key, uninstall it first, and back up your work from inside the app.

## Additional changes since 2026-11-30

- Upstream sync: adopted upstream features including the animation timeline overhaul (dual-view workflow, audio tracks, X-sheet view, exposure cycles, WebP/MP4 export controls), complete backup & WebDAV sync (custom fonts, reference metadata, 3D models, brush edits, thumbnails, custom wallpapers/icons, canvas presets, stats, auto-save history, S Pen Air Actions, time-lapse), gradient map swatches (.ggr import/export), global UI corner radius tokens, Settings search & reorganization, and completion of Japanese, Traditional Chinese, and Cat translations.
- Layer settings ordering: "Transfer Down" is now immediately above "Merge Down", and "Fill with Foreground" is immediately below "Selection from Layer" in all layer settings lists.
- Removed the `AndroidXMotionPredictor` implementation (adopted upstream's Int-based `StylusTipOffset` rework).
- Restored external tablet (Wacom) support default enabled (`tabletAdapterEnabled` default `true`).
- Fixed merge-induced Kotlin compile errors across `BrushPanel.kt`, `FontPickerDialog.kt`, `QuickColorWindow.kt`, `QuickOklchWindow.kt`, `ColorComponents.kt`, `ColorPalettesPage.kt`, `ReferenceWindow.kt`, `FloatingLayoutConfigDialog.kt`, and related core/backup files.
- Removed the recent colors section from the Quick Color and OKLCH palette tabs.
