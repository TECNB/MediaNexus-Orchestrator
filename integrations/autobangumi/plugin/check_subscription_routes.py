"""Real SDK/host isolated database check; no external HTTP or real downloads."""
import asyncio
from copy import deepcopy
import json
import logging
import os
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch
from uuid import uuid4

ROOT = Path(__file__).resolve().parent
BOOT = tempfile.TemporaryDirectory(prefix='ab-subscription-check-', dir=os.environ.get('PI_SCRATCH_DIR'))
os.chdir(BOOT.name)
Path('data').mkdir()
Path('config').mkdir()
sys.path.insert(0, str(Path(os.environ['AB_SRC']).resolve()))

import httpx
from fastapi import APIRouter, FastAPI
from sqlmodel import SQLModel, select
from sqlalchemy.exc import SQLAlchemyError
from ab_sdk import points
from module.conf import settings
from module.database import Database
from module.models import Bangumi, RSSItem, Torrent
from module.models.plugin_kv import PluginKV
from module.models.config import Plugins
from module.plugin import host
from module.plugin.loader import discover
from module.plugin.manager import PluginManager

PREFIX = '/api/v1/plugins/medianexus-bridge'


def dump(row):
    return row.model_dump(mode='json')


async def rows(model):
    async with Database() as db:
        return [dump(row) for row in (await db.session.execute(select(model))).scalars().all()]


async def all_tables():
    async with Database() as db:
        return {table.name: [dict(row) for row in (await db.session.execute(select(table))).mappings()]
                for table in SQLModel.metadata.sorted_tables}


async def check_migration_guard():
    from types import SimpleNamespace
    from unittest.mock import Mock
    from ab_sdk.ingest import AddRequest, BangumiInfo, TorrentInfo
    import importlib
    module = importlib.import_module('ab_plugin_medianexus_bridge.medianexus_bridge')
    rule = Bangumi(id=835, official_title='Offset Test', title_raw='Offset Test', season=1,
                   episode_offset=-12, rss_link='https://synthetic.invalid/rss', downloader_id='medianexus-handoff')
    async with Database() as db:
        await db.begin_write()
        db.session.add(rule)
        db.session.add(PluginKV(plugin_id='migration-block', key='ani-rule-835', value='{}'))
        await db.session.commit()
    policy = {'rule': {field: getattr(rule, field) for field in (
        'rss_link', 'title_raw', 'group_name', 'season', 'season_offset', 'episode_offset', 'downloader_id', 'filter', 'title_aliases')},
        'existing_episodes': [1], 'excluded_original_episodes': [], 'original_episode_offset': 0, 'blocked_reason': None, 'rss_id': 935}
    class KV:
        async def get(self, key):
            assert key == 'migration-policy:835'
            return policy
        async def set(self, key, value):
            raise AssertionError('rejected release must not create a context')
    plugin = module.MediaNexusBridge(SimpleNamespace(kv=KV()))
    bangumi = BangumiInfo(id=835, official_title='Offset Test', title_raw='Offset Test', season=1)
    def torrent(number):
        return TorrentInfo(name='Offset Test [' + str(number) + ']', url='https://synthetic.invalid/torrent', rss_id=935)
    assert await plugin.migration_rejection(torrent(13), bangumi) == 'migration episode already exists'
    assert await plugin.migration_rejection(torrent(14), bangumi) is None
    assert await plugin.migration_rejection(torrent(12), bangumi) == 'migration canonical episode invalid'
    request = AddRequest(bangumi=bangumi, torrents=(torrent(13),), save_path='/tmp', category='Bangumi')
    bound = Mock(side_effect=AssertionError('rejected release reached network'))
    with patch.object(plugin, 'rule_bound', bound):
        try:
            await plugin.capture_release(request)
        except ValueError as rejected:
            assert str(rejected) == 'migration episode already exists'
        else:
            raise AssertionError('existing episode accepted')
    bound.assert_not_called()
    assert not (await plugin.filter_migrated_release(torrent(13), None, bangumi)).accept
    policy['original_episode_offset'] = -20
    policy['excluded_original_episodes'] = [-6]
    assert await plugin.migration_rejection(torrent(14), bangumi) == 'migration original episode excluded'
    policy['blocked_reason'] = 'unresolved mapping'
    assert await plugin.migration_rejection(torrent(14), bangumi) == 'migration policy blocked'
    policy['blocked_reason'] = None
    policy['rule']['episode_offset'] = -11
    assert await plugin.migration_rejection(torrent(14), bangumi) == 'migration rule snapshot mismatch'
    policy['rule']['episode_offset'] = -12
    policy['existing_episodes'] = [True]
    assert await plugin.migration_rejection(torrent(14), bangumi) == 'migration policy missing or invalid'
    policy = None
    assert await plugin.migration_rejection(torrent(14), bangumi) == 'migration policy missing or invalid'


