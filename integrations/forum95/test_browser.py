import unittest
from unittest.mock import Mock, patch
import browser


class ReaderTest(unittest.TestCase):
    def test_listing_checks_navigation(self):
        link = browser.ORIGIN + '/forum.php?'
        page = f'''<tr><td></td><th><a href="{link}mod=forumdisplay&amp;fid=95">情色分享</a>
            <a href="{link}mod=viewthread&amp;tid=12">测试</a></th>
            <td>2026-12-18</td><td><a>7</a><em>1,000</em></td><td></td></tr>
            <a href="{link}fid=95&amp;typeid=716&amp;orderby=dateline&amp;page=2">下一页</a>'''
        self.assertEqual(browser.listing(page, 1), [dict(tid=12, day='2026-12-18', title='测试',
                                                        replies=7, views=1000)])
        self.assertIsNone(browser.listing(page, 2))
        notice = f'''<tr><td></td><th><a href="{link}mod=viewthread&amp;tid=99">公告</a></th>
            <td>2026-12-18</td><td></td><td></td></tr>'''
        self.assertEqual(browser.listing(notice + page, 1), browser.listing(page, 1))
        malformed = page.replace('测试', '公告测试').replace('<a>7</a><em>1,000</em>', '')
        self.assertIsNone(browser.listing(malformed + page, 1))

    def test_thread_and_first_post_only(self):
        page = '<a href="?tid=12"></a><div id="thread_subject"></div><td id="postmessage_1">main</td><td id="postmessage_2">reply</td>'
        self.assertEqual(browser.main_post(page, 12), 'main')
        self.assertIsNone(browser.main_post(page, 13))

    @patch('browser.time.sleep')
    def test_page_states(self, sleep):
        ui = Mock()
        for body, error in [('请先登录', browser.Login), ('Verify you are human', browser.Challenge),
                            ('Security verification · Ray ID · Cloudflare', browser.Challenge),
                            ('访问过于频繁', browser.Limited), ('', ValueError)]:
            ui.read.return_value = body
            with self.assertRaises(error) as raised:
                browser.visit(ui, 'test', lambda s: None)
            self.assertIs(type(raised.exception), error)

    @patch('browser.time.sleep')
    @patch('browser.Path')
    def test_attachment_failure_is_local_without_retry(self, path, sleep):
        path.return_value.iterdir.return_value = []
        ui = Mock()
        url = browser.urllib.parse.urlparse(browser.ORIGIN + '/forum.php?mod=attachment')
        ui.find_link.return_value = f'<a href="{url.geturl()}">a.txt</a>'
        ui.save_dialog.return_value = False
        for page, status in [('Security verification · Ray ID · Cloudflare', 424),
                             ('Not Found', 410), ('unavailable', 408)]:
            ui.reset_mock()
            ui.read.return_value = page
            with self.assertRaises(browser.AttachmentError) as caught:
                browser.attachment(ui, 'a.txt', url)
            self.assertEqual(caught.exception.args, (status,))
            ui.go.assert_not_called()
            ui.key.assert_called_once_with('Control_L', 'Shift_L', 'Return')
        ui.read.return_value = '请先登录'
        with self.assertRaises(browser.Login):
            browser.attachment(ui, 'a.txt', url)

    def test_wrong_attachment_is_never_clicked(self):
        ui = Mock()
        ui.find_link.return_value = f'<a href="{browser.ORIGIN}/forum.php?mod=attachment&amp;aid=2">a.txt</a>'
        url = browser.urllib.parse.urlparse(browser.ORIGIN + '/forum.php?mod=attachment&aid=1')
        with patch('browser.Path'), self.assertRaises(browser.AttachmentError):
            browser.attachment(ui, 'a.txt', url)
        ui.key.assert_not_called()
        ui.go.assert_not_called()

    @patch('browser.time.sleep')
    def test_two_save_dialogs_from_same_thread(self, sleep):
        import tempfile
        from pathlib import Path
        ui = Mock()
        links = {label: f'<a href="{browser.ORIGIN}/forum.php?mod=attachment&amp;aid={i}">{label}</a>'
                 for i, label in enumerate(['a.txt', 'b.txt'])}
        ui.read.return_value = ('<a href="?tid=12"></a><div id="thread_subject"></div>'
                                '<td id="postmessage_1">' + ''.join(links.values()) + '</td>')
        ui.find_link.side_effect = links.get
        ui.save_dialog.return_value = True
        hashes = iter(('a', 'b'))
        def save(path):
            path.write_text('ed2k://|file|demo.mp4|123|' + next(hashes)*32 + '|/', encoding='utf-16')
        ui.save_txt.side_effect = save
        with tempfile.TemporaryDirectory() as directory, patch('browser.Path', return_value=Path(directory)):
            self.assertEqual(len(browser.detail(ui,12)), 2)
            self.assertEqual(list(Path(directory).iterdir()), [])
            ui.go.assert_called_once_with(browser.THREAD + '12')
            self.assertEqual(ui.save_txt.call_count, 2)

    @patch('browser.time.sleep')
    def test_failed_save_does_not_strand_the_reader(self, sleep):
        ui = Mock()
        url = browser.urllib.parse.urlparse(browser.ORIGIN + '/forum.php?mod=attachment')
        ui.find_link.return_value = f'<a href="{url.geturl()}">a.txt</a>'
        ui.active.return_value = 33
        ui.save_dialog.return_value = True
        ui.save_txt.side_effect = RuntimeError()
        with patch('browser.Path') as path:
            path.return_value.iterdir.return_value = []
            for restored, error in [(True, browser.AttachmentError), (False, browser.Login)]:
                ui.cancel_save.return_value = restored
                with self.assertRaises(error):
                    browser.attachment(ui, 'a.txt', url)
                ui.cancel_save.assert_called_with(33)

    def test_focus_loss_pauses_without_navigation(self):
        import sys
        class FocusLost(RuntimeError):
            pass
        desktop = Mock(FocusLost=FocusLost)
        desktop.Desktop.side_effect = FocusLost()
        with patch.dict(sys.modules, {'desktop': desktop}), self.assertRaises(browser.Login):
            browser.Browser.run('/list', 1)
        desktop.Desktop.return_value.go.assert_not_called()

    def test_cancel_only_owned_dialog(self):
        import importlib.util
        from pathlib import Path
        spec = importlib.util.spec_from_file_location("desktop", Path(__file__).with_name("desktop.py"))
        module = importlib.util.module_from_spec(spec)
        with patch('ctypes.CDLL'):
            spec.loader.exec_module(module)
        ui = Mock(focus=10)
        ui.active.return_value = 21
        self.assertFalse(module.Desktop.cancel_save(ui, 20))
        ui.save_dialog.return_value = False
        self.assertFalse(module.Desktop.cancel_save(ui, 21))
        ui.key.assert_not_called()
        ui.save_dialog.return_value = True
        ui.active.side_effect = [21, 10]
        self.assertTrue(module.Desktop.cancel_save(ui, 21))
        ui.key.assert_called_once_with('Escape')
        self.assertEqual(ui.focus, 10)
