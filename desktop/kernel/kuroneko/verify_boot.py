"""Independent, read-only verifier for the two private angelican images. No packer imports."""
from hashlib import sha1, sha256
from pathlib import Path
from struct import unpack_from, pack, iter_unpack
from zipfile import ZipFile
from io import BytesIO
from elftools.elf.elffile import ELFFile
import gzip
import json
import lzma
import re
import sys
import tarfile
import zlib

if not __debug__:
    raise RuntimeError('Assertions required')


def digest(d):
    return sha256(d).hexdigest()


def zero(d):
    assert not d.strip(b'\0'), 'padding'


def metadata(block):
    # AVB SHA256_RSA2048. Check exact PKCS#1 v1.5 encoding with the embedded public key.
    magic, major, minor, auth, aux, alg = unpack_from('>4sIIQQI', block)
    assert (magic, major, minor, auth, alg) == (b'AVB0', 1, 0, 320, 1)
    assert len(block) == 256 + auth + aux
    h, hs, s, ss, k, ks, _, ms, d, ds, rollback, flags, loc = unpack_from('>11QII', block, 32)
    assert (h, hs, s, ss, k, ks, ms, d, rollback, flags, loc) == (0,32,32,256,ds,520,0,0,0,0,0)
    key = block[576+k:576+k+ks]
    assert key[:4] == pack('>I', 2048)
    modulus = int.from_bytes(key[8:264], 'big')
    hashed = sha256(block[:256]+block[576:]).digest()
    assert hashed == block[256:288], 'vbmeta digest'
    signature = int.from_bytes(block[288:544], 'big')
    assert signature < modulus and modulus.bit_length() == 2048
    encoded = pow(signature, 65537, modulus).to_bytes(256, 'big')
    expected = b'\x00\x01' + b'\xff'*202 + bytes.fromhex('003031300d060960864801650304020105000420') + hashed
    assert encoded == expected, 'RSA signature'
    zero(block[544:576])
    pos = 576
    records = []
    while pos < 576+ds:
        tag, size = unpack_from('>QQ', block, pos)
        assert not size % 8 and size <= ds
        records.append((tag, block[pos+16:pos+16+size]))
        pos += size+16
    assert pos == 576+ds
    return key, records


def verify_hash(desc, name, data):
    n, alg, ns, ss, hs, flags = unpack_from('>Q32sIIII', desc)
    assert (alg.rstrip(b'\0'), ns, ss, hs, flags) == (b'sha256', len(name), 32, 32, 0)
    assert 0 < n <= len(data) and desc[116:116+ns] == name
    start = 116+ns
    expected = desc[start+32:start+64].hex()
    actual = digest(desc[start:start+32] + data[:n])
    return dict(bytes=n, expected=expected, actual=actual, matches=actual == expected)


def parse_cpio(raw):
    stream = BytesIO(raw)
    items = {}
    while True:
        begin = stream.tell()
        hdr = stream.read(110)
        assert re.fullmatch(b'070701[0-9A-Fa-f]{104}', hdr)
        ino, mode, uid, gid, links, stamp, size, a,b,c,d, length, crc = [
            int(x,16) for x in re.findall(b'.{8}', hdr[6:])]
        name = stream.read(length)
        assert name.endswith(b'\0') and name.count(b'\0') == 1
        name = name[:-1].decode()
        assert name not in items and not set(name.split('/')) & {'', '..', '.'}
        zero(stream.read(-stream.tell()%4))
        body = stream.read(size)
        assert len(body) == size and not crc
        zero(stream.read(-stream.tell()%4))
        if name == 'TRAILER!!!':
            assert not size
            zero(stream.read())
            return items
        items[name] = (mode, uid, gid, body, raw[begin:stream.tell()])


