"""SubHD 的可见浏览器，只接受后端传入的作品和字幕条目。"""
import json
import os
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
import re
from urllib.parse import quote


SITE = 'https://subhd.tv'
MAX_BYTES = 50 * 1024 * 1024


class Unavailable(Exception):
    pass


def normalized(text):
    return ''.join(c for c in text.casefold() if c.isalnum())


def season_label(n):
    digits = '零一二三四五六七八九'
    if not 0 < n < 100:
        return f'第{n}季'
    tens, units = divmod(n, 10)
    return '第' + (digits[tens] if tens > 1 else '') + ('十' if tens else '') + (digits[units] if units else '') + '季'


def rank(query, card):
    season = query['season']  # -1 表示电影
    title, release, info = card['name'], card['title'], card['summary']
    if not re.search('简体|繁体|中文|简中|繁中', info) or not title.strip():
        return None
    names = {normalized(s) for s in (query['title'], query['original'], query.get('keyword'), *query.get('aliases', [])) if s}
    base = re.sub(r'\s*第[一二三四五六七八九十零\d]+季$', '', title)
    if not normalized(base) or normalized(base) not in names:
        return None
    seasons = [int(s) for s in re.findall(r'(?i)(?<![a-z0-9])S(\d{1,2})(?!\d)', release)]
    if season in (-1, 1):
        years = re.findall(r'(?<!\d)(?:19|20)\d{2}(?!\d)', release)
        if query['year'] and years and query['year'] not in years:
            return None
    if season < 0:
        if base != title or seasons or re.search(r'第\d+[集话]|\bEP?\d{1,3}\b', release, re.I):
            return None
    else:
        if base != title and title[len(base):].strip() not in (season_label(season), f'第{season}季'):
            return None
        if seasons and set(seasons) != {season}:
            return None
        if base == title and not seasons and season != 1:
            return None
        if re.search(r'(?i)S\d+\s*[-~至]\s*S?\d+|全剧合集', release):
            return None
    target = query['version']
    for cut in (r'加长|extended', r'导演剪辑|director.s.cut', r'剧场版|theatrical'):
        if re.search(cut, release, re.I) and not re.search(cut, target, re.I):
            return None
    score = 0
    for tag, weight in [(r'blu[ .-]?ray|bdrip|蓝光', 12), (r'web[ .-]?(dl|rip)', 12),
                        ('2160p', 4), ('1080p', 4), ('720p', 4), ('x265|hevc', 1), ('x264|avc', 1)]:
        if re.search(tag, release, re.I) and re.search(tag, target, re.I):
            score += weight
    if season >= 0 and not re.search(r'(?i)S\d+E\d+|第\d+[集话]|\bEP?\d+\b', release):
        score += 30
    return score + 5 * bool(re.search('SRT|ASS|SSA|VTT', info, re.I)) + 2 * ('简体' in info)


CARDS = r'''() => {
  const rows = new Map();
  for (const a of document.querySelectorAll('a[href]')) {
    const path = a.getAttribute('href');
    if (!/^\/a\/[A-Za-z0-9]{6}$/.test(path) || rows.has(path)) continue;
    let card = a;
    for (let i=0; i<6 && card.parentElement; i++) {
      const parent = card.parentElement;
      if ([...parent.querySelectorAll('a[href^="/a/"]')].some(x=>x.getAttribute('href')!==path)) break;
      card = parent;
    }
    const links = [...card.querySelectorAll('a[href="'+path+'"]')].map(x=>x.innerText.trim()).filter(Boolean);
    const lines = card.innerText.split('\n').map(s=>s.trim()).filter(Boolean);
    const info = lines.find(s=>/简体|繁体|中文/.test(s) && /SRT|ASS|SSA|VTT|SUP/i.test(s) && !links.includes(s));
    if (links.length) rows.set(path, {id:path.slice(3), name:links[0],title:links.at(-1).slice(0,400),summary:(info||'').slice(0,120)});
  }
  return [...rows.values()];
}'''


def visit(page, path):
    response = page.goto(SITE + path, wait_until='domcontentloaded', timeout=12000)
    if not response or not response.ok or not page.url.startswith(SITE + '/'):
        raise Unavailable('SITE')
    return page.locator('body').inner_text()


