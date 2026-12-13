"""Authenticated host-mounted routes; database-only RSS CAS and legacy projection."""
import hashlib
import json
import re
from urllib.parse import urlsplit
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
            rule.deleted = False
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
        new_url = body.replacement.rss_url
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
        for name in RULE_FIELDS:
            setattr(rule, name, getattr(body.replacement, name))
        rule.rss_link = new_url
        rss.url = new_url
        rss.parser = body.replacement.parser if body.replacement.parser in ('mikan', 'tmdb', 'parser') else 'parser'
        session.add(rule)
        session.add(rss)
        if policy_row is not None:
            policy = decode_value(policy_row.value)
            for field in ('rss_link', 'title_raw', 'group_name'):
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


def create_router():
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

    return router
