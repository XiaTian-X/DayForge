#!/bin/sh
set -eu

if [ "$#" -lt 1 ]; then
    echo "Usage: $0 backup.db --expected-instance UUID [--cancel-active-timers] [--asset-root /absolute/container/path]" >&2
    exit 2
fi

backup_name=$1
shift
case "$backup_name" in
    */*) echo "Backup name must not contain a path" >&2; exit 2 ;;
    dayforge-[0-9]*T[0-9]*Z-[0-9a-f]*.db) ;;
    *) echo "Backup must be a filename created by backup-sqlite.sh" >&2; exit 2 ;;
esac

cancel_flag=
asset_root=
expected_instance=
valid_uuid() {
    [ "${#1}" -eq 36 ] && printf '%s\n' "$1" |
        LC_ALL=C grep -Eq '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
}
while [ "$#" -gt 0 ]; do
    case "$1" in
        --expected-instance)
            if [ "$#" -lt 2 ] || [ -n "$expected_instance" ] || ! valid_uuid "$2"; then
                echo "Supply one retained canonical instance UUID" >&2; exit 2
            fi
            expected_instance=$2
            shift 2
            ;;
        --cancel-active-timers)
            if [ -n "$cancel_flag" ]; then
                echo "Duplicate timer cancellation option" >&2; exit 2
            fi
            cancel_flag=$1
            shift
            ;;
        --asset-root)
            if [ "$#" -lt 2 ] || [ -n "$asset_root" ]; then
                echo "Asset root must be supplied exactly once" >&2; exit 2
            fi
            asset_root=$2
            case "$asset_root" in
                /) echo "Asset root must not be /" >&2; exit 2 ;;
                /*) ;;
                *) echo "Asset root must be an absolute container path" >&2; exit 2 ;;
            esac
            shift 2
            ;;
        *) echo "Unknown restore option" >&2; exit 2 ;;
    esac
done
if [ -z "$expected_instance" ]; then
    echo "The independently recorded --expected-instance UUID is required" >&2; exit 2
fi
asset_root=${asset_root:-/app/data/assets}

script_file=$(realpath "$0")
. "$(dirname "$script_file")/maintenance-compose.sh"
container=$(backend_container)
if [ -n "$container" ]; then
    require_deployment_container "$container"
    # Inspect works for stopped/broken containers. Emit verdicts only, never environment values.
    format='{{- range .Config.Env -}}
        {{- if eq (index (split . "=") 0) "DAYFORGE_EXPECTED_INSTANCE_ID" -}}
            {{- if eq . "DAYFORGE_EXPECTED_INSTANCE_ID='"$expected_instance"'" -}}match{{- else -}}mismatch{{- end -}}
        {{- end -}}
    {{- end -}}'
    binding=$(docker container inspect --format "$format" "$container")
    if [ "$binding" != match ]; then
        echo "Backend container is not uniquely bound to the expected instance; restore stopped before maintenance" >&2
        exit 1
    fi
    state=$(docker container inspect --format '{{.State.Status}}' "$container")
    case "$state" in
        exited|created) ;;
        running|paused|restarting) docker container stop "$container" >/dev/null ;;
        *) echo "Cannot confirm backend container state before restore" >&2; exit 1 ;;
    esac
fi

confirm_stopped_target() {
    selected=$(backend_container) || return 1
    if [ "$selected" != "$container" ]; then
        echo "Compose backend container changed during maintenance" >&2; return 1
    fi
    if [ -n "$container" ]; then
        state=$(docker container inspect --format '{{.State.Status}}' "$container") || return 1
        case "$state" in
            exited|created) ;;
            *) echo "Backend container is not stopped; inspect service state" >&2; return 1 ;;
        esac
    fi
}

# Surface intervening replacements/restarts; the storage leases arbitrate concurrent DB/asset access.
confirm_stopped_target
# A restore error can occur after the DB rename/COMMIT. Never automatically restart it.
report_failure() {
    result=$?
    if [ "$result" -ne 0 ]; then
        echo "Maintenance failed; no automatic restart/retry. Inspect database epoch, assets and service state before manually starting backend." >&2
    fi
}
trap report_failure EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

set -- run --rm --no-deps \
    backend python -m src.storage.cli sqlite-restore \
    --backup-file "/app/backups/$backup_name" \
    --database /app/data/dayforge-v2.db --safety-backup-dir /app/backups \
    --asset-root "$asset_root" --expected-instance "$expected_instance"
if [ -n "$cancel_flag" ]; then
    set -- "$@" "$cancel_flag"
fi
receipt=$(compose "$@")
printf '%s\n' "$receipt"
epoch=$(printf '%s\n' "$receipt" | sed -n 's/^sync_epoch=//p')
if ! valid_uuid "$epoch"; then
    echo "Missing or ambiguous restore epoch; verify the commit outcome offline" >&2
    exit 1
fi

compose run --rm --no-deps backend python -m src.storage.cli sqlite-verify \
    --database /app/data/dayforge-v2.db --asset-root "$asset_root"
compose run --rm --no-deps backend python -m src.storage.cli sqlite-verify-startup \
    --database /app/data/dayforge-v2.db --asset-root "$asset_root" \
    --expected-instance "$expected_instance" --expected-epoch "$epoch"

confirm_stopped_target
trap - EXIT INT TERM
echo "Restore verified. Backend is stopped. Set DAYFORGE_EXPECTED_SYNC_EPOCH=$epoch in the external deployment configuration before starting the service."
