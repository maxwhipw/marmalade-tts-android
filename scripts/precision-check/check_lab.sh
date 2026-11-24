#!/bin/bash
# #257: curl the lab page and every audio file it links over the Tailscale HTTPS URL; prints failures + counts.
B=${LAB_BASE:?set LAB_BASE to the labs server URL of marmalade-tts-design}
P=${1:-precision-257-lab.html}
page=$(curl -s -o /dev/null -w '%{http_code}' "$B/$P"); n=0; bad=0
for s in $(grep -o 'src="[^"]*"' ~/coding/marmalade-tts-android/docs/design/$P | cut -d'"' -f2); do
  n=$((n+1)); c=$(curl -s -o /dev/null -w '%{http_code}' "$B/$s"); [ "$c" = 200 ] || { bad=$((bad+1)); echo "$c $s"; }
done
echo "page $page, audio $n, failed $bad"
