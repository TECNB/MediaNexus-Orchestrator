import unittest
from unittest.mock import MagicMock, patch
from browser import search, rank, download, Unavailable


class Match(unittest.TestCase):
    def test_alias_search(self):
        query = dict(title='我的出走日记', original='나의 해방일지', year='2022', season=1, version='1080p',
                     aliases=['我的解放日志'], terms=['我的出走日记','我的解放日志'])
        card = dict(name='我的解放日志', title='My.Liberation.Notes.S01.1080p', summary='简体 SRT', id='123abc')
        page = MagicMock()
        page.evaluate.side_effect = [[card], [card, dict(card, id='456abc'), dict(card, id='789abc')]]
        with patch('browser.visit', return_value='搜索结果 共 3 条') as visit:
            self.assertEqual(3, len(search(page, query)))
            self.assertEqual(2, visit.call_count)
        self.assertIsNone(rank(query, dict(card, name='我的解放日志外传')))
        self.assertIsNone(rank(query, dict(card, title='My.Liberation.Notes.S02')))
        manual = dict(query, keyword='其他译名', terms=['其他译名'])
        page.evaluate.side_effect = [[dict(card, name='其他译名')]]
        with patch('browser.visit', return_value='搜索结果 共 1 条') as visit:
            self.assertEqual(1, len(search(page, manual)))
            self.assertEqual(1, visit.call_count)

    def test_daily_limit(self):
        page = MagicMock()
        popup = page.expect_popup.return_value.__enter__.return_value.value
        popup.is_closed.return_value = False
        popup.locator.return_value.inner_text.return_value = '今日下载次数已达上限，请明天再来。'
        query = dict(id='abc123', name='剧', year='2026', season=1)
        with patch('browser.visit', return_value='剧 (2026)\n电视'), patch('browser.BrowserError', RuntimeError, create=True):
            with self.assertRaisesRegex(Unavailable, 'DAILY'):
                download(page, query)
        popup.expect_download.assert_not_called()
        popup.close.assert_called_once()

    def test_same_title_film(self):
        query = dict(title='少年法庭', original='소년심판', year='2022', season=1, version='1080p')
        card = dict(name='少年法庭', title='Juvenile.Court.1973.20p.WEBRip', summary='简体 SRT')
        self.assertIsNone(rank(query, card))
        self.assertIsNotNone(rank(query, dict(card, title='官方字幕')))
        self.assertIsNotNone(rank(dict(query, season=2), dict(card, title='Show.S02.2024')))

    def test_season_and_movie(self):
        query = dict(title='绝命毒师', original='Breaking Bad', year='2008', season=1, version='1080p.BluRay')
        card = dict(name='绝命毒师 第一季', title='Breaking.Bad.S01.BluRay', summary='简体 ASS')
        score = rank(query, card)
        self.assertGreater(score, rank(query, dict(card, title='Breaking.Bad.S01E02.BluRay')))
        for changes in [dict(name='绝命毒师 第二季'), dict(name='绝命毒师制作纪录片'), dict(title='Show.S02'),
                        dict(title='Show.S01-05'), dict(summary='英语 SRT')]:
            self.assertIsNone(rank(query, dict(card, **changes)))
        anime = dict(query, title='这个美术社大有问题！')
        package = dict(card, name='这个美术社大有问题', title='[BDRip][简繁中文字幕]')
        self.assertIsNotNone(rank(anime, package))
        self.assertIsNone(rank(dict(anime, season=2), package))
        movie = dict(query, title='Day of the Dead', season=-1)
        release = dict(card, name='Day of the Dead', title='Day.of.the.Dead.2008.1080p.BluRay')
        self.assertIsNone(rank(movie, dict(release, title='Day.of.the.Dead.1985.1080p.BluRay')))
        self.assertGreater(rank(movie, release), rank(movie, dict(release, title='Day.of.the.Dead.2008.WEB-DL')))
