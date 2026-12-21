"""Run in the offline result directory with pyelftools. This does not load modules."""
from hashlib import sha256
from pathlib import Path
import gzip
import struct
import sys
from elftools.elf.elffile import ELFFile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_kernel import microphone

if not __debug__:
    raise RuntimeError("Run without -O")

names = set("bt_drv fmradio_drv fpsgo gps_drv met wlan_drv_gen4m wmt_chrdev_wifi wmt_drv".split())
release = "4.9.190-perf-lindalab"
stock_dtb = "d7248e0caa98ec3527206beb7d1753d3aeba1890dbd2ffc10a6e6847006d4731"
stock_overlay = "371f5fdfb05eb0bee2c05f1fe9e9a574475ff1d26a9f6f749cfe3dcebf1e9dd2"


def check_wlan(elf):
    # Reject the older build even when all of its imported CRCs match.
    required = {"qmAmsduAttackDetection", "qmDetectRxInvalidEAPOL",
                "nicIsActionFrameValid", "nicRxClearFrag"}
    tab = elf.get_section_by_name(".symtab")
    names = {s.name for s in tab.iter_symbols() if s["st_info"]["type"]=="STT_FUNC"
             and s["st_size"] and s["st_shndx"]!="SHN_UNDEF"}
    assert required <= names, required - names
    calls = []
    for sec in elf.iter_sections():
        if sec["sh_type"]=="SHT_RELA" and elf.get_section(sec["sh_info"])["sh_flags"] & 4:
            for rel in sec.iter_relocations():
                if rel["r_info_type"] in (282,283):
                    calls.append(tab.get_symbol(rel["r_info_sym"]).name)
    assert required <= set(calls) and calls.count("nicRxClearFrag") >= 3
    print("WLAN RX: linked checks and join/rekey/teardown calls verified")


def read_module(path):
    with path.open("rb") as fd:
        elf = ELFFile(fd)
        assert elf["e_machine"] == "EM_AARCH64"
        if path.stem == "wlan_drv_gen4m" and path.parent.name in ("modules", "compact"):
            check_wlan(elf)
        data = elf.get_section_by_name("__versions").data()
        info = elf.get_section_by_name(".modinfo").data().split(b"\0")
        requires = {n.split(b"\0")[0].decode(): v for v, n in struct.iter_unpack("<Q56s", data)}
        exports = {}
        for sym in elf.get_section_by_name(".symtab").iter_symbols():
            if sym.name.startswith("__crc_") and sym["st_shndx"] == "SHN_ABS":
                exports[sym.name[6:]] = sym["st_value"]
        vermagic = next(s[9:].decode() for s in info if s.startswith(b"vermagic="))
        deps = next(s[8:].decode() for s in info if s.startswith(b"depends="))
        return requires, exports, vermagic, set(filter(None, deps.split(",")))


def check_modules(folder, symbols, expected):
    modules = {p.stem: read_module(p) for p in Path(folder).glob("*.ko")}
    assert modules.keys() == names
    owners = {s: n for n, (_, exports, _, _) in modules.items() for s in exports}
    exports = dict(symbols)
    for _, provided, _, _ in modules.values():
        assert not exports.keys() & provided.keys()
        exports.update(provided)
    total = failures = 0
    for name, (deps, _, version, providers) in sorted(modules.items()):
        bad = sorted(n for n, crc in deps.items() if exports.get(n) != crc)
        print(folder, name, len(deps), "version records,", len(bad), "missing or different")
        total += len(deps)
        failures += len(bad)
        if expected:
            assert not bad and version.split()[0] == release
            assert "modversions" in version and "module_layout" in deps
            assert providers == {owners[s] for s in deps if s in owners}
        else:
            assert "module_layout" in bad
    print(folder, total, "records,", failures, "failed")


def verify():
    config = Path(".config").read_text().splitlines()
    for flag in ("ARM64 VIDEO_DEV VIDEO_V4L2 USB_F_UVC USB_F_UAC2 USB_F_FS "
                 "USB_CONFIGFS_F_UVC USB_CONFIGFS_F_UAC2 USB_CONFIGFS_F_FS "
                 "MODVERSIONS SECURITY_SELINUX DM_VERITY DEBUG_RODATA SEC_NFC_PRODUCT_N5 "
                 "CHARGER_BQ2560X TOUCHSCREEN_NT36XXX_HOSTDL_SPI").split():
        assert "CONFIG_" + flag + "=y" in config, flag
    assert "CONFIG_MODULE_FORCE_LOAD=y" not in config
    symbols = {line.split()[-1] for line in Path("System.map").read_text().splitlines()}
    required = set(("uvc_function_bind afunc_bind ffs_func_bind musb_gadget_enable "
                    "nt36525b_vdo_hdp_boe_xinli_lcm_drv HYNIX_HI1337_IIII_SensorInit "
                    "GC_GC5035_II_SensorInit OV_OV02B_V_SensorInit sec_nfc_i2c_probe "
                    "bq2560x_charger_probe nvt_ts_probe").split())
    assert required <= symbols, required - symbols
    image = gzip.decompress(Path("Image.gz").read_bytes())
    assert image[56:60] == b"ARM\x64" and ("Linux version " + release).encode() in image
    assert b"Redmi 9C NFC\0" in image and b"webCameraRedmi\0" not in image
    assert b"webMicrophoneRedmi\0" not in image
    # The linker can pool identical UVC and UAC2 string literals.
    with open("objects/usb_f_uac2.o", "rb") as obj:
        assert b"Redmi 9C NFC\0" in obj.read()
    with open("objects/usb_f_uvc.o", "rb") as obj:
        assert b"Redmi 9C NFC\0" in obj.read()
    dtb = Path("../stock.dtb").read_bytes()
    overlay = Path("../stock-overlay-0.dtbo").read_bytes()
    assert sha256(dtb).hexdigest() == stock_dtb and sha256(overlay).hexdigest() == stock_overlay
    assert Path("Image.gz-dtb.lab").read_bytes() == Path("Image.gz").read_bytes() + dtb
    print("ARM64 header, release, USB, ADB, cameras, panel, NFC, charger, touch and stock DT hashes OK")
    with open("objects/usb_f_uac2.o", "rb") as f:
        microphone(ELFFile(f))
    exports = {fields[1]: int(fields[0], 16) for fields in
               map(str.split, Path("Module.symvers").read_text().splitlines()) if fields[2] == "vmlinux"}
    check_modules("../vendor-modules", exports, False)
    check_modules("modules", exports, True)
    check_modules("compact", exports, True)
    print("Offline checks passed. Boot, USB enumeration and hardware not tested.")


if __name__ == "__main__":
    verify()
