"""Small release regression checks; isolated runtime and fake Docker, no media writes."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent
FILES = ('medianexus_bridge.py', 'subscription_routes.py', 'plugin.toml')

class ReleaseChecks(unittest.TestCase):
    def test_installer_success_and_failed_check_preserve_runtime(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get('PI_SCRATCH_DIR')) as temporary:
            base = Path(temporary)
            source = base / 'repo' / 'integrations' / 'autobangumi'
            shutil.copytree(ROOT, source, ignore=shutil.ignore_patterns('__pycache__'))
            repo = base / 'repo'
            def git(*args):
                return subprocess.check_output(['git', '-C', str(repo), *args], text=True).strip()
            git('init', '-b', 'main')
            git('add', '.')
            git('-c', 'user.name=Release Test', '-c', 'user.email=test@example.invalid', 'commit', '-qm', 'fixture')
            sha = git('rev-parse', 'HEAD')
            runtime = base / 'runtime'
            plugin = runtime / 'config' / 'plugins' / 'local' / 'medianexus-bridge'
            plugin.parent.mkdir(parents=True)
            shutil.copytree(source / 'plugin' / 'medianexus-bridge', plugin)
            config = runtime / 'config' / 'config.json'
            config.write_text('{"synthetic":"private-preserved"}')
            binaries = base / 'bin'
            binaries.mkdir()
            docker = binaries / 'docker'
            docker.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$DOCKER_CALLS"\n'
                              'case "$*" in *check_subscription_routes.py*) test "${FAIL_ROUTES:-0}" != 1;; '
                              '*check_bridge.py*) test "${FAIL_CHECK:-0}" != 1;; '
                              '*restart*) test "${FAIL_RESTART:-0}" != 1;; esac\n')
            docker.chmod(0o755)
            calls = base / 'calls'
            env = dict(os.environ, PATH=str(binaries) + os.pathsep + os.environ['PATH'], DOCKER_CALLS=str(calls))
            command = ['bash', str(source / 'install.sh'), str(runtime), sha]
            result = subprocess.run(command, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('AB_PLUGIN_UNCHANGED', result.stdout)
            self.assertNotIn('restart', calls.read_text())
            evidence = runtime / 'config' / 'plugins' / 'medianexus-source.json'
            self.assertEqual(json.loads(evidence.read_text())['commit'], sha)
            self.assertEqual(set(json.loads(evidence.read_text())['files']), set(FILES))
            self.assertIn('check_subscription_routes.py', calls.read_text())
            checked = subprocess.run(command + ['--check-only'], env=env, capture_output=True)
            self.assertEqual(checked.returncode, 0)
            self.assertNotIn('restart', calls.read_text())
            routes_failed = subprocess.run(command + ['--check-only'], env=dict(env, FAIL_ROUTES='1'), capture_output=True)
            self.assertNotEqual(routes_failed.returncode, 0)
            self.assertNotIn('restart', calls.read_text())
            original = (plugin / 'plugin.toml').read_bytes()
            (plugin / 'plugin.toml').write_bytes(original + b'\n# old version\n')
            before = (plugin / 'plugin.toml').read_bytes()
            # Model upgrading from 0.1, where the third source file did not exist.
            (plugin / 'subscription_routes.py').unlink()
            before_files = {name: (plugin / name).read_bytes() if (plugin / name).exists() else None for name in FILES}
            failed = subprocess.run(command, env=dict(env, FAIL_CHECK='1'), capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), before)
            routes_failed = subprocess.run(command, env=dict(env, FAIL_ROUTES='1'), capture_output=True)
            self.assertNotEqual(routes_failed.returncode, 0)
            self.assertEqual({name: (plugin / name).read_bytes() if (plugin / name).exists() else None for name in FILES}, before_files)
            failed = subprocess.run(command, env=dict(env, FAIL_RESTART='1'), capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), before)
            self.assertEqual({name: (plugin / name).read_bytes() if (plugin / name).exists() else None for name in FILES}, before_files)
            self.assertEqual(config.read_text(), '{"synthetic":"private-preserved"}')
            result = subprocess.run(command, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), original)
            self.assertIn('AB_PLUGIN_UPDATED', result.stdout)
            for name in FILES:
                self.assertEqual((plugin / name).read_bytes(), (source / 'plugin' / 'medianexus-bridge' / name).read_bytes())

if __name__ == '__main__':
    unittest.main()
