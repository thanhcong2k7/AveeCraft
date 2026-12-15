# AveeCraft & `avee-re` Studio Keyframing Mode — Engineering Plan

> **Status:** Planning document only (not yet implemented).  
> **Target Branch:** `feat/studio-keyframing` (keeping `main` 100% Avee Player `1.2.101` legacy-compatible).

---

## 1. Goals, Branch Strategy & Legacy Compatibility Contract

### 1.1 Why a Separate `Studio` Tab & Branch
Legacy Avee Player `1.2.101` templates are static-property scene graphs driven exclusively by audio reactivity (`MeasureDefs` / `MeasuredVar` / `MVariableFloat`). Adding timeline keyframing, cubic Bézier curves, layer In/Out trimming, and keyframed audio-reaction blending fundamentally changes how properties are evaluated over time.

To protect Avee's core promise of **backward compatibility with legacy `.viz` / `scene.json` templates**, the new capability is isolated into:
1. A dedicated development branch (`feat/studio-keyframing`), merged only after full PC + Android parity verification.
2. A dedicated **`Studio`** navigation tab (`AppPage.STUDIO`) alongside `Library`, `Visualizer`, and `Export` in `AveeCraft`.
3. A **one-way, irreversible conversion gate** (`Visualizer` → `Studio`).

### 1.2 Strict One-Way Conversion Rules (`Visualizer` → `Studio`)
- **Visualizer Mode (Legacy):**
  - Edits and exports plain `1.2.101`-compatible `CustomScene` JSON (`scene.json` / `.viz`).
  - Contains no `"studio"` block, no `"studioMode": true`, and no keyframe tracks.
  - Can be opened in legacy Avee Player `1.2.101` and older AveeCraft / `avee-re` builds without data loss.
- **Studio Mode (Professional):**
  - Flagged at the root of `CustomScene` JSON via `"schema": "avee-studio/1"` and `"studioMode": true`, plus a top-level `"studio"` timeline block and per-element stable `"_uid"` strings.
  - Saved as `.avstudio` (ZIP archive identical in structure to `.viz` with `scene.json` + local assets, plus Studio metadata) OR `.viz` with `"studioMode": true`.
- **Why Conversion Cannot Be Reverted:**
  - Once converted to Studio mode, an element's properties may hold multi-keyframe curves, cubic Bézier easing handles, layer `inMs`/`outMs` visibility windows, and blended keyframe + audio-reactive tracks. Flattening that back to a single frame loses temporal intent permanently.
  - **UX Safeguard:**
    - Opening a Visualizer template in the `Studio` tab (or clicking **"Convert to Studio Mode (Irreversible)"**) displays a clear modal dialog warning:
      > *"Converting to Studio Mode unlocks timeline keyframing, Bézier curves, and layer In/Out timing. Studio projects cannot be converted back to legacy Visualizer mode."*
    - **Default action:** **"Duplicate & Convert to Studio"** — clones the template into a new `[STUDIO]` entry in `~/.aveecraft/.library` (leaving the original legacy Visualizer template untouched) and writes an automatic pre-conversion backup snapshot.
    - **Secondary action:** **"Convert In-Place (Irreversible)"** — still saves an auto-backup `.viz.bak` before flipping `"studioMode": true`.
- **Visualizer Tab Guard:**
  - If the user attempts to load a Studio template while in the `Visualizer` tab, AveeCraft refuses silent downgrade and prompts: *"This is a Studio project. Switch to the Studio tab to edit it."*
  - Template Library (`TemplateLibraryStore` / `TemplatePickerPanel`) displays a `[STUDIO]` pill badge on Studio templates and auto-switches to the `Studio` tab when opened.

---

## 2. Canonical Studio Data Model & JSON Schema

