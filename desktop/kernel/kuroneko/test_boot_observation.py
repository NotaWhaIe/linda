"""Offline regression fixtures. These values never describe a live phone."""
from copy import deepcopy
import unittest
from check_boot_observation import assess, REQUIRED, STAGES


class Gate(unittest.TestCase):
    def setUp(self):
        names = sorted(REQUIRED | {"met"})
        files = {k: f"{i+1:064x}" for i, k in enumerate(names)}
        notes = {k: f"{i+10:064x}" for i, k in enumerate(names)}
        self.manifest = {"sha256": "a"*64, "modules": {k: {"sha256": v} for k, v in files.items()}}
        self.table = [{"module": k, "new_note_sha256": v} for k, v in notes.items()]
        view = dict(files=files, fs="tmpfs", label="u:object_r:vendor_file:s0",
                    flags=["ro", "nosuid", "nodev", "noexec"], dev=7, ino=1)
        self.obs = dict(boot_sha256="a"*64, early_rc=0, other_partitions_match=True,
                        enforcing=True, magisk=True, stage_absent=True, boot_completed=True,
                        logs_complete=True, wlan0=True, wifi_traffic=True, bluetooth=True, gps=True,
                        nfc=True, adb=True, acc=True, jarvis=True, linda=True, stable_power=True,
                        no_restart=True, adb_s=30, completed_s=45, radio_s=55, vendor_init_pids=[2, 3],
                        loaded=sorted(REQUIRED), notes=notes, views={p: deepcopy(view) for p in ["1", "2", "3"]})
        self.obs["vendor.connsys.driver.ready"] = "yes"

    def check(self, obs, log="synthetic WMT initialization succeeded"):
        return assess(obs, self.manifest, self.table, log)

    def test_complete(self):
        self.assertFalse(self.check(self.obs))
        self.obs["loaded"].append("met")
        self.assertFalse(self.check(self.obs))

    def test_missing(self):
        for key in self.obs:
            sample = deepcopy(self.obs)
            del sample[key]
            self.assertTrue(self.check(sample), key)

    def test_failures(self):
        for key, value in [("early_rc", rc) for rc in STAGES] + [
                ("adb_s", 91), ("completed_s", 151), ("radio_s", 181),
                ("enforcing", False), ("boot_sha256", "0"*64), ("wifi_traffic", False)]:
            self.assertTrue(self.check(dict(self.obs, **{key: value})), key)
        for log in ["", "do kernel module init failed: -1", "do WMT-DETECT module cleanup failed",
                    "wmt: disagrees about version of symbol module_layout", "Kernel panic"]:
            self.assertTrue(self.check(self.obs, log), log)

    def test_false_success(self):
        self.obs["views"]["2"]["ino"] = 2
        self.assertTrue(self.check(self.obs))
        self.obs["views"]["2"]["ino"] = 1
        self.obs["notes"]["wmt_drv"] = "0"*64
        self.assertTrue(self.check(self.obs))


if __name__ == "__main__":
    unittest.main()
