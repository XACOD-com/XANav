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
Push a tag (`git tag v1.0.1 && git push origin v1.0.1`). GitHub Actions builds and publishes
`XANav.apk`; installed apps find it and update themselves.

## Credits
Map data © OpenStreetMap contributors · tiles by OpenMapTiles / OpenFreeMap · MapLibre GL JS · three.js
