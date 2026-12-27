import http.client
import json
import os
import socket
import sys


def check(module, authenticated=True):
    connection = http.client.HTTPConnection(socket.gethostbyname('books-ingress'), 8786, timeout=15)
    try:
        headers = {'Authorization': 'Bearer ' + os.environ['BOOKS_WORKER_TOKEN']} if authenticated else {}
        connection.request('POST', '/execute', json.dumps(dict(module=module, action='status', payload={})), headers)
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
