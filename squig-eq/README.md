# SquigEQ

A native Android app (Kotlin + Jetpack Compose) for viewing real headphone and
IEM frequency-response measurements from Squiglink databases, fitting a
parametric EQ to a target curve, and exporting the result to Poweramp
Equalizer or Equalizer APO.

This is a standalone Gradle project inside the BitChord repository. It has its
own `settings.gradle.kts` and does not take part in the root project's build.

## Build

Requirements:

* JDK 17
* Android SDK with platform 35 and build-tools 35.0.0
* Network access on the first build (Gradle and Maven dependencies)

```bash
cd squig-eq
echo "sdk.dir=/absolute/path/to/android-sdk" > local.properties
./gradlew assembleDebug
```

The debug APK lands at:

```
app/build/outputs/apk/debug/app-debug.apk
```

It is signed with the local debug key, so it installs with
`adb install -r app/build/outputs/apk/debug/app-debug.apk`.

Unit tests (DSP, solver, parsers, exporters):

```bash
./gradlew testDebugUnitTest
```

## Data

Measurements and targets are fetched at runtime from the public Squiglink
network. Nothing is bundled in the APK; every measurement stays the property of
the reviewer who published it.

* `https://squig.link/squigsites.json` — the live registry of databases,
  including sites hosted under `squig.link/lab/<name>`, the `squig.link` root,
  and alternate hosts such as `graph.hangout.audio`.
* `data/phone_book.json` — brand/model catalogue. `file` may be a single base
  name or an array of variants.
* `data/<file> L.txt` and `data/<file> R.txt` — REW exports. The two channels
  are log-interpolated onto a common grid and averaged.
* `config.js`, `config_premium.js` or `assets/js/config.js` — the site's target
  list. Lab sites keep theirs under `assets/js/`; Hangout uses the premium name.
* `data/<target> Target.txt` — target curves, with a fallback to the shared
  `https://squig.link/data/` copies.

Every response body is cached on disk by URL. A request that fails falls back
to the cached copy, so a model that has been opened once keeps working offline.
Phone books and configs are reused for seven days; curves for thirty.

## DSP

`dsp/Biquad.kt` implements the RBJ Audio EQ Cookbook peaking, low-shelf and
high-shelf sections, using AutoEQ's Q convention for shelves
(`alpha = sin(w0) / (2Q)`). Magnitudes are evaluated exactly at
`z = e^{jw}` on a 512-point logarithmic grid from 20 Hz to 20 kHz at
`Fs = 48 kHz`.

`EqEngine` sums the dB response of every enabled band whose centre frequency is
at or below the correction limit. The preamp is `-max(0, max(response))`, so the
loudest boost lands at 0 dBFS.

## AutoEQ solver

`dsp/AutoEqSolver.kt` is a greedy placement plus coordinate-descent refinement:

1. Build the correction curve (target minus measurement). Standard mode
   smooths it at 1/4 octave first; Force mode uses it raw.
2. Place one peaking band on the strongest residual peak, estimate Q from the
   peak's half-gain width, then optimise that band's frequency, gain and Q
   against the sum of the others.
3. Refine every band globally, re-seed each band on the residual left by the
   rest, and finally try converting the lowest and highest bands to shelves.
4. Grow from the current band count (20 by default) toward 31 only while the
   residual exceeds the tolerance: 1.25 dB in Standard mode, 0.5 dB in Force
   mode. Bands with no meaningful gain are dropped, so an already-flat result
   stays lean.

Limits:

| Mode | Gain | Q | Smoothing | Tolerance |
| --- | --- | --- | --- | --- |
| Standard | ±10 dB | ≤ 5 | 1/4 octave | 1.25 dB |
| Force | ±24 dB | ≤ 15 | none | 0.5 dB |

### Correction limit

Both modes stop at a hard correction wall: 15 kHz by default, adjustable from
1 kHz to 20 kHz from the `LIMIT` chip in the status line. The solver zeroes the
error above the wall, only places bands below it, and `EqEngine` ignores any
manual band whose centre is above it. The graph shades the uncorrected region
and marks those bands `CLAMPED`; exports omit them. Set the limit to 20 kHz to
restore full-range correction.

The solver runs on `Dispatchers.Default`; the UI shows the band count as it
grows and never blocks the graph.

## UI

* OLED palette: `#0A0B0E` background, `#13161C` cards, `#1E232D` hairlines.
* Raw curve silver, target cyan dashed, EQ'd result crimson with a glow.
* Log-frequency canvas with ISO gridlines, pinch zoom, horizontal pan,
  double-tap reset, and one draggable node per band. Dragging a node moves its
  centre frequency horizontally and its gain vertically; the tooltip shows the
  exact frequency, gain and Q.
* Band cards expose type (`PK`, `LSQ`, `HSQ`), frequency, gain and Q with
  fine-step buttons, compact sliders, and tap-to-edit numeric dialogs.
* The top bar selects database, model and target; the action strip has the
  auto-preamp readout, AutoEQ (Standard), the Force Match toggle, Add band and
  Reset. The status-line `LIMIT` chip opens the correction-wall dialog, and the
  graph marks the wall with a dashed line and shaded region.

## Export

`export/PresetExporter.kt` writes:

* Poweramp Equalizer JSON, including the mandatory low-pass/high-pass
  placeholder bands at 20 Hz and 20 kHz, then `type` 3 (peaking), 4 (low
  shelf) and 5 (high shelf) bands sorted by frequency.
* Equalizer APO text: `Preamp: -X.X dB` followed by
  `Filter N: ON PK|LSQ|HSQ Fc ... Hz Gain ... dB Q ...`.

Saving uses the Storage Access Framework (`ActivityResultContracts.CreateDocument`),
so no storage permission is required. The export sheet also offers a one-tap
copy to the clipboard.

## Layout

```
squig-eq/
  app/src/main/java/com/squigeq/
    data/        Squiglink registry, phone book, curve/target parsers, disk cache
    dsp/         biquads, grid, EQ summation, smoothing, AutoEQ solver
    export/      Poweramp JSON and Equalizer APO writers
    model/       Band, filter type, curve, normalisation
    ui/          Compose screen, graph canvas, band editor, pickers, export sheet
  app/src/test/  DSP, solver, parser and exporter tests + a real Precog measurement
```

The font (JetBrains Mono) is licensed under the SIL OFL; see
`THIRD_PARTY_NOTICES.md`.
