import json
import subprocess
import unittest
from unittest.mock import Mock, patch

from . import maintenance_db as database


class DatabaseTests(unittest.TestCase):
    def setUp(self):
        for name, value in [('java_process', 'child'), ('database_ports', '3333,4444')]:
            guard = patch.object(database, name, return_value=value)
            guard.start()
            self.addCleanup(guard.stop)
        self.api = Mock()
        self.alias = 'project-db.internal'
        self.java = dict(Id='site', State=dict(Running=True, StartedAt='first'), Config=dict(
            Entrypoint=['java', '-jar', '/app/medianexus-orchestrator.jar'], Cmd=None,
            Env=['MEDIANEXUS_DB_URL=jdbc:mysql://project-db.internal:3306/medianexus?useUnicode=true']))
        self.mysql = dict(Id='database', Name='/oracle-mysql', Config=dict(Hostname='db-host'),
                          State=dict(Running=True, StartedAt='current'))
        self.network = dict(Id='private', Internal=True, Containers={})
        for number, container in enumerate((self.java, self.mysql), 2):
            address = f'10.0.0.{number}'
            aliases = [self.alias] if container is self.mysql else ['site']
            endpoint = dict(NetworkID='private', IPAddress=address, Aliases=aliases, DNSNames=aliases)
            container['NetworkSettings'] = dict(Networks={database.NETWORK: endpoint})
            self.network['Containers'][container['Id']] = dict(IPv4Address=address + '/24')
        self.api.docker.side_effect = lambda *args: self.network if args[0] == 'network' else self.mysql
        self.api.live.return_value = self.java
        self.api.run.side_effect = self.command
        self.reply = 'BOOKS_MAINTENANCE_V1 CLEAR'
        self.launches = []

    def command(self, *args, **options):
        if args[1] == 'inspect':
            return '\n'.join(item['Id'] + ' ' + json.dumps(item['NetworkSettings']['Networks'])
                             for item in (self.java, self.mysql))
        self.launches.append(args)
        if isinstance(self.reply, Exception):
            raise self.reply
        return self.reply

    def test_alias_with_unique_database_and_no_forwarded_credentials(self):
        database.check_database(self.api, self.java)
        command, = self.launches
        self.assertEqual(command[:4], ('docker', 'exec', 'site', 'java'))
        self.assertIn('-Dloader.main=' + database.CHECK, command)
        self.assertEqual(command[-3:], ('10.0.0.3', 'db-host', '3333,4444'))
        self.assertNotIn('jdbc:', str(command))
        self.assertNotIn('SELECT', str(command))

    def test_frozen_bootstrap_uses_target_image_and_rejects_legacy_clear(self):
        self.api.COMPOSE = ['docker', 'compose']
        self.api.JAVA = 'java-service'
        image = 'sha256:' + 'a' * 64
        scope = ('11111111-1111-4111-8111-111111111111', 'KXO:12:34')
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java, frozen=scope, image=image)
        self.reply = 'BOOKS_FROZEN_V1 ' + 'b' * 64
        self.assertEqual(database.check_database(self.api, self.java, frozen=scope, image=image), 'b' * 64)
        command = self.launches[-1]
        self.assertIn('--no-deps', command)
        self.assertIn('--rm', command)
        self.assertEqual(command[-2:], scope)
        self.assertNotIn('jdbc:', str(command))
        self.assertEqual(database.check_database(self.api, self.java, frozen=scope), 'b' * 64)
        self.assertEqual(self.launches[-1][:3], ('docker', 'exec', 'site'))
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)

    def test_duplicate_alias_and_override_rejected_before_exec(self):
        self.java['NetworkSettings']['Networks'][database.NETWORK]['Aliases'].append(self.alias)
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
        self.java['NetworkSettings']['Networks'][database.NETWORK]['Aliases'].pop()
        self.java['Config']['Env'].append('SPRING_DATASOURCE_URL=other')
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
        self.assertFalse(self.launches)

    def test_wrong_network_or_endpoint(self):
        self.network['Internal'] = False
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
        self.network['Internal'] = True
        self.mysql['NetworkSettings']['Networks'][database.NETWORK]['IPAddress'] = '10.0.0.4'
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
        self.assertFalse(self.launches)

    def test_old_image_extra_output_and_timeout_never_fallback(self):
        for failure in (subprocess.CalledProcessError(1, 'java'), self.reply + '\nextra', '',
                        subprocess.TimeoutExpired('java', 15)):
            self.reply = failure
            self.launches.clear()
            with self.assertRaises(subprocess.TimeoutExpired if isinstance(failure, subprocess.TimeoutExpired) else RuntimeError):
                database.check_database(self.api, self.java)
            self.assertEqual(len(self.launches), 1)

    def test_generation_drift_after_clear(self):
        self.api.live.return_value = {**self.java, 'State': dict(Running=True, StartedAt='changed')}
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)

    def test_only_resource_options_and_readonly_public_key(self):
        config = self.java['Config']
        config['Env'].append('JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60.0 -XX:ActiveProcessorCount=2')
        config['Env'][0] += '&serverRSAPublicKeyFile=/run/db/server.pem'
        self.java['Mounts'] = [dict(Destination='/run/db/server.pem', RW=False)]
        database.check_database(self.api, self.java)
        self.java['Mounts'][0]['RW'] = True
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
        self.java['Mounts'][0]['RW'] = False
        config['Env'][-1] += ' -Dspring.datasource.url=other'
        with self.assertRaises(RuntimeError):
            database.check_database(self.api, self.java)
