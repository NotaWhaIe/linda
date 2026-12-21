"""Offline, fixed-input boot v2 packer. Never updates a partition or an existing file."""
import gzip
import hashlib
from pathlib import Path
import struct
import sys
import tarfile
import zlib

BASE = '0c77aa120e18bc2622539756af3c0047f16fd309dab6898d623240d767ac6399'
LIST = '06ead88b9d2f91662ecc6889c50d9c7cba75f71cb62d1ce9309cb634eb4e57bf'
KERNEL = '93d42ebd42092023ad17dd30e8a86fb552fc8ac21a53606d2ac6ac156e7ae0e9'
MODES = {'disabled': 'boot.img', 'private-test': 'boot-private-test.img'}
REMOVE = '.backup/.rmlist'


def require(ok, label):
    if not ok:
        raise ValueError(label)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def pinned(path, digest):
    data = path.read_bytes()
    require(sha(data) == digest, path.name)
    return data


def pad(data, n):
    return data + bytes(-len(data) % n)


def fragment(folder, mode, *, kernel_hash=KERNEL):
    prefix = 'phone' + ('-private-test' if mode == 'private-test' else '') + '/'
    perms = {'overlay.d/linda.rc': 0o644}
    for key in ('early', 'guardian', 'profile', 'uvc'):
        perms['overlay.d/sbin/linda-' + key] = 0o644 if key == 'profile' else 0o755
    if mode == 'private-test':
        perms['overlay.d/sbin/linda-ids'] = 0o444
    files = {}
    with tarfile.open(folder / (mode + '.lab.tar.gz')) as archive:
        for f in archive:
            require(f.name.startswith(prefix) and not f.uid and not f.gid, f.name)
            name = f.name[len(prefix):]
            if f.isdir() and name in ('overlay.d', 'overlay.d/sbin'):
                continue
            require(f.isfile() and name not in files, name)
            if name in perms:
                require(f.mode == perms[name], name)
            files[name] = archive.extractfile(f).read()
    checks = files.pop('SHA256SUMS').decode().splitlines()
    if mode == 'private-test':
        require(files.pop('PRIVATE-TEST.txt') == (folder / 'PRIVATE-TEST.txt').read_bytes(), mode)
    require(files.keys() == perms.keys(), mode)
    expected = {name: sha(d) for name, d in files.items()}
    expected['../result/Image.gz-dtb.lab'] = kernel_hash
    require(sorted(checks) == sorted(h + '  ' + n for n, h in expected.items()), 'inner sums')
    return {n: (perms[n], files[n]) for n in sorted(files)}


def extend(cpio, additions):
    out = bytearray()
    pos = 0
    used = set()
    while True:
        start = pos
        head = cpio[pos:pos+110]
        require(head.startswith(b'070701'), 'newc')
        ino, _, _, _, _, _, size, _, _, _, _, length, _ = (
            int(head[i:i+8], 16) for i in range(6, 110, 8))
        name = cpio[pos+110:pos+109+length].decode()
        require(name not in used and name not in additions, name)
        used.add(name)
        data = (pos+110+length+3) & ~3
        pos = (data+size+3) & ~3
        if name == 'TRAILER!!!':
            require(pos == len(cpio) and REMOVE in used, 'trailer')
            for n, (mode, body) in additions.items():
                fields = [ino, 0o100000 | mode, 0, 0, 1, 0, len(body), 0, 0, 0, 0, len(n)+1, 0]
                header = '070701' + ''.join('%08x' % x for x in fields)
                out += pad((header+n+'\0').encode(), 4) + pad(body, 4)
                ino += 1
            return bytes(out) + head[:6] + b'%08x' % ino + cpio[start+14:]
        if name == REMOVE:
            body = cpio[data:data+size] + b''.join(n.encode()+b'\0' for n in additions)
            out += head[:54] + b'%08x' % len(body) + cpio[start+62:data] + pad(body, 4)
        else:
            out += cpio[start:pos]


def build(base, kernel, additions):
    page = 2048
    ks, _, rs = struct.unpack_from('<III', base, 8)
    r = page + len(pad(base[page:page+ks], page))
    d = r + len(pad(base[r:r+rs], page))
    table = base[d:d+97482]
    require(kernel[-97418:] == table[64:] == base[page+ks-97418:page+ks], 'DTB')
    ram = gzip.compress(extend(gzip.decompress(base[r:r+rs]), additions), mtime=0)
    head = bytearray(base[:page])
    struct.pack_into('<I', head, 8, len(kernel))
    struct.pack_into('<I', head, 16, len(ram))
    digest = hashlib.sha1()
    for chunk in (kernel, ram, b'', b'', table):
        digest.update(chunk)
        digest.update(struct.pack('<I', len(chunk)))
    head[576:596] = digest.digest()
    payload = bytes(head) + pad(kernel, page) + pad(ram, page) + pad(table, page)
    footer = bytearray(base[-64:])
    off, size = struct.unpack_from('>QQ', footer, 20)
    # Preserve the signed stock metadata verbatim. Its boot hash is NOT valid for this payload.
    aligned = pad(payload, 4096)
    struct.pack_into('>QQ', footer, 12, len(payload), len(aligned))
    data = aligned + base[off:off+size]
    require(len(data)+4096 <= len(base), 'partition overflow')
    return data.ljust(len(base)-64, b'\0') + footer


def main(root, dest):
    lab = root / 'KernelLab'
    source = lab / 'Kuroneko-critic-20261217/WinUSB'
    base = pinned(root / 'angelican-recovery-20261217/boot.img', BASE)
    sums = pinned(source / 'SHA256SUMS', LIST).decode().splitlines()
    require(len(sums) == 24, 'input count')
    for line in sums:
        h, name = line.split('  ')
        pinned(source / name, h)
    kernel = pinned(source / 'Image.gz-dtb.lab', KERNEL)
    require(dest.resolve().is_relative_to(lab.resolve()) and not dest.exists(), 'new KernelLab directory required')
    dest.mkdir()
    print('24 inputs and Magisk backup pinned. Python', sys.version, 'zlib', zlib.ZLIB_RUNTIME_VERSION)
    for mode, name in MODES.items():
        data = build(base, kernel, fragment(source, mode))
        with (dest / name).open('xb') as f:
            f.write(data)
        print(sha(data), name, len(data), 'stock AVB digest mismatch expected')


if __name__ == '__main__':
    main(*map(Path, sys.argv[1:]))
