"""AutoBangumi SDK 0.6 provider: durable task handoff, no cloud filesystem operations."""
import asyncio
import base64
from contextlib import asynccontextmanager
from dataclasses import replace
import hashlib
import json
from pathlib import Path
import re
import urllib.error
import urllib.parse
import urllib.request
from ab_sdk import Plugin, Verdict, hook, points, provider, secret_field
from ab_sdk.downloader import AddResult, DownloaderCapabilities
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import select
from module.database import Database
from module.models import Bangumi
from module.models.plugin_kv import PluginKV


class Options(BaseModel):
    endpoint: str = Field(default='', description='MediaNexus 内网地址，例如 http://oracle-medianexus-orchestrator:8080')
    key: str = secret_field(description='仅授权逐集接单的机器密钥')
    instance_id: str = Field(default='oracle-ab', pattern=r'^[A-Za-z0-9_-]{1,64}$')

    @field_validator('endpoint')
    @classmethod
    def endpoint_origin(cls, value):
        if not value:
            return value
        p = urllib.parse.urlsplit(value)
        if p.scheme not in ('http', 'https') or not p.hostname or p.username or p.password or p.query or p.fragment or p.path not in ('', '/'):
            raise ValueError('endpoint must be an HTTP origin without credentials or path')
        return value.rstrip('/')


def v1_hash(magnet):
    if not isinstance(magnet, str) or len(magnet) > 16384:
        raise ValueError('invalid magnet')
    p = urllib.parse.urlsplit(magnet)
    if p.scheme.lower() != 'magnet':
        raise ValueError('magnet required')
    hashes = []
    for value in urllib.parse.parse_qs(p.query).get('xt', []):
        if value.lower().startswith('urn:btih:'):
            value = value[9:]
            if re.fullmatch(r'[0-9a-fA-F]{40}', value):
                hashes.append(value.lower())
            elif re.fullmatch(r'[A-Za-z2-7]{32}', value):
                hashes.append(base64.b32decode(value.upper()).hex())
            else:
                raise ValueError('invalid BTIH')
    if len(set(hashes)) != 1:
        raise ValueError('missing or conflicting BTIH')
    return hashes[0]


def torrent_hash(data):
    """Bounded canonical bencode validation; hash the ORIGINAL info bytes, never re-encoded data."""
    if not isinstance(data, bytes) or not 0 < len(data) <= 4 * 1024 * 1024:
        raise ValueError('torrent size out of bounds')
    nodes = 0
    info_span = None

    def parse(i, depth=0):
        nonlocal nodes, info_span
        nodes += 1
        if nodes > 20000 or depth > 32 or i >= len(data):
            raise ValueError('bencode limits')
        c = data[i:i+1]
        if c == b'i':
            end = data.index(b'e', i)
            raw = data[i+1:end]
            if not re.fullmatch(rb'0|-?[1-9][0-9]*', raw):
                raise ValueError('invalid integer')
            return int(raw), end+1
        if c in (b'l', b'd'):
            out = [] if c == b'l' else {}
            i += 1
            previous = None
            while i < len(data) and data[i:i+1] != b'e':
                key, i = parse(i, depth+1)
                if c == b'd':
                    if not isinstance(key, bytes) or (previous is not None and key <= previous):
                        raise ValueError('duplicate or unsorted dictionary key')
                    previous = key
                    start = i
                    value, i = parse(i, depth+1)
                    out[key] = value
                    if depth == 0 and key == b'info':
                        info_span = (start, i)
                else:
                    out.append(key)
            if i >= len(data):
                raise ValueError('unterminated bencode')
            return out, i+1
        colon = data.index(b':', i)
        raw = data[i:colon]
        if not re.fullmatch(rb'0|[1-9][0-9]*', raw):
            raise ValueError('invalid byte length')
        length = int(raw)
        end = colon+1+length
        if end > len(data):
            raise ValueError('truncated bytes')
        return data[colon+1:end], end

    root, end = parse(0)
    if not isinstance(root, dict) or end != len(data) or info_span is None:
        raise ValueError('invalid torrent root')
    info = root[b'info']
    if not isinstance(info, dict) or not isinstance(info.get(b'pieces'), bytes) or len(info[b'pieces']) % 20:
        raise ValueError('v1 pieces required')
    piece_length = info.get(b'piece length')
    if type(piece_length) is not int or piece_length <= 0:
        raise ValueError('invalid piece length')
    files = info.get(b'files')
    if files is None:
        files = [{b'length': info.get(b'length'), b'path': [info.get(b'name')]}]
    if not isinstance(files, list) or not files:
        raise ValueError('file list required')
    paths, total = set(), 0
    for file in files:
        if not isinstance(file, dict) or b'symlink path' in file or b'l' in file.get(b'attr', b''):
            raise ValueError('invalid file entry')
        path = file.get(b'path')
        length = file.get(b'length')
        if type(length) is not int or length < 0 or not isinstance(path, list) or not path:
            raise ValueError('invalid file size/path')
        components = []
        for part in path:
            if not isinstance(part, bytes):
                raise ValueError('invalid path component')
            text = part.decode('utf-8')
            if not text or text in ('.', '..') or any(c in text for c in '/\\\x00'):
                raise ValueError('unsafe path component')
            components.append(text)
        path_key = tuple(components)
        if path_key in paths or any(path_key[:len(p)] == p or p[:len(path_key)] == path_key for p in paths):
            raise ValueError('duplicate or conflicting path')
        paths.add(path_key)
        total += length
    if total <= 0 or (total + piece_length-1)//piece_length != len(info[b'pieces'])//20:
        raise ValueError('inconsistent piece count')
    return hashlib.sha1(data[info_span[0]:info_span[1]]).hexdigest()


