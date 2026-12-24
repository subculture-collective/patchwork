"""Rewrite a small PMTiles extract with one leaf directory, like the published US archive.

The US archive has a 74 byte root that points at leaves; a city extract fits in the root alone.
usage: two-level.py IN.pmtiles OUT_DIR
"""
import gzip, hashlib, struct, sys
from pathlib import Path

def varint(n):
    out = bytearray()
    while n > 127:
        out.append(n & 127 | 128); n >>= 7
    return bytes(out + bytes([n]))

raw = Path(sys.argv[1]).read_bytes()
head = bytearray(raw[:127])
root_off, root_len, meta_off, meta_len, leaf_off, leaf_len, data_off, data_len = struct.unpack("<8Q", head[8:72])
assert raw[:8] == b"PMTiles\x03" and leaf_len == 0 and head[97] == 2
leaf, meta, data = raw[root_off:root_off + root_len], raw[meta_off:meta_off + meta_len], raw[data_off:data_off + data_len]
# One entry: tile id 0, run length 0 (a leaf), its length, offset 0 (stored as 1).
root = gzip.compress(varint(1) + varint(0) + varint(0) + varint(len(leaf)) + varint(1), mtime=0)
at = 127
offsets = []
for part in (root, meta, leaf, data):
    offsets += [at, len(part)]; at += len(part)
head[8:72] = struct.pack("<8Q", *offsets)
out = bytes(head) + root + meta + leaf + data
name = f"us.{hashlib.sha256(out).hexdigest()}.pmtiles"
(Path(sys.argv[2]) / name).write_bytes(out)
print(name, len(out), offsets)
