"""Subtitles from OpenSubtitles.com. The naming rules and the choice of file are kept in step with Subtitles.kt in the phone and TV app."""
import bisect
import json
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import date

import core

API = "https://api.opensubtitles.com/api/v1"
try:
    from version import SUBS_KEY as KEY
except ImportError:
    KEY = os.environ.get("OPENSUBTITLES_KEY", "")
try:
    from version import BUILD
except ImportError:
    BUILD = 0

LANGUAGES = [
    ("en", "English"), ("fr", "French"), ("es", "Spanish"), ("de", "German"), ("it", "Italian"), ("pt-pt", "Portuguese"), ("pt-br", "Portuguese (Brazil)"),
    ("nl", "Dutch"), ("pl", "Polish"), ("sv", "Swedish"), ("no", "Norwegian"), ("da", "Danish"), ("fi", "Finnish"), ("cs", "Czech"), ("sk", "Slovak"), ("hu", "Hungarian"),
    ("ro", "Romanian"), ("hr", "Croatian"), ("sr", "Serbian"), ("sl", "Slovenian"), ("el", "Greek"), ("tr", "Turkish"), ("ru", "Russian"), ("uk", "Ukrainian"),
    ("ar", "Arabic"), ("he", "Hebrew"), ("hi", "Hindi"), ("zh-cn", "Chinese"), ("ja", "Japanese"), ("ko", "Korean"), ("vi", "Vietnamese"), ("id", "Indonesian"),
]


def name_of(lang):
    return dict(LANGUAGES).get(lang, lang)


class Trouble(Exception):
    """A reason worth showing."""


_NOT_TITLE = re.compile(r"\[[^\]]*\]|\b(?:4K|8K|UHD|FHD|HDR10?|HEVC|[xh]\.?26[45]|2160p|1080p|720p|480p|MULTI|BluRay|BRRip|WEB-?DL|WEB-?Rip|HDTV)\b", re.I)
_LANG_FIRST = re.compile(r"^\s*(?:\|\s*[A-Z0-9]{2,4}\s*\||[A-Z]{2,3}(?:[-/][A-Z0-9]{2,3})?\s*(?:\||-\s|★|✪|»))\s*")
_YEAR = re.compile(r"\((19\d{2}|20\d{2})\)|[-–—]\s*(19\d{2}|20\d{2})\s*$")


def about(name, tmdb=None, season=None, episode=None):
    """'EN - The Matrix (1999) [4K]' is The Matrix, from 1999."""
    t = _NOT_TITLE.sub(" ", _LANG_FIRST.sub("", name))
    year, y = None, list(_YEAR.finditer(t))
    if y:
        n = int(y[-1][1] or y[-1][2])
        year = n if n <= date.today().year + 1 else None
        t = t.replace(y[-1][0], " ") if t.replace(y[-1][0], "").strip() else t
    t = re.sub(r"\s+", " ", re.sub(r"\([^)]*\)", " ", t)).strip(" -–—|:.,")
    return {"title": t or name, "year": year, "season": season, "episode": episode, "tmdb": str(tmdb) if str(tmdb or "0").isdigit() and int(tmdb or 0) > 0 else None}


def plain(t):
    t = re.sub(r"^\d{4}\s*-\s*", "", t)
    return [w for w in core.words(t) if w not in ("the", "and")] or [t.strip().lower()]     # or it's in another alphabet


# ---------- The files ----------

_TIMES = re.compile(r"(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})")


def parse(text):
    """[(start ms, end ms, words)]"""
    out, lines, i = [], text.lstrip("\ufeff").splitlines(), 0
    while i < len(lines):
        m = _TIMES.search(lines[i])
        i += 1
        if not m:
            continue
        a, b = (((int(m[k]) * 60 + int(m[k + 1])) * 60 + int(m[k + 2])) * 1000 + int(m[k + 3].ljust(3, "0")) for k in (1, 5))
        said = []
        while i < len(lines) and lines[i].strip():
            said.append(re.sub(r"<[^>]*>|\{\\[^}]*\}", "", lines[i]).strip())
            i += 1
        t = "\n".join(said).strip()
        if t and b > a:
            out.append((a, b, t))
    return sorted(out, key=lambda c: c[0])


