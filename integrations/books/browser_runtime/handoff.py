import fcntl
import hashlib
import json
import os
import re
import stat
import subprocess
import time
from pathlib import Path

from . import assets, checks


ORIGINAL = {'KXO': 'oracle-books-browser', 'ZLIBRARY': 'oracle-zlibrary-browser'}
OLD_IMAGE = 'sha256:4ffa679a740ba512b4066d10a9d3c870e8761a3bb2b8468ebb80a12326285d3d'
PRESERVED = {'KXO': '9d6d7a8e377de0d27cd4e191f8e1bceb20cc29976d89699b70037cf2e4d6fe28',
             'ZLIBRARY': 'b9ed3c9ceffb35993853bbc429a8530dc31529bc07656ca58e7771e4f7983708'}
LAUNCHERS = {'KXO': '492763acee192f7149f7f49a6ceb1e4adb2cbe5d4d71b2993cbd8aa7e1b435d7',
             'ZLIBRARY': 'e1d18854442f9283ef3aeda0f9d3df68dd0da7baeec988853d0a830567dea71c'}
DISPLAY_TMP = 'rw,nosuid,nodev,noexec,mode=1777,size=256m'
BASE_LIMITS = ['--init', '--read-only', '--user', '1001:1001', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
               '--cpus', '1']
LIMITS = [*BASE_LIMITS, '--pids-limit', '160']
KXO_BROWSER_LIMITS = [*BASE_LIMITS, '--pids-limit', '512']
LOG_ROTATION = ['--log-opt', 'max-size=2m', '--log-opt', 'max-file=2']
CHROME = '''import os,pathlib
targets=[]
for proc in pathlib.Path('/proc').glob('[0-9]*'):
    try: args=(proc/'cmdline').read_bytes().split(b'\\0')
    except (FileNotFoundError,PermissionError,ProcessLookupError): continue
    if (args[0]==b'/ms-playwright/chromium-1255/chrome-linux-arm64/chrome' and b'--user-data-dir=/profile' in args
            and not any(arg.startswith(b'--type=') for arg in args)): targets.append(int(proc.name))
if len(targets)!=1 or os.readlink('/profile/SingletonLock')!=os.uname().nodename+'-'+str(targets[0]): raise SystemExit(1)
'''
STOP_CHROME = CHROME + '''
from ctypes import CDLL, POINTER, byref, c_int, c_ulong, c_void_p, cast
import sys
xlib=CDLL('libX11.so.6')
xlib.XOpenDisplay.restype=c_void_p
display=c_void_p(xlib.XOpenDisplay(None))
if not display: raise SystemExit(2)
xlib.XDefaultRootWindow.restype=c_ulong
root=xlib.XDefaultRootWindow(display)
def atom(name):
    value=xlib.XInternAtom(display,name.encode('ascii'),1)
    if not value: raise SystemExit(3)
    return value
def numbers(window,name,kind):
    actual,width,count,remaining,data=c_ulong(),c_int(),c_ulong(),c_ulong(),c_void_p()
    code=xlib.XGetWindowProperty(display,c_ulong(window),atom(name),0,64,0,atom(kind),
                                 byref(actual),byref(width),byref(count),byref(remaining),byref(data))
    if code or actual.value!=atom(kind) or width.value!=32 or remaining.value or not data: raise SystemExit(4)
    values=cast(data,POINTER(c_ulong))[:count.value]
    xlib.XFree(data)
    return values
windows=numbers(root,'_NET_CLIENT_LIST','WINDOW')
if len(windows)!=1 or numbers(windows[0],'_NET_WM_PID','CARDINAL')!=targets: raise SystemExit(5)
if atom('WM_DELETE_WINDOW') not in numbers(windows[0],'WM_PROTOCOLS','ATOM'): raise SystemExit(6)
from ctypes import Structure
class ScreenInfo(Structure):
    _fields_=[('window',c_ulong),('state',c_int),('kind',c_int),('until',c_ulong),('idle',c_ulong),('mask',c_ulong)]
info=ScreenInfo()
if not CDLL('libXss.so.1').XScreenSaverQueryInfo(display,c_ulong(root),byref(info)) or info.idle<60000: raise SystemExit(8)
for table in ('tcp','tcp6'):
    for line in pathlib.Path('/proc/net',table).read_text().splitlines()[1:]:
        fields=line.split()
        if int(fields[1].split(':')[1],16) in (5901,6080) and fields[3] not in ('0A','06'): raise SystemExit(9)
if sys.argv[1]=='close':
    event=(c_ulong*24)(33,0,0,display.value,windows[0],atom('WM_PROTOCOLS'),32,atom('WM_DELETE_WINDOW'),0)
    if not xlib.XSendEvent(display,c_ulong(windows[0]),0,0,byref(event)): raise SystemExit(7)
    xlib.XSync(display,0)
xlib.XCloseDisplay(display)
'''


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def docker(*args, timeout=60):
    return subprocess.check_output(['docker', *args], timeout=timeout, text=True).strip()


