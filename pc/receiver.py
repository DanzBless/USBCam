#!/usr/bin/env python3
"""
USBCam receiver — shows the phone camera over USB or Wi-Fi in a borderless,
freely resizable window (for OBS Window Capture or Virtual Camera).

Features:
- Supports BOTH USB (`adb reverse tcp:8420 tcp:8420`) and Wireless Wi-Fi LAN
  with automatic UDP LAN discovery (port 8421) + manual IP / ADB Wi-Fi support.
- Supports Hardware H.264, HEVC (H.265), and legacy/extended JPEG streams.
- HiDPI-aware rendering + optional PC sharpen filter + rotation/mirror/flip.
- Bidirectional remote camera control (switch camera, resolution, codec,
  quality, fps, focus lock, torch) over both USB and Wi-Fi.
"""
from collections import deque
import ctypes
try:
    import ctypes.wintypes
except ImportError:
    pass
import faulthandler
import json
import logging
import os
import shutil
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.request
import zipfile
from logging.handlers import RotatingFileHandler
from pathlib import Path

from PySide6.QtCore import (
    QAbstractNativeEventFilter, QObject, QRect, QRectF, QSize, Qt, QThread,
    QTimer, Signal,
)
from PySide6.QtGui import QActionGroup, QColor, QFont, QIcon, QImage, QPainter, QPixmap, QTransform
from PySide6.QtNetwork import QLocalServer, QLocalSocket
from PySide6.QtWidgets import (
    QApplication, QInputDialog, QMainWindow, QMenu, QSystemTrayIcon,
)

try:
    import numpy as np
    NUMPY_AVAILABLE = True
except ImportError:
    np = None
    NUMPY_AVAILABLE = False

try:
    import av
    AV_AVAILABLE = True
except ImportError:
    av = None
    AV_AVAILABLE = False

try:
    import pyvirtualcam
    VIRTUAL_CAM_AVAILABLE = NUMPY_AVAILABLE
except ImportError:
    pyvirtualcam = None
    VIRTUAL_CAM_AVAILABLE = False

APP_VERSION = "2.0.0"
PORT = 8420
DISCOVERY_PORT = 8421
CHUNK = 256 * 1024

MAGIC_VIDEO = 0x55
MAGIC_META = 0x56
CODEC_JPEG = 1
CODEC_H264 = 2
CODEC_HEVC = 3
FLAG_CONFIG = 0x08
FLAG_KEYFRAME = 0x10

CODEC_NAMES = {
    CODEC_JPEG: "JPEG",
    CODEC_H264: "H.264",
    CODEC_HEVC: "HEVC",
}

SIZE_LABELS = [
    (0, "480p (640x480)"),
    (1, "720p HD (1280x720)"),
    (2, "1080p Full HD (1920x1080)"),
    (3, "1440p 2K (2560x1440)"),
    (4, "2160p 4K (3840x2160)"),
]

PLATFORM_TOOLS_URLS = (
    "https://github.com/DanzBless/USBCam/releases/latest/download/platform-tools-win.zip",
    "https://github.com/studiospike/USBCam/releases/latest/download/platform-tools-win.zip",
    "https://dl.google.com/android/repository/platform-tools-latest-windows.zip",
)

CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0


# ---------------------------------------------------------------------------
# paths / logging
# ---------------------------------------------------------------------------

def app_dir() -> Path:
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


def data_dir() -> Path:
    base = os.environ.get("LOCALAPPDATA") or str(Path.home())
    return Path(base) / "USBCam"


def _meipass_dir():
    meipass = getattr(sys, "_MEIPASS", None)
    return Path(meipass) if meipass else None


LOG = logging.getLogger("usbcam")


def setup_logging():
    LOG.setLevel(logging.INFO)
    if LOG.handlers:
        return
    try:
        folder = data_dir()
        folder.mkdir(parents=True, exist_ok=True)
        handler = RotatingFileHandler(
            folder / "usbcam.log", maxBytes=2_000_000, backupCount=2,
            encoding="utf-8")
        handler.setFormatter(logging.Formatter(
            "%(asctime)s %(levelname)s %(threadName)s %(message)s"))
        LOG.addHandler(handler)
        try:
            fault_fh = open(folder / "usbcam_fault.log", "a", encoding="utf-8")
            faulthandler.enable(file=fault_fh, all_threads=True)
        except Exception:
            pass
    except Exception:
        LOG.addHandler(logging.NullHandler())

    def _excepthook(exc_type, exc, tb):
        LOG.exception("uncaught exception", exc_info=(exc_type, exc, tb))

    sys.excepthook = _excepthook


# ---------------------------------------------------------------------------
# network helpers & wireless LAN discovery
# ---------------------------------------------------------------------------

def get_local_ipv4_addresses():
    """Return non-loopback local IPv4 addresses, primary default-route IP first."""
    ips = []
    # Primary outbound interface IP (no packets sent)
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            ips.append(ip)
    except OSError:
        pass

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    return ips


class WifiDiscoveryThread(threading.Thread):
    """Broadcasts PC presence on UDP 8421 and replies to phone discovery probes."""

    def __init__(self, tcp_port=PORT, discovery_port=DISCOVERY_PORT):
        super().__init__(name="wifi-discovery", daemon=True)
        self.tcp_port = tcp_port
        self.discovery_port = discovery_port
        self._stop = False
        self._sock = None
        self.hostname = socket.gethostname()

    def stop(self):
        self._stop = True
        if self._sock:
            try:
                self._sock.close()
            except OSError:
                pass

    def _beacon_bytes(self):
        ips = ",".join(get_local_ipv4_addresses())
        msg = f"USBCAM_PC|{self.hostname}|{self.tcp_port}|{ips}\n"
        return msg.encode("utf-8")

    def run(self):
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.bind(("0.0.0.0", self.discovery_port))
            sock.settimeout(0.5)
            self._sock = sock
        except OSError as exc:
            LOG.warning("Wi-Fi discovery socket unavailable on UDP %d: %s", self.discovery_port, exc)
            return

        last_beacon = 0.0
        while not self._stop:
            now = time.time()
            if now - last_beacon >= 2.0:
                last_beacon = now
                payload = self._beacon_bytes()
                try:
                    sock.sendto(payload, ("255.255.255.255", self.discovery_port))
                except OSError:
                    pass
                for ip in get_local_ipv4_addresses():
                    parts = ip.split(".")
                    if len(parts) == 4:
                        bcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255"
                        try:
                            sock.sendto(payload, (bcast, self.discovery_port))
                        except OSError:
                            pass

            try:
                data, addr = sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                break

            text = data.decode("utf-8", errors="ignore").strip()
            if text.startswith("USBCAM_DISCOVER"):
                try:
                    sock.sendto(self._beacon_bytes(), addr)
                except OSError:
                    pass


# ---------------------------------------------------------------------------
# adb discovery / bootstrap
# ---------------------------------------------------------------------------

def run_quiet(cmd, **kw):
    kw.setdefault("creationflags", CREATE_NO_WINDOW)
    return subprocess.run(cmd, **kw)


