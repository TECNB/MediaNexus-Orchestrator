"""One-time, two-phase adoption of originally enabled Ani rules; never downloads or moves files.

Run against the configured AB database only after deploying this repository's plugin.
The plan is a private local JSON array: rule_id, tmdb_id, season, episode_offset,
existing_episodes, blocked_reason. Existing episodes must come from completed videos,
not Ani progress counts. Prepare while feeds are disabled, bind identities through
MediaNexus, then activate only the independently verified bound rule IDs.
"""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3

FIELDS = ('rss_link', 'title_raw', 'group_name', 'season', 'season_offset', 'episode_offset', 'downloader_id', 'filter', 'title_aliases')


def decode(value):
    return json.loads(value)


def legacy(db, rule_id):
    row = db.execute("SELECT value FROM plugin_kv WHERE plugin_id='migration-block' AND key=?",
                     ('ani-rule-' + str(rule_id),)).fetchone()
    assert row is not None, 'missing original subscription'
    mapping = decode(row[0])
    assert mapping['sourceEnabled'] is True and mapping['abBangumiId'] == rule_id, 'not originally enabled'
    return mapping['original']


def feed_for(db, rule):
    urls = [part.strip() for part in rule['rss_link'].split(',') if part.strip()]
    assert len(urls) == 1, 'multiple RSS sources require a separate plan'
    feeds = db.execute('SELECT * FROM rssitem WHERE url=?', (urls[0],)).fetchall()
    assert len(feeds) == 1 and not feeds[0]['aggregate'], 'RSS relationship changed'
    others = db.execute('SELECT id,rss_link FROM bangumi WHERE id<>?', (rule['id'],)).fetchall()
    assert not any(urls[0] in [v.strip() for v in row['rss_link'].split(',')] for row in others), 'shared RSS'
    return feeds[0]


def policy_for(rule, original, plan):
    episodes = plan['existing_episodes']
    assert isinstance(episodes, list) and all(type(v) is int and v > 0 for v in episodes), 'invalid video evidence'
    excluded = original.get('notDownload') or []
    assert all(isinstance(v, (int, float)) and int(v) == v for v in excluded), 'non-integer exclusions'
    return {'rule': {field: rule[field] for field in FIELDS},
            'existing_episodes': sorted(set(episodes)),
            'excluded_original_episodes': [int(v) for v in excluded],
            'original_episode_offset': int(original.get('offset') or 0),
            'blocked_reason': plan.get('blocked_reason'),
            'tmdb_id': int(plan['tmdb_id'])}


def prepare(db, plans, downloader):
    for plan in plans:
        rule_id = plan['rule_id']
        original = legacy(db, rule_id)
        tmdb = original['tmdb']
        tmdb_id = tmdb['id'] if isinstance(tmdb, dict) else tmdb
        assert int(tmdb_id) == int(plan['tmdb_id']) and int(original['season']) == plan['season'], 'identity changed'
        assert not original.get('match'), 'nonempty include policy requires explicit migration'
        rule = db.execute('SELECT * FROM bangumi WHERE id=?', (rule_id,)).fetchone()
        assert rule is not None and rule['episode_type'] == 'episode', 'not a regular episode rule'
        assert rule['season'] + (rule['season_offset'] or 0) == plan['season'], 'actual target season changed'
        feed = feed_for(db, rule)
        assert not feed['enabled'] and rule['deleted'] and rule['archived'], 'prepare requires the original paused rule'
        assert rule['downloader_id'] in ('migration-disabled', downloader), 'downloader changed'
        exclusions = original.get('exclude') or []
        assert all(isinstance(v, str) and ',' not in v for v in exclusions), 'unsupported native exclusion syntax'
        assert type(plan['episode_offset']) is int, 'invalid offset'
        aliases = plan.get('title_aliases', [])
        assert isinstance(aliases, list) and all(isinstance(v, str) and v for v in aliases), 'invalid aliases'
        db.execute('UPDATE bangumi SET downloader_id=?,episode_offset=?,filter=?,title_aliases=? WHERE id=?',
                   (downloader, plan['episode_offset'], ','.join(exclusions), json.dumps(aliases, ensure_ascii=False), rule_id))
        db.execute('UPDATE rssitem SET downloader_id=? WHERE id=?', (downloader, feed['id']))
        updated = db.execute('SELECT * FROM bangumi WHERE id=?', (rule_id,)).fetchone()
        policy = policy_for(updated, original, plan)
        policy['rss_id'] = feed['id']
        key = 'migration-policy:' + str(rule_id)
        db.execute("INSERT INTO plugin_kv(plugin_id,key,value,updated_at) VALUES ('medianexus-bridge',?,?,?) "
                   'ON CONFLICT(plugin_id,key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at',
                   (key, json.dumps(policy, ensure_ascii=False), datetime.now(timezone.utc).isoformat()))
    return [p['rule_id'] for p in plans]


def activate(db, plans, bound_ids):
    enabled = []
    for plan in plans:
        rule_id = plan['rule_id']
        legacy(db, rule_id)
        if plan.get('blocked_reason'):
            continue
        assert rule_id in bound_ids, 'server binding not verified'
        rule = db.execute('SELECT * FROM bangumi WHERE id=?', (rule_id,)).fetchone()
        feed = feed_for(db, rule)
        row = db.execute("SELECT value FROM plugin_kv WHERE plugin_id='medianexus-bridge' AND key=?",
                         ('migration-policy:' + str(rule_id),)).fetchone()
        assert row is not None, 'missing existing-video protection'
        policy = decode(row[0])
        assert not policy.get('blocked_reason') and policy['rule'] == {field: rule[field] for field in FIELDS}, 'policy snapshot changed'
        assert policy['existing_episodes'] == sorted(set(plan['existing_episodes'])), 'video evidence changed'
        db.execute('UPDATE bangumi SET deleted=0,archived=0,needs_review=0 WHERE id=?', (rule_id,))
        db.execute('UPDATE rssitem SET enabled=1 WHERE id=?', (feed['id'],))
        enabled.append(rule_id)
    return enabled


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('phase', choices=('prepare', 'activate'))
    parser.add_argument('--database', required=True, type=Path)
    parser.add_argument('--plan', required=True, type=Path)
    parser.add_argument('--backup', required=True, type=Path)
    parser.add_argument('--downloader', default='medianexus-handoff')
    parser.add_argument('--bound-rules', type=Path)
    args = parser.parse_args()
    plans = json.loads(args.plan.read_text())
    assert plans and len({p['rule_id'] for p in plans}) == len(plans), 'duplicate or empty plan'
    assert args.database.is_file() and not args.backup.exists(), 'database or unique backup unavailable'
    args.backup.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with sqlite3.connect(args.database) as db:
        db.row_factory = sqlite3.Row
        with sqlite3.connect(args.backup) as backup:
            db.backup(backup)
        args.backup.chmod(0o600)
        db.execute('BEGIN IMMEDIATE')
        if args.phase == 'prepare':
            selected = prepare(db, plans, args.downloader)
        else:
            assert args.bound_rules is not None, 'verified server binding evidence required'
            selected = activate(db, plans, set(json.loads(args.bound_rules.read_text())))
        db.commit()
    print(json.dumps({'phase': args.phase, 'rule_ids': selected, 'no_download_calls': True}))


if __name__ == '__main__':
    main()
