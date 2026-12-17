# OpenCode Local icon

`icon.svg` is the complete vector recreation of the supplied 1280 × 1280 reference. `foreground.svg` and `background.svg` separate the adaptive layers. `monochrome.svg` supplies the themed silhouette. `notification.svg` crops the same silhouette to the small-icon bounds.

The adaptive foreground scales the reference mark by 0.79 about the canvas center to fit the guaranteed Android 66 dp safe circle on a 108 dp layer. The mark proportions and paths are shared across variants. Notification artwork uses a tighter viewport for small-size legibility.

PNG exports include 1024, 512 and 256 px. Android launcher and adaptive foreground PNGs cover ldpi, mdpi, tvdpi, hdpi, xhdpi, xxhdpi and xxxhdpi. Background and themed layers remain scalable Android vectors. Raster exports were rendered with Inkscape from the SVG sources. The launcher mask is supplied by Android.
