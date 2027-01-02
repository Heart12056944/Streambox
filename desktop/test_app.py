"""Drives the real window against the pretend provider in smoke/server.py. Run from the repo's top folder."""
import json, os, sys, tempfile, time
from pathlib import Path
os.environ["STREAMBOX_DATA"] = tempfile.mkdtemp()
sys.path.insert(0, str(Path(__file__).parent))
import app, core
from PySide6.QtCore import Qt, QPoint
from PySide6.QtTest import QTest
from PySide6.QtWidgets import QApplication

SHOTS = Path(os.environ.get("SHOTS", tempfile.mkdtemp())); SHOTS.mkdir(exist_ok=True)
BASE = "http://127.0.0.1:8765"

def until(what, f, secs=25):
    end = time.time() + secs
    while time.time() < end:
        QTest.qWait(50)
        if f(): return
    shot("FAIL"); raise AssertionError("timed out: " + what)
def shot(n):
    QTest.qWait(300); w.screen().grabWindow(0).save(str(SHOTS / f"{n}.png"))
def lit(x):
    """How many colours are really on the screen where a widget is, so a black picture is noticed."""
    a = x.mapToGlobal(QPoint(0, 0)); im = w.screen().grabWindow(0, a.x(), a.y(), x.width(), x.height()).toImage()
    return len({im.pixel(im.width() * i // 16, im.height() * k // 4) for i in range(1, 16) for k in range(1, 4)})
def titles(v): return [r.title for r in v.m.rows]

# ----- rules -----
t = "2027 IIHF World Junior Championship : Canada vs. Sweden"
assert core.title_has(t, core.words("world juniors")) and core.title_has(t, core.words("world jun"), True) and not core.title_has(t, core.words("world jun"))
assert not core.title_has("Sunday Hockey", ["sun"]) and core.words("Montréal: Tiger-Cats") == ["montreal", "tiger", "cats"]
assert core.query_matches('"los angeles kings"|NHL Kings', "Los Angeles Kings at Vancouver") and not core.query_matches('"los angeles kings"', "Sacramento Kings at Los Angeles Lakers")
assert core.name_event("NHL 02 : Dallas Stars @ Ottawa Senators") == ("NHL 02", "Dallas Stars @ Ottawa Senators") and core.name_event("NHL 14 :") == ("NHL 14", "") and core.name_event("TSN 4") is None and core.name_event("Sports 1 : FHD") is None
assert core.xmltv_time("20261225180000 +0100") == 1798218000 and core.xmltv_time("20261225180000") == 1798221600
# ----- a phone backup opens -----
prof = {"id": "t1", "name": "Test TV", "serverUrl": BASE, "username": "u", "password": "p", "isDefault": True}
b = Path(tempfile.mkdtemp()) / "b.json"
b.write_text(json.dumps({"app": "streambox", "created": 1, "strings": {"profiles": json.dumps([prof]), "own_t1": json.dumps([{"id": "own:x", "name": "Hockey", "channels": ["3", "1"]}]),
    "topics": json.dumps([{"id": "a", "label": "Canucks", "query": "Vancouver Canucks", "enabled": True}])}, "sets": {"fav_t1|live": ["2"]}, "bools": {}}))
assert core.Store().import_backup(b) == ["Test TV"]

q = QApplication(sys.argv); w = app.App(); w.store.set("small", False); w.show(); w.newer = 0; assert w.minimumSizeHint().width() <= 1200, w.minimumSizeHint().width()
until("channels", lambda: len(w.channels) == 12); until("guide", lambda: w.guide.shows and not w.guide.busy); until("listings in the list", lambda: "No guide" not in w.live.m.rows[0].sub)
assert any("Hockey (2)" in x for x in titles(w.cats)), titles(w.cats); shot("01_live")
w.pick_cat("own:x"); assert titles(w.live) == ["Hockey Channel 3", "Hockey Channel 1"]
w.filter.setText("world juniors"); until("find in category", lambda: w.live.m.rows and "World Junior" in w.live.m.rows[0].sub); w.pick_cat("all")
w.swap_view(); shot("02_guide"); w.swap_view()
w.go("search"); w.query.setText("world juniors"); until("search", lambda: len(w.found.m.rows) > 8); assert all("World Junior" in r.title for r in w.found.m.rows)
assert {r.data[1][3]["_id"] for r in w.found.m.rows} == {str(i) for i in range(1, 9)}, "every channel"; shot("03_search")
w.query.setText("boston"); until("game in a channel name", lambda: [r.title for r in w.found.m.rows][:1] == ["Columbus Blue Jackets @ Boston Bruins"])
w.go("alerts"); until("alerts", lambda: len(w.coming.m.rows) > 5); assert all("Canucks" in r.title for r in w.coming.m.rows); w.add_topic("world juniors"); until("more", lambda: any("Junior" in r.title for r in w.coming.m.rows)); shot("04_alerts")
# ----- live playback, recording the same channel over one connection -----
ch = {c["_id"]: c for c in w.channels}; s = w.player.screen
w.play_channel(ch["5"]); until("live plays", lambda: s.playing); shot("05_player"); frame = w.player.screen.video.videoSink().videoFrame(); assert frame.isValid() and frame.width() == 640, "picture"
now = time.time(); a = w.recorder.add("t1", ch["5"], "Big Game", now, now + 12); w.recorder.tick(); until("recording", lambda: (w.recorder.find(a) or {}).get("bytes", 0) > 0); assert s.playing
st = json.load(core.fetch(BASE + "/stats")); assert st["live"] <= 1, st
w.player.step(1); until("next channel", lambda: s.playing and w.player.item["id"] == "6"); assert w.player.before["id"] == "5"; w.player.flip(); until("back", lambda: s.playing and w.player.item["id"] == "5")
until("recorded", lambda: w.recorder.find(a)["status"] == "done"); r = w.recorder.find(a); assert not r["error"] and Path(r["path"]).stat().st_size % 188 == 0, r
w.go("rec"); shot("06_recordings"); w.play_file([{"kind": "file", "id": a, "name": "Big Game", "url": r["path"]}], 0); until("recording plays", lambda: s.playing); w.close_player()
# a channel nobody is watching, and stopping early
c = w.recorder.add("t1", ch["3"], "Other", time.time(), time.time() + 3600); until("alone", lambda: w.recorder.find(c)["bytes"] > 60_000); w.recorder.stop(c); until("kept", lambda: w.recorder.find(c)["status"] == "done"); w.recorder.remove(c); until("deleted", lambda: not list(core.video_dir().glob("Other*")))
# ----- movies and series -----
w.go("movie"); mv = w.nav["movie"][1]; until("movies", lambda: len(mv.rows.m.rows) == 4); shot("07_movies")
w.open_details("movie", next(x for x in mv.items if x["name"] == "Hockey Movie")); shot("08_movie")
w.play_file([{"kind": "movie", "id": "100", "name": "Hockey Movie", "url": w.provider.url("movie", "100", "mp4")}], 0); until("movie", lambda: s.playing); s.player.setPosition(70_000); until("skipped", lambda: s.player.position() > 69_000 and s.playing); QTest.qWait(600); w.close_player()
assert w.store.progress("movie", "100") >= 69_000
w.play_file([{"kind": "movie", "id": "100", "name": "Hockey Movie", "url": w.provider.url("movie", "100", "mp4")}], 0); until("resumed", lambda: s.playing and s.player.position() > 68_000); w.close_player()
w.go("series"); se = w.nav["series"][1]; until("series", lambda: len(se.rows.m.rows) == 1); w.open_details("series", se.items[0]); QTest.qWait(1500); shot("09_series")
# ----- multiscreen -----
for n in (2, 3, 4):
    w.show_player(w.multi); w.multi.play([ch[str(i)] for i in range(1, n + 1)]); until(f"{n} at once", lambda: all(x.playing for x in w.multi.screens)); shot(f"1{n}_multi")
g = [x.geometry() for x in w.multi.screens]; assert g[0].top() == g[1].top() and g[2].top() > g[0].top()
w.multi.hear(2); assert [x.sound.isMuted() for x in w.multi.screens] == [True, True, False, True]
w.toggle_full(); QTest.qWait(3600); assert not w.multi.bar.isVisible(); w.escape(); QTest.qWait(300); assert w.multi.bar.isVisible(); w.escape(); assert w.pages.currentWidget() not in (w.multi, w.player)
# adding from the guide: places, the oldest one, and shows that start later
pk = lambda c: b"\x47" + bytes([c]) * 187; assert core.whole_packets(pk(1) + pk(2) + b"\x47ab") == (pk(1) + pk(2), b"\x47ab") and core.whole_packets(pk(1) + b"\x47" + b"z" * 50 + pk(2) + pk(3)) == (pk(2) + pk(3), b"") or core.whole_packets(pk(1) + b"\x47" + b"z" * 50 + pk(2) + pk(3))[0].endswith(pk(2) + pk(3))
P = core.put_place; x = P(P([], 0, "1", at=1), 1, "2", at=2); assert core.free_place(x) == 2; x = P(P(x, 2, "3", at=3), 3, "4", at=4); assert core.free_place(x) == 0
assert [y["ch"] for y in P(x, 3, "1", at=5)] == ["4", "2", "3", "1"]
y = P(x, 1, "9", (100, 200, "Game"), at=5); assert y[1]["ch"] == "2" and core.due_places(y, 99) is y and core.due_places(y, 100)[1]["ch"] == "9" and core.due_places(y, 300)[1] == {"ch": "2", "next": None, "more": [], "since": 5}
assert [z["ch"] for z in core.places_from(["1", "2"])] == ["1", "2"]
y = P(P(P(x, 1, "7", (300, 400, "C")), 1, "8", (100, 200, "A")), 1, "9", (200, 300, "B")); Q = lambda z: [n["title"] for n in core.queue_of(z[1])]
assert Q(y) == ["A", "B", "C"] == Q(P(y, 1, "6")) and [(z[1]["ch"], Q(z)) for z in (core.due_places(y, 100), core.due_places(y, 250), core.due_places(core.due_places(y, 100), 300))] == [("8", ["B", "C"]), ("9", ["C"]), ("7", [])]
L = {"ch": "8", "title": "Long", "start": 10000, "end": 20000}; z = P(P(x, 1, "8", (10000, 20000, "Long")), 1, "9", (10600, 20000, "After"))
assert core.asks(z, 9969) == [] == core.asks(z, 10000) and core.asks(z, 9970) == [(1, L)] and core.asks(P([], 0, "1", (10000, 20000, "x")), 9980) == []
h = core.hold_place(z, 1, L, 9980); assert core.due_places(h, 10000) is h and core.asks(h, 10580)[0][1]["title"] == "After" and [(v[1]["ch"], Q(v)) for v in (core.due_places(h, 10600), core.take_place(h, 1, core.queue_of(h[1])[0]))] == [("9", []), ("8", ["After"])]
assert core.due_places(core.hold_place(P(x, 1, "8", (100, 200, "S")), 1, {"ch": "8", "title": "S", "start": 100, "end": 200}, 80), 200)[1]["ch"] == "2"
def act(m, words): next(a for a in m.actions() if words in a.text()).trigger()
def place(c, show=None, words="open place"): m = app.QMenu(); w.place_menu(m, c, show); act(m, words); return [z["ch"] for z in (w.multi.places if w.pages.currentWidget() is w.multi else w.saved_places())]
w.save_places([]); assert place(ch["1"]) == ["1"] and place(ch["2"]) == ["1", "2"]; now = time.time()
assert place(ch["3"], (now + 6, now + 900, "Soon")) == ["1", "2", None] and w.fresh(); w.go("multi"); M = w.multi
assert w.pages.currentWidget() is M and [z["ch"] for z in M.places] == ["1", "2", None] and "Soon" in M.screens[2].note.text(); shot("15_waiting")
until("switches when it starts", lambda: [z["ch"] for z in M.places] == ["1", "2", "3"] and all(z.playing for z in M.screens)); keep = M.screens[0]
M.toggle_guide(); M.cats.setCurrentIndex(M.cats.findData("all")); QTest.qWait(600); assert all(z.playing for z in M.screens) and len({z.geometry().top() for z in M.screens}) == 1; M.screens[1].clicked.emit(); assert M.at == 1 and M.heard == 1
QTest.mouseClick(M.guide.viewport(), Qt.LeftButton, pos=QPoint(60, app.GuideGrid.TOP + app.GuideGrid.ROW * 4 + 20)); assert [z["ch"] for z in M.places] == ["1", "5", "3"] and M.screens[0] is keep, "clicked channel replaces the current picture"
until("still all playing", lambda: all(z.playing for z in M.screens)); shot("16_multi_guide"); assert place(ch["6"]) == ["1", "5", "3", "6"] and place(ch["7"], words="oldest") == ["7", "5", "3", "6"]; until("four", lambda: all(z.playing for z in M.screens)); shot("17_multi_guide4")
now = time.time(); M.put(0, "8", (now + 3, now + 7, "One")); M.put(0, "2", (now + 7, now + 900, "Two")); assert len(core.queue_of(M.places[0])) == 2 and "+1 queued" in M.text.text(); until("first in the queue", lambda: M.places[0]["ch"] == "8" and len(core.queue_of(M.places[0])) == 1); until("second in the queue", lambda: M.places[0]["ch"] == "2" and not core.queue_of(M.places[0])); until("plays", lambda: all(z.playing for z in M.screens))
M.put(0, "3", (now + 5000, now + 6000, "Gone")); M.unqueue(0, core.queue_of(M.places[0])[0]); assert not core.queue_of(M.places[0]) and len(M.places) == 4
d = app.MultiDialog(w, [], queue=1); d.show(); d.find.setText("canucks"); until("queue search", lambda: len(d.lists[1].m.rows) > 5); assert all(r.data["next"] for r in d.lists[1].m.rows) and not d.ok.isEnabled(); d.tick(d.lists[1].m.rows[0].data); assert d.ok.isEnabled(); QTest.qWait(200); d.grab().save(str(SHOTS / "18_queue.png")); d.close()
from PySide6.QtWidgets import QPushButton
press = lambda t: next(b for b in M.ask.findChildren(QPushButton) if b.text() == t and b.isVisible()).click()
was = M.places[0]["ch"]; now = time.time(); M.put(0, "8", (now + 20, now + 3000, "Overtime")); until("asks", lambda: M.ask.isVisible() and "Overtime is about to start" in M.asking[0][2].text()); assert all(z.playing for z in M.screens); shot("22_ask"); press("Keep watching"); assert M.places[0]["ch"] == was and M.places[0]["next"]["hold"] > now + 900 and not M.ask.isVisible()
M.put(0, "4", (now + 25, now + 3000, "Second")); until("asks again", lambda: M.ask.isVisible()); press("Switch now"); assert M.places[0]["ch"] == "4" and not core.queue_of(M.places[0]) and not M.ask.isVisible(); until("plays", lambda: all(z.playing for z in M.screens))
z = M.screens[1]; was = list(M.screens); QTest.mouseDClick(z.video.findChildren(app.QWidget)[0] if z.video.findChildren(app.QWidget) else z.video, Qt.LeftButton); assert M.big is z and M.heard == 1 and not M.under.isVisible(); QTest.qWait(700); assert z.width() > M.width() * .95 and [y.isVisible() for y in M.screens] == [False, True, False, False] and all(y.playing for y in M.screens); shot("23_full")
w.toggle_full(); QTest.qWait(300); w.escape(); assert not M.big and w.isFullScreen() and w.pages.currentWidget() is M; w.escape(); assert not w.isFullScreen(); QTest.qWait(500); assert M.screens == was and all(y.isVisible() and y.playing for y in M.screens) and not M.all_b.isVisible(); shot("24_all")
z.double.emit(); assert M.big is z; z.double.emit(); assert not M.big; z.double.emit(); M.toggle_guide(); assert not M.big and M.under.isVisible()
w.escape(); assert w.pages.currentWidget() is M and not M.under.isVisible(); QTest.qWait(400); assert len({z.geometry().top() for z in M.screens}) == 2; w.escape(); assert w.pages.currentWidget() is not M and not w.fresh()
d = app.MultiDialog(w, []); d.show(); d.search_for(True); d.find.setText("world juniors"); until("program search", lambda: len(d.lists[1].m.rows) > 8); a = d.lists[1].m.rows; assert a[0].sub.startswith("On now") and a[0].data["ch"] and a[-1].data["next"]; d.tick(a[0].data); d.tick(a[-1].data); assert d.ok.isEnabled() and a[-1].check == 2; QTest.qWait(200); d.grab().save(str(SHOTS / "19_programs.png")); d.close()
c2 = [{"ch": "2", "next": None}, {"ch": "4", "next": None}]; d = app.MultiDialog(w, []); d.tick(c2[0]); assert not d.ok.isEnabled(); d.tick(c2[1]); assert d.ok.isEnabled(); d.show(); QTest.qWait(200); d.grab().save(str(SHOTS / "20_pick.png")); d.close()
# ----- the small window, stopping, and how many streams the provider sees -----
import json, urllib.request
get = lambda path: json.loads(urllib.request.build_opener(urllib.request.ProxyHandler({})).open("http://127.0.0.1:8765" + path).read())
w.close_player(); until("nothing open", lambda: get("/conns")[0] == 0); get("/connsreset"); w.store.set("small", True); w.go("live"); S = w.small
w.play_channel(ch["2"]); until("one", lambda: s.playing); assert get("/conns") == [1, 1]
w.escape(); assert S.isVisible() and S.page is w.player and w.pages.currentWidget() is w.nav["live"][1]; QTest.qWait(1200); assert s.playing and s.isVisible() and s.width() > 380 and S.name.text() == ch["2"]["name"] and get("/conns") == [1, 1]; shot("30_small_one"); until("a picture, not black", lambda: lit(s) > 4); S.grab().save(str(SHOTS / "31_small_one.png"))
w.go("movie"); assert S.isVisible() and s.playing; S.back(); assert not S.isVisible() and w.pages.currentWidget() is w.player; QTest.qWait(500); until("picture back at full size", lambda: lit(s) > 4); assert s.playing and s.width() > 800 and get("/conns") == [1, 1]
w.go("live"); assert S.isVisible(); w.play_channel(ch["1"]); assert not S.isVisible(); until("the new one", lambda: s.playing); assert get("/conns") == [1, 1], get("/conns")
w.leave_player(); S.close(); until("X hangs up", lambda: get("/conns")[0] == 0); assert not w.player.item and not S.page
w.show_player(w.multi); M = w.multi; M.play([ch[c] for c in "123"]); until("three", lambda: all(z.playing for z in M.screens)); assert get("/conns")[0] == 3; get("/connsreset")
now = time.time(); M.put(0, "4", (now + 900, now + 1800, "Later")); QTest.qWait(2500); assert get("/conns") == [3, 3], "a queue uses no connection"
M.answer(core.take_place(M.places, 0, M.places[0]["next"])); until("switched", lambda: M.places[0]["ch"] == "4" and all(z.playing for z in M.screens)); assert get("/conns") == [3, 3], f"no extra one at the switch {get('/conns')}"
M.swap(0, 2); assert [z["ch"] for z in M.places] == ["3", "2", "4"]; was = list(M.screens); w.escape(); assert S.isVisible() and S.page is M; QTest.qWait(1200); assert M.screens == was and all(z.playing and z.isVisible() for z in M.screens) and get("/conns") == [3, 3]; shot("32_small_multi"); until("pictures, not black", lambda: all(lit(z) > 4 for z in M.screens)); S.grab().save(str(SHOTS / "33_small_multi.png"))
M.hear(0); S.swap.click(); assert [z["ch"] for z in M.places] == ["2", "3", "4"] and M.heard == 1 and [z.sound.isMuted() for z in M.screens] == [True, False, True]
now = time.time(); M.put(0, "5", (now + 4, now + 900, "Soon")); until("asks in the small window", lambda: M.ask.isVisible() and M.ask.window() is S); until("queue still switches", lambda: M.places[0]["ch"] == "5"); assert place(ch["6"]) == ["5", "3", "4", "6"]; until("four", lambda: all(z.playing for z in M.screens))
w.go("multi"); assert not S.isVisible() and w.pages.currentWidget() is M and M.area.window() is w; QTest.qWait(500); assert all(z.playing for z in M.screens); shot("34_back"); until("pictures back at full size", lambda: all(lit(z) > 4 for z in M.screens)); w.escape(); M.screens[0].double.emit(); assert w.pages.currentWidget() is M and not S.isVisible()
# the channels with the same game on, beside the picture
same = lambda a, b: core.same_game(core.game_in(a), core.game_in(b))
assert core.game_in("NHL 02 : Boston Bruins at Chicago Blackhawks — 3:00 PM ET, 01 Jan") == (["boston", "bruins"], ["chicago", "blackhawks"])
G = "Boston Bruins at Chicago Blackhawks"
for x in ("NHL Hockey : Boston Bruins at Chicago Blackhawks", "Chicago Blackhawks vs. Boston Bruins", "Bruins @ Blackhawks (HD)", "NHL 02 : Boston Bruins at Chicago Blackhawks — 3:00 PM ET, 01 Jan", "US| NHL: Boston vs Chicago Blackhawks"): assert same(G, x), x
for x in ("Boston Celtics at Chicago Bulls", "Boston Bruins at Chicago Wolves", "Boston at Chicago", "Florida Panthers at Nashville Predators"): assert not same(G, x), x
assert same("NY Rangers at LA Kings", "New York Rangers at Los Angeles Kings") and not same("Carolina Panthers at New York Jets", "Florida Panthers at Winnipeg Jets") and not same("Manchester United vs Leeds United", "Newcastle United vs West Ham United") and core.game_in("The Office") is None
w.escape(); w.close_player(); until("hung up", lambda: get("/conns")[0] == 0)
w.store.set("small_x", 1000); w.play_channel(ch["3"]); until("plays", lambda: s.playing); w.escape(); assert S.x() + S.width() <= w.screen().availableGeometry().right(), (S.x(), S.width()); w.close_player()
def on_now(t): return [c["_id"] for c in w.channels if any(a <= time.time() < b and x == t for a, b, x in w.guide.for_channel(c))]
game = on_now("NHL Hockey : Utah Mammoth at Vancouver Canucks") + ["22"]; assert len(game) == 3, game
listed = lambda: [S.also.item(k).data(app.Qt.UserRole) for k in range(S.also.count())]; row = lambda i: S.also.item(listed().index(i))
get("/connsreset"); w.play_channel(ch["22"]); until("plays", lambda: s.playing); w.escape(); until("the other channels", lambda: listed() == game); assert S.also.isVisible() and row("22").text().startswith("▶") and S.note.text() == "On 3 channels", S.note.text(); QTest.qWait(900); shot("34_same_game"); S.grab().save(str(SHOTS / "35_same_game.png"))
S.also.itemClicked.emit(row(game[0])); until("switched", lambda: w.player.item["id"] == game[0] and s.playing); assert S.isVisible() and listed() == game and row(game[0]).text().startswith("▶") and not row("22").text().startswith("▶"); assert get("/conns") == [1, 1], get("/conns"); S.raise_(); until("a picture", lambda: lit(s) > 4)
S.also.itemClicked.emit(row(game[0])); assert not S.isVisible() and w.pages.currentWidget() is w.player; w.close_player()
M.show_places([]); w.open_multi(core.put_place(core.put_place([], 0, "22"), 1, next(c for c in "12345678" if c not in game))); until("two", lambda: len(M.screens) == 2 and all(z.playing for z in M.screens)); M.hear(0); w.escape(); until("for the one you hear", lambda: listed() == game); S.also.itemClicked.emit(row(game[1])); until("that place switched", lambda: M.places[0]["ch"] == game[1] and all(z.playing for z in M.screens)); assert len(M.places) == 2 and S.isVisible(); w.show_player(M)
w.escape(); w.close_player(); until("all hung up", lambda: get("/conns")[0] == 0); assert not S.isVisible() and not M.places; w.store.set("small", False)
# ----- subtitles found online -----
import subs
subs.API, subs.KEY = BASE + "/os", "test"; cap = lambda: s.video.videoSink().subtitleText() if s.video else ""
def ab(n, **k): a = subs.about(n, **k); return a["title"], a["year"]
assert ab("EN - The Matrix (1999) [4K]") == ("The Matrix", 1999) and ab("|EN| Blade Runner 2049 (2017)") == ("Blade Runner 2049", 2017) and ab("1917 (2019) 1080p") == ("1917", 2019) and ab("Wonder Woman 1984") == ("Wonder Woman 1984", None) and ab("Dune - 2021") == ("Dune", 2021) and ab("It: Chapter Two") == ("It: Chapter Two", None)
assert subs.parse("1\n00:00:01,000 --> 00:00:02,500\n<i>Hi</i>\n{\\an8}there\n\n2\n00:00:03.5 --> 00:00:04.000\nx") == [(1000, 2500, "Hi\nthere"), (3500, 4000, "x")]
film = lambda i, n: w.play_file([{"kind": "movie", "id": i, "name": n, "url": w.provider.url("movie", i, "mp4")}], 0)
w.store.save_progress("movie", "100", 0, 0); get("/oslog"); film("100", "Hockey Movie"); until("subtitles by themselves", lambda: "File 2, line" in cap()); assert "caf\u00e9" in cap(); P = w.player
log = get("/oslog"); assert log == ["search languages=en tmdb_id=603 type=movie", "download 20"], log
n = int(cap().split("line ")[1].split("\n")[0]); assert abs(n - 1 - s.player.position() / 2000) < 1.2; shot("60_subtitles"); b4 = lit(s)
P.subs.later(4000); QTest.qWait(300); until("four seconds later", lambda: "line" in cap() and abs(int(cap().split("line ")[1].split("\n")[0]) - 1 - (s.player.position() - 4000) / 2000) < 1.2); P.subs.later(-4000)
P.find_subs(True); until("another", lambda: "File 3, line" in cap()); assert get("/oslog") == ["download 30"]
P.own_subs(-1); QTest.qWait(400); assert cap() == ""; w.close_player(); film("100", "Hockey Movie"); until("plays", lambda: s.playing and P.subs); QTest.qWait(1500); assert cap() == "" and not P.subs_on; P.choose_subs(); until("back on", lambda: "File 3, line" in cap()); assert get("/oslog") == []
z = w.store.get("small", True); w.store.set("small", True); w.escape(); until("small", lambda: w.small.page); until("there too", lambda: "File 3, line" in cap()); w.close_player(); w.store.set("small", z)
film("101", "Slow Movie"); until("none", lambda: P.subs_note == "No English subtitles were found"); assert cap() == ""; film("102", "EN - Wizard School 1 (2001)"); until("by its name", lambda: "File 21, line" in cap()); assert "query=wizard school 1" in get("/oslog?left=0")[-2]
ep = w.provider.call("get_series_info", series_id=50); w.play_file([{"kind": "series", "id": "301", "name": "S1 E1 · Part 1", "sub": "Hockey Stories", "season": 1, "episode": 1, "tmdb": ep["info"]["tmdb"], "url": w.provider.url("series", "301", "mp4")}], 0); until("used up", lambda: "used up. More in 07 hours" in P.subs_note and "Signing in" in P.subs_note)
w.go("settings"); w.subs_account(); D = w.subs_dialog; D[1].setText("logan"); D[2].setText("wrong"); D[4](); until("no", lambda: "didn't accept" in D[3].text()); shot("61_account"); D[2].setText("right"); D[4](); until("signed in", lambda: w.store.get("subs_user") == "logan"); shot("62_settings")
w.play_file([{"kind": "series", "id": "301", "name": "S1 E1 · Part 1", "sub": "Hockey Stories", "season": 1, "episode": 1, "tmdb": "777", "url": w.provider.url("series", "301", "mp4")}], 0); until("with an account", lambda: "File 101, line" in cap()); assert get("/oslog")[-1] == "download 1010 signed in"; w.close_player()

# ----- poor connections -----
w.go("live"); weak = lambda x: get("/weak?" + x); weak("stall=0&kbps=0&var=0&nohls=0"); get("/connsreset"); size = lambda: s.sink.videoFrame().width()
def moved(secs):
    s.follow(); a = s.at; QTest.qWait(int(secs * 1000)); s.follow(); return s.at - a
# weak Wi-Fi on: begins further back, so ten seconds of nothing doesn't show
w.store.set("weak_wifi", True); w.play_channel(ch["2"]); until("enough saved", lambda: s.playing and s.ahead() > 17_000 and not s.saving, 40); assert s.behind() == 0
weak("stall=10"); b0 = s.byte; m = moved(9.5); assert m > (8500 if s.byte == b0 else 6000) and not s.saving, (m, s.ahead()); QTest.qWait(6000); until("still playing", lambda: s.playing and not s.saving, 10); assert s.behind() == 0; shot("50_weak")
# a provider that only sends channels as they happen: it saves up first
weak("nohls=1"); w.play_channel(ch["3"]); until("saving up", lambda: s.saving, 15); shot("51_saving"); until("saved up", lambda: s.playing and not s.saving, 25); QTest.qWait(1500); assert s.ahead() > 9000, s.ahead(); assert get("/conns")[1] == 1, get("/conns")
weak("stall=6"); m = moved(5.5); assert m > 4500, m; weak("nohls=0"); w.store.set("weak_wifi", False)
# off: a connection that goes silent is replaced, and it waits for more after each freeze
w.play_channel(ch["4"]); until("plays", lambda: s.playing); QTest.qWait(4000); assert s.ahead() < 9000; weak("dead=1"); s.freezes = []; until("noticed", lambda: s.saving, 15); until("back by itself", lambda: s.playing and not s.saving, 25); until("moving again", lambda: moved(2) > 1700, 15); assert len(s.freezes) == 1; assert get("/conns")[0] == 1
# the channel's own clock starts over 48 seconds in
w.play_channel(ch["1"]); until("plays", lambda: s.playing); QTest.qWait(42_000); until("the jump is noticed", lambda: s.saved.cuts, 20); until("plays past it", lambda: s.byte > 0 and s.playing, 20); assert moved(5) > 3500, s.at; assert s.behind() == 0 and get("/conns") [0] == 1
# several qualities: down when it's slow, up when it's fast, on over a cut
weak("var=1"); w.store.set("weak_wifi", True); w.play_channel(ch["6"]); until("starts low", lambda: s.playing and size() == 320); until("goes up", lambda: s.playing and size() == 640, 60); shot("52_high"); weak("kbps=500"); until("goes down", lambda: s.playing and size() == 320, 90); assert moved(5) > 3500; shot("53_low"); weak("kbps=0&var=0"); w.store.set("weak_wifi", False)
# a movie carries on when its connection goes
w.store.save_progress("movie", "100", 0, 0); weak("kbps=4000"); w.play_file([{"kind": "movie", "id": "100", "name": "Hockey Movie", "url": w.provider.url("movie", "100", "mp4")}], 0); until("movie", lambda: s.playing); s.player.setPosition(0); QTest.qWait(5000); z = w.relay.items[s.key][2]["ahead"]; b = z.at; assert not z.done; weak("dead=1"); QTest.qWait(2000); weak("kbps=0"); until("the rest came", lambda: z.done, 30); assert z.at == z.end > b, (z.at, z.end, b, z.stopped, z is w.relay.items[s.key][2]["ahead"], s.error, get("/stats")["log"][-6:]); p0 = s.player.position(); until("plays on", lambda: s.playing and s.player.position() > p0 + 1000, 15); w.close_player()
# ----- pausing and rewinding live channels -----
w.go("live"); get("/connsreset"); w.play_channel(ch["2"]); until("plays", lambda: s.playing); QTest.qWait(14000); w.player.refresh(); assert s.behind() == 0 and w.player.time.text() == "Live", (s.at, s.saved.clock, s.lag)
w.player.toggle(); p0 = s.at; c0 = s.saved.clock; QTest.qWait(6000); s.follow(); assert abs(s.at - p0) < 300 and s.saved.clock > c0 + 3500 and get("/conns") == [1, 1], (p0, s.at, c0, s.saved.clock, get("/conns"), s.player.position())
w.player.toggle(); until("plays on", lambda: s.playing); QTest.qWait(1500); assert p0 < (s.follow() or s.at) < p0 + 3000 and s.behind() > 4000, (p0, s.at, s.behind()); shot("40_behind")
w.player.skip(-5000); w.player.skip(-5000); until("ten back", lambda: s.want is None and s.playing and s.behind() > 12_000); w.player.refresh(); assert w.player.time.text().startswith("-") and w.player.to_live.isEnabled(); shot("41_back"); until("picture", lambda: lit(s) > 4)
b = s.behind(); w.player.skip(10_000); until("ten on", lambda: s.want is None and s.playing and s.behind() < b - 6000); w.player.to_live.click(); until("live", lambda: s.playing and s.behind() == 0); assert get("/conns") == [1, 1]
QTest.qWait(28000); until("plays past the jump", lambda: s.playing and not s.error, 10); assert get("/conns") == [1, 1]     # past the jump in the pretend channel's clock
w.close_player(); until("closed", lambda: get("/conns")[0] == 0); until("cleaned up", lambda: not list((core.data_dir() / "live").iterdir()))
w.show_player(w.multi); M.play([ch["1"], ch["2"]]); until("two", lambda: all(z.playing for z in M.screens)); QTest.qWait(8000); z = M.screens[0]; z.double.emit(); assert M.shift[1].isVisible(); M.shift[1].click(); QTest.qWait(3000); assert not z.playing and M.screens[1].playing and M.shift[1].text() == "Play"
M.shift[0].click(); QTest.qWait(700); M.shift[1].click(); until("behind and playing", lambda: z.playing and z.behind() > 6000); M.second(); shot("42_multi_back"); assert get("/conns")[0] == 2; w.escape(); assert not M.big and not M.shift[1].isVisible(); w.close_player()
w.go("settings"); shot("21_settings"); l = app.LoginDialog(w); l.server.setText("http://127.0.0.1:1"); l.user.setText("u"); l.word.setText("p"); l.check(); until("bad login explained", lambda: "reach" in l.msg.text())
assert core.newest_build() > 20
w.sure = True; w.close(); print("ALL PASSED"); sys.stdout.flush(); os._exit(0)
