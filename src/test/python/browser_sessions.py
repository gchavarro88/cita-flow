"""Run after mvn package. Requires Python 3, Docker with mysql:8.4 and Java 21+."""
import base64
import concurrent.futures
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import threading
import time


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()


def sql(statement):
    return docker('exec', container, 'sh', '-c',
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -N -B sessions_test -e "$1"',
                  'sh', statement)


def wait(check):
    for _ in range(240):
        if check():
            return
        time.sleep(.25)
    raise TimeoutError('test service startup or cleanup')


def request(path, expected, data=None, cookie='', token=''):
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=30)
    headers = {'Content-Type': 'application/json'}
    if cookie:
        headers['Cookie'] = cookie
    if token:
        headers['Authorization'] = 'Bearer ' + token
    conn.request('GET' if token else 'POST', '/api/v1/' + path,
                 None if token else json.dumps(data or {}), headers)
    response = conn.getresponse()
    body = response.read()
    conn.close()
    assert response.status == expected, (path, response.status, expected)
    return json.loads(body or '{}'), response.getheader('Set-Cookie', '')


def login(i):
    company = ['alpha', 'beta'][i % 2]
    role = ['COMPANY_ADMIN', 'EMPLOYEE'][i % 2]
    data = dict(role=role, company=company, email=company+'@example.test', password=password)
    session, header = request('auth/login', 200, data, stale)
    assert all(flag in header for flag in ('HttpOnly', 'Secure', 'SameSite=Strict', 'Path=/api/v1/auth'))
    cookie = header.split(';')[0]
    assert session['company'] == company and session['role'] == role
    return cookie, session['accessToken'], company, role


def verify(row):
    cookie, token, company, role = row
    saved, _ = request('auth/session', 200, cookie=cookie)
    assert (saved['company'], saved['role']) == (company, role)
    me, _ = request('me', 200, token=token)
    assert me['memberships'] == [dict(slug=company, role=role)]


def invalid(row):
    request('auth/session', 401, cookie=row[0])
    request('me', 401, token=row[1])


def logout(row):
    request('auth/logout', 204, cookie=row[0])
    invalid(row)


def exercise():
    global stale
    sql("""INSERT INTO account(subject) VALUES ('alpha'),('beta');
        INSERT INTO local_credential SELECT a.id, CONCAT(a.subject,'@example.test'),a.subject,
        (SELECT password_hash FROM (SELECT password_hash FROM local_credential WHERE super_admin=1) t),0
        FROM account a WHERE a.subject IN ('alpha','beta');
        INSERT INTO company(slug,name,zone_id,currency,database_name,initial_admin_subject,status)
        SELECT subject,subject,'UTC','COP',CONCAT('citaflow_tenant_',subject),subject,'ACTIVE'
        FROM account WHERE subject IN ('alpha','beta');
        INSERT INTO membership SELECT c.id,a.id,IF(c.slug='alpha','COMPANY_ADMIN','EMPLOYEE')
        FROM company c JOIN account a ON c.slug=a.subject;
        INSERT INTO subscription(company_id,plan_code) SELECT id,'BASIC' FROM company;""")
    stale = ''
    expired = login(0)
    stale = expired[0]
    sql("UPDATE browser_session SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND")
    invalid(expired)
    wait(lambda: sql('SELECT COUNT(*) FROM browser_session') == '0')
    request('auth/login', 401, dict(role='COMPANY_ADMIN', company='beta',
                                     email='alpha@example.test', password=password))
    active = [login(0), login(1)]
    for n in [4, 10, 20] * 2:
        gate = threading.Barrier(n + 3)

        def run(fn, arg):
            gate.wait(timeout=10)
            return fn(arg)

        def seed(_):
            sql("""INSERT INTO browser_session
                WITH RECURSIVE nums AS (SELECT 1 i UNION ALL SELECT i+1 FROM nums WHERE i<501)
                SELECT RANDOM_BYTES(32),a.id,'EMPLOYEE','beta',UTC_TIMESTAMP(6)-INTERVAL 1 DAY
                FROM nums JOIN account a ON a.subject='beta'""")

        with concurrent.futures.ThreadPoolExecutor(n + 3) as pool:
            jobs = [pool.submit(run, login, i) for i in range(n)]
            extra = [pool.submit(run, fn, arg) for fn, arg in
                     [(logout, active.pop()), (verify, active[0]), (seed, None)]]
            for job in extra:
                job.result()
            active.extend(job.result() for job in jobs)
            list(pool.map(verify, active))
        wait(lambda: sql('SELECT COUNT(*) FROM browser_session WHERE expires_at<=UTC_TIMESTAMP(6)') == '0')
        assert len(set(row[0] for row in active)) == len(active)
        assert int(sql('SELECT COUNT(*) FROM browser_session')) == len(active)
        assert sql("SELECT COUNT FROM information_schema.innodb_metrics WHERE name='lock_deadlocks' AND status='enabled'").split()[-1] == '0'
        print(n, 'logins OK, active', len(active), 'expired removed 501, deadlocks 0', flush=True)
    sql("UPDATE company SET status='INACTIVE' WHERE slug='alpha'")
    invalid_cookie = next(row[0] for row in active if row[2] == 'alpha')
    request('auth/session', 401, cookie=invalid_cookie)
    sql("UPDATE account SET enabled=0 WHERE subject='beta'")
    invalid(next(row for row in active if row[2] == 'beta'))


