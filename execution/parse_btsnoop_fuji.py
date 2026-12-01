#!/usr/bin/env python3
"""Parser deterministico RFC 1761 btsnoop_hci.log per diagnostica BLE Fujifilm X-T5.

Legge un file `btsnoop_hci.log` (oppure uno `.zip` di `adb bugreport` contenente il log),
riassembla i pacchetti HCI ACL frammentati, filtra il canale L2CAP CID 0x0004 (ATT),
ricostruisce la mappa dinamica handle -> UUID GATT dalle operazioni di discovery ed
estrae Write/Read/Notification/Indication in un report Markdown (`.tmp/ble_trace_summary.md`).
"""

from __future__ import annotations

import argparse
import datetime as dt
import struct
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable


ROOT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_OUTPUT_PATH = ROOT_DIR / ".tmp" / "ble_trace_summary.md"

BTSNOOP_MAGIC = b"btsnoop\x00"
BTSNOOP_EPOCH_DELTA_US = 0x00DCDDB30F2F8000  # microsecondi tra 0000-01-01 e 1970-01-01

DATALINK_HCI = 1001
DATALINK_HCI_UART_H4 = 1002

H4_ACL_DATA = 0x02
L2CAP_CID_ATT = 0x0004

ATT_ERROR_RSP = 0x01
ATT_MTU_REQ = 0x02
ATT_MTU_RSP = 0x03
ATT_FIND_INFO_REQ = 0x04
ATT_FIND_INFO_RSP = 0x05
ATT_READ_BY_TYPE_REQ = 0x08
ATT_READ_BY_TYPE_RSP = 0x09
ATT_READ_REQ = 0x0A
ATT_READ_RSP = 0x0B
ATT_READ_BY_GROUP_TYPE_REQ = 0x10
ATT_READ_BY_GROUP_TYPE_RSP = 0x11
ATT_WRITE_REQ = 0x12
ATT_WRITE_RSP = 0x13
ATT_WRITE_CMD = 0x52
ATT_HANDLE_VALUE_NTF = 0x1B
ATT_HANDLE_VALUE_IND = 0x1D
ATT_HANDLE_VALUE_CFM = 0x1E

KNOWN_FUJI_UUIDS: dict[str, str] = {
    "00002800-0000-1000-8000-00805f9b34fb": "Primary Service (0x2800)",
    "00002803-0000-1000-8000-00805f9b34fb": "Characteristic Decl (0x2803)",
    "00002902-0000-1000-8000-00805f9b34fb": "CCCD (0x2902)",
    "123d8f06-62a1-4935-9322-833c531ee225": "SVC_SECURE_PAIR",
    "f557d96b-8284-4667-8793-b971c1deca2a": "CHR_SECURE_STATUS",
    "91f1de68-dff6-466e-8b65-ff13b0f16fb8": "SVC_PAIR_LEGACY",
    "85b9163e-62d1-49ff-a6f5-054b4630d4a1": "CHR_IDEN",
    "4e941240-d01d-46b9-a5ea-67636806830b": "SVC_NOTX",
    "bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4": "CHR_WIFI_SSID",
    "e809256a-915c-4967-92e8-53b7d4cad213": "CHR_WIFI_PASSWORD",
    "82a9f452-c5ce-4ef5-8203-3fc9a47f8171": "CHR_WIFI_READY_STATUS",
    "4c0020fe-f3b6-40de-acc9-77d129067b14": "SVC_CONF",
    "a68e3f66-0fcc-4395-8d4c-aa980b5877fa": "CHR_WIFI_AP_STATE_IND",
    "bd17ba04-b76b-4892-a545-b73ba1f74dae": "CHR_IND2",
    "f9150137-5d40-4801-a8dc-f7fc5b01da50": "CHR_NOT1",
    "6514eb81-4e8f-458d-aa2a-e691336cdfac": "SVC_SHUTTER",
    "7fcf49c6-4ff0-4777-a03d-1a79166af7a8": "CHR_SHUTTER",
    "600655e6-3637-42f1-8fb2-44efc5c63b13": "CHR_WIFI_TRIGGER",
}


@dataclass
class AttEvent:
    packet_index: int
    timestamp_str: str
    direction: str
    conn_handle: int
    opcode: int
    opcode_name: str
    att_handle: int | None
    uuid: str | None
    payload: bytes
    note: str = ""


