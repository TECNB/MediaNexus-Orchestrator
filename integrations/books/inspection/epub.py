import hashlib
import json
import os
import posixpath
import re
import stat
import unicodedata
import zipfile
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit
from xml.etree import ElementTree as ET
from xml.sax.saxutils import escape


MIME = b'application/epub+zip'
CHAPTER = re.compile(r'^第\s*([0-9零〇一二三四五六七八九十百千万两]+)\s*[章节話话]')


class InvalidBook(ValueError):
    pass


def require(condition):
    if not condition:
        raise InvalidBook()


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def normalized(value):
    return ''.join(unicodedata.normalize('NFKC', value).casefold().split())


def number(label):
    match = CHAPTER.match(unicodedata.normalize('NFKC', label))
    if not match:
        return None
    digits = match[1].translate(str.maketrans('零〇一二三四五六七八九两', '001234567892'))
    require(len(digits) <= 12)
    total = partial = 0
    for char in digits:
        if char.isdigit():
            partial = partial * 10 + int(char)
        elif char == '万':
            total = (total + partial) * 10000
            partial = 0
        else:
            total += (partial or 1) * {'十': 10, '百': 100, '千': 1000}[char]
            partial = 0
    return total + partial


def local(base, href):
    url = urlsplit(href)
    path = unquote(url.path)
    require(not (url.scheme or url.netloc or path.startswith('/') or '\\' in path))
    member = posixpath.normpath(posixpath.join(posixpath.dirname(base), path)) if path else base
    require(not member.startswith('../'))
    return member, unquote(url.fragment)


def xml(archive, member):
    require(archive.getinfo(member).file_size <= 8 * 1024**2)
    raw = archive.read(member)
    require(b'<!ENTITY' not in raw.upper() and b'\0' not in raw)
    return ET.fromstring(raw)


def package(archive):
    roots = xml(archive, 'META-INF/container.xml').findall('.//{*}rootfile')
    require(len(roots) == 1)
    path = roots[0].attrib['full-path']
    root = xml(archive, path)
    require(root.tag.split('}')[-1] == 'package')
    fields = root.find('{*}metadata')
    require(fields is not None)
    info = {name: fields.findtext('{*}' + name, '').strip() for name in ('title', 'creator', 'language', 'identifier')}
    tags = {node.get('name') or node.get('property'): node.get('content') or node.text or ''
            for node in fields.findall('{*}meta')}
    info['series'] = tags.get('calibre:series') or tags.get('belongs-to-collection', '')
    info['volume'] = tags.get('calibre:series_index') or tags.get('group-position', '')
    return path, root, info


def validate_zip(archive):
    entries = archive.infolist()
    require(0 < len(entries) <= 25000 and sum(entry.file_size for entry in entries) <= 1024**3)
    names = set()
    for entry in entries:
        name = entry.filename.rstrip('/')
        require(name not in names and not {'', '.', '..'}.intersection(name.split('/')))
        require(':' not in name and '\\' not in name and not stat.S_ISLNK(entry.external_attr >> 16))
        require(not entry.flag_bits & 1 and entry.file_size <= 100 * 1024**2)
        require(name.lower() not in ('meta-inf/encryption.xml', 'meta-inf/signatures.xml'))
        names.add(name)
    require(archive.testzip() is None)
    first = entries[0]
    return (first.filename == 'mimetype' and first.compress_type == zipfile.ZIP_STORED
            and not first.extra and first.file_size == len(MIME) and archive.read(first) == MIME)


def text(node):
    return ''.join(node.itertext()).strip()


def read_page(archive, path):
    page = xml(archive, path)
    body = page.find('{*}body')
    require(body is not None)
    images = []
    for node in body.iter():
        tag = node.tag.split('}')[-1]
        require(tag not in ('script', 'iframe', 'object'))
        if tag in ('img', 'image'):
            href = node.get('src') or node.get('href') or node.get('{http://www.w3.org/1999/xlink}href')
            require(href and archive.getinfo(local(path, href)[0]).file_size > 0)
            images.append(local(path, href)[0])
    anchors = {node.get('id') for node in page.iter() if node.get('id')}
    headings = [node for node in body.iter() if node.tag.split('}')[-1] in ('h1', 'h2', 'h3', 'h4')
                and number(text(node)) is not None]
    heading = headings[0] if len(headings) == 1 else None
    label = text(heading) if heading is not None else ''
    if heading is not None:
        tail = heading.tail
        heading.clear()
        heading.tail = tail
    prose = text(body)
    require(prose or images)
    return label, digest(prose), anchors, len(images), bool(prose)


