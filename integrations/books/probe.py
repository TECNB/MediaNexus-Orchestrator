import http.client
import json
import os
import socket
import sys


def check(module, authenticated=True, payload=None):
    bind = os.environ.get('BOOKS_WORKER_BIND', '127.0.0.1')
    host = '127.0.0.1' if bind == '0.0.0.0' else (socket.gethostbyname(bind) if bind == 'books-ingress' else bind)
    port = int(os.environ.get('BOOKS_WORKER_PORT', '8786'))
    connection = http.client.HTTPConnection(host, port, timeout=15)
    try:
        headers = {'Authorization': 'Bearer ' + os.environ['BOOKS_WORKER_TOKEN']} if authenticated else {}
        connection.request('POST', '/execute', json.dumps(dict(module=module, action='status', payload=payload or {})), headers)
        response = connection.getresponse()
        if not authenticated:
            return response.status == 403
        return response.status == 200 and json.loads(response.read(8192))['available'] is True
    finally:
        connection.close()


if __name__ == '__main__':
    try:
        ready = check('inspection', False) and check('inspection')
        if '--source' in sys.argv:
            ready = ready and check('quark')
    except Exception:
        ready = False
    sys.exit(0 if ready else 1)
