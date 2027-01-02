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

from PySide6.QtCore import (QAbstractListModel, QEvent, QLocale, QLockFile, QModelIndex, QObject, QPoint, QRect, QRunnable, QSize, Qt, QThreadPool, QTimer,
                            QUrl, Signal)
from PySide6.QtGui import QColor, QDesktopServices, QFont, QIcon, QImage, QKeySequence, QPainter, QPixmap, QShortcut
from PySide6.QtMultimedia import QAudioOutput, QMediaPlayer, QVideoSink
from PySide6.QtMultimediaWidgets import QVideoWidget
from PySide6.QtWidgets import (QAbstractItemView, QAbstractScrollArea, QApplication, QCheckBox, QComboBox, QDialog, QFileDialog, QFormLayout,
                               QGridLayout, QHBoxLayout, QInputDialog, QLabel, QLineEdit, QListView, QListWidget, QListWidgetItem, QMainWindow, QMenu, QMessageBox, QPushButton,
                               QSizePolicy, QSlider, QStackedWidget, QStyle, QStyledItemDelegate, QSystemTrayIcon, QVBoxLayout, QWidget)

import core
import subs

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
QListWidget::item {{ padding: 6px 4px; }}
QListWidget::item:hover, QListWidget::item:selected {{ background: #262626; }}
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

def app_language():
    """The computer's own language, if there can be subtitles in it."""
    here = QLocale.system().name()[:2]
    return next((k for k, _ in subs.LANGUAGES if k[:2] == here), "en")


FURTHEST = 45_000    # ms behind the newest, and still called live


class Screen(QWidget):
    """One picture, its sound, and its messages."""
    clicked = Signal()
    double = Signal()
    menu = Signal(QPoint)
    ended = Signal()

    def __init__(self, app):
        super().__init__()
        self.app, self.key, self.item, self.error = app, None, None, ""
        self.note = QLabel("", self)
        self.note.setAlignment(Qt.AlignCenter)
        self.note.setWordWrap(True)
        self.note.setStyleSheet("background: #000; color: #bbb; padding: 14px")
        self.player, self.sound = QMediaPlayer(self), QAudioOutput(self)
        self.player.setAudioOutput(self.sound)
        # Pictures go to a sink that never changes, and on to whichever widget is showing them. Giving the
        # player a new widget instead makes it seek, which a live channel can't do, so it would reconnect.
        self.sink = QVideoSink(self)
        self.player.setVideoSink(self.sink)
        self.sink.videoFrameChanged.connect(self._frame)
        self.player.mediaStatusChanged.connect(self._status)
        self.player.errorOccurred.connect(lambda e, t: self._trouble(t))
        self.start_at = 0
        lay = QVBoxLayout(self)
        lay.setContentsMargins(1, 1, 1, 1)
        lay.setSpacing(0)
        lay.addWidget(self.note)
        self.video = None
        self.show_video()
        self.note.hide()
        self.note.installEventFilter(self)
        self.link, self.at, self.was, self.lag, self.want, self.moved = "", 0, None, None, None, False
        self.byte, self.saving, self.till, self.freezes, self.still, self.seen, self.ready = 0, 0, 0, [], 0, -1, False
        self.jump = QTimer(self, singleShot=True, interval=350)
        self.jump.timeout.connect(lambda: self.want is not None and self.go_to(self.want))
        self.again = QTimer(self, singleShot=True)
        self.again.timeout.connect(lambda: self.item and self._begin())
        self.cross = QTimer(self, interval=200)
        self.cross.timeout.connect(self._cross)
        self.edge = -1
        self.watch = QTimer(self, interval=1000)
        self.watch.timeout.connect(self._check)
        self.tries = 0

    def _frame(self, f):
        if self.video:
            self.video.videoSink().setVideoFrame(f)

    def caption(self, text):
        """Words over the bottom of the picture."""
        if self.video and self.video.videoSink().subtitleText() != text:
            self.video.videoSink().setSubtitleText(text)

    def show_video(self):
        self.video = QVideoWidget(self)
        self.video.setStyleSheet("background: #000")
        self.layout().addWidget(self.video, 1)
        self.video.installEventFilter(self)
        # QVideoWidget draws in a child window of its own, which gets the mouse instead
        for c in self.video.findChildren(QWidget):
            c.installEventFilter(self)
        self._frame(self.sink.videoFrame())

    def drop_video(self):
        """Before moving to another window, which a surface that's being drawn on doesn't survive. The stream carries on."""
        self.layout().removeWidget(self.video)
        self.video.hide()
        self.video.deleteLater()
        self.video = None

    def eventFilter(self, o, e):
        if e.type() == QEvent.MouseButtonPress:
            self.menu.emit(e.globalPosition().toPoint()) if e.button() == Qt.RightButton else self.clicked.emit()
        elif e.type() == QEvent.MouseButtonDblClick:
            self.double.emit()
            return True     # or the widget behind passes it on again, and it undoes itself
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
            self.key, u = self.app.relay.add(self.item["url"], live, 30 if self.weak else 0)
            self.link, self.at, self.was, self.lag, self.moved = u, 0, None, None, False
            self.byte, self.saving, self.still, self.seen, self.ready = 0, 0, 0, -1, False
            src = QUrl(u)
        self.say("Loading…")
        self.player.setSource(src)
        self.player.play()
        self.watch.start()

    # ----- Pausing and rewinding live channels: times are ms on the channel's own clock -----

    @property
    def saved(self):
        return self.app.relay.saved(self.key) if self.item and self.item["kind"] == "live" else None

    @property
    def weak(self):
        return self.app.store.get("weak_wifi", False)

    def ahead(self):
        """How much of the channel is here beyond what's on screen, in ms."""
        return self.saved.clock - self.at if self.saved else 0

    def _smooth(self):
        """
        Once a second. After a freeze, waits until there's more to play than last time, so a poor connection gives
        one longer wait rather than one short one after another.
        """
        v, now = self.saved, time.time()
        if not v:
            return
        if self.saving:
            if self.ahead() >= self.saving or now > self.till or v.closed:
                self.saving, self.still = 0, 0
                self.say("")
                self.player.play()
            else:
                self.say(self.app.relay.error(self.key) or "Slow connection. Saving up a few seconds…")
            return
        if self.player.playbackState() != QMediaPlayer.PlayingState or self.want is not None or not self.at:
            self.still = 0
            return
        self.still = self.still + 1 if self.at == self.seen else 0
        self.seen = self.at
        if self.still >= 2 and self.ahead() < 3000:
            self.freezes = [t for t in self.freezes if now - t < 300] + [now]
            steps = (8000, 15_000, 20_000) if self.weak else (3000, 6000, 10_000, 15_000)
            self._save_up(steps[min(len(self.freezes), len(steps)) - 1])
        elif self.weak and not self.ready and not self.moved:
            # Channels sent as they happen can't be fetched from further back, so it has to wait a moment
            self.ready = True
            if self.ahead() < 8000:
                self._save_up(12_000)

    def _save_up(self, ms):
        self.saving, self.till = ms, time.time() + 60
        self.player.pause()
        self.say("Slow connection. Saving up a few seconds…")

    def follow(self):
        """Keeps count of where the picture is. The player's own position can jump when the channel's clock does."""
        p, was = self.player.position(), self.was
        if was is not None and 0 <= p - was <= 5000:
            self.at += p - was
        if p > 0:
            self.was = p
            if self.lag is None and self.saved:     # how far behind the newest it runs normally, which counts as live
                self.lag = min(FURTHEST, max(2_000, self.saved.clock - self.at))

    def newest(self):
        return max(self.saved.begin, self.saved.clock - (self.lag or 2_000)) if self.saved else 0

    def behind(self):
        """How far behind live, or 0 when it's near enough to call it live."""
        self.follow()
        if not self.moved:      # never paused or taken back: live, whatever the network does
            if self.lag and self.saved:
                self.lag = min(FURTHEST, max(self.lag, self.saved.clock - self.at))   # channels in pieces come in bursts
            return 0
        d = self.newest() - (self.at if self.want is None else self.want)
        return d if d >= 4000 else 0

    def go_to(self, t):
        v = self.saved
        if not v:
            return
        self.want = None
        self.behind()
        self.moved = t < self.newest() - 500
        t0, at, _ = v.mark(min(max(t, v.begin), self.newest()))
        self._show_from(t0, at)

    def _show_from(self, t0, at):
        paused = self.player.playbackState() == QMediaPlayer.PausedState and not self.saving
        if self.saving:
            self.saving = 0
            self.say("")
        self.at, self.was, self.byte, self.still = t0, None, at, 0
        self.cross.stop()
        self.player.setSource(QUrl(f"{self.link}?at={at}"))
        self.player.pause() if paused else self.player.play()

    def nudge(self, ms):
        """Several presses in a row add up, and are applied together."""
        if self.saved:
            self.behind()
            self.moved = True
            self.want = min(max((self.at if self.want is None else self.want) + ms, self.saved.begin), self.newest())
            self.jump.start()

    def toggle_live(self):
        self.follow()
        if self.saving:     # stays as it is, but because you said so
            self.saving, self.moved = 0, True
            self.say("")
        elif self.player.playbackState() == QMediaPlayer.PlayingState:
            self.behind()
            self.moved = True
            self.player.pause()
        elif not self.saved:
            self.open(self.item)
        else:
            if self.at < self.saved.begin:      # paused for longer than is kept
                self.go_to(self.saved.begin)
            self.player.play()

    def go_live(self):
        self.go_to(self.newest())
        self.player.play()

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
            elif self._cut_short():
                self._trouble("the connection was lost")
            else:
                self.ended.emit()

    def _cross(self):
        """Once what came before the cut has played out, goes on with what's after it."""
        self.follow()
        if not self.saved:
            return self.cross.stop()
        if self.at == self.edge and self.player.playbackState() != QMediaPlayer.PausedState:
            self.cross.stop()
            cut = self.saved.cut_after(self.byte)
            if cut:
                self._show_from(*cut)
        self.edge = self.at

    def _cut_short(self):
        """A movie whose connection ended before the movie did."""
        a = self.app.relay.items[self.key][2].get("ahead") if self.key in self.app.relay.items else None
        return bool(a and a.end and a.at < a.end and self.player.position() < self.player.duration() - 10_000)

    def _trouble(self, text):
        if not self.item or self.again.isActive() or self.cross.isActive():
            return
        if self.saved and self.saved.cut_after(self.byte):      # not trouble: the player starts afresh from there
            self.follow()
            self.edge = self.at
            self.cross.start()
            return
        why = self.app.relay.error(self.key) if self.key else ""
        at = max(self.player.position(), self.start_at)
        if self.item["kind"] == "live" and self.tries < 4 or self.item["kind"] in ("movie", "series") and at > 0 and self.tries < 10:
            self.tries += 1
            if self.item["kind"] != "live":
                self.start_at = at      # carries on from there
            self.say(why or "Reconnecting…")
            self.again.start(min(1500 * self.tries, 5000))
        else:
            self.say(f"Can't play {self.item['name']}\n{why or text}")

    def _check(self):
        """The provider's own reason, while a channel is stuck loading."""
        self.follow()
        self._smooth()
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
        self.jump.stop()
        self.again.stop()
        self.cross.stop()
        self.want = None
        self.saving = 0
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
        self.screen.double.connect(lambda: app.small.back() if app.small.page else app.toggle_full())
        self.screen.menu.connect(lambda at: self.item and self.item["kind"] == "live" and app.channel_menu(self.item["ch"], at))
        self.screen.ended.connect(self.next)
        self.name, self.sub = QLabel(""), label("", "muted")
        self.name.setStyleSheet("font-size: 18px; font-weight: 600")
        self.sub.setWordWrap(False)
        for x in (self.name, self.sub):     # long names mustn't push the window wider
            x.setMinimumWidth(60)
            x.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Preferred)
        self.seek, self.time = QSlider(Qt.Horizontal), QLabel("")
        self.seek.sliderReleased.connect(lambda: self.screen.go_to(self.seek.value()) if self.item and self.item["kind"] == "live" else self.screen.player.setPosition(self.seek.value()))
        self.pause = button("Pause", self.toggle)
        self.up, self.down = button("▲", lambda: self.step(-1)), button("▼", lambda: self.step(1))
        self.up.setToolTip("Previous channel (Page Up)")
        self.down.setToolTip("Next channel (Page Down)")
        self.to_live = button("● Live", lambda: (self.screen.go_live(), self.refresh()))
        self.to_live.setToolTip("Back to live")
        self.last_b = button("Last channel", self.flip)
        self.rec = button("● Record", self.record)
        self.heart = button("♡", self.fav)
        self.multi = button("Multiscreen", lambda: app.pick_multi(self.item["ch"]))
        self.tracks = button("Audio && subtitles", self.track_menu)
        self.subs, self.subs_on, self.subs_note, self.subs_for = None, False, "", None     # found online, for movies and episodes
        self.words = QTimer(self, interval=100)
        self.words.timeout.connect(lambda: self.screen.caption(self.subs.at(self.screen.player.position()) if self.subs and self.subs_on else ""))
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
        s.addWidget(self.to_live)
        self.to_live.setFocusPolicy(Qt.TabFocus)
        b.addLayout(s)
        c = QHBoxLayout()
        t = QVBoxLayout()
        t.addWidget(self.name)
        t.addWidget(self.sub)
        b.addLayout(t)
        c.addStretch(1)
        self.bar.setStyleSheet("QPushButton { padding: 9px 10px } QPushButton:focus { padding: 7px 8px }")  # has to fit a small laptop
        for w in (self.up, self.down, self.last_b, self.pause, self.rec, self.heart, self.multi, self.tracks, self.vol, self.full, button("Close", app.leave_player), button("■ Stop", app.close_player, "red")):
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
        self.drop_subs()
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
        if self.item and self.item["kind"] == "live":
            self.screen.toggle_live()
        elif p.playbackState() == QMediaPlayer.PlayingState:
            p.pause()
        else:
            p.play()
        self.refresh()

    def skip(self, ms):
        if self.item and self.item["kind"] == "live":
            self.screen.nudge(ms)
            self.refresh()
        elif self.item:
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

    # ----- Subtitles found online: drawn by the app, so their timing can be moved -----

    def drop_subs(self):
        self.words.stop()
        self.subs, self.subs_on, self.subs_note, self.subs_for = None, False, "", None
        self.screen.caption("")

    @property
    def subs_lang(self):
        return self.app.store.get("subs_lang", app_language())

    def look_subs(self):
        """Once a movie has opened and it's known whether it has its own."""
        i, p, lang = self.item, self.screen.player, self.subs_lang
        if not i or i["kind"] not in ("movie", "series") or self.subs_for == i["id"] or not p.hasVideo():
            return
        self.subs_for = i["id"]
        show = self.app.store.get("subs_show", True)
        own = next((k for k, t in enumerate(p.subtitleTracks()) if lang and isinstance(t.value(t.Key.Language), QLocale.Language) and QLocale(t.value(t.Key.Language)).name()[:2] == lang[:2]), -1)
        p.setActiveSubtitleTrack(own if show else -1)
        if not lang or own >= 0:
            return
        if subs.where(self.app.provider.p["id"], i["kind"], i["id"], lang).exists():
            self.use_subs(show)
        elif show:
            self.find_subs()

    def use_subs(self, show=True):
        f = subs.File(subs.where(self.app.provider.p["id"], self.item["kind"], self.item["id"], self.subs_lang))
        self.subs, self.subs_note = f, ""
        if show:
            self.subs_on = True
            self.screen.player.setActiveSubtitleTrack(-1)
            self.words.start()

    def find_subs(self, another=False):
        i, pv, lang = self.item, self.app.provider, self.subs_lang
        to, who = subs.where(pv.p["id"], i["kind"], i["id"], lang), (self.app.store.get("subs_user", ""), self.app.store.get("subs_pass", ""))
        self.subs_note = "Looking for subtitles…"

        def find():
            try:
                if i["kind"] == "movie":
                    r = pv.call("get_vod_info", vod_id=i["id"]) or {}
                    info, more = r.get("info") or {}, r.get("movie_data") or {}
                    w = subs.about(i["name"], info.get("tmdb_id") or info.get("tmdb") or more.get("tmdb_id") or more.get("tmdb"))
                    y = str(info.get("releasedate") or info.get("release_date") or "")[:4]
                    w["year"] = w["year"] or (int(y) if y.isdigit() else None)
                else:
                    w = subs.about(i["sub"], i.get("tmdb"), i.get("season"), i.get("episode"))
            except (OSError, ValueError, AttributeError):
                w = subs.about(i["name"])
            if i["kind"] == "series" and w["episode"] is None:
                return False
            return subs.fetch(w, lang, to, another, who)

        def good(ok):
            if self.item is i:
                self.use_subs() if ok else setattr(self, "subs_note", f"No {subs.name_of(lang)} subtitles were found")

        def bad(e):
            if self.item is i:
                self.subs_note = str(e) if isinstance(e, subs.Trouble) else "Couldn't reach OpenSubtitles"
        later(find, good, bad)

    def choose_subs(self):
        self.app.store.set("subs_show", True)
        self.use_subs() if self.subs else self.find_subs()

    def own_subs(self, k):
        """Off, or some in the movie itself."""
        self.app.store.set("subs_show", k >= 0)
        self.subs_on = False
        self.screen.caption("")
        self.screen.player.setActiveSubtitleTrack(k)

    def subs_menu(self, m):
        i = self.item
        if not i or i["kind"] not in ("movie", "series"):
            return
        if not self.subs_lang:
            return m.addAction("Choose a language under Settings to have subtitles found").setEnabled(False)
        a = m.addAction(f"{subs.name_of(self.subs_lang)}, " + ("from OpenSubtitles" if self.subs else "find online"))
        a.setCheckable(True)
        a.setChecked(self.subs_on)
        a.triggered.connect(lambda *_: self.choose_subs())
        if self.subs_note:
            m.addAction(self.subs_note).setEnabled(False)
        if self.subs_on:
            t = self.subs.shift / 1000
            m.addSection(f"Timing {t:+.1f} s" if t else "Timing")
            m.addAction("Show them 0.5 s earlier").triggered.connect(lambda *_: self.subs.later(-500))
            m.addAction("Show them 0.5 s later").triggered.connect(lambda *_: self.subs.later(500))
            m.addAction("Wrong or out of time? Try another").triggered.connect(lambda *_: self.find_subs(True))

    def track_menu(self):
        m, p = QMenu(self), self.screen.player

        def add(title, tracks, active, choose, off=None):
            m.addSection(title)
            if off:
                a = m.addAction(off)
                a.setCheckable(True)
                a.setChecked(active == -1)
                a.triggered.connect(lambda *_: choose(-1))
            for k, t in enumerate(tracks):
                a = m.addAction(t.stringValue(t.Key.Language) or t.stringValue(t.Key.Title) or f"Track {k + 1}")
                a.setCheckable(True)
                a.setChecked(k == active)
                a.triggered.connect(lambda *_, k=k: choose(k))
        add("Audio", p.audioTracks(), p.activeAudioTrack(), p.setActiveAudioTrack)
        add("Subtitles", p.subtitleTracks(), -2 if self.subs_on else p.activeSubtitleTrack(), self.own_subs, "Off")
        self.subs_menu(m)
        m.exec(self.tracks.mapToGlobal(QPoint(0, -m.sizeHint().height())))

    def remember(self):
        i, p = self.item, self.screen.player
        if i and i["kind"] != "live" and p.position() > 0:
            self.app.store.save_progress(i["kind"], i["id"], p.position(), p.duration())

    def close(self):
        self.remember()
        self.tick.stop()
        self.drop_subs()
        self.screen.stop()
        self.queue = []

    def refresh(self):
        i, p = self.item, self.screen.player
        if not i:
            return
        live = i["kind"] == "live"
        if p.playbackState() == QMediaPlayer.PlayingState:
            self.look_subs()
        self.name.setText(i["name"])
        for w in (self.up, self.down, self.rec, self.multi):
            w.setVisible(live)
        self.last_b.setVisible(live and self.before is not None)
        self.heart.setVisible(i["kind"] in ("live", "movie"))
        v = self.screen.saved
        self.seek.setVisible(not live or bool(v))
        self.time.setVisible(not live or bool(v))
        self.to_live.setVisible(live)
        self.pause.setText("Pause" if p.playbackState() == QMediaPlayer.PlayingState else "Play")
        if live and v:
            back = self.screen.behind()
            if not self.seek.isSliderDown():
                self.seek.setRange(int(v.begin), int(max(v.begin + 1, self.screen.newest())))
                self.seek.setValue(int(self.screen.at if self.screen.want is None else self.screen.want))
            self.time.setText(f"-{span(back)}" if back else "Live")
            self.to_live.setEnabled(bool(back))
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
    """2: one above the other. 3: one over two. 4: quarters. With the guide open they go side by side above it."""

    def __init__(self, app):
        super().__init__()
        self.app, self.screens, self.places, self.heard, self.at = app, [], [], 0, 0
        self.big = None     # the picture filling the space; the others go on playing out of sight
        self.area = QWidget()
        self.grid = QGridLayout(self.area)
        self.grid.setContentsMargins(0, 0, 0, 0)
        self.grid.setSpacing(2)
        self.guide = GuideGrid(app)
        self.guide.play.connect(lambda ch: self.put(self.at, ch["_id"]))
        self.guide.show_menu.connect(lambda ch, s, at: app.channel_menu(ch, at, s))
        self.cats = QComboBox()
        self.cats.setMinimumWidth(240)
        self.cats.currentIndexChanged.connect(self.fill_guide)
        self.pick_note = label("", "muted")
        self.pick_note.setStyleSheet(f"color: {YELLOW}")
        self.under = QWidget()
        top = QHBoxLayout()
        top.setContentsMargins(10, 6, 10, 0)
        top.addWidget(self.cats)
        top.addWidget(self.pick_note, 1)
        u = QVBoxLayout(self.under)
        u.setContentsMargins(0, 0, 0, 0)
        u.addLayout(top)
        u.addWidget(self.guide, 1)
        self.under.hide()
        self.bar = QWidget()
        b = QHBoxLayout(self.bar)
        self.text = label("", "muted")
        b.addWidget(self.text, 1)
        self.all_b = button("All pictures", lambda: self.fill(None), "red")
        self.all_b.hide()
        b.addWidget(self.all_b)
        # For the full-size picture
        self.shift = [button("« 10", lambda: self.big and self.big.nudge(-10_000)), button("Pause", self.pause_big), button("10 »", lambda: self.big and self.big.nudge(10_000)), button("● Live", lambda: self.big and self.big.go_live())]
        for w in self.shift:
            w.hide()
            b.addWidget(w)
        self.guide_b = button("Guide", self.toggle_guide)
        b.addWidget(self.guide_b)
        self.many = [button("⇄ Swap", self.swap_next), button("Choose channels", lambda: app.pick_multi())]
        for w in self.many:
            b.addWidget(w)
        b.addWidget(button("Full screen", app.toggle_full))
        b.addWidget(button("Close", app.leave_player))
        b.addWidget(button("■ Stop", app.close_player, "red"))
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        self.ask, self.asking = QWidget(), []
        self.ask.setLayout(QVBoxLayout())
        self.ask.hide()
        lay.addWidget(self.area, 1)
        lay.addWidget(self.ask)
        lay.addWidget(self.under)
        lay.addWidget(self.bar)

    @property
    def chans(self):
        by = self.app.by_id()
        return [by[x["ch"]] for x in self.places if x["ch"] in by]

    def play(self, chans):
        self.show_places([{"ch": c["_id"], "next": None, "more": [], "since": time.time()} for c in chans])

    def show_places(self, places):
        """Changes to these, keeping every channel that's already playing."""
        by, old = self.app.by_id(), list(zip(self.places, self.screens))
        hear = self.screens[self.heard] if self.heard < len(self.screens) else None
        spot, now, used = self.heard, [], set()
        for x in places:
            s = next((s for o, s in old if x["ch"] and o["ch"] == x["ch"] and id(s) not in used), None)
            used.add(id(s))
            now.append(s)
        # Close what's leaving before opening anything, so a switch never takes an extra connection
        for _, s in old:
            if id(s) not in used:
                s.stop()
                self.grid.removeWidget(s)
                s.hide()
                s.deleteLater()
        for k, x in enumerate(places):
            if not now[k]:
                now[k] = self.new_screen()
                if x["ch"] in by:
                    now[k].open(self.app.live_item(by[x["ch"]]))
        self.places, self.screens = places, now
        self.app.save_places(places)
        self.lay_out()
        self.hear(now.index(hear) if hear in now else min(spot, len(now) - 1))

    def new_screen(self):
        s = Screen(self.app)
        s.setAttribute(Qt.WA_StyledBackground)
        s.clicked.connect(lambda: s in self.screens and self.hear(self.screens.index(s)))
        s.double.connect(lambda: s in self.screens and self.app.small.back() if self.app.small.page else self.fill(None if s is self.big else s))
        s.menu.connect(lambda at: s in self.screens and self.menu(self.screens.index(s), at))
        return s

    def fill(self, s):
        """One picture as large as it goes, or None for all of them again."""
        if s and not self.places[self.screens.index(s)]["ch"]:
            return
        if s and self.under.isVisibleTo(self):
            self.toggle_guide()
        self.big = s
        self.lay_out()
        self.hear(self.screens.index(s) if s else self.at)

    def lay_out(self):
        if self.big not in self.screens or not self.places[self.screens.index(self.big)]["ch"]:
            self.big = None
        self.all_b.setVisible(bool(self.big))
        self.guide_b.setVisible(not self.big)
        self.show_shift()
        for s in self.screens:
            s.setVisible(self.big in (None, s))
        if self.big:
            for s in self.screens:
                self.grid.removeWidget(s)
            for k in range(core.MOST):
                self.grid.setRowStretch(k, int(k == 0))
                self.grid.setColumnStretch(k, int(k == 0))
            self.grid.addWidget(self.big, 0, 0)
            return
        n, row = len(self.screens), self.under.isVisibleTo(self)
        places = [(0, k, 1, 1) for k in range(n)] if row else {1: [(0, 0, 1, 2)], 2: [(0, 0, 1, 2), (1, 0, 1, 2)], 3: [(0, 0, 1, 2), (1, 0, 1, 1), (1, 1, 1, 1)],
                                                              4: [(0, 0, 1, 1), (0, 1, 1, 1), (1, 0, 1, 1), (1, 1, 1, 1)]}.get(n, [])
        for s in self.screens:
            self.grid.removeWidget(s)
        for k in range(core.MOST):
            self.grid.setRowStretch(k, 1 if k < (1 if row or n == 1 else 2) else 0)
            self.grid.setColumnStretch(k, 1 if k < (n if row else 2) else 0)
        for s, at in zip(self.screens, places):
            self.grid.addWidget(s, *at)
        self.size_guide()

    def size_guide(self):
        """As tall as the pictures leave room for, when they fill the width."""
        n = max(1, len(self.screens))
        self.under.setFixedHeight(int(self.height() - self.bar.height() - min(self.width() / n * 9 / 16, self.height() * 0.5)))

    def resizeEvent(self, e):
        super().resizeEvent(e)
        self.size_guide()

    def pause_big(self):
        if self.big:
            self.big.toggle_live()
            self.show_shift()

    def show_shift(self):
        """Pause and skip buttons, while one picture is at full size."""
        for w in self.shift:
            w.setVisible(bool(self.big))
        for w in self.many:
            w.setVisible(not self.big)
        if self.big:
            back = self.big.behind()
            self.shift[1].setText("Pause" if self.big.player.playbackState() == QMediaPlayer.PlayingState else "Play")
            self.shift[3].setEnabled(bool(back))
            self.shift[3].setText(f"● Live  -{span(back)}" if back else "● Live")

    def swap(self, a, b):
        self.places = core.swap_places(self.places, a, b)
        self.screens[a], self.screens[b] = self.screens[b], self.screens[a]
        self.app.save_places(self.places)
        self.heard = {a: b, b: a}.get(self.heard, self.heard)
        self.lay_out()
        self.hear(self.heard)

    def swap_next(self):
        """The picture you're hearing trades places with the next one."""
        if len(self.screens) > 1:
            self.big = None
            self.swap(self.heard, (self.heard + 1) % len(self.screens))

    def put(self, i, ch, show=None):
        self.show_places(core.put_place(self.places, i, ch, show))

    def second(self):
        new = core.due_places(self.places)
        if not new:
            return self.app.close_player()
        if new is not self.places:
            self.show_places(new)
        if self.under.isVisible():
            self.guide.viewport().update()
        if self.big:
            self.show_shift()
        self.ask_first()

    def ask_first(self):
        """Just before something queued takes over: keep watching, or switch now. No answer switches."""
        now, want = time.time(), core.asks(self.places)
        if [a[:2] for a in self.asking] != want:
            while self.ask.layout().count():
                old = self.ask.layout().takeAt(0).widget()
                old.hide()
                old.deleteLater()
            self.asking = []
            for i, n in want:
                row, note = QWidget(), label("")
                h = QHBoxLayout(row)
                h.setContentsMargins(4, 0, 4, 0)
                h.addWidget(note, 1)
                h.addWidget(button("Keep watching", lambda i=i, n=n: self.answer(core.hold_place(self.places, i, n)), "red"))
                h.addWidget(button("Switch now", lambda i=i, n=n: self.answer(core.take_place(self.places, i, n))))
                self.ask.layout().addWidget(row)
                self.asking.append((i, n, note))
            self.ask.setVisible(bool(want))
        by = self.app.by_id()
        for i, n, note in self.asking:
            note.setText(f"{n['title']} {'is about to start' if n['start'] > now else 'is on'}, {by.get(n['ch'], {}).get('name', '')}. Picture {i + 1} switches in {max(0, round(core.when(n) - now))} seconds. Keep watching asks again in 15 minutes.")

    def answer(self, places):
        self.show_places(places)
        self.ask_first()

    def hear(self, k):
        """Clicking a picture gives it the sound, and makes it the one the guide changes."""
        if not 0 <= k < len(self.screens):
            return
        self.at = k
        if self.places[k]["ch"] or not any(x["ch"] for x in self.places):
            self.heard = k
        elif not self.places[self.heard if self.heard < len(self.places) else 0]["ch"]:
            self.heard = next(i for i, x in enumerate(self.places) if x["ch"])
        self.heard = min(self.heard, len(self.screens) - 1)
        guide = self.under.isVisibleTo(self)
        for i, s in enumerate(self.screens):
            s.sound.setMuted(i != self.heard)
            s.setStyleSheet(f"Screen {{ background: {YELLOW if guide and i == k else BLUE if i == self.heard and not self.big else '#000'} }}")
            x = self.places[i]
            if not x["ch"]:
                s.say(f"{x['next']['title']}\nStarts at {clock(x['next']['start'])}")
        by = self.app.by_id()
        self.pick_note.setText(f"Choosing for picture {k + 1}. Click a channel to put it there, or right-click for more. Click another picture to change that one.")
        name = by.get(self.places[self.heard]["ch"], {}).get("name", "")
        wait = [f"{clock(core.when(x['next']))} {x['next']['title']} in picture {i + 1}{f' (+{len(x["more"])} queued)' if x.get('more') else ''}" for i, x in enumerate(self.places) if x["next"]]
        most, on = self.app.connections, sum(1 for x in self.places if x["ch"])
        self.text.setText("  ·  ".join(filter(None, [
            f"Your provider allows {most} connection{'s' if most > 1 else ''} at a time, so some pictures may not play." if most and most < on else "",
            f"Sound: {name}" if name else "", *wait])))

    def full(self, k):
        by = self.app.by_id()
        if self.places[k]["ch"] in by:
            self.app.play_channel(by[self.places[k]["ch"]], self.chans)

    def menu(self, k, at):
        x, m = self.places[k], QMenu(self)
        if x["ch"]:
            m.addAction("Listen to this one", lambda: self.hear(k))
            big = self.screens[k] is self.big
            m.addAction("Back to all pictures" if big else "Watch full size", lambda: self.fill(None if big else self.screens[k]))
            m.addAction("Open in the normal player", lambda: self.full(k))
        m.addAction("Change it from the guide", lambda: (self.hear(k), self.under.isVisible() or self.toggle_guide()))
        m.addAction("Queue a program for this picture", lambda: self.queue(k))
        if x["next"]:
            on = [n for n in core.queue_of(x) if n["start"] <= time.time() < n["end"]]
            if on:      # put off earlier
                m.addAction(f"Switch to {on[-1]['title']}"[:80], lambda: self.answer(core.take_place(self.places, k, on[-1])))
            sub = m.addMenu(f"Queued ({len(core.queue_of(x))})")
            for n in core.queue_of(x):
                sub.addAction(f"Remove  {clock(n['start'])}  {n['title']}"[:80], lambda n=n: self.unqueue(k, n))
        if len(self.places) > 1:
            by, sub = self.app.by_id(), m.addMenu("Swap places with")
            for i, o in enumerate(self.places):
                if i != k:
                    sub.addAction(f"{i + 1}:  {by.get(o['ch'], {}).get('name') or (o['next'] or {}).get('title', '')}"[:80], lambda i=i: self.swap(k, i))
            m.addAction("Remove this picture", lambda: self.show_places([o for i, o in enumerate(self.places) if i != k]))
        m.addAction("Stop all and disconnect", self.app.close_player)
        m.exec(at)

    def queue(self, k):
        d = MultiDialog(self.app, [], queue=k + 1)
        if d.exec() and k < len(self.places):
            for t in d.ticked:
                n = t["next"]
                self.put(k, n["ch"], (n["start"], n["end"], n["title"]))

    def unqueue(self, k, n):
        out = [core.with_queue(o, [q for q in core.queue_of(o) if q != n]) if i == k else o for i, o in enumerate(self.places)]
        self.show_places([o for o in out if o["ch"] or o["next"]] or self.places)

    def toggle_guide(self):
        show = self.under.isHidden()
        if show:
            self.big = None
            self.cats.blockSignals(True)
            self.cats.clear()
            for name, cid in self.app.cat_names():
                self.cats.addItem(name, cid)
            want = self.app.store.get("multi_cat", self.app.FAV if self.app.store.favs(self.app.provider.p["id"], "live") else self.app.ALL)
            self.cats.setCurrentIndex(max(0, self.cats.findData(want)))
            self.cats.blockSignals(False)
        self.under.setVisible(show)
        self.guide_b.setText("Close guide" if show else "Guide")
        self.lay_out()
        self.hear(self.at)
        if show:
            self.fill_guide()

    def fill_guide(self):
        cid = self.cats.currentData()
        if cid:
            self.app.store.set("multi_cat", cid)
            self.guide.put(self.app.in_cat(cid)[1])

    def close(self):
        for s in self.screens:
            s.stop()
            self.grid.removeWidget(s)
            s.hide()
            s.deleteLater()
        self.screens, self.places, self.heard, self.at, self.big = [], [], 0, 0, None
        self.all_b.hide()
        self.show_shift()
        self.guide_b.show()
        self.under.hide()
        self.ask_first()
        self.guide_b.setText("Guide")


class Small(QWidget):
    """What's playing, in a small window of its own that stays on top while you browse, or use another program."""

    def __init__(self, app):
        super().__init__(None, Qt.Window | Qt.WindowStaysOnTopHint)
        self.app, self.page, self.sure = app, None, False
        self.setWindowTitle("Streambox")
        self.setWindowIcon(app.windowIcon())
        self.setStyleSheet(app.styleSheet())
        self.setObjectName("small")
        both = QHBoxLayout(self)
        both.setContentsMargins(0, 0, 0, 0)
        both.setSpacing(0)
        self.lay = QVBoxLayout()
        self.lay.setContentsMargins(0, 0, 0, 0)
        self.lay.setSpacing(0)
        both.addLayout(self.lay, 1)
        self.name = QLabel("")
        self.name.setMinimumWidth(40)
        self.name.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Preferred)
        self.swap = button("⇄", lambda: app.multi.swap_next())
        self.swap.setToolTip("Swap pictures")
        row = QHBoxLayout()
        row.setContentsMargins(10, 6, 8, 6)
        row.addWidget(self.name, 1)
        row.addWidget(self.swap)
        self.lay.addLayout(row)
        # Beside the picture: every channel with the same thing on
        side = QWidget()
        side.setFixedWidth(230)
        c = QVBoxLayout(side)
        c.setContentsMargins(8, 8, 8, 8)
        c.addWidget(button("Full screen", self.back))
        self.note = label("", "muted")
        c.addWidget(self.note)
        self.also = QListWidget()
        self.also.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.also.setToolTip("Click a channel to switch to it. Click the one that's playing for full screen.")
        self.also.itemClicked.connect(self.pick)
        c.addWidget(self.also, 1)
        c.addStretch(0)
        c.addWidget(button("Stop and disconnect", app.close_player, "red"))
        both.addWidget(side)
        self.asked, self.found = None, []
        self.resize(app.store.get("small_wide", 660), app.store.get("small_h", 290))

    @staticmethod
    def parts(page):
        return [page.area, page.ask] if isinstance(page, MultiPage) else [page.screen]

    @staticmethod
    def screens(page):
        return page.screens if isinstance(page, MultiPage) else [page.screen]

    def take(self, page):
        """The pictures move over still playing."""
        if isinstance(page, MultiPage):
            if page.under.isVisibleTo(page):
                page.toggle_guide()
            page.fill(None)
        if self.app.store.get("small_x") is None:
            at = self.app.screen().availableGeometry().bottomRight()
            self.move(at.x() - self.width() - 24, at.y() - self.height() - 60)
        else:
            self.move(self.app.store.get("small_x"), self.app.store.get("small_y"))
            on = next((z.availableGeometry() for z in QApplication.screens() if z.availableGeometry().contains(self.pos())), self.app.screen().availableGeometry())
            self.move(max(on.left(), min(self.x(), on.right() - self.width() - 8)), max(on.top(), min(self.y(), on.bottom() - self.height() - 8)))
        self.page = page
        self.move_to(self.lay, page)
        self.swap.setVisible(isinstance(page, MultiPage))
        self.title()

    def move_to(self, lay, page):
        for x in self.screens(page):
            x.drop_video()
        for k, w in enumerate(self.parts(page)):
            hidden = w.isHidden()
            lay.insertWidget(k, w, 1 - k)
            w.setVisible(not hidden)
        if lay is self.lay:
            self.show()     # a surface made before its window exists stays black
        for x in self.screens(page):
            x.show_video()

    def title(self):
        if isinstance(self.page, MultiPage):
            c = self.page.chans
            by = self.app.by_id()
            first = by.get(self.page.places[self.page.heard]["ch"], {}).get("name", "") if self.page.places else ""
            self.name.setText(first + (f" + {len(c) - 1} more" if len(c) > 1 else ""))
        elif self.page and self.page.item:
            self.name.setText(self.page.item["name"])
        self.name.setToolTip(self.name.text())
        self.look()

    def playing_now(self):
        """The channel you're hearing, or None for a movie."""
        if isinstance(self.page, MultiPage):
            return self.app.by_id().get(self.page.places[self.page.heard]["ch"]) if self.page.places else None
        i = self.page.item if self.page else None
        return i["ch"] if i and i["kind"] == "live" else None

    def look(self):
        """Finds the channels with the same thing on: when the channel changes, and every minute in case the show did."""
        ch, g = self.playing_now(), self.app.guide
        want = (ch["_id"], int(time.time() / 60), id(g and g.shows)) if ch else None
        if want == self.asked:
            return
        self.asked = want
        if not ch or not g:
            return self.show_found(None, [])
        if ch["_id"] not in [c["_id"] for c in self.found]:
            self.note.setText("Looking for other channels…")
            self.also.hide()
        else:
            self.show_found(ch, self.found)     # the same list, with the mark moved at once
        chans, p = self.app.channels, self.app.provider

        def find():
            return core.same_show(g, chans, ch, () if g.for_channel(ch) else p.epg(ch["_id"]))
        later(find, lambda r: self.asked == want and self.show_found(ch, r), lambda e: None)

    def show_found(self, ch, found):
        self.found = found or []
        self.note.setVisible(ch is not None)
        self.also.setVisible(len(self.found) > 1)
        self.note.setText("No guide for this channel" if found is None else f"On {len(found)} channels" if len(found) > 1 else "Not on any other channel")
        have = [self.also.item(k).data(Qt.UserRole) for k in range(self.also.count())]
        if have != [c["_id"] for c in self.found]:
            self.also.clear()
            for c in self.found:
                i = QListWidgetItem(c["name"])
                i.setData(Qt.UserRole, c["_id"])
                i.setToolTip(c["name"])
                self.also.addItem(i)
        for k, c in enumerate(self.found):
            on = c["_id"] == ch["_id"]
            i = self.also.item(k)
            i.setText(("▶ " if on else "") + c["name"])
            i.setForeground(QColor(BLUE if on else "#ffffff"))

    def pick(self, i):
        ch, now = self.app.by_id().get(i.data(Qt.UserRole)), self.playing_now()
        if not ch or not now:
            return
        if ch is now:
            return self.back()
        if isinstance(self.page, MultiPage):
            self.page.put(self.page.heard, ch["_id"])
        else:
            q = [x["id"] for x in self.page.queue]
            item = self.app.live_item(ch)
            self.page.play(self.page.queue if ch["_id"] in q else self.page.queue + [item], q.index(ch["_id"]) if ch["_id"] in q else len(q))
        self.title()

    def give_back(self):
        """Returns the pictures to their page in the main window."""
        page, self.page = self.page, None
        if page:
            self.move_to(page.layout(), page)
            if self.isVisible():
                for k, v in (("small_x", self.x()), ("small_y", self.y()), ("small_wide", self.width()), ("small_h", self.height())):
                    self.app.store.set(k, v)
        self.hide()

    def back(self):
        page = self.page
        if page:
            self.app.show_player(page)
            self.app.showNormal() if self.app.isMinimized() else None
            self.app.raise_()
            self.app.activateWindow()

    def closeEvent(self, e):
        if self.page:
            self.app.close_player()     # the window's X stops it, like the Stop button
        e.accept()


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
    """Tick channels, or programs on now or later. A ticked thing is a place without its "since"."""

    def __init__(self, app, start, queue=0):
        super().__init__(app)
        self.setWindowTitle("Multiscreen")
        self.resize(620, 640)
        self.queue = queue      # the picture to queue programs for, or 0 when choosing what to show
        self.app, self.ticked = app, [{"ch": x["ch"], "next": x["next"]} for x in start][:core.MOST]
        self.first = {x["ch"] for x in self.ticked}
        self.kinds = [button("Channels", lambda: self.search_for(False)), button("Programs", lambda: self.search_for(True))]
        self.programs = False
        self.find = QLineEdit()
        self.wait = QTimer(self, singleShot=True, interval=250)
        self.wait.timeout.connect(self.fill)
        self.find.textChanged.connect(lambda: self.wait.start())
        self.note = label("", "muted")
        self.stack = QStackedWidget()
        self.lists = [Rows(app.pics, plain=True), Rows(app.pics)]
        for v in self.lists:
            v.picked.connect(self.tick)
            self.stack.addWidget(v)
        self.ok = button("Watch", self.accept, "red")
        for b in (*self.kinds, self.ok):
            b.setAutoDefault(False)
        tabs = QHBoxLayout()
        for b in self.kinds:
            tabs.addWidget(b)
        tabs.addStretch(1)
        lay = QVBoxLayout(self)
        lay.addWidget(label(f"Queue for picture {queue}" if queue else "Tick 2 to 4 channels or programs", "title"))
        lay.addLayout(tabs)
        lay.addWidget(self.find)
        lay.addWidget(self.note)
        lay.addWidget(self.stack, 1)
        lay.addWidget(self.ok)
        for b in self.kinds:
            b.setVisible(not queue)
        self.search_for(bool(queue))

    def search_for(self, programs):
        self.programs = programs
        self.kinds[0].setObjectName("" if programs else "red")
        self.kinds[1].setObjectName("red" if programs else "")
        for b in self.kinds:
            b.style().unpolish(b)
            b.style().polish(b)
        self.find.setPlaceholderText("Search programs, such as world juniors" if programs else "Search channels")
        self.stack.setCurrentIndex(int(programs))
        self.find.setFocus()
        self.fill()

    @staticmethod
    def key(x):
        return (x["next"]["ch"], x["next"]["start"]) if x["next"] and not x["ch"] else (x["ch"], 0)

    def number(self, x):
        return next((k + 1 for k, t in enumerate(self.ticked) if self.key(t) == self.key(x)), 0)

    def fill(self):
        text = self.find.text().strip()
        if self.programs:
            if len(text) < 2:
                self.lists[1].put([])
                self.note.setText("Type a team, show or event to see every channel it's on, now and later.")
                return
            g, chans = self.app.guide, self.app.channels

            def show(hits):
                if not self.programs or text != self.find.text().strip():
                    return
                now, rows = time.time(), []
                for a, b, t, ch in hits[:400]:
                    on = a is None or a <= now
                    if on and self.queue:
                        continue    # only what hasn't started can wait
                    x = {"ch": ch["_id"], "next": None} if on else {"ch": None, "next": {"ch": ch["_id"], "title": t, "start": a, "end": b}}
                    rows.append(Row(t, ("" if a is None else "On now  ·  " if on else clock(a) + "  ·  ") + ch["name"], x, color=BLUE if a and on else MUTED, check=self.number(x)))
                self.lists[1].put(rows)
                self.note.setText(g.status or ("" if rows else "Nothing on now or later matches that."))
            later(lambda: g.search(chans, text), show)
        else:
            self.note.setText("")
            pid = self.app.provider.p["id"]
            fav, own, want = self.app.store.favs(pid, "live"), {x for c in self.app.store.own(pid) for x in c["channels"]}, text.lower().split()
            chans = [c for c in self.app.channels if all(w in c["name"].lower() for w in want)]
            chans.sort(key=lambda c: 0 if c["_id"] in self.first else 1 if c["_id"] in fav else 2 if c["_id"] in own else 3)
            rows = [Row(c["name"], data={"ch": c["_id"], "next": None}) for c in chans[:400]]
            for r in rows:
                r.check = self.number(r.data)
            self.lists[0].put(rows, keep=True)
        self.count()

    def tick(self, x):
        if k := self.number(x):
            del self.ticked[k - 1]
        elif len(self.ticked) < (20 if self.queue else core.MOST):
            self.ticked.append(x)
        for r in self.lists[int(self.programs)].m.rows:
            r.check = self.number(r.data)
        self.stack.currentWidget().viewport().update()
        self.count()

    def count(self):
        n = len(self.ticked)
        if self.queue:
            self.ok.setEnabled(n > 0)
            self.ok.setText(f"Queue {n}" if n else "Queue")
            return
        self.ok.setEnabled(n >= 2)
        self.ok.setText(f"Watch {n}" if n >= 2 else "Watch")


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
        self.small = Small(self)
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
            if self.small.page is self.multi:
                return self.small.back()
            if self.provider and self.pages.currentWidget() is not self.multi and self.fresh():
                return self.open_multi(self.saved_places())
            return self.pick_multi()
        self.leave_player()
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

    def leave_player(self):
        """Back to the lists. What's playing goes on in the small window, unless that's turned off."""
        page = self.pages.currentWidget()
        busy = bool(self.multi.places) if page is self.multi else bool(page is self.player and self.player.item and not self.player.screen.error.startswith("Can't play"))
        if page not in (self.player, self.multi) or not busy or not self.store.get("small", True):
            return None if self.small.page else self.close_player()
        if self.isFullScreen():
            self.toggle_full()
        self.pages.setCurrentWidget(self.came_from)
        self.small.take(page)

    def close_player(self):
        """Ends it and closes every connection."""
        if self.isFullScreen():
            self.toggle_full()
        self.small.give_back()
        self.player.close()
        self.multi.close()
        if self.pages.currentWidget() in (self.player, self.multi):
            self.pages.setCurrentWidget(self.came_from)

    def show_player(self, page):
        if self.pages.currentWidget() not in (self.player, self.multi):
            self.came_from = self.pages.currentWidget()
        self.small.give_back()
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
        p, m = self.player, self.multi

        def both(seq, single, big):
            """For the player, or multiscreen's full-size picture."""
            key(seq, lambda: single() if self.pages.currentWidget() is p else self.pages.currentWidget() is m and m.big and not isinstance(QApplication.focusWidget(), QLineEdit) and big(), True)
        both(["Space", "Media Play"], p.toggle, m.pause_big)
        key(["F", "F11"], self.toggle_full)
        key(["PgUp"], lambda: p.step(-1))
        key(["PgDown"], lambda: p.step(1))
        both(["Left"], lambda: p.skip(-10_000), lambda: m.big.nudge(-10_000))
        both(["Right"], lambda: p.skip(10_000), lambda: m.big.nudge(10_000))
        key(["Up"], lambda: p.vol.setValue(p.vol.value() + 5))
        key(["Down"], lambda: p.vol.setValue(p.vol.value() - 5))
        key(["Backspace"], p.flip)
        key(["R"], lambda: p.item["kind"] == "live" and p.record())
        key(["Ctrl+F"], lambda: self.go("search"), True)
        key(["Escape"], self.escape, True)

    def escape(self):
        if self.pages.currentWidget() is self.multi and self.multi.big:
            self.multi.fill(None)
        elif self.isFullScreen():
            self.toggle_full()
        elif self.pages.currentWidget() is self.multi and self.multi.under.isVisible():
            self.multi.toggle_guide()
        elif self.pages.currentWidget() in (self.player, self.multi):
            self.leave_player()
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

    def cat_names(self):
        """Every category with its id, for a drop-down."""
        return [("All channels", self.ALL), ("⭐  Favourites", self.FAV), ("🕘  Recently watched", self.RECENT)] + [(f"📁  {c['name']}", c["id"]) for c in self.store.own(self.provider.p["id"])] + [
            (c["name"], c["_id"]) for c in self.provider.list("get_live_categories")]

    def by_id(self):
        return {c["_id"]: c for c in self.channels}

    def in_cat(self, cat=None):
        cat = cat or self.cat
        pid = self.provider.p["id"]
        by = self.by_id()
        own = next((c for c in self.store.own(pid) if c["id"] == cat), None)
        if own:
            return own["name"], [by[i] for i in own["channels"] if i in by]
        if cat == self.ALL:
            return "All channels", self.channels
        if cat == self.FAV:
            f = self.store.favs(pid, "live")
            return "Favourites", [c for c in self.channels if c["_id"] in f]
        if cat == self.RECENT:
            return "Recently watched", [by[i] for i in self.store.get(f"recent_{pid}", []) if i in by]
        name = next((c["name"] for c in self.provider.list("get_live_categories") if c["_id"] == cat), "Channels")
        return name, [c for c in self.channels if str(c.get("category_id")) == cat]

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
        if self.pages.currentWidget() is self.multi:    # choosing from the guide under the pictures
            k = self.multi.at
            if show and show[0] > time.time():
                m.addAction(f"Queue for picture {k + 1}, to switch when it starts", lambda: self.multi.put(k, ch["_id"], show))
            m.addAction(f"Show this channel in picture {k + 1} now", lambda: self.multi.put(k, ch["_id"]))
        if show:
            m.addSection(f"{clock(show[0])}  {show[2]}"[:70])
            m.addAction("Record this", lambda: self.ask_record(ch, show))
            m.addAction("Alert me whenever this is on", lambda: self.add_topic(show[2]))
        m.addSection(ch["name"][:60])
        m.addAction("Watch", lambda: self.play_channel(ch))
        m.addAction("Remove from favourites" if ch["_id"] in self.store.favs(pid, "live") else "Add to favourites", lambda: self.toggle_fav("live", ch["_id"], ch["name"]))
        if not show:
            m.addAction("Record", lambda: self.ask_record(ch))
        self.place_menu(m.addMenu("Add to multiscreen"), ch, show)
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
                queue = [{"kind": "series", "id": str(e["id"]), "name": f"S{s} E{e.get('episode_num')} · {e.get('title') or ''}", "sub": info.get("name") or x["name"], "season": int(s) if str(s).isdigit() else None, "episode": int(e["episode_num"]) if str(e.get("episode_num")).isdigit() else None, "tmdb": info.get("tmdb") or info.get("tmdb_id"),
                          "url": pv.url("series", e["id"], e.get("container_extension") or "mp4")} for s, es in seasons for e in es]
                eps.put([Row(q["name"], f"Resume from {span(self.store.progress('series', q['id']))}" if self.store.progress("series", q["id"]) else "", k, x.get("cover")) for k, q in enumerate(queue)])
                eps.picked.connect(lambda k: self.play_file(queue, k))
            later(lambda: pv.call("get_series_info", series_id=x["_id"]), good, bad)
            lay.addWidget(eps, 1)

    def play_file(self, queue, at):
        self.show_player(self.player)
        self.player.play(queue, at)

    # ----- Multiscreen -----

    def multi_key(self):
        return f"multi_pc_{self.provider.p['id']}"

    def fresh(self):
        """Something was added from a menu and hasn't been watched yet."""
        v = self.store.get(self.multi_key())
        return isinstance(v, dict) and bool(v.get("fresh")) and bool(self.saved_places())

    def saved_places(self):
        by = self.by_id()
        ok = [{**x, "ch": x["ch"] if x["ch"] in by else None} for x in core.places_from(self.store.get(self.multi_key()))]
        return core.due_places([x for x in ok if x["ch"] or x["next"]])

    def save_places(self, places, fresh=False):
        self.store.set(self.multi_key(), {"places": places, "fresh": fresh})

    def place_menu(self, m, ch, show):
        """Where to put it: an open place or the oldest, or one you choose."""
        showing = bool(self.multi.places) and self.multi in (self.pages.currentWidget(), self.small.page)
        soon = show if show and show[0] and show[0] > time.time() else None
        by, places = self.by_id(), self.multi.places if showing else self.saved_places()

        def put(i):
            if showing:
                self.multi.put(i, ch["_id"], soon)
            else:
                self.save_places(core.put_place(self.saved_places(), i, ch["_id"], soon), fresh=True)
            self.say(f"Picture {i + 1} switches to {soon[2]} at {clock(soon[0])}" if soon else f"{ch['name']} is in picture {i + 1}" + ("" if showing else ". Open Multiscreen to watch."), 8)
        free = core.free_place(places)
        full = len(places) == core.MOST and all(x["ch"] or x["next"] for x in places)
        m.addAction(("Queue in the oldest place" if soon else "Replace the oldest") if full else "In the open place", lambda: put(free))
        m.addSeparator()
        for i, x in enumerate(places):
            what = " then ".join(filter(None, [by.get(x["ch"], {}).get("name"), *(f"{clock(n['start'])} {n['title']}" for n in core.queue_of(x))]))
            m.addAction(f"{i + 1}:  {what or 'open'}"[:90], lambda i=i: put(i))
        if places and not showing:
            m.addSeparator()
            m.addAction("Clear the others first", lambda: (self.save_places([], True), put(0)))

    def open_multi(self, places):
        self.show_player(self.multi)
        self.multi.show_places(places)

    def pick_multi(self, ch=None):
        if not self.channels:
            return
        now = [{"ch": ch["_id"], "next": None, "more": [], "since": 0}] if ch else self.multi.places or self.saved_places()
        d = MultiDialog(self, now)
        if d.exec() and len(d.ticked) >= 2:
            was = {MultiDialog.key(x): x for x in now}
            self.open_multi([{"since": time.time(), "more": [], **x, **({k: v for k, v in was[MultiDialog.key(x)].items()} if MultiDialog.key(x) in was else {})} for x in d.ticked])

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
        if self.multi.places and (self.pages.currentWidget() is self.multi or self.small.page is self.multi):
            self.multi.second()
        if self.small.page:
            self.small.title()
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
        keep = QCheckBox("Keep playing in a small window when I go back to the lists")
        keep.setChecked(self.store.get("small", True))
        keep.toggled.connect(lambda v: self.store.set("small", v))
        lay.addWidget(keep)
        weak = QCheckBox("Weak Wi-Fi: play live channels up to about 30 seconds behind, so short dropouts don't freeze the picture")
        weak.setToolTip("Goals come that much later, and alerts or messages may tell you first.")
        weak.setChecked(self.store.get("weak_wifi", False))
        weak.toggled.connect(lambda v: self.store.set("weak_wifi", v))
        lay.addWidget(weak)
        row = QWidget()
        r = QHBoxLayout(row)
        r.setContentsMargins(0, 0, 0, 0)
        r.addWidget(label("Find subtitles for movies and shows" if subs.KEY else "Subtitles aren't set up in this version yet"))
        pick = QComboBox()
        for k, n in [("", "Off")] + subs.LANGUAGES:
            pick.addItem(n, k)
        pick.setCurrentIndex(max(0, pick.findData(self.store.get("subs_lang", app_language()))))
        pick.currentIndexChanged.connect(lambda k: self.store.set("subs_lang", pick.itemData(k)))
        r.addWidget(pick)
        user = self.store.get("subs_user", "")
        r.addWidget(button(f"Signed in as {user}. Sign out" if user else "Sign in to OpenSubtitles", self.subs_account))
        r.addStretch(1)
        lay.addWidget(row)
        lay.addWidget(label("On the phone: Settings > Save backup, then copy the file here. It brings your logins, favourites, categories and alerts.", "muted"))
        lay.addWidget(button("Reload channels and guide", lambda: self.provider and (self.providers.clear(), self.use(self.provider.p), self.load_guide(True))), 0, Qt.AlignLeft)
        auto = QCheckBox("Update automatically")
        auto.setChecked(self.store.get("auto_update", True))
        auto.toggled.connect(lambda v: self.store.set("auto_update", v))
        lay.addWidget(auto)
        lay.addWidget(label(f"Version 1.0.{BUILD}\n\nKeys while watching: Space pause · F full screen · Page Up/Down channel · Backspace last channel · R record · arrows volume and skip · Ctrl+F search", "muted"))
        lay.addStretch(1)

    def subs_account(self):
        if self.store.get("subs_user", ""):
            self.store.set("subs_user", "")
            self.store.set("subs_pass", "")
            return self.fill_settings()
        d = QDialog(self)
        d.setWindowTitle("OpenSubtitles account")
        f = QFormLayout(d)
        f.addRow(label("A free account at opensubtitles.com allows 20 downloads a day instead of 5.", "muted"))
        user, word, said = QLineEdit(), QLineEdit(), label("", "muted")
        word.setEchoMode(QLineEdit.Password)
        f.addRow("Username", user)
        f.addRow("Password", word)
        f.addRow(said)

        def go():
            said.setText("Signing in…")

            def good(_):
                self.store.set("subs_user", user.text().strip())
                self.store.set("subs_pass", word.text())
                d.accept()
                self.fill_settings()
            later(lambda: subs.check(user.text().strip(), word.text()), good, lambda e: said.setText(str(e) if isinstance(e, subs.Trouble) else "Couldn't reach OpenSubtitles"))
        f.addRow(button("Sign in", go, "red"))
        self.subs_dialog = (d, user, word, said, go)
        d.open()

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
