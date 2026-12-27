#!/usr/bin/env bash
# Install as root: /usr/local/sbin/window-or-aisle-deploy-api
set -Eeuo pipefail
umask 077

name=window-or-aisle-api
backup=window-or-aisle-api-rollback
env_file=/opt/window-or-aisle/backend.env
secrets=/opt/window-or-aisle/secrets
health_url=http://127.0.0.1:8080/api/v1/airports

[[ $EUID == 0 ]] || { echo "Run as root." >&2; exit 1; }
exec 9>/run/lock/window-or-aisle-api-deploy.lock
flock -n 9 || { echo "Another backend deployment is running." >&2; exit 1; }

healthy() {
  [[ "$(curl -s --max-time 4 -o /dev/null -w '%{http_code}' "$health_url")" == 200 ]]
}
wait_healthy() {
  for ((i=0; i<60; i++)); do
    if healthy; then return 0; fi
    sleep 2
  done
  return 1
}
check() {
  [[ -r "$env_file" && -s "$secrets/jwt-private.pem" && -s "$secrets/jwt-public.pem" ]] ||
    { echo "Missing environment file or JWT keys." >&2; return 1; }
  docker container inspect "$name" >/dev/null 2>&1 ||
    { echo "Current backend container does not exist." >&2; return 1; }
  if docker container inspect "$backup" >/dev/null 2>&1; then
    echo "Rollback container already exists; inspect it before deploying." >&2
    return 1
  fi
  healthy || { echo "Current backend failed its health check." >&2; return 1; }
}

if [[ $# == 1 && $1 == --check ]]; then
  check
  echo "Backend deployment prerequisite check passed."
  exit 0
fi

[[ $# == 2 && $1 =~ ^[0-9a-f]{40}$ && $2 =~ ^[a-zA-Z0-9_-]+(\[bot\])?$ ]] ||
  { echo "Usage: deploy-api COMMIT_SHA GITHUB_ACTOR (token on stdin)" >&2; exit 2; }

sha=$1
actor=$2
image=ghcr.io/nishanmurarka/window-or-aisle-api:$sha
check

docker_config=$(mktemp -d /run/woa-docker.XXXXXXXX)
replaced=0
committed=0
cleanup() {
  rc=$?
  trap - EXIT
  if (( replaced && ! committed )); then
    echo "Deployment failed; restoring previous container." >&2
    docker rm -f "$name" >/dev/null 2>&1 || true
    if docker rename "$backup" "$name" && docker start "$name" >/dev/null && wait_healthy; then
      echo "Rollback succeeded." >&2
    else
      echo "Rollback needs manual attention." >&2
    fi
  fi
  rm -rf -- "$docker_config"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# The token arrives on stdin and is stored only in a temporary Docker config.
docker --config "$docker_config" login ghcr.io --username "$actor" --password-stdin
docker --config "$docker_config" pull "$image"
rm -rf -- "$docker_config"

# Keep the old container intact until the new one is healthy.
docker rename "$name" "$backup"
replaced=1
docker stop --time 20 "$backup" >/dev/null
docker run -d \
  --name "$name" \
  --restart unless-stopped \
  --env-file "$env_file" \
  --mount "type=bind,source=$secrets,target=/app/secrets,readonly" \
  -p 127.0.0.1:8080:8080 \
  "$image" >/dev/null

wait_healthy || { echo "New backend failed health check." >&2; exit 1; }
committed=1
docker rm "$backup" >/dev/null || echo "Warning: remove the stopped rollback container manually." >&2
echo "Backend deployment succeeded: $sha"