def _candidate_adb_paths():
    dirs = []
    meipass = _meipass_dir()
    if meipass:
        dirs.append(meipass)
    dirs.append(app_dir())
    dirs.append(data_dir())
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        dirs.append(Path(sdk))
    local = os.environ.get("LOCALAPPDATA")
    if local:
        dirs.append(Path(local) / "Android" / "Sdk")

    seen = set()
    for d in dirs:
        try:
            p = (Path(d) / "platform-tools" / "adb.exe").resolve()
        except OSError:
            continue
        if p in seen:
            continue
        seen.add(p)
        yield p

    which = shutil.which("adb")
    if which:
        yield Path(which)


def _adb_works(path) -> bool:
    try:
        run_quiet([str(path), "version"], stdout=subprocess.DEVNULL,
                  stderr=subprocess.DEVNULL, timeout=10, check=True)
        return True
    except Exception:
        return False


def find_adb():
    for path in _candidate_adb_paths():
        if path.is_file() and _adb_works(path):
            return str(path)
    return None


def _download_platform_tools(progress=None) -> str:
    dest = data_dir()
    dest.mkdir(parents=True, exist_ok=True)
    archive = dest / "platform-tools.zip"

    def _fetch(url, context):
        with urllib.request.urlopen(url, timeout=60, context=context) as resp, \
                open(archive, "wb") as out:
            try:
                total = int(resp.headers.get("Content-Length") or 0)
            except (TypeError, ValueError):
                total = 0
            done = 0
            while True:
                chunk = resp.read(256 * 1024)
                if not chunk:
                    break
                out.write(chunk)
                done += len(chunk)
                if progress:
                    progress(done, total)

    last_error = None
    for url in PLATFORM_TOOLS_URLS:
        archive.unlink(missing_ok=True)
        try:
            _fetch(url, ssl.create_default_context())
            break
        except ssl.SSLError:
            LOG.warning("SSL verification failed for %s; retrying unverified", url)
            archive.unlink(missing_ok=True)
            try:
                _fetch(url, ssl._create_unverified_context())
                break
            except Exception as exc:
                last_error = exc
        except Exception as exc:
            last_error = exc
            LOG.warning("download failed from %s: %s", url, exc)
    else:
        raise RuntimeError(f"all download mirrors failed (last: {last_error})")

    root = dest.resolve()
    with zipfile.ZipFile(archive) as zf:
        for info in zf.infolist():
            target = (dest / info.filename).resolve()
            if root not in target.parents and target != root:
                raise RuntimeError(f"unsafe path in zip: {info.filename}")
        zf.extractall(dest)
    archive.unlink(missing_ok=True)

    adb = dest / "platform-tools" / "adb.exe"
    if not adb.is_file():
        raise RuntimeError("platform-tools.zip did not contain adb.exe")
    return str(adb)


def parse_device_states(output: str):
    states = []
    for line in (output or "").splitlines():
        line = line.strip()
        if (not line or line.startswith("List of devices")
                or line.startswith("*") or line.startswith("adb ")):
            continue
        parts = line.split()
        if len(parts) >= 2:
            states.append(parts[1].lower())
    return states


