"""Small release regression checks; isolated runtime and fake Docker, no media writes."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent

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
                              'case "$*" in *check_bridge.py*) test "${FAIL_CHECK:-0}" != 1;; '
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
            original = (plugin / 'plugin.toml').read_bytes()
            (plugin / 'plugin.toml').write_bytes(original + b'\n# old version\n')
            before = (plugin / 'plugin.toml').read_bytes()
            failed = subprocess.run(command, env=dict(env, FAIL_CHECK='1'), capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), before)
            failed = subprocess.run(command, env=dict(env, FAIL_RESTART='1'), capture_output=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), before)
            self.assertEqual(config.read_text(), '{"synthetic":"private-preserved"}')
            result = subprocess.run(command, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((plugin / 'plugin.toml').read_bytes(), original)
            self.assertIn('AB_PLUGIN_UPDATED', result.stdout)

if __name__ == '__main__':
    unittest.main()
