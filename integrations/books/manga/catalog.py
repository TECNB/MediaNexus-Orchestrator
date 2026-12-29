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
    require(0 < len(value) <= 180 and not re.search(r'://|//|[?&=\\]|[\x00-\x1f\x7f]|@|cookie|token', value, re.I))
    return value


def remaining_bytes(visible, *, require_usage=False):
    normalized = unicodedata.normalize('NFKC', visible)
    compact = ''.join(normalized.split())
    labels = ('VIP開通日期', 'VIP期限至', 'VIP額度:每月', 'VIP每月額度:')
    if any(compact.count(label) != 1 for label in labels):
        return None
    positions = [compact.index(label) for label in labels]
    prompts = re.sub(r'(?m)(?:^|\t) *登錄郵箱: *(?=\t)', '|', normalized)
    prompts = re.sub(r'上次(?:登入|登錄|登录):|退出登录|退出登錄', '|', ''.join(prompts.split()))
    if positions != sorted(positions) or re.search('登入|登錄|登录', prompts):
        return None
    amount = r'([0-9]{1,8}\.[0-9])M'
    separators = r'[|,;。·、.()\[\]/-]*'
    vip = compact[positions[-1]:]
    quota = re.split('免費每月額度:|額外額度剩餘:', vip, maxsplit=1)[0]
    if quota.count('剩餘:') != 1:
        return None
    pair = re.match('VIP每月額度:' + amount + separators + '剩餘:' + amount + r'(?![a-zA-Z0-9])', quota)
    if not pair:
        return None
    total, left = map(Decimal, pair.groups())
    usage = compact[positions[2]:positions[3]]
    used = re.search(r'本月已(?:經|' + separators + ')用VIP額度:' + amount, usage)
    if compact.count('用VIP額度') != (1 if used else 0) or (require_usage and not used):
        return None
    if used:
        if Decimal(used[1]) + left != total:
            return None
        following = usage[used.end():]
        if '每月額度:' in usage or '剩餘:' in usage:
            if (compact.count('本月已用免費額度:') != 1 or compact.count('每月額度:') != 2
                    or usage.count('剩餘:') != 1 or compact.count('額外額度剩餘:') != 1):
                return None
            if (not re.search('本月已用免費額度:' + amount + r',\Z', usage[:used.start()])
                    or not re.match(',額外額度剩餘:' + amount + r'(?![a-zA-Z0-9])', vip[pair.end():])):
                return None
            other = re.fullmatch(r'(?![BbMm]|[iI][Bb])[A-Za-z]+[0-9]+每月額度:' + amount + ',剩餘:' + amount + ',',
                                 following)
            if not other or Decimal(other[2]) > Decimal(other[1]):
                return None
        elif re.match('[a-zA-Z0-9]', following):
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
        classified = re.sub(r'(?:\s*[\[【（(][^\]】）)]{1,24}[\]】）)])+\s*$', '', normalized).strip() or normalized
        if re.search('番外|特別篇|特别篇|外傳|外传', classified):
            group = 'EXTRA'
        elif re.search('[話话]|章節包|章节包', classified):
            group = 'CHAPTER'
        elif re.fullmatch(r'(?:第\s*\d+(?:\.\d+)?\s*卷|卷\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?\s*卷|全\s*一?\s*[卷冊册])', classified):
            group = 'VOLUME'
        else:
            group = 'EXTRA'
        sizes = re.findall(r'(?<![\d.])(\d{1,4}(?:\.\d{1,3})?)\s*M(?:B)?\b', row['description'], re.I)
        size = int(Decimal(sizes[0]) * 1024**2) if len(sizes) == 1 else None
        volumes[volume] = dict(itemId=f'KXO:{book}:{volume}', label=label, group=group, sizeBytes=size or None)
    require(volumes)
    return volumes


def apply_stock(volumes, stock):
    positions = {}
    for volume, entry in volumes.items():
        if entry['group'] == 'VOLUME':
            match = re.search(r'\d+', unicodedata.normalize('NFKC', entry['label']))
            if match:
                positions[volume] = int(match[0])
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
