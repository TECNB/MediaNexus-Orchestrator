import fcntl
import json
import os
import stat
import subprocess
import time
from pathlib import Path

from . import assets


ORIGINAL = {'KXO': 'oracle-books-browser', 'ZLIBRARY': 'oracle-zlibrary-browser'}
OLD_IMAGE = 'sha256:4ffa679a740ba512b4066d10a9d3c870e8761a3bb2b8468ebb80a12326285d3d'
LIMITS = ['--init', '--read-only', '--user', '1001:1001', '--cap-drop', 'ALL', '--security-opt', 'no-new-privileges',
          '--cpus', '1', '--pids-limit', '160', '--log-opt', 'max-size=2m', '--log-opt', 'max-file=2']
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


def inspect(name):
    return json.loads(docker('inspect', name))[0]


def wait_for(check, reason, seconds=35):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(1)
    raise ValueError(reason)


def build(directory, revision):
    base = inspect(assets.IMAGE)
    require(base['Id'] == assets.IMAGE_ID and base['Architecture'] == 'arm64', 'browser base image drift')
    policy = assets.prepare(directory)
    context = Path(__file__).resolve().parents[1]
    tag = 'medianexus-books-browser:' + revision[:12]
    args = ['build', '--platform', 'linux/arm64', '--network', 'none', '--pull=false', '-t', tag,
            '-f', str(context / 'browser_runtime/Dockerfile'), '--label', 'org.opencontainers.image.revision=' + revision]
    wheels = directory / 'wheels'
    wheels.mkdir(mode=0o700)
    for name in assets.WHEELS.values():
        (directory / name).rename(wheels / name)
    args.extend(['--build-context', f'wheels={wheels}'])
    subprocess.run(['docker', *args, str(context)], check=True)
    image = inspect(tag)
    layers = base['RootFS']['Layers']
    require(image['RootFS']['Layers'][:len(layers)] == layers and image['Config']['Labels']['org.opencontainers.image.revision'] == revision,
            'browser image drift')
    return image['Id'], policy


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
        require(old['Image'] == OLD_IMAGE and old['Config']['User'] == 'pwuser' and old['State']['Running']
                and old['HostConfig']['RestartPolicy']['Name'] == 'unless-stopped' and 'wait -n' in old['Args'][-1], 'old launcher')
        mount, = old['Mounts']
        require(mount['Type'] == 'bind' and mount['Source'] == str(self.profile) and mount['Destination'] == '/profile' and mount['RW'], 'old mount')
        network = json.loads(docker('network', 'inspect', self.original))[0]
        require(network['Driver'] == 'bridge' and set(network['Containers']) == {self.old_id}, 'original network')
        self.no_other_mounts()
        docker('exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', STOP_CHROME, 'check')
        print('BROWSER_BASELINE', self.source, self.old_id[:12], self.identity, 'unless-stopped', flush=True)

    def no_other_mounts(self):
        active = docker('ps', '-q').split()
        for container in json.loads(docker('inspect', *active)):
            if container['Id'] == self.old_id:
                continue
            for mount in container['Mounts']:
                if mount.get('Source'):
                    root = Path(mount['Source']).resolve()
                    require(not root.is_relative_to(self.profile) and not self.profile.is_relative_to(root), 'profile shared')

    def launch(self):
        self.check()
        args = [*LIMITS, '--memory', '1100m', '--shm-size', '192m', '--security-opt', 'seccomp=' + str(self.policy),
                '--tmpfs', '/tmp:rw,nosuid,nodev,noexec,size=384m,mode=1777', '-e', 'BOOKS_BROWSER_SOURCE=' + self.source]
        print(docker('run', '--rm', '--network', 'none', *args, self.image, 'smoke'), flush=True)
        self.directory.mkdir(mode=0o700)
        os.chown(self.directory, 1001, 1001)
        self.network_id = docker('network', 'create', '--internal', '--label', 'media.books=browser', self.network)
        gateway = docker('create', '--name', self.name + '-egress', '--network', self.network, '--network-alias', 'books-egress',
                         *LIMITS, '--memory', '192m', '--no-healthcheck', '-e', 'BOOKS_BROWSER_SOURCE=' + self.source,
                         '--entrypoint', 'python3', self.image, '-m', 'integrations.books.browser_runtime.egress')
        self.created.append(gateway)
        docker('network', 'connect', self.original, gateway)
        docker('start', gateway)
        wait_for(lambda: docker('exec', gateway, 'python3', '-c',
                 'import socket;print(socket.socket().connect_ex((socket.gethostbyname("books-egress"),3128)))') == '0', 'egress unavailable', 8)
        self.no_other_mounts()
        require(inspect(self.original)['Id'] == self.old_id and self.profile_identity() == self.identity
                and not os.path.lexists(self.marker), 'launcher changed')
        docker('update', '--restart=no', self.old_id)
        self.changed = True
        docker('exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', STOP_CHROME, 'close')
        wait_for(lambda: not inspect(self.old_id)['State']['Running'], 'launcher did not exit')
        self.released()
        if self.source == 'KXO':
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
        runtime = docker('create', '--name', self.name, '--network', self.network, *args, self.image, 'serve')
        self.created.append(runtime)
        self.owner_started = True
        docker('start', runtime)
        wait_for(lambda: (self.directory / (self.source.lower() + '.sock')).is_socket() or not inspect(runtime)['State']['Running'], 'bridge not ready')
        docker('exec', runtime, 'python3', '-m', 'integrations.books.browser_runtime.runtime', 'health')
        subprocess.run(['docker', 'exec', runtime, 'python3', '-m', 'integrations.books.browser_runtime.runtime', 'status'],
                       check=True, timeout=90)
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

    def restore(self):
        for container in reversed(self.created):
            if inspect(container)['State']['Running']:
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
                docker('start', self.old_id)
            docker('update', '--restart=unless-stopped', self.old_id)
            wait_for(lambda: inspect(self.old_id)['State']['Running'] and os.path.lexists(self.profile / 'SingletonLock'), 'restore not confirmed')
            wait_for(self.original_healthy, 'original Chrome not confirmed', 20)
            print('BROWSER_RESTORED', self.source, flush=True)

    def original_healthy(self):
        return subprocess.run(['docker', 'exec', '--user', '1001:1001', self.old_id, 'python3', '-B', '-c', CHROME],
                              capture_output=True, timeout=5).returncode == 0
