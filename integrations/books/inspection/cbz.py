from contextlib import suppress
import json
import os
import posixpath
import tempfile
import zipfile
from pathlib import Path

from .epub import local, require, xml


XLINK_HREF = '{http://www.w3.org/1999/xlink}href'
IMAGE_EXTS = {'.jpg': '.jpg', '.jpeg': '.jpg', '.png': '.png', '.webp': '.webp', '.gif': '.gif'}
COVER_NAMES = ('cover.jpg', 'cover.jpeg', 'cover.png', 'cover.webp')


def _detect_ext(member, data):
    ext = posixpath.splitext(member)[1].lower()
    if ext in IMAGE_EXTS:
        return IMAGE_EXTS[ext]
    if data.startswith(b'\xff\xd8\xff'):
        return '.jpg'
    if data.startswith(b'\x89PNG\r\n\x1a\n'):
        return '.png'
    if len(data) >= 12 and data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        return '.webp'
    if data.startswith((b'GIF87a', b'GIF89a')):
        return '.gif'
    return '.jpg'


def _extract_pages(archive):
    roots = xml(archive, 'META-INF/container.xml').findall('.//{*}rootfile')
    require(len(roots) == 1)
    opf_path = roots[0].attrib['full-path']
    package = xml(archive, opf_path)
    require(package.tag.split('}')[-1] == 'package')

    manifest = {}
    for item in package.findall('{*}manifest/{*}item'):
        item_id = item.attrib['id']
        href = local(opf_path, item.attrib['href'])[0]
        media_type = (item.get('media-type') or '').lower()
        manifest[item_id] = (href, media_type)

    pages = []
    expected_refs = 0
    for ref in package.findall('{*}spine/{*}itemref'):
        href, media_type = manifest[ref.attrib['idref']]
        if media_type.startswith('image/'):
            expected_refs += 1
            data = archive.read(href)
            require(len(data) > 0)
            pages.append((href, data))
            continue
        doc = xml(archive, href)
        body = doc.find('{*}body')
        require(body is not None)
        for node in body.iter():
            tag = node.tag.split('}')[-1]
            if tag not in ('img', 'image'):
                continue
            src = node.get('src') or node.get('href') or node.get(XLINK_HREF)
            require(src)
            expected_refs += 1
            img_member = local(href, src)[0]
            data = archive.read(img_member)
            require(len(data) > 0)
            pages.append((img_member, data))

    require(len(pages) > 0 and len(pages) == expected_refs)
    return pages


def _atomic_write_bytes(target, data, mode=0o664):
    temp_path = None
    try:
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix='.', suffix='.part', delete=False) as temp:
            temp_path = Path(temp.name)
            temp.write(data)
            temp.flush()
            os.fsync(temp.fileno())
        os.chmod(temp_path, mode)
        os.replace(temp_path, target)
        temp_path = None
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)


def read_meta(archive):
    entry = archive.getinfo('kxo-meta.json')
    require(0 < entry.file_size <= 64 * 1024)
    data = json.loads(archive.read(entry).decode('utf-8'))
    require(isinstance(data, dict))
    return data


def convert_to_cbz(epub_path, output_cbz, meta):
    epub_path = Path(epub_path)
    output_cbz = Path(output_cbz)
    require(not epub_path.is_symlink() and epub_path.is_file())
    require(not output_cbz.is_symlink())

    with zipfile.ZipFile(epub_path) as archive:
        pages = _extract_pages(archive)

    output_cbz.parent.mkdir(parents=True, exist_ok=True)
    with suppress(PermissionError):
        os.chmod(output_cbz.parent, 0o775)

    meta_payload = {
        'source': meta['source'],
        'seriesId': str(meta['seriesId']),
        'volumeId': str(meta['volumeId']),
        'title': meta.get('title') or '',
        'label': meta.get('label') or '',
        'sourceSha256': meta['sourceSha256'],
        'pageCount': len(pages),
    }

    temp_path = None
    try:
        with tempfile.NamedTemporaryFile(dir=output_cbz.parent, prefix='.', suffix='.part', delete=False) as temp:
            temp_path = Path(temp.name)
        with zipfile.ZipFile(temp_path, 'w', compression=zipfile.ZIP_STORED) as out:
            for index, (member, data) in enumerate(pages, start=1):
                ext = _detect_ext(member, data)
                out.writestr(f'{index:04d}{ext}', data, compress_type=zipfile.ZIP_STORED)
            out.writestr('kxo-meta.json', json.dumps(meta_payload, ensure_ascii=False).encode('utf-8'),
                         compress_type=zipfile.ZIP_STORED)
        with temp_path.open('rb') as handle:
            os.fsync(handle.fileno())
        os.chmod(temp_path, 0o664)
        os.replace(temp_path, output_cbz)
        temp_path = None
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)

    cover_path = None
    if not any((output_cbz.parent / name).exists() for name in COVER_NAMES):
        first_member, first_data = pages[0]
        cover_path = output_cbz.parent / ('cover' + _detect_ext(first_member, first_data))
        _atomic_write_bytes(cover_path, first_data, mode=0o664)

    return {'pageCount': len(pages), 'cover': str(cover_path) if cover_path else None}