def links(archive, path):
    root = xml(archive, path)
    for point in root.findall('.//{*}navPoint'):
        caption = point.find('{*}navLabel/{*}text')
        target = point.find('{*}content')
        require(caption is not None and target is not None)
        yield text(caption), local(path, target.attrib['src']), target.attrib['src']
    for nav in root.findall('.//{*}nav'):
        if 'toc' in nav.get('{http://www.idpf.org/2007/ops}type', '').split() or nav.get('role') == 'doc-toc':
            for anchor in nav.findall('.//{*}a'):
                yield text(anchor), local(path, anchor.attrib['href']), anchor.attrib['href']


def repair_link(archive, edits, menu, entries, offset, pages, positions, by_label):
    caption, (missing, fragment), href = entries[offset]
    target = by_label.get(caption)
    if (not target or missing in pages or not 0 < offset < len(entries) - 1
            or (fragment and fragment not in pages[target][2])):
        return None
    for step in (-1, 1):
        neighbor, (path, anchor), _ = entries[offset + step]
        if (positions.get(path) != positions[target] + step or neighbor != pages[path][0]
                or (anchor and anchor not in pages[path][2])):
            return None
    raw = edits.get(menu) or archive.read(menu)
    pattern = rb'(<(?:[\w.-]+:)?(?:a|content)\s[^<>]*?\b(?:href|src)\s*=\s*["\'])' + re.escape(escape(href).encode()) + rb'(["\'])'
    relative = quote(posixpath.relpath(target, posixpath.dirname(menu) or '.'))
    replacement = relative + ('#' + quote(fragment) if fragment else '')
    fixed, count = re.subn(pattern, lambda match: match[1] + replacement.encode() + match[2], raw)
    if count != 1:
        return None
    edits[menu] = fixed
    return target


def read_book(archive):
    packaged = validate_zip(archive)
    opf, root, info = package(archive)
    manifest, menus = {}, []
    for item in root.findall('{*}manifest/{*}item'):
        path = local(opf, item.attrib['href'])[0]
        key = item.attrib['id']
        require(key not in manifest and archive.getinfo(path).file_size > 0)
        manifest[key] = path
        if 'nav' in item.get('properties', '').split() or item.get('media-type') == 'application/x-dtbncx+xml':
            menus.append(path)
    pages = {}
    for ref in root.findall('{*}spine/{*}itemref'):
        path = manifest[ref.attrib['idref']]
        require(path not in pages)
        pages[path] = read_page(archive, path)
    require(pages)
    return packaged, opf, info, pages, menus


def evidence(info, pages, checks):
    configured = os.getenv('BOOKS_EVIDENCE_ROOT')
    if not configured or not info['identifier']:
        return {}
    directory = Path(configured)
    require(directory.is_absolute() and directory.resolve(strict=True) == directory and directory.is_dir())
    base = directory / digest(info['identifier'])
    hashes = [page[1] for page in pages.values()]
    verified = {}
    reference = base.with_suffix('.epub')
    if reference.is_file() and not reference.is_symlink():
        with zipfile.ZipFile(reference) as archive:
            _, _, metadata, other, _ = read_book(archive)
        if (all(not info[key] or info[key] == metadata[key] for key in ('identifier', 'title', 'creator'))
                and hashes == [page[1] for page in other.values()]):
            checks.append('授权同版副本逐页文字一致；相同重号不作为独立依据')
            labels = [page[0] for page in other.values()]
            verified = metadata
        else:
            checks.append('授权副本与本书不一致，未采用')
            labels = []
    else:
        labels = []
    record = base.with_suffix('.json')
    if record.is_file() and not record.is_symlink() and record.stat().st_size <= 8 * 1024**2:
        data = json.loads(record.read_text('utf-8'))
        if (data.get('identifier') == info['identifier'] and data.get('bodyHashes') == hashes
                and data.get('provenance') and data.get('title') and data.get('creator')
                and all(not info[key] or info[key] == data[key] for key in ('title', 'creator'))):
            checks.append('已核对授权书目、版本标识和逐页文字摘要')
            if any(verified.get(key) and data.get(key) and verified[key] != data[key]
                   for key in ('title', 'creator', 'language')):
                checks.append('书目与授权副本信息冲突，未用于修复')
                return {}
            return {**verified, 'labels': labels, **data}
    return {**verified, 'labels': labels}


def replace_text(archive, edits, path, old, new, tags):
    if path not in edits:
        edits[path] = archive.read(path)
    before = ('>' + escape(old) + '<').encode()
    if edits[path].count(before) != 1 or not re.search(rb'<(?:[\w.-]+:)?(?:' + tags + rb')(?:\s[^<>]*)?' + re.escape(before), edits[path]):
        return False
    edits[path] = edits[path].replace(before, ('>' + escape(new) + '<').encode())
    return True


