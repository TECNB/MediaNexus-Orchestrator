import unittest
from browser import rank


class Match(unittest.TestCase):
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
