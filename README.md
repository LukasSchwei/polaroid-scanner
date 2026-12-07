# Polaroid Scanner (Android)

Native Android (Kotlin) app for scanning physical Polaroid instant photos with automatic corner & edge-bow detection, 8-point curved dewarping, high-resolution capture, and saving directly into the official Polaroid folder.

## Features

- **Automatic Polaroid Detection**: Detects both the 4 outer corners and bowed/curled edge midpoints automatically.
- **8-Point Curved Dewarping (Projective Coons Patch)**: 4 corner handles + 4 mid-edge bow handles with a live 4×4 curvature grid, 2.5× magnifying loupe, and 2-finger pinch-to-zoom.
- **High-Resolution Camera2 Capture**: Uses the best rear camera sensor, attempts ultra-high-resolution / Samsung vendor 50MP streams with automatic fallback, pinch-to-zoom + `1× / 1.5× / 2× / 3×` presets, tap-to-focus, torch, gallery import, and a 1-tap `50MP Cam` system-camera shortcut.
- **Polaroid Format Presets**: Classic (`88:107`), Go (`54:67`), Square (`1:1`), and Auto.
- **Klarheit+**: Optional gentle contrast & luminance enhancement blended 55% with the original scan to remove scan haze while preserving analog Polaroid tones.
- **Direct Polaroid Folder Storage**: Auto-detects existing Polaroid directories (`Pictures/PolaroidOriginals`, `Pictures/Polaroid`, `DCIM/Polaroid`, `Pictures/Polaroid Originals`) and saves 96%-quality JPEGs via `MediaStore`.

## Build

```bash
gradle testDebugUnitTest assembleDebug
```