async def check_backfill(routes):
    with patch('urllib.request.build_opener') as build:
        opened = build.return_value.open
        opened.return_value.__enter__.return_value.read.return_value = b'<rss><channel/></rss>'
        assert routes.read_releases('https://mikanani.me/RSS/Search?searchstr=猫+%E7%8C%AB%20A%2BB&x=1') == []
        assert opened.call_args.args[0].full_url == 'https://mikanani.me/RSS/Search?searchstr=%E7%8C%AB+%E7%8C%AB%20A%2BB&x=1'

    from types import SimpleNamespace
    rule = SimpleNamespace(season=1, episode_offset=0, official_title='FX战士久留美', title_raw='FX战士久留美', title_aliases=[], dpi=None, subtitle=None, group_name='Nix-Raws',
                           rss_link='https://mikanani.me/RSS/Bangumi?bangumiId=4059&subgroupid=1')
    def feed(rows):
        return ('<rss><channel>' + ''.join(
            f'<item><title>{title}</title><enclosure url="magnet:?xt=urn:btih:{key * 40}"/></item>'
            for title, key in rows) + '</channel></rss>').encode()
    source = feed([(f'[Nix-Raws] FX战士久留美 [{i:02}][1080p][简繁内封]', 'a') for i in [*range(1, 10), 11]])
    groups = b'<a href="/RSS/Bangumi?bangumiId=4059&amp;subgroupid=2"></a><a href="/RSS/Bangumi?bangumiId=4059&amp;subgroupid=3"></a>'
    other = feed([('[Low] FX战士久留美 - 10 [720p][简体]', 'b'),
                  ('[Raw] FX战士久留美 - 10 [1080p][10bit]', 'c'),
                  ('[Mix] FX战士久留美 S02E10 [1080p][简繁内封]', 'd'),
                  ('[Mix] FX战士久留美 [01-10][1080p][简繁内封]', 'd'),
                  ('[Mix] FX战士久留美 [10月新番][1080p][简繁内封]', 'd'),
                  ('[Mix] FX战士久留美 OVA [10][1080p][简繁内封]', 'd'),
                  ('[Same] FX战士久留美 - 10 [1080p][简体]', 'e')])
    best = feed([('[LoliHouse] FX战士久留美 - 10 [1080p][简繁内封]', 'f'),
                 ('[Other] FX战士久留美 - 10 [1080p][简繁内封]', 'a')])
    responses = {rule.rss_link: source, 'https://mikanani.me/Home/Bangumi/4059': groups,
                 rule.rss_link[:-1] + '2': other, rule.rss_link[:-1] + '3': best}
    with patch.object(routes, 'fetch_feed_bytes', side_effect=responses.__getitem__) as fetch:
        catalog = []
        results = await routes.backfill_choices(rule, [], [10, 12], catalog)
        assert len(catalog) == 10 and catalog[0]['episode'] == 1 and catalog[0]['eligible']
        assert results[0]['resolution'] and results[0]['subtitle']
        assert fetch.call_count == 4
        assert results[0]['group'] == 'LoliHouse' and results[0]['btih'] == 'f' * 40, results
        assert results[1] == {'episode': 12, 'status': 'NOT_FOUND'}
    with patch.object(routes, 'fetch_feed_bytes', side_effect=responses.__getitem__) as fetch:
        waiting = await routes.backfill_choices(rule, [], [10], allow_other=False)
        assert waiting[0]['status'] == 'NOT_FOUND' and fetch.call_count == 1
    responses[rule.rss_link[:-1] + '3'] = best.replace(b'url="magnet:?xt=urn:btih:aaaa', b'length="800000000" url="magnet:?xt=urn:btih:aaaa')
    with patch.object(routes, 'fetch_feed_bytes', side_effect=responses.__getitem__):
        assert (await routes.backfill_choices(rule, [], [10]))[0]['group'] == 'Other'
    wrong = [('[Nix-Raws] 其他作品 - 10 [1080p][简繁内封]', 'magnet:?xt=urn:btih:' + 'b'*40),
             ('[Old] FX战士久留美 - 10 [1080p][简繁内封]', 'magnet:?xt=urn:btih:' + 'c'*40)]
    assert not routes.parse_releases(rule, wrong, 'HISTORY')
    assert not routes.parse_releases(rule, wrong[:1], 'OTHER')
    assert not routes.parse_releases(rule, wrong[1:], 'CURRENT')
    history = [('[Nix-Raws] FX战士久留美 - 10 [720p][简体]', 'magnet:?xt=urn:btih:' + 'b'*40)]
    with patch.object(routes, 'fetch_feed_bytes', side_effect=OSError):
        results = await routes.backfill_choices(rule, history, [10, 12])
        assert results[0]['source'] == 'HISTORY' and results[1]['status'] == 'FAILED'
    rule.rss_link = 'https://mikanani.me/RSS/Bangumi?bangumiId=4059'
    with patch.object(routes, 'fetch_feed_bytes', return_value=best):
        results = await routes.backfill_choices(rule, history, [10])
        assert results[0]['source'] == 'HISTORY'
    rule.rss_link = 'https://synthetic.invalid/feed'
    assert not routes.parse_releases(rule, wrong, 'CURRENT')

    # Negative-offset continuous numbering allows S01E{raw} when raw > -episode_offset
    cont_rule = SimpleNamespace(
        season=3, episode_offset=-48, official_title='药屋少女的呢喃 第三季',
        title_raw='药屋少女的呢喃 第三季', title_aliases=['药师少女的独语'], dpi=None, subtitle=None,
        group_name='喵萌奶茶屋', rss_link='https://mikanani.me/RSS/Bangumi?bangumiId=4106&subgroupid=382'
    )
    cont_rows = [('[Nix-Raws] 药屋少女的呢喃 第三季 / 药师少女的独语 第三季 / 薬屋のひとりごと 第3期 / Kusuriya no Hitorigoto S01E60 [CR WEB-DL 1080p AVC AAC][简繁内封]',
                  'magnet:?xt=urn:btih:' + 'e' * 40)]
    parsed_cont = routes.parse_releases(cont_rule, cont_rows, 'OTHER')
    assert len(parsed_cont) == 1 and parsed_cont[0][0] == 12, parsed_cont

    # Mikan /RSS/Search rules discover other subgroups via title search RSS
    search_groups = routes.mikan_groups(
        'https://mikanani.me/RSS/Search?searchstr=Nix+Raws+Black+Clover', '黑色五叶草')
    assert search_groups == ['https://mikanani.me/RSS/Search?searchstr=%E9%BB%91%E8%89%B2%E4%BA%94%E5%8F%B6%E8%8D%89'], search_groups


