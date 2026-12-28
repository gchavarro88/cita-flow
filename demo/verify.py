"""Verify isolated localhost demo only, before sharing any invitations."""
import concurrent.futures
import json
import os
import subprocess
import local
from local import request, STATE, EMAIL, ORIGIN, sql

local.container = (STATE/'container').read_text().strip()
assert local.docker('inspect','-f','{{index .Config.Labels "citaflow.synthetic"}}',local.container) == 'master-barber'
password = json.loads((STATE/'private.json').read_text())['presenter']
root = request('auth/login',dict(email=EMAIL,password=password,role='SUPER_ADMIN'))['accessToken']
assert request('platform/demo',token=root)
def invite():
    return request('platform/demo',{},root)['link'].split('#')[1]
def exchange(code):
    return request('auth/demo/exchange',dict(code=code))
def attempt(code):
    try:
        return exchange(code)
    except RuntimeError as e:
        assert e.args[0][1] in (401,403)
        return None

code = invite()
assert not attempt(('B' if code[0]=='A' else 'A')+code[1:])
with concurrent.futures.ThreadPoolExecutor(4) as pool:
    valid = [s for s in pool.map(attempt,[code]*4) if s]
assert len(valid)==1
session = valid[0]
assert session['role']=='COMPANY_ADMIN' and session['company']=='master-barber' and session['expiresIn']<=1800
assert not attempt(code)
token = session['accessToken']
path = 'companies/master-barber/'
request(path+'appointments',token=token)
request(path+'subscription',token=token,expected=403)
for resource in ['auth/password',path+'appointments',path+'reminders',path+'services','platform/demo',
                 'platform/companies/master-barber/subscription','public/master-barber/appointments']:
    request(resource,{},token,403,'PUT' if 'password' in resource or 'subscription' in resource else 'POST')
request('companies/other/employees',token=token,expected=403)
request('platform/companies',token=token,expected=403)
request('platform/demo',{},expected=401)
request('public/master-barber/appointments/1/manage',{},expected=403)
code=invite()
sql("UPDATE demo_invitation SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 MINUTE")
assert not attempt(code)
code=invite()
request('platform/demo/revoke',{},root,204)
assert not attempt(code)
request(path+'appointments',token=token,expected=401)
token=exchange(invite())['accessToken']
sql("UPDATE browser_session s JOIN demo_instance d ON d.account_id=s.account_id SET s.expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND")
request(path+'appointments',token=token,expected=401)
code = invite()
sql("UPDATE company SET status='INACTIVE' WHERE slug='master-barber'")
try:
    assert not attempt(code)
finally:
    sql("UPDATE company SET status='ACTIVE' WHERE slug='master-barber'")
expiry = sql('SELECT expires_at_utc FROM subscription')
sql("UPDATE subscription SET expires_at_utc=UTC_TIMESTAMP()-INTERVAL 1 DAY")
try:
    assert not attempt(code)
finally:
    sql(f"UPDATE subscription SET expires_at_utc='{expiry}'")
request('platform/demo/revoke',{},root,204)
print('Single use under concurrency, tamper, expiry, role, tenant, write restrictions, revocation OK')