def format_btsnoop_timestamp(ts_us: int) -> str:
    if ts_us <= BTSNOOP_EPOCH_DELTA_US:
        return f"+{ts_us}us"
    unix_us = ts_us - BTSNOOP_EPOCH_DELTA_US
    secs, rem_us = divmod(unix_us, 1_000_000)
    try:
        stamp = dt.datetime.fromtimestamp(secs, tz=dt.timezone.utc)
        return f"{stamp.strftime('%Y-%m-%d %H:%M:%S')}.{rem_us:06d}"
    except (OverflowError, OSError, ValueError):
        return f"unix+{secs}.{rem_us:06d}"


def decode_ble_uuid(raw: bytes) -> str:
    if len(raw) == 2:
        val = struct.unpack("<H", raw)[0]
        return f"0000{val:04x}-0000-1000-8000-00805f9b34fb"
    if len(raw) == 16:
        be = bytes(reversed(raw)).hex()
        return f"{be[0:8]}-{be[8:12]}-{be[12:16]}-{be[16:20]}-{be[20:32]}"
    return raw.hex()


def format_hex(data: bytes, limit: int = 32) -> str:
    if not data:
        return "<empty>"
    shown = " ".join(f"{b:02X}" for b in data[:limit])
    if len(data) > limit:
        return f"{shown} … ({len(data)}B)"
    return shown


def format_ascii_preview(data: bytes) -> str:
    if not data:
        return ""
    chars: list[str] = []
    printable = 0
    for b in data:
        if 0x20 <= b <= 0x7E:
            chars.append(chr(b))
            printable += 1
        elif b == 0:
            chars.append("\\0")
        else:
            chars.append(".")
    if printable == 0:
        return ""
    return "".join(chars[:48])


def parse_handle_arg(raw_handle: str | None) -> int | None:
    if raw_handle is None:
        return None
    text = raw_handle.strip()
    if not text:
        return None
    return int(text, 16) if text.lower().startswith("0x") else int(text, 0)


def load_btsnoop_bytes(input_path: Path) -> tuple[bytes, str]:
    if input_path.suffix.lower() == ".zip":
        with zipfile.ZipFile(input_path, "r") as zf:
            candidates = [
                name
                for name in zf.namelist()
                if "btsnoop_hci.log" in name.lower() and not name.endswith("/")
            ]
            if not candidates:
                raise FileNotFoundError(
                    f"Nessun file btsnoop_hci.log trovato nell'archivio {input_path}"
                )
            preferred = sorted(
                candidates,
                key=lambda n: (0 if n.lower().endswith("btsnoop_hci.log") else 1, len(n)),
            )[0]
            return zf.read(preferred), f"{input_path.name}:{preferred}"
    return input_path.read_bytes(), str(input_path)


