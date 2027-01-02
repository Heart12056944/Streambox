"""Streambox for PC: everything that isn't the window. Provider, guide, search, storage, recording."""
import base64
import gzip
import http.client
import json
import os
import re
import shutil
import socket
import sys
import tempfile
import threading
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from collections import deque
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

AGENT = "Streambox/1.0 (PC)"
REPO = "Heart12056944/Streambox"


def data_dir() -> Path:
    if os.environ.get("STREAMBOX_DATA"):
        d = Path(os.environ["STREAMBOX_DATA"])
    elif sys.platform == "win32":
        d = Path(os.environ.get("APPDATA", Path.home())) / "Streambox"
    else:
        d = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "streambox"
    d.mkdir(parents=True, exist_ok=True)
    return d


def video_dir() -> Path:
    d = Path(os.environ["STREAMBOX_DATA"]) / "video" if os.environ.get("STREAMBOX_DATA") else Path.home() / "Videos" / "Streambox"
    d.mkdir(parents=True, exist_ok=True)
    return d


def fetch(url, timeout=30, headers=None):
    return urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": AGENT, **(headers or {})}), timeout=timeout)


# ---------- Words: the same rule for search and alerts as in the phone app ----------

def words(text):
    t = text.lower()
    if not t.isascii():
        t = "".join(c for c in unicodedata.normalize("NFD", t) if not unicodedata.combining(c))
    return re.findall(r"[a-z0-9]+", t)


def same_word(a, b):
    if a == b:
        return True
    s, l = sorted((a, b), key=len)
    return len(s) > 2 and l in (s + "s", s + "es")


def title_has(title, want, typing=False):
    """Every word has to be in the title; the last may be unfinished while typing."""
    have = words(title)
    return bool(want) and all(
        any(same_word(q, w) or (typing and i == len(want) - 1 and w.startswith(q)) for w in have) for i, q in enumerate(want))


def query_matches(query, title):
    """An alert's query, as the phone app stores it: alternatives with |, phrases in quotes."""
    have = words(title)

    def phrase(p):
        return any(all(same_word(q, have[at + k]) if k == len(p) - 1 else q == have[at + k] for k, q in enumerate(p))
                   for at in range(len(have) - len(p) + 1))
    for alt in query.split("|"):
        parts = []
        for quoted, plain in re.findall(r'"([^"]+)"|([^\s"]+)', alt):
            parts += [words(quoted)] if quoted else [[w] for w in words(plain)]
        parts = [p for p in parts if p]
        if parts and all(phrase(p) for p in parts):
            return True
    return False


def name_event(name):
    """'NHL 02 : Dallas Stars @ Ottawa Senators' -> ('NHL 02', 'Dallas Stars @ Ottawa Senators')."""
    m = re.match(r"^(.{1,30}?\d{1,3})\s*[:|\-–]\s*(.*)$", name.strip())
    if not m:
        return None
    title = m[2].strip()
    if title and sum(c.isalpha() for c in title) < 5:
        return None
    return m[1].strip(), title


# Finding every channel with the same thing on. Kept in step with SameShow.kt in the phone and TV app.

_MONTH = r"(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)"
_BETWEEN = re.compile(r"\s*@\s*|\s+(?:vs?\.?|at)\s+", re.I)
_PARTS = re.compile(r"\s*[|–—]\s*|\s+-\s+|\s*:\s+|,\s+")
_EXTRAS = re.compile(
    r"\([^)]*\)|\[[^\]]*\]|\b(?:[UF]?HD|SD|[48]K|HEVC|\d{2}FPS)\b"
    r"|\b\d{1,2}(?::\d{2}\s*(?:[AP]M)?|\s*[AP]M)(?:\s*(?:ET|EST|EDT|CT|CST|CDT|MT|MST|MDT|PT|PST|PDT|GMT|UTC|UK|BST|CET|CEST))?\b"
    rf"|\b{_MONTH}[a-z]*\.?\s+\d{{1,2}}\b|\b\d{{1,2}}\s+{_MONTH}[a-z]*\b|\b\d{{4}}-\d{{2}}-\d{{2}}\b", re.I)
_CLUBS = {"fc", "cf", "sc", "afc", "hc", "club"}
# Words that many teams' names end in
_SHARED = {"united", "city", "state", "town", "county", "university", "rovers", "wanderers", "athletic"}
# Titles that say too little to be the same show
_VAGUE = {"nhl hockey", "nba basketball", "nfl football", "mlb baseball", "mls soccer", "college football", "college basketball", "hockey", "basketball",
          "football", "baseball", "soccer", "sports", "live", "news", "local news", "movie", "paid programming", "programming", "to be announced", "tba",
          "off air", "no information", "no epg info", "no data", ""}


def game_in(title):
    """Who's playing whom, if the title says so: 'NHL Hockey : Dallas Stars at Ottawa Senators'."""
    halves = _BETWEEN.split(_EXTRAS.sub(" ", title), maxsplit=2)
    if len(halves) < 2:
        return None
    a, b = ([w for w in ([x for x in words(p) if x not in _CLUBS] for p in _PARTS.split(h)) if w] for h in halves[:2])
    return (a[-1], b[0]) if a and b and len(a[-1]) < 7 and len(b[0]) < 7 else None


def _like(a, b):
    """2: the same team. 1: could be, if the other team is surely the same."""
    s, l = sorted((a, b), key=len)
    if s == l or len(s) > 1 and set(s) <= set(l):
        return 2
    end = same_word(s[-1], l[-1]) and s[-1] not in _SHARED
    if len(s) == 1:
        return 2 if end else int(s[0] in l)
    if not end:
        return 0

    def short(x, y):    # "NY Rangers" is "New York Rangers", but the Carolina Panthers aren't the Florida Panthers
        return len(x) == 2 and len(y) > 2 and x[0] == "".join(w[0] for w in y[:-1])
    return 2 if short(s, l) or short(l, s) else 1


