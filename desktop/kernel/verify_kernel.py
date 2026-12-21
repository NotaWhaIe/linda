"""Offline checks for ARM64 objects. Never creates or loads a kernel module."""
from pathlib import Path
import re
import struct
from elftools.elf.elffile import ELFFile


def stock_exports(image):
    # This one arm64 Image has RELATIVE relocations for CRC, symbol and name.
    # Reject other layouts using the vendor module as an independent control.
    base = 0xffffff8008080000
    table = {}
    for match in re.finditer(struct.pack("<Q", 1027), image):
        i = match.start() - 8
        if i < 48 or i + 24 > len(image):
            continue
        _, t, crc, addr, u, _, d, _, n = struct.unpack_from("<9Q", image, i - 48)
        if t != 1027 or u != 1027 or d != addr + 8 or crc > 0xffffffff:
            continue
        if base <= n < base + len(image):
            name = image[n-base:n-base+128].split(b"\0")[0]
            if re.fullmatch(b"[a-zA-Z0-9_]+", name):
                table[name.decode()] = crc
    return table


def microphone(elf):
    symbols = elf.get_section_by_name(".symtab")
    def symbol(name):
        return symbols.get_symbol_by_name(name)[0]
    for speed in ("fs", "hs"):
        array = symbol(speed + "_audio_desc")
        section = elf.get_section(array["st_shndx"])
        relocs = elf.get_section_by_name(".rela" + section.name)
        entries = {}
        for rel in relocs.iter_relocations():
            index = rel["r_offset"] - array["st_value"]
            if 0 <= index < array["st_size"]:
                target = symbols.get_symbol(rel["r_info_sym"])
                data = elf.get_section(target["st_shndx"]).data()
                start = target["st_value"] + rel["r_addend"]
                entries[index] = data[start:start + data[start]]
        assert sorted(entries) == list(range(0, 96, 8)) and array["st_size"] == 104
        iad, ac, header, clock, mic, terminal, idle, active, stream, fmt, ep, cs = (
            entries[i] for i in sorted(entries))
        assert iad[1:7] == bytes([11, 0, 2, 1, 0, 32])
        assert ac[4:8] == bytes([0, 1, 1, 32])
        assert header[5] == 3
        assert int.from_bytes(header[6:8], "little") == sum(map(len, (header, clock, mic, terminal))) == 46
        assert mic[4:6] == b"\x01\x02" and mic[7] == terminal[8] == clock[3]
        assert terminal[4:6] == b"\x01\x01" and terminal[7] == mic[3] and stream[3] == terminal[3]
        assert idle[3:5] == bytes([0, 0]) and active[3:5] == bytes([1, 1])
        assert fmt[3] == 1 and ep[3] & 3 == 1 and ep[6] == (1 if speed == "fs" else 4)
        assert speed != "fs" or ep[2] & 128  # HS address assigned from FS at bind
        assert cs[1] == 37
        print(speed, "UAC2 microphone descriptor templates OK, bind values untested")


def verify():
    if not __debug__:
        raise RuntimeError("Run without -O")
    crcs = stock_exports(Path("stock.Image").read_bytes())
    with open("wlan.ko", "rb") as fd:
        vendor = ELFFile(fd).get_section_by_name("__versions").data()
    known = {n.split(b"\0")[0].decode(): c for c, n in struct.iter_unpack("<Q56s", vendor)}
    overlap = known.keys() & crcs.keys()
    assert len(overlap) > 200 and all(crcs[n] == known[n] for n in overlap)
    print("Vendor reference", len(overlap), "of", len(known), "matched, rest not identified")
    need, provided, local = set(), set(), {}
    names = "usb_f_uvc usb_f_uac2 videodev v4l2-common videobuf2-core videobuf2-memops videobuf2-v4l2 videobuf2-vmalloc frame_vector"
    objects = [Path("obj", name + ".o") for name in names.split()]
    for path in objects + [Path("libcomposite.o"), Path("udc.o")]:
        with path.open("rb") as fd:
            elf = ELFFile(fd)
            assert elf["e_machine"] == "EM_AARCH64"
            if path.stem == "usb_f_uac2":
                microphone(elf)
            for s in elf.get_section_by_name(".symtab").iter_symbols():
                if path in objects:
                    if s["st_shndx"] == "SHN_UNDEF" and s["st_info"]["bind"] == "STB_GLOBAL":
                        need.add(s.name)
                    if s.name.startswith("__ksymtab_"):
                        provided.add(s.name[10:])
                elif s.name.startswith("__crc_") and s["st_shndx"] == "SHN_ABS":
                    local[s.name[6:]] = s["st_value"]
    deps = (need - provided - {"__this_module"}) | {"module_layout"}
    missing = deps - crcs.keys()
    print("External names", len(deps), "missing", sorted(missing))
    usb = deps & local.keys() & crcs.keys()
    bad = [n for n in sorted(usb) if crcs[n] != local[n]]
    print("USB CRC checked", len(usb), "mismatch", len(bad))
    for n in bad:
        print(n, hex(crcs[n]), hex(local[n]))
    print("Unchecked CRCs", len(deps - usb), "No load approval.")
    return int(bool(missing or bad or not usb))


if __name__ == "__main__":
    raise SystemExit(verify())