def verify_handoff(runtime, source):
    started = time.monotonic()
    try:
        result = subprocess.run(['docker', 'exec', runtime, 'python3', '-m',
                                 'integrations.books.browser_runtime.runtime', 'status'],
                                capture_output=True, timeout=90)
    except subprocess.TimeoutExpired:
        print('BROWSER_PROBE_FAILED', source, 'STATUS', 'IPC_TIMEOUT', flush=True)
        raise checks.Failure('IPC_TIMEOUT') from None
    finally:
        print('BROWSER_PROBE_MS', source, round((time.monotonic() - started) * 1000), flush=True)
    lines = result.stdout.splitlines()
    login = f'BROWSER_LOGIN_OK {source}'.encode()
    confirmed = lines == [login] and result.returncode == 0 if source == 'KXO' else login in lines
    if confirmed:
        print('BROWSER_LOGIN_OK', source, flush=True)
        if source == 'KXO':
            return
    searched = f'BROWSER_SEARCH_OK {source}'.encode()
    if result.returncode or not confirmed or searched not in lines or lines.index(searched) < lines.index(login):
        stage = 'SEARCH' if confirmed else 'LOGIN'
        code = next((key for key in checks.REASONS if f'BROWSER_PROBE_FAILED {stage} {key}'.encode() in lines),
                    'IPC_FAILED')
        if source == 'ZLIBRARY':
            prefix = f'BROWSER_PROBE_FAILED {stage} '.encode()
            failures = [line[len(prefix):] for line in lines if line.startswith(prefix)]
            match = re.fullmatch(rb'HTTP_REJECTED ([1345][0-9]{2})', failures[0]) if len(failures) == 1 else None
            if match:
                status = int(match.group(1))
                print('BROWSER_PROBE_FAILED', source, stage, 'HTTP_REJECTED', status, flush=True)
                raise checks.Failure('HTTP_REJECTED', status)
        print('BROWSER_PROBE_FAILED', source, stage, code, flush=True)
        if source == 'KXO' and code == 'LOGIN_REQUIRED' and result.returncode == 1:
            prefix = b'KXO_LOGIN_REJECTED LOGIN '
            if lines[:-1] == [b'BROWSER_PROBE_FAILED LOGIN LOGIN_REQUIRED'] and lines[-1].startswith(prefix):
                detail = checks.kxo_detail(source, stage, code, lines[-1][len(prefix):].decode('ascii', 'replace'))
                if detail:
                    print('KXO_LOGIN_REJECTED', stage, detail, flush=True)
        raise checks.Failure(code)


def inspect(name):
    return json.loads(docker('inspect', name))[0]


def wait_for(check, reason, seconds=35):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(1)
    raise ValueError(reason)


def build(directory, revision, *, desktop=False):
    base = inspect(assets.IMAGE)
    require(base['Id'] == assets.IMAGE_ID and base['Architecture'] == 'arm64', 'browser base image drift')
    policy = assets.prepare(directory)
    context = Path(__file__).resolve().parents[1]
    tag = ('medianexus-books-kxo:' if desktop else 'medianexus-books-browser:') + revision[:12]
    args = ['build', '--platform', 'linux/arm64', '--network', 'none', '--pull=false', '-t', tag,
            '-f', str(context / 'browser_runtime/Dockerfile'), '--label', 'org.opencontainers.image.revision=' + revision]
    wheels = directory / 'wheels'
    wheels.mkdir(mode=0o700)
    for name in assets.WHEELS.values():
        (directory / name).rename(wheels / name)
    args.extend(['--build-context', f'wheels={wheels}'])
    if desktop:
        assets.prepare_desktop(wheels / 'desktop')
    args.extend(['--target', 'kxo-desktop' if desktop else 'browser'])
    subprocess.run(['docker', *args, str(context)], check=True)
    image = inspect(tag)
    layers = base['RootFS']['Layers']
    require(image['RootFS']['Layers'][:len(layers)] == layers and image['Config']['Labels']['org.opencontainers.image.revision'] == revision,
            'browser image drift')
    return image['Id'], policy


