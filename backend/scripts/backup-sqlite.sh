#!/bin/sh
set -eu

asset_root=/app/data/assets
if [ "$#" -ne 0 ]; then
    if [ "$#" -ne 2 ] || [ "$1" != "--asset-root" ]; then
        echo "Usage: $0 [--asset-root /absolute/container/path]" >&2
        exit 2
    fi
    asset_root=$2
    case "$asset_root" in
        /) echo "Asset root must not be /" >&2; exit 2 ;;
        /*) ;;
        *) echo "Asset root must be an absolute container path" >&2; exit 2 ;;
    esac
fi

script_file=$(realpath "$0")
. "$(dirname "$script_file")/maintenance-compose.sh"
container=$(backend_container)
if [ -z "$container" ]; then
    echo "No backend container in this Compose deployment" >&2; exit 1
fi
require_deployment_container "$container"
set -- container exec "$container" python -m src.storage.cli sqlite-backup \
    --database /app/data/dayforge-v2.db --backup-dir /app/backups
set -- "$@" --asset-root "$asset_root"
docker "$@"

echo "Backup created in the configured /app/backups mount"
