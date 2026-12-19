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
