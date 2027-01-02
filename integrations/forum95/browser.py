"""Single private reader. Use the dedicated desktop and the current Chromium tab."""
import datetime
import glob
import http.server
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import sys
import socket
import subprocess
import html
import urllib.parse
import uuid
import time
import threading

ORIGIN = "https://www.sehuatang.org"
THREAD = ORIGIN + "/forum.php?mod=viewthread&tid="
LINK = re.compile(r'ed2k://\|file\|[^|\r\n]+\|[0-9]+\|[a-f0-9]{32}\|(?:h=[a-z2-7]+\|)?/', re.I)


class Login(Exception):
    pass


class AttachmentError(Exception):
    pass


class Challenge(Login):
    pass


class Limited(Login):
    pass


def text(fragment):
    return ' '.join(html.unescape(re.sub(r'<[^>]*>', ' ', fragment)).split())


def anchors(fragment):
    for href, title in re.findall(r'<a\b[^>]*href="([^"]+)"[^>]*>(.*?)</a>', fragment, re.S):
        url = urllib.parse.urlparse(html.unescape(href))
        if url.scheme != 'https' or url.netloc != 'www.sehuatang.org' or url.path != '/forum.php':
            continue
        yield text(title), dict(urllib.parse.parse_qsl(url.query)), url


def listing(fragment, page):
    rows = []
    for row in re.findall(r'<tr\b.*?</tr>', fragment, re.S):
        cells = [v for _, v in re.findall(r'<(td|th)\b[^>]*>(.*?)</\1>', row, re.S)]
        if len(cells) != 5 or '置顶' in row:
            continue
        links = list(anchors(cells[1]))
        posts = [(k, q['tid']) for k, q, _ in links
                 if q.get('mod') == 'viewthread' and q.get('tid', '').isdigit() and k]
        if not posts:
            continue
        title, tid = max(posts, key=lambda pair: len(pair[0]))
        nums = re.fullmatch(r'(\d+)\s+(\d+)', text(cells[3]).replace(',', ''))
        day = re.search(r'20\d\d-\d+-\d+', cells[2])
        # Discuz announcements also carry a thread link, but have no statistics or last post.
        if '公告' in row and not text(cells[3]) and not text(cells[4]) and not any(
                q.get('mod') == 'forumdisplay' for _, q, _ in links):
            continue
        if not nums or not day or not any(k == '情色分享' and q.get('fid') == '95'
                                         for k, q, _ in links):
            return None
        date = datetime.datetime.strptime(day[0], "%Y-%m-%d").date()
        rows.append(dict(tid=int(tid), title=title, day=date.isoformat(), views=int(nums[2]), replies=int(nums[1])))
    if rows and any(k == '下一页' and q.get('fid') == '95' and q.get('typeid') == '716'
                    and q.get('orderby') == 'dateline' and q.get('page') == str(page + 1)
                    for k, q, _ in anchors(fragment)):
        return rows
    return None


def main_post(fragment, tid):
    parts = fragment.split('id="postmessage_', 2)
    if len(parts) < 2 or 'id="thread_subject"' not in parts[0]:
        return None
    if not re.search(r'[?&;]tid=' + str(tid) + r'\b', parts[0]):
        return None
    return parts[1].partition('>')[2].partition('</td>')[0]


def visit(ui, url, parse):
    ui.go(url)
    for delay in (2.3, 2, 4):
        time.sleep(delay)
        fragment = ui.read()
        if 'logout' not in fragment and re.search(r'id="lsform"|id="loginform|name="password"', fragment):
            raise Login()
        result = parse(fragment)
        if result is not None:
            return result
        check_access(fragment)
    raise ValueError()


def check_access(fragment):
    head = text(fragment[:12000])
    if re.search('访问过于频繁|请求过于频繁|Too Many Requests', head, re.I):
        raise Limited()
    if (re.search('请完成安全验证|Verify you are human|Just a moment|验证您是真人|正在验证您', head, re.I)
            or ('cloudflare' in head.lower() and re.search('Ray ID|security verification', head, re.I))):
        raise Challenge()
    if re.search('您需要登录|请先登录|登录后才能|登录才能', head):
        raise Login()