### 2.1 Non-Intrusive Schema Extension
Legacy `CustomPropertiesList` enumerates properties by inspecting keys inside each element JSON object (skipping `"v"`, `"objType"`, `"ver"`, `"_name"`, `"_id"`, `"elements"`, and `"ih"`-typed hidden fields). To keep legacy element `onApplyCustomization` / `onReadCustomization` intact:
- Top-level timeline & track definitions live in `jsonRoot["studio"]` on `CustomScene` (never inside element `CustomPropertiesList` maps).
- Each Composition and Element carries a single stable UUID string `"_uid"` (ignored by `PropertyInspectorPanel.isHiddenKey` and `CustomPropertiesList.GetAllPropertiesGroupedSortedByOrder`, because `"_uid"` has no `"t"`/`"tag"` sub-object or is explicitly excluded in `isHiddenKey`).

### 2.2 Example Studio `scene.json` Payload
```json
{
  "schema": "avee-studio/1",
  "studioMode": true,
  "ver": "10",
  "objType": "Root",
  "studio": {
    "fps": 60,
    "durationMs": 180000,
    "workAreaStartMs": 0,
    "workAreaEndMs": 180000,
    "markers": [
      { "tMs": 12500, "label": "Drop 1", "color": -16724737 }
    ],
    "layers": {
      "el_9f2a1c": {
        "inMs": 0,
        "outMs": 64000,
        "locked": false,
        "solo": false,
        "mute": false
      }
    },
    "tracks": [
      {
        "id": "trk_01",
        "targetUid": "el_9f2a1c",
        "propKey": "position",
        "propKind": "f2",
        "enabled": true,
        "keyframes": [
          {
            "tMs": 0,
            "v": [0.5, 0.5],
            "interp": "BEZIER",
            "inTan": [0.25, 0.0],
            "outTan": [0.42, 0.0]
          },
          {
            "tMs": 2000,
            "v": [0.5, 0.35],
            "interp": "LINEAR"
          }
        ]
      },
      {
        "id": "trk_02",
        "targetUid": "el_9f2a1c",
        "propKey": "scale",
        "propKind": "mea",
        "enabled": true,
        "keyframes": [
          {
            "tMs": 0,
            "v": { "measure": "Beat", "base": [0.5, 0.5], "amount": [0.1, 0.1] },
            "interp": "BEZIER",
            "outTan": [0.42, 0.0],
            "inTan": [0.58, 1.0]
          },
          {
            "tMs": 4000,
            "v": { "measure": "Beat", "base": [0.85, 0.85], "amount": [0.35, 0.35] },
            "interp": "HOLD"
          }
        ]
      }
    ]
  },
  "compositions": [
    {
      "_uid": "cmp_0001",
      "elements": [
        {
          "_uid": "el_9f2a1c",
          "v": "Image",
          "position": { "v": "0.5 0.5", "t": "f2 -1.0 1.0", "o": 1, "tag": "0_general" }
        }
      ]
    }
  ]
}
```

### 2.3 Animatable Property Kinds & Evaluation Semantics
| Property Kind (`t`) | Stored Keyframe Value `v` | Interpolation Behavior |
|---|---|---|
| `f` | `double` | Scalar `lerp` / `bezierEval` |
| `i` | `int` | Interpolated in `double` and rounded (`Math.round`), or `HOLD` for enum/index properties (`blendMode`, `shape`, `sourceCompositionIndex`) |
| `b` / `pb` | `boolean` (`0`/`1`) | `HOLD` step function (switches at keyframe `tMs`) |
| `f2` | `[x, y]` | Component-wise `lerp` / `bezierEval` |
| `crgba` / `crgb` / `crgb_hl` / `crgba4f` / `crgb4f` | `[r, g, b, a]` (0..1) | Linear RGBA interpolation (converted back to ARGB int or float[4]) |
| `chsla4f` / `chsl4f` | `[h, s, l, a]` (0..1) | Shortest-arc hue `lerp` + S/L/A interpolation via `Utils.lerpHsla` |
| `mea` (`MeasuredVar`) / `mvarf` / `mvarf2` (`MVariableFloat`) | `{ "measure": String, "base": [x, y], "amount": [ax, ay] }` | Evaluates `base` and `amount` curves independently at `tMs`, swaps `measure` by `HOLD` from the active/left keyframe, and feeds the resulting `MeasuredVar` / `MVariableFloat` into the element so **audio reactivity + keyframing compose together cleanly**! |
| `txt` / `ptxt` | `String` | `HOLD` only (e.g., lyric / section title cues on `TextElement`) |

