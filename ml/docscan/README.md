# Document-corner model: training kit

This trains the small model Deck's Android scanner uses to find a page in the camera picture and its
4 corners. It runs on the home server's GPU. You get one file, `doc_corners_fp16.tflite` (about 5–7 MB),
for the phone.

How it works, in short:
1. `make_dataset.py` makes about 32,000 practice pictures, plus about 4,000 real SmartDoc frames. It pastes real and generated pages onto desks
   and photos, tilts them like a phone camera would, and adds shadows, glare, blur, fingers and cut-off
   corners. Because the program places each page itself, it knows the exact corners. No hand labelling.
2. `train.py` teaches YOLO26n-pose (a small, fast detector from Ultralytics) on those pictures. It measures
   the result, including on real phone photos, and exports the `.tflite` file.
3. `run_on_server.sh` does both, with safety checks.

The phone side is described in `docs/docscan.md`.

## Run 2 (current kit)

Run 1 scored 99.3% on synthetic pictures but only 70.3% on real photos (72.7% found at confidence 0.5).
Corners were precise when found, so the problem was *finding* the page. Run 2 changes:

- **Real photos in training, without leaking into the test.** SmartDoc 2015 has 5 backgrounds × 6 documents.
  Frames from `background01–03` (about 4,000, spread over every video) go into training, with the same
  lighting/blur/noise/JPEG effects as the fake pictures but no cutting and pasting. `background04` and
  `background05` are kept out completely and form `val_real` (about 400 frames).
  Caveat: the same 6 documents appear on both sides, so `val_real` is a bit optimistic for new documents.
  `--real-val-bgs` changes which backgrounds are held out.
- **Harder fake pictures:** stronger tilt (up to 55°), pages down to 15% of the frame, more and longer
  motion blur, dim noisy shots, desk clutter (mugs, phones, pens), fingers on 30% of pages. Still 10% empty pictures.
- **Fine-tunes run 1** (`runs/doc320/weights/best.pt`) for at most 40 rounds (stops after 10 flat), instead
  of starting from scratch. If run 1's weights are missing it starts from `yolo26n-pose.pt`.
- **Threshold check:** measures confidence 0.25, 0.3, 0.4 and 0.5 (real photos found, real photos right,
  false alarms on empty fake pictures) and picks one for the phone: `recommended_conf_threshold` in
  `metrics.json` and the model card. It also scores run 1 on the same new `val_real`, for a fair comparison.
  The threshold is picked on `val_real` itself, so treat all of it as exploratory.

Run 2 writes to `data_v2/`, `runs/doc320_v2/` and `out_v2/`. Run 1's folders are not touched. It reuses
the Python setup and downloads from run 1. Expected time: about 1.5–2.5 hours (pictures ~20–30 min,
training ≤40 rounds ~1–1.5 h, checks and export ~15 min).

## Time and space (RTX 2060)

| Step | Time | Disk |
|---|---|---|
| Python packages (first run only) | 5–10 min | ~8 GB |
| Downloads: COCO, DocLayNet part, SmartDoc, FUNSD | 10–30 min, depends on your internet | ~7 GB |
| Making the pictures (8 CPU cores) | ~10–20 min | ~1.5 GB |
| Training at 320 px (run 1: ≤80 rounds from scratch; run 2: ≤40 rounds from run 1) | run 1 ~1.5–3 h, run 2 ~1–1.5 h | <1 GB |
| Checking and export | ~10 min | small |

Total: about 2.5–4 hours, about 20 GB. The script wants 40 GB free so there is room to spare.
`TRY_384=1` also trains a 384 px version, which adds about 2 hours. It is kept only if it scores at least
2 points better on real photos.

## Run it

From the Mac, in the Deck folder:

```sh
ssh home@SERVER mkdir -p deck-train/kit
scp ml/docscan/*.py ml/docscan/*.sh ml/docscan/*.md ml/docscan/requirements.txt home@SERVER:deck-train/kit/
ssh -t home@SERVER 'tmux new -A -s docscan2 bash deck-train/kit/run_on_server.sh'
```

(Copying the files, not the folder, matters: `scp -r ml/docscan …:deck-train/kit` into an existing `kit`
would land in `kit/docscan` and the old kit would run.) `RUN=v2` is the default; `RUN=v3 …` starts a fresh set of folders.

`tmux` keeps the job running if your connection drops. Reconnect with `ssh -t home@SERVER tmux attach -t docscan`.
If tmux is missing, run `ssh -t home@SERVER deck-train/kit/run_on_server.sh` instead.

At the end it prints where the model is and the `scp` line to copy it to the Mac:

```sh
mkdir -p ~/Downloads/deck-model-v2 && scp "home@SERVER:deck-train/out_v2/*" ~/Downloads/deck-model-v2/
```

