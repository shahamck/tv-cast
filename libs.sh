#!/usr/bin/env bash
# Downloads the libraries TV Cast is built with (Media3 ExoPlayer and its dependencies) into
# libs/, checking each file against a pinned SHA-256. AARs are unpacked to their classes.jar.
# Run by build.sh when libs/ is missing; safe to re-run.
set -euo pipefail
cd "$(dirname "$0")"
G=https://dl.google.com/android/maven2
C=https://repo1.maven.org/maven2
M3=1.11.1

# kind  sha256  url        (kind: run = dexed into the app, compile = only needed by javac/d8)
LIBS="
run 588592baec110837c33ce0c82bb76464203e6b0621177bbe5d88779001a6f1ed $G/androidx/media3/media3-exoplayer/$M3/media3-exoplayer-$M3.aar
run 50813cf219c7c93ed8a32a750891ca6d1280729ecf7a90c49567adacd67ef31b $G/androidx/media3/media3-common/$M3/media3-common-$M3.aar
run 930fca2f018f06f1d08c12599f8c97f31eddbd728edee5de06eb53a882f8fc54 $G/androidx/media3/media3-container/$M3/media3-container-$M3.aar
run 490fd23c7562a6a1183d63bf854b291ae3a77dce5a151450aa1937148c80c60b $G/androidx/media3/media3-datasource/$M3/media3-datasource-$M3.aar
run 520e6f814e42a7d428db187ac073b453c0fcba0f4f5f4edd1cf33fafd2cfb740 $G/androidx/media3/media3-database/$M3/media3-database-$M3.aar
run c3bcd704959026e0d644b0260f9e682a2e26e7357c2cf82d990bcb323f800d49 $G/androidx/media3/media3-decoder/$M3/media3-decoder-$M3.aar
run 6b2d58d23a0c53425249d8b7c945600019d61a8b404c8fb8cd9ca860c5738508 $G/androidx/media3/media3-extractor/$M3/media3-extractor-$M3.aar
run 1804105e9e05fdd8f760413bad5de498c381aa329f4f9d94c851bc891ac654c6 $G/androidx/exifinterface/exifinterface/1.3.6/exifinterface-1.3.6.aar
run 2c3e41d1b380f2044d257947a3aa82dabf3ae4b978622745254aa18b6cf89ab0 $C/com/google/guava/guava/33.3.1-android/guava-33.3.1-android.jar
run 8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064 $C/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar
compile fbc64f5c44a7added8b6eab517cf7d70555e25153bf5d44a6ed9b0e5312f7de9 $G/androidx/annotation/annotation/1.6.0/annotation-1.6.0.jar
compile e4d49dc3880b7b7437ea54ce71461e02897faa4e1ecc53e63ecadb1a14c20c9c $G/androidx/annotation/annotation-experimental/1.3.1/annotation-experimental-1.3.1.aar
"

mkdir -p libs/cache libs/run libs/compile
echo "$LIBS" | while read -r kind sha url; do
  [ -n "${kind:-}" ] || continue
  file="libs/cache/$(basename "$url")"
  jar="libs/$kind/$(basename "${url%.*}").jar"
  [ -f "$jar" ] && continue
  if [ ! -f "$file" ] || [ "$(shasum -a 256 "$file" | cut -d' ' -f1)" != "$sha" ]; then
    echo "› downloading $(basename "$url")"
    curl -sfL -o "$file.part" "$url"
    mv "$file.part" "$file"
  fi
  got="$(shasum -a 256 "$file" | cut -d' ' -f1)"
  if [ "$got" != "$sha" ]; then
    rm -f "$file"
    echo "✗ checksum mismatch for $(basename "$url") — refusing to use it"; exit 1
  fi
  case "$file" in
    *.aar) unzip -p "$file" classes.jar > "$jar" ;;
    *)     cp "$file" "$jar" ;;
  esac
done
echo "✓ libraries ready ($(ls libs/run | wc -l | tr -d ' ') runtime, $(ls libs/compile | wc -l | tr -d ' ') compile-only)"