def inspect(img, base, key, stock=False):
    assert len(img) == 67108864 and img[:8] == b'ANDROID!'
    k, ka, r, ra, sec, _, tags, page, ver, os = unpack_from('<10I', img, 8)
    assert (sec, page, ver, os) == (0,2048,2,335544678)
    assert unpack_from('<IQIIQ', img, 1632) == (0,0,1660,97482,tags)
    for lo,hi in [(0,8),(12,16),(20,576),(596,2048)]:
        assert img[lo:hi] == base[lo:hi], 'immutable header'
    pos = page
    sections = []
    h = sha1()
    for size in (k,r,0,0,97482):
        assert size < 20*1024**2
        blob = img[pos:pos+size]
        h.update(blob)
        h.update(pack('<I', size))
        sections.append(blob)
        pos += size
        zero(img[pos:pos+(-pos%page)])
        pos += -pos%page
    assert h.digest() == img[576:596], 'boot ID'
    magic, major, minor, original, off, length = unpack_from('>4sIIQQQ', img, len(img)-64)
    assert (magic,major,minor,original,off,length) == (b'AVBf',1,0,pos,pos+(-pos%4096),1472)
    zero(img[-28:])
    zero(img[pos:off])
    zero(img[off+length:-64])
    avb = img[off:off+length]
    actual_key, descriptors = metadata(avb)
    assert actual_key == key and avb == base[10928128:10929600]
    assert [t for t,_ in descriptors] == [2,0,0]
    proof = verify_hash(descriptors[0][1], b'boot', img)
    assert proof['matches'] == stock, 'unexpected AVB status'
    kernel, ram, _, _, dt = sections
    assert unpack_from('>16I',dt) == (0xd7b7ab1e,97482,32,32,1,32,2048,0,97418,64,0,0,0,0,0,0)
    assert img.count(b'\xd0\x0d\xfe\xed') == 2 and unpack_from('>II',dt,64)==(0xd00dfeed,97418)
    assert digest(dt[64:]) == 'd7248e0caa98ec3527206beb7d1753d3aeba1890dbd2ffc10a6e6847006d4731'
    def inflate(blob, tail):
        z = zlib.decompressobj(31)
        data = z.decompress(blob, 64*1024**2)
        assert z.eof and z.unused_data == tail
        return data
    arm = inflate(kernel,dt[64:])
    raw = inflate(ram,b'')
    assert arm[56:60] == b'ARM\x64'
    assert ka+unpack_from('<Q',arm,16)[0] < tags and tags+len(dt) < ra
    report = dict(sha256=digest(img), size=len(img), boot_id=h.hexdigest(), kernel=k, ramdisk=r,
                  ramdisk_start=page+(k+2047)//2048*2048, dt_start=pos-98304, dt_sha256=digest(dt),
                  cpio_size=len(raw), cpio_sha256=digest(raw), kernel_sha256=digest(kernel),
                  image_sha256=digest(arm), payload=pos, avb_offset=off, avb_block_sha256=digest(avb),
                  rsa2048=True, chain_key_matches=True, boot_descriptor=proof)
    return report, parse_cpio(raw), arm


def modules(early, folder, arm):
    assert b'4.9.190-perf-lindalab\0' in early
    version = re.search(rb'Linux version 4\.9\.190-perf-lindalab .*?(#1 SMP PREEMPT .*?)\n',arm)[1]
    assert version+b'\0' in early and b'u:r:magisk:s0\0' in early and b'u:object_r:vendor_file:s0\0' in early
    config = gzip.decompress(arm.split(b'IKCFG_ST')[1].split(b'IKCFG_ED')[0])
    assert config == (folder/'kernel.config').read_bytes()
    for flag in 'COMPAT MODVERSIONS SECURITY_SELINUX DM_VERITY RD_GZIP MODULES BLK_DEV_INITRD USB_F_UVC USB_F_UAC2'.split():
        assert ('CONFIG_'+flag+'=y').encode() in config.splitlines()
    for flag in 'MODULE_FORCE_LOAD MTK_MUSB_QMU_SUPPORT'.split():
        assert ('# CONFIG_'+flag+' is not set').encode() in config.splitlines()
    symbols = {n:int(v,16) for v,n,o,*_ in map(str.split,(folder/'Module.symvers').read_text().splitlines()) if o=='vmlinux'}
    results, owners, imports = {}, {}, {}
    with tarfile.open(folder/'rebuilt-modules.lab.tar.gz') as arc:
        for entry in arc:
            if entry.isdir():
                continue
            body = arc.extractfile(entry).read()
            name = Path(entry.name).stem
            assert early.count(body) == 1 and name not in results and (name+'.ko\0').encode() in early
            elf = ELFFile(BytesIO(body))
            assert elf['e_machine']=='EM_AARCH64' and elf['e_type']=='ET_REL'
            info = elf.get_section_by_name('.modinfo').data().split(b'\0')
            assert b'vermagic=4.9.190-perf-lindalab SMP preempt mod_unload modversions aarch64' in info
            deps = next(x[8:].decode() for x in info if x.startswith(b'depends='))
            records = elf.get_section_by_name('__versions').data()
            imports[name] = {n.split(b'\0')[0].decode():v for v,n in iter_unpack('<Q56s',records)}
            assert 'module_layout' in imports[name] and len(records)==64*len(imports[name])
            for sym in elf.get_section_by_name('.symtab').iter_symbols():
                if sym.name.startswith('__crc_') and sym['st_shndx']=='SHN_ABS':
                    key = sym.name[6:]
                    assert key not in symbols
                    symbols[key] = sym['st_value']
                    owners[key] = name
            results[name] = dict(sha256=digest(body), offset=early.index(body), size=len(body),
                                 records=len(imports[name]), depends=deps)
    assert len(results)==8 and sum(len(x) for x in imports.values())==924
    for name, refs in imports.items():
        assert all(symbols[s] == crc for s,crc in refs.items())
        assert {owners[s] for s in refs if s in owners} == set(filter(None,results[name]['depends'].split(',')))
    return results


