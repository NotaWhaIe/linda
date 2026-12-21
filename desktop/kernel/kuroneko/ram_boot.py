"""Offline angelican LK compatibility test. Does not connect to a phone.
Only accepts the pinned disabled image. Never modifies LK, vbmeta or a partition.
"""
from pathlib import Path
import json
import re
import struct
import sys

import unicorn as uc
from unicorn import arm_const as arm, arm64_const as arm64
import verify_boot as verify

OLD = '06c3825d550db9822adc7d401e2f9928dfb23f66a5ec3ddcb916f2952080399e'
LK = '6f94824dd3091e03c7a67c5fe0edabd3a3fab2e1bc1c8ed72806bdde4f4f8684'
MERGED = 'c7dfd29390dc8b574fae25f2dd7d3df17d96a6755d2b7b3874806216fb3147df'
MAGISK = '0c77aa120e18bc2622539756af3c0047f16fd309dab6898d623240d767ac6399'
FACTORY = 'e0734217e2a06d7cc824e3aa3368ebdbe247702a4fe87aa65d5905c62c4d92eb'


def pinned(path, expected):
    data = path.read_bytes()
    assert verify.digest(data) == expected, path.name
    return data


def word(data, off):
    return struct.unpack_from('<I', data, off)[0]


def candidate(old):
    assert verify.digest(old) == OLD
    address, length = word(old,20), word(old,16)
    assert (address,length) == (0x51b00000,3618135)
    cmd = old[64:576].rstrip(b'\0')
    assert cmd == b'bootopt=64S3,32N2,64N2 buildvariant=user'
    cmd += b' initrd=0x%x,0x%x' % (address,length)
    assert len(cmd)<511
    # The v2 ID covers the components and lengths, not the command line.
    return old[:64]+cmd.ljust(512,b'\0')+old[576:]


def kernel_param(image, command, inherited):
    """Run the actual ARM64 early_initrd and memparse from this Image, no kernel boot."""
    link = 0xffffff8008080000
    start = 0x40080000
    assert image[0x135f172:0x135f179] == b'initrd\0'
    # Two adjacent R_AARCH64_RELATIVE records resolve the early parameter table.
    s, target, typ, routine = struct.unpack_from('<QQQQ',image,0x1486618)
    assert (s-link,target-link,typ,routine-link) == (0x135f172,0x13686f0,1027,0x12d89a0)
    assert word(image,target-link+8)==1
    match = re.findall(rb'(?:^| )initrd=([^ ]+)',command)
    if not match:
        return inherited
    assert len(match)==1
    m = uc.Uc(uc.UC_ARCH_ARM64, uc.UC_MODE_ARM)
    m.mem_map(start,0x2500000)
    m.mem_write(start,image)
    values=start+0x19d7060
    m.mem_write(values,struct.pack('<QQ',*inherited))
    m.mem_write(start+0x2300000,match[0]+b'\0')
    m.reg_write(arm64.UC_ARM64_REG_X0,start+0x2300000)
    m.reg_write(arm64.UC_ARM64_REG_SP,start+0x2400000)
    m.reg_write(arm64.UC_ARM64_REG_LR,start+0x2401000)
    m.emu_start(start+routine-link,start+0x2401000,count=100000)
    assert m.reg_read(arm64.UC_ARM64_REG_PC)==start+0x2401000
    return struct.unpack('<QQ',m.mem_read(values,16))


