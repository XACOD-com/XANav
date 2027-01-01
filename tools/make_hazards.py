#!/usr/bin/env python3
"""Speed cameras and speed bumps (سرعت‌گیر) of Iran from OpenStreetMap -> data/hazards.json, packed in the app.

Usage: python3 tools/make_hazards.py iran-latest.osm.pbf   (from https://download.geofabrik.de/asia/iran-latest.osm.pbf)
Needs pyosmium (pip install osmium). Rerun before a release to pick up new cameras and bumps.
Format: {"c": [[lng*1e5, lat*1e5, maxspeed or 0], ...], "b": [[lng*1e5, lat*1e5], ...]} (data © OpenStreetMap contributors, ODbL)
"""
import json, os, re, sys
import osmium

BUMPS = re.compile(r'^(bump|hump|table|cushion|yes|rumble_strip|dip|double_dip|mini_bumps|speed_bump|speed_hump)$')


class H(osmium.SimpleHandler):
    def __init__(self):
        super().__init__(); self.c = []; self.b = []

    def node(self, n):
        t = n.tags
        if not n.location.valid(): return
        x, y = round(n.location.lon * 1e5), round(n.location.lat * 1e5)
        if t.get('highway') == 'speed_camera':
            m = re.match(r'\d+', t.get('maxspeed', '') or '')
            self.c.append([x, y, int(m.group()) if m else 0])
        elif BUMPS.match(t.get('traffic_calming', '') or ''):
            self.b.append([x, y])


h = H(); h.apply_file(sys.argv[1])
out = os.path.join(os.path.dirname(__file__), '..', 'data', 'hazards.json')
json.dump({'c': sorted(h.c), 'b': sorted(h.b)}, open(out, 'w'), separators=(',', ':'))
print(f'{len(h.c)} speed cameras, {len(h.b)} speed bumps -> data/hazards.json ({os.path.getsize(out) // 1024} KB)')
