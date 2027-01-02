"""Asks the real OpenSubtitles for one movie and searches for others. Prints no key and no subtitle text."""
import subs

if not subs.KEY:
    raise SystemExit("There's no OPENSUBTITLES_KEY secret")
for name, more in (("EN - The Matrix (1999) [4K]", {"tmdb": "603"}), ("The Matrix (1999)", {}), ("Breaking Bad", {"season": 1, "episode": 2}), ("Breaking Bad", {"tmdb": "1396", "season": 1, "episode": 2})):
    w = subs.about(name, **more)
    print(w, "->", len(subs._search(w, "en")), "that fit")
w = subs.about("The Matrix (1999)", "603")
to = subs.where("check", "movie", "603", "en")
print("downloaded:", subs.fetch(w, "en", to))
f = subs.File(to)
print(len(f.cues), "lines, the last at", f.cues[-1][0] // 60000, "minutes")