def check_files(items, original, folder, mode):
    prefix = 'phone-private-test/' if mode == 'private-test' else 'phone/'
    with tarfile.open(folder/(mode+'.lab.tar.gz')) as arc:
        extra = {f.name[len(prefix):]:(0o100000|f.mode,0,0,arc.extractfile(f).read())
                 for f in arc if f.isfile() and f.name.startswith(prefix+'overlay.d/')}
    assert items.keys() == original.keys() | extra.keys()
    for name in original:
        if name != '.backup/.rmlist':
            assert original[name][-1] == items[name][-1], name
        else:
            assert original[name][:3] == items[name][:3]
            assert items[name][3] == original[name][3]+b''.join(n.encode()+b'\0' for n in sorted(extra))
    for name, spec in extra.items():
        assert items[name][:4] == spec, name
        if spec[0] == 0o100755:
            elf = ELFFile(BytesIO(spec[3]))
            assert elf['e_type']=='ET_EXEC' and elf['e_machine']=='EM_AARCH64'
            assert not any(s['p_type'] in ('PT_INTERP','PT_DYNAMIC') for s in elf.iter_segments())
    assert items['overlay.d/linda.rc'][3] == b'on post-fs\n    exec u:r:magisk:s0 0 0 -- ${MAGISKTMP}/linda-early\n'
    ids = items.get('overlay.d/sbin/linda-ids')
    if mode=='disabled':
        assert ids is None
    else:
        assert ids[:4] == (0o100444,0,0,b'0x1209 0x0001 0x0002\n')
    assert all(not n.endswith('.ko') for n in items)
    return {n:dict(mode=oct(v[0]),uid=v[1],gid=v[2],bytes=len(v[3]),sha256=digest(v[3])) for n,v in items.items()}


def reject(label, fn, cases):
    try:
        fn()
    except (AssertionError, ValueError, zlib.error, KeyError):
        cases.append(label)
        return
    raise RuntimeError('accepted '+label)


