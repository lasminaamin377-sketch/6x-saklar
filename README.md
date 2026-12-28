# MIXERKE (Mixer Kompress Efek - Android Root)

Mencampur audio internal HP, mikrofon HP (dengan Compressor & Warm Stereo Echo),
serta pemutar media internal (MP3/Video) ke 2 master output terpisah (MONITOR & STREAM).

## Rute Audio (5 Fader + DSP MIC)
- BALIK (UAC2 PCM_IN) -> hanya masuk ke MASTER MONITOR (earphone card0 pcm0)
- MIC (card0 pcm9) -> Compressor -> Stereo Warm Echo -> masuk ke MONITOR & STREAM
- MEDIA (pemutar MP3/Video internal via media.fifo) -> masuk ke MONITOR & STREAM
- MONITOR -> Master volume earphone kabel
- STREAM -> Master volume mik virtual USB (broadcast)
