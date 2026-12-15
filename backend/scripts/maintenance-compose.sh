# Shared by backup-sqlite.sh and restore-sqlite.sh. The caller resolves script_file first.
CDPATH= cd -P "$(dirname "$script_file")/.."
compose_file="$PWD/docker-compose.yml"

compose() {
    docker compose -f "$compose_file" "$@"
}

# Include stopped containers. An empty result is valid for a fresh restore.
backend_container() {
    containers=$(compose ps --all --quiet --no-trunc backend) || return 1
    if [ -n "$containers" ]; then
        case "$containers" in
            *[!0123456789abcdef]*) echo "Cannot identify one backend container" >&2; return 1 ;;
        esac
        if [ "${#containers}" -ne 64 ]; then
            echo "Cannot identify one backend container" >&2; return 1
        fi
    fi
    printf '%s\n' "$containers"
}

require_deployment_container() {
    # ps --all can include one-off jobs; a shared project name can find a different checkout.
    # Compare paths in the shell, not in a template interpolated from an operator's directory.
    directory_format='{{if and (eq (index .Config.Labels "com.docker.compose.service") "backend") (eq (lower (index .Config.Labels "com.docker.compose.oneoff")) "false")}}{{index .Config.Labels "com.docker.compose.project.working_dir"}}/{{end}}'
    directory=$(docker container inspect --format "$directory_format" "$1") || return 1
    config=$(docker container inspect --format '{{index .Config.Labels "com.docker.compose.project.config_files"}}/' "$1") || return 1
    if [ "$directory" != "$PWD/" ] || [ "$config" != "$compose_file/" ]; then
        echo "Backend container does not belong to this Compose deployment" >&2
        return 1
    fi
}
