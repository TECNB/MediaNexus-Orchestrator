#!/usr/bin/python3
"""Use the configured account in memory only. No credentials in arguments or persistent config."""
import base64, datetime, json, os, subprocess, sys, time, urllib.request

scope = sys.argv[1]
account, folder = {'TV': ('MEDIA_B', 'TV'), 'Adult': ('ADULT', 'Adult')}[scope]
token = subprocess.check_output(['docker','exec','oracle-medianexus-orchestrator','printenv',
                                 'MEDIANEXUS_PIKPAK_PAT_'+account+'_TOKEN'],timeout=10).decode().strip()
claims = json.loads(base64.urlsafe_b64decode(token.split('.')[1]+'==='))
if claims['exp'] < time.time()+3600:
    raise SystemExit('account renewal required')
req = urllib.request.Request('https://user.mypikpak.com/v1/user/me',headers={'Authorization':'Bearer '+token})
with urllib.request.urlopen(req,timeout=10) as response:
    user = json.load(response)
if user.get('sub',user.get('id')) != claims['sub'] or len(user['email'].splitlines()) != 1:
    raise SystemExit('account mismatch')
fd = os.memfd_create('read-config')
os.set_inheritable(fd,True)
expiry = datetime.datetime.fromtimestamp(claims['exp'],datetime.timezone.utc).isoformat()
conf = dict(access_token=token,token_type='Bearer',expiry=expiry)
os.write(fd,('[media]\ntype = pikpak\nuser = '+user['email']+'\ntoken = '+json.dumps(conf)+'\n').encode())
os.lseek(fd,0,0)
exe='/opt/medianexus-rclone-pilot/rclone'
os.execv(exe,[exe,'mount','media:Media/'+folder,'/mnt/medianexus-read-'+scope,'--config','/proc/self/fd/'+str(fd),
              '--devname','medianexus-read-'+scope,'--allow-other','--read-only','--dir-cache-time','1s',
              '--attr-timeout','1s','--poll-interval','0','--vfs-cache-mode','full','--vfs-cache-max-size','512M',
              '--cache-dir','/srv/media/replicas/runtime/rclone-read-'+scope,'--vfs-read-chunk-size','4M',
              '--vfs-read-chunk-size-limit','64M','--vfs-read-chunk-streams','0','--buffer-size','2M',
              '--vfs-read-ahead','8M','--contimeout','8s','--timeout','20s','--retries','1',
              '--low-level-retries','2','--log-level','ERROR'])
