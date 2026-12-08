#!/bin/bash
# Live help (developer side). The car must have Car info → Live help switched on; it shows its code.
#   tools/live.sh <code> tail [lines]          what the car sent (events, music, answers)
#   tools/live.sh <code> ask '{"t":"props"}'   ask a read-only question; types: report props settings media volumes
#        logcat  file(a=path)  ls(a=path)  provider(a=content://…)  listen(actions=[…],secs=N)
#   tools/live.sh <code> seen                  when the car last checked in
K=~/.ssh/id_ed25519_savehayat; H=user@185.93.244.76; D=/opt/xanav-live/$1
case "$2" in
  tail) ssh -i $K $H "tail -n ${3:-40} $D/log.jsonl" ;;
  seen) ssh -i $K $H "cat $D/last-seen; echo" ;;
  ask)  ssh -i $K $H "mkdir -p $D; n=\$(( \$(wc -l < $D/ask.jsonl 2>/dev/null || echo 0) + 1 )); \
          python3 -c 'import json,sys; q=json.loads(sys.argv[1]); q[\"n\"]=int(sys.argv[2]); print(json.dumps(q))' '$3' \$n >> $D/ask.jsonl; echo asked n=\$n" ;;
  *) sed -n 2,7p "$0" ;;
esac
