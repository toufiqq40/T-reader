# T-reader (v1.9.17)

A fast, bloat-free, offline Android PDF reader inspired by Adobe Acrobat Android.

## What's New in v1.9.17
- **Saved copies now actually open when the sender is gone.** The last provider call on the original URI — the display-name query used for the document title — was unguarded: with WhatsApp closed it threw `SecurityException` and aborted the open *even though the private copy existed* (the row said "Saved copy" and then apologised). The title now falls back to the copy's own file name, which is why it is preserved verbatim ("No 3.Summing Amp.pdf") instead of being sanitised down to letters.
- Document-type detection also asks the copy first, so a DOCX/PPTX from a closed app still converts instead of being treated as a PDF.
- "Convert to PDF" on a recent entry can no longer crash on a dead provider.

## What's New in v1.9.16
- **Documents survive the app that shared them (Acrobat's approach):** when a PDF arrives from Chrome, WhatsApp, Gmail or a file manager, T-reader now keeps its own private copy — exactly what Acrobat does when it says *"Adobe Acrobat will create a local copy of this document"* (Android only hands out a temporary, non-persistable read grant, so the original `content://` address dies the moment that app is closed or killed). The copy is keyed by the source URI, keeps the original file name, is announced with a toast on first open, and is what Recents re-opens afterwards — no more "file has run out of session".
- **Allow all files access:** `MANAGE_EXTERNAL_STORAGE` is declared (as Acrobat does) with a Settings row showing whether it is granted, plus an offer wherever access is actually needed. It covers files in shared storage; chat-app providers can only be reached through the saved copy.
- **Recents tells you what it has:** rows backed by a private copy end with *Saved copy*. Removing a document from Recents deletes its copy too. A file with no copy that is no longer reachable now gets one honest dialog ("open it again from that app") instead of a modal over a blank reader.
- **Settings → Saved copies:** how many copies exist and how much space they take, with Clear (the app's own files are never touched).
- **Crash-proof startup:** uncaught exceptions are recorded (device, Android version, stack trace) and shown once with a Copy button, and home/reader setup falls back to a reportable screen instead of closing the app.
- **Reader polish:** the page-number pill glides along its track on a stiff, critically damped spring instead of snapping every scroll frame; the page-thumbnail strip behind the Go-to-page box is gone; that box now opens empty with the current page as its hint, so a number can be typed straight away.
- **Two crash fixes:** the per-view spring tag used `View.generateViewId()`, which `View.setTag(int, Object)` rejects ("The key must be an application-specific resource id") — it crashed every screen with a springed button on creation; and launching the reader forwarded `FLAG_GRANT_READ_URI_PERMISSION` for a URI whose grant had expired, which `ActivityStarter` rejects with a `SecurityException`.

## What's New in v1.9.10
- **Indexing resumes where you left it:** the first-open word index now checkpoints its progress to disk (and flushes on close), so closing a half-indexed file and reopening it continues from the saved percentage instead of restarting at 0% — search and selection already work on the indexed pages while it finishes. Indexing only ever runs while the file is open; nothing runs in the background.
- **Faster first open:** for native PDFs the file fingerprint now computes in parallel while the renderer opens (the first page no longer waits on the hash), and neighbouring pages prefetch into the bitmap cache so flings land on ready pages.
- **PDFs show everything:** annotations saved without appearance streams (highlights, underlines, strikeouts, squiggles, squares/circles/lines, sticky notes, ink, free text, carets, polygons, sound/attachment icons, link borders, form fields) are now synthesised and drawn, rubber stamps render as labelled stamps, and modern compressed PDFs no longer slip past the annotation scan. Ligature glyphs (fi/fl/ff/…) are expanded so typeset text is searchable and copies as plain letters.
- **DOCX shows everything:** reviewer comments (markers in the text + a Comments appendix), clickable external hyperlinks, internal links to bookmarks (Word TOC entries and cross-references jump correctly), page background colour, different-first-page headers/footers, and ruby phonetic text.
- **PPTX slide-jump links** (agenda/TOC slides) now navigate to the target slide instead of producing dead links.
- **Diagnostics:** failure paths that used to swallow errors silently now log in debug builds (release stays silent).

## What's New in v1.9.9
- **Full audit & cleanup:** dead code and unused resources removed (unused drawables, an unused ConstraintLayout dependency, and unreachable helper/DAO/repository methods), keeping the codebase lean.
- **Backup import is now resilient:** a single malformed entry no longer aborts the whole restore — bad rows are skipped, valid ones import, and the result counts what was actually restored. Import also avoids a database query per document.
- **No more leaks:** the reader now closes its annotation renderer on exit, the last-read page is saved even if the activity is finishing, thumbnails recycle their bitmap on failure, and "Clear cache" also clears the search-index cache (it previously only cleared thumbnails, so the index cache grew forever).
- **Sturdier file fingerprinting:** the sampled hash no longer closes a shared file descriptor and no longer mixes in partial samples on fallback, so a document's identity (and its notes/bookmarks) stays stable.

## What's New in v1.9.8
- **Ultra-smooth physical motion everywhere (built for 120 Hz):** a hand-rolled spring engine (zero new dependencies) drives the UI from real vsync timestamps via Choreographer, so animations take exactly as many steps as your panel refreshes — 120 steps/s on 120 Hz screens, automatically. Springs use Material's physics tokens: spatial springs (ζ≈0.6–0.8) settle with a slight premium overshoot, alpha/effects springs are critically damped and never bounce. Everything is interruptible — grab a moving element mid-flight and it continues from its current velocity, no jumps.
- **Reader chrome is springy:** top/bottom bars glide on springs instead of 180 ms tweens, the page pill slides and fades physically (and stays glued to your finger while scrubbing), the find bar springs in/out, the selection popup pops from its anchor edge, and the highlight palette / mode hint / comment bar pop in and shrink away. Every toolbar button has tactile press physics (springs down on touch, settles back on release).
- **Double-tap zoom settles on springs** (near-critically damped, so the page never overshoots nauseatingly) and can be grabbed mid-zoom by a pinch.
- **Home & settings feel alive:** recent-document rows press with a spring, the selected tab pops, the search bar springs open, the FAB and icon buttons are tactile, and every row in Settings and the reader menu sheet presses physically.
- **Window & dialog motion:** activities rise+fade in (quicker fade out), and dialogs pop in with a springy overshoot scale — all while respecting the system "remove animations" accessibility setting (springs snap instantly when durations are disabled). Windows also request the panel's fastest refresh rate (120 Hz where available).

## What's New in v1.9.7
- **PPTX support is now complete:** everything a .pptx file contains shows up in the converted PDF — speaker notes (as notes pages with a slide thumbnail after each slide), reviewer comments (numbered markers at their positions plus a legend on the slide), clickable hyperlinks (shape links and in-text links with the theme link colour/underline, emitted as real PDF link annotations), slide-number/date/footer placeholders inherited from the layout, hidden slides, section names, pattern fills (foreground/background hatch), radial gradients, shape and text shadows (outer-shadow effects), vertical text (`vert`/`eaVert`/`vert270`), rotated text boxes (text rotates with its shape), and SmartArt hierarchy (parent/child indentation from the diagram connections). Slide titles become PDF bookmarks. As always with no animations: transitions/timings are metadata, not visible content, and effects that have no static equivalent (glow, reflection, 3D extrusion, threaded comments, embedded media playback) degrade to their visible fallback frames.
- **Convert to PDF from Recents:** long-press any Word/PowerPoint recent -> **Convert to PDF** saves a real PDF copy wherever you choose (opening a document still converts transparently in the background, and Share already shares that PDF). Programmatically: `OfficeConverter.convertToPdf(context, uriOrFile, output)` / `convertBytes(kind, bytes, output)`.
- **Tests in CI:** the GitHub Actions workflow now runs the unit-test step separately (visible in the Actions tab), including new parser/converter tests that build synthetic .pptx/.docx decks in memory and verify notes, comments, links, pattern fills and the pptx/docx -> PDF pipeline end to end.

## What's New in v1.9.6
- **Selection handles travel across pages:** drag either marker past the top or bottom of its page and the selection keeps extending onto the next/previous page — the view auto-scrolls while you hold at the edge, the magnifier follows the moving handle, and the far handle stays put (like Acrobat). Copy/Highlight/Note now work on selections spanning several pages.
- **PPTX renders completely:** theme style fills/outlines (fillRef/lnRef) so shapes no longer show up invisible, rotated/flipped/cropped pictures honour their transforms, table first-row/banding styles and vertical cell anchors are applied, equations (Office Math) show their text, connectors keep their dashes, auto-fit/overflow text boxes no longer wrap or shrink wrongly, and `a:b` list styles (a., i., IV., …) print correctly.
- **DOCX renders completely:** floating pictures/text-boxes wrap surrounding text instead of pushing it down, cropped images crop, dashed shape outlines draw dashed, Word character spacing and list formats (a)/i./IV. with per-level counters, real tcBorders/tblBorders colours and widths on tables, and footnotes/endnotes now sit at the foot of the page with the separator rule (body text reserves room for them) instead of trailing inline.
- **PDF annotations now show:** embedded annotation and form-field appearances (sticky notes' icons/text, highlights, stamps, filled form fields) are rendered by PDFBox and composited over the fast platform page render — only for pages that actually carry appearances, so plain PDFs stay exactly as fast as before.


## What's New in v1.6
- **Selection handles that fit the text:** The two blue caret bars now span exactly the height of the edge word being dragged (word boxes use real font ascent/descent), instead of stretching halfway into the neighbouring line.
- **Auto-zoom while dragging a handle:** Grabbing a selection marker smoothly zooms the page to ~2.25x around your fingertip so you can clearly see which word the caret is on; the selection stays put while the zoom lands, then follows your finger.
- **Page number pill:** The right-edge page pill fades to a faint peek tab after 2 seconds idle. Tap it (peek or full) to open a **Go to page** box — type a number, press **Go** (or the keyboard Go key). Dragging the pill still scrubs through pages, now without the pill jumping to your finger.
- **Sharper formulas, symbols & diagrams:** Pages render at the width the settled zoom actually needs (up to 4096px, heap-sized pixel cap) instead of three coarse buckets that upscaled a 2.5x bitmap at 4x zoom; bitmap dithering was removed so thin strokes don't speckle.
- **Performance pass:** Highlight/selection drawing paths and colours are cached instead of rebuilt every frame (and the per-frame full-screen `saveLayer` is gone); opacity/mode/colour tweaks repaint visible pages in place instead of rebinding everything; highlight groups and annotation/search changes only rebind the pages that changed; recent-doc thumbnails decode off the main thread; backups import in batches.

## What's New in v1.7
- **Acrobat-style selection handles:** the two markers are now capsule grips (like Adobe's blue handles) whose height follows the selected word, with a small nub pointing into the selection — no more long bars.
- **Magnifier loupe while dragging a marker:** a zoomed bubble (2.3x) follows your finger above/below the caret showing exactly which word you're on, instead of zooming the whole page. The selected page renders at loupe resolution while a selection is active so the loupe stays sharp.
- **Floating selection menu:** Copy / Highlight / Note now appears as a dark Acrobat-style popup anchored just above the selected text (below it when there's no room above), following the selection during scroll/zoom, and hiding while you drag a handle.
- **Tighter selection & highlight bands:** bands hug each line's glyphs with the normal inter-line gap showing, like Acrobat screenshots.

## What's New in v1.8
- **Fixed: selection marker vanished on tap-and-hold.** Releasing the finger after a long press no longer clears the selection (it was mistaken for a tap-away), and — like Acrobat — you can now keep sliding straight from the press to extend the selection, with the loupe following; lifting your finger leaves the selection and handles in place.
- **Adobe Acrobat-style chrome:** thin outline toolbar icons (marker-pen highlight icon instead of the old lightbulb), a clean top bar (back · reading mode · search · share · menu — the zoom % pill moved into the menu sheet as "Reset zoom"), and an Acrobat-proportioned bottom tool bar.
- **Selection popup restyled like Acrobat's:** quick-action icon row (Note / Highlight / Copy / Close) on top, labelled actions below, in a wider floating card anchored above the selection.

## What's New in v1.8.1
- **Balanced highlight height:** word boxes tightened from 1.15em to ~1.02em (0.78em above baseline, 0.24em below), matching Acrobat's bands that hug the glyphs — no more empty colour above the text. Applies to highlights, selection, search boxes and handle height (the page index rebuilds once with the new boxes; older highlights keep their original height).
- **Clean Acrobat-style bars with only our own controls:** bars use Acrobat's sizes and thin outline icons, but contain only features T-reader actually has (reading mode, find, share, menu with Reset zoom; Comment / Highlight / Bookmark / Contents) — no fake Adobe items and no extra chrome. Selection behaviour, capsule handles, loupe and the floating popup remain Acrobat-style.

## What's New in v1.9
- **Acrobat pin selection handles:** the markers are now squarish blue blocks with a small downward tip at the caret, like Acrobat mobile (height follows the text at fit-width, capped finger-size when zoomed in).
- **Adobe-style page jump:** tapping the page pill opens a dark "Go to page" card (range subtitle, blue-outlined number field, Cancel/OK pills) with a thumbnail strip along the top — tap a thumbnail to jump straight there.
- **Page pill appears instantly:** any scroll, pan, pinch or fling shows the pill immediately (it still peeks away after 2s idle).
- **Tapped highlights:** no more blue box around every line, and the panel no longer shows the highlighted text itself. It shows the note (if any) with a note editor, plus **colour swatches to recolour the whole highlight** from the panel.

## What's New in v1.9.1
- **Handles corrected to Acrobat's real grips:** plain rounded-corner blue blocks centred on the caret (no tip), as in the Acrobat screenshots.
- **Annotation panel now matches Acrobat's:** centred "n of m" pager across all highlights/comments in the document, colour dot at top-right (tap to cycle the highlight colour), author + date with **no page number**, and an italic "Highlighted text" placeholder when there's no note — the highlighted snippet is never shown. Comment input hints read "Add a comment…" / "Reply…" like Acrobat's.
- **Tapped highlight outline:** one blue outline around the whole highlight block (lines joined into a single contour) instead of a box per line.

## What's New in v1.9.2
- **Handles redrawn as Acrobat teardrop pins:** round head tapering to a point that touches the caret between words, matching the Acrobat mobile screenshots (the plain rounded blocks in 1.9.1 were still not it).
- **Pure AMOLED black theme:** the dark theme's bars, sheets, reader canvas, inverted-dark page background, selection popup and Go-to-page card are now true #000000 black, so OLED screens draw no power on anything but the page itself. Light theme unchanged.

## What's New in v1.9.5
- **Android-style selection handles:** the drop now matches Android's own text selection — pointed tip up at the caret on the line's bottom edge, round bulb hanging below/outward (the round part is no longer on top).
- **Complete DOCX/PPTX rendering:** autoshapes, connectors and freeforms (fills, gradients, pictures, outlines, rotation), grouped shapes with their transforms, slide master/layout graphics and backgrounds, native charts (bar/column/line/area/pie/doughnut/scatter with legends), SmartArt diagrams, OLE/video placeholders, theme colours and fonts, inherited master/layout text styles, and autofit scaling. Word documents gain full style resolution (doc defaults + based-on chains + character styles), headers/footers on every page (with live page numbers), footnotes/endnotes, equations, text boxes and VML shapes, rich tables (shading, spans, images inside cells), and display-size-aware images. Scanned-page and other large images are downscaled intelligently so nothing is skipped for being too big.
- **Faster opening, no "converting" message:** packages are now loaded in two passes — XML first, then only the referenced media — and oversized images are sampled down before embedding, so PPTX/DOCX open quickly behind a plain "Opening…" indicator. Reopens use the cached PDF as before.

## What's New in v1.9.4
- **Removed the misread full-screen thumbnail grid:** menu → Pages goes back to the Adobe-style Go-to-page dialog with its thumbnail strip.
- **Page pill truly AMOLED black:** in the dark theme the pill background is now fully opaque `#000000` (previously 90% black), and it still hides completely with no ghost or shadow.

## What's New in v1.9.3
- **Teardrop handles centred on the text:** the pin now sits on the line (head over the glyphs, point at the line's bottom) instead of floating up in the gap above, like Acrobat.
- **Page pill fully AMOLED + clean hide:** the pill is true black in the dark theme, and when it auto-hides it now disappears completely — no transparent ghost and no leftover elevation shadow on the page edge.
- **Word & PowerPoint documents:** `.docx` and `.pptx` files now open right in the reader. Each is converted once to a cached PDF keyed by the original file's hash and typeset with the document's own page size and margins — headings (which become Contents bookmarks), bold/italic/colours/underlines, bullets and numbered lists, tables and images all carry over; presentations render slide-by-slide at slide size with backgrounds, text boxes, tables and pictures. Because the converted file is a real PDF, every reader feature works exactly as on a PDF: instant page rendering, search, long-press text selection, highlights, notes, bookmarks, reading modes, thumbnails and recents. The file picker, "Open with" intents and the Recents list all accept `.docx`/`.pptx` (badged DOCX/PPTX there).

## What's New in v1.3
- **Fixed 2-Finger Pinch Zoom + Smooth Double-Tap Animation:** `ScaleGestureDetector` now receives every touch event so two-finger zooming works reliably around your fingers (1.0x–4.0x), and double-tap animates smoothly with `ValueAnimator`.
- **Natural Long-Press Text Selection (2 Draggable Handles):** Long-press any word on a PDF page to select it, then drag either blue teardrop handle across words and lines—then **Copy**, **Highlight**, or attach a **Note**.
- **Cleaner Bottom Bar:** Removed the extra Select button; now holds just **Comment**, **Highlight**, **Bookmark**, and **Contents**.
- **Fixed TOC Expand/Collapse Scroll Position:** Expanding or collapsing a chapter updates the list in place so it never jumps back to the top.
