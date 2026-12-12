#!/usr/bin/env bash

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck disable=SC1091
source "${SCRIPT_DIR}/exist-common.sh"

EXIST_ADMIN_USER=${EXIST_ADMIN_USER:-admin}
EXIST_STAGE_ADMIN_PASSWORD=${EXIST_STAGE_ADMIN_PASSWORD:-${EXIST_ADMIN_PASSWORD:-}}
EXISTDB_CONTAINER_NAME=${EXISTDB_CONTAINER_NAME:-existdb-stage}
REMOTE_CONF_XML=${EXIST_STAGE_CONF_XML:-}
REMOTE_STARTUP_XML=${EXIST_STAGE_STARTUP_XML:-}
REMOTE_PLUGIN_LIB_DIR=${EXIST_STAGE_PLUGIN_LIB_DIR:-}

usage() {
  cat <<'EOF'
Usage: scripts/exist-stage-remote.sh <command> [--force] [collection-path]

Commands:
  install-plugin     Copy the plugin JAR into the running eXist container.
  configure-plugin   Ensure conf.xml contains the Algolia module stanza.
  configure-startup  Ensure startup.xml contains the plugin dependency entry.
  reindex-collection Reindex one configured collection to backfill Algolia.
  verify-collection-sync
                    Compare live Algolia records with the container local-store snapshot.
  inspect-collection-sync
                    Print read-only sync classification, per-collection counts, and replay blast radius.
  replay-collection-live
                    Delete only matching live records and republish this collection from the local store.
  refresh-indexing-status
                    Rewrite status.json for a synced collection when the status file is stale or incomplete.
  reconcile-collection
                    Dangerous fallback: mutate local-store snapshots, reindex, and verify convergence.
  restart            Restart the eXist container or run EXIST_STAGE_RESTART_CMD.
  verify             Verify install state and run the smoke reindex check.
  run                Execute the full staging install flow and reindex by default.
  help               Show this help message.

Options:
  --force            With reindex-collection, re-extract unchanged dictionaries.
                     With reconcile-collection, reindex even if sync already matches.
EOF
}

require_prereqs() {
  require_cmd docker
  require_cmd python3
  require_cmd curl
}

require_secrets() {
  require_algolia_credentials
  if [[ -z "${EXIST_STAGE_ADMIN_PASSWORD:-}" ]]; then
    echo "EXIST_STAGE_ADMIN_PASSWORD must be set." >&2
    exit 1
  fi
}

require_container_running() {
  if [[ "$(docker inspect -f '{{.State.Running}}' "${EXISTDB_CONTAINER_NAME}" 2>/dev/null || true)" != "true" ]]; then
    echo "eXist-db container is not running: ${EXISTDB_CONTAINER_NAME}" >&2
    exit 1
  fi
}

