#!/bin/bash
# Builds the full offline map of Iran (OpenMapTiles format, zoom 0-14) from OpenStreetMap data.
# Needs ~7 GB free disk while running; takes ~10-30 minutes depending on the internet speed.
# Result: offline-build/iran.pmtiles  → then run: python3 tools/build_android.py
set -e
cd "$(dirname "$0")/../offline-build"
JAVA="/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java"
[ -f planetiler.jar ] || curl -L -o planetiler.jar https://github.com/onthegomap/planetiler/releases/latest/download/planetiler.jar
"$JAVA" -Xmx6g -jar planetiler.jar --download --area=iran --output=iran.pmtiles --force --maxzoom=14 \
  --free-natural-earth-after-read=true --free-osm-after-read=true
rm -rf data/tmp
ls -lh iran.pmtiles
