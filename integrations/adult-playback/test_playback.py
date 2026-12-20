import unittest
import tempfile
import subprocess
from unittest.mock import patch
import playback as p


def mounts(role):
    point = {"host": p.HOST, "java": p.JAVA, "emby": p.MEDIA, "smart": p.MEDIA}[role]
    mode = "rw" if role == "java" else "ro"
    return [f"21 1 8:1 / {p.CLOUD} {mode},relatime master:2 - ext4 disk rw",
            f"22 21 0:99 / {point} ro,nosuid - fuse.rclone {p.DEVICE} ro"]


class Mapping(unittest.TestCase):
    def test_original_paths_and_separate_java_read_mount(self):
        services = p.override(p.ROLES)["services"]
        for role in p.ROLES:
            volume, = services[role]["volumes"]
            self.assertEqual(volume["source"], str(p.HOST))
            self.assertEqual(volume["target"], str(p.JAVA if role == "java" else p.MEDIA))
            self.assertTrue(volume["read_only"])
            self.assertFalse(volume["bind"]["create_host_path"])
            self.assertEqual(p.inspect_mounts(mounts(role), role), "0:99")
        self.assertEqual(services["java"]["environment"]["MEDIANEXUS_SMARTSTRM_SYNC_CRON"], "-")
        self.assertEqual(p.inspect_mounts(mounts("host"), "host"), "0:99")

    def test_cd2_target_must_exist_before_submount_without_creating_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = p.Path(tmp)
            target = root / p.MEDIA.relative_to("/")
            def probe(command, **options):
                self.assertEqual(command[:4], ["timeout", "5", "test", "-d"])
                self.assertEqual(command[4], str(target))
                if not target.is_dir():
                    raise subprocess.CalledProcessError(1, command)
            with patch.object(p.subprocess, "run", side_effect=probe):
                with self.assertRaises(subprocess.CalledProcessError):
                    p.require_cd2_target(root)
                self.assertFalse(target.exists())
                target.parent.mkdir(parents=True)
                target.symlink_to(root)
                with self.assertRaises(ValueError):
                    p.require_cd2_target(root)
                target.unlink()
                target.mkdir()
                p.require_cd2_target(root)

    def test_rejects_missing_wrong_or_stacked_mount_and_java_write_overlay(self):
        parent, child = mounts("java")
        for rows in ([parent], [parent, child.replace("ro,", "rw,")], [parent, child, child],
                     [parent, child.replace("fuse.rclone", "ext4")], [parent, child.replace(p.DEVICE, "wrong")],
                     [parent, child, mounts("smart")[1]], [parent.replace("rw,", "ro,"), child],
                     [parent, child, child.replace(str(p.JAVA), str(p.JAVA / "Other"))]):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                p.inspect_mounts(rows, "java")


if __name__ == "__main__":
    unittest.main()
