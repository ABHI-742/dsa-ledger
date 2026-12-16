#!/usr/bin/env bash
# Downloads the two local models and verifies them against pinned SHA-256 hashes (both Apache-2.0, from
# Hugging Face):
#   all-MiniLM-L6-v2       sentence embeddings (sentence-transformers), ~90 MB
#   ms-marco-MiniLM-L6-v2  cross-encoder for reranking (cross-encoder), ~90 MB, pinned to a revision
# Usage: scripts/fetch-model.sh [models-dir]   (each model goes into its own folder under it)
set -euo pipefail

ROOT=${1:-$HOME/.cache/dsa-ledger/models}

fetch() { # dir url file sha
  mkdir -p "$1"
  if [ -f "$1/$3" ] && echo "$4  $1/$3" | sha256sum -c --status; then
    echo "$1/$3: present, hash OK"
    return
  fi
  curl -sSfL --retry 3 -o "$1/$3.part" "$2"
  echo "$4  $1/$3.part" | sha256sum -c --status || { echo "$1/$3: SHA-256 mismatch" >&2; rm -f "$1/$3.part"; exit 1; }
  mv "$1/$3.part" "$1/$3"
  echo "$1/$3: downloaded, hash OK"
}

EMBEDDER=https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/1110a243fdf4706b3f48f1d95db1a4f5529b4d41
fetch "$ROOT/all-MiniLM-L6-v2" "$EMBEDDER/onnx/model.onnx" model.onnx \
  6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452
fetch "$ROOT/all-MiniLM-L6-v2" "$EMBEDDER/tokenizer.json" tokenizer.json \
  be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037

RERANKER=https://huggingface.co/cross-encoder/ms-marco-MiniLM-L6-v2/resolve/233902d25c440f23af6f7d6e94d2946bac0bee0a
fetch "$ROOT/ms-marco-MiniLM-L6-v2" "$RERANKER/onnx/model.onnx" model.onnx \
  5d3e70fd0c9ff14b9b5169a51e957b7a9c74897afd0a35ce4bd318150c1d4d4a
fetch "$ROOT/ms-marco-MiniLM-L6-v2" "$RERANKER/tokenizer.json" tokenizer.json \
  d241a60d5e8f04cc1b2b3e9ef7a4921b27bf526d9f6050ab90f9267a1f9e5c66