def parse_btsnoop_att(
    data: bytes,
    handle_filter: int | None = None,
    uuid_filter: str | None = None,
) -> tuple[list[AttEvent], dict[int, str], dict[str, int]]:
    if len(data) < 16 or data[:8] != BTSNOOP_MAGIC:
        raise ValueError("Intestazione RFC 1761 'btsnoop\\0' non valida")

    version, datalink = struct.unpack(">II", data[8:16])
    if version != 1:
        raise ValueError(f"Versione btsnoop non supportata: {version}")
    if datalink not in (DATALINK_HCI, DATALINK_HCI_UART_H4):
        raise ValueError(f"Datalink btsnoop non supportato: {datalink} (atteso 1001 o 1002)")

    offset = 16
    pkt_idx = 0
    acl_reassembly: dict[tuple[int, int], bytearray] = {}
    handle_to_uuid: dict[int, str] = {}
    pending_read_by_type_uuid: dict[tuple[int, int], str] = {}
    pending_read_handle: dict[tuple[int, int], int] = {}
    pending_write_handle: dict[tuple[int, int], int] = {}
    events: list[AttEvent] = []
    stats = {
        "total_records": 0,
        "acl_packets": 0,
        "att_packets": 0,
        "matched_events": 0,
    }

    while offset + 24 <= len(data):
        orig_len, incl_len, flags, _drops, ts_us = struct.unpack(
            ">IIIIQ", data[offset : offset + 24]
        )
        offset += 24
        if offset + incl_len > len(data):
            break
        rec_payload = data[offset : offset + incl_len]
        offset += incl_len
        pkt_idx += 1
        stats["total_records"] += 1

        if incl_len < orig_len and incl_len < 5:
            continue

        direction_rx = bool(flags & 0x01)
        dir_label = "RX<-XT5" if direction_rx else "TX->XT5"
        peer_dir = 0 if direction_rx else 1
        cur_dir = 1 if direction_rx else 0

        if datalink == DATALINK_HCI_UART_H4:
            if not rec_payload or rec_payload[0] != H4_ACL_DATA:
                continue
            acl_bytes = rec_payload[1:]
        else:
            if flags & 0x02:
                continue
            acl_bytes = rec_payload

        if len(acl_bytes) < 4:
            continue
        stats["acl_packets"] += 1

        handle_flags, acl_len = struct.unpack("<HH", acl_bytes[:4])
        conn_handle = handle_flags & 0x0FFF
        pb_flag = (handle_flags >> 12) & 0x03
        acl_data = acl_bytes[4 : 4 + acl_len]

        key = (cur_dir, conn_handle)
        if pb_flag in (0x00, 0x02):
            acl_reassembly[key] = bytearray(acl_data)
        elif pb_flag == 0x01:
            if key not in acl_reassembly:
                continue
            acl_reassembly[key].extend(acl_data)
        else:
            continue

        buf = acl_reassembly[key]
        if len(buf) < 4:
            continue
        l2cap_len, cid = struct.unpack("<HH", buf[:4])
        if len(buf) < 4 + l2cap_len:
            continue

        att_pdu = bytes(buf[4 : 4 + l2cap_len])
        acl_reassembly.pop(key, None)

        if cid != L2CAP_CID_ATT or not att_pdu:
            continue

        stats["att_packets"] += 1
        ts_str = format_btsnoop_timestamp(ts_us)
        opcode = att_pdu[0]
        body = att_pdu[1:]
        peer_key = (peer_dir, conn_handle)

        parsed = _decode_att_pdu(
            packet_index=pkt_idx,
            ts_str=ts_str,
            dir_label=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            body=body,
            cur_key=key,
            peer_key=peer_key,
            handle_to_uuid=handle_to_uuid,
            pending_read_by_type_uuid=pending_read_by_type_uuid,
            pending_read_handle=pending_read_handle,
            pending_write_handle=pending_write_handle,
        )
        if parsed is not None:
            events.append(parsed)

    uuid_norm = uuid_filter.strip().lower() if uuid_filter else None
    filtered: list[AttEvent] = []
    for ev in events:
        if ev.uuid is None and ev.att_handle is not None:
            ev.uuid = handle_to_uuid.get(ev.att_handle)

        if handle_filter is not None and ev.att_handle != handle_filter:
            continue
        if uuid_norm is not None:
            uuid_val = (ev.uuid or "").lower()
            uuid_name = KNOWN_FUJI_UUIDS.get(uuid_val, "").lower()
            if uuid_norm not in uuid_val and uuid_norm not in uuid_name:
                continue
        filtered.append(ev)

    stats["matched_events"] = len(filtered)
    return filtered, handle_to_uuid, stats


