"""Authenticated host-mounted routes; RSS CAS, legacy projection and read-only release discovery."""
import hashlib
import json
import re
from urllib.parse import quote, urlsplit
from uuid import UUID

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator
from sqlalchemy.exc import SQLAlchemyError
from sqlmodel import select

from module.database import Database
from module.models import Bangumi, RSSItem
from module.models.plugin_kv import PluginKV

PLUGIN_ID = 'medianexus-bridge'
RULE_FIELDS = ('group_name', 'title_raw', 'dpi', 'subtitle', 'source')


class Snapshot(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    rule: dict
    rss: dict


class RuleState(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    operation_id: UUID
    expected: Snapshot
    enabled: bool


class Replacement(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    rss_url: str = Field(min_length=1, max_length=4096)
    parser: str = Field(min_length=1, max_length=128)
    group_name: str | None
    title_raw: str | None
    dpi: str | None
    subtitle: str | None
    source: str | None

    @field_validator('rss_url')
    @classmethod
    def valid_url(cls, value):
        try:
            parsed = urlsplit(value)
            _ = parsed.port  # Validate malformed/out-of-range ports without fetching the URL.
            if (parsed.scheme not in ('http', 'https') or not parsed.hostname
                    or parsed.username is not None or parsed.password is not None
                    or '#' in value or any(c.isspace() or ord(c) < 32 for c in value)):
                raise ValueError
        except ValueError:
            raise ValueError('invalid RSS URL') from None
        return value


class RssChange(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    operation_id: UUID
    expected: Snapshot
    replacement: Replacement


class MappingReview(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    operation_id: UUID
    expected: Snapshot
    reviewed_offset: int = Field(le=0, ge=-99999)


def snapshot(row):
    return row.model_dump(mode='json')


def urls(value):
    # AB rules can reference comma-separated feeds. Never mutate such a relationship.
    return [part.strip() for part in re.split(r'[,\r\n]', value or '') if part.strip()]


def operation_query(operation_id):
    return select(PluginKV).where(PluginKV.plugin_id == PLUGIN_ID,
                                  PluginKV.key == 'rss-op:' + str(operation_id))


def decode_value(value):
    return json.loads(value) if isinstance(value, str) else value


async def apply_state(rule_id, body):
    payload_hash = hashlib.sha256(json.dumps(
        {'rule_id': rule_id, **body.model_dump(mode='json')},
        sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()).hexdigest()
    async with Database() as db:
        await db.begin_write()
        session = db.session
        previous = (await session.execute(operation_query(body.operation_id))).scalars().first()
        if previous is not None:
            record = decode_value(previous.value)
            if record['payload_hash'] != payload_hash:
                raise HTTPException(409, 'operation payload conflict')
            return record['result']
        rule = await session.get(Bangumi, rule_id)
        if rule is None or snapshot(rule) != body.expected.rule or len(urls(rule.rss_link)) != 1:
            raise HTTPException(409, 'rule changed')
        feeds = (await session.execute(select(RSSItem))).scalars().all()
        matches = [feed for feed in feeds if rule.rss_link in urls(feed.url)]
        if len(matches) != 1 or snapshot(matches[0]) != body.expected.rss:
            raise HTTPException(409, 'RSS changed')
        rss = matches[0]
        if body.enabled:
            if rule.needs_review or not rule.downloader_id or rule.downloader_id == 'migration-disabled':
                raise HTTPException(409, 'review binding first')
            migrated = (await session.execute(select(PluginKV).where(
                PluginKV.plugin_id == 'migration-block', PluginKV.key == 'ani-rule-' + str(rule_id)))).scalars().first()
            if migrated is not None:
                row = (await session.execute(select(PluginKV).where(
                    PluginKV.plugin_id == PLUGIN_ID, PluginKV.key == 'migration-policy:' + str(rule_id)))).scalars().first()
                policy = decode_value(row.value) if row else {}
                if (policy.get('blocked_reason') or policy.get('rss_id') != rss.id
                        or any(policy['rule'].get(key) != getattr(rule, key) for key in (
                            'rss_link', 'title_raw', 'group_name', 'season', 'season_offset', 'episode_offset',
                            'downloader_id', 'filter', 'title_aliases'))):
                    raise HTTPException(409, 'migration policy mismatch')
            if not rss.enabled:
                rules = (await session.execute(select(Bangumi))).scalars().all()
                if rss.aggregate or any(other.id != rule.id and rss.url in urls(other.rss_link) for other in rules):
                    raise HTTPException(409, 'cannot enable a shared RSS')
                rss.enabled = True
                session.add(rss)
        # The host RSS matcher excludes soft-disabled rules via deleted, independent of archival.
        rule.deleted = not body.enabled
        rule.archived = not body.enabled
        session.add(rule)
        result = {'operation_id': str(body.operation_id), 'rule_id': rule_id,
                  'rss_id': rss.id, 'status': 'APPLIED', 'enabled': body.enabled}
        session.add(PluginKV(plugin_id=PLUGIN_ID, key='rss-op:' + str(body.operation_id),
                             value=json.dumps({'payload_hash': payload_hash, 'result': result})))
        await session.commit()
        return result


async def apply_rss(rule_id, body):
    payload_hash = hashlib.sha256(json.dumps(
        {'rule_id': rule_id, **body.model_dump(mode='json')},
        sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()).hexdigest()
    async with Database() as db:
        await db.begin_write()
        session = db.session
        previous = (await session.execute(operation_query(body.operation_id))).scalars().first()
        if previous is not None:
            record = decode_value(previous.value)
            if record['payload_hash'] != payload_hash:
                raise HTTPException(409, 'operation payload conflict')
            return record['result']

        rule = await session.get(Bangumi, rule_id)
        if rule is None:
            raise HTTPException(404, 'rule not found')
        old_urls = urls(rule.rss_link)
        if len(old_urls) != 1:
            raise HTTPException(409, 'rule must reference exactly one RSS URL')
        old_url = old_urls[0]
        feeds = (await session.execute(select(RSSItem))).scalars().all()
        matching = [feed for feed in feeds if old_url in urls(feed.url)]
        if len(matching) != 1 or urls(matching[0].url) != [old_url]:
            raise HTTPException(409, 'RSS relationship is not exclusive')
        rss = matching[0]
        if snapshot(rule) != body.expected.rule or snapshot(rss) != body.expected.rss:
            raise HTTPException(409, 'expected snapshot conflict')
        reviewing = isinstance(body, MappingReview)
        new_url = old_url if reviewing else body.replacement.rss_url
        rules = (await session.execute(select(Bangumi))).scalars().all()
        if any(other.id != rule.id and {old_url, new_url}.intersection(urls(other.rss_link))
               for other in rules):
            raise HTTPException(409, 'RSS URL referenced by another rule')
        if any(feed.id != rss.id and new_url in urls(feed.url) for feed in feeds):
            raise HTTPException(409, 'replacement URL belongs to another feed')

        policy_row = (await session.execute(select(PluginKV).where(
            PluginKV.plugin_id == PLUGIN_ID, PluginKV.key == 'migration-policy:' + str(rule_id)))).scalars().first()
        if policy_row is not None:
            policy = decode_value(policy_row.value)
            if (policy.get('rss_id') != rss.id or not isinstance(policy.get('rule'), dict)
                    or any(policy['rule'].get(field) != getattr(rule, field) for field in (
                        'rss_link', 'title_raw', 'group_name', 'season', 'season_offset', 'episode_offset',
                        'downloader_id', 'filter', 'title_aliases'))):
                raise HTTPException(409, 'migration policy snapshot conflict')
        if reviewing:
            if rule.episode_type != 'episode' or rss.aggregate or rule.deleted != rule.archived:
                raise HTTPException(409, 'not a regular subscription')
            if policy_row is not None and policy.get('blocked_reason'):
                raise HTTPException(409, 'migration blocked')
            if rule.needs_review:
                if (not re.fullmatch(r'RSS显示S[0-9]+，但TMDB只有[0-9]+季（检测到第[0-9]+部分从第[0-9]+集开始，建议集数偏移[+][0-9]+）',
                                     rule.needs_review_reason or '') or body.reviewed_offset != rule.episode_offset):
                    raise HTTPException(409, 'unresolved review')
                rule.needs_review = False
                rule.needs_review_reason = None
                rule.suggested_season_offset = None
                rule.suggested_episode_offset = None
            rule.episode_offset = body.reviewed_offset
        else:
            for name in RULE_FIELDS:
                setattr(rule, name, getattr(body.replacement, name))
            rule.rss_link = new_url
            rss.url = new_url
            rss.parser = body.replacement.parser if body.replacement.parser in ('mikan', 'tmdb', 'parser') else 'parser'
        session.add(rule)
        session.add(rss)
        if policy_row is not None:
            policy = decode_value(policy_row.value)
            for field in ('rss_link', 'title_raw', 'group_name', 'episode_offset'):
                policy['rule'][field] = getattr(rule, field)
            policy_row.value = json.dumps(policy, ensure_ascii=False, separators=(',', ':'))
            session.add(policy_row)
        await session.flush()
        await session.refresh(rule)
        await session.refresh(rss)
        result = {'operation_id': str(body.operation_id), 'rule_id': rule.id,
                  'rss_id': rss.id, 'status': 'APPLIED', 'rule': snapshot(rule), 'rss': snapshot(rss)}
        session.add(PluginKV(plugin_id=PLUGIN_ID, key='rss-op:' + str(body.operation_id),
                             value=json.dumps({'payload_hash': payload_hash, 'result': result},
                                              ensure_ascii=False, separators=(',', ':'))))
        await session.commit()
        return result


def legacy_projection(mapping):
    original = mapping.get('original')
    if not isinstance(original, dict) or type(mapping.get('abBangumiId')) is not int:
        return None
    tmdb_value = original.get('tmdb')
    tmdb = tmdb_value if isinstance(tmdb_value, dict) else {}
    try:
        tmdb_id = int(tmdb.get('id') or tmdb_value)
    except (ValueError, TypeError):
        tmdb_id = None
    current_episode = original.get('currentEpisodeNumber')
    if original.get('downloadNew') is False and isinstance(original.get('items'), list):
        current_episode = len(original['items'])
    # This allowlist is the entire public migration contract, never the original blob.
    return {'rule_id': mapping['abBangumiId'], 'originally_enabled': mapping.get('sourceEnabled'),
            'tmdb_id': tmdb_id, 'title': tmdb.get('name') or original.get('tmdbName'),
            'original_title': tmdb.get('originalName') or original.get('jpTitle'), 'season': original.get('season'),
            'episode_offset': original.get('offset'), 'current_episode': current_episode,
            'total_episodes': original.get('totalEpisodeNumber'),
            'excluded_episodes': original.get('notDownload'), 'match': original.get('match'),
            'exclude': original.get('exclude'), 'download_new': original.get('downloadNew'),
            'omit': original.get('omit'), 'poster': original.get('poster'),
            'tmdb_poster_path': tmdb.get('posterPath'),
            'last_download_time': original.get('lastDownloadTime')}


def create_router(plugin):
    """The SDK host mounts this router with get_current_user; no machine credentials here."""
    router = APIRouter()

    @router.post('/rules/{rule_id}/state')
    async def set_rule_state(rule_id: int, request: Request):
        try:
            body = RuleState.model_validate_json(await request.body())
        except (ValidationError, ValueError):
            raise HTTPException(422, 'invalid rule state request') from None
        try:
            return await apply_state(rule_id, body)
        except (SQLAlchemyError, ValueError, TypeError, KeyError):
            raise HTTPException(409, 'rule state could not be committed') from None

    @router.post('/rules/{rule_id}/review')
    async def review_mapping(rule_id: int, request: Request):
        try:
            body = MappingReview.model_validate_json(await request.body())
        except ValueError:
            raise HTTPException(422, 'invalid review') from None
        try:
            return await apply_rss(rule_id, body)
        except (SQLAlchemyError, ValueError, TypeError, KeyError):
            raise HTTPException(409, 'mapping review conflict') from None

    @router.post('/rules/{rule_id}/rss')
    async def replace_rss(rule_id: int, request: Request):
        try:
            body = RssChange.model_validate_json(await request.body())
        except (ValidationError, ValueError):
            # FastAPI's default validation response includes input, which may carry signed URLs.
            raise HTTPException(422, 'invalid RSS replacement request') from None
        try:
            return await apply_rss(rule_id, body)
        except HTTPException:
            raise
        except (SQLAlchemyError, ValueError, TypeError, KeyError):
            raise HTTPException(409, 'RSS replacement could not be committed') from None

    @router.get('/operations/{operation_id}')
    async def get_operation(operation_id: UUID):
        try:
            async with Database() as db:
                record = (await db.session.execute(operation_query(operation_id))).scalars().first()
                if record is None:
                    raise HTTPException(404, 'operation not found')
                return decode_value(record.value)['result']
        except (SQLAlchemyError, ValueError, TypeError, KeyError):
            raise HTTPException(503, 'operation lookup unavailable') from None

    @router.get('/legacy')
    async def get_legacy():
        try:
            async with Database() as db:
                records = (await db.session.execute(select(PluginKV).where(
                    PluginKV.plugin_id == 'migration-block', PluginKV.key.startswith('ani-rule-')))).scalars().all()
                result = []
                for record in records:
                    try:
                        projection = legacy_projection(decode_value(record.value))
                    except (ValueError, TypeError, AttributeError):
                        continue
                    if projection is not None:
                        result.append(projection)
                return sorted(result, key=lambda entry: entry['rule_id'])
        except SQLAlchemyError:
            raise HTTPException(503, 'legacy metadata unavailable') from None

    @router.get('/rules/{rule_id}/backfill')
    async def backfill(rule_id: int, episodes: str, allow_other: bool = True):
        return await discover(rule_id, episodes, None, allow_other)

    @router.post('/rules/{rule_id}/resources')
    async def resources(rule_id: int, request: Request, episodes: str = ''):
        try:
            replacement = Replacement.model_validate_json(await request.body())
        except ValueError:
            raise HTTPException(422, 'invalid candidate') from None
        return await discover(rule_id, episodes, replacement, True)

    async def discover(rule_id, episodes, replacement, allow_other=True):
        from types import SimpleNamespace
        from module.models import Torrent
        if not episodes and replacement is not None:
            wanted = []
        elif not re.fullmatch(r'[1-9]\d{0,4}(,[1-9]\d{0,4})*', episodes):
            raise HTTPException(422, 'invalid episode list')
        else:
            wanted = list(dict.fromkeys(map(int, episodes.split(','))))
        async with Database() as db:
            rule = await db.session.get(Bangumi, rule_id)
            if not rule or len(urls(rule.rss_link)) != 1:
                raise HTTPException(409, 'missing or ambiguous rule')
            feeds = (await db.session.execute(select(RSSItem).where(RSSItem.url == rule.rss_link))).scalars().all()
            if len(feeds) != 1 or feeds[0].aggregate:
                raise HTTPException(409, 'missing or ambiguous source')
            rss_id = feeds[0].id
            history = (await db.session.execute(select(Torrent).where(
                Torrent.bangumi_id == rule_id, Torrent.rss_id == rss_id).order_by(Torrent.id))).scalars().all()
            rows = [(item.name, item.url) for item in history]
            snapshot_rule = SimpleNamespace(**snapshot(rule))
            snapshot_rule.episode_offset = snapshot_rule.episode_offset or 0
            snapshot_rule.season_offset = snapshot_rule.season_offset or 0
        catalog = []
        if replacement:
            import asyncio
            import ipaddress
            import socket
            target = urlsplit(replacement.rss_url)
            try:
                addresses = await asyncio.to_thread(socket.getaddrinfo, target.hostname, target.port or 443)
                if not addresses or any(not ipaddress.ip_address(addr[4][0]).is_global for addr in addresses):
                    raise ValueError
            except (ValueError, OSError):
                raise HTTPException(422, 'unavailable source') from None
            snapshot_rule.rss_link = replacement.rss_url
            for field in RULE_FIELDS:
                setattr(snapshot_rule, field, getattr(replacement, field))
        choices = await backfill_choices(snapshot_rule, rows, wanted, catalog if replacement else None, allow_other)
        for item in choices:
            if item['status'] == 'FOUND':
                torrent = SimpleNamespace(rss_id=rss_id, name=item['title'])
                if await plugin.migration_rejection(torrent, snapshot_rule):
                    item['status'] = 'PROTECTED'
        return {'rule_id': rule_id, 'season': snapshot_rule.season + snapshot_rule.season_offset,
                'episode_offset': snapshot_rule.episode_offset, 'choices': choices, 'resources': catalog}

    return router


def subtitle_languages(text):
    value = (text or '').upper()
    if re.search(r'无字|無字|无字幕|無字幕|NO[ _-]?SUB', value):
        return None
    simplified = bool(re.search(r'简|簡|CHS|ZH[-_]?(?:CN|HANS)|\bSC\b', value))
    traditional = bool(re.search(r'繁|CHT|ZH[-_]?(?:TW|HANT)|\bTC\b', value))
    if simplified or traditional:
        return (simplified, traditional)
    return 'zh' if re.search(r'中文|中字|中日|双语中|雙語中|\bCHI\b', value) else None


def resolution(value):
    match = re.fullmatch(r'(?i)(\d{3,4})[pi]?', (value or '').strip())
    return int(match[1]) if match else {'4K': 2160, '8K': 4320}.get((value or '').upper())


def fetch_feed_bytes(url):
    from urllib.request import Request, build_opener, ProxyHandler
    from .medianexus_bridge import NoRedirect
    parsed = urlsplit(url)
    if parsed.scheme not in ('http', 'https') or not parsed.hostname or parsed.username is not None:
        raise ValueError('invalid feed')
    opener = build_opener(ProxyHandler({}), NoRedirect())
    # 搜索订阅包含中文关键词。仅编码请求地址，保留已转义字节、查询分隔符和原订阅身份。
    request_url = parsed._replace(path=quote(parsed.path, safe="/%:@!$&'()*+,;="),
                                  query=quote(parsed.query, safe="/?%:@!$&'()*+,;=[]")).geturl()
    with opener.open(Request(request_url, headers={'User-Agent': 'AutoBangumi-MediaNexus-Bridge/1'}), timeout=6) as stream:
        data = stream.read(2 * 1024 * 1024 + 1)
    if len(data) > 2 * 1024 * 1024:
        raise ValueError('oversized feed')
    return data


def read_releases(url, sizes=None):
    from xml.etree import ElementTree
    data = fetch_feed_bytes(url)
    if b'<!DOCTYPE' in data.upper() or b'<!ENTITY' in data.upper():
        raise ValueError('unsupported RSS document')
    try:
        channel = ElementTree.fromstring(data).find('channel')
    except ElementTree.ParseError:
        raise ValueError('invalid RSS') from None
    if channel is None:
        raise ValueError('missing RSS channel')
    rows = []
    for item in channel.findall('item'):
        enclosure = item.find('enclosure')
        reference = enclosure.get('url') if enclosure is not None else item.findtext('link')
        rows.append((item.findtext('title'), reference))
        if sizes is not None and reference:
            length = enclosure.get('length') if enclosure is not None else None
            if not length or length == '0':
                length = item.findtext('.//{*}contentLength')
            if length and re.fullmatch('[0-9]{1,12}', length):
                sizes[reference] = int(length)
    return rows


def mikan_groups(url, title=None):
    from html import unescape
    from urllib.parse import parse_qs, quote_plus, urljoin
    parsed = urlsplit(url)
    if parsed.hostname not in ('mikanani.me', 'mikanime.tv'):
        return []
    if parsed.path.lower() == '/rss/search':
        term = (title or '').strip()
        return [urljoin(url, '/RSS/Search?searchstr=' + quote_plus(term))] if term else []
    if parsed.path.lower() != '/rss/bangumi':
        return []
    query = {k.lower(): v for k, v in parse_qs(parsed.query).items()}
    show, group = query.get('bangumiid', []), query.get('subgroupid', [])
    if len(show) != 1 or not show[0].isdigit():
        raise ValueError('ambiguous show')
    page = fetch_feed_bytes(urljoin(url, '/Home/Bangumi/' + show[0])).decode()
    result = {}
    for href in re.findall(r"""(?i)href\s*=\s*['"]([^'"]+)['"]""", page):
        feed = urlsplit(urljoin(url, unescape(href)))
        if (feed.scheme, feed.netloc, feed.path.lower()) != (parsed.scheme, parsed.netloc, '/rss/bangumi'):
            continue
        args = {k.lower(): v for k, v in parse_qs(feed.query).items()}
        ids = args.get('subgroupid', [])
        if args.get('bangumiid') == show and len(ids) == 1 and ids[0].isdigit():
            result[ids[0]] = feed.geturl()
    if not result:
        raise ValueError('no groups discovered')
    return [feed for key, feed in result.items() if [key] != group]


def matches_work(rule, parsed):
    import unicodedata

    def normalized(value):
        return re.sub(r'[\W_]+', '', unicodedata.normalize('NFKC', value or '').casefold())

    def strip_season(value):
        return re.sub(r'(?i)(?:\s*(?:第\s*[一二三四五六七八九十\d]+\s*[季期]|season\s*\d+|s\d+|\d+(?:st|nd|rd|th)\s*season))+\s*$', '', value or '').strip()

    aliases = rule.title_aliases if isinstance(rule.title_aliases, list) else []
    raw_expected = [v for v in (rule.official_title, rule.title_raw, *aliases) if isinstance(v, str)]
    expected = {normalized(v) for v in raw_expected} | {normalized(strip_season(v)) for v in raw_expected}
    expected.discard('')
    # AB splits bilingual names and mixed-script titles like “FX战士久留美” into separate parts.
    parts = [normalized(v) for v in (parsed.title_en, parsed.title_zh, parsed.title_jp) if v]
    split_parts = [normalized(tok) for v in (parsed.title_zh, parsed.title_jp) if v for tok in v.split() if len(normalized(tok)) >= 3]
    return bool(expected.intersection(parts + split_parts + [''.join(parts), ''.join(reversed(parts))]))


def parse_releases(rule, rows, source):
    from module.parser.analyser.tokenizer.parser import parse_release_title
    from module.parser.release_policy import preference_identity, is_offset_signal
    from .medianexus_bridge import release_episode
    from urllib.parse import parse_qs
    feed = urlsplit(rule.rss_link)
    query = {k.lower(): v for k, v in parse_qs(feed.query).items()}
    scoped = (feed.hostname in ('mikanani.me', 'mikanime.tv') and feed.path.lower() == '/rss/bangumi'
              and len(query.get('bangumiid', [])) == 1 and query['bangumiid'][0].isdigit())
    releases = []
    for title, reference in rows:
        if not title or len(title) > 1024 or not reference or re.search(r'(?i)https?://|magnet:|(?:token|passkey|secret|cookie)\s*[:=]|合集|总集|總集|特典|特別篇|特别篇|\b(?:BATCH|COMPLETE)\b', title):
            continue
        try:
            parsed = parse_release_title(title)
        except (ValueError, TypeError, OverflowError):
            continue
        if not parsed or not is_offset_signal(parsed):
            continue
        identity = preference_identity(parsed, default_season=rule.season)
        try:
            raw = release_episode(title)
        except ValueError:
            continue
        continuous = (rule.episode_offset < 0 and raw > -rule.episode_offset
                      and identity and identity[1:] == (1, raw))
        if not identity or (identity[1:] != (rule.season, raw) and not continuous):
            continue
        subgroup = query.get('subgroupid', [])
        single_group = scoped and len(subgroup) == 1 and subgroup[0].isdigit()
        group = parsed.group or (rule.group_name if source == 'CURRENT' and single_group else None)
        if not group or len(group) > 128 or re.search(r'(?i)https?://|magnet:', group):
            continue
        # RSS changes retain the same local feed ID, so historical items require fresh title and group evidence.
        if (source in ('HISTORY', 'OTHER') or not scoped) and not matches_work(rule, parsed):
            continue
        if source == 'HISTORY' and (not rule.group_name or group.casefold() != rule.group_name.casefold()):
            continue
        if source == 'CURRENT' and (not single_group or rule.group_name) and (not rule.group_name or group.casefold() != rule.group_name.casefold()):
            continue
        height, languages = resolution(parsed.resolution), subtitle_languages(parsed.subtitle)
        if not height or height < 720 or not languages:
            continue
        releases.append((raw + rule.episode_offset, title, reference, group, height, languages))
    return releases


def reference_hash(reference, origin):
    from .medianexus_bridge import source_torrent_hash, v1_hash
    parsed = urlsplit(reference)
    if parsed.scheme == 'magnet':
        return v1_hash(reference)
    if parsed.scheme not in ('http', 'https') or parsed.netloc != origin.netloc or parsed.scheme != origin.scheme:
        raise ValueError('unexpected torrent origin')
    return source_torrent_hash(reference)


def resource_details(rule, title, reference):
    from module.parser.analyser.tokenizer.parser import parse_release_title
    from .medianexus_bridge import release_episode
    if not title or len(title) > 1024 or re.search(r'(?i)https?://|magnet:|(?:token|passkey|secret|cookie)\s*[:=]', title):
        return {'title': '无法安全展示资源标题'}
    row = {'title': title}
    try:
        parsed = parse_release_title(title)
        if parsed:
            row.update(group=parsed.group, resolution=parsed.resolution, subtitle=parsed.subtitle)
        row['episode'] = release_episode(title) + rule.episode_offset
    except (ValueError, TypeError, OverflowError):
        pass
    row['eligible'] = bool(parse_releases(rule, [(title, reference)], 'CURRENT'))
    return row


async def backfill_choices(rule, history, episodes, catalog=None, allow_other=True):
    import asyncio
    origin = urlsplit(rule.rss_link)
    limited = asyncio.Semaphore(5)

    sizes = {}

    async def read(url):
        async with limited:
            return await asyncio.to_thread(read_releases, url, sizes)

    async def choose(episode, releases, source):
        options = [r for r in releases if r[0] == episode]
        adjacent = [r for r in current if abs(r[0] - episode) == 1]
        specs = {r[4:] for r in adjacent}
        inferred = next(iter(specs)) if len({r[0] for r in adjacent}) == 2 and len(specs) == 1 else (None, None)
        height = resolution(rule.dpi) or inferred[0]
        languages = subtitle_languages(rule.subtitle) or inferred[1]

        def rank(row):
            if source == 'OTHER':
                simplified = isinstance(row[5], tuple) and row[5][0]
                recent = {r[0] for r in releases if r[3] == row[3] and episode - 3 <= r[0] < episode}
                return (not simplified, height is not None and row[4] < height,
                        -row[4], row[5] != languages, -len(recent), -sizes.get(row[2], 0))
            if row[4] != height:
                return 2
            return 0 if row[5] == languages else 1

        for _, title, reference, group, _, _ in sorted(options, key=rank):
            try:
                async with limited:
                    btih = await asyncio.to_thread(reference_hash, reference, origin)
            except Exception:
                failed.add(episode)
                continue
            found[episode] = {'episode': episode, 'status': 'FOUND', 'title': title, 'source': source,
                              'group': group, 'btih': btih}
            if catalog is not None:
                details = resource_details(rule, title, reference)
                found[episode].update(resolution=details.get('resolution'), subtitle=details.get('subtitle'))
            return

    found, failed = {}, set()
    try:
        entries = await read(rule.rss_link)
        current = parse_releases(rule, entries, 'CURRENT')
        if catalog is not None:
            catalog.extend(resource_details(rule, *row) for row in entries)
    except Exception:
        if catalog is not None:
            raise HTTPException(503, 'feed unavailable') from None
        current = []
        failed.update(episodes)
    await asyncio.gather(*(choose(e, current, 'CURRENT') for e in episodes))
    if len(found) < len(episodes):
        archived = parse_releases(rule, history, 'HISTORY')
        await asyncio.gather(*(choose(e, archived, 'HISTORY') for e in episodes if e not in found))
    if allow_other and len(found) < len(episodes):
        other = []
        try:
            groups = await asyncio.to_thread(mikan_groups, rule.rss_link, rule.official_title)
            feeds = await asyncio.gather(*(read(url) for url in groups), return_exceptions=True)
            for feed in feeds:
                if isinstance(feed, Exception):
                    failed.update(episodes)
                else:
                    other.extend(parse_releases(rule, feed, 'OTHER'))
        except Exception:
            failed.update(episodes)
        await asyncio.gather(*(choose(e, other, 'OTHER') for e in episodes if e not in found))
    return [found.get(e, {'episode': e, 'status': 'FAILED' if e in failed else 'NOT_FOUND'}) for e in episodes]
