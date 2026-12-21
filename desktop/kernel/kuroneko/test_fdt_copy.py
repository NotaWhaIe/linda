"""Offline ARM64 FDT isolation test. Uses an Image and its linked System.map."""
import zlib
import struct
from pathlib import Path
import sys
import capstone
import unicorn as uc
from unicorn import arm64_const as arm

if not __debug__:
    raise RuntimeError("Run without -O")

B = 0x10000000
TREE = 0x47880000
HEAP = 0x60000000
STOP = HEAP + 0xff0000
TMP = HEAP + 0xe00000
X = arm.UC_ARM64_REG_X0
PC = arm.UC_ARM64_REG_PC
LR = arm.UC_ARM64_REG_LR
LIMIT = 0x80000


def read64(m, a):
    return int.from_bytes(m.mem_read(a, 8), "little")


def cstr(m, a):
    return bytes(m.mem_read(a, 256)).split(b"\0", 1)[0]


class Kernel:
    def __init__(self, image, mapping):
        entries = [line.split() for line in mapping.read_text().splitlines()]
        self.symbols = syms = {name:int(value, 16) for value, _, name in entries}
        self.link = syms["_text"]
        self.image = image
        assert image[56:60] == b"ARM\x64"
        assert syms["_end"] - self.link == struct.unpack_from("<Q",image,16)[0]
        self.m = m = uc.Uc(uc.UC_ARCH_ARM64, uc.UC_MODE_ARM)
        m.mem_map(B, 0x4000000)
        m.mem_map(TREE, 0x200000)
        m.mem_map(HEAP, 0x1000000)
        # Apply the same relative relocations to a synthetic virtual address.
        data = bytearray(image)
        offset, length = syms["__rela_offset"]-struct.unpack_from("<Q",image,8)[0], syms["__rela_size"]
        assert offset + length <= len(data)
        for loc, kind, addend in struct.iter_unpack("<QQQ",image[offset:offset+length]):
            if (kind & 0xffffffff) == 1027:
                struct.pack_into("<Q",data,loc-self.link,(B+addend-self.link)%(1<<64))
        m.mem_write(B,bytes(data))
        self.top = HEAP
        self.log = []
        def stub(cpu, address, size, context):
            if address == self.at("early_init_dt_alloc_memory_arch"):
                length, align = cpu.reg_read(X), cpu.reg_read(X+1)
                result = (self.top+align-1) & -align
                self.top = result + length
                assert self.top < TMP
            else:
                result = 0
                if address == self.at("printk"):
                    self.log.append(cstr(m,cpu.reg_read(X)))
            cpu.reg_write(X,result)
            cpu.reg_write(PC,cpu.reg_read(LR))
        for name in ("early_init_dt_alloc_memory_arch","printk","_raw_spin_lock_irqsave","_raw_spin_unlock_irqrestore"):
            self.hook(name,stub)

    def at(self, name):
        return B+self.symbols[name]-self.link

    def hook(self,name,fn):
        addr = self.at(name)
        return self.m.hook_add(uc.UC_HOOK_CODE,fn,begin=addr,end=addr)

    def call(self,name,*args):
        m=self.m
        for i in range(8):
            m.reg_write(X+i, args[i] if i<len(args) else 0)
        m.reg_write(arm.UC_ARM64_REG_SP,STOP-0x1000)
        m.reg_write(LR,STOP)
        try:
            m.emu_start(self.at(name),STOP,count=100000000,timeout=20000000)
            assert m.reg_read(PC)==STOP
        except Exception:
            for reg in (PC,LR):
                addr=m.reg_read(reg)
                closest=max((self.at(k),k) for k in self.symbols if self.at(k)<=addr)
                print(name,hex(addr),closest[1],hex(addr-closest[0]))
            raise
        return m.reg_read(X)

    def build_tree(self, source, copy):
        m=self.m
        m.mem_write(TREE,source)
        active=self.setup_entry() if copy else TREE
        assert active==(self.at("linda_fdt_storage") if copy else TREE)
        assert self.call("early_init_dt_verify",active)==1
        assert read64(m,self.at("initial_boot_params"))==active
        assert self.call("__unflatten_device_tree",active,0,self.at("of_root"),
                         self.at("early_init_dt_alloc_memory_arch"),0)==HEAP
        return active

    def inspect(self,active,size):
        m=self.m
        nodes={}
        fields={}
        links=0
        def walk(a):
            nonlocal links
            while a:
                assert HEAP<=a<self.top and a not in nodes.values()
                path=cstr(m,read64(m,a+24)).decode()
                assert path not in nodes
                nodes[path]=a
                data=fields[path]={}
                prop=read64(m,a+0x30)
                while prop:
                    assert HEAP<=prop<self.top
                    name_at=read64(m,prop)
                    name=cstr(m,name_at)
                    length=read64(m,prop+8)&0xffffffff
                    value_at=read64(m,prop+16)
                    assert length<=LIMIT
                    assert name not in data
                    if active<=name_at<active+size:
                        assert active<=value_at<=active+size-length
                        links+=1
                    else:
                        assert name==b"name" and HEAP<=value_at<self.top
                    data[name]=bytes(m.mem_read(value_at,length))
                    prop=read64(m,prop+24)
                walk(read64(m,a+0x48))
                a=read64(m,a+0x50)
        walk(read64(m,self.at("of_root")))
        assert links>3000 and len(nodes)>300
        m.mem_write(TMP,b"mediatek,mt6765-toprgu\0")
        assert self.call("__of_device_is_compatible",nodes["/toprgu@10007000"],TMP,0,0)>0
        return fields,links

    def setup_entry(self):
        # Enter just after fixmap_remap_fdt() returned its virtual address.
        # Execute the linked setup_arch code until it invokes the first DT scan.
        a=self.at("setup_arch")
        md=capstone.Cs(capstone.CS_ARCH_ARM64,capstone.CS_MODE_ARM)
        branches={int(i.op_str[1:],0):i.address for i in
                  md.disasm(bytes(self.m.mem_read(a,0x600)),a) if i.mnemonic=="bl"}
        remap=branches[self.at("fixmap_remap_fdt")]
        copy=branches[self.at("linda_copy_fdt")]
        scan=branches[self.at("early_init_dt_scan")]
        unfold=branches[self.at("unflatten_device_tree")]
        assert remap<copy<scan<branches[self.at("arm64_memblock_init")]<unfold
        self.m.reg_write(arm.UC_ARM64_REG_SP,STOP-0x1000)
        self.m.reg_write(X,TREE)
        self.m.emu_start(remap+4,self.at("early_init_dt_scan"),count=4000000)
        assert self.m.reg_read(PC)==self.at("early_init_dt_scan")
        return self.m.reg_read(X)

    def edge_cases(self,valid):
        target=self.at("linda_fdt_storage")
        assert self.at("__start_rodata")<=self.at("__start_data_ro_after_init")<=target
        assert target+LIMIT<=self.at("__end_data_ro_after_init")<=self.at("__init_begin")
        assert not target%64
        m=self.m
        sentinel=b"\xa5"*LIMIT
        m.mem_write(target,sentinel)
        assert self.call("linda_copy_fdt",0)==0
        for offset,number,expected in [(0,0,0),(4,39,0),(20,0,0),(4,LIMIT+1,TREE)]:
            data=bytearray(valid.ljust(LIMIT+1,b"\0"))
            struct.pack_into(">I",data,offset,number)
            m.mem_write(TREE,bytes(data))
            assert self.call("linda_copy_fdt",TREE)==expected
            assert bytes(m.mem_read(target,LIMIT))==sentinel
            assert bytes(m.mem_read(TREE,len(data)))==bytes(data)
        assert any(b"oversized tree" in v for v in self.log)
        data=bytearray(valid.ljust(LIMIT,b"\x5a"))
        struct.pack_into(">I",data,4,LIMIT)
        m.mem_write(TREE,bytes(data))
        assert self.call("linda_copy_fdt",TREE)==target
        assert bytes(m.mem_read(target,LIMIT))==data
        print("PASS null, magic, size, version, oversized fallback and exact 512 KiB")

    def isolate(self,old,clean):
        m=self.m
        target=self.at("linda_fdt_storage")
        m.mem_write(target,b"\x99"*LIMIT)
        n=struct.unpack_from(">I",old,4)[0]
        assert 40<=n<=LIMIT and n<=len(old) and len(clean)<=LIMIT
        active=self.build_tree(old,True)
        assert bytes(m.mem_read(TREE,len(old)))==old
        assert bytes(m.mem_read(active,LIMIT))==old[:n]+b"\x99"*(LIMIT-n)
        before=self.inspect(active,n)
        # Reuse of the old bytes is a test stimulus only, never part of the kernel.
        m.mem_write(TREE,clean.ljust(LIMIT,b"\0"))
        assert bytes(m.mem_read(active,n))==old[:n]
        assert self.inspect(active,n)==before
        assert read64(m,self.at("initial_boot_params"))==active
        print("PASS setup_arch, early_init_dt_verify, __unflatten_device_tree, toprgu")
        print("unchanged",len(before[0]),"nodes and",before[1],"FDT-backed properties")
        return before[0]


def test(image,mapping,old,clean):
    data=image if isinstance(image,bytes) else image.read_bytes()
    assert data[:8]==b"ANDROID!"
    size,_,length,ram=struct.unpack_from("<4I",data,8)
    page=struct.unpack_from("<I",data,36)[0]
    arm64=zlib.decompress(data[page:page+size],31)
    k=Kernel(arm64,mapping)
    k.edge_cases(old)
    fields=k.isolate(old,clean)
    assert fields["/reserved-memory/mblock-18-ccci"][b"reg"]==struct.pack(">QQ",0x7c000000,0x1600000)
    # This is the ordinary LK handoff. No command-line override is added.
    assert b"initrd=" not in data[64:576]
    assert ram==0x51b00000 and length>0
    print("PASS original CCCI interval retained in the private DT")


if __name__=="__main__":
    image,mapping,old,clean=map(Path,sys.argv[1:])
    test(image,mapping,old.read_bytes(),clean.read_bytes())