def _decode_att_pdu(
    packet_index: int,
    ts_str: str,
    dir_label: str,
    conn_handle: int,
    opcode: int,
    body: bytes,
    cur_key: tuple[int, int],
    peer_key: tuple[int, int],
    handle_to_uuid: dict[int, str],
    pending_read_by_type_uuid: dict[tuple[int, int], str],
    pending_read_handle: dict[tuple[int, int], int],
    pending_write_handle: dict[tuple[int, int], int],
) -> AttEvent | None:
    if opcode == ATT_FIND_INFO_RSP and len(body) >= 1:
        fmt = body[0]
        pair_size = 4 if fmt == 0x01 else 18 if fmt == 0x02 else 0
        if pair_size > 0:
            pos = 1
            while pos + pair_size <= len(body):
                h = struct.unpack("<H", body[pos : pos + 2])[0]
                u = decode_ble_uuid(body[pos + 2 : pos + pair_size])
                handle_to_uuid[h] = u
                pos += pair_size
        return None

    if opcode == ATT_READ_BY_TYPE_REQ and len(body) >= 6:
        pending_read_by_type_uuid[cur_key] = decode_ble_uuid(body[4:])
        return None

    if opcode == ATT_READ_BY_TYPE_RSP and len(body) >= 2:
        entry_len = body[0]
        req_uuid = pending_read_by_type_uuid.pop(peer_key, "")
        if entry_len >= 4:
            pos = 1
            while pos + entry_len <= len(body):
                entry = body[pos : pos + entry_len]
                decl_handle = struct.unpack("<H", entry[:2])[0]
                val = entry[2:]
                if req_uuid == "00002803-0000-1000-8000-00805f9b34fb" and len(val) in (5, 19):
                    val_handle = struct.unpack("<H", val[1:3])[0]
                    chr_uuid = decode_ble_uuid(val[3:])
                    handle_to_uuid[decl_handle] = req_uuid
                    handle_to_uuid[val_handle] = chr_uuid
                pos += entry_len
        return None

    if opcode == ATT_READ_BY_GROUP_TYPE_RSP and len(body) >= 2:
        entry_len = body[0]
        if entry_len in (6, 20):
            pos = 1
            while pos + entry_len <= len(body):
                entry = body[pos : pos + entry_len]
                start_h = struct.unpack("<H", entry[:2])[0]
                svc_uuid = decode_ble_uuid(entry[4:])
                handle_to_uuid[start_h] = svc_uuid
                pos += entry_len
        return None

    if opcode == ATT_READ_REQ and len(body) >= 2:
        att_h = struct.unpack("<H", body[:2])[0]
        pending_read_handle[cur_key] = att_h
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Read Request (0x0A)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=b"",
        )

    if opcode == ATT_READ_RSP:
        att_h = pending_read_handle.pop(peer_key, None)
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Read Response (0x0B)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h) if att_h is not None else None,
            payload=body,
        )

    if opcode == ATT_WRITE_REQ and len(body) >= 2:
        att_h = struct.unpack("<H", body[:2])[0]
        pending_write_handle[cur_key] = att_h
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Write Request (0x12)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=body[2:],
        )

    if opcode == ATT_WRITE_RSP:
        att_h = pending_write_handle.pop(peer_key, None)
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Write Response (0x13)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h) if att_h is not None else None,
            payload=b"",
        )

    if opcode == ATT_WRITE_CMD and len(body) >= 2:
        att_h = struct.unpack("<H", body[:2])[0]
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Write Command (0x52)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=body[2:],
        )

    if opcode == ATT_HANDLE_VALUE_NTF and len(body) >= 2:
        att_h = struct.unpack("<H", body[:2])[0]
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Notification (0x1B)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=body[2:],
        )

    if opcode == ATT_HANDLE_VALUE_IND and len(body) >= 2:
        att_h = struct.unpack("<H", body[:2])[0]
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Indication (0x1D)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=body[2:],
        )

    if opcode == ATT_ERROR_RSP and len(body) >= 4:
        req_op, att_h, err_code = struct.unpack("<BHB", body[:4])
        return AttEvent(
            packet_index=packet_index,
            timestamp_str=ts_str,
            direction=dir_label,
            conn_handle=conn_handle,
            opcode=opcode,
            opcode_name="Error Response (0x01)",
            att_handle=att_h,
            uuid=handle_to_uuid.get(att_h),
            payload=b"",
            note=f"req_op=0x{req_op:02X}, err=0x{err_code:02X}",
        )

    return None