**Policy for Heavy GL-Rebuild Properties (`fontSize`, `typeFace`, `customImage`, `customVideo`, `MaskImage`):**
- In Studio v1, `fontSize`, `typeFace`, `customImage`, `customVideo`, and `MaskImage` are **excluded from continuous per-frame keyframing** (or restricted to `HOLD` on non-atlas-rebuilding properties) to avoid stalls from regenerating OpenGL textures/atlases every frame. `TextElement` visual sizing can be keyframed smoothly at 60 fps via `Element.scale` / `measureScale` without rebuilding `SpriteFont`.

### 2.4 Interpolation Modes & Cubic Bézier Solver
Each keyframe defines its **outgoing segment** (`interp`: `"HOLD"`, `"LINEAR"`, or `"BEZIER"`):
- `HOLD`: returns `k0.v` for all `t in [k0.tMs, k1.tMs)`.
- `LINEAR`: normalized `u = (t - k0.tMs) / (k1.tMs - k0.tMs)`, returns `lerp(k0.v, k1.v, u)`.
- `BEZIER`: normalized 2D cubic Bézier control points `P0=(0,0)`, `P1=(x1,y1)=outTan(k0)`, `P2=(x2,y2)=inTan(k1)`, `P3=(1,1)` with `x1, x2` clamped to `[0, 1]` for monotonicity.
  - Solve `B_x(s) = u` via 6 iterations of Newton-Raphson with bisection fallback (max error `< 1e-6`), then evaluate `y = B_y(s)`.
  - Presets: **Linear** `(0,0)-(1,1)`, **Ease In** `(0.42,0)-(1,1)`, **Ease Out** `(0,0)-(0.58,1)`, **Ease In-Out** `(0.42,0)-(0.58,1)`, **Snap/Expo** `(0.16,1)-(0.3,1)`.

---

## 3. Shared Deterministic Keyframe Evaluation Engine (`com.daaw.avee.comp.Visualizer.Studio`)

To guarantee **frame-for-frame identical rendering** on Desktop (`AveeCraft`), Headless Render Server (`--server`), and Android (`avee-re-headless.apk` + `avee-re-degoogled.apk`), the runtime engine must live in a **pure Java 8, zero-third-party-UI-dependency package** (`com.daaw.avee.comp.Visualizer.Studio`), compiled identically on both platforms:
- `StudioProjectData.java`: POJO model + JSON parser/serializer (using `org.json.*`, already available on both Android and AveeCraft).
- `StudioKeyframeTrack.java`: Sorted keyframes, `HOLD`/`LINEAR`/`BEZIER` solver, typed evaluators (`evalFloat`, `evalVec2`, `evalColor4f`, `evalMeasuredVar`, `evalString`).
- `StudioTimelineEvaluator.java`: Compiles a `StudioProjectData` + live `RootElement` element tree **once** when a scene loads or edits occur into a flat array of `BoundTrack(Element target, String propKey, PropKind kind, StudioKeyframeTrack track)` + `BoundLayerTiming(Element target, long inMs, long outMs, boolean mute, boolean solo)`.
  - **Zero JSON parsing and zero heap allocations during `onRender`** — `evaluateFrame(long timeUs)` performs O(log K) binary search per track (with cached segment hint for O(1) sequential playback/export!).
  - **Visibility & Solo/Mute**: before `Element.onRender`, `StudioTimelineEvaluator` sets effective visibility from `inMs <= timeMs < outMs`, `!mute`, and `anySolo ? solo : true` without mutating the user's base `visible` checkbox in saved JSON.
  - **Base-Value Snapshot**: stores original static property values when first bound so removing all keyframes from a property restores its pre-keyframe static value cleanly.

