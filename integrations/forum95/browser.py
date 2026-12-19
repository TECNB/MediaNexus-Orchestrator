"""Single private reader. Chromium uses an inherited pipe, with no debugging listener."""
import datetime
import glob
import http.server
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import tempfile
import time
import threading

ORIGIN = "https://www.sehuatang.org"
THREAD = ORIGIN + "/forum.php?mod=viewthread&tid="
LINK = re.compile(r'ed2k://\|file\|[^|\r\n]+\|[0-9]+\|[a-f0-9]{32}\|(?:h=[a-z2-7]+\|)?/', re.I)


class Login(Exception):
    pass


class Browser:
    def __init__(self):
        rx, tx = os.pipe()
        rd, wr = os.pipe()
        # Map only the child ends to the Chromium protocol descriptors.
        self.chrome = subprocess.Popen([
            "bash", "-c", f'exec 3<&{rx} 4>&{wr}; exec "$@"', "chrome",
            glob.glob('/ms-playwright/chromium-*/chrome-linux-arm64/chrome')[0],
            "--no-sandbox", "--disable-dev-shm-usage", "--disable-sync", "--no-first-run",
            "--no-default-browser-check", "--disable-session-crashed-bubble", "--start-maximized",
            "--remote-debugging-pipe", "--restore-last-session",
            "--user-data-dir=/home/pwuser/.config/google-chrome-for-testing", ORIGIN
        ], pass_fds=(rx, wr), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        os.close(rx)
        os.close(wr)
        self.pipe = os.fdopen(tx, 'wb', buffering=0)
        self.read = rd
        self.buffer = bytearray()
        self.sequence = 0
        self.session = None

    def call(self, method, **params):
        self.sequence += 1
        request = dict(id=self.sequence, method=method, params=params)
        if self.session and method.startswith(('Page.', 'Runtime.')):
            request['sessionId'] = self.session
        self.pipe.write(json.dumps(request).encode() + b'\0')
        while True:
            while 0 not in self.buffer:
                block = os.read(self.read, 65536)
                if not block:
                    raise EOFError()
                self.buffer.extend(block)
            end = self.buffer.index(0)
            data = json.loads(self.buffer[:end])
            del self.buffer[:end+1]
            if data.get('id') == self.sequence:
                return data['result']

    def js(self, expression):
        result = self.call('Runtime.evaluate', expression=expression, returnByValue=True)
        return result['result'].get('value')

    def open(self, url, selector):
        self.call('Page.navigate', url=url)
        for delay in [1.8, 2, 4, 6]:
            time.sleep(delay)
            state = self.js("""(()=>{
              if(location.origin!=='https://www.sehuatang.org')return 'wait';
              if(document.querySelector('.enter-btn')||!document.querySelector('a[href*=logout]'))return 'login';
              return location.href===%s && document.querySelector(%s)?'ok':'wait'
            })()""" % (json.dumps(url), json.dumps(selector)))
            if state == 'ok':
                return
            if state == 'login' and delay >= 4:
                raise Login()
        raise ValueError()

    def listing(self, page):
        if not 1 <= page <= 200:
            raise ValueError()
        self.open(ORIGIN + '/forum.php?mod=forumdisplay&fid=95&filter=typeid&typeid=716&orderby=dateline&page=' + str(page),
                  '#threadlisttableid')
        result = self.js("""(()=>{
          const rows=[];
          for(const row of document.querySelectorAll('#threadlisttableid tbody[id^=normalthread_]')){
            const a=row.querySelector('th a.s.xst, th a.xst');
            const date=row.querySelector('td.by em span');
            const text=e=>e?.innerText.trim()||'';
            const num=s=>Number(s.replaceAll(',',''));
            if (!a || !date) return null;
            const q=new URL(a.href).searchParams;
            rows.push({tid:Number(q.get('tid')),title:text(a),
              day:(date.title||date.querySelector('[title]')?.title||text(date)).slice(0,10),
              category:text(row.querySelector('th em a')),views:num(text(row.querySelector('td.num em'))),
              replies:num(text(row.querySelector('td.num a')))});
          }
          let next=document.querySelector('a.nxt');
          const q=next && new URL(next.href).searchParams;
          return {rows,next:q && q.get('typeid')==='716' && q.get('orderby')==='dateline' ? Number(q.get('page')) : 0}
        })()""")
        if not result or not result['rows'] or result['next'] != page+1:
            raise ValueError()
        for r in result['rows']:
            if not r['tid'] or not r['title'] or r['category'] != '情色分享' or min(r['views'], r['replies']) < 0:
                raise ValueError()
            datetime.date.fromisoformat(r['day'])
            del r['category']
        return result['rows']

    def detail(self, tid):
        if tid <= 0:
            raise ValueError()
        self.open(THREAD + str(tid), '[id^=postmessage_]')
        data = self.js("""(()=>{
          const body=document.querySelector('[id^=postmessage_]');
          const links=[...body.querySelectorAll('a[href]')];
          const attachments=links.filter(a=>a.origin===location.origin &&
            new URL(a.href).searchParams.get('mod')==='attachment' && /[.]txt$/i.test(a.innerText.trim()));
          return {text:body.innerText+' '+links.map(a=>a.href).join(' '),
            files:/购买附件|售价|支付金钱/.test(body.innerText)?[]:attachments.map(a=>a.href)};
        })()""")
        found = LINK.findall(data['text'])
        if not found:
            for url in dict.fromkeys(data['files']):
                with tempfile.TemporaryDirectory(dir='/dev/shm') as temp:
                    self.call('Browser.setDownloadBehavior', behavior='allow', downloadPath=temp)
                    try:
                        nav = self.call('Page.navigate', url=url, referrer=THREAD+str(tid))
                        if not nav.get('isDownload'):
                            raise ValueError()
                        for _ in range(40):
                            time.sleep(.25)
                            files = [f for f in Path(temp).iterdir() if f.suffix.lower()=='.txt']
                            if files:
                                break
                        if len(files)!=1 or files[0].stat().st_size > 1024*1024:
                            raise ValueError()
                        found.extend(LINK.findall(files[0].read_text(errors='replace')))
                    finally:
                        self.call('Browser.setDownloadBehavior', behavior='default')
        return list({x.split('|')[4].lower():x for x in found}.values())

    def run(self, route, value):
        tab = self.call('Target.createTarget', url='about:blank')['targetId']
        try:
            self.session = self.call('Target.attachToTarget', targetId=tab, flatten=True)['sessionId']
            return self.listing(value) if route == '/list' else self.detail(value)
        finally:
            self.session = None
            self.call('Target.closeTarget', targetId=tab)


class Reader(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        peer = self.client_address[0]
        if not ipaddress.ip_address(peer).is_loopback and peer != socket.gethostbyname('oracle-medianexus-orchestrator'):
            return self.send_error(403)
        if self.path not in ('/list','/detail') or self.headers.get('Content-Type') != 'text/plain':
            return self.send_error(400)
        try:
            n = int(self.headers['Content-Length'])
            if not 0 < n <= 12:
                raise ValueError()
            result = browser.run(self.path, int(self.rfile.read(n)))
        except Login:
            return self.send_error(401)
        except Exception:
            return self.send_error(502)
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Cache-Control','no-store')
        self.end_headers()
        self.wfile.write(json.dumps(result).encode())


if __name__ == '__main__':
    browser = Browser()
    def stop(*args):
        browser.chrome.terminate()
        browser.chrome.wait(timeout=12)
        raise SystemExit()
    signal.signal(signal.SIGTERM, stop)
    threading.Thread(target=lambda: os._exit(browser.chrome.wait() or 1),daemon=True).start()
    http.server.HTTPServer(('0.0.0.0',8787),Reader).serve_forever()