def render_markdown_summary(
    source_label: str,
    events: Iterable[AttEvent],
    handle_to_uuid: dict[int, str],
    stats: dict[str, int],
    handle_filter: int | None,
    uuid_filter: str | None,
) -> str:
    ev_list = list(events)
    lines: list[str] = [
        "# Riepilogo Traccia BLE GATT (Fujifilm X-T5)",
        "",
        f"- **Sorgente:** `{source_label}`",
        f"- **Record HCI totali:** {stats['total_records']} | **ACL:** {stats['acl_packets']} | **ATT:** {stats['att_packets']}",
        f"- **Scambi ATT filtrati mostrati:** {len(ev_list)}",
        f"- **Filtro handle:** `{f'0x{handle_filter:04X}' if handle_filter is not None else 'nessuno'}` | **Filtro UUID:** `{uuid_filter or 'nessuno'}`",
        "",
        "## 1. Mappa Handle <-> UUID GATT Rilevata",
        "",
    ]

    interesting_handles = sorted(
        (h, u)
        for h, u in handle_to_uuid.items()
        if u not in ("00002800-0000-1000-8000-00805f9b34fb", "00002803-0000-1000-8000-00805f9b34fb")
    )
    if not interesting_handles:
        lines.append("_Nessuna discovery GATT trovata nel capture (connessione su handle già memorizzati in cache Android)._")
    else:
        lines.append("| Handle | UUID GATT | Nome Fujifilm / Ruolo |")
        lines.append("| :--- | :--- | :--- |")
        for h, u in interesting_handles:
            role = KNOWN_FUJI_UUIDS.get(u.lower(), "—")
            lines.append(f"| `0x{h:04X}` | `{u}` | {role} |")

    lines.extend([
        "",
        "## 2. Sequenza Scambi ATT (Write / Read / Notify / Indicate)",
        "",
    ])

    if not ev_list:
        lines.append("_Nessun evento ATT corrispondente ai filtri specificati._")
    else:
        lines.append("| # | Timestamp (UTC) | Dir | Operazione | Handle | UUID / Ruolo | Payload Hex | ASCII |")
        lines.append("| ---: | :--- | :--- | :--- | :--- | :--- | :--- | :--- |")
        for ev in ev_list:
            h_str = f"`0x{ev.att_handle:04X}`" if ev.att_handle is not None else "—"
            if ev.uuid:
                role = KNOWN_FUJI_UUIDS.get(ev.uuid.lower(), "")
                u_str = f"`{ev.uuid}` ({role})" if role else f"`{ev.uuid}`"
            else:
                u_str = "—"
            hex_str = f"`{format_hex(ev.payload)}`" if ev.payload else (ev.note or "—")
            ascii_str = format_ascii_preview(ev.payload)
            ascii_cell = f"`{ascii_str}`" if ascii_str else "—"
            lines.append(
                f"| {ev.packet_index} | `{ev.timestamp_str}` | `{ev.direction}` | "
                f"{ev.opcode_name} | {h_str} | {u_str} | {hex_str} | {ascii_cell} |"
            )

    lines.append("")
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Analizza btsnoop_hci.log (RFC 1761) per debug BLE GATT Fujifilm X-T5"
    )
    parser.add_argument(
        "--input",
        required=True,
        type=Path,
        help="Percorso di btsnoop_hci.log o archivio .zip di adb bugreport",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=DEFAULT_OUTPUT_PATH,
        help="Percorso del report Markdown generato (default: .tmp/ble_trace_summary.md)",
    )
    parser.add_argument(
        "--handle",
        default=None,
        help="Filtra per handle ATT esatto (es. 0x002A o 42)",
    )
    parser.add_argument(
        "--uuid",
        default=None,
        help="Filtra per sottostringa UUID GATT o nome Fujifilm (es. 600655e6 o TRIGGER)",
    )
    args = parser.parse_args()

    if not args.input.exists():
        print(f"[ERRORE] File non trovato: {args.input}", file=sys.stderr)
        return 1

    handle_filter = parse_handle_arg(args.handle)
    raw_bytes, source_label = load_btsnoop_bytes(args.input)
    events, handle_map, stats = parse_btsnoop_att(
        raw_bytes,
        handle_filter=handle_filter,
        uuid_filter=args.uuid,
    )

    report = render_markdown_summary(
        source_label=source_label,
        events=events,
        handle_to_uuid=handle_map,
        stats=stats,
        handle_filter=handle_filter,
        uuid_filter=args.uuid,
    )

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(report, encoding="utf-8")

    print("=== Analisi BLE btsnoop completata ===")
    print(f"  Sorgente : {source_label}")
    print(
        f"  Pacchetti: {stats['total_records']} record | "
        f"{stats['acl_packets']} ACL | {stats['att_packets']} ATT | "
        f"{stats['matched_events']} eventi estratti"
    )
    print(f"  Report   : {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
