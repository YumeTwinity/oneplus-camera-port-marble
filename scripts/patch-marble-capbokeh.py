#!/usr/bin/env python3
"""Patch stock Xiaomi com.xiaomi.plugin.capbokeh.so for Poco F5 (marble) object bokeh.

Stock CHI fails to mark InputMetadataBokeh.isValid when org.quic.camera.ifecropinfo.AppliedCrop
is zeroed on non-human Portrait captures, leaving LeftFullWidth/Height, RightFullWidth/Height,
and ptFocus at 0 so ArcSoft ARC_DCIR_SetCaliTransParam aborts with error 2.

This replaces the MIVI trace logging block at file offset 0xd24c..0xd317 inside
ArcCapBokehPlugin::setFrameParams with AArch64 instructions that backfill those fields
from m_wideInput, m_teleInput, and ANDROID_CONTROL_AF_REGIONS (falling back to frame center).
"""
import hashlib
from pathlib import Path
import sys

STOCK_SHA256 = "2a6271d54a35336daa64e65324bb7b5bbb0843109182709866c6cfd92ce2b5cc"
PATCHED_SHA256 = "d8d96458908a552a967b46d4a2a0159ec555b86f12ca4f7fc626819f678377f0"
PATCH_OFFSET = 0xD24C

ORIG_BYTES = bytes.fromhex(
    "3f11007162030054680340392803083640008052bc180094f40300aaa0ffffd0007c3191bc180094"
    "478b41b9488f41b9499341b94a9741b9c1ffff90c2ffff90c6ffff90e40300aa21b01c9142f00b91"
    "c63026916000805285e28052e30314aaea1300b9e90b00b9e80300b9ae18009468034039c8020836"
    "280340b988020034a0ffffd0007c3191a3180094468b41b9478f41b9489341b9499741b9a1ffffd0"
    "c3ffff90c5ffffb0e20300aa211c1f9163302691a5a001914000805284e28052e90b00b9e80300b9"
    "9b180094"
)

PATCH_BYTES = bytes.fromhex(
    "488b41b91f0500718a00005448a74929488b01b9498f01b9489341b91f0500718a00005448a75129"
    "489301b9499701b9489b41b9499f41b90801092a88030035e07f40f9a00200b4010180522100a072"
    "e2230591ffa700f9fb180094e8a740f9c80100b4091140b989010034092940290b31412929010b0b"
    "297d01534a010c0b4a7d01532b010a2a8b000034499b01b94a9f01b90600001448a74929087d0153"
    "297d0153489b01b9499f01b91f2003d51f2003d51f2003d51f2003d51f2003d51f2003d51f2003d5"
    "1f2003d5"
)


def patch_capbokeh(src: Path, dst: Path) -> None:
    data = bytearray(src.read_bytes())
    src_sha = hashlib.sha256(data).hexdigest()
    if src_sha == PATCHED_SHA256:
        dst.write_bytes(data)
        return
    if src_sha != STOCK_SHA256:
        raise SystemExit(f"Unexpected input sha256: {src_sha}")
    actual = bytes(data[PATCH_OFFSET : PATCH_OFFSET + len(ORIG_BYTES)])
    if actual != ORIG_BYTES:
        raise SystemExit("Unexpected bytes at patch offset")
    data[PATCH_OFFSET : PATCH_OFFSET + len(PATCH_BYTES)] = PATCH_BYTES
    out_sha = hashlib.sha256(data).hexdigest()
    if out_sha != PATCHED_SHA256:
        raise SystemExit(f"Unexpected output sha256: {out_sha}")
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit(f"Usage: {sys.argv[0]} <stock_capbokeh.so> <output_capbokeh.so>")
    patch_capbokeh(Path(sys.argv[1]), Path(sys.argv[2]))
    print(f"Patched {sys.argv[2]} ({PATCHED_SHA256})")
