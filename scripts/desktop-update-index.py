"""Publish a small index of the final, already signed/packaged release ZIP.

The client never uses URLs supplied by this file. Every interval points into the
matching GitHub asset, and each output file is checked after copying or inflating.
"""
import hashlib
import json
from pathlib import Path
import re
import stat
import struct
import sys
from zipfile import ZipFile, ZIP_DEFLATED, ZIP_STORED

MAX_FILES = 20_000
MAX_SIZE = 4 << 30


def sha256(stream):
    digest = hashlib.sha256()
    for block in iter(lambda: stream.read(256 * 1024), b''):
        digest.update(block)
    return digest.hexdigest()


def make_index(archive):
    match = re.fullmatch(r'UniTrading-(\d+\.\d+\.\d+)-(windows-x64|macos-arm64|macos-x64)\.zip', archive.name)
    if not match:
        raise ValueError(f'Unexpected desktop package: {archive.name}')
    mac = match[2].startswith('macos-')
    root = 'UniTrading.app/' if mac else 'UniTrading/'
    seen, files, total = set(), [], 0
    with archive.open('rb') as raw, ZipFile(archive) as pkg:
        checksum = sha256(raw)
        for entry in sorted(pkg.infolist(), key=lambda item: item.header_offset):
            name = entry.filename
            if name == root:
                continue
            if not name.startswith(root):
                raise ValueError(f'Unexpected ZIP root: {name}')
            path = name[len(root):].removesuffix('/')
            parts = path.split('/')
            if (any(p in ('', '.', '..') or p.endswith(('.', ' ')) for p in parts)
                    or re.search(r'[\\:\x00-\x1f]', path) or path.casefold() in seen):
                raise ValueError(f'Unsafe or duplicate path: {name}')
            seen.add(path.casefold())
            mode = entry.external_attr >> 16
            if stat.S_ISLNK(mode) or entry.flag_bits & 1:
                raise ValueError(f'Unsupported ZIP entry: {name}')
            if entry.is_dir():
                continue
            if entry.compress_type not in (ZIP_STORED, ZIP_DEFLATED):
                raise ValueError(f'Unsupported compression: {name}')
            if (mac and parts[0] != 'Contents') or (not mac and parts[0] not in
                    ('UniTrading.exe', 'runtime', 'app', 'replay-data')):
                raise ValueError(f'Unexpected program file: {name}')
            total += entry.file_size
            if total > MAX_SIZE or len(files) >= MAX_FILES:
                raise ValueError('Desktop package exceeds limits')
            # Local headers (including Zip64 extra fields) differ from central headers.
            raw.seek(entry.header_offset)
            header = raw.read(30)
            if header[:4] != b'PK\x03\x04':
                raise ValueError(f'Bad local header: {name}')
            offset = raw.tell() + sum(struct.unpack_from('<HH', header, 26))
            with pkg.open(entry) as stream:
                digest = sha256(stream)
            files.append(dict(path=path, offset=offset, packed=entry.compress_size,
                              size=entry.file_size, method=entry.compress_type,
                              executable=bool(mac and mode & 0o111), sha256=digest))
    required = 'Contents/MacOS/UniTrading' if mac else 'UniTrading.exe'
    if not any(f['path'] == required and (not mac or f['executable']) for f in files):
        raise ValueError(f'Missing launcher: {required}')
    data = dict(format=1, archive=archive.name, sha256=checksum, files=files)
    encoded = json.dumps(data, ensure_ascii=False, separators=(',', ':')).encode()
    if len(encoded) > 4 << 20:
        raise ValueError('Index exceeds client limit')
    result = archive.with_suffix('.zip.index.json')
    result.write_bytes(encoded)
    print(f'{result.name}: {len(files)} files, {len(encoded)} bytes')


if __name__ == '__main__':
    if len(sys.argv) < 2:
        sys.exit('usage: desktop-update-index.py <release.zip> [<release.zip> ...]')
    for path in sys.argv[1:]:
        make_index(Path(path))