### 3.1 Exact Time Synchronization Across All Execution Modes
| Mode | Time Source (`timeUs`) |
|---|---|
| **AveeCraft Live Preview (Playing)** | `DesktopAudioEngine.getPositionMs() * 1000L` (audio clock) |
| **AveeCraft Live Preview (Paused / Scrubbing)** | Playhead scrub cursor `studioPlayheadUs` (synced with `audioEngine.seekToMs(...)`) |
| **AveeCraft Offline Export (`ExportWorker`)** | Exact deterministic frame timestamp `startUs + frameIndex * (1_000_000L / fps)` (matches `v1.2.101.4` exact stepping!) |
| **AveeCraft Headless `--server`** | Same `ExportWorker` / `StudioTimelineEvaluator` loop |
| **Android Live Playback** | `MediaPlaybackService` / `VisualizerViewCore` playback position (`positionMs * 1000L`) |
| **Android Offline / Headless Export** | `VisualizerExporterDesign` / `HeadlessExportRunner` deterministic frame clock |

---

## 4. AveeCraft Desktop UI — `Studio` Tab Design

### 4.1 Workspace Navigation & Conversion Flow
- Add `AppPage.STUDIO` to the left navigation sidebar in `AveeEditorApp.java`: `Library` | `Visualizer` | `Studio` | `Export`.
- When switching from `Visualizer` to `Studio` with a legacy scene loaded:
  - Present the one-way conversion modal (**"Duplicate & Convert to Studio"** [Recommended] / **"Convert In-Place"** / **"Cancel"**).
  - Auto-assign `_uid` to every Composition and Element, copy `activePage` to `AppPage.STUDIO`, and persist to `TemplateLibraryStore`.

### 4.2 Studio Dockable Layout
1. **Top Transport & Timecode Bar:** Play/Pause, Step Frame `-1f` / `+1f`, Jump to Prev/Next Keyframe (`◀◆` / `◆▶`), `MM:SS.mmm` + Frame `#` editable timecode, FPS selector (`24`/`30`/`60`/`120`), Duration input, **Auto-Key (`● REC`)** toggle, **Undo / Redo** buttons (`Ctrl+Z` / `Ctrl+Y`).
2. **Center Live Preview:** Reuses the existing GL FBO viewport (`previewFbo`), with optional **Playhead / In-Out Range** HUD overlay.
3. **Left Dock — Studio Scene Hierarchy:**
   - Displays Composition → Element tree with per-layer **In/Out bar indicator**, **Mute (`M`)**, **Solo (`S`)**, **Lock (`L`)**, and **"Set In/Out to Playhead"** (`[` / `]`) context actions.
   - Drag-and-drop reordering preserves each element's `_uid` so all keyframe tracks remain attached!
4. **Right Dock — Studio Property Inspector (`PropertyInspectorPanel` Studio mode):**
   - Next to every animatable property row: a **Keyframe Diamond Toggle (`◆`)** + `<` `>` keyframe navigation arrows.
   - Cyan/Amber filled diamond when playhead sits on a keyframe; outline diamond when track has keyframes elsewhere; hollow gray when unkeyframed.
   - Editing an already-keyframed property while playhead is between keyframes either updates the keyframe if **Auto-Key** is ON (creating a new keyframe at `tMs`) or temporarily previews/nudges with a subtle `"Auto-Key off"` indicator.
5. **Bottom Full-Width Dock — Timeline Panel (`StudioTimelinePanel.java`, custom `ImDrawList` widget):**
   - **Time Ruler:** Zoomable (`Ctrl+Wheel`) & pannable (middle-drag / scrollbar), snap-to-frame / snap-to-marker / snap-to-keyframe, draggable playhead needle, Work Area In/Out handles.
   - **Master Audio Waveform Track:** Downsampled peak envelope cached from `DesktopAudioEngine` (or `ffmpeg` pre-scan for offline tracks) rendered directly behind the timeline ruler for beat-accurate keyframe placement!
   - **Layer Bars & Dope Sheet:** Expandable layer rows showing `[In ==== Out]` trim bars (draggable ends + draggable body slip) and sub-rows for each animated property with clickable/draggable diamond keyframes (`Delete`, `Ctrl+C`/`Ctrl+V` multi-select marquee, right-click easing menu).
   - **Graph Editor Sub-Mode:** Toggle between **Dope Sheet** and **Value/Speed Curve Graph** for the selected track, with interactive cubic Bézier handle dragging (`inTan` / `outTan`).