require_collection_path() {
  local collection_path=$1

  if [[ -z "${collection_path}" ]]; then
    echo "A collection path is required, e.g. /db/my-collection" >&2
    exit 1
  fi

  if [[ "${collection_path}" != /db/* && "${collection_path}" != "/db" ]]; then
    echo "Collection path must start with /db: ${collection_path}" >&2
    exit 1
  fi
}

resolve_reindex_collection() {
  local override_value=${1:-}
  local collection_path=${override_value:-${EXIST_REINDEX_COLLECTION:-/db}}
  require_collection_path "${collection_path}"
  printf '%s' "${collection_path}"
}

container_env_value() {
  local key=$1
  docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "${EXISTDB_CONTAINER_NAME}" 2>/dev/null |
    sed -n "s/^${key}=//p" | head -n 1
}

verify_runtime_classpath() {
  local classpath_value runtime_plugin_path

  classpath_value=$(container_env_value "CLASSPATH")
  if [[ "${classpath_value}" == *"exist.uber.jar"* ]] && [[ "${classpath_value}" != *"${PLUGIN_JAR_FILENAME}"* ]]; then
    runtime_plugin_path=$(runtime_plugin_classpath_entry || true)
    if [[ -n "${runtime_plugin_path}" ]] && container_file_matches_local "${PLUGIN_JAR_PATH}" "${runtime_plugin_path}"; then
      echo "[remote] Runtime CLASSPATH uses ${runtime_plugin_path}; contents match ${PLUGIN_JAR_FILENAME}"
      return 0
    fi

    cat >&2 <<EOF
Container ${EXISTDB_CONTAINER_NAME} starts eXist from exist.uber.jar and its CLASSPATH does not include ${PLUGIN_JAR_FILENAME}.

For the official Docker image, startup.xml is not enough for custom plugin JARs. Start the container with the plugin JAR already on CLASSPATH, for example:

  -e CLASSPATH=/exist/lib/exist.uber.jar:/exist/lib/${PLUGIN_JAR_FILENAME}

and bake or mount the JAR at that path before restart.
EOF
    return 1
  fi
}

verify_runtime_has_algolia_plugin() {
  local classpath_value runtime_plugin_path

  classpath_value=$(container_env_value "CLASSPATH")
  runtime_plugin_path=$(runtime_plugin_classpath_entry || true)
  if [[ "${classpath_value}" == *"exist.uber.jar"* ]] && [[ -n "${runtime_plugin_path}" ]]; then
    echo "[remote] Runtime CLASSPATH uses ${runtime_plugin_path}"
    return 0
  fi

  cat >&2 <<EOF
Container ${EXISTDB_CONTAINER_NAME} starts eXist from exist.uber.jar but its CLASSPATH does not include an exist-algolia-index assembly JAR.

For maintenance commands, the running container must already have the deployed Algolia plugin on CLASSPATH.
EOF
  return 1
}

wait_for_container_ready() {
  local health state

  for _ in $(seq 1 60); do
    health=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}no-health{{end}}' "${EXISTDB_CONTAINER_NAME}" 2>/dev/null || true)
    state=$(docker inspect --format '{{.State.Status}}' "${EXISTDB_CONTAINER_NAME}" 2>/dev/null || true)
    if [[ "${health}" == "healthy" ]] || [[ "${state}" == "running" && "${health}" == "no-health" ]]; then
      return 0
    fi
    sleep 2
  done

  echo "Container ${EXISTDB_CONTAINER_NAME} did not become ready in time." >&2
  docker logs "${EXISTDB_CONTAINER_NAME}" | tail -n 100 >&2 || true
  return 1
}

container_path_exists() {
  local container_path=$1
  local tmp_dir
  tmp_dir=$(mktemp -d)
  if docker cp "${EXISTDB_CONTAINER_NAME}:${container_path}" "${tmp_dir}/probe" >/dev/null 2>&1; then
    rm -rf "${tmp_dir}"
    return 0
  fi
  rm -rf "${tmp_dir}"
  return 1
}

client_query_admin() {
  local query=$1
  require_container_running
  docker exec "${EXISTDB_CONTAINER_NAME}" \
    java org.exist.start.Main client \
      --no-gui \
      --no-embedded-mode \
      -u "${EXIST_ADMIN_USER}" \
      -P "${EXIST_STAGE_ADMIN_PASSWORD}" \
      -x "${query}"
}

client_collection_cmd() {
  require_container_running
  docker exec "${EXISTDB_CONTAINER_NAME}" \
    java org.exist.start.Main client \
      --no-gui \
      --no-embedded-mode \
      -u "${EXIST_ADMIN_USER}" \
      -P "${EXIST_STAGE_ADMIN_PASSWORD}" \
      "$@"
}

resolve_container_file() {
  local override_value=$1
  shift

  if [[ -n "${override_value}" ]]; then
    if container_path_exists "${override_value}"; then
      printf '%s' "${override_value}"
      return 0
    fi
    echo "Configured file does not exist in container ${EXISTDB_CONTAINER_NAME}: ${override_value}" >&2
    exit 1
  fi

  local candidate
  for candidate in "$@"; do
    if container_path_exists "${candidate}"; then
      printf '%s' "${candidate}"
      return 0
    fi
  done

  echo "Could not resolve file path inside ${EXISTDB_CONTAINER_NAME}. Set an explicit override." >&2
  exit 1
}

resolve_container_dir() {
  local override_value=$1
  shift

  if [[ -n "${override_value}" ]]; then
    printf '%s' "${override_value}"
    return 0
  fi

  printf '%s' "$1"
  return 0

}

resolve_remote_conf_xml() {
  resolve_container_file \
    "${REMOTE_CONF_XML}" \
    "/exist/etc/conf.xml" \
    "/opt/exist/etc/conf.xml" \
    "/usr/local/exist/etc/conf.xml" \
    "/exist-db/etc/conf.xml" \
    "/exist/conf.xml"
}

resolve_remote_startup_xml() {
  resolve_container_file \
    "${REMOTE_STARTUP_XML}" \
    "/exist/etc/startup.xml" \
    "/opt/exist/etc/startup.xml" \
    "/usr/local/exist/etc/startup.xml" \
    "/exist-db/etc/startup.xml" \
    "/exist/startup.xml"
}

resolve_remote_plugin_lib_dir() {
  resolve_container_dir \
    "${REMOTE_PLUGIN_LIB_DIR}" \
    "/exist/lib" \
    "/opt/exist/lib" \
    "/usr/local/exist/lib" \
    "/exist-db/lib"
}

resolve_remote_data_dir() {
  resolve_container_dir \
    "${EXIST_STAGE_DATA_DIR:-}" \
    "/exist/data" \
    "/opt/exist/data" \
    "/usr/local/exist/data" \
    "/exist-db/data" \
    "/exist/webapp/WEB-INF/data"
}

resolve_remote_host_data_dir() {
  local container_data_dir
  local host_data_dir

  container_data_dir=$(resolve_remote_data_dir)
  host_data_dir=$(container_mount_field_for_path "${container_data_dir}" "Source")
  if [[ -n "${host_data_dir}" ]]; then
    printf '%s' "${host_data_dir}"
    return 0
  fi

  return 1
}

copy_container_file_to_tmp() {
  local container_path=$1
  local tmp_path=$2
  docker cp "${EXISTDB_CONTAINER_NAME}:${container_path}" "${tmp_path}"
}

copy_tmp_file_to_container() {
  local tmp_path=$1
  local container_path=$2
  docker cp "${tmp_path}" "${EXISTDB_CONTAINER_NAME}:${container_path}"
}

container_mount_field_for_path() {
  local container_path=$1
  local field=$2

  docker inspect --format "{{range .Mounts}}{{if eq .Destination \"${container_path}\"}}{{println .${field}}}{{end}}{{end}}" "${EXISTDB_CONTAINER_NAME}" 2>/dev/null |
    head -n 1
}

container_mount_is_readonly() {
  local container_path=$1
  local mount_rw

  mount_rw=$(container_mount_field_for_path "${container_path}" "RW")
  [[ "${mount_rw}" == "false" ]]
}

runtime_plugin_classpath_entry() {
  local classpath_value

  classpath_value=$(container_env_value "CLASSPATH")
  if [[ -z "${classpath_value}" ]]; then
    return 1
  fi

  tr ':' '\n' <<<"${classpath_value}" | grep 'exist-algolia-index-assembly-.*\.jar$' | head -n 1
}

container_file_matches_local() {
  local local_path=$1
  local container_path=$2
  local tmp_dir tmp_file

  tmp_dir=$(mktemp -d)
  tmp_file="${tmp_dir}/container-file"
  if ! docker cp "${EXISTDB_CONTAINER_NAME}:${container_path}" "${tmp_file}" >/dev/null 2>&1; then
    rm -rf "${tmp_dir}"
    return 1
  fi

  if cmp -s "${local_path}" "${tmp_file}"; then
    rm -rf "${tmp_dir}"
    return 0
  fi

  rm -rf "${tmp_dir}"
  return 1
}

install_plugin_artifact_to_path() {
  local container_jar_path=$1
  local tmp_dir existing_jar

  if container_path_exists "${container_jar_path}"; then
    tmp_dir=$(mktemp -d)
    trap 'rm -rf "'"${tmp_dir}"'"' RETURN
    existing_jar="${tmp_dir}/installed.jar"
    copy_container_file_to_tmp "${container_jar_path}" "${existing_jar}"
    if cmp -s "${PLUGIN_JAR_PATH}" "${existing_jar}"; then
      echo "[remote] Plugin JAR already installed at ${container_jar_path}"
      return 0
    fi
  fi

  echo "[remote] Installing plugin JAR into ${container_jar_path}"
  docker cp "${PLUGIN_JAR_PATH}" "${EXISTDB_CONTAINER_NAME}:${container_jar_path}"
}

install_plugin() {
  local plugin_lib_dir container_jar_path runtime_plugin_path

  require_plugin_artifact
  require_container_running
  plugin_lib_dir=$(resolve_remote_plugin_lib_dir)
  container_jar_path="${plugin_lib_dir}/${PLUGIN_JAR_FILENAME}"
  install_plugin_artifact_to_path "${container_jar_path}"

  runtime_plugin_path=$(runtime_plugin_classpath_entry || true)
  if [[ -n "${runtime_plugin_path}" ]] && [[ "${runtime_plugin_path}" != "${container_jar_path}" ]]; then
    install_plugin_artifact_to_path "${runtime_plugin_path}"
  fi
}

configure_plugin() {
  local conf_xml tmp_dir tmp_file

  require_container_running
  conf_xml=$(resolve_remote_conf_xml)
  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  tmp_file="${tmp_dir}/conf.xml"

  copy_container_file_to_tmp "${conf_xml}" "${tmp_file}"
  if container_mount_is_readonly "${conf_xml}"; then
    if python3 "${ROOT_DIR}/scripts/manage-exist-config.py" \
      verify-conf \
      "${tmp_file}" \
      --application-id "${ALGOLIA_APPLICATION_ID}" \
      --admin-api-key "${ALGOLIA_ADMIN_API_KEY}"; then
      echo "[remote] ${conf_xml} is mounted read-only and already configured; skipping update"
      return 0
    fi

    echo "conf.xml is mounted read-only at ${conf_xml} and is not configured for the current Algolia credentials." >&2
    return 1
  fi

  python3 "${ROOT_DIR}/scripts/manage-exist-config.py" \
    update-conf \
    "${tmp_file}" \
    "${ALGOLIA_APPLICATION_ID}" \
    "${ALGOLIA_ADMIN_API_KEY}" \
    "${MANAGED_CONF_BEGIN}" \
    "${MANAGED_CONF_END}"
  copy_tmp_file_to_container "${tmp_file}" "${conf_xml}"
}

configure_startup() {
  local startup_xml tmp_dir tmp_file

  require_container_running
  startup_xml=$(resolve_remote_startup_xml)
  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  tmp_file="${tmp_dir}/startup.xml"

  copy_container_file_to_tmp "${startup_xml}" "${tmp_file}"
  python3 "${ROOT_DIR}/scripts/manage-exist-config.py" \
    update-startup \
    "${tmp_file}" \
    "${PLUGIN_GROUP_ID}" \
    "${PLUGIN_ARTIFACT_ID}" \
    "${PROJECT_VERSION}" \
    "${PLUGIN_JAR_FILENAME}" \
    "${MANAGED_STARTUP_BEGIN}" \
    "${MANAGED_STARTUP_END}"
  copy_tmp_file_to_container "${tmp_file}" "${startup_xml}"
}

restart_exist() {
  if [[ -n "${EXIST_STAGE_RESTART_CMD:-}" ]]; then
    run_optional_hook "[remote] eXist restart" "${EXIST_STAGE_RESTART_CMD}" true || return 1
    wait_for_container_ready
    return $?
  fi

  echo "[remote] Restarting container ${EXISTDB_CONTAINER_NAME}"
  docker restart "${EXISTDB_CONTAINER_NAME}" >/dev/null
  wait_for_container_ready
}

verify_static_state() {
  local conf_xml startup_xml plugin_lib_dir container_jar_path tmp_dir conf_tmp startup_tmp

  require_container_running
  verify_runtime_classpath
  conf_xml=$(resolve_remote_conf_xml)
  startup_xml=$(resolve_remote_startup_xml)
  plugin_lib_dir=$(resolve_remote_plugin_lib_dir)
  container_jar_path="${plugin_lib_dir}/${PLUGIN_JAR_FILENAME}"

  if ! container_path_exists "${container_jar_path}"; then
    echo "Plugin JAR is missing from ${container_jar_path}" >&2
    return 1
  fi

  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  conf_tmp="${tmp_dir}/conf.xml"
  startup_tmp="${tmp_dir}/startup.xml"

  copy_container_file_to_tmp "${conf_xml}" "${conf_tmp}"
  copy_container_file_to_tmp "${startup_xml}" "${startup_tmp}"

  python3 "${ROOT_DIR}/scripts/manage-exist-config.py" \
    verify-conf \
    "${conf_tmp}" \
    --application-id "${ALGOLIA_APPLICATION_ID}" \
    --admin-api-key "${ALGOLIA_ADMIN_API_KEY}"

  python3 "${ROOT_DIR}/scripts/manage-exist-config.py" \
    verify-startup \
    "${startup_tmp}" \
    "${PLUGIN_ARTIFACT_ID}" \
    "${PROJECT_VERSION}" \
    "${PLUGIN_JAR_FILENAME}"
}

run_smoke_test() {
  local tmp_dir smoke_file smoke_conf marker_file container_smoke_doc container_smoke_conf output data_dir found_file algolia_summary

  require_container_running
  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  smoke_file="${tmp_dir}/${SMOKE_DOC_FILENAME}"
  smoke_conf="${tmp_dir}/${SMOKE_CONFIG_FILENAME}"
  marker_file="${tmp_dir}/marker"
  touch "${marker_file}"

  smoke_document_xml >"${smoke_file}"
  smoke_collection_config >"${smoke_conf}"

  container_smoke_doc="/tmp/${SMOKE_DOC_FILENAME}"
  container_smoke_conf="/tmp/${SMOKE_CONFIG_FILENAME}"

  docker cp "${smoke_file}" "${EXISTDB_CONTAINER_NAME}:${container_smoke_doc}"
  docker cp "${smoke_conf}" "${EXISTDB_CONTAINER_NAME}:${container_smoke_conf}"

  client_query_admin "$(ensure_collection_query "${SMOKE_COLLECTION_PATH}")" >/dev/null
  client_query_admin "$(ensure_collection_query "${SMOKE_CONFIG_COLLECTION_PATH}")" >/dev/null
  client_collection_cmd -c "${SMOKE_COLLECTION_PATH}" -p "${container_smoke_doc}" >/dev/null
  client_collection_cmd -c "${SMOKE_CONFIG_COLLECTION_PATH}" -p "${container_smoke_conf}" >/dev/null

  output=$(client_query_admin "$(reindex_collection_query "${SMOKE_COLLECTION_PATH}")")
  echo "${output}"
  if ! grep -q "true" <<<"${output}"; then
    echo "Smoke reindex failed for ${SMOKE_COLLECTION_PATH}" >&2
    return 1
  fi
  wait_for_document_index_jobs "${SMOKE_COLLECTION_PATH}" || return 1

  data_dir=$(resolve_remote_data_dir)
  local index_dir="${data_dir}/algolia-index/indexes/${SMOKE_INDEX_NAME}"
  local copied_index_dir="${tmp_dir}/index-copy"
  if ! docker cp "${EXISTDB_CONTAINER_NAME}:${index_dir}" "${copied_index_dir}" >/dev/null 2>&1; then
    echo "No local Algolia store directory was created at ${index_dir}" >&2
    return 1
  fi
  found_file=$(find "${copied_index_dir}" -type f -name '*.json' | head -n 1)
  if [[ -z "${found_file}" ]]; then
    echo "No local Algolia store JSON file was created under ${index_dir}" >&2
    return 1
  fi

  echo "[remote] Smoke reindex wrote $(basename "${found_file}")"
  algolia_summary=$(wait_for_algolia_smoke_upload "${SMOKE_INDEX_NAME}")
  echo "[remote] Smoke upload reached Algolia: ${algolia_summary}"
  client_query_admin "$(cleanup_smoke_resources_query)" >/dev/null
  wait_for_document_index_jobs "${SMOKE_COLLECTION_PATH}" || return 1
  delete_algolia_index "${SMOKE_INDEX_NAME}"
  wait_for_algolia_index_deletion "${SMOKE_INDEX_NAME}"
}

verify_remote_indexing_status() {
  local data_dir status_path tmp_dir status_tmp

  data_dir=$(resolve_remote_data_dir)
  status_path="${data_dir}/algolia-index/status.json"

  if ! container_path_exists "${status_path}"; then
    echo "[remote] Algolia indexing status: no status file found at ${status_path}; treating as OK."
    return 0
  fi

  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  status_tmp="${tmp_dir}/status.json"
  copy_container_file_to_tmp "${status_path}" "${status_tmp}"
  verify_indexing_status_file "${status_tmp}" "[remote] Algolia indexing status"
}

remote_collection_sync_report() {
  local collection_path=$1
  local data_dir host_data_dir tmp_dir indexes_root container_index_dir status_json_path="" container_status_path

  require_collection_path "${collection_path}"
  require_container_running

  data_dir=$(resolve_remote_data_dir)
  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  container_status_path="${data_dir}/algolia-index/status.json"

  if host_data_dir=$(resolve_remote_host_data_dir); then
    indexes_root="${host_data_dir}/algolia-index/indexes"
    status_json_path="${host_data_dir}/algolia-index/status.json"
    if [[ ! -r "${status_json_path}" ]]; then
      status_json_path=""
      if container_path_exists "${container_status_path}"; then
        copy_container_file_to_tmp "${container_status_path}" "${tmp_dir}/status.json" >/dev/null 2>&1 || true
        [[ -r "${tmp_dir}/status.json" ]] && status_json_path="${tmp_dir}/status.json"
      fi
    fi
  else
    indexes_root="${tmp_dir}/indexes"
    mkdir -p "${indexes_root}"
    container_index_dir="${data_dir}/algolia-index/indexes/${ALGOLIA_SYNC_INDEX_NAME}"
    docker cp "${EXISTDB_CONTAINER_NAME}:${container_index_dir}" "${indexes_root}/" >/dev/null 2>&1 || true
    if container_path_exists "${container_status_path}"; then
      copy_container_file_to_tmp "${container_status_path}" "${tmp_dir}/status.json" >/dev/null 2>&1 || true
      [[ -r "${tmp_dir}/status.json" ]] && status_json_path="${tmp_dir}/status.json"
    fi
  fi
  algolia_collection_sync_report_json "${indexes_root}" "${ALGOLIA_SYNC_INDEX_NAME}" "${collection_path}" "${status_json_path}"
}

inspect_collection_sync() {
  local collection_path=$1

  remote_collection_sync_report "${collection_path}" | cat
}

replay_collection_live() {
  local collection_path=$1
  local data_dir host_data_dir tmp_dir indexes_root container_index_dir

  require_collection_path "${collection_path}"
  require_container_running
  wait_for_document_index_jobs "${collection_path}" || return 1

  data_dir=$(resolve_remote_data_dir)
  if host_data_dir=$(resolve_remote_host_data_dir); then
    indexes_root="${host_data_dir}/algolia-index/indexes"
  else
    tmp_dir=$(mktemp -d)
    trap 'rm -rf "'"${tmp_dir}"'"' RETURN
    indexes_root="${tmp_dir}/indexes"
    mkdir -p "${indexes_root}"
    container_index_dir="${data_dir}/algolia-index/indexes/${ALGOLIA_SYNC_INDEX_NAME}"
    docker cp "${EXISTDB_CONTAINER_NAME}:${container_index_dir}" "${indexes_root}/" >/dev/null 2>&1 || true
  fi

  algolia_collection_sync_replay_json "${indexes_root}" "${ALGOLIA_SYNC_INDEX_NAME}" "${collection_path}"
}

refresh_indexing_status() {
  local collection_path=$1
  local host_data_dir

  require_container_running
  wait_for_document_index_jobs "${collection_path}" || return 1
  if ! host_data_dir=$(resolve_remote_host_data_dir); then
    echo "Remote status refresh requires a host-mounted data directory." >&2
    return 1
  fi

  algolia_collection_sync_refresh_status_json \
    "${host_data_dir}/algolia-index/indexes" \
    "${ALGOLIA_SYNC_INDEX_NAME}" \
    "${collection_path}" \
    "${host_data_dir}/algolia-index/status.json"
}

remote_quarantine_collection_store() {
  local collection_path=$1
  local report_json=$2
  local data_dir host_data_dir

  data_dir=$(resolve_remote_data_dir)
  host_data_dir=$(resolve_remote_host_data_dir || true)
  quarantine_local_store_dirs_via_xquery client_query_admin "${data_dir}" "${host_data_dir}" "${collection_path}" "${report_json}"
}

verify_collection_sync() {
  local collection_path=$1
  wait_for_document_index_jobs "${collection_path}" || return 1
  run_collection_sync_verification \
    "${collection_path}" \
    remote_collection_sync_report \
    "${EXIST_SYNC_INSPECT_HINT_PREFIX:-scripts/exist-stage.sh inspect-collection-sync}" \
    "${EXIST_SYNC_REPLAY_HINT_PREFIX:-scripts/exist-stage.sh replay-collection-live}" \
    "${EXIST_SYNC_REFRESH_STATUS_HINT_PREFIX:-scripts/exist-stage.sh refresh-indexing-status}"
}

wait_for_document_index_jobs() (
  local collection_path=$1 data_dir scratch started deadline now
  local timeout=${ALGOLIA_DOCUMENT_QUEUE_TIMEOUT_SECONDS:-1800}
  require_collection_path "${collection_path}"
  [[ "${timeout}" =~ ^[1-9][0-9]*$ ]] || return 1
  data_dir=$(resolve_remote_data_dir)
  scratch=$(mktemp -d)
  trap 'rm -rf "${scratch}"' EXIT
  started=$(date +%s)
  deadline=$(( started + timeout ))
  while true; do
    rm -rf "${scratch}/requests"
    if ! docker cp "${EXISTDB_CONTAINER_NAME}:${data_dir}/algolia-index/requests" "${scratch}/requests" 2>"${scratch}/error"; then
      if grep -Fq 'Could not find the file' "${scratch}/error"; then return 0; fi
      cat "${scratch}/error" >&2
      return 1
    fi
    if python3 - "${scratch}/requests" "${collection_path}" <<'PY'
import json
import sys
from pathlib import Path

prefix = sys.argv[2].rstrip('/') + '/'
for path in Path(sys.argv[1]).rglob('*.json'):
    if json.loads(path.read_text(encoding='utf-8'))['uri'].startswith(prefix):
        sys.exit(1)
PY
    then return 0; fi
    now=$(date +%s)
    if [[ "${now}" -ge "${deadline}" ]]; then
      echo "Algolia indexing is still pending for ${collection_path}." >&2
      return 1
    fi
    if (( (now - started) % 30 < ALGOLIA_SYNC_VERIFY_INTERVAL_SECONDS )); then
      echo "[remote] Algolia indexing is still pending for ${collection_path}." >&2
    fi
    sleep "${ALGOLIA_SYNC_VERIFY_INTERVAL_SECONDS}"
  done
)

force_collection_extraction() (
  local collection_path=$1 data_dir scratch token
  require_collection_path "${collection_path}"
  data_dir=$(resolve_remote_data_dir)
  scratch=$(mktemp -d)
  trap 'rm -rf "${scratch}"' EXIT
  token=$(python3 -c 'from uuid import uuid4; print(uuid4())')
  printf '%s\n%s\n' "${collection_path%/}" "${token}" > "${scratch}/${token}"
  chmod 644 "${scratch}/${token}"
  docker cp "${scratch}/${token}" "${EXISTDB_CONTAINER_NAME}:${data_dir}/algolia-index/force-extraction/${token}"
)

reconcile_collection_sync() {
  local collection_path=$1
  local force=$2

  require_dangerous_reconcile_override "Stage reconcile-collection"
  run_collection_sync_reconcile_flow \
    "${collection_path}" \
    remote_collection_sync_report \
    remote_quarantine_collection_store \
    reindex_collection \
    "${EXIST_SYNC_HINT_PREFIX:-scripts/exist-stage.sh reconcile-collection}" \
    "${force}"
}

verify_install() {
  verify_static_state
  run_smoke_test
  verify_remote_indexing_status
}

reindex_collection() {
  local collection_path=$1
  local output tmp_dir output_file error_file status_file started_at elapsed

  require_collection_path "${collection_path}"
  require_cmd mktemp

  tmp_dir=$(mktemp -d)
  trap 'rm -rf "'"${tmp_dir}"'"' RETURN
  output_file="${tmp_dir}/stdout"
  error_file="${tmp_dir}/stderr"
  status_file="${tmp_dir}/status"
  started_at=$(date +%s)

  echo "[remote] Reindex started for ${collection_path}. Progress updates will be printed every 15 seconds."
  (
    set +e
    client_query_admin "$(reindex_collection_query "${collection_path}")" >"${output_file}" 2>"${error_file}"
    printf '%s' "$?" >"${status_file}"
  ) &
  local reindex_pid=$!

  while kill -0 "${reindex_pid}" >/dev/null 2>&1; do
    sleep 15
    if kill -0 "${reindex_pid}" >/dev/null 2>&1; then
      elapsed=$(( $(date +%s) - started_at ))
      echo "[remote] Reindex still running for ${collection_path} (${elapsed}s elapsed)..."
    fi
  done

  wait "${reindex_pid}" >/dev/null 2>&1 || true
  output=$(cat "${output_file}")
  if [[ -s "${error_file}" ]]; then
    cat "${error_file}" >&2
  fi
  if [[ ! -f "${status_file}" ]] || [[ "$(cat "${status_file}")" != "0" ]]; then
    echo "${output}"
    echo "Reindex failed for ${collection_path}" >&2
    return 1
  fi

  echo "${output}"
  if ! grep -q "true" <<<"${output}"; then
    echo "Reindex failed for ${collection_path}" >&2
    return 1
  fi

  echo "[remote] Reindex completed for ${collection_path}"
  wait_for_document_index_jobs "${collection_path}" || return 1
  verify_remote_indexing_status
}

run_all() {
  local collection_path=${1:-}

  install_plugin
  configure_plugin
  configure_startup
  restart_exist
  verify_install
  collection_path=$(resolve_reindex_collection "${collection_path}")
  reindex_collection "${collection_path}"
}

main() {
  local command=${1:-help}
  local collection_path=
  local force=0

  shift $(( $# > 0 ? 1 : 0 ))
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --force)
        force=1
        ;;
      /db|/db/*)
        collection_path=$1
        ;;
      help|-h|--help)
        usage
        return 0
        ;;
      *)
        echo "Unknown option: $1" >&2
        usage >&2
        return 1
        ;;
    esac
    shift
  done

  if [[ "${command}" == refresh-indexing-status ]]; then
    require_collection_path "${collection_path}"
    require_status_refresh_collection "${EXISTDB_CONTAINER_NAME}" "${collection_path}" || return 1
  fi

  case "${command}" in
    install-plugin|configure-plugin|configure-startup|reindex-collection|replay-collection-live|refresh-indexing-status|reconcile-collection|restart|verify|run)
      case "${EXISTDB_CONTAINER_NAME}" in
        existdb-stage)
          source /usr/local/libexec/raskovnik-bridge-guard.sh
          bridge_guard staging algolia-mutation
          ;;
        existdb-production)
          echo 'Direct production plugin mutations are disabled. Use the guarded production release or eXist maintenance entry point.' >&2
          return 1
          ;;
      esac
      ;;
  esac

  case "${command}" in
    install-plugin)
      require_prereqs
      install_plugin
      ;;
    configure-plugin)
      require_prereqs
      require_secrets
      configure_plugin
      ;;
    configure-startup)
      require_prereqs
      configure_startup
      ;;
    reindex-collection)
      require_prereqs
      require_secrets
      verify_runtime_has_algolia_plugin
      if [[ "${force}" == 1 ]]; then force_collection_extraction "${collection_path}" || return 1; fi
      reindex_collection "${collection_path}"
      ;;
    verify-collection-sync)
      require_prereqs
      require_secrets
      verify_collection_sync "${collection_path}"
      ;;
    inspect-collection-sync)
      require_prereqs
      require_secrets
      inspect_collection_sync "${collection_path}"
      ;;
    replay-collection-live)
      require_prereqs
      require_secrets
      replay_collection_live "${collection_path}"
      ;;
    refresh-indexing-status)
      require_prereqs
      require_secrets
      refresh_indexing_status "${collection_path}"
      ;;
    reconcile-collection)
      require_prereqs
      require_secrets
      verify_runtime_has_algolia_plugin
      reconcile_collection_sync "${collection_path}" "${force}"
      ;;
    restart)
      require_prereqs
      restart_exist
      ;;
    verify)
      require_prereqs
      require_secrets
      verify_install
      ;;
    run)
      require_prereqs
      require_secrets
      wait_for_container_ready
      if [[ "${EXIST_SKIP_REINDEX:-0}" == "1" ]]; then
        install_plugin
        configure_plugin
        configure_startup
        restart_exist
        verify_install
      else
        run_all "${collection_path}"
      fi
      ;;
    help|-h|--help)
      usage
      ;;
    *)
      echo "Unknown command: ${command}" >&2
      usage >&2
      exit 1
      ;;
  esac
}

main "$@"
