import fcntl
import http.client
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import yaml


SITE = Path('/srv/media/replicas/runtime/website-stage1')
ROOT = Path('/srv/media/deploy-repos')
LIBRARY = Path('/srv/media/books/library')
NETWORK = 'oracle-books-private'
WORKER = 'oracle-books-worker'
JAVA = 'medianexus_orchestrator'
WEB = 'medianexus_web'
COMPOSE = ['docker', 'compose', '--project-directory', str(SITE), '--env-file', str(SITE / 'images.env'),
           '-f', str(SITE / 'compose.yaml')]


def require(condition, stage):
    if not condition:
        raise RuntimeError(stage)


def run(*args, **kwargs):
    return subprocess.check_output(args, text=True, **kwargs).strip()


def docker(*args):
    return json.loads(run('docker', *args))[0]


def atomic(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(stream.name, path)


def build(name, revision, context):
    started = time.monotonic()
    tag = name + ':' + revision[:7]
    subprocess.run(['docker', 'build', '--platform', 'linux/arm64', '--label',
                    'org.opencontainers.image.revision=' + revision, '-t', tag, str(context)], check=True)
    image = docker('image', 'inspect', tag)
    require(image['Config']['Labels']['org.opencontainers.image.revision'] == revision, 'image revision')
    print('BUILT', name, image['Id'][:19], round(time.monotonic() - started, 1), 's', flush=True)
    return image['Id']


def live(service):
    return docker('inspect', 'oracle-' + service.replace('_', '-'))


def healthy(service, expected):
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        connection = http.client.HTTPConnection('127.0.0.1', 8081, timeout=4)
        try:
            connection.request('GET', '/java-api/api/v1/health' if service == JAVA else '/')
            response = connection.getresponse()
            if response.status == 200 and (service == WEB or json.loads(response.read())['data']['status'] == 'UP'):
                current = live(service)
                if current['Image'] == expected and current['State']['Running']:
                    print('HEALTH_UP', service, expected[:19], flush=True)
                    return
        except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError):
            pass
        finally:
            connection.close()
        time.sleep(2)
    raise RuntimeError('health ' + service)


def switch(service, image):
    started = time.monotonic()
    subprocess.run([*COMPOSE, 'up', '-d', '--no-deps', service], check=True)
    healthy(service, image)
    print('SWITCH', service, round(time.monotonic() - started, 1), 's', flush=True)


def prepare_compose(original):
    config = yaml.safe_load(original)
    java = config['services'][JAVA]
    network = {'external': True, 'name': NETWORK}
    attachment = {'aliases': ['books-java']}
    settings = {'path': './books.env', 'required': True}
    if 'books_private' in config['networks']:
        require(config['networks']['books_private'] == network and java['networks']['books_private'] == attachment
                and settings in java['env_file'], 'unexpected books configuration')
        return original
    require(settings not in java['env_file'] and not (SITE / 'books.env').exists(), 'unknown books environment')
    config['networks']['books_private'] = network
    java['networks']['books_private'] = attachment
    java['env_file'].append(settings)
    updated = original.replace(b'    env_file:\n', b'    env_file:\n    - path: ./books.env\n      required: true\n', 1)
    updated = updated.replace(b'    networks:\n', b'    networks:\n      books_private:\n        aliases: [books-java]\n', 1)
    updated += b'\n  books_private:\n    external: true\n    name: oracle-books-private\n'
    java['env_file'].insert(0, java['env_file'].pop())
    require(yaml.safe_load(updated) == config, 'unexpected website compose layout')
    return updated


def start_worker(image, token):
    java = dict(pair.split('=', 1) for pair in live(JAVA)['Config']['Env'])
    env = {'BOOKS_WORKER_TOKEN': token}
    for key in ('MEDIANEXUS_SMARTSTRM_USERNAME', 'MEDIANEXUS_SMARTSTRM_PASSWORD'):
        require(java.get(key), 'SmartSTRM authorization missing')
        env[key] = java[key]
    args = ['docker', 'create', '--name', WORKER, '--restart', 'unless-stopped', '--init', '--read-only',
            '--network', NETWORK, '--network-alias', 'books-ingress', '--network-alias', 'books-worker',
            '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--memory', '512m', '--cpus', '1',
            '--pids-limit', '64', '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2', '--label', 'media.books=readonly']
    for key in env:
        args.extend(['--env', key])
    for directory in ('stage', 'refresh', 'catalog', 'tmp'):
        args.extend(['--tmpfs', '/' + directory + ':rw,nosuid,nodev,noexec,size=32m,uid=1001,gid=1001,mode=0700'])
    for name in ('manga', 'novels'):
        args.extend(['--mount', f'type=bind,src={LIBRARY / name},dst=/library/{name},readonly'])
    run(*args, image, env={**os.environ, **env})
    for network in ('oracle-services', 'oracle-books'):
        run('docker', 'network', 'connect', network, WORKER)
    run('docker', 'start', WORKER)
    for attempt in range(15):
        if subprocess.run(['docker', 'exec', WORKER, 'python', '-m', 'integrations.books.probe']).returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError('worker health')
    run('docker', 'exec', WORKER, 'python', '-m', 'integrations.books.probe', '--source')
    print('BOOKS_AUTH_DIRECTORY_QUARK_OK', flush=True)


