# hands off, the ad for hand

29.4 seconds, 1080p, 60 pictures a second. Four bars are the voice, then the fingers.

- `hands_off.blood` is the film, for [Bloodshot](https://github.com/anomalyco/bloodshot). Every move sits on a beat: `slam` holds the hits of one phrase, `at(phrase, beat)` turns them into seconds.
- `tune.txt` holds cameras, lights and word places. Change it, run `tune.py`, render again, no rebuild.
- `prep.py` turns the song's parts into the loudness that moves the bars, `glyphs.py` makes the 3D letters, `screens.py` draws the checkout page.
- `./make music.wav` does the lot.

Three layers come out of the same file: the 3D picture, the flat words, the flat wipes. The flat ones are mixed as a difference, so they flip black and white where they cover something.
