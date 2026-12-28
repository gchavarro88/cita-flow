"""Run from backend root after mvn package, with sibling UI, Chrome and Playwright."""
import base64
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()


def sql(statement):
    return docker('exec', container, 'sh', '-c',
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -B guide_test -e "$1"', 'sh', statement)


def call(path, token=None, data=None, expected=200, method=None):
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=30)
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    conn.request(method or ('POST' if data is not None else 'GET'), '/api/v1/' + path,
                 None if data is None else json.dumps(data), headers)
    response = conn.getresponse()
    body = response.read()
    conn.close()
    assert response.status == expected, (path, response.status, expected)
    return json.loads(body or '{}')


def login(user, role='COMPANY_ADMIN', company=None):
    return call('auth/login', data=dict(email=user+'@example.test', password=password, role=role,
                                        company=company or user))['accessToken']


def exercise():
    root = login('root', 'SUPER_ADMIN')
    for slug in ('alpha', 'beta'):
        sql('CREATE DATABASE citaflow_tenant_' + slug)
        call('platform/companies', root, dict(slug=slug, name=slug, timeZone='America/Bogota', currency='COP',
             admin=dict(name='Admin '+slug, email=slug+'@example.test', password=password)))
    admin = login('alpha')
    other = login('beta')
    path = 'companies/alpha/onboarding'
    assert sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='7' AND success=1") == '1'
    assert call(path, admin)['state'] == 'GUIDED'
    call(path, root, expected=403)
    call(path, other, expected=403)
    call(path, expected=401)
    call(path, other, dict(action='NEXT', version=0), 403, 'PUT')
    call(path, admin, dict(action='FINISH', version=0), 422, 'PUT')
    call(path+'/services', admin, dict(name='Invalid', price=-1, durationMinutes=1), 400)
    sql("""UPDATE company SET onboarding_state=DEFAULT WHERE slug='beta';
        INSERT INTO account(subject) VALUES ('second');
        INSERT INTO local_credential SELECT a.id,'second@example.test','Second',l.password_hash,0
        FROM account a JOIN local_credential l ON l.email='alpha@example.test' WHERE a.subject='second';
        INSERT INTO membership SELECT c.id,a.id,'COMPANY_ADMIN' FROM account a JOIN company c
        ON c.slug='alpha' WHERE a.subject='second'""")
    second = login('second', company='alpha')
    print('Authorization, initial state and validation OK')
    subprocess.run(['node', 'tests/onboarding.cjs'], cwd='../cita-flow-ui', check=True,
                   env=dict(PATH=os.environ['PATH'], NODE_PATH=os.getenv('NODE_PATH', ''),
                            GUIDE_PASSWORD=password, GUIDE_PORT=str(port)))
    result = call(path, second)
    assert result['state'] == 'DONE' and result['ready'] and result['city'] == 'Bogotá'
    assert call('companies/beta/onboarding', other)['state'] == 'LEGACY'
    call(path, admin, dict(action='BACK', version=0), 409, 'PUT')
    call(path+'/services', admin, dict(name='Manicura', price=1000, durationMinutes=10), 409)
    call(path+'/owner', admin, dict(name='Retry'), 204)
    employee = login('staff', 'EMPLOYEE', 'alpha')
    call(path, employee, expected=403)
    call(path+'/owner', employee, dict(name='Bad'), 403)
    assert sql("SELECT visual_theme FROM citaflow_tenant_alpha.company_profile WHERE id=1") == 'nails'
    assert sql("SELECT instagram_url FROM citaflow_tenant_alpha.company_profile WHERE id=1") == 'https://www.instagram.com/estudioalba/'
    assert sql("SELECT COUNT(*) FROM membership m JOIN company c ON c.id=m.company_id WHERE c.slug='alpha' AND role='EMPLOYEE'") == '1'
    assert sql('SELECT COUNT(*) FROM citaflow_tenant_alpha.employee') == '2'
    assert sql('SELECT COUNT(*) FROM citaflow_tenant_alpha.service') == '1'
    assert sql('SELECT COUNT(*) FROM citaflow_tenant_alpha.appointment') == '0'
    assert sql('SELECT COUNT(*) FROM citaflow_tenant_beta.service') == '0'
    sql("UPDATE subscription SET expires_at_utc=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE company_id=(SELECT id FROM company WHERE slug='alpha')")
    call(path, admin, expected=402)
    sql("UPDATE company SET status='INACTIVE' WHERE slug='alpha'")
    call(path, admin, expected=404)
    print('Persistence, isolation, permissions, retries, expiry, zero bookings OK')


def wait(check):
    for _ in range(150):
        if check():
            return
        time.sleep(.3)
    raise TimeoutError()


showcase = '--showcase' in sys.argv
password = secrets.token_hex(20)
jar, = Path('target').glob('citaflow-*.jar')
container = docker('run', '--pull=never', '--rm', '-d', '-p', '127.0.0.1::3306',
                   '-e', 'MYSQL_DATABASE=guide_test', '-e', 'MYSQL_ROOT_PASSWORD='+password, 'mysql:8.4')
try:
    wait(lambda: docker('exec', container, 'sh', '-c',
                        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -N -e "SELECT 1" 2>/dev/null || true'))
    host = '127.0.0.1:' + docker('port', container, '3306/tcp').split(':')[-1]
    print(sql('SELECT VERSION()'))
    env = dict(PATH=os.environ['PATH'], CITAFLOW_MASTER_USER='root', CITAFLOW_MASTER_PASSWORD=password,
               CITAFLOW_MASTER_URL=f'jdbc:mysql://{host}/guide_test?sslMode=REQUIRED',
               CITAFLOW_AUTH_SIGNING_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
               CITAFLOW_SUPER_ADMIN_EMAIL='root@example.test', CITAFLOW_SUPER_ADMIN_PASSWORD=password)
    for slug in (('master_barber', 'beta') if showcase else ('alpha', 'beta')):
        for key, value in [('host', host), ('user', 'root'), ('password', password), ('ssl-mode', 'REQUIRED'),
                           ('migration-user', 'root'), ('migration-password', password)]:
            env[f'citaflow.tenants.citaflow_tenant_{slug}.{key}'] = value
    with tempfile.TemporaryDirectory() as folder, tempfile.TemporaryFile() as log:
        app = subprocess.Popen(['java', '-jar', str(jar.resolve()), '--server.address=127.0.0.1',
                                '--server.port=0', '--citaflow.auth.secure-session-cookie=false',
                                '--citaflow.reminders.poll-ms=3600000',
                                *(['--citaflow.showcase.enabled=true','--citaflow.showcase.company-id=1',
                                   '--citaflow.showcase.origin=http://127.0.0.1:5199'] if showcase else [])], env=env, cwd=folder,
                               stdout=log, stderr=subprocess.STDOUT)

        def logs():
            return os.pread(log.fileno(), 2000000, 0).decode(errors='replace')

        try:
            wait(lambda: app.poll() is not None or 'Started CitaFlowApplication' in logs())
            port = int(re.search(r'Tomcat started on port (\d+)', logs())[1])
            wait(lambda: sql('SELECT COUNT(*) FROM local_credential') == '1')
            if showcase:
                from showcase import verify
                verify(call, login, sql, port, password)
            else:
                exercise()
        except Exception:
            print('\n'.join(line[:250] for line in logs().splitlines() if 'ERROR' in line or 'Caused by' in line)[-1300:])
            raise
        finally:
            app.terminate()
            app.wait(timeout=30)
finally:
    docker('rm', '-f', container)