def release_episode(title):
    # No guessing of batches, decimals, special episodes or ambiguous episode markers.
    title = re.sub(r'(?i)\bRanma 1-2\b', 'Ranma', title)
    range_title = re.sub(r'(?i)\b(?:Season\s+|S)\d{1,2}(?=\s+-\s+\d)', '', title)
    if re.search(r'(?i)\b(?:SP|OVA|NCOP|NCED)\b|\d\s*[-~～]\s*\d|\b\d+\.\d+\b', range_title):
        raise ValueError('single regular episode required')
    matches = re.findall(r'(?i)S\d{1,2}E(\d{1,3})(?!\d)', title)
    if not matches:
        matches = re.findall(r'\[(\d{1,3})(?:[vV]\d+)?\]|\s-\s(\d{1,3})(?:\(\d{1,3}\))?(?:[vV]\d+)?(?:\s|\[|\.|$)', title)
        matches = [a or b for a, b in matches]
    values = {int(v) for v in matches}
    if len(values) != 1 or next(iter(values)) <= 0:
        raise ValueError('unambiguous episode number required')
    return next(iter(values))


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def source_torrent_hash(url):
    if not isinstance(url, str) or len(url) > 4096:
        raise ValueError('invalid source torrent URL')
    request = urllib.request.Request(url, headers={'User-Agent':'AutoBangumi-MediaNexus-Bridge/1'})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    with opener.open(request, timeout=15) as response:
        data = response.read(4 * 1024 * 1024 + 1)
        if len(data) > 4 * 1024 * 1024:
            raise ValueError('source torrent too large')
        return torrent_hash(data)
