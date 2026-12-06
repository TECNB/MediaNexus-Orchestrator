"""Focused SDK-host contract check. All HTTP targets are loopback; no real media writes."""
import asyncio
from dataclasses import replace
import hashlib
import json
import logging
import os
from pathlib import Path
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer

ROOT=Path(__file__).resolve().parent
BOOT=tempfile.TemporaryDirectory(prefix='ab-bridge-check-',dir=os.environ.get('PI_SCRATCH_DIR'))
os.chdir(BOOT.name)
(Path(BOOT.name)/'data').mkdir();(Path(BOOT.name)/'config').mkdir()
sys.path.insert(0,str(Path(os.environ['AB_SRC']).resolve()))
from ab_sdk import points
from ab_sdk.downloader import AddResult
from module.conf import settings
from ab_sdk.ingest import AddRequest,BangumiInfo,TorrentInfo
from module.database import Database
from module.models.config import Plugins
from module.models import Bangumi,Torrent
from module.plugin import host
from module.plugin.loader import discover
from module.plugin.manager import PluginManager
from module.downloader import download_client as dc

INFO=b'd6:lengthi1e4:name8:demo.txt12:piece lengthi16384e6:pieces20:aaaaaaaaaaaaaaaaaaaae'
TORRENT=b'd4:info'+INFO+b'e'
BAD_INFO=INFO.replace(b'demo.txt',b'else.txt')
BAD_TORRENT=b'd4:info'+BAD_INFO+b'e'
H=hashlib.sha1(INFO).hexdigest()
def episode_torrent(episode):
 info=INFO if episode==2 else INFO.replace(b'demo.txt',f'e{episode:03}.txt'.encode())
 return b'd4:info'+info+b'e',hashlib.sha1(info).hexdigest()
STATE={'bodies':[],'mode':'ok','accepted':{},'mismatch':False,'boundChecks':0}
class HTTP(BaseHTTPRequestHandler):
 def log_message(self,*a):pass
 def do_GET(self):
  if self.path.startswith('/api/v1/integrations/autobangumi/rules/'):
   assert self.headers.get('X-AutoBangumi-Key')=='synthetic-machine-key'
   STATE['boundChecks']+=1
   data=json.dumps({'bound':'/109?' in self.path}).encode()
  elif self.path.startswith('/episode/'):
   data=episode_torrent(int(self.path.rsplit('/',1)[1].split('.')[0]))[0]
  else:data=BAD_TORRENT if STATE['mismatch'] else TORRENT
  self.send_response(200);self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
 def do_POST(self):
  assert self.path=='/api/v1/integrations/autobangumi/releases'
  body=json.loads(self.rfile.read(int(self.headers['Content-Length'])));STATE['bodies'].append(body)
  if STATE['mode']=='unauthorized':self.send_response(401);self.end_headers();return
  if STATE['mode']=='drop':self.connection.close();return
  assert self.headers.get('X-AutoBangumi-Key')=='synthetic-machine-key'
  assert set(body)=={'instanceId','ruleId','magnet','releaseTitle','episode'}
  assert body['ruleId']==109 and 2<=body['episode']<=12 and body['instanceId']=='oracle-ab'
  assert f'[{body["episode"]:02}]' in body['releaseTitle']
  key=body['magnet'];disposition='DUPLICATE' if key in STATE['accepted'] else 'ACCEPTED'
  task_id=STATE['accepted'].setdefault(key,'test-task-'+key.rsplit(':',1)[1])
  if STATE['mode']=='drop_after_accept' and body['episode']==3:self.connection.close();return
  task={'disposition':disposition,'taskId':task_id,'status':'PENDING','stage':'created'}
  if STATE['mode']=='no_task':task.pop('taskId')
  if STATE['mode']=='rejected':task['disposition']='REJECTED'
  data=json.dumps({'data':task}).encode()
  self.send_response(200);self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)

