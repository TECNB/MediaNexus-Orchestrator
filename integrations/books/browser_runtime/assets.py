import hashlib
import json
import urllib.request
from pathlib import Path


IMAGE = 'mcr.microsoft.com/playwright/python:v1.65.3-noble'
IMAGE_ID = 'sha256:480ed4660a817474a498c4d4f8cd58871a6d4354e57aa048d8ed53c3f2cc17f6'
PROFILE = 'seccomp_profile.json'
WHEELS = {
    'playwright': 'playwright-1.65.3-py3-none-manylinux_2_17_aarch64.manylinux2014_aarch64.whl',
    'greenlet': 'greenlet-3.2.4-cp312-cp312-manylinux2014_aarch64.manylinux_2_17_aarch64.whl',
}
SOURCES = {
    PROFILE: 'https://raw.githubusercontent.com/microsoft/playwright/main/utils/docker/seccomp_profile.json',
    WHEELS['playwright']: 'https://files.pythonhosted.org/packages/68/82/66829d7dd832368e02dba6345b3ee0efe5f8e1d00a9d74056dc256455fec/' + WHEELS['playwright'],
    WHEELS['greenlet']: 'https://files.pythonhosted.org/packages/46/e9/d2a80c99f19a153eff70bc451ab78615583b8dac0754cfb942223d2c1a0d/' + WHEELS['greenlet'],
}


def prepare(directory):
    for name, url in SOURCES.items():
        with urllib.request.urlopen(url, timeout=24) as response:
            if response.geturl() != url:
                raise ValueError('unexpected browser asset redirect')
            (directory / name).write_bytes(response.read(80000000))
    policy = directory / 'restricted.json'
    policy.write_bytes(verified_assets(directory))
    return policy


def seccomp(raw):
    if hashlib.sha256(raw).hexdigest() != 'cc3e61cabda6bbc1e53e54d27ba4d55a9d3be829b6dd1a596f4a7b31b1cc7849':
        raise ValueError('Playwright seccomp source mismatch')
    policy = json.loads(raw)
    for rule in policy['syscalls']:
        rule['names'] = [name for name in rule['names'] if not name.startswith('io_uring_') and name != 'clone3']
    policy['syscalls'] = [rule for rule in policy['syscalls'] if rule['names']] + [
        dict(names=['clone3'], action='SCMP_ACT_ERRNO', errnoRet=38),
        dict(names=['chroot'], action='SCMP_ACT_ALLOW'),
    ]
    result = json.dumps(policy).encode()
    if policy['defaultAction'] != 'SCMP_ACT_ERRNO' or not hashlib.sha256(result).hexdigest().startswith('9a3adf4cd7014fb9'):
        raise ValueError('unexpected browser seccomp policy')
    return result


def verified_assets(directory):
    requirements = Path(__file__).with_name('requirements.txt').read_text().splitlines()
    for package, filename in WHEELS.items():
        wheel = directory / filename
        version = filename.split('-')[1]
        digest = hashlib.sha256(wheel.read_bytes()).hexdigest()
        if f'{package}=={version} --hash=sha256:{digest}' not in requirements:
            raise ValueError('browser wheel mismatch: ' + package)
    return seccomp((directory / PROFILE).read_bytes())
