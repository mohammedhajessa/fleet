#!/usr/bin/env python3
"""Install only the pinned SDK packages required for this APK; no manifest fetches."""
import argparse
import hashlib
from pathlib import Path, PurePosixPath
import shutil
import stat
import tempfile
import urllib.error
import urllib.request
import zipfile

PACKAGES = (
    {'archive': 'platform-34-ext7_r03.zip', 'bytes': 63180081,
     'sha256': '16fdb74c55e59ae3ef52def135aec713508467bd56d7dabcd8c9be31fa8b20f3',
     'root': 'android-34', 'destination': 'platforms/android-34', 'metadata': 'platform-package.xml'},
    {'archive': 'build-tools_r36_linux.zip', 'bytes': 63737259,
     'sha256': '5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b',
     'root': 'android-16', 'destination': 'build-tools/36.0.0', 'metadata': 'build-tools-package.xml'},
)
ENDPOINTS = ('https://redirector.gvt1.com/edgedl/android/repository/',
             'https://dl.google.com/android/repository/')


def verify(path, package):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    if path.stat().st_size != package['bytes'] or h.hexdigest() != package['sha256']:
        raise ValueError('SDK archive size/SHA-256 mismatch: ' + package['archive'])


def download(package, directory):
    target = directory / package['archive']
    errors = []
    for endpoint in ENDPOINTS:
        try:
            with urllib.request.urlopen(endpoint + package['archive'], timeout=90) as response, target.open('wb') as stream:
                total = 0
                while True:
                    block = response.read(1024 * 1024)
                    if not block:
                        break
                    total += len(block)
                    if total > package['bytes']:
                        raise ValueError('SDK archive exceeds pinned size.')
                    stream.write(block)
            verify(target, package)
            return target
        except (OSError, urllib.error.URLError, ValueError) as error:
            errors.append(str(error))
    raise RuntimeError('Cannot download verified SDK archive ' + package['archive'] + ': ' + '; '.join(errors))


def extract(path, package, destination):
    # Archives are pinned, but also reject paths/links outside their expected root.
    with zipfile.ZipFile(path) as archive:
        for member in archive.infolist():
            relative = PurePosixPath(member.filename)
            mode = member.external_attr >> 16
            if relative.is_absolute() or '..' in relative.parts or not relative.parts or \
                    relative.parts[0] != package['root'] or '\\' in member.filename or stat.S_ISLNK(mode):
                raise ValueError('Unsafe SDK archive path: ' + member.filename)
        destination.mkdir(parents=True, exist_ok=False)
        for member in archive.infolist():
            relative = PurePosixPath(member.filename)
            if len(relative.parts) == 1:
                continue
            target = destination.joinpath(*relative.parts[1:])
            if member.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(member) as source, target.open('xb') as stream:
                    shutil.copyfileobj(source, stream)
                target.chmod(0o755 if ((member.external_attr >> 16) & 0o111) else 0o644)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk-root', type=Path, default=Path('/opt/android-sdk'))
    parser.add_argument('--archives-dir', type=Path, help='Optional offline directory of the exact checksum-pinned archives')
    parser.add_argument('--accept-sdk-licenses', action='store_true')
    args = parser.parse_args()
    if not args.accept_sdk_licenses:
        parser.error('Explicit Android SDK license acceptance required.')
    here = Path(__file__).resolve().parent
    root = args.sdk_root.resolve()
    # Do not replace an existing SDK or an operator's partial installation silently.
    if root.exists() and any(root.iterdir()):
        raise ValueError('SDK root is not empty; preserve/inspect it instead of overwriting it.')
    for package in PACKAGES:
        if (root / package['destination']).exists():
            raise ValueError('SDK package destination already exists: ' + package['destination'])
    with tempfile.TemporaryDirectory(prefix='fleet-sdk-download-') as tmp:
        for package in PACKAGES:
            source = (args.archives_dir / package['archive']) if args.archives_dir else download(package, Path(tmp))
            verify(source, package)
            destination = root / package['destination']
            extract(source, package, destination)
            shutil.copyfile(here / package['metadata'], destination / 'package.xml')
            print('Installed verified SDK package: ' + package['destination'])
    terms = (here / 'android-sdk-license.txt').read_text()
    licenses = root / 'licenses'
    licenses.mkdir(parents=True, exist_ok=True)
    # These are whitespace representations of the SAME explicitly accepted text,
    # not license approval for other agreements or a package-integrity bypass.
    hashes = sorted({hashlib.sha1(s.encode()).hexdigest() for s in (terms, terms.strip(), ' '.join(terms.split()))})
    (licenses / 'android-sdk-license').write_text('\n'.join(hashes) + '\n')
    shutil.copyfile(here / 'android-sdk-license.txt', licenses / 'android-sdk-license-terms.txt')
    if not (root / 'platforms/android-34/android.jar').is_file() or \
            not (root / 'build-tools/36.0.0/apksigner').is_file():
        raise ValueError('SDK package contents incomplete.')


if __name__ == '__main__':
    main()