class File:
    def __init__(self, path):
        raw = path.read_bytes()
        try:
            t = raw.decode("utf-8")
        except UnicodeDecodeError:
            t = raw.decode("cp1252", "replace")
        self.path, self.cues = path, parse(t)
        self.starts = [c[0] for c in self.cues]
        try:
            self.shift = int(path.with_name(path.name + ".sync").read_text())
        except (OSError, ValueError):
            self.shift = 0

    def at(self, ms):
        ms -= self.shift
        n = bisect.bisect_right(self.starts, ms)
        return "\n".join(t for _, b, t in self.cues[max(0, n - 4):n] if ms < b)

    def later(self, ms):
        self.shift += ms
        self.path.with_name(self.path.name + ".sync").write_text(str(self.shift))


def where(pid, kind, item, lang):
    d = core.data_dir() / "subs"
    d.mkdir(exist_ok=True)
    return d / re.sub(r"[^A-Za-z0-9._-]", "_", f"{kind}-{pid}-{item}.{lang}.srt")


# ---------- OpenSubtitles ----------

class Refused(Exception):
    def __init__(self, code, said):
        super().__init__(f"OpenSubtitles returned HTTP {code}")
        self.code, self.said = code, said if isinstance(said, dict) else {}


_one = threading.Lock()
_in = {"who": None, "token": None, "at": 0, "home": None, "bad": None}


def _call(path, params=None, body=None, base=None, auth=None):
    # Sorted and lower case, as the service asks, or it sends each request round twice
    url = f"{base or API}/{path}" + ("?" + urllib.parse.urlencode(sorted((k, str(v).lower()) for k, v in params.items())) if params else "")
    h = {"Api-Key": KEY, "User-Agent": f"Streambox v1.0.{BUILD}", "Accept": "application/json", "Content-Type": "application/json"}
    if auth:
        h["Authorization"] = f"Bearer {auth}"
    for attempt in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, json.dumps(body).encode() if body else None, h), timeout=20) as r:
                return json.loads(r.read())
        except urllib.error.HTTPError as e:
            try:
                said = json.loads(e.read())
            except (ValueError, OSError):
                said = None
            if e.code != 429 and e.code < 500 or attempt == 2:
                raise Refused(e.code, said) from None
        time.sleep(1.5 * (attempt + 1))     # asked too quickly, or it's busy


def _login(user, word):
    r = _call("login", body={"username": user, "password": word})
    home = str(r.get("base_url") or "")
    _in.update(who=(user, word), token=r.get("token"), at=time.time(), bad=None, home=f"https://{home}/api/v1" if home.endswith("opensubtitles.com") and "/" not in home else None)
    return (r.get("user") or {}).get("allowed_downloads") or 0


def _sign_in(who):
    """Signs in if there's an account, which allows more downloads a day. Carries on without if that fails."""
    if not who or not all(who) or who == _in["bad"]:
        return None
    if _in["token"] and _in["who"] == who and time.time() - _in["at"] < 20 * 3600:
        return _in["token"]
    try:
        _login(*who)
        return _in["token"]
    except Refused as e:
        if e.code in (400, 401):
            _in["bad"] = who
        return None


def check(user, word):
    """Checks an account before it's kept. Returns how many downloads a day it allows."""
    try:
        with _one:
            return _login(user, word)
    except Refused as e:
        raise Trouble("OpenSubtitles didn't accept that username and password" if e.code in (400, 401) else str(e)) from None


