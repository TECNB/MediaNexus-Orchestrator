import re
import unicodedata
from decimal import Decimal
from collections import Counter
from urllib.parse import parse_qs, urlsplit


def require(condition):
    if not condition:
        raise ValueError('漫画来源暂不可用，请核对授权、分卷和书架')


def book_id(value):
    require(isinstance(value, str) and re.fullmatch('[1-9][0-9]{0,11}', value))
    return value


def text(value):
    value = ' '.join(value.split())
    require(0 < len(value) <= 180 and not re.search(r'://|[?&=]|[/\\]|@|cookie|token', value, re.I))
    return value


def remaining_bytes(visible, *, require_usage=False):
    compact = ''.join(unicodedata.normalize('NFKC', visible).split())
    labels = ('VIP開通日期', 'VIP期限至', 'VIP額度:每月', 'VIP每月額度:')
    if any(compact.count(label) != 1 for label in labels):
        return None
    positions = [compact.index(label) for label in labels]
    prompts = re.sub(r'上次(?:登入|登錄|登录):|退出登录|退出登錄', '|', compact)
    if positions != sorted(positions) or re.search('登入|登錄|登录', prompts):
        return None
    quota = re.split('免費每月額度:|額外額度剩餘:', compact[positions[-1]:], maxsplit=1)[0]
    if quota.count('剩餘:') != 1:
        return None
    values = re.findall(r'VIP每月額度:([0-9]{1,8}\.[0-9])M[|,;。·、.()\[\]/-]*剩餘:([0-9]{1,8}\.[0-9])M(?![a-zA-Z0-9])', compact)
    if len(values) != 1:
        return None
    total, left = map(Decimal, values[0])
    usage = compact[positions[2]:positions[3]]
    used = re.findall(r'本月已[|,;。·、.()\[\]/-]*用VIP額度:([0-9]{1,8}\.[0-9])M(?![a-zA-Z0-9])', usage)
    if require_usage and not used:
        return None
    if len(used) != compact.count('用VIP額度') or len(used) > 1 or (used and Decimal(used[0]) + left != total):
        return None
    return int(left * 1024**2) if left <= total else None


def parse_volumes(book, rows):
    require(isinstance(rows, list))
    volumes = {}
    seen = set()
    for row in rows:
        require(isinstance(row, dict) and isinstance(row.get('links'), list)
                and isinstance(row.get('disabled'), bool))
        volume = book_id(row.get('volume'))
        require(volume not in seen)
        seen.add(volume)
        matched = False
        for href in row['links']:
            require(isinstance(href, str))
            link = urlsplit(href)
            if link.scheme != 'https' or link.netloc != 'kxo.moe' or link.path != '/getdownurl.php':
                continue
            query = parse_qs(link.query, keep_blank_values=True)
            if query.get('mobi') == ['2'] and query.get('vip') == ['0']:
                require(query.get('b') == [book] and query.get('v') == [volume])
                matched = True
        if row['disabled'] or (row['links'] and not matched):
            continue
        require(isinstance(row.get('label'), str) and isinstance(row.get('description'), str))
        label = text(row['label'])
        normalized = unicodedata.normalize('NFKC', label)
        if re.search('番外|特別篇|特别篇|外傳|外传', normalized):
            group = 'EXTRA'
        elif re.search('[話话]|章節包', normalized):
            group = 'CHAPTER'
        elif re.fullmatch(r'(?:第\s*\d+\s*卷|卷\s*\d+|\d+\s*卷)', normalized):
            group = 'VOLUME'
        else:
            raise ValueError('无法核实分卷类型')
        sizes = re.findall(r'(?<![\d.])(\d{1,4}(?:\.\d{1,3})?)\s*M(?:B)?\b', row['description'], re.I)
        size = int(Decimal(sizes[0]) * 1024**2) if len(sizes) == 1 else None
        volumes[volume] = dict(itemId=f'KXO:{book}:{volume}', label=label, group=group, sizeBytes=size or None)
    require(volumes)
    return volumes


def apply_stock(volumes, stock):
    positions = {volume: int(re.search(r'\d+', unicodedata.normalize('NFKC', entry['label']))[0])
                 for volume, entry in volumes.items() if entry['group'] == 'VOLUME'}
    numbers = Counter(positions.values())
    for volume, entry in volumes.items():
        entry['stock'] = 'UNKNOWN' if stock is None else stock.get(volume, 'MISSING')
        if volume in positions:
            position = positions[volume]
            if numbers[position] > 1 or (stock is not None and f'position:{position}' in stock
                                        and entry['stock'] != 'OWNED'):
                entry['stock'] = 'AMBIGUOUS'
    return list(volumes.values())


def parse_rows(book, rows, stock):
    return apply_stock(parse_volumes(book, rows), stock)
