#!/usr/bin/env python3
"""Remove javac-emitted MethodParameters attributes from class files.

D8 8.2.2 crashes on the unnamed synthetic outer-parameter entry emitted by
JDK 21 for inner/anonymous classes. MethodParameters is optional debug metadata,
so stripping it keeps runtime behavior unchanged.
"""
import struct
import sys
from pathlib import Path


class Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def u1(self):
        v = self.data[self.pos]
        self.pos += 1
        return v

    def u2(self):
        v = struct.unpack_from(">H", self.data, self.pos)[0]
        self.pos += 2
        return v

    def u4(self):
        v = struct.unpack_from(">I", self.data, self.pos)[0]
        self.pos += 4
        return v

    def bytes(self, n):
        v = self.data[self.pos:self.pos + n]
        self.pos += n
        return v


def parse_cp(r):
    count = r.u2()
    names = {}
    i = 1
    while i < count:
        tag = r.u1()
        if tag == 1:
            length = r.u2()
            names[i] = r.bytes(length).decode("utf-8", "replace")
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            r.bytes(4)
        elif tag in (5, 6):
            r.bytes(8)
            i += 1
        elif tag in (7, 8, 16, 19, 20):
            r.bytes(2)
        elif tag == 15:
            r.bytes(3)
        else:
            raise ValueError("unknown constant pool tag %d at %d" % (tag, r.pos))
        i += 1
    return names


def copy_attributes(r, out, cp_names, strip_names):
    count = r.u2()
    kept = []
    removed = 0
    for _ in range(count):
        name_index = r.u2()
        length = r.u4()
        info = r.bytes(length)
        name = cp_names.get(name_index, "")
        if name in strip_names:
            removed += 1
            continue
        kept.append(struct.pack(">HI", name_index, length) + info)
    out += struct.pack(">H", len(kept))
    for item in kept:
        out += item
    return out, removed


def process(path):
    data = path.read_bytes()
    r = Reader(data)
    out = bytearray()
    out += r.bytes(8)  # magic, minor, major
    cp_start = r.pos
    cp_reader = Reader(data[cp_start:])
    names = parse_cp(cp_reader)
    cp_end = cp_start + cp_reader.pos
    out += data[cp_start:cp_end]
    r.pos = cp_end

    out += r.bytes(6)  # access, this, super
    interfaces_count = r.u2()
    out += struct.pack(">H", interfaces_count)
    out += r.bytes(interfaces_count * 2)

    removed_total = 0
    for _section in ("fields", "methods"):
        count = r.u2()
        out += struct.pack(">H", count)
        for _ in range(count):
            out += r.bytes(6)  # access, name, descriptor
            out, removed = copy_attributes(r, out, names, {"MethodParameters"})
            removed_total += removed

    # class-level attributes
    out, removed = copy_attributes(r, out, names, set())
    removed_total += removed
    if r.pos != len(data):
        raise ValueError("trailing bytes in %s" % path)
    path.write_bytes(out)
    return removed_total


def main():
    total = 0
    for arg in sys.argv[1:]:
        p = Path(arg)
        files = [p] if p.is_file() else sorted(p.rglob("*.class"))
        for f in files:
            total += process(f)
    print("stripped MethodParameters:", total)


if __name__ == "__main__":
    main()
