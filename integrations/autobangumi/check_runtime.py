"""Read-only production wiring check; credentials remain inside the AB process."""
import json
from pathlib import Path
import urllib.parse
import urllib.request

config = json.loads(Path('/app/config/config.json').read_text())
plugins = config['plugins']
assert plugins['enabled'].get('medianexus-bridge') is True, 'bridge disabled'
slot = plugins['slots']['downloader']
instance = next(i for i in plugins['instances'] if i['id'] == slot)
assert instance['point'] == 'downloader' and instance['provider'] == 'medianexus', 'wrong downloader slot'
options = plugins['options']['medianexus-bridge']
assert options.get('key') and options.get('instance_id'), 'missing bridge configuration'
origin = urllib.parse.urlsplit(options['endpoint'])
assert origin.scheme in ('http', 'https') and origin.hostname and not origin.username and not origin.password
assert origin.path in ('', '/') and not origin.query and not origin.fragment
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None
request = urllib.request.Request(options['endpoint'].rstrip('/') + '/api/v1/health')
with urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect()).open(request, timeout=15) as response:
    assert json.load(response)['data']['status'] == 'UP', 'backend not healthy'
print('AB_RUNTIME_WIRING_OK')
