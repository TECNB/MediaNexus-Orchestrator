import ipaddress
import os
import select
import socket
import socketserver
import time


HOSTS = {'ZLIBRARY': 'zh.z-library.sk', 'KXO': 'kxo.moe'}


class Tunnel(socketserver.StreamRequestHandler):
    timeout = 6
    rbufsize = 0

    def handle(self):
        host = HOSTS[os.environ['BOOKS_BROWSER_SOURCE']]
        line = self.rfile.readline(256)
        if line != f'CONNECT {host}:443 HTTP/1.1\r\n'.encode():
            self.wfile.write(b'HTTP/1.1 403 Forbidden\r\n\r\n')
            return
        for count in range(32):
            header = self.rfile.readline(2048)
            if header == b'\r\n':
                break
            if not header.endswith(b'\r\n'):
                return
        else:
            return
        address = socket.gethostbyname(host)
        if not ipaddress.ip_address(address).is_global:
            return
        with socket.create_connection((address, 443), timeout=8) as upstream:
            self.wfile.write(b'HTTP/1.1 200 Connection Established\r\n\r\n')
            peers = {self.connection: upstream, upstream: self.connection}
            deadline = time.monotonic() + 180
            while time.monotonic() < deadline:
                readable, _, _ = select.select(list(peers), [], [], 30)
                if not readable:
                    return
                for peer in readable:
                    chunk = peer.recv(65536)
                    if not chunk:
                        return
                    peers[peer].sendall(chunk)


class Gateway(socketserver.ThreadingTCPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):
        pass


if __name__ == '__main__':
    with Gateway((socket.gethostbyname('books-egress'), 3128), Tunnel) as gateway:
        gateway.serve_forever()