password = secrets.token_hex(20)
jar, = Path('target').glob('citaflow-*.jar')
container = docker('run', '--pull=never', '--rm', '-d', '-p', '127.0.0.1::3306',
                   '-e', 'MYSQL_DATABASE=sessions_test', '-e', 'MYSQL_ROOT_PASSWORD='+password,
                   'mysql:8.4')
try:
    wait(lambda:
         docker('exec', container, 'sh', '-c', 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -N -e "SELECT 1" 2>/dev/null || true'))
    db_port = docker('port', container, '3306/tcp').split(':')[-1]
    print(sql('SELECT VERSION()'))
    env = dict(PATH=os.environ['PATH'], CITAFLOW_MASTER_USER='root', CITAFLOW_MASTER_PASSWORD=password,
               CITAFLOW_MASTER_URL=f'jdbc:mysql://127.0.0.1:{db_port}/sessions_test?sslMode=REQUIRED',
               CITAFLOW_AUTH_SIGNING_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
               CITAFLOW_SUPER_ADMIN_EMAIL='root@example.test', CITAFLOW_SUPER_ADMIN_PASSWORD=password)
    with tempfile.TemporaryDirectory() as folder, tempfile.TemporaryFile() as log:
        worker = None
        app = subprocess.Popen(['java', '-jar', str(jar.resolve()), '--server.address=127.0.0.1',
                                '--server.port=0', '--citaflow.auth.cleanup-ms=100',
                                '--citaflow.reminders.poll-ms=3600000'], env=env, cwd=folder,
                               stdout=log, stderr=subprocess.STDOUT)

        def logs():
            return os.pread(log.fileno(), 2000000, 0).decode(errors='replace')

        try:
            wait(lambda: app.poll() is not None or 'Started CitaFlowApplication' in logs())
            port = int(re.search(r'Tomcat started on port (\d+)', logs())[1])
            wait(lambda: sql('SELECT COUNT(*) FROM local_credential') == '1')
            with tempfile.TemporaryFile() as worker_log:
                worker = subprocess.Popen(app.args, env=env, cwd=folder, stdout=worker_log,
                                          stderr=subprocess.STDOUT)
                wait(lambda: worker.poll() is not None or b'Started CitaFlowApplication' in
                     os.pread(worker_log.fileno(), 2000000, 0))
                assert worker.poll() is None
                exercise()
                assert worker.poll() is None
                assert b'ERROR' not in os.pread(worker_log.fileno(), 2000000, 0)
            assert 'ERROR' not in logs()
        except Exception:
            print(logs()[-3000:])
            raise
        finally:
            if worker is not None:
                worker.terminate()
                worker.wait(timeout=30)
            app.terminate()
            app.wait(timeout=30)
finally:
    docker('rm', '-f', container)
