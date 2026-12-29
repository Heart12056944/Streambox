"""Streambox for PC: the window."""
import os
import subprocess
import sys
import time
import uuid
from datetime import datetime
from pathlib import Path

if getattr(sys, "frozen", False):
    import certifi
    os.environ.setdefault("SSL_CERT_FILE", certifi.where())
os.environ.setdefault("QT_MEDIA_BACKEND", "ffmpeg")

from PySide6.QtCore import (QAbstractListModel, QEvent, QLockFile, QModelIndex, QObject, QPoint, QRect, QRunnable, QSize, Qt, QThreadPool, QTimer,
                            QUrl, Signal)
from PySide6.QtGui import QColor, QDesktopServices, QFont, QIcon, QImage, QKeySequence, QPainter, QPixmap, QShortcut
from PySide6.QtMultimedia import QAudioOutput, QMediaPlayer
from PySide6.QtMultimediaWidgets import QVideoWidget
from PySide6.QtWidgets import (QAbstractItemView, QAbstractScrollArea, QApplication, QCheckBox, QComboBox, QDialog, QFileDialog, QFormLayout,
                               QGridLayout, QHBoxLayout, QInputDialog, QLabel, QLineEdit, QListView, QMainWindow, QMenu, QMessageBox, QPushButton,
                               QSizePolicy, QSlider, QStackedWidget, QStyle, QStyledItemDelegate, QSystemTrayIcon, QVBoxLayout, QWidget)

import core

try:
    from version import BUILD
except ImportError:
    BUILD = 0

RED, BLUE, MUTED, YELLOW, CARD = "#ff5252", "#8ab4f8", "#9a9a9a", "#ffc107", "#1c1c1c"
STYLE = f"""
* {{ color: #fff; font-size: 14px; }}
QWidget {{ background: #0c0c0c; }}
QLabel#title {{ font-size: 22px; font-weight: 600; }}
QLabel#muted {{ color: {MUTED}; }}
QPushButton {{ background: #262626; border: 0; border-radius: 8px; padding: 9px 16px; }}
QPushButton:hover {{ background: #383838; }}
QPushButton:focus {{ border: 2px solid {YELLOW}; padding: 7px 14px; }}
QPushButton:disabled {{ color: #666; }}
QPushButton#red {{ background: #c62f2f; font-weight: 600; }}
QPushButton#side {{ text-align: left; background: transparent; padding: 11px 16px; font-size: 15px; }}
QPushButton#side:hover {{ background: #202020; }}
QPushButton#side:checked {{ background: #2a1416; color: {RED}; font-weight: 600; }}
QLineEdit, QComboBox {{ background: #1e1e1e; border: 1px solid #333; border-radius: 8px; padding: 9px; }}
QLineEdit:focus {{ border: 1px solid {RED}; }}
QListView {{ background: #0c0c0c; border: 0; outline: 0; }}
QMenu {{ background: #242424; border: 1px solid #3a3a3a; padding: 4px; }}
QMenu::item {{ padding: 8px 26px; border-radius: 4px; }}
QMenu::item:selected {{ background: #7a2323; }}
QScrollBar:vertical {{ width: 12px; background: transparent; }}
QScrollBar:horizontal {{ height: 12px; background: transparent; }}
QScrollBar::handle {{ background: #3c3c3c; border-radius: 5px; min-height: 30px; min-width: 30px; }}
QScrollBar::add-line, QScrollBar::sub-line, QScrollBar::add-page, QScrollBar::sub-page {{ background: transparent; border: 0; width: 0; height: 0; }}
QSlider::groove:horizontal {{ height: 5px; background: #444; border-radius: 2px; }}
QSlider::sub-page:horizontal {{ background: {RED}; border-radius: 2px; }}
QSlider::handle:horizontal {{ width: 14px; margin: -5px 0; border-radius: 7px; background: #fff; }}
"""


def clock(t):
    d = datetime.fromtimestamp(t)
    return f"{d:%H:%M}" if d.date() == datetime.now().date() else f"{d:%a %H:%M}"


def span(ms):
    s = int(ms / 1000)
    return f"{s // 3600}:{s // 60 % 60:02}:{s % 60:02}" if s >= 3600 else f"{s // 60}:{s % 60:02}"


class _Job(QRunnable):
    class S(QObject):
        done = Signal(object, object)

    def __init__(self, fn):
        super().__init__()
        self.fn, self.s = fn, _Job.S()

    def run(self):
        try:
            r = (self.fn(), None)
        except Exception as e:
            r = (None, e)
        try:
            self.s.done.emit(*r)
        except RuntimeError:
            pass    # the window has closed


_jobs = set()


def later(fn, done, failed=None):
    """Runs fn away from the window, then done(result) back in it."""
    j = _Job(fn)
    j.setAutoDelete(False)
    _jobs.add(j)

    def end(r, e):
        _jobs.discard(j)
        if e is None:
            done(r)
        elif failed:
            failed(e)
    j.s.done.connect(end)
    QThreadPool.globalInstance().start(j)


class Pictures(QObject):
    ready = Signal()

    def __init__(self):
        super().__init__()
        self.got, self.pool = {}, QThreadPool()
        self.pool.setMaxThreadCount(6)

    def get(self, url):
        if not url or not str(url).startswith("http"):
            return None
        if url not in self.got:
            if len(self.got) > 1500:
                self.got.clear()
            self.got[url] = None

            def load():
                with core.fetch(url, 15) as r:
                    im = QImage.fromData(r.read(6_000_000))
                return im if im.isNull() else im.scaled(320, 320, Qt.KeepAspectRatio, Qt.SmoothTransformation)
            j = _Job(load)
            j.setAutoDelete(False)
            _jobs.add(j)

            def end(im, e):
                _jobs.discard(j)
                if im is not None and not im.isNull():
                    self.got[url] = QPixmap.fromImage(im)
                    self.ready.emit()
            j.s.done.connect(end)
            self.pool.start(j)
        return self.got[url]


class Row:
    __slots__ = ("title", "sub", "color", "icon", "data", "heart", "check")

    def __init__(self, title, sub="", data=None, icon=None, color=MUTED, heart=False, check=None):
        self.title, self.sub, self.data, self.icon, self.color, self.heart, self.check = title, sub, data, icon, color, heart, check


class Model(QAbstractListModel):
    def __init__(self):
        super().__init__()
        self.rows = []

    def rowCount(self, parent=QModelIndex()):
        return 0 if parent.isValid() else len(self.rows)

    def data(self, i, role=Qt.DisplayRole):
        return self.rows[i.row()].title if role in (Qt.DisplayRole, Qt.AccessibleTextRole) and i.isValid() else None

    def put(self, rows):
        self.beginResetModel()
        self.rows = rows
        self.endResetModel()


