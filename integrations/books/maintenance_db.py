import ipaddress
import json
import re
import subprocess
from pathlib import Path


CHECK = 'com.medianexus.orchestrator.maintenance.BooksMaintenanceCheck'
NETWORK = 'oracle-database'


def require(condition):
    if not condition:
        raise RuntimeError('unverified books database identity')


def target(api, java):
    env = java['Config']['Env']
    urls = [item for item in env if item.startswith('MEDIANEXUS_DB_URL=')]
    require(len(urls) == 1 and not any(item.startswith(('SPRING_DATASOURCE_', 'SPRING_APPLICATION_JSON=',
            'LOADER_', '_JAVA_OPTIONS=', 'JDK_JAVA_OPTIONS=', 'SPRING_CONFIG_')) for item in env))
    for item in env:
        if item.startswith('JAVA_TOOL_OPTIONS='):
            require(re.fullmatch(r'JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=\d+(?:\.\d+)? -XX:ActiveProcessorCount=[1-9]\d*', item))
        if item.startswith('MEDIANEXUS_DB_SSH_TUNNEL_ENABLED='):
            require(item.endswith('=false'))
    match = re.fullmatch(r'MEDIANEXUS_DB_URL=jdbc:mysql://([a-z0-9][a-z0-9._-]*):3306/medianexus(?:\?[^;#]*)?', urls[0])
    require(match and java['State']['Running'] and java['Config']['Entrypoint'] == ['java', '-jar', '/app/medianexus-orchestrator.jar']
            and not java['Config']['Cmd'])
    alias = match[1]
    if 'serverRSAPublicKeyFile=' in urls[0]:
        key, = re.findall(r'[?&]serverRSAPublicKeyFile=([^&]+)', urls[0])
        require(re.fullmatch(r'/(?:[A-Za-z0-9_-]+/)+[A-Za-z0-9_.-]+\.pem', key)
                and any(entry['Destination'] == key and not entry['RW'] for entry in java['Mounts']))
    database = api.docker('inspect', 'oracle-mysql')
    networks = java['NetworkSettings']['Networks']
    attached = database['NetworkSettings']['Networks']
    require(database['Name'] == '/oracle-mysql' and database['State']['Running']
            and set(networks).intersection(attached) == {NETWORK})
    endpoint = attached[NETWORK]
    address = endpoint['IPAddress']
    hostname = database['Config']['Hostname']
    require(ipaddress.IPv4Address(address).is_private and re.fullmatch('[a-zA-Z0-9][a-zA-Z0-9.-]*', hostname)
            and alias in endpoint['Aliases'] and alias in endpoint['DNSNames']
            and endpoint['NetworkID'] == networks[NETWORK]['NetworkID'])
    network = api.docker('network', 'inspect', NETWORK)
    members = network['Containers']
    require(network['Internal'] and network['Id'] == endpoint['NetworkID'] and java['Id'] in members
            and members[database['Id']]['IPv4Address'].split('/')[0] == address)
    rows = api.run('docker', 'inspect', '--format', '{{.Id}} {{json .NetworkSettings.Networks}}', *sorted(members), timeout=8)
    seen = set()
    for line in rows.splitlines():
        identity, raw = line.split(' ', 1)
        require(identity not in seen)
        seen.add(identity)
        peer = json.loads(raw)[NETWORK]
        require(peer['NetworkID'] == network['Id'])
        if identity != database['Id']:
            require(address != peer['IPAddress'] and alias not in (peer.get('Aliases') or [])
                    and alias not in (peer.get('DNSNames') or []))
    require(seen == set(members))
    return java['Id'], java['State']['StartedAt'], database['Id'], database['State']['StartedAt'], network['Id'], address, hostname


def java_process(api, java):
    pid = java['State']['Pid']
    members = api.run('docker', 'top', java['Id'], '-eo', 'pid', timeout=8).split()[1:]
    require(java['HostConfig']['Init'] is True and len(members) == 2 and str(pid) in members
            and all(member.isdecimal() for member in members))
    child, = [member for member in members if member != str(pid)]
    process = Path('/proc') / child
    require((Path('/proc') / str(pid) / 'comm').read_text().strip() in ('docker-init', 'tini')
            and int(re.search(r'^PPid:\s+(\d+)', (process / 'status').read_text(), re.M)[1]) == pid
            and (process / 'cmdline').read_bytes() == b'java\0-jar\0/app/medianexus-orchestrator.jar\0')
    return process


def database_ports(process, address):
    sockets = {item.readlink().as_posix() for item in (process / 'fd').iterdir()}
    remote = ipaddress.IPv4Address(address).packed[::-1].hex().upper() + ':0CEA'
    ports = set()
    for table in ('tcp', 'tcp6'):
        for line in (process / 'net' / table).read_text().splitlines()[1:]:
            fields = line.split()
            if fields[2] in (remote, '0000000000000000FFFF0000' + remote) and fields[3] == '01':
                require('socket:[' + fields[9] + ']' in sockets)
                ports.add(int(fields[1].split(':')[1], 16))
    require(ports)
    return ','.join(map(str, sorted(ports)))


def check_database(api, java, *, frozen=None, image=None):
    identity = target(api, java)
    process = java_process(api, java)
    ports = database_ports(process, identity[-2])
    command = ['docker', 'exec', java['Id'], 'java']
    options = {}
    if image is not None:
        require(frozen and re.fullmatch('sha256:[a-f0-9]{64}', image))
        command = [*api.COMPOSE, '-f', '-', 'run', '--rm', '--no-deps', '--pull', 'never', '-T',
                   '--entrypoint', 'java', api.JAVA]
        options['input'] = json.dumps({'services': {api.JAVA: {'image': image}}})
    try:
        result = api.run(*command, '-XX:-UsePerfData', '-Xmx64m', '-Dloader.main=' + CHECK,
                         '-cp', '/app/medianexus-orchestrator.jar', 'org.springframework.boot.loader.launch.PropertiesLauncher',
                         *identity[-2:], ports, *(frozen or ()), timeout=25, stderr=subprocess.DEVNULL, **options)
    except subprocess.CalledProcessError:
        raise RuntimeError('Java books check unavailable or blocked; verify readonly baseline') from None
    if frozen:
        require(re.fullmatch(r'BOOKS_FROZEN_V1 [a-f0-9]{64}', result))
    elif result != 'BOOKS_MAINTENANCE_V1 CLEAR':
        raise RuntimeError('unresolved tasks, grants or subscriptions; require reviewed Java probe')
    require(target(api, api.live(api.JAVA)) == identity)
    require(java_process(api, java) == process and database_ports(process, identity[-2]) == ports)
    if frozen:
        return result.split()[1]
