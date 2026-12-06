"""Focused SDK-host contract check. All HTTP targets are loopback; no real media writes."""
import asyncio
import hashlib
import importlib.util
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
from module.plugin.registry import ExtensionPoint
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
BAD_INFO=b'd6:lengthi1e4:name8:other.txt12:piece lengthi16384e6:pieces20:bbbbbbbbbbbbbbbbbbbbe'
BAD_TORRENT=b'd4:info'+BAD_INFO+b'e'
H=hashlib.sha1(INFO).hexdigest()
STATE={'bodies':[],'mode':'ok','accepted':{},'mismatch':False}
class HTTP(BaseHTTPRequestHandler):
 def log_message(self,*a):pass
 def do_GET(self):
  if self.path.startswith('/api/v1/integrations/autobangumi/rules/'):
   assert self.headers.get('X-AutoBangumi-Key')=='synthetic-machine-key'
   data=json.dumps({'bound':'/109?' in self.path}).encode()
  else:data=BAD_TORRENT if STATE['mismatch'] else TORRENT
  self.send_response(200);self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
 def do_POST(self):
  assert self.path=='/api/v1/integrations/autobangumi/releases'
  body=json.loads(self.rfile.read(int(self.headers['Content-Length'])));STATE['bodies'].append(body)
  if STATE['mode']=='unauthorized':self.send_response(401);self.end_headers();return
  if STATE['mode']=='drop':self.connection.close();return
  assert self.headers.get('X-AutoBangumi-Key')=='synthetic-machine-key'
  assert set(body)=={'instanceId','ruleId','magnet','releaseTitle','episode'}
  assert body['ruleId']==109 and body['episode']==2 and body['instanceId']=='oracle-ab'
  key=body['magnet'];disposition='DUPLICATE' if key in STATE['accepted'] else 'ACCEPTED';STATE['accepted'][key]='test-task-id'
  data=json.dumps({'data':{'disposition':disposition,'taskId':'test-task-id','status':'PENDING','stage':'created'}}).encode()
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
  req=AddRequest(bangumi=BangumiInfo(id=109,official_title='Synthetic Show',title_raw='Synthetic Show',season=1),torrents=(TorrentInfo(name='[Test] Synthetic Show [02][1080p]',url=endpoint+'/fixture.torrent'),),save_path='/tmp',category='Bangumi',tags=('ab:109',))
  transformed=await manager.runner.transform(points.TORRENT_ADDING,req,expect=AddRequest,check=lambda v:True)
  bridge_tags=[t for t in transformed.tags if t.startswith('mnctx:')]
  print('HOOK_DIAGNOSTIC',{'bridgeTags':len(bridge_tags),'failureCount':manager.breaker._failures.get('medianexus-bridge',0),'pluginState':[(s.id,s.state,s.error) for s in manager.statuses()]})

  n=len(STATE['bodies'])
  first=await add(endpoint+'/fixture.torrent')
  assert first is AddResult.ADDED,[(s.id,s.state,s.error) for s in manager.statuses()]
  assert len(STATE['bodies'])==n+1 and STATE['bodies'][-1]['magnet']=='magnet:?xt=urn:btih:'+H
  assert await add(endpoint+'/fixture.torrent') is AddResult.DUPLICATE
  assert await add('magnet:?xt=urn:btih:'+H) is AddResult.DUPLICATE
  STATE['mismatch']=True;n=len(STATE['bodies'])
  assert await add(endpoint+'/fixture.torrent') is AddResult.FAILED
  assert len(STATE['bodies'])==n
  STATE['mismatch']=False
  n=len(STATE['bodies'])
  assert await add('magnet:?xt=urn:btih:'+'b'*40,Bangumi(id=110,official_title='Other',season=1)) is AddResult.FAILED
  assert len(STATE['bodies'])==n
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
  for title in ['Show [01-02]','Show [01.5]','Show OVA [01]','No episode']:
   try:module.release_episode(title)
   except ValueError:pass
   else:raise AssertionError('ambiguous release accepted')
  print(json.dumps({'actualSdkHostLoaded':True,'actualAddingHookAndFacade':True,'torrentAndMagnetSameBtih':True,'machineHeaderAndPayload':True,'acceptedDuplicateMapped':True,'unboundRuleAndBatchRejected':True,'authAndLostResponseNotAccepted':True,'unsupportedFilesystemOperationsSkipped':True,'malformedTorrentRejected':True,'noRealMediaWrites':True},indent=2))
 finally:
  await dc.shutdown();dc._reset_client_cache();host.set_runner(None);await manager.stop()
if __name__=='__main__':
 logging.basicConfig(level=logging.CRITICAL)
 server=ThreadingHTTPServer(('127.0.0.1',0),HTTP);t=threading.Thread(target=server.serve_forever,daemon=True);t.start()
 try:asyncio.run(check('http://127.0.0.1:'+str(server.server_port)))
 finally:server.shutdown();server.server_close();t.join();BOOT.cleanup()