def handoff(lk, img, tree, fast, img_dtbo=None):
    """Execute selected Thumb blocks of the vendor LK. No MMIO or storage emulation.
    The two input cases model missing FDT and an already prepared, writable FDT.
    Stop before EL1. All addresses below are local Unicorn guest addresses.
    """
    base = 0x48000000-512
    stack, header, source = 0x483e0000,0x48300000,0x48b00000
    ka,ra,dt = (word(img,i) for i in (12,20,32))
    length = word(img,16)
    assert (ka,ra,dt)==(0x40080000,0x51b00000,0x47880000)
    m=uc.Uc(uc.UC_ARCH_ARM,uc.UC_MODE_THUMB)
    m.mem_map(0x48000000,0x400000)
    m.mem_write(0x48000000,lk[512:])
    m.mem_map(source,0x1000000)
    m.mem_write(source,img[:0x1000000])
    m.mem_map(dt,0x80000)
    m.mem_map(ra,0x400000)
    m.mem_write(header,img[:1660])
    r=m.reg_read
    w=m.reg_write
    pc,sp=arm.UC_ARM_REG_PC, arm.UC_ARM_REG_SP
    r0,r1,r2,r3,r4,r5,r7,r8,r9=[getattr(arm,'UC_ARM_REG_R'+str(i)) for i in (0,1,2,3,4,5,7,8,9)]
    w(sp,stack)
    def run(first,last):
        try:
            m.emu_start((base+first)|1,base+last,count=90000000)
        except uc.UcError as ex:
            raise RuntimeError(hex(r(pc)-base),hex(r(arm.UC_ARM_REG_LR)-base)) from ex
        assert r(pc)==base+last, hex(r(pc)-base)
    def read32(addr):
        return word(m.mem_read(addr,4),0)
    # Invoke load_bootinfo_bootimg with a fresh header. Model the three successful
    # hardware memory reservations by returning the specified ranges.
    reserves=[]
    def reserve(cpu,addr,size,ctx):
        size=r(r2)
        top=read32(r(sp)+8)
        reserves.append((top-size,size))
        w(r0,top-size)
        w(pc,r(arm.UC_ARM_REG_LR))
    m.hook_add(uc.UC_HOOK_CODE,reserve,begin=base+0x39f2c,end=base+0x39f2c)
    w(r0,source)
    w(arm.UC_ARM_REG_LR,(base+0x2780e)|1)
    run(0x4399c,0x2780e)
    assert r(r0)==0 and reserves==[(dt,0x80000),(ka,0x7800000),(ra,0x4000000)], reserves
    info=word(lk,0x1329f4)
    parsed=read32(info+0x1c)
    assert bytes(m.mem_read(parsed,97418)) == img[2048+word(img,8)-97418:2048+word(img,8)]
    assert read32(info+0x20)==97418 and read32(info+0x18)==word(img,8)
    assert read32(word(lk,0x132de0))==1
    assert read32(dt)==0
    if not fast:
        # Simulate the normal loader's dtbo read and heap. Run LK's actual
        # prepare_kernel_dtb/ufdt and check its copy to the reserved address.
        overlay = img_dtbo
        arena = 0x4ab00000
        m.mem_map(arena,0x1000000)
        m.mem_write(arena,overlay)
        m.mem_write(info+0x24,struct.pack('<II',arena,len(overlay)))
        heap = arena+0x40000
        def alloc(cpu,addr,size,ctx):
            nonlocal heap
            if addr==base+0x340ac:
                size=r(r0)
                assert r(r1)<=16
                w(r0,heap)
                heap+=(size+15)&~15
                assert heap<arena+0x1000000
            w(pc,r(arm.UC_ARM_REG_LR))
        for off in (0x340ac,0x341e0,0x33e20,0x37a30):
            m.hook_add(uc.UC_HOOK_CODE,alloc,begin=base+off,end=base+off)
        w(arm.UC_ARM_REG_LR,(base+0x58cf8)|1)
        run(0x2834c,0x58cf8)
        assert r(r0)==0 and bytes(m.mem_read(dt,4))==tree[:4]
        test=bytes(m.mem_read(dt,0x80000))
        # The host tool and LK pack the reserve map at different offsets.
        for offset, size in [(8,36),(12,32),(16,None)]:
            x,y = [struct.unpack_from('>I',v,offset)[0] for v in (test,tree)]
            n = struct.unpack_from('>I',tree,size)[0] if size else 16
            assert test[x:x+n]==tree[y:y+n]
        assert test[20:40]==tree[20:40]
    # Execute the caller's address calculation and original memcpy for the ramdisk.
    w(r4,header)
    w(r7,source)
    w(arm.UC_ARM_REG_SB,len(img))
    run(0x2785e,0x27884)
    run(0x279fa,0x27a0a)
    off=2048+((word(img,8)+2047)//2048)*2048
    assert bytes(m.mem_read(ra,length))==img[off:off+length]
    assert (read32(dt)==0)==fast
    # LK command append, with an initially empty buffer and modeled lock nesting.
    w(arm.UC_ARM_REG_SB,header+64)
    m.mem_write(word(lk,0x132c10),struct.pack('<I',1))
    run(0x27a0a,0x27a10)
    command=bytes(m.mem_read(base+0x137b24,2048)).split(b'\0')[0].strip()
    assert command==img[64:576].rstrip(b'\0')
    # Skip peripheral setup, logging, modem, and USB shutdown. Use original call sites.
    if fast:
        w(r4,header)
        run(0x27ab6,0x2222c)
    else:
        w(r5,ra)
        w(r7,length)
        w(r8,ka)
        w(r9,dt)
        run(0x23fda,0x2222c)
    assert r(r8)==dt
    args=[read32(r(sp)+0x14),read32(r(sp)+0x1238)]
    result=dict(path='temporary' if fast else 'normal',parsed_dt_offset=parsed-source,
                arguments=[hex(x) for x in args],tree='prepared' if tree else 'empty',command=command.decode())
    # Skip hardware-specific device-tree fixups. Execute LK's /memory and / lookup.
    if tree:
        if fast:
            m.mem_write(dt,tree)
            m.mem_write(dt+4,struct.pack('>I',0x80000))
        run(0x22394,0x223a6)
    else:
        run(0x22394,0x22808)
        run(0x22808,0x22810)
        result['error']=bytes(m.mem_read(r(r1),60)).split(b'\0')[0].decode().strip()
        assert 'root node search failed' in result['error']
        return result
    # Use the original /chosen setters. Observe the actual four-byte property values.
    props={}
    def capture(cpu,addr,size,ctx):
        name=bytes(m.mem_read(r(r2),32)).split(b'\0')[0].decode()
        assert read32(r(sp))==4
        props[name]=int.from_bytes(m.mem_read(r(r3),4),'big')
    m.hook_add(uc.UC_HOOK_CODE,capture,begin=base+0x362ec,end=base+0x362ec)
    run(0x22718,0x227aa)
    assert r(r0)==0
    pair=(props['linux,initrd-start'],props['linux,initrd-end'])
    assert pair==(args[0],sum(args))
    result['chosen']=[hex(x) for x in pair]
    return result


def lk_inflate(lk, img, expected):
    # Test the original LK gzip routine with a simple per-run heap.
    m=uc.Uc(uc.UC_ARCH_ARM,uc.UC_MODE_THUMB)
    base=0x48000000-512
    stack=0x483e0000
    src=0x48b00800
    dest=word(img,12)
    m.mem_map(0x48000000,0x400000)
    m.mem_write(0x48000000,lk[512:])
    m.mem_map(0x48b00000,0x1000000)
    m.mem_write(src,img[2048:2048+word(img,8)])
    m.mem_map(dest,0x2000000)
    m.mem_write(stack,struct.pack('<I',word(img,8)))
    m.reg_write(arm.UC_ARM_REG_SP,stack)
    m.reg_write(arm.UC_ARM_REG_R0,src)
    m.reg_write(arm.UC_ARM_REG_R1,stack)
    m.reg_write(arm.UC_ARM_REG_R2,dest)
    m.reg_write(arm.UC_ARM_REG_R3,0x7800000)
    m.reg_write(arm.UC_ARM_REG_LR,(base+0x24abc)|1)
    heap=0x48200000
    def heap_call(cpu,addr,size,ctx):
        nonlocal heap
        if addr==base+0x340ac:
            n=m.reg_read(arm.UC_ARM_REG_R0)
            m.reg_write(arm.UC_ARM_REG_R0,heap)
            heap+=(n+15)&~15
            assert heap<0x48300000
        m.reg_write(arm.UC_ARM_REG_PC,m.reg_read(arm.UC_ARM_REG_LR))
    for off in (0x340ac,0x341e0):
        m.hook_add(uc.UC_HOOK_CODE,heap_call,begin=base+off,end=base+off)
    m.emu_start((base+0x249f4)|1,base+0x24abc,timeout=30000000)
    assert m.reg_read(arm.UC_ARM_REG_PC)==base+0x24abc
    assert m.reg_read(arm.UC_ARM_REG_R0)==0
    assert word(m.mem_read(stack,4),0)==len(expected)
    assert bytes(m.mem_read(dest,len(expected)))==expected
    return verify.digest(expected)


def check_candidate(img, old, base, key):
    # Only the appended command may change. Pin original contents before
    # comparing the rest of the image with the fixed-format v2 verifier.
    assert verify.digest(old)==OLD
    assert img[:64]==old[:64] and img[576:]==old[576:]
    cmd=img[64:576]
    expected=b'bootopt=64S3,32N2,64N2 buildvariant=user initrd=0x51b00000,0x373557'
    assert cmd==expected.ljust(512,b'\0')
    assert cmd.count(b'initrd=')==1 and not any(img[608:1632])
    reference=base[:64]+cmd+base[576:]
    return verify.inspect(img,reference,key)


def main(work, dest):
    lab=work.parent
    root=lab.parent
    assert dest.resolve().parent==work.resolve() and not dest.exists()
    lk=pinned(work/'lk.img',LK)
    folder=lab/'Kuroneko-critic-20261217/WinUSB'
    tree=pinned(folder/'verified-merged.dtb',MERGED)
    overlay=pinned(lab/'stock-overlay-0.dtbo','371f5fdfb05eb0bee2c05f1fe9e9a574475ff1d26a9f6f749cfe3dcebf1e9dd2')
    rec=root/'angelican-recovery-20261217'
    base=pinned(rec/'boot.img',MAGISK)
    factory=pinned(root/'Firmware/stock-QCSRUXM/boot.img',FACTORY)
    old=pinned(lab/'BootTest-20261218/images/boot.img',OLD)
    top=pinned(rec/'vbmeta.img','1f08c0020eb573ee63976723c1f5c10669b4f68b23aa0ce1788bd87809e442a4')
    _,rows=verify.metadata(top[:3840])
    key=rows[3][1][80:600]
    _,original,_=verify.inspect(base,base,key)
    new=candidate(old)
    info,items,kernel=check_candidate(new,old,base,key)
    info['entries']=verify.check_files(items,original,folder,'disabled')
    info['modules']=verify.modules(items['overlay.d/sbin/linda-early'][3],folder,kernel)
    assert info['kernel_sha256']=='93d42ebd42092023ad17dd30e8a86fb552fc8ac21a53606d2ac6ac156e7ae0e9'
    assert not info['boot_descriptor']['matches']
    out=dict(status='BLOCKED: LK temporary boot does not guarantee a prepared FDT. Offline only.',
             lk_sha256=LK,previous=OLD,tree=MERGED,unicorn=uc.__version__,image=info,cases={})
    out['lk_inflate_sha256']=lk_inflate(lk,new,kernel)
    print(out['status'])
    print('LK gzip output matches ARM64 Image:',out['lk_inflate_sha256'])
    for label,img in [('factory',factory),('Magisk',base),('first',old),('candidate',new)]:
        correct=(word(img,20),word(img,20)+word(img,16))
        normal=handoff(lk,img,tree,False,overlay)
        empty=handoff(lk,img,None,True)
        prepared=handoff(lk,img,tree,True)
        assert normal['chosen']==list(map(hex,correct))
        assert prepared['chosen']==['0x1a6d','0x51b01a6d']
        assert 'error' in empty
        record=dict(sha256=verify.digest(img),normal=normal,temporary_empty=empty,
                    temporary_prepared=prepared)
        print(label,'normal',normal['chosen'],'temporary',prepared['chosen'],'empty:',empty['error'])
        if label in ('first','candidate'):
            reported=tuple(int(x,16) for x in prepared['chosen'])
            params=kernel_param(kernel,prepared['command'].encode(),reported)
            assert (params==correct)==(label=='candidate')
            record['conditional_initrd_from_kernel']=list(map(hex,params))
            print('If Linux receives the command line:',record['conditional_initrd_from_kernel'])
        out['cases'][label]=record
    rejects=[]
    for name,i in [('kernel',2048),('USB gate / ramdisk',info['ramdisk_start']+20),
                   ('tags address',32),('ramdisk address',20),('ramdisk size',16),
                   ('DTB',info['dt_start']+64),('AVB',info['avb_offset']+288),
                   ('initrd size',new.index(b'373557')),('initrd address',new.index(b'51b00000')),
                   ('boot ID',576),('footer',len(new)-64),('extra cmdline',608)]:
        bad=bytearray(new)
        bad[i]^=1
        verify.reject(name,lambda:check_candidate(bad,old,base,key),rejects)
    verify.reject('original',lambda:check_candidate(old,old,base,key),rejects)
    verify.reject('short',lambda:check_candidate(new[:-1],old,base,key),rejects)
    out['rejected']=rejects
    print(len(rejects),'negative checks, all rejected')
    dest.mkdir()
    with (dest/'boot.img').open('xb') as f:
        f.write(new)
    assert (dest/'boot.img').read_bytes()==new
    with (dest/'manifest.json').open('x') as f:
        json.dump(out,f,indent=2,sort_keys=True)
    print('OFFLINE ONLY',info['sha256'],len(new))


if __name__=='__main__':
    main(*map(Path,sys.argv[1:]))