def offline_smoke(source, image, policy):
    limits = KXO_BROWSER_LIMITS if source == 'KXO' else LIMITS
    args = [*limits, '--memory', '1100m', '--shm-size', '192m', '--security-opt', 'seccomp=' + str(policy),
            '--tmpfs', '/tmp:rw,nosuid,nodev,noexec,size=384m,mode=1777', '-e', 'BOOKS_BROWSER_SOURCE=' + source]
    result = docker('run', '--rm', '--pull=never', '--no-healthcheck', '--log-driver', 'none', '--network', 'none',
                    *args, image, 'smoke')
    if source == 'KXO':
        require(result.splitlines() in (['BROWSER_SANDBOX_OK KXO 159.0.8154.6', 'KXO_OFFLINE_RFB_CLOSED RAW'],
                                        ['BROWSER_SANDBOX_OK KXO 159.0.8154.6', 'KXO_OFFLINE_RFB_CLOSED ZRLE']),
                'missing sandbox or desktop receipt')
    print(result, flush=True)
    return args


class Handoff:
    def __init__(self, source, image, policy, folder):
        self.source = source
        self.original = ORIGINAL[source]
        self.profile = Path('/srv/media/books') / self.original
        self.name = 'oracle-books-owner-' + source.lower()
        self.directory = folder / source.lower()
        self.network = self.name + '-private'
        self.image = image
        self.policy = policy
        self.created = []
        self.network_id = None
        self.changed = False
        self.marker = self.profile / '.kxo-worker-owner'
        self.confirmation = folder / 'kxo.release'
        self.lease = None
        self.owner_started = False
        self.restart = None
        self.replace_display = False
        self.stage = 'BASELINE'

    def profile_identity(self):
        require(self.profile.resolve(strict=True) == self.profile, 'profile path')
        info = self.profile.stat()
        require(info.st_uid == info.st_gid == 1001 and stat.S_IMODE(info.st_mode) == 0o700, 'profile permissions')
        version = self.profile / 'Last Version'
        require(not version.is_symlink() and version.read_text().strip() == '159.0.8154.6', 'profile version')
        require(stat.S_ISDIR((self.profile / 'Default').lstat().st_mode) and
                stat.S_ISREG((self.profile / 'Local State').lstat().st_mode), 'uninitialized profile')
        return f'{info.st_dev}:{info.st_ino}'

    def check(self):
        self.identity = self.profile_identity()
        require(not os.path.lexists(self.marker), 'unexpected marker on active launcher')
        old = inspect(self.original)
        self.old_id = old['Id']
        self.restart = old['HostConfig']['RestartPolicy']['Name']
        self.replace_display = self.source == 'ZLIBRARY' and self.old_id == PRESERVED[self.source]
        self.check_launcher(old)
        mount, = old['Mounts']
        require(mount['Type'] == 'bind' and mount['Source'] == str(self.profile) and mount['Destination'] == '/profile' and mount['RW'], 'old mount')
        network = json.loads(docker('network', 'inspect', self.original))[0]
        require(network['Driver'] == 'bridge' and set(network['Containers']) == {self.old_id}, 'original network')
        self.no_other_mounts()
        docker('exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', STOP_CHROME, 'check')
        print('BROWSER_BASELINE', self.source, self.old_id[:12], self.identity, self.restart, flush=True)

    def check_launcher(self, old):
        host = old['HostConfig']
        require(old['Id'] == self.old_id and old['Name'] == '/' + self.original and old['Image'] == OLD_IMAGE
                and old['Config']['User'] == 'pwuser' and old['State']['Status'] == 'running'
                and old['Config']['Hostname'] == self.old_id[:12] and old['Path'] == '/bin/bash'
                and len(old['Args']) == 2 and old['Args'][0] == '-ec'
                and hashlib.sha256(old['Args'][1].encode()).hexdigest() == LAUNCHERS[self.source]
                and self.restart in ('no', 'unless-stopped') and host['RestartPolicy'] == {'Name': self.restart, 'MaximumRetryCount': 0}
                and not host['Privileged'] and host['CapDrop'] == ['ALL'] and not host.get('CapAdd')
                and host['SecurityOpt'] == ['no-new-privileges'] and host['NetworkMode'] == self.original
                and host['PortBindings'] == {'6080/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '16086' if self.source == 'KXO' else '16087'}]},
                'old launcher')
        if self.replace_display:
            require(not host.get('Tmpfs') and not old['Config']['WorkingDir'] and host['Init'] and host['IpcMode'] == 'private'
                    and host['Memory'] == 2**31 and host['MemorySwap'] == 2**32 and host['NanoCpus'] == 1500000000
                    and host['PidsLimit'] == 384 and host['ShmSize'] == 2**29 and not host['ReadonlyRootfs']
                    and set(old['Config']['Env']) == set(inspect(OLD_IMAGE)['Config']['Env'] + [
                        'DISPLAY=:91', 'TZ=Asia/Shanghai', 'LANG=C.UTF-8', 'HOME=/home/pwuser']), 'untested display')
        else:
            require(host.get('Tmpfs') == {'/tmp': DISPLAY_TMP}, 'unclean display')

    def check_preserved(self, container):
        expected = PRESERVED[self.source]
        require(container['Id'] == expected and container['Name'] == '/' + self.original + '-preserved-' + expected[:12]
                and container['Image'] == OLD_IMAGE and container['State']['Status'] == 'exited'
                and container['State']['Pid'] == 0 and container['HostConfig']['RestartPolicy']['Name'] == 'no'
                and len(container['Mounts']) == 1 and container['Mounts'][0]['Source'] == str(self.profile)
                and container['Mounts'][0]['Destination'] == '/profile', 'profile shared')

    def no_other_mounts(self, resident=None):
        containers = docker('ps', '-aq', '--no-trunc').split()
        rows = docker('inspect', '--format', '{{.Id}} {{.State.Pid}} {{json .Mounts}}', *containers)
        sibling = '/srv/media/books/' + ORIGINAL['ZLIBRARY' if self.source == 'KXO' else 'KXO']
        for line in rows.splitlines():
            identity, pid, mounts = line.split(' ', 2)
            if identity == self.old_id:
                continue
            for mount in json.loads(mounts):
                if identity == resident and mount.get('Source') == str(self.profile) and mount['Destination'] == '/profile' and mount['RW']:
                    continue
                if mount.get('Source') == sibling and mount['Destination'] == '/profile':
                    if int(pid):
                        records = Path('/proc', pid, 'mountinfo').read_text().splitlines()
                        roots = [entry.split()[3] for entry in records if entry.split()[4] == '/profile']
                        require(roots == [sibling.removeprefix('/srv/media')], 'unexpected sibling mount')
                    continue
                if mount.get('Source'):
                    root = Path(mount['Source']).resolve()
                    if root.is_relative_to(self.profile) or self.profile.is_relative_to(root):
                        self.check_preserved(inspect(identity))

    def launch(self):
        self.check()
        self.stage = 'SANDBOX'
        args = offline_smoke(self.source, self.image, self.policy)
        self.prepare_display(args)
        self.stage = 'EGRESS'
        self.directory.mkdir(mode=0o700)
        os.chown(self.directory, 1001, 1001)
        self.network_id = docker('network', 'create', '--internal', '--label', 'media.books=browser', self.network)
        gateway = docker('create', '--name', self.name + '-egress', '--network', self.network, '--network-alias', 'books-egress',
                         *LIMITS, *LOG_ROTATION, '--memory', '192m', '--no-healthcheck', '-e', 'BOOKS_BROWSER_SOURCE=' + self.source,
                         '--entrypoint', 'python3', self.image, '-m', 'integrations.books.browser_runtime.egress')
        self.created.append(gateway)
        docker('network', 'connect', self.original, gateway)
        docker('start', gateway)
        wait_for(lambda: docker('exec', gateway, 'python3', '-c',
                 'import socket;print(socket.socket().connect_ex((socket.gethostbyname("books-egress"),3128)))') == '0', 'egress unavailable', 8)
        self.no_other_mounts()
        self.stage = 'RELEASE'
        self.check_launcher(inspect(self.original))
        require(self.profile_identity() == self.identity
                and not os.path.lexists(self.marker), 'launcher changed')
        if self.restart != 'no':
            docker('update', '--restart=no', self.old_id)
        self.changed = True
        require(inspect(self.old_id)['HostConfig']['RestartPolicy']['Name'] == 'no', 'restart not disabled')
        docker('exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', STOP_CHROME, 'close')
        wait_for(lambda: not inspect(self.old_id)['State']['Running'], 'launcher did not exit')
        self.released()
        if self.source == 'KXO':
            self.stage = 'OPERATOR'
            self.await_confirmation()
        else:
            require(not os.path.lexists(self.marker), 'unexpected marker')
        args.extend(['--mount', f'type=bind,src={self.profile},dst=/profile', '--mount', f'type=bind,src={self.directory},dst=/ipc',
                     '-e', 'BOOKS_PROFILE_ID=' + self.identity, '-e', f'BOOKS_{self.source}_SOCKET_DIR=/ipc'])
        if self.source == 'KXO':
            args.extend(['-e', 'KXO_PROFILE=/profile', '-e', 'BOOKS_STAGING_ROOT=/tmp', '-e', 'BOOKS_MANGA_ROOT=/library/manga',
                         '--mount', 'type=bind,src=/srv/media/books/library/manga,dst=/library/manga,readonly'])
        else:
            args.extend(['-e', 'BOOKS_ZLIBRARY_OWNER_PROFILE=/profile', '-e', 'BOOKS_ZLIBRARY_SINGLE_OWNER=1'])
        self.stage = 'OWNER_START'
        runtime = docker('create', '--name', self.name, '--network', self.network, *args, *LOG_ROTATION, self.image, 'serve')
        self.created.append(runtime)
        self.owner_started = True
        docker('start', runtime)
        wait_for(lambda: (self.directory / (self.source.lower() + '.sock')).is_socket() or not inspect(runtime)['State']['Running'], 'bridge not ready')
        self.stage = 'HEALTH'
        docker('exec', runtime, 'python3', '-m', 'integrations.books.browser_runtime.runtime', 'health')
        self.accept_owner(runtime)

    def prepare_display(self, args):
        return

    def accept_owner(self, runtime):
        self.stage = 'STATUS'
        verify_handoff(runtime, self.source)
        if self.source == 'ZLIBRARY':
            print('BROWSER_LOGIN_SEARCH_OK', self.source, flush=True)

    def await_confirmation(self):
        require(not os.path.lexists(self.marker), 'unexpected KXO marker')
        with self.confirmation.open('x+') as receipt:
            receipt.write(f'{self.old_id} {self.identity}\n')
            receipt.flush()
            print('KXO_RELEASED_AWAIT_OPERATOR', self.confirmation, self.old_id[:12], self.identity, flush=True)
            try:
                initial_size = receipt.tell()
                wait_for(lambda: os.fstat(receipt.fileno()).st_size > initial_size, 'operator timeout', 180)
            finally:
                fcntl.flock(receipt, fcntl.LOCK_EX)
                self.confirmation.unlink()
                receipt.seek(0)
                data = receipt.read(256).splitlines()
                if len(data) == 2 and data[0] == f'{self.old_id} {self.identity}' and data[1].isdigit():
                    self.lease = int(data[1])
            self.released()
            self.verify_marker()

    def verify_marker(self):
        info = self.marker.lstat()
        require(info.st_ino == self.lease and stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and
                info.st_uid == info.st_gid == 1001 and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size == 24
                and self.marker.read_bytes() == b'kxo-worker-exclusive-v1\n', 'KXO confirmation mismatch')

    def released(self, returning=False):
        old = inspect(self.original)
        require(old['Id'] == self.old_id and old['State']['Status'] == 'exited' and old['State']['Pid'] == 0
                and old['HostConfig']['RestartPolicy']['Name'] == 'no', 'launcher not released')
        require(self.profile_identity() == self.identity, 'profile changed')
        self.no_other_mounts()
        links = [self.profile / name for name in ('SingletonLock', 'SingletonSocket', 'SingletonCookie')]
        require(not os.path.lexists(self.profile / 'DevToolsActivePort'), 'debug port file')
        if any(os.path.lexists(link) for link in links):
            require(returning and not self.owner_started and self.lease is None and old['Config']['Hostname'] == self.old_id[:12]
                    and all(link.is_symlink() and not link.exists() for link in links)
                    and os.readlink(links[0]).startswith(old['Config']['Hostname'] + '-'), 'profile still occupied')
        mount = subprocess.check_output(['findmnt', '-T', self.profile, '-no', 'MAJ:MIN,TARGET,FSROOT'], text=True).split()
        require(mount[1:] == ['/srv/media', '/'], 'unexpected volume root')
        root = '/' + str(self.profile.relative_to('/srv/media'))
        namespaces = set()
        for proc in Path('/proc').glob('[0-9]*'):
            try:
                namespace = (proc / 'ns/mnt').stat().st_ino
                if namespace in namespaces:
                    continue
                for line in (proc / 'mountinfo').read_bytes().splitlines():
                    device, source = line.split()[2:4]
                    if device == mount[0].encode() and source != b'/':
                        require(not (source + b'/').startswith((root + '/').encode()) and
                                not (root + '/').encode().startswith(source + b'/'), 'remaining profile mount')
                namespaces.add(namespace)
            except (FileNotFoundError, ProcessLookupError):
                continue
        probe = subprocess.run(['lsof', '-nP', '-t', '+D', self.profile], capture_output=True, timeout=20)
        require(probe.returncode == 1 and not probe.stdout and not probe.stderr, 'profile holder or incomplete check')
        require(self.profile_identity() == self.identity, 'profile changed during check')

    def clean_display(self):
        old = inspect(self.old_id)
        require(self.source == 'ZLIBRARY' and old['Id'] == PRESERVED[self.source]
                and old['State']['Status'] == 'exited' and old['HostConfig']['RestartPolicy']['Name'] == 'no'
                and hashlib.sha256(old['Args'][-1].encode()).hexdigest() == LAUNCHERS[self.source], 'display changed')
        replacement = docker('create', '--pull=never', '--network', self.original, '--init', '--user', 'pwuser',
                             '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges', '--restart=no', '--memory', '2g',
                             '--memory-swap', '4g', '--cpus', '1.5', '--shm-size', '512m', '--pids-limit', '384',
                             '--log-driver', 'local', '--log-opt', 'max-file=3', '--log-opt', 'max-size=10m',
                             '--tmpfs', '/tmp:' + DISPLAY_TMP, '--publish', '127.0.0.1:16087:6080',
                             '--mount', f'type=bind,src={self.profile},dst=/profile', '-e', 'HOME=/home/pwuser',
                             '-e', 'DISPLAY=:91', '-e', 'TZ=Asia/Shanghai', '-e', 'LANG=C.UTF-8',
                             '--entrypoint', '/bin/bash', OLD_IMAGE, *old['Args'])
        candidate = inspect(replacement)
        require(candidate['Image'] == old['Image'] and candidate['Args'] == old['Args']
                and set(candidate['Config']['Env']) == set(old['Config']['Env'])
                and candidate['HostConfig']['PortBindings'] == old['HostConfig']['PortBindings']
                and candidate['HostConfig']['Tmpfs'] == {'/tmp': DISPLAY_TMP}, 'display mismatch')
        docker('rename', self.old_id, self.original + '-preserved-' + self.old_id[:12])
        docker('rename', replacement, self.original)
        self.old_id = replacement
        self.no_other_mounts()
    def restore(self, *, exited=None):
        for container in reversed(self.created):
            if inspect(container)['State']['Running']:
                require(container != exited, 'retired owner unexpectedly running')
                docker('stop', '--timeout', '-1', container, timeout=55)
            docker('rm', container)
        if self.network_id:
            docker('network', 'rm', self.network_id)
        if self.changed:
            if not inspect(self.old_id)['State']['Running']:
                self.released(returning=True)
                if self.lease is not None:
                    self.verify_marker()
                    self.marker.unlink()
                require(not os.path.lexists(self.marker), 'unconfirmed marker; do not resume')
                if self.replace_display:
                    self.clean_display()
                docker('start', self.old_id)
            wait_for(lambda: inspect(self.old_id)['State']['Running'] and os.path.lexists(self.profile / 'SingletonLock'), 'restore not confirmed')
            wait_for(self.original_healthy, 'original Chrome not confirmed', 20)
            if self.restart != 'no':
                docker('update', '--restart=' + self.restart, self.old_id)
            self.check_launcher_after_restore()
            print('BROWSER_RESTORED', self.source, self.old_id[:12], self.restart, flush=True)

    def check_launcher_after_restore(self):
        self.replace_display = self.source == 'ZLIBRARY' and self.old_id == PRESERVED[self.source]
        self.check_launcher(inspect(self.original))
        self.no_other_mounts()

    def original_healthy(self):
        probe = CHROME + '''
import http.client,socket
connection=http.client.HTTPConnection('127.0.0.1',6080,timeout=2)
connection.request('HEAD','/vnc.html')
if connection.getresponse().status!=200: raise SystemExit(1)
connection.close()
with socket.create_connection(('127.0.0.1',5901),timeout=2) as client:
    if not client.recv(12).startswith(b'RFB '): raise SystemExit(1)
'''
        return subprocess.run(['docker', 'exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', probe],
                              capture_output=True, timeout=5).returncode == 0
