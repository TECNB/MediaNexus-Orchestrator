"""Synthetic SQLite check; never opens the production database."""
import json
import sqlite3
import unittest
from restore_subscriptions import prepare, activate


class RestoreTest(unittest.TestCase):
    def test_prepare_activate_preserve_disabled_rules_and_exact_video_gaps(self):
        db = sqlite3.connect(':memory:')
        db.row_factory = sqlite3.Row
        db.executescript('''
          CREATE TABLE bangumi(id INTEGER PRIMARY KEY,rss_link TEXT,title_raw TEXT,group_name TEXT,season INT,
            season_offset INT,episode_offset INT,downloader_id TEXT,episode_type TEXT,filter TEXT,
            deleted INT,archived INT,needs_review INT,title_aliases TEXT);
          CREATE TABLE rssitem(id INT,url TEXT,aggregate INT,enabled INT,downloader_id TEXT);
          CREATE TABLE plugin_kv(id INTEGER PRIMARY KEY,plugin_id TEXT,key TEXT,value TEXT,updated_at TEXT,
            UNIQUE(plugin_id,key));
        ''')
        for id, enabled in ((16, True), (17, False)):
            db.execute('INSERT INTO bangumi VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)',
                       (id, f'https://synthetic.invalid/{id}', 'Raw', 'Group', 1, 0, 0,
                        'migration-disabled', 'episode', '', 1, 1, 1))
            db.execute('INSERT INTO rssitem VALUES (?,?,0,0,?)', (id, f'https://synthetic.invalid/{id}', 'migration-disabled'))
            db.execute('INSERT INTO plugin_kv(plugin_id,key,value) VALUES (?,?,?)', ('migration-block', f'ani-rule-{id}',
                       json.dumps({'sourceEnabled': enabled, 'abBangumiId': id, 'original': {
                           'tmdb': {'id': 123, 'name': 'Synthetic'}, 'season': 1, 'offset': 0, 'notDownload': [1.0], 'match': [],
                           'exclude': ['720[Pp]', '合集']}})))
        plan = [{'rule_id': 16, 'tmdb_id': 123, 'season': 1, 'episode_offset': 0,
                 'existing_episodes': [1, 2, 3, 5], 'blocked_reason': None}]
        db.execute('UPDATE bangumi SET season_offset=1 WHERE id=16')
        with self.assertRaisesRegex(AssertionError, 'target season'):
            prepare(db, plan, 'medianexus-handoff')
        db.execute('UPDATE bangumi SET season_offset=0 WHERE id=16')
        prepare(db, plan, 'medianexus-handoff')
        self.assertEqual(db.execute('SELECT enabled FROM rssitem WHERE id=16').fetchone()[0], 0)
        policy = json.loads(db.execute("SELECT value FROM plugin_kv WHERE key='migration-policy:16'").fetchone()[0])
        self.assertEqual(policy['existing_episodes'], [1, 2, 3, 5])
        self.assertEqual(policy['excluded_original_episodes'], [1])
        with self.assertRaisesRegex(AssertionError, 'binding'):
            activate(db, plan, set())
        db.execute("UPDATE bangumi SET filter='' WHERE id=16")
        with self.assertRaisesRegex(AssertionError, 'snapshot'):
            activate(db, plan, {16})
        db.execute("UPDATE bangumi SET filter='720[Pp],合集' WHERE id=16")
        self.assertEqual(activate(db, plan, {16}), [16])
        self.assertEqual(db.execute('SELECT deleted,archived,needs_review FROM bangumi WHERE id=16').fetchone()[:], (0, 0, 0))
        self.assertEqual(db.execute('SELECT enabled FROM rssitem WHERE id=17').fetchone()[0], 0)
        disabled_plan = [{**plan[0], 'rule_id': 17}]
        with self.assertRaisesRegex(AssertionError, 'originally enabled'):
            prepare(db, disabled_plan, 'medianexus-handoff')
        self.assertEqual(db.execute('SELECT downloader_id FROM bangumi WHERE id=17').fetchone()[0], 'migration-disabled')


if __name__ == '__main__':
    unittest.main()
