#!/bin/bash
# Prepare offline speech libraries for the full flavor
# This script downloads the official k2-fsa sherpa-onnx AAR which includes VAD support

set -e

SHERPA_VERSION="1.13.8"
LIBS_DIR="app/libs"
AAR_FILE="sherpa-onnx-${SHERPA_VERSION}.aar"
AAR_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_VERSION}/${AAR_FILE}"

echo "Setting up sherpa-onnx library..."

# Create libs directory if it doesn't exist
mkdir -p "$LIBS_DIR"

if [[ ! -f "$LIBS_DIR/$AAR_FILE" ]]; then
    curl -fLsS --retry 3 -o "$LIBS_DIR/$AAR_FILE.tmp" "$AAR_URL"
    mv "$LIBS_DIR/$AAR_FILE.tmp" "$LIBS_DIR/$AAR_FILE"
fi

scripts/build-cantonese.sh