class AdbSetupThread(QThread):
    """Finds/bootstraps adb, maintains `adb reverse`, and reports USB + Wi-Fi readiness."""
    status = Signal(str)

    def __init__(self, port=PORT):
        super().__init__()
        self.port = port
        self._stop = False
        self.adb_path = None

    def _progress(self, done, total):
        if total:
            pct = min(99, int(done * 100 / total))
            self.status.emit(
                f"Downloading adb (Android platform-tools)... {pct}%\n"
                "Wi-Fi streaming already works while this finishes.")
        else:
            self.status.emit(
                f"Downloading adb (Android platform-tools)... {done // 1024} KB\n"
                "Wi-Fi streaming already works while this finishes.")

    @staticmethod
    def _wifi_banner() -> str:
        ips = get_local_ipv4_addresses()
        host = socket.gethostname()
        if ips:
            return f"Wi-Fi ready: open USBCam on phone -> tap \"{host}\" or enter {ips[0]}:{PORT}"
        return "Wi-Fi ready: connect phone & PC to same Wi-Fi and open USBCam on phone"

    def connect_wifi_adb(self, addr: str) -> str:
        adb = self.adb_path or find_adb()
        if not adb:
            return "adb not available yet"
        try:
            res = run_quiet([adb, "connect", addr.strip()], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, timeout=10)
            out = res.stdout.decode(errors="replace").strip()
            return out or "done"
        except Exception as exc:
            return str(exc)

    def run(self):
        self.status.emit(f"Ready for Wi-Fi or USB...\n{self._wifi_banner()}")
        adb = find_adb()
        if not adb:
            LOG.info("adb not found locally; downloading platform-tools")
            try:
                adb = _download_platform_tools(self._progress)
            except Exception as exc:
                LOG.warning("platform-tools download failed (Wi-Fi still usable): %s", exc)
                while not self._stop:
                    self.status.emit(
                        f"Wi-Fi mode active (USB adb unavailable: {exc})\n"
                        f"{self._wifi_banner()}")
                    for _ in range(100):
                        if self._stop:
                            return
                        time.sleep(0.05)
                return

        self.adb_path = adb
        LOG.info("using adb: %s", adb)
        while not self._stop:
            try:
                run_quiet([adb, "start-server"], stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL, timeout=15)
                raw = run_quiet([adb, "devices"], stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=10
                                ).stdout.decode(errors="replace")
                states = parse_device_states(raw)

                if "device" in states:
                    run_quiet([adb, "reverse", f"tcp:{self.port}", f"tcp:{self.port}"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                              timeout=10)
                    self.status.emit(
                        "Phone connected - waiting for video.\n"
                        "Open the USBCam app on your phone (USB or Wi-Fi).\n"
                        f"{self._wifi_banner()}")
                elif "unauthorized" in states:
                    self.status.emit(
                        "USB debugging not authorized (tap Allow on phone).\n"
                        f"{self._wifi_banner()}")
                elif "offline" in states:
                    self.status.emit(
                        "Phone is offline in adb (reconnect USB or use Wi-Fi).\n"
                        f"{self._wifi_banner()}")
                else:
                    self.status.emit(
                        "Waiting for phone (USB or Wi-Fi)\n"
                        f"{self._wifi_banner()}\n"
                        "USB: connect cable with USB debugging enabled")
            except Exception as exc:
                LOG.exception("adb loop error")
                self.status.emit(f"adb error: {exc}\n{self._wifi_banner()}")

            for _ in range(100):
                if self._stop:
                    return
                time.sleep(0.05)

    def stop(self):
        self._stop = True


# ---------------------------------------------------------------------------
# image processing helpers
# ---------------------------------------------------------------------------

def apply_sharpen_rgb(arr):
    """Fast subtle unsharp-mask sharpening on an (H, W, 3) or (H, W, 4) uint8 array."""
    if not NUMPY_AVAILABLE or arr.shape[0] < 3 or arr.shape[1] < 3:
        return arr
    rgb = arr[:, :, :3]
    center = rgb[1:-1, 1:-1].astype(np.int16)
    blur = (
        rgb[:-2, 1:-1].astype(np.int16)
        + rgb[2:, 1:-1].astype(np.int16)
        + rgb[1:-1, :-2].astype(np.int16)
        + rgb[1:-1, 2:].astype(np.int16)
    ) >> 2
    sharp = center + ((center - blur) * 35 // 100)
    out = arr.copy()
    out[1:-1, 1:-1, :3] = np.clip(sharp, 0, 255).astype(np.uint8)
    return out


INSTANCE_PIPE = "USBCam_Instance_v2"


def _make_app_icon() -> QIcon:
    """Create a multi-resolution camera icon for the taskbar and Windows system tray."""
    icon = QIcon()
    for sz in (16, 20, 24, 32, 48, 64):
        pm = QPixmap(sz, sz)
        pm.fill(Qt.transparent)
        p = QPainter(pm)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setPen(Qt.NoPen)
        s = sz / 64.0
        p.scale(s, s)
        p.setBrush(QColor(37, 99, 235))
        p.drawRoundedRect(4, 4, 56, 56, 14, 14)
        p.setBrush(QColor(255, 255, 255))
        p.drawRoundedRect(13, 20, 38, 26, 6, 6)
        p.drawRoundedRect(24, 14, 16, 8, 3, 3)
        p.setBrush(QColor(24, 30, 39))
        p.drawEllipse(23, 24, 18, 18)
        p.setBrush(QColor(96, 165, 250))
        p.drawEllipse(27, 28, 10, 10)
        p.end()
        icon.addPixmap(pm)
    return icon


class _HotkeyFilter(QAbstractNativeEventFilter):
    """Handles Windows global WM_HOTKEY (Ctrl+Alt+U) to toggle tray visibility."""

    WM_HOTKEY = 0x0312

    def __init__(self, hotkey_id, callback):
        super().__init__()
        self.hotkey_id = hotkey_id
        self.callback = callback

    def nativeEventFilter(self, eventType, message):
        if os.name == "nt" and eventType in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
            try:
                msg = ctypes.wintypes.MSG.from_address(int(message))
                if msg.message == self.WM_HOTKEY and msg.wParam == self.hotkey_id:
                    self.callback()
                    return True, 0
            except Exception:
                pass
        return False, 0


class _FrameNotifier(QObject):
    frame_ready = Signal()


class VcamWorker(threading.Thread):
    """Pushes frames asynchronously to OBS Virtual Camera (1920x1080) so Discord /
    Meet / Zoom detect the webcam immediately and never stall the preview window."""

    def __init__(self, width=1920, height=1080, fps=30):
        super().__init__(name="vcam-worker", daemon=True)
        self.width = width
        self.height = height
        self.fps = fps
        self.cam = None
        self.error = None
        self._cond = threading.Condition()
        self._ready = threading.Event()
        self._stop = False
        self._pending = None  # (QImage, backing_ref, rot_deg, flip_v, mirror)
        self._standby = self._make_standby_frame(width, height)
        self._canvas = np.zeros((height, width, 3), dtype=np.uint8)
        self._has_video = False

    @staticmethod
    def _make_standby_frame(w, h):
        img = QImage(w, h, QImage.Format_BGR888)
        img.fill(QColor(16, 19, 24))
        p = QPainter(img)
        p.setPen(QColor(220, 226, 236))
        f1 = QFont()
        f1.setPointSize(38)
        f1.setBold(True)
        p.setFont(f1)
        p.drawText(QRect(0, h // 2 - 60, w, 70), Qt.AlignCenter, "USBCam Ready")
        p.setPen(QColor(135, 150, 170))
        f2 = QFont()
        f2.setPointSize(20)
        p.setFont(f2)
        p.drawText(QRect(0, h // 2 + 15, w, 50), Qt.AlignCenter,
                   "Waiting for phone camera (USB or Wi-Fi)...")
        p.end()
        buf = np.frombuffer(img.constBits(), dtype=np.uint8)
        return np.array(buf.reshape(h, img.bytesPerLine())[:, : w * 3].reshape(h, w, 3),
                        dtype=np.uint8, copy=True)

    def open(self):
        self.start()
        self._ready.wait(timeout=5.0)
        if self.error is not None:
            raise RuntimeError(self.error)
        if self.cam is None:
            raise RuntimeError("virtual camera timed out on startup")
        return self.cam

    def submit(self, img, backing_ref, rot_deg, flip_v, mirror):
        with self._cond:
            self._pending = (img, backing_ref, rot_deg, flip_v, mirror)
            self._cond.notify()

    def stop(self):
        self._stop = True
        with self._cond:
            self._cond.notify_all()
        if self.is_alive():
            self.join(timeout=2.0)

    def _to_bgr_canvas(self, img, rot_deg, flip_v, mirror):
        w, h = self.width, self.height
        rot = rot_deg % 360

        # Fast path when frame is already 1920x1080 BGRA upright
        if (rot == 0 and img.width() == w and img.height() == h
                and img.format() == QImage.Format_RGB32):
            buf = np.frombuffer(img.constBits(), dtype=np.uint8)
            bgr = buf.reshape(h, img.bytesPerLine() // 4, 4)[:, :w, :3]
            if flip_v:
                bgr = bgr[::-1, :]
            if mirror:
                bgr = bgr[:, ::-1]
            return np.array(bgr, dtype=np.uint8, copy=True)

        src = img
        if rot:
            src = src.transformed(QTransform().rotate(rot), Qt.SmoothTransformation)

        sw, sh = src.width(), src.height()
        if sw <= 0 or sh <= 0:
            return self._standby

        # Aspect-ratio-preserving fit inside 1920x1080 (prevents stretched portrait faces)
        scale = min(w / sw, h / sh)
        tw = max(1, min(w, round(sw * scale)))
        th = max(1, min(h, round(sh * scale)))
        if sw != tw or sh != th:
            src = src.scaled(tw, th, Qt.IgnoreAspectRatio, Qt.SmoothTransformation)
        if src.format() != QImage.Format_BGR888:
            src = src.convertToFormat(QImage.Format_BGR888)

        buf = np.frombuffer(src.constBits(), dtype=np.uint8)
        bgr = buf.reshape(th, src.bytesPerLine())[:, : tw * 3].reshape(th, tw, 3)
        if flip_v:
            bgr = bgr[::-1, :]
        if mirror:
            bgr = bgr[:, ::-1]

        if tw == w and th == h:
            return np.array(bgr, dtype=np.uint8, copy=True)

        self._canvas.fill(0)
        x0 = (w - tw) // 2
        y0 = (h - th) // 2
        self._canvas[y0:y0 + th, x0:x0 + tw] = bgr
        return self._canvas

    def run(self):
        try:
            self.cam = pyvirtualcam.Camera(
                width=self.width, height=self.height, fps=self.fps,
                fmt=pyvirtualcam.PixelFormat.BGR)
            self.cam.send(self._standby)
        except Exception as exc:
            self.error = str(exc)
            if self.cam is not None:
                try:
                    self.cam.close()
                except Exception:
                    pass
                self.cam = None
            self._ready.set()
            return

        self._ready.set()
        try:
            while not self._stop:
                item = None
                with self._cond:
                    if self._pending is None and not self._stop:
                        self._cond.wait(timeout=0.25)
                    if self._stop:
                        break
                    item = self._pending
                    self._pending = None

                if item is None:
                    if not self._has_video:
                        self.cam.send(self._standby)
                    continue

                img, _backing, rot_deg, flip_v, mirror = item
                frame_bgr = self._to_bgr_canvas(img, rot_deg, flip_v, mirror)
                self.cam.send(frame_bgr)
                self._has_video = True
        except Exception as exc:
            self.error = str(exc)
            LOG.exception("virtual camera worker send failed")
        finally:
            if self.cam is not None:
                try:
                    self.cam.close()
                except Exception:
                    pass
                self.cam = None


# ---------------------------------------------------------------------------
# frame server + H.264 / HEVC / JPEG decoder
# ---------------------------------------------------------------------------

class FrameReader(threading.Thread):
    """TCP server on 0.0.0.0:PORT accepting both USB (`127.0.0.1`) and Wi-Fi phones.
    Decouples socket reads from video decoding so OS TCP buffers never accumulate lag."""

    def __init__(self, host="0.0.0.0", port=PORT, on_frame=None):
        super().__init__(name="frame-reader", daemon=True)
        self.server = None
        self.sock = None
        self._sock_lock = threading.Lock()
        self.lock = threading.Lock()
        self.current = None        # QImage (Format_RGB32 / RGB888)
        self._current_backing = None
        self.current_rot_deg = 0
        self.counter = 0
        self.host = host
        self.port = port
        self.stop_flag = False
        self.error = None
        self._on_frame = on_frame

        self.transport_label = ""
        self.active_codec = CODEC_JPEG
        self.meta = {}
        self.sharpen_enabled = False
        self.manual_rot = None     # None = auto from phone, else 0/90/180/270

        self._pkt_cond = threading.Condition()
        self._pkt_queue = deque()
        self._session_seq = 0
        self._last_idr_req = 0.0

        self._codec_ctx = None
        self._decoder_codec_id = None
        self._config_bytes = b""

    def stop(self):
        self.stop_flag = True
        with self._pkt_cond:
            self._pkt_cond.notify_all()
        with self._sock_lock:
            socks = (self.sock, self.server)
        for s in socks:
            try:
                if s:
                    s.shutdown(socket.SHUT_RDWR)
                    s.close()
            except OSError:
                pass

    def send_command(self, cmd_kv: str) -> bool:
        """Send a live control command back to the connected phone (USB or Wi-Fi)."""
        with self._sock_lock:
            s = self.sock
        if s is None:
            return False
        try:
            msg = f"CMD {cmd_kv.strip()}\n".encode("utf-8")
            s.sendall(msg)
            return True
        except OSError:
            return False

    def _reset_decoder(self):
        self._codec_ctx = None
        self._decoder_codec_id = None
        self._config_bytes = b""

    def _ensure_decoder(self, codec_id: int):
        if not AV_AVAILABLE or codec_id not in (CODEC_H264, CODEC_HEVC):
            return None
        if self._codec_ctx is not None and self._decoder_codec_id == codec_id:
            return self._codec_ctx
        name = "h264" if codec_id == CODEC_H264 else "hevc"
        ctx = av.CodecContext.create(name, "r")
        ctx.thread_type = "SLICE"
        ctx.thread_count = 4
        try:
            ctx.flags |= av.codec.context.Flags.low_delay
        except Exception:
            pass
        self._codec_ctx = ctx
        self._decoder_codec_id = codec_id
        return ctx

    def run(self):
        try:
            self.server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            self.server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.server.bind((self.host, self.port))
            self.server.listen(2)
        except OSError as exc:
            self.error = (
                f"Cannot listen on port {self.port}: {exc}\n"
                "Another program is using that port. Close it and restart USBCam.")
            LOG.exception("failed to open TCP listener")
            return

        dec_thread = threading.Thread(target=self._decode_loop, name="frame-decoder", daemon=True)
        dec_thread.start()

        while not self.stop_flag:
            try:
                conn, addr = self.server.accept()
            except OSError:
                break

            peer_ip = addr[0] if addr else ""
            transport = "USB" if peer_ip in ("127.0.0.1", "::1") else f"Wi-Fi ({peer_ip})"
            LOG.info("phone stream connected via %s", transport)
            try:
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                conn.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 64 * 1024)
                conn.settimeout(4.0)
                with self._sock_lock:
                    self.sock = conn
                with self._pkt_cond:
                    self._session_seq += 1
                    self._pkt_queue.clear()
                    self._pkt_cond.notify_all()
                with self.lock:
                    self.transport_label = transport
                    self.current = None
                    self._current_backing = None
                    self.counter = 0
                if not AV_AVAILABLE:
                    self.send_command("codec=1")
                while not self.stop_flag:
                    self._rx_packet(conn)
            except OSError as exc:
                LOG.info("phone stream disconnected (%s): %s", transport, exc)
            finally:
                with self._sock_lock:
                    if self.sock is conn:
                        self.sock = None
                try:
                    conn.close()
                except OSError:
                    pass
                with self.lock:
                    self.transport_label = ""

    def _rx_packet(self, s):
        header = self.recv_exact(s, 4)
        (length,) = struct.unpack("<I", header)
        if length <= 1 or length > 25 * 1024 * 1024:
            raise OSError(f"bad frame length: {length}")
        payload = self.recv_exact(s, length)

        tag = payload[0]
        if tag == MAGIC_META:
            try:
                meta = json.loads(payload[1:].decode("utf-8"))
                with self.lock:
                    self.meta = meta
            except Exception:
                pass
            return

        if tag == MAGIC_VIDEO:
            if len(payload) < 4:
                return
            codec_id = payload[1]
            flags = payload[2]
            rot_idx = (flags >> 1) & 0x03
            is_config = bool(flags & FLAG_CONFIG)
            is_key = bool(flags & FLAG_KEYFRAME)
            data = payload[3:]
        else:
            codec_id = CODEC_JPEG
            rot_idx = 0
            is_config = False
            is_key = True
            data = payload[1:]

        with self._pkt_cond:
            item = (self._session_seq, codec_id, rot_idx, is_config, is_key, data)
            if codec_id == CODEC_JPEG:
                # Only keep newest JPEG in queue
                self._pkt_queue.clear()
                self._pkt_queue.append(item)
            elif is_key and not is_config:
                # Keyframe arrived: discard stale non-config frames ahead of it
                kept = [x for x in self._pkt_queue if x[3]]
                self._pkt_queue.clear()
                self._pkt_queue.extend(kept)
                self._pkt_queue.append(item)
            else:
                self._pkt_queue.append(item)
                if len(self._pkt_queue) > 3:
                    now = time.monotonic()
                    if now - self._last_idr_req > 0.35:
                        self._last_idr_req = now
                        self.send_command("idr=1")
            self._pkt_cond.notify()

    def _decode_loop(self):
        last_seq = -1
        while not self.stop_flag:
            with self._pkt_cond:
                while not self.stop_flag and not self._pkt_queue:
                    self._pkt_cond.wait(timeout=0.25)
                if self.stop_flag:
                    break
                seq, codec_id, rot_idx, is_config, is_key, data = self._pkt_queue.popleft()

            if seq != last_seq:
                self._reset_decoder()
                last_seq = seq

            decoded = self._decode_packet(codec_id, rot_idx, is_config, is_key, data)
            if decoded is not None:
                img, backing, rot_deg = decoded
                if img is not None and not img.isNull():
                    with self.lock:
                        self.active_codec = codec_id
                        self.current = img
                        self._current_backing = backing
                        self.current_rot_deg = rot_deg
                        self.counter += 1
                    cb = self._on_frame
                    if cb is not None:
                        cb()

    def _decode_packet(self, codec_id: int, rot_idx: int, is_config: bool,
                       is_key: bool, data: bytes):
        rot_deg = self.manual_rot if self.manual_rot is not None else (rot_idx * 90)

        if codec_id == CODEC_JPEG:
            img = QImage.fromData(data, "JPEG")
            if img.isNull():
                return None
            if self.sharpen_enabled and NUMPY_AVAILABLE:
                rgb_img = img.convertToFormat(QImage.Format_RGB32)
                w, h = rgb_img.width(), rgb_img.height()
                arr = np.frombuffer(rgb_img.constBits(), dtype=np.uint8)
                arr = arr.reshape(h, rgb_img.bytesPerLine())[:, : w * 4].reshape(h, w, 4)
                sharp = apply_sharpen_rgb(arr)
                return QImage(sharp.data, w, h, w * 4, QImage.Format_RGB32), sharp, rot_deg
            return img, None, rot_deg

        if not AV_AVAILABLE:
            return None

        ctx = self._ensure_decoder(codec_id)
        if ctx is None:
            return None

        if is_config:
            if not data:
                return None
            self._config_bytes = data
            try:
                ctx.decode(self._make_av_packet(data))
            except Exception:
                pass
            return None

        packet_bytes = data
        if is_key and self._config_bytes:
            packet_bytes = self._config_bytes + data
            self._config_bytes = b""

        if not packet_bytes:
            return None

        try:
            frames = ctx.decode(self._make_av_packet(packet_bytes))
        except Exception as exc:
            LOG.debug("video decode error (%s), requesting IDR: %s",
                      CODEC_NAMES.get(codec_id, codec_id), exc)
            self.send_command("idr=1")
            return None

        if not frames:
            return None

        vf = frames[-1]
        bgra = vf.to_ndarray(format="bgra")
        if self.sharpen_enabled:
            bgra = apply_sharpen_rgb(bgra)
        h, w, _ = bgra.shape
        img = QImage(bgra.data, w, h, w * 4, QImage.Format_RGB32)
        return img, bgra, rot_deg

    @staticmethod
    def _make_av_packet(data: bytes):
        # av.Packet(bytes) wraps Python memory directly with 0 trailing padding,
        # causing FFmpeg's H.264/HEVC RBSP/start-code scanner to segfault when a
        # packet ends near a page boundary. av.Packet(int) uses av_new_packet(),
        # which allocates AV_INPUT_BUFFER_PADDING_SIZE (64) zeroed bytes.
        pkt = av.Packet(len(data))
        if data:
            pkt.update(data)
        return pkt

    @staticmethod
    def recv_exact(s, n):
        chunks = []
        while n > 0:
            chunk = s.recv(min(n, CHUNK))
            if not chunk:
                raise OSError("closed")
            chunks.append(chunk)
            n -= len(chunk)
        return b"".join(chunks)

    def get_frame(self):
        with self.lock:
            return self.current, self.counter, self.transport_label, self.active_codec, self.meta

    def get_frame_state(self):
        with self.lock:
            return (self.current, self._current_backing, self.current_rot_deg,
                    self.counter, self.transport_label, self.active_codec, self.meta)


# ---------------------------------------------------------------------------
# window
# ---------------------------------------------------------------------------

class VideoWindow(QMainWindow):
    """Borderless window showing ONLY the video (plus status while waiting)."""

    def __init__(self, enable_instance_server=False):
        super().__init__()
        self.setWindowFlags(Qt.FramelessWindowHint | Qt.Window)
        self.setMinimumSize(160, 90)
        self.setMouseTracking(True)
        self._app_icon = _make_app_icon()
        self.setWindowIcon(self._app_icon)
        app = QApplication.instance()
        if app is not None:
            app.setWindowIcon(self._app_icon)

        self.discovery = WifiDiscoveryThread()
        self.discovery.start()

        self._notifier = _FrameNotifier(self)
        self._notifier.frame_ready.connect(self.tick, Qt.QueuedConnection)

        self.reader = FrameReader(on_frame=self._notifier.frame_ready.emit)
        self.reader.start()

        self.adb_thread = AdbSetupThread()
        self.adb_thread.status.connect(self._on_adb_status)
        self.adb_thread.start()

        self.mirrored = False
        self.flip_v = False
        self.mirror_vcam = False
        self._last_counter = -1
        self._pixmap = None
        self._last_image = None
        self._last_backing = None
        self._rot_deg = 0
        self._drag_offset = None
        self._resize_mode = None
        self._resize_from = None
        self._move_offset = None
        self._fps_frames = 0
        self._fps_t0 = time.time()
        self._fps = 0.0
        self._status = "Starting..."
        self._last_logged_status = None
        self._last_frame_at = 0.0
        self._transport = ""
        self._codec_id = CODEC_JPEG
        self._phone_meta = {}

        self._vcam_worker = None
        self._vcam = None
        self._vcam_error = None
        if not VIRTUAL_CAM_AVAILABLE:
            self._vcam_error = "pyvirtualcam/numpy not installed"
        else:
            # Auto-start OBS Virtual Camera on launch so Discord / Meet / Zoom detect it immediately
            self._start_vcam()

        self._set_status(self._with_vcam(self._status))
        self._tray = None
        self._tray_menu = None
        self._tray_notified = False
        self._instance_server = None
        self._hotkey_filter = None
        self._hotkey_id = 1
        self._setup_tray()
        self._setup_global_hotkey()
        if enable_instance_server:
            self._setup_instance_server()

        self.timer = QTimer(self)
        self.timer.timeout.connect(self.tick)
        self.timer.start(100)

    def _setup_tray(self):
        if not QSystemTrayIcon.isSystemTrayAvailable():
            LOG.warning("system tray not available")
            return
        tray = QSystemTrayIcon(self._app_icon, self)
        tray.setToolTip(f"USBCam {APP_VERSION}")
        tray_menu = QMenu()
        self._populate_tray_menu(tray_menu)
        tray_menu.aboutToShow.connect(lambda: self._populate_tray_menu(tray_menu))
        tray.setContextMenu(tray_menu)
        tray.activated.connect(self._on_tray_activated)
        tray.show()
        self._tray = tray
        self._tray_menu = tray_menu
        LOG.info("system tray icon shown (visible=%s)", tray.isVisible())

    def _setup_global_hotkey(self):
        if os.name != "nt":
            return
        try:
            import ctypes.wintypes
            app = QApplication.instance()
            if app is None:
                return
            hwnd = int(self.winId())
            # Ctrl+Alt+U (MOD_ALT=1, MOD_CONTROL=2, MOD_NOREPEAT=0x4000, VK_U=0x55)
            if ctypes.windll.user32.RegisterHotKey(hwnd, self._hotkey_id, 0x0001 | 0x0002 | 0x4000, 0x55):
                flt = _HotkeyFilter(self._hotkey_id, self._toggle_tray_visibility)
                app.installNativeEventFilter(flt)
                self._hotkey_filter = flt
                LOG.info("global hotkey Ctrl+Alt+U registered")
        except Exception as exc:
            LOG.debug("could not register global hotkey: %s", exc)

    def _setup_instance_server(self):
        QLocalServer.removeServer(INSTANCE_PIPE)
        srv = QLocalServer(self)
        if srv.listen(INSTANCE_PIPE):
            srv.newConnection.connect(self._on_instance_message)
            self._instance_server = srv
        else:
            LOG.warning("instance server failed: %s", srv.errorString())

    def _on_instance_message(self):
        if self._instance_server is None:
            return
        while self._instance_server.hasPendingConnections():
            sock = self._instance_server.nextPendingConnection()
            if sock is None:
                continue
            sock.waitForReadyRead(100)
            cmd = bytes(sock.readAll()).decode("utf-8", errors="ignore").strip().upper()
            sock.disconnectFromServer()
            sock.deleteLater()
            if cmd == "HIDE":
                self.hide_to_tray()
            else:
                self.show_from_tray()

    def _on_tray_activated(self, reason):
        if reason in (QSystemTrayIcon.Trigger, QSystemTrayIcon.DoubleClick):
            self._toggle_tray_visibility()

    def _toggle_tray_visibility(self):
        if self.isVisible():
            self.hide_to_tray()
        else:
            self.show_from_tray()

    def hide_to_tray(self):
        if self._tray is None:
            self.showMinimized()
            return
        self.hide()
        if not self._tray_notified:
            self._tray_notified = True
            vtxt = " (Virtual camera active)" if self._vcam is not None else ""
            self._tray.showMessage(
                "USBCam",
                f"Hidden in tray{vtxt}. Restore via tray icon (^ arrow), Ctrl+Alt+U, or re-open USBCam.",
                QSystemTrayIcon.Information, 3500)

    def show_from_tray(self):
        if self._last_image is not None and not self._last_image.isNull():
            self._pixmap = QPixmap.fromImage(self._last_image)
        self.show()
        self.raise_()
        self.activateWindow()
        self.update()

    def _populate_tray_menu(self, menu):
        menu.clear()
        act_vis = menu.addAction("Hide to tray" if self.isVisible() else "Show window")
        f = act_vis.font()
        f.setBold(True)
        act_vis.setFont(f)
        act_vis.triggered.connect(self._toggle_tray_visibility)
        menu.addSeparator()
        self._add_vcam_actions(menu)
        self._add_phone_menu(menu)
        menu.addSeparator()
        menu.addAction("Open log file", self._open_log)
        menu.addAction("Quit USBCam", self.close)

    # ---------- status / title ----------
    def _set_status(self, msg):
        self._status = msg
        if self._pixmap is None:
            first = msg.splitlines()[0] if msg else ""
            self.setWindowTitle(f"USBCam {APP_VERSION} - {first}")
            self.update()

    def _on_adb_status(self, msg):
        flat = msg.replace("\n", " | ")
        if flat != self._last_logged_status:
            self._last_logged_status = flat
            LOG.info("status: %s", flat)
        self._set_status(self._with_vcam(msg))

    def _with_vcam(self, msg):
        if self._vcam is not None:
            dev = getattr(self._vcam, "device", "OBS Virtual Camera")
            return msg + f'\nVirtual camera ON -> select "{dev}" in Discord / Meet / Zoom'
        if self._vcam_error:
            return msg + f"\n(virtual camera unavailable: {self._vcam_error})"
        return msg

    # ---------- drawing ----------
    def paintEvent(self, ev):
        p = QPainter(self)
        p.fillRect(self.rect(), Qt.black)

        if self._pixmap is None:
            self._paint_message(p)
            return

        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        pw = self._pixmap.width()
        ph = self._pixmap.height()
        if pw <= 0 or ph <= 0:
            return

        rot = self._rot_deg % 360
        eff_w, eff_h = (ph, pw) if rot in (90, 270) else (pw, ph)
        win_w, win_h = float(self.width()), float(self.height())
        scale = min(win_w / eff_w, win_h / eff_h)
        draw_w = eff_w * scale
        draw_h = eff_h * scale
        raw_w, raw_h = (draw_h, draw_w) if rot in (90, 270) else (draw_w, draw_h)

        p.save()
        p.translate(win_w / 2.0, win_h / 2.0)
        sx = -1.0 if self.mirrored else 1.0
        sy = -1.0 if self.flip_v else 1.0
        if sx != 1.0 or sy != 1.0:
            p.scale(sx, sy)
        if rot:
            p.rotate(rot)
        p.drawPixmap(QRectF(-raw_w / 2.0, -raw_h / 2.0, raw_w, raw_h),
                     self._pixmap, QRectF(0.0, 0.0, float(pw), float(ph)))
        p.restore()

    def _paint_message(self, p):
        w, h = self.width(), self.height()
        margin = max(16, min(48, w // 12))

        p.setPen(QColor(255, 255, 255))
        title_font = QFont()
        title_font.setPointSize(max(13, min(30, w // 34)))
        title_font.setBold(True)
        p.setFont(title_font)
        p.drawText(QRect(margin, margin, w - 2 * margin, 60),
                   Qt.AlignHCenter | Qt.AlignTop, f"USBCam {APP_VERSION} (USB + Wi-Fi)")

        body_font = QFont()
        body_font.setPointSize(max(9, min(15, w // 64)))
        p.setFont(body_font)

        msg = self._status
        if self.reader.error:
            msg = self.reader.error

        body_rect = QRect(margin, margin + 64, w - 2 * margin, h - margin - 120)
        p.setPen(QColor(225, 225, 225))
        p.drawText(body_rect,
                   Qt.AlignHCenter | Qt.AlignTop | Qt.TextWordWrap, msg)

        if h > 220:
            hint_font = QFont()
            hint_font.setPointSize(max(8, min(12, w // 80)))
            p.setFont(hint_font)
            p.setPen(QColor(140, 140, 140))
            p.drawText(QRect(margin, h - margin - 40, w - 2 * margin, 40),
                       Qt.AlignHCenter | Qt.AlignBottom,
                       "Right-click for menu  |  H hide to tray  |  F11 fullscreen  |  Esc exit fullscreen")

    def tick(self):
        if self.reader.error:
            if self._pixmap is None:
                self.setWindowTitle(f"USBCam {APP_VERSION} - port {self.reader.port} busy")
                self.update()
            return

        img, backing, rot_deg, counter, transport, codec_id, meta = self.reader.get_frame_state()
        if counter == self._last_counter or img is None:
            return
        self._last_counter = counter
        self._transport = transport
        self._codec_id = codec_id
        self._phone_meta = meta
        self._rot_deg = rot_deg

        if not img.isNull():
            self._last_backing = backing
            self._last_image = img
            self._last_frame_at = time.time()
            self._fps_frames += 1
            self._send_to_vcam(img)

            now = time.time()
            if now - self._fps_t0 >= 1.0:
                self._fps = self._fps_frames / (now - self._fps_t0)
                self._fps_frames = 0
                self._fps_t0 = now
                iw, ih = img.width(), img.height()
                w, h = (ih, iw) if (rot_deg % 360) in (90, 270) else (iw, ih)
                cname = CODEC_NAMES.get(codec_id, "?")
                tlabel = transport or "Connected"
                title = f"USBCam {APP_VERSION} - {tlabel} - {cname} {w}x{h} @ {self._fps:.0f} fps"
                self.setWindowTitle(title)
                if self._tray is not None:
                    self._tray.setToolTip(title)

            if self.isVisible():
                self._pixmap = QPixmap.fromImage(img)
                self.update()

    # ---------- virtual camera ----------
    def _send_to_vcam(self, img):
        if self._vcam_worker is None:
            return
        if self._vcam_worker.error:
            self._vcam_error = self._vcam_worker.error
            self._stop_vcam()
            return
        self._vcam_worker.submit(
            img, self._last_backing, self._rot_deg, self.flip_v, self.mirror_vcam)

    def _start_vcam(self):
        if self._vcam is not None:
            return
        if not VIRTUAL_CAM_AVAILABLE:
            self._vcam_error = "pyvirtualcam/numpy not installed"
            return
        try:
            worker = VcamWorker(width=1920, height=1080, fps=30)
            self._vcam = worker.open()
            self._vcam_worker = worker
            self._vcam_error = None
            LOG.info("virtual camera started 1920x1080 (%s)", getattr(self._vcam, "device", ""))
            self._status = self._with_vcam(self._status.split("\nVirtual camera")[0].split("\n(virtual")[0])
        except Exception as e:
            LOG.exception("virtual camera start failed")
            self._vcam_error = str(e)
            self._vcam = None
            self._vcam_worker = None

    def _stop_vcam(self):
        if self._vcam_worker is not None:
            self._vcam_worker.stop()
            self._vcam_worker = None
        elif self._vcam is not None:
            try:
                self._vcam.close()
            except Exception:
                pass
        self._vcam = None
        self._status = self._with_vcam(self._status.split("\nVirtual camera")[0].split("\n(virtual")[0])

    def _open_log(self):
        log_path = data_dir() / "usbcam.log"
        try:
            if not log_path.exists():
                log_path.parent.mkdir(parents=True, exist_ok=True)
                log_path.touch()
            os.startfile(str(log_path))
        except Exception:
            LOG.exception("could not open log file")

    # ---------- menu / controls ----------
    def _add_phone_menu(self, parent_menu):
        phone_menu = parent_menu.addMenu("Phone Camera & Quality")
        cur_facing = self._phone_meta.get("facing", 0)
        act_sw = phone_menu.addAction(
            "Switch to Back camera" if cur_facing == 1 else "Switch to Front camera")
        act_sw.triggered.connect(lambda: self.reader.send_command(
            f"facing={0 if cur_facing == 1 else 1}"))

        res_menu = phone_menu.addMenu("Resolution")
        cur_sz = self._phone_meta.get("sizeIndex", 2)
        for idx, lbl in SIZE_LABELS:
            a = res_menu.addAction(lbl)
            a.setCheckable(True)
            a.setChecked(cur_sz == idx)
            a.triggered.connect(lambda _=False, i=idx: self.reader.send_command(f"size={i}"))

        codec_menu = phone_menu.addMenu("Codec")
        cur_codec = self._phone_meta.get("codec", self._codec_id)
        for cid, clbl in [(CODEC_H264, "H.264 (Sharp + Wireless)"),
                          (CODEC_HEVC, "HEVC H.265 (Best 4K/Wi-Fi)"),
                          (CODEC_JPEG, "JPEG (Legacy)")]:
            a = codec_menu.addAction(clbl)
            a.setCheckable(True)
            a.setChecked(cur_codec == cid)
            if cid != CODEC_JPEG and not AV_AVAILABLE:
                a.setEnabled(False)
            a.triggered.connect(lambda _=False, c=cid: self.reader.send_command(f"codec={c}"))

        qual_menu = phone_menu.addMenu("Quality Preset")
        cur_q = self._phone_meta.get("quality", 1)
        for qid, qlbl in [(0, "Standard"), (1, "High (Sharp)"), (2, "Ultra (Studio)")]:
            a = qual_menu.addAction(qlbl)
            a.setCheckable(True)
            a.setChecked(cur_q == qid)
            a.triggered.connect(lambda _=False, q=qid: self.reader.send_command(f"quality={q}"))

        fps_menu = phone_menu.addMenu("Frame Rate")
        cur_fps = self._phone_meta.get("fps", 30)
        for fval in (30, 60):
            a = fps_menu.addAction(f"{fval} fps")
            a.setCheckable(True)
            a.setChecked((fval == 60 and cur_fps >= 55) or (fval == 30 and cur_fps < 55))
            a.triggered.connect(lambda _=False, f=fval: self.reader.send_command(f"fps={f}"))

        phone_menu.addSeparator()
        phone_menu.addAction("Focus & Lock now", lambda: self.reader.send_command("af=trigger"))
        phone_menu.addAction("Continuous Auto Focus", lambda: self.reader.send_command("af=auto"))
        if self._phone_meta.get("hasTorch", False):
            torch_on = bool(self._phone_meta.get("torch", False))
            phone_menu.addAction("Turn Torch OFF" if torch_on else "Turn Torch ON",
                                 lambda: self.reader.send_command(f"torch={0 if torch_on else 1}"))

    def _add_vcam_actions(self, menu):
        if VIRTUAL_CAM_AVAILABLE:
            act_vc = menu.addAction("Virtual camera (Discord / Meet / Zoom)")
            act_vc.setCheckable(True)
            act_vc.setChecked(self._vcam is not None)
            act_vc.triggered.connect(self._toggle_vcam)

            act_mv = menu.addAction("Mirror virtual camera output")
            act_mv.setCheckable(True)
            act_mv.setChecked(self.mirror_vcam)
            act_mv.triggered.connect(self._toggle_mirror_vcam)
        elif self._vcam_error:
            act_vc = menu.addAction(f"Virtual camera unavailable ({self._vcam_error})")
            act_vc.setEnabled(False)

    def contextMenuEvent(self, ev):
        menu = QMenu(self)

        act_top = menu.addAction("Always on top")
        act_top.setCheckable(True)
        act_top.setChecked(bool(self.windowFlags() & Qt.WindowStaysOnTopHint))
        act_top.triggered.connect(self._toggle_top)

        act_mir = menu.addAction("Mirror")
        act_mir.setCheckable(True)
        act_mir.setChecked(self.mirrored)
        act_mir.triggered.connect(self._toggle_mirror)

        act_fv = menu.addAction("Flip vertical")
        act_fv.setCheckable(True)
        act_fv.setChecked(self.flip_v)
        act_fv.triggered.connect(self._toggle_flip_v)

        act_sharp = menu.addAction("Extra sharpen (PC filter)")
        act_sharp.setCheckable(True)
        act_sharp.setChecked(self.reader.sharpen_enabled)
        act_sharp.setEnabled(NUMPY_AVAILABLE)
        act_sharp.triggered.connect(self._toggle_sharpen)

        rot_menu = menu.addMenu("Rotation")
        rot_grp = QActionGroup(rot_menu)
        for label, val in [("Auto (from phone)", None), ("0 deg", 0), ("90 deg", 90),
                           ("180 deg", 180), ("270 deg", 270)]:
            a = rot_menu.addAction(label)
            a.setCheckable(True)
            a.setChecked(self.reader.manual_rot == val)
            a.triggered.connect(lambda _=False, v=val: self._set_rotation(v))
            rot_grp.addAction(a)

        act_fs = menu.addAction("Fullscreen")
        act_fs.setCheckable(True)
        act_fs.setChecked(self.isFullScreen())
        act_fs.triggered.connect(self._toggle_fullscreen)

        self._add_phone_menu(menu)

        # Wireless helpers
        wifi_menu = menu.addMenu("Wireless (Wi-Fi)")
        ips = get_local_ipv4_addresses()
        ip_text = f"{ips[0]}:{PORT}" if ips else f"Port {PORT}"
        wifi_menu.addAction(f"Copy PC Wi-Fi address ({ip_text})",
                            lambda: QApplication.clipboard().setText(ips[0] if ips else ""))
        wifi_menu.addAction("Connect ADB over Wi-Fi (IP:Port)...", self._prompt_adb_wifi)

        menu.addSeparator()
        self._add_vcam_actions(menu)

        menu.addSeparator()
        if self._tray is not None:
            menu.addAction("Hide to tray (H / Ctrl+Alt+U)", self.hide_to_tray)
            if os.name == "nt":
                menu.addAction("Taskbar tray icon settings...",
                               lambda: os.startfile("ms-settings:taskbar"))
        menu.addAction("Minimize to taskbar", self.showMinimized)
        menu.addAction("Open log file", self._open_log)
        menu.addAction("Quit USBCam", self.close)
        menu.exec(ev.globalPos())

    def _prompt_adb_wifi(self):
        addr, ok = QInputDialog.getText(
            self, "Connect ADB over Wi-Fi",
            "Enter phone IP:Port (e.g. 192.168.1.24:5555):")
        if ok and addr.strip():
            res = self.adb_thread.connect_wifi_adb(addr.strip())
            LOG.info("adb connect %s -> %s", addr.strip(), res)

    def _toggle_top(self):
        on = not (self.windowFlags() & Qt.WindowStaysOnTopHint)
        self.setWindowFlag(Qt.WindowStaysOnTopHint, on)
        self.show()

    def _toggle_mirror(self):
        self.mirrored = not self.mirrored
        self.update()

    def _toggle_mirror_vcam(self):
        self.mirror_vcam = not self.mirror_vcam

    def _toggle_flip_v(self):
        self.flip_v = not self.flip_v
        self.update()

    def _toggle_sharpen(self):
        self.reader.sharpen_enabled = not self.reader.sharpen_enabled

    def _set_rotation(self, val):
        self.reader.manual_rot = val

    def _toggle_vcam(self):
        if self._vcam is not None:
            self._stop_vcam()
        else:
            self._start_vcam()

    def _toggle_fullscreen(self):
        if self.isFullScreen():
            self.showNormal()
        else:
            self.showFullScreen()

    def keyPressEvent(self, ev):
        if ev.key() == Qt.Key_Escape and self.isFullScreen():
            self.showNormal()
        elif ev.key() == Qt.Key_F11:
            self._toggle_fullscreen()
        elif ev.key() == Qt.Key_H:
            self.hide_to_tray()

    # ---------- drag & resize (frameless: manual hit-test on edges) ----------
    M = 6

    def _hit(self, pos):
        m = self.M
        parts = ""
        if pos.x() <= m: parts += "L,"
        if pos.x() >= self.width() - m: parts += "R,"
        if pos.y() <= m: parts += "T,"
        if pos.y() >= self.height() - m: parts += "B,"
        return parts

    def _update_cursor(self, parts):
        c = {
            "L,": Qt.SizeHorCursor, "R,": Qt.SizeHorCursor,
            "T,": Qt.SizeVerCursor, "B,": Qt.SizeVerCursor,
            "L,T,": Qt.SizeFDiagCursor, "R,B,": Qt.SizeFDiagCursor,
            "R,T,": Qt.SizeBDiagCursor, "L,B,": Qt.SizeBDiagCursor,
        }.get(parts)
        if c:
            self.setCursor(c)
        else:
            self.unsetCursor()

    def mousePressEvent(self, ev):
        if ev.button() != Qt.LeftButton:
            return
        self._resize_mode = self._hit(ev.position().toPoint())
        if self._resize_mode:
            self._drag_offset = ev.globalPosition().toPoint()
            self._resize_from = self.frameGeometry()
        else:
            self._move_offset = ev.globalPosition().toPoint() - self.frameGeometry().topLeft()

    def mouseMoveEvent(self, ev):
        self._update_cursor(self._hit(ev.position().toPoint()))
        if not (ev.buttons() & Qt.LeftButton):
            return
        g = ev.globalPosition().toPoint()
        if self._resize_mode:
            base = self._resize_from
            new = QRect(base.topLeft(), base.size())
            if "L" in self._resize_mode:
                new.setLeft(min(g.x(), base.right() - self.minimumWidth()))
            if "T" in self._resize_mode:
                new.setTop(min(g.y(), base.bottom() - self.minimumHeight()))
            if "R" in self._resize_mode:
                new.setRight(max(g.x(), base.left() + self.minimumWidth() - 1))
            if "B" in self._resize_mode:
                new.setBottom(max(g.y(), base.top() + self.minimumHeight() - 1))
            self.setGeometry(new)
        elif self._move_offset is not None:
            self.move(g - self._move_offset)

    def mouseReleaseEvent(self, ev):
        self._resize_mode = None
        self._drag_offset = None
        self._move_offset = None

    def closeEvent(self, ev):
        if self._hotkey_filter is not None and os.name == "nt":
            try:
                ctypes.windll.user32.UnregisterHotKey(int(self.winId()), self._hotkey_id)
                app = QApplication.instance()
                if app is not None:
                    app.removeNativeEventFilter(self._hotkey_filter)
            except Exception:
                pass
            self._hotkey_filter = None
        if self._instance_server is not None:
            self._instance_server.close()
            self._instance_server = None
        if self._tray is not None:
            self._tray.hide()
        self._stop_vcam()
        self.adb_thread.stop()
        self.adb_thread.wait(3000)
        self.discovery.stop()
        self.reader.stop()
        super().closeEvent(ev)


def main():
    setup_logging()
    if os.name == "nt":
        try:
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("DanzBless.USBCam.2")
        except Exception:
            pass
    app = QApplication(sys.argv)
    app.setApplicationName("USBCam")
    app.setApplicationDisplayName("USBCam")

    # Single-instance check: if USBCam is already running (even hidden in tray),
    # wake it up instead of launching a second broken instance.
    probe = QLocalSocket()
    probe.connectToServer(INSTANCE_PIPE)
    if probe.waitForConnected(150):
        cmd = b"HIDE\n" if "--tray" in sys.argv[1:] else b"SHOW\n"
        probe.write(cmd)
        probe.waitForBytesWritten(200)
        probe.disconnectFromServer()
        LOG.info("signaled existing USBCam instance (%s)", cmd.decode().strip())
        return

    LOG.info("USBCam %s starting on Python %s (AV=%s, numpy=%s, vcam=%s)",
             APP_VERSION, sys.version.replace("\n", " "),
             AV_AVAILABLE, NUMPY_AVAILABLE, VIRTUAL_CAM_AVAILABLE)
    win = VideoWindow(enable_instance_server=True)
    app.setWindowIcon(win._app_icon)
    win.resize(1280, 720)
    if "--tray" in sys.argv[1:]:
        win.hide_to_tray()
    else:
        win.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
