#!/system/bin/sh
# Pakai: sh jalan.sh [balik] [mic] [media] [monitor] [stream] [led] [comp] [rev_wet] [rev_room] [mic_stereo]
B=/data/adb/karaoke
D=/data/adb/uac2-virtual
pkill -9 -x mixer

V1=${1:-60}
V2=${2:-100}
V3=${3:-80}
V4=${4:-100}
V5=${5:-100}
V6=${6:-1}
V7=${7:-40}
V8=${8:-55}
V9=${9:-75}
V10=${10:-0}
echo "$V1 $V2 $V3 $V4 $V5 $V6 $V7 $V8 $V9 $V10" > $B/vol.txt

rm -f $B/media.fifo
mkfifo $B/media.fifo
chmod 666 $B/media.fifo

if [ "$(cat /config/usb_gadget/g1/UDC)" != dummy_udc.0 ] || ! grep -q UAC2Gadget /proc/asound/cards; then
  sh $D/start.sh || exit 1
  sleep 8
fi
s(){ $B/tinymix -D 0 set "$@"; }
# mik HP (capture di card0 pcm9)
s 9 16; s 57 16; s 68 36; s 69 36; s 72 37; s 73 37
s 76 1 1; s 77 37 37; s 186 UAIF0; s 204 1; s 211 1
# earphone (playback di card0 pcm0)
s 60 12 12; s 63 174 174; s 93 0; s 141 1; s 178 SIFS0
s 308 1; s 313 1; s 357 1
exec $B/mixer "$V1" "$V2" "$V3" "$V4" "$V5" "$V6" "$V7" "$V8" "$V9" "$V10"