class BridgeClient:
    capabilities = DownloaderCapabilities(False, False, False, False)

    def __init__(self, plugin):
        self.plugin = plugin

    async def auth(self, retry=3):
        # Config readiness only. Real authorization happens on the scoped task endpoint.
        o = self.plugin.config
        return bool(o.endpoint and o.key)

    async def logout(self):
        pass

    async def add_torrents(self, torrent_urls, torrent_files, save_path, category, tags=None):
        try:
            context_keys = [v[6:] for v in (tags or '').split(',') if v.startswith('mnctx:')]
            urls = [torrent_urls] if isinstance(torrent_urls, str) else list(torrent_urls or [])
            files = [torrent_files] if isinstance(torrent_files, bytes) else list(torrent_files or [])
            count = len(context_keys)
            if (not 1 <= count <= 100 or len(set(context_keys)) != count
                    or bool(urls) == bool(files) or len(urls or files) != count):
                return AddResult.FAILED
            # Match by validated BTIH, not fetch completion order. Missing, extra
            # or ambiguous inputs fail before any durable handoff.
            input_hashes = [v1_hash(source) if urls else torrent_hash(source)
                            for source in (urls or files)]
            if len(set(input_hashes)) != count:
                return AddResult.FAILED
            remaining = set(input_hashes)
            payloads = []
            rule_id = None
            for key in context_keys:
                context = await self.plugin.ctx.kv.get('context:'+key)
                if not isinstance(context, dict):
                    return AddResult.FAILED
                current_rule = context['ruleId']
                source_url = context['sourceUrl']
                if (type(current_rule) is not int or current_rule <= 0
                        or not isinstance(source_url, str)
                        or not isinstance(context['releaseTitle'], str)
                        or type(context['episode']) is not int
                        or release_episode(context['releaseTitle']) != context['episode']
                        or hashlib.sha256((str(current_rule)+'\n'+source_url).encode()).hexdigest() != key
                        or (rule_id is not None and current_rule != rule_id)):
                    return AddResult.FAILED
                rule_id = current_rule
                if source_url.lower().startswith('magnet:'):
                    expected_hash = v1_hash(source_url)
                else:
                    expected_hash = await asyncio.to_thread(source_torrent_hash, source_url)
                if expected_hash not in remaining:
                    return AddResult.FAILED
                remaining.remove(expected_hash)
                info_hash = expected_hash
                payloads.append((key, info_hash, {
                    'instanceId': self.plugin.config.instance_id, 'ruleId': current_rule,
                    'magnet': 'magnet:?xt=urn:btih:'+info_hash,
                    'releaseTitle': context['releaseTitle'], 'episode': context['episode']}))
            added = False
            for key, info_hash, payload in payloads:
                reply = await asyncio.to_thread(self.plugin.submit, payload)
                if not isinstance(reply, dict):
                    return AddResult.FAILED
                task = reply.get('data', reply)
                if not isinstance(task, dict):
                    return AddResult.FAILED
                disposition = task.get('disposition')
                if (not isinstance(task.get('taskId'), str) or not task['taskId']
                        or disposition not in ('ACCEPTED', 'DUPLICATE')):
                    return AddResult.FAILED
                # Keep each confirmed receipt even if a later submission fails.
                # A later RSS retry must still ask the server to verify DUPLICATE.
                await self.plugin.ctx.kv.set('receipt:'+key, {
                    'taskId':task['taskId'], 'infoHash':info_hash, 'disposition':disposition})
                added = added or disposition == 'ACCEPTED'
            return AddResult.ADDED if added else AddResult.DUPLICATE
        except (ValueError, KeyError, TypeError, OSError, urllib.error.URLError) as exc:
            # Never log exception text: upstream errors may contain signed URLs or response data.
            self.plugin.ctx.log.warning('MediaNexus release handoff failed type=%s',type(exc).__name__)
            return AddResult.FAILED


