import importlib.util
import json
import pathlib
import types
import unittest

path = pathlib.Path(__file__).resolve().parents[2] / "deploy/backup/collector.py"
spec = importlib.util.spec_from_file_location("collector", path)
collector = importlib.util.module_from_spec(spec)
spec.loader.exec_module(collector)


def mount(filesystem="btrfs"):
    return json.dumps({"filesystems": [
        {"target": "/", "fstype": filesystem, "fsroot": "/@", "uuid": "fixture-root",
         "options": "rw,relatime,subvolid=256,subvol=/@"},
        {"target": "/boot", "fstype": "vfat", "fsroot": "/"},
    ]})


def free(_):
    return types.SimpleNamespace(f_frsize=4096, f_bavail=1000)


class CollectorTest(unittest.TestCase):
    def test_unsupported_root_only_uses_mount(self):
        def run(*args):
            self.assertEqual(args[0], "/usr/bin/findmnt")
            return mount("ext4")

        report = collector.collect(run, free)
        self.assertEqual(report["status"], "unsupported")
        self.assertEqual(report["root"]["filesystem"], "ext4")
        self.assertIsNone(report["snapshot_count"])

    def test_btrfs_without_snapper(self):
        def run(*args):
            if args[0] == "/usr/bin/findmnt":
                return mount()
            raise FileNotFoundError

        report = collector.collect(run, free)
        self.assertEqual(report["status"], "not_configured")
        self.assertEqual(report["root"]["subvolume_id"], 256)

    def test_rejects_ambiguous_root_configuration(self):
        def run(*args):
            if args[0] == "/usr/bin/findmnt":
                return mount()
            if args[0] == "/usr/bin/btrfs":
                return ""
            self.assertIn("list-configs", args)
            return "config,subvolume\none,/\ntwo,/\n"

        self.assertEqual(collector.collect(run, free)["status"], "failed")

    def test_root_inventory_excludes_live_entry_and_marks_real_failures(self):
        def run(*args):
            if args[0] == "/usr/bin/findmnt":
                return mount()
            if args[0] == "/usr/bin/btrfs":
                return "\n".join((
                    "ID 257 gen 30 top level 256 path @/var/lib/containers",
                    "ID 258 gen 31 top level 256 path @/.snapshots",
                    "ID 259 gen 32 top level 258 path @/.snapshots/1/snapshot",
                ))
            if "list-configs" in args:
                return "config,subvolume\nroot,/\nhome,/home\n"
            if "get-config" in args:
                return ("key,value\nSUBVOLUME,/\nFSTYPE,btrfs\nTIMELINE_CREATE,yes\n"
                        "NUMBER_CLEANUP,yes\nTIMELINE_CLEANUP,yes\nPRIVATE_SETTING,omitted\n")
            if args[-1] == "list":
                return (
                    "config,subvolume,number,default,active,type,pre-number,date,user,used-space,cleanup,description,userdata\n"
                    "root,/,0,no,no,single,,,root,,,current,\n"
                    "root,/,1,no,no,single,,2026-01-01 12:03:00,root,4096,timeline,scheduled,\n"
                    'root,/,2,no,no,single,,2026-01-01 13:42:00,root,8192,number,"Spaces, quotes",important=yes\n'
                    "root,/,3,no,no,single,,2026-01-02 19:11:00,root,1024,,keep,\n"
                    "root,/,4,no,no,pre,,2026-01-03 08:00:00,root,1024,number,before,nexora=update\n"
                    "root,/,5,no,no,post,4,2026-01-03 08:10:00,root,1024,number,after,nexora=update\n"
                )
            if args[-1].endswith(".timer"):
                return "LoadState=loaded\nActiveState=active\nNextElapseUSecRealtime=Sat 2026-01-03 09:00:00 UTC\n"
            if args[-1] == "snapper-cleanup.service":
                return "LoadState=loaded\nActiveState=failed\nResult=exit-code\n"
            return "LoadState=loaded\nActiveState=inactive\nResult=success\n"

        report = collector.collect(run, free)
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["cleanup_service"], "failed")
        self.assertEqual(report["snapshot_count"], 5)
        self.assertEqual([row["classification"] for row in report["snapshots"]],
                         ["post_update", "pre_update", "permanent", "important", "automatic"])
        self.assertEqual(report["snapshots"][0]["pre_id"], 4)
        self.assertEqual(report["snapshots"][3]["description"], "Spaces, quotes")
        self.assertEqual(report["exclusive_bytes"], 15360)
        self.assertEqual([row["mount_point"] for row in report["coverage"]],
                         ["/boot", "/var/lib/containers"])
        self.assertNotIn("PRIVATE_SETTING", report["settings"])
        self.assertIsNotNone(report["next_snapshot_ms"])
        self.assertIsNone(report["last_attempt_ms"])

    def test_cron_and_unknown_timer_state_are_not_reported_as_disabled(self):
        settings = {"TIMELINE_CREATE": "yes"}
        self.assertIsNone(collector.effective_schedule(settings, ("TIMELINE_CREATE",), {}))
        self.assertIsNone(collector.effective_schedule(settings, ("TIMELINE_CREATE",), {"ActiveState": "inactive"}))
        self.assertFalse(collector.effective_schedule({"TIMELINE_CREATE": "no"}, ("TIMELINE_CREATE",), {}))


if __name__ == "__main__":
    unittest.main()
