# T-reader (v1.1)

A fast, bloat-free, offline Android PDF reader modeled after Adobe Acrobat Android's core student workflow.

## What's New in v1.1
- **Adobe Acrobat-inspired OLED Dark UI:** Pure black `#000000` home screen with **Welcome back**, **Recent / Starred** tabs, crisp hairline-divided list with PDF thumbnails, floating blue `+` FAB, and clean **Home / Files** bottom bar.
- **Full-width Reader Chrome:** Clean top bar (`←`, Dark Mode, Find, Share, `⋮`), Acrobat-style bottom tool bar (**Comment**, **Highlight**, **Bookmark**, **Notes**, **More**), and right-edge floating page number pill.
- **Acrobat `⋮` Menu Sheet & Bookmarks/TOC Sheet:** Includes Star toggle, View settings, Jump to page, **Bookmarks & Table of Contents** 2-tab sheet (with `<` back navigation and `+ Add bookmark to this page`), **Comment List**, and **Share PDF**.
- **Inline Comment Bar:** Tap **Comment** → tap anywhere on the page to drop a yellow note bubble → type directly above the keyboard and tap send.
- **Scroll & Zoom Fixed:** Pinch-to-zoom is strictly two-finger only (zero accidental auto-zoom when scrolling), cached page aspect ratios prevent RecyclerView jumps, and `PdfRenderer` no longer stalls mid-scroll.

## How to Build the APK on GitHub
1. Replace the files in your GitHub repo with the contents of `T-reader/` (keeping `.github/workflows/build-apk.yml`).
2. Open the **Actions** tab → wait for **Build T-reader APK** to turn green.
3. Download **T-reader-debug-apk** under **Artifacts**, unzip, and install the `.apk`.
