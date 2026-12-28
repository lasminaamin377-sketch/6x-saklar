#!/system/bin/sh
B=/data/adb/karaoke
pkill -9 -x mixer
# kembalikan speaker dan earphone supaya tidak tetap bisu
for k in "114 0" "295 1" "297 1"; do $B/tinymix -D 0 set $k >/dev/null 2>&1; done
rm -f $B/media.fifo
echo "0 0 0 0 0" > $B/meter.txt
sh /data/adb/uac2-virtual/stop.sh
echo MIXER BERHENTI