async def check():
    settings.plugins = Plugins.model_validate({'allow_unsigned': True,
        'enabled': {'medianexus-bridge': True},
        'options': {'medianexus-bridge': {'key': 'synthetic-only'}}})
    candidates, errors = discover(builtin_root=Path(BOOT.name) / 'none', local_root=ROOT,
                                  entry_point_group='subscription-check-none')
    assert not errors
    async with Database() as db:
        await db.create_table()
        await db.run_migrations()
        session_type = type(db.session)
    manager = PluginManager(settings, registry=host.get_registry(),
                            discover_fn=lambda: (candidates, []), data_root=Path(BOOT.name) / 'plugins')
    await manager.start()
    host.set_runner(manager.runner)
    try:
        assert any(s.id == 'medianexus-bridge' and s.state == 'active' for s in manager.statuses())
        entry = host.get_registry().providers(points.API_ROUTER)['medianexus-bridge/subscription-routes']
        router = entry.factory()
        import importlib
        await check_backfill(importlib.import_module('ab_plugin_medianexus_bridge.subscription_routes'))
        assert isinstance(router, APIRouter)
        from types import SimpleNamespace
        from module.core.plugin_routes import PluginRoutes
        from module.api.plugin_routes import router as host_router
        from module.api.deps import get_context
        from module.security.api import get_current_user
        routes = PluginRoutes(host.get_registry(), manager.breaker)
        routes.sync()
        assert 'medianexus-bridge' in routes.plugin_ids()
        app = FastAPI()
        app.include_router(host_router, prefix='/api/v1')
        app.dependency_overrides[get_context] = lambda: SimpleNamespace(plugin_routes=routes)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://isolated') as anonymous:
            assert (await anonymous.get(PREFIX + '/legacy')).status_code == 401
        app.dependency_overrides[get_current_user] = lambda: object()
        rule = Bangumi(id=831, official_title='Synthetic Show', title_raw='Old raw', season=3,
                       episode_offset=-12, rss_link='https://old.invalid/feed', enabled=False,
                       archived=True, needs_review=True, group_name='Old group', dpi='720p',
                       subtitle='Old subtitle', source='Old source')
        feed = RSSItem(id=941, name='Synthetic feed', url='https://old.invalid/feed',
                       parser='tmdb', enabled=False, aggregate=False)
        torrent = Torrent(name='Synthetic history [01]', url='magnet:?xt=urn:btih:' + 'a' * 40,
                          bangumi_id=831)
        mapping = {'sourceId': 'synthetic-source', 'abBangumiId': 831, 'sourceEnabled': True,
                   'original': {'tmdb': {'id': 123, 'name': 'Synthetic Show', 'originalName': 'Original',
                                         'posterPath': '/synthetic.jpg'},
                                'season': 3, 'offset': -12, 'currentEpisodeNumber': 7, 'totalEpisodeNumber': 12,
                                'notDownload': [1, 2], 'match': 'Synthetic', 'exclude': 'batch',
                                'downloadNew': False, 'items': [{'episode': 3}, {'episode': 9}],
                                'omit': False, 'poster': None,
                                'lastDownloadTime': '2026-01-01', 'rss': 'https://secret.invalid/private',
                                'password': 'never-return-this'}}
        async with Database() as db:
            await db.begin_write()
            for row in (rule, feed, torrent, PluginKV(plugin_id='migration-block', key='ani-rule-synthetic',
                                                     value=json.dumps(mapping))):
                db.session.add(row)
            await db.session.commit()
        before_rule, before_feed = (await rows(Bangumi))[0], (await rows(RSSItem))[0]
        migration_policy = {'rss_id': 941, 'rule': {field: before_rule[field] for field in (
            'rss_link', 'title_raw', 'group_name', 'season', 'season_offset', 'episode_offset',
            'downloader_id', 'filter', 'title_aliases')}, 'existing_episodes': [1, 2],
            'excluded_original_episodes': [], 'original_episode_offset': -12, 'blocked_reason': None}
        async with Database() as db:
            await db.begin_write()
            db.session.add(PluginKV(plugin_id='medianexus-bridge', key='migration-policy:831', value=json.dumps(migration_policy)))
            await db.session.commit()
        before_tables = await all_tables()
        body = {'operation_id': str(uuid4()), 'expected': {'rule': before_rule, 'rss': before_feed},
                'replacement': {'rss_url': 'https://new.invalid/feed?token=synthetic', 'parser': 'other',
                                'group_name': 'New group', 'title_raw': 'New raw', 'dpi': '1080p',
                                'subtitle': 'New subtitle', 'source': 'New source'}}
        path = PREFIX + '/rules/831/rss'
        # Fail immediately if this database route accidentally enters the downloader facade.
        with patch('module.downloader.download_client.DownloadClient', side_effect=AssertionError('download forbidden')):
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://isolated') as client:
                with patch('ab_plugin_medianexus_bridge.subscription_routes.fetch_feed_bytes',
                           return_value=b'<rss><channel/></rss>'):
                    with patch('socket.getaddrinfo', return_value=[(None, None, None, None, ('8.8.8.8', 443))]):
                        preview = await client.post(PREFIX + '/rules/831/resources', json=body['replacement'])
                        assert preview.status_code == 200 and preview.json()['resources'] == []
                    response = await client.get(PREFIX + '/rules/831/backfill?episodes=1,2')
                    assert response.status_code == 200
                    assert response.json()['choices'] == [{'episode': 1, 'status': 'NOT_FOUND'},
                                                          {'episode': 2, 'status': 'NOT_FOUND'}]
                    assert await all_tables() == before_tables
                async def post(payload):
                    return await client.post(path, json=payload)
                assert (await client.get(PREFIX + '/operations/' + body['operation_id'])).status_code == 404
                conflict = deepcopy(body)
                conflict['expected']['rule']['enabled'] = not before_rule.get('enabled', False)
                assert (await post(conflict)).status_code == 409
                assert await all_tables() == before_tables
                feed_conflict = deepcopy(body)
                feed_conflict['expected']['rss']['parser'] = 'mikan'
                assert (await post(feed_conflict)).status_code == 409
                assert await all_tables() == before_tables
                async with Database() as db:
                    await db.begin_write()
                    policy_row = (await db.session.execute(select(PluginKV).where(
                        PluginKV.plugin_id == 'medianexus-bridge', PluginKV.key == 'migration-policy:831'))).scalars().first()
                    bad_policy = deepcopy(migration_policy); bad_policy['rule']['filter'] = 'changed'
                    policy_row.value = json.dumps(bad_policy); db.session.add(policy_row); await db.session.commit()
                assert (await post(body)).status_code == 409
                async with Database() as db:
                    await db.begin_write()
                    policy_row = (await db.session.execute(select(PluginKV).where(
                        PluginKV.plugin_id == 'medianexus-bridge', PluginKV.key == 'migration-policy:831'))).scalars().first()
                    policy_row.value = json.dumps(migration_policy); db.session.add(policy_row); await db.session.commit()
                before_tables = await all_tables()
                # Failure after flush must roll back rule, feed and operation together.
                with patch.object(session_type, 'commit', side_effect=SQLAlchemyError('synthetic secret URL')):
                    failed = await post(body)
                    assert failed.status_code == 409 and 'synthetic secret URL' not in failed.text
                assert await all_tables() == before_tables
                first = await post(body)
                assert first.status_code == 200, first.status_code
                result = first.json()
                assert result['status'] == 'APPLIED' and result['rule_id'] == 831 and result['rss_id'] == 941
                new_rule, new_feed = (await rows(Bangumi))[0], (await rows(RSSItem))[0]
                assert result['rule'] == new_rule and result['rss'] == new_feed
                assert new_rule['rss_link'] == new_feed['url'] == body['replacement']['rss_url']
                for field in ('group_name', 'title_raw', 'dpi', 'subtitle', 'source'):
                    assert new_rule[field] == body['replacement'][field]
                assert {k: v for k, v in new_rule.items() if k not in ('rss_link', 'group_name', 'title_raw', 'dpi', 'subtitle', 'source')} == {
                    k: v for k, v in before_rule.items() if k not in ('rss_link', 'group_name', 'title_raw', 'dpi', 'subtitle', 'source')}
                assert {k: v for k, v in new_feed.items() if k not in ('url', 'parser')} == {
                    k: v for k, v in before_feed.items() if k not in ('url', 'parser')}
                assert new_feed['parser'] == 'parser'
                updated_policy = next(json.loads(row['value']) for row in await rows(PluginKV) if row['key'] == 'migration-policy:831')
                assert updated_policy['rule']['rss_link'] == new_rule['rss_link']
                assert updated_policy['existing_episodes'] == [1, 2]
                after_tables = await all_tables()
                changed_tables = {Bangumi.__tablename__, RSSItem.__tablename__, PluginKV.__tablename__}
                assert {k: v for k, v in after_tables.items() if k not in changed_tables} == {
                    k: v for k, v in before_tables.items() if k not in changed_tables}
                assert len(await rows(Bangumi)) == len(await rows(RSSItem)) == 1
                assert (await post(body)).json() == result
                assert await all_tables() == after_tables
                assert (await client.get(PREFIX + '/operations/' + body['operation_id'])).json() == result
                changed = deepcopy(body)
                changed['replacement']['dpi'] = '2160p'
                assert (await post(changed)).status_code == 409
                stale = deepcopy(body)
                stale['operation_id'] = str(uuid4())
                assert (await post(stale)).status_code == 409
                for bad_url in ('file:///etc/passwd', 'https://user:password@invalid/feed',
                                'https://invalid/feed#fragment', 'https://invalid/' + 'x' * 4096):
                    bad = deepcopy(stale)
                    bad['replacement']['rss_url'] = bad_url
                    response = await post(bad)
                    assert response.status_code == 422 and bad_url not in response.text
                extra = deepcopy(stale)
                extra['replacement']['episode_offset'] = 999
                assert (await post(extra)).status_code == 422
                assert await all_tables() == after_tables
                legacy_before = await rows(PluginKV)
                legacy = (await client.get(PREFIX + '/legacy')).json()
                assert len(legacy) == 1 and legacy[0]['originally_enabled'] is True
                assert legacy[0]['episode_offset'] == -12 and legacy[0]['excluded_episodes'] == [1, 2]
                assert legacy[0]['current_episode'] == 2 and legacy[0]['download_new'] is False
                assert legacy[0]['total_episodes'] == 12 and legacy[0]['tmdb_poster_path'] == '/synthetic.jpg'
                assert 'never-return-this' not in json.dumps(legacy) and 'secret.invalid' not in json.dumps(legacy)
                assert 'original' not in legacy[0] and await rows(PluginKV) == legacy_before

                # Shared old feed references reject without any persistent operation record.
                async with Database() as db:
                    await db.begin_write()
                    db.session.add(Bangumi(id=832, official_title='Other', season=1, rss_link=new_feed['url']))
                    await db.session.commit()
                shared_before = await all_tables()
                shared = deepcopy(stale)
                shared['expected'] = {'rule': new_rule, 'rss': new_feed}
                shared['replacement']['rss_url'] = 'https://next.invalid/feed'
                assert (await post(shared)).status_code == 409
                assert await all_tables() == shared_before
                # A destination feed belonging to someone else is equally unsafe.
                async with Database() as db:
                    await db.begin_write()
                    other = await db.session.get(Bangumi, 832)
                    other.rss_link = 'https://occupied.invalid/feed'
                    db.session.add(other)
                    db.session.add(RSSItem(id=942, name='Occupied', url=other.rss_link, parser='mikan'))
                    await db.session.commit()
                occupied_before = await all_tables()
                shared['replacement']['rss_url'] = 'https://occupied.invalid/feed'
                assert (await post(shared)).status_code == 409
                assert await all_tables() == occupied_before
                # A shared feed remains available to its other active rule through pause/resume.
                async with Database() as db:
                    await db.begin_write()
                    db.session.add(Bangumi(id=833, official_title='Shared', season=1, archived=False,
                                           deleted=False, needs_review=False, rss_link='https://occupied.invalid/feed',
                                           downloader_id='medianexus-handoff'))
                    shared_feed = await db.session.get(RSSItem, 942)
                    shared_feed.enabled = True
                    db.session.add(shared_feed)
                    await db.session.commit()
                async def state_payload(enabled):
                    return {'operation_id': str(uuid4()), 'enabled': enabled, 'expected': {
                        'rule': next(r for r in await rows(Bangumi) if r['id'] == 833),
                        'rss': next(r for r in await rows(RSSItem) if r['id'] == 942)}}
                state_path = PREFIX + '/rules/833/state'
                feeds_before = await rows(RSSItem)
                other_before = next(r for r in await rows(Bangumi) if r['id'] == 832)
                pause = await state_payload(False)
                paused = await client.post(state_path, json=pause)
                assert paused.status_code == 200 and paused.json()['enabled'] is False
                assert (await client.post(state_path, json=pause)).json() == paused.json()
                assert (await client.get(PREFIX + '/operations/' + pause['operation_id'])).json() == paused.json()
                resume = await state_payload(True)
                assert resume['expected']['rule']['archived'] and resume['expected']['rule']['deleted']
                assert (await client.post(state_path, json=resume)).json()['enabled'] is True
                restored = (await state_payload(False))['expected']['rule']
                assert not restored['archived'] and not restored['deleted']
                assert await rows(RSSItem) == feeds_before
                assert next(r for r in await rows(Bangumi) if r['id'] == 832) == other_before
                # A season warning may be cleared without resuming the rule or changing RSS or history.
                async with Database() as db:
                    await db.begin_write()
                    db.session.add(Bangumi(id=839, official_title='Review', season=2, episode_offset=0,
                        archived=True, deleted=True, needs_review=True, episode_type='episode',
                        needs_review_reason='RSS显示S2，但TMDB只有1季（检测到第2部分从第13集开始，建议集数偏移+12）',
                        suggested_episode_offset=12, suggested_season_offset=-1, rss_link='https://review.invalid/feed',
                        downloader_id='medianexus-handoff'))
                    db.session.add(RSSItem(id=949, name='Review', url='https://review.invalid/feed',
                                           parser='tmdb', enabled=True, aggregate=False))
                    await db.session.commit()
                review = {'operation_id': str(uuid4()), 'reviewed_offset': 0, 'expected': {
                    'rule': next(r for r in await rows(Bangumi) if r['id'] == 839),
                    'rss': next(r for r in await rows(RSSItem) if r['id'] == 949)}}
                review_path = PREFIX + '/rules/839/review'
                denied = await client.post(review_path, json={**review, 'reviewed_offset': -12})
                assert denied.status_code == 409
                receipt = await client.post(review_path, json=review)
                assert receipt.status_code == 200, receipt.status_code
                assert (await client.post(review_path, json=review)).json() == receipt.json()
                current = receipt.json()['rule']
                assert current['deleted'] and current['archived'] and not current['needs_review']
                assert receipt.json()['rss'] == review['expected']['rss']
                assert (await client.post(review_path, json={**review, 'operation_id': str(uuid4())})).status_code == 409
        await check_migration_guard()
        print(json.dumps({'actualSdkHostLoaded': True, 'apiRouterFactory': True,
                          'atomicCas': True, 'flagsOffsetsAndHistoryPreserved': True,
                          'operationReplayAndConflict': True, 'sharedAndOccupiedFeedsRejected': True,
                          'safeValidation': True, 'legacyReadOnlyProjection': True,
                          'noNewRuleOrDownload': True, 'migrationGuardExistingExcludedStaleAndHandoff': True}, indent=2))
    finally:
        host.set_runner(None)
        await manager.stop()


if __name__ == '__main__':
    logging.basicConfig(level=logging.CRITICAL)
    try:
        asyncio.run(check())
    finally:
        BOOT.cleanup()
