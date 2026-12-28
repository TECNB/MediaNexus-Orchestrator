import socket

from . import manual_control


class MaintenanceControl(manual_control.ManualControl):
    def handle(self, peer):
        peer.settimeout(5)
        if getattr(self, 'maintenance', False):
            verb = manual_control.command(peer)
            peer.sendall(b'QUIESCED\n' if verb == b'STATUS' and self.confirmed else b'REFUSED\n')
            return
        if peer.recv(1, socket.MSG_PEEK) != b'D':
            return super().handle(peer)
        if manual_control.command(peer) != b'DRAIN' or self.phase != 'READY' or not self.ticket:
            peer.sendall(b'REFUSED\n')
            return
        if self.stopping.is_set() or manual_control.idle(self.display) is not True:
            peer.sendall(b'BUSY\n')
            return
        self.maintenance, self.confirmed = True, False
        self.phase = 'DRAINING'
        try:
            drained = self.begin(timeout=40)
        finally:
            self.revoke()
        if drained is None or self.stopping.is_set() or manual_control.idle(self.display) is not True:
            peer.sendall(b'UNCONFIRMED\n')
            return
        self.confirmed = True
        peer.sendall(b'QUIET\n')