def same_game(a, b):
    return max(_like(a[0], b[0]) + _like(a[1], b[1]), _like(a[0], b[1]) + _like(a[1], b[0])) >= 3


def name_days(name, now):
    """How many days from today the date in a channel's name is, or 0 if it has none."""
    m = re.search(rf"\b({_MONTH})[a-z]*\.?\s+(\d{{1,2}})\b", name, re.I)
    d = (m[1], m[2]) if m else None
    if not d and (m := re.search(rf"\b(\d{{1,2}})\s+({_MONTH})", name, re.I)):
        d = (m[2], m[1])
    if not d:
        return 0
    today = datetime.fromtimestamp(now).date()
    try:
        days = [(datetime.strptime(f"{y} {d[0].title()} {d[1]}", "%Y %b %d").date() - today).days for y in (today.year - 1, today.year, today.year + 1)]
    except ValueError:
        return 0
    return min(days, key=abs)


# ---------- Storage ----------

class Store:
    """One small file, using the phone app's names so its backups can be opened here."""

    def __init__(self):
        self.path = data_dir() / "settings.json"
        self.lock = threading.RLock()
        try:
            self.d = json.loads(self.path.read_text("utf-8"))
        except (OSError, ValueError):
            self.d = {}

    def get(self, key, default=None):
        return self.d.get(key, default)

    def set(self, key, value):
        with self.lock:
            self.d[key] = value
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self.d, ensure_ascii=False), "utf-8")
            os.replace(tmp, self.path)

    @property
    def profiles(self):
        return self.get("profiles", [])

    def save_profile(self, p):
        self.set("profiles", [x for x in self.profiles if x["id"] != p["id"]] + [p])

    def favs(self, pid, kind):
        return set(self.get(f"fav_{pid}|{kind}", []))

    def toggle_fav(self, pid, kind, item):
        self.set(f"fav_{pid}|{kind}", sorted(self.favs(pid, kind) ^ {item}))

    def own(self, pid):
        return self.get(f"own_{pid}", [])

    def toggle_own(self, pid, cid, stream):
        cats = json.loads(json.dumps(self.own(pid)))
        for c in cats:
            if c["id"] == cid:
                c["channels"].remove(stream) if stream in c["channels"] else c["channels"].append(stream)
        self.set(f"own_{pid}", cats)

    def add_own(self, pid, name):
        for c in self.own(pid):
            if c["name"].lower() == name.strip().lower():
                return c["id"]
        c = {"id": "own:" + str(uuid.uuid4()), "name": name.strip(), "channels": []}
        self.set(f"own_{pid}", self.own(pid) + [c])
        return c["id"]

    def progress(self, kind, item):
        return self.get("progress_pc", {}).get(f"{kind}|{item}", 0)

    def save_progress(self, kind, item, pos, dur):
        p = dict(self.get("progress_pc", {}))
        k = f"{kind}|{item}"
        if pos < 30_000 or (dur and pos > dur * 0.95):
            p.pop(k, None)
        else:
            p[k] = pos
        self.set("progress_pc", p)

    def import_backup(self, path):
        """Opens a backup saved by the phone app. Returns the profile names."""
        b = json.loads(Path(path).read_text("utf-8"))
        if b.get("app") != "streambox":
            raise ValueError("That isn't a Streambox backup file")
        s = b.get("strings", {})
        profiles = [{**p, "name": p.get("name", "My IPTV")} for p in json.loads(s.get("profiles", "[]"))]
        if not profiles:
            raise ValueError("The backup has no profiles in it")
        self.set("profiles", profiles)
        for k, v in s.items():
            if k.startswith(("own_", "topics")):
                self.set(k, json.loads(v))
            elif k.startswith("subs_"):
                self.set(k, v)
        for k, v in b.get("sets", {}).items():
            if k.startswith("fav_"):
                self.set(k, sorted(v))
        return [p["name"] for p in profiles]


# ---------- Provider ----------

# ---------- Multiscreen places ----------
# A place is {"ch": channel id or None, "next": {"ch", "title", "start", "end"} or None, "more": [what is queued after that], "since": when it last changed}

MOST = 4


def places_from(saved):
    """What was saved, or the plain list of channels that earlier versions saved."""
    if isinstance(saved, list):
        saved = {"places": [{"ch": c} for c in saved]}
    return [{"ch": x.get("ch"), "next": x.get("next"), "more": x.get("more") or [], "since": x.get("since", 0)} for x in (saved or {}).get("places", [])][:MOST]


def swap_places(places, a, b):
    """Two pictures trade places, each with its queue."""
    out = list(places)
    out[a], out[b] = out[b], out[a]
    return out


def free_place(places):
    """An open place, or the one that has gone longest without a change."""
    for i, x in enumerate(places):
        if not x["ch"] and not x["next"]:
            return i
    return len(places) if len(places) < MOST else min(range(len(places)), key=lambda i: places[i]["since"])


def queue_of(place):
    """Everything queued for a place, soonest first."""
    return ([place["next"]] if place["next"] else []) + place.get("more", [])


def with_queue(place, q):
    return {**place, "next": q[0] if q else None, "more": q[1:]}