def install(backend, frontend):
    for repo, revision in [('MediaNexus-Orchestrator', backend), ('MediaNexus', frontend)]:
        require(re.fullmatch('[a-f0-9]{40}', revision) and run('git', '-C', str(ROOT / repo), 'rev-parse', 'HEAD') == revision
                and not run('git', '-C', str(ROOT / repo), 'status', '--porcelain'), 'source mismatch')
    files = ['compose.yaml', 'images.env', 'books.env']
    require(all(not (SITE / name).is_symlink() for name in files), 'unexpected config link')
    before = {name: (SITE / name).read_bytes() for name in files if (SITE / name).is_file()}
    config = prepare_compose(before['compose.yaml'])
    old = {service: live(service)['Image'] for service in (JAVA, WEB)}
    for service, key in [(JAVA, 'JAVA'), (WEB, 'WEB')]:
        require(f'WEBSITE_{key}_IMAGE={old[service]}' in before['images.env'].decode().splitlines(), 'live image drift')
        healthy(service, old[service])
    for name in ('manga', 'novels'):
        directory = LIBRARY / name
        require(directory.resolve(strict=True) == directory and directory.is_dir(), 'library mount')
    known = run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()
    previous = WORKER in known
    require(previous == ('books.env' in before), 'worker ownership mismatch')
    if previous:
        require(docker('inspect', WORKER)['Config']['Labels'].get('media.books') == 'readonly', 'unknown worker')
    existed = NETWORK in run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines()
    if existed:
        network = docker('network', 'inspect', NETWORK)
        require(network['Internal'] and network['Labels'].get('media.books') == 'readonly' and
                all(row['Name'] in (WORKER, 'oracle-medianexus-orchestrator') for row in network['Containers'].values()), 'network ownership')
    worker = build('medianexus-books', backend, Path(__file__).resolve().parent)
    java = build('medianexus-orchestrator', backend, ROOT / 'MediaNexus-Orchestrator')
    web = build('medianexus-web', frontend, ROOT / 'MediaNexus')
    require(all((SITE / name).read_bytes() == data for name, data in before.items()) and
            all(live(service)['Image'] == image for service, image in old.items()), 'concurrent website change')
    backup = Path(tempfile.mkdtemp(prefix='before-books-', dir=SITE))
    for name in before:
        shutil.copy2(SITE / name, backup / name)
    print('ROLLBACK_CONFIG', backup.name, flush=True)
    saved = WORKER + '-' + backup.name
    switched = []
    token = secrets.token_hex(32)
    if not existed:
        run('docker', 'network', 'create', '--internal', '--label', 'media.books=readonly', NETWORK)
    if previous:
        run('docker', 'stop', WORKER)
        run('docker', 'rename', WORKER, saved)
    try:
        start_worker(worker, token)
        atomic(SITE / 'books.env', f'BOOKS_WORKER_TOKEN={token}\nBOOKS_READ_ONLY=true\nBOOKS_MANGA_CRON=-\n'.encode())
        atomic(SITE / 'compose.yaml', config)
        images = before['images.env'].replace(old[JAVA].encode(), java.encode()).replace(old[WEB].encode(), web.encode())
        atomic(SITE / 'images.env', images)
        run(*COMPOSE, 'config', '--quiet')
        for service, image in [(JAVA, java), (WEB, web)]:
            switched.append(service)
            switch(service, image)
        healthy(JAVA, java)
    except BaseException:
        print('RESTORING_PREVIOUS_SITE', flush=True)
        for name in files:
            if name in before:
                atomic(SITE / name, before[name])
            else:
                (SITE / name).unlink(missing_ok=True)
        if WORKER in run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines():
            require(docker('inspect', WORKER)['Image'] == worker, 'worker changed')
            run('docker', 'rm', '-f', WORKER)
        if previous:
            run('docker', 'rename', saved, WORKER)
            run('docker', 'start', WORKER)
        for service in switched:
            switch(service, old[service])
        if not existed:
            run('docker', 'network', 'rm', NETWORK)
        print('ROLLBACK_OK', flush=True)
        raise
    print('BOOKS_RELEASE_OK', flush=True)


if __name__ == '__main__':
    os.umask(0o077)
    with (SITE / '.books-release.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        install(*sys.argv[1:])
