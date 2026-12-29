# T-reader (v1.6)

A fast, bloat-free, offline Android PDF reader inspired by Adobe Acrobat Android.

## What's New in v1.6
- **Selection handles that fit the text:** The two blue caret bars now span exactly the height of the edge word being dragged (word boxes use real font ascent/descent), instead of stretching halfway into the neighbouring line.
- **Auto-zoom while dragging a handle:** Grabbing a selection marker smoothly zooms the page to ~2.25x around your fingertip so you can clearly see which word the caret is on; the selection stays put while the zoom lands, then follows your finger.
- **Page number pill:** The right-edge page pill fades to a faint peek tab after 2 seconds idle. Tap it (peek or full) to open a **Go to page** box — type a number, press **Go** (or the keyboard Go key). Dragging the pill still scrubs through pages, now without the pill jumping to your finger.
- **Sharper formulas, symbols & diagrams:** Pages render at the width the settled zoom actually needs (up to 4096px, heap-sized pixel cap) instead of three coarse buckets that upscaled a 2.5x bitmap at 4x zoom; bitmap dithering was removed so thin strokes don't speckle.
- **Performance pass:** Highlight/selection drawing paths and colours are cached instead of rebuilt every frame (and the per-frame full-screen `saveLayer` is gone); opacity/mode/colour tweaks repaint visible pages in place instead of rebinding everything; highlight groups and annotation/search changes only rebind the pages that changed; recent-doc thumbnails decode off the main thread; backups import in batches.

## What's New in v1.3
- **Fixed 2-Finger Pinch Zoom + Smooth Double-Tap Animation:** `ScaleGestureDetector` now receives every touch event so two-finger zooming works reliably around your fingers (1.0x–4.0x), and double-tap animates smoothly with `ValueAnimator`.
- **Natural Long-Press Text Selection (2 Draggable Handles):** Long-press any word on a PDF page to select it, then drag either blue teardrop handle across words and lines—then **Copy**, **Highlight**, or attach a **Note**.
- **Cleaner Bottom Bar:** Removed the extra Select button; now holds just **Comment**, **Highlight**, **Bookmark**, and **Contents**.
- **Fixed TOC Expand/Collapse Scroll Position:** Expanding or collapsing a chapter updates the list in place so it never jumps back to the top.
