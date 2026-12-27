#!/usr/bin/env bash
set -euo pipefail

# Downloads quantized all-MiniLM-L6-v2 ONNX model + BERT WordPiece vocab into models/.
# Neither binary is committed to git.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODELS_DIR="${ROOT_DIR}/models"
BASE_URL="https://huggingface.co/Xenova/all-MiniLM-L6-v2/resolve/main"
MODEL_SHA256="afdb6f1a0e45b715d0bb9b11772f032c399babd23bfc31fed1c170afc848bdb1"
VOCAB_SHA256="07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3"

mkdir -p "${MODELS_DIR}"

fetch() {
  local remote_path="$1"
  local dest_name="$2"
  local dest="${MODELS_DIR}/${dest_name}"

  if [[ -s "${dest}" ]]; then
    echo "Already exists: ${dest} (skipping download)"
  else
    echo "Downloading ${remote_path} -> ${dest}"
    curl -fL --retry 3 --retry-delay 2 "${BASE_URL}/${remote_path}" -o "${dest}.tmp"
    mv "${dest}.tmp" "${dest}"
  fi
}

verify_sha256() {
  local file="$1"
  local expected="$2"
  local actual
  if command -v shasum >/dev/null 2>&1; then
    actual="$(shasum -a 256 "${file}" | awk '{print $1}')"
  else
    actual="$(sha256sum "${file}" | awk '{print $1}')"
  fi
  if [[ "${actual}" != "${expected}" ]]; then
    echo "CHECKSUM MISMATCH for ${file}: expected ${expected}, got ${actual}" >&2
    exit 1
  fi
  echo "Verified SHA-256: ${file} (${actual})"
}

fetch "onnx/model_quantized.onnx" "model_quantized.onnx"
fetch "vocab.txt" "vocab.txt"

echo ""
ls -lh "${MODELS_DIR}/model_quantized.onnx" "${MODELS_DIR}/vocab.txt"
verify_sha256 "${MODELS_DIR}/model_quantized.onnx" "${MODEL_SHA256}"
verify_sha256 "${MODELS_DIR}/vocab.txt" "${VOCAB_SHA256}"