def _best(r, w, lang, sure):
    """File numbers that fit, best first."""
    want, out = plain(w["title"]), []
    for x in r.get("data") or []:
        a = x.get("attributes") or {}
        f, files = a.get("feature_details") or {}, a.get("files") or []
        if len(files) != 1 or not files[0].get("file_id") or str(a.get("language")).lower() != lang or a.get("foreign_parts_only"):
            continue
        if w["episode"] is not None and (f.get("season_number") != w["season"] or f.get("episode_number") != w["episode"]):
            continue
        if not sure:
            titles = [f.get("parent_title")] + ([] if w["episode"] is not None else [f.get("title"), f.get("movie_name")])
            if not any(t and plain(t) == want for t in titles):
                continue
            if w["episode"] is None and w["year"] and f.get("year") and abs(int(f["year"]) - w["year"]) > 1:
                continue
        score = (not (a.get("machine_translated") or a.get("ai_translated")), not a.get("hearing_impaired"), (a.get("download_count") or 0) + (1_000_000 if a.get("from_trusted") else 0))
        out.append((score, files[0]["file_id"]))
    return [i for _, i in sorted(out, key=lambda o: o[0], reverse=True)]


def _search(w, lang):
    q = {"languages": lang, "type": "movie"}
    if w["episode"] is not None:
        q.update(type="episode", season_number=w["season"], episode_number=w["episode"])
    if w["tmdb"]:
        got = _best(_call("subtitles", {**q, "tmdb_id" if w["episode"] is None else "parent_tmdb_id": w["tmdb"]}), w, lang, True)
        if got:
            return got
    return _best(_call("subtitles", {**q, "query": w["title"], **({"year": w["year"]} if w["year"] and w["episode"] is None else {})}), w, lang, False)


def _download(i, to, who):
    t = _sign_in(who)
    body = {"file_id": i, "sub_format": "srt"}
    try:
        try:
            r = _call("download", body=body, base=_in["home"] if t else None, auth=t)
        except Refused as e:
            if e.code != 401 or not t:
                raise
            _in["token"] = None
            t = _sign_in(who)
            r = _call("download", body=body, base=_in["home"] if t else None, auth=t)
    except Refused as e:
        if e.code == 406:
            more = e.said.get("reset_time")
            raise Trouble("Today's subtitle downloads are used up" + (f". More in {more}" if more else "") + ("." if t else ". Signing in under Settings allows more.")) from None
        raise Trouble("OpenSubtitles didn't accept this app's key" if e.code in (401, 403) else str(e)) from None
    if not r.get("link"):
        raise Trouble("OpenSubtitles didn't send the file")
    with core.fetch(r["link"], 20) as f:
        raw = f.read()
    part = to.with_name(to.name + ".part")
    part.write_bytes(raw)
    if not File(part).cues:
        part.unlink()
        raise Trouble("Those subtitles couldn't be read")
    to.with_name(to.name + ".sync").unlink(missing_ok=True)
    part.replace(to)
    for old in sorted(to.parent.glob("*.srt"), key=lambda p: p.stat().st_mtime, reverse=True)[300:]:
        for p in (old, old.with_name(old.name + ".sync"), old.with_name(old.name + ".list")):
            p.unlink(missing_ok=True)


def fetch(w, lang, to, another=False, who=None):
    """Finds the best subtitles and saves them; with another, the next best after the ones there. False if there are none."""
    if not KEY:
        raise Trouble("This version of Streambox has no OpenSubtitles key yet")
    with _one:
        if to.exists() and not another:
            return True
        found, ids = to.with_name(to.name + ".list"), None      # the ones found, with the one in use first
        if another and found.exists():
            ids = json.loads(found.read_text())
        try:
            ids = (ids or _search(w, lang))[:12]
        except Refused as e:
            raise Trouble("OpenSubtitles didn't accept this app's key" if e.code in (401, 403) else str(e)) from None
        if not ids:
            return False
        if another:
            if len(ids) < 2:
                raise Trouble("No other version was found")
            ids = ids[1:] + ids[:1]
        _download(ids[0], to, who)
        found.write_text(json.dumps(ids))
        return True
