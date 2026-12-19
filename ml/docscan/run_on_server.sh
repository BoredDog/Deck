#!/usr/bin/env bash
# Build the dataset, train, and export the document-corner model. Safe to re-run: finished steps are skipped
# and training resumes where it stopped. Everything lives in ~/deck-train; nothing else is touched.
#
# Each run gets its own folders, so earlier runs are never overwritten:
#   data_<RUN>/  runs/doc320_<RUN>/  out_<RUN>/        (run 1 used data/, runs/doc320/, out/)
# Python, packages and downloads (venv/, python/, cache/, .cache/) are shared and only set up once.
#
# Options (environment variables):
#   RUN=v2                    run name             INIT=<file>    starting weights (default: run 1's best.pt
#                                                                 if present, else yolo26n-pose.pt)
#   TRAIN_N=30000 VAL_N=2000  synthetic pictures   EPOCHS=40      max epochs (early stop after PATIENCE=10 flat)
#   REAL_TRAIN=4000           SmartDoc train frames (3 backgrounds; the other 2 are val_real only)
#   TRY_384=0                 also train at 384    INT8=1         also export an INT8 model
#   NO_DOWNLOAD=0             procedural data only (no public datasets)
set -euo pipefail

[[ $(id -u) -eq 0 ]] && { echo "Run this as your normal user (home), not root."; exit 1; }
W="$HOME/deck-train"
KIT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN=${RUN:-v2}; [[ "$RUN" =~ ^[A-Za-z0-9]+$ ]] || { echo "RUN must be letters/digits"; exit 1; }
DATA="$W/data_$RUN"; OUT="$W/out_$RUN"
TRAIN_N=${TRAIN_N:-30000}; VAL_N=${VAL_N:-2000}; EPOCHS=${EPOCHS:-40}; PATIENCE=${PATIENCE:-10}; REAL_TRAIN=${REAL_TRAIN:-4000}
TRY_384=${TRY_384:-0}; INT8=${INT8:-1}; NO_DOWNLOAD=${NO_DOWNLOAD:-0}
INIT=${INIT:-$W/runs/doc320/weights/best.pt}; [[ -f "$INIT" ]] || INIT=yolo26n-pose.pt
mkdir -p "$W/logs"
cd "$W"
stop() { echo; echo "STOPPED: $*"; exit 1; }
need() { command -v "$1" >/dev/null || stop "'$1' is missing. $2"; }

# Keep every cache inside ~/deck-train.
export XDG_CACHE_HOME="$W/.cache" HF_HOME="$W/.cache/hf" TORCH_HOME="$W/.cache/torch" MPLCONFIGDIR="$W/.cache/mpl" \
       YOLO_CONFIG_DIR="$W/.cache/yolo" UV_CACHE_DIR="$W/.cache/uv" UV_PYTHON_INSTALL_DIR="$W/python" \
       PIP_CACHE_DIR="$W/.cache/pip" PYTHONUNBUFFERED=1

on_battery() {
  if command -v apcaccess >/dev/null && apcaccess -u -p STATUS 2>/dev/null | grep -q ONBATT; then return 0; fi
  if command -v upsc >/dev/null; then
    for u in $(upsc -l 2>/dev/null); do upsc "$u" ups.status 2>/dev/null | grep -qw OB && return 0; done
  fi
  return 1
}

preflight() {  # GPU free, cool, on mains power, enough disk
  need nvidia-smi "Install the NVIDIA driver."
  need ionice "It is part of util-linux."
  on_battery && stop "the UPS reports battery power. Wait for mains power."
  command -v apcaccess >/dev/null || command -v upsc >/dev/null || echo "note: no UPS tool (apcupsd/NUT) found; battery state cannot be checked."
  local t; t=$(nvidia-smi --query-gpu=temperature.gpu --format=csv,noheader,nounits | sort -n | tail -1)
  (( t < 80 )) || stop "GPU is at ${t} C (needs < 80 C to start). Let it cool and re-run."
  local apps; apps=$(nvidia-smi --query-compute-apps=pid,process_name,used_memory --format=csv,noheader)
  [[ -z "$apps" ]] || stop "the GPU is in use:
$apps
(Ollama unloads idle models after ~5 minutes, or run 'ollama stop <model>'.) Re-run when it is free."
  local free_gb need_gb=40; [[ -x "$W/venv/bin/python" ]] && need_gb=15  # packages and downloads already there
  free_gb=$(df -Pk "$W" | awk 'NR==2 {print int($4/1048576)}')
  (( free_gb >= need_gb )) || stop "only ${free_gb} GB free in $W (need about ${need_gb} GB)."
  local pl; pl=$(nvidia-smi --query-gpu=power.limit --format=csv,noheader,nounits | head -1 | cut -d. -f1)
  if [[ "$pl" =~ ^[0-9]+$ ]] && (( pl > 125 )); then
    echo "tip: the GPU power limit is ${pl} W. To go easier on the UPS you can cap it (resets at reboot):"
    echo "       sudo nvidia-smi -pl 120"
  fi
  echo "preflight ok: GPU ${t} C, ${free_gb} GB free"
}

