#!/usr/bin/env python3
"""Train the YOLO26n-pose document-corner model, measure it, export LiteRT (.tflite) files.

Writes:
  out/doc_corners_fp16.tflite   FP16 weights, end-to-end (NMS-free) output  <- ship this
  out/doc_corners_fp32.tflite   same graph, FP32 weights (fallback)
  out/doc_corners_int8.tflite   optional (--int8): INT8, raw (not end-to-end) output
  out/metrics.json, out/model_card.md

Stops cleanly (exit code 3, resumable) if the GPU reaches 85 C or a UPS reports it is on battery.
Re-running resumes from the last finished epoch.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from make_dataset import order_corners  # noqa: E402  same corner order as the labels

BASE_WEIGHTS = "yolo26n-pose.pt"
STOP_C = 85


# ---------------------------------------------------------------- safety watchdog

def gpu_temp():
    r = subprocess.run(["nvidia-smi", "--query-gpu=temperature.gpu", "--format=csv,noheader,nounits"],
                       capture_output=True, text=True, timeout=20)
    return max(int(x) for x in r.stdout.split())


def on_battery():
    """True if a UPS tool reports battery power (apcupsd or NUT). False if none is installed."""
    try:
        if shutil.which("apcaccess"):
            r = subprocess.run(["apcaccess", "-u", "-p", "STATUS"], capture_output=True, text=True, timeout=10)
            if "ONBATT" in r.stdout:
                return True
        if shutil.which("upsc"):
            for ups in subprocess.run(["upsc", "-l"], capture_output=True, text=True, timeout=10).stdout.split():
                st = subprocess.run(["upsc", ups, "ups.status"], capture_output=True, text=True, timeout=10).stdout.split()
                if "OB" in st:
                    return True
    except Exception:
        pass
    return False


class Guard(threading.Thread):
    """Polls GPU temperature and UPS state every 10 s; the training callbacks read .reason."""

    def __init__(self):
        super().__init__(daemon=True)
        self.reason = None

    def run(self):
        while self.reason is None:
            try:
                t = gpu_temp()
                if t >= STOP_C:
                    self.reason = f"GPU temperature {t} C >= {STOP_C} C"
            except Exception as e:
                print(f"[guard] could not read GPU temperature: {e}", flush=True)
            if on_battery():
                self.reason = "UPS reports the server is on battery"
            time.sleep(10)


class GuardStop(Exception):
    pass


# ---------------------------------------------------------------- evaluation

def letterbox(rgb, s):
    """Same as Ultralytics LetterBox(center=True), pad 114. Returns image, scale, (left, top)."""
    h, w = rgb.shape[:2]
    r = min(s / h, s / w)
    nw, nh = round(w * r), round(h * r)
    left, top = round((s - nw) / 2 - 0.1), round((s - nh) / 2 - 0.1)
    out = np.full((s, s, 3), 114, np.uint8)
    out[top:top + nh, left:left + nw] = cv2.resize(rgb, (nw, nh), interpolation=cv2.INTER_LINEAR)
    return out, r, (left, top)


def tflite_predictor(path, s):
    """Reference decoder for the exported model, the same steps the phone takes (docs/docscan.md)."""
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(model_path=str(path))
    it.allocate_tensors()
    inp, out = it.get_input_details()[0], it.get_output_details()[0]
    nchw = inp["shape"][1] == 3

    def predict(bgr):
        img, r, (left, top) = letterbox(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB), s)
        x = img.astype(np.float32)[None] / 255.0
        it.set_tensor(inp["index"], x.transpose(0, 3, 1, 2).copy() if nchw else x)
        it.invoke()
        y = it.get_tensor(out["index"])[0]
        if y.shape[-1] == 18:  # end-to-end: (300, 18) = x1 y1 x2 y2 score class (kx ky kv)*4, input pixels
            row = y[int(np.argmax(y[:, 4]))]
            conf, kp = float(row[4]), row[6:].reshape(4, 3)[:, :2]
        else:  # raw (int8 export): (17, N) = cx cy w h score (kx ky kv)*4, coordinates normalised 0-1
            i = int(np.argmax(y[4]))
            conf, kp = float(y[4, i]), y[5:, i].reshape(4, 3)[:, :2] * s
        return conf, (kp - [left, top]) / r

    return predict, {"input": {"shape": [int(v) for v in inp["shape"]], "dtype": str(np.dtype(inp["dtype"]))},
                     "output": {"shape": [int(v) for v in out["shape"]], "dtype": str(np.dtype(out["dtype"]))}}


def pt_predictor(model, s):
    def predict(bgr):
        r = model.predict(bgr, imgsz=s, conf=0.01, max_det=5, verbose=False)[0]
        if len(r.boxes) == 0:
            return 0.0, None
        i = int(r.boxes.conf.argmax())
        return float(r.boxes.conf[i]), r.keypoints.xy[i].cpu().numpy()
    return predict


def evaluate(predict, root, split, limit=None, thr=0.5):
    """Corner error (px and % of image diagonal) and success rate (all 4 corners within 2% of the diagonal)."""
    labels = sorted((Path(root) / "labels" / split).glob("*.txt"))[:limit]
    errs, errs_pct, errs_doc, ok, full, neg, fp, det, pos = [], [], [], 0, 0, 0, 0, 0, 0
    for f in labels:
        im = cv2.imread(str(Path(root) / "images" / split / (f.stem + ".jpg")))
        H, W = im.shape[:2]
        diag = float(np.hypot(W, H))
        conf, kp = predict(im)
        line = f.read_text().split()
        if not line:
            neg += 1
            fp += conf >= thr
            continue
        pos += 1
        v = np.array(line[5:], float).reshape(4, 3)
        gt, vis = v[:, :2] * [W, H], v[:, 2] > 0
        if conf < thr or kp is None:
            full += vis.all()
            continue
        det += 1
        e = np.linalg.norm(order_corners(kp) - gt, axis=1)[vis]
        errs += list(e)
        errs_pct += list(e / diag * 100)
        if vis.all():
            full += 1
            doc_diag = float(np.hypot(*(gt.max(0) - gt.min(0))))
            errs_doc += list(e / doc_diag * 100)
            ok += e.max() <= 0.02 * diag
    e = np.array(errs) if errs else np.array([np.nan])
    p = np.array(errs_pct) if errs_pct else np.array([np.nan])
    return {
        "images": len(labels), "documents": pos, "negatives": neg, "conf_threshold": thr,
        "detection_rate": round(det / max(pos, 1), 4),
        "false_positive_rate": round(fp / max(neg, 1), 4) if neg else None,
        "corner_error_px": {"mean": round(float(np.nanmean(e)), 2), "median": round(float(np.nanmedian(e)), 2),
                            "p90": round(float(np.nanpercentile(e, 90)), 2)},
        "corner_error_pct_image_diag": {"mean": round(float(np.nanmean(p)), 3), "median": round(float(np.nanmedian(p)), 3)},
        "corner_error_pct_doc_diag_median": round(float(np.median(errs_doc)), 3) if errs_doc else None,
        "success_rate_2pct": round(float(ok / max(full, 1)), 4),
    }


# ---------------------------------------------------------------- training

def train(args, s, guard):
    from ultralytics import YOLO
    import torch
    run = Path(args.project).resolve() / f"doc{s}"
    last = run / "weights" / "last.pt"
    if (run / "DONE").exists():
        print(f"[train] {s}px already trained: {run}")
        return run
    if last.exists() and torch.load(last, map_location="cpu", weights_only=False).get("epoch", -1) != -1:
        print(f"[train] resuming {last}")
        model, kw = YOLO(str(last)), {"resume": True}
    else:
        model = YOLO(BASE_WEIGHTS)
        kw = dict(data=args.data, imgsz=s, epochs=args.epochs, patience=15, batch=args.batch, workers=args.workers,
                  project=str(run.parent), name=run.name, exist_ok=True, cos_lr=True, close_mosaic=15, mosaic=0.5,
                  fliplr=0.0, flipud=0.0, degrees=0.0, shear=0.0, perspective=0.0,  # labels are geometric: no flips/rotations
                  scale=0.3, translate=0.1, hsv_s=0.5, seed=0, deterministic=False, plots=True)

    def check(trainer):
        if guard.reason:
            raise GuardStop(guard.reason)
    model.add_callback("on_train_batch_end", check)
    model.add_callback("on_fit_epoch_end", check)
    model.train(**kw)
    (run / "DONE").touch()
    return run


def export(best, s, data, out, int8):
    from ultralytics import YOLO
    files = {}
    fp32 = Path(YOLO(str(best)).export(format="litert", imgsz=s, nms=False, max_det=10))  # nms=False: end-to-end head
    files["fp32"] = out / "doc_corners_fp32.tflite"
    shutil.copy(fp32, files["fp32"])
    try:  # FP16 weights (float casting); the GPU delegate computes in FP16 either way
        from litert_quantizer import qtyping, quantizer
        qt = quantizer.Quantizer(str(files["fp32"]))
        cfg = qtyping.OpQuantizationConfig(
            weight_tensor_config=qtyping.TensorQuantizationConfig(num_bits=16, dtype=qtyping.TensorDataType.FLOAT),
            compute_precision=qtyping.ComputePrecision.FLOAT)
        for op in (qtyping.TFLOperationName.CONV_2D, qtyping.TFLOperationName.DEPTHWISE_CONV_2D,
                   qtyping.TFLOperationName.FULLY_CONNECTED):
            qt.update_quantization_recipe(regex=".*", algorithm_key=quantizer.AlgorithmName.FLOAT_CASTING,
                                          operation_name=op, op_config=cfg)
        files["fp16"] = out / "doc_corners_fp16.tflite"
        qt.quantize().export_model(str(files["fp16"]), overwrite=True)
    except Exception as e:
        print(f"[export] FP16 conversion failed ({e}); use doc_corners_fp32.tflite", flush=True)
    if int8:
        try:
            q = Path(YOLO(str(best)).export(format="litert", imgsz=s, quantize=8, data=data, fraction=0.25))
            files["int8"] = out / "doc_corners_int8.tflite"
            shutil.copy(q, files["int8"])
        except Exception as e:
            print(f"[export] INT8 export failed ({e}); skipping", flush=True)
    return files


MODEL_CARD = """# Deck document-corner detector

