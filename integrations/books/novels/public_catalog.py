import http.client
import json
import queue
import re
import threading
import time


HOST = 'lnovel.animes.garden'
RANKINGS = {'weekvisit': '周访问榜', 'monthvisit': '月访问榜', 'weekvote': '周票榜'}
MAX_BYTES = 2 * 1024 * 1024
TOTAL_SECONDS = 10
RANK_SECONDS = 4
MAX_BOOKS = 5
NUMBER = re.compile('[1-9][0-9]{0,11}')


def fetch(key, deadline):
    if key in RANKINGS:
        path = '/api/bili/top/' + key
    elif NUMBER.fullmatch(key):
        path = '/api/bili/novel/' + key
    else:
        raise ValueError('无效书目编号')
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError
    connection = http.client.HTTPSConnection(HOST, timeout=remaining)
    try:
        connection.request('GET', path, headers={'Accept': 'application/json', 'User-Agent': 'book-fetch/1.0'})
        with connection.getresponse() as response:
            if response.status != 200 or response.headers.get_content_type() != 'application/json':
                raise ValueError('非书目响应')
            body = response.read(MAX_BYTES + 1)
            if len(body) > MAX_BYTES:
                raise ValueError('书目响应过大')
            result = json.loads(body)
            if result.get('ok') is not True:
                raise ValueError('书目未确认')
            return result['data']
    finally:
        connection.close()


def collect(keys, deadline, parse):
    completed = queue.Queue()

    def run(key):
        try:
            value = parse(key, fetch(key, deadline))
        except Exception:
            value = None
        completed.put((key, value))

    for key in keys:
        threading.Thread(target=run, args=(key,), daemon=True).start()
    results = {}
    for _ in keys:
        try:
            key, value = completed.get(timeout=max(0, deadline - time.monotonic()))
        except queue.Empty:
            break
        if value is not None:
            results[key] = value
    return results


def text(value):
    if not isinstance(value, str) or re.search(r'[/\\@]|https?:|cookie|token|signature|password|[a-z0-9]{28,}', value, re.I):
        raise ValueError('无效书目信息')
    return ' '.join(value.split())[:160]


def metadata(entry):
    title = text(entry.get('name') or entry.get('title'))
    if not title:
        raise ValueError('缺少书名')
    authors = entry.get('authors') or entry.get('author') or []
    if not isinstance(authors, list):
        authors = [authors]
    names = [text(author.get('name', '') if isinstance(author, dict) else author) for author in authors[:10]]
    return title, '、'.join(filter(None, names))[:160]


def ranking(kind, entries):
    if isinstance(entries, dict):
        entries = entries.get('novels') or entries.get('items')
    if not isinstance(entries, list) or not entries:
        raise ValueError('榜单不可用')
    records = []
    for entry in entries:
        try:
            nid = str(entry.get('nid') or entry.get('id'))
            if NUMBER.fullmatch(nid):
                records.append((nid, *metadata(entry)))
        except (AttributeError, ValueError):
            continue
    if not records:
        raise ValueError('榜单格式无法识别')
    return records, len(records) != len(entries)


def book(nid, data):
    if str(data.get('nid', nid)) != nid:
        raise ValueError('书目编号不符')
    title, author = metadata(data)
    volumes = data['volumes']
    if not isinstance(volumes, list) or not 0 < len(volumes) <= 500:
        raise ValueError('无法确认分卷')
    editions = []
    for index, volume in enumerate(volumes):
        label = text(volume.get('name') or volume.get('title') or volume.get('volume'))
        if not label:
            raise ValueError('无法确认卷名')
        editions.append(dict(itemId=f'catalog:{nid}:{index}', label=label, language='', size='',
                             hasCover=False, claims=[], recommended=False))
    return dict(title=title, author=author, editions=editions)


def matches(query, title, author):
    return query.casefold() in (title + ' ' + author).casefold()


def unavailable(message):
    return dict(available=False, message=message, books=[])


def handle(action, payload):
    if action not in ('status', 'search') or payload.get('source') != 'LIGHT_NOVEL':
        raise ValueError('仅支持轻小说公开查目')
    expected = {'source', 'query'} if action == 'search' else {'source'}
    if set(payload) != expected:
        raise ValueError('无效书目请求')
    deadline = time.monotonic() + TOTAL_SECONDS
    if action == 'search':
        query = payload['query']
        if not isinstance(query, str) or not re.fullmatch(r'[^/\\\x00-\x1f\x7f]{1,100}', query) or query.strip() in ('', '.', '..'):
            raise ValueError('无效搜索词')
        query = query.strip()
        if query.isdecimal():
            if not NUMBER.fullmatch(query):
                return unavailable('请输入 1 至 12 位正整数书目编号。')
            books = collect([query], deadline, book)
            if not books:
                return unavailable('未能核实该编号的书目和分卷，请检查编号或稍后重试。')
            return dict(available=True, message='已按书目编号直查，仅供浏览。', books=[books[query]])

    charts = collect(RANKINGS, min(deadline, time.monotonic() + RANK_SECONDS), ranking)
    if action == 'status':
        return dict(available=bool(charts), partial=len(charts) != len(RANKINGS) or any(row[1] for row in charts.values()))
    if not charts:
        return unavailable('三个榜单均未能核实，请改用书目编号直查。')
    scope = '、'.join(name for key, name in RANKINGS.items() if key in charts)
    missing = '、'.join(name for key, name in RANKINGS.items() if key not in charts)
    message = f'检索范围：{scope}，不是全站搜索。'
    if missing:
        message += f'{missing}暂不可用，仅显示部分结果。'
    if any(row[1] for row in charts.values()):
        message += '部分榜单条目无法核实，已略过。'
    ids = list(dict.fromkeys(nid for key in RANKINGS if key in charts
                             for nid, title, author in charts[key][0] if matches(query, title, author)))
    if not ids:
        return dict(available=True, message=message, books=[])
    if len(ids) > MAX_BOOKS:
        message += f'仅核对前 {MAX_BOOKS} 部匹配作品。'
    selected = ids[:MAX_BOOKS]
    details = collect(selected, deadline, book)
    books = [details[nid] for nid in selected if nid in details
             and matches(query, details[nid]['title'], details[nid]['author'])]
    if not books:
        return unavailable(message + '榜单有匹配作品，但未能核实分卷，请稍后重试。')
    if len(books) < len(selected):
        message += '部分作品未能核实分卷，已略过。'
    return dict(available=True, message=message, books=books)
