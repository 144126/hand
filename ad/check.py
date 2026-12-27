# check.py film.mp4 out/ad.wav : do the picture's jumps sit on the song's slams, and does the sound's attack too?
import subprocess, sys, numpy as np
fps, w, h = 60, 320, 180
raw = subprocess.run(['ffmpeg', '-nostdin', '-v', 'error', '-i', sys.argv[1], '-vf', f'scale={w}:{h},format=gray', '-f', 'rawvideo', '-'], capture_output=True).stdout
v = np.frombuffer(raw, 'u1').reshape(-1, h, w).astype('f4'); n = len(v)
d = np.r_[0, np.abs(np.diff(v, axis=0)).mean((1, 2))]
nov = np.array([max(0, d[k] - np.median(d[max(0, k-6):k])) / (np.median(d[max(0, k-30):k+30]) + .3) if k > 6 else 0 for k in range(n)])
pcm = np.frombuffer(subprocess.run(['ffmpeg', '-nostdin', '-v', 'error', '-i', sys.argv[2], '-ac', '1', '-ar', '48000', '-f', 'f32le', '-'], capture_output=True).stdout, 'f4')
e = np.sqrt(np.convolve(pcm ** 2, np.ones(240) / 240, 'same'))[::48]                   # loudness each ms
off, size, snd = [], [], []
for p in range(1, 9):
    for b in [0, 1.5, 2, 3, 4, 4.5, 5, 6, 6.5]:
        t = (p * 8 + b) * 60 / 140; k = int(np.ceil(t * fps - 1e-3))
        if k + 6 >= n: continue
        q = nov[k-5:k+6]; off.append((k - 5 + int(np.argmax(q))) / fps - t); size.append(q.max())
        a = int(t * 1000); r = np.diff(e[a-40:a+41:4]); snd.append(4 * int(np.argmax(r)) - 38)
off = np.array(off); rng = np.random.default_rng(1)
rnd = [np.mean([nov[k-5:k+6].max() for k in rng.integers(210, n - 10, len(size))]) for _ in range(300)]
print(f'{n} pictures, {len(size)} slams. picture minus beat: median {np.median(off)*1000:+.0f} ms, within 2 pictures {np.mean(np.abs(off) < .034):.0%}. sound minus beat: median {np.median(snd):+.0f} ms')
print(f'picture jump at slams {np.mean(size):.2f}, at random moments {np.mean(rnd):.2f} +- {np.std(rnd):.2f}')