- Base: Ultralytics `{base}` (YOLO26 nano pose), fine-tuned on synthetic documents ({data_note}).
- Class: `document` (one). Keypoints: 4 page corners, order **TL, TR, BR, BL** (geometric: clockwise on screen,
  starting at the corner with the smallest x+y).
- Licence: weights derived from Ultralytics YOLO26 (AGPL-3.0, or an Ultralytics Enterprise licence).

## Files
{files}

## Input
`{inp_shape}` {inp_dtype}, **{layout}**, RGB, values 0..1 (pixel / 255). Letterbox the camera frame: scale the long
side to {s}, keep the aspect ratio, centre it, pad with grey 114/255.

## Output (`doc_corners_fp16.tflite` / `fp32`)
`{out_shape}` {out_dtype}. End-to-end (NMS-free): up to {n} candidates, sorted by score (take the max anyway).
Each row = 18 floats in **input-pixel** coordinates (0..{s}):

| index | meaning |
|---|---|
| 0-3 | box x1, y1, x2, y2 |
| 4 | score 0..1 |
| 5 | class id (always 0) |
| 6,7,8 | TL x, y, visibility (0..1, "corner is inside the frame") |
| 9,10,11 | TR x, y, vis |
| 12,13,14 | BR x, y, vis |
| 15,16,17 | BL x, y, vis |

