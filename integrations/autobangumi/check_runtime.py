"""Read-only production wiring check; credentials remain inside the AB process."""
import json
from pathlib import Path
import urllib.parse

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
# Installation also runs during a backend restart window. Check local wiring only;
# the outer deployment owns the backend readiness gate after service startup.
print('AB_RUNTIME_WIRING_OK')
