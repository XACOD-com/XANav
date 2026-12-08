#!/bin/bash
# Puts the offline Iran map (offline-build/iran.pmtiles from tools/build_iran_map.sh) on the owner's server,
# where the app downloads it: https://xacube.ir/xanav/map/iran.pmtiles + iran.json (version, size).
# Served by Caddy from /opt/xanav-map (kept outside every backup); the app offers it in a banner and in Car info.
set -e
cd "$(dirname "$0")/../offline-build"
KEY=~/.ssh/id_ed25519_savehayat; HOST=user@185.93.244.76
SIZE=$(stat -f%z iran.pmtiles); VER=$(date -r iran.pmtiles +%Y-%m-%d)
printf '{"version":"%s","size":%s}\n' "$VER" "$SIZE" > iran.json
ssh -i $KEY $HOST 'sudo mkdir -p /opt/xanav-map && sudo chown user /opt/xanav-map'
rsync -e "ssh -i $KEY" --partial --progress iran.pmtiles $HOST:/opt/xanav-map/iran.pmtiles.new
ssh -i $KEY $HOST 'mv /opt/xanav-map/iran.pmtiles.new /opt/xanav-map/iran.pmtiles'
scp -q -i $KEY iran.json $HOST:/opt/xanav-map/iran.json      # last: the app only sees the new version once the file is complete
echo "published Iran map $VER ($((SIZE / 1048576)) MB)"
