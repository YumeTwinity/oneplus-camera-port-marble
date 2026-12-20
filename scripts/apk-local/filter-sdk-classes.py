import re
import struct
import sys
from pathlib import Path
from zipfile import ZipFile

def classes(dex):
    def uint(offset):
        return struct.unpack_from('<I', dex, offset)[0]
    offset = uint(100)
    class_types = set()
    for item in range(offset, offset + 32 * uint(96), 32):
        descriptor_index = uint(uint(68) + 4 * uint(item))
        start = uint(uint(60) + 4 * descriptor_index)
        while dex[start] & 0x80:
            start += 1
        end = dex.index(0, start + 1)
        class_types.add(dex[start + 1:end].decode('utf-8', errors='surrogateescape'))
    return class_types

def apk_classes(apk):
    with ZipFile(apk) as archive:
        dex_entries = [name for name in archive.namelist() if re.fullmatch(r'classes\d*\.dex', name) and name != 'classes37.dex']
        return set().union(*(classes(archive.read(name)) for name in dex_entries))

app, sdk, source = sys.argv[1:]
app_types = apk_classes(app)
sdk_types = classes(Path(sdk).read_bytes())
if 'Lcom/oplus/ocs/camera/OcsCamera2Device;' in sdk_types:
    raise SystemExit('Expected the untouched ROM SDK, received a Camera2 shim JAR')
duplicates = app_types & sdk_types
if any(type_name.startswith('Lcom/oplus/ocs/') for type_name in duplicates):
    sample = sorted(d for d in duplicates if d.startswith('Lcom/oplus/ocs/'))[:5]
    print(*sample, sep='\n')
    raise SystemExit('Overlapping OCS classes need an explicit compatibility choice')
removed = set()
for path in Path(source).rglob('*.smali'):
    first_line = path.open(encoding='utf-8').readline()
    type_name = first_line.split()[-1]
    if type_name in duplicates:
        path.unlink()
        removed.add(type_name)
assert removed == duplicates, duplicates - removed
print(f'Retained {len(sdk_types - duplicates)} SDK classes and reused {len(removed)} APK classes')
