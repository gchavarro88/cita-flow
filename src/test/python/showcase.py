"""Run via onboarding.py --showcase against the disposable MySQL fixture only."""
from pathlib import Path
import subprocess


def verify(call, login, sql, port, password):
    root = login('root', 'SUPER_ADMIN')
    for slug in ('master-barber', 'beta'):
        sql('CREATE DATABASE citaflow_tenant_' + slug.replace('-', '_'))
        call('platform/companies', root, dict(slug=slug, name=slug, timeZone='America/Bogota', currency='COP',
             admin=dict(name='Admin '+slug, email=slug+'@example.test', password=password)))
    normal = login('master-barber')
    other = login('beta')
    prefix = 'companies/master-barber/'
    call(prefix+'customers', other, expected=403)
    sql("""USE citaflow_tenant_beta;
        INSERT INTO customer(name,email) VALUES ('PRIVATE_BETA','beta@example.test');
        USE citaflow_tenant_master_barber;
        INSERT INTO customer(id,name,email,phone) VALUES (901,'PRIVATE_CLIENT','customer@example.test','3001234567');
        INSERT INTO employee(id,account_id,name,specialization) VALUES (902,994,'PRIVATE_STAFF','PRIVATE_TITLE');
        INSERT INTO service(id,name,price,duration_minutes) VALUES (903,'PRIVATE_SERVICE',30000,30);
        INSERT INTO employee_service VALUES(902,903);
        INSERT INTO employee_schedule VALUES(902,1,'08:00','18:00');
        SET @t=DATE(UTC_TIMESTAMP()-INTERVAL 5 HOUR)+INTERVAL 17 HOUR;
        INSERT INTO appointment(customer_id,employee_id,service_id,starts,ends,price,status)
        VALUES (901,902,903,@t,@t+INTERVAL 30 MINUTE,30000,'COMPLETED');
        INSERT INTO scheduled_reminder(customer_id,recipient_name,destination,channel,subject,body,scheduled_at)
        VALUES (901,'PRIVATE_CLIENT','client@example.test','EMAIL','PRIVATE_SUBJECT','PRIVATE_BODY',@t)""")
    assert call(prefix+'customers', normal)[0]['name']=='PRIVATE_CLIENT'
    ui = Path('../cita-flow-ui')
    proc = subprocess.Popen(['node','--input-type=module','-e',"""
      import {preview} from 'vite'
      await preview({configFile:false,envFile:false,preview:{port:5199,strictPort:true,host:'127.0.0.1',
          proxy:{'/api':{target:'http://127.0.0.1:%d'}}}})
    """ % port],cwd=ui)
    try:
        import time
        time.sleep(2)
        assert proc.poll() is None
        subprocess.run(['node','tests/showcase.cjs'],cwd=ui,check=True,input=password,text=True)
        assert call(prefix+'customers',normal)[0]['name']=='PRIVATE_CLIENT'
        assert sql('SELECT COUNT(*) FROM citaflow_tenant_master_barber.appointment')=='1'
        assert sql('SELECT COUNT(*) FROM citaflow_tenant_master_barber.scheduled_reminder')=='1'
        assert sql('SELECT COUNT(*) FROM citaflow_tenant_beta.appointment')=='0'
        sql("UPDATE subscription SET expires_at_utc=UTC_TIMESTAMP()-INTERVAL 1 DAY WHERE company_id=1")
        subprocess.run(['node','tests/showcase.cjs','blocked'],cwd=ui,check=True)
        sql("UPDATE company SET status='INACTIVE' WHERE id=1")
        subprocess.run(['node','tests/showcase.cjs','blocked'],cwd=ui,check=True)
    finally:
        proc.terminate()
        proc.wait(timeout=10)
