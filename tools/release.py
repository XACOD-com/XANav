#!/usr/bin/env python3
"""Release a new XANav version:  python3 tools/release.py 1.0.1

Builds + signs XANav.apk here (key in ~/.xanav, never uploaded), puts it on the `apk` branch,
then pushes tag v<version>; the GitHub workflow publishes it as a release, and cars update in-app.
"""
import os, subprocess, sys, tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def git(*a, env=None, inp=None):
    return subprocess.run(['git', '-C', ROOT, *a], check=True, capture_output=True, text=True, env=env, input=inp).stdout.strip()


def main():
    if len(sys.argv) < 2: sys.exit('usage: release.py 1.0.1')
    v = sys.argv[1].lstrip('v')
    if git('status', '--porcelain'): sys.exit('commit your changes first')
    subprocess.run([sys.executable, os.path.join(ROOT, 'tools', 'build_android.py')], check=True, env=dict(os.environ, XANAV_VERSION=v))
    # gate: the packaged app must start cleanly on the head unit's engine (Android 8.1, WebView 61)
    if subprocess.run(['node', os.path.join(ROOT, 'tools', 'test', 'old-webview.mjs')]).returncode != 0:
        sys.exit('NOT released: the app fails on the head unit\'s old WebView (see above, screenshot in tools/test/old-webview-last.png)')
    # one-commit `apk` branch holding only the signed APK + its version (force-pushed, so no history bloat)
    with tempfile.TemporaryDirectory() as tmp:
        ver = os.path.join(tmp, 'VERSION'); open(ver, 'w').write(v + '\n')
        env = dict(os.environ, GIT_INDEX_FILE=os.path.join(tmp, 'index'))
        apk = git('hash-object', '-w', os.path.join(ROOT, 'XANav.apk'))
        vh = git('hash-object', '-w', ver)
        git('update-index', '--add', '--cacheinfo', f'100644,{apk},XANav.apk', env=env)
        git('update-index', '--add', '--cacheinfo', f'100644,{vh},VERSION', env=env)
        tree = git('write-tree', env=env)
        commit = git('commit-tree', tree, '-m', f'XANav {v} APK', env=env)
    git('push', '-f', 'origin', f'{commit}:refs/heads/apk')
    git('tag', f'v{v}')
    git('push', 'origin', f'v{v}')
    print(f'v{v} pushed — GitHub is publishing the release; cars will offer the update.')


if __name__ == '__main__':
    main()