def classify(archive, opf, pages, menus, state, report):
    if state['source'] not in ('QUARK', 'KXO', 'ZLIBRARY'):
        return 'novels', None
    from ..manga.inventory import identifiers
    metadata = xml(archive, opf).find('{*}metadata')
    content = [page for path, page in pages.items() if path not in menus]
    illustrated = sum(bool(page[3]) for page in content)
    image_only = sum(bool(page[3]) and not page[4] for page in content)
    has_identity = (any(node.get('id') == 'KSBN' for node in metadata.findall('{*}identifier'))
                    or any('kxo.moe' in text(node).lower() for node in metadata.findall('{*}source')))
    fixed = any(node.get('property') == 'rendition:layout' and text(node) == 'pre-paginated'
                for node in metadata.findall('{*}meta'))
    comic = any(re.search('漫画|漫畫|comic|manga', text(node), re.I)
                for node in metadata.findall('{*}subject') + metadata.findall('{*}type'))
    if has_identity or state['source'] == 'KXO':
        if state['source'] == 'ZLIBRARY':
            return None, None
        try:
            (series, volume), kind = identifiers(archive)
        except (KeyError, ValueError, ET.ParseError):
            return None, None
        if (kind != 'OWNED' or not illustrated or illustrated * 2 < len(content)
                or (state['source'] == 'KXO' and state['itemId'] != f'KXO:{series}:{volume}')):
            return None, None
        report['checks'].append('漫画库：已核对漫画卷标、系列和图片页')
        return 'manga', [series, volume]
    chapters = [page for page in content if page[4] and page[0]]
    novel = any(re.search('小说|小說|novel|fiction', text(node), re.I)
                for node in metadata.findall('{*}subject') + metadata.findall('{*}type'))
    if (not fixed and not comic and menus and image_only * 2 < len(content)
            and (len(chapters) >= 2 or (novel and any(page[4] for page in content)))):
        report['checks'].append('小说库：已核对文字章节或小说分类、目录和阅读顺序')
        return 'novels', None
    return None, None


def summarize_warning(checks, label, items, limit=5):
    unique = list(dict.fromkeys(items))
    if not unique:
        return
    preview = '、'.join(unique[:limit])
    if len(unique) > limit:
        checks.append(f'{label}（共 {len(unique)} 处，示例：{preview} 等）')
    else:
        checks.append(f'{label}（共 {len(unique)} 处：{preview}）')


