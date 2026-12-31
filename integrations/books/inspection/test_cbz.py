import json
import stat
import tempfile
import unittest
import zipfile
from pathlib import Path

from . import cbz, epub


JPEG_PAGE = b'\xff\xd8\xff\xe0' + b'\x00' * 32 + b'\xff\xd9'
PNG_PAGE = b'\x89PNG\r\n\x1a\n' + b'\x00' * 24 + b'IEND\xaeB`\x82'
WEBP_BODY = b'WEBP' + b'VP8 ' + b'\x00' * 24
WEBP_PAGE = b'RIFF' + len(WEBP_BODY).to_bytes(4, 'little') + WEBP_BODY


def make_comic_epub(path):
    with zipfile.ZipFile(path, 'w') as archive:
        archive.writestr('mimetype', epub.MIME, compress_type=zipfile.ZIP_STORED)
        archive.writestr('META-INF/container.xml',
                         '<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>')
        archive.writestr('OEBPS/images/p1.jpeg', JPEG_PAGE)
        archive.writestr('OEBPS/images/p2.png', PNG_PAGE)
        archive.writestr('OEBPS/images/p3.webp', WEBP_PAGE)
        archive.writestr('OEBPS/text/p1.xhtml',
                         '<html><body><img src="../images/p1.jpeg"/></body></html>')
        archive.writestr('OEBPS/text/p2.xhtml',
                         '<html xmlns:xlink="http://www.w3.org/1999/xlink"><body>'
                         '<svg><image xlink:href="../images/p2.png"/></svg></body></html>')
        archive.writestr('OEBPS/text/p3.xhtml',
                         '<html><body><img src="../images/p3.webp"/></body></html>')
        archive.writestr('OEBPS/content.opf', '''<package>
            <metadata><title>葬送的芙莉莲 卷 01</title><identifier id="KSBN">2000004210019</identifier></metadata>
            <manifest>
              <item id="t1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
              <item id="t2" href="text/p2.xhtml" media-type="application/xhtml+xml"/>
              <item id="t3" href="text/p3.xhtml" media-type="application/xhtml+xml"/>
              <item id="i1" href="images/p1.jpeg" media-type="image/jpeg"/>
              <item id="i2" href="images/p2.png" media-type="image/png"/>
              <item id="i3" href="images/p3.webp" media-type="image/webp"/>
            </manifest>
            <spine>
              <itemref idref="t1"/>
              <itemref idref="t2"/>
              <itemref idref="t3"/>
            </spine>
        </package>''')


class CbzConversionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()

    def test_lossless_epub_to_cbz_preserves_order_bytes_meta_cover_and_modes(self):
        src = self.root / 'vol1.epub'
        make_comic_epub(src)
        series_dir = self.root / '葬送的芙莉莲'
        out = series_dir / '卷01.cbz'
        meta = {
            'source': 'KXO',
            'seriesId': '42',
            'volumeId': '1001',
            'title': '葬送的芙莉莲',
            'label': '卷 01',
            'sourceSha256': 'a' * 64,
        }

        summary = cbz.convert_to_cbz(src, out, meta)
        self.assertEqual(summary['pageCount'], 3)
        self.assertTrue(out.is_file())
        self.assertEqual(list(series_dir.glob('*.part')), [])
        self.assertEqual(stat.S_IMODE(series_dir.stat().st_mode), 0o775)
        self.assertEqual(stat.S_IMODE(out.stat().st_mode), 0o664)

        with zipfile.ZipFile(out) as archive:
            names = archive.namelist()
            self.assertEqual(names, ['0001.jpg', '0002.png', '0003.webp', 'kxo-meta.json'])
            for info in archive.infolist():
                self.assertEqual(info.compress_type, zipfile.ZIP_STORED)
            self.assertEqual(archive.read('0001.jpg'), JPEG_PAGE)
            self.assertEqual(archive.read('0002.png'), PNG_PAGE)
            self.assertEqual(archive.read('0003.webp'), WEBP_PAGE)
            loaded = cbz.read_meta(archive)
            self.assertEqual(loaded, {**meta, 'pageCount': 3})

        cover = series_dir / 'cover.jpg'
        self.assertTrue(cover.is_file())
        self.assertEqual(cover.read_bytes(), JPEG_PAGE)
        self.assertEqual(stat.S_IMODE(cover.stat().st_mode), 0o664)

        # Second volume must not overwrite existing cover
        cover.write_bytes(b'existing-cover')
        out2 = series_dir / '卷02.cbz'
        summary2 = cbz.convert_to_cbz(src, out2, {**meta, 'volumeId': '1002', 'label': '卷 02'})
        self.assertIsNone(summary2['cover'])
        self.assertEqual(cover.read_bytes(), b'existing-cover')


if __name__ == '__main__':
    unittest.main()
