import json
import os
import re
import select
import socket
import stat
import struct
import tempfile
from contextlib import contextmanager
from pathlib import Path

from . import handoff
from .handoff import Handoff, docker, inspect, require
from .manual_control import command, receive


def exchange(channel, action, expected):
    channel.sendall(action + b'\n')
    require(command(channel) == expected, 'control rejected ' + action.decode())


def read_local(size, source):
    packet = bytearray()
    while len(packet) < size:
        require(select.select([source], [], [], 5)[0], 'incomplete operator packet')
        part = os.read(source, size - len(packet))
        require(part, 'operator lost')
        packet.extend(part)
    return bytes(packet)


def manual_connection(channel, source=0, destination=1):
    exchange(channel, b'BEGIN', b'DRAINED')
    os.write(destination, b'DRAINED\n')
    require(select.select([source], [], [], 125)[0] and read_local(7, source) == b'ATTACH\n', 'missing client')
    channel.sendall(b'ATTACH\n')
    while True:
        ready = select.select([source, channel], [], [], 900)[0]
        require(ready, 'manual timeout')
        if channel in ready:
            header = receive(channel, 2)
            data = header + receive(channel, int.from_bytes(header, 'big'))
            while data:
                data = data[os.write(destination, data):]
        if source in ready:
            header = read_local(2, source)
            size = int.from_bytes(header, 'big')
            channel.sendall(header + read_local(size, source))
            if not size:
                while True:
                    prefix = receive(channel, 2)
                    if prefix == b'\0\0':
                        require(command(channel) == b'DETACHED', 'detach not acknowledged')
                        os.write(destination, b'\0\0DETACHED\n')
                        require(read_local(4, source) == b'ACK\n', 'local detach lost')
                        exchange(channel, b'ACK', b'HELD')
                        return
                    receive(channel, int.from_bytes(prefix, 'big'))