def search(page, query):
    title = query['title'].strip()
    if not title or title in ('.', '..'):
        return []
    terms = list(query.get('terms') or [title, query['original']])
    if query['season'] > 1 and not query.get('keyword'):
        terms.insert(0, title + ' ' + season_label(query['season']))
    elif query['season'] >= 0 and not query.get('keyword'):
        terms.append(title + ' ' + season_label(query['season']))
    matches = {}
    deadline = time.monotonic() + 32
    for term in dict.fromkeys(terms):
        if not normalized(term) or time.monotonic() >= deadline:
            continue
        try:
            text = visit(page, '/search/' + quote(term, safe=''))
            count = re.search(r'搜索结果\s*共\s*(\d+)\s*条', text)
            if not count:
                raise Unavailable('SITE')
            cards = page.evaluate(CARDS)
            if int(count[1]) and not cards:
                raise Unavailable('SITE')
        except Unavailable:
            if matches:
                break
            raise
        for card in cards:
            score = rank(query, card)
            if score is not None:
                matches.setdefault(card['id'], (score, card))
        if len(matches) >= 3 or (matches and query['season'] < 0):
            break
    return [c for _, c in sorted(matches.values(), key=lambda pair: (-pair[0], pair[1]['id']))[:12]]


def download(page, query):
    code = query['id']
    if not re.fullmatch('[a-zA-Z0-9]{6}', code):
        raise Unavailable('INVALID')
    text = visit(page, '/a/' + code)
    heading = re.search(r'(?m)^([^\n]+) \(((?:19|20)\d{2})\)\s*\n(电影|电视|剧集)', text)
    if not heading or not heading[1].strip().startswith(query['name'].strip()):
        raise Unavailable('MISMATCH')
    if (query['season'] < 0) != (heading[3] == '电影'):
        raise Unavailable('MISMATCH')
    if query['year'] and query['season'] in (-1, 1) and heading[2] != query['year']:
        raise Unavailable('MISMATCH')
    with page.expect_popup(timeout=8000) as opened:
        page.get_by_role('button', name='下载字幕文件').first.click()
    popup = opened.value
    manual = False
    try:
        popup.wait_for_url(SITE + '/down/' + code, timeout=8000, wait_until='domcontentloaded')
        text = popup.locator('body').inner_text()
        if '今日下载次数已达上限' in text:
            raise Unavailable('DAILY')
        if '微信' in text and not popup.get_by_role('button', name='下载字幕文件').count():
            manual = True
            raise Unavailable('VERIFY')
        with popup.expect_download(timeout=15000) as pending:
            popup.get_by_role('button', name='下载字幕文件').first.click()
        item = pending.value
        try:
            path = item.path()
            if not path or path.stat().st_size > MAX_BYTES:
                raise Unavailable('SIZE')
            return item.suggested_filename, path.read_bytes()
        finally:
            item.delete()
    except BrowserError:
        text = '' if popup.is_closed() else popup.locator('body').inner_text()
        if '今日下载次数已达上限' in text:
            raise Unavailable('DAILY')
        if re.search('微信|验证码|扫码|验证后', text):
            manual = True
            raise Unavailable('VERIFY')
        raise
    finally:
        if not manual and not popup.is_closed():
            popup.close()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body, filename=''):
        self.send_response(status)
        if filename:
            self.send_header('X-Subtitle-Name', quote(filename, safe=''))
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        self.reply(200 if self.path == '/health' else 404, b'OK')

    def setup(self):
        self.request.settimeout(10)
        super().setup()

    def do_POST(self):
        try:
            length = int(self.headers.get('Content-Length', 0))
            if self.headers.get('Content-Type') != 'application/json' or not 0 < length <= 8192:
                raise Unavailable('INVALID')
            query = json.loads(self.rfile.read(length))
            if self.server.page.is_closed():
                self.server.page = self.server.page.context.new_page()
            for tab in self.server.page.context.pages:
                if tab != self.server.page and tab.url.startswith(SITE + '/down/'):
                    if re.search('微信验证|微信公众号|扫码验证|输入验证码', tab.locator('body').inner_text()):
                        raise Unavailable('VERIFY')
                    tab.close()
            if self.path == '/search':
                self.reply(200, json.dumps(search(self.server.page, query)).encode())
            elif self.path == '/download':
                name, body = download(self.server.page, query)
                self.reply(200, body, name)
            else:
                self.reply(404, b'INVALID')
        except Unavailable as e:
            self.reply(409, str(e).encode())
        except (KeyError, TypeError, ValueError, OSError, BrowserError):
            self.reply(502, b'SITE')


if __name__ == '__main__':
    from playwright.sync_api import sync_playwright, Error as BrowserError
    import signal
    # 由安装脚本发 TERM 时正常离开 Playwright 上下文，释放持久配置目录。
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    os.umask(0o077)
    with sync_playwright() as pw:
        context = pw.chromium.launch_persistent_context('/lab/profile', headless=False, accept_downloads=True,
            viewport={'width': 1280, 'height': 800}, locale='zh-CN', args=['--disable-dev-shm-usage'])
        context.set_default_timeout(6000)
        with HTTPServer((os.environ['SUBHD_BIND'], 8786), Handler) as server:
            server.page = context.pages[0] if context.pages else context.new_page()
            server.serve_forever()
