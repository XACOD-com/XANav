# XANav

Landscape car navigation for Android head units, by **XACOD**.
3D map with your own car, turn-by-turn guidance, speed gauge, speed limits, traffic estimate,
Bluetooth music card, offline map cache and in-app updates.

## Try it in a browser
```
python3 -m http.server 8765      # in this folder, then open http://127.0.0.1:8765
```

## Build the Android app
```
npm ci --prefix tools
python3 tools/build_android.py   # → XANav.apk
```

## Release
```
python3 tools/release.py 1.0.1
```
Builds and signs `XANav.apk` on the build Mac (the signing key never leaves it), pushes it to the
`apk` branch and tags `v1.0.1`; GitHub Actions publishes the release and installed apps update themselves.

## Credits
Map data © OpenStreetMap contributors · tiles by OpenMapTiles / OpenFreeMap · MapLibre GL JS · three.js
