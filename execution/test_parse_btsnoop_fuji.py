#!/usr/bin/env python3
"""Unit test deterministico per execution/parse_btsnoop_fuji.py con campione RFC 1761 in .tmp/."""

from __future__ import annotations

import struct
import subprocess
import sys
import unittest
import uuid
from pathlib import Path


ROOT_DIR = Path(__file__).resolve().parent.parent
TMP_DIR = ROOT_DIR / ".tmp"
PARSER_SCRIPT = ROOT_DIR / "execution" / "parse_btsnoop_fuji.py"

sys.path.insert(0, str(ROOT_DIR / "execution"))
import parse_btsnoop_fuji as parser_mod  # noqa: E402


def uuid_to_le_bytes(uuid_str: str) -> bytes:
    return bytes(reversed(uuid.UUID(uuid_str).bytes))


def build_h4_acl_packet(
    conn_handle: int,
    pb_flag: int,
    payload: bytes,
) -> bytes:
    handle_flags = (conn_handle & 0x0FFF) | ((pb_flag & 0x03) << 12)
    acl_hdr = struct.pack("<HH", handle_flags, len(payload))
    return bytes([0x02]) + acl_hdr + payload


def wrap_l2cap_att(att_pdu: bytes) -> bytes:
    return struct.pack("<HH", len(att_pdu), 0x0004) + att_pdu


def encode_btsnoop_record(ts_offset_us: int, direction_rx: bool, h4_packet: bytes) -> bytes:
    flags = 0x01 if direction_rx else 0x00
    ts_us = parser_mod.BTSNOOP_EPOCH_DELTA_US + 1_733_000_000_000_000 + ts_offset_us
    hdr = struct.pack(">IIIIQ", len(h4_packet), len(h4_packet), flags, 0, ts_us)
    return hdr + h4_packet


def build_synthetic_btsnoop() -> bytes:
    header = b"btsnoop\x00" + struct.pack(">II", 1, parser_mod.DATALINK_HCI_UART_H4)
    records: list[bytes] = []
    conn = 0x0040

    # 1. Host chiede Read By Type per Characteristic Declaration (0x2803)
    req_2803 = struct.pack("<BHHH", 0x08, 0x0001, 0x00FF, 0x2803)
    records.append(encode_btsnoop_record(1000, False, build_h4_acl_packet(conn, 0x02, wrap_l2cap_att(req_2803))))

    # 2. Camera risponde con CHR_WIFI_TRIGGER (handle 0x002A) e CHR_WIFI_AP_STATE_IND (0x002D)
    # Ogni entry: decl_handle(2) + props(1) + value_handle(2) + uuid128(16) = 21 byte
    entry1 = struct.pack("<HBH", 0x0029, 0x08, 0x002A) + uuid_to_le_bytes("600655e6-3637-42f1-8fb2-44efc5c63b13")
    entry2 = struct.pack("<HBH", 0x002C, 0x20, 0x002D) + uuid_to_le_bytes("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
    rsp_2803 = bytes([0x09, 21]) + entry1 + entry2
    # Simuliamo anche frammentazione ACL (PB=0x02 primo frammento + PB=0x01 continuazione)
    l2cap_rsp = wrap_l2cap_att(rsp_2803)
    split_at = len(l2cap_rsp) // 2
    records.append(encode_btsnoop_record(2000, True, build_h4_acl_packet(conn, 0x02, l2cap_rsp[:split_at])))
    records.append(encode_btsnoop_record(2500, True, build_h4_acl_packet(conn, 0x01, l2cap_rsp[split_at:])))

    # 3. Host invia Write Request su CHR_WIFI_TRIGGER (0x002A) con payload 04 00
    write_trigger = struct.pack("<BH", 0x12, 0x002A) + bytes([0x04, 0x00])
    records.append(encode_btsnoop_record(5000, False, build_h4_acl_packet(conn, 0x02, wrap_l2cap_att(write_trigger))))

    # 4. Camera invia Handle Value Indication su CHR_WIFI_AP_STATE_IND (0x002D) con payload 01 00
    ind_ap_ready = struct.pack("<BH", 0x1D, 0x002D) + bytes([0x01, 0x00])
    records.append(encode_btsnoop_record(8000, True, build_h4_acl_packet(conn, 0x02, wrap_l2cap_att(ind_ap_ready))))

    return header + b"".join(records)


class ParseBtsnoopFujiTest(unittest.TestCase):
    def setUp(self) -> None:
        TMP_DIR.mkdir(parents=True, exist_ok=True)
        self.sample_log = TMP_DIR / "_test_synthetic_btsnoop.log"
        self.sample_out = TMP_DIR / "_test_ble_trace_summary.md"
        self.sample_log.write_bytes(build_synthetic_btsnoop())

    def tearDown(self) -> None:
        self.sample_log.unlink(missing_ok=True)
        self.sample_out.unlink(missing_ok=True)

    def test_cli_parses_reassembled_att_and_maps_uuids(self) -> None:
        proc = subprocess.run(
            [
                sys.executable,
                str(PARSER_SCRIPT),
                "--input",
                str(self.sample_log),
                "--output",
                str(self.sample_out),
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr + proc.stdout)
        summary = self.sample_out.read_text(encoding="utf-8")

        self.assertIn("`0x002A`", summary)
        self.assertIn("600655e6-3637-42f1-8fb2-44efc5c63b13", summary)
        self.assertIn("CHR_WIFI_TRIGGER", summary)
        self.assertIn("Write Request (0x12)", summary)
        self.assertIn("`04 00`", summary)
        self.assertIn("Indication (0x1D)", summary)
        self.assertIn("CHR_WIFI_AP_STATE_IND", summary)
        self.assertIn("`01 00`", summary)

    def test_uuid_and_handle_filters(self) -> None:
        raw = self.sample_log.read_bytes()
        events_by_handle, _, _ = parser_mod.parse_btsnoop_att(raw, handle_filter=0x002A)
        self.assertEqual(len(events_by_handle), 1)
        self.assertEqual(events_by_handle[0].opcode_name, "Write Request (0x12)")

        events_by_uuid, _, _ = parser_mod.parse_btsnoop_att(raw, uuid_filter="a68e3f66")
        self.assertEqual(len(events_by_uuid), 1)
        self.assertEqual(events_by_uuid[0].opcode_name, "Indication (0x1D)")


if __name__ == "__main__":
    unittest.main(verbosity=2)
