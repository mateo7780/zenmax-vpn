#!/usr/bin/env bash
set -euo pipefail

readonly LIBBOX_VERSION="1.14.0"
readonly LIBBOX_URL="https://github.com/singbox-android/libbox/releases/download/${LIBBOX_VERSION}/libbox.aar"
readonly LIBBOX_SHA256="13fbeabcb4622250762afa1b137daaba861a4dc1875643d18621339912f32330"

readonly SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
readonly PROJECT_DIR="$(cd -- "${SCRIPT_DIR}/.." && pwd)"
readonly LIB_DIR="${PROJECT_DIR}/app/libs"
readonly DESTINATION="${LIB_DIR}/libbox.aar"

mkdir -p "${LIB_DIR}"

if [[ -f "${DESTINATION}" ]]; then
    if printf '%s  %s\n' "${LIBBOX_SHA256}" "${DESTINATION}" | sha256sum --check --status; then
        printf 'libbox %s is already present and verified.\n' "${LIBBOX_VERSION}"
        exit 0
    fi

    printf 'Refusing to replace an unverified existing file: %s\n' "${DESTINATION}" >&2
    printf 'Review or remove it, then run this script again.\n' >&2
    exit 1
fi

temporary_file="$(mktemp "${LIB_DIR}/libbox.XXXXXX.aar")"
trap 'rm -f "${temporary_file}"' EXIT

printf 'Downloading libbox %s...\n' "${LIBBOX_VERSION}"
curl --fail --location --retry 3 --connect-timeout 15 --output "${temporary_file}" "${LIBBOX_URL}"
printf '%s  %s\n' "${LIBBOX_SHA256}" "${temporary_file}" | sha256sum --check --status

mv "${temporary_file}" "${DESTINATION}"
trap - EXIT
printf 'Installed verified libbox at %s\n' "${DESTINATION}"
