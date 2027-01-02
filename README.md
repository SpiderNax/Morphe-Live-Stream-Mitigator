# Live Stream Latency Mitigator (Morphe Patch Source)

A standalone third-party [Morphe](https://morphe.software) patch source repository designed to be used **alongside** official [`MorpheApp/morphe-patches`](https://github.com/MorpheApp/morphe-patches) without modifying upstream.

## About

Adds a **Live Stream Latency Mitigator** patch for YouTube (targeting the latest stable recommended version `21.35.448` and compatible with upstream Morphe YouTube targets):

- **Smooth catch-up (not pause/resume):** Runs a lightweight ~1s loop during active live streams only (ignoring VODs and Shorts) and smoothly accelerates playback via ExoPlayer, returning to `1.0x` once caught up.
- **Defaults matching [`live-catch-up`](https://github.com/yudai-tiny-developer/live-catch-up) (`common.js`):**
  - Enabled by default: `true`
  - Catch-up playback rate: `1.25x` (configurable `1.05x–16.0x`, step `0.05x`)
  - Aggressive mode: `false` (when enabled, keeps catching up whenever buffer health allows)
  - Buffer health threshold: `3.0s`
  - Auto-adjust buffer health threshold: `true` (adapts dynamically to stream segment duration / latency class)
  - Optional skip-to-live when delay exceeds max: `false` (default max delay: `300s`)
- **Safety guards:** Respects manual playback speed overrides (`!= 1.0x`), paused/ended states, and backs off automatically on buffering/stalls or manual seeks.
- **Optional on-player HUD overlay:** Default `With player controls` (`Off` / `With player controls` / `Always`), showing live latency, buffer health, and effective playback speed.
- **Clean Morphe Settings integration:** Appears under **Morphe Settings → Video → Playback → Live stream latency mitigator** via Morphe's official Add-on API (`AddOnManager`, `AddOnApi`, `morphe_addon_prefs.xml`).

### How to use these patches

Click the button below, or manually add this repository URL to Morphe Manager alongside official `MorpheApp/morphe-patches`:

`https://github.com/SpiderNax/Morphe-Live-Stream-Mitigator`

<a href="https://morphe.software/add-source?github=SpiderNax/Morphe-Live-Stream-Mitigator">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## Patches list

<!-- PATCHES_START -->
> **[v1.3.2](https://github.com/SpiderNax/Morphe-Live-Stream-Mitigator/releases/tag/v1.3.2)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`main`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**YouTube**](PATCHES.md#youtube-comgoogleandroidyoutube) | 1 | `experimental 21.51.370`, `experimental 21.50.524`, `experimental 21.49.128`, `21.40.166`, `21.35.448`, `21.28.208`, `21.23.492`, `20.26.46` | [`com.google.android.youtube`](https://play.google.com/store/apps/details?id=com.google.android.youtube) |
<!-- PATCHES_END -->

## Building locally

1. Ensure JDK 21 and Android SDK (`ANDROID_HOME`) are available.
2. Run:
   ```bash
   ./gradlew :patches:buildAndroid
   ```
3. The built patch bundle (`.mpp`) is output to `patches/build/libs/patches-*.mpp`.
4. Apply it alongside official `MorpheApp/morphe-patches` in Morphe Manager or Morphe Desktop.

## Releasing via GitHub Actions

This repository uses the official Morphe semantic-release workflow (`.github/workflows/release.yml` + `.releaserc`):

- Develop on the `dev` branch using conventional commits (`feat:`, `fix:`, `chore:`).
- `feat:` / `fix:` commits on `dev` publish pre-releases; merging `dev` into `main` publishes a stable release with the `.mpp` bundle, updated `patches-bundle.json`, and `patches-list.json`.
- Optionally run `./gradlew generateSigningKey`, commit `morphe-signing.pub`, and set `MORPHE_SIGNING_KEY` in repository secrets to sign releases.

## License

Licensed under the [GNU General Public License v3.0](LICENSE). See [NOTICE](NOTICE) for additional terms.
