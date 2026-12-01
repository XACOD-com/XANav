#!/usr/bin/env python3
"""Download everything the map style needs (style, tile index, icons, fonts) into the Android assets,
so the map draws with no internet at all — even on the very first launch.

Files are stored under assets/seed/<sha1(url)> exactly as TileCache looks them up.
"""
import hashlib, json, os, urllib.parse, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SEED = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'assets', 'seed')
BASE = 'https://tiles.openfreemap.org'
STYLE = BASE + '/styles/liberty'
# glyph ranges: Latin + punctuation + Arabic/Persian letters + Arabic presentation forms (used by the RTL plugin)
RANGES = [0, 256, 512, 768, 1024, 1280, 1536, 1792, 2048, 8192, 8448, 8704, 9472, 64256, 64512, 64768, 65024, 65280]


def get(url):
    req = urllib.request.Request(url, headers={'User-Agent': 'XANav-build/1.0'})
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.read(), r.headers.get('Content-Type', '')


def save(url, body, ctype, *aliases):
    for u in (url,) + aliases:
        h = hashlib.sha1(u.encode()).hexdigest()
        open(os.path.join(SEED, h), 'wb').write(body)
        open(os.path.join(SEED, h + '.t'), 'w').write(ctype or '')


def main():
    os.makedirs(SEED, exist_ok=True)
    body, ct = get(STYLE); save(STYLE, body, ct)
    style = json.loads(body)
    n = 1
    for name, src in style['sources'].items():
        if src.get('url'):
            b, c = get(src['url']); save(src['url'], b, c); n += 1
    for tj in (BASE + '/planet', BASE + '/backup_planet'):
        try: b, c = get(tj); save(tj, b, c); n += 1
        except Exception as e: print('skip', tj, e)
    sprite = style['sprite']
    for suffix in ('.json', '.png', '@2x.json', '@2x.png'):
        b, c = get(sprite + suffix); save(sprite + suffix, b, c); n += 1
    fonts = set()
    for l in style['layers']:
        f = l.get('layout', {}).get('text-font')
        if isinstance(f, list) and all(isinstance(x, str) for x in f): fonts.add(','.join(f))
    for stack in sorted(fonts):
        for r0 in RANGES:
            rng = f'{r0}-{r0 + 255}'
            raw = style['glyphs'].replace('{fontstack}', stack).replace('{range}', rng)
            enc = style['glyphs'].replace('{fontstack}', urllib.parse.quote(stack)).replace('{range}', rng)
            try: b, c = get(enc); save(enc, b, c or 'application/x-protobuf', raw); n += 1
            except Exception as e: print('skip', enc, e)
    total = sum(os.path.getsize(os.path.join(SEED, f)) for f in os.listdir(SEED))
    print(f'seeded {n} files, {total / 1e6:.1f} MB into {SEED}')


if __name__ == '__main__':
    main()