def inspect(archive, state, report):
    packaged, opf, info, pages, menus = read_book(archive)
    checks, changes, issues = report['checks'], report['changes'], report['issues']
    edits = {}
    report.update(documents=len(pages), images=sum(page[3] for page in pages.values()))
    checks.append('压缩包校验、阅读顺序、正文和图片引用已检查')
    target, identity = classify(archive, opf, pages, menus, state, report)
    if 'library' in state:
        require(state['library'] == target and state.get('comicIdentity') == identity)
    if not target:
        issues.append('无法确认书库类型或漫画卷标不受支持，未选择入库位置')
        return {}, [page[1] for page in pages.values()]
    state['library'] = target
    if identity:
        state['comicIdentity'] = identity
    manga = target == 'manga'
    if not packaged:
        edits['mimetype'] = MIME
        changes.append('封装标识缺失或格式不符 → 首项无压缩 EPUB 标识')
    if manga:
        require(report['images'])
    else:
        require(any(page[4] for path, page in pages.items() if path not in menus))
        if not menus:
            issues.append('没有可核对的目录')
    proof = evidence(info, pages, checks) if not manga else {}
    for key, name in (('title', '书名'), ('creator', '作者'), ('language', '语言')):
        if info[key] or not proof.get(key):
            continue
        raw = edits.get(opf) or archive.read(opf)
        closing = re.findall(rb'</(?:[\w.-]+:)?metadata\s*>', raw)
        if len(closing) == 1 and not ET.fromstring(raw).findall('{*}metadata/{*}' + key):
            field = f'<dc:{key} xmlns:dc="http://purl.org/dc/elements/1.1/">{escape(proof[key])}</dc:{key}>'
            edits[opf] = raw.replace(closing[0], field.encode() + closing[0])
            changes.append(f'缺失{name} → 按已核对的同版资料补齐')
            info[key] = proof[key]
    if not info['title']:
        issues.append('缺少书名，无法入库')
    missing_meta = [name for key, name in (('language', '语言'), ('identifier', '版本标识')) if not info[key]]
    if missing_meta:
        checks.append(f'元数据缺少{"、".join(missing_meta)}（不阻断入库）')
    positions = {path: index for index, path in enumerate(pages)}
    labels = [page[0] for page in pages.values()]
    numbers = [number(label) for label in labels]
    seen = set()
    duplicate_prose, chapter_jumps = [], []
    for index, (path, page) in enumerate(pages.items()):
        if numbers[index] is None:
            continue
        if page[1] in seen and page[4]:
            duplicate_prose.append(f'第 {index + 1} 项')
        seen.add(page[1])
        if not index or numbers[index - 1] is None or numbers[index] == numbers[index - 1] + 1:
            continue
        if numbers[index] == 1 and numbers[index - 1] != 1:
            continue
        expected = numbers[index - 1] + 1
        peers = proof.get('labels', [])
        if (index + 1 < len(numbers) and numbers[index + 1] == expected + 1 and len(peers) == len(numbers)
                and number(peers[index]) == expected and CHAPTER.sub('', peers[index]) == CHAPTER.sub('', page[0])
                and replace_text(archive, edits, path, page[0], peers[index], b'h[1-4]')):
            changes.append(f'第 {index + 1} 项标题编号 {numbers[index]} → {expected}（同版逐页文字、标题和前后顺序吻合）')
            numbers[index], labels[index] = expected, peers[index]
        else:
            chapter_jumps.append(f'第 {index + 1} 项（{numbers[index - 1]} → {numbers[index]}）')
    summarize_warning(checks, '章节文字重复（已保留两项）', duplicate_prose)
    summarize_warning(checks, '正文章节编号跳号（未删章）', chapter_jumps)
    by_label = {}
    for path, page in pages.items():
        if page[0]:
            by_label[page[0]] = path if page[0] not in by_label else None
    broken_links, order_or_dup, title_mismatch, toc_jumps, uncovered_pages = [], [], [], [], []
    for menu in menus:
        previous = -1
        previous_number = None
        targets = set()
        menu_broken = []
        entries = list(links(archive, menu))
        for offset, (caption, (path, anchor), _) in enumerate(entries):
            if path not in pages:
                path = repair_link(archive, edits, menu, entries, offset, pages, positions, by_label)
                if path:
                    changes.append(f'目录失效链接 → 第 {positions[path] + 1} 项（唯一标题、相邻跳转和阅读顺序吻合）')
            if path not in pages or (anchor and anchor not in pages[path][2]):
                menu_broken.append(caption or f'第 {offset + 1} 项')
                continue
            index = positions[path]
            current = number(caption)
            if index < previous or (path, anchor) in targets:
                order_or_dup.append(f'第 {index + 1} 项')
            targets.add((path, anchor))
            previous = index
            if current is not None and numbers[index] is not None and current != numbers[index]:
                if (0 < index < len(numbers) - 1 and numbers[index - 1] == numbers[index] - 1
                        and numbers[index + 1] == numbers[index] + 1
                        and CHAPTER.sub('', caption) == CHAPTER.sub('', labels[index])
                        and replace_text(archive, edits, menu, caption, labels[index], b'a|text')):
                    changes.append(f'第 {index + 1} 项目录编号 {current} → {numbers[index]}（跳转、正文标题与前后顺序吻合）')
                    current = numbers[index]
                else:
                    title_mismatch.append(f'第 {index + 1} 项（目录 {current} / 正文 {numbers[index]}）')
            if current is not None and previous_number is not None and current != previous_number + 1 and (current != 1 or previous_number == 1):
                toc_jumps.append(f'第 {index + 1} 项（{previous_number} → {current}）')
            previous_number = current
        if not targets:
            issues.append('目录没有有效跳转')
        else:
            broken_links.extend(menu_broken)
            covered = {path for path, _ in targets}
            for path, page in pages.items():
                if page[0] and path not in covered:
                    uncovered_pages.append(page[0])
    summarize_warning(checks, '目录个别失效条目', broken_links)
    summarize_warning(checks, '目录顺序或重复跳转', order_or_dup)
    summarize_warning(checks, '目录与正文标题编号不一致', title_mismatch)
    summarize_warning(checks, '目录编号跳号', toc_jumps)
    summarize_warning(checks, '部分带章节标题的文档未列入目录', uncovered_pages)
    return edits, [page[1] for page in pages.values()]


def rewrite(archive, edits, output):
    with zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED) as fixed:
        fixed.writestr('mimetype', MIME, zipfile.ZIP_STORED)
        for entry in archive.infolist():
            if entry.filename != 'mimetype':
                fixed.writestr(entry.filename, edits[entry.filename] if entry.filename in edits else archive.read(entry))
