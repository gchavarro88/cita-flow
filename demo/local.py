"""Isolated demonstration only. Run with Python 3.10+, Docker, Java 21+ and Node."""
import base64
import datetime as dt
import http.client
import json
import os
from pathlib import Path
import random
import secrets
import socket
import subprocess
import sys
import time
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
UI = ROOT.parent / 'cita-flow-ui'
STATE = Path.home() / 'Library/Application Support/CitaFlowDemo'
ORIGIN = 'http://127.0.0.1:5198'
TENANT = 'citaflow_tenant_master_barber'
PUBLIC = 'public/master-barber/'
EMAIL = 'presentador@example.test'
os.umask(0o077)
STATE.mkdir(mode=0o700, parents=True, exist_ok=True)


def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()


def sql(query):
    return docker('exec', container, 'sh', '-c',
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 -N -B citaflow_demo -e "$1"', 'sh', query)


def wait(check):
    for _ in range(200):
        if check():
            return
        time.sleep(.3)
    raise TimeoutError('Consulta el registro local en ' + str(STATE))


def request(path, data=None, token=None, expected=200, method=None, cookies=None):
    conn = http.client.HTTPConnection('127.0.0.1', 5198, timeout=30)
    headers = {'Content-Type':'application/json','Origin':ORIGIN}
    if cookies:
        headers['Cookie'] = cookies[0]
    if token:
        headers['Authorization'] = 'Bearer ' + token
    conn.request(method or ('GET' if data is None else 'POST'), '/api/v1/'+path,
                 json.dumps(data) if data is not None else None, headers)
    response = conn.getresponse()
    if cookies is not None and response.getheader('Set-Cookie'):
        cookies[:] = [response.getheader('Set-Cookie').split(';')[0]]
    body = response.read()
    conn.close()
    if response.status != expected:
        raise RuntimeError((path, response.status, expected))
    return json.loads(body) if body else None


def setup():
    sql('CREATE DATABASE IF NOT EXISTS '+TENANT)
    if sql('SELECT COUNT(*) FROM company') == '0':
        sql("""START TRANSACTION;
            INSERT INTO account(subject) VALUES ('citaflow:demo:master-barber');
            SET @a=LAST_INSERT_ID();
            INSERT INTO company(slug,name,zone_id,currency,database_name,initial_admin_subject,status,onboarding_state)
            VALUES ('master-barber','Master Barber','America/Bogota','COP','citaflow_tenant_master_barber',
            'citaflow:demo:master-barber','ACTIVE','DONE');
            SET @c=LAST_INSERT_ID();
            INSERT INTO membership VALUES (@c,@a,'COMPANY_ADMIN');
            INSERT INTO subscription(company_id,plan_code,expires_at_utc) VALUES (@c,'PREMIUM',UTC_TIMESTAMP()+INTERVAL 90 DAY);
            INSERT INTO demo_instance VALUES (@c,@a);
            COMMIT;""")
    if not request(PUBLIC+'services').get('demo'):
        raise RuntimeError('Expected isolated demo server')
    sql('CREATE TABLE IF NOT EXISTS '+TENANT+'.synthetic_demo_only (id INT PRIMARY KEY)')
    if sql('SELECT COUNT(*) FROM '+TENANT+'.employee') == '0':
        sql(f"""USE {TENANT}; START TRANSACTION;
            INSERT INTO employee(account_id,name,specialization) VALUES
            (101,'Mateo Luna','Cortes clásicos'),(102,'Sofía Prado','Estilismo'),(103,'Leo Vega','Barba y diseño');
            INSERT INTO service(name,price,duration_minutes) VALUES
            ('Corte clásico',30000,30),('Perfilado de barba',20000,30),('Corte y barba',45000,60),('Diseño de cejas',15000,30);
            INSERT INTO employee_service VALUES (1,1),(1,2),(1,3),(2,1),(2,4),(3,1),(3,2),(3,3);
            INSERT INTO employee_schedule SELECT id,daynum,'08:00','19:00' FROM employee
            CROSS JOIN (SELECT 1 daynum UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 UNION SELECT 6 UNION SELECT 7) days_available;
            INSERT INTO business_closure VALUES ('2026-12-25','HOLIDAY'),('2027-01-01','HOLIDAY');
            COMMIT;""")


def seed():
    today = dt.datetime.now(ZoneInfo('America/Bogota')).date()
    first = max(today, dt.date(2026,12,1))
    end = dt.date(2026,12,31)
    rng = random.SystemRandom()
    for offset in range((end-first).days+1):
        date = (first+dt.timedelta(days=offset)).isoformat()
        if request(PUBLIC+'closures?from='+date+'&to='+date):
            continue
        for employee, services in [(1,[1,2,3]),(2,[1,4]),(3,[1,2,3])]:
            count = int(sql(f"""SELECT COUNT(*) FROM {TENANT}.appointment WHERE employee_id={employee}
                AND DATE(starts-INTERVAL 5 HOUR)='{date}'"""))
            for _ in range(max(0, (2 if date == today.isoformat() else 4)-count)):
                service = rng.choice(services)
                slots = request(PUBLIC+f'slots?serviceId={service}&employeeId={employee}&date={date}')
                if not slots:
                    continue
                booking = dict(employeeId=employee,serviceId=service,start=rng.choice(slots)['start'])
                request(PUBLIC+'appointments',dict(guest=dict(name='Demo',email='demo@example.test',
                        whatsAppOptIn=False),booking=booking),expected=201)
    sql(f"""USE {TENANT};
        INSERT INTO scheduled_reminder(customer_id,recipient_name,destination,channel,subject,body,scheduled_at,
            appointment_id,appointment_start,automatic_reminder)
        SELECT c.id,c.name,c.email,'EMAIL','Recordatorio de prueba','Tu cita en Master Barber se acerca. Ejemplo sin envío.',
            a.starts-INTERVAL 1 HOUR,a.id,a.starts,1 FROM appointment a JOIN customer c ON c.id=a.customer_id
            WHERE a.starts > UTC_TIMESTAMP()+INTERVAL 1 HOUR AND NOT EXISTS
            (SELECT 1 FROM scheduled_reminder r WHERE r.appointment_id=a.id)""")
    print(sql(f"""USE {TENANT}; SELECT DATE(starts-INTERVAL 5 HOUR),e.name,COUNT(*) FROM appointment a
        JOIN employee e ON e.id=a.employee_id GROUP BY 1,2 ORDER BY 1,2"""))
    assert sql(f"""USE {TENANT}; SELECT COUNT(*) FROM appointment a JOIN appointment b
        ON a.employee_id=b.employee_id AND a.id<b.id AND a.starts<b.ends AND b.starts<a.ends""") == '0'


def start():
    global container
    for port in (5198,49187):
        with socket.socket() as probe:
            probe.bind(('127.0.0.1',port))
    config = STATE/'private.json'
    if not config.exists():
        with config.open('x') as file:
            json.dump(dict(db=secrets.token_hex(24),presenter=secrets.token_hex(18),
                           key=base64.b64encode(secrets.token_bytes(48)).decode()),file)
    creds = json.loads(config.read_text())
    reference = STATE/'container'
    if not reference.exists():
        env = dict(os.environ,MYSQL_ROOT_PASSWORD=creds['db'])
        container = subprocess.check_output(['docker','run','--pull=never','-d','--label','citaflow.synthetic=master-barber',
            '-p','127.0.0.1::3306','-e','MYSQL_DATABASE=citaflow_demo','-e','MYSQL_ROOT_PASSWORD','mysql:8.4'],
            env=env,text=True).strip()
        reference.write_text(container)
    container = reference.read_text().strip()
    if docker('inspect','-f','{{index .Config.Labels "citaflow.synthetic"}}',container) != 'master-barber':
        raise RuntimeError('Unknown container')
    if docker('inspect','-f','{{.State.Running}}',container) != 'true':
        docker('start',container)
    wait(lambda: docker('exec',container,'sh','-c',
         'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -N -e "SELECT 1" 2>/dev/null || true'))
    host = docker('port',container,'3306/tcp')
    if not host.startswith('127.0.0.1:'):
        raise RuntimeError('Expected loopback database')
    env = dict(PATH=os.environ['PATH'], CITAFLOW_MASTER_USER='root', CITAFLOW_MASTER_PASSWORD=creds['db'],
               CITAFLOW_MASTER_URL=f'jdbc:mysql://{host}/citaflow_demo?sslMode=REQUIRED',
               CITAFLOW_AUTH_SIGNING_KEY=creds['key'], CITAFLOW_SUPER_ADMIN_EMAIL=EMAIL,
               CITAFLOW_SUPER_ADMIN_PASSWORD=creds['presenter'])
    for key,value in [('host',host),('user','root'),('password',creds['db']),('ssl-mode','REQUIRED'),
                      ('migration-user','root'),('migration-password',creds['db'])]:
        env[f'citaflow.tenants.{TENANT}.{key}'] = value
    jar, = (ROOT/'target').glob('citaflow-*.jar')
    log = (STATE/'server.log').open('w')
    app = subprocess.Popen(['java','-jar',str(jar),'--server.address=127.0.0.1','--server.port=49187',
        '--citaflow.demo.enabled=true','--citaflow.demo.origin='+ORIGIN,'--citaflow.auth.secure-session-cookie=false'],
        cwd=STATE,env=env,stdout=log,stderr=subprocess.STDOUT)
    ui = None
    try:
        wait(lambda: app.poll() is not None or 'Started CitaFlowApplication' in (STATE/'server.log').read_text())
        if app.poll() is not None:
            raise RuntimeError('Check server.log')
        ui = subprocess.Popen(['node','--input-type=module','-e',"""
          import {preview} from 'vite'
          await preview({configFile:false,envFile:false,preview:{host:'127.0.0.1',port:5198,strictPort:true,
             headers:{'Referrer-Policy':'no-referrer','Cache-Control':'no-store',
               'Content-Security-Policy':"default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'"},
             proxy:{'/api':{target:'http://127.0.0.1:49187',changeOrigin:true}}}})
        """],cwd=UI,env={'PATH':os.environ['PATH']},stdout=log,stderr=subprocess.STDOUT)
        time.sleep(2)
        if ui.poll() is not None:
            raise RuntimeError('Check server.log')
        setup()
        (STATE/'ports').write_text(str(app.pid)+' '+str(ui.pid))
        print('Demo local disponible',ORIGIN+'/superadmin/',flush=True)
        if '--seed' in sys.argv:
            seed()
        while app.poll() is None and ui.poll() is None:
            time.sleep(2)
    finally:
        for process in [ui,app]:
            if process and process.poll() is None:
                process.terminate()
                process.wait(timeout=30)


if __name__ == '__main__':
    if '--copy-links' in sys.argv or '--open' in sys.argv:
        # Never send the local presenter's password to another server occupying these ports.
        pids = (STATE/'ports').read_text().split()
        for port, pid in zip([49187,5198], pids, strict=True):
            current = subprocess.check_output(['lsof','-nP','-t',f'-iTCP:{port}','-sTCP:LISTEN'],text=True)
            if current.strip()!=pid:
                raise RuntimeError('Inicia la demo aislada primero')
        value = json.loads((STATE/'private.json').read_text())['presenter']
        cookies = []
        session = request('auth/login',dict(email=EMAIL,password=value,role='SUPER_ADMIN'),cookies=cookies)
        try:
            invitation = request('platform/demo',{},session['accessToken'])
        finally:
            request('auth/logout?superAdmin=true',{},expected=204,cookies=cookies)
        if '--open' in sys.argv:
            import re
            if not re.fullmatch(re.escape(ORIGIN) + '/demo[.]html#[a-zA-Z0-9_-]{43}', invitation['link']):
                raise RuntimeError('Enlace inesperado')
            subprocess.run(['osascript','-'],input='open location "' + invitation['link'] + '"',
                           text=True,check=True,stderr=subprocess.DEVNULL)
            sys.exit(0)
        pair = ('Master Barber · Administración de solo lectura (un uso, 24 horas)\n'+invitation['link']
                +'\n\nReserva de prueba con datos ficticios\n'+ORIGIN+'/demo.html?company=master-barber')
        subprocess.run(['pbcopy'],input=pair,text=True,check=True)
        print('Dos enlaces locales copiados. Solo funcionan en este Mac. Vencimiento UTC',invitation['expiresAt'])
    elif '--copy-password' in sys.argv:
        value = json.loads((STATE/'private.json').read_text())['presenter']
        subprocess.run(['pbcopy'],input=value,text=True,check=True)
        print('Contraseña local de presentación copiada. Usuario',EMAIL)
    else:
        start()
