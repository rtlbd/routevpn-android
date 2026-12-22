# Country flags

The location list shows a round flag per country. The flags are vector drawables in
`ui/src/main/res/drawable/flag_<code>.xml` (one per ISO 3166-1 country, plus `xk`), looked up by
`org.amnezia.awg.ui.CountryFlags`. Both are generated; do not edit them by hand.

```sh
scripts/flags/generate-flags.sh
```

Needs Node.js with npm, Python 3 and access to `registry.npmjs.org`.

## Source

[circle-flags](https://github.com/HatScripts/circle-flags) by HatScripts, MIT licence, version and
SHA-512 pinned in `generate-flags.sh`. Its licence is listed in
`ui/src/main/res/raw/third_party_licences.txt`. The converter,
[svg2vectordrawable](https://www.npmjs.com/package/svg2vectordrawable) (MIT), only runs here and is
not part of the app.

## What `flags.py` does

1. Takes every two-letter SVG except the codes that are not countries (`NOT_COUNTRIES`).
2. Removes the round mask around each flag. Vector drawables have no masks, and the app clips the
   image to a circle itself (`ShapeableImageView`).
3. Turns `<circle>` elements into arc paths: the converter silently drops circles (40 circles in 29
   flags, among them the red disc of Bangladesh).
4. Converts the SVG and checks the result: as many paths as shapes went in, no gradients and no
   `fillType` (both need API 24; minSdk is 21). Sets the size to 24 dp.
5. Writes `CountryFlags.kt` with the sorted code list and its drawable ids.

Any failure stops the script with the list of flags that failed.

## Checking new flags

`CountryFlagsTest` checks that every ISO country has a flag and that each table entry has its file.
Before committing regenerated flags, also look at them: render the converted files (for example in a
browser, as SVG with the same paths and colours) next to the originals, or build the app and open the
location list. When the flags were added, a pixel comparison of all 250 against the originals found
no flag with more than 1 % of its pixels different.

Size: about 180 KB in the APK for all of them (measured with `aapt2`); single flags are 0.3–4 KB.
