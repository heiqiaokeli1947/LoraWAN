"""Run from monitor/ after mvn package, using a private H2 database and no devices."""
import json
import pathlib
import subprocess
import tempfile
import time
import urllib.request
import zipfile

jar = 'backend/target/sensor-monitor-1.0.0.jar'
url = 'http://127.0.0.1:18097/api/operations/alerts'


def get(path=''):
    with urllib.request.urlopen(url + path, timeout=3) as response:
        return json.load(response)


def put(path, mode):
    request = urllib.request.Request(url + path, json.dumps(mode).encode(),
                                     {'Content-Type': 'application/json'}, method='PUT')
    urllib.request.urlopen(request, timeout=3).close()


def test_lifecycle():
    key = '60c5a8fffe760008'
    assert get('/summary')['limits'][key] == dict(mode='ACTIVE', warning=630, critical=960)
    put('/1', 'ACK')
    assert get()['rows'][0]['acknowledgedAt']
    put('/1', 'MUTE')
    assert get()['summary']['critical'] == 0
    put('/1', 'UNMUTE')
    assert get()['summary']['critical'] == 1
    for mode in ['MAINTENANCE', 'DISABLED', 'ACTIVE']:
        put('/device/' + key, mode)
        assert get('/summary')['limits'][key]['mode'] == mode
    assert get('?resolved=true')['rows'][0]['closedByMode']


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as tmp:
        seed = pathlib.Path(tmp) / 'init.sql'
        with zipfile.ZipFile(jar) as archive:
            schema = archive.read('BOOT-INF/classes/schema.sql').decode()
        seed.write_text(schema + """
            INSERT INTO operation_alerts(rule_key,source,title,severity,started_at,changed_at)
            VALUES ('60c5a8fffe760008:device','test','offline','CRITICAL',1,1);
            INSERT INTO remote_node_config(device,request_id,state,requested_at,interval_seconds)
            VALUES ('60c5a8fffe760008',1,'ok',1,300);
            """, encoding='utf8')
        process = subprocess.Popen([
            'java', '-jar', jar, '--server.port=18097', '--server.address=127.0.0.1',
            '--spring.datasource.url=jdbc:h2:mem:alerts',
            '--spring.sql.init.schema-locations=' + seed.as_uri(),
            '--monitor.broker=tcp://127.0.0.1:18798'])
        try:
            for _ in range(60):
                if process.poll() is not None:
                    raise RuntimeError('Local server exited')
                try:
                    if get()['rows'][0]['source'] == 'test':
                        break
                except OSError:
                    pass
                time.sleep(.5)
            else:
                raise TimeoutError('Local alert fixture unavailable')
            test_lifecycle()
            print('Alert lifecycle passed')
        finally:
            process.terminate()
            process.wait()