async def check(endpoint):
 settings.plugins=Plugins.model_validate({'allow_unsigned':True,'enabled':{'medianexus-bridge':True},
  'options':{'medianexus-bridge':{'endpoint':endpoint,'key':'synthetic-machine-key','instance_id':'oracle-ab'}},
  'slots':{'downloader':'mn'},
  'instances':[{'id':'mn','point':'downloader','provider':'medianexus','options':{'host':endpoint,'path':'/ignored-path','username':'unused','password':'unused','ssl':False}}]})
 candidates,errors=discover(builtin_root=Path(BOOT.name)/'none',local_root=ROOT,entry_point_group='bridge-check-none');assert not errors
 registry=host.get_registry()
 async with Database() as db:
  await db.create_table();await db.run_migrations()
 manager=PluginManager(settings,registry=registry,discover_fn=lambda:(candidates,[]),data_root=Path(BOOT.name)/'plugins')
 await manager.start();host.set_runner(manager.runner)
 try:
  assert any(s.id=='medianexus-bridge' and s.state=='active' for s in manager.statuses()),[(s.id,s.state,s.error) for s in manager.statuses()]
  assert host.provider(points.DOWNLOADER,'medianexus') is not None
  b=Bangumi(id=109,official_title='Synthetic Show',title_raw='Synthetic Show',season=1)
  async def add(url,rule=b,title='[Test] Synthetic Show [02][1080p]'):
   async with dc.DownloadClient() as c:return await c.add_torrent(Torrent(name=title,url=url),rule)
  async def batch(items):
   async with dc.DownloadClient() as c:return await c.add_torrent(items,b)
  def request(items):
   return AddRequest(bangumi=BangumiInfo(id=109,official_title='Synthetic Show',title_raw='Synthetic Show',season=1),
    torrents=tuple(TorrentInfo(name=t.name,url=t.url) for t in items),save_path='/tmp',category='Bangumi',tags=('ab:109',))
  def title(episode):return f'[Test] Synthetic Show [{episode:02}][1080p]'
  req=request([Torrent(name=title(2),url=endpoint+'/fixture.torrent')])
  transformed=await manager.runner.transform(points.TORRENT_ADDING,req,expect=AddRequest,check=lambda v:True)
  assert len([t for t in transformed.tags if t.startswith('mnctx:')])==1
  n=len(STATE['bodies'])
  first=await add(endpoint+'/fixture.torrent')
  assert first is AddResult.ADDED,[(s.id,s.state,s.error) for s in manager.statuses()]
  assert len(STATE['bodies'])==n+1 and STATE['bodies'][-1]['magnet']=='magnet:?xt=urn:btih:'+H
  assert await add(endpoint+'/fixture.torrent') is AddResult.DUPLICATE
  assert await add('magnet:?xt=urn:btih:'+H) is AddResult.DUPLICATE
  from unittest.mock import patch
  n=len(STATE['bodies'])
  with patch('ab_plugin_medianexus_bridge.medianexus_bridge.source_torrent_hash', return_value='f'*40):
   assert await add(endpoint+'/fixture.torrent') is AddResult.FAILED
  assert len(STATE['bodies'])==n
  n=len(STATE['bodies'])
  assert await add('magnet:?xt=urn:btih:'+'b'*40,Bangumi(id=110,official_title='Other',season=1)) is AddResult.FAILED
  assert len(STATE['bodies'])==n
  STATE['mode']='unauthorized';assert await add('magnet:?xt=urn:btih:'+'c'*40) is AddResult.FAILED
  STATE['mode']='drop';assert await add('magnet:?xt=urn:btih:'+'d'*40) is AddResult.FAILED
  STATE['mode']='ok'
  async with dc.DownloadClient() as c:
   assert await c.get_torrent_info()==[] and not await c.delete_torrent(H)
   assert not (await c.rename_torrent_file(H,'x','y')).succeeded
  module=next(v for v in sys.modules.values() if getattr(v,'__file__','') and str(getattr(v,'__file__','')).endswith('medianexus_bridge.py'))
  assert module.torrent_hash(TORRENT)==H
  for raw in [TORRENT+b'extra',b'd4:info'+INFO+b'4:info'+INFO+b'e',b'not torrent']:
   try:module.torrent_hash(raw)
   except (ValueError,TypeError):pass
   else:raise AssertionError('unsafe torrent accepted')
  for value in ['Show [01-02]','Show [01.5]','Show OVA [01]','No episode']:
   try:module.release_episode(value)
   except ValueError:pass
   else:raise AssertionError('ambiguous release accepted')

  # Exercise the real facade's multi-file fetch, adding hook, tags and provider.
  observed=[]
  original=module.BridgeClient.add_torrents
  async def observe(self,*args,**kwargs):
   observed.append(self)
   return await original(self,*args,**kwargs)
  module.BridgeClient.add_torrents=observe
  items=[Torrent(name=title(ep),url=endpoint+f'/episode/{ep}.torrent') for ep in (2,3)]
  n=len(STATE['bodies']);bound=STATE['boundChecks']
  assert await batch(items) is AddResult.ADDED
  assert STATE['boundChecks']==bound+1
  assert [(v['episode'],v['magnet']) for v in STATE['bodies'][n:]]==[
   (ep,'magnet:?xt=urn:btih:'+episode_torrent(ep)[1]) for ep in (2,3)]
  assert await batch(items) is AddResult.DUPLICATE
  client=observed[-1];plugin=client.plugin
  captured=await plugin.capture_release(request(items))
  tags=','.join(captured.tags)
  # Fetch completion order is irrelevant; exact hashes identify contexts.
  assert await client.add_torrents([], [episode_torrent(3)[0],TORRENT],'/tmp','Bangumi',tags) is AddResult.DUPLICATE
  n=len(STATE['bodies'])
  for urls,files,bad_tags in [
   ([],[TORRENT],tags),
   (['magnet:?xt=urn:btih:'+H],[episode_torrent(3)[0]],tags),
   ([],[TORRENT,BAD_TORRENT],tags),
   ([],[TORRENT,TORRENT],tags),
   ([],[TORRENT,episode_torrent(3)[0]],tags+',mnctx:'+'0'*64),
   ([],[TORRENT,episode_torrent(3)[0]],'mnctx:'+'0'*64+',mnctx:'+'1'*64),
   ([],[TORRENT]*101,','.join('mnctx:'+str(i) for i in range(101)))]:
   assert await client.add_torrents(urls,files,'/tmp','Bangumi',bad_tags) is AddResult.FAILED
  assert len(STATE['bodies'])==n
  keys=[tag[6:] for tag in captured.tags if tag.startswith('mnctx:')]
  other_key=hashlib.sha256(('110\n'+items[1].url).encode()).hexdigest()
  await plugin.ctx.kv.set('context:'+other_key,{'ruleId':110,'sourceUrl':items[1].url,'releaseTitle':title(3),'episode':3})
  assert await client.add_torrents([], [TORRENT,episode_torrent(3)[0]],'/tmp','Bangumi',
   'mnctx:'+keys[0]+',mnctx:'+other_key) is AddResult.FAILED
  assert len(STATE['bodies'])==n
  bound=STATE['boundChecks']
  for invalid in [replace(request(items),torrents=()),
   replace(request(items),torrents=request(items).torrents*51),
   replace(request(items),bangumi=replace(request(items).bangumi,id=None)),
   request([items[0],Torrent(name='Synthetic Show [02-03]',url=items[1].url)]),
   request([items[0],items[0]])]:
   try:await plugin.capture_release(invalid)
   except ValueError:pass
   else:raise AssertionError('invalid capture accepted')
  assert len(STATE['bodies'])==n
  assert STATE['boundChecks']==bound

  # Native subscribe can send eleven independent episodes in one call.
  eleven=[Torrent(name=title(ep),url='magnet:?xt=urn:btih:'+episode_torrent(ep)[1]) for ep in range(2,13)]
  n=len(STATE['bodies'])
  assert await batch(eleven) is AddResult.ADDED
  assert [v['episode'] for v in STATE['bodies'][n:]]==list(range(2,13))
  n=len(STATE['bodies'])
  assert await batch(eleven) is AddResult.DUPLICATE
  assert len(STATE['bodies'])==n+11

  # The server accepts both, but loses the second response. Never roll back or
  # automatically replay; retain the first receipt, then verify via RSS singles.
  lost=[Torrent(name=title(ep),url='magnet:?xt=urn:btih:'+digit*40) for ep,digit in [(2,'e'),(3,'f')]]
  captured=await plugin.capture_release(request(lost))
  keys=[tag[6:] for tag in captured.tags if tag.startswith('mnctx:')]
  STATE['mode']='drop_after_accept';n=len(STATE['bodies'])
  assert await batch(lost) is AddResult.FAILED
  assert len(STATE['bodies'])==n+2
  receipt=await plugin.ctx.kv.get('receipt:'+keys[0])
  assert receipt['disposition']=='ACCEPTED' and receipt['taskId']
  assert not await plugin.ctx.kv.get('receipt:'+keys[1])
  assert all(t.url in STATE['accepted'] for t in lost)
  STATE['mode']='ok';n=len(STATE['bodies'])
  for t in lost:assert await add(t.url,title=t.name) is AddResult.DUPLICATE
  assert len(STATE['bodies'])==n+2
  for key in keys:
   receipt=await plugin.ctx.kv.get('receipt:'+key)
   assert receipt['disposition']=='DUPLICATE' and receipt['taskId']
  for mode in ('no_task','rejected'):
   STATE['mode']=mode;n=len(STATE['bodies'])
   assert await batch(lost) is AddResult.FAILED
   assert len(STATE['bodies'])==n+1
  STATE['mode']='ok'
  module.BridgeClient.add_torrents=original
  print(json.dumps({'actualSdkHostLoaded':True,'actualAddingHookAndFacade':True,'torrentAndMagnetSameBtih':True,
   'machineHeaderAndPayload':True,'acceptedDuplicateMapped':True,'independentEpisodeBatch11Accepted':True,
   'batchFilesMatchedByHash':True,'wholeBatchValidatedBeforeSubmit':True,'mixedRulesAndSourcesRejected':True,
   'unboundRuleMissingRuleAndCollectionTitleRejected':True,'batchReplayVerified':True,
   'partialLostResponseKeepsReceiptsAndRssVerifiesDuplicate':True,'taskIdAndDispositionRequired':True,
   'authAndLostResponseNotAccepted':True,'unsupportedFilesystemOperationsSkipped':True,
   'malformedTorrentRejected':True,'noRealMediaWrites':True},indent=2))
 finally:
  await dc.shutdown();dc._reset_client_cache();host.set_runner(None);await manager.stop()
if __name__=='__main__':
 logging.basicConfig(level=logging.CRITICAL)
 server=ThreadingHTTPServer(('127.0.0.1',0),HTTP);t=threading.Thread(target=server.serve_forever,daemon=True);t.start()
 try:asyncio.run(check('http://127.0.0.1:'+str(server.server_port)))
 finally:server.shutdown();server.server_close();t.join();BOOT.cleanup()
