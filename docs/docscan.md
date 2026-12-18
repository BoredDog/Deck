# Document-corner model (Android scanner)

A small neural network that finds a paper document in a camera frame and returns its 4 corners.
It is trained on the home server by `ml/docscan/` (see its README). The output file is
`doc_corners_fp16.tflite`, about 5–7 MB, and runs with LiteRT (TensorFlow Lite) from Google Play services
on the GPU delegate.

**Check this against the real file.** `out/model_card.md`, written by the export, prints the exact tensor
shapes of the file you got. If it differs from this page, the model card is right.

## Model

- Ultralytics YOLO26n-pose (nano), fine-tuned. One class, `document`. 4 keypoints = page corners.
- Square input, **320 × 320** by default. If the training run picked 384, the model card says so; the size
  can also be read from the input tensor shape.
- End-to-end (NMS-free): the model does its own candidate selection. The phone does **not** run NMS.

## Input

| | |
|---|---|
| Shape | `[1, 3, 320, 320]` float32: **NCHW**, planar (all R values, then all G, then all B) |
| Colour | RGB (not BGR) |
| Values | pixel / 255, so 0.0–1.0. No mean/std normalisation |
| Resize | **letterbox**: scale = 320 / max(w, h); resize the frame to (round(w·scale), round(h·scale)); centre it in a 320×320 canvas filled with grey 114/255 (0.447) |

Keep `scale`, `padLeft = round((320 − newW) / 2 − 0.1)` and `padTop = round((320 − newH) / 2 − 0.1)` to map
results back. Rotate the camera image upright (sensor rotation) **before** letterboxing, so "top" in the
model means top of the screen.

The file was exported from PyTorch with litert-torch, which keeps the NCHW layout. If the model card ever
shows `[1, 320, 320, 3]`, feed interleaved RGB instead.

## Output

`[1, 10, 18]` float32: up to 10 candidates. Each row:

| index | meaning |
|---|---|
| 0–3 | box x1, y1, x2, y2 (input pixels) |
| 4 | score, 0–1 |
| 5 | class id (always 0) |
| 6, 7, 8 | **TL** x, y, visibility |
| 9, 10, 11 | **TR** x, y, visibility |
| 12, 13, 14 | **BR** x, y, visibility |
| 15, 16, 17 | **BL** x, y, visibility |

- Coordinates are in **input pixels** (0–320), not normalised.
- Rows are sorted by score, but take the row with the highest score anyway. Rows past the real detections
  have low scores.
- Visibility (0–1) means "this corner is inside the frame". Below about 0.5, the corner is probably outside
  the picture and its x, y is only a guess at the edge.

Map a point back to the camera frame: `xFrame = (x − padLeft) / scale`, `yFrame = (y − padTop) / scale`.

### INT8 file (optional, `doc_corners_int8.tflite`)

Exported only if INT8 calibration worked. Its output is different: `[1, 17, N]` (N = 2100 at 320), raw
and not end-to-end. Rows: cx, cy, w, h, score, then (x, y, vis) × 4, with coordinates **normalised 0–1** of
the input (multiply by 320). Take the column with the highest score (only one document, so no NMS). Prefer
the FP16 file on the GPU delegate; use INT8 only for a CPU fallback.

## Corner order

TL, TR, BR, BL **as seen in the image**, not as written on the page. The order is geometric: sort the 4
points clockwise on screen (y grows downward) around their centre, then start at the point with the smallest
x + y. A page rotated near 45° can swap which corner is called "TL" from one frame to the next. That is why
the phone re-orders (below).

```kotlin
fun orderCorners(p: List<PointF>): List<PointF> {
    val cx = p.sumOf { it.x.toDouble() } / 4; val cy = p.sumOf { it.y.toDouble() } / 4
    val cw = p.sortedBy { atan2(it.y - cy, it.x - cx) }        // clockwise on screen
    val s = cw.indices.minBy { cw[it].x + cw[it].y }
    return List(4) { cw[(s + it) % 4] }
}
```

## Post-processing on the phone

1. **Pick the best row**: highest score. Treat it as a document only if score ≥ **0.5**. Use hysteresis
   to stop the outline flickering: show the outline when score ≥ 0.5, hide it when score < 0.35.
2. **Map back and re-order**: undo the letterbox, then run `orderCorners`.
3. **Sanity checks**: drop the detection if the quad is not convex, or its area is under about 5% of the
   frame. If any corner visibility is < 0.5, show "move back, the page is cut off" and don't auto-capture.
4. **Temporal smoothing**: before smoothing, match the new corners to the previous ones. Try the 4 cyclic
   shifts of the new list and keep the one with the smallest total distance, so a TL/TR swap near 45°
   doesn't make the outline spin. Then smooth each coordinate, for example with an exponential moving average
   (`s = s + α·(new − s)`, α ≈ 0.5), or a One-Euro filter for less lag when the phone moves. Reset when the
   document is lost for more than about 300 ms.
5. **Auto-capture (optional)**: capture when every corner moved less than about 1% of the frame diagonal
   over the last ~0.5 s and score ≥ 0.6.
6. **Crop**: at capture, run the model once on the full-resolution still (or scale the preview corners up),
   then perspective-warp the quad to a rectangle. Corners are about ±2% of the diagonal accurate, so a 5–10 px
   edge refinement on the full-resolution image is a cheap extra if crops look loose.

## Runtime

- LiteRT from Google Play services (`play-services-tflite-java` + `play-services-tflite-gpu`), GPU
  delegate. The FP16 weights are meant for the GPU; fall back to CPU (XNNPACK, 2–4 threads) if the GPU
  delegate isn't available.
- About 2.7 GFLOPs per frame at 320. Run it on the analysis stream (for example 640×480), not full
  resolution, and drop frames while one is in flight.

## How it was checked

`ml/docscan/train.py` decodes the exported `.tflite` with exactly these steps (`tflite_predictor`) and
reports corner error and success rate (all 4 corners within 2% of the image diagonal) in
`out/metrics.json`. `val` is synthetic; `val_real` is real phone photos (SmartDoc 2015 and/or your own).
Trust `val_real` more.
