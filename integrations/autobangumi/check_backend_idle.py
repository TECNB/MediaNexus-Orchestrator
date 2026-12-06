"""Fail closed before backend replacement when persistent tasks still hold work."""
import json
import subprocess

sql = '\n'.join(
    f"SELECT '{kind}',COUNT(*) FROM {table} WHERE status IN ('PENDING','SUBMITTED','DOWNLOADING','ORGANIZING');"
    for kind, table in [('anime', 'anime_magnet_ingest_tasks'), ('movie', 'movie_magnet_ingest_tasks'),
                        ('series', 'series_magnet_ingest_tasks'), ('adult', 'adult_magnet_ingest_tasks')]
) + "\nSELECT 'journal',COUNT(*) FROM library_organization_journal WHERE status <> 'COMPLETE';"
result = subprocess.run(
    ['docker', 'exec', '-e', 'RELEASE_CHECK_SQL=' + sql, 'oracle-mysql', 'sh', '-c',
     'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot medianexus -N -B -e "$RELEASE_CHECK_SQL"'],
    check=True, capture_output=True, text=True)
counts = {kind: int(count) for kind, count in (row.split('\t') for row in result.stdout.splitlines())}
assert set(counts) == {'anime', 'movie', 'series', 'adult', 'journal'}, 'incomplete queue observation'
print('BACKEND_RELEASE_QUEUE', json.dumps(counts, sort_keys=True))
if any(counts.values()):
    raise SystemExit('Backend release blocked: unresolved persistent tasks; inspect original tasks without replaying writes.')
print('BACKEND_RELEASE_IDLE')
