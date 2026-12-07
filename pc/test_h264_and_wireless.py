"""End-to-end tests for H.264, HEVC, JPEG, rotation, sharpen, remote commands, and Wi-Fi discovery."""
import ctypes
import os
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
from fractions import Fraction
import socket
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(__file__))

import av
import numpy as np
from PySide6.QtCore import QBuffer, QIODevice
from PySide6.QtGui import QColor, QImage, QPainter
from PySide6.QtWidgets import QApplication

import receiver


def send_pkt(sock, payload: bytes):
    sock.sendall(struct.pack("<I", len(payload)) + payload)


def encode_video_packets(codec_name: str, width=320, height=180, frames=3):
    enc = av.CodecContext.create(codec_name, "w")
    enc.width = width
    enc.height = height
    enc.pix_fmt = "yuv420p"
    enc.bit_rate = 1_000_000
    enc.time_base = Fraction(1, 30)
    if codec_name == "libx264":
        enc.options = {"tune": "zerolatency", "preset": "ultrafast"}
    enc.open()

    out = []
    for i in range(frames):
        arr = np.zeros((height, width, 3), dtype=np.uint8)
        arr[:, :, 0] = (i * 70) % 255
        arr[:, :, 1] = 160
        arr[:, :, 2] = 90
        vf = av.VideoFrame.from_ndarray(arr, format="rgb24")
        for pkt in enc.encode(vf):
            out.append((bytes(pkt), pkt.is_keyframe))
    for pkt in enc.encode(None):
        out.append((bytes(pkt), pkt.is_keyframe))
    return out


def make_jpeg_bytes(width=160, height=90) -> bytes:
    img = QImage(width, height, QImage.Format_RGB888)
    p = QPainter(img)
    p.fillRect(0, 0, width, height, QColor(40, 180, 220))
    p.end()
    buf = QBuffer()
    buf.open(QIODevice.WriteOnly)
    img.save(buf, "JPEG", 92)
    return bytes(buf.data())


def test_tcp_protocols():
    app = QApplication.instance() or QApplication([])
    port = 18420
    reader = receiver.FrameReader(host="127.0.0.1", port=port)
    reader.start()
    time.sleep(0.15)
    assert reader.error is None, f"FrameReader bind failed: {reader.error}"

    try:
        sock = socket.create_connection(("127.0.0.1", port), timeout=3.0)
        sock.settimeout(3.0)

        # 1) Metadata packet
        meta_json = b'{"facing":0,"sizeIndex":2,"width":1920,"height":1080,"codec":2}'
        send_pkt(sock, bytes([receiver.MAGIC_META]) + meta_json)
        time.sleep(0.1)
        _, _, transport, _, meta = reader.get_frame()
        assert transport == "USB", f"Expected USB transport for 127.0.0.1, got {transport}"
        assert meta.get("width") == 1920, f"Meta mismatch: {meta}"

        # 2) Legacy JPEG packet (0x00)
        jpg = make_jpeg_bytes(160, 90)
        send_pkt(sock, bytes([0x00]) + jpg)
        time.sleep(0.1)
        img, cnt, _, codec_id, _ = reader.get_frame()
        assert cnt >= 1 and img is not None and (img.width(), img.height()) == (160, 90)
        assert codec_id == receiver.CODEC_JPEG

        # 3) Extended JPEG with 90-deg rotation + sharpen
        reader.sharpen_enabled = True
        flags = 0x00 | (1 << 1) | receiver.FLAG_KEYFRAME
        send_pkt(sock, bytes([receiver.MAGIC_VIDEO, receiver.CODEC_JPEG, flags]) + jpg)
        time.sleep(0.1)
        img, _, rot_deg, cnt2, _, _, _ = reader.get_frame_state()
        assert cnt2 > cnt and (img.width(), img.height()) == (160, 90) and rot_deg == 90, \
            f"Expected JPEG 160x90 with rot_deg=90, got {(img.width(), img.height())} rot={rot_deg}"

        # 4) Real H.264 stream (with 90-deg rotation)
        reader.sharpen_enabled = False
        pkts = encode_video_packets("libx264", 320, 180, frames=4)
        assert len(pkts) > 0, "libx264 produced no packets"
        for data, is_key in pkts:
            fl = (1 << 1) | (receiver.FLAG_KEYFRAME if is_key else 0)
            send_pkt(sock, bytes([receiver.MAGIC_VIDEO, receiver.CODEC_H264, fl]) + data)
        time.sleep(0.25)
        img, _, rot_deg, cnt3, _, codec_id, _ = reader.get_frame_state()
        assert cnt3 > cnt2, "H.264 frames were not decoded"
        assert codec_id == receiver.CODEC_H264
        assert (img.width(), img.height()) == (320, 180) and rot_deg == 90, \
            f"Expected H.264 320x180 rot=90, got {img.width()}x{img.height()} rot={rot_deg}"

        # 5) Bidirectional command PC -> Phone
        assert reader.send_command("facing=1")
        cmd_rx = sock.recv(1024).decode("utf-8")
        assert "CMD facing=1" in cmd_rx, f"Unexpected cmd received: {cmd_rx}"

        sock.close()
    finally:
        reader.stop()


def test_wifi_discovery():
    d = receiver.WifiDiscoveryThread(tcp_port=8420, discovery_port=18421)
    d.start()
    time.sleep(0.15)
    try:
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        probe.settimeout(2.0)
        probe.sendto(b"USBCAM_DISCOVER\n", ("127.0.0.1", 18421))
        reply, _ = probe.recvfrom(1024)
        text = reply.decode("utf-8")
        assert text.startswith("USBCAM_PC|"), f"Bad discovery reply: {text}"
        probe.close()
    finally:
        d.stop()


def test_av_packet_padding():
    for sz in (17, 4094, 4096, 31130):
        payload = bytes([0xAA]) * sz
        pkt = receiver.FrameReader._make_av_packet(payload)
        assert pkt.size == sz and pkt.buffer_size == sz
        tail = (ctypes.c_ubyte * 64).from_address(pkt.buffer_ptr + sz)
        assert all(b == 0 for b in tail), f"Missing zero padding at size {sz}"

    reader = receiver.FrameReader(host="127.0.0.1", port=18422)
    assert reader._decode_packet(receiver.CODEC_H264, 0, False, True, b"") is None
    assert reader._decode_packet(receiver.CODEC_H264, 0, True, False, b"") is None
    assert reader._decode_packet(99, 0, False, True, b"\x00\x00\x00\x01") is None


if __name__ == "__main__":
    test_av_packet_padding()
    print("AVPacket padding + empty/unknown-codec guard tests OK")
    test_tcp_protocols()
    print("TCP H.264 / JPEG / rotation / sharpen / CMD tests OK")
    test_wifi_discovery()
    print("Wi-Fi UDP discovery test OK")