def put_place(places, i, ch, show=None, at=None):
    """Puts a channel in place i now, or queues show there. A channel that's already showing trades places. A place keeps its queue."""
    out = [dict(x) for x in places]
    while len(out) <= i:
        out.append({"ch": None, "next": None, "more": [], "since": 0})
    if show:
        n = {"ch": ch, "title": show[2], "start": show[0], "end": show[1]}
        out[i] = with_queue(out[i], sorted([x for x in queue_of(out[i]) if x["start"] != n["start"]] + [n], key=lambda x: x["start"]))
    else:
        was = next((k for k, x in enumerate(out) if x["ch"] == ch), None)
        if was is not None and was != i:
            out[was].update(ch=out[i]["ch"], since=out[i]["since"])
        out[i]["ch"] = ch
    out[i]["since"] = at or time.time()
    return out


ASK_BEFORE, HOLD_FOR = 30, 15 * 60      # seconds: when to ask before a switch, and how long "Keep watching" puts it off


def when(n):
    """When something queued takes over: its start, or later if it was put off."""
    return max(n["start"], n.get("hold", 0))


def asks(places, now=None):
    """What's about to take over from something that's showing, as (place, programme)."""
    now, showing, out = now or time.time(), {x["ch"] for x in places}, []
    for i, x in enumerate(places):
        n = [n for n in queue_of(x) if when(n) - ASK_BEFORE <= now < when(n) and n["end"] > now and n["ch"] not in showing]
        if x["ch"] and n:
            out.append((i, n[-1]))
    return out


def hold_place(places, i, n, now=None):
    """Keeps what's showing, and asks again later while the programme is still on."""
    until = min(max(now or time.time(), n["start"]) + HOLD_FOR, n["end"])
    return [with_queue(x, [{**q, "hold": until} if q == n else q for q in queue_of(x)]) if k == i else x for k, x in enumerate(places)]


def take_place(places, i, n):
    """Switches to something queued without waiting."""
    return [with_queue(x, [q for q in queue_of(x) if q["start"] > n["start"]]) if k == i else x for k, x in enumerate(put_place(places, i, n["ch"]))]


def due_places(places, now=None):
    """Switches places whose next programme has started, and forgets any that are already over."""
    now, out = now or time.time(), [dict(x) for x in places]
    if not any(when(n) <= now for x in places for n in queue_of(x)):
        return places
    for i, x in enumerate(out):
        q = queue_of(x)
        started = [n for n in q if when(n) <= now < n["end"]]
        if started and all(o["ch"] != started[-1]["ch"] for o in out):
            x.update(ch=started[-1]["ch"], since=time.time())
        # no going back to an earlier one that was put off
        out[i] = with_queue(x, [n for n in q if when(n) > now and not (started and n["start"] <= started[-1]["start"])])
    return [x for x in out if x["ch"] or x["next"]]


class ProviderError(Exception):
    pass


class Provider:
    def __init__(self, p):
        self.p = p
        s = p["serverUrl"].strip().rstrip("/")
        self.base = s if "://" in s else "http://" + s
        self.cache = {}
        self.epg_cache = {}

    def call(self, action=None, **kw):
        q = {"username": self.p["username"], "password": self.p["password"], **({"action": action} if action else {}), **kw}
        try:
            with fetch(f"{self.base}/player_api.php?{urllib.parse.urlencode(q)}", 60) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            raise ProviderError(f"The server returned HTTP {e.code}")
        except ValueError:
            raise ProviderError("The server didn't send valid data. Is this an Xtream Codes address?")
        except OSError as e:
            raise ProviderError(f"Couldn't reach the server ({getattr(e, 'reason', e)})")

    def account(self):
        a = self.call()
        u = a.get("user_info") if isinstance(a, dict) else None
        if not u or str(u.get("auth", 1)) == "0":
            raise ProviderError("The server didn't accept that username and password")
        return u

    def list(self, action):
        if action not in self.cache:
            seen, out = set(), []
            data = self.call(action)
            for x in data if isinstance(data, list) else []:
                k = str(x.get("stream_id") or x.get("series_id") or x.get("category_id"))
                if k not in seen and isinstance(x, dict):
                    seen.add(k)
                    x["_id"] = k
                    x["name"] = str(x.get("name") or x.get("category_name") or "")
                    out.append(x)
            self.cache[action] = out
        return self.cache[action]

    def epg(self, stream):
        """[(start, end, title)] for one channel, from the server."""
        at, got = self.epg_cache.get(stream, (0, []))
        if time.time() - at < 1800:
            return got
        out = []
        try:
            for e in (self.call("get_short_epg", stream_id=stream, limit=30) or {}).get("epg_listings", []):
                try:
                    t = base64.b64decode(e.get("title", ""), validate=True).decode("utf-8")
                except ValueError:
                    t = e.get("title", "")
                out.append((int(e["start_timestamp"]), int(e["stop_timestamp"]), t))
        except (ProviderError, KeyError, ValueError, AttributeError):
            pass
        self.epg_cache[stream] = (time.time(), sorted(out))
        return self.epg_cache[stream][1]

    def url(self, kind, item, ext="ts"):
        u, w = (urllib.parse.quote(self.p[k], safe="") for k in ("username", "password"))
        return f"{self.base}/{kind}/{u}/{w}/{item}.{ext}"

    def xmltv_url(self):
        return f"{self.base}/xmltv.php?" + urllib.parse.urlencode({"username": self.p["username"], "password": self.p["password"]})


# ---------- Guide ----------

