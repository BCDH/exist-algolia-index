#!/usr/bin/env bash
# Use the same age release as the maintainer, including post-quantum identities.
set -euo pipefail
install_dir=$(mktemp -d "${RUNNER_TEMP:?}/plugin-release-age.XXXXXXXX")
archive=age-v1.4.0-linux-amd64.tar.gz
curl --fail --silent --show-error --location --proto '=https' --max-time 120 \
  --output "$install_dir/$archive" "https://github.com/FiloSottile/age/releases/download/v1.4.0/$archive"
(
  cd "$install_dir"
  printf '%s  %s\n' 63d2f666efd5456eff86c956449ecb322f2b6eb6c5a5af4714ebb318650867cd "$archive" | sha256sum --check -
  tar -xzf "$archive" age/age
)
printf '%s\n' "$install_dir/age" >> "${GITHUB_PATH:?}"