class MediaNexusBridge(Plugin[Options]):
    config_model = Options


    async def setup(self):
        Path(self.ctx.data_dir).mkdir(parents=True, exist_ok=True)

    async def migration_rejection(self, torrent, bangumi):
        """Read-only guard shared by filtering and the final handoff boundary."""
        try:
            if bangumi.id is None:
                return None
            async with Database() as db:
                migrated = (await db.session.execute(select(PluginKV).where(
                    PluginKV.plugin_id == 'migration-block',
                    PluginKV.key == 'ani-rule-' + str(bangumi.id)))).scalars().first()
                if migrated is None:
                    return None
                policy = await self.ctx.kv.get('migration-policy:' + str(bangumi.id))
                if not isinstance(policy, dict):
                    return 'migration policy missing or invalid'
                if 'blocked_reason' not in policy or policy['blocked_reason'] is not None:
                    return 'migration policy blocked'
                if policy.get('rss_id') != torrent.rss_id:
                    return 'migration RSS identity mismatch'
                fields = ('rss_link', 'title_raw', 'group_name', 'season',
                          'season_offset', 'episode_offset', 'downloader_id', 'filter', 'title_aliases')
                snapshot = policy.get('rule')
                current = (await db.session.execute(select(Bangumi).where(
                    Bangumi.id == bangumi.id))).scalars().first()
                if (not isinstance(snapshot, dict) or current is None
                        or any(field not in snapshot
                               or type(snapshot[field]) is not type(getattr(current, field))
                               or snapshot[field] != getattr(current, field) for field in fields)):
                    return 'migration rule snapshot mismatch'
                offset = current.episode_offset
            existing = policy.get('existing_episodes')
            excluded = policy.get('excluded_original_episodes')
            original_offset = policy.get('original_episode_offset')
            if (not isinstance(existing, list)
                    or any(type(value) is not int or value <= 0 for value in existing)
                    or not isinstance(excluded, list)
                    or any(type(value) is not int for value in excluded)
                    or type(original_offset) is not int or type(offset) is not int):
                return 'migration policy missing or invalid'
            try:
                raw = release_episode(torrent.name)
            except (ValueError, TypeError):
                return 'migration episode invalid'
            if raw + original_offset in excluded:
                return 'migration original episode excluded'
            canonical = raw + offset
            if canonical <= 0:
                return 'migration canonical episode invalid'
            if canonical in existing:
                return 'migration episode already exists'
            return None
        except Exception:
            # Database/KV failures must never expose credentials or permit a handoff.
            return 'migration policy unavailable'

    @hook(points.TORRENT_FILTER)
    async def filter_migrated_release(self, torrent, release, bangumi):
        reason = await self.migration_rejection(torrent, bangumi)
        return Verdict.reject(reason) if reason is not None else Verdict.ok()

    @hook(points.TORRENT_ADDING)
    async def capture_release(self, request):
        if request.bangumi.id is None or not 1 <= len(request.torrents) <= 100:
            raise ValueError('missing rule or invalid release count')
        contexts = []
        for torrent in request.torrents:
            reason = await self.migration_rejection(torrent, request.bangumi)
            if reason is not None:
                raise ValueError(reason)
            episode = release_episode(torrent.name)
            key = hashlib.sha256((str(request.bangumi.id)+'\n'+torrent.url).encode()).hexdigest()
            contexts.append((key, {'ruleId':request.bangumi.id,
                'releaseTitle':torrent.name, 'sourceUrl':torrent.url, 'episode':episode}))
        if len({key for key, _ in contexts}) != len(contexts):
            raise ValueError('duplicate release source')
        bound = await asyncio.to_thread(self.rule_bound, request.bangumi.id)
        if not bound:
            raise ValueError('unbound rule')
        for key, context in contexts:
            await self.ctx.kv.set('context:'+key, context)
        tags = tuple(t for t in request.tags if not t.startswith('mnctx:')) + tuple(
            'mnctx:'+key for key, _ in contexts)
        return replace(request, tags=tags)

    @provider(points.DOWNLOADER, id='medianexus')
    def client(self):
        return lambda conn: BridgeClient(self)

    @provider(points.API_ROUTER, id='subscription-routes')
    def api_router(self):
        from .subscription_routes import create_router
        return create_router(self)

    def rule_bound(self, rule_id):
        query = urllib.parse.urlencode({'instanceId': self.config.instance_id})
        request = urllib.request.Request(self.config.endpoint+'/api/v1/integrations/autobangumi/rules/'+str(rule_id)+'?'+query,
            headers={'X-AutoBangumi-Key':self.config.key})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
        try:
            with opener.open(request, timeout=15) as response:
                raw = response.read(65537)
                if response.status != 200 or len(raw) > 65536:
                    return False
                reply = json.loads(raw)
                return reply.get('data', reply).get('bound') is True
        except (OSError, ValueError, urllib.error.URLError):
            return False

    def submit(self, payload):
        request = urllib.request.Request(self.config.endpoint+'/api/v1/integrations/autobangumi/releases',
            data=json.dumps(payload).encode(), headers={
                'Content-Type':'application/json','X-AutoBangumi-Key':self.config.key})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
        with opener.open(request, timeout=15) as response:
            if response.status not in (200, 201, 202):
                raise ValueError('release not accepted')
            raw=response.read(65537)
            if len(raw)>65536:
                raise ValueError('oversized response')
            return json.loads(raw)