class Guide:
    """The provider's whole TV guide for the next day and a half, kept in a file between runs."""

    def __init__(self, provider):
        self.provider = provider
        self.path = data_dir() / f"guide_{re.sub(r'[^A-Za-z0-9-]', '', provider.p['id'])}.json.gz"
        self.shows = {}     # channel id -> [(start, end, title)]
        self.status = ""
        self.busy = False
        try:
            with gzip.open(self.path, "rt", encoding="utf-8") as f:
                self.shows = {k: [tuple(x) for x in v] for k, v in json.load(f).items()}
        except (OSError, ValueError, EOFError):
            pass

    def age_hours(self):
        return (time.time() - self.path.stat().st_mtime) / 3600 if self.path.exists() else 1e9

    def refresh(self, force=False):
        if self.busy or (not force and self.shows and self.age_hours() < 8):
            return False
        self.busy = True
        self.status = "Downloading the TV guide…"
        got, titles, n, cut = {}, {}, 0, None
        now = time.time()
        try:
            with fetch(self.provider.xmltv_url(), 180) as r:
                src = r
                if r.headers.get("Content-Encoding") == "gzip" or r.headers.get("Content-Type", "").endswith("gzip"):
                    src = gzip.GzipFile(fileobj=r)
                root = None
                try:
                    for ev, el in ET.iterparse(src, events=("start", "end")):
                        if root is None:
                            root = el
                        if ev == "end" and el.tag == "programme":
                            n += 1
                            if n % 5000 == 0:
                                self.status = f"Downloading the TV guide: {n:,} listings so far"
                            s, e = xmltv_time(el.get("start")), xmltv_time(el.get("stop"))
                            t = (el.findtext("title") or "").strip()
                            if t and s < now + 36 * 3600 and e > now - 3600 and e > s:
                                got.setdefault((el.get("channel") or "").lower(), []).append((s, e, titles.setdefault(t, t)))
                            root.clear()
                except (ET.ParseError, OSError) as e:
                    cut = e
        except OSError as e:
            cut = e
        self.busy = False
        if not got:
            self.status = f"The TV guide isn't available ({cut or 'it was empty'})"
            return False
        self.shows = {k: sorted(set(v)) for k, v in got.items()}
        with gzip.open(self.path, "wt", encoding="utf-8") as f:
            json.dump(self.shows, f)
        if cut:     # use what arrived, but fetch a full one next time
            os.utime(self.path, (now - 9 * 3600,) * 2)
        self.status = "The guide download was cut off, so some channels are missing" if cut else ""
        return True

    def for_channel(self, ch):
        return self.shows.get(str(ch.get("epg_channel_id") or "").lower(), [])

    def search(self, channels, text, typing=True):
        """[(start, end, title, channel)] for every channel with a match, on now or later, soonest first."""
        want, now = words(text), time.time()
        if not want:
            return []
        known, out = {}, []

        def has(t):
            if t not in known:
                known[t] = title_has(t, want, typing)
            return known[t]
        for ch in channels:
            hits = [(s, e, t, ch) for s, e, t in self.for_channel(ch) if e > now and has(t)]
            if not hits:
                ev = name_event(ch["name"])
                if ev and ev[1] and has(ev[1]):
                    hits = [(None, None, ev[1], ch)]
            out += hits
        return sorted(out, key=lambda h: (h[0] is None, h[0] or 0, h[3]["name"]))


def same_show(guide, channels, me, epg=(), now=None):
    """
    Every channel showing what me is, itself included, in the provider's order. Goes by the guide and by games
    written in channel names. epg is the channel's own listing, if the guide hasn't got it. None if what's on isn't known.
    """
    now = now or time.time()

    def on(shows):
        return next((t for s, e, t in shows if s <= now < e), None)
    mine = on(guide.for_channel(me)) or on(epg)
    games = [g for g in (game_in(me["name"]), mine and game_in(mine)) if g][:1]     # its own name knows best
    title = words(mine or "")
    if games or " ".join(title) in _VAGUE:      # a game says more than a title
        title = None
    if not games and not title:
        return None

    def fits(ch):
        t = on(guide.for_channel(ch))
        if t and title and words(t) == title:
            return True
        g = game_in(t) if t and games else None
        if g and any(same_game(x, g) for x in games):
            return True
        g = game_in(ch["name"]) if games else None
        return bool(g and any(same_game(x, g) for x in games) and abs(name_days(ch["name"], now)) < 2)    # they meet again another day
    return [c for c in channels if c["_id"] == me["_id"] or fits(c)][:60]


_days = {}


def xmltv_time(s):
    if not s or len(s) < 14:
        return 0
    try:
        d = s[:8]
        if d not in _days:
            _days[d] = int(datetime(int(d[:4]), int(d[4:6]), int(d[6:]), tzinfo=timezone.utc).timestamp())
        off = s[14:].strip()
        shift = (int(off[1:3]) * 60 + int(off[3:5])) * 60 * (-1 if off[0] == "-" else 1) if len(off) >= 5 else 0
        return _days[d] + int(s[8:10]) * 3600 + int(s[10:12]) * 60 + int(s[12:14]) - shift
    except ValueError:
        return 0


# ---------- Relay ----------

