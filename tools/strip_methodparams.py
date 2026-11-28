#!/usr/bin/env python3
"""Removes MethodParameters attributes from .class files.

Newer javac builds emit MethodParameters with unnamed (mandated) entries for inner-class
constructors, which the D8 dexer in build-tools 34 crashes on. Android never needs them.
Usage: strip_methodparams.py <classes-dir>
"""
import os, struct, sys

def strip(data):
    p = 10
    count = struct.unpack_from('>H', data, 8)[0]
    utf8 = {}
    i = 1
    while i < count:
        tag = data[p]
        if tag == 1:
            n = struct.unpack_from('>H', data, p + 1)[0]
            utf8[i] = data[p + 3:p + 3 + n].decode('utf-8', 'replace')
            p += 3 + n
        elif tag in (3, 4): p += 5
        elif tag in (5, 6): p += 9; i += 1
        elif tag in (7, 8, 16, 19, 20): p += 3
        elif tag in (9, 10, 11, 12, 17, 18): p += 5
        elif tag == 15: p += 4
        else: raise ValueError('bad constant pool tag %d' % tag)
        i += 1
    out = bytearray(data[:p])
    p_start = p
    p += 6
    ic = struct.unpack_from('>H', data, p)[0]
    p += 2 + 2 * ic
    out += data[p_start:p]
    removed = 0
    for _ in range(2):  # fields, then methods
        n = struct.unpack_from('>H', data, p)[0]
        out += data[p:p + 2]; p += 2
        for _ in range(n):
            out += data[p:p + 6]; p += 6
            ac = struct.unpack_from('>H', data, p)[0]; p += 2
            keep = []
            for _ in range(ac):
                name = struct.unpack_from('>H', data, p)[0]
                ln = struct.unpack_from('>I', data, p + 2)[0]
                blob = data[p:p + 6 + ln]; p += 6 + ln
                if utf8.get(name) == 'MethodParameters':
                    removed += 1
                else:
                    keep.append(blob)
            out += struct.pack('>H', len(keep))
            for b in keep: out += b
    out += data[p:]
    return bytes(out), removed

total = 0
for root, _, files in os.walk(sys.argv[1]):
    for f in files:
        if f.endswith('.class'):
            path = os.path.join(root, f)
            data = open(path, 'rb').read()
            new, r = strip(data)
            if r:
                open(path, 'wb').write(new)
                total += r
print('stripped %d MethodParameters attributes' % total)
