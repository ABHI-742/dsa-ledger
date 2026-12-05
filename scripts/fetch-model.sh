#!/usr/bin/env bash
# Downloads the all-MiniLM-L6-v2 ONNX export (Apache-2.0, sentence-transformers on Hugging Face) and
# verifies it against pinned SHA-256 hashes. Usage: scripts/fetch-model.sh [target-dir]
set -euo pipefail

DIR=${1:-$HOME/.cache/dsa-ledger/models/all-MiniLM-L6-v2}
BASE=https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/main
MODEL_SHA=6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452
TOKENIZER_SHA=be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037

mkdir -p "$DIR"
fetch() { # url file sha
  if [ -f "$DIR/$2" ] && echo "$3  $DIR/$2" | sha256sum -c --status; then
    echo "$2: present, hash OK"
    return
  fi
  curl -sSfL --retry 3 -o "$DIR/$2.part" "$1"
  echo "$3  $DIR/$2.part" | sha256sum -c --status || { echo "$2: SHA-256 mismatch" >&2; rm -f "$DIR/$2.part"; exit 1; }
  mv "$DIR/$2.part" "$DIR/$2"
  echo "$2: downloaded, hash OK"
}
fetch "$BASE/onnx/model.onnx" model.onnx "$MODEL_SHA"
fetch "$BASE/tokenizer.json" tokenizer.json "$TOKENIZER_SHA"
