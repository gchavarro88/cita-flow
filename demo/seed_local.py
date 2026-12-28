import json, os, subprocess, sys
import local

def seed(apply=False):
    ref=(local.STATE/'container').read_text().strip()
    if local.docker('inspect','-f','{{index .Config.Labels "citaflow.synthetic"}}',ref)!='master-barber':
        raise RuntimeError('Unknown demo instance')
    host=local.docker('port',ref,'3306/tcp')
    if not host.startswith('127.0.0.1:'):
        raise RuntimeError('Expected loopback database')
    local.container=ref
    company=local.sql("SELECT company_id FROM demo_instance")
    jars=sorted((local.Path.home()/'.m2/repository/com/mysql/mysql-connector-j').glob('*/mysql-connector-j-*.jar'))
    jar=next(j for j in reversed(jars) if j.name=='mysql-connector-j-'+j.parent.name+'.jar')
    subprocess.run(['java','-cp',str(jar),str(local.ROOT/'demo/Seed90.java')]+(['--apply-master-barber',company] if apply else []),
        env=dict(PATH=os.environ['PATH'],CF_MASTER='citaflow_demo',CF_DB_USER='root',CF_DB_HOST=host,
                 CF_LOCAL_SECRET=json.loads((local.STATE/'private.json').read_text())['db']),check=True)

if __name__=='__main__':
    seed(sys.argv[1:]==['--apply'])
