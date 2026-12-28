# T-reader (v1.3)

A fast, bloat-free, offline Android PDF reader inspired by Adobe Acrobat Android.

## What's New in v1.3
- **Fixed 2-Finger Pinch Zoom + Smooth Double-Tap Animation:** `ScaleGestureDetector` now receives every touch event so two-finger zooming works reliably around your fingers (1.0x–4.0x), and double-tap animates smoothly with `ValueAnimator`.
- **Natural Long-Press Text Selection (2 Draggable Handles):** Long-press any word on a PDF page to select it, then drag either blue teardrop handle across words and lines—then **Copy**, **Highlight**, or attach a **Note**.
- **Cleaner Bottom Bar:** Removed the extra Select button; now holds just **Comment**, **Highlight**, **Bookmark**, and **Contents**.
- **Fixed TOC Expand/Collapse Scroll Position:** Expanding or collapsing a chapter updates the list in place so it never jumps back to the top.
- **Auto-Rotate Toggle:** Toggle screen rotation between locked portrait and full auto-rotate right from the top bar (saved automatically).