class Resident(Handoff):
    def __init__(self, site, revision, image=None, policy=None):
        self.folder = site / '.books-kxo-resident'
        self.revision = revision
        self.state = self.folder / 'state.json'
        self.control = self.folder / 'control'
        super().__init__('KXO', image, policy, self.folder)

    def prepare_display(self, args):
        self.control.mkdir(mode=0o700)
        os.chown(self.control, 1001, 1001)
        args.extend(['--mount', f'type=bind,src={self.control},dst=/control'])

    def select_ipc(self, record):
        name = record.get('ipc_name', 'kxo')
        require(re.fullmatch(r'kxo(?:-[a-f0-9]{24})?', name), 'invalid IPC generation')
        self.directory = self.folder / name

    def archived_bind(self, identity, entry):
        root = Path(entry['Source'])
        if (root.parent != self.folder or root == self.directory or os.path.lexists(root)
                or not re.fullmatch(r'kxo(?:-[a-f0-9]{24})?', root.name)):
            return False
        previous = inspect(identity)
        return (self.retired_access(identity, root.name) and previous['Id'] == identity and previous['State']['Status'] == 'exited'
                and previous['State']['Pid'] == 0 and previous['State']['Running'] is False
                and re.fullmatch(r'/oracle-books-worker-before-books-[a-z0-9_]+', previous['Name'])
                and previous['Config']['Labels'].get('media.books') in ('readonly', 'kxo-manual')
                and entry['Type'] == 'bind' and not entry['RW'] and entry['Destination'] == '/run/books-kxo')

    def retired_access(self, identity, name):
        for path in self.folder.parent.glob('.books-kxo-maintenance-*'):
            info = path.lstat()
            require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                    and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 16384, 'unsafe archive')
            record = json.loads(path.read_bytes())
            if (record['phase'] == 'DESKTOP_RESTORED' and record['ipc_name'] == name
                    and identity in record['ipc_backups']):
                return True
        return False

    def isolated(self):
        rows = docker('ps', '-aq', '--no-trunc').split()
        for line in docker('inspect', '--format', '{{.Id}} {{json .Mounts}}', *rows).splitlines():
            identity, mounts = line.split(' ', 1)
            if self.created and identity == self.created[-1]:
                continue
            for entry in json.loads(mounts):
                if entry.get('Source'):
                    if self.archived_bind(identity, entry):
                        continue
                    root = Path(os.path.normpath(entry['Source']))
                    require(not root.is_relative_to(self.folder) and not self.folder.is_relative_to(root),
                            'unexpected resident access')

    @contextmanager
    def controller(self):
        endpoint = self.control / 'manual.sock'
        info = endpoint.lstat()
        require(stat.S_ISSOCK(info.st_mode) and info.st_uid == 1001 and stat.S_IMODE(info.st_mode) == 0o600,
                'invalid private endpoint')
        with socket.socket(socket.AF_UNIX) as channel:
            channel.settimeout(50)
            channel.connect(str(endpoint))
            pid, uid, gid = struct.unpack('3i', channel.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
            members = docker('top', self.created[-1], '-eo', 'pid').split()[1:]
            require(uid == gid == 1001 and str(pid) in members, 'unexpected control peer')
            yield channel

    def accept_owner(self, runtime):
        with self.controller() as channel:
            exchange(channel, b'STATUS', b'PAUSED')
        self.started = [inspect(identity)['State']['StartedAt'] for identity in self.created]
        self.validate()
        self.isolated()
        record = dict(revision=self.revision, old=self.old_id, restart=self.restart, identity=self.identity,
                      marker=self.lease, containers=self.created, started=self.started, network=self.network_id,
                      image=self.image, ipc_name=self.directory.name)
        with self.state.open('x') as output:
            json.dump(record, output)
            output.flush()
            os.fsync(output.fileno())

    def resume(self):
        info = self.folder.lstat()
        require(self.folder.resolve(strict=True) == self.folder and stat.S_ISDIR(info.st_mode) and info.st_uid == 0
                and stat.S_IMODE(info.st_mode) == 0o700, 'unsafe resident directory')
        info = self.state.lstat()
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == 0
                and stat.S_IMODE(info.st_mode) == 0o600 and info.st_size < 4096, 'unsafe receipt')
        record = json.loads(self.state.read_bytes())
        require(record['revision'] == self.revision, 'resident revision mismatch')
        self.select_ipc(record)
        self.old_id, self.identity, self.restart = record['old'], record['identity'], record['restart']
        self.lease, self.created, self.started = record['marker'], record['containers'], record['started']
        self.image, self.network_id = record['image'], record['network']
        self.changed = self.owner_started = True
        self.validate()
        self.isolated()

    def validate(self):
        old = inspect(self.original)
        require(old['Id'] == self.old_id and old['Image'] == handoff.OLD_IMAGE and old['State']['Status'] == 'exited'
                and old['HostConfig']['RestartPolicy']['Name'] == 'no' and self.restart in ('no', 'unless-stopped')
                and self.profile_identity() == self.identity, 'old launcher changed')
        self.verify_marker()
        names = [self.name + '-egress', self.name]
        require(len(self.created) == len(self.started) == len(names), 'incomplete session')
        for name, identity, started in zip(names, self.created, self.started):
            current = inspect(name)
            require(current['Id'] == identity and current['State']['Running'] and current['State']['StartedAt'] == started
                    and current['Image'] == self.image and not current['HostConfig']['PortBindings']
                    and current['HostConfig']['ReadonlyRootfs'] and not current['HostConfig']['Privileged']
                    and current['HostConfig']['CapDrop'] == ['ALL'] and not current['HostConfig'].get('CapAdd')
                    and current['HostConfig']['RestartPolicy']['Name'] == 'no', 'resident changed')
        network = json.loads(docker('network', 'inspect', self.network))[0]
        require(network['Id'] == self.network_id and network['Internal'] and set(network['Containers']) == set(self.created),
                'network changed')
        require(set(current['NetworkSettings']['Networks']) == {self.network}, 'owner egress drift')
        binds = {entry['Destination']: (entry['Source'], entry['RW']) for entry in current['Mounts'] if entry['Type']=='bind'}
        require(binds == {'/profile': (str(self.profile), True), '/control': (str(self.control), True),
                          '/ipc': (str(self.directory), True), '/library/manga': ('/srv/media/books/library/manga', False)},
                'resident mount drift')
        self.no_other_mounts(resident=self.created[-1])

    def prepare(self):
        require(not os.path.lexists(self.folder), 'resident already prepared')
        self.select_ipc({'ipc_name': 'kxo-' + os.urandom(12).hex()})
        self.isolated()
        with tempfile.TemporaryDirectory(dir='/run') as assets:
            self.image, self.policy = handoff.build(Path(assets), self.revision, desktop=True)
            self.folder.mkdir(mode=0o700)
            try:
                self.launch()
            except BaseException:
                self.retire()
                raise
        print('KXO_WAITING_FOR_MANUAL_NOT_LIVE', flush=True)

    def retire(self, *, exited=None):
        super().restore(exited=exited)
        self.folder.rename(self.folder.with_name('.retired-kxo-' + os.urandom(8).hex()))

    def rollback(self):
        with self.controller() as channel:
            exchange(channel, b'RETIRE', b'QUIET')
        self.validate()
        self.isolated()
        self.retire()

    @contextmanager
    def approval(self):
        self.validate()
        self.isolated()
        with self.controller() as channel:
            channel.sendall(b'FINISH\n')
            result = command(channel)
            require(result != b'BUSY', 'KXO_NOT_IDLE_NO_PROBE')
            require(result == b'PROBE', 'KXO_NOT_DETACHED')
            handoff.verify_handoff(self.created[-1], 'KXO')
            self.validate()
            self.isolated()
            exchange(channel, b'VERIFIED', b'PROVISIONAL')
            yield
            self.validate()
            exchange(channel, b'COMMIT', b'READY')