class Paint(QStyledItemDelegate):
    def __init__(self, view, pictures, poster=False, plain=False):
        super().__init__(view)
        self.view, self.pics, self.poster, self.plain = view, pictures, poster, plain

    def sizeHint(self, o, i):
        return QSize(158, 262) if self.poster else QSize(200, 40 if self.plain else 64)

    def paint(self, p, o, i):
        row = i.model().rows[i.row()]
        r = o.rect.adjusted(3, 2, -3, -2)
        on = bool(o.state & QStyle.State_Selected)
        p.setRenderHint(QPainter.Antialiasing)
        p.setPen(QColor(YELLOW) if on and self.view.hasFocus() else Qt.NoPen)
        p.setBrush(QColor("#3a2224" if on else "#262626" if o.state & QStyle.State_MouseOver else "#0c0c0c" if self.plain else CARD))
        p.drawRoundedRect(r, 8, 8)
        f = QFont(o.font)
        if self.poster:
            box = QRect(r.x() + 6, r.y() + 6, r.width() - 12, 204)
            self.picture(p, box, row)
            p.setPen(QColor("#fff"))
            f.setPixelSize(13)
            p.setFont(f)
            p.drawText(QRect(r.x() + 6, r.y() + 214, r.width() - 12, 40), Qt.TextWordWrap | Qt.AlignHCenter, row.title)
        else:
            x = r.x() + 14
            if row.check is not None:
                p.setPen(Qt.NoPen)
                p.setBrush(QColor(RED if row.check else "#444"))
                p.drawEllipse(QRect(x, r.center().y() - 11, 22, 22))
                if row.check:
                    p.setPen(QColor("#fff"))
                    p.drawText(QRect(x, r.center().y() - 11, 22, 22), Qt.AlignCenter, str(row.check))
                x += 34
            elif not self.plain:
                self.picture(p, QRect(r.x() + 8, r.y() + 6, 74, r.height() - 12), row)
                x = r.x() + 94
            w = r.right() - x - (32 if row.heart else 10)
            f.setPixelSize(15)
            p.setFont(f)
            p.setPen(QColor(RED if self.plain and on else "#fff"))
            two = bool(row.sub) and not self.plain
            p.drawText(QRect(x, r.y() + (8 if two else 0), w, 22 if two else r.height()), Qt.AlignVCenter, p.fontMetrics().elidedText(row.title, Qt.ElideRight, w))
            if two:
                f.setPixelSize(13)
                p.setFont(f)
                p.setPen(QColor(row.color))
                p.drawText(QRect(x, r.y() + 32, w, 20), Qt.AlignVCenter, p.fontMetrics().elidedText(row.sub, Qt.ElideRight, w))
        if row.heart:
            p.setPen(QColor("#ff6b9d"))
            f.setPixelSize(17)
            p.setFont(f)
            p.drawText(r.adjusted(0, 6, -10, 0), Qt.AlignRight | (Qt.AlignTop if self.poster else Qt.AlignVCenter), "♥")

    def picture(self, p, box, row):
        pm = self.pics.get(row.icon)
        if pm:
            s = pm.size().scaled(box.size(), Qt.KeepAspectRatio)
            p.drawPixmap(QRect(box.center() - QPoint(s.width() // 2, s.height() // 2), s), pm)
        else:
            p.setPen(Qt.NoPen)
            p.setBrush(QColor("#2a2a2a"))
            p.drawRoundedRect(box, 6, 6)
            p.setPen(QColor("#777"))
            p.drawText(box, Qt.AlignCenter, "".join(x[0] for x in row.title.split()[:2] if x[0].isalnum()).upper())


class Rows(QListView):
    picked = Signal(object)
    asked = Signal(object, QPoint)

    def __init__(self, pics, poster=False, plain=False):
        super().__init__()
        self.m = Model()
        self.setModel(self.m)
        self.setItemDelegate(Paint(self, pics, poster, plain))
        self.setMouseTracking(True)
        self.setVerticalScrollMode(QAbstractItemView.ScrollPerPixel)
        self.setUniformItemSizes(True)
        if poster:
            self.setViewMode(QListView.IconMode)
            self.setResizeMode(QListView.Adjust)
            self.setMovement(QListView.Static)
        pics.ready.connect(self.viewport().update)
        self.clicked.connect(lambda i: self.picked.emit(self.m.rows[i.row()].data))
        self.setContextMenuPolicy(Qt.CustomContextMenu)
        self.customContextMenuRequested.connect(self._menu)

    def keyPressEvent(self, e):
        if e.key() in (Qt.Key_Return, Qt.Key_Enter) and self.currentIndex().isValid():
            self.picked.emit(self.m.rows[self.currentIndex().row()].data)
        else:
            super().keyPressEvent(e)

    def _menu(self, at):
        i = self.indexAt(at)
        if i.isValid():
            self.asked.emit(self.m.rows[i.row()].data, self.viewport().mapToGlobal(at))

    def put(self, rows, keep=False):
        at = self.verticalScrollBar().value()
        self.m.put(rows)
        if keep:
            self.verticalScrollBar().setValue(at)


def label(text, name=None):
    w = QLabel(text)
    w.setWordWrap(True)
    if name:
        w.setObjectName(name)
    return w


def button(text, fn, name=None):
    b = QPushButton(text)
    b.clicked.connect(lambda *_: fn())
    if name:
        b.setObjectName(name)
    return b


# ---------- Guide grid ----------

class GuideGrid(QAbstractScrollArea):
    """Channels down the side, time across the top."""
    play = Signal(object)
    show_menu = Signal(object, object, QPoint)
    ROW, SIDE, TOP, MIN = 54, 190, 32, 5

    def __init__(self, app):
        super().__init__()
        self.app, self.chans = app, []
        self.start = 0
        self.setMouseTracking(True)
        self.setFrameShape(QAbstractScrollArea.NoFrame)
        self.setContextMenuPolicy(Qt.PreventContextMenu)

    def put(self, chans):
        self.chans = chans
        self.start = int(time.time()) // 1800 * 1800
        self.verticalScrollBar().setValue(0)
        self.horizontalScrollBar().setValue(0)
        self.resizeEvent(None)
        self.viewport().update()

    def resizeEvent(self, e):
        v, h = self.verticalScrollBar(), self.horizontalScrollBar()
        v.setRange(0, max(0, len(self.chans) * self.ROW - self.viewport().height() + self.TOP))
        v.setPageStep(self.viewport().height())
        v.setSingleStep(self.ROW)
        h.setRange(0, max(0, 24 * 60 * self.MIN - self.viewport().width() + self.SIDE))
        h.setPageStep(self.viewport().width() // 2)
        h.setSingleStep(30 * self.MIN)

    def x(self, t):
        return int((t - self.start) / 60 * self.MIN) + self.SIDE - self.horizontalScrollBar().value()

    def paintEvent(self, e):
        p = QPainter(self.viewport())
        w, h, now = self.viewport().width(), self.viewport().height(), time.time()
        off = self.verticalScrollBar().value()
        f = QFont(self.font())
        f.setPixelSize(13)
        p.setFont(f)
        for i in range(off // self.ROW, min(len(self.chans), (off + h) // self.ROW + 1)):
            ch, y = self.chans[i], self.TOP + i * self.ROW - off
            shows = [s for s in self.app.guide.for_channel(ch) if s[1] > self.start and self.x(s[0]) < w]
            if not shows:
                ev = core.name_event(ch["name"])
                self.cell(p, QRect(self.SIDE, y, w - self.SIDE, self.ROW), (ev[1] or "Nothing scheduled") if ev else "No guide information", "", CARD, "#fff" if ev and ev[1] else MUTED)
            for s, end, t in shows:
                x1, x2 = max(self.x(s), self.SIDE), min(self.x(end), w)
                if x2 > self.SIDE:
                    on = s <= now < end
                    self.cell(p, QRect(x1, y, x2 - x1, self.ROW), t, f"{clock(s)} – {datetime.fromtimestamp(end):%H:%M}", "#243447" if on else CARD, BLUE if on else "#fff")
            p.fillRect(0, y, self.SIDE, self.ROW, QColor("#0c0c0c"))
            ev = core.name_event(ch["name"]) if not shows else None
            self.cell(p, QRect(0, y, self.SIDE, self.ROW), ev[0] if ev else ch["name"], "", "#262626", "#fff")
        p.fillRect(0, 0, w, self.TOP, QColor("#141414"))
        t = self.start
        while self.x(t) < w:
            if self.x(t) >= self.SIDE - 40:
                p.setPen(QColor(MUTED))
                p.drawText(self.x(t) + 4, 21, clock(t))
            t += 1800
        p.fillRect(0, 0, self.SIDE, self.TOP, QColor("#141414"))
        if self.x(now) > self.SIDE:
            p.fillRect(self.x(now), 0, 2, h, QColor(RED))

    def cell(self, p, r, text, sub, back, color):
        r = r.adjusted(1, 1, -1, -1)
        p.fillRect(r, QColor(back))
        r = r.adjusted(8, 5, -6, -4)
        if r.width() < 14:
            return
        p.setPen(QColor(color))
        p.drawText(r, (Qt.AlignTop if sub else Qt.AlignVCenter) | Qt.TextSingleLine, p.fontMetrics().elidedText(text, Qt.ElideRight, r.width()))
        if sub:
            p.setPen(QColor(MUTED))
            p.drawText(r, Qt.AlignBottom | Qt.TextSingleLine, p.fontMetrics().elidedText(sub, Qt.ElideRight, r.width()))

    def at(self, pos):
        i = (pos.y() - self.TOP + self.verticalScrollBar().value()) // self.ROW
        if pos.y() < self.TOP or not 0 <= i < len(self.chans):
            return None, None
        ch = self.chans[i]
        t = self.start + (pos.x() - self.SIDE + self.horizontalScrollBar().value()) / self.MIN * 60
        return ch, next((s for s in self.app.guide.for_channel(ch) if s[0] <= t < s[1]), None) if pos.x() >= self.SIDE else None

    def mousePressEvent(self, e):
        ch, s = self.at(e.position().toPoint())
        if not ch:
            return
        if e.button() == Qt.RightButton or (s and s[0] > time.time()):
            self.show_menu.emit(ch, s, e.globalPosition().toPoint())
        elif e.button() == Qt.LeftButton:
            self.play.emit(ch)


# ---------- Players ----------

class Screen(QWidget):
    """One picture, its sound, and its messages."""
    clicked = Signal()
    double = Signal()
    menu = Signal(QPoint)
    ended = Signal()

    def __init__(self, app):
        super().__init__()
        self.app, self.key, self.item, self.error = app, None, None, ""
        self.video = QVideoWidget(self)
        self.video.setStyleSheet("background: #000")
        self.note = QLabel("", self)
        self.note.setAlignment(Qt.AlignCenter)
        self.note.setWordWrap(True)
        self.note.setStyleSheet("background: #000; color: #bbb; padding: 14px")
        self.player, self.sound = QMediaPlayer(self), QAudioOutput(self)
        self.player.setVideoOutput(self.video)
        self.player.setAudioOutput(self.sound)
        self.player.mediaStatusChanged.connect(self._status)
        self.player.errorOccurred.connect(lambda e, t: self._trouble(t))
        self.start_at = 0
        lay = QVBoxLayout(self)
        lay.setContentsMargins(1, 1, 1, 1)
        lay.setSpacing(0)
        lay.addWidget(self.note)
        lay.addWidget(self.video, 1)
        self.note.hide()
        for w in (self.video, self.note):
            w.installEventFilter(self)
        # QVideoWidget draws in a child window of its own, which gets the mouse instead
        for c in self.video.findChildren(QWidget):
            c.installEventFilter(self)
        self.watch = QTimer(self, interval=1000)
        self.watch.timeout.connect(self._check)
        self.tries = 0

    def eventFilter(self, o, e):
        if e.type() == QEvent.MouseButtonPress:
            self.menu.emit(e.globalPosition().toPoint()) if e.button() == Qt.RightButton else self.clicked.emit()
        elif e.type() == QEvent.MouseButtonDblClick:
            self.double.emit()
        elif e.type() == QEvent.MouseMove:
            self.app.stirred()
        return False

    def open(self, item, start=0):
        """item: kind, id, name, url"""
        self.stop()
        self.item, self.start_at, self.tries = item, start, 0
        self._begin()

    def _begin(self):
        if self.key:
            self.app.relay.drop(self.key)
        live = self.item["kind"] == "live"
        if self.item["kind"] == "file":
            self.key, src = None, QUrl.fromLocalFile(self.item["url"])
        else:
            self.key, u = self.app.relay.add(self.item["url"], live)
            src = QUrl(u)
        self.say("Loading…")
        self.player.setSource(src)
        self.player.play()
        self.watch.start()

    def _status(self, s):
        if s in (QMediaPlayer.BufferedMedia, QMediaPlayer.BufferingMedia) and self.item:
            self.say("")
            self.tries = 0
            if self.start_at:
                self.player.setPosition(self.start_at)
                self.start_at = 0
        elif s == QMediaPlayer.EndOfMedia and self.item:
            if self.item["kind"] == "live":
                self._trouble("the stream stopped")
            else:
                self.ended.emit()

    def _trouble(self, text):
        if not self.item:
            return
        why = self.app.relay.error(self.key) if self.key else ""
        if self.item["kind"] == "live" and self.tries < 4:
            self.tries += 1
            self.say(why or "Reconnecting…")
            item = self.item
            QTimer.singleShot(1500 * self.tries, lambda: self.item is item and self._begin())
        else:
            self.say(f"Can't play {self.item['name']}\n{why or text}")

    def _check(self):
        """The provider's own reason, while a channel is stuck loading."""
        if self.item and self.key and self.player.playbackState() != QMediaPlayer.StoppedState and self.note.isVisible():
            why = self.app.relay.error(self.key)
            if why:
                self.say(why)

    def say(self, text):
        self.error = text
        self.note.setText(text)
        self.note.setVisible(bool(text))

    def stop(self):
        self.watch.stop()
        self.item = None
        if self.key:
            self.app.relay.drop(self.key)
            self.key = None
        self.player.stop()
        self.player.setSource(QUrl())
        self.say("")

    @property
    def playing(self):
        return self.player.playbackState() == QMediaPlayer.PlayingState and self.player.position() > 0


class PlayerPage(QWidget):
    def __init__(self, app):
        super().__init__()
        self.app, self.queue, self.at = app, [], 0
        self.screen = Screen(app)
        self.screen.double.connect(app.toggle_full)
        self.screen.menu.connect(lambda at: self.item and self.item["kind"] == "live" and app.channel_menu(self.item["ch"], at))
        self.screen.ended.connect(self.next)
        self.name, self.sub = QLabel(""), label("", "muted")
        self.name.setStyleSheet("font-size: 18px; font-weight: 600")
        self.sub.setWordWrap(False)
        for x in (self.name, self.sub):     # long names mustn't push the window wider
            x.setMinimumWidth(60)
            x.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Preferred)
        self.seek, self.time = QSlider(Qt.Horizontal), QLabel("")
        self.seek.sliderReleased.connect(lambda: self.screen.player.setPosition(self.seek.value()))
        self.pause = button("Pause", self.toggle)
        self.up, self.down = button("▲", lambda: self.step(-1)), button("▼", lambda: self.step(1))
        self.up.setToolTip("Previous channel (Page Up)")
        self.down.setToolTip("Next channel (Page Down)")
        self.last_b = button("Last channel", self.flip)
        self.rec = button("● Record", self.record)
        self.heart = button("♡", self.fav)
        self.multi = button("Multiscreen", lambda: app.pick_multi([self.item["ch"]]))
        self.tracks = button("Audio && subtitles", self.track_menu)
        self.full = button("Full screen", app.toggle_full)
        self.vol = QSlider(Qt.Horizontal)
        self.vol.setRange(0, 100)
        self.vol.setFixedWidth(110)
        self.vol.setToolTip("Volume")
        self.vol.valueChanged.connect(self.volume)
        self.vol.setValue(app.store.get("volume", 100))
        self.bar = QWidget()
        b = QVBoxLayout(self.bar)
        b.setContentsMargins(14, 8, 14, 10)
        s = QHBoxLayout()
        s.addWidget(self.seek, 1)
        s.addWidget(self.time)
        b.addLayout(s)
        c = QHBoxLayout()
        t = QVBoxLayout()
        t.addWidget(self.name)
        t.addWidget(self.sub)
        c.addLayout(t, 1)
        for w in (self.up, self.down, self.last_b, self.pause, self.rec, self.heart, self.multi, self.tracks, self.vol, self.full, button("Close", app.close_player)):
            c.addWidget(w)
            w.setFocusPolicy(Qt.TabFocus)
        b.addLayout(c)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addWidget(self.screen, 1)
        lay.addWidget(self.bar)
        self.tick = QTimer(self, interval=500)
        self.tick.timeout.connect(self.refresh)
        self.before = None

    @property
    def item(self):
        return self.queue[self.at] if self.queue else None

    def play(self, queue, at):
        self.remember()
        if self.item and self.item["kind"] == "live":
            self.before = self.item
        self.queue, self.at = queue, at
        i = self.item
        self.screen.open(i, self.app.store.progress(i["kind"], i["id"]) if i["kind"] != "live" else 0)
        if i["kind"] == "live":
            pid = self.app.provider.p["id"]
            r = [x for x in self.app.store.get(f"recent_{pid}", []) if x != i["id"]]
            self.app.store.set(f"recent_{pid}", [i["id"]] + r[:39])
        self.tick.start()
        self.refresh()

    def step(self, d):
        if self.item and self.item["kind"] == "live" and len(self.queue) > 1:
            self.play(self.queue, (self.at + d) % len(self.queue))

    def next(self):
        self.app.store.save_progress(self.item["kind"], self.item["id"], 0, 0)
        if self.item["kind"] == "series" and self.at + 1 < len(self.queue):
            self.queue, q = [], self.queue
            self.play(q, self.at + 1)
        else:
            self.queue = []
            self.app.close_player()

    def flip(self):
        b = self.before
        if b:
            at = next((k for k, x in enumerate(self.queue) if x["id"] == b["id"]), None)
            self.play(self.queue if at is not None else self.queue + [b], at if at is not None else len(self.queue))

    def toggle(self):
        p = self.screen.player
        if p.playbackState() == QMediaPlayer.PlayingState:
            p.pause()
        elif self.item and self.item["kind"] == "live":
            self.screen.open(self.item)     # back to live, not to where it was paused
        else:
            p.play()
        self.refresh()

    def skip(self, ms):
        if self.item and self.item["kind"] != "live":
            self.screen.player.setPosition(max(0, self.screen.player.position() + ms))

    def volume(self, v):
        self.screen.sound.setVolume((v / 100) ** 2)
        self.app.store.set("volume", v)

    def fav(self):
        i = self.item
        if i and i["kind"] in ("live", "movie"):
            self.app.toggle_fav(i["kind"], i["id"], i["name"])
            self.refresh()

    def record(self):
        pid = self.app.provider.p["id"]
        r = next((r for r in self.app.recorder.all() if r["status"] == "recording" and r["pid"] == pid and r["stream"] == self.item["id"]), None)
        self.app.recorder.stop(r["id"]) if r else self.app.ask_record(self.item["ch"])

    def track_menu(self):
        m, p = QMenu(self), self.screen.player

        def add(title, tracks, active, choose, off=None):
            m.addSection(title)
            if off:
                a = m.addAction(off)
                a.setCheckable(True)
                a.setChecked(active < 0)
                a.triggered.connect(lambda *_: choose(-1))
            for k, t in enumerate(tracks):
                a = m.addAction(t.stringValue(t.Key.Language) or t.stringValue(t.Key.Title) or f"Track {k + 1}")
                a.setCheckable(True)
                a.setChecked(k == active)
                a.triggered.connect(lambda *_, k=k: choose(k))
        add("Audio", p.audioTracks(), p.activeAudioTrack(), p.setActiveAudioTrack)
        add("Subtitles", p.subtitleTracks(), p.activeSubtitleTrack(), p.setActiveSubtitleTrack, "Off")
        m.exec(self.tracks.mapToGlobal(QPoint(0, -m.sizeHint().height())))

    def remember(self):
        i, p = self.item, self.screen.player
        if i and i["kind"] != "live" and p.position() > 0:
            self.app.store.save_progress(i["kind"], i["id"], p.position(), p.duration())

    def close(self):
        self.remember()
        self.tick.stop()
        self.screen.stop()
        self.queue = []

    def refresh(self):
        i, p = self.item, self.screen.player
        if not i:
            return
        live = i["kind"] == "live"
        self.name.setText(i["name"])
        for w in (self.up, self.down, self.rec, self.multi):
            w.setVisible(live)
        self.last_b.setVisible(live and self.before is not None)
        self.heart.setVisible(i["kind"] in ("live", "movie"))
        self.seek.setVisible(not live)
        self.time.setVisible(not live)
        self.pause.setText("Pause" if p.playbackState() == QMediaPlayer.PlayingState else "Play")
        if live:
            now = time.time()
            on = next((s for s in self.app.guide.for_channel(i["ch"]) if s[0] <= now < s[1]), None)
            self.sub.setText(f"{on[2]} · until {clock(on[1])}" if on else "Live")
            pid = self.app.provider.p["id"]
            rec = any(r["status"] == "recording" and r["pid"] == pid and r["stream"] == i["id"] for r in self.app.recorder.all())
            self.rec.setText("■ Stop recording" if rec else "● Record")
            self.rec.setStyleSheet(f"color: {RED}" if rec else "")
        else:
            self.sub.setText(i.get("sub", ""))
            if not self.seek.isSliderDown():
                self.seek.setRange(0, max(p.duration(), 0))
                self.seek.setValue(p.position())
            self.time.setText(f"{span(p.position())} / {span(p.duration())}")
            if int(time.time()) % 10 == 0:
                self.remember()
        if i["kind"] in ("live", "movie"):
            self.heart.setText("♥" if i["id"] in self.app.store.favs(self.app.provider.p["id"], i["kind"]) else "♡")


class MultiPage(QWidget):
    """2: one above the other. 3: one over two. 4: quarters."""

    def __init__(self, app):
        super().__init__()
        self.app, self.screens, self.heard, self.chans = app, [], 0, []
        self.grid = QGridLayout()
        self.grid.setSpacing(2)
        self.bar = QWidget()
        b = QHBoxLayout(self.bar)
        self.text = label("Click a picture to hear it. Double-click for full size.", "muted")
        b.addWidget(self.text, 1)
        b.addWidget(button("Choose channels", lambda: app.pick_multi(self.chans)))
        b.addWidget(button("Full screen", app.toggle_full))
        b.addWidget(button("Close", app.close_player))
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addLayout(self.grid, 1)
        lay.addWidget(self.bar)

    def play(self, chans):
        self.close()
        self.chans, n = chans, len(chans)
        places = {2: [(0, 0, 1, 2), (1, 0, 1, 2)], 3: [(0, 0, 1, 2), (1, 0, 1, 1), (1, 1, 1, 1)], 4: [(0, 0, 1, 1), (0, 1, 1, 1), (1, 0, 1, 1), (1, 1, 1, 1)]}[n]
        for k in range(2):
            self.grid.setRowStretch(k, 1)
            self.grid.setColumnStretch(k, 1)
        for k, ch in enumerate(chans):
            s = Screen(self.app)
            s.clicked.connect(lambda k=k: self.hear(k))
            s.double.connect(lambda ch=ch: self.app.play_channel(ch, self.chans))
            self.grid.addWidget(s, *places[k])
            self.screens.append(s)
            s.open(self.app.live_item(ch))
        self.hear(0)
        most = self.app.connections
        if most and most < n:
            self.text.setText(f"Your provider allows {most} connection{'s' if most > 1 else ''} at a time, so some pictures may not play.")

    def hear(self, k):
        self.heard = k
        for i, s in enumerate(self.screens):
            s.sound.setMuted(i != k)
            s.setStyleSheet(f"Screen {{ background: {BLUE if i == k else '#000'} }}")
        if self.screens:
            self.text.setText(f"Sound: {self.chans[k]['name']}")

    def close(self):
        for s in self.screens:
            s.stop()
            self.grid.removeWidget(s)
            s.deleteLater()
        self.screens = []


# ---------- Dialogs ----------

class LoginDialog(QDialog):
    def __init__(self, app, p=None):
        super().__init__(app)
        self.setWindowTitle("IPTV login")
        self.setMinimumWidth(460)
        self.app, self.p = app, p
        f = QFormLayout()
        self.name, self.server, self.user, self.word = (QLineEdit((p or {}).get(k, "")) for k in ("name", "serverUrl", "username", "password"))
        self.word.setEchoMode(QLineEdit.Password)
        self.server.setPlaceholderText("http://provider.example:8080")
        for t, w in (("Name", self.name), ("Server address", self.server), ("Username", self.user), ("Password", self.word)):
            f.addRow(t, w)
        self.msg = label("", "muted")
        self.ok = button("Sign in", self.check, "red")
        self.ok.setDefault(True)
        lay = QVBoxLayout(self)
        lay.addLayout(f)
        lay.addWidget(self.msg)
        lay.addWidget(self.ok)
        lay.addWidget(button("Open a backup from the phone app instead", self.backup))

    def check(self):
        p = {"id": (self.p or {}).get("id") or str(uuid.uuid4()), "name": self.name.text().strip() or "My IPTV",
             "serverUrl": self.server.text().strip(), "username": self.user.text().strip(), "password": self.word.text(), "isDefault": True}
        if not (p["serverUrl"] and p["username"] and p["password"]):
            return self.msg.setText("The server address, username and password are all needed.")
        self.ok.setEnabled(False)
        self.msg.setText("Checking…")

        def good(_):
            self.app.store.save_profile(p)
            self.done_with = p
            self.accept()

        def bad(e):
            self.ok.setEnabled(True)
            self.msg.setText(str(e))
        later(core.Provider(p).account, good, bad)

    def backup(self):
        path, _ = QFileDialog.getOpenFileName(self, "Backup from the phone app", "", "Streambox backup (*.json)")
        if path:
            try:
                self.app.store.import_backup(path)
                self.done_with = self.app.store.profiles[0]
                self.accept()
            except (ValueError, OSError, KeyError) as e:
                self.msg.setText(str(e) or "That file couldn't be read")


class MultiDialog(QDialog):
    def __init__(self, app, start):
        super().__init__(app)
        self.setWindowTitle("Multiscreen")
        self.resize(620, 640)
        self.app, self.ticked = app, list(start)[:4]
        self.find = QLineEdit()
        self.find.setPlaceholderText("Search channels")
        self.find.textChanged.connect(self.fill)
        self.rows = Rows(app.pics, plain=True)
        self.rows.picked.connect(self.tick)
        self.ok = button("Watch", self.accept, "red")
        lay = QVBoxLayout(self)
        lay.addWidget(label("Tick 2 to 4 channels", "title"))
        lay.addWidget(self.find)
        lay.addWidget(self.rows, 1)
        lay.addWidget(self.ok)
        self.fill()

    def fill(self):
        ids = [c["_id"] for c in self.ticked]
        fav = self.app.store.favs(self.app.provider.p["id"], "live")
        own = {x for c in self.app.store.own(self.app.provider.p["id"]) for x in c["channels"]}
        want = self.find.text().lower().split()
        chans = [c for c in self.app.channels if all(w in c["name"].lower() for w in want)]
        chans.sort(key=lambda c: 0 if c["_id"] in ids else 1 if c["_id"] in fav else 2 if c["_id"] in own else 3)
        self.rows.put([Row(c["name"], data=c, check=ids.index(c["_id"]) + 1 if c["_id"] in ids else 0) for c in chans[:400]], keep=True)
        self.ok.setEnabled(len(ids) >= 2)
        self.ok.setText(f"Watch {len(ids)}" if len(ids) >= 2 else "Watch")

    def tick(self, ch):
        if any(c["_id"] == ch["_id"] for c in self.ticked):
            self.ticked = [c for c in self.ticked if c["_id"] != ch["_id"]]
        elif len(self.ticked) < 4:
            self.ticked.append(ch)
        for r in self.rows.m.rows:
            r.check = next((k + 1 for k, c in enumerate(self.ticked) if c["_id"] == r.data["_id"]), 0)
        self.rows.viewport().update()
        self.ok.setEnabled(len(self.ticked) >= 2)
        self.ok.setText(f"Watch {len(self.ticked)}" if len(self.ticked) >= 2 else "Watch")


# ---------- Main window ----------

class App(QMainWindow):
    ALL, FAV, RECENT = "all", "fav", "recent"

    def __init__(self):
        super().__init__()
        self.setWindowTitle("Streambox")
        self.setWindowIcon(QIcon(str(Path(__file__).parent / "icon.png")))
        self.resize(1280, 800)
        self.setStyleSheet(STYLE)
        self.store, self.relay, self.pics = core.Store(), core.Relay(), Pictures()
        self.providers, self.provider, self.guide, self.channels, self.connections = {}, None, None, [], None
        self.recorder = core.Recorder(self.store, self.relay, self.provider_for)
        self.newer, self.cat, self.notified = 0, self.ALL, set()

        self.side, self.nav = QWidget(), {}
        self.side.setFixedWidth(190)
        s = QVBoxLayout(self.side)
        s.setContentsMargins(8, 14, 8, 10)
        s.setSpacing(2)
        logo = label("Streambox", "title")
        logo.setStyleSheet(f"color: {RED}; padding: 4px 8px 12px 8px")
        s.addWidget(logo)
        self.pages = QStackedWidget()
        for key, text, make in (("live", "Live TV", self.make_live), ("search", "Search", self.make_search), ("movie", "Movies", lambda: self.make_posters("movie")),
                                ("series", "Series", lambda: self.make_posters("series")), ("multi", "Multiscreen", None), ("rec", "Recordings", self.make_rec),
                                ("alerts", "Alerts", self.make_alerts), ("settings", "Settings", self.make_settings)):
            b = button(text, lambda key=key: self.go(key), "side")
            b.setCheckable(make is not None)
            self.nav[key] = (b, make() if make else None)
            if make:
                self.pages.addWidget(self.nav[key][1])
            s.addWidget(b)
        s.addStretch(1)
        self.status = label("", "muted")
        s.addWidget(self.status)
        self.update_b = button("", self.update_now, "red")
        self.update_b.hide()
        s.addWidget(self.update_b)
        self.player, self.multi = PlayerPage(self), MultiPage(self)
        self.pages.addWidget(self.player)
        self.pages.addWidget(self.multi)
        self.details = QWidget()
        self.pages.addWidget(self.details)
        w = QWidget()
        lay = QHBoxLayout(w)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        lay.addWidget(self.side)
        lay.addWidget(self.pages, 1)
        self.setCentralWidget(w)
        self.back_to = "live"

        self.tray = QSystemTrayIcon(self.windowIcon(), self)
        self.tray.setToolTip("Streambox")
        self.tray.show()
        self.keys()
        self.quiet = QTimer(self, singleShot=True, interval=3000)
        self.quiet.timeout.connect(self.hide_bars)
        self.each = QTimer(self, interval=1000)
        self.each.timeout.connect(self.second)
        self.each.start()
        self.ticks = 0
        self.go("live")
        ps = self.store.profiles
        if ps:
            self.use(next((p for p in ps if p.get("isDefault")), ps[0]))
        else:
            "--smoke" in sys.argv or QTimer.singleShot(0, self.login)
        later(core.newest_build, self.found_build)

    # ----- Account -----

    def provider_for(self, pid):
        p = next((p for p in self.store.profiles if p["id"] == pid), None)
        if p and pid not in self.providers:
            self.providers[pid] = core.Provider(p)
        return self.providers.get(pid) if p else None

    def login(self, p=None):
        d = LoginDialog(self, p)
        if d.exec():
            self.providers.clear()
            self.use(d.done_with)

    def use(self, p):
        self.close_player()
        self.provider = self.provider_for(p["id"])
        self.guide = core.Guide(self.provider)
        self.channels = []
        self.cat = self.ALL
        self.say("Loading channels…")
        pv = self.provider

        def load():
            u = pv.account()
            return u, pv.list("get_live_streams"), pv.list("get_live_categories")

        def good(r):
            if pv is not self.provider:
                return
            u, self.channels, _ = r
            m = str(u.get("max_connections") or "")
            self.connections = int(m) if m.isdigit() and int(m) else None
            self.say("")
            self.fill_cats()
            self.fill_live()
            self.fill_settings()
            self.load_guide()
        later(load, good, lambda e: self.say(str(e)))
        self.fill_settings()

    def load_guide(self, force=False):
        g = self.guide
        later(lambda: g.refresh(force), lambda changed: g is self.guide and (self.fill_live(True), self.fill_alerts(), self.do_search()))

    def say(self, text, secs=0):
        self.status.setText(text)
        if secs:
            QTimer.singleShot(secs * 1000, lambda: self.status.text() == text and self.status.setText(""))

    # ----- Moving around -----

    def go(self, key):
        if key == "multi":
            return self.pick_multi(self.multi.chans)
        self.close_player()
        for k, (b, page) in self.nav.items():
            b.setChecked(k == key)
        self.pages.setCurrentWidget(self.nav[key][1])
        self.back_to = key
        if key in ("movie", "series"):
            self.fill_posters(key)
        elif key == "rec":
            self.fill_rec()
        elif key == "alerts":
            self.fill_alerts()
        elif key == "search":
            self.query.setFocus()
            self.query.selectAll()

    def close_player(self):
        if self.isFullScreen():
            self.toggle_full()
        self.player.close()
        self.multi.close()
        if self.pages.currentWidget() in (self.player, self.multi):
            self.pages.setCurrentWidget(self.came_from)

    def show_player(self, page):
        if self.pages.currentWidget() not in (self.player, self.multi):
            self.came_from = self.pages.currentWidget()
        (self.multi if page is self.player else self.player).close()
        self.pages.setCurrentWidget(page)
        page.setFocus()

    def toggle_full(self):
        page = self.pages.currentWidget()
        if self.isFullScreen():
            self.showNormal()
            self.side.show()
            self.quiet.stop()
            self.player.bar.show()
            self.multi.bar.show()
            self.unsetCursor()
        elif page in (self.player, self.multi):
            self.side.hide()
            self.showFullScreen()
            self.quiet.start()

    def stirred(self):
        if self.isFullScreen():
            self.player.bar.show()
            self.multi.bar.show()
            self.unsetCursor()
            self.quiet.start()

    def hide_bars(self):
        if self.isFullScreen() and not QApplication.activePopupWidget():
            self.player.bar.hide()
            self.multi.bar.hide()
            self.setCursor(Qt.BlankCursor)

    def keys(self):
        def key(seq, fn, always=False):
            def run():
                if always or (self.pages.currentWidget() is self.player and not isinstance(QApplication.focusWidget(), QLineEdit)):
                    fn()
            for s in seq:
                QShortcut(QKeySequence(s), self, run)
        p = self.player
        key(["Space", "Media Play"], p.toggle)
        key(["F", "F11"], self.toggle_full)
        key(["PgUp"], lambda: p.step(-1))
        key(["PgDown"], lambda: p.step(1))
        key(["Left"], lambda: p.skip(-10_000))
        key(["Right"], lambda: p.skip(10_000))
        key(["Up"], lambda: p.vol.setValue(p.vol.value() + 5))
        key(["Down"], lambda: p.vol.setValue(p.vol.value() - 5))
        key(["Backspace"], p.flip)
        key(["R"], lambda: p.item["kind"] == "live" and p.record())
        key(["Ctrl+F"], lambda: self.go("search"), True)
        key(["Escape"], self.escape, True)

    def escape(self):
        if self.isFullScreen():
            self.toggle_full()
        elif self.pages.currentWidget() in (self.player, self.multi):
            self.close_player()
        elif self.pages.currentWidget() is self.details:
            self.go(self.back_to)

    # ----- Live TV -----

    def make_live(self):
        w = QWidget()
        self.cats = Rows(self.pics, plain=True)
        self.cats.setFixedWidth(250)
        self.cats.picked.connect(self.pick_cat)
        self.cats.asked.connect(self.cat_menu)
        self.live = Rows(self.pics)
        self.live.picked.connect(lambda ch: self.play_channel(ch))
        self.live.asked.connect(self.channel_menu)
        self.grid = GuideGrid(self)
        self.grid.play.connect(lambda ch: self.play_channel(ch))
        self.grid.show_menu.connect(lambda ch, s, at: self.channel_menu(ch, at, s))
        self.filter = QLineEdit()
        self.filter.setPlaceholderText("Find a show in this category")
        self.filter.textChanged.connect(lambda: self.wait.start())
        self.wait = QTimer(w, singleShot=True, interval=250)
        self.wait.timeout.connect(self.fill_live)
        self.view_b = button("Guide", self.swap_view)
        self.heading = label("Live TV", "title")
        self.both = QStackedWidget()
        self.both.addWidget(self.live)
        self.both.addWidget(self.grid)
        self.is_grid = self.store.get("live_grid", False)
        top = QHBoxLayout()
        top.addWidget(self.heading, 1)
        top.addWidget(self.filter, 1)
        top.addWidget(self.view_b)
        right = QVBoxLayout()
        right.setContentsMargins(12, 14, 12, 0)
        right.addLayout(top)
        right.addWidget(self.both, 1)
        lay = QHBoxLayout(w)
        lay.setContentsMargins(0, 8, 0, 0)
        lay.addWidget(self.cats)
        lay.addLayout(right, 1)
        return w

    def swap_view(self):
        self.is_grid = not self.is_grid
        self.store.set("live_grid", self.is_grid)
        self.fill_live()

    def fill_cats(self):
        pid = self.provider.p["id"]
        rows = [Row(f"All ({len(self.channels)})", data=self.ALL), Row(f"⭐  Favourites ({len(self.store.favs(pid, 'live'))})", data=self.FAV), Row("🕘  Recently watched", data=self.RECENT)]
        rows += [Row(f"📁  {c['name']} ({len(c['channels'])})", data=c["id"]) for c in self.store.own(pid)]
        rows.append(Row("➕  New category", data="new"))
        rows += [Row(c["name"], data=c["_id"]) for c in self.provider.list("get_live_categories")]
        self.cats.put(rows, keep=True)

    def pick_cat(self, cid):
        if cid == "new":
            name = self.ask_name()
            if not name:
                return
            cid = self.store.add_own(self.provider.p["id"], name)
            self.fill_cats()
        self.cat = cid
        self.filter.clear()
        self.fill_live()

    def ask_name(self, start=""):
        name, ok = QInputDialog.getText(self, "Category", "Name, such as Hockey:", text=start)
        return name.strip() if ok else ""

    def cat_menu(self, cid, at):
        pid = self.provider.p["id"]
        own = next((c for c in self.store.own(pid) if c["id"] == cid), None)
        if not own:
            return
        m = QMenu(self)
        rename, delete = m.addAction("Rename"), m.addAction("Delete this category")
        a = m.exec(at)
        if a is rename and (name := self.ask_name(own["name"])):
            self.store.set(f"own_{pid}", [{**c, "name": name} if c["id"] == cid else c for c in self.store.own(pid)])
        elif a is delete:
            self.store.set(f"own_{pid}", [c for c in self.store.own(pid) if c["id"] != cid])
            self.cat = self.ALL if self.cat == cid else self.cat
        self.fill_cats()
        self.fill_live()

    def in_cat(self):
        pid = self.provider.p["id"]
        by = {c["_id"]: c for c in self.channels}
        own = next((c for c in self.store.own(pid) if c["id"] == self.cat), None)
        if own:
            return own["name"], [by[i] for i in own["channels"] if i in by]
        if self.cat == self.ALL:
            return "All channels", self.channels
        if self.cat == self.FAV:
            f = self.store.favs(pid, "live")
            return "Favourites", [c for c in self.channels if c["_id"] in f]
        if self.cat == self.RECENT:
            return "Recently watched", [by[i] for i in self.store.get(f"recent_{pid}", []) if i in by]
        name = next((c["name"] for c in self.provider.list("get_live_categories") if c["_id"] == self.cat), "Channels")
        return name, [c for c in self.channels if str(c.get("category_id")) == self.cat]

    def channel_row(self, ch, favs, match=None):
        now = time.time()
        shows = [s for s in self.guide.for_channel(ch) if s[1] > now][:3]
        if match:
            sub, color = (f"{'On now' if match[0] <= now else clock(match[0])}  ·  " if match[0] else "") + match[2], YELLOW
        elif shows:
            sub, color = "   ".join(f"{clock(s[0])} {s[2]}" for s in shows), BLUE if shows[0][0] <= now else MUTED
        else:
            ev = core.name_event(ch["name"])
            sub, color = (ev[1] if ev and ev[1] else "No guide information"), MUTED
        return Row(ch["name"], sub, ch, ch.get("stream_icon"), color, ch["_id"] in favs)

    def fill_live(self, keep=False):
        if not self.provider or not self.channels:
            return
        name, chans = self.in_cat()
        text = self.filter.text().strip()
        favs = self.store.favs(self.provider.p["id"], "live")
        self.heading.setText(name)
        if len(text) > 1:   # shows first, soonest first; then channels by name
            hits, seen = [], set()
            for h in self.guide.search(chans, text):
                if h[3]["_id"] not in seen:
                    seen.add(h[3]["_id"])
                    hits.append(h)
            named = [c for c in chans if c["_id"] not in seen and all(w in c["name"].lower() for w in text.lower().split())]
            self.live.put([self.channel_row(h[3], favs, h) for h in hits] + [self.channel_row(c, favs) for c in named])
            self.shown = [h[3] for h in hits] + named
        else:
            self.shown = chans
            if self.is_grid:
                if not keep or self.grid.chans is not chans:
                    self.grid.put(chans)
                self.grid.viewport().update()
            else:
                self.live.put([self.channel_row(c, favs) for c in chans], keep)
        grid = self.is_grid and len(text) < 2
        self.both.setCurrentWidget(self.grid if grid else self.live)
        self.view_b.setText("List" if self.is_grid else "Guide")

    def live_item(self, ch):
        return {"kind": "live", "id": ch["_id"], "name": ch["name"], "ch": ch, "url": self.provider.url("live", ch["_id"])}

    def play_channel(self, ch, among=None):
        among = among or getattr(self, "shown", None) or [ch]
        if ch not in among:
            among = [ch]
        self.show_player(self.player)
        self.player.play([self.live_item(c) for c in among], among.index(ch))

    def toggle_fav(self, kind, item, name):
        self.store.toggle_fav(self.provider.p["id"], kind, item)
        if kind == "live":
            self.fill_cats()
            self.fill_live(True)

    def channel_menu(self, ch, at, show=None):
        pid = self.provider.p["id"]
        m = QMenu(self)
        if show:
            m.addSection(f"{clock(show[0])}  {show[2]}"[:70])
            m.addAction("Record this", lambda: self.ask_record(ch, show))
            m.addAction("Alert me whenever this is on", lambda: self.add_topic(show[2]))
        m.addSection(ch["name"][:60])
        m.addAction("Watch", lambda: self.play_channel(ch))
        m.addAction("Remove from favourites" if ch["_id"] in self.store.favs(pid, "live") else "Add to favourites", lambda: self.toggle_fav("live", ch["_id"], ch["name"]))
        if not show:
            m.addAction("Record", lambda: self.ask_record(ch))
        sub = m.addMenu("Categories")

        def put(cid):
            self.store.toggle_own(pid, cid, ch["_id"])
            self.fill_cats()
            self.fill_live(True)
        for c in self.store.own(pid):
            a = sub.addAction(c["name"], lambda cid=c["id"]: put(cid))
            a.setCheckable(True)
            a.setChecked(ch["_id"] in c["channels"])

        def new():
            if name := self.ask_name():
                put(self.store.add_own(pid, name))
        sub.addAction("New category…", new)
        m.exec(at)

    # ----- Search -----

    def make_search(self):
        w = QWidget()
        self.query = QLineEdit()
        self.query.setPlaceholderText("Shows, channels, movies and series")
        self.q_wait = QTimer(w, singleShot=True, interval=300)
        self.q_wait.timeout.connect(self.do_search)
        self.query.textChanged.connect(lambda: self.q_wait.start())
        self.q_note = label("Every channel with a matching show, on now or coming up.", "muted")
        self.q_alert = button("", lambda: self.add_topic(self.query.text().strip()))
        self.q_alert.hide()
        self.found = Rows(self.pics)
        self.found.picked.connect(self.pick_found)
        self.found.asked.connect(lambda d, at: d[0] == "show" and self.channel_menu(d[1][3], at, d[1][:3] if d[1][0] else None))
        lay = QVBoxLayout(w)
        lay.setContentsMargins(16, 16, 16, 0)
        lay.addWidget(self.query)
        lay.addWidget(self.q_note)
        lay.addWidget(self.q_alert, 0, Qt.AlignLeft)
        lay.addWidget(self.found, 1)
        return w

    def do_search(self):
        text = self.query.text().strip()
        if len(text) < 2 or not self.provider:
            self.found.put([])
            self.q_alert.hide()
            return
        g, pv, chans = self.guide, self.provider, self.channels

        def look():
            shows = g.search(chans, text)[:600]
            want = text.lower().split()

            def named(xs):
                return [x for x in xs if all(w in x["name"].lower() for w in want)][:100]
            return shows, named(chans), [x for a in ("get_vod_streams", "get_series") for x in self.safe(lambda: named(pv.list(a)))]

        def show(r):
            if text != self.query.text().strip():
                return
            shows, named, other = r
            now = time.time()
            rows = [Row(h[2], (f"{'On now' if h[0] <= now else clock(h[0])}  ·  " if h[0] else "") + h[3]["name"], ("show", h), h[3].get("stream_icon"), BLUE if h[0] and h[0] <= now else MUTED) for h in shows]
            rows += [Row(c["name"], "Channel", ("chan", c), c.get("stream_icon")) for c in named]
            rows += [Row(x["name"], "Series" if "series_id" in x else "Movie", ("series" if "series_id" in x else "movie", x), x.get("cover") or x.get("stream_icon")) for x in other]
            self.found.put(rows)
            self.q_note.setText(g.status or f"{len(shows)} on TV, {len(named)} channels, {len(other)} movies and series")
            self.q_alert.setText(f"🔔  Alert me whenever “{text}” is on")
            self.q_alert.show()
        later(look, show)

    @staticmethod
    def safe(fn):
        try:
            return fn()
        except core.ProviderError:
            return []

    def pick_found(self, d):
        kind, x = d
        if kind == "show":
            if x[0] and x[0] > time.time():
                self.channel_menu(x[3], self.cursor().pos(), x[:3])
            else:
                self.play_channel(x[3], [x[3]])
        elif kind == "chan":
            self.play_channel(x, [x])
        else:
            self.open_details(kind, x)

    # ----- Movies and series -----

    def make_posters(self, kind):
        w = QWidget()
        w.kind, w.cats = kind, QComboBox()
        w.cats.setMinimumWidth(240)
        w.find = QLineEdit()
        w.find.setPlaceholderText("Search")
        w.rows = Rows(self.pics, poster=True)
        w.note = label("", "muted")
        w.items = None
        w.cats.currentIndexChanged.connect(lambda: self.show_posters(w))
        w.find.textChanged.connect(lambda: self.show_posters(w))
        w.rows.picked.connect(lambda x: self.open_details(kind, x))
        w.rows.asked.connect(lambda x, at: self.poster_menu(kind, x, at))
        top = QHBoxLayout()
        top.addWidget(label("Movies" if kind == "movie" else "Series", "title"), 1)
        top.addWidget(w.find)
        top.addWidget(w.cats)
        lay = QVBoxLayout(w)
        lay.setContentsMargins(16, 14, 8, 0)
        lay.addLayout(top)
        lay.addWidget(w.note)
        lay.addWidget(w.rows, 1)
        return w

    def fill_posters(self, kind):
        w = self.nav[kind][1]
        if not self.provider or w.items is not None and w.owner is self.provider:
            return
        a, c = ("get_vod_streams", "get_vod_categories") if kind == "movie" else ("get_series", "get_series_categories")
        w.note.setText("Loading…")
        pv = self.provider

        def good(r):
            w.items, cats, w.owner = r[0], r[1], pv
            w.note.setText("" if w.items else "Your provider has nothing here")
            w.cats.blockSignals(True)
            w.cats.clear()
            w.cats.addItem("Newest", "all")
            w.cats.addItem("Favourites", "fav")
            for x in cats:
                w.cats.addItem(x["name"], x["_id"])
            w.cats.blockSignals(False)
            self.show_posters(w)
        later(lambda: (pv.list(a), pv.list(c)), good, lambda e: w.note.setText(str(e)))

    def show_posters(self, w):
        if w.items is None:
            return
        cat, want = w.cats.currentData(), w.find.text().lower().split()
        favs = self.store.favs(self.provider.p["id"], w.kind)
        xs = [x for x in w.items if (cat == "all" or (x["_id"] in favs if cat == "fav" else str(x.get("category_id")) == cat)) and all(q in x["name"].lower() for q in want)]
        if cat == "all":
            xs.sort(key=lambda x: str(x.get("added") or x.get("last_modified") or "").zfill(12), reverse=True)
        w.rows.put([Row(x["name"], data=x, icon=x.get("stream_icon") or x.get("cover"), heart=x["_id"] in favs) for x in xs[:3000]])

    def poster_menu(self, kind, x, at):
        m = QMenu(self)
        a = m.addAction("Remove from favourites" if x["_id"] in self.store.favs(self.provider.p["id"], kind) else "Add to favourites")
        if m.exec(at) is a:
            self.toggle_fav(kind, x["_id"], x["name"])
            self.show_posters(self.nav[kind][1])

    def open_details(self, kind, x):
        old, w = self.details, QWidget()
        self.details = w
        self.pages.addWidget(w)
        lay = QVBoxLayout(w)
        lay.setContentsMargins(24, 18, 24, 12)
        lay.addWidget(button("← Back", lambda: self.go(self.back_to)), 0, Qt.AlignLeft)
        lay.addWidget(label(x["name"], "title"))
        plot = label("Loading…", "muted")
        lay.addWidget(plot)
        self.pages.setCurrentWidget(w)
        self.pages.removeWidget(old)
        old.deleteLater()
        pv = self.provider

        def bad(e):
            plot.setText(str(e))
        if kind == "movie":
            def good(r):
                info = (r or {}).get("info") or {}
                plot.setText(str(info.get("plot") or info.get("description") or ""))
            later(lambda: pv.call("get_vod_info", vod_id=x["_id"]), good, bad)
            item = {"kind": "movie", "id": x["_id"], "name": x["name"], "url": pv.url("movie", x["_id"], x.get("container_extension") or "mp4")}
            at = self.store.progress("movie", x["_id"])
            row = QHBoxLayout()
            row.addWidget(button(f"Resume from {span(at)}" if at else "Play", lambda: self.play_file([item], 0), "red"))
            if at:
                row.addWidget(button("Start over", lambda: (self.store.save_progress("movie", x["_id"], 0, 0), self.play_file([item], 0))))
            row.addStretch(1)
            lay.addLayout(row)
            lay.addStretch(1)
        else:
            eps = Rows(self.pics)

            def good(r):
                info, by = (r or {}).get("info") or {}, (r or {}).get("episodes") or {}
                plot.setText(str(info.get("plot") or ""))
                seasons = by.items() if isinstance(by, dict) else enumerate(by, 1)
                queue = [{"kind": "series", "id": str(e["id"]), "name": f"S{s} E{e.get('episode_num')} · {e.get('title') or ''}", "sub": x["name"],
                          "url": pv.url("series", e["id"], e.get("container_extension") or "mp4")} for s, es in seasons for e in es]
                eps.put([Row(q["name"], f"Resume from {span(self.store.progress('series', q['id']))}" if self.store.progress("series", q["id"]) else "", k, x.get("cover")) for k, q in enumerate(queue)])
                eps.picked.connect(lambda k: self.play_file(queue, k))
            later(lambda: pv.call("get_series_info", series_id=x["_id"]), good, bad)
            lay.addWidget(eps, 1)

    def play_file(self, queue, at):
        self.show_player(self.player)
        self.player.play(queue, at)

    # ----- Multiscreen -----

    def pick_multi(self, start):
        if not self.channels:
            return
        by = {c["_id"]: c for c in self.channels}
        saved = [by[i] for i in self.store.get(f"multi_pc_{self.provider.p['id']}", []) if i in by]
        d = MultiDialog(self, start or saved)
        if d.exec() and len(d.ticked) >= 2:
            self.store.set(f"multi_pc_{self.provider.p['id']}", [c["_id"] for c in d.ticked])
            self.show_player(self.multi)
            self.multi.play(d.ticked)

    # ----- Recording -----

    def make_rec(self):
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(16, 14, 16, 0)
        top = QHBoxLayout()
        top.addWidget(label("Recordings", "title"), 1)
        top.addWidget(button("Open folder", lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(str(core.video_dir())))))
        lay.addLayout(top)
        self.rec_note = label("", "muted")
        lay.addWidget(self.rec_note)
        self.recs = Rows(self.pics)
        self.recs.picked.connect(lambda r: r["status"] == "done" and self.play_file([{"kind": "file", "id": r["id"], "name": r["title"], "sub": r["channel"], "url": r["path"]}], 0))
        self.recs.asked.connect(self.rec_menu)
        lay.addWidget(self.recs, 1)
        return w

    def fill_rec(self):
        what = {"recording": ("● Recording until {e}", RED), "scheduled": ("Will record until {e}. Keep Streambox open.", YELLOW), "done": ("Recorded", BLUE), "failed": ("Didn't record", RED)}
        rows = []
        for r in sorted(self.recorder.all(), key=lambda r: ({"recording": 0, "scheduled": 1}.get(r["status"], 2), r["start"] if r["status"] == "scheduled" else -r["start"])):
            t, c = what[r["status"]]
            sub = f"{t.format(e=clock(r['end']))}  ·  {r['channel']}  ·  {clock(r['start'])}" + (f"  ·  {r['bytes'] / 1e6:,.0f} MB" if r["bytes"] else "") + (f"  ·  {r['error']}" if r["error"] else "")
            rows.append(Row(r["title"], sub, r, None, c))
        self.recs.put(rows, True)
        self.rec_note.setText("Click one to play it. Right-click to stop or delete." if rows else "Nothing recorded yet. Right-click a channel or a show in the guide and choose Record.")

    def rec_menu(self, r, at):
        m = QMenu(self)
        if r["status"] == "recording":
            m.addAction("Stop recording", lambda: self.recorder.stop(r["id"]))
        m.addAction("Cancel" if r["status"] == "scheduled" else "Delete", lambda: self.recorder.remove(r["id"]))
        m.exec(at)
        self.fill_rec()

    def ask_record(self, ch, show=None):
        now = time.time()
        show = show or next((s for s in self.guide.for_channel(ch) if s[0] <= now < s[1]), None)
        ahead = show and show[0] > now + 60
        choices = [(f"Until it ends ({clock(show[1])})", show[1] + 60), ("30 minutes extra, in case it runs over", show[1] + 1800), ("1 hour extra", show[1] + 3600)] if show else []
        if not ahead:
            choices += [(f"For {h} hour{'s' if h > 1 else ''}", now + h * 3600) for h in (1, 2, 3)]
        d = QDialog(self)
        d.setWindowTitle("Record")
        lay = QVBoxLayout(d)
        lay.addWidget(label(show[2] if show else ch["name"], "title"))
        note = f"{ch['name']}. Roughly 2 to 4 GB an hour in HD; {core.shutil.disk_usage(core.video_dir()).free / 1e9:,.0f} GB free."
        if self.connections == 1:
            note += " Your provider allows 1 connection at a time: you can watch this channel while it records, but not another one."
        if ahead:
            note += " Keep this PC awake and Streambox open."
        lay.addWidget(label(note, "muted"))
        for text, end in choices:
            def go(end=end):
                self.recorder.add(self.provider.p["id"], ch, show[2] if show else ch["name"], show[0] - 60 if ahead else time.time(), end)
                d.accept()
                self.say("It will record at " + clock(show[0]) if ahead else "Recording", 6)
            lay.addWidget(button(text, go))
        d.setMinimumWidth(440)
        d.exec()

    # ----- Alerts -----

    def make_alerts(self):
        w = QWidget()
        lay = QVBoxLayout(w)
        lay.setContentsMargins(16, 14, 16, 0)
        lay.addWidget(label("Alerts", "title"))
        lay.addWidget(label("A message 15 minutes before anything with all of these words starts, on any channel, while Streambox is open.", "muted"))
        row = QHBoxLayout()
        self.topic = QLineEdit()
        self.topic.setPlaceholderText("Team, show or event, such as world juniors")
        self.topic.returnPressed.connect(self.topic_typed)
        row.addWidget(self.topic, 1)
        row.addWidget(button("Add", self.topic_typed, "red"))
        lay.addLayout(row)
        self.topics = Rows(self.pics, plain=True)
        self.topics.setMaximumHeight(170)
        self.topics.asked.connect(self.topic_menu)
        self.topics.picked.connect(lambda t: self.topic_menu(t, self.cursor().pos()))
        lay.addWidget(self.topics)
        lay.addWidget(label("Coming up", "title"))
        self.coming = Rows(self.pics)
        self.coming.picked.connect(lambda h: self.play_channel(h[3], [h[3]]) if h[0] <= time.time() else self.channel_menu(h[3], self.cursor().pos(), h[:3]))
        self.coming.asked.connect(lambda h, at: self.channel_menu(h[3], at, h[:3]))
        lay.addWidget(self.coming, 1)
        return w

    def topic_typed(self):
        self.add_topic(self.topic.text().strip())
        self.topic.clear()

    def add_topic(self, q):
        ts = self.store.get("topics", [])
        if q and not any(t["query"].lower() == q.lower() for t in ts):
            self.store.set("topics", ts + [{"id": str(uuid.uuid4()), "label": q, "query": q, "enabled": True}])
        self.fill_alerts()
        q and self.say(f"You'll get an alert for “{q}”", 6)

    def topic_menu(self, t, at):
        m = QMenu(self)
        a = m.addAction("Remove this alert")
        if m.exec(at) is a:
            self.store.set("topics", [x for x in self.store.get("topics", []) if x["id"] != t["id"]])
            self.fill_alerts()

    def fill_alerts(self):
        ts = [t for t in self.store.get("topics", []) if t.get("enabled", True)]
        self.topics.put([Row("🔔  " + t["label"], data=t) for t in ts])
        g, chans = self.guide, self.channels
        if not g:
            return

        def look():
            now, known, out = time.time(), {}, []
            for ch in chans if ts else []:
                for s, e, t in g.for_channel(ch):
                    if e > now:
                        if t not in known:
                            known[t] = any(core.query_matches(x["query"], t) for x in ts)
                        if known[t]:
                            out.append((s, e, t, ch))
            return sorted(out, key=lambda h: (h[0], h[2], h[3]["name"]))[:500]

        def show(hits):
            self.hits, now = hits, time.time()
            self.coming.put([Row(h[2], f"{'On now' if h[0] <= now else clock(h[0])}  ·  {h[3]['name']}", h, h[3].get("stream_icon"), BLUE if h[0] <= now else MUTED) for h in hits], True)
        later(look, show)

    hits = []

    def second(self):
        self.ticks += 1
        self.recorder.tick()
        if self.pages.currentWidget() is self.nav["rec"][1] and self.ticks % 2 == 0:
            self.fill_rec()
        g = self.guide
        if g and self.ticks % 3 == 0 and (g.status or g.busy):
            self.say(g.status)
        if self.ticks % 20 == 0:
            now, games = time.time(), {}
            for h in self.hits:
                if now < h[0] <= now + 900 and (h[2], h[0]) not in self.notified:
                    games.setdefault((h[2], h[0]), []).append(h[3])
            for (t, s), chans in games.items():
                self.notified.add((t, s))
                self.tray.showMessage(t, f"Starts at {clock(s)} on " + ", ".join(c["name"] for c in chans[:4]) + (f" +{len(chans) - 4} more" if len(chans) > 4 else ""), self.windowIcon(), 20_000)
        if self.ticks % 3600 == 0 and g:
            self.load_guide()
            later(core.newest_build, self.found_build)

    # ----- Settings and updates -----

    def make_settings(self):
        w = QWidget()
        self.set_lay = QVBoxLayout(w)
        self.set_lay.setContentsMargins(20, 16, 20, 0)
        return w

    def fill_settings(self):
        lay = self.set_lay
        while lay.count():
            i = lay.takeAt(0)
            if i.widget():
                i.widget().deleteLater()
        lay.addWidget(label("Settings", "title"))
        for p in self.store.profiles:
            w = QWidget()
            r = QHBoxLayout(w)
            r.setContentsMargins(0, 0, 0, 0)
            on = self.provider and self.provider.p["id"] == p["id"]
            r.addWidget(label(("✓  " if on else "") + p["name"]), 1)
            if not on:
                r.addWidget(button("Use this", lambda p=p: self.use(p)))
            r.addWidget(button("Edit", lambda p=p: self.login(p)))
            r.addWidget(button("Remove", lambda p=p: self.remove_profile(p)))
            lay.addWidget(w)
        lay.addWidget(button("Add a login", self.login), 0, Qt.AlignLeft)
        lay.addWidget(button("Open a backup from the phone app", self.open_backup), 0, Qt.AlignLeft)
        lay.addWidget(label("On the phone: Settings > Save backup, then copy the file here. It brings your logins, favourites, categories and alerts.", "muted"))
        lay.addWidget(button("Reload channels and guide", lambda: self.provider and (self.providers.clear(), self.use(self.provider.p), self.load_guide(True))), 0, Qt.AlignLeft)
        auto = QCheckBox("Update automatically")
        auto.setChecked(self.store.get("auto_update", True))
        auto.toggled.connect(lambda v: self.store.set("auto_update", v))
        lay.addWidget(auto)
        lay.addWidget(label(f"Version 1.0.{BUILD}\n\nKeys while watching: Space pause · F full screen · Page Up/Down channel · Backspace last channel · R record · arrows volume and skip · Ctrl+F search", "muted"))
        lay.addStretch(1)

    def remove_profile(self, p):
        if QMessageBox.question(self, "Remove", f"Remove {p['name']}?") == QMessageBox.Yes:
            self.store.set("profiles", [x for x in self.store.profiles if x["id"] != p["id"]])
            self.fill_settings()

    def open_backup(self):
        path, _ = QFileDialog.getOpenFileName(self, "Backup from the phone app", "", "Streambox backup (*.json)")
        if path:
            try:
                self.store.import_backup(path)
            except (ValueError, OSError, KeyError) as e:
                return QMessageBox.warning(self, "Backup", str(e))
            self.providers.clear()
            self.use(self.store.profiles[0])

    def found_build(self, n):
        self.newer = n if BUILD and n > BUILD else 0
        self.update_b.setVisible(bool(self.newer))
        self.update_b.setText(f"Update to 1.0.{self.newer}")
        can = sys.platform == "win32" or os.environ.get("APPIMAGE")
        if self.newer and can and self.store.get("auto_update", True) and not getattr(self, "update_file", None):
            def good(f):
                self.update_file = f
                self.update_b.setText(f"Restart to update to 1.0.{self.newer}")
            later(core.download_update, good)

    def update_now(self):
        f = getattr(self, "update_file", None)
        if not f:
            return QDesktopServices.openUrl(QUrl(f"https://github.com/{core.REPO}/releases/latest"))
        if any(r["status"] == "recording" for r in self.recorder.all()) and QMessageBox.question(self, "Update", "A recording is running. Stop it and update?") != QMessageBox.Yes:
            return
        self.sure = True
        self.install(f, True)
        self.close()

    def install(self, f, again):
        if sys.platform == "win32":
            subprocess.Popen([str(f), "/SILENT", "/SUPPRESSMSGBOXES", "/NORESTART"] + (["/RUNAPP"] if again else []))
        elif os.environ.get("APPIMAGE"):
            me = Path(os.environ["APPIMAGE"])
            new = me.with_suffix(".new")
            core.shutil.copy(f, new)
            new.chmod(0o755)
            os.replace(new, me)
            if again:
                subprocess.Popen(["sh", "-c", 'sleep 2; exec "$0"', str(me)], start_new_session=True)

    def closeEvent(self, e):
        busy = [r for r in self.recorder.all() if r["status"] == "recording"]
        ahead = [r for r in self.recorder.all() if r["status"] == "scheduled"]
        if (busy or ahead) and self.isVisible() and not getattr(self, "sure", False):
            what = f"“{busy[0]['title']}” is recording" if busy else f"“{ahead[0]['title']}” is set to record"
            if QMessageBox.question(self, "Close Streambox?", f"{what}. Closing Streambox stops that. Close anyway?") != QMessageBox.Yes:
                return e.ignore()
        self.close_player()
        for r in busy:
            self.recorder.stop(r["id"])
        self.each.stop()
        for _ in range(30):     # let recordings finish their files
            if not self.recorder.running:
                break
            time.sleep(0.1)
        # A downloaded update goes in as you leave
        if getattr(self, "update_file", None) and self.store.get("auto_update", True) and not getattr(self, "sure", False):
            self.sure = True
            try:
                self.install(self.update_file, False)
            except OSError:
                pass
        self.tray.hide()
        e.accept()


def main():
    q = QApplication(sys.argv)
    q.setApplicationName("Streambox")
    lock = QLockFile(str(core.data_dir() / "running.lock"))
    if not lock.tryLock(200):
        QMessageBox.information(None, "Streambox", "Streambox is already open.")
        return 0
    w = App()
    w.show()
    if "--smoke" in sys.argv:       # used by the build: the packaged app has to play a clip
        clip = Path(sys.argv[-1]).resolve()
        w.play_file([{"kind": "file", "id": "smoke", "name": "Check", "url": str(clip)}], 0)

        def fine():
            v = w.player.screen.video.videoSink().videoSize()
            note = f"build {BUILD}, visible {w.isVisible()}, picture {v.width()}x{v.height()}, at {w.player.screen.player.position()} ms {w.player.screen.error}"
            (core.data_dir() / ("ok.txt" if v.width() == 320 else "bad.txt")).write_text(note, "utf-8")
            q.quit()
        QTimer.singleShot(4000, fine)
    r = q.exec()
    QThreadPool.globalInstance().waitForDone(1500)
    return r


if __name__ == "__main__":
    code = main()
    sys.stdout and sys.stdout.flush()
    os._exit(code)      # downloads and streams still winding down shouldn't keep the program open
