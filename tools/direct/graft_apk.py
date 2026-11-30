#!/usr/bin/env python3
"""Lanner Direct local fast path: a lab APK made from a CI-built APK (the donor) and what this checkout builds.

From the donor come the runtime components nobody rebuilds for a Direct change (linuxfs, preloads, audio, drivers,
the Java libraries' resources). From this checkout come the dex files, the manifest and resources, the app's own
native libraries, the engine library and the assets Gradle merges from the tree (assets/direct with the kit, the
session scripts). The result is unsigned; tools/direct/dev.sh aligns and signs it.

  graft_apk.py --donor DONOR.apk --dex DIR --resources FILE.ap_ --libs DIR --assets DIR --out OUT.apk --report R.json

The report lists every entry that differs from the donor, so a lab note can say exactly what a local build changed.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile

SIGNATURE = re.compile(r'^META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)$')
STORED_SUFFIXES = ('.png', '.webm', '.version', '.prof', '.profm', '.arsc')
ABI = 'arm64-v8a'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    for name in ['donor', 'dex', 'resources', 'libs', 'assets', 'out', 'report']:
        parser.add_argument('--' + name, required=True, type=Path)
    args = parser.parse_args()

    new = {}
    dex = sorted(args.dex.glob('classes*.dex'))
    if not dex:
        sys.exit('graft_apk: no classes*.dex in ' + str(args.dex))
    for path in dex:
        new[path.name] = path.read_bytes()
    resources = zipfile.ZipFile(args.resources)
    for info in resources.infolist():
        if not info.is_dir():
            new[info.filename] = resources.read(info)
    if 'AndroidManifest.xml' not in new or 'resources.arsc' not in new:
        sys.exit('graft_apk: the resources file has no manifest or resource table')
    for path in sorted(args.libs.glob('*.so')):
        new[f'lib/{ABI}/{path.name}'] = path.read_bytes()
    if f'lib/{ABI}/libgodot_android.so' not in new:
        sys.exit('graft_apk: no libgodot_android.so among the built libraries (not a Direct build)')
    for path in sorted(args.assets.rglob('*')):
        if path.is_file():
            new['assets/' + path.relative_to(args.assets).as_posix()] = path.read_bytes()
    if 'assets/direct/kit.zip' not in new:
        sys.exit('graft_apk: no assets/direct/kit.zip among the merged assets (not a Direct build)')

    def replaced_wholesale(name):
        return (re.fullmatch(r'classes\d*\.dex', name) or name.startswith('res/') or name.startswith('assets/direct/')
                or name in ('AndroidManifest.xml', 'resources.arsc'))

    donor = zipfile.ZipFile(args.donor)
    report = {'changed': [], 'added': [], 'removed': [], 'kept': 0}
    seen = set()
    with zipfile.ZipFile(args.out, 'w') as out:
        def write(name, data, compress):
            info = zipfile.ZipInfo(name, date_time=(1981, 1, 1, 1, 1, 2))
            info.compress_type = compress
            info.external_attr = 0o644 << 16
            out.writestr(info, data, compresslevel=6)

        for info in donor.infolist():
            name = info.filename
            if info.is_dir() or SIGNATURE.match(name):
                continue
            old = donor.read(info)
            if name in new:
                if sha(old) != sha(new[name]):
                    report['changed'].append(name)
                else:
                    report['kept'] += 1
                write(name, new[name], info.compress_type)
            elif replaced_wholesale(name):
                report['removed'].append(name)
                continue
            else:
                report['kept'] += 1
                write(name, old, info.compress_type)
            seen.add(name)
        for name in sorted(set(new) - seen):
            stored = name.endswith(STORED_SUFFIXES) or name == 'assets/direct/kit.zip'
            write(name, new[name], zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED)
            report['added'].append(name)
    report['donor_sha256'] = sha(args.donor.read_bytes())
    args.report.write_text(json.dumps(report, indent=1) + '\n')
    print(f"graft_apk: {len(report['changed'])} changed, {len(report['added'])} added, {len(report['removed'])} removed, "
          f"{report['kept']} as in the donor")


if __name__ == '__main__':
    main()
