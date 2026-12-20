from pathlib import Path
from struct import pack_into, unpack_from
from zipfile import ZipFile
import sys

apk, output = sys.argv[1:]
with ZipFile(apk) as archive:
    data = archive.read('AndroidManifest.xml')
    already_bundled = 'classes37.dex' in archive.namelist()

def short(offset):
    return unpack_from('<H', data, offset)[0]

def uint(offset):
    return unpack_from('<I', data, offset)[0]

chunks = []
cursor = short(2)
while cursor < len(data):
    size = uint(cursor + 4)
    assert size >= 8 and cursor + size <= len(data)
    chunks.append((cursor, size))
    cursor += size
assert cursor == len(data)
pool = next(offset for offset, _ in chunks if short(offset) == 1)
assert not uint(pool + 16) & 0x100
strings_start = pool + uint(pool + 20)
offset_table = pool + short(pool + 2)

def string(index):
    start = strings_start + uint(offset_table + 4 * index)
    length = short(start)
    assert length < 0x8000
    return data[start + 2:start + 2 + 2 * length].decode('utf-16le')

remove = []
for index, (offset, size) in enumerate(chunks):
    if short(offset) != 0x102 or string(uint(offset + 20)) != 'uses-library':
        continue
    ext = offset + short(offset + 2)
    start, stride, count = unpack_from('<3H', data, ext + 8)
    attrs = {}
    for i in range(count):
        attr = ext + start + stride * i
        name, raw = uint(attr + 4), uint(attr + 8)
        attrs[string(name)] = string(raw) if raw != 0xffffffff else uint(attr + 16)
    if attrs.get('name') != 'com.oplus.camera.unit.sdk':
        continue
    assert attrs.get('required') in (0, 'false')
    end, end_size = chunks[index + 1]
    assert short(end) == 0x103 and string(uint(end + 20)) == 'uses-library'
    remove.append((offset, end + end_size))
if not remove and already_bundled:
    Path(output).write_bytes(data)
    print('Optional OCS SDK declaration already absent')
    sys.exit(0)
assert len(remove) == 1, remove
start, end = remove[0]
result = bytearray(data[:start] + data[end:])
pack_into('<I', result, 4, len(result))
Path(output).write_bytes(result)
print('Removed the optional SDK registration; all other manifest chunks preserved')