def main(root, images):
    report = {'scope':'OFFLINE ONLY. AVB boot digest INVALID for both test images.'}
    folder = root/'KernelLab/Kuroneko-critic-20261217/WinUSB'
    rec = root/'angelican-recovery-20261217'
    base = (rec/'boot.img').read_bytes()
    assert digest(base)=='0c77aa120e18bc2622539756af3c0047f16fd309dab6898d623240d767ac6399'
    src = (folder/'SHA256SUMS').read_bytes()
    assert digest(src)=='06ead88b9d2f91662ecc6889c50d9c7cba75f71cb62d1ce9309cb634eb4e57bf'
    report['inputs'] = {n:h for h,n in (s.split('  ') for s in src.decode().splitlines())}
    for n,h in report['inputs'].items():
        assert digest((folder/n).read_bytes())==h
    top = (rec/'vbmeta.img').read_bytes()
    assert digest(top)=='1f08c0020eb573ee63976723c1f5c10669b4f68b23aa0ce1788bd87809e442a4'
    zero(top[3840:])
    _, rows = metadata(top[:3840])
    assert [t for t,_ in rows]==[4,4,4,4,2]
    chain = rows[3][1]
    assert unpack_from('>III',chain)==(3,4,520) and chain[76:80]==b'boot'
    key = chain[80:600]
    dtbo = (rec/'dtbo.img').read_bytes()
    assert digest(dtbo)=='b138f861a881b14f6d32cc750a815f21d44103e6ea3673b4a7fdce9cf796bf7a'
    report['dtbo'] = verify_hash(rows[-1][1],b'dtbo',dtbo)
    assert report['dtbo']['matches'] and dtbo[64:145046]==(root/'KernelLab/stock-overlay-0.dtbo').read_bytes()
    stock = (root/'Firmware/stock-QCSRUXM/boot.img').read_bytes()
    assert digest(stock)=='e0734217e2a06d7cc824e3aa3368ebdbe247702a4fe87aa65d5905c62c4d92eb'
    report['factory'], factory, _ = inspect(stock,base,key,True)
    report['backup'], original, _ = inspect(base,base,key)
    assert report['factory']['kernel_sha256']==report['backup']['kernel_sha256']
    config = original['.backup/.magisk'][3].decode().splitlines()
    assert 'SHA1='+sha1(stock).hexdigest() in config and {'KEEPVERITY=true','KEEPFORCEENCRYPT=true'} <= set(config)
    assert lzma.decompress(original['.backup/init.xz'][3]) == factory['init'][3]
    assert digest(factory['init'][3])=='769eafa92c53fcae1495677dcead6ead8cc02fd4f04b2627d2ee34a7e9961f70'
    apk = (root/'Firmware/Magisk-v31.1.apk').read_bytes()
    report['magisk_apk'] = digest(apk)
    assert digest(apk)=='89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7'
    with ZipFile(BytesIO(apk)) as z:
        assert b'MAGISK_VER_CODE=31100' in z.read('assets/util_functions.sh')
        init = original['init'][3]
        assert init == z.read('lib/armeabi-v7a/libmagiskinit.so')
        assert all(x in init for x in [b'${MAGISKTMP}',b'/overlay.d',b'/sbin',b'/debug_ramdisk',b'exec u:r:magisk:s0'])
        for name in ('magisk','init-ld'):
            assert lzma.decompress(original['overlay.d/sbin/'+name+'.xz'][3])==z.read('lib/armeabi-v7a/lib'+name+'.so')
    print('Factory and backup: boot v2, Magisk 31.1, original init, AVB chain and dtbo checked')
    for mode,name in [('disabled','boot.img'),('private-test','boot-private-test.img')]:
        data = (images/name).read_bytes()
        audit, items, arm = inspect(data,base,key)
        assert audit['kernel_sha256']==report['inputs']['Image.gz-dtb.lab']
        audit['entries'] = check_files(items,original,folder,mode)
        early = items['overlay.d/sbin/linda-early'][3]
        audit['modules'] = modules(early,folder,arm)
        print(name,audit['sha256'],'8 modules, 924/924 CRCs, RSA OK, AVB boot digest MISMATCH')
        failures = audit['rejected'] = []
        def check(b):
            inspect(b,base,key)
        reject('truncated',lambda:check(data[:-1]),failures)
        for label,offset in [('cmdline',64),('page_size',36),('kernel',4096),('boot ID',576),
                             ('padding',2048+audit['kernel']),('gzip',audit['ramdisk_start']+30),
                             ('DTB',audit['dt_start']+72),('DT size',1648),('footer',len(data)-44),
                             ('AVB signature',audit['avb_offset']+288),('tail',len(data)-65)]:
            bad = bytearray(data)
            bad[offset] ^= 1
            reject(label,lambda:check(bytes(bad)),failures)
        # Recompute the boot ID after tampering to exercise deeper predicates.
        for label,offset in [('gzip CRC',audit['ramdisk_start']+audit['ramdisk']-8),
                             ('DTB contents',audit['dt_start']+80),('DT count',audit['dt_start']+19),
                             ('kernel CRC',2048+audit['kernel']-97418-8)]:
            bad = bytearray(data)
            bad[offset] ^= 1
            h = sha1()
            for pos,size in [(2048,audit['kernel']),(audit['ramdisk_start'],audit['ramdisk']),
                             (0,0),(0,0),(audit['dt_start'],97482)]:
                h.update(bad[pos:pos+size])
                h.update(pack('<I',size))
            bad[576:596] = h.digest()
            reject(label,lambda:check(bytes(bad)),failures)
        del bad
        def filecheck(changed):
            check_files(changed,original,folder,mode)
        reject('wrong mode',lambda:check_files(items,original,folder,'private-test' if mode=='disabled' else 'disabled'),failures)
        for n in ['init','overlay.d/linda.rc','overlay.d/sbin/linda-early','.backup/.rmlist']:
            reject('missing '+n,lambda:filecheck({k:v for k,v in items.items() if k!=n}),failures)
        path='overlay.d/sbin/linda-early'
        reject('exec bit',lambda:filecheck({**items,path:(0o100644,*items[path][1:])}),failures)
        at=audit['modules']['fpsgo']['offset']
        altered=early[:at]+bytes([early[at]^1])+early[at+1:]
        reject('same size altered fpsgo',lambda:modules(altered,folder,arm),failures)
        print(len(failures),'negative tests passed')
        report[name]=audit
    assert report['boot.img']['modules']==report['boot-private-test.img']['modules']
    for name in ('boot.img','boot-private-test.img'):
        expected = {'boot.img':'06c3825d550db9822adc7d401e2f9928dfb23f66a5ec3ddcb916f2952080399e',
                    'boot-private-test.img':'4c5b15d2f2996e73739a21412148fbecd94ef9eb974218d4d402b201856923f2'}
        assert report[name]['sha256']==digest((images/name).read_bytes())==expected[name]
    with (images.parent/(images.name+'-manifest.json')).open('x') as out:
        json.dump(report,out,indent=2,sort_keys=True)


if __name__ == '__main__':
    main(*map(Path,sys.argv[1:]))
