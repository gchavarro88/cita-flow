#!/bin/zsh
set -eu
cd "${0:A:h}/.."
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"
if ! curl --silent --fail --max-time 2 http://127.0.0.1:5198/demo.html >/dev/null; then
  echo 'Iniciando el servidor de demostración. Deja abierta esta ventana mientras dure la presentación.'
  python3 -u demo/local.py &
  worker=$!
  trap 'kill -INT "$worker" 2>/dev/null || true' EXIT
  for i in {1..90}; do
    kill -0 "$worker" || exit 1
    if curl --silent --fail http://127.0.0.1:5198/api/v1/public/master-barber/services | grep -q '"demo":false'; then
      sleep 3
      break
    fi
    sleep 1
  done
  python3 demo/local.py --open
  wait "$worker"
else
  python3 demo/local.py --open
fi
