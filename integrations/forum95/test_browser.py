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
        for page, status in [('Security verification · Ray ID · Cloudflare', 424),
                             ('Not Found', 410), ('unavailable', 408)]:
            ui.reset_mock()
            ui.read.return_value = page
            with self.assertRaises(browser.AttachmentError) as caught:
                browser.attachment(ui, Mock())
            self.assertEqual(caught.exception.args, (status,))
            ui.go.assert_called_once()
        ui.read.return_value = '请先登录'
        with self.assertRaises(browser.Login):
            browser.attachment(ui, Mock())
