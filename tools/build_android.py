#!/usr/bin/env python3
"""Package the XANav web app into the Android project and build the APK.

  python3 tools/build_android.py          # bundle web app + gradle assembleRelease -> XANav.apk

The browser preview (index.html with an import map) stays the source of truth. For the head unit the
module code is bundled into one classic script (older WebViews have no import maps / newer syntax).
"""
import os, re, shutil, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.path.join(ROOT, 'tools')
ANDROID = os.path.join(ROOT, 'android')
OUT = os.path.join(ANDROID, 'app', 'src', 'main', 'assets', 'web')
BUILD = os.path.join(TOOLS, '.build')
# JDK: $JAVA_HOME (CI) or the one bundled with Android Studio on a Mac
JAVA_HOME = os.environ.get('JAVA_HOME') or '/Applications/Android Studio.app/Contents/jbr/Contents/Home'
GRADLE = os.path.join(ANDROID, 'gradlew')


def bundle():
    html = open(os.path.join(ROOT, 'index.html'), encoding='utf-8').read()
    m = re.search(r'<script type="module">(.*?)</script>', html, re.S)
    code = m.group(1)
    # point the bare imports at the vendored files so esbuild can follow them
    code = code.replace("from 'three/addons/", "from '../../vendor/three/addons/")
    code = code.replace("from 'three'", "from '../../vendor/three/three.module.js'")
    os.makedirs(BUILD, exist_ok=True)
    src = os.path.join(BUILD, 'app.mjs')
    open(src, 'w', encoding='utf-8').write(code)
    subprocess.run([os.path.join(TOOLS, 'node_modules', '.bin', 'esbuild'), src, '--bundle', '--format=iife',
                    '--target=chrome61', '--minify', '--legal-comments=none',
                    '--alias:three=' + os.path.join(ROOT, 'vendor', 'three', 'three.module.js'),
                    '--outfile=' + os.path.join(BUILD, 'app.js')], check=True)
    # html: drop the import map + inline module, load the bundle instead
    html = re.sub(r'<script type="importmap">.*?</script>\s*', '', html, flags=re.S)
    html = html.replace(m.group(0), '<script src="app.js"></script>')
    return html


def copy_assets(html):
    if os.path.exists(OUT):
        shutil.rmtree(OUT)
    os.makedirs(OUT)
    open(os.path.join(OUT, 'index.html'), 'w', encoding='utf-8').write(html)
    shutil.copy(os.path.join(BUILD, 'app.js'), OUT)
    shutil.copy(os.path.join(ROOT, 'polyfills.js'), OUT)
    os.makedirs(os.path.join(OUT, 'vendor'))
    for f in ['maplibre-gl.css', 'mapbox-gl-rtl-text.min.js']:
        shutil.copy(os.path.join(ROOT, 'vendor', f), os.path.join(OUT, 'vendor'))
    # map library rewritten for old head-unit WebViews (no helpers needed, so its workers stay intact)
    subprocess.run([os.path.join(TOOLS, 'node_modules', '.bin', 'esbuild'), os.path.join(ROOT, 'vendor', 'maplibre-gl.js'),
                    '--target=chrome61', '--minify', '--legal-comments=none', '--log-level=warning',
                    '--outfile=' + os.path.join(OUT, 'vendor', 'maplibre-gl.js')], check=True)
    shutil.copytree(os.path.join(ROOT, 'models'), os.path.join(OUT, 'models'))
    shutil.copytree(os.path.join(ROOT, 'data'), os.path.join(OUT, 'data'))   # speed cameras and bumps (tools/make_hazards.py)
    os.makedirs(os.path.join(OUT, 'brand'))
    for f in ['splash-logo.png', 'powered-xacod.png']:
        shutil.copy(os.path.join(ROOT, 'brand', f), os.path.join(OUT, 'brand'))


def make_car_icons():
    """car pictures for the native map (the page cannot use WebGL next to it); remade when the model is newer"""
    out = os.path.join(ROOT, 'models', 'car-spin-night.png')
    model = [os.path.join(ROOT, 'models', f) for f in os.listdir(os.path.join(ROOT, 'models')) if f.endswith('.glb')]
    if not os.path.exists(out) or any(os.path.getmtime(m) > os.path.getmtime(out) for m in model):
        subprocess.run(['node', os.path.join(ROOT, 'tools', 'make_car_icons.mjs')], check=True, cwd=os.path.join(ROOT, 'tools'))


def copy_offline_map():
    """The offline Iran map is downloaded by the app from xacube.ir/xanav/map (tools/publish_iran_map.sh), not packed
    into the APK (it is hundreds of MB). XANAV_BUNDLE_MAP=1 packs it in anyway, for a unit with no internet at all."""
    src = os.path.join(ROOT, 'offline-build', 'iran.pmtiles')
    dst = os.path.join(ANDROID, 'app', 'src', 'main', 'assets', 'iran.pmtiles')
    if os.path.exists(src) and os.environ.get('XANAV_BUNDLE_MAP') == '1':
        if not os.path.exists(dst) or os.path.getmtime(dst) < os.path.getmtime(src):
            shutil.copy(src, dst)
        print(f'offline Iran map included: {os.path.getsize(dst) / 1e6:.0f} MB')
    else:
        if os.path.exists(dst): os.remove(dst)
        print('offline Iran map not packed in the APK (the app downloads it from xacube.ir)')


def gradle(task='assembleRelease'):
    env = dict(os.environ, JAVA_HOME=JAVA_HOME)
    version = os.environ.get('XANAV_VERSION', '1.0.0').lstrip('v')
    subprocess.run([GRADLE, '-p', ANDROID, task, '--console=plain', '-q', f'-PxanavVersion={version}'], check=True, env=env)
    apk = os.path.join(ANDROID, 'app', 'build', 'outputs', 'apk', 'release', 'app-release.apk')
    dst = os.path.join(ROOT, 'XANav.apk')
    shutil.copy(apk, dst)
    print('APK:', dst, f'{os.path.getsize(dst) / 1e6:.1f} MB', 'version', version)


if __name__ == '__main__':
    make_car_icons()
    html = bundle()
    copy_assets(html)
    copy_offline_map()
    print('web app bundled into', OUT)
    if '--no-gradle' not in sys.argv:
        gradle()