Options go in front of the script, for example `TRY_384=1 EPOCHS=60 bash deck-train/kit/run_on_server.sh`:
`RUN` (folder suffix, default `v2`), `INIT` (starting weights), `TRAIN_N`, `VAL_N` (picture counts),
`REAL_TRAIN` (SmartDoc training frames, default 4000), `EPOCHS` (default 40), `PATIENCE` (default 10),
`TRY_384=1`, `INT8=0` (skip the INT8 file), `NO_DOWNLOAD=1` (generated pages and desks only).

## Safety checks it does

- Refuses to run as root, and never uses sudo. Everything stays in `~/deck-train`, including Python and
  all caches. It does not touch searxng, Ollama or Docker.
- Before starting: the GPU must be below 80 °C and not in use. If Ollama has a model loaded, wait about
  5 minutes for it to unload, or run `ollama stop <model>`. It also checks for free disk (40 GB on a first
  run, 15 GB once Python and the downloads are in place), and that
  the UPS is not on battery (when apcupsd or NUT is installed).
- While training: it checks every 10 s. If the GPU reaches 85 °C or the UPS goes on battery, it stops
  cleanly. Run the script again later and it continues from the last finished round.
- It is gentle on the box: picture-making uses at most 8 workers at `nice 15` and idle disk priority.
  Training uses 4 loader workers at `nice 10` and low disk priority.
- If the GPU power limit is above 125 W, it suggests a cap (it does not apply it):
  `sudo nvidia-smi -pl 120`. The cap resets at reboot.

Why not Docker: the pinned PyTorch packages already include CUDA, so a container would add nothing but
a dependency on the NVIDIA container toolkit. The script uses a private Python 3.12, installed with `uv`
into `~/deck-train/python`. PyTorch and LiteRT export tools don't fully support the host's Python 3.14 yet.

## Stop it

Press `Ctrl-C` in the tmux window, or from anywhere: `pkill -f deck-train/kit/train.py`. To continue later,
run the script again.

## Real-photo check (`val_real`)

The synthetic test pictures only show how well the model learned the fake world. For real photos, the
kit uses SmartDoc 2015 (real phone videos of documents, corners labelled): about 400 frames from the two
held-out backgrounds (`background04`, `background05`), never trained on. `data_v2/sources.json` and
`metrics.json` (`smartdoc_split`) record the exact split and frame counts.
To add your own photos:

1. Put the photos in a folder with a `corners.csv` beside them:
   `filename,x1,y1,x2,y2,x3,y3,x4,y4`. Use pixel corner positions, in any order. Leave the numbers empty
   for a photo with no document.
2. Run `~/deck-train/venv/bin/python ~/deck-train/kit/make_dataset.py --out ~/deck-train/data_v2 --cache ~/deck-train/cache --own-photos FOLDER`,
   then `rm -r ~/deck-train/out_v2` and run the script again. Only the checks and the export are redone.

## Licences

| What | Licence | Note |
|---|---|---|
| Ultralytics + YOLO26 weights | **AGPL-3.0** | The trained model is a derived work. Shipping it in a closed app needs an Ultralytics Enterprise licence. For a personal or open-source (AGPL-compatible) app it's fine |
| DocLayNet v1.2 pages | CDLA-Permissive-1.0 | 3,000 pages from 12 shards |
| FUNSD scanned forms | Non-commercial research and education | ~200 pages. Skip with `NO_DOWNLOAD=1` if that matters |
| COCO val2017 photos (backgrounds) | Flickr photos under various CC licences | A few contain books or papers that aren't labelled, so they act as mild noise |
| SmartDoc 2015 challenge 1 | CC-BY-4.0 | Backgrounds 1–3 for training, backgrounds 4–5 only for testing (`val_real`) |
| Fonts (Indie Flower, Kalam, Caveat, Merriweather, Open Sans, Inconsolata) | SIL OFL 1.1 | Plus any system fonts |

Downloads are checked by SHA-256, except COCO, which publishes no checksum. COCO is checked by file size
and the zip's own CRCs. `data/sources.json` records which sources a build used.

## Clean up

- Everything: `rm -rf ~/deck-train`.
- Keep the models but free the space: `rm -rf ~/deck-train/{cache,data,data_v2,venv,python,.cache}`. That keeps
  `out/`, `out_v2/` and `runs/`.

## Files

- `make_dataset.py`: builds the pictures. `--preview 20 DIR` draws the labelled corners on 20 of them, to check by eye.
- `train.py`: trains, measures, exports, and writes `out/metrics.json` and `out/model_card.md`.
- `run_on_server.sh`: the one command to run.
- `requirements.txt`: exact package versions (Linux, Python 3.12).