setup_env() {
  local UV
  if command -v uv >/dev/null; then UV=uv
  elif [[ -x "$W/bootstrap/bin/uv" ]]; then UV="$W/bootstrap/bin/uv"
  else
    need python3 "Install Python 3."
    python3 -m venv "$W/bootstrap" 2>/dev/null || stop "python3 cannot make a venv. Install it with: sudo apt install python3-venv  (or install uv)"
    "$W/bootstrap/bin/pip" install -q uv
    UV="$W/bootstrap/bin/uv"
  fi
  # PyTorch and litert-torch have no reliable Python 3.14 support yet: use a private Python 3.12.
  [[ -x "$W/venv/bin/python" ]] || "$UV" venv -q -p 3.12 "$W/venv"
  local want; want=$(sha256sum "$KIT/requirements.txt" | cut -c1-64)
  if [[ "$(cat "$W/venv/.req" 2>/dev/null)" != "$want" ]]; then
    echo "installing Python packages (first run: several GB, a few minutes)..."
    "$UV" pip install -q -p "$W/venv/bin/python" -r "$KIT/requirements.txt"
    echo "$want" > "$W/venv/.req"
  fi
  "$W/venv/bin/python" -c "import torch; assert torch.cuda.is_available(), 'no CUDA'; print('torch', torch.__version__, torch.cuda.get_device_name(0))" \
    || stop "PyTorch cannot use the GPU (see the error above)."
}

run_logged() {  # run_logged <logname> <cmd...>; returns the command's exit code
  local log="$W/logs/$1-$(date +%Y%m%d-%H%M%S).log"; shift
  echo "log: $log"
  set +e; "$@" 2>&1 | tee "$log"; local rc=${PIPESTATUS[0]}; set -e
  return "$rc"
}

echo "run $RUN: data $DATA, output $OUT, starting from $INIT"
if [[ -f "$OUT/doc_corners_fp16.tflite" || -f "$OUT/doc_corners_fp32.tflite" ]] && [[ -f "$OUT/metrics.json" ]]; then
  echo "Already finished (delete $OUT to redo the export)."
else
  preflight
  setup_env
  PY="$W/venv/bin/python"
  extra=(); [[ "$NO_DOWNLOAD" == 1 ]] && extra+=(--no-download)
  run_logged "dataset-$RUN" nice -n 15 ionice -c3 "$PY" "$KIT/make_dataset.py" --out "$DATA" --cache "$W/cache" \
    --train "$TRAIN_N" --val "$VAL_N" --smartdoc-train "$REAL_TRAIN" --workers 8 "${extra[@]}" || stop "dataset build failed (see the log)."
  preflight  # temperature / battery again before the long part
  targs=(); [[ "$TRY_384" == 1 ]] && targs+=(--try-384); [[ "$INT8" == 1 ]] && targs+=(--int8)
  set +e
  run_logged "train-$RUN" nice -n 10 ionice -c2 -n7 "$PY" "$KIT/train.py" --data "$DATA/data.yaml" --epochs "$EPOCHS" \
    --patience "$PATIENCE" --init "$INIT" --name-suffix "_$RUN" --batch 64 --workers 4 --project "$W/runs" --out "$OUT" "${targs[@]}"
  rc=$?
  set -e
  [[ $rc -eq 3 ]] && stop "$(cat "$OUT/STOPPED" 2>/dev/null) Re-run this script later to resume."
  [[ $rc -eq 0 ]] || stop "training failed (exit $rc, see the log)."
fi

f="$OUT/doc_corners_fp16.tflite"; [[ -f "$f" ]] || f="$OUT/doc_corners_fp32.tflite"
host=$(tailscale ip -4 2>/dev/null | head -1); host=${host:-$(hostname)}
echo
echo "Model:   $f"
echo "Details: $OUT/model_card.md and $OUT/metrics.json"
grep -o '"recommended_conf_threshold": [0-9.]*' "$OUT/metrics.json" || true
echo "Copy to the Mac (run this on the Mac):"
echo "  mkdir -p ~/Downloads/deck-model-$RUN && scp \"$(whoami)@$host:deck-train/out_$RUN/*\" ~/Downloads/deck-model-$RUN/"