def attachment(ui, label, url):
    directory = Path('/dev/shm/forum95-downloads')
    before = set(directory.iterdir())
    selection = ui.find_link(label)
    if not any(t == label and link == url for t, _, link in anchors(selection)):
        raise AttachmentError(408)
    ui.key("Control_L", "Shift_L", "Return")
    destination = None
    child = None
    for _ in range(48):
        time.sleep(.25)
        if destination is None and ui.save_dialog():
            destination = directory / (uuid.uuid4().hex + '.txt')
            child = ui.active()
            try:
                ui.save_txt(destination)
            except RuntimeError:
                # Only dismiss the same Chrome save dialog opened by this attachment.
                if ui.cancel_save(child):
                    raise AttachmentError(408) from None
                raise Login() from None
        files = [p for p in set(directory.iterdir()) - before if p.suffix.lower() == '.txt']
        if not files:
            continue
        if len(files) != 1 or (destination and files[0] != destination):
            raise AttachmentError(408)
        file = files[0]
        if file.is_symlink() or not file.is_file() or not 0 < file.stat().st_size <= 1024 * 1024:
            raise AttachmentError(408)
        try:
            data = file.read_bytes()
            encoding = 'utf-16' if data.startswith((bytes.fromhex('fffe'), bytes.fromhex('feff'))) else 'utf-8-sig'
            return LINK.findall(data.decode(encoding, errors='replace'))
        finally:
            file.unlink()
    if child is not None and ui.active() != ui.focus:
        if ui.cancel_save(child):
            raise AttachmentError(408)
        raise Login()
    # A download can navigate to a challenge even after a successful thread read.
    fragment = ui.read()
    try:
        check_access(fragment)
    except Challenge:
        raise AttachmentError(424) from None
    if "not found" in text(fragment).lower():
        raise AttachmentError(410)
    raise AttachmentError(408)


def detail(ui, tid):
    main = visit(ui, THREAD + str(tid), lambda s: main_post(s, tid))
    hrefs = ' '.join(html.unescape(x) for x in re.findall(r'href="([^"]+)"', main))
    found = LINK.findall(text(main) + ' ' + hrefs)
    if not found and not re.search('购买附件|售价|支付金钱|付费附件|购买主题|扣除积分|下载需支付|购买后', text(main)):
        files = dict.fromkeys((name, url) for name, q, url in anchors(main)
                              if q.get('mod') == 'attachment' and name.lower().endswith('.txt'))
        for index, (label, url) in enumerate(files):
            if index:
                # A download may leave its tab active. Confirm the original post before the next click.
                time.sleep(.6)
                if main_post(ui.read(), tid) is None:
                    raise AttachmentError(408)
            found.extend(attachment(ui, label, url))
    return list({x.split('|')[4].lower(): x for x in found}.values())


class Browser:
    def __init__(self):
        self.chrome = subprocess.Popen([
            glob.glob('/ms-playwright/chromium-*/chrome-linux-arm64/chrome')[0],
            '--disable-dev-shm-usage', '--no-sandbox', '--disable-sync', '--disable-background-networking',
            '--no-first-run', '--no-default-browser-check', '--disable-session-crashed-bubble',
            '--user-data-dir=/home/pwuser/.config/google-chrome-for-testing', '--start-maximized',
            '--restore-last-session', ORIGIN + '/'
        ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    @staticmethod
    def run(route, value):
        from desktop import Desktop, FocusLost
        if value <= 0 or (route == '/list' and value > 200):
            raise ValueError()
        ui = None
        try:
            ui = Desktop()
            if route == '/detail':
                return detail(ui, value)
            url = ORIGIN + '/forum.php?mod=forumdisplay&fid=95&filter=typeid&typeid=716&orderby=dateline&page='
            return visit(ui, url + str(value), lambda s: listing(s, value))
        except FocusLost:
            raise Login() from None
        finally:
            if ui is not None:
                ui.close()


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
            result = Browser.run(self.path, int(self.rfile.read(n)))
        except AttachmentError as reason:
            return self.send_error(reason.args[0])
        except Login as reason:
            return self.send_error(401, type(reason).__name__)
        except Exception:
            return self.send_error(502)
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Cache-Control','no-store')
        self.end_headers()
        self.wfile.write(json.dumps(result).encode())


if __name__ == '__main__' and '--reader-only' not in sys.argv:
    browser = Browser()
    def stop(*args):
        browser.chrome.terminate()
        browser.chrome.wait(timeout=12)
        raise SystemExit()
    signal.signal(signal.SIGTERM, stop)
    threading.Thread(target=lambda: os._exit(browser.chrome.wait() or 1),daemon=True).start()

if __name__ == '__main__':
    http.server.HTTPServer(('0.0.0.0',8788),Reader).serve_forever()
