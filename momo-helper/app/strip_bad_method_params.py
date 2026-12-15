#!/usr/bin/env python3
"""Strip MethodParameters attributes that crash d8 8.2.2-dev (build-tools 34.0.0).

Root cause (1.0.49 build, 2026-11-21): d8 dies with
  java.lang.NullPointerException: Cannot invoke "String.length()" because "<parameter1>" is null
on classes whose bridge methods carry a MethodParameters attribute with an
UNNAMED parameter (name_index == 0, javac emits this for synthetic bridge
methods, e.g. Parcelable.Creator bridge methods in customview/fragment).
Removing the offending attribute fixes the build; the attribute is only used
by reflection (Parameter.getName()) and nothing in this app reads it.

Only attributes containing at least one name_index==0 entry are removed;
well-formed MethodParameters attributes are left alone. Idempotent: a second
run removes nothing.

Usage: strip_bad_method_params.py <jar> [<jar> ...]
Prints per-jar: classes patched / attributes removed. Exit 0 on success.
"""
import struct
import sys
import zipfile
import tempfile
import os
import shutil


def parse_cp(data):
    pos = 8
    cp_count = struct.unpack('>H', data[pos:pos+2])[0]
    pos += 2
    cp = [None] * cp_count
    i = 1
    while i < cp_count:
        tag = data[pos]
        pos += 1
        if tag == 1:
            ln = struct.unpack('>H', data[pos:pos+2])[0]
            pos += 2
            cp[i] = data[pos:pos+ln].decode('utf-8', 'replace')
            pos += ln
        elif tag in (7, 8, 16, 19, 20):
            pos += 2
        elif tag == 15:
            pos += 3
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            pos += 4
        elif tag in (5, 6):
            pos += 8
            i += 1
        else:
            raise ValueError(f'bad cp tag {tag} at offset {pos}')
        i += 1
    return cp, pos


def method_params_has_unnamed(data, pos, alen):
    """pos points at the MethodParameters attribute body (after its 6-byte header).
    Returns True if any parameter has name_index == 0."""
    pcount = data[pos]
    for k in range(pcount):
        ni = struct.unpack('>H', data[pos + 1 + k * 4:pos + 3 + k * 4])[0]
        if ni == 0:
            return True
    return False


def patch_class(data):
    """Return (new_data, removed_count). Removes only bad MethodParameters attrs."""
    cp, pos = parse_cp(data)
    out = bytearray(data[:pos])
    out += data[pos:pos + 6]
    pos += 6
    icount = struct.unpack('>H', data[pos:pos+2])[0]
    out += data[pos:pos + 2 + icount * 2]
    pos += 2 + icount * 2
    removed = 0
    for _ in range(2):  # fields, then methods
        count = struct.unpack('>H', data[pos:pos+2])[0]
        out += data[pos:pos + 2]
        pos += 2
        for _ in range(count):
            out += data[pos:pos + 6]
            pos += 6
            acount = struct.unpack('>H', data[pos:pos+2])[0]
            pos += 2
            kept = bytearray()
            kept_n = 0
            for _ in range(acount):
                nidx = struct.unpack('>H', data[pos:pos+2])[0]
                alen = struct.unpack('>I', data[pos + 2:pos + 6])[0]
                aname = cp[nidx] if nidx < len(cp) else None
                total = 6 + alen
                if aname == 'MethodParameters' and method_params_has_unnamed(data, pos + 6, alen):
                    removed += 1
                else:
                    kept += data[pos:pos + total]
                    kept_n += 1
                pos += total
            out += struct.pack('>H', kept_n)
            out += kept
    # class attributes (copied verbatim)
    acount = struct.unpack('>H', data[pos:pos+2])[0]
    out += data[pos:pos + 2]
    pos += 2
    for _ in range(acount):
        alen = struct.unpack('>I', data[pos + 2:pos + 6])[0]
        total = 6 + alen
        out += data[pos:pos + total]
        pos += total
    out += data[pos:]
    return bytes(out), removed


def patch_jar(path):
    patched_classes = 0
    removed_attrs = 0
    with zipfile.ZipFile(path, 'r') as zin:
        infos = zin.infolist()
        contents = {info.filename: zin.read(info.filename) for info in infos}
    changed = False
    for name, data in contents.items():
        if not name.endswith('.class') or name.endswith('module-info.class'):
            continue
        try:
            new_data, removed = patch_class(data)
        except Exception as e:
            print(f"  WARN {path}!{name}: parse failed ({e}), left as-is", file=sys.stderr)
            continue
        if removed:
            contents[name] = new_data
            patched_classes += 1
            removed_attrs += removed
            changed = True
    if changed:
        fd, tmp = tempfile.mkstemp(suffix='.jar', dir=os.path.dirname(path) or '.')
        try:
            with zipfile.ZipFile(tmp, 'w', zipfile.ZIP_DEFLATED) as zout:
                for info in infos:
                    zout.writestr(info, contents[info.filename])
            shutil.move(tmp, path)
        finally:
            if os.path.exists(tmp):
                os.unlink(tmp)
    return patched_classes, removed_attrs


if __name__ == '__main__':
    if len(sys.argv) < 2:
        print("usage: strip_bad_method_params.py <jar> [<jar> ...]", file=sys.stderr)
        sys.exit(2)
    total_c = total_a = 0
    for jar in sys.argv[1:]:
        c, a = patch_jar(jar)
        total_c += c
        total_a += a
        print(f"  {jar}: {c} class(es) patched, {a} bad MethodParameters attribute(s) removed")
    print(f"  total: {total_c} class(es), {total_a} attribute(s)")
