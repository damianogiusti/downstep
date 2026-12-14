# 240 s of 44.1 kHz stereo 16-bit: chords, a bass line, a kick and noise hats. The time of the
# separation depends on the length only; the content keeps the model away from silence anyway.
import math, random, struct, sys, wave
rate, seconds = 44100, 240
random.seed(1)
out = wave.open(sys.argv[1], "wb"); out.setnchannels(2); out.setsampwidth(2); out.setframerate(rate)
frames = bytearray()
for i in range(rate * seconds):
    t = i / rate; beat = t * 2; step = int(beat) % 4
    root = [110, 87.3, 130.8, 98][int(t / 2) % 4]
    chord = sum(math.sin(2 * math.pi * root * 2 * r * t) for r in (1, 1.26, 1.5)) * 0.08
    bass = math.sin(2 * math.pi * root * t) * 0.2
    phase = beat - int(beat)
    kick = math.sin(2 * math.pi * 55 * phase / 2) * math.exp(-phase * 12) * 0.4 if step in (0, 2) else 0
    hat = (random.random() - 0.5) * math.exp(-((beat * 2) % 1) * 30) * 0.15
    left = max(-1, min(1, chord + bass + kick + hat)); right = max(-1, min(1, chord * 0.9 + bass + kick - hat))
    frames += struct.pack("<hh", int(left * 32000), int(right * 32000))
out.writeframes(bytes(frames)); out.close()