### 4.3 Undo/Redo, Export, Headless Server & MCP Integration
- **Undo/Redo Stack (`StudioCommandHistory`):** Command pattern covering keyframe add/move/delete/easing edits, layer In/Out trims, and property changes (`Ctrl+Z` / `Ctrl+Shift+Z`, depth 100).
- **Export Tab & `--server`:** `ExportWorker` and `AveeHeadlessServer` automatically detect `scene.isStudioMode()` and step `StudioTimelineEvaluator.evaluateFrame(tUs)` per frame; Export tab defaults `End Time` to `max(audioDuration, studio.durationMs)`.
- **MCP (`AveeSceneService` & `McpStdioServer`):** Add MCP tools `studio_convert`, `studio_add_keyframe`, `studio_remove_keyframe`, `studio_set_layer_timing`, `studio_seek` so AI workflows can author keyframed animations directly.

---

## 5. Android (`avee-re`) Implementation Architecture

### 5.1 Shared Pure Java 8 Engine Parity (Phase A — Mandatory for Both APKs)
Both `avee-re-headless.apk` (built by `build_apk.py`) and `avee-re-degoogled.apk` (built by `build_degoogled_apk.py`) must render Studio scenes identically to `AveeCraft`:
1. Compile the shared pure-Java `com.daaw.avee.comp.Visualizer.Studio.*` classes into `classes3.dex` (`build_apk.py`) and `classes.dex` (`build_degoogled_apk.py` via `compile_video_and_bridge_to_smali`).
2. Hook `StudioTimelineEvaluator` into `RendererCore` / `RootElement`:
   - On `setThemeElements(CustomScene)` / `setThemeCustomizationData(CustomScene)`: if `scene.isStudioMode()`, compile `StudioTimelineEvaluator`.
   - On every rendered frame in `onDrawFrame` / `VisualizerExporterDesign` / `HeadlessExportRunner`: compute `currentTimeUs` (live track position in ms × 1000 during playback, or exact `frameIdx * 1_000_000L / fps` during export) and invoke `evaluator.evaluateFrame(currentTimeUs)` BEFORE traversing `RootElement.onRender(...)`.
3. **Android Legacy Dialog Protection (`CustomizeVisDialog` / `CustomizeVisView0`):**
   - Show `[STUDIO]` badge on Studio presets in the preset drawer.
   - Add a **"Convert to Studio (Irreversible)"** action in the preset overflow menu (creating a duplicate Studio template).
   - When inspecting a Studio template in legacy `CustomizeVisDialog`, display a banner noting keyframed properties are controlled by Studio timeline (or lock keyframed fields from accidentally overwriting tracks).

### 5.2 Native Android Studio Editor UI (Phase B)
Build a dedicated pure-Java Android activity (`StudioEditorActivity`, launched from `MainActivity` when editing a `[STUDIO]` template or tapping the Studio mode tab):
- **Top Half:** Live `VisualizerViewCore` `GLSurfaceView` preview + compact transport bar (Play/Pause, Timecode, Frame step, Auto-Key `●`, Export button).
- **Bottom Half (Custom Touch `StudioTimelineView extends View`):**
  - Renders time ruler, audio peak waveform, layer In/Out bars, and property diamond keyframes using Android `Canvas`.
  - **Touch gestures:** 1-finger scrub on ruler, 1-finger drag on keyframe/In-Out handle (with haptic snap feedback), 2-finger horizontal pinch-to-zoom (`ScaleGestureDetector`), tap diamond / `+◆` button to insert/delete keyframe, tap segment to open an **Easing Bottom Sheet** (Hold / Linear / Ease In / Ease Out / Ease In-Out / Custom Bézier).
  - Reuse `CustomizeVisView1` property controls in a collapsible bottom/side sheet with a `◆` keyframe toggle button beside each animatable property.

---

## 6. Phased Delivery Roadmap, Risks & Verification Plan

