"""Package and check one local DT-copy build. Only offline, with USB IDs disabled."""
import json
from pathlib import Path
import sys
import build_boot as pack
import verify_boot as verify
import ram_boot as ram
import test_fdt_copy as fdt

if not __debug__:
    raise RuntimeError("Run without -O")


def assemble(work, output):
    lab = work.parent
    inputs = work / "inputs"
    rec = lab.parent / "angelican-recovery-20261217"
    base = pack.pinned(rec / "boot.img", pack.BASE)
    top = pack.pinned(rec / "vbmeta.img", "1f08c0020eb573ee63976723c1f5c10669b4f68b23aa0ce1788bd87809e442a4")
    lk = pack.pinned(lab / "BootRAM-20261218/lk.img", ram.LK)
    merged = pack.pinned(inputs / "verified-merged.dtb", ram.MERGED)
    overlay = pack.pinned(lab / "stock-overlay-0.dtbo", "371f5fdfb05eb0bee2c05f1fe9e9a574475ff1d26a9f6f749cfe3dcebf1e9dd2")
    old = pack.pinned(work / "model-normal.dtb", "561b6b945a48d62cded106967324af15b339adf99d0ebc899d069cd478ecc7d0")
    kernel = (inputs / "Image.gz-dtb.lab").read_bytes()
    extra = pack.fragment(inputs, "disabled", kernel_hash=pack.sha(kernel))
    image = pack.build(base, kernel, extra)

    _, rows = verify.metadata(top[:3840])
    key = rows[3][1][80:600]
    _, original, _ = verify.inspect(base, base, key)
    info, items, arm = verify.inspect(image, base, key)
    assert info["kernel_sha256"] == pack.sha(kernel)
    assert not info["boot_descriptor"]["matches"]
    assert (inputs / "kernel.config").read_bytes() == (
        lab / "Kuroneko-critic-20261217/WinUSB/kernel.config").read_bytes()
    info["entries"] = verify.check_files(items, original, inputs, "disabled")
    info["modules"] = verify.modules(items["overlay.d/sbin/linda-early"][3], inputs, arm)
    print("boot v2 verified, Magisk preserved, USB IDs off, 8 modules, 924 version records")
    print("Stock AVB content digest does not match. Offline use only.")
    print("Linked ARM64 Image SHA256", info["image_sha256"])
    assert ram.lk_inflate(lk, image, arm) == info["image_sha256"]
    normal = ram.handoff(lk, image, merged, False, overlay)
    start = int.from_bytes(image[20:24], "little")
    assert normal["chosen"] == [hex(start), hex(start + info["ramdisk"])]
    info["normal_lk"] = normal
    print("Normal LK model: gzip, DTB + DTBO and initrd verified", normal["chosen"])
    fdt.test(image, inputs / "System.map", old, merged)

    # No image is emitted until the linked code and all input checks pass.
    assert output.resolve().parent == work.resolve() and not output.exists()
    output.mkdir()
    with (output / "boot.img").open("xb") as file:
        file.write(image)
    assert verify.digest((output / "boot.img").read_bytes()) == info["sha256"]
    info["status"] = "Offline only. No reboot writer. No device test. AVB digest mismatch."
    with (output / "manifest.json").open("x", encoding="utf-8") as file:
        json.dump(info, file, indent=2, sort_keys=True)
    print("boot.img", info["size"], "bytes", info["sha256"])


if __name__ == "__main__":
    assemble(*map(Path,sys.argv[1:]))
