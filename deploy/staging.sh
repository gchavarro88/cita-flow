#!/usr/bin/env bash
set -euo pipefail

release=$1
live=$2
health=$3
service=citaflow-api.service
if [[ "$live" != /* || ! -f "$live" || -L "$live" ]]; then
  echo 'STAGING_BACKEND_JAR debe ser la ruta absoluta del JAR regular que usa citaflow-api.' >&2
  exit 1
fi

exec 9>/var/lock/citaflow-backend-deploy.lock
flock 9
work=$(mktemp -d)
pending=$(mktemp "$(dirname "$live")/.citaflow-api.XXXXXX")
trap 'rm -rf -- "$work"; rm -f -- "$pending"' EXIT
aws s3 cp "$release" "$work/release.jar" --only-show-errors
test -s "$work/release.jar"
backup_dir=$(mktemp -d /var/backups/citaflow-api.XXXXXX)
cp -a -- "$live" "$backup_dir/previous.jar"
cp -- "$work/release.jar" "$pending"
chmod --reference="$live" "$pending"
chown --reference="$live" "$pending"
mv -f -- "$pending" "$live"

healthy() {
  systemctl is-active --quiet "$service" && curl -fsS --max-time 1 "$health" >/dev/null
}

if systemctl restart "$service"; then
  for attempt in $(seq 1 30); do
    if healthy; then
      printf 'Backend actualizado. Respaldo: %s\n' "$backup_dir/previous.jar"
      exit 0
    fi
    sleep 1
  done
fi

echo 'La nueva versión no respondió. Restaurando el JAR anterior.' >&2
cp -a -- "$backup_dir/previous.jar" "$pending"
mv -f -- "$pending" "$live"
systemctl restart "$service"
exit 1