### 6.1 Milestones
- **Phase 1 — Shared Core Engine & Schema (`AveeCraft` + `avee-re`):**
  - `StudioProjectData`, `StudioKeyframeTrack` (Bézier solver), `StudioTimelineEvaluator` (flat bindings + zero-GC `evaluateFrame`), `_uid` preservation on reorder/duplicate, one-way conversion helper, `EditorVerifier` unit/render tests for determinism.
- **Phase 2 — AveeCraft `Studio` Tab & Dope Sheet:**
  - `AppPage.STUDIO`, conversion modal, Transport bar, `PropertyInspectorPanel` keyframe diamonds & Auto-Key, `StudioTimelinePanel` (ruler, waveform, layer In/Out, dope sheet, multi-select, Undo/Redo).
- **Phase 3 — AveeCraft Graph Editor, Export, Headless Server & MCP:**
  - Interactive cubic Bézier Graph Editor, `ExportWorker` + `AveeHeadlessServer` + `AveeSceneService` MCP Studio integration.
- **Phase 4 — Android Engine Parity (`avee-re-headless` & `avee-re-degoogled`):**
  - Hook shared `Studio` package into Android `RendererCore` + `VisualizerExporterDesign` + `HeadlessExportRunner`, Studio badges, legacy dialog guard, and one-way convert trigger.
- **Phase 5 — Android Native `StudioEditorActivity` Touch UI:**
  - `StudioTimelineView` (`Canvas` + pinch-zoom + touch scrubbing + easing bottom sheet) and property keyframe toggles.

### 6.2 Key Technical Risks & Mitigations
1. **GL Resource Rebuild Stalls During Scrubbing/Playback:**
   - *Risk:* Keyframing properties that call `markNeedReCreateGLResources()` (e.g. `SpriteFont` rebuild on `fontSize`) would cause massive frame drops.
   - *Mitigation:* Disallow continuous interpolation on GL-rebuild properties in Studio v1; animate size/opacity/position/color/rotation via GPU transform/uniform properties (`scale`, `position`, `rot`, `color`, `measureScale`, blur radius, split offset).
2. **Layer Reordering or Cross-Composition Moving Breaking Keyframe Links:**
   - *Risk:* Index-based addressing (`comp[0].elem[2]`) breaks as soon as layers are reordered.
   - *Mitigation:* Require stable `"_uid"` on every Composition and Element, and bind all tracks by `targetUid` + `propKey`.
3. **Audio Reactivity vs. Keyframe Precedence:**
   - *Risk:* Overwriting `MeasuredVar` / `MVariableFloat` kills audio-reactive motion.
   - *Mitigation:* Keyframe tracks for `mea` / `mvarf` / `mvarf2` animate `{ base, amount }` independently while keeping audio `measure` active, so audio pulses scale smoothly over time.
4. **Android OOM / GC Jank During Playback:**
   - *Risk:* Allocating `JSONObject` / `float[]` arrays per frame on mobile causes GC stutters.
   - *Mitigation:* `StudioTimelineEvaluator` pre-allocates reusable scratch buffers (`float[4]` / `Vec2f` / `MeasuredVar`) once at compile time and performs zero allocations in `evaluateFrame(timeUs)`.

### 6.3 Cross-Platform Verification Criteria
1. **Engine Determinism Tests (`EditorVerifier`):**
   - Verify cubic Bézier solver accuracy against analytical test points (`Linear`, `EaseInOut`, `Hold`, `CHSLA` hue wraparound, `MeasuredVar` base+amount blending).
   - Verify scrubbing backwards/forwards and jumping directly to `t = 2500 ms` produces bit-identical pixel output.
   - Verify Visualizer → Studio one-way conversion preserves legacy render on frame 0 and blocks loading Studio files in Visualizer mode.
2. **PC vs. Android Render Parity:**
   - Render a multi-layer Studio project (keyframed position, rotation, color, layer In/Out trim, and audio-reactive scale) at fixed timestamps `0ms`, `1500ms`, `3000ms` via `AveeCraft --server` and via `avee-re-headless.apk` / `avee-re-degoogled.apk` headless export; verify matching keyframe states and frame output.