class Relay:
    """
    The player reads everything through here, on this PC only. It reconnects live channels that drop,
    names the app properly to the provider, and copies a channel being watched into a recording, so
    watching and recording the same channel takes one connection rather than two.
    """

    def __init__(self):
        self.items = {}
        self.taps = {}      # url -> list of functions given each piece of a live channel
        self.live = set()   # live urls being read for a player now
        self.lock = threading.Lock()
        shutil.rmtree(data_dir() / "live", ignore_errors=True)      # left over from a crash
        relay = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def do_GET(self):
                path, _, at = self.path.partition("?at=")
                it = relay.items.get(path.strip("/").split(".")[0])
                if not it:
                    return self.send_error(404)
                self.close_connection = True
                try:
                    relay.stream(self, it[0], it[2], int(at or 0)) if it[1] else relay.file(self, it[0], it[2])
                except (ConnectionError, TimeoutError):
                    pass
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def add(self, url, live, back=0):
        """back: begin a live channel that many seconds before the newest, if the provider still has it."""
        key = uuid.uuid4().hex
        self.items[key] = (url, live, {"stop": False, "error": "", "back": back})
        return key, f"http://127.0.0.1:{self.server.server_port}/{key}.{'ts' if live else url.rsplit('.', 1)[-1][:4]}"

    def drop(self, key):
        if key in self.items:
            state = self.items.pop(key)[2]
            state["stop"] = True
            hang_up(state.get("open"))
            if state.get("ahead"):
                state["ahead"].stop()
            if state.get("saved"):
                state["saved"].close()

    def error(self, key):
        return self.items[key][2]["error"] if key in self.items else ""

    def file(self, h, url, state):
        rng = h.headers.get("Range")
        if state.get("ahead"):      # the player has skipped elsewhere
            state["ahead"].stop()
        try:
            r = fetch(url, 20, {"Range": rng} if rng else None)
        except urllib.error.HTTPError as e:
            return h.send_error(e.code)
        ahead = state["ahead"] = Ahead(url, r)
        if state["stop"]:
            ahead.stop()
        try:
            h.send_response(r.status)
            for k in ("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"):
                if r.headers.get(k):
                    h.send_header(k, r.headers[k])
            h.send_header("Connection", "close")
            h.end_headers()
            while (d := ahead.next()) is not None:
                h.wfile.write(d)
        finally:
            ahead.stop()

    def saved(self, key):
        """What's kept of a live channel, for pausing and rewinding it."""
        return self.items[key][2].get("saved") if key in self.items else None

    def stream(self, h, url, state, at):
        """Sends a live channel to the player from byte at of what's been saved, on into whatever comes next."""
        with self.lock:
            saved = state.get("saved")
            if not saved and not state["stop"]:
                saved = state["saved"] = Saved()
                threading.Thread(target=self.keep, args=(url, state, saved), daemon=True).start()
        if not saved:
            return h.send_error(404)
        h.send_response(200)
        h.send_header("Content-Type", "video/mp2t")
        h.send_header("Connection", "close")
        h.end_headers()
        first = at
        while True:
            stop = saved.cut_after(first)       # the player has to open what comes after that afresh
            if stop and at >= stop[1]:
                return
            d = saved.read(at, patience=1)
            if d is None:
                return
            if not d:       # nothing new: an empty packet, or the player gives up after a few seconds of silence
                h.wfile.write(NOTHING)
                continue
            stop = saved.cut_after(first)
            if stop:
                d = d[:max(stop[1] - at, 0)]
            h.wfile.write(d)
            at += len(d)

    def keep(self, url, state, saved):
        """The one connection for a channel being watched, however far back the player is."""
        self.live.add(url)
        try:
            for piece in live_pieces(url, lambda: state["stop"], lambda e: state.update(error=e), lambda r: state.update(open=r), state["back"], saved.cut):
                for t in list(self.taps.get(url, [])):
                    t(piece)
                saved.add(piece)
        finally:
            self.live.discard(url)
            saved.close()


class Ahead:
    """Reads a movie as fast as it comes, up to a good few minutes ahead, and picks up where it was if the connection drops."""
    MOST = 200_000_000
    PATIENCE = 90   # seconds to go on trying

    def __init__(self, url, r):
        self.url, self.r, self.got, self.size, self.done, self.stopped = url, r, deque(), 0, False, False
        where = re.match(r"bytes (\d+)-(\d+)", r.headers.get("Content-Range") or "")
        length = r.headers.get("Content-Length")
        self.at = int(where[1]) if where else 0
        self.end = int(where[2]) + 1 if where else int(length) if length else None
        self.more = threading.Condition()
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        last = time.time()
        while not self.stopped:
            try:
                if self.r is None:
                    self.r = fetch(self.url, 10, {"Range": f"bytes={self.at}-"})
                    if self.at and self.r.status != 206:
                        break       # can't be asked for the rest
                    if self.stopped:
                        break
                while not self.stopped and (d := self.r.read1(256 * 1024)):
                    last = time.time()
                    answer_within(self.r, 8)    # it has begun, so from here on silence means it's gone
                    with self.more:
                        self.got.append(d)
                        self.size += len(d)
                        self.at += len(d)
                        self.more.notify_all()
                        while self.size > self.MOST and not self.stopped:
                            self.more.wait(1)
                            last = time.time()
                if self.end is None or self.at >= self.end:
                    break
            except urllib.error.HTTPError as e:
                if e.code < 500:
                    break
            except (OSError, ValueError, http.client.HTTPException):
                pass
            self.close()
            if time.time() - last > self.PATIENCE:
                break
            with self.more:
                if not self.stopped:
                    self.more.wait(1)
        self.close()
        with self.more:
            self.done = True
            self.more.notify_all()

    def next(self):
        with self.more:
            while not self.got and not self.done and not self.stopped:
                self.more.wait(1)
            if self.stopped or not self.got:
                return None
            d = self.got.popleft()
            self.size -= len(d)
            self.more.notify_all()
            return d

    def close(self):
        r, self.r = self.r, None
        if r:
            hang_up(r)
            r.close()

    def stop(self):
        self.stopped = True
        hang_up(self.r)
        with self.more:
            self.got.clear()
            self.more.notify_all()


