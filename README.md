<div align="center">

<img src="docs/icon.svg" width="128" alt="HDRify icon" />

# HDRify

**Turn any video or photo into bright, colourful HDR on your phone, with an AI model running on the GPU.**
SDR videos become HDR10+, photos become Ultra HDR. No uploads, no account, no ads.

[![Latest release](https://img.shields.io/github/v/release/visiuun/hdrify?style=flat-square&label=download&color=ff7a2f)](https://github.com/visiuun/hdrify/releases/latest)
[![Android 13+](https://img.shields.io/badge/Android-13%2B-3ddc84?style=flat-square&logo=android&logoColor=white)](#compatibility)
[![License: CC BY-NC 4.0](https://img.shields.io/badge/license-CC%20BY--NC%204.0-lightgrey?style=flat-square)](LICENSE)
[![Build](https://img.shields.io/github/actions/workflow/status/visiuun/hdrify/build.yml?style=flat-square)](https://github.com/visiuun/hdrify/actions)

<img src="docs/screenshots/hero.png" alt="HDRify: home, before/after preview, custom look, converting and library" width="100%" />

### [⬇ Download the latest APK](https://github.com/visiuun/hdrify/releases/latest)

</div>

---

## Quick start

1. **Install** the APK from the [latest release](https://github.com/visiuun/hdrify/releases/latest).
2. Tap **Choose a video or photo** (or share one to HDRify from your gallery).
3. **Drag the handle** on the preview to compare the original (SDR) with the HDR result. For videos, tap **▶** to play it through the AI live, or move the slider to another moment.
4. Pick a **look**: *Natural*, *Vivid* (the default), *Punchy* or *Custom*, and a **peak brightness**.
5. Tap **Convert to HDR10+** (videos) or **Make Ultra HDR photo**. You can leave the app; a notification shows the progress.

Videos are saved to **Movies/HDRify**, photos to **Pictures/HDRify**. Open them in Google Photos, your gallery or any HDR player to see them in HDR.

## The app

<table>
  <tr>
    <td><img src="docs/screenshots/app-home.png" alt="Home" /></td>
    <td><img src="docs/screenshots/app-preview.png" alt="Before and after preview of a video" /></td>
    <td><img src="docs/screenshots/app-photo.png" alt="Before and after preview of a photo" /></td>
    <td><img src="docs/screenshots/app-look.png" alt="Custom look sliders" /></td>
  </tr>
  <tr align="center">
    <td>Home</td>
    <td>Video preview</td>
    <td>Photo preview</td>
    <td>Custom look</td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/app-converting.png" alt="Converting with progress" /></td>
    <td><img src="docs/screenshots/app-library.png" alt="Library of converted files" /></td>
    <td><img src="docs/screenshots/app-settings.png" alt="Settings" /></td>
    <td></td>
  </tr>
  <tr align="center">
    <td>Converting</td>
    <td>Library</td>
    <td>Settings</td>
    <td></td>
  </tr>
</table>

The preview images in these screenshots are tone-mapped for an SDR screen. On an HDR screen the right half is genuinely brighter.

## What it does

- **AI inverse tone mapping**: every frame goes through [HDRTVNet++](https://github.com/xiaom233/HDRTVNet-plus)'s AGCM network, which was trained on over a thousand real SDR/HDR10 pairs. A small network looks at the whole scene and steers a per-pixel network that expands the frame to HDR10 (BT.2020, PQ). The scene reading is smoothed between frames and resets on cuts, so there's no flicker
- **Bright and colourful**: on top of the AI, the look lifts brightness, makes highlights glow and boosts muted colours (in ICtCp, so hues don't shift and already-vivid colours aren't pushed into clipping). Everything rolls smoothly into the chosen peak (1000 to 4000 nits, 1600 by default) instead of clipping
- **All on the GPU**: the neural network, the colour grade and the HDR10+ measurements run as OpenGL ES 3.1 shaders. The condition network runs as compute shaders. The per-pixel network only depends on a pixel's colour once the scene is read, so for 1080p and 4K it is baked into a 97³ colour cube on the GPU (matching the network to within two 10-bit code values) and each pixel is a single lookup. Conversions run at low GPU priority so the phone stays responsive.
- **Real HDR10+**: 10-bit HEVC (Main 10, BT.2020, PQ) with **SMPTE ST 2094-40 dynamic metadata on every frame**, measured from the frame itself (brightest R/G/B, average, and the 1-99% brightness distribution), plus HDR10 static metadata on every keyframe: the mastering display and the **real MaxCLL and MaxFALL**, measured by running the AI over frames from across the whole video before encoding. Phones and TVs use these to decide how hard to drive the screen, so the video plays as bright as it was made. Players and TVs that don't know HDR10+ still play it as HDR10
- **Ultra HDR photos**: the original photo stays as the SDR image, and the AI result is stored as a full-colour gain map (ISO 21496-1). On normal screens and in old apps it looks exactly like before; on HDR screens it lights up
- **Audio is copied untouched**, and the video keeps its rotation and frame timing
- **Live before/after player**: play the video through the AI in real time, with the split you can drag, in real HDR on screens that support it
- **Works with phone HDR videos too** for previewing: frames are read even where Android's own frame grabber fails on 10-bit HDR, and tone-mapped correctly
- **A queue**: add more videos while one is converting
- **Automatic updates** straight from this repository's releases
- **Make it yours**: Material 3 Expressive design with Google Sans Flex, light, dark and **OLED black**, and your **wallpaper colours** (Material You) or one of seven accents

## The looks

| Look | What it does |
|---|---|
| **Natural** | Only the AI: an accurate HDR10 grade, the way a colourist would master it |
| **Vivid** | +0.8 stops brighter, glowing highlights, +35% colour on muted tones. Made for phones and TVs |
| **Punchy** | +1.2 stops, strong highlights, +60% colour |
| **Custom** | Your own brightness, highlights and colour |

Phones show HDR videos dimmer than SDR ones when the screen is bright, because HDR is mastered for dark rooms. That's why *Vivid* is the default.

## Install

1. Open the **[latest release](https://github.com/visiuun/hdrify/releases/latest)** on your phone and download `HDRify-x.y.z.apk`.
2. Open the downloaded file. If Android asks, allow your browser or file manager to **install unknown apps**.
3. Tap **Install**.

### Updates

The app checks this repository's **Releases** when it starts (at most every 6 hours) and offers new versions in a dialog with what's new. Tap **Update** and Android asks you to confirm the install. You can turn automatic checks off or check by hand in *Settings → Updates*.

## Compatibility

| | |
|---|---|
| **Android** | 13 (API 33) and newer. HDR photos need Android 14 |
| **HDR video** | A phone with a 10-bit HEVC encoder and a GPU driver that can output BT.2020 PQ (common on phones that record HDR video themselves). HDRify checks this on start and tells you if yours can't; photos and the preview work either way |
| **GPU** | OpenGL ES 3.1 |
| **Input** | Anything your phone can decode: H.264, HEVC, VP9, AV1… Photos: JPEG, PNG, WebP, HEIC… |
| **Output** | MP4 (HEVC Main 10, HDR10+), Ultra HDR JPEG |
| **Google services** | Not needed |

*Settings → This phone* shows which GPU and encoder are used.

## Privacy

- **Nothing leaves your phone.** No accounts, ads, analytics or trackers.
- HDRify only sees the videos and photos you pick and the files it saved itself; it asks for no storage permission.
- The update check is a single anonymous request to the public GitHub API, and can be turned off.

## How it works

```
decoder ─► SurfaceTexture ─► GPU ───────────────────────────────────────────► 10-bit EGL surface (BT.2020 PQ) ─► HEVC Main10 encoder
                              │ 1/4-size copy ─► condition network (compute) ─► 6 numbers per scene          │
                              │ per-pixel network 3→64→64→3 (fragment) + look   ─► HDR10 frame                │
                              └ maxRGB histogram (compute) ─► HDR10+ metadata ─────► SEI in every frame ◄─────┘ ─► MP4 + original audio
```

The global feature modulation of the network is folded into its weights once per frame, so the per-pixel pass is a plain MLP. The HDR10+ SEI messages are written into the HEVC bitstream by HDRify itself, so it doesn't depend on the phone's encoder supporting HDR10+.

## Build it yourself

You need a **JDK 17 or newer**. Everything else (Gradle, the Android Gradle Plugin, every library and the required Android SDK platform) is downloaded automatically on the first build.

```bash
git clone https://github.com/visiuun/hdrify.git
cd hdrify
./gradlew assembleRelease        # Windows: gradlew.bat assembleRelease
```

The APK ends up in `app/build/outputs/apk/release/`. Or open the folder in **Android Studio** and press *Run*.

<details>
<summary><b>Tests</b></summary>

```bash
./gradlew testDebugUnitTest                    # network vs PyTorch, HDR10+ bitstream
./gradlew testDebugUnitTest -Phdr.ffmpeg=true  # also checks the SEI with a real ffprobe
./gradlew connectedDebugAndroidTest            # on a phone or emulator: shaders vs PyTorch, full conversions
```

The GPU test runs the shaders on the device and compares them with PyTorch: they agree to within one 10-bit code value. On emulators (no 10-bit encoder) the video test runs the whole pipeline in an 8-bit test mode.

`tools/export_agcm.py` turns the PyTorch checkpoint into `app/src/main/assets/agcm.bin` and writes the reference fixtures.

</details>

<details>
<summary><b>Signing your own release builds</b></summary>

Without a key, release builds are signed with the debug key, which is fine for trying things out. To sign with your own key, create `keystore.properties` in the project root (it is git-ignored):

```properties
storeFile=keystore/release.jks
storePassword=your-store-password
keyAlias=your-alias
keyPassword=your-key-password
```

Or set the environment variables `SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD`.

</details>

<details>
<summary><b>Project structure</b></summary>

```
app/src/main/java/dev/vis/hdr/
├── ai/       AGCM weights, condition head, folding the modulation into the per-pixel network
├── gpu/      EGL (10-bit, BT.2020 PQ), the GLSL shaders, the renderer, the preview engine
├── video/    video converter (decode → GPU → encode → mux), Ultra HDR photos, HDR10+ SEI writer
├── service/  foreground service that runs the queue
├── data/     settings, queue, library, updater
└── ui/       Jetpack Compose screens: convert, library, settings
```

Built with Kotlin, Jetpack Compose, Material 3 Expressive, OpenGL ES 3.1, MediaCodec and [material-color-utilities](https://github.com/jordond/MaterialKolor). No native code.

</details>

## Credits

- AI model: **HDRTVNet++ (AGCM)** by Xiangyu Chen, Hoven Li et al., *"Towards Efficient SDRTV-to-HDRTV by Learning from Image Formation"*, [MIT License](app/src/main/assets/licenses/HDRTVNet-plus-MIT.txt).
- Test clips and frames: **Big Buck Bunny** © Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/).
- Font: **Google Sans Flex** (SIL Open Font License, included in the app).
- Shapes, motion and colour from Google's **Material 3 Expressive**. Design shared with **[Expressive Weather](https://github.com/visiuun/expressive-weather)** and **[Expressive Booru](https://github.com/visiuun/expressive-booru)**.

## License

**[CC BY-NC 4.0](LICENSE)**: you're free to use, change, fork and share this project for anything **non-commercial**, as long as you **credit it** with "HDRify by visiuun" and a link to this repository, and say what you changed. Commercial use of any kind (selling it, paywalls, ads) is not allowed. The AI model weights are MIT licensed by their authors.

© 2026 visiuun
