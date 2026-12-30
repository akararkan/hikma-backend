#!/bin/sh
# serve_local.sh - starts the Nibras text-model service on 127.0.0.1:8090 with a fine-tuned model kept in a LOCAL folder.
# Usage:  serve_local.sh KEY_FILE [MODEL_DIR]
#   KEY_FILE   a file (mode 600, at least 32 characters, one line) holding the shared INTERNAL_KEY. The key is read from the file and put in the
#              environment of the server only: never printed, never on a command line.
#   MODEL_DIR  absolute path of the model folder (default: the folder below). The pin is computed from model.safetensors at start; the service
#              checks the digest again at load and refuses on a mismatch.
# Nothing here is secret. Offline: the weights are read from disk only. Set PYTHON to the interpreter that has torch, transformers and fastapi.
set -eu
KEY_FILE="${1:?usage: serve_local.sh KEY_FILE [MODEL_DIR]}"
MODEL_DIR="${2:-/Users/khi/Documents/nibras-models/text-model/training/model-v1}"
HERE="$(cd "$(dirname "$0")" && pwd)"
SERVICE_DIR="$(dirname "$HERE")"
PYTHON="${PYTHON:-python3}"

[ -f "$KEY_FILE" ] || { echo "key file not found" >&2; exit 2; }
case "$KEY_FILE" in /*) ;; *) echo "use an absolute path for the key file" >&2; exit 2;; esac
PERM="$(stat -f '%Lp' "$KEY_FILE" 2>/dev/null || stat -c '%a' "$KEY_FILE")"
[ "$PERM" = "600" ] || [ "$PERM" = "400" ] || { echo "the key file must have mode 600" >&2; exit 2; }
INTERNAL_KEY="$(tr -d '\r\n' < "$KEY_FILE")"
[ "${#INTERNAL_KEY}" -ge 32 ] || { echo "the key must have at least 32 characters" >&2; exit 2; }
case "$MODEL_DIR" in /*) ;; *) echo "MODEL_DIR must be an absolute path" >&2; exit 2;; esac
[ -f "$MODEL_DIR/model.safetensors" ] || { echo "no model.safetensors in the model folder" >&2; exit 2; }

MODEL_REVISION="$("$PYTHON" "$HERE/compute_pin.py" "$MODEL_DIR")"
export INTERNAL_KEY MODEL_REVISION
export MODEL_ID="$MODEL_DIR"
# the guard keeps its existing hub pin (Qwen3Guard-Gen-0.6B), read from the offline cache
export GUARD_ID="${GUARD_ID:-Qwen/Qwen3Guard-Gen-0.6B}"
export GUARD_REVISION="${GUARD_REVISION:-fada3b2f655b89601929198343c94cd2f64d93cc}"
export HF_HOME="${HF_HOME:-/Users/khi/Documents/nibras-models/text-model}"
export HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1
echo "model pin ${MODEL_REVISION}; starting on 127.0.0.1:8090"
exec "$PYTHON" -m uvicorn classify_service:build_app --factory --app-dir "$SERVICE_DIR" --host 127.0.0.1 --port 8090 --no-access-log