class Saved:
    """The last part of a live channel, on disk, with where its pictures begin on the channel's own clock (ms)."""
    PIECE = 188 * 20_000    # about 4 MB

    def __init__(self):
        self.dir = Path(tempfile.mkdtemp(prefix="live-", dir=saved_dir()))
        self.room = max(40_000_000, min(2_000_000_000, (shutil.disk_usage(self.dir).free - 500_000_000) // 4))
        self.more = threading.Condition()
        self.old, self.new, self.start, self.end = [], bytearray(), 0, 0     # old: (first byte, size, file)
        self.marks, self.clock, self.pcr, self.pid, self.noted, self.closed, self.count = [], 0, None, None, -1, False, 0
        self.cuts = []      # where the player has to start afresh: another kind of picture, or time (clock, byte)

    def add(self, d):
        with self.more:
            flags = d[3::188]
            for k, f in enumerate(flags):
                if f & 0x20:
                    self.look(d, k * 188)
            self.new += d
            self.end += len(d)
            self.more.notify_all()
            if len(self.new) < self.PIECE:
                return
            full, first, self.new = bytes(self.new), self.start, bytearray()
            f = self.dir / f"{self.count}.ts"
            self.count += 1
            try:
                f.write_bytes(full)
                self.old.append((first, len(full), f))
            except OSError:     # no room: only what comes next can be shown
                f.unlink(missing_ok=True)
            self.start = self.end
            while self.old and sum(o[1] for o in self.old) > self.room:
                self.old.pop(0)[2].unlink(missing_ok=True)
            first = self.old[0][0] if self.old else self.start
            self.marks = [m for m in self.marks if m[1] >= first] or self.marks[-1:]

    def look(self, d, i):
        if d[i] != 0x47 or not d[i + 4]:
            return
        flags, pid = d[i + 5], (d[i + 1] & 31) << 8 | d[i + 2]
        if flags & 0x10 and self.pid in (None, pid):
            self.pid = pid
            v = (d[i + 6] << 25 | d[i + 7] << 17 | d[i + 8] << 9 | d[i + 9] << 1 | d[i + 10] >> 7) // 90
            step = v - self.pcr if self.pcr is not None else 0
            self.pcr = v
            if 0 <= step <= 10_000:
                self.clock += step
            else:       # the channel's clock started over, and the player would wait for the old time to come round
                self.clock += 40
                # Just after another cut there's nothing between the two to open, so it's the same one
                if not self.cuts or self.end + i - self.cuts[-1][1] > 64 * 1024:
                    self.noted = self.clock
                    self.marks.append((self.clock, self.end + i, True))
                    self.cuts.append((self.clock, self.end + i))
        key = bool(flags & 0x40) and pid == self.pid
        if key or self.clock - self.noted >= 500 or self.noted < 0:
            self.marks.append((self.clock, self.end + i, key))
            self.noted = self.clock

    def cut(self):
        """What comes next is a different kind of picture."""
        with self.more:
            self.pid = None
            self.clock += 40
            self.noted = self.clock
            self.marks.append((self.clock, self.end, True))
            self.cuts.append((self.clock, self.end))

    def cut_after(self, at):
        return next((c for c in list(self.cuts) if c[1] > at), None)

    @property
    def begin(self):
        return self.marks[0][0] if self.marks else 0

    def mark(self, t):
        """The last picture at or before t that can be shown by itself."""
        with self.more:
            back = [m for m in self.marks if m[0] <= t]
            if not back:
                return self.marks[0] if self.marks else (0, 0, True)
            return next((m for m in reversed(back) if m[2] and back[-1][0] - m[0] < 12_000), back[-1])

    def read(self, at, most=256 * 1024, patience=None):
        """The bytes from there, waiting at the live end: none after patience seconds. None once it's closed."""
        till = time.time() + (patience or 1e9)
        with self.more:
            while at >= self.end and not self.closed:
                if time.time() >= till:
                    return b""
                self.more.wait(1)
            if self.closed:
                return None
            if at >= self.start:
                return bytes(self.new[at - self.start:at - self.start + most])
            o = next((o for o in self.old if o[0] <= at < o[0] + o[1]), None)
        if not o:
            return self.read(self.old[0][0] if self.old else self.start, most, patience)      # no longer kept: the oldest that is
        try:
            with open(o[2], "rb") as f:
                f.seek(at - o[0])
                return f.read(most)
        except OSError:
            return None

    def close(self):
        with self.more:
            self.closed = True
            self.more.notify_all()
        shutil.rmtree(self.dir, ignore_errors=True)


def saved_dir():
    d = data_dir() / "live"
    d.mkdir(parents=True, exist_ok=True)
    return d


def hang_up(r):
    """Closes a connection straight away, even while something is waiting to read from it."""
    try:
        r.fp.raw._sock.shutdown(socket.SHUT_RDWR)
    except (AttributeError, OSError):
        pass    # already closed


def answer_within(r, secs):
    """From here on, that long a silence counts as the connection being gone."""
    try:
        r.fp.raw._sock.settimeout(secs)
    except AttributeError:
        pass    # already closed


NOTHING = b"\x47\x1f\xff\x10" + b"\xff" * 184     # a packet that players skip


def whole_packets(d):
    """The whole 188-byte packets in d, and what's left over. Finds its place again if the channel was cut mid-packet."""
    n = len(d) // 188
    if d[:n * 188:188].count(0x47) == n:
        return d[:n * 188], d[n * 188:]
    out, i = [], 0
    while i + 188 <= len(d):
        if d[i] == 0x47 and (i + 188 == len(d) or d[i + 188] == 0x47):
            out.append(d[i:i + 188])
            i += 188
        else:
            i = d.find(b"\x47", i + 1)
            if i < 0:
                return b"".join(out), b""
    return b"".join(out), d[i:]


def live_pieces(url, stopped, trouble=lambda e: None, opened=lambda r: None, back=0, cut=lambda: None):
    """
    Endless pieces of a live channel, in whole 188-byte packets, reconnecting as needed. With back it begins that
    many seconds before the newest if it can. cut is called before the first piece in another quality.
    """
    fails, last, worked = 0, -1, False
    hls = bool(back) and url.endswith(".ts")        # only channels sent in pieces can be fetched from further back
    half, done = -1, 0                              # the piece that's partly here, and how many of its bytes
    kinds, pick, slow, fast, changed, up, trial = [], 0, 0, 0, 0.0, 0.0, 20
    top = url[:-3] + ".m3u8" if url.endswith(".ts") else url
    listing = top
    while not stopped() and fails < 25:
        # A channel sends all the time, so silence means the connection is gone. Some take a while to begin, though.
        wait = 8 if worked else 20
        try:
            if not hls:
                with fetch(url, wait) as r:
                    opened(r)
                    left, first = b"", True
                    while not stopped():
                        d = r.read1(64 * 1024)
                        if not d:
                            break
                        if first:
                            if d[0] != 0x47:
                                hls = True
                                break
                            answer_within(r, 8)
                        first, fails, worked = False, 0, True
                        trouble("")
                        d = left + d
                        out, left = whole_packets(d)
                        if out:
                            yield out
                if hls:
                    continue
                raise OSError("the stream stopped")
            # Providers that only send channels in short pieces
            while not stopped():
                with fetch(listing, wait) as r:
                    opened(r)
                    base, lines = r.url, [x.strip() for x in r.read().decode("utf-8", "replace").splitlines()]
                variants = [(int((re.search(r"[:,]BANDWIDTH=(\d+)", l) or [0, 0])[1]), urllib.parse.urljoin(base, lines[i + 1]), "RESOLUTION=" in l)
                            for i, l in enumerate(lines[:-1]) if l.startswith("#EXT-X-STREAM-INF")]
                if variants:
                    kinds = sorted(v for v in variants if v[2] or not any(x[2] for x in variants))     # not the ones with only sound
                    if not worked:
                        pick = (len(kinds) - 1) // 2 if back else len(kinds) - 1
                    pick = min(pick, len(kinds) - 1)
                    listing = kinds[pick][1]
                    continue
                head = {l.split(":")[0]: l.split(":", 1)[1] for l in lines if l.startswith("#EXT-X-") and ":" in l}
                target = float(head.get("#EXT-X-TARGETDURATION", 6))
                parts, length = [], target
                for l in lines:
                    if l.startswith("#EXTINF:"):
                        length = float((re.match(r"[\d.]+", l[8:]) or [target])[0])
                    elif l and not l.startswith("#"):
                        parts.append((l, length))
                if not parts:
                    raise OSError("empty playlist")
                seq = int(head.get("#EXT-X-MEDIA-SEQUENCE", 0))
                if last >= seq + len(parts) or last < 0:
                    n = 0
                    while n < len(parts) and (n < 3 or sum(x[1] for x in parts[-n:]) < back):
                        n += 1
                    last, half = seq + len(parts) - n - 1, -1
                other = False
                for i, (p, length) in enumerate(parts):
                    if seq + i <= last or stopped():
                        continue
                    had = done if half == seq + i else 0
                    half, done, began, left = seq + i, had, time.time(), b""
                    try:
                        with fetch(urllib.parse.urljoin(base, p), wait, {"Range": f"bytes={had}-"} if had else None) as r:
                            opened(r)
                            sending = time.time()
                            got, skip, size = 0, had if had and r.status != 206 else 0, r.headers.get("Content-Length")
                            while d := r.read1(64 * 1024):
                                got += len(d)
                                fails, worked = 0, True
                                trouble("")
                                if skip:
                                    d, skip = d[skip:], max(skip - len(d), 0)
                                    if not d:
                                        continue
                                out, left = whole_packets(left + d)
                                done += len(d)
                                if out:
                                    yield out
                                if stopped():
                                    return
                            if size and got < int(size):
                                raise OSError("a piece stopped halfway")
                    except urllib.error.HTTPError as e:
                        if e.code != 416 or not had:
                            raise
                    except (OSError, http.client.HTTPException):
                        done -= len(left)       # the start of a packet, to be fetched again
                        raise
                    last, half = seq + i, -1
                    took = max(time.time() - began, 0.001)
                    if had or len(kinds) < 2:
                        continue
                    rate = got * 8 / max(time.time() - sending, 0.02)       # without the wait for an answer, which weighs heavily on small pieces
                    slow = slow + 1 if took > 0.9 * length else 0
                    fast = fast + 1 if pick < len(kinds) - 1 and rate > 1.5 * kinds[pick + 1][0] and took < length / 3 else 0
                    if pick and (slow >= 2 or took > 1.5 * length):
                        pick = min(max([k for k, v in enumerate(kinds) if v[0] * 1.25 < rate], default=0), pick - 1)
                        if time.time() - up < 60:       # that was too much, so wait longer before trying it again
                            trial = min(trial * 3, 300)
                    elif fast >= 4 and time.time() - changed > trial:
                        pick, up = pick + 1, time.time()
                    else:
                        continue
                    slow, fast, changed, listing, other = 0, 0, time.time(), kinds[pick][1], True
                    cut()
                    break
                if not other:
                    time.sleep(min(max(target, 2), 10) / 2)
        except (OSError, ValueError, http.client.HTTPException) as e:
            fails += 1
            listing = top
            code = getattr(e, "code", None)
            if back and hls and not worked and fails == 1 and url.endswith(".ts"):
                hls = False     # this provider doesn't send pieces
                continue
            trouble("The provider refused the stream. Your account may have reached its connection limit." if code in (401, 403)
                    else f"The provider returned HTTP {code}" if code else f"Reconnecting: {e}")
            if fails % 6 == 0 if worked else fails == 3:
                hls = not hls
            for _ in range(min(fails, 5) * 4):
                if stopped():
                    return
                time.sleep(0.25)


# ---------- Recording ----------

class Recorder:
    """Recordings, now or at a set time while the app is open."""

    def __init__(self, store, relay, provider_for):
        self.store, self.relay, self.provider_for = store, relay, provider_for
        self.running = {}
        now = time.time()
        for r in self.all():
            if r["status"] == "recording":
                self.update(r["id"], status="done" if Path(r["path"]).exists() and Path(r["path"]).stat().st_size > 50_000 else "failed")
            elif r["status"] == "scheduled" and r["end"] < now:
                self.update(r["id"], status="failed", error="Streambox wasn't open at the time")

    def all(self):
        return self.store.get("recordings_pc", [])

    def find(self, rid):
        return next((r for r in self.all() if r["id"] == rid), None)

    def update(self, rid, **kw):
        with self.store.lock:
            self.store.set("recordings_pc", [{**r, **kw} if r["id"] == rid else r for r in self.all()])

    def add(self, pid, ch, title, start, end):
        safe = re.sub(r"[^A-Za-z0-9 ._-]", "", title).strip()[:60] or "recording"
        rid = uuid.uuid4().hex
        r = {"id": rid, "pid": pid, "stream": ch["_id"], "channel": ch["name"], "title": title, "start": int(start), "end": int(end), "status": "scheduled",
             "path": str(video_dir() / f"{safe} {datetime.fromtimestamp(start):%Y-%m-%d %H%M} {rid[:3]}.ts"), "bytes": 0, "error": ""}
        with self.store.lock:
            self.store.set("recordings_pc", self.all() + [r])
        self.tick()
        return rid

    def tick(self):
        now = time.time()
        for r in self.all():
            if r["status"] == "scheduled" and r["start"] <= now < r["end"] and r["id"] not in self.running:
                stop = threading.Event()
                self.running[r["id"]] = stop
                self.update(r["id"], status="recording")
                threading.Thread(target=self.run, args=(r, stop), daemon=True).start()

    def stop(self, rid):
        if rid in self.running:
            self.running[rid].set()

    def remove(self, rid):
        r = self.find(rid)
        self.stop(rid)
        with self.store.lock:
            self.store.set("recordings_pc", [x for x in self.all() if x["id"] != rid])
        if r:
            def gone():
                for _ in range(40):
                    try:
                        Path(r["path"]).unlink(missing_ok=True)
                        return
                    except OSError:     # Windows, while it's still being written
                        time.sleep(0.25)
            threading.Thread(target=gone, daemon=True).start()

    def run(self, r, stop):
        p = self.provider_for(r["pid"])
        why, size, noted = "", 0, time.time()
        if not p:
            self.update(r["id"], status="failed", error="Its profile was deleted")
            return
        url = p.url("live", r["stream"])

        def over():
            return stop.is_set() or time.time() >= r["end"] or self.find(r["id"]) is None
        try:
            with open(r["path"], "ab") as f:
                import queue
                q = queue.Queue(maxsize=2000)

                def tap(d):
                    try:
                        q.put_nowait(d)
                    except queue.Full:
                        pass
                self.relay.taps.setdefault(url, []).append(tap)

                def pieces():
                    while not over():
                        if url in self.relay.live:      # someone is watching it: take a copy
                            try:
                                yield q.get(timeout=1)
                            except queue.Empty:
                                pass
                        else:
                            yield from live_pieces(url, lambda: over() or url in self.relay.live, lambda e: e != (self.find(r["id"]) or {}).get("error") and self.update(r["id"], error=e))
                            time.sleep(0.2)
                try:
                    for d in pieces():
                        f.write(d)
                        size += len(d)
                        if time.time() - noted > 2:
                            noted = time.time()
                            self.update(r["id"], bytes=size)
                            if shutil.disk_usage(Path(r["path"]).parent).free < 500_000_000:
                                why = "Stopped early: the disk is nearly full"
                                break
                finally:
                    self.relay.taps[url].remove(tap)
        except OSError as e:
            why = str(e)
        self.running.pop(r["id"], None)
        ok = size > 50_000
        self.update(r["id"], status="done" if ok else "failed", bytes=size, error=why or ("" if ok else (self.find(r["id"]) or {}).get("error") or "Nothing came through on that channel"))


# ---------- Updates ----------

def newest_build():
    """The web address of the newest release ends in its name, such as build-27."""
    req = urllib.request.Request(f"https://github.com/{REPO}/releases/latest", method="HEAD", headers={"User-Agent": AGENT})
    with urllib.request.urlopen(req, timeout=20) as r:
        m = re.search(r"build-(\d+)$", r.url)
        return int(m[1]) if m else 0


def download_update(progress=lambda f: None):
    name = "Streambox-Windows-Setup.exe" if sys.platform == "win32" else "Streambox-Linux.AppImage"
    to = Path(tempfile.mkdtemp(prefix="streambox-")) / name
    with fetch(f"https://github.com/{REPO}/releases/latest/download/{name}", 60) as r, open(to, "wb") as f:
        total, done = int(r.headers.get("Content-Length") or 0), 0
        while d := r.read(256 * 1024):
            f.write(d)
            done += len(d)
            progress(done / total if total else 0)
    if total and done != total:
        raise OSError("the connection dropped")
    return to
