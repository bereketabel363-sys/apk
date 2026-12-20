#!/usr/bin/env bash
# Fetches llama.cpp into app/src/main/cpp/llama.cpp so Gradle compiles the on-device engine.
# Requires: git, and the Android NDK + CMake installed via Android Studio (SDK Manager > SDK Tools).
set -e
cd "$(dirname "$0")/.."
if [ -d app/src/main/cpp/llama.cpp ]; then echo "llama.cpp already present"; exit 0; fi
git clone --depth 1 https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp
echo "Done. Re-sync Gradle / rebuild."