Undo the letterbox: `x_frame = (x - padLeft) / scale`, `y_frame = (y - padTop) / scale`.
{int8_note}
## Measured (synthetic val, real-photo val_real, conf >= 0.5)
```
{metrics}
```
Success = all 4 corners within 2% of the image diagonal. Error in pixels at 640 px long edge.
"""


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", default="data/data.yaml")
    ap.add_argument("--imgsz", type=int, default=320)
    ap.add_argument("--try-384", action="store_true", help="also train at 384 and keep it if clearly better")
    ap.add_argument("--epochs", type=int, default=80)
    ap.add_argument("--batch", type=int, default=64)
    ap.add_argument("--workers", type=int, default=4)
    ap.add_argument("--project", default="runs")
    ap.add_argument("--out", default="out")
    ap.add_argument("--int8", action="store_true", help="also export an INT8 model (raw output, see model card)")
    a = ap.parse_args()
    a.workers = min(a.workers, 4)
    out = Path(a.out).resolve(); out.mkdir(parents=True, exist_ok=True)
    root = Path(a.data).resolve().parent
    has_real = (root / "labels" / "val_real").exists() and any((root / "labels" / "val_real").iterdir())

    import torch
    assert torch.cuda.is_available(), "PyTorch sees no CUDA GPU"
    cap = torch.cuda.get_device_capability(0)
    if f"sm_{cap[0]}{cap[1]}" not in torch.cuda.get_arch_list():
        sys.exit(f"This PyTorch build has no kernels for sm_{cap[0]}{cap[1]} ({torch.cuda.get_arch_list()})")
    print(f"[train] {torch.cuda.get_device_name(0)}, torch {torch.__version__}", flush=True)

    guard = Guard(); guard.start()
    sizes = [a.imgsz] + ([384] if a.try_384 and a.imgsz != 384 else [])
    from ultralytics import YOLO
    results = {}
    try:
        for s in sizes:
            run = train(a, s, guard)
            model = YOLO(str(run / "weights" / "best.pt"))
            m = {"val": evaluate(pt_predictor(model, s), root, "val")}
            if has_real:
                m["val_real"] = evaluate(pt_predictor(model, s), root, "val_real")
            results[s] = {"run": str(run), "pt": m}
            print(f"[eval] {s}px: {json.dumps(m)}", flush=True)
    except GuardStop as e:
        (out / "STOPPED").write_text(f"{time.ctime()}: {e}\n")
        print(f"\n[guard] STOPPED: {e}. Progress is saved; run the script again later to resume.", flush=True)
        sys.exit(3)

    key = "val_real" if has_real else "val"
    s = sizes[0]
    if len(sizes) > 1 and results[384]["pt"][key]["success_rate_2pct"] >= results[s]["pt"][key]["success_rate_2pct"] + 0.02:
        s = 384  # only worth ~45% more phone compute if clearly better
    best = Path(results[s]["run"]) / "weights" / "best.pt"
    files = export(best, s, a.data, out, a.int8)

    shapes, tfl = {}, {}
    for k, f in list(files.items()):  # check the exported files with the same decoding the phone uses
        try:
            pred, shapes[k] = tflite_predictor(f, s)
            tfl[k] = {"val": evaluate(pred, root, "val", limit=500)}
            if has_real:
                tfl[k]["val_real"] = evaluate(pred, root, "val_real")
        except Exception as e:
            if k == "fp32":
                raise
            print(f"[export] {f.name} does not run ({e}); removed", flush=True)
            f.unlink(); files.pop(k); shapes.pop(k, None)
    metrics = {"chosen_imgsz": s, "base_weights": BASE_WEIGHTS, "sizes": results, "tflite": tfl, "tensors": shapes,
               "note": "val = synthetic (exploratory); val_real = real photos (SmartDoc 2015 and/or your own)."}
    (out / "metrics.json").write_text(json.dumps(metrics, indent=2))

    main_k = "fp16" if "fp16" in shapes else "fp32"
    sh = shapes[main_k]
    import yaml
    used = json.loads((root / "sources.json").read_text())["used"] if (root / "sources.json").exists() else []
    card = MODEL_CARD.format(
        base=BASE_WEIGHTS, data_note=", ".join(used) or "procedural only", s=s,
        files="\n".join(f"- `{f.name}` ({f.stat().st_size / 1e6:.1f} MB)" for f in files.values()),
        inp_shape=sh["input"]["shape"], inp_dtype=sh["input"]["dtype"],
        layout="NCHW (planar: all R, then all G, then all B)" if sh["input"]["shape"][1] == 3 else "NHWC (interleaved RGB)",
        out_shape=sh["output"]["shape"], out_dtype=sh["output"]["dtype"], n=sh["output"]["shape"][1],
        int8_note=("\n## Output (`doc_corners_int8.tflite`)\n`%s`: raw, not end-to-end. 17 rows x N anchors: cx, cy, w, h, "
                   "score, then (x, y, vis) x 4, coordinates **normalised 0..1** of the input. Take the anchor with the "
                   "highest score (one document: no NMS needed), multiply x/y by %d, then undo the letterbox.\n"
                   % (shapes["int8"]["output"]["shape"], s)) if "int8" in shapes else "",
        metrics=yaml.safe_dump({"pytorch": results[s]["pt"], "tflite": tfl}, sort_keys=False))
    (out / "model_card.md").write_text(card)
    print(f"\n[done] {files.get('fp16', files['fp32'])}\n[done] metrics: {out / 'metrics.json'}", flush=True)


if __name__ == "__main__":
    main()
